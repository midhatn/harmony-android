// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.VoiceNpuStatus
import com.harmony.qwen4.engine.VoiceNpuStatusResolver
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.InstalledAvVideoPackStatus
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.service.AvVideoBurstAttribution
import com.harmony.qwen4.service.AvVideoDiarizeResult
import com.harmony.qwen4.service.AvVideoDiarizeTurn
import com.harmony.qwen4.service.AvVideoEventSpan
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAvVideoBackend
import com.harmony.qwen4.service.HarmonyAvVideoNative
import com.harmony.qwen4.service.HarmonyAvVideoSession
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.video.AudioVisualVideoAnalyzer
import com.harmony.qwen4.video.AvVideoAnalysisConfig
import com.harmony.qwen4.video.AvVideoAnalysisMode
import com.harmony.qwen4.video.AvVideoBurstFrameExtractor
import com.harmony.qwen4.video.SampledRgbBurst
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import com.harmony.qwen4.video.VideoAudioTranscriptSegment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

/**
 * Comprehensive pure-JVM unit test suite for Harmony v4.1 Android Audio-Visual Video JNI Bridge
 * (Engine PR `#261`), `HARMONY_VOICE_NPU_OFFLOAD` Opt-In Alignment (Engine PR `#263`),
 * `AudioVisualVideoAnalyzer` timeline fusion + graceful degradation, and Option 2 `14.394 MiB`
 * Audio-Visual Video Pack catalog integration.
 */
class V41AvVideoJniAndVoiceOptInUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun buildSyntheticQ4auHeader(
        modelKind: Int,
        sampleRate: Int,
        nTensors: Int = 64,
        nMelBins: Int = 64,
        nFft: Int = 512,
        hopLength: Int = 160,
    ): ByteArray {
        val bb = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("Q4AU".toByteArray(Charsets.US_ASCII))
        bb.putInt(AudioModelCatalog.Q4AU_VERSION_1)
        bb.putInt(modelKind)
        bb.putInt(0x03) // flags
        bb.putInt(nTensors)
        bb.putInt(sampleRate)
        bb.putInt(nMelBins)
        bb.putInt(nFft)
        bb.putInt(hopLength)
        return bb.array()
    }

    private fun synthSinePcm16k(durationMs: Int, freqHz: Double = 380.0, amp: Float = 0.25f): FloatArray {
        val n = (durationMs * VideoAudioTrackTranscriber.TARGET_SAMPLE_RATE_HZ) / 1_000
        return FloatArray(n) { i ->
            (amp * sin(2.0 * PI * freqHz * i.toDouble() / VideoAudioTrackTranscriber.TARGET_SAMPLE_RATE_HZ)).toFloat()
        }
    }

    // =========================================================================
    // 1. V41EngineControls & HarmonyPreferences Voice NPU Opt-In Contract (#263)
    // =========================================================================

    @Test
    fun voiceHexagonNpuOffloadDefaultsOffAndExportsExplicitOneOnlyWhenOptedIn() {
        // Production default: false (fast CPU NEON 0.10-0.51 RTF)
        assertFalse(VoiceNpuStatusResolver.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD)
        assertFalse(HarmonyPreferences.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD)

        // Exact env-value contract matching q4_audio_npu_env_enabled() in Engine PR #263:
        // "1" on explicit opt-in (NEVER "auto", which Engine PR #263 resolves to false!), "0" otherwise.
        assertEquals("1", VoiceNpuStatusResolver.ENV_ENABLED)
        assertEquals("0", VoiceNpuStatusResolver.ENV_CPU_ONLY)
        assertEquals("0", VoiceNpuStatusResolver.resolveEnvValue(offloadEnabled = false, forceCpuFallback = false))
        assertEquals("0", VoiceNpuStatusResolver.resolveEnvValue(offloadEnabled = false, forceCpuFallback = true))
        assertEquals("1", VoiceNpuStatusResolver.resolveEnvValue(offloadEnabled = true, forceCpuFallback = false))
        assertNotEquals("auto", VoiceNpuStatusResolver.resolveEnvValue(offloadEnabled = true, forceCpuFallback = false))
        assertEquals("0", VoiceNpuStatusResolver.resolveEnvValue(offloadEnabled = true, forceCpuFallback = true))

        // HarmonyEngineService.StartConfig defaults to offload=false -> exports "0"
        val defaultCfg = HarmonyEngineService.StartConfig(
            modelPath = "", engramPath = "", tokenizerPath = "", dflash2Path = "", visionPath = "",
            bindHost = "127.0.0.1", port = 8080, apiKey = "", maxContext = 32_768,
            ramBudgetMb = 0, enableShortlist = true, moeTier2Mode = "dma40",
        )
        assertFalse(defaultCfg.voiceHexagonNpuOffloadEnabled)
        val defaultEnv = HarmonyEngineService.buildV11EnvPlan(defaultCfg, memTotalMb = 12_288L)
        assertEquals("0", defaultEnv[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])

        // Explicit opt-in exports "1"
        val optInEnv = HarmonyEngineService.buildV11EnvPlan(
            defaultCfg.copy(voiceHexagonNpuOffloadEnabled = true, forceCpuFallback = false),
            memTotalMb = 12_288L,
        )
        assertEquals("1", optInEnv[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])

        // Forced CPU fallback overrides explicit opt-in back to "0"
        val forcedCpuEnv = HarmonyEngineService.buildV11EnvPlan(
            defaultCfg.copy(voiceHexagonNpuOffloadEnabled = true, forceCpuFallback = true),
            memTotalMb = 12_288L,
        )
        assertEquals("0", forcedCpuEnv[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])

        // OfflineAudioOrchestrator defaults to offload=false
        val dummyAudioBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = false
            override val unavailableReason: String = "host jvm"
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 0L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = -1
            override fun getCapabilities(handle: Long): String = "{}"
        }
        val orch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("aud_optin_models"),
            scratchDir = tempFolder.newFolder("aud_optin_scratch"),
            backend = dummyAudioBackend,
        )
        assertFalse("Orchestrator must default to fast CPU NEON (offload=false)", orch.isVoiceHexagonNpuOffloadEnabled())
        assertEquals(
            VoiceNpuStatus.DISABLED_CPU_ONLY,
            VoiceNpuStatusResolver.resolve(
                offloadEnabled = orch.isVoiceHexagonNpuOffloadEnabled(),
                audioNativeLoaded = true,
                audioNpuHmxSupported = true,
                hasCdsprpc = true,
                forceCpuFallback = false,
            ),
        )
    }

    // =========================================================================
    // 2. Exact 5-Method HarmonyAvVideoNative JNI Reflection & Lifecycle Audit
    // =========================================================================

    @Test
    fun harmonyAvVideoNativeExportsMatchQ4AvVideoJniCExactlyWithZeroSignatureMismatch() {
        assertEquals("harmony_av_video_engine", HarmonyAvVideoNative.NATIVE_LIB_NAME)
        assertEquals(5, HarmonyAvVideoNative.EXPECTED_JNI_EXPORT_COUNT)

        val nativeMethods = HarmonyAvVideoNative::class.java.declaredMethods
            .filter { Modifier.isNative(it.modifiers) }
            .associateBy { it.name }

        assertEquals(
            "HarmonyAvVideoNative must declare exactly 5 native JNI exports matching q4_av_video_jni.c",
            setOf(
                "nativeOpen",
                "nativeClose",
                "nativeGetCapabilities",
                "nativeAnalyzeWavJson",
                "nativeAttributeBurstJson",
            ),
            nativeMethods.keys,
        )

        // 1. nativeOpen(cedPath, camppPath, yunetPath, lrasdPath, nThreads): Long
        val mOpen = HarmonyAvVideoNative::class.java.getDeclaredMethod(
            "nativeOpen",
            String::class.java,
            String::class.java,
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mOpen.modifiers) && Modifier.isNative(mOpen.modifiers))
        assertEquals(Long::class.javaPrimitiveType, mOpen.returnType)

        // 2. nativeClose(handle): Unit
        val mClose = HarmonyAvVideoNative::class.java.getDeclaredMethod(
            "nativeClose",
            Long::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mClose.modifiers) && Modifier.isNative(mClose.modifiers))
        assertEquals(Void.TYPE, mClose.returnType)

        // 3. nativeGetCapabilities(handle): String
        val mCaps = HarmonyAvVideoNative::class.java.getDeclaredMethod(
            "nativeGetCapabilities",
            Long::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mCaps.modifiers) && Modifier.isNative(mCaps.modifiers))
        assertEquals(String::class.java, mCaps.returnType)

        // 4. nativeAnalyzeWavJson(handle, wavPath, maxSpeakers): String
        val mAnalyze = HarmonyAvVideoNative::class.java.getDeclaredMethod(
            "nativeAnalyzeWavJson",
            Long::class.javaPrimitiveType,
            String::class.java,
            Int::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mAnalyze.modifiers) && Modifier.isNative(mAnalyze.modifiers))
        assertEquals(String::class.java, mAnalyze.returnType)

        // 5. nativeAttributeBurstJson(handle, framesBytes, nFrames, width, height, channels, isBgr, pcm16, sampleRate, speakerId): String
        val mBurst = HarmonyAvVideoNative::class.java.getDeclaredMethod(
            "nativeAttributeBurstJson",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            ShortArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mBurst.modifiers) && Modifier.isNative(mBurst.modifiers))
        assertEquals(String::class.java, mBurst.returnType)

        // ProGuard rule preserves HarmonyAvVideoNative JNI methods under R8 release builds
        val proguardSrc = resolveAppFile("proguard-rules.pro").readText()
        assertTrue(
            "proguard-rules.pro must preserve HarmonyAvVideoNative native methods",
            proguardSrc.contains("com.harmony.qwen4.service.HarmonyAvVideoNative"),
        )

        // Fail-closed behavior on host JVM when libharmony_av_video_engine.so is absent
        assertFalse(HarmonyAvVideoNative.isLibraryAvailable())
        assertEquals(0L, HarmonyAvVideoNative.safeOpen(null, "/tmp/campp.q4aud", null, null, 4))
        HarmonyAvVideoNative.safeClose(0L)
        assertFalse(HarmonyAvVideoNative.parseCapabilitiesJson(HarmonyAvVideoNative.safeGetCapabilities(1L)).ready)
        assertFalse(HarmonyAvVideoNative.parseAnalyzeWavJson(HarmonyAvVideoNative.safeAnalyzeWavJson(1L, "test.wav", 4)).ok)
        assertTrue(
            HarmonyAvVideoNative.parseAttributeBurstJson(
                HarmonyAvVideoNative.safeAttributeBurstJson(
                    handle = 1L,
                    framesBytes = ByteArray(12),
                    nFrames = 1,
                    width = 2,
                    height = 2,
                    channels = 3,
                    isBgr = false,
                    pcm16 = ShortArray(160),
                    sampleRate = 16_000,
                    speakerId = 1,
                ),
            ).abstained,
        )
    }

    @Test
    fun harmonyAvVideoSessionDrainsInFlightCallsAndClosesHandleStrictlyOnce() {
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val closeCalls = AtomicInteger(0)

        val slowBackend = object : HarmonyAvVideoBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(cedPath: String?, camppPath: String?, faceDetPath: String?, lrasdPath: String?, nThreads: Int): Long = 99L
            override fun close(handle: Long) {
                closeCalls.incrementAndGet()
            }
            override fun getCapabilities(handle: Long): String =
                """{"ready":true,"ced":true,"campp":true,"facedet":true,"lrasd":true,"embed_dim":512,"n_classes":527}"""
            override fun analyzeWavJson(handle: Long, wavPath: String, maxSpeakers: Int): String {
                entered.countDown()
                allowFinish.await(5, TimeUnit.SECONDS)
                return """{"n_speakers":1,"noise_floor_db":-58.0,"turns":[],"events":[]}"""
            }
            override fun attributeBurstJson(
                handle: Long, framesBytes: ByteArray, nFrames: Int, width: Int, height: Int,
                channels: Int, isBgr: Boolean, pcm16: ShortArray, sampleRate: Int, speakerId: Int,
            ): String = """{"speaker_id":1,"n_faces":0,"n_shot_cuts":0,"active_face_idx":-1,"active_score":0.0,"margin":0.0,"abstained":true,"position":"","x_pct":-1}"""
        }

        val session = HarmonyAvVideoSession.openOrNull(
            camppPath = "campp.q4aud",
            backend = slowBackend,
        )!!
        assertTrue(session.isOpen)
        val caps = session.getCapabilities()
        assertTrue(caps.ready && caps.canDiarize && caps.canAttributeVisualBursts)
        assertEquals(512, caps.embedDim)
        assertEquals(527, caps.nClasses)

        var workerResult: AvVideoDiarizeResult? = null
        val worker = Thread {
            workerResult = session.analyzeWav("sample.wav", maxSpeakers = 4)
        }
        worker.start()
        assertTrue("Worker should enter analyzeWav", entered.await(3, TimeUnit.SECONDS))

        // Start close() on another thread while analyzeWav is in-flight: must NOT close yet!
        val closer = Thread { session.close() }
        closer.start()
        Thread.sleep(60)
        assertEquals("close() must drain active native call before freeing handle", 0, closeCalls.get())

        allowFinish.countDown()
        worker.join(3_000)
        closer.join(3_000)

        assertTrue(workerResult?.ok == true)
        assertFalse(session.isOpen)
        assertEquals("Handle must be closed exactly once", 1, closeCalls.get())

        // Idempotent second close and fail-closed post-close queries
        session.close()
        assertEquals(1, closeCalls.get())
        assertFalse(session.getCapabilities().ready)
        assertFalse(session.analyzeWav("sample.wav").ok)
        assertTrue(session.attributeBurst(ByteArray(12), 1, 2, 2, 3, false, ShortArray(160), 16_000, 1).abstained)
    }

    // =========================================================================
    // 3. AudioVisualVideoAnalyzer Fusion, Fail-Closed Abstention & Fallback
    // =========================================================================

    @Test
    fun audioVisualVideoAnalyzerFusesMultiSpeakerArEnSoundscapeVisualAttributionAndProsody() = runBlocking {
        val wavFile = File(tempFolder.root, "dialogue_16k.wav")
        // 16 s synthetic speech waveform written as 0600 16 kHz mono PCM16 WAV
        VideoAudioTrackTranscriber.writeFloatPcmToWav0600(
            samples = synthSinePcm16k(16_000, freqHz = 360.0, amp = 0.28f),
            wavFile = wavFile,
        )
        val parsedHdr = VideoAudioTrackTranscriber.parseMonoPcm16WavHeader(wavFile)
        assertNotNull(parsedHdr)
        assertEquals(16_000, parsedHdr!!.sampleRateHz)
        assertEquals(1, parsedHdr.channels)
        assertEquals(16, parsedHdr.bitsPerSample)
        assertEquals(16_000L, parsedHdr.durationMs)

        // Verify direct random-access WAV window slicing matches exact sample count
        val oneSecSlice = VideoAudioTrackTranscriber.readWavPcm16WindowShortArray(wavFile, 2_000L, 3_000L)
        assertEquals(16_000, oneSecSlice.size)

        val closeCalls = AtomicInteger(0)
        val burstSpeakerIds = mutableListOf<Int>()
        val fakeAvBackend = object : HarmonyAvVideoBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(cedPath: String?, camppPath: String?, yunetPath: String?, lrasdPath: String?, nThreads: Int): Long = 77L
            override fun close(handle: Long) {
                closeCalls.incrementAndGet()
            }
            override fun getCapabilities(handle: Long): String =
                """{"ready":true,"ced":true,"campp":true,"yunet":true,"lrasd":true,"embed_dim":512,"n_classes":527}"""
            override fun analyzeWavJson(handle: Long, wavPath: String, maxSpeakers: Int): String = """
                {
                  "n_speakers": 3,
                  "noise_floor_db": -52.40,
                  "turns": [
                    {"start_ms": 2000, "end_ms": 7000, "speaker_id": 1, "snr_db": 24.50, "delivery": "", "events": "Music (0.84)"},
                    {"start_ms": 7500, "end_ms": 12000, "speaker_id": 2, "snr_db": 21.10, "delivery": "loud/animated", "events": "Laughter (0.71)"},
                    {"start_ms": 12200, "end_ms": 13500, "speaker_id": 3, "snr_db": 6.20, "delivery": "snr-suppressed", "events": ""}
                  ],
                  "events": [
                    {"start_ms": 1000, "end_ms": 7200, "score": 0.8400, "label": "Music"},
                    {"start_ms": 14000, "end_ms": 15800, "score": 0.7900, "label": "Clapping"}
                  ]
                }
            """.trimIndent()

            override fun attributeBurstJson(
                handle: Long, framesBytes: ByteArray, nFrames: Int, width: Int, height: Int,
                channels: Int, isBgr: Boolean, pcm16: ShortArray, sampleRate: Int, speakerId: Int,
            ): String {
                burstSpeakerIds += speakerId
                return when (speakerId) {
                    1 -> """{"speaker_id":1,"n_faces":2,"n_shot_cuts":0,"active_face_idx":0,"active_score":1.42,"margin":0.95,"abstained":false,"position":"left","x_pct":26}"""
                    // Speaker 2 intentionally fails margin check (< 0.35) -> must abstain fail-closed!
                    2 -> """{"speaker_id":2,"n_faces":2,"n_shot_cuts":1,"active_face_idx":1,"active_score":0.80,"margin":0.18,"abstained":false,"position":"right","x_pct":74}"""
                    else -> """{"speaker_id":$speakerId,"n_faces":0,"n_shot_cuts":0,"active_face_idx":-1,"active_score":0.0,"margin":0.0,"abstained":true,"position":"","x_pct":-1}"""
                }
            }
        }

        val fakePack = InstalledAvVideoPackStatus(
            cedFile = File(tempFolder.root, AudioModelCatalog.V41_AV_CED_TINY_FILENAME),
            camppFile = File(tempFolder.root, AudioModelCatalog.V41_AV_CAMPP_FILENAME),
            faceDetFile = File(tempFolder.root, AudioModelCatalog.V5_AV_FACEDET_FILENAME),
            lrasdFile = File(tempFolder.root, AudioModelCatalog.V41_AV_LRASD_FILENAME),
            cedValid = true,
            camppValid = true,
            faceDetValid = true,
            lrasdValid = true,
        )

        val burstExtractor = AvVideoBurstFrameExtractor { req ->
            // Tiny valid 25-frame RGB burst
            SampledRgbBurst(
                framesBytes = ByteArray(req.frameCount * 4 * 4 * 3) { 0x40 },
                nFrames = req.frameCount,
                width = 4,
                height = 4,
                channels = 3,
                isBgr = false,
            )
        }

        var asrCallIdx = 0
        val bilingualLines = listOf(
            "أَهْلًا وَسَهْلًا بكم في الحلقة",
            "Welcome back to the live demo!",
            "One quick closing note.",
        )

        val result = AudioVisualVideoAnalyzer.analyzeWav(
            wavFile = wavFile,
            audioModelsDir = tempFolder.root,
            config = AvVideoAnalysisConfig(maxVisualBursts = 2),
            backend = fakeAvBackend,
            burstFrameExtractor = burstExtractor,
            speechTranscriber = { _, sr ->
                assertEquals(16_000, sr)
                bilingualLines.getOrNull(asrCallIdx++)
            },
            packStatusOverride = fakePack,
        )

        assertNotNull(result)
        assertEquals(AvVideoAnalysisMode.FULL_AUDIO_VISUAL, result!!.mode)
        assertEquals("Native session must be closed immediately (0 MB idle RAM)", 1, closeCalls.get())
        assertEquals("Cluster-anchored bursts must be capped at 2 turns (Speaker 1 & 2)", listOf(1, 2), burstSpeakerIds)
        assertEquals("Only Speaker 1 passed margin >= 0.35; Speaker 2 MUST abstain fail-closed", setOf(1), result.burstAttributions.keys)

        val block = result.formattedBlock
        assertTrue(block.startsWith("[Audio-visual timeline]"))
        // Exact grounded turn format: [00:02–00:07] Speaker 1 (left): "..." [Music]
        assertTrue(
            "Expected grounded Speaker 1 (left) AR line with [Music], got:\n$block",
            block.contains("""[00:02–00:07] Speaker 1 (left): "أَهْلًا وَسَهْلًا بكم في الحلقة" [Music]"""),
        )
        // Speaker 2 abstained -> NO "(right)" hallucination, keeps SNR-clean [loud/animated] + [Laughter]
        assertTrue(
            "Expected abstained Speaker 2 EN line with [loud/animated] [Laughter], got:\n$block",
            block.contains("""[00:08–00:12] Speaker 2: "Welcome back to the live demo!" [loud/animated] [Laughter]"""),
        )
        assertFalse("Abstained Speaker 2 must NOT emit (right)", block.contains("Speaker 2 (right)"))
        // Speaker 3 had snr-suppressed delivery -> MUST NOT leak "snr-suppressed" into prompt!
        assertFalse("snr-suppressed delivery must be hidden from grounded prompt", block.contains("snr-suppressed"))
        assertTrue(block.contains("""[00:12–00:14] Speaker 3: "One quick closing note.""""))
        // Standalone non-speech soundscape event appended chronologically
        assertTrue("Expected standalone [Clapping] span, got:\n$block", block.contains("[00:14–00:16] [Clapping]"))
    }

    @Test
    fun failClosedAbstentionAndRgbBgrPackingWorkDeterministically() {
        // Explicit abstained=true suppresses position even if JSON includes a position string
        val a1 = HarmonyAvVideoNative.parseAttributeBurstJson(
            """{"speaker_id":1,"n_faces":2,"n_shot_cuts":0,"active_face_idx":0,"active_score":1.5,"margin":0.9,"abstained":true,"position":"left","x_pct":20}""",
        )
        assertTrue(a1.abstained)
        assertFalse(a1.isAttributed)
        assertNull(a1.effectivePosition)

        // Negative active_score fails closed
        val a2 = HarmonyAvVideoNative.parseAttributeBurstJson(
            """{"speaker_id":1,"n_faces":1,"n_shot_cuts":0,"active_face_idx":0,"active_score":-0.12,"margin":-0.12,"abstained":false,"position":"center","x_pct":50}""",
        )
        assertTrue(a2.abstained)
        assertFalse(a2.isAttributed)

        // Single-face positive active_score passes even with margin == active_score
        val a3 = HarmonyAvVideoNative.parseAttributeBurstJson(
            """{"speaker_id":1,"n_faces":1,"n_shot_cuts":0,"active_face_idx":0,"active_score":0.22,"margin":0.22,"abstained":false,"position":"center","x_pct":49}""",
        )
        assertFalse(a3.abstained)
        assertTrue(a3.isAttributed)
        assertEquals("center", a3.effectivePosition)

        // Multi-face margin < 0.35 fails closed
        val a4 = HarmonyAvVideoNative.parseAttributeBurstJson(
            """{"speaker_id":2,"n_faces":2,"n_shot_cuts":0,"active_face_idx":1,"active_score":1.10,"margin":0.34,"abstained":false,"position":"right","x_pct":78}""",
        )
        assertTrue(a4.abstained)
        assertFalse(a4.isAttributed)

        // RGB vs BGR packing verification
        val argb = intArrayOf(0xFF112233.toInt(), 0xFF445566.toInt())
        val rgb = ByteArray(6)
        AudioVisualVideoAnalyzer.packArgbPixelsToRgbBytes(argb, rgb, dstOffset = 0, isBgr = false)
        assertEquals(listOf(0x11, 0x22, 0x33, 0x44, 0x55, 0x66), rgb.map { it.toInt() and 0xFF })

        val bgr = ByteArray(6)
        AudioVisualVideoAnalyzer.packArgbPixelsToRgbBytes(argb, bgr, dstOffset = 0, isBgr = true)
        assertEquals(listOf(0x33, 0x22, 0x11, 0x66, 0x55, 0x44), bgr.map { it.toInt() and 0xFF })
    }

    @Test
    fun audioVisualVideoAnalyzerGracefullyDegradesToPureSpeechWhenLibOrPackAbsentOrNativeFails() = runBlocking {
        val wavFile = File(tempFolder.root, "fallback_speech.wav")
        VideoAudioTrackTranscriber.writeFloatPcmToWav0600(
            samples = synthSinePcm16k(4_000, freqHz = 420.0, amp = 0.25f),
            wavFile = wavFile,
        )
        val emptyModelsDir = tempFolder.newFolder("empty_av_models")

        // Case A: libharmony_av_video_engine.so absent on host JVM -> pure speech fallback, 0 crashes
        val openCallsA = AtomicInteger(0)
        val unavailableBackend = object : HarmonyAvVideoBackend {
            override val isAvailable: Boolean = false
            override val unavailableReason: String = "missing .so"
            override fun open(cedPath: String?, camppPath: String?, yunetPath: String?, lrasdPath: String?, nThreads: Int): Long {
                openCallsA.incrementAndGet()
                return 0L
            }
            override fun close(handle: Long) {}
            override fun getCapabilities(handle: Long): String = """{"ready":false}"""
            override fun analyzeWavJson(handle: Long, wavPath: String, maxSpeakers: Int): String = """{"error":"unavailable"}"""
            override fun attributeBurstJson(
                handle: Long, framesBytes: ByteArray, nFrames: Int, width: Int, height: Int,
                channels: Int, isBgr: Boolean, pcm16: ShortArray, sampleRate: Int, speakerId: Int,
            ): String = """{"error":"unavailable"}"""
        }
        val resA = AudioVisualVideoAnalyzer.analyzeWav(
            wavFile = wavFile,
            audioModelsDir = emptyModelsDir,
            backend = unavailableBackend,
            speechTranscriber = { _, _ -> "Graceful offline transcript" },
        )
        assertNotNull(resA)
        assertEquals(AvVideoAnalysisMode.FALLBACK_SPEECH_ONLY, resA!!.mode)
        assertEquals(0, openCallsA.get())
        assertTrue(resA.formattedBlock.startsWith("[Audio transcript]"))
        assertTrue(resA.formattedBlock.contains("Graceful offline transcript"))

        // Case B: library available, but 4 .q4aud files absent on disk -> pure speech fallback, 0 crashes
        val openCallsB = AtomicInteger(0)
        val availableButUnused = object : HarmonyAvVideoBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(cedPath: String?, camppPath: String?, yunetPath: String?, lrasdPath: String?, nThreads: Int): Long {
                openCallsB.incrementAndGet()
                return 1L
            }
            override fun close(handle: Long) {}
            override fun getCapabilities(handle: Long): String = """{"ready":true}"""
            override fun analyzeWavJson(handle: Long, wavPath: String, maxSpeakers: Int): String = """{"error":"diarize_failed"}"""
            override fun attributeBurstJson(
                handle: Long, framesBytes: ByteArray, nFrames: Int, width: Int, height: Int,
                channels: Int, isBgr: Boolean, pcm16: ShortArray, sampleRate: Int, speakerId: Int,
            ): String = """{"error":"burst_failed"}"""
        }
        assertFalse(AudioVisualVideoAnalyzer.isNativePipelineReady(emptyModelsDir, backend = availableButUnused))
        val resB = AudioVisualVideoAnalyzer.analyzeWav(
            wavFile = wavFile,
            audioModelsDir = emptyModelsDir,
            backend = availableButUnused,
            speechTranscriber = { _, _ -> "Fallback when pack missing" },
        )
        assertNotNull(resB)
        assertEquals(AvVideoAnalysisMode.FALLBACK_SPEECH_ONLY, resB!!.mode)
        assertEquals(0, openCallsB.get())
        assertTrue(resB.formattedBlock.contains("Fallback when pack missing"))

        // Case C: nativeAnalyzeWavJson fails -> closes handle cleanly & degrades to pure speech
        val closeCallsC = AtomicInteger(0)
        val failingDiarizeBackend = object : HarmonyAvVideoBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(cedPath: String?, camppPath: String?, yunetPath: String?, lrasdPath: String?, nThreads: Int): Long = 55L
            override fun close(handle: Long) { closeCallsC.incrementAndGet() }
            override fun getCapabilities(handle: Long): String = """{"ready":true,"campp":true}"""
            override fun analyzeWavJson(handle: Long, wavPath: String, maxSpeakers: Int): String = """{"error":"diarize_failed"}"""
            override fun attributeBurstJson(
                handle: Long, framesBytes: ByteArray, nFrames: Int, width: Int, height: Int,
                channels: Int, isBgr: Boolean, pcm16: ShortArray, sampleRate: Int, speakerId: Int,
            ): String = """{"error":"burst_failed"}"""
        }
        val resC = AudioVisualVideoAnalyzer.analyzeWav(
            wavFile = wavFile,
            audioModelsDir = emptyModelsDir,
            backend = failingDiarizeBackend,
            preTranscribedSegments = listOf(VideoAudioTranscriptSegment(0L, 4_000L, "Pre-transcribed fallback")),
            packStatusOverride = InstalledAvVideoPackStatus(
                camppFile = File(emptyModelsDir, AudioModelCatalog.V41_AV_CAMPP_FILENAME),
                camppValid = true,
            ),
        )
        assertNotNull(resC)
        assertEquals(AvVideoAnalysisMode.FALLBACK_SPEECH_ONLY, resC!!.mode)
        assertEquals("Handle must still be closed on native diarization error", 1, closeCallsC.get())
        assertTrue(resC.formattedBlock.contains("Pre-transcribed fallback"))

        // Case D: CancellationException inside transcribeWavTimeWindows propagates cleanly
        var cancelled = false
        try {
            VideoAudioTrackTranscriber.transcribeWavTimeWindows(
                wavFile = wavFile,
                windowsMs = listOf(0L to 2_000L, 2_000L to 4_000L),
            ) { _, _ -> throw CancellationException("cancelled") }
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException must propagate from transcribeWavTimeWindows", cancelled)
    }

    // =========================================================================
    // 4. AudioModelCatalog 14.394 MiB SHA-256 Integrity & 3-Pack / 5-Settings Guard
    // =========================================================================

    @Test
    fun audioModelCatalogBundlesExact14394MiBAvVideoPackUnderOption2Preserving3PacksAnd5Settings() {
        // Exact 4 clean-license Q4AU v1 model kinds (6, 7, 9, 10 — WIDER-FACE YuNet kind=8 purged!)
        assertEquals(6, AudioModelKind.AV_CED_TINY.headerCode)
        assertEquals(7, AudioModelKind.AV_CAMPP.headerCode)
        assertEquals(10, AudioModelKind.AV_FACEDET.headerCode)
        assertEquals(9, AudioModelKind.AV_LRASD.headerCode)
        assertNull("Purged WIDER-FACE YuNet (model_kind=8) MUST return null fail-closed", AudioModelKind.fromHeaderCode(8))
        assertTrue(AudioModelKind.AV_CED_TINY.isAvVideo)
        assertTrue(AudioModelKind.AV_CAMPP.isAvVideo)
        assertTrue(AudioModelKind.AV_FACEDET.isAvVideo)
        assertTrue(AudioModelKind.AV_LRASD.isAvVideo)
        assertFalse(AudioModelKind.AV_FACEDET.requiresPositiveSampleRate)
        assertTrue(AudioModelKind.AV_CED_TINY.requiresPositiveSampleRate)

        // Exact filenames, byte sizes & SHA-256 digests for v5.0 clean-license AV Video pack
        assertEquals(4, AudioModelCatalog.AV_VIDEO_PACK_ARTIFACTS.size)
        assertEquals(6_072_064L, AudioModelCatalog.V41_AV_CED_TINY_ARTIFACT.sizeBytes)
        assertEquals(
            "e65b8793796edec474e334efb5bb1f17d4914b0cce96efa8e11c497bab59302a",
            AudioModelCatalog.V41_AV_CED_TINY_ARTIFACT.sha256,
        )
        assertEquals(8_001_344L, AudioModelCatalog.V41_AV_CAMPP_ARTIFACT.sizeBytes)
        assertEquals(
            "4e84ab9ac0a4a5acb0c2d406448fc993253325118bdb1f3a7947fea4c028cc5d",
            AudioModelCatalog.V41_AV_CAMPP_ARTIFACT.sha256,
        )
        assertEquals(108_544L, AudioModelCatalog.V5_AV_FACEDET_ARTIFACT.sizeBytes)
        assertEquals(
            "4f31e02511978cbe30480c56fe5ca6f7e98ed34f5334010f69d312b9d3c2b182",
            AudioModelCatalog.V5_AV_FACEDET_ARTIFACT.sha256,
        )
        assertEquals(934_656L, AudioModelCatalog.V41_AV_LRASD_ARTIFACT.sizeBytes)
        assertEquals(
            "4ca04a4be659a91ec94b618db142a1e00661365fd8e27c8607e441938a50f7a3",
            AudioModelCatalog.V41_AV_LRASD_ARTIFACT.sha256,
        )

        // Exact total = 15,116,608 B = 14.416 MiB
        assertEquals(15_116_608L, AudioModelCatalog.AV_VIDEO_PACK_TOTAL_BYTES)
        assertEquals(15_116_608L, AudioModelCatalog.AV_VIDEO_PACK_ARTIFACTS.sumOf { it.sizeBytes })
        val mib = AudioModelCatalog.AV_VIDEO_PACK_TOTAL_BYTES / (1024.0 * 1024.0)
        assertEquals(14.416, mib, 0.001)

        // Transparently bundled inside Option 2 (Voice & Video Audio Pack): 10 clean-license artifacts total
        val voiceArtifacts = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.VOICE)
        assertEquals(10, voiceArtifacts.size)
        assertTrue(voiceArtifacts.all { it.role == ModelRole.AUDIO_PACK })
        assertTrue(voiceArtifacts.all { ModelCatalog.isAllowedDownloadUrl(it.downloadUrl) })
        assertEquals(AudioModelCatalog.DEFAULT_VOICE_BUNDLE_TOTAL_BYTES, voiceArtifacts.sumOf { it.sizeBytes })
        assertEquals(401_664_726L, AudioModelCatalog.DEFAULT_VOICE_BUNDLE_TOTAL_BYTES)

        // OFFICIAL_PACKS stays strictly 1 (Cohere Transcribe 2.0 Nano ASR; Android native offline TTS)
        assertEquals(1, AudioModelCatalog.OFFICIAL_PACKS.size)

        // 3-Option Model Catalog & 5-Item Consumer Settings strictly preserved!
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)
        assertEquals(
            listOf(HarmonyPackId.CORE_AI, HarmonyPackId.VOICE, HarmonyPackId.IMAGE_GENERATION),
            HarmonyPackCatalog.USER_VISIBLE_PACKS.map { it.id },
        )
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

        // Binary validation accepts all 4 Q4AU v1 kinds (including metrika-labs/FaceDetector with sample_rate = 0!)
        // and rejects tampered official filenames via pinned SHA-256!
        val dir = tempFolder.newFolder("av_validate")
        val faceDetHdr = buildSyntheticQ4auHeader(
            modelKind = AudioModelKind.AV_FACEDET.headerCode,
            sampleRate = 0,
            nTensors = 68,
            nMelBins = 0,
            nFft = 0,
            hopLength = 0,
        )
        val faceDetBinVal = HarmonyBinaryValidator.validateBytes(
            headerBytes = faceDetHdr,
            fileName = AudioModelCatalog.V5_AV_FACEDET_FILENAME,
            expectedRole = ModelRole.AUDIO_PACK,
        )
        assertTrue("HarmonyBinaryValidator must accept FaceDetector Q4AU v1 (sample_rate=0): ${faceDetBinVal.errorMessage}", faceDetBinVal.valid)

        val tamperedFaceDet = File(dir, AudioModelCatalog.V5_AV_FACEDET_FILENAME).apply { writeBytes(faceDetHdr) }
        assertFalse(
            "Tampered official facedet_metrika_small_q8.q4aud must fail pinned SHA-256 check",
            AudioModelCatalog.validateAvVideoPackFile(tamperedFaceDet, AudioModelKind.AV_FACEDET).valid,
        )
        val faceDetSyntheticSha = AudioModelCatalog.computeFileSha256(tamperedFaceDet)
        assertTrue(
            "Explicit matching SHA-256 override validates FaceDetector Q4AU v1 cleanly",
            AudioModelCatalog.validateAvVideoPackFile(tamperedFaceDet, AudioModelKind.AV_FACEDET, expectedSha256Override = faceDetSyntheticSha).valid,
        )

        // Optional local real-artifact integrity check when HARMONY_REAL_AV_VIDEO_PACK_DIR is set (zero hardcoded local paths!)
        val realPackDirEnv = System.getenv("HARMONY_REAL_AV_VIDEO_PACK_DIR")?.trim().orEmpty()
        if (realPackDirEnv.isNotEmpty()) {
            val realDir = File(realPackDirEnv)
            if (realDir.isDirectory) {
                val realStatus = AudioModelCatalog.inspectInstalledAvVideoPack(realDir)
                assertTrue("Real ced_tiny_q8.q4aud must verify SHA-256 + Q4AU header", realStatus.cedValid)
                assertTrue("Real campp_voxceleb_q8.q4aud must verify SHA-256 + Q4AU header", realStatus.camppValid)
                assertTrue("Real facedet_metrika_small_q8.q4aud must verify SHA-256 + Q4AU header", realStatus.faceDetValid)
                assertTrue("Real lrasd_q8.q4aud must verify SHA-256 + Q4AU header", realStatus.lrasdValid)
                assertTrue("All 4 real AV Video Pack files must verify complete", realStatus.isCompletePackReady)
            }
        }
    }
}
