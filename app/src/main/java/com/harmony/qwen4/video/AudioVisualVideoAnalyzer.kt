// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.video

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.InstalledAvVideoPackStatus
import com.harmony.qwen4.service.AvVideoBurstAttribution
import com.harmony.qwen4.service.AvVideoDiarizeResult
import com.harmony.qwen4.service.AvVideoDiarizeTurn
import com.harmony.qwen4.service.AvVideoEventSpan
import com.harmony.qwen4.service.HarmonyAvVideoBackend
import com.harmony.qwen4.service.HarmonyAvVideoNative
import com.harmony.qwen4.service.HarmonyAvVideoSession
import com.harmony.qwen4.service.NativeHarmonyAvVideoBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Execution mode actually used by [AudioVisualVideoAnalyzer] for a video clip.
 */
enum class AvVideoAnalysisMode {
    /** Full native `CED-Tiny` + `CAM++` + `FaceDetector-small` + `LR-ASD` (+ optional offline `Cohere 2.0` ASR). */
    FULL_AUDIO_VISUAL,
    /** Native `CAM++` (+ optional `CED-Tiny`) diarization & soundscape without visual burst binding. */
    AUDIO_DIARIZATION_ONLY,
    /** Graceful degradation to pure [VideoAudioTrackTranscriber] speech transcript (`0` crashes). */
    FALLBACK_SPEECH_ONLY,
}

/**
 * Tunable configuration for v4.1 Audio-Visual Video Analysis (`0` hardcoded device assumptions).
 */
data class AvVideoAnalysisConfig(
    val maxSpeakers: Int = HarmonyAvVideoNative.DEFAULT_MAX_SPEAKERS,
    val nThreads: Int = HarmonyAvVideoNative.DEFAULT_THREADS,
    val maxVisualBursts: Int = AudioVisualVideoAnalyzer.DEFAULT_MAX_VISUAL_BURSTS,
    val burstDurationMs: Long = AudioVisualVideoAnalyzer.DEFAULT_BURST_DURATION_MS,
    val burstFps: Int = AudioVisualVideoAnalyzer.DEFAULT_BURST_FPS,
    val burstWidth: Int = AudioVisualVideoAnalyzer.DEFAULT_BURST_WIDTH,
    val burstHeight: Int = AudioVisualVideoAnalyzer.DEFAULT_BURST_HEIGHT,
    val maxDurationSec: Int = VideoAudioTrackTranscriber.DEFAULT_MAX_DURATION_SEC,
    val maxOutputChars: Int = VideoAudioTrackTranscriber.MAX_TRANSCRIPT_CHARS,
)

/**
 * Cluster-anchored `1.0 s` micro-burst window selected around a speaker cluster's cleanest turn.
 */
data class VisualBurstRequest(
    val speakerId: Int,
    val startMs: Long,
    val durationMs: Long = AudioVisualVideoAnalyzer.DEFAULT_BURST_DURATION_MS,
    val targetFps: Int = AudioVisualVideoAnalyzer.DEFAULT_BURST_FPS,
    val targetWidth: Int = AudioVisualVideoAnalyzer.DEFAULT_BURST_WIDTH,
    val targetHeight: Int = AudioVisualVideoAnalyzer.DEFAULT_BURST_HEIGHT,
) {
    val frameCount: Int
        get() = ((durationMs.coerceAtLeast(200L) * targetFps.coerceIn(1, 60)) / 1_000L).toInt().coerceAtLeast(1)
}

/**
 * Packed `8`-bit interleaved RGB or BGR frame sequence `[nFrames, height, width, channels]` ready
 * for `HarmonyAvVideoNative.nativeAttributeBurstJson`.
 */
class SampledRgbBurst(
    val framesBytes: ByteArray,
    val nFrames: Int,
    val width: Int,
    val height: Int,
    val channels: Int = 3,
    val isBgr: Boolean = false,
)

/**
 * Injectable video burst sampler enabling 100% pure-JVM unit tests alongside Android's
 * `MediaMetadataRetriever` burst extractor.
 */
fun interface AvVideoBurstFrameExtractor {
    suspend fun extractBurst(request: VisualBurstRequest): SampledRgbBurst?
}

/**
 * Single grounded speaker turn fusing `CAM++` speaker cluster, fail-closed `FaceDetector-small + LR-ASD`
 * visual attribution (`left`/`right`/`center` only when confidence passes), SNR-gated prosody,
 * `CED-Tiny` allowlisted soundscape tags, and offline `Cohere 2.0` speech text.
 */
data class GroundedAvTurn(
    val startMs: Long,
    val endMs: Long,
    val speakerId: Int,
    val visualPosition: String? = null,
    val visualXPct: Int = -1,
    val prosodyCue: String? = null,
    val eventTags: List<String> = emptyList(),
    val speechText: String = "",
)

/**
 * Final grounded audio-visual timeline attached alongside visual keyframes for `Qwen4` multimodal prompts.
 */
data class AvVideoAnalysisResult(
    val mode: AvVideoAnalysisMode,
    val formattedBlock: String,
    val nSpeakers: Int,
    val turns: List<GroundedAvTurn>,
    val soundscapeEvents: List<AvVideoEventSpan>,
    val burstAttributions: Map<Int, AvVideoBurstAttribution>,
    val totalDurationMs: Long,
    val truncatedByDurationCap: Boolean,
)

/**
 * Pure-Kotlin + JNI orchestrator for Harmony v4.1 Audio-Visual Video Understanding
 * (`libharmony_av_video_engine.so`, merged Engine PR `#261`, `14.394 MiB` `Q4AU v1` pack):
 *
 * - Runs `CED-Tiny` soundscape event tagging + Speech-VAD, `CAM++` spectral speaker diarization +
 *   SNR-gated prosody via `nativeAnalyzeWavJson`.
 * - Samples up to `2` cluster-anchored `1.0 s` (`25 fps`) RGB/BGR micro-bursts and invokes
 *   `FaceDetector-small + LR-ASD` via `nativeAttributeBurstJson` with strict fail-closed abstention.
 * - Fuses speaker clusters, visual `left`/`right` attribution, SNR-gated prosody cues, soundscape
 *   tags (`[Music]`, `[Clapping]`, `[Siren]`, `[Laughter]`, etc.), and `VideoAudioTrackTranscriber`'s
 *   offline `Cohere 2.0` speech text into crisp grounded lines:
 *   `[00:02–00:07] Speaker 1 (left): "..." [Music]`.
 * - Degrades cleanly to pure [VideoAudioTrackTranscriber] speech transcript with `0` crashes,
 *   `0` hardcodes, `0 MB` idle native RAM (session closed unconditionally in `use`), and `0`
 *   blocking UI-thread calls whenever `libharmony_av_video_engine.so` or the 4 `.q4aud` files are
 *   absent on disk.
 */
object AudioVisualVideoAnalyzer {

    const val DEFAULT_MAX_VISUAL_BURSTS: Int = 2
    const val DEFAULT_BURST_DURATION_MS: Long = 1_000L
    const val DEFAULT_BURST_FPS: Int = 25
    const val DEFAULT_BURST_WIDTH: Int = 640
    const val DEFAULT_BURST_HEIGHT: Int = 360
    const val HEADER_AUDIO_VISUAL: String = "[Audio-visual timeline]"

    private val GENERIC_SPEECH_EVENT_LABELS: Set<String> = setOf("speech")

    /**
     * Fast non-blocking readiness check confirming both `libharmony_av_video_engine.so` and the
     * minimum verified `.q4aud` pack (`CAM++`) are present on disk.
     */
    fun isNativePipelineReady(
        audioModelsDir: File,
        backend: HarmonyAvVideoBackend = NativeHarmonyAvVideoBackend,
    ): Boolean = backend.isAvailable &&
        AudioModelCatalog.inspectInstalledAvVideoPack(audioModelsDir).isDiarizationReady

    /**
     * Pure-JVM planner selecting up to [AvVideoAnalysisConfig.maxVisualBursts] (`2`) cluster-anchored
     * `1.0 s` micro-bursts centered on each discovered speaker's longest clean turn (matching
     * `q4_av_video_cli.c` cluster-anchored burst strategy).
     */
    fun planClusterAnchoredBursts(
        turns: List<AvVideoDiarizeTurn>,
        totalDurationMs: Long,
        config: AvVideoAnalysisConfig = AvVideoAnalysisConfig(),
    ): List<VisualBurstRequest> {
        val maxBursts = config.maxVisualBursts.coerceIn(0, 8)
        if (maxBursts == 0 || turns.isEmpty()) return emptyList()
        val burstDurMs = config.burstDurationMs.coerceIn(200L, 4_000L)
        val effectiveTotalMs = max(totalDurationMs, turns.maxOf { it.endMs })

        // Chronological unique speaker IDs in order of first appearance
        val speakerOrder = LinkedHashSet<Int>()
        for (t in turns.sortedBy { it.startMs }) {
            if (t.speakerId > 0) speakerOrder.add(t.speakerId)
            if (speakerOrder.size >= maxBursts) break
        }

        val requests = ArrayList<VisualBurstRequest>(speakerOrder.size)
        for (spkId in speakerOrder) {
            val bestTurn = turns
                .asSequence()
                .filter { it.speakerId == spkId && it.endMs > it.startMs }
                .sortedWith(
                    compareByDescending<AvVideoDiarizeTurn> { it.durationMs }
                        .thenByDescending { it.snrDb }
                        .thenBy { it.startMs },
                )
                .firstOrNull() ?: continue
            val midMs = bestTurn.startMs + (bestTurn.durationMs / 2L)
            val maxStartMs = (effectiveTotalMs - burstDurMs).coerceAtLeast(0L)
            val startMs = (midMs - (burstDurMs / 2L)).coerceIn(0L, maxStartMs)
            requests += VisualBurstRequest(
                speakerId = spkId,
                startMs = startMs,
                durationMs = burstDurMs,
                targetFps = config.burstFps.coerceIn(5, 30),
                targetWidth = config.burstWidth.coerceIn(64, HarmonyAvVideoNative.MAX_BURST_DIM),
                targetHeight = config.burstHeight.coerceIn(64, HarmonyAvVideoNative.MAX_BURST_DIM),
            )
        }
        return requests
    }

    /**
     * Resolves at most one fail-closed visual attribution per `speakerId`, keeping ONLY bursts
     * passing confidence & margin gates ([AvVideoBurstAttribution.isAttributed]) and preferring
     * the highest-margin burst per speaker (1:1 parity with `q4_av_bind_turns_with_bursts`).
     */
    fun resolveSpeakerVisualAttributions(
        bursts: List<AvVideoBurstAttribution>,
    ): Map<Int, AvVideoBurstAttribution> {
        val bestBySpeaker = LinkedHashMap<Int, AvVideoBurstAttribution>()
        for (b in bursts) {
            if (b.speakerId <= 0 || !b.isAttributed) continue
            val prev = bestBySpeaker[b.speakerId]
            if (prev == null || b.margin > prev.margin) {
                bestBySpeaker[b.speakerId] = b
            }
        }
        return bestBySpeaker
    }

    /**
     * Pure-JVM helper packing Android `ARGB_8888` pixel ints into tightly-packed 3-channel RGB
     * (`isBgr = false`) or BGR (`isBgr = true`) byte order expected by `nativeAttributeBurstJson`.
     */
    fun packArgbPixelsToRgbBytes(
        argbPixels: IntArray,
        dst: ByteArray,
        dstOffset: Int,
        isBgr: Boolean = false,
    ) {
        var outIdx = dstOffset
        for (argb in argbPixels) {
            val r = ((argb ushr 16) and 0xFF).toByte()
            val g = ((argb ushr 8) and 0xFF).toByte()
            val b = (argb and 0xFF).toByte()
            if (isBgr) {
                dst[outIdx++] = b
                dst[outIdx++] = g
                dst[outIdx++] = r
            } else {
                dst[outIdx++] = r
                dst[outIdx++] = g
                dst[outIdx++] = b
            }
        }
    }

    /**
     * Merges diarized turns, fail-closed visual left/right attributions, `CED-Tiny` soundscape
     * events, SNR-gated prosody cues, and offline `Cohere 2.0` speech segments into a crisp
     * grounded multimodal timeline block:
     * ```
     * [Audio-visual timeline]
     * [00:02–00:07] Speaker 1 (left): "Hello!" [Music]
     * [00:08–00:12] Speaker 2 (right): "Welcome back." [loud/animated]
     * [00:13–00:15] [Clapping]
     * ```
     */
    fun mergeAndFormatTimeline(
        diarize: AvVideoDiarizeResult,
        attributionsBySpeaker: Map<Int, AvVideoBurstAttribution>,
        speechSegments: List<VideoAudioTranscriptSegment>,
        totalDurationMs: Long = 0L,
        truncatedByDurationCap: Boolean = false,
        maxChars: Int = VideoAudioTrackTranscriber.MAX_TRANSCRIPT_CHARS,
    ): Pair<List<GroundedAvTurn>, String> {
        val sortedTurns = diarize.turns.sortedBy { it.startMs }
        val nonEmptySpeech = speechSegments.filter { it.text.isNotBlank() }

        // Assign each speech segment to its best-overlapping diarized turn (exact match or max overlap)
        val speechByTurnIdx = HashMap<Int, MutableList<String>>()
        if (sortedTurns.isNotEmpty() && nonEmptySpeech.isNotEmpty()) {
            for (seg in nonEmptySpeech) {
                var bestIdx = -1
                var bestOverlap = 0L
                val segMid = seg.startMs + ((seg.endMs - seg.startMs).coerceAtLeast(0L) / 2L)
                for ((idx, turn) in sortedTurns.withIndex()) {
                    if (turn.startMs == seg.startMs && turn.endMs == seg.endMs) {
                        bestIdx = idx
                        bestOverlap = Long.MAX_VALUE
                        break
                    }
                    val overlap = min(turn.endMs, seg.endMs) - max(turn.startMs, seg.startMs)
                    if (overlap > bestOverlap) {
                        bestOverlap = overlap
                        bestIdx = idx
                    } else if (bestOverlap == 0L && segMid in turn.startMs..turn.endMs) {
                        bestIdx = idx
                    }
                }
                if (bestIdx >= 0) {
                    speechByTurnIdx.getOrPut(bestIdx) { ArrayList() }.add(seg.text.trim())
                }
            }
        }

        // Collect clean non-speech CED-Tiny soundscape events
        val soundscapeEvents = diarize.events
            .filter { it.label.isNotBlank() && it.label.trim().lowercase(Locale.ROOT) !in GENERIC_SPEECH_EVENT_LABELS }
            .sortedBy { it.startMs }

        val groundedTurns = ArrayList<GroundedAvTurn>(sortedTurns.size)
        for ((idx, turn) in sortedTurns.withIndex()) {
            val attr = attributionsBySpeaker[turn.speakerId]?.takeIf { it.isAttributed }
            val mergedEvents = LinkedHashSet<String>()
            val seenLower = HashSet<String>()
            fun addEventLabel(raw: String) {
                val clean = raw.trim()
                val lower = clean.lowercase(Locale.ROOT)
                if (clean.isNotEmpty() && lower !in GENERIC_SPEECH_EVENT_LABELS && seenLower.add(lower)) {
                    mergedEvents.add(clean)
                }
            }
            for (lbl in turn.eventLabels) addEventLabel(lbl)
            for (ev in soundscapeEvents) {
                if (ev.endMs > turn.startMs && ev.startMs < turn.endMs) {
                    addEventLabel(ev.label)
                }
            }
            val joinedSpeech = speechByTurnIdx[idx]
                ?.joinToString(" ")
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                .orEmpty()
            groundedTurns += GroundedAvTurn(
                startMs = turn.startMs,
                endMs = turn.endMs,
                speakerId = turn.speakerId,
                visualPosition = attr?.effectivePosition,
                visualXPct = attr?.xPct ?: -1,
                prosodyCue = turn.effectiveProsodyCue,
                eventTags = mergedEvents.toList(),
                speechText = joinedSpeech,
            )
        }

        // Standalone non-speech soundscape spans that do not overlap any diarized turn
        val standaloneEvents = soundscapeEvents.filter { ev ->
            groundedTurns.none { t -> ev.endMs > t.startMs && ev.startMs < t.endMs }
        }

        if (groundedTurns.isEmpty() && standaloneEvents.isEmpty()) {
            return emptyList<GroundedAvTurn>() to ""
        }

        val maxEndMs = maxOf(
            totalDurationMs,
            groundedTurns.maxOfOrNull { it.endMs } ?: 0L,
            standaloneEvents.maxOfOrNull { it.endMs } ?: 0L,
        )
        val useHours = maxEndMs >= 3_600_000L
        val safeMaxChars = maxChars.coerceAtLeast(160)

        // Interleave grounded speech turns & standalone soundscape events strictly in chronological order
        data class TimelineEntry(val startMs: Long, val sortTie: Int, val line: String)
        val entries = ArrayList<TimelineEntry>(groundedTurns.size + standaloneEvents.size)

        for (t in groundedTurns) {
            val startLbl = VideoTimelineFormatter.formatTimestampMs(t.startMs, forceHours = useHours)
            val endLbl = VideoTimelineFormatter.formatTimestampMs(t.endMs, forceHours = useHours)
            val line = buildString {
                append('[')
                append(startLbl)
                append('–')
                append(endLbl)
                append("] Speaker ")
                append(t.speakerId)
                if (!t.visualPosition.isNullOrBlank()) {
                    append(" (")
                    append(t.visualPosition)
                    append(')')
                }
                if (t.speechText.isNotEmpty()) {
                    append(": \"")
                    append(t.speechText)
                    append('"')
                }
                if (!t.prosodyCue.isNullOrBlank()) {
                    append(" [")
                    append(t.prosodyCue)
                    append(']')
                }
                for (evTag in t.eventTags) {
                    append(" [")
                    append(evTag)
                    append(']')
                }
            }
            entries += TimelineEntry(startMs = t.startMs, sortTie = 0, line = line)
        }

        for (ev in standaloneEvents) {
            val startLbl = VideoTimelineFormatter.formatTimestampMs(ev.startMs, forceHours = useHours)
            val endLbl = VideoTimelineFormatter.formatTimestampMs(ev.endMs, forceHours = useHours)
            val cleanLabel = ev.label.trim()
            entries += TimelineEntry(
                startMs = ev.startMs,
                sortTie = 1,
                line = "[$startLbl–$endLbl] [$cleanLabel]",
            )
        }

        entries.sortWith(compareBy<TimelineEntry> { it.startMs }.thenBy { it.sortTie })

        val formatted = buildString {
            append(HEADER_AUDIO_VISUAL)
            var charTruncated = false
            for (entry in entries) {
                val candidate = "\n${entry.line}"
                if (length + candidate.length > safeMaxChars) {
                    val remaining = safeMaxChars - length - 2
                    if (remaining > 20) {
                        append(candidate.take(remaining).trimEnd())
                        append('…')
                    }
                    charTruncated = true
                    break
                }
                append(candidate)
            }
            if (truncatedByDurationCap && !charTruncated) {
                val capLbl = VideoTimelineFormatter.formatTimestampMs(totalDurationMs, forceHours = useHours)
                val note = "\n[Audio-visual timeline capped at $capLbl]"
                if (length + note.length <= safeMaxChars) {
                    append(note)
                }
            }
        }
        return groundedTurns to formatted
    }

    /**
     * Pure-JVM-testable core pipeline operating on an already-extracted `16 kHz` mono PCM16 WAV
     * file plus optional visual burst extractor and offline speech transcriber.
     *
     * Automatically degrades to pure [VideoAudioTrackTranscriber] speech transcript (`0` crashes)
     * whenever `libharmony_av_video_engine.so` or the `.q4aud` pack is missing/invalid or native
     * diarization fails.
     */
    suspend fun analyzeWav(
        wavFile: File,
        audioModelsDir: File,
        totalDurationMs: Long = 0L,
        truncatedByDurationCap: Boolean = false,
        config: AvVideoAnalysisConfig = AvVideoAnalysisConfig(),
        backend: HarmonyAvVideoBackend = NativeHarmonyAvVideoBackend,
        burstFrameExtractor: AvVideoBurstFrameExtractor? = null,
        speechTranscriber: (suspend (FloatArray, Int) -> String?)? = null,
        preTranscribedSegments: List<VideoAudioTranscriptSegment>? = null,
        packStatusOverride: InstalledAvVideoPackStatus? = null,
    ): AvVideoAnalysisResult? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (!wavFile.isFile || wavFile.length() < VideoAudioTrackTranscriber.WAV_HEADER_BYTES.toLong()) {
            return@withContext null
        }
        val wavHdr = VideoAudioTrackTranscriber.parseMonoPcm16WavHeader(wavFile)
        val effectiveDurMs = max(totalDurationMs, wavHdr?.durationMs ?: 0L)

        suspend fun buildFallbackSpeechResult(): AvVideoAnalysisResult? {
            if (!preTranscribedSegments.isNullOrEmpty()) {
                val formatted = VideoAudioTrackTranscriber.formatTranscriptBlock(
                    segments = preTranscribedSegments,
                    totalDurationMs = effectiveDurMs,
                    truncatedByDurationCap = truncatedByDurationCap,
                    maxChars = config.maxOutputChars,
                )
                if (formatted.isBlank()) return null
                return AvVideoAnalysisResult(
                    mode = AvVideoAnalysisMode.FALLBACK_SPEECH_ONLY,
                    formattedBlock = formatted,
                    nSpeakers = 0,
                    turns = emptyList(),
                    soundscapeEvents = emptyList(),
                    burstAttributions = emptyMap(),
                    totalDurationMs = effectiveDurMs,
                    truncatedByDurationCap = truncatedByDurationCap,
                )
            }
            val transcriber = speechTranscriber ?: return null
            val capEndMs = min(
                max(effectiveDurMs, 1_000L),
                config.maxDurationSec.coerceIn(5, 3_600).toLong() * 1_000L,
            )
            val fullFloatPcm = VideoAudioTrackTranscriber.readWavPcm16WindowFloat(
                wavFile = wavFile,
                startMs = 0L,
                endMs = capEndMs,
            )
            if (fullFloatPcm.isEmpty()) return null
            val speechRes = VideoAudioTrackTranscriber.transcribePcm16kMono(
                samples = fullFloatPcm,
                maxDurationSec = config.maxDurationSec,
                transcriber = transcriber,
            ) ?: return null
            return AvVideoAnalysisResult(
                mode = AvVideoAnalysisMode.FALLBACK_SPEECH_ONLY,
                formattedBlock = speechRes.formattedBlock,
                nSpeakers = 0,
                turns = emptyList(),
                soundscapeEvents = emptyList(),
                burstAttributions = emptyMap(),
                totalDurationMs = speechRes.totalAudioDurationMs,
                truncatedByDurationCap = truncatedByDurationCap || speechRes.truncatedByDurationCap,
            )
        }

        val packStatus = packStatusOverride ?: AudioModelCatalog.inspectInstalledAvVideoPack(audioModelsDir)
        if (!backend.isAvailable || !packStatus.isDiarizationReady) {
            return@withContext buildFallbackSpeechResult()
        }

        val session = HarmonyAvVideoSession.openOrNull(
            cedPath = packStatus.cedFile?.absolutePath,
            camppPath = packStatus.camppFile?.absolutePath,
            faceDetPath = if (packStatus.isVisualAttributionReady) packStatus.faceDetFile?.absolutePath else null,
            lrasdPath = if (packStatus.isVisualAttributionReady) packStatus.lrasdFile?.absolutePath else null,
            nThreads = config.nThreads,
            backend = backend,
        ) ?: return@withContext buildFallbackSpeechResult()

        try {
            currentCoroutineContext().ensureActive()
            val diarize = session.use { active ->
                val diag = active.analyzeWav(
                    wavPath = wavFile.absolutePath,
                    maxSpeakers = config.maxSpeakers,
                )
                if (!diag.ok) {
                    return@use null to emptyList<AvVideoBurstAttribution>()
                }

                val burstResults = ArrayList<AvVideoBurstAttribution>()
                if (packStatus.isVisualAttributionReady &&
                    burstFrameExtractor != null &&
                    diag.turns.isNotEmpty()
                ) {
                    val burstPlan = planClusterAnchoredBursts(
                        turns = diag.turns,
                        totalDurationMs = effectiveDurMs,
                        config = config,
                    )
                    for (req in burstPlan) {
                        currentCoroutineContext().ensureActive()
                        val sampled = try {
                            burstFrameExtractor.extractBurst(req)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            null
                        } ?: continue
                        val burstPcm16 = VideoAudioTrackTranscriber.readWavPcm16WindowShortArray(
                            wavFile = wavFile,
                            startMs = req.startMs,
                            endMs = req.startMs + req.durationMs,
                        )
                        if (burstPcm16.isEmpty()) continue
                        val sampleRate = wavHdr?.sampleRateHz ?: VideoAudioTrackTranscriber.TARGET_SAMPLE_RATE_HZ
                        val attr = active.attributeBurst(
                            framesBytes = sampled.framesBytes,
                            nFrames = sampled.nFrames,
                            width = sampled.width,
                            height = sampled.height,
                            channels = sampled.channels,
                            isBgr = sampled.isBgr,
                            pcm16 = burstPcm16,
                            sampleRate = sampleRate,
                            speakerId = req.speakerId,
                        )
                        burstResults += attr
                    }
                }
                diag to burstResults
            }

            val diarizeRes = diarize.first ?: return@withContext buildFallbackSpeechResult()
            val burstAttributions = resolveSpeakerVisualAttributions(diarize.second)

            val speechSegments = when {
                preTranscribedSegments != null -> preTranscribedSegments
                speechTranscriber != null && diarizeRes.turns.isNotEmpty() -> {
                    VideoAudioTrackTranscriber.transcribeWavTimeWindows(
                        wavFile = wavFile,
                        windowsMs = diarizeRes.turns.map { it.startMs to it.endMs },
                        transcriber = speechTranscriber,
                    )
                }
                else -> emptyList()
            }

            val (groundedTurns, formatted) = mergeAndFormatTimeline(
                diarize = diarizeRes,
                attributionsBySpeaker = burstAttributions,
                speechSegments = speechSegments,
                totalDurationMs = effectiveDurMs,
                truncatedByDurationCap = truncatedByDurationCap,
                maxChars = config.maxOutputChars,
            )

            if (formatted.isBlank()) {
                return@withContext buildFallbackSpeechResult()
            }

            val mode = if (burstAttributions.isNotEmpty()) {
                AvVideoAnalysisMode.FULL_AUDIO_VISUAL
            } else {
                AvVideoAnalysisMode.AUDIO_DIARIZATION_ONLY
            }

            AvVideoAnalysisResult(
                mode = mode,
                formattedBlock = formatted,
                nSpeakers = diarizeRes.nSpeakers,
                turns = groundedTurns,
                soundscapeEvents = diarizeRes.events,
                burstAttributions = burstAttributions,
                totalDurationMs = effectiveDurMs,
                truncatedByDurationCap = truncatedByDurationCap,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            buildFallbackSpeechResult()
        }
    }

    /**
     * End-to-end Android video [Uri] analysis pipeline:
     * - If `libharmony_av_video_engine.so` or the AV pack `.q4aud` files are absent, skips temp
     *   WAV extraction completely and degrades cleanly to [VideoAudioTrackTranscriber.transcribeVideoUri].
     * - Otherwise extracts a `0600` temporary `16 kHz` mono PCM16 WAV (deleted unconditionally in
     *   `finally`), runs `CED-Tiny` + `CAM++` diarization, samples up to `2` cluster-anchored `1.0 s`
     *   RGB bursts via `MediaMetadataRetriever` for `FaceDetector-small + LR-ASD` attribution, transcribes each
     *   diarized turn via [speechTranscriber], and releases native weights (`0 MB` idle RAM).
     */
    suspend fun analyzeVideoUri(
        context: Context,
        uri: Uri,
        audioModelsDir: File = AudioModelCatalog.audioModelsDir(context),
        scratchDir: File = File(context.cacheDir, com.harmony.qwen4.data.MediaCache.AV_TMP_DIR),
        config: AvVideoAnalysisConfig = AvVideoAnalysisConfig(),
        backend: HarmonyAvVideoBackend = NativeHarmonyAvVideoBackend,
        speechTranscriber: (suspend (FloatArray, Int) -> String?)? = null,
        fallbackToStreamingSpeechOnWavFailure: Boolean = true,
        isIncognito: Boolean = false,
    ): AvVideoAnalysisResult? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        suspend fun runStreamingSpeechFallback(): AvVideoAnalysisResult? {
            val transcriber = speechTranscriber ?: return null
            val fallback = VideoAudioTrackTranscriber.transcribeVideoUri(
                context = context,
                uri = uri,
                maxDurationSec = config.maxDurationSec,
                transcriber = transcriber,
            ) ?: return null
            return AvVideoAnalysisResult(
                mode = AvVideoAnalysisMode.FALLBACK_SPEECH_ONLY,
                formattedBlock = fallback.formattedBlock,
                nSpeakers = 0,
                turns = emptyList(),
                soundscapeEvents = emptyList(),
                burstAttributions = emptyMap(),
                totalDurationMs = fallback.totalAudioDurationMs,
                truncatedByDurationCap = fallback.truncatedByDurationCap,
            )
        }

        // In Incognito mode, strictly prefer zero-disk memory-only streaming audio extraction so
        // unencrypted raw PCM WAVs are never written to flash (#200 P1-5).
        if (isIncognito) {
            return@withContext runStreamingSpeechFallback()
        }

        val packStatus = AudioModelCatalog.inspectInstalledAvVideoPack(audioModelsDir)
        if (!backend.isAvailable || !packStatus.isDiarizationReady) {
            return@withContext runStreamingSpeechFallback()
        }

        var wavBlockInvoked = false
        val avResult = VideoAudioTrackTranscriber.withExtractedTempWav(
            context = context,
            uri = uri,
            scratchDir = scratchDir,
            maxDurationSec = config.maxDurationSec,
        ) { extracted ->
            wavBlockInvoked = true
            val extractor = if (packStatus.isVisualAttributionReady) {
                createRetrieverBurstExtractor { setDataSource(context, uri) }
            } else {
                null
            }
            analyzeWav(
                wavFile = extracted.wavFile,
                audioModelsDir = audioModelsDir,
                totalDurationMs = extracted.durationMs,
                truncatedByDurationCap = extracted.truncatedByDurationCap,
                config = config,
                backend = backend,
                burstFrameExtractor = extractor,
                speechTranscriber = speechTranscriber,
                packStatusOverride = packStatus,
            )
        }
        if (avResult != null) return@withContext avResult
        if (!wavBlockInvoked && fallbackToStreamingSpeechOnWavFailure) {
            return@withContext runStreamingSpeechFallback()
        }
        null
    }

    /**
     * End-to-end local video [File] analysis pipeline with guaranteed `0600` temp WAV cleanup and
     * graceful fallback to [VideoAudioTrackTranscriber.transcribeVideoFile].
     */
    suspend fun analyzeVideoFile(
        videoFile: File,
        audioModelsDir: File,
        scratchDir: File,
        config: AvVideoAnalysisConfig = AvVideoAnalysisConfig(),
        backend: HarmonyAvVideoBackend = NativeHarmonyAvVideoBackend,
        speechTranscriber: (suspend (FloatArray, Int) -> String?)? = null,
        fallbackToStreamingSpeechOnWavFailure: Boolean = true,
    ): AvVideoAnalysisResult? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (!videoFile.isFile || videoFile.length() <= 0L) return@withContext null
        suspend fun runStreamingSpeechFallback(): AvVideoAnalysisResult? {
            val transcriber = speechTranscriber ?: return null
            val fallback = VideoAudioTrackTranscriber.transcribeVideoFile(
                videoFile = videoFile,
                maxDurationSec = config.maxDurationSec,
                transcriber = transcriber,
            ) ?: return null
            return AvVideoAnalysisResult(
                mode = AvVideoAnalysisMode.FALLBACK_SPEECH_ONLY,
                formattedBlock = fallback.formattedBlock,
                nSpeakers = 0,
                turns = emptyList(),
                soundscapeEvents = emptyList(),
                burstAttributions = emptyMap(),
                totalDurationMs = fallback.totalAudioDurationMs,
                truncatedByDurationCap = fallback.truncatedByDurationCap,
            )
        }

        val packStatus = AudioModelCatalog.inspectInstalledAvVideoPack(audioModelsDir)
        if (!backend.isAvailable || !packStatus.isDiarizationReady) {
            return@withContext runStreamingSpeechFallback()
        }

        var wavBlockInvoked = false
        val avResult = VideoAudioTrackTranscriber.withExtractedTempWav(
            videoFile = videoFile,
            scratchDir = scratchDir,
            maxDurationSec = config.maxDurationSec,
        ) { extracted ->
            wavBlockInvoked = true
            val extractor = if (packStatus.isVisualAttributionReady) {
                createRetrieverBurstExtractor { setDataSource(videoFile.absolutePath) }
            } else {
                null
            }
            analyzeWav(
                wavFile = extracted.wavFile,
                audioModelsDir = audioModelsDir,
                totalDurationMs = extracted.durationMs,
                truncatedByDurationCap = extracted.truncatedByDurationCap,
                config = config,
                backend = backend,
                burstFrameExtractor = extractor,
                speechTranscriber = speechTranscriber,
                packStatusOverride = packStatus,
            )
        }
        if (avResult != null) return@withContext avResult
        if (!wavBlockInvoked && fallbackToStreamingSpeechOnWavFailure) {
            return@withContext runStreamingSpeechFallback()
        }
        null
    }

    private const val MAX_BURST_BUFFER_BYTES: Long = 32L * 1024L * 1024L

    /**
     * Pure JVM-testable bounded burst dimension planner (`#200 P1-4`): clamps OEM-returned 4K/8K
     * bitmap dimensions to `[requestTargetW, requestTargetH]` and [HarmonyAvVideoNative.MAX_BURST_DIM],
     * computing total RGB byte allocation strictly in 64-bit `Long` and downscaling proportionally
     * so `outW * outH * 3 * nFrames <= maxBufferBytes` (never OOMs or overflows 32-bit `Int`).
     */
    internal fun computeBoundedBurstDimensions(
        rawWidth: Int,
        rawHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        nFrames: Int,
        maxBufferBytes: Long = MAX_BURST_BUFFER_BYTES,
    ): Pair<Int, Int>? {
        if (rawWidth <= 0 || rawHeight <= 0 || nFrames <= 0) return null
        val maxW = targetWidth.coerceIn(1, HarmonyAvVideoNative.MAX_BURST_DIM)
        val maxH = targetHeight.coerceIn(1, HarmonyAvVideoNative.MAX_BURST_DIM)
        var w = rawWidth.coerceAtLeast(1)
        var h = rawHeight.coerceAtLeast(1)
        if (w > maxW || h > maxH) {
            val scale = minOf(maxW.toDouble() / w.toDouble(), maxH.toDouble() / h.toDouble())
            w = (w * scale).toInt().coerceIn(1, maxW)
            h = (h * scale).toInt().coerceIn(1, maxH)
        }
        val frameCountL = nFrames.toLong().coerceAtLeast(1L)
        val maxTotalBytes = maxBufferBytes.coerceIn(3L, Int.MAX_VALUE.toLong())
        val totalBytes = w.toLong() * h.toLong() * 3L * frameCountL
        if (totalBytes > maxTotalBytes) {
            val scale = kotlin.math.sqrt(maxTotalBytes.toDouble() / totalBytes.toDouble())
            w = (w * scale).toInt().coerceAtLeast(1)
            h = (h * scale).toInt().coerceAtLeast(1)
            while (w.toLong() * h.toLong() * 3L * frameCountL > maxTotalBytes && (w > 1 || h > 1)) {
                if (w >= h && w > 1) w-- else if (h > 1) h--
            }
        }
        val finalBytes = w.toLong() * h.toLong() * 3L * frameCountL
        if (finalBytes <= 0L || finalBytes > maxTotalBytes || finalBytes > Int.MAX_VALUE.toLong()) return null
        return w to h
    }

    private fun createRetrieverBurstExtractor(
        configureRetriever: MediaMetadataRetriever.() -> Unit,
    ): AvVideoBurstFrameExtractor = AvVideoBurstFrameExtractor { request ->
        withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.configureRetriever()
                val nFrames = request.frameCount.coerceIn(1, 60)
                val stepUs = (1_000_000L / request.targetFps.coerceIn(1, 60).toLong()).coerceAtLeast(16_667L)
                val startUs = request.startMs.coerceAtLeast(0L) * 1_000L
                val safeTargetW = request.targetWidth.coerceIn(1, HarmonyAvVideoNative.MAX_BURST_DIM)
                val safeTargetH = request.targetHeight.coerceIn(1, HarmonyAvVideoNative.MAX_BURST_DIM)

                var outW = 0
                var outH = 0
                var framesBytes: ByteArray? = null
                var pixelScratch: IntArray? = null
                var writtenFrames = 0

                for (i in 0 until nFrames) {
                    currentCoroutineContext().ensureActive()
                    val tsUs = startUs + i.toLong() * stepUs
                    val bmp = runCatching {
                        retriever.getScaledFrameAtTime(
                            tsUs,
                            MediaMetadataRetriever.OPTION_CLOSEST,
                            safeTargetW,
                            safeTargetH,
                        )
                    }.getOrNull() ?: runCatching {
                        retriever.getScaledFrameAtTime(
                            tsUs,
                            MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            safeTargetW,
                            safeTargetH,
                        )
                    }.getOrNull() ?: continue

                    var normalized: Bitmap? = null
                    var softwareCopy: Bitmap? = null
                    try {
                        val targetBmp = if (outW == 0) {
                            val bounded = computeBoundedBurstDimensions(
                                rawWidth = bmp.width,
                                rawHeight = bmp.height,
                                targetWidth = safeTargetW,
                                targetHeight = safeTargetH,
                                nFrames = nFrames,
                            ) ?: continue
                            outW = bounded.first
                            outH = bounded.second
                            val totalBytesLong = outW.toLong() * outH.toLong() * 3L * nFrames.toLong()
                            framesBytes = ByteArray(totalBytesLong.toInt())
                            pixelScratch = IntArray(outW * outH)
                            if (bmp.width == outW && bmp.height == outH) {
                                bmp
                            } else {
                                Bitmap.createScaledBitmap(bmp, outW, outH, true).also { normalized = it }
                            }
                        } else if (bmp.width == outW && bmp.height == outH) {
                            bmp
                        } else {
                            Bitmap.createScaledBitmap(bmp, outW, outH, true).also { normalized = it }
                        }
                        val pixels = pixelScratch ?: continue
                        val dst = framesBytes ?: continue
                        val readableBmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                            targetBmp.config == Bitmap.Config.HARDWARE
                        ) {
                            targetBmp.copy(Bitmap.Config.ARGB_8888, false)?.also { softwareCopy = it } ?: continue
                        } else {
                            targetBmp
                        }
                        readableBmp.getPixels(pixels, 0, outW, 0, 0, outW, outH)
                        packArgbPixelsToRgbBytes(
                            argbPixels = pixels,
                            dst = dst,
                            dstOffset = writtenFrames * outW * outH * 3,
                            isBgr = false,
                        )
                        writtenFrames++
                    } finally {
                        val sw = softwareCopy
                        if (sw != null && sw !== normalized && sw !== bmp && !sw.isRecycled) {
                            sw.recycle()
                        }
                        val norm = normalized
                        if (norm != null && norm !== bmp && !norm.isRecycled) {
                            norm.recycle()
                        }
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                }

                val buf = framesBytes
                if (buf == null || writtenFrames <= 0 || outW <= 0 || outH <= 0) {
                    null
                } else {
                    val exactSize = writtenFrames * outW * outH * 3
                    SampledRgbBurst(
                        framesBytes = if (exactSize == buf.size) buf else buf.copyOf(exactSize),
                        nFrames = writtenFrames,
                        width = outW,
                        height = outH,
                        channels = 3,
                        isBgr = false,
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
    }
}
