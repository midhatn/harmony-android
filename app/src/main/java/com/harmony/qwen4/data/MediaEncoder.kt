// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Base64
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.video.AdaptiveVideoKeyframeSelector
import com.harmony.qwen4.video.AudioVisualVideoAnalyzer
import com.harmony.qwen4.video.CandidateVideoFrame
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File

/**
 * Adaptive temporal sampling plan for Qwen4-35B-A3B `Q4V1` 3D M-RoPE video QA.
 */
data class VideoSamplingPlan(
    val frameCount: Int,
    val durationMs: Long,
    val timestampsUs: List<Long>,
    val effectiveFps: Double,
    val temporalGridT: Int,
)

/**
 * Encodes user-picked photos, full-resolution camera captures (with EXIF auto-rotation),
 * and adaptive multi-frame videos (`4..16` even frames via sync-first `OPTION_CLOSEST_SYNC`
 * with exact `OPTION_CLOSEST` fallback only on duplicate-keyframe slots) into bounded base64
 * JPEG data URIs matching Harmony's native C `http_server.c` multimodal parser.
 */
object MediaEncoder {

    private const val CAMERA_CAPTURE_DIR = "camera_captures"
    private const val STALE_CAPTURE_AGE_MS = 10L * 60L * 1000L

    const val MIN_VIDEO_FRAMES: Int = 4
    const val MAX_VIDEO_FRAMES: Int = 16
    const val VIDEO_FRAMES_FAST: Int = 8
    const val VIDEO_FRAMES_BALANCED: Int = 12
    const val VIDEO_FRAMES_DETAILED: Int = 16

    const val FRAME_EXTRACT_PRIMARY_OPTION: Int = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
    const val FRAME_EXTRACT_FALLBACK_OPTION: Int = MediaMetadataRetriever.OPTION_CLOSEST

    /**
     * Creates a scoped cache file inside `<cacheDir>/camera_captures/` for
     * `ActivityResultContracts.TakePicture()` via `FileProvider` (zero CAMERA permission)
     * and opportunistically prunes any stale temp captures older than 10 minutes.
     */
    fun createTempCameraFile(context: Context, nowMs: Long = System.currentTimeMillis()): File {
        val dir = File(context.cacheDir, CAMERA_CAPTURE_DIR).apply { mkdirs() }
        pruneStaleCameraFiles(dir, nowMs)
        return File(dir, "snap_$nowMs.jpg")
    }

    fun pruneStaleCameraFiles(dir: File, nowMs: Long = System.currentTimeMillis()): Int {
        if (!dir.isDirectory) return 0
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (nowMs - f.lastModified()) > STALE_CAPTURE_AGE_MS) {
                if (f.delete()) removed++
            }
        }
        return removed
    }

    fun readExifOrientationFromUri(context: Context, uri: Uri): Int =
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

    fun readExifOrientationFromFile(file: File): Int {
        if (!file.isFile || file.length() < 12L) return ExifInterface.ORIENTATION_NORMAL
        return runCatching {
            ExifInterface(file).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    }

    fun readExifOrientationFromBytes(bytes: ByteArray): Int {
        if (bytes.size < 12) return ExifInterface.ORIENTATION_NORMAL
        return runCatching {
            ByteArrayInputStream(bytes).use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
    }

    /**
     * Pure-JVM helper computing post-EXIF-transpose `(width, height)` across all 8 EXIF
     * orientation tags (`90°`/`270°`/transpose/transverse swap dimensions).
     */
    fun computeOrientedDimensions(width: Int, height: Int, orientation: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return width to height
        return when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_TRANSVERSE,
            -> height to width
            else -> width to height
        }
    }

    /**
     * Two-pass bounded bitmap decode from [uri] with full `ExifInterface` orientation transpose
     * (reusing [readExifOrientationFromUri] + [applyExifOrientation]) for OCR and camera scans.
     * Caller owns recycling the returned [Bitmap].
     */
    suspend fun decodeAndOrientBitmapFromUri(
        context: Context,
        uri: Uri,
        maxDim: Int = 2048,
    ): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val cr = context.contentResolver
            val orientation = readExifOrientationFromUri(context, uri)
            val decoded = decodeTwoPassFromStream(
                openStream = { cr.openInputStream(uri) },
                readBounds = { stream ->
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeStream(stream, null, bounds)
                    bounds.outWidth to bounds.outHeight
                },
                maxDim = maxDim,
                decodeWithSampleSize = { stream, sampleSize ->
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    BitmapFactory.decodeStream(stream, null, opts)
                },
            ).getOrNull() ?: return@withContext null
            val oriented = applyExifOrientation(decoded, orientation)
            if (oriented !== decoded && !decoded.isRecycled) {
                decoded.recycle()
            }
            oriented
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun encodeImageUri(context: Context, uri: Uri, maxDim: Int = 1024): Result<MediaAttachment> =
        withContext(Dispatchers.IO) {
            try {
                val cr = context.contentResolver
                val orientation = readExifOrientationFromUri(context, uri)

                val decoded = decodeTwoPassFromStream(
                    openStream = { cr.openInputStream(uri) },
                    readBounds = { stream ->
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeStream(stream, null, bounds)
                        bounds.outWidth to bounds.outHeight
                    },
                    maxDim = maxDim,
                    decodeWithSampleSize = { stream, sampleSize ->
                        val decodeOpts = BitmapFactory.Options().apply {
                            inSampleSize = sampleSize
                        }
                        BitmapFactory.decodeStream(stream, null, decodeOpts)
                    },
                ).getOrElse { return@withContext Result.failure(it) }

                encodeDecodedBitmap(decoded, orientation = orientation, label = "Photo", maxDim = maxDim, quality = 86)
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    /**
     * Encodes a full-resolution camera capture written by `TakePicture()`, streaming directly
     * from disk via `BitmapFactory.decodeFile` with `inSampleSize` (zero full-file `readBytes()`
     * peak), applying EXIF auto-rotation and crisp scaling up to `maxDim`, then deleting the
     * temporary file from cache (`0 B` storage leak).
     */
    suspend fun encodeCameraFile(
        context: Context,
        file: File,
        maxDim: Int = 1024,
    ): Result<MediaAttachment> = withContext(Dispatchers.IO) {
        try {
            if (!file.isFile || file.length() <= 0L) {
                return@withContext Result.failure(IllegalStateException("Camera photo was empty"))
            }
            val orientation = runCatching {
                ExifInterface(file.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return@withContext Result.failure(IllegalStateException("Unsupported camera image format"))
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = computeSubsampleFactor(bounds.outWidth, bounds.outHeight, maxDim)
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
                ?: return@withContext Result.failure(IllegalStateException("Unsupported camera image format"))

            encodeDecodedBitmap(decoded, orientation = orientation, label = "Photo", maxDim = maxDim, quality = 88)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            runCatching { if (file.exists()) file.delete() }
            runCatching { pruneStaleCameraFiles(File(context.cacheDir, CAMERA_CAPTURE_DIR)) }
        }
    }

    /**
     * Computes an adaptive even-count temporal sampling plan (`4..16` frames -> `grid_t = 2..8`)
     * tailored to clip duration and [VisionPreset] (`FAST=8`, `BALANCED=12`, `DETAILED=16`, with
     * short clips `< 2s` cleanly clamped to `4..8` even frames) and exact midpoint timestamps so
     * effective `fps = frameCount / durationSec` aligns `Q4V1` `<t seconds>` tokens with wall-clock time.
     */
    fun computeAdaptiveVideoSamplingPlan(
        durationMs: Long,
        preset: VisionPreset = VisionPreset.BALANCED,
    ): VideoSamplingPlan {
        val safeDurMs = durationMs.coerceIn(500L, AdaptiveVideoKeyframeSelector.MAX_SAFE_DURATION_MS)
        val presetTarget = when (preset) {
            VisionPreset.FAST -> VIDEO_FRAMES_FAST
            VisionPreset.BALANCED -> VIDEO_FRAMES_BALANCED
            VisionPreset.DETAILED -> VIDEO_FRAMES_DETAILED
        }
        val rawFrames = when {
            safeDurMs < 1_000L -> MIN_VIDEO_FRAMES
            safeDurMs < 1_500L -> minOf(presetTarget, 6)
            safeDurMs < 2_000L -> minOf(presetTarget, 8)
            else -> presetTarget
        }
        val evenFrames = ((rawFrames / 2) * 2).coerceIn(MIN_VIDEO_FRAMES, MAX_VIDEO_FRAMES)
        val durUs = AdaptiveVideoKeyframeSelector.safeDurationMsToUs(safeDurMs)
        val timestampsUs = List(evenFrames) { idx ->
            val frac = (idx + 0.5) / evenFrames.toDouble()
            (durUs.toDouble() * frac).toLong().coerceIn(0L, durUs)
        }
        val effectiveFps = computeEffectiveVideoFps(evenFrames, safeDurMs)
        return VideoSamplingPlan(
            frameCount = evenFrames,
            durationMs = safeDurMs,
            timestampsUs = timestampsUs,
            effectiveFps = effectiveFps,
            temporalGridT = evenFrames / 2,
        )
    }

    /**
     * Computes true effective `fps = extractedFrameCount / durationSec` (bounded safely to
     * `0.001..30.0` so both short 16-frame clips up to 8+ fps and long 10+ minute videos keep
     * accurate wall-clock midpoint timestamps `<t seconds>` without desync).
     */
    fun computeEffectiveVideoFps(extractedFrameCount: Int, durationMs: Long): Double {
        val count = extractedFrameCount.coerceAtLeast(1).toDouble()
        val durationSec = durationMs.coerceAtLeast(500L).toDouble() / 1_000.0
        return (count / durationSec).coerceIn(0.001, 30.0)
    }

    /**
     * Guarantees an even frame count (`>= 2`) matching `Q4V1`'s `TEMPORAL_PATCH_SIZE = 2` contract
     * even when individual timestamps fail to decode (`#135`).
     */
    internal fun normalizeEvenVideoFrames(frames: List<String>): List<String> = when {
        frames.isEmpty() -> emptyList()
        frames.size == 1 -> listOf(frames[0], frames[0])
        frames.size % 2 == 1 -> frames.dropLast(1)
        else -> frames
    }

    /**
     * Extracts a frame at [timeUs] using [MediaMetadataRetriever.OPTION_CLOSEST_SYNC] FIRST
     * (`4.3–6.3×` faster on 1080p/4K MP4s), falling back to [MediaMetadataRetriever.OPTION_CLOSEST]
     * ONLY when:
     *  1. `OPTION_CLOSEST_SYNC` returns `null`, OR
     *  2. The decoded sync keyframe collapses onto the exact same frame as the previous extracted
     *     slot (`isDuplicateOfPrevious(frame) == true`, e.g. short clips whose GOP exceeds step).
     * If both scaled options fail, attempts unscaled fallback (`option == null`) once without
     * repeating the failed scaled `OPTION_CLOSEST_SYNC` call.
     */
    internal fun <T> extractFrameWithClosestFallback(
        timeUs: Long,
        isDuplicateOfPrevious: (T) -> Boolean = { false },
        releaseDiscarded: (T) -> Unit = {},
        decodeAt: (timeUs: Long, option: Int?) -> T?,
    ): T? {
        val syncFrame = decodeAt(timeUs, FRAME_EXTRACT_PRIMARY_OPTION)
        if (syncFrame != null) {
            if (!isDuplicateOfPrevious(syncFrame)) {
                return syncFrame
            }
            val exactFrame = decodeAt(timeUs, FRAME_EXTRACT_FALLBACK_OPTION)
            if (exactFrame != null) {
                if (exactFrame !== syncFrame) releaseDiscarded(syncFrame)
                return exactFrame
            }
            return syncFrame
        }
        return decodeAt(timeUs, FRAME_EXTRACT_FALLBACK_OPTION)
            ?: decodeAt(timeUs, null)
    }

    /**
     * Computes a fast deterministic 64-bit FNV-1a perceptual pixel fingerprint over an 8×8 grid
     * of pixels + dimensions so identical keyframe collisions are detected in `< 0.01 ms`.
     */
    internal fun computeFrameFingerprintFromSamples(width: Int, height: Int, samples: IntArray): Long {
        var h = -3750763034362895579L // FNV-1a 64-bit offset basis
        fun mix(v: Int) {
            h = (h xor (v.toLong() and 0xFFFFFFFFL)) * 1099511628211L
        }
        mix(width)
        mix(height)
        for (px in samples) {
            // Quantize low 3 bits per RGB channel to ignore minor YUV->RGB dither while catching true motion
            val q = px and 0xFFF8F8F8.toInt()
            mix(q)
        }
        return h
    }

    internal fun computeFrameFingerprintFromDimensions(
        width: Int,
        height: Int,
        pixelAt: (x: Int, y: Int) -> Int,
    ): Long {
        if (width <= 0 || height <= 0) {
            return computeFrameFingerprintFromSamples(0, 0, IntArray(0))
        }
        val grid = 8
        val samples = IntArray(grid * grid)
        var idx = 0
        for (gy in 0 until grid) {
            val y = ((gy + 0.5) * height / grid).toInt().coerceIn(0, height - 1)
            for (gx in 0 until grid) {
                val x = ((gx + 0.5) * width / grid).toInt().coerceIn(0, width - 1)
                samples[idx++] = pixelAt(x, y)
            }
        }
        return computeFrameFingerprintFromSamples(width, height, samples)
    }

    private fun computeBitmapFingerprint(bmp: Bitmap): Long {
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) {
            return computeFrameFingerprintFromSamples(0, 0, IntArray(0))
        }
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            bmp.config == Bitmap.Config.HARDWARE
        val readable = if (isHardware) {
            bmp.copy(Bitmap.Config.ARGB_8888, false)
                ?: return computeFrameFingerprintFromSamples(0, 0, IntArray(0))
        } else {
            bmp
        }
        return try {
            computeFrameFingerprintFromDimensions(readable.width, readable.height) { x, y ->
                readable.getPixel(x, y)
            }
        } finally {
            if (readable !== bmp && !readable.isRecycled) {
                readable.recycle()
            }
        }
    }

    internal data class FinalizedVideoOutput(
        val kind: MediaAttachment.Kind,
        val label: String,
        val dataUris: List<String>,
        val fps: Double,
        val frameTimestampsMs: List<Long> = emptyList(),
        val durationMs: Long = 0L,
    )

    /**
     * Finalizes extracted frames cleanly:
     * - On corrupt/truncated faststart clips where `< plannedFrames / 2` decoded AND all decoded
     *   frames collapse to a single unique frame, deduplicates cleanly into a 1-frame still
     *   [MediaAttachment.Kind.IMAGE] snapshot instead of duplicating identical copies into a bogus
     *   2-frame video.
     * - On healthy multi-frame clips, enforces `Q4V1` even-frame parity (`TEMPORAL_PATCH_SIZE = 2`)
     *   while keeping [frameTimestampsMs] 1:1 aligned with [dataUris].
     */
    internal fun finalizeExtractedVideoFrames(
        frames: List<String>,
        fingerprints: List<Long>,
        plannedFrameCount: Int,
        durationMs: Long,
        timestampsMs: List<Long> = emptyList(),
    ): FinalizedVideoOutput? {
        if (frames.isEmpty()) return null
        val safeDurMs = durationMs.coerceAtLeast(0L)
        val uniqueCount = if (fingerprints.size == frames.size) {
            fingerprints.toSet().size
        } else {
            frames.toSet().size
        }
        val minHealthyFrames = (plannedFrameCount / 2).coerceAtLeast(2)
        if (frames.size == 1 || (frames.size < minHealthyFrames && uniqueCount <= 1)) {
            return FinalizedVideoOutput(
                kind = MediaAttachment.Kind.IMAGE,
                label = "Video snapshot (1f)",
                dataUris = listOf(frames.first()),
                fps = 1.0,
                frameTimestampsMs = timestampsMs.take(1),
                durationMs = safeDurMs,
            )
        }
        val evenUris = normalizeEvenVideoFrames(frames)
        if (evenUris.isEmpty()) return null
        val alignedTimestampsMs = when {
            timestampsMs.isEmpty() -> emptyList()
            timestampsMs.size == frames.size && frames.size % 2 == 1 -> timestampsMs.dropLast(1)
            timestampsMs.size >= evenUris.size -> timestampsMs.take(evenUris.size)
            else -> timestampsMs
        }
        val fps = computeEffectiveVideoFps(evenUris.size, durationMs)
        return FinalizedVideoOutput(
            kind = MediaAttachment.Kind.VIDEO,
            label = "Video (${evenUris.size}f)",
            dataUris = evenUris,
            fps = fps,
            frameTimestampsMs = alignedTimestampsMs,
            durationMs = safeDurMs,
        )
    }

    /**
     * Resolves Stage-2 extraction timestamps cleanly:
     * - When Stage-1 `OPTION_CLOSEST_SYNC` thumbnails collapse onto a single unique IDR frame
     *   (`uniqueSyncCount < 2`, common on single-IDR / long-GOP screen recordings & Reels), falls
     *   back to uniform [plan.timestampsUs] so Stage-2 `OPTION_CLOSEST` fallback extracts all
     *   planned `8/12/16` distinct frames instead of slashing to 4 frames.
     * - Otherwise runs [AdaptiveVideoKeyframeSelector.selectKeyframes] over the oversampled sync
     *   candidates to capture brief scene cuts and drop static near-duplicates.
     */
    internal fun resolveAdaptiveTargetTimestampsUs(
        candidates: List<CandidateVideoFrame>,
        plan: VideoSamplingPlan,
    ): List<Long> {
        val uniqueSyncCount = candidates
            .asSequence()
            .map { it.signature.fingerprint64 }
            .distinct()
            .take(2)
            .count()
        if (candidates.size < 2 || uniqueSyncCount < 2) {
            return plan.timestampsUs
        }
        return AdaptiveVideoKeyframeSelector.selectKeyframes(
            candidates = candidates,
            targetCount = plan.frameCount,
            durationMs = plan.durationMs,
        ).selected.map { it.timestampUs }
    }

    /**
     * Pure JVM-testable multi-slot sequence extractor tracking EVERY previously seen frame
     * fingerprint (`seenFingerprints` set, NOT just the immediately preceding frame!) so 3+
     * timestamps inside the same GOP never ping-pong back to a stale IDR keyframe on slots 2, 4...
     */
    internal fun <T> extractFrameSequenceWithSeenDedup(
        timestampsUs: List<Long>,
        fingerprintOf: (T) -> Long,
        releaseDiscarded: (T) -> Unit = {},
        decodeAt: (timeUs: Long, option: Int?) -> T?,
    ): List<Pair<Long, T>> {
        val seenFingerprints = HashSet<Long>(timestampsUs.size * 2)
        val out = ArrayList<Pair<Long, T>>(timestampsUs.size)
        var consecutiveMisses = 0
        for (timeUs in timestampsUs) {
            val frame = extractFrameWithClosestFallback(
                timeUs = timeUs,
                isDuplicateOfPrevious = { candidate ->
                    fingerprintOf(candidate) in seenFingerprints
                },
                releaseDiscarded = releaseDiscarded,
                decodeAt = decodeAt,
            )
            if (frame != null) {
                consecutiveMisses = 0
                seenFingerprints += fingerprintOf(frame)
                out += (timeUs to frame)
            } else {
                consecutiveMisses++
                if ((out.isEmpty() && consecutiveMisses >= 3) || consecutiveMisses >= 4) {
                    break
                }
            }
        }
        return out
    }

    /**
     * Pure-JVM-testable audio-visual + streaming-speech timeline resolver closing `[P2]`:
     * - When [enableAudioVisualAnalysis] and [isNativeAvReady] are `true`, attempts the full
     *   `AudioVisualVideoAnalyzer` pipeline (`CED-Tiny` + `CAM++` + `YuNet` + `LR-ASD` + optional
     *   offline `Cohere 2.0` speech transcription).
     * - If that returns `null`/blank (for example, `withExtractedTempWav` returns `null` because
     *   `cacheDir` is full, or native diarization fails) OR throws a non-cancellation error, falls
     *   back cleanly to zero-disk streaming [VideoAudioTrackTranscriber] whenever
     *   [hasSpeechTranscriber] is `true`.
     * - Always propagates [CancellationException] immediately without swallowing or running fallback.
     */
    internal suspend fun resolveVideoAudioTimeline(
        enableAudioVisualAnalysis: Boolean,
        isNativeAvReady: () -> Boolean,
        hasSpeechTranscriber: Boolean,
        runAudioVisualAnalysis: suspend () -> String?,
        runStreamingSpeechFallback: suspend () -> String?,
    ): String? {
        currentCoroutineContext().ensureActive()
        if (enableAudioVisualAnalysis && isNativeAvReady()) {
            val avBlock = try {
                runAudioVisualAnalysis()?.trim()?.takeIf { it.isNotEmpty() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            if (avBlock != null) {
                return avBlock
            }
        }
        if (!hasSpeechTranscriber) return null
        currentCoroutineContext().ensureActive()
        return try {
            runStreamingSpeechFallback()?.trim()?.takeIf { it.isNotEmpty() }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Analyzes a video [Uri] strictly on [Dispatchers.IO] to produce a grounded
     * `[Audio-visual timeline]` (`CED-Tiny` + `CAM++` + `YuNet` + `LR-ASD` + offline `Cohere 2.0`
     * speech transcription), falling back cleanly to zero-disk streaming
     * [VideoAudioTrackTranscriber.transcribeVideoUri] if the native AV pipeline is unavailable,
     * not downloaded, fails, or returns `null` (e.g., `withExtractedTempWav` returns `null` when
     * `cacheDir` is full).
     */
    suspend fun analyzeVideoUri(
        context: Context,
        uri: Uri,
        audioModelsDir: File = AudioModelCatalog.audioModelsDir(context),
        audioTranscriber: (suspend (FloatArray, Int) -> String?)? = null,
        enableAudioVisualAnalysis: Boolean = true,
        audioVisualAnalyzer: AudioVisualVideoAnalyzer = AudioVisualVideoAnalyzer,
        isIncognito: Boolean = false,
    ): String? = withContext(Dispatchers.IO) {
        resolveVideoAudioTimeline(
            enableAudioVisualAnalysis = enableAudioVisualAnalysis && !isIncognito,
            isNativeAvReady = { audioVisualAnalyzer.isNativePipelineReady(audioModelsDir) },
            hasSpeechTranscriber = audioTranscriber != null,
            runAudioVisualAnalysis = {
                audioVisualAnalyzer.analyzeVideoUri(
                    context = context,
                    uri = uri,
                    audioModelsDir = audioModelsDir,
                    speechTranscriber = audioTranscriber,
                    fallbackToStreamingSpeechOnWavFailure = false,
                    isIncognito = isIncognito,
                )?.formattedBlock
            },
            runStreamingSpeechFallback = {
                val transcriber = audioTranscriber ?: return@resolveVideoAudioTimeline null
                VideoAudioTrackTranscriber.transcribeVideoUri(
                    context = context,
                    uri = uri,
                    transcriber = transcriber,
                )?.formattedBlock
            },
        )
    }

    suspend fun encodeVideoFrames(
        context: Context,
        uri: Uri,
        preset: VisionPreset = VisionPreset.BALANCED,
        maxDim: Int = preset.maxDim,
        audioTranscriber: (suspend (FloatArray, Int) -> String?)? = null,
        enableAudioVisualAnalysis: Boolean = true,
        audioModelsDir: File = AudioModelCatalog.audioModelsDir(context),
        audioVisualAnalyzer: AudioVisualVideoAnalyzer = AudioVisualVideoAnalyzer,
        isIncognito: Boolean = false,
    ): Result<MediaAttachment> =
        withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                if (hasVideo != null && !hasVideo.equals("yes", ignoreCase = true)) {
                    return@withContext Result.failure(IllegalStateException("Selected file has no video track"))
                }
                val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.coerceIn(500L, AdaptiveVideoKeyframeSelector.MAX_SAFE_DURATION_MS)
                    ?: 4000L
                val safeMaxDim = maxDim.coerceIn(64, 2048)
                val plan = computeAdaptiveVideoSamplingPlan(durMs, preset)
                val jpegQuality = if (plan.frameCount >= 12) 78 else 80

                // Stage 1: Cheap 2.5x oversampled sync-thumbnail scan (96px, capped at 48 candidates)
                // to compute < 2 ms scene-change + coverage scores before full-res frame encoding.
                val candidateTimestampsUs = AdaptiveVideoKeyframeSelector.planCandidateTimestampsUs(
                    durationMs = plan.durationMs,
                    targetFrameCount = plan.frameCount,
                )
                val candidates = ArrayList<CandidateVideoFrame>(candidateTimestampsUs.size)
                var scanMisses = 0
                for ((idx, candTsUs) in candidateTimestampsUs.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val thumb = runCatching {
                        retriever.getScaledFrameAtTime(
                            candTsUs,
                            FRAME_EXTRACT_PRIMARY_OPTION,
                            AdaptiveVideoKeyframeSelector.THUMBNAIL_SCAN_MAX_DIM,
                            AdaptiveVideoKeyframeSelector.THUMBNAIL_SCAN_MAX_DIM,
                        )
                    }.getOrNull()
                    if (thumb != null) {
                        scanMisses = 0
                        val sig = try {
                            if (!thumb.isRecycled && thumb.width > 0 && thumb.height > 0) {
                                AdaptiveVideoKeyframeSelector.computeSignatureFromBitmap(thumb)
                            } else {
                                null
                            }
                        } finally {
                            runCatching { if (!thumb.isRecycled) thumb.recycle() }
                        }
                        if (sig != null) {
                            candidates += CandidateVideoFrame(
                                index = idx,
                                timestampUs = candTsUs,
                                signature = sig,
                            )
                        }
                    } else {
                        scanMisses++
                        if ((candidates.isEmpty() && scanMisses >= 4) || scanMisses >= 6) {
                            break
                        }
                    }
                }

                val selectedTimestampsUs = resolveAdaptiveTargetTimestampsUs(candidates, plan)

                // Stage 2: Extract ONLY the selected adaptive keyframes at full target resolution,
                // tracking ALL seen fingerprints to prevent intra-GOP IDR ping-pong duplicates.
                val uris = ArrayList<String>(selectedTimestampsUs.size)
                val fingerprints = ArrayList<Long>(selectedTimestampsUs.size)
                val extractedTimestampsMs = ArrayList<Long>(selectedTimestampsUs.size)
                val seenFingerprints = HashSet<Long>(selectedTimestampsUs.size * 2)
                var consecutiveMisses = 0
                for (timeUs in selectedTimestampsUs) {
                    currentCoroutineContext().ensureActive()
                    val bmp = extractFrameWithClosestFallback(
                        timeUs = timeUs,
                        isDuplicateOfPrevious = { candidate ->
                            computeBitmapFingerprint(candidate) in seenFingerprints
                        },
                        releaseDiscarded = { discarded ->
                            runCatching { if (!discarded.isRecycled) discarded.recycle() }
                        },
                    ) { ts, opt ->
                        if (opt != null) {
                            runCatching { retriever.getScaledFrameAtTime(ts, opt, safeMaxDim, safeMaxDim) }.getOrNull()
                        } else {
                            // Unscaled fallback only (never duplicates failed scaled OPTION_CLOSEST_SYNC call)
                            runCatching {
                                retriever.getFrameAtTime(ts, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            }.getOrNull()
                        }
                    }
                    if (bmp != null) {
                        var scaled: Bitmap? = null
                        try {
                            consecutiveMisses = 0
                            val fp = computeBitmapFingerprint(bmp)
                            seenFingerprints += fp
                            scaled = scaleBitmap(bmp, safeMaxDim)
                            uris += bitmapToJpegDataUri(scaled, quality = jpegQuality)
                            fingerprints += fp
                            extractedTimestampsMs += ((timeUs.coerceAtLeast(0L) + 500L) / 1_000L)
                        } finally {
                            val s = scaled
                            if (s != null && s !== bmp && !s.isRecycled) s.recycle()
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    } else {
                        consecutiveMisses++
                        if ((uris.isEmpty() && consecutiveMisses >= 3) || consecutiveMisses >= 4) {
                            break
                        }
                    }
                }
                val finalized = finalizeExtractedVideoFrames(
                    frames = uris,
                    fingerprints = fingerprints,
                    plannedFrameCount = selectedTimestampsUs.size,
                    durationMs = plan.durationMs,
                    timestampsMs = extractedTimestampsMs,
                ) ?: return@withContext Result.failure(IllegalStateException("Could not extract video frames"))

                val audioTranscript = if (finalized.kind == MediaAttachment.Kind.VIDEO) {
                    analyzeVideoUri(
                        context = context,
                        uri = uri,
                        audioModelsDir = audioModelsDir,
                        audioTranscriber = audioTranscriber,
                        enableAudioVisualAnalysis = enableAudioVisualAnalysis,
                        audioVisualAnalyzer = audioVisualAnalyzer,
                        isIncognito = isIncognito,
                    )
                } else {
                    null
                }

                Result.success(
                    MediaAttachment(
                        kind = finalized.kind,
                        label = finalized.label,
                        dataUris = finalized.dataUris,
                        fps = finalized.fps,
                        frameTimestampsMs = finalized.frameTimestampsMs,
                        durationMs = finalized.durationMs,
                        audioTranscript = audioTranscript,
                        sourceUri = if (finalized.kind == MediaAttachment.Kind.VIDEO) uri.toString() else "",
                    ),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                runCatching { retriever.release() }
            }
        }

    suspend fun encodeVideo4Frames(
        context: Context,
        uri: Uri,
        maxDim: Int = 768,
        preset: VisionPreset = VisionPreset.BALANCED,
    ): Result<MediaAttachment> = encodeVideoFrames(context, uri, preset = preset, maxDim = maxDim)

    suspend fun encodeBitmap(bitmap: Bitmap, label: String = "Photo", maxDim: Int = 1024): Result<MediaAttachment> =
        withContext(Dispatchers.IO) {
            var scaled: Bitmap? = null
            try {
                val prepared = scaleBitmap(bitmap, maxDim)
                scaled = prepared
                val uriStr = bitmapToJpegDataUri(prepared, quality = 86)
                Result.success(
                    MediaAttachment(
                        kind = MediaAttachment.Kind.IMAGE,
                        label = label,
                        dataUris = listOf(uriStr),
                    ),
                )
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                val s = scaled
                if (s != null && s !== bitmap && !s.isRecycled) {
                    s.recycle()
                }
            }
        }

    fun decodeDataUriThumbnail(dataUri: String, maxThumbDim: Int = 256): Bitmap? {
        return try {
            val comma = dataUri.indexOf(',')
            if (comma <= 0) return null
            val bytes = Base64.decode(dataUri.substring(comma + 1), Base64.DEFAULT)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
            val safeMaxThumb = maxThumbDim.coerceAtLeast(1)
            var sample = 1
            while (longest / (sample * 2) >= safeMaxThumb) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Pure JVM-testable two-pass stream image decoder:
     * 1. Opens the stream, inspects bounds (`inJustDecodeBounds = true` returns `null` by Android
     *    contract while populating `outWidth`/`outHeight`), closes the bounds stream, and validates
     *    positive dimensions.
     * 2. Re-opens a fresh stream with computed `inSampleSize`, decodes, and closes it cleanly.
     */
    internal fun <S : Closeable, B> decodeTwoPassFromStream(
        openStream: () -> S?,
        readBounds: (S) -> Pair<Int, Int>,
        maxDim: Int,
        decodeWithSampleSize: (S, Int) -> B?,
    ): Result<B> {
        val boundsStream = openStream()
            ?: return Result.failure(IllegalStateException("Unable to read image"))
        val (outWidth, outHeight) = boundsStream.use { readBounds(it) }
        if (outWidth <= 0 || outHeight <= 0) {
            return Result.failure(IllegalStateException("Unsupported image format"))
        }
        val sampleSize = computeSubsampleFactor(outWidth, outHeight, maxDim)
        val decodeStream = openStream()
            ?: return Result.failure(IllegalStateException("Unable to read image"))
        val decoded = decodeStream.use { decodeWithSampleSize(it, sampleSize) }
            ?: return Result.failure(IllegalStateException("Unsupported image format"))
        return Result.success(decoded)
    }

    internal fun computeSubsampleFactor(outWidth: Int, outHeight: Int, maxDim: Int): Int {
        val safeMaxDim = maxDim.coerceAtLeast(1)
        val longest = maxOf(outWidth, outHeight).coerceAtLeast(1)
        var sample = 1
        while (longest / (sample * 2) >= safeMaxDim * 2) sample *= 2
        return sample
    }

    private fun encodeDecodedBitmap(
        decoded: Bitmap,
        orientation: Int,
        label: String,
        maxDim: Int,
        quality: Int,
    ): Result<MediaAttachment> {
        val oriented = applyExifOrientation(decoded, orientation)
        val scaled = scaleBitmap(oriented, maxDim)
        val uriStr = bitmapToJpegDataUri(scaled, quality = quality)
        if (scaled !== oriented) scaled.recycle()
        if (oriented !== decoded) oriented.recycle()
        decoded.recycle()
        return Result.success(
            MediaAttachment(
                kind = MediaAttachment.Kind.IMAGE,
                label = label,
                dataUris = listOf(uriStr),
            ),
        )
    }

    fun applyExifOrientation(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(270f)
                m.postScale(-1f, 1f)
            }
            else -> return src
        }
        return runCatching {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        }.getOrDefault(src)
    }

    private fun scaleBitmap(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longest = maxOf(w, h)
        if (longest <= maxDim || w <= 0 || h <= 0) return src
        val ratio = maxDim.toFloat() / longest.toFloat()
        val nw = (w * ratio).toInt().coerceAtLeast(1)
        val nh = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    private fun bitmapToJpegDataUri(bmp: Bitmap, quality: Int): String {
        val composited = com.harmony.qwen4.ocr.AlphaWhiteCompositor.compositeBitmapOnWhiteIfAlpha(bmp)
        return try {
            val baos = ByteArrayOutputStream()
            composited.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            "data:image/jpeg;base64,$b64"
        } finally {
            if (composited !== bmp && !composited.isRecycled) {
                composited.recycle()
            }
        }
    }
}
