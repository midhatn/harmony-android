// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.video

import android.graphics.Bitmap
import android.os.Build
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM-testable timestamp formatting & text-grounding helpers for SOTA video understanding
 * (Qwen3-VL / Qwen4-VL Interleaved M-RoPE & Gemini `[MM:SS]` temporal alignment).
 */
object VideoTimelineFormatter {

    const val MAX_GROUNDING_TRANSCRIPT_CHARS: Int = 6_000

    /**
     * Formats milliseconds as `MM:SS` (or `HH:MM:SS` when `>= 1 h` or [forceHours] is `true`).
     * When [includeTenths] is `true`, appends `.d` tenths-of-a-second precision (e.g. `01:12.5`)
     * for sub-second dense temporal zoom windows.
     */
    fun formatTimestampMs(
        ms: Long,
        includeTenths: Boolean = false,
        forceHours: Boolean = false,
    ): String {
        val safeMs = ms.coerceIn(0L, Long.MAX_VALUE - 1_000L)
        val totalTenths = (safeMs + 50L) / 100L
        val tenths = (totalTenths % 10L).toInt()
        val totalSec = if (includeTenths) totalTenths / 10L else (safeMs + 500L) / 1_000L
        val hours = totalSec / 3_600L
        val mins = (totalSec % 3_600L) / 60L
        val secs = totalSec % 60L
        val useHours = forceHours || hours > 0L
        return when {
            useHours && includeTenths -> String.format(Locale.US, "%02d:%02d:%02d.%d", hours, mins, secs, tenths)
            useHours -> String.format(Locale.US, "%02d:%02d:%02d", hours, mins, secs)
            includeTenths -> String.format(Locale.US, "%02d:%02d.%d", mins, secs, tenths)
            else -> String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    /**
     * Formats a crisp `[Video timeline: ...]` anchor line paired directly with a video block:
     * e.g. `[Video timeline: 12 frames at 00:00, 00:11, 00:29, ... | duration 03:00]`.
     * Returns an empty string when neither frame timestamps nor positive duration are present.
     */
    fun formatVideoTimelineLine(
        frameTimestampsMs: List<Long>,
        frameCount: Int = frameTimestampsMs.size,
        durationMs: Long = 0L,
        includeTenths: Boolean = false,
    ): String {
        if (frameTimestampsMs.isEmpty() && durationMs <= 0L) return ""
        val effectiveCount = if (frameCount > 0) frameCount else frameTimestampsMs.size
        val effectiveTimestamps = if (frameCount > 0 && frameTimestampsMs.size > frameCount) {
            frameTimestampsMs.take(frameCount)
        } else {
            frameTimestampsMs
        }
        val maxObservedMs = maxOf(durationMs, effectiveTimestamps.maxOrNull() ?: 0L)
        val useHours = maxObservedMs >= 3_600_000L
        val frameWord = if (effectiveCount == 1) "frame" else "frames"
        return buildString {
            append("[Video timeline: ")
            append(effectiveCount)
            append(' ')
            append(frameWord)
            if (effectiveTimestamps.isNotEmpty()) {
                append(" at ")
                effectiveTimestamps.forEachIndexed { idx, tsMs ->
                    if (idx > 0) append(", ")
                    append(formatTimestampMs(tsMs, includeTenths = includeTenths, forceHours = useHours))
                }
            }
            if (durationMs > 0L) {
                append(" | duration ")
                append(formatTimestampMs(durationMs, includeTenths = includeTenths, forceHours = useHours))
            }
            append(']')
        }
    }

    /**
     * Combines the `[Video timeline: ...]` anchor line and optional offline `[Audio transcript]`
     * block into a single compact grounding text block paired directly with a `Kind.VIDEO` part.
     */
    fun formatVideoGroundingBlock(
        frameTimestampsMs: List<Long>,
        frameCount: Int,
        durationMs: Long = 0L,
        audioTranscript: String? = null,
        includeTenths: Boolean = false,
    ): String {
        val timelineLine = formatVideoTimelineLine(
            frameTimestampsMs = frameTimestampsMs,
            frameCount = frameCount,
            durationMs = durationMs,
            includeTenths = includeTenths,
        )
        val cleanTranscript = audioTranscript?.trim().orEmpty().let { raw ->
            if (raw.length > MAX_GROUNDING_TRANSCRIPT_CHARS) {
                raw.take(MAX_GROUNDING_TRANSCRIPT_CHARS).trimEnd() + "…"
            } else {
                raw
            }
        }
        return when {
            timelineLine.isNotEmpty() && cleanTranscript.isNotEmpty() -> "$timelineLine\n$cleanTranscript"
            timelineLine.isNotEmpty() -> timelineLine
            cleanTranscript.isNotEmpty() -> cleanTranscript
            else -> ""
        }
    }
}

/**
 * Compact, `< 0.05 ms` visual signature for a candidate video frame:
 * - `lumaGrid`: 16×16 normalized Rec.601 luma values in `[0f, 1f]` (256 floats)
 * - `lumaHistogram`: 16-bin normalized luma distribution summing to `1.0f`
 * - `fingerprint64`: deterministic 64-bit FNV-1a perceptual hash for instant duplicate checks
 */
class FrameVisualSignature(
    val lumaGrid: FloatArray,
    val lumaHistogram: FloatArray,
    val fingerprint64: Long,
) {
    init {
        require(lumaGrid.size == AdaptiveVideoKeyframeSelector.LUMA_GRID_PIXELS) {
            "lumaGrid must contain exactly ${AdaptiveVideoKeyframeSelector.LUMA_GRID_PIXELS} samples"
        }
        require(lumaHistogram.size == AdaptiveVideoKeyframeSelector.HISTOGRAM_BINS) {
            "lumaHistogram must contain exactly ${AdaptiveVideoKeyframeSelector.HISTOGRAM_BINS} bins"
        }
    }
}

data class CandidateVideoFrame(
    val index: Int,
    val timestampUs: Long,
    val signature: FrameVisualSignature,
)

enum class KeyframeSelectionReason {
    PINNED_FIRST,
    PINNED_LAST,
    SCENE_CHANGE_AND_COVERAGE,
    TEMPORAL_COVERAGE_BACKFILL,
}

data class SelectedVideoKeyframe(
    val candidateIndex: Int,
    val timestampUs: Long,
    val sceneChangeDelta: Float,
    val coverageBonus: Float,
    val totalScore: Float,
    val reason: KeyframeSelectionReason,
) {
    val timestampMs: Long
        get() = (timestampUs.coerceAtLeast(0L) + 500L) / 1_000L
}

data class AdaptiveKeyframeSelectionResult(
    val selected: List<SelectedVideoKeyframe>,
    val droppedStaticDuplicates: Int,
    val candidateCount: Int,
    val targetCount: Int,
    val adjacentDeltas: FloatArray,
)

/**
 * SOTA Adaptive Scene-Change + Temporal Coverage Keyframe Selector (`+0 B` model weights, `< 2 ms`
 * total scoring over 48 candidates).
 *
 * Replaces blind uniform sampling with a two-stage strategy:
 * 1. Oversample `2.5×` cheap sync candidate timestamps (capped at `48`) spanning `0%..100%`.
 * 2. Score every candidate via `16×16` spatial luma L1 + `16`-bin histogram L1 scene-change delta
 *    plus temporal coverage bonus (`score = sceneChangeDelta + coverageBonus`), pinning first &
 *    last valid frames, enforcing minimum temporal spread across long clips, dropping redundant
 *    static near-duplicate frames, and maintaining `Q4V1` even-frame parity (`TEMPORAL_PATCH_SIZE=2`).
 */
object AdaptiveVideoKeyframeSelector {

    const val LUMA_GRID_DIM: Int = 16
    const val LUMA_GRID_PIXELS: Int = LUMA_GRID_DIM * LUMA_GRID_DIM // 256
    const val HISTOGRAM_BINS: Int = 16
    const val DEFAULT_OVERSAMPLE_FACTOR: Double = 2.5
    const val MAX_CANDIDATES: Int = 48
    const val THUMBNAIL_SCAN_MAX_DIM: Int = 96

    const val SPATIAL_L1_WEIGHT: Float = 0.65f
    const val HISTOGRAM_L1_WEIGHT: Float = 0.35f
    const val DEFAULT_COVERAGE_WEIGHT: Float = 0.28f
    const val DEFAULT_STATIC_DUPLICATE_THRESHOLD: Float = 0.025f
    const val STRONG_SCENE_CUT_THRESHOLD: Float = 0.16f
    const val MIN_SPREAD_FRACTION_OF_IDEAL_GAP: Double = 0.30
    const val STRONG_CUT_SPREAD_FRACTION: Double = 0.10
    const val MAX_SAFE_DURATION_MS: Long = Long.MAX_VALUE / 1_000L

    internal fun safeDurationMsToUs(durationMs: Long): Long =
        durationMs.coerceIn(500L, MAX_SAFE_DURATION_MS) * 1_000L

    private fun Float.coerceFiniteIn(minVal: Float, maxVal: Float, fallback: Float = minVal): Float =
        if (this.isFinite()) this.coerceIn(minVal, maxVal) else fallback

    private fun emptySignature(): FrameVisualSignature {
        val grid = FloatArray(LUMA_GRID_PIXELS)
        val hist = FloatArray(HISTOGRAM_BINS)
        hist[0] = 1.0f
        var hash = -3750763034362895579L
        repeat(LUMA_GRID_PIXELS) {
            hash *= 1099511628211L
        }
        return FrameVisualSignature(lumaGrid = grid, lumaHistogram = hist, fingerprint64 = hash)
    }

    /**
     * Plans `2.5×` oversampled candidate timestamps (capped at [maxCandidates] = `48`) strictly
     * ascending across `0%..~99.9%` of the clip so first and last candidates safely anchor start
     * and end without hitting Android `MediaMetadataRetriever` end-of-stream null seeks.
     */
    fun planCandidateTimestampsUs(
        durationMs: Long,
        targetFrameCount: Int,
        oversampleFactor: Double = DEFAULT_OVERSAMPLE_FACTOR,
        maxCandidates: Int = MAX_CANDIDATES,
    ): List<Long> {
        val durUs = safeDurationMsToUs(durationMs)
        val safeTarget = targetFrameCount.coerceIn(2, 16)
        val safeMax = maxCandidates.coerceIn(safeTarget, MAX_CANDIDATES)
        val safeOversample = if (oversampleFactor.isFinite()) oversampleFactor.coerceAtLeast(1.0) else DEFAULT_OVERSAMPLE_FACTOR
        val rawCount = ceil(safeTarget * safeOversample).toInt()
        val count = rawCount.coerceIn(safeTarget, safeMax)
        if (count == 1) return listOf(0L)
        // Leave a tiny end safety margin (<= 100 ms or 2% of clip) so Android decoders resolve the final sync frame.
        val endMarginUs = minOf(100_000L, durUs / 50L)
        val lastUs = (durUs - endMarginUs).coerceAtLeast(0L)
        val result = ArrayList<Long>(count)
        for (i in 0 until count) {
            val frac = i.toDouble() / (count - 1).toDouble()
            val ts = (lastUs.toDouble() * frac).toLong().coerceIn(0L, lastUs)
            result += ts
        }
        return result
    }

    /**
     * Pure-JVM builder computing the `16×16` Rec.601 luma grid + `16`-bin histogram + 64-bit
     * perceptual hash from any ARGB pixel provider.
     */
    fun computeSignatureFromArgb(
        width: Int,
        height: Int,
        pixelAt: (x: Int, y: Int) -> Int,
    ): FrameVisualSignature {
        if (width <= 0 || height <= 0) return emptySignature()
        val grid = FloatArray(LUMA_GRID_PIXELS)
        val hist = FloatArray(HISTOGRAM_BINS)
        var hash = -3750763034362895579L // FNV-1a 64-bit offset basis
        val invPixels = 1.0f / LUMA_GRID_PIXELS.toFloat()
        var idx = 0
        for (gy in 0 until LUMA_GRID_DIM) {
            val y = (((gy + 0.5) * height) / LUMA_GRID_DIM).toInt().coerceIn(0, height - 1)
            for (gx in 0 until LUMA_GRID_DIM) {
                val x = (((gx + 0.5) * width) / LUMA_GRID_DIM).toInt().coerceIn(0, width - 1)
                val argb = pixelAt(x, y)
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                val luma = ((0.299f * r + 0.587f * g + 0.114f * b) / 255f).coerceFiniteIn(0f, 1f, 0f)
                grid[idx++] = luma
                val bin = (luma * HISTOGRAM_BINS).toInt().coerceIn(0, HISTOGRAM_BINS - 1)
                hist[bin] += invPixels
                hash = (hash xor bin.toLong()) * 1099511628211L
            }
        }
        return FrameVisualSignature(lumaGrid = grid, lumaHistogram = hist, fingerprint64 = hash)
    }

    /**
     * Pure-JVM builder directly from a normalized `16×16` luma array (`[0f, 1f]`) for fast
     * deterministic unit tests.
     */
    fun computeSignatureFromLumaGrid(lumaGrid: FloatArray): FrameVisualSignature {
        require(lumaGrid.size == LUMA_GRID_PIXELS) {
            "Expected $LUMA_GRID_PIXELS luma values, got ${lumaGrid.size}"
        }
        val clamped = FloatArray(LUMA_GRID_PIXELS)
        val hist = FloatArray(HISTOGRAM_BINS)
        val invPixels = 1.0f / LUMA_GRID_PIXELS.toFloat()
        var hash = -3750763034362895579L
        for (i in 0 until LUMA_GRID_PIXELS) {
            val luma = lumaGrid[i].coerceFiniteIn(0f, 1f, 0f)
            clamped[i] = luma
            val bin = (luma * HISTOGRAM_BINS).toInt().coerceIn(0, HISTOGRAM_BINS - 1)
            hist[bin] += invPixels
            hash = (hash xor bin.toLong()) * 1099511628211L
        }
        return FrameVisualSignature(lumaGrid = clamped, lumaHistogram = hist, fingerprint64 = hash)
    }

    /**
     * Fast `< 0.05 ms` Android [Bitmap] signature extraction (256 pixel lookups, 0 extra allocations
     * on software bitmaps; safely copies `Bitmap.Config.HARDWARE` OEM frames to software ARGB_8888).
     */
    fun computeSignatureFromBitmap(bitmap: Bitmap): FrameVisualSignature {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return emptySignature()
        }
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            bitmap.config == Bitmap.Config.HARDWARE
        val readable = if (isHardware) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return emptySignature()
        } else {
            bitmap
        }
        return try {
            computeSignatureFromArgb(readable.width, readable.height) { x, y -> readable.getPixel(x, y) }
        } finally {
            if (readable !== bitmap && !readable.isRecycled) {
                readable.recycle()
            }
        }
    }

    /**
     * Computes combined L1 scene-change delta in `[0f, 1f]` between two visual signatures:
     * `0.65 * mean(|lumaA - lumaB|) + 0.35 * (0.5 * sum(|histA - histB|))`.
     */
    fun computeSceneChangeDelta(a: FrameVisualSignature, b: FrameVisualSignature): Float {
        var spatialSum = 0f
        for (i in 0 until LUMA_GRID_PIXELS) {
            val aVal = a.lumaGrid[i].coerceFiniteIn(0f, 1f, 0f)
            val bVal = b.lumaGrid[i].coerceFiniteIn(0f, 1f, 0f)
            spatialSum += abs(aVal - bVal)
        }
        val spatialL1 = (spatialSum / LUMA_GRID_PIXELS.toFloat()).coerceFiniteIn(0f, 1f, 0f)

        var histSum = 0f
        for (bin in 0 until HISTOGRAM_BINS) {
            val aBin = a.lumaHistogram[bin].coerceFiniteIn(0f, 1f, 0f)
            val bBin = b.lumaHistogram[bin].coerceFiniteIn(0f, 1f, 0f)
            histSum += abs(aBin - bBin)
        }
        // Total Variation distance = 0.5 * L1(p, q) lies strictly in [0, 1]
        val histTv = (0.5f * histSum).coerceFiniteIn(0f, 1f, 0f)
        return (SPATIAL_L1_WEIGHT * spatialL1 + HISTOGRAM_L1_WEIGHT * histTv).coerceFiniteIn(0f, 1f, 0f)
    }

    /**
     * Selects up to [targetCount] keyframes (maintaining even `Q4V1` parity when `>= 2` candidates
     * exist) by optimizing `score = sceneChangeDelta + coverageBonus`:
     * - Always pins the first and last valid frames (`0%..100%` anchor coverage).
     * - Combines adjacent scene-change delta with visual novelty against already-selected frames so
     *   brief scene cuts beat returning to an already-seen static slide.
     * - Enforces minimum temporal spread so long videos never cluster all frames into one burst.
     * - Drops static near-duplicate frames (`delta < staticDuplicateThreshold`) while preserving
     *   sparse temporal coverage anchors across large uncovered intervals.
     */
    fun selectKeyframes(
        candidates: List<CandidateVideoFrame>,
        targetCount: Int,
        durationMs: Long,
        coverageWeight: Float = DEFAULT_COVERAGE_WEIGHT,
        staticDuplicateThreshold: Float = DEFAULT_STATIC_DUPLICATE_THRESHOLD,
        minCoverageAnchors: Int = 4,
    ): AdaptiveKeyframeSelectionResult {
        if (candidates.isEmpty()) {
            return AdaptiveKeyframeSelectionResult(
                selected = emptyList(),
                droppedStaticDuplicates = 0,
                candidateCount = 0,
                targetCount = targetCount,
                adjacentDeltas = FloatArray(0),
            )
        }
        val sorted = candidates.sortedBy { it.timestampUs }
        val n = sorted.size
        val adjDeltas = FloatArray(n)
        for (i in 1 until n) {
            adjDeltas[i] = computeSceneChangeDelta(sorted[i - 1].signature, sorted[i].signature)
        }
        if (n == 1) {
            val only = SelectedVideoKeyframe(
                candidateIndex = sorted[0].index,
                timestampUs = sorted[0].timestampUs,
                sceneChangeDelta = 0f,
                coverageBonus = 1f,
                totalScore = 1f,
                reason = KeyframeSelectionReason.PINNED_FIRST,
            )
            return AdaptiveKeyframeSelectionResult(
                selected = listOf(only),
                droppedStaticDuplicates = 0,
                candidateCount = 1,
                targetCount = targetCount,
                adjacentDeltas = adjDeltas,
            )
        }

        val safeCoverageWeight = if (coverageWeight.isFinite()) coverageWeight.coerceAtLeast(0f) else DEFAULT_COVERAGE_WEIGHT
        val safeStaticThreshold = if (staticDuplicateThreshold.isFinite()) staticDuplicateThreshold.coerceIn(0f, 1f) else DEFAULT_STATIC_DUPLICATE_THRESHOLD
        val maxEvenTarget = ((min(targetCount, n) / 2) * 2).coerceAtLeast(2)
        val effectiveMinCoverage = ((min(minCoverageAnchors, maxEvenTarget) / 2) * 2).coerceAtLeast(2)
        val spanUs = (sorted.last().timestampUs.coerceAtLeast(0L) - sorted.first().timestampUs.coerceAtLeast(0L)).coerceAtLeast(1_000L)
        val safeDurUs = max(
            safeDurationMsToUs(durationMs),
            spanUs,
        )
        val idealGapUs = (safeDurUs.toDouble() / (maxEvenTarget - 1).coerceAtLeast(1)).coerceAtLeast(1.0)
        val minSpreadUs = (idealGapUs * MIN_SPREAD_FRACTION_OF_IDEAL_GAP).toLong()
        val strongCutMinSpreadUs = (idealGapUs * STRONG_CUT_SPREAD_FRACTION).toLong()

        val chosenPositions = LinkedHashSet<Int>(maxEvenTarget)
        val chosenRecords = HashMap<Int, SelectedVideoKeyframe>(maxEvenTarget)
        val minGapCacheUs = LongArray(n) { Long.MAX_VALUE }
        val minNoveltyCache = FloatArray(n) { Float.MAX_VALUE }

        fun registerSelected(pos: Int, record: SelectedVideoKeyframe) {
            chosenPositions += pos
            chosenRecords[pos] = record
            val selTs = sorted[pos].timestampUs
            val selSig = sorted[pos].signature
            for (i in 0 until n) {
                val gap = abs(sorted[i].timestampUs - selTs)
                if (gap < minGapCacheUs[i]) minGapCacheUs[i] = gap
                val delta = if (i == pos) 0f else computeSceneChangeDelta(sorted[i].signature, selSig)
                if (delta < minNoveltyCache[i]) minNoveltyCache[i] = delta
            }
        }

        // 1. Always pin first and last valid frames to lock 0%..100% temporal endpoints.
        registerSelected(
            0,
            SelectedVideoKeyframe(
                candidateIndex = sorted[0].index,
                timestampUs = sorted[0].timestampUs,
                sceneChangeDelta = 0f,
                coverageBonus = safeCoverageWeight,
                totalScore = safeCoverageWeight,
                reason = KeyframeSelectionReason.PINNED_FIRST,
            ),
        )
        val lastPos = n - 1
        registerSelected(
            lastPos,
            SelectedVideoKeyframe(
                candidateIndex = sorted[lastPos].index,
                timestampUs = sorted[lastPos].timestampUs,
                sceneChangeDelta = adjDeltas[lastPos],
                coverageBonus = safeCoverageWeight,
                totalScore = adjDeltas[lastPos] + safeCoverageWeight,
                reason = KeyframeSelectionReason.PINNED_LAST,
            ),
        )

        // 2. Pass 1 — Greedy optimization of score = sceneChangeDelta + coverageBonus over
        //    non-duplicate candidates respecting minimum temporal spread.
        while (chosenPositions.size < maxEvenTarget) {
            var bestPos = -1
            var bestScore = Float.NEGATIVE_INFINITY
            var bestScene = 0f
            var bestCoverage = 0f

            for (pos in 1 until lastPos) {
                if (pos in chosenPositions) continue
                val novelty = minNoveltyCache[pos]
                if (novelty < safeStaticThreshold) continue

                val sceneDelta = 0.55f * adjDeltas[pos] + 0.45f * novelty
                val gapUs = minGapCacheUs[pos]
                val requiredSpread = if (sceneDelta >= STRONG_SCENE_CUT_THRESHOLD) {
                    strongCutMinSpreadUs
                } else {
                    minSpreadUs
                }
                if (gapUs < requiredSpread) continue

                val coverageBonus = safeCoverageWeight * (gapUs.toDouble() / idealGapUs).toFloat().coerceFiniteIn(0f, 1.5f, 0f)
                val score = sceneDelta + coverageBonus
                if (score > bestScore) {
                    bestScore = score
                    bestPos = pos
                    bestScene = sceneDelta
                    bestCoverage = coverageBonus
                }
            }
            if (bestPos < 0) break
            registerSelected(
                bestPos,
                SelectedVideoKeyframe(
                    candidateIndex = sorted[bestPos].index,
                    timestampUs = sorted[bestPos].timestampUs,
                    sceneChangeDelta = bestScene,
                    coverageBonus = bestCoverage,
                    totalScore = bestScore,
                    reason = KeyframeSelectionReason.SCENE_CHANGE_AND_COVERAGE,
                ),
            )
        }

        // 3. Pass 2 — Relax temporal spread slightly ONLY for distinct non-duplicate visual events
        //    if we still haven't filled target slots (e.g., clustered multi-cut sequence).
        while (chosenPositions.size < maxEvenTarget) {
            var bestPos = -1
            var bestScore = Float.NEGATIVE_INFINITY
            var bestScene = 0f
            var bestCoverage = 0f

            for (pos in 1 until lastPos) {
                if (pos in chosenPositions) continue
                val novelty = minNoveltyCache[pos]
                if (novelty < safeStaticThreshold) continue
                val gapUs = minGapCacheUs[pos]
                if (gapUs <= 0L) continue
                val sceneDelta = 0.55f * adjDeltas[pos] + 0.45f * novelty
                val coverageBonus = safeCoverageWeight * (gapUs.toDouble() / idealGapUs).toFloat().coerceFiniteIn(0f, 1.5f, 0f)
                val score = sceneDelta + coverageBonus
                if (score > bestScore) {
                    bestScore = score
                    bestPos = pos
                    bestScene = sceneDelta
                    bestCoverage = coverageBonus
                }
            }
            if (bestPos < 0) break
            registerSelected(
                bestPos,
                SelectedVideoKeyframe(
                    candidateIndex = sorted[bestPos].index,
                    timestampUs = sorted[bestPos].timestampUs,
                    sceneChangeDelta = bestScene,
                    coverageBonus = bestCoverage,
                    totalScore = bestScore,
                    reason = KeyframeSelectionReason.SCENE_CHANGE_AND_COVERAGE,
                ),
            )
        }

        // 4. Pass 3 — Balanced temporal coverage backfill on mostly-static videos:
        //    Guarantee symmetric 0%..100% anchors with NO large uncovered blind hole (true full
        //    adjacent interval <= 35% of clip duration) plus Q4V1 even-frame parity, while still
        //    dropping all remaining redundant static near-duplicates.
        val maxAllowedFullIntervalUs = max(
            (safeDurUs.toDouble() * 0.35).toLong(),
            (safeDurUs.toDouble() / effectiveMinCoverage.toDouble()).toLong(),
        ).coerceAtLeast(1L)

        fun findCandidateClosestToTimestamp(targetUs: Long): Int {
            var bestPos = -1
            var bestDist = Long.MAX_VALUE
            for (pos in 1 until lastPos) {
                if (pos in chosenPositions) continue
                val dist = abs(sorted[pos].timestampUs - targetUs)
                if (dist < bestDist) {
                    bestDist = dist
                    bestPos = pos
                }
            }
            return bestPos
        }

        fun findLargestAdjacentInterval(): Triple<Long, Long, Long>? {
            val ordered = chosenPositions.sorted()
            var bestSpan = -1L
            var bestLeft = 0L
            var bestRight = 0L
            for (i in 0 until ordered.lastIndex) {
                val leftTs = sorted[ordered[i]].timestampUs
                val rightTs = sorted[ordered[i + 1]].timestampUs
                val span = rightTs - leftTs
                if (span > bestSpan) {
                    bestSpan = span
                    bestLeft = leftTs
                    bestRight = rightTs
                }
            }
            return if (bestSpan >= 0L) Triple(bestLeft, bestRight, bestSpan) else null
        }

        // If only endpoints {first, last} were chosen (purely static clip), place interior anchors
        // symmetrically at uniform fractions k / (effectiveMinCoverage - 1) so no asymmetric hole forms.
        if (chosenPositions.size == 2 && effectiveMinCoverage > 2) {
            val startTs = sorted[0].timestampUs
            val spanTotal = (sorted[lastPos].timestampUs - startTs).coerceAtLeast(1L)
            for (k in 1 until (effectiveMinCoverage - 1)) {
                if (chosenPositions.size >= maxEvenTarget) break
                val targetTs = startTs + ((spanTotal.toDouble() * k) / (effectiveMinCoverage - 1).toDouble()).toLong()
                val pos = findCandidateClosestToTimestamp(targetTs)
                if (pos >= 0) {
                    val gapUs = minGapCacheUs[pos]
                    val covBonus = safeCoverageWeight * (gapUs.toDouble() / idealGapUs).toFloat().coerceFiniteIn(0f, 1.5f, 0f)
                    registerSelected(
                        pos,
                        SelectedVideoKeyframe(
                            candidateIndex = sorted[pos].index,
                            timestampUs = sorted[pos].timestampUs,
                            sceneChangeDelta = adjDeltas[pos],
                            coverageBonus = covBonus,
                            totalScore = adjDeltas[pos] + covBonus,
                            reason = KeyframeSelectionReason.TEMPORAL_COVERAGE_BACKFILL,
                        ),
                    )
                }
            }
        }

        while (chosenPositions.size < maxEvenTarget) {
            val largest = findLargestAdjacentInterval() ?: break
            val (leftTs, rightTs, fullIntervalUs) = largest
            val needsCoverage = chosenPositions.size < effectiveMinCoverage || fullIntervalUs > maxAllowedFullIntervalUs
            val needsEvenParity = (chosenPositions.size % 2 == 1)
            if (!needsCoverage && !needsEvenParity) break
            val midTs = leftTs + (fullIntervalUs / 2L)
            val pos = findCandidateClosestToTimestamp(midTs)
            if (pos < 0) break
            val gapUs = minGapCacheUs[pos]
            val covBonus = safeCoverageWeight * (gapUs.toDouble() / idealGapUs).toFloat().coerceFiniteIn(0f, 1.5f, 0f)
            registerSelected(
                pos,
                SelectedVideoKeyframe(
                    candidateIndex = sorted[pos].index,
                    timestampUs = sorted[pos].timestampUs,
                    sceneChangeDelta = adjDeltas[pos],
                    coverageBonus = covBonus,
                    totalScore = adjDeltas[pos] + covBonus,
                    reason = KeyframeSelectionReason.TEMPORAL_COVERAGE_BACKFILL,
                ),
            )
        }

        // Count genuinely dropped static near-duplicate candidates (unselected frames visually close
        // to the selected set) for transparent telemetry & regression assertions.
        var droppedStatic = 0
        for (pos in 0 until n) {
            if (pos !in chosenPositions && minNoveltyCache[pos] < safeStaticThreshold) {
                droppedStatic++
            }
        }

        val orderedSelected = chosenPositions
            .sorted()
            .map { chosenRecords.getValue(it) }

        // Final safety guard: enforce even parity if somehow odd with > 2 frames (never drops first/last).
        val finalSelected = if (orderedSelected.size > 2 && orderedSelected.size % 2 == 1) {
            val dropIdx = orderedSelected
                .indices
                .filter { it != 0 && it != orderedSelected.lastIndex }
                .minByOrNull { orderedSelected[it].totalScore }
            if (dropIdx != null) {
                orderedSelected.filterIndexed { idx, _ -> idx != dropIdx }
            } else {
                orderedSelected
            }
        } else {
            orderedSelected
        }

        return AdaptiveKeyframeSelectionResult(
            selected = finalSelected,
            droppedStaticDuplicates = droppedStatic,
            candidateCount = n,
            targetCount = maxEvenTarget,
            adjacentDeltas = adjDeltas,
        )
    }
}
