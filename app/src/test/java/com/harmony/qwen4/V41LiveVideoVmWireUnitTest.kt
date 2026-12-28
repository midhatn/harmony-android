// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.InstalledAvVideoPackStatus
import com.harmony.qwen4.service.HarmonyAvVideoBackend
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.video.ActiveVideoHandle
import com.harmony.qwen4.video.AudioVisualVideoAnalyzer
import com.harmony.qwen4.video.AvVideoAnalysisConfig
import com.harmony.qwen4.video.AvVideoAnalysisMode
import com.harmony.qwen4.video.AvVideoBurstFrameExtractor
import com.harmony.qwen4.video.ExtractedZoomFrame
import com.harmony.qwen4.video.SampledRgbBurst
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import com.harmony.qwen4.video.VideoZoomToolset
import com.harmony.qwen4.video.ZoomFrameExtractor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
import org.w3c.dom.Element
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.PI
import kotlin.math.sin

/**
 * Comprehensive pure-JVM regression suite for Harmony v4.1 live Audio-Visual Video & Agentic
 * Temporal Zoom (`video_inspect_clip`) wiring inside `HarmonyViewModel.kt`, `MediaEncoder.kt`,
 * `AudioVisualVideoAnalyzer.kt`, and `VideoZoomToolset.kt`:
 *
 * (a) `MediaEncoder.kt` `[P2]` fallback from failed temp WAV extraction to zero-disk streaming
 *     `VideoAudioTrackTranscriber`, plus `CancellationException` propagation & graceful degradation.
 * (b) Video multimodal prompt fusion (video-before-text adaptive keyframes `[MM:SS]` + speaker-
 *     diarized / left-right / soundscape / speech grounding + SQLite persistence + graceful
 *     degradation when AV pack is absent).
 * (c) `video_inspect_clip` conditional schema registration (`0` extra tokens on text/image-only
 *     chats), active-conversation URI scoping, path-traversal / unknown-video rejection, bounded
 *     `start_sec` / `end_sec` / `frames` / `fps` clamping, and hard per-turn max-zoom-call cap.
 * (d) Strict preservation of 5-Item Consumer Settings, 3-Option Model Catalog, `PLAY_PERMS=12`
 *     (main manifest `9` + Play-safe runtime/install-time merges), and `FORBIDDEN_PERMS_COUNT=0`.
 */
class V41LiveVideoVmWireUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("..", "app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun synthSinePcm16k(durationMs: Int, freqHz: Double = 390.0, amp: Float = 0.25f): FloatArray {
        val n = (durationMs * VideoAudioTrackTranscriber.TARGET_SAMPLE_RATE_HZ) / 1_000
        return FloatArray(n) { i ->
            (amp * sin(2.0 * PI * freqHz * i.toDouble() / VideoAudioTrackTranscriber.TARGET_SAMPLE_RATE_HZ)).toFloat()
        }
    }

    // =========================================================================
    // (a) MediaEncoder [P2] Temp-WAV Failure -> Zero-Disk Streaming Fallback
    // =========================================================================

    @Test
    fun mediaEncoderP2FallsBackToZeroDiskStreamingTranscriptWhenAvReturnsNullOrThrowsAndPropagatesCancel() = runBlocking {
        // 1. [P2] Native AV pipeline is ready, but withExtractedTempWav returns null (e.g. cache dir full):
        //    MUST fall back cleanly to zero-disk streaming VideoAudioTrackTranscriber!
        var avAttempts = 0
        var streamingAttempts = 0
        val recovered = MediaEncoder.resolveVideoAudioTimeline(
            enableAudioVisualAnalysis = true,
            isNativeAvReady = { true },
            hasSpeechTranscriber = true,
            runAudioVisualAnalysis = {
                avAttempts++
                null // simulates withExtractedTempWav returning null on full cacheDir
            },
            runStreamingSpeechFallback = {
                streamingAttempts++
                "[Audio transcript]\n[00:01–00:06] Zero-disk streaming fallback succeeded."
            },
        )
        assertEquals(1, avAttempts)
        assertEquals(1, streamingAttempts)
        assertEquals("[Audio transcript]\n[00:01–00:06] Zero-disk streaming fallback succeeded.", recovered)

        // 2. Non-cancellation exception in AV pipeline also degrades cleanly to zero-disk streaming fallback
        var streamingOnErr = 0
        val recoveredAfterErr = MediaEncoder.resolveVideoAudioTimeline(
            enableAudioVisualAnalysis = true,
            isNativeAvReady = { true },
            hasSpeechTranscriber = true,
            runAudioVisualAnalysis = { throw IllegalStateException("cache full / native IO failure") },
            runStreamingSpeechFallback = {
                streamingOnErr++
                "[Audio transcript]\n[00:00–00:04] Recovered after AV exception."
            },
        )
        assertEquals(1, streamingOnErr)
        assertEquals("[Audio transcript]\n[00:00–00:04] Recovered after AV exception.", recoveredAfterErr)

        // 3. When AV pipeline succeeds, streaming fallback is NOT invoked (0 redundant decode)
        var fallbackOnAvSuccess = 0
        val avTimeline = "[Audio-visual timeline]\n[00:02–00:07] Speaker 1 (left): \"Hello\" [Music]"
        val directAv = MediaEncoder.resolveVideoAudioTimeline(
            enableAudioVisualAnalysis = true,
            isNativeAvReady = { true },
            hasSpeechTranscriber = true,
            runAudioVisualAnalysis = { avTimeline },
            runStreamingSpeechFallback = {
                fallbackOnAvSuccess++
                "[Audio transcript]\nShould not be called"
            },
        )
        assertEquals(avTimeline, directAv)
        assertEquals(0, fallbackOnAvSuccess)

        // 4. When AV pack/lib is absent, skips AV directly and runs offline speech fallback cleanly
        var avSkipped = 0
        var speechRan = 0
        val speechOnly = MediaEncoder.resolveVideoAudioTimeline(
            enableAudioVisualAnalysis = true,
            isNativeAvReady = { false },
            hasSpeechTranscriber = true,
            runAudioVisualAnalysis = {
                avSkipped++
                avTimeline
            },
            runStreamingSpeechFallback = {
                speechRan++
                "[Audio transcript]\n[00:00–00:05] Cohere 2.0 offline speech only."
            },
        )
        assertEquals(0, avSkipped)
        assertEquals(1, speechRan)
        assertEquals("[Audio transcript]\n[00:00–00:05] Cohere 2.0 offline speech only.", speechOnly)

        // 5. When BOTH AV pack and Voice ASR pack are absent -> graceful null, 0 crashes, 0 invocations
        var anyCalled = 0
        val noneAvailable = MediaEncoder.resolveVideoAudioTimeline(
            enableAudioVisualAnalysis = true,
            isNativeAvReady = { false },
            hasSpeechTranscriber = false,
            runAudioVisualAnalysis = { anyCalled++; avTimeline },
            runStreamingSpeechFallback = { anyCalled++; "unused" },
        )
        assertNull(noneAvailable)
        assertEquals(0, anyCalled)

        // 6. CancellationException in AV pipeline MUST propagate immediately without invoking fallback
        var fallbackAfterCancel = 0
        var caughtAvCancel = false
        try {
            MediaEncoder.resolveVideoAudioTimeline(
                enableAudioVisualAnalysis = true,
                isNativeAvReady = { true },
                hasSpeechTranscriber = true,
                runAudioVisualAnalysis = { throw CancellationException("user switched chat") },
                runStreamingSpeechFallback = {
                    fallbackAfterCancel++
                    "must never execute"
                },
            )
        } catch (_: CancellationException) {
            caughtAvCancel = true
        }
        assertTrue("CancellationException must propagate out of AV pipeline", caughtAvCancel)
        assertEquals("Streaming fallback must NOT run after cancellation", 0, fallbackAfterCancel)

        // 7. CancellationException in streaming fallback MUST also propagate immediately
        var caughtFallbackCancel = false
        try {
            MediaEncoder.resolveVideoAudioTimeline(
                enableAudioVisualAnalysis = false,
                isNativeAvReady = { false },
                hasSpeechTranscriber = true,
                runAudioVisualAnalysis = { null },
                runStreamingSpeechFallback = { throw CancellationException("cancelled during fallback") },
            )
        } catch (_: CancellationException) {
            caughtFallbackCancel = true
        }
        assertTrue("CancellationException must propagate out of streaming fallback", caughtFallbackCancel)

        // 8. Source check: MediaEncoder exposes analyzeVideoUri + AudioVisualVideoAnalyzer guards wavBlockInvoked
        val encoderSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaEncoder.kt").readText()
        assertTrue(encoderSrc.contains("suspend fun analyzeVideoUri("))
        assertTrue(encoderSrc.contains("resolveVideoAudioTimeline("))
        assertTrue(encoderSrc.contains("sourceUri = if (finalized.kind == MediaAttachment.Kind.VIDEO) uri.toString() else \"\""))
        val analyzerSrc = resolveAppFile("src/main/java/com/harmony/qwen4/video/AudioVisualVideoAnalyzer.kt").readText()
        assertTrue(analyzerSrc.contains("wavBlockInvoked"))
        assertTrue(analyzerSrc.contains("fallbackToStreamingSpeechOnWavFailure"))
    }

    // =========================================================================
    // (b) Video Prompt Timeline Fusion (Keyframes-First + AV Grounding + Fallback)
    // =========================================================================

    @Test
    fun videoPromptFusesAdaptiveKeyframesBeforeAvTimelineWithGracefulDegradationAndPersistence() = runBlocking {
        // 1. Run real AudioVisualVideoAnalyzer.analyzeWav over synthetic 16 kHz mono WAV
        val wavFile = File(tempFolder.root, "panel_clip.wav")
        VideoAudioTrackTranscriber.writeFloatPcmToWav0600(
            samples = synthSinePcm16k(16_000, freqHz = 360.0, amp = 0.25f),
            wavFile = wavFile,
        )
        val closeCalls = AtomicInteger(0)
        val fakeBackend = object : HarmonyAvVideoBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(cedPath: String?, camppPath: String?, yunetPath: String?, lrasdPath: String?, nThreads: Int): Long = 42L
            override fun close(handle: Long) { closeCalls.incrementAndGet() }
            override fun getCapabilities(handle: Long): String =
                """{"ready":true,"ced":true,"campp":true,"yunet":true,"lrasd":true,"embed_dim":512,"n_classes":527}"""
            override fun analyzeWavJson(handle: Long, wavPath: String, maxSpeakers: Int): String = """
                {
                  "n_speakers": 2,
                  "noise_floor_db": -55.0,
                  "turns": [
                    {"start_ms": 2000, "end_ms": 7000, "speaker_id": 1, "snr_db": 23.0, "delivery": "", "events": "Music (0.85)"},
                    {"start_ms": 8000, "end_ms": 13000, "speaker_id": 2, "snr_db": 22.0, "delivery": "", "events": ""}
                  ],
                  "events": [
                    {"start_ms": 1500, "end_ms": 7500, "score": 0.85, "label": "Music"},
                    {"start_ms": 14000, "end_ms": 15500, "score": 0.78, "label": "Clapping"}
                  ]
                }
            """.trimIndent()
            override fun attributeBurstJson(
                handle: Long, framesBytes: ByteArray, nFrames: Int, width: Int, height: Int,
                channels: Int, isBgr: Boolean, pcm16: ShortArray, sampleRate: Int, speakerId: Int,
            ): String = when (speakerId) {
                1 -> """{"speaker_id":1,"n_faces":2,"n_shot_cuts":0,"active_face_idx":0,"active_score":1.20,"margin":0.85,"abstained":false,"position":"left","x_pct":25}"""
                else -> """{"speaker_id":2,"n_faces":2,"n_shot_cuts":0,"active_face_idx":1,"active_score":1.05,"margin":0.72,"abstained":false,"position":"right","x_pct":76}"""
            }
        }
        val fakePack = InstalledAvVideoPackStatus(
            cedFile = File(tempFolder.root, AudioModelCatalog.V41_AV_CED_TINY_FILENAME),
            camppFile = File(tempFolder.root, AudioModelCatalog.V41_AV_CAMPP_FILENAME),
            yunetFile = File(tempFolder.root, AudioModelCatalog.V41_AV_YUNET_FILENAME),
            lrasdFile = File(tempFolder.root, AudioModelCatalog.V41_AV_LRASD_FILENAME),
            cedValid = true,
            camppValid = true,
            yunetValid = true,
            lrasdValid = true,
        )
        val lines = listOf("Let's walk through the benchmark slide.", "Notice the latency cut at twelve seconds.")
        var idx = 0
        val avRes = AudioVisualVideoAnalyzer.analyzeWav(
            wavFile = wavFile,
            audioModelsDir = tempFolder.root,
            config = AvVideoAnalysisConfig(maxVisualBursts = 2),
            backend = fakeBackend,
            burstFrameExtractor = AvVideoBurstFrameExtractor { req ->
                SampledRgbBurst(
                    framesBytes = ByteArray(req.frameCount * 4 * 4 * 3) { 0x30 },
                    nFrames = req.frameCount,
                    width = 4,
                    height = 4,
                )
            },
            speechTranscriber = { _, _ -> lines.getOrNull(idx++) },
            packStatusOverride = fakePack,
        )
        assertNotNull(avRes)
        assertEquals(AvVideoAnalysisMode.FULL_AUDIO_VISUAL, avRes!!.mode)
        assertEquals("Native AV handle must close immediately (0 leaks)", 1, closeCalls.get())

        // 2. Wire into MediaAttachment -> HarmonyApiClient JSON: keyframes FIRST -> timeline+AV -> user prompt LAST
        val videoAtt = MediaAttachment(
            kind = MediaAttachment.Kind.VIDEO,
            label = "Video (8f)",
            dataUris = List(8) { "data:image/jpeg;base64,KF$it" },
            fps = 0.5,
            frameTimestampsMs = listOf(0L, 2_000L, 4_000L, 6_000L, 8_000L, 10_000L, 12_000L, 16_000L),
            durationMs = 16_000L,
            audioTranscript = avRes.formattedBlock,
            sourceUri = "content://com.harmony.qwen4.provider/videos/panel_clip.mp4",
        )
        val wireJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(
                    WireChatMessage(
                        role = "user",
                        content = "Who spoke on the left while music was playing?",
                        attachments = listOf(videoAtt),
                    ),
                ),
                reasoningEffort = "medium",
                visionMaxTokens = VisionPreset.BALANCED.maxTokens,
                includeHarmonyExtensions = true,
            ),
        )
        val parts = wireJson.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("Expected [video, grounding-text, user-text]", 3, parts.length())
        assertEquals("video", parts.getJSONObject(0).getString("type"))
        assertEquals(8, parts.getJSONObject(0).getJSONArray("frames").length())
        assertFalse("Internal sourceUri must NEVER leak into OpenAI wire JSON", wireJson.toString().contains("content://com.harmony"))

        val groundingText = parts.getJSONObject(1).getString("text")
        assertTrue(groundingText.contains("[Video timeline: 8 frames at 00:00, 00:02, 00:04, 00:06, 00:08, 00:10, 00:12, 00:16 | duration 00:16]"))
        assertTrue(groundingText.contains("[Audio-visual timeline]"))
        assertTrue(groundingText.contains("""[00:02–00:07] Speaker 1 (left): "Let's walk through the benchmark slide." [Music]"""))
        assertTrue(groundingText.contains("""[00:08–00:13] Speaker 2 (right): "Notice the latency cut at twelve seconds.""""))
        assertTrue(groundingText.contains("[00:14–00:16] [Clapping]"))
        assertEquals("Who spoke on the left while music was playing?", parts.getJSONObject(2).getString("text"))

        // 3. Graceful degradation when AV/Voice pack is absent (audioTranscript = null): keyframes + timeline still clean
        val silentVideoAtt = videoAtt.copy(audioTranscript = null)
        val degradedJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "Describe the video.", listOf(silentVideoAtt))),
                reasoningEffort = "medium",
            ),
        )
        val degradedParts = degradedJson.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(3, degradedParts.length())
        assertEquals("video", degradedParts.getJSONObject(0).getString("type"))
        assertTrue(degradedParts.getJSONObject(1).getString("text").startsWith("[Video timeline: 8 frames"))
        assertFalse(degradedParts.getJSONObject(1).getString("text").contains("[Audio-visual timeline]"))
        assertEquals("Describe the video.", degradedParts.getJSONObject(2).getString("text"))

        // 4. Persisted SQLite recalledContext helper preserves video grounding cleanly & idempotently
        val persistedOnce = HarmonyViewModel.buildPersistedRecalledContextWithVideoGrounding(
            recalledContext = "",
            attachments = listOf(videoAtt),
        )
        assertTrue(persistedOnce.contains("[Video timeline: 8 frames"))
        assertTrue(persistedOnce.contains("[Audio-visual timeline]"))
        assertTrue(persistedOnce.contains("Speaker 1 (left)"))
        val persistedTwice = HarmonyViewModel.buildPersistedRecalledContextWithVideoGrounding(
            recalledContext = persistedOnce,
            attachments = listOf(videoAtt),
        )
        assertEquals("Persisting video grounding metadata must be 100% idempotent", persistedOnce, persistedTwice)

        // Photo-only attachment leaves recalledContext untouched
        val photoAtt = MediaAttachment(MediaAttachment.Kind.IMAGE, "Photo", listOf("data:image/jpeg;base64,P0"))
        assertEquals(
            "existing memory",
            HarmonyViewModel.buildPersistedRecalledContextWithVideoGrounding("existing memory", listOf(photoAtt)),
        )
    }

    // =========================================================================
    // (c) VideoZoomToolset Conditional Registration, Security, FPS Clamping & Cap
    // =========================================================================

    @Test
    fun videoZoomConditionalExposureZeroTokensOnNonVideoSecurityFpsClampingAndLoopCap() = runBlocking {
        // 1. Conditional schema inclusion: 0 extra prompt tokens on text-only and photo-only chats!
        val textOnlyChat = listOf(
            ChatMessage(role = "user", content = "Explain Kotlin structured concurrency."),
            ChatMessage(role = "assistant", content = "Structured concurrency ties child coroutines to scopes."),
        )
        val textHandles = HarmonyViewModel.collectActiveVideoHandles(textOnlyChat)
        assertTrue("Text-only chat must have 0 video handles", textHandles.isEmpty())
        assertFalse(HarmonyViewModel.shouldExposeVideoZoomToolForTurn(EndpointMode.LOCAL_NPU, textHandles))

        val photoOnlyChat = listOf(
            ChatMessage(
                role = "user",
                content = "Read this receipt",
                attachments = listOf(
                    MediaAttachment(
                        kind = MediaAttachment.Kind.IMAGE,
                        label = "Photo",
                        dataUris = listOf("data:image/jpeg;base64,IMG"),
                        sourceUri = "content://media/external/images/99",
                    ),
                ),
            ),
        )
        val photoHandles = HarmonyViewModel.collectActiveVideoHandles(photoOnlyChat)
        assertTrue("Photo-only chat must have 0 video handles", photoHandles.isEmpty())
        assertFalse(HarmonyViewModel.shouldExposeVideoZoomToolForTurn(EndpointMode.LOCAL_NPU, photoHandles))

        // Redacted or unsafe/traversal URIs are strictly excluded
        val unsafeVideoChat = listOf(
            ChatMessage(
                role = "user",
                content = "Redacted",
                redacted = true,
                attachments = listOf(
                    MediaAttachment(
                        kind = MediaAttachment.Kind.VIDEO,
                        label = "Video (8f)",
                        dataUris = List(8) { "data:image/jpeg;base64,R$it" },
                        durationMs = 30_000L,
                        sourceUri = "content://media/external/video/1",
                    ),
                ),
            ),
            ChatMessage(
                role = "user",
                content = "Traversal",
                attachments = listOf(
                    MediaAttachment(
                        kind = MediaAttachment.Kind.VIDEO,
                        label = "Bad",
                        dataUris = List(4) { "data:image/jpeg;base64,B$it" },
                        durationMs = 30_000L,
                        sourceUri = "content://media/../etc/passwd",
                    ),
                    MediaAttachment(
                        kind = MediaAttachment.Kind.VIDEO,
                        label = "Remote",
                        dataUris = List(4) { "data:image/jpeg;base64,H$it" },
                        durationMs = 30_000L,
                        sourceUri = "https://attacker.example/clip.mp4",
                    ),
                ),
            ),
        )
        assertTrue(HarmonyViewModel.collectActiveVideoHandles(unsafeVideoChat).isEmpty())

        // Valid attached video enables video_inspect_clip on LOCAL_NPU / CUSTOM_URL (disabled in DEMO_REPLAY)
        val videoMsg = ChatMessage(
            id = "msg_video_turn_1",
            seq = 0,
            role = "user",
            content = "What is written on the whiteboard around 01:12?",
            attachments = listOf(
                MediaAttachment(
                    kind = MediaAttachment.Kind.VIDEO,
                    label = "Video (12f)",
                    dataUris = List(12) { "data:image/jpeg;base64,V$it" },
                    fps = 12.0 / 180.0,
                    frameTimestampsMs = List(12) { it * 15_000L },
                    durationMs = 180_000L,
                    sourceUri = "content://com.android.providers.media.documents/document/video%3A42",
                ),
            ),
        )
        val liveHandles = HarmonyViewModel.collectActiveVideoHandles(listOf(videoMsg))
        assertEquals(1, liveHandles.size)
        assertEquals("video_1", liveHandles.single().videoId)
        assertEquals(180_000L, liveHandles.single().durationMs)
        assertTrue(HarmonyViewModel.shouldExposeVideoZoomToolForTurn(EndpointMode.LOCAL_NPU, liveHandles))
        assertTrue(HarmonyViewModel.shouldExposeVideoZoomToolForTurn(EndpointMode.CUSTOM_URL, liveHandles))
        assertFalse(HarmonyViewModel.shouldExposeVideoZoomToolForTurn(EndpointMode.DEMO_REPLAY, liveHandles))

        // Session fallback restores handle strictly for reloaded messages belonging to the SAME conversation
        val reloadedSameConv = listOf(
            ChatMessage(id = "msg_video_turn_1", seq = 0, role = "user", content = "Turn 1", attachments = emptyList()),
            ChatMessage(id = "msg_follow_up", seq = 2, role = "user", content = "Zoom into 01:12"),
        )
        val reloadedOtherConv = listOf(
            ChatMessage(id = "msg_other_conv_0", seq = 0, role = "user", content = "Text-only chat"),
        )
        val sessionFallback = mapOf("msg_video_turn_1" to liveHandles)
        assertEquals(1, HarmonyViewModel.collectActiveVideoHandles(reloadedSameConv, sessionFallback).size)
        assertTrue(
            "Other conversations must NEVER inherit another chat's video handle",
            HarmonyViewModel.collectActiveVideoHandles(reloadedOtherConv, sessionFallback).isEmpty(),
        )

        // 2. Bounded start_sec / end_sec / fps / frames clamping
        val fpsSchemaProps = VideoZoomToolset.buildOpenAiToolsJson()
            .getJSONObject(0)
            .getJSONObject("function")
            .getJSONObject("parameters")
            .getJSONObject("properties")
        assertTrue("Schema must expose optional fps parameter", fpsSchemaProps.has("fps"))
        assertTrue("Schema must expose start_sec/end_sec/frames", fpsSchemaProps.has("start_sec") && fpsSchemaProps.has("end_sec") && fpsSchemaProps.has("frames"))

        // Normal fps=1.0 over 6s window -> 6 frames
        val fpsNormal = VideoZoomToolset.planZoomWindow(70.0, 76.0, framesRaw = null, durationMs = 180_000L, fpsRaw = 1.0).getOrThrow()
        assertEquals(6, fpsNormal.frameCount)
        assertFalse(fpsNormal.framesClamped)
        assertEquals("01:10.0", fpsNormal.formattedTimestamps.first())
        assertEquals("01:16.0", fpsNormal.formattedTimestamps.last())

        // Huge fps=25.0 & wide 110s span -> window clamped to 30s, fps clamped to 4.0, frames clamped to MAX_ZOOM_FRAMES (8)
        val fpsHigh = VideoZoomToolset.planZoomWindow(10.0, 120.0, framesRaw = null, durationMs = 180_000L, fpsRaw = 25.0).getOrThrow()
        assertTrue(fpsHigh.windowClamped)
        assertEquals(10.0, fpsHigh.clampedStartSec, 1e-6)
        assertEquals(40.0, fpsHigh.clampedEndSec, 1e-6)
        assertTrue(fpsHigh.framesClamped)
        assertEquals(VideoZoomToolset.MAX_ZOOM_FRAMES, fpsHigh.frameCount)

        // Tiny fps=0.05 & tiny 0.2s span -> window clamped to 1.0s, frames clamped to MIN_ZOOM_FRAMES (2)
        val fpsLow = VideoZoomToolset.planZoomWindow(10.0, 10.2, framesRaw = null, durationMs = 180_000L, fpsRaw = 0.05).getOrThrow()
        assertTrue(fpsLow.windowClamped)
        assertTrue(fpsLow.framesClamped)
        assertEquals(VideoZoomToolset.MIN_ZOOM_FRAMES, fpsLow.frameCount)

        // Invalid fps rejected fail-closed
        assertTrue(VideoZoomToolset.planZoomWindow(0.0, 5.0, framesRaw = null, durationMs = 60_000L, fpsRaw = 0.0).isFailure)
        assertTrue(VideoZoomToolset.planZoomWindow(0.0, 5.0, framesRaw = null, durationMs = 60_000L, fpsRaw = -2.0).isFailure)
        assertTrue(VideoZoomToolset.planZoomWindow(0.0, 5.0, framesRaw = null, durationMs = 60_000L, fpsRaw = Double.NaN).isFailure)

        // 3. Path traversal / unknown video rejection + zoomed keyframe wire integration + hard per-turn cap
        val extractionInvocations = AtomicInteger(0)
        val toolset = VideoZoomToolset(
            activeVideosProvider = { liveHandles },
            frameExtractor = ZoomFrameExtractor { _, plan, _ ->
                extractionInvocations.incrementAndGet()
                plan.timestampsMs.mapIndexed { i, ts ->
                    ExtractedZoomFrame(timestampMs = ts, dataUri = "data:image/jpeg;base64,ZOOM$i")
                }
            },
            maxCallsPerTurn = VideoZoomToolset.MAX_CALLS_PER_TURN,
        )
        assertEquals(3, VideoZoomToolset.MAX_CALLS_PER_TURN)
        assertEquals(3, toolset.remainingZoomCalls)

        // Security attacks blocked with 0 frame extractions and without consuming valid zoom budget
        for (badArgs in listOf(
            """{"start_sec":0,"end_sec":5,"video_id":"../../etc/passwd"}""",
            """{"start_sec":0,"end_sec":5,"video_id":"video_99"}""",
            """{"start_sec":0,"end_sec":5,"path":"/sdcard/DCIM/Camera/private.mp4"}""",
            """{"start_sec":0,"end_sec":5,"uri":"file:///data/local/tmp/leak.mp4"}""",
        )) {
            val res = toolset.execute(ParsedMcpToolCall("sec", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject(badArgs)))
            assertTrue("Expected error for $badArgs", res.isError)
            assertFalse("Expected allowed=false for $badArgs", res.allowed)
            assertTrue(res.mediaAttachments.isEmpty())
        }
        assertEquals(0, extractionInvocations.get())

        // Execute 3 valid zoom calls (including fps-driven call #1 via Qwen <tool_call> XML parser!)
        val parsedZoom1 = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"video_inspect_clip","arguments":{"start_sec":70.0,"end_sec":76.0,"fps":1.0}}</tool_call>""",
        ).single()
        val out1 = HarmonyViewModel.executeCappedVideoZoomCall(
            toolset = toolset,
            call = parsedZoom1,
            dispatchCountIncludingCurrent = 1,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertFalse("Zoom #1 must succeed: ${out1.textSummary}", out1.isError)
        assertTrue(out1.allowed)
        assertEquals(1, out1.mediaAttachments.size)
        assertEquals(6, out1.mediaAttachments.single().dataUris.size)
        val out1Json = JSONObject(out1.textSummary)
        assertEquals(1, out1Json.getInt("zoom_calls_used"))
        assertEquals(3, out1Json.getInt("zoom_calls_limit"))
        assertTrue(out1Json.getDouble("effective_fps") > 0.5)

        // Feed zoomed keyframes + <tool_response> into HarmonyApiClient wire format -> frames BEFORE tool_response
        val toolWireReq = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(
                    WireChatMessage(
                        role = "user",
                        content = out1.toQwenToolResponseBlock(),
                        attachments = out1.mediaAttachments,
                    ),
                ),
                reasoningEffort = "medium",
            ),
        )
        val toolParts = toolWireReq.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals("video", toolParts.getJSONObject(0).getString("type"))
        assertTrue(toolParts.getJSONObject(1).getString("text").contains("[Video timeline: 6 frames at 01:10"))
        assertTrue(toolParts.getJSONObject(2).getString("text").contains("<tool_response>"))

        // Calls #2 and #3 succeed and exhaust the 3-call per-turn budget
        val out2 = HarmonyViewModel.executeCappedVideoZoomCall(
            toolset = toolset,
            call = ParsedMcpToolCall("z2", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject("""{"start_sec":10,"end_sec":14,"frames":4}""")),
            dispatchCountIncludingCurrent = 2,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertFalse(out2.isError)
        val out3 = HarmonyViewModel.executeCappedVideoZoomCall(
            toolset = toolset,
            call = ParsedMcpToolCall("z3", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject("""{"start_sec":20,"end_sec":24,"frames":4}""")),
            dispatchCountIncludingCurrent = 3,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertFalse(out3.isError)
        assertEquals(3, extractionInvocations.get())
        assertTrue(toolset.isZoomBudgetExhausted)
        assertEquals(0, toolset.remainingZoomCalls)

        // Call #4 MUST be blocked by both HarmonyViewModel's dispatch cap AND VideoZoomToolset's internal cap (0 extra extractions!)
        val out4VmCap = HarmonyViewModel.executeCappedVideoZoomCall(
            toolset = toolset,
            call = ParsedMcpToolCall("z4", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject("""{"start_sec":30,"end_sec":34,"frames":4}""")),
            dispatchCountIncludingCurrent = 4,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertTrue(out4VmCap.isError)
        assertFalse(out4VmCap.allowed)
        assertEquals("BLOCKED_ZOOM_CALL_LIMIT", out4VmCap.decisionLabel)
        assertTrue(out4VmCap.mediaAttachments.isEmpty())

        val out4DirectCap = toolset.execute(
            ParsedMcpToolCall("z4d", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject("""{"start_sec":30,"end_sec":34,"frames":4}""")),
        )
        assertTrue(out4DirectCap.isError)
        assertFalse(out4DirectCap.allowed)
        assertEquals("BLOCKED_ZOOM_CALL_LIMIT", out4DirectCap.decisionLabel)
        assertEquals("Cap must prevent any 4th frame extraction", 3, extractionInvocations.get())

        // Even malformed spam calls exceeding dispatch cap are hard-stopped by HarmonyViewModel.executeCappedVideoZoomCall
        val freshToolset = VideoZoomToolset(
            activeVideosProvider = { liveHandles },
            frameExtractor = ZoomFrameExtractor { _, _, _ -> emptyList() },
        )
        val cappedSpam = HarmonyViewModel.executeCappedVideoZoomCall(
            toolset = freshToolset,
            call = ParsedMcpToolCall("spam", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP, JSONObject("""{"start_sec":-5,"end_sec":0}""")),
            dispatchCountIncludingCurrent = VideoZoomToolset.MAX_CALLS_PER_TURN + 1,
            ioDispatcher = Dispatchers.Unconfined,
        )
        assertTrue(cappedSpam.isError)
        assertFalse(cappedSpam.allowed)
        assertEquals("BLOCKED_ZOOM_CALL_LIMIT", cappedSpam.decisionLabel)

        // 4. Source-level verification of live HarmonyViewModel wiring (AV + OfflineAudioOrchestrator + VideoZoomToolset)
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("VideoAudioTrackTranscriber.createOrchestratorTranscriber("))
        assertTrue(vmSrc.contains("audioModelsDir = audioDir"))
        assertTrue(vmSrc.contains("audioVisualAnalyzer = AudioVisualVideoAnalyzer"))
        assertTrue(vmSrc.contains("offlineAudioOrchestrator.releaseNativeWeightsOnly()"))
        assertTrue(vmSrc.contains("val turnVideoZoomToolset = VideoZoomToolset("))
        assertTrue(vmSrc.contains("shouldExposeVideoZoomToolForTurn("))
        assertTrue(vmSrc.contains("VideoZoomToolset.isVideoZoomTool(call.rawName)"))
        assertTrue(vmSrc.contains("executeCappedVideoZoomCall("))
        assertTrue(vmSrc.contains("sessionVideoHandlesByMessageId.clear()"))
    }

    // =========================================================================
    // (d) Consumer Settings (5), Catalog (3), & Play Manifest Permission Guards
    // =========================================================================

    @Test
    fun fiveItemSettingsThreeOptionCatalogAndPlaySafeManifestPermissionsRemainUntouched() {
        // 1. 5-Item Consumer Settings strictly untouched
        assertEquals(5, SettingsSurfaceSpec.NORMAL_USER_SECTION_COUNT)
        assertEquals(
            listOf(
                NormalSettingsSection.AI_MODELS,
                NormalSettingsSection.LANGUAGE,
                NormalSettingsSection.APPEARANCE,
                NormalSettingsSection.ABOUT_AND_STORAGE,
                NormalSettingsSection.DEVELOPER_OPTIONS,
            ),
            SettingsSurfaceSpec.NORMAL_USER_SECTIONS,
        )

        // 2. 3-Option Model Catalog strictly untouched
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)
        assertEquals(
            listOf(HarmonyPackId.CORE_AI, HarmonyPackId.VOICE, HarmonyPackId.IMAGE_GENERATION),
            HarmonyPackCatalog.USER_VISIBLE_PACKS.map { it.id },
        )

        // 3. Main AndroidManifest.xml strictly preserves exact 10 declared permissions (12 after Play merge, with normal SET_ALARM) & 0 forbidden!
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)
        val permNodes = doc.getElementsByTagName("uses-permission")
        val declaredPerms = buildList {
            for (i in 0 until permNodes.length) {
                val el = permNodes.item(i) as Element
                add(el.getAttribute("android:name"))
            }
        }
        val expectedMainPerms = listOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "android.permission.RUN_USER_INITIATED_JOBS",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.WAKE_LOCK",
            "android.permission.RECORD_AUDIO",
            "android.permission.MODIFY_AUDIO_SETTINGS",
            "com.android.alarm.permission.SET_ALARM",
        )
        assertEquals(expectedMainPerms, declaredPerms)

        val forbiddenPerms = setOf(
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.REQUEST_INSTALL_PACKAGES",
            "android.permission.CAMERA",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_AUDIO",
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.BIND_ACCESSIBILITY_SERVICE",
            "moe.shizuku.manager.permission.API_V23",
        )
        val forbiddenHits = declaredPerms.filter { it in forbiddenPerms }
        assertEquals("FORBIDDEN_PERMS_COUNT must be 0, found: $forbiddenHits", 0, forbiddenHits.size)
    }
}
