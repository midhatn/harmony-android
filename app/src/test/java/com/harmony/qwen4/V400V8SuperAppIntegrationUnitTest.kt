// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.LocalScrubbingNotesStore
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.Supertonic3StepMode
import com.harmony.qwen4.data.TtsVoiceQualityMode
import com.harmony.qwen4.data.UserNotesClient
import com.harmony.qwen4.data.UserNotesHttpTransport
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.ocr.OcrContainerFormat
import com.harmony.qwen4.ocr.QuranMushafPipeline
import com.harmony.qwen4.ocr.QuranTajweedAnnotationResult
import com.harmony.qwen4.ocr.QuranTajweedEndpointClient
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.HarmonyImageService
import com.harmony.qwen4.service.PcmChunkCallback
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.devSupertonic3Fast5Label
import com.harmony.qwen4.ui.devSupertonic3Hq8Label
import com.harmony.qwen4.ui.devSupertonic3StepsSubtitle
import com.harmony.qwen4.ui.devSupertonic3StepsTitle
import com.harmony.qwen4.ui.devV8AutoEffortSubtitle
import com.harmony.qwen4.ui.devV8AutoEffortTitle
import com.harmony.qwen4.ui.devV8NoiseGateSubtitle
import com.harmony.qwen4.ui.devV8NoiseGateTitle
import com.harmony.qwen4.ui.devV8NotesDbSubtitle
import com.harmony.qwen4.ui.devV8NotesDbTitle
import com.harmony.qwen4.ui.devV8ReflexFastpathSubtitle
import com.harmony.qwen4.ui.devV8ReflexFastpathTitle
import com.harmony.qwen4.ui.devV8SectionSubtitle
import com.harmony.qwen4.ui.devV8SectionTitle
import com.harmony.qwen4.ui.quranMushafPipelineLabel
import com.harmony.qwen4.ui.quranMushafStatusPill
import com.harmony.qwen4.ui.userNotesAddBtn
import com.harmony.qwen4.ui.userNotesDrawerSubtitle
import com.harmony.qwen4.ui.userNotesEmptyTitle
import com.harmony.qwen4.ui.userNotesOpenBtn
import com.harmony.qwen4.ui.userNotesPrivacyBadge
import com.harmony.qwen4.ui.userNotesRetryBtn
import com.harmony.qwen4.ui.userNotesScrubConfirmTitle
import com.harmony.qwen4.ui.userNotesScrubEraseBtn
import com.harmony.qwen4.ui.userNotesSearchPlaceholder
import com.harmony.qwen4.ui.userNotesTitle
import kotlinx.coroutines.Dispatchers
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Comprehensive verification suite for Harmony v4.0.0 (V8) Android Super-App Integration:
 * 1. `WaraqaNativeBridge` (7/7 frozen legacy JNI signatures untouched + 5 V8 `Q4VLOCR` exports,
 *    `Q4VO` vs `.q4ocr` container detection, 15-line Mushaf tall-page strip-tiling `h > 1.35 * w`).
 * 2. `HarmonyAudioNative` + `AudioModelCatalog` + `FullDuplexVoiceSession` (11/11 frozen legacy JNI
 *    signatures untouched + 3 V8 `Smart Turn v3` exports, `Supertonic-3` `model_kind=5` `44.1 kHz`
 *    5 vs 8 steps, `Alif Wasla ٱ -> ا` safety).
 * 3. 2-Stage `QuranMushafPipeline` with real Ayat Al-Kursi & Surah Al-Mulk Uthmani fixtures +
 *    mocked `/v1/harmony/quran/tajweed` responses + graceful endpoint-unavailable fallback.
 * 4. `UserNotesClient` + `LocalScrubbingNotesStore` + `UserNotesSheet` bilingual EN/AR CRUD,
 *    search, permanent zero-byte disk scrub-erase, and `#152` 5-item Settings compliance.
 * 5. V8 Engine CLI/env wiring (`--v8-reflex-fastpath`, `--auto-effort`, `--v8-noise-gate`,
 *    `--notes-db`), 8 GB `HARMONY_IMG_DIT_CACHE_MB=-1`, `v4.0.0` (`versionCode = 18`), `NOTICE`
 *    legal attributions, and EN+AR localization.
 */
class V400V8SuperAppIntegrationUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val parent = File("..", relativePath)
        if (parent.isFile) return parent
        error("Could not locate repo file $relativePath from ${File(".").absolutePath}")
    }

    private fun buildSyntheticQ4auBytes(
        modelKind: Int,
        sampleRate: Int,
        nTensors: Int = 16,
    ): ByteArray {
        val buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("Q4AU".toByteArray(Charsets.US_ASCII))
        buf.putInt(1) // version
        buf.putInt(modelKind)
        buf.putInt(0) // flags
        buf.putInt(nTensors)
        buf.putInt(sampleRate)
        buf.putInt(100) // n_mel_bins
        buf.putInt(1024) // n_fft
        buf.putInt(256) // hop_length
        return buf.array()
    }

    // =========================================================================
    // 1A. WaraqaNativeBridge: 7/7 Legacy Frozen + 5 V8 Q4VLOCR + Mushaf Tiling
    // =========================================================================

    @Test
    fun waraqaNativeBridgePreservesAll7LegacyAndAdds5VlocrJniSignatures() {
        val cls = WaraqaNativeBridge::class.java
        val nativeMethods = cls.declaredMethods.filter { Modifier.isNative(it.modifiers) }
        assertEquals(7, WaraqaNativeBridge.LEGACY_OCR_JNI_EXPORT_COUNT)
        assertEquals(5, WaraqaNativeBridge.ADDITIVE_VLOCR_JNI_EXPORT_COUNT)
        assertEquals(12, WaraqaNativeBridge.TOTAL_OCR_JNI_EXPORT_COUNT)
        assertEquals(
            "WaraqaNativeBridge must declare exactly 7 legacy + 5 V8 Q4VLOCR = 12 native JNI methods",
            12,
            nativeMethods.size,
        )

        // Verify all 7 legacy signatures verbatim (LEGACY_JNI_SIG_DIFF = 0)
        val mInit = cls.getDeclaredMethod("nativeInit", String::class.java, Int::class.javaPrimitiveType)
        assertEquals(Long::class.javaPrimitiveType, mInit.returnType)

        val mInitEx = cls.getDeclaredMethod("nativeInitEx", String::class.java, Int::class.javaPrimitiveType, String::class.java)
        assertEquals(Long::class.javaPrimitiveType, mInitEx.returnType)

        val mPage = cls.getDeclaredMethod(
            "nativeRecognizePageRgba",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        assertEquals(String::class.java, mPage.returnType)

        val mLine = cls.getDeclaredMethod(
            "nativeRecognizeLineRgba",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        assertEquals(String::class.java, mLine.returnType)

        val mUthmani = cls.getDeclaredMethod(
            "nativeSetUthmaniNormalize",
            Long::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        assertEquals(Void.TYPE, mUthmani.returnType)

        val mPdf = cls.getDeclaredMethod(
            "nativeExportSearchablePdf",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            String::class.java,
        )
        assertEquals(Int::class.javaPrimitiveType, mPdf.returnType)

        val mDestroy = cls.getDeclaredMethod("nativeDestroy", Long::class.javaPrimitiveType)
        assertEquals(Void.TYPE, mDestroy.returnType)

        // Verify all 5 V8 Q4VLOCR signatures verbatim against src_ocr/harmony_ocr_jni.c (12e92ed)
        val mVlocrOpen = cls.getDeclaredMethod(
            "nativeVlocrOpen",
            String::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mVlocrOpen.modifiers) && Modifier.isNative(mVlocrOpen.modifiers))
        assertEquals(Long::class.javaPrimitiveType, mVlocrOpen.returnType)

        val mVlocrRec = cls.getDeclaredMethod(
            "nativeVlocrRecognizeRgba",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mVlocrRec.modifiers) && Modifier.isNative(mVlocrRec.modifiers))
        assertEquals(String::class.java, mVlocrRec.returnType)

        val mVlocrTiled = cls.getDeclaredMethod(
            "nativeVlocrRecognizeTiledRgba",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mVlocrTiled.modifiers) && Modifier.isNative(mVlocrTiled.modifiers))
        assertEquals(String::class.java, mVlocrTiled.returnType)

        val mVlocrClose = cls.getDeclaredMethod("nativeVlocrClose", Long::class.javaPrimitiveType)
        assertTrue(Modifier.isStatic(mVlocrClose.modifiers) && Modifier.isNative(mVlocrClose.modifiers))
        assertEquals(Void.TYPE, mVlocrClose.returnType)

        val mVlocrCaps = cls.getDeclaredMethod("nativeVlocrCapabilities", Long::class.javaPrimitiveType)
        assertTrue(Modifier.isStatic(mVlocrCaps.modifiers) && Modifier.isNative(mVlocrCaps.modifiers))
        assertEquals(String::class.java, mVlocrCaps.returnType)
    }

    @Test
    fun q4vlocrContainerDetectionAndMushafTallPageAutoTilingMatchEngine12e92ed() {
        // Exact integer aspect-ratio parity with q4_vlocr_should_auto_tile: h * 100 > w * 135
        assertFalse(WaraqaNativeBridge.shouldAutoTileMushaf(1000, 1350))
        assertTrue(WaraqaNativeBridge.shouldAutoTileMushaf(1000, 1351))
        assertTrue(WaraqaNativeBridge.shouldAutoTileMushaf(1080, 1920))
        assertFalse(WaraqaNativeBridge.shouldAutoTileMushaf(1920, 1080))
        assertFalse(WaraqaNativeBridge.shouldAutoTileMushaf(0, 1000))

        val dir = tempFolder.newFolder("ocr_containers")
        val q4voFile = File(dir, "nuqta_arabic_ocr_08b_q4.q4vlocr").apply {
            writeBytes("Q4VO\u0001\u0000\u0000\u0000payload".toByteArray(Charsets.US_ASCII))
        }
        val legacyFile = File(dir, "waraqa_v1_q8.q4ocr").apply {
            writeBytes("Q4OCR001payload".toByteArray(Charsets.US_ASCII))
        }
        val elfFile = File(dir, "fake_elf.q4vlocr").apply {
            writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0, 0, 0, 0))
        }

        assertEquals(OcrContainerFormat.Q4VLOCR, WaraqaNativeBridge.detectContainerFormat(q4voFile))
        assertEquals(OcrContainerFormat.LEGACY_Q4OCR, WaraqaNativeBridge.detectContainerFormat(legacyFile))
        assertEquals(OcrContainerFormat.UNKNOWN, WaraqaNativeBridge.detectContainerFormat(elfFile))
        assertEquals(q4voFile, WaraqaOcrService.findInstalledVlocrModelInDir(dir))

        // Auto-dispatch dispatches tiled Q4VLOCR for tall Mushaf pages, untiled for wide pages, and legacy for .q4ocr
        val tiledCalls = AtomicInteger(0)
        val untiledCalls = AtomicInteger(0)
        val legacyCalls = AtomicInteger(0)
        val fakeBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 10L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String {
                legacyCalls.incrementAndGet()
                return """{"text":"نص حديث","lines":[{"text":"نص حديث","conf":0.95}],"elapsed_ms":40.0,"backend":"arm64_i8mm"}"""
            }
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun destroy(handle: Long) {}
            override fun vlocrOpen(q4vlocrPath: String, numThreads: Int, verifyCrc32: Boolean): Long = 20L
            override fun vlocrRecognizeRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, maxTokens: Int): String {
                untiledCalls.incrementAndGet()
                return """{"text":"بسم الله","lines":[{"text":"بسم الله","conf":0.99}],"elapsed_ms":90.0,"backend":"q4vlocr","family":"nuqta","tile_count":1}"""
            }
            override fun vlocrRecognizeTiledRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, maxTokens: Int, maxStrips: Int): String {
                tiledCalls.incrementAndGet()
                return """{"text":"ٱللَّهُ لَآ إِلَٰهَ إِلَّا هُوَ","lines":[{"text":"ٱللَّهُ لَآ إِلَٰهَ إِلَّا هُوَ","conf":0.99}],"elapsed_ms":210.0,"backend":"q4vlocr","family":"nuqta","tile_count":4}"""
            }
            override fun vlocrClose(handle: Long) {}
        }

        val session = WaraqaOcrSessionManager(backend = fakeBackend)
        val tallRes = session.recognizeAutoFormatRgba(q4voFile.absolutePath, ByteArray(10 * 20 * 4), 10, 20)
        assertTrue(tallRes.isSuccess)
        assertTrue(tallRes.isVlocr)
        assertEquals(4, tallRes.tileCount)
        assertEquals("nuqta", tallRes.family)
        assertEquals(1, tiledCalls.get())
        assertEquals(0, untiledCalls.get())

        val wideRes = session.recognizeAutoFormatRgba(q4voFile.absolutePath, ByteArray(20 * 10 * 4), 20, 10)
        assertTrue(wideRes.isSuccess)
        assertEquals(1, untiledCalls.get())

        val legacyRes = session.recognizeAutoFormatRgba(legacyFile.absolutePath, ByteArray(10 * 10 * 4), 10, 10)
        assertTrue(legacyRes.isSuccess)
        assertEquals(1, legacyCalls.get())

        val caps = WaraqaNativeBridge.parseVlocrCapabilitiesJson(
            """{"engine":"q4vlocr","version":1,"container_magic":"Q4VO","legacy_magic":"Q4OCR001","auto_dispatch":true,"mushaf_strip_tiling":true,"auto_tile_aspect_ratio":1.35,"uthmani_nfc_preserve":true,"loaded":true,"family":"nuqta","arch":"qwen2_vl","cpu_backend":"arm64_i8mm"}""",
        )
        assertTrue(caps.loaded)
        assertTrue(caps.mushafStripTiling)
        assertTrue(caps.uthmaniNfcPreserve)
        assertEquals("nuqta", caps.family)
        assertEquals(1.35f, caps.autoTileAspectRatio, 0.001f)
    }

    // =========================================================================
    // 1B. HarmonyAudioNative: 11/11 Legacy + 3 Smart Turn v3 + Supertonic-3
    // =========================================================================

    @Test
    fun harmonyAudioNativePreservesAll11LegacyAndAdds3SmartTurnV3AndSupertonic3() {
        val cls = HarmonyAudioNative::class.java
        val nativeMethods = cls.declaredMethods.filter { Modifier.isNative(it.modifiers) }
        assertEquals(11, HarmonyAudioNative.LEGACY_JNI_EXPORT_COUNT)
        assertEquals(3, HarmonyAudioNative.ADDITIVE_SMART_TURN_JNI_EXPORT_COUNT)
        assertEquals(14, HarmonyAudioNative.TOTAL_JNI_EXPORT_COUNT)
        assertEquals(14, nativeMethods.size)

        val mLoad = cls.getDeclaredMethod("nativeSmartTurnLoad", String::class.java, Int::class.javaPrimitiveType)
        assertTrue(Modifier.isStatic(mLoad.modifiers) && Modifier.isNative(mLoad.modifiers))
        assertEquals(Long::class.javaPrimitiveType, mLoad.returnType)

        val mPred = cls.getDeclaredMethod(
            "nativeSmartTurnPredict",
            Long::class.javaPrimitiveType,
            ShortArray::class.java,
            Int::class.javaPrimitiveType,
            Float::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mPred.modifiers) && Modifier.isNative(mPred.modifiers))
        assertEquals(Float::class.javaPrimitiveType, mPred.returnType)

        val mUnload = cls.getDeclaredMethod("nativeSmartTurnUnload", Long::class.javaPrimitiveType)
        assertTrue(Modifier.isStatic(mUnload.modifiers) && Modifier.isNative(mUnload.modifiers))
        assertEquals(Void.TYPE, mUnload.returnType)

        // Supertonic-3 Alif Wasla safety (U+0671 -> U+0627) while keeping Harakat intact
        val uthmaniPhrase = "بِسْمِ ٱللَّهِ ٱلرَّحْمَٰنِ ٱلرَّحِيمِ"
        val sanitized = HarmonyAudioNative.sanitizeTextForSupertonic3(uthmaniPhrase)
        assertFalse("Supertonic-3 sanitized text must not contain U+0671 Alif Wasla", sanitized.contains('\u0671'))
        assertTrue("Standard Alif U+0627 must replace Alif Wasla", sanitized.contains("اللَّهِ"))
        assertTrue("Harakat must remain intact", sanitized.contains('\u0651'))

        // Supertonic-3 model_kind=5 (44.1 kHz) & Smart Turn v3 Q4ST auto-detection in AudioModelCatalog
        // (Use unpinned BYOM Supertonic-3 filename for synthetic test bytes; official supertonic3_q8.q4aud is SHA-256 pinned fail-closed.)
        val audioDir = tempFolder.newFolder("audio_v8")
        val st3File = File(audioDir, AudioModelCatalog.BYOM_SUPERTONIC3_Q4_FILENAME).apply {
            writeBytes(buildSyntheticQ4auBytes(modelKind = 5, sampleRate = 44_100))
        }
        val smartTurnFile = File(audioDir, AudioModelCatalog.SMART_TURN_V3_FILENAME).apply {
            writeBytes("Q4ST\u0001\u0000\u0000\u0000smartturnweights".toByteArray(Charsets.US_ASCII))
        }
        val installed = AudioModelCatalog.inspectInstalledPacks(audioDir)
        assertTrue(installed.ttsValid)
        assertTrue(installed.isSupertonic3Tts)
        assertEquals(AudioModelKind.SUPERTONIC3_TTS, installed.ttsModelKind)
        assertEquals(5, AudioModelKind.SUPERTONIC3_TTS.headerCode)
        assertEquals(44_100, installed.ttsSampleRateHz)
        assertEquals(st3File, installed.ttsPackFile)
        assertTrue(installed.smartTurnValid)
        assertEquals(smartTurnFile, installed.smartTurnModelFile)

        // Capabilities JSON parsing for Supertonic-3 + Smart Turn v3
        val caps = HarmonyAudioNative.parseCapabilitiesJson(
            """{"native_loaded":true,"asr_ready":true,"tts_ready":true,"supertonic3":true,"smart_turn_v3":true,"eager_duplex":true,"default_steps_st3":5,"sample_rate_tts":44100,"tts_model":"supertonic-3","jni_exports":14}""",
        )
        assertTrue(caps.supertonic3Supported)
        assertTrue(caps.smartTurnV3Supported)
        assertTrue(caps.eagerDuplexSupported)
        assertTrue(caps.isSupertonic3Active)
        assertEquals(5, caps.defaultStepsSupertonic3)
        assertEquals(44_100, caps.sampleRateTts)

        // Step resolution: 5 Fast default vs 8 HQ for Supertonic-3
        assertEquals(
            5,
            OfflineAudioOrchestrator.resolveEffectiveTtsSteps(
                AudioModelKind.SUPERTONIC3_TTS,
                TtsVoiceQualityMode.CONVERSATIONAL_10,
                HarmonyPreferences.DEFAULT_SUPERTONIC3_STEPS,
            ),
        )
        assertEquals(
            8,
            OfflineAudioOrchestrator.resolveEffectiveTtsSteps(
                AudioModelKind.SUPERTONIC3_TTS,
                TtsVoiceQualityMode.CONVERSATIONAL_10,
                HarmonyPreferences.HQ_SUPERTONIC3_STEPS,
            ),
        )
    }

    @Test
    fun fullDuplexSessionWiresSmartTurnV3AndSupertonic3StepsAndAlifWaslaSafety() {
        val capturedSteps = AtomicInteger(-1)
        val capturedTtsText = AtomicReference("")
        val smartTurnCalls = AtomicInteger(0)
        val transcribed = AtomicReference("")

        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 77L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float =
                if (pcm16.firstOrNull()?.toInt() == 8000) 0.90f else 0.05f
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String =
                """{"ok":true,"text":"اقرأ الآية","language":"ar"}"""
            override fun synthesizePcm16Streaming(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
                callback: PcmChunkCallback,
            ): Int {
                capturedSteps.set(odeSteps)
                capturedTtsText.set(text)
                callback.onPcmChunk(ShortArray(320), outSampleRate, true)
                return HarmonyAudioNative.RC_OK
            }
            override fun smartTurnPredict(handle: Long, pcm16: ShortArray, sampleRate: Int, threshold: Float): Float {
                smartTurnCalls.incrementAndGet()
                return 0.92f // High end-of-turn confidence -> endpoints cleanly without waiting full 950 ms tail!
            }
        }
        val sink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }

        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = sink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                    transcribed.set(transcript)
                }
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 77L },
            smartTurnHandleProvider = { 88L },
            ttsDispatcher = Dispatchers.Unconfined,
        )
        try {
            session.setActiveTtsModelKind(AudioModelKind.SUPERTONIC3_TTS)
            session.setSupertonic3StepMode(Supertonic3StepMode.HQ_8)
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)

            // Speech onset (5 frames) + short pause (10 frames = 200 ms) -> Smart Turn v3 commits turn!
            val voiced = ShortArray(320) { 8000 }
            val silent = ShortArray(320) { 0 }
            repeat(5) { session.processMicFrame(voiced) }
            repeat(10) { session.processMicFrame(silent) }

            assertTrue("Smart Turn v3 must be invoked during pause", smartTurnCalls.get() >= 1)
            assertEquals("اقرأ الآية", transcribed.get())
            assertTrue(session.snapshot.value.smartTurnActive)
            assertEquals(0.92f, session.snapshot.value.lastSmartTurnProb, 0.01f)

            // Assistant reply through Supertonic-3 HQ 8-step + Alif Wasla sanitization
            val ep = session.beginAssistantTurn()
            session.onAssistantTokenDelta(ep, "ٱللَّهُ نُورُ ٱلسَّمَٰوَٰتِ. ")
            session.onAssistantStreamDone(ep)
            assertTrue(session.awaitPendingTtsIdle())
            assertEquals(8, capturedSteps.get())
            assertFalse("Alif Wasla U+0671 must be folded before Supertonic-3", capturedTtsText.get().contains('\u0671'))
            assertTrue(capturedTtsText.get().contains("اللَّهُ"))
        } finally {
            session.stop()
        }
    }

    // =========================================================================
    // 2. 2-Stage Quran Mushaf Photo Pipeline (Ayat Al-Kursi & Surah Al-Mulk)
    // =========================================================================

    @Test
    fun quranMushafPipelineRunsTiledNuqtaAndInjectsTajweedForAyatAlKursiAndSurahAlMulk() = runBlocking {
        val dir = tempFolder.newFolder("vlocr_mushaf")
        val nuqtaModel = File(dir, "nuqta_arabic_ocr_08b_q4.q4vlocr").apply {
            writeBytes("Q4VO\u0001\u0000\u0000\u0000nuqta08b".toByteArray(Charsets.US_ASCII))
        }

        // Real Uthmani Ayat Al-Kursi (Al-Baqarah 2:255) excerpt with Dagger Alif, Alif Wasla, Waqf ۚ & ۖ
        val ayatAlKursiUthmani =
            "ٱللَّهُ لَآ إِلَٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ ۚ لَا تَأْخُذُهُۥ سِنَةٌ وَلَا نَوْمٌ ۚ لَّهُۥ مَا فِى ٱلسَّمَٰوَٰتِ وَمَا فِى ٱلْأَرْضِ ۗ مَن ذَا ٱلَّذِى يَشْفَعُ عِندَهُۥٓ إِلَّا بِإِذْنِهِۦ ۚ"
        val ayatAlKursiTajweedBlock = """
            <quran_tajweed_analysis>
            {"words":[{"idx":1,"uthmani":"ٱللَّهُ"},{"idx":6,"uthmani":"ٱلْقَيُّومُ"}],"waqf":[{"word_idx":6,"mark":"ۚ","type":"waqf_jaiz","arabic":"وقف جائز مستوي الطرفين (ج)"},{"word_idx":16,"mark":"ۗ","type":"waqf_awla","arabic":"الوقف أولى (قلي)"}],"rules":[{"word_idx":8,"rule":"idgham_bi_ghunnah","span":"سِنَةٌ وَلَا"},{"word_idx":17,"rule":"ikhfa_haqiqi","span":"مَن ذَا"}]}
            </quran_tajweed_analysis>
        """.trimIndent()

        val usedTiled = AtomicBoolean(false)
        val receivedTajweedText = AtomicReference("")
        val fakeBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 0L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String = "{}"
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun destroy(handle: Long) {}
            override fun vlocrOpen(q4vlocrPath: String, numThreads: Int, verifyCrc32: Boolean): Long = 501L
            override fun vlocrRecognizeTiledRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, maxTokens: Int, maxStrips: Int): String {
                usedTiled.set(true)
                return """{"text":"$ayatAlKursiUthmani","lines":[{"text":"$ayatAlKursiUthmani","conf":0.99}],"elapsed_ms":340.5,"backend":"q4vlocr","family":"nuqta","tile_count":5}"""
            }
            override fun vlocrClose(handle: Long) {}
        }
        val fakeTajweedClient = object : QuranTajweedEndpointClient {
            override suspend fun annotateUthmani(
                uthmaniText: String,
                port: Int,
                apiKey: String,
                maxBytes: Int,
            ): QuranTajweedAnnotationResult {
                receivedTajweedText.set(uthmaniText)
                return QuranMushafPipeline.parseTajweedEndpointJson(
                    org.json.JSONObject().apply {
                        put("word_count", 22)
                        put("waqf_count", 4)
                        put("rule_count", 9)
                        put("context_block", ayatAlKursiTajweedBlock)
                    }.toString(),
                )
            }
        }

        // Tall 15-line Mushaf page (1000 x 1600 -> height > 1.35 * width)
        val resKursi = QuranMushafPipeline.runTwoStagePipeline(
            vlocrModelPath = nuqtaModel.absolutePath,
            rgbaBytes = ByteArray(10 * 16 * 4),
            width = 10,
            height = 16,
            userPrompt = "ما نوع الوقف بعد كلمة القيوم وما أحكام التجويد في آية الكرسي؟",
            enginePort = 8080,
            backend = fakeBackend,
            tajweedClient = fakeTajweedClient,
        )
        assertTrue(resKursi.triggered)
        assertTrue("Tall Mushaf page must invoke nativeVlocrRecognizeTiledRgba", usedTiled.get())
        assertTrue(resKursi.usedTiledVlocr)
        assertEquals(5, resKursi.tileCount)
        assertTrue(resKursi.tajweedEndpointUsed)
        assertFalse(resKursi.usedFallbackWithoutTajweed)
        assertEquals(22, resKursi.wordCount)
        assertEquals(4, resKursi.waqfCount)
        assertEquals(9, resKursi.ruleCount)
        // Must preserve exact Uthmani Unicode (Dagger Alif, Alif Wasla, Waqf ۚ) without NFC corruption
        assertTrue(receivedTajweedText.get().contains('\u0670'))
        assertTrue(receivedTajweedText.get().contains('\u0671'))
        assertTrue(receivedTajweedText.get().contains('\u06DA'))
        assertTrue(resKursi.injectedBlock.contains("<quran_tajweed_analysis>"))
        assertTrue(resKursi.injectedBlock.contains("waqf_jaiz"))

        val enrichedMsgs = QuranMushafPipeline.enrichWireMessages(
            messages = listOf(WireChatMessage(role = "user", content = "اشرح أحكام التجويد هنا")),
            result = resKursi,
        )
        assertTrue(enrichedMsgs.single().content.contains("<quran_tajweed_analysis>"))
        assertTrue(enrichedMsgs.single().content.contains("</quran_tajweed_analysis>"))

        // Surah Al-Mulk (67:1-2) with structured words/waqf/rules JSON AND endpoint-unavailable fallback
        val surahAlMulkUthmani =
            "تَبَٰرَكَ ٱلَّذِى بِيَدِهِ ٱلْمُلْكُ وَهُوَ عَلَىٰ كُلِّ شَىْءٍ قَدِيرٌ ۝١ ٱلَّذِى خَلَقَ ٱلْمَوْتَ وَٱلْحَيَوٰةَ لِيَبْلُوَكُمْ أَيُّكُمْ أَحْسَنُ عَمَلًا ۚ وَهُوَ ٱلْعَزِيزُ ٱلْغَفُورُ ۝٢"
        val mulkBackend = object : WaraqaOcrBackend by fakeBackend {
            override fun vlocrRecognizeTiledRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, maxTokens: Int, maxStrips: Int): String =
                """{"text":"$surahAlMulkUthmani","lines":[{"text":"$surahAlMulkUthmani","conf":0.98}],"elapsed_ms":295.0,"backend":"q4vlocr","family":"nuqta","tile_count":4}"""
        }
        val structuredMulkClient = object : QuranTajweedEndpointClient {
            override suspend fun annotateUthmani(uthmaniText: String, port: Int, apiKey: String, maxBytes: Int): QuranTajweedAnnotationResult =
                QuranMushafPipeline.parseTajweedEndpointJson(
                    """{"words":[{"idx":1,"uthmani":"تَبَٰرَكَ"},{"idx":4,"uthmani":"ٱلْمُلْكُ"}],"waqf":[{"word_idx":14,"mark":"ۚ","type":"waqf_jaiz"}],"rules":[{"word_idx":8,"rule":"ikhfa_haqiqi","span":"شَىْءٍ قَدِيرٌ"}]}""",
                )
        }
        val resMulk = QuranMushafPipeline.runTwoStagePipeline(
            vlocrModelPath = nuqtaModel.absolutePath,
            rgbaBytes = ByteArray(10 * 16 * 4),
            width = 10,
            height = 16,
            userPrompt = "List Tajweed rules in Surah Al-Mulk verses 1-2",
            enginePort = 8080,
            backend = mulkBackend,
            tajweedClient = structuredMulkClient,
        )
        assertTrue(resMulk.triggered)
        assertTrue(resMulk.tajweedEndpointUsed)
        assertTrue(resMulk.injectedBlock.contains("ikhfa_haqiqi"))
        assertTrue(resMulk.injectedBlock.contains("تَبَٰرَكَ"))

        // Graceful fallback when /v1/harmony/quran/tajweed is offline/404
        val offlineClient = object : QuranTajweedEndpointClient {
            override suspend fun annotateUthmani(uthmaniText: String, port: Int, apiKey: String, maxBytes: Int): QuranTajweedAnnotationResult =
                QuranTajweedAnnotationResult(ok = false, endpointAvailable = false, error = "HTTP 404")
        }
        val resFallback = QuranMushafPipeline.runTwoStagePipeline(
            vlocrModelPath = nuqtaModel.absolutePath,
            rgbaBytes = ByteArray(10 * 16 * 4),
            width = 10,
            height = 16,
            userPrompt = "Analyze Surah Al-Mulk",
            enginePort = 8080,
            backend = mulkBackend,
            tajweedClient = offlineClient,
        )
        assertTrue(resFallback.triggered)
        assertFalse(resFallback.tajweedEndpointUsed)
        assertTrue(resFallback.usedFallbackWithoutTajweed)
        assertTrue(resFallback.injectedBlock.contains("<quran_tajweed_analysis>"))
        assertTrue(resFallback.injectedBlock.contains("تَبَٰرَكَ"))
    }

    // =========================================================================
    // 3. UserNotesClient + LocalScrubbingNotesStore + UserNotesSheet
    // =========================================================================

    @Test
    fun userNotesClientSupportsEngineCrudBilingualSearchAndPermanentDiskScrubErase() = runBlocking {
        // 3A. Engine-connected CRUD + Bearer auth
        val requests = mutableListOf<Triple<String, String, String>>()
        val mockTransport = object : UserNotesHttpTransport {
            override suspend fun request(method: String, url: String, apiKey: String, jsonBody: String?): Pair<Int, String> {
                requests += Triple(method, url, apiKey)
                return when {
                    method == "GET" -> 200 to """{"notes":[{"id":1,"subject":"Coffee","body":"Prefers Arabic qahwa with cardamom","tags":"drink,ar"}],"live_count":1,"journal_bytes":512}"""
                    method == "POST" && url.endsWith("/query") -> 200 to """{"hits":[{"id":1,"subject":"Coffee","body":"Prefers Arabic qahwa with cardamom","tags":"drink,ar"}],"prompt_block":"<user_notes>\n- Coffee: Prefers Arabic qahwa with cardamom\n</user_notes>"}"""
                    method == "POST" -> 200 to """{"ok":true,"id":2}"""
                    method == "PUT" -> 200 to """{"ok":true,"id":2}"""
                    method == "DELETE" -> 200 to """{"ok":true,"scrubbed":true}"""
                    else -> 404 to "{}"
                }
            }
        }
        val engineClient = UserNotesClient(transport = mockTransport)
        val listed = engineClient.listNotes(port = 8080, apiKey = "tok_test_123")
        assertTrue(listed.fromEngine)
        assertEquals(1, listed.notes.size)
        assertEquals("Coffee", listed.notes.first().subject)
        assertEquals("tok_test_123", requests.first().third)

        val added = engineClient.addNote(8080, "tok_test_123", "اللغة", "أفضل الإجابات المختصرة بالعربية", "لغة")
        assertTrue(added.ok && added.fromEngine)
        assertEquals(2L, added.id)

        val edited = engineClient.editNote(8080, "tok_test_123", 2L, "اللغة", "أفضل العربية الفصحى", "لغة")
        assertTrue(edited.ok && edited.fromEngine && edited.scrubbedOnDisk)

        val queried = engineClient.searchNotes(8080, "tok_test_123", "qahwa")
        assertTrue(queried.fromEngine)
        assertEquals(1, queried.notes.size)
        assertTrue(queried.promptBlock.contains("<user_notes>"))

        val erased = engineClient.eraseNotePermanently(8080, "tok_test_123", 2L)
        assertTrue(erased.ok && erased.fromEngine && erased.scrubbedOnDisk)
        assertTrue(requests.any { it.first == "DELETE" && it.second.endsWith("/v1/harmony/notes?id=2") })

        // 3B. Offline fallback store: bilingual Arabic+English search + permanent zero-overwrite disk scrub!
        val fallbackFile = File(tempFolder.newFolder("notes_fallback"), "harmony_notes_fallback.json")
        val offlineClient = UserNotesClient(
            transport = object : UserNotesHttpTransport {
                override suspend fun request(method: String, url: String, apiKey: String, jsonBody: String?): Pair<Int, String>? = null
            },
            fallbackStore = LocalScrubbingNotesStore(fallbackFile),
        )
        val secretPhrase = "SENSITIVE_PRIVATE_NOTE_ZXQ_9941"
        val r1 = offlineClient.addNote(8080, "", "إعدادات القراءة", "أُحب تلاوة القرآن برواية حفص", "قرآن")
        val r2 = offlineClient.addNote(8080, "", "Secret", secretPhrase, "private")
        assertTrue(r1.ok && !r1.fromEngine)
        assertTrue(r2.ok && !r2.fromEngine)

        // Bilingual Arabic search without diacritics matches diacritized Arabic note!
        val arHits = offlineClient.searchNotes(8080, "", "القران حفص")
        assertFalse(arHits.fromEngine)
        assertEquals(1, arHits.notes.size)
        assertEquals(r1.id, arHits.notes.first().id)

        // Permanently scrub-erase note 2 -> zero trace of secretPhrase on disk!
        val scrubRes = offlineClient.eraseNotePermanently(8080, "", r2.id)
        assertTrue(scrubRes.ok && scrubRes.scrubbedOnDisk)
        val rawDiskText = if (fallbackFile.isFile) fallbackFile.readText(Charsets.UTF_8) else ""
        assertFalse("Erased note bytes must be scrubbed from disk", rawDiskText.contains(secretPhrase))

        // Erase remaining note -> backing file deleted after zero overwrite
        assertTrue(offlineClient.eraseNotePermanently(8080, "", r1.id).ok)
        assertFalse("Empty fallback file must be removed after scrub", fallbackFile.exists())
    }

    // =========================================================================
    // 4. V8 Engine CLI/Env Wiring, 8 GB Image Env Override & DevOps Placement
    // =========================================================================

    @Test
    fun v8EngineStartConfigWiresAllOptInFlagsAnd8GbImageStudioSetsDitCacheMinusOne() {
        val notesPath = "/data/user/0/com.harmony.qwen4/files/harmony_notes.q4n"
        val enabledCfg = HarmonyEngineService.StartConfig(
            modelPath = "/tmp/model.q4rm",
            engramPath = "",
            tokenizerPath = "/tmp/tokenizer.q4t",
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 32_768,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
            v8ReflexFastpathEnabled = true,
            v8AutoEffortEnabled = true,
            v8NoiseGateEnabled = true,
            notesDbPath = notesPath,
        )
        val envOn = HarmonyEngineService.buildV11EnvPlan(enabledCfg, memTotalMb = 15_500L)
        assertEquals("1", envOn[HarmonyEngineService.ENV_V8_REFLEX_FASTPATH])
        assertEquals("1", envOn[HarmonyEngineService.ENV_V8_AUTO_EFFORT])
        assertEquals("1", envOn[HarmonyEngineService.ENV_V8_NOISE_GATE])
        assertEquals(notesPath, envOn[HarmonyEngineService.ENV_NOTES_DB])

        val cliOn = HarmonyEngineService.buildV8CliFlagsPreview(enabledCfg)
        assertTrue(cliOn.contains("--v8-reflex-fastpath"))
        assertTrue(cliOn.contains("--auto-effort"))
        assertTrue(cliOn.contains("--v8-noise-gate"))
        val notesIdx = cliOn.indexOf("--notes-db")
        assertTrue(notesIdx >= 0 && cliOn.getOrNull(notesIdx + 1) == notesPath)
        val fullCliOn = HarmonyEngineService.buildFullCliFlagsPreview(enabledCfg)
        assertTrue(fullCliOn.containsAll(cliOn))

        // All 4 V8 flags individually toggleable OFF
        val disabledCfg = enabledCfg.copy(
            v8ReflexFastpathEnabled = false,
            v8AutoEffortEnabled = false,
            v8NoiseGateEnabled = false,
            notesDbPath = "",
        )
        val envOff = HarmonyEngineService.buildV11EnvPlan(disabledCfg, memTotalMb = 15_500L)
        assertEquals("0", envOff[HarmonyEngineService.ENV_V8_REFLEX_FASTPATH])
        assertEquals("0", envOff[HarmonyEngineService.ENV_V8_AUTO_EFFORT])
        assertEquals("0", envOff[HarmonyEngineService.ENV_V8_NOISE_GATE])
        assertNull(envOff[HarmonyEngineService.ENV_NOTES_DB])

        val cliOff = HarmonyEngineService.buildV8CliFlagsPreview(disabledCfg)
        assertTrue(cliOff.isEmpty())

        // Auto-effort helper honors "auto" effort and explicit "off"
        assertTrue(HarmonyPreferences.resolveEffectiveV8AutoEffort("auto", prefAutoEffortEnabled = false))
        assertFalse(HarmonyPreferences.resolveEffectiveV8AutoEffort("off", prefAutoEffortEnabled = true))
        assertTrue(HarmonyPreferences.resolveEffectiveV8AutoEffort("low", prefAutoEffortEnabled = true))

        // 8 GB RAM tier phone automatically forces HARMONY_IMG_DIT_CACHE_MB=-1 (#198)
        val cache8Gb = HarmonyImageService.resolveEffectiveDitCacheMb(requestedDitCacheMb = 0, memTotalMb = 7_600L)
        assertEquals(-1, cache8Gb)
        val imgEnv8Gb = HarmonyImageService.buildImageRuntimeEnvPlan(ditCacheMb = cache8Gb, enableGpuVae = true)
        assertEquals("-1", imgEnv8Gb[HarmonyImageService.ENV_IMG_DIT_CACHE_MB])
        assertNull(imgEnv8Gb[HarmonyImageService.ENV_IMG_DISABLE_GPU_VAE])

        // 16 GB flagship preserves auto RAM cache (null)
        val cache16Gb = HarmonyImageService.resolveEffectiveDitCacheMb(requestedDitCacheMb = 0, memTotalMb = 15_600L)
        assertEquals(0, cache16Gb)
        val imgEnv16Gb = HarmonyImageService.buildImageRuntimeEnvPlan(ditCacheMb = cache16Gb, enableGpuVae = true)
        assertNull(imgEnv16Gb[HarmonyImageService.ENV_IMG_DIT_CACHE_MB])

        // All V8 DevOps controls live strictly inside DeveloperOptionsScreen, NOT normal 5-item Settings!
        val apiScr = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val normalStart = apiScr.indexOf("fun ApiIntegrationsScreen(")
        val devStart = apiScr.indexOf("fun DeveloperOptionsScreen(")
        val normalBody = apiScr.substring(normalStart, devStart)
        val devBody = apiScr.substring(devStart)
        for (v8Token in listOf(
            "setSupertonic3Steps(",
            "setV8ReflexFastpathEnabled(",
            "setV8AutoEffortEnabled(",
            "setV8NoiseGateEnabled(",
            "setV8NotesDbEnabled(",
            "openUserNotesSheet(",
        )) {
            assertFalse("V8 knob '$v8Token' must NOT clutter 5-item Settings", normalBody.contains(v8Token))
            assertTrue("V8 knob '$v8Token' must live inside DeveloperOptionsScreen", devBody.contains(v8Token))
        }
    }

    // =========================================================================
    // 5. v4.0.0 Version Bump, NOTICE Attributions & Bilingual EN + AR Strings
    // =========================================================================

    @Test
    fun v400ReleaseVersionNoticeAttributionsAndBilingualStringsAreComplete() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue("app/build.gradle.kts must set versionCode = 18", gradle.contains("versionCode = 18"))
        assertTrue("app/build.gradle.kts must set versionName = \"4.0.0\"", gradle.contains("versionName = \"4.0.0\""))

        val notice = resolveRepoFile("NOTICE").readText(Charsets.UTF_8)
        for (requiredNotice in listOf(
            "ieasybooks/poetry-kitab",
            "MIT License",
            "pipecat-ai/smart-turn-v3",
            "BSD 2-Clause",
            "Supertone/supertonic-3",
            "BigScience Open RAIL-M 1.0",
            "Attachment A",
            "Nuqta-Arabic-OCR-0.8B",
            "OvisOCR3",
            "FLUX.2-klein-4B",
            "Cohere Transcribe 2.0",
            "Apache License, Version 2.0",
        )) {
            assertTrue("NOTICE must include attribution for '$requiredNotice'", notice.contains(requiredNotice))
        }

        // Bilingual EN + AR localization parity for all new V8 strings
        val pairs = listOf(
            EnglishStrings.quranMushafPipelineLabel to ArabicStrings.quranMushafPipelineLabel,
            EnglishStrings.quranMushafStatusPill(320.0, true) to ArabicStrings.quranMushafStatusPill(320.0, true),
            EnglishStrings.quranMushafStatusPill(320.0, false) to ArabicStrings.quranMushafStatusPill(320.0, false),
            EnglishStrings.userNotesTitle to ArabicStrings.userNotesTitle,
            EnglishStrings.userNotesDrawerSubtitle to ArabicStrings.userNotesDrawerSubtitle,
            EnglishStrings.userNotesPrivacyBadge to ArabicStrings.userNotesPrivacyBadge,
            EnglishStrings.userNotesSearchPlaceholder to ArabicStrings.userNotesSearchPlaceholder,
            EnglishStrings.userNotesAddBtn to ArabicStrings.userNotesAddBtn,
            EnglishStrings.userNotesEmptyTitle to ArabicStrings.userNotesEmptyTitle,
            EnglishStrings.userNotesScrubConfirmTitle to ArabicStrings.userNotesScrubConfirmTitle,
            EnglishStrings.userNotesScrubEraseBtn to ArabicStrings.userNotesScrubEraseBtn,
            EnglishStrings.userNotesOpenBtn to ArabicStrings.userNotesOpenBtn,
            EnglishStrings.devV8SectionTitle to ArabicStrings.devV8SectionTitle,
            EnglishStrings.devV8SectionSubtitle to ArabicStrings.devV8SectionSubtitle,
            EnglishStrings.devSupertonic3StepsTitle to ArabicStrings.devSupertonic3StepsTitle,
            EnglishStrings.devSupertonic3StepsSubtitle to ArabicStrings.devSupertonic3StepsSubtitle,
            EnglishStrings.devSupertonic3Fast5Label to ArabicStrings.devSupertonic3Fast5Label,
            EnglishStrings.devSupertonic3Hq8Label to ArabicStrings.devSupertonic3Hq8Label,
            EnglishStrings.devV8ReflexFastpathTitle to ArabicStrings.devV8ReflexFastpathTitle,
            EnglishStrings.devV8ReflexFastpathSubtitle to ArabicStrings.devV8ReflexFastpathSubtitle,
            EnglishStrings.devV8AutoEffortTitle to ArabicStrings.devV8AutoEffortTitle,
            EnglishStrings.devV8AutoEffortSubtitle to ArabicStrings.devV8AutoEffortSubtitle,
            EnglishStrings.devV8NoiseGateTitle to ArabicStrings.devV8NoiseGateTitle,
            EnglishStrings.devV8NoiseGateSubtitle to ArabicStrings.devV8NoiseGateSubtitle,
            EnglishStrings.devV8NotesDbTitle to ArabicStrings.devV8NotesDbTitle,
            EnglishStrings.devV8NotesDbSubtitle to ArabicStrings.devV8NotesDbSubtitle,
        )
        assertEquals(
            "Stored locally only — erase permanently overwrites disk",
            EnglishStrings.userNotesPrivacyBadge,
        )
        for ((en, ar) in pairs) {
            assertTrue("EN string must not be blank", en.isNotBlank())
            assertTrue("AR string must not be blank", ar.isNotBlank())
            assertNotEquals("AR string must differ from EN: $en", en, ar)
            assertTrue("AR string must contain Arabic script: $ar", OfflineTtsController.containsArabicScript(ar))
        }
    }

    // =========================================================================
    // 6. Hardening & Regression Suite (Fallback Scrub, Smart Turn Lease & Hold,
    //    Local Auth Isolation, Notes Schema/Fail-Closed, Supertonic-3 Steps, UI)
    // =========================================================================

    @Test
    fun round2Fix1_localScrubbingNotesStorePersistsReloadsAndLeavesZeroTmpOrSecretBytes() {
        val dir = tempFolder.newFolder("notes_round2_persist")
        val backing = File(dir, UserNotesClient.FALLBACK_NOTES_FILENAME)
        val tmp = File(dir, "${UserNotesClient.FALLBACK_NOTES_FILENAME}.tmp")

        val store1 = LocalScrubbingNotesStore(backing)
        val n1 = store1.add("Private Key", "SECRET_ALPHA_7731", "sec")
        assertTrue("Backing notes file MUST exist after first save", backing.isFile)
        assertFalse("Temp notes file MUST NOT linger after save", tmp.exists())

        // Fresh cold-restart reload must recover exact saved note
        val reloaded = LocalScrubbingNotesStore(backing).listAll()
        assertEquals(1, reloaded.size)
        assertEquals(n1.id, reloaded.single().id)
        assertEquals("SECRET_ALPHA_7731", reloaded.single().body)

        // Add second note, then edit first note -> old secret bytes must be scrubbed everywhere in dir
        val n2 = store1.add("Keep", "KeepBody", "ok")
        assertTrue(store1.edit(n1.id, "Private Key", "SAFE_REPLACED_VALUE", "sec"))
        assertTrue(backing.isFile)
        assertFalse(tmp.exists())
        for (f in dir.listFiles().orEmpty()) {
            val txt = f.readText(Charsets.UTF_8)
            assertFalse("No file in notes dir may retain old secret bytes: ${f.name}", txt.contains("SECRET_ALPHA_7731"))
        }

        // Scrub-erase first note -> reload returns only second note
        assertTrue(store1.scrubErase(n1.id))
        assertFalse(tmp.exists())
        assertEquals(listOf(n2.id), LocalScrubbingNotesStore(backing).listAll().map { it.id })

        // Scrub-erase final note -> BOTH backing and tmp files are deleted cleanly
        assertTrue(store1.scrubErase(n2.id))
        assertFalse("Backing file must be removed when empty", backing.exists())
        assertFalse("Tmp file must be removed when empty", tmp.exists())
        assertTrue("Notes directory must have 0 leftover files", dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun round2Fix2_smartTurnRefCountedBorrowDefersUnloadUntilConcurrentPredictExits() {
        val audioDir = tempFolder.newFolder("audio_st_lease")
        val scratchDir = tempFolder.newFolder("audio_st_scratch")
        File(audioDir, AudioModelCatalog.SMART_TURN_V3_FILENAME).apply {
            writeBytes("Q4ST\u0001\u0000\u0000\u0000smartturnweights".toByteArray(Charsets.US_ASCII))
        }

        val enteredPredict = CountDownLatch(1)
        val allowPredictFinish = CountDownLatch(1)
        val loadCount = AtomicInteger(0)
        val unloadCount = AtomicInteger(0)

        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 0L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun smartTurnLoad(modelPath: String, nThreads: Int): Long {
                loadCount.incrementAndGet()
                return 9001L
            }
            override fun smartTurnPredict(handle: Long, pcm16: ShortArray, sampleRate: Int, threshold: Float): Float {
                enteredPredict.countDown()
                allowPredictFinish.await(3, TimeUnit.SECONDS)
                return 0.88f
            }
            override fun smartTurnUnload(handle: Long) {
                unloadCount.incrementAndGet()
            }
        }

        val orchestrator = OfflineAudioOrchestrator(
            audioModelsDir = audioDir,
            scratchDir = scratchDir,
            backend = fakeBackend,
        )

        // Reuse check: consecutive borrows reuse the single loaded handle without reopening
        val h1 = orchestrator.withSmartTurnHandle { it }
        val h2 = orchestrator.withSmartTurnHandle { it }
        assertEquals(9001L, h1)
        assertEquals(9001L, h2)
        assertEquals(1, loadCount.get())

        // Concurrent release while predict is active must defer unload until borrow exits (0 UAF!)
        val predResult = AtomicReference(-1f)
        val worker = thread(name = "smart-turn-borrow-test") {
            predResult.set(
                orchestrator.withSmartTurnHandle { h ->
                    fakeBackend.smartTurnPredict(h, ShortArray(320), 16_000, 0.5f)
                },
            )
        }
        assertTrue("Worker must enter smartTurnPredict", enteredPredict.await(3, TimeUnit.SECONDS))
        orchestrator.releaseSmartTurn()
        assertEquals("smartTurnUnload MUST NOT run while predict borrow is active (0 UAF)", 0, unloadCount.get())

        allowPredictFinish.countDown()
        worker.join(3_000L)
        assertEquals(0.88f, predResult.get(), 0.001f)
        assertEquals("Deferred smartTurnUnload MUST run immediately once borrow exits", 1, unloadCount.get())

        // Production HarmonyViewModel must NOT wire raw unleased smartTurnHandleProvider
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertFalse(
            "HarmonyViewModel must use refcounted audioHandleLease instead of raw smartTurnHandleProvider",
            vmSrc.contains("smartTurnHandleProvider ="),
        )
    }

    @Test
    fun round2Fix3_localServiceAuthNeverLeaksCloudKeyToLoopbackNotesOrTajweed() = runBlocking {
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertFalse(
            "HarmonyViewModel must NOT pass raw st.apiKey for local notes when localApiServerEnabled is true",
            vmSrc.contains("if (st.localApiServerEnabled) st.apiKey else \"\""),
        )
        assertFalse(
            "QuranMushafPipeline must NOT receive endpoint.apiKey (cloud secret leak to loopback)",
            vmSrc.contains("engineApiKey = endpoint.apiKey"),
        )
        assertTrue(
            "QuranMushafPipeline must use effectiveLocalServiceApiKey(state)",
            vmSrc.contains("engineApiKey = effectiveLocalServiceApiKey(state)"),
        )
        assertTrue(
            "UserNotes methods must use effectiveLocalServiceApiKey(st)",
            Regex("effectiveLocalServiceApiKey\\(st\\)").findAll(vmSrc).count() >= 4,
        )

        val unavail = QuranTajweedEndpointClient.Unavailable.annotateUthmani("ٱللَّهُ", 8080, "", 4096)
        assertFalse(unavail.ok)
        assertFalse(unavail.endpointAvailable)
    }

    @Test
    fun round2Fix4_userNotesClientParsesLiveEngineStatsAndFailsClosedWithoutSplitBrain() = runBlocking {
        // 4A. Exact live C engine schema (src/q4_v8_endpoints.c): stats.live_notes, stats.journal_bytes, updated_sec
        val liveJson = """{"notes":[{"id":7,"subject":"Tea","body":"Mint","tags":"ar","updated_sec":1798206000}],"stats":{"live_notes":3,"journal_bytes":1024}}"""
        val parsed = UserNotesClient.parseNotesListJson(liveJson)
        assertNotNull(parsed)
        val liveParsed = parsed!!
        assertTrue(liveParsed.fromEngine)
        assertEquals(3, liveParsed.totalCount)
        assertEquals(1024L, liveParsed.journalBytes)
        assertEquals(1, liveParsed.notes.size)
        assertEquals(1_798_206_000_000L, liveParsed.notes.single().updatedAtMs)

        // 4B. Fail-closed on engine HTTP errors (401/403/413/500/507 and single-item 404): 0 local split-brain writes!
        val fallbackFile = File(tempFolder.newFolder("notes_split_brain"), "fallback.json")
        val fallbackStore = LocalScrubbingNotesStore(fallbackFile)
        for (errCode in listOf(401, 403, 413, 500, 507)) {
            val client = UserNotesClient(
                transport = object : UserNotesHttpTransport {
                    override suspend fun request(method: String, url: String, apiKey: String, jsonBody: String?): Pair<Int, String> =
                        errCode to """{"error":"engine_error_$errCode"}"""
                },
                fallbackStore = fallbackStore,
            )
            val addRes = client.addNote(8080, "", "Sub", "Body", "tag")
            assertFalse("HTTP $errCode addNote must fail closed", addRes.ok)
            assertTrue("HTTP $errCode addNote must stay attributed to engine", addRes.fromEngine)
            assertFalse("HTTP $errCode must NOT claim scrubbedOnDisk", addRes.scrubbedOnDisk)

            val editRes = client.editNote(8080, "", 1L, "Sub", "Body", "tag")
            assertFalse("HTTP $errCode editNote must fail closed", editRes.ok)
            assertTrue(editRes.fromEngine)
            assertFalse(editRes.scrubbedOnDisk)

            val delRes = client.eraseNotePermanently(8080, "", 1L)
            assertFalse("HTTP $errCode delete must fail closed", delRes.ok)
            assertTrue(delRes.fromEngine)
            assertFalse(delRes.scrubbedOnDisk)

            val listRes = client.listNotes(8080, "")
            assertTrue(listRes.fromEngine)
            assertTrue("HTTP $errCode listNotes must surface error", listRes.error.isNotBlank())

            val searchRes = client.searchNotes(8080, "", "Sub")
            assertTrue(searchRes.fromEngine)
            assertTrue("HTTP $errCode searchNotes must surface error", searchRes.error.isNotBlank())
        }
        assertTrue("Local fallback store MUST remain untouched on engine HTTP errors", fallbackStore.listAll().isEmpty())
        assertFalse("Local fallback file MUST NOT be created on engine HTTP errors", fallbackFile.exists())

        // Single-note 404 (note_not_found) MUST fail closed (never delete a colliding local note!)
        val client404 = UserNotesClient(
            transport = object : UserNotesHttpTransport {
                override suspend fun request(method: String, url: String, apiKey: String, jsonBody: String?): Pair<Int, String> =
                    404 to """{"error":"note_not_found"}"""
            },
            fallbackStore = fallbackStore,
        )
        val del404 = client404.eraseNotePermanently(8080, "", 99L)
        assertFalse(del404.ok)
        assertTrue(del404.fromEngine)
        assertFalse(del404.scrubbedOnDisk)

        // 503 (notes_db_disabled) gracefully falls back to local store
        val client503 = UserNotesClient(
            transport = object : UserNotesHttpTransport {
                override suspend fun request(method: String, url: String, apiKey: String, jsonBody: String?): Pair<Int, String> =
                    503 to """{"error":"notes_db_disabled"}"""
            },
            fallbackStore = fallbackStore,
        )
        val added503 = client503.addNote(8080, "", "Offline", "Fallback ok", "")
        assertTrue(added503.ok)
        assertFalse(added503.fromEngine)
        assertEquals(1, fallbackStore.listAll().size)
    }

    @Test
    fun round2Fix5_supertonic3EightStepHqAppliesInNonFullDuplexSpeakOrFallback() {
        val audioDir = tempFolder.newFolder("audio_st3_8step")
        val scratchDir = tempFolder.newFolder("audio_st3_scratch")
        File(audioDir, AudioModelCatalog.BYOM_SUPERTONIC3_Q4_FILENAME).apply {
            writeBytes(buildSyntheticQ4auBytes(modelKind = 5, sampleRate = 44_100))
        }

        val capturedSteps = AtomicInteger(-1)
        val capturedSr = AtomicInteger(-1)
        val capturedText = AtomicReference("")
        val wavFallbackCalls = AtomicInteger(0)
        val playedSr = AtomicInteger(-1)

        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 555L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int {
                wavFallbackCalls.incrementAndGet()
                return 0
            }
            override fun synthesizePcm16(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
            ): ShortArray {
                capturedSteps.set(odeSteps)
                capturedSr.set(outSampleRate)
                capturedText.set(text)
                return ShortArray(441) { 1200 }
            }
            override fun getCapabilities(handle: Long): String = "{}"
        }

        val orchestrator = OfflineAudioOrchestrator(
            audioModelsDir = audioDir,
            scratchDir = scratchDir,
            backend = fakeBackend,
            pcmPlayer = { parsed, _ ->
                playedSr.set(parsed.sampleRateHz)
                true
            },
        )
        orchestrator.setSupertonic3Steps(HarmonyPreferences.HQ_SUPERTONIC3_STEPS)
        val outcome = orchestrator.speakOrFallback(
            text = "بِسْمِ ٱللَّهِ ٱلرَّحْمَٰنِ",
            neuralVoiceEnabled = true,
            isArabicUi = true,
            onFallbackToSystemTts = { error("Should not fall back to system TTS") },
        )
        assertTrue(outcome.usedNeuralEngine)
        assertFalse(outcome.fellBackToSystemTts)
        assertEquals("Supertonic-3 8-step HQ MUST reach non-full-duplex synthesizePcm16", 8, capturedSteps.get())
        assertEquals(44_100, capturedSr.get())
        assertEquals(44_100, playedSr.get())
        assertEquals("Supertonic-3 path must NOT silently fall through to hardcoded 5-step synthesizeToWav", 0, wavFallbackCalls.get())
        assertFalse("Alif Wasla U+0671 must be folded safely", capturedText.get().contains('\u0671'))

        // Verify HarmonyViewModel forwards setSupertonic3Steps into offlineAudioOrchestrator
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("offlineAudioOrchestrator.setSupertonic3Steps("))
    }

    @Test
    fun round2Fix6_smartTurnV3EvaluatesOnlyOnPauseStrideOffLockAndHoldsMidThought() {
        val smartTurnCalls = AtomicInteger(0)
        val smartTurnProb = AtomicReference(0.18f)
        val transcribed = AtomicReference("")

        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 77L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float =
                if (pcm16.firstOrNull()?.toInt() == 8000) 0.90f else 0.05f
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String =
                """{"ok":true,"text":"complete sentence","language":"en"}"""
            override fun smartTurnPredict(handle: Long, pcm16: ShortArray, sampleRate: Int, threshold: Float): Float {
                smartTurnCalls.incrementAndGet()
                return smartTurnProb.get()
            }
        }
        val sink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }

        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = sink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                    transcribed.set(transcript)
                }
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 77L },
            smartTurnHandleProvider = { 88L },
            normalSilenceEndpointFrames = 20,
            briefSpeechThresholdFrames = 8,
            briefSpeechSilenceEndpointFrames = 25,
            ttsDispatcher = Dispatchers.Unconfined,
        )
        try {
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
            val voiced = ShortArray(320) { 8000 }
            val silent = ShortArray(320) { 0 }

            // 12 voiced frames -> enters USER_SPEAKING (speechStartFrames=3, plus 9 active frames): 0 Smart Turn calls!
            repeat(12) { session.processMicFrame(voiced) }
            assertEquals(FullDuplexState.USER_SPEAKING, session.snapshot.value.state)
            assertEquals("Smart Turn MUST NOT run during voiced speech", 0, smartTurnCalls.get())

            // 9 silent frames (< SMART_TURN_MIN_SILENCE_FRAMES=10): still 0 Smart Turn calls!
            repeat(9) { session.processMicFrame(silent) }
            assertEquals("Smart Turn MUST NOT run before 200 ms pause", 0, smartTurnCalls.get())

            // 11 more silent frames (total silence = 20 == normalSilenceEndpointFrames) while Smart Turn says mid-thought (0.18 < 0.50)
            repeat(11) { session.processMicFrame(silent) }
            assertEquals("Smart Turn must run strictly on 10, 15, 20 stride (3 calls, not 50 Hz)", 3, smartTurnCalls.get())
            assertEquals(
                "Smart Turn prob < threshold MUST extend patience instead of prematurely cutting user off",
                FullDuplexState.USER_SPEAKING,
                session.snapshot.value.state,
            )
            assertEquals("", transcribed.get())

            // Now user finishes thought -> Smart Turn predicts 0.91 on next stride (frame 25) -> clean endpoint!
            smartTurnProb.set(0.91f)
            repeat(5) { session.processMicFrame(silent) }
            assertEquals("complete sentence", transcribed.get())
        } finally {
            session.stop()
        }
    }

    @Test
    fun round2Fix7_userNotesSheetRemovesDuplicateLaunchRefreshAndSurfacesErrors() {
        val sheetSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/UserNotesSheet.kt").readText()
        assertFalse(
            "UserNotesSheet must NOT duplicate openUserNotesSheet() refresh via LaunchedEffect(Unit)",
            sheetSrc.contains("LaunchedEffect(Unit)"),
        )
        assertTrue("UserNotesSheet must render errorMessage banner", sheetSrc.contains("errorMessage.isNotBlank()"))
        assertTrue("UserNotesSheet must offer Retry button", sheetSrc.contains("strings.userNotesRetryBtn"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue("HarmonyViewModel must serialize notes CRUD via userNotesMutex", vmSrc.contains("userNotesMutex.withLock"))
        assertTrue("HarmonyViewModel must surface userNotesError in UiState", vmSrc.contains("val userNotesError: String"))

        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue("HarmonyApp must pass state.userNotesError into UserNotesSheet", appSrc.contains("errorMessage = state.userNotesError"))

        assertTrue(EnglishStrings.userNotesRetryBtn.isNotBlank())
        assertTrue(ArabicStrings.userNotesRetryBtn.isNotBlank())
        assertNotEquals(EnglishStrings.userNotesRetryBtn, ArabicStrings.userNotesRetryBtn)
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.userNotesRetryBtn))
    }
}
