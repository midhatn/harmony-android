// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.agent.AgentPauseReason
import com.harmony.qwen4.agent.AgentRecoveryCheckpoint
import com.harmony.qwen4.agent.AgentTaskStatus
import com.harmony.qwen4.agent.CrossDeviceWorkflowEngine
import com.harmony.qwen4.agent.CrossDeviceWorkflowExecutors
import com.harmony.qwen4.agent.CrossDeviceWorkflowTemplate
import com.harmony.qwen4.agent.HarmonyMcpQuickSetupGuide
import com.harmony.qwen4.agent.InMemoryAgentStateStore
import com.harmony.qwen4.agent.ParallelAgentOrchestrator
import com.harmony.qwen4.data.ClauseStreamSplitter
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.NeuralVoicePreset
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.Personalization
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class OfflineAudioAndCrossDeviceWorkflowUnitTest {

    private fun buildSyntheticQ4auBytes(
        kindCode: Int,
        version: Int = 1,
        sampleRate: Int = 16_000,
        nMelBins: Int = 128,
        nFft: Int = 400,
        hopLength: Int = 160,
        nTensors: Int = 12,
        magic: String = "Q4AU",
    ): ByteArray {
        val buf = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(magic.toByteArray(Charsets.US_ASCII), 0, 4)
        buf.putInt(version)
        buf.putInt(kindCode)
        buf.putInt(0) // flags
        buf.putInt(nTensors)
        buf.putInt(sampleRate)
        buf.putInt(nMelBins)
        buf.putInt(nFft)
        buf.putInt(hopLength)
        return buf.array()
    }

    private fun buildSyntheticPcm16Wav(sampleRate: Int = 24_000, numSamples: Int = 240): ByteArray {
        val dataBytes = numSamples * 2
        val totalSize = 44 + dataBytes
        val bb = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(totalSize - 8)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16) // PCM fmt chunk size
        bb.putShort(1) // PCM
        bb.putShort(1) // mono
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2) // byteRate
        bb.putShort(2) // blockAlign
        bb.putShort(16) // bitsPerSample
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes)
        for (i in 0 until numSamples) {
            bb.putShort(((i % 32) * 100).toShort())
        }
        return bb.array()
    }

    private fun locateAppFile(rel: String): File {
        val direct = File(rel)
        if (direct.isFile) return direct
        val fromRoot = File("app", rel)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $rel from cwd=${File(".").absolutePath}")
    }

    private fun locateRepoFile(rel: String): File {
        val direct = File(rel)
        if (direct.isFile) return direct
        val parent = File("..", rel)
        if (parent.isFile) return parent
        error("Could not locate repo file $rel from cwd=${File(".").absolutePath}")
    }

    @Test
    fun audioModelCatalogDefinesFlagshipCohereAudarBundlePinsVerifiedShaAndAcceptsFallbacks() {
        assertEquals(2, AudioModelCatalog.OFFICIAL_PACKS.size)
        for (pack in AudioModelCatalog.ALL_KNOWN_PACKS) {
            assertTrue("Pack ${pack.id} must be Play commercial-allowed", AudioModelCatalog.isPlayCommercialAllowed(pack))
            assertTrue(pack.supportsArabic && pack.supportsEnglish && pack.supportsTashkeel)
        }
        // Exact pinned verified Cohere Transcribe 2.0 2B (v4.0.0 default ASR) & Supertonic-3 Q8 (v4.0.0 default TTS)
        assertEquals(AudioModelKind.COHERE_ASR2, AudioModelCatalog.COHERE_TRANSCRIBE_2_2B_PRO_PACK.kind)
        assertEquals(3, AudioModelKind.COHERE_ASR2.headerCode)
        assertEquals("cohere_2b_uniform_q4_decq8.q4aud", AudioModelCatalog.COHERE_TRANSCRIBE_2_2B_PRO_PACK.filename)
        assertEquals(1_279_792_000L, AudioModelCatalog.COHERE_TRANSCRIBE_2_2B_PRO_PACK.sizeBytes)
        assertEquals(
            "e4727d504b5c17f153d132410b0fc3075344ec52cc9a9d6a0ab5dba26d6d215f",
            AudioModelCatalog.COHERE_TRANSCRIBE_2_2B_PRO_PACK.expectedSha256,
        )
        assertEquals(
            "https://huggingface.co/MidhatN/Harmony-v4/resolve/main/voice/cohere_2b_uniform_q4_decq8.q4aud",
            AudioModelCatalog.COHERE_TRANSCRIBE_2_2B_PRO_PACK.downloadUrl,
        )
        assertEquals(16_000, AudioModelCatalog.COHERE_TRANSCRIBE_2_2B_PRO_PACK.sampleRateHz)

        assertEquals(AudioModelKind.SUPERTONIC3_TTS, AudioModelCatalog.SUPERTONIC3_Q8_V4_PACK.kind)
        assertEquals(5, AudioModelKind.SUPERTONIC3_TTS.headerCode)
        assertEquals("supertonic3_q8.q4aud", AudioModelCatalog.SUPERTONIC3_Q8_V4_PACK.filename)
        assertEquals(107_584_448L, AudioModelCatalog.SUPERTONIC3_Q8_V4_PACK.sizeBytes)
        assertEquals(
            "9fe058765a44fb6c8477a9e6188a0e1b6b31d978a026c288fc12ebadf8610be3",
            AudioModelCatalog.SUPERTONIC3_Q8_V4_PACK.expectedSha256,
        )
        assertEquals(
            "https://huggingface.co/MidhatN/Harmony-v4/resolve/main/voice/supertonic3_q8.q4aud",
            AudioModelCatalog.SUPERTONIC3_Q8_V4_PACK.downloadUrl,
        )
        assertEquals(44_100, AudioModelCatalog.SUPERTONIC3_Q8_V4_PACK.sampleRateHz)

        // Legacy Nano & Audar-TTS-V1-Flash remain in ALL_KNOWN_PACKS for local BYOM verification
        assertEquals("cohere_transcribe_2_nano_q4q8.q4aud", AudioModelCatalog.COHERE_TRANSCRIBE_2_NANO_PACK.filename)
        assertEquals(294_189_952L, AudioModelCatalog.COHERE_TRANSCRIBE_2_NANO_PACK.sizeBytes)
        assertEquals("audar_tts_v1_flash_neucodec_q8.q4aud", AudioModelCatalog.AUDAR_TTS_V1_FLASH_NEUCODEC_PACK.filename)
        assertEquals(788_900_352L, AudioModelCatalog.AUDAR_TTS_V1_FLASH_NEUCODEC_PACK.sizeBytes)
        assertEquals(2, AudioModelKind.SILMA_TTS_V1_VOCOS.headerCode)
        assertEquals("silma_tts_v1_vocos_q8.q4aud", AudioModelCatalog.LEGACY_SILMA_TTS_Q8_FILENAME)

        val dir = Files.createTempDirectory("harmony_audio_catalog_test").toFile()
        try {
            val nanoFile = File(dir, AudioModelCatalog.COHERE_TRANSCRIBE_2_NANO_PACK.filename)
            val audarOfficialFile = File(dir, AudioModelCatalog.AUDAR_TTS_V1_FLASH_NEUCODEC_PACK.filename)
            val audarByomFile = File(dir, AudioModelCatalog.BYOM_AUDAR_CUSTOM_FILENAME)
            val silmaOfficialFile = File(dir, AudioModelCatalog.LEGACY_SILMA_TTS_Q8_FILENAME)
            val silmaLegacyFile = File(dir, AudioModelCatalog.LEGACY_SILMA_TTS_FILENAME)
            nanoFile.writeBytes(buildSyntheticQ4auBytes(kindCode = AudioModelKind.COHERE_ASR2.headerCode, sampleRate = 16_000, nFft = 512))
            audarOfficialFile.writeBytes(buildSyntheticQ4auBytes(kindCode = AudioModelKind.AUDAR_TTS_NEUCODEC.headerCode, sampleRate = 24_000, nMelBins = 0, nFft = 1920, hopLength = 480))
            audarByomFile.writeBytes(buildSyntheticQ4auBytes(kindCode = AudioModelKind.AUDAR_TTS_NEUCODEC.headerCode, sampleRate = 24_000, nMelBins = 0, nFft = 1920, hopLength = 480))
            silmaOfficialFile.writeBytes(buildSyntheticQ4auBytes(kindCode = AudioModelKind.SILMA_TTS_V1_VOCOS.headerCode, sampleRate = 24_000, nMelBins = 100, nFft = 1024, hopLength = 256))
            silmaLegacyFile.writeBytes(buildSyntheticQ4auBytes(kindCode = AudioModelKind.SILMA_TTS_V1_VOCOS.headerCode, sampleRate = 24_000, nMelBins = 100, nFft = 1024, hopLength = 256))

            // Tampered / unverified synthetic files using official pinned filenames MUST be rejected by pinned SHA-256!
            assertFalse(
                "Official Nano filename with non-matching SHA-256 MUST fail pinned digest check",
                AudioModelCatalog.validateAsrPackFile(nanoFile).valid,
            )
            assertFalse(
                "Official Audar Q8 filename with non-matching SHA-256 MUST fail pinned digest check",
                AudioModelCatalog.validateTtsPackFile(audarOfficialFile).valid,
            )
            assertTrue(
                "Legacy BYOM SILMA Q8 file stays accepted locally via header validation",
                AudioModelCatalog.validateTtsPackFile(silmaOfficialFile).valid,
            )

            val nanoSha = AudioModelCatalog.computeFileSha256(nanoFile)
            val nanoOk = AudioModelCatalog.validateAsrPackFile(nanoFile, expectedSha256Override = nanoSha)
            assertTrue("Explicit matching SHA-256 override passes ASR gate", nanoOk.valid)
            assertEquals(16_000, nanoOk.header?.sampleRate)
            assertEquals(AudioModelKind.COHERE_ASR2, nanoOk.header?.modelKind)

            val audarSha = AudioModelCatalog.computeFileSha256(audarOfficialFile)
            val audarOverrideOk = AudioModelCatalog.validateTtsPackFile(audarOfficialFile, expectedSha256Override = audarSha)
            assertTrue("Explicit matching SHA-256 override passes TTS gate", audarOverrideOk.valid)
            assertEquals(AudioModelKind.AUDAR_TTS_NEUCODEC, audarOverrideOk.header?.modelKind)

            val silmaSha = AudioModelCatalog.computeFileSha256(silmaOfficialFile)
            val silmaOverrideOk = AudioModelCatalog.validateTtsPackFile(silmaOfficialFile, expectedSha256Override = silmaSha)
            assertTrue("Explicit matching SHA-256 override passes official SILMA TTS gate", silmaOverrideOk.valid)
            assertEquals(AudioModelKind.SILMA_TTS_V1_VOCOS, silmaOverrideOk.header?.modelKind)

            // Official v4 Cohere 2B & Supertonic-3 Q8 filenames enforce pinned SHA-256 fail-closed!
            val pro2bOfficialFile = File(dir, AudioModelCatalog.V4_COHERE_2B_FILENAME).apply {
                writeBytes(buildSyntheticQ4auBytes(kindCode = AudioModelKind.COHERE_ASR2.headerCode, sampleRate = 16_000, nFft = 512))
            }
            val pro2bShaFail = AudioModelCatalog.validateAsrPackFile(pro2bOfficialFile)
            assertFalse("Pinned official Cohere 2B pack MUST fail on wrong SHA-256", pro2bShaFail.valid)
            assertTrue(pro2bShaFail.error.contains("SHA-256 mismatch"))
            val pro2bSha = AudioModelCatalog.computeFileSha256(pro2bOfficialFile)
            val pro2bOverrideOk = AudioModelCatalog.validateAsrPackFile(pro2bOfficialFile, expectedSha256Override = pro2bSha)
            assertTrue("Explicit matching SHA-256 override passes official Cohere 2B gate", pro2bOverrideOk.valid)
            assertEquals(AudioModelKind.COHERE_ASR2, pro2bOverrideOk.header?.modelKind)

            val st3OfficialFile = File(dir, AudioModelCatalog.V4_SUPERTONIC3_Q8_FILENAME).apply {
                writeBytes(buildSyntheticQ4auBytes(kindCode = AudioModelKind.SUPERTONIC3_TTS.headerCode, sampleRate = 44_100, nFft = 1024))
            }
            val st3ShaFail = AudioModelCatalog.validateTtsPackFile(st3OfficialFile)
            assertFalse("Pinned official Supertonic-3 Q8 pack MUST fail on wrong SHA-256", st3ShaFail.valid)
            assertTrue(st3ShaFail.error.contains("SHA-256 mismatch"))

            // Validator seamlessly accepts BOTH custom BYOM model_kind=3 AND model_kind=1 (legacy Qwen3-ASR)
            val byomCohereFile = File(dir, AudioModelCatalog.BYOM_COHERE_CUSTOM_FILENAME).apply {
                writeBytes(buildSyntheticQ4auBytes(kindCode = AudioModelKind.COHERE_ASR2.headerCode, sampleRate = 16_000, nFft = 512))
            }
            val byomCohereOk = AudioModelCatalog.validateAsrPackFile(byomCohereFile)
            assertTrue("Custom BYOM Cohere (model_kind=3) must pass ASR validator without hitting Nano/2B pinned SHAs", byomCohereOk.valid)
            assertEquals(AudioModelKind.COHERE_ASR2, byomCohereOk.header?.modelKind)

            val legacyQwen3File = File(dir, AudioModelCatalog.LEGACY_QWEN3_ASR_06B_FILENAME).apply {
                writeBytes(buildSyntheticQ4auBytes(kindCode = AudioModelKind.QWEN3_ASR_06B.headerCode, sampleRate = 16_000, nFft = 400))
            }
            val legacyQwen3Ok = AudioModelCatalog.validateAsrPackFile(legacyQwen3File)
            assertTrue("Legacy Qwen3-ASR (model_kind=1) must remain accepted for ASR packs", legacyQwen3Ok.valid)
            assertEquals(AudioModelKind.QWEN3_ASR_06B, legacyQwen3Ok.header?.modelKind)

            // TTS validator seamlessly accepts BOTH BYOM model_kind=4 (Audar-TTS) AND legacy SILMA (model_kind=2) without hitting official SHAs
            val audarByomOk = AudioModelCatalog.validateTtsPackFile(audarByomFile)
            assertTrue("BYOM Audar-TTS + NeuCodec (model_kind=4) must pass TTS validator without hitting official Q8 SHA", audarByomOk.valid)
            assertEquals(AudioModelKind.AUDAR_TTS_NEUCODEC, audarByomOk.header?.modelKind)
            val silmaOk = AudioModelCatalog.validateTtsPackFile(silmaLegacyFile)
            assertTrue("Legacy SILMA TTS v1 + Vocos (model_kind=2) fallback must pass TTS validator", silmaOk.valid)
            assertEquals(AudioModelKind.SILMA_TTS_V1_VOCOS, silmaOk.header?.modelKind)

            // Cross-role rejection (ASR != TTS)
            assertFalse("ASR pack validated as TTS MUST be rejected", AudioModelCatalog.validateTtsPackFile(byomCohereFile).valid)
            assertFalse("TTS pack validated as ASR MUST be rejected", AudioModelCatalog.validateAsrPackFile(audarByomFile).valid)
            assertFalse("SILMA TTS validated as ASR MUST be rejected", AudioModelCatalog.validateAsrPackFile(silmaLegacyFile).valid)

            val badMagicFile = File(dir, "bad.q4aud").apply {
                writeBytes(buildSyntheticQ4auBytes(kindCode = 4, magic = "NOPE"))
            }
            assertFalse(AudioModelCatalog.validateTtsPackFile(badMagicFile).valid)

            // Priority check: BYOM Cohere (model_kind=3) & BYOM Audar (model_kind=4) preferred over legacy while fake official packs are rejected
            val installed = AudioModelCatalog.inspectInstalledPacks(dir)
            assertTrue(installed.asrValid)
            assertTrue(installed.ttsValid)
            assertEquals(byomCohereFile, installed.asrPackFile)
            assertEquals(AudioModelKind.COHERE_ASR2, installed.asrModelKind)
            assertEquals(audarByomFile, installed.ttsPackFile)
            assertEquals(AudioModelKind.AUDAR_TTS_NEUCODEC, installed.ttsModelKind)

            // When BYOM Audar & Cohere are absent, inspectInstalledPacks seamlessly falls back to legacy SILMA (kind=2) + Qwen3-ASR (kind=1)
            audarByomFile.delete()
            byomCohereFile.delete()
            pro2bOfficialFile.delete()
            val fallbackInstalled = AudioModelCatalog.inspectInstalledPacks(dir)
            assertTrue(fallbackInstalled.asrValid)
            assertTrue(fallbackInstalled.ttsValid)
            assertEquals(legacyQwen3File, fallbackInstalled.asrPackFile)
            assertEquals(AudioModelKind.QWEN3_ASR_06B, fallbackInstalled.asrModelKind)
            assertEquals(silmaOfficialFile, fallbackInstalled.ttsPackFile)
            assertEquals(AudioModelKind.SILMA_TTS_V1_VOCOS, fallbackInstalled.ttsModelKind)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun harmonyAudioNativeGracefullyDegradesWhenLibraryUnavailableAndParsesJson() {
        // Host JVM has no libharmony_audio_engine.so -> safe* wrappers MUST degrade with zero crashes
        assertEquals(0L, HarmonyAudioNative.safeOpen("", "", 4))
        assertEquals(
            HarmonyAudioNative.RC_NOT_LOADED,
            HarmonyAudioNative.safeSynthesizeToWav(1L, "مرحبا", "ar", "/tmp/out.wav", 1.0f),
        )
        val errTranscript = HarmonyAudioNative.parseTranscriptionJson(
            HarmonyAudioNative.safeTranscribeWav(1L, "/tmp/in.wav", "auto"),
        )
        assertFalse(errTranscript.ok)
        assertTrue(errTranscript.error.isNotBlank())

        val okTranscript = HarmonyAudioNative.parseTranscriptionJson(
            """{"ok":true,"text":"مرحباً Harmony 2026","language":"ar","rtf":0.28,"duration_ms":3400}""",
        )
        assertTrue(okTranscript.ok)
        assertEquals("مرحباً Harmony 2026", okTranscript.text)
        assertEquals("ar", okTranscript.language)
        assertEquals(0.28f, okTranscript.rtf, 0.001f)
        assertEquals(3400L, okTranscript.durationMs)

        val caps = HarmonyAudioNative.parseCapabilitiesJson(
            """{"native_loaded":true,"asr_ready":true,"tts_ready":true,"sample_rate_asr":16000,"sample_rate_tts":24000,"backend":"arm64_neon"}""",
        )
        assertTrue(caps.nativeLoaded && caps.asrReady && caps.ttsReady)
        assertEquals(16_000, caps.sampleRateAsr)
        assertEquals(24_000, caps.sampleRateTts)
        assertEquals("arm64_neon", caps.backend)
    }

    @Test
    fun offlineAudioOrchestratorTranscribesSafWavAndFallsBackToSystemTtsCleanly() {
        val mimes = OfflineAudioOrchestrator.buildSafAudioPickerMimeTypes()
        assertTrue("SAF picker must include audio/*", mimes.contains("audio/*"))
        assertEquals("ar", OfflineAudioOrchestrator.detectLanguageHint("مرحباً بكم في هارموني", isArabicUi = false))
        assertEquals("en", OfflineAudioOrchestrator.detectLanguageHint("Hello Harmony", isArabicUi = false))

        val capturedLangHints = mutableListOf<String>()
        val capturedTtsLangHints = mutableListOf<String>()
        val closeCalls = AtomicInteger(0)
        val root = Files.createTempDirectory("harmony_audio_orch_test").toFile()
        val modelsDir = File(root, "audio_models").apply { mkdirs() }
        val scratchDir = File(root, "scratch").apply { mkdirs() }
        try {
            val sampleWav = File(root, "note.wav").apply { writeBytes(buildSyntheticPcm16Wav(16_000, 160)) }

            val fakeBackend = object : HarmonyAudioBackend {
                override var isAvailable: Boolean = true
                override val unavailableReason: String = "unavailable"
                override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 42L
                override fun close(handle: Long) {
                    closeCalls.incrementAndGet()
                }

                override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String {
                    capturedLangHints += langHint
                    return """{"ok":true,"text":"اجتماع الفريق غداً الساعة 10 صباحاً","language":"ar","rtf":0.22,"duration_ms":2100}"""
                }

                override fun synthesizeToWav(
                    handle: Long,
                    text: String,
                    langHint: String,
                    outWavPath: String,
                    speed: Float,
                ): Int {
                    capturedTtsLangHints += langHint
                    File(outWavPath).writeBytes(buildSyntheticPcm16Wav(sampleRate = 24_000, numSamples = 480))
                    return HarmonyAudioNative.RC_OK
                }

                override fun getCapabilities(handle: Long): String =
                    """{"native_loaded":true,"asr_ready":true,"tts_ready":true}"""
            }

            var playedSampleRate = 0
            val orch = OfflineAudioOrchestrator(
                audioModelsDir = modelsDir,
                scratchDir = scratchDir,
                backend = fakeBackend,
                pcmPlayer = { parsed, _ ->
                    playedSampleRate = parsed.sampleRateHz
                    true
                },
            )

            // 1. Before downloading packs: ASR reports packMissing & TTS falls back cleanly to system TTS
            val missingAsr = orch.transcribeAudioFile(sampleWav, "note.wav", isArabicUi = true)
            assertFalse(missingAsr.ok)
            assertTrue(missingAsr.packMissing)

            var systemTtsFallbackText = ""
            val fallbackOutcome = orch.speakOrFallback(
                text = "**مرحباً** بكم",
                neuralVoiceEnabled = true,
                speed = 1.0f,
                isArabicUi = true,
                onFallbackToSystemTts = { systemTtsFallbackText = it },
            )
            assertFalse(fallbackOutcome.usedNeuralEngine)
            assertTrue(fallbackOutcome.fellBackToSystemTts)
            assertEquals("مرحباً بكم", systemTtsFallbackText)

            // 2. Stage valid Q4AU v1 Cohere2 (model_kind=3 BYOM) + Audar-TTS-V1-Flash (model_kind=4 BYOM) -> offline ASR & 24 kHz TTS succeed
            File(modelsDir, AudioModelCatalog.BYOM_COHERE_CUSTOM_FILENAME).writeBytes(
                buildSyntheticQ4auBytes(AudioModelKind.COHERE_ASR2.headerCode, sampleRate = 16_000, nFft = 512),
            )
            File(modelsDir, AudioModelCatalog.BYOM_AUDAR_CUSTOM_FILENAME).writeBytes(
                buildSyntheticQ4auBytes(AudioModelKind.AUDAR_TTS_NEUCODEC.headerCode, sampleRate = 24_000, nMelBins = 0, nFft = 1920, hopLength = 480),
            )

            // Duration-aware auto:ar + clean default & verbatim SAF option + immediate releaseAfterTranscribe
            val asrRes = orch.transcribeAudioFile(
                audioFile = sampleWav,
                displayName = "note.wav",
                isArabicUi = true,
                verbatim = true,
                releaseAfterTranscribe = true,
            )
            assertTrue(asrRes.ok)
            assertEquals("اجتماع الفريق غداً الساعة 10 صباحاً", asrRes.transcript)
            assertEquals("ar", asrRes.language)
            assertEquals(listOf("auto:ar,verbatim"), capturedLangHints)
            assertFalse("releaseAfterTranscribe must immediately unmap audio weights for 0 MB idle RAM", orch.hasActiveNativeSession)
            assertEquals(1, closeCalls.get())

            var fallbackCalledWhenNeuralReady = false
            val neuralOutcome = orch.speakOrFallback(
                text = "أهلاً وسهلاً في هارموني",
                neuralVoiceEnabled = true,
                speed = 1.0f,
                isArabicUi = true,
                voicePreset = NeuralVoicePreset.DEMO_FEMALE_2,
                onFallbackToSystemTts = { fallbackCalledWhenNeuralReady = true },
            )
            assertTrue("Expected offline Audar-TTS neural playback", neuralOutcome.usedNeuralEngine)
            assertFalse(neuralOutcome.fellBackToSystemTts)
            assertFalse(fallbackCalledWhenNeuralReady)
            assertEquals(24_000, playedSampleRate)
            assertEquals(listOf("ar;voice=demo_female_2"), capturedTtsLangHints)
            assertTrue(orch.hasActiveNativeSession)

            // 12 GB RAM coexistence: explicit releaseNativeSession() immediately closes native handle -> 0 MB RAM overhead
            orch.releaseNativeSession()
            assertFalse(orch.hasActiveNativeSession)
            assertEquals(2, closeCalls.get())
            orch.releaseNativeSession() // Idempotent
            assertEquals(2, closeCalls.get())

            // 3. When user turns off Neural Voice toggle -> routes directly to system TTS
            var offToggleFallback = false
            val toggleOffOutcome = orch.speakOrFallback(
                text = "Hello Harmony",
                neuralVoiceEnabled = false,
                onFallbackToSystemTts = { offToggleFallback = true },
            )
            assertFalse(toggleOffOutcome.usedNeuralEngine)
            assertTrue(toggleOffOutcome.fellBackToSystemTts)
            assertTrue(offToggleFallback)

            orch.close()
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun durationAwareLangHintsCleanVsVerbatimAnd12GbReleaseLifecycleWiredEndToEnd() {
        // Duration-aware bilingual hints matching src_audio/q4_asr_cohere2.c (0 JNI ABI changes)
        assertEquals("auto:en", OfflineAudioOrchestrator.buildDurationAwareLangHint("auto", isArabicUi = false, lastTurnWasArabic = false, verbatim = false))
        assertEquals("auto:ar", OfflineAudioOrchestrator.buildDurationAwareLangHint("auto", isArabicUi = true, lastTurnWasArabic = false, verbatim = false))
        assertEquals("auto:ar", OfflineAudioOrchestrator.buildDurationAwareLangHint("auto", isArabicUi = false, lastTurnWasArabic = true, verbatim = false))
        assertEquals("auto:ar,verbatim", OfflineAudioOrchestrator.buildDurationAwareLangHint("auto", isArabicUi = false, lastTurnWasArabic = true, verbatim = true))
        assertEquals("auto:en,verbatim", OfflineAudioOrchestrator.buildDurationAwareLangHint("auto", isArabicUi = false, lastTurnWasArabic = false, verbatim = true))
        assertEquals("en,verbatim", OfflineAudioOrchestrator.buildDurationAwareLangHint("en-US", verbatim = true))
        assertEquals("ar", OfflineAudioOrchestrator.buildDurationAwareLangHint("ar-SA", verbatim = false))

        // Live Full-Duplex Voice strictly keeps clean mode (never forwards ",verbatim" to Qwen4)
        var capturedLiveHint = ""
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 9L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = ""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = """{"full_duplex_vad":true}"""
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = 0.9f
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String {
                capturedLiveHint = langHint
                return """{"ok":true,"text":"مرحباً","language":"ar"}"""
            }
        }
        val noopSink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }
        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = noopSink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {}
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 9L },
        )
        session.setLanguageHint("auto:ar,verbatim")
        session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
        val frame = ShortArray(FullDuplexVoiceSession.FRAME_SAMPLES_20MS) { 120 }
        repeat(FullDuplexVoiceSession.DEFAULT_SPEECH_START_FRAMES) { session.processMicFrame(frame) }
        session.triggerManualInterruptOrSend()
        assertEquals("Live Voice must keep clean mode with duration-aware auto:ar hint", "auto:ar", capturedLiveHint)

        // Verify 12 GB RAM coexistence release wiring in LiveVoiceScreen + HarmonyViewModel + clean Voice Bundle card in ModelsScreen
        val liveSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/LiveVoiceScreen.kt").readText()
        assertTrue(liveSrc.contains("vm.releaseAudioNativeSession()"))
        assertTrue(liveSrc.contains("Lifecycle.Event.ON_STOP"))

        val vmSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("offlineAudioOrchestrator.releaseNativeSession()"))
        assertTrue(vmSrc.contains("buildDurationAwareLangHint"))

        val modelsSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertTrue(modelsSrc.contains("HarmonyPackCatalog.USER_VISIBLE_PACKS"))
        assertTrue(modelsSrc.contains("HarmonyPackId.VOICE"))
        assertTrue(modelsSrc.contains("strings.packVoiceTitle"))

        assertTrue(CrossDeviceWorkflowTemplate.VOICE_NOTE_TO_ACTION_PLAN.stepLabels.first().contains("Cohere Transcribe 2.0 2B"))

        // 6 built-in synthetic voice presets + Audar voice-mode system prompt + ClauseStreamSplitter sanitizer + AudarAI License v1.0 attributions
        assertEquals(6, NeuralVoicePreset.entries.size)
        assertEquals("demo_male_1", NeuralVoicePreset.DEFAULT.id)
        assertEquals(NeuralVoicePreset.DEMO_MALE_2, NeuralVoicePreset.next(NeuralVoicePreset.DEMO_MALE_1))
        assertEquals("en;voice=demo_female_1", OfflineAudioOrchestrator.buildTtsLangHint("Hello", false, NeuralVoicePreset.DEMO_FEMALE_1))
        assertEquals("ar;voice=demo_male_3", OfflineAudioOrchestrator.buildTtsLangHint("مرحباً", true, NeuralVoicePreset.DEMO_MALE_3))

        assertTrue(Personalization.VOICE_MODE_DIRECTIVE.contains("Spell out dates, numbers, and acronyms"))
        assertTrue(Personalization.VOICE_MODE_DIRECTIVE.contains("[laughs]"))

        // Stacked & malformed Audar expression tags are sanitized cleanly (max 1 valid tag per clause, <= 220 chars)
        val sanitized = ClauseStreamSplitter.cleanClausePreservingTashkeel("[laughs] [excited] [laughs loudly] أهلاً بِكُمْ في هارموني!")
        assertTrue("First valid single Audar tag must be preserved: $sanitized", sanitized.startsWith("[laughs] "))
        assertFalse("Stacked second tag must be stripped: $sanitized", sanitized.contains("[excited]"))
        assertFalse("Malformed multi-word tag must be stripped: $sanitized", sanitized.contains("[laughs loudly]"))
        assertTrue("Arabic Tashkeel must remain intact: $sanitized", sanitized.contains("بِكُمْ"))

        val longSplitter = ClauseStreamSplitter()
        val longText = (1..40).joinToString(" ") { "word$it" }
        val chunks = longSplitter.pushDelta(longText) + longSplitter.flush()
        assertTrue("Long unpunctuated text must split into multiple chunks", chunks.size >= 2)
        assertTrue("Every emitted clause must respect <= 220 char Audar cap", chunks.all { it.length <= ClauseStreamSplitter.DEFAULT_MAX_CLAUSE_CHARS })

        // Mandatory v4.0.0 Voice Pack + Legacy BYOM AudarAI Open License v1.0 compliance across NOTICE & Settings UI
        val noticeText = locateRepoFile("NOTICE").readText()
        assertTrue(noticeText.contains("Supertone/supertonic-3"))
        assertTrue(noticeText.contains("BIGSCIENCE_OPEN_RAIL_M.txt"))
        assertTrue(noticeText.contains("pipecat-ai/smart-turn-v3"))
        assertTrue(noticeText.contains(AudioModelCatalog.V4_COHERE_2B_SHA256))
        assertTrue(noticeText.contains(AudioModelCatalog.V4_SUPERTONIC3_Q8_SHA256))
        assertTrue(noticeText.contains(AudioModelCatalog.V4_SMART_TURN_SHA256))
        assertTrue(noticeText.contains("Audar-TTS-V1-Flash"))
        assertTrue(noticeText.contains(AudioModelCatalog.AUDARAI_OPEN_LICENSE_V1_URL))
        assertTrue(noticeText.contains("neuphonic/neucodec"))

        val settingsSrc = locateAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("AUDARAI_OPEN_LICENSE_V1_URL"))
        assertTrue(settingsSrc.contains("NeuralVoicePreset.entries"))
        assertTrue(liveSrc.contains("cycleNeuralVoicePreset()"))
    }

    @Test
    fun crossDeviceWorkflowEngineEnforcesExplicitConfirmationCheckpointsAndFailClosedReconcile() = runBlocking<Unit> {
        val store = InMemoryAgentStateStore()
        val orchestrator = ParallelAgentOrchestrator(
            store = store,
            ioDispatcher = Dispatchers.Default,
            initialRecoveryEnabled = true,
        )
        val engine = CrossDeviceWorkflowEngine(orchestrator)

        try {
            // 1. SCAN_AND_SEND_TO_PC: completes OCR + Qwen4 summary, pauses in WAITING_APPROVAL before remote write
            val remotePushCount = AtomicInteger(0)
            val ocrCount = AtomicInteger(0)
            val approvedExecutors = object : CrossDeviceWorkflowExecutors {
                override suspend fun runWaraqaOcr(sourceInput: String): String {
                    ocrCount.incrementAndGet()
                    return "OCR_TEXT:$sourceInput"
                }

                override suspend fun runOfflineAsr(audioPathOrInput: String): String = audioPathOrInput
                override suspend fun runLocalQwenSummary(template: CrossDeviceWorkflowTemplate, rawContent: String): String =
                    "SUMMARY($rawContent)"

                override suspend fun pushToPairedDesktop(
                    targetHandle: String,
                    toolName: String,
                    formattedContent: String,
                    requestId: String,
                ): String {
                    remotePushCount.incrementAndGet()
                    return "OK:$targetHandle:$toolName"
                }
            }

            val taskId1 = engine.launchWorkflow(
                template = CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC,
                inputPayload = "whiteboard_arabic.png",
                targetHandle = "@pc",
                pushToRemoteDesktop = true,
                executors = approvedExecutors,
            )

            val pending = withTimeout(5_000L) {
                while (engine.activeConfirmation.value == null) delay(15L)
                engine.activeConfirmation.value!!
            }
            assertEquals(taskId1, pending.taskId)
            assertEquals("@pc", pending.targetHandle)
            assertEquals(0, remotePushCount.get())
            assertEquals(AgentTaskStatus.WAITING_APPROVAL, store.getTask(taskId1)?.status)
            val cpBeforeConfirm = AgentRecoveryCheckpoint.fromJsonString(store.getTask(taskId1)?.checkpointJson)
            assertEquals("Steps 1 & 2 must already be checkpointed before confirmation", 2, cpBeforeConfirm?.lastCompletedStepSeq)

            assertTrue(engine.resolveConfirmation(taskId1, approved = true))
            withTimeout(5_000L) {
                while (store.getTask(taskId1)?.status != AgentTaskStatus.COMPLETED) delay(15L)
            }
            assertEquals(1, remotePushCount.get())
            assertNull("uncertainCallId must clear after confirmed remote write", store.getTask(taskId1)?.uncertainCallId)

            // 2. DEEP_LOCAL_RESEARCH_TO_DESKTOP declined by user -> zero remote writes, local output preserved
            val declinedPushCount = AtomicInteger(0)
            val taskId2 = engine.launchWorkflow(
                template = CrossDeviceWorkflowTemplate.DEEP_LOCAL_RESEARCH_TO_DESKTOP,
                inputPayload = "Hexagon v85 VTCM analysis",
                targetHandle = "@mac",
                pushToRemoteDesktop = true,
                executors = object : CrossDeviceWorkflowExecutors by approvedExecutors {
                    override suspend fun pushToPairedDesktop(
                        targetHandle: String,
                        toolName: String,
                        formattedContent: String,
                        requestId: String,
                    ): String {
                        declinedPushCount.incrementAndGet()
                        return "SHOULD_NOT_RUN"
                    }
                },
            )
            withTimeout(5_000L) {
                while (engine.activeConfirmation.value?.taskId != taskId2) delay(15L)
            }
            assertTrue(engine.resolveConfirmation(taskId2, approved = false))
            withTimeout(5_000L) {
                while (store.getTask(taskId2)?.status != AgentTaskStatus.COMPLETED) delay(15L)
            }
            assertEquals("Declined remote write MUST execute 0 desktop RPCs", 0, declinedPushCount.get())
            assertTrue(store.getTask(taskId2)?.evidence.orEmpty().contains("Kept locally"))

            // 3. Interrupted in-flight remote write during BATTERY_CRITICAL -> MUST fail-close to RECONCILE_REQUIRED
            val inFlightEntered = CompletableDeferred<Unit>()
            val taskId3 = engine.launchWorkflow(
                template = CrossDeviceWorkflowTemplate.VOICE_NOTE_TO_ACTION_PLAN,
                inputPayload = "voice_note.wav",
                targetHandle = "@pc",
                pushToRemoteDesktop = true,
                executors = object : CrossDeviceWorkflowExecutors by approvedExecutors {
                    override suspend fun pushToPairedDesktop(
                        targetHandle: String,
                        toolName: String,
                        formattedContent: String,
                        requestId: String,
                    ): String {
                        inFlightEntered.complete(Unit)
                        delay(5_000L)
                        return "LATE"
                    }
                },
            )
            withTimeout(5_000L) {
                while (engine.activeConfirmation.value?.taskId != taskId3) delay(15L)
            }
            assertTrue(engine.resolveConfirmation(taskId3, approved = true))
            withTimeout(5_000L) { inFlightEntered.await() }

            orchestrator.pauseActiveAgentsForBatteryOrShutdown(AgentPauseReason.BATTERY_CRITICAL)
            delay(80L)
            val task3 = store.getTask(taskId3)
            assertNotNull(task3)
            assertEquals(
                "Interrupted side-effecting desktop write MUST fail-close to RECONCILE_REQUIRED",
                AgentTaskStatus.RECONCILE_REQUIRED,
                task3?.status,
            )
            assertFalse("uncertainCallId must remain set for user reconciliation", task3?.uncertainCallId.isNullOrBlank())
            // Resuming paused agents MUST NEVER auto-replay a RECONCILE_REQUIRED desktop write!
            assertEquals(0, orchestrator.resumePausedAgents())
        } finally {
            orchestrator.shutdown()
        }
    }

    @Test
    fun companionQuickSetupGuideBilingualStringsAndZeroNewPlayPermissionsVerified() {
        assertEquals("https://github.com/midhatn/harmony_mcp/releases", HarmonyMcpQuickSetupGuide.RELEASES_URL)
        assertEquals("v1.0.0", HarmonyMcpQuickSetupGuide.VERSION_TAG)
        assertEquals(3, HarmonyMcpQuickSetupGuide.PLATFORM_COMMANDS.size)
        val joinedCmds = HarmonyMcpQuickSetupGuide.PLATFORM_COMMANDS.joinToString("\n") { "${it.binaryName} ${it.oneLineCommand}" }
        assertTrue(joinedCmds.contains("harmony-mcp.exe start --lan --tray"))
        assertTrue(joinedCmds.contains("./harmony-mcp start --lan --tray"))
        assertTrue(joinedCmds.contains("./harmony-mcp start --lan"))
        assertFalse("Invalid legacy --pair-pin flag must never appear", joinedCmds.contains("--pair-pin"))

        val en = EnglishStrings.audioWorkflow
        val ar = ArabicStrings.audioWorkflow
        val pairs = listOf(
            en.importAudioNoteTitle to ar.importAudioNoteTitle,
            en.neuralVoiceTitle to ar.neuralVoiceTitle,
            en.voiceBundleSectionTitle to ar.voiceBundleSectionTitle,
            en.voiceEarsLabel to ar.voiceEarsLabel,
            en.voiceMouthLabel to ar.voiceMouthLabel,
            en.audioNoteVerbatimTitle to ar.audioNoteVerbatimTitle,
            en.workflowsCardTitle to ar.workflowsCardTitle,
            en.wfScanToPcTitle to ar.wfScanToPcTitle,
            en.wfVoiceToActionsTitle to ar.wfVoiceToActionsTitle,
            en.wfResearchToDesktopTitle to ar.wfResearchToDesktopTitle,
            en.wfConfirmPushTitle to ar.wfConfirmPushTitle,
            en.mcpQuickSetupTitle to ar.mcpQuickSetupTitle,
        )
        for ((e, a) in pairs) {
            assertTrue(e.isNotBlank())
            assertTrue(a.isNotBlank())
            assertNotEquals(e, a)
            assertTrue("Expected Arabic script in '$a'", OfflineTtsController.containsArabicScript(a))
        }

        // Sacred Play permission guardrail: ZERO FOREGROUND_SERVICE_MICROPHONE, CAMERA, or READ_MEDIA_AUDIO in main manifest!
        val manifest = locateAppFile("src/main/AndroidManifest.xml").readText()
        assertFalse(manifest.contains("android.permission.FOREGROUND_SERVICE_MICROPHONE"))
        assertFalse(manifest.contains("android.permission.CAMERA"))
        assertFalse(manifest.contains("android.permission.READ_MEDIA_AUDIO"))
    }
}
