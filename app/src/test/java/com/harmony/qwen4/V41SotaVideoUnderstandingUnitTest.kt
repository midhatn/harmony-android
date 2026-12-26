// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.media.AudioFormat
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import com.harmony.qwen4.models.InstalledAudioPacksStatus
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.video.ActiveVideoHandle
import com.harmony.qwen4.video.AdaptiveVideoKeyframeSelector
import com.harmony.qwen4.video.CandidateVideoFrame
import com.harmony.qwen4.video.ExtractedZoomFrame
import com.harmony.qwen4.video.FrameVisualSignature
import com.harmony.qwen4.video.KeyframeSelectionReason
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import com.harmony.qwen4.video.VideoAudioTranscriptSegment
import com.harmony.qwen4.video.VideoTimelineFormatter
import com.harmony.qwen4.video.VideoZoomToolset
import com.harmony.qwen4.video.ZoomFrameExtractor
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * Comprehensive regression suite covering all 4 SOTA 2025-2026 on-device video understanding upgrades:
 * 1. Adaptive Scene-Change + Coverage Keyframe Selection (`AdaptiveVideoKeyframeSelector` + `MediaEncoder`).
 * 2. Explicit `[MM:SS]` / `[HH:MM:SS]` text-timestamp alignment & video-before-text ordering (`HarmonyApiClient`).
 * 3. Offline `16 kHz` mono PCM audio-track chunking, silence gating, duration capping, & `OfflineAudioOrchestrator` wiring (`VideoAudioTrackTranscriber`).
 * 4. Agentic Temporal Zoom local tool `video_inspect_clip` schema, bounds clamping, path-safety, & dense `[MM:SS.d]` planning (`VideoZoomToolset`).
 */
class V41SotaVideoUnderstandingUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("..", "app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun uniformSignature(luma: Float): FrameVisualSignature =
        AdaptiveVideoKeyframeSelector.computeSignatureFromLumaGrid(
            FloatArray(AdaptiveVideoKeyframeSelector.LUMA_GRID_PIXELS) { luma },
        )

    private fun patternedSignature(seed: Int, baseLuma: Float = 0.2f): FrameVisualSignature {
        val grid = FloatArray(AdaptiveVideoKeyframeSelector.LUMA_GRID_PIXELS) { idx ->
            val x = idx % AdaptiveVideoKeyframeSelector.LUMA_GRID_DIM
            val y = idx / AdaptiveVideoKeyframeSelector.LUMA_GRID_DIM
            val pattern = when (seed % 6) {
                0 -> if (x < 8) 0.12f else 0.88f
                1 -> if (y < 8) 0.90f else 0.10f
                2 -> if ((x + y) % 2 == 0) 0.85f else 0.15f
                3 -> if (x in 4..11 && y in 4..11) 0.95f else 0.08f
                4 -> (x.toFloat() / 15f)
                else -> (y.toFloat() / 15f)
            }
            (0.25f * baseLuma + 0.75f * pattern).coerceIn(0f, 1f)
        }
        return AdaptiveVideoKeyframeSelector.computeSignatureFromLumaGrid(grid)
    }

    private fun synthTone16k(durationSec: Int, freqHz: Double = 440.0, amp: Float = 0.25f): FloatArray =
        synthToneMs16k(durationSec * 1_000, freqHz = freqHz, amp = amp)

    private fun synthToneMs16k(durationMs: Int, freqHz: Double = 440.0, amp: Float = 0.25f): FloatArray {
        val n = (durationMs.toLong() * VideoAudioTrackTranscriber.TARGET_SAMPLE_RATE_HZ.toLong() / 1_000L).toInt()
        return FloatArray(n) { i ->
            (amp * sin(2.0 * PI * freqHz * i.toDouble() / VideoAudioTrackTranscriber.TARGET_SAMPLE_RATE_HZ)).toFloat()
        }
    }

    private fun concatPcm(vararg parts: FloatArray): FloatArray {
        val total = parts.sumOf { it.size }
        val out = FloatArray(total)
        var off = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    // =========================================================================
    // Deliverable 1: Adaptive Scene-Change + Coverage Keyframe Selection
    // =========================================================================

    @Test
    fun adaptiveSelectorCatchesBriefTwoSecondSceneCutIn180sStaticVideoAndDropsStaticDuplicates() {
        // 1. Oversampling 2.5x capped at 48 candidates
        val candFast = AdaptiveVideoKeyframeSelector.planCandidateTimestampsUs(180_000L, MediaEncoder.VIDEO_FRAMES_FAST)
        val candBal = AdaptiveVideoKeyframeSelector.planCandidateTimestampsUs(180_000L, MediaEncoder.VIDEO_FRAMES_BALANCED)
        val candDet = AdaptiveVideoKeyframeSelector.planCandidateTimestampsUs(180_000L, MediaEncoder.VIDEO_FRAMES_DETAILED)
        val candCapped = AdaptiveVideoKeyframeSelector.planCandidateTimestampsUs(
            durationMs = 180_000L,
            targetFrameCount = 16,
            oversampleFactor = 4.0,
        )
        assertEquals(20, candFast.size)
        assertEquals(30, candBal.size)
        assertEquals(40, candDet.size)
        assertEquals(AdaptiveVideoKeyframeSelector.MAX_CANDIDATES, candCapped.size)
        assertEquals(0L, candBal.first())
        assertTrue("Last candidate must anchor >= 99% of 180s clip", candBal.last() >= 179_000_000L)

        // 2. Build a 180s mostly-static slide video (48 candidates) with a brief 2-second scene cut at 72s
        val staticSlideSig = uniformSignature(0.18f)
        val briefCutSig = patternedSignature(seed = 3, baseLuma = 0.92f)
        val rawDelta = AdaptiveVideoKeyframeSelector.computeSceneChangeDelta(staticSlideSig, briefCutSig)
        assertTrue("Brief cut must produce strong scene-change delta, got $rawDelta", rawDelta > 0.35f)
        assertEquals(0f, AdaptiveVideoKeyframeSelector.computeSceneChangeDelta(staticSlideSig, staticSlideSig), 1e-6f)

        // Place 48 candidates across 0..180s with ONLY candidate index 19 (at ~72s, lasting 2s) showing briefCutSig
        val cutCandidateIdx = 19
        val cutTsUs = 72_000_000L
        val candidates = List(48) { idx ->
            val tsUs = if (idx == cutCandidateIdx) {
                cutTsUs
            } else {
                ((idx.toDouble() / 47.0) * 180_000_000.0).toLong()
            }
            CandidateVideoFrame(
                index = idx,
                timestampUs = tsUs,
                signature = if (idx == cutCandidateIdx) briefCutSig else staticSlideSig,
            )
        }

        val result = AdaptiveVideoKeyframeSelector.selectKeyframes(
            candidates = candidates,
            targetCount = MediaEncoder.VIDEO_FRAMES_BALANCED,
            durationMs = 180_000L,
        )

        // Must preserve Q4V1 even parity, pin first & last valid frame (0%..100%), catch the 2s cut, and drop static duplicates!
        assertEquals("Selected frame count must stay even for Q4V1", 0, result.selected.size % 2)
        assertTrue("Expected compact deduplicated count in 4..12, got ${result.selected.size}", result.selected.size in 4..12)
        assertEquals(0, result.selected.first().candidateIndex)
        assertEquals(KeyframeSelectionReason.PINNED_FIRST, result.selected.first().reason)
        assertEquals(47, result.selected.last().candidateIndex)
        assertEquals(KeyframeSelectionReason.PINNED_LAST, result.selected.last().reason)
        assertTrue(
            "Adaptive selector MUST catch the brief 2s scene cut at 72s (candidate #$cutCandidateIdx)",
            result.selected.any { it.candidateIndex == cutCandidateIdx && it.timestampUs == cutTsUs },
        )
        assertTrue(
            "Static near-duplicate frames must be dropped (expected >= 20, got ${result.droppedStaticDuplicates})",
            result.droppedStaticDuplicates >= 20,
        )
        // Strictly ascending timestamps spanning 0%..100%
        for (i in 1 until result.selected.size) {
            assertTrue(result.selected[i].timestampUs > result.selected[i - 1].timestampUs)
        }
        assertEquals(0L, result.selected.first().timestampMs)
        assertEquals(180_000L, result.selected.last().timestampMs)
    }

    @Test
    fun adaptiveSelectorCoversMultiScene180sVideoDetectsLocalizedMotionAndAlignsFinalizedTimestamps() {
        // 180s multi-scene video with 6 distinct scenes + gentle motion so all 12 slots are filled cleanly
        val sceneCount = 6
        val candidates = List(48) { idx ->
            val sceneId = (idx * sceneCount) / 48
            val drift = (idx % 8) * 0.045f
            val base = patternedSignature(sceneId, baseLuma = (0.15f + drift).coerceAtMost(0.95f))
            val driftedGrid = FloatArray(AdaptiveVideoKeyframeSelector.LUMA_GRID_PIXELS) { p ->
                (base.lumaGrid[p] + ((idx % 7) - 3) * 0.025f).coerceIn(0f, 1f)
            }
            CandidateVideoFrame(
                index = idx,
                timestampUs = ((idx.toDouble() / 47.0) * 180_000_000.0).toLong(),
                signature = AdaptiveVideoKeyframeSelector.computeSignatureFromLumaGrid(driftedGrid),
            )
        }

        val t0 = System.nanoTime()
        val result = AdaptiveVideoKeyframeSelector.selectKeyframes(
            candidates = candidates,
            targetCount = MediaEncoder.VIDEO_FRAMES_BALANCED,
            durationMs = 180_000L,
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0

        assertEquals(12, result.selected.size)
        assertEquals(0, result.selected.first().candidateIndex)
        assertEquals(47, result.selected.last().candidateIndex)
        // All 6 scenes across 0%..100% represented!
        val representedScenes = result.selected.map { (it.candidateIndex * sceneCount) / 48 }.toSet()
        assertEquals("All 6 scenes across 180s must be covered: $representedScenes", sceneCount, representedScenes.size)
        // Must complete rapidly on CPU (generous CI ceiling, typical < 2 ms)
        assertTrue("Selection over 48 candidates should run quickly, took ${elapsedMs}ms", elapsedMs < 250.0)

        // Localized motion test: 16x16 spatial L1 catches quadrant swap even when global histogram is identical!
        val leftBright = AdaptiveVideoKeyframeSelector.computeSignatureFromArgb(32, 32) { x, _ ->
            if (x < 16) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        val rightBright = AdaptiveVideoKeyframeSelector.computeSignatureFromArgb(32, 32) { x, _ ->
            if (x >= 16) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        val spatialDelta = AdaptiveVideoKeyframeSelector.computeSceneChangeDelta(leftBright, rightBright)
        assertTrue("Spatial L1 must detect quadrant swap despite identical histogram, got $spatialDelta", spatialDelta >= 0.60f)

        // MediaEncoder.finalizeExtractedVideoFrames keeps timestamps 1:1 aligned when odd frame is trimmed
        val oddFrames = List(5) { "data:image/jpeg;base64,F$it" }
        val oddFps = listOf(1L, 2L, 3L, 4L, 5L)
        val oddTs = listOf(0L, 10_000L, 20_000L, 30_000L, 40_000L)
        val finalized = MediaEncoder.finalizeExtractedVideoFrames(
            frames = oddFrames,
            fingerprints = oddFps,
            plannedFrameCount = 6,
            durationMs = 40_000L,
            timestampsMs = oddTs,
        )!!
        assertEquals(MediaAttachment.Kind.VIDEO, finalized.kind)
        assertEquals(4, finalized.dataUris.size)
        assertEquals(listOf(0L, 10_000L, 20_000L, 30_000L), finalized.frameTimestampsMs)
        assertEquals(40_000L, finalized.durationMs)
    }

    // =========================================================================
    // Deliverable 2: [MM:SS] / [HH:MM:SS] Alignment & Video-Before-Text Ordering
    // =========================================================================

    @Test
    fun timestampFormattingAndHarmonyApiClientOrderVideoStrictlyBeforeTextWithTimelineAndTranscript() {
        // 1. Crisp [MM:SS] (< 1 h) and [HH:MM:SS] (>= 1 h) plus tenths [.d] formatting
        assertEquals("00:00", VideoTimelineFormatter.formatTimestampMs(-500L))
        assertEquals("00:00", VideoTimelineFormatter.formatTimestampMs(0L))
        assertEquals("00:11", VideoTimelineFormatter.formatTimestampMs(11_000L))
        assertEquals("03:00", VideoTimelineFormatter.formatTimestampMs(180_000L))
        assertEquals("01:05:09", VideoTimelineFormatter.formatTimestampMs(3_909_000L))
        assertEquals("01:12.5", VideoTimelineFormatter.formatTimestampMs(72_500L, includeTenths = true))
        assertEquals("01:02:05.4", VideoTimelineFormatter.formatTimestampMs(3_725_400L, includeTenths = true))

        // 2. Sub-hour timeline line
        val ts3min = listOf(0L, 11_000L, 29_000L, 72_000L, 125_000L, 180_000L)
        val line3min = VideoTimelineFormatter.formatVideoTimelineLine(ts3min, frameCount = 6, durationMs = 180_000L)
        assertEquals(
            "[Video timeline: 6 frames at 00:00, 00:11, 00:29, 01:12, 02:05, 03:00 | duration 03:00]",
            line3min,
        )

        // 3. >= 1 hour timeline forces uniform HH:MM:SS across every frame and duration
        val tsLong = listOf(0L, 600_000L, 3_900_000L, 4_200_000L)
        val lineLong = VideoTimelineFormatter.formatVideoTimelineLine(tsLong, frameCount = 4, durationMs = 4_200_000L)
        assertEquals(
            "[Video timeline: 4 frames at 00:00:00, 00:10:00, 01:05:00, 01:10:00 | duration 01:10:00]",
            lineLong,
        )

        // 4. HarmonyApiClient JSON ordering: video FIRST -> paired [Video timeline + Audio transcript] -> user prompt LAST!
        val videoAtt = MediaAttachment(
            kind = MediaAttachment.Kind.VIDEO,
            label = "Video (12f)",
            dataUris = List(12) { "data:image/jpeg;base64,V$it" },
            fps = 12.0 / 180.0,
            frameTimestampsMs = listOf(
                0L, 11_000L, 29_000L, 45_000L, 61_000L, 72_000L,
                88_000L, 105_000L, 122_000L, 141_000L, 160_000L, 180_000L,
            ),
            durationMs = 180_000L,
            audioTranscript = "[Audio transcript]\n[00:00–00:30] Welcome to the lab demo.",
        )
        val reqJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "What changed around 01:12?", listOf(videoAtt))),
                reasoningEffort = "medium",
                visionMaxTokens = VisionPreset.BALANCED.maxTokens,
                includeHarmonyExtensions = true,
            ),
        )
        assertEquals(768, reqJson.getInt("video_max_tokens"))
        assertEquals(768, reqJson.getInt("vision_max_tokens"))

        val parts = reqJson.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(3, parts.length())
        assertEquals("video", parts.getJSONObject(0).getString("type"))
        assertEquals(12, parts.getJSONObject(0).getJSONArray("frames").length())

        assertEquals("text", parts.getJSONObject(1).getString("type"))
        val groundingText = parts.getJSONObject(1).getString("text")
        assertTrue(groundingText.startsWith("[Video timeline: 12 frames at 00:00, 00:11, 00:29,"))
        assertTrue(groundingText.contains("01:12"))
        assertTrue(groundingText.contains("| duration 03:00]"))
        assertTrue(groundingText.contains("[Audio transcript]\n[00:00–00:30] Welcome to the lab demo."))
        assertTrue("Grounding text before user prompt must end with newline for clean tokenization", groundingText.endsWith("\n"))

        assertEquals("text", parts.getJSONObject(2).getString("type"))
        assertEquals("What changed around 01:12?", parts.getJSONObject(2).getString("text"))

        // 5. Video with blank user text emits [video, grounding] with no trailing newline or empty user text part
        val blankPromptJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "", listOf(videoAtt.copy(audioTranscript = null)))),
                reasoningEffort = "off",
            ),
        )
        val blankParts = blankPromptJson.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(2, blankParts.length())
        assertEquals("video", blankParts.getJSONObject(0).getString("type"))
        assertEquals("text", blankParts.getJSONObject(1).getString("type"))
        assertFalse(blankParts.getJSONObject(1).getString("text").endsWith("\n"))
    }

    // =========================================================================
    // Deliverable 3: Offline Audio-Track Transcript Grounding
    // =========================================================================

    @Test
    fun audioTrackTranscriberChunksSkipsSilenceEnforcesCapAndWiresToOfflineAudioOrchestrator() = runBlocking {
        // 1. PCM decode + downmix + resample helpers
        val stereo16 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(16384).putShort(16384) // frame 0: +0.5
            .putShort(-16384).putShort(16384) // frame 1: 0.0
            .array()
        val monoFrom16 = VideoAudioTrackTranscriber.decodePcmBytesToMonoFloat(
            stereo16,
            pcmEncoding = AudioFormat.ENCODING_PCM_16BIT,
            channels = 2,
        )
        assertEquals(2, monoFrom16.size)
        assertEquals(0.5f, monoFrom16[0], 0.01f)
        assertEquals(0.0f, monoFrom16[1], 0.01f)

        val stereo48k = FloatArray(48_000 * 2) { 0.25f } // 1 second @ 48 kHz stereo
        val resampled16k = VideoAudioTrackTranscriber.downmixAndResampleTo16kMono(
            interleavedSamples = stereo48k,
            inputSampleRateHz = 48_000,
            inputChannels = 2,
        )
        assertEquals(16_000, resampled16k.size)
        assertEquals(0.25f, resampled16k[8_000], 0.01f)

        // 2. 75-second clip: [00:00-00:20] speech + [00:20-01:00] silence + [01:00-01:15] speech
        val chunk1Speech = synthTone16k(durationSec = 20, freqHz = 440.0, amp = 0.25f)
        val chunk2Silence = FloatArray(40 * 16_000) { 0f }
        val chunk3Speech = synthTone16k(durationSec = 15, freqHz = 660.0, amp = 0.20f)
        val combined75s = concatPcm(chunk1Speech, chunk2Silence, chunk3Speech)

        val receivedChunkSizes = mutableListOf<Int>()
        val result75s = VideoAudioTrackTranscriber.transcribePcm16kMono(
            samples = combined75s,
            sampleRateHz = 16_000,
            maxDurationSec = 600,
        ) { pcm, sr ->
            assertEquals(16_000, sr)
            receivedChunkSizes += pcm.size
            if (receivedChunkSizes.size == 1) "Intro explanation." else "Final summary."
        }
        assertNotNull(result75s)
        assertEquals("Silent middle 40s gap must be skipped (only 2 ASR calls)", listOf(320_000, 240_000), receivedChunkSizes)
        assertEquals(2, result75s!!.segments.size)
        assertFalse(result75s.truncatedByDurationCap)
        assertEquals(
            "[Audio transcript]\n[00:00–00:20] Intro explanation.\n[01:00–01:15] Final summary.",
            result75s.formattedBlock,
        )

        // 3. Completely silent track -> returns null gracefully with ZERO ASR calls
        var silentCalls = 0
        val silentResult = VideoAudioTrackTranscriber.transcribePcm16kMono(
            samples = FloatArray(16_000 * 10) { 0.0001f },
            sampleRateHz = 16_000,
        ) { _, _ ->
            silentCalls++
            "should not run"
        }
        assertNull(silentResult)
        assertEquals(0, silentCalls)

        // 4. Hard duration cap (90s continuous speech capped at 60s -> hard 25s fallback slices: 25s + 25s + 10s!)
        val tone90s = synthTone16k(durationSec = 90, freqHz = 330.0, amp = 0.2f)
        var capCalls = 0
        val cappedRes = VideoAudioTrackTranscriber.transcribePcm16kMono(
            samples = tone90s,
            sampleRateHz = 16_000,
            chunkDurationSec = 25,
            maxDurationSec = 60,
        ) { _, _ ->
            capCalls++
            "Window $capCalls"
        }
        assertNotNull(cappedRes)
        assertEquals("60s continuous speech split by 25s hard cap yields 3 slices (25s+25s+10s)", 3, capCalls)
        assertTrue(cappedRes!!.truncatedByDurationCap)
        assertEquals(60_000L, cappedRes.totalAudioDurationMs)
        assertEquals(0L, cappedRes.segments[0].startMs)
        assertEquals(25_000L, cappedRes.segments[0].endMs)
        assertEquals(25_000L, cappedRes.segments[1].startMs)
        assertEquals(50_000L, cappedRes.segments[1].endMs)
        assertEquals(50_000L, cappedRes.segments[2].startMs)
        assertEquals(60_000L, cappedRes.segments[2].endMs)
        assertTrue(cappedRes.formattedBlock.contains("[Audio transcript capped at 01:00]"))

        // 5. Formatting >= 1 hour segments uses HH:MM:SS consistently
        val hourBlock = VideoAudioTrackTranscriber.formatTranscriptBlock(
            segments = listOf(VideoAudioTranscriptSegment(3_600_000L, 3_630_000L, "One hour mark.")),
            totalDurationMs = 3_660_000L,
        )
        assertEquals("[Audio transcript]\n[01:00:00–01:00:30] One hour mark.", hourBlock)

        // 6. Wiring to OfflineAudioOrchestrator (Cohere Transcribe 2.0): null when pack absent, transcribes when installed!
        val modelsDir = tempFolder.newFolder("audio_models")
        val scratchDir = tempFolder.newFolder("audio_scratch")
        val fakeAsrFile = File(modelsDir, "cohere_transcribe_2_nano.q4aud").apply { writeBytes(ByteArray(32)) }

        var backendCalls = 0
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 42L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = """{"ok":false}"""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = -1
            override fun getCapabilities(handle: Long): String = "{}"
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String {
                backendCalls++
                assertEquals(42L, handle)
                assertEquals(16_000, sampleRate)
                assertTrue(pcm16.isNotEmpty())
                return """{"ok":true,"text":"مرحباً من Cohere Transcribe","language":"ar"}"""
            }
        }

        // 6a. Pack NOT installed -> graceful null with 0 backend calls
        val orchestratorNoPack = OfflineAudioOrchestrator(
            audioModelsDir = modelsDir,
            scratchDir = scratchDir,
            backend = fakeBackend,
            packInspector = { InstalledAudioPacksStatus() },
        )
        val lambdaNoPack = VideoAudioTrackTranscriber.createOrchestratorTranscriber(orchestratorNoPack, backend = fakeBackend)
        assertNull(lambdaNoPack(synthTone16k(1), 16_000))
        assertEquals(0, backendCalls)

        // 6b. Pack installed -> invokes Cohere Transcribe 2.0 via ref-counted ASR handle & returns transcript!
        val orchestratorWithPack = OfflineAudioOrchestrator(
            audioModelsDir = modelsDir,
            scratchDir = scratchDir,
            backend = fakeBackend,
            packInspector = {
                InstalledAudioPacksStatus(
                    asrPackFile = fakeAsrFile,
                    asrValid = true,
                )
            },
        )
        val lambdaInstalled = VideoAudioTrackTranscriber.createOrchestratorTranscriber(
            orchestrator = orchestratorWithPack,
            backend = fakeBackend,
            isArabicUi = true,
            releaseWeightsAfterChunk = true,
        )
        assertEquals("مرحباً من Cohere Transcribe", lambdaInstalled(synthTone16k(1), 16_000))
        assertEquals(1, backendCalls)
        orchestratorWithPack.close()
    }

    @Test
    fun audioTrackTranscriberSplitsTwoSpeakerDialogueOnNaturalSpeechPausesWithoutOverSplittingBreaths() = runBlocking {
        // Synthesize realistic two-speaker dialogue clip:
        // [00:00-00:01] 1.0s silence
        // [00:01-00:06] Speaker A speaks 5.0s (including a brief 200 ms mid-sentence breath at 00:03.0 that MUST NOT split!)
        // [00:06-00:07] 1.0s natural turn-taking pause (>= 400 ms -> MUST split cleanly!)
        // [00:07-00:12] Speaker B speaks 5.0s
        // [00:12-00:12.5] 500 ms natural pause (>= 400 ms -> MUST split cleanly!)
        // [00:12.5-00:16.5] Speaker A replies 4.0s
        val dialoguePcm = concatPcm(
            FloatArray(16_000) { 0f }, // 00:00 - 00:01 silence
            synthToneMs16k(2_000, freqHz = 320.0, amp = 0.24f), // 00:01 - 00:03 Speaker A part 1
            FloatArray(3_200) { 0f }, // 200 ms mid-sentence breath (< 400 ms -> stays single turn!)
            synthToneMs16k(2_800, freqHz = 340.0, amp = 0.24f), // 00:03.2 - 00:06.0 Speaker A part 2
            FloatArray(16_000) { 0f }, // 00:06 - 00:07 natural pause (1000 ms >= 400 ms)
            synthToneMs16k(5_000, freqHz = 520.0, amp = 0.22f), // 00:07 - 00:12 Speaker B
            FloatArray(8_000) { 0f }, // 00:12 - 00:12.5 natural pause (500 ms >= 400 ms)
            synthToneMs16k(4_000, freqHz = 330.0, amp = 0.24f), // 00:12.5 - 00:16.5 Speaker A reply
        )

        val slices = VideoAudioTrackTranscriber.segmentSpeechUtterances(dialoguePcm)
        assertEquals("Expected 3 crisp turn-aligned dialogue utterances", 3, slices.size)

        // Turn 1: [00:01 - 00:06] (breath inside 00:03.0-00:03.2 did NOT shatter the turn!)
        assertEquals(1_000L, slices[0].startMs)
        assertEquals(6_000L, slices[0].endMs)
        // Turn 2: [00:07 - 00:12]
        assertEquals(7_000L, slices[1].startMs)
        assertEquals(12_000L, slices[1].endMs)
        // Turn 3: [00:12.5 - 00:16.5]
        assertEquals(12_500L, slices[2].startMs)
        assertEquals(16_500L, slices[2].endMs)

        val lines = listOf(
            "Did you see the chart change at one minute?",
            "Yes, the latency dropped right after that cut.",
            "Let us zoom into that exact five-second window.",
        )
        var callIdx = 0
        val res = VideoAudioTrackTranscriber.transcribePcm16kMono(dialoguePcm) { _, sr ->
            assertEquals(16_000, sr)
            lines[callIdx++]
        }
        assertNotNull(res)
        assertEquals(3, res!!.segments.size)
        assertEquals(
            "[Audio transcript]\n" +
                "[00:01–00:06] Did you see the chart change at one minute?\n" +
                "[00:07–00:12] Yes, the latency dropped right after that cut.\n" +
                "[00:13–00:17] Let us zoom into that exact five-second window.",
            res.formattedBlock,
        )

        // Verify continuous uninterrupted 35s speech respects the hard 25s fallback cap (never > 25s!)
        val continuous35s = synthTone16k(durationSec = 35, freqHz = 400.0, amp = 0.25f)
        val capSlices = VideoAudioTrackTranscriber.segmentSpeechUtterances(continuous35s)
        assertEquals(2, capSlices.size)
        assertEquals(0L, capSlices[0].startMs)
        assertEquals(25_000L, capSlices[0].endMs)
        assertEquals(25_000L, capSlices[1].startMs)
        assertEquals(35_000L, capSlices[1].endMs)
    }

    // =========================================================================
    // Deliverable 4: Agentic Temporal Zoom Tool (VideoZoomToolset)
    // =========================================================================

    @Test
    fun videoZoomToolsetValidatesSchemaClampsBoundsBlocksTraversalAndExtractsDenseWindows() = runBlocking {
        // 1. OpenAI schema & tool discovery check
        assertTrue(VideoZoomToolset.isVideoZoomTool("video_inspect_clip"))
        assertTrue(VideoZoomToolset.isVideoZoomTool("  VIDEO_INSPECT_CLIP "))
        assertFalse(VideoZoomToolset.isVideoZoomTool("office_read"))
        val schemaArr = VideoZoomToolset.buildOpenAiToolsJson()
        assertEquals(1, schemaArr.length())
        val fnObj = schemaArr.getJSONObject(0).getJSONObject("function")
        assertEquals(VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, fnObj.getString("name"))
        val required = fnObj.getJSONObject("parameters").getJSONArray("required")
        assertEquals(listOf("start_sec", "end_sec"), listOf(required.getString(0), required.getString(1)))

        // 2. Pure window validation (0 <= start_sec < end_sec <= duration_sec)
        assertTrue(VideoZoomToolset.planZoomWindow(-1.0, 5.0, 6, 180_000L).isFailure)
        assertTrue(VideoZoomToolset.planZoomWindow(10.0, 10.0, 6, 180_000L).isFailure)
        assertTrue(VideoZoomToolset.planZoomWindow(20.0, 10.0, 6, 180_000L).isFailure)
        assertTrue(VideoZoomToolset.planZoomWindow(175.0, 185.0, 6, 180_000L).isFailure)
        assertTrue(VideoZoomToolset.planZoomWindow(Double.NaN, 5.0, 6, 180_000L).isFailure)
        assertTrue(VideoZoomToolset.planZoomWindow(0.0, Double.POSITIVE_INFINITY, 6, 180_000L).isFailure)
        assertTrue(VideoZoomToolset.planZoomWindow(0.0, 2.0, 6, 0L).isFailure)

        // 3. Window & frame clamping (1..30 s window, 2..8 frames, default 6, [MM:SS.d] labels)
        val clampedWide = VideoZoomToolset.planZoomWindow(10.0, 95.0, 50, 180_000L).getOrThrow()
        assertTrue(clampedWide.windowClamped)
        assertEquals(10.0, clampedWide.clampedStartSec, 1e-6)
        assertEquals(40.0, clampedWide.clampedEndSec, 1e-6)
        assertTrue(clampedWide.framesClamped)
        assertEquals(8, clampedWide.frameCount)
        assertEquals(8, clampedWide.timestampsUs.size)
        assertEquals("00:10.0", clampedWide.formattedTimestamps.first())
        assertEquals("00:40.0", clampedWide.formattedTimestamps.last())

        val clampedNarrow = VideoZoomToolset.planZoomWindow(72.2, 72.5, 1, 180_000L).getOrThrow()
        assertTrue(clampedNarrow.windowClamped)
        assertEquals(1.0, clampedNarrow.clampedEndSec - clampedNarrow.clampedStartSec, 1e-6)
        assertTrue(clampedNarrow.clampedStartSec >= 0.0 && clampedNarrow.clampedEndSec <= 180.0)
        assertTrue(clampedNarrow.framesClamped)
        assertEquals(2, clampedNarrow.frameCount)

        val clampedEdgeStart = VideoZoomToolset.planZoomWindow(0.0, 0.3, null, 180_000L).getOrThrow()
        assertEquals(0.0, clampedEdgeStart.clampedStartSec, 1e-6)
        assertEquals(1.0, clampedEdgeStart.clampedEndSec, 1e-6)
        assertEquals(6, clampedEdgeStart.frameCount)
        assertFalse(clampedEdgeStart.framesClamped)

        val clampedEdgeEnd = VideoZoomToolset.planZoomWindow(179.7, 180.0, 6, 180_000L).getOrThrow()
        assertEquals(179.0, clampedEdgeEnd.clampedStartSec, 1e-6)
        assertEquals(180.0, clampedEdgeEnd.clampedEndSec, 1e-6)

        // >= 1 hour clip uses [HH:MM:SS.d]
        val hourPlan = VideoZoomToolset.planZoomWindow(3605.0, 3610.0, 6, 4_000_000L).getOrThrow()
        assertEquals("01:00:05.0", hourPlan.formattedTimestamps.first())
        assertEquals("01:00:10.0", hourPlan.formattedTimestamps.last())

        // 4. Path-traversal & active-attachment-only security enforcement
        val safeRoot = tempFolder.newFolder("video_attachments")
        val insideFile = File(safeRoot, "demo_clip.mp4").apply { writeBytes(ByteArray(16)) }
        val outsideFile = File(tempFolder.root, "secret_outside.mp4").apply { writeBytes(ByteArray(16)) }

        val validHandle = ActiveVideoHandle(
            videoId = "video_1",
            displayLabel = "Lab Demo",
            durationMs = 180_000L,
            sourceUri = "content://com.harmony.qwen4.provider/video_1",
            localFile = insideFile,
        )
        val escapedHandle = ActiveVideoHandle(
            videoId = "escaped_1",
            displayLabel = "Escaped",
            durationMs = 60_000L,
            sourceUri = "file://${outsideFile.absolutePath}",
            localFile = File(safeRoot, "../secret_outside.mp4"),
        )

        var activeList = listOf(validHandle)
        val fakeExtractor = ZoomFrameExtractor { _, plan, _ ->
            plan.timestampsMs.mapIndexed { i, ts ->
                ExtractedZoomFrame(timestampMs = ts, dataUri = "data:image/jpeg;base64,Z$i")
            }
        }
        val toolset = VideoZoomToolset(
            activeVideosProvider = { activeList },
            frameExtractor = fakeExtractor,
            allowedLocalRootDir = safeRoot,
        )
        assertTrue(toolset.shouldExposeToolForTurn())
        assertTrue(toolset.buildQwenToolSystemPrompt().contains("video_inspect_clip"))
        assertTrue(toolset.buildQwenToolSystemPrompt().contains("\"video_1\""))

        // 4a. Traversal video_ids & smuggled path args MUST be denied
        val maliciousPayloads = listOf(
            """{"start_sec":0,"end_sec":5,"video_id":"../../etc/passwd"}""",
            """{"start_sec":0,"end_sec":5,"video_id":"/sdcard/DCIM/private.mp4"}""",
            """{"start_sec":0,"end_sec":5,"video_id":"file:///data/local/tmp/a.mp4"}""",
            """{"start_sec":0,"end_sec":5,"video_id":"content://media/external/video/99"}""",
            """{"start_sec":0,"end_sec":5,"video_id":"unattached_video"}""",
            """{"start_sec":0,"end_sec":5,"path":"/etc/hosts"}""",
            """{"start_sec":0,"end_sec":5,"uri":"content://secret/1"}""",
        )
        for (rawArgs in maliciousPayloads) {
            val outcome = toolset.execute(
                ParsedMcpToolCall("c_sec", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject(rawArgs)),
            )
            assertTrue("Expected error for malicious payload $rawArgs", outcome.isError)
            assertFalse("Security violation must set allowed=false for $rawArgs", outcome.allowed)
            assertTrue(outcome.mediaAttachments.isEmpty())
        }

        // 4b. Escaped local file outside allowedLocalRootDir is blocked
        activeList = listOf(escapedHandle)
        val escapedOutcome = toolset.execute(
            ParsedMcpToolCall("c_esc", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject("""{"start_sec":0,"end_sec":5}""")),
        )
        assertTrue(escapedOutcome.isError)
        assertFalse(escapedOutcome.allowed)

        // 4c. Empty active attachment list is blocked
        activeList = emptyList()
        assertFalse(toolset.shouldExposeToolForTurn())
        val emptyOutcome = toolset.execute(
            ParsedMcpToolCall("c_empty", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject("""{"start_sec":0,"end_sec":5}""")),
        )
        assertTrue(emptyOutcome.isError)
        assertFalse(emptyOutcome.allowed)

        // 5. End-to-end happy path via McpToolBridge.parseToolCalls (default 6 even frames -> Kind.VIDEO)
        activeList = listOf(validHandle)
        val parsedCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"video_inspect_clip","arguments":{"start_sec":70.0,"end_sec":75.0,"frames":6}}</tool_call>""",
        ).single()
        val okOutcome = toolset.execute(parsedCall)
        assertFalse("Expected success: ${okOutcome.textSummary}", okOutcome.isError)
        assertTrue(okOutcome.allowed)
        assertEquals(1, okOutcome.mediaAttachments.size)
        val zoomAtt = okOutcome.mediaAttachments.single()
        assertEquals(MediaAttachment.Kind.VIDEO, zoomAtt.kind)
        assertEquals(6, zoomAtt.dataUris.size)
        assertEquals(listOf(70_000L, 71_000L, 72_000L, 73_000L, 74_000L, 75_000L), zoomAtt.frameTimestampsMs)
        val resJson = JSONObject(okOutcome.textSummary)
        assertTrue(resJson.getBoolean("ok"))
        assertEquals(6, resJson.getInt("frames_extracted"))
        assertEquals("[01:10.0–01:15.0]", resJson.getString("window_label"))
        assertTrue(resJson.getString("timeline").contains("01:10.0, 01:11.0, 01:12.0, 01:13.0, 01:14.0, 01:15.0"))

        // 6. Odd requested frames=5 keeps all 5 frames as timestamped Kind.IMAGE (zero odd-frame Q4V1 violation)
        val oddOutcome = toolset.execute(
            ParsedMcpToolCall("c_odd", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject("""{"start_sec":10,"end_sec":14,"frames":5}""")),
        )
        assertFalse(oddOutcome.isError)
        assertEquals(5, oddOutcome.mediaAttachments.size)
        assertTrue(oddOutcome.mediaAttachments.all { it.kind == MediaAttachment.Kind.IMAGE })
    }

    // =========================================================================
    // Source Audit: Wiring, Resource Cleanup & Zero Regression Contracts
    // =========================================================================

    @Test
    fun sourceAuditConfirmsAdaptiveWiringCodecReleaseInFinallyAndFallbackExtraction() {
        val encoderSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaEncoder.kt").readText()
        assertTrue(encoderSrc.contains("AdaptiveVideoKeyframeSelector.planCandidateTimestampsUs("))
        assertTrue(encoderSrc.contains("AdaptiveVideoKeyframeSelector.selectKeyframes("))
        assertTrue(encoderSrc.contains("VideoAudioTrackTranscriber.transcribeVideoUri("))
        assertTrue(encoderSrc.contains("frameTimestampsMs = finalized.frameTimestampsMs"))

        val apiSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/HarmonyApiClient.kt").readText()
        assertTrue(apiSrc.contains("VideoTimelineFormatter.formatVideoGroundingBlock("))

        val audioSrc = resolveAppFile("src/main/java/com/harmony/qwen4/video/VideoAudioTrackTranscriber.kt").readText()
        val finallyBlock = audioSrc.substringAfterLast("finally {")
        assertTrue("Codec stop/release must run in finally", finallyBlock.contains("codec?.release()"))
        assertTrue("Extractor release must run in finally", finallyBlock.contains("extractor?.release()"))

        val zoomSrc = resolveAppFile("src/main/java/com/harmony/qwen4/video/VideoZoomToolset.kt").readText()
        assertTrue(zoomSrc.contains("MediaEncoder.extractFrameWithClosestFallback("))
        assertTrue(zoomSrc.contains("MediaMetadataRetriever.OPTION_CLOSEST"))
    }
}
