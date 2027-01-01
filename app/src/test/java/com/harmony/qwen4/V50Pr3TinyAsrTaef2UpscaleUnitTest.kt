// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.AsrHotwordPolicy
import com.harmony.qwen4.data.AsrHotwordPreset
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.OfflineAsrEnginePreference
import com.harmony.qwen4.data.TinyAsrArabicDialect
import com.harmony.qwen4.image.Flux2StudioConfig
import com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy
import com.harmony.qwen4.image.ImageUpscalerModelChoice
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.service.AsrPartialCallback
import com.harmony.qwen4.service.AudioTranscriptionSegment
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.HarmonyImageNative
import com.harmony.qwen4.service.PcmChunkCallback
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.ImageGenerationUiState
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.ui.devV41VoiceNpuSubtitle
import com.harmony.qwen4.ui.devV41VoiceNpuTitle
import com.harmony.qwen4.ui.devV5AsrEngineTitle
import com.harmony.qwen4.ui.devV5HotwordsTitle
import com.harmony.qwen4.ui.devV5Taef2PreviewTitle
import com.harmony.qwen4.ui.devV5UpscalerTitle
import com.harmony.qwen4.ui.devV5WordTimestampsTitle
import com.harmony.qwen4.ui.imageActionUpscale4xLabel
import com.harmony.qwen4.ui.imageLivePreviewTaef2Badge
import com.harmony.qwen4.ui.voiceNoteCopyWithTimestampsBtn
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Harmony v5.0 Android PR-3 verification suite:
 * - `TelegramMessenger/TinyASR` (`Apache-2.0`, `model_kind = 11`, 12 Arabic dialects)
 * - Cohere Transcribe 2.0 Nano `+0 B` Trio (`10 ms` CTC word timestamps, Aho-Corasick hotwords,
 *   `500 ms` provisional streaming partials via additive 15th JNI `nativeTranscribePcm16Streaming`)
 * - `madebyollin/taef2` (`MIT`, `arch = 24`, `comp = 3`, `2.71 MiB`) live step-by-step Image Studio preview
 * - `QuickSRNetLarge` (`arch = 30`, `comp = 5`, `role = 85`, `BSD-3-Clause`, scratch DIV2K, `0.90 MiB`)
 *   sole shipped 4x Image Studio upscaler + additive JNI `nativeImageUpscale` (zero BasicSR)
 * - Hard block on closed-source `tiny-voca` + `#4254` Voice ARM64 NEON/i8mm localization fix
 * - Architectural locks: `LEGACY_JNI_EXPORT_COUNT == 11`, `KEY_* <= 25`, 5-item Consumer Settings.
 */
class V50Pr3TinyAsrTaef2UpscaleUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        HarmonyImageNative.resetForTest()
    }

    private fun locateProjectFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromApp = File("..", relativePath)
        if (fromApp.exists()) return fromApp
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun buildSyntheticQ4auBytes(kindCode: Int, sampleRate: Int = 16_000): ByteArray {
        val out = ByteArray(128)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        out[0] = 'Q'.code.toByte()
        out[1] = '4'.code.toByte()
        out[2] = 'A'.code.toByte()
        out[3] = 'U'.code.toByte()
        bb.putInt(4, AudioModelCatalog.Q4AU_VERSION_1)
        bb.putInt(8, kindCode)
        bb.putInt(12, 0)
        bb.putInt(16, 4)
        bb.putInt(20, sampleRate)
        bb.putInt(24, 80)
        bb.putInt(28, 400)
        bb.putInt(32, 160)
        return out
    }

    private fun buildSyntheticQ4imgBytes(
        archId: Int,
        compKind: Int,
        licenseTag: String,
    ): ByteArray {
        val header = ByteArray(HarmonyBinaryValidator.Q4IMG_HEADER_BYTES)
        val bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, HarmonyBinaryValidator.MAGIC_Q4IM)
        bb.putInt(4, HarmonyBinaryValidator.Q4IMG_FMT_VERSION)
        bb.putInt(8, HarmonyBinaryValidator.Q4IMG_HEADER_BYTES)
        bb.putInt(12, archId)
        bb.putInt(16, compKind)
        bb.putInt(20, HarmonyBinaryValidator.Q4IMG_FLAG_COMMERCIAL_OK)
        val licBytes = licenseTag.toByteArray(Charsets.UTF_8)
        System.arraycopy(licBytes, 0, header, 208, minOf(licBytes.size, 32))
        return header
    }

    // =========================================================================
    // 1. TinyASR 12-Dialect Arabic & Model Kind 11 Catalog Discovery
    // =========================================================================

    @Test
    fun tinyAsrEnumCovers12LockedArabicDialectsAndModelKind11() {
        assertEquals(11, AudioModelKind.TINYASR_AR.headerCode)
        assertTrue(AudioModelKind.TINYASR_AR.isAsr)
        assertEquals(16_000, AudioModelKind.TINYASR_AR.nativeSampleRateHz)
        assertEquals(AudioModelKind.TINYASR_AR, AudioModelKind.fromHeaderCode(11))

        assertEquals(12, TinyAsrArabicDialect.entries.size)
        val expectedWires = listOf(
            "ar", "ar-EG", "ar-Levantine", "ar-Gulf", "ar-IQ", "ar-MA",
            "ar-DZ", "ar-TN", "ar-LY", "ar-SD", "ar-YE", "ar-MR",
        )
        assertEquals(expectedWires, TinyAsrArabicDialect.entries.map { it.wire })
        assertTrue(TinyAsrArabicDialect.entries.all { it.displayLabel(false).isNotBlank() && it.displayLabel(true).isNotBlank() })
        assertEquals(TinyAsrArabicDialect.GULF, TinyAsrArabicDialect.fromWire("ar-gulf"))
        assertEquals(TinyAsrArabicDialect.MSA, TinyAsrArabicDialect.fromWire("unknown"))
    }

    @Test
    fun audioCatalogDiscoversBothCohereNanoAndTinyAsrAndHonorsEnginePreference() {
        // Single-ASR Option 2 UX Lock: Option 2 downloads ONE bilingual ASR (Cohere 2.0 Nano);
        // TinyASR is NOT downloaded by Option 2 and stays strictly silent BYOM-only if side-loaded!
        assertFalse(
            "Option 2 Voice Pack must NOT download tinyasr_ar_q8.q4aud (Single-ASR UX lock)",
            AudioModelCatalog.VOICE_PACK_ARTIFACTS.any { it.filename == AudioModelCatalog.V5_TINYASR_AR_FILENAME },
        )
        assertEquals(9, AudioModelCatalog.VOICE_PACK_ARTIFACTS.size)
        assertEquals(360_994_326L, AudioModelCatalog.DEFAULT_VOICE_BUNDLE_TOTAL_BYTES)

        val audioDir = tempFolder.newFolder("audio_pr3_dual")
        // Verify pinned SHA-256 rejects a synthetic stub using the official Nano filename
        val fakeOfficial = File(audioDir, AudioModelCatalog.V5_COHERE_NANO_FILENAME)
        fakeOfficial.writeBytes(buildSyntheticQ4auBytes(AudioModelKind.COHERE_ASR2.headerCode, 16_000))
        assertFalse(
            "Official Cohere Nano filename must fail closed on synthetic SHA-256 mismatch",
            AudioModelCatalog.validatePackFile(fakeOfficial, AudioModelKind.COHERE_ASR2).valid,
        )
        fakeOfficial.delete()

        val cohereFile = File(audioDir, AudioModelCatalog.BYOM_COHERE_CUSTOM_FILENAME)
        val tinyFile = File(audioDir, AudioModelCatalog.BYOM_TINYASR_CUSTOM_FILENAME)
        cohereFile.writeBytes(buildSyntheticQ4auBytes(AudioModelKind.COHERE_ASR2.headerCode, 16_000))
        tinyFile.writeBytes(buildSyntheticQ4auBytes(AudioModelKind.TINYASR_AR.headerCode, 16_000))

        // AUTO prefers Cohere 2.0 Nano (bilingual EN+AR) when both are installed
        val autoStatus = AudioModelCatalog.inspectInstalledPacks(
            audioDir = audioDir,
            preferredAsrEngine = OfflineAsrEnginePreference.AUTO,
        )
        assertTrue(autoStatus.asrValid)
        assertTrue(autoStatus.cohereAsrValid)
        assertTrue(autoStatus.tinyAsrValid)
        assertEquals(AudioModelKind.COHERE_ASR2, autoStatus.asrModelKind)
        assertEquals(cohereFile.name, autoStatus.asrPackFile?.name)

        // TINYASR_AR selects TinyASR (model_kind = 11)
        val tinyPrefStatus = AudioModelCatalog.inspectInstalledPacks(
            audioDir = audioDir,
            preferredAsrEngine = OfflineAsrEnginePreference.TINYASR_AR,
        )
        assertTrue(tinyPrefStatus.asrValid)
        assertEquals(AudioModelKind.TINYASR_AR, tinyPrefStatus.asrModelKind)
        assertEquals(tinyFile.name, tinyPrefStatus.asrPackFile?.name)

        // Fail-safe fallback: if user prefers COHERE_NANO but only TinyASR is installed, still activates TinyASR
        cohereFile.delete()
        val fallbackStatus = AudioModelCatalog.inspectInstalledPacks(
            audioDir = audioDir,
            preferredAsrEngine = OfflineAsrEnginePreference.COHERE_NANO,
        )
        assertTrue(fallbackStatus.asrValid)
        assertFalse(fallbackStatus.cohereAsrValid)
        assertTrue(fallbackStatus.tinyAsrValid)
        assertEquals(AudioModelKind.TINYASR_AR, fallbackStatus.asrModelKind)
        assertEquals(tinyFile.name, fallbackStatus.asrPackFile?.name)
    }

    // =========================================================================
    // 2. Cohere 2.0 Nano +0 B Trio: Hotwords, 10 ms Timestamps & 500 ms Partials
    // =========================================================================

    @Test
    fun asrHotwordPolicySanitizesDropsShortTokensAndBuildsZeroAbiBreakLangHint() {
        val sanitized = AsrHotwordPolicy.sanitizeCustomHotwords(
            "الفاتحة، a, ب, تجويد;إدغام=3|قلقلة\n\u0007تجويد,  هارموني  ",
        )
        // Single-char "a" and "ب" dropped (<2 chars); control chars & delimiters stripped; duplicates removed
        assertEquals(listOf("الفاتحة", "تجويد", "إدغام3", "قلقلة", "هارموني"), sanitized)

        // Effective list for QURAN_ARABIC merges curated Quranic terms + custom terms within 64 cap
        val effective = AsrHotwordPolicy.resolveEffectiveHotwords(
            preset = AsrHotwordPreset.QURAN_ARABIC,
            customRaw = "ابن تيمية، البقرة",
        )
        assertTrue(effective.contains("الفاتحة"))
        assertTrue(effective.contains("ابن تيمية"))
        assertEquals(1, effective.count { it == "البقرة" })
        assertTrue(effective.size <= AsrHotwordPolicy.MAX_HOTWORDS)

        // Encoded langHint carries timestamps=1, partial_ms=500, hotwords=..., hw_score=3.0
        val hint = AsrHotwordPolicy.buildEnhancedAsrLangHint(
            baseLangHint = "ar",
            wordTimestampsEnabled = true,
            hotwords = listOf("الفاتحة", "تجويد"),
            partialIntervalMs = 500,
        )
        assertEquals("ar;timestamps=1;partial_ms=500;hotwords=الفاتحة,تجويد;hw_score=3.0", hint)
    }

    @Test
    fun wordTimestampFormattingSupports10MsPrecisionAndTranscriptExport() {
        assertEquals("00:00.00", AsrHotwordPolicy.formatTimestampMs(0L, subSecond = true))
        assertEquals("01:05.23", AsrHotwordPolicy.formatTimestampMs(65_230L, subSecond = true))
        assertEquals("01:05", AsrHotwordPolicy.formatTimestampMs(65_230L, subSecond = false))

        val coarse = listOf(
            AudioTranscriptionSegment("بسم الله الرحمن الرحيم", 0L, 3_000L, 0.95f),
            AudioTranscriptionSegment("الحمد لله رب العالمين", 3_000L, 6_000L, 0.96f),
        )
        assertFalse(AsrHotwordPolicy.hasSubSecondWordTimestamps(coarse))

        val fine10ms = listOf(
            AudioTranscriptionSegment("بسم", 120L, 380L, 0.98f),
            AudioTranscriptionSegment("الله", 390L, 710L, 0.97f),
        )
        assertTrue(AsrHotwordPolicy.hasSubSecondWordTimestamps(fine10ms))

        val exported = AsrHotwordPolicy.exportTimestampedTranscript(fine10ms, includeSubSecond = true)
        assertEquals("[00:00.12 - 00:00.38] بسم\n[00:00.39 - 00:00.71] الله", exported)
    }

    @Test
    fun harmonyAudioNativeStreamingJniAbiMatchesLockedContractAndProGuardKeepsCallback() {
        val cls = HarmonyAudioNative::class.java
        assertEquals(11, HarmonyAudioNative.LEGACY_JNI_EXPORT_COUNT)
        assertEquals(3, HarmonyAudioNative.ADDITIVE_SMART_TURN_JNI_EXPORT_COUNT)
        assertEquals(1, HarmonyAudioNative.ADDITIVE_V5_STREAMING_ASR_JNI_EXPORT_COUNT)
        assertEquals(15, HarmonyAudioNative.TOTAL_JNI_EXPORT_COUNT)

        val mStream = cls.getDeclaredMethod(
            "nativeTranscribePcm16Streaming",
            Long::class.javaPrimitiveType,
            ShortArray::class.java,
            Int::class.javaPrimitiveType,
            String::class.java,
            Int::class.javaPrimitiveType,
            AsrPartialCallback::class.java,
        )
        assertTrue(Modifier.isStatic(mStream.modifiers) && Modifier.isNative(mStream.modifiers))
        assertEquals(String::class.java, mStream.returnType)

        val cbMethod = AsrPartialCallback::class.java.getDeclaredMethod(
            "onPartial",
            String::class.java,
            Boolean::class.javaPrimitiveType,
        )
        assertEquals(Boolean::class.javaPrimitiveType, cbMethod.returnType)

        val proguard = locateProjectFile("app/proguard-rules.pro").readText()
        assertTrue(
            "ProGuard must keep AsrPartialCallback for JNI CallBooleanMethod",
            proguard.contains("com.harmony.qwen4.service.AsrPartialCallback") &&
                proguard.contains("boolean onPartial(java.lang.String, boolean)"),
        )
    }

    @Test
    fun fullDuplexVoiceSessionStreams500msPartialsAndPreservesHotwordLangHint() {
        val partials = CopyOnWriteArrayList<String>()
        val finalLatch = CountDownLatch(1)
        val capturedLangHints = CopyOnWriteArrayList<String>()
        val capturedPartialIntervals = CopyOnWriteArrayList<Int>()
        val vadCounter = AtomicInteger(0)

        val streamingBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 99L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadReset(handle: Long) {}
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float {
                val n = vadCounter.incrementAndGet()
                return if (n <= 10) 0.92f else 0.02f
            }

            override fun transcribePcm16Streaming(
                handle: Long,
                pcm16: ShortArray,
                sampleRate: Int,
                langHint: String,
                partialIntervalMs: Int,
                callback: AsrPartialCallback?,
            ): String {
                capturedLangHints += langHint
                capturedPartialIntervals += partialIntervalMs
                callback?.onPartial("السلام", false)
                callback?.onPartial("السلام عليكم", false)
                return """{"text":"السلام عليكم ورحمة الله","segments":[{"text":"السلام","start_ms":120,"end_ms":420}]}"""
            }

            override fun synthesizePcm16Streaming(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
                callback: PcmChunkCallback,
            ): Int = HarmonyAudioNative.RC_OK
        }

        val fakeSink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }

        val session = FullDuplexVoiceSession(
            backend = streamingBackend,
            playbackSink = fakeSink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onPartialUserTranscript(epoch: Long, partialText: String) {
                    partials += partialText
                }

                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                    finalLatch.countDown()
                }

                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 99L },
        )

        try {
            val hotHint = AsrHotwordPolicy.buildEnhancedAsrLangHint(
                baseLangHint = "ar",
                wordTimestampsEnabled = true,
                hotwords = listOf("الفاتحة", "تجويد"),
                partialIntervalMs = 500,
            )
            session.setLanguageHint(hotHint)
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
            val loudFrame = ShortArray(320) { 2500 }
            val silentFrame = ShortArray(320) { 0 }
            repeat(10) { session.processMicFrame(loudFrame, 16_000) }
            repeat(65) { session.processMicFrame(silentFrame, 16_000) }
            assertTrue("Expected final transcript within 4s", finalLatch.await(4, TimeUnit.SECONDS))
            assertTrue("Expected streaming partial callbacks, got $partials", partials.contains("السلام"))
            assertTrue("Expected full partial progression, got $partials", partials.contains("السلام عليكم"))
            assertEquals(500, capturedPartialIntervals.firstOrNull())
            assertTrue(
                "Hotword langHint suffix must survive FullDuplexVoiceSession.setLanguageHint",
                capturedLangHints.firstOrNull()?.contains("hotwords=الفاتحة,تجويد") == true,
            )
        } finally {
            session.stop()
        }
    }

    // =========================================================================
    // 3. TAEF2 Live Step Preview & 4x Image Studio Upscaler (BSD-3-Clause)
    // =========================================================================

    @Test
    fun binaryValidatorAcceptsTaef2MitAndUpscalerBsd3ClauseContainers() {
        assertEquals(24, HarmonyBinaryValidator.Q4IMG_ARCH_VAE_TAEF2)
        assertEquals(30, HarmonyBinaryValidator.Q4IMG_ARCH_SR_QUICKSRNET_L)
        assertEquals(3, HarmonyBinaryValidator.Q4IMG_COMP_VAE)
        assertEquals(5, HarmonyBinaryValidator.Q4IMG_COMP_UPSCALER)
        assertEquals(85, HarmonyBinaryValidator.Q4IMG_ROLE_SR_GENERIC)

        // Exact verified #4280/#4282 TAEF2 & QuickSRNetLarge 4x byte sizes and SHA-256 pins
        assertEquals(2_842_624L, ImageModelCatalog.V5_TAEF2_PREVIEW_SIZE_BYTES)
        assertEquals(
            "f36392488d3c3d15c6732f688476add76c4fdeb32d9508afb65f5a1d33034aaf",
            ImageModelCatalog.V5_TAEF2_PREVIEW_SHA256,
        )
        assertEquals(942_080L, ImageModelCatalog.V5_UPSCALER_QUICKSRNET_SIZE_BYTES)
        assertEquals(
            "3b97b79b187654ef08ddcf41befa8359ced8d8ca5eb7b89e7b31ad2b4a11162a",
            ImageModelCatalog.V5_UPSCALER_QUICKSRNET_SHA256,
        )

        val dir = tempFolder.newFolder("img_pr3_containers")
        val taef2 = File(dir, ImageModelCatalog.V5_TAEF2_PREVIEW_FILENAME)
        taef2.writeBytes(
            buildSyntheticQ4imgBytes(
                archId = HarmonyBinaryValidator.Q4IMG_ARCH_VAE_TAEF2,
                compKind = HarmonyBinaryValidator.Q4IMG_COMP_VAE,
                licenseTag = "MIT",
            ),
        )
        val taef2Res = HarmonyBinaryValidator.validateQ4ImgFile(taef2, requireCommercialLicense = true)
        assertTrue("TAEF2 MIT Q4IM must validate cleanly: ${taef2Res.errorMessage}", taef2Res.valid)

        val quickSr = File(dir, ImageModelCatalog.V5_UPSCALER_QUICKSRNET_FILENAME)
        quickSr.writeBytes(
            buildSyntheticQ4imgBytes(
                archId = HarmonyBinaryValidator.Q4IMG_ARCH_SR_QUICKSRNET_L,
                compKind = HarmonyBinaryValidator.Q4IMG_COMP_UPSCALER,
                licenseTag = "BSD-3-Clause",
            ),
        )
        val quickRes = HarmonyBinaryValidator.validateQ4ImgFile(quickSr, requireCommercialLicense = true)
        assertTrue("QuickSRNetLarge BSD-3-Clause Q4IM must validate cleanly: ${quickRes.errorMessage}", quickRes.valid)

        // License firewall still rejects OpenRAIL-M / non-commercial containers
        val blocked = File(dir, "blocked_sr.q4img")
        blocked.writeBytes(
            buildSyntheticQ4imgBytes(
                archId = HarmonyBinaryValidator.Q4IMG_ARCH_SR_QUICKSRNET_L,
                compKind = HarmonyBinaryValidator.Q4IMG_COMP_UPSCALER,
                licenseTag = "OpenRAIL-M",
            ),
        )
        val blockedRes = HarmonyBinaryValidator.validateQ4ImgFile(blocked, requireCommercialLicense = true)
        assertFalse("License firewall must reject OpenRAIL-M Q4IM", blockedRes.valid)

        // Catalog discovery helpers find TAEF2 and sole shipped QuickSRNetLarge 4x upscaler
        assertEquals(taef2.name, ImageModelCatalog.findInstalledTaef2PreviewFile(dir)?.name)
        assertEquals(quickSr.name, ImageModelCatalog.findInstalledUpscalerFile(dir, ImageUpscalerModelChoice.AUTO)?.name)
        assertEquals(quickSr.name, ImageModelCatalog.findInstalledUpscalerFile(dir, ImageUpscalerModelChoice.QUICKSRNET_LARGE_4X)?.name)
    }

    @Test
    fun imagePreviewAndUpscalePolicyBoundsAndFlux2StudioEnvPlanWorkFailClosed() {
        assertNull(ImagePreviewAndUpscalePolicy.validateUpscaleRequest(512, 512, 4))
        assertNull(ImagePreviewAndUpscalePolicy.validateUpscaleRequest(1024, 1024, 4))
        assertNotNull("Must reject > 4096px output", ImagePreviewAndUpscalePolicy.validateUpscaleRequest(1280, 1280, 4))
        assertNotNull("Must reject < 64px input", ImagePreviewAndUpscalePolicy.validateUpscaleRequest(32, 32, 4))
        assertNotNull("Must reject unsupported scale factor 2", ImagePreviewAndUpscalePolicy.validateUpscaleRequest(512, 512, 2))
        assertEquals(2048 to 2048, ImagePreviewAndUpscalePolicy.computeUpscaledDimensions(512, 512, 4))
        assertEquals("512×512 → 2048×2048 (4×)", ImagePreviewAndUpscalePolicy.formatUpscaleResolutionSummary(512, 512, 4))

        val cfg = Flux2StudioConfig(
            taef2PreviewPath = "/data/user/0/com.harmony.qwen4/no_backup/models/image/taef2_flux2_dec_bf16.q4img",
            upscalerModelPath = "/data/user/0/com.harmony.qwen4/no_backup/models/image/upscaler_quicksrnet_large_4x_bf16.q4img",
            upscaleFactor = 4,
        )
        assertNull(cfg.validate())
        val envPlan = cfg.buildRuntimeEnvPlan()
        assertEquals(cfg.taef2PreviewPath, envPlan[ImagePreviewAndUpscalePolicy.ENV_IMG_TAEF2_PATH])
        assertEquals(cfg.upscalerModelPath, envPlan[ImagePreviewAndUpscalePolicy.ENV_IMG_UPSCALE_PATH])
        assertEquals("4", envPlan[ImagePreviewAndUpscalePolicy.ENV_IMG_UPSCALE_FACTOR])

        val badCfg = Flux2StudioConfig(upscaleFactor = 3)
        assertNotNull("Invalid upscaleFactor must fail closed", badCfg.validate())

        // ImageGenerationUiState carries usingTaef2Preview cleanly
        val uiState = ImageGenerationUiState(
            jobId = "j1",
            phase = com.harmony.qwen4.data.ImageGenPhase.CREATING_IMAGE,
            step = 2,
            totalSteps = 4,
            usingTaef2Preview = true,
        )
        assertTrue(uiState.usingTaef2Preview)
    }

    @Test
    fun harmonyImageNativeUpscaleJniSignatureAndGuardedSafeWrapperMatchContract() {
        val cls = HarmonyImageNative::class.java
        val mUpscale = cls.getDeclaredMethod(
            "nativeImageUpscale",
            String::class.java,
            String::class.java,
            String::class.java,
            Int::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mUpscale.modifiers) && Modifier.isNative(mUpscale.modifiers))
        assertEquals(Int::class.javaPrimitiveType, mUpscale.returnType)

        // Safe wrapper routes through opsOverrideForTest and returns exact rc
        var capturedScale = 0
        HarmonyImageNative.opsOverrideForTest = object : HarmonyImageNative.NativeImageOps {
            override fun open(ditPath: String, tePath: String, vaePath: String, dspLibDir: String): Int = 0
            override fun generate(
                prompt: String,
                refImagePath: String,
                width: Int,
                height: Int,
                steps: Int,
                seed: Long,
                outPngPath: String,
                callback: HarmonyImageNative.ImageProgressCallback?,
            ): Int = 0
            override fun generateLayered(
                prompt: String,
                refImagePath: String,
                width: Int,
                height: Int,
                steps: Int,
                seed: Long,
                layerCount: Int,
                outputRgba: Boolean,
                outPngPath: String,
                callback: HarmonyImageNative.ImageProgressCallback?,
            ): Int = 0
            override fun upscale(modelPath: String, inPngPath: String, outPngPath: String, scaleFactor: Int): Int {
                capturedScale = scaleFactor
                return 0
            }
            override fun cancel() {}
            override fun close() {}
        }
        val rc = HarmonyImageNative.safeImageUpscale("m.q4img", "in.png", "out.png", 4)
        assertEquals(0, rc)
        assertEquals(4, capturedScale)
    }

    // =========================================================================
    // 4. Architecture Locks, Hard Block on tiny-voca & #4254 Localization Fix
    // =========================================================================

    @Test
    fun v50ArchitecturalLocksAndTinyVocaHardBlockRemainIntact() {
        // 1. Consumer Settings strictly 5 items
        assertEquals(5, SettingsSurfaceSpec.NORMAL_USER_SECTION_COUNT)
        assertEquals(5, NormalSettingsSection.entries.size)

        // 2. HarmonyPreferences KEY_* count remains strictly <= 25 (all PR-3 prefs inside KEY_FEATURE_FLAGS_JSON)
        val prefsSrc = locateProjectFile("app/src/main/java/com/harmony/qwen4/data/HarmonyPreferences.kt").readText()
        val keyDecls = Regex("""private\s+const\s+val\s+KEY_[A-Z0-9_]+\s*=""").findAll(prefsSrc).count()
        assertTrue("HarmonyPreferences KEY_* count must stay <= 25, found $keyDecls", keyDecls <= 25)

        // 3. Hard-blocked closed-source tiny-voca & BasicSR/Real-ESRGAN must have ZERO references in app source
        val srcRoot = locateProjectFile("app/src/main/java/com/harmony/qwen4")
        val blockedHits = srcRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter {
                val txt = it.readText()
                txt.contains("tiny-voca", ignoreCase = true) ||
                    txt.contains("tiny_voca", ignoreCase = true) ||
                    txt.contains("realesrgan", ignoreCase = true) ||
                    txt.contains("real-esrgan", ignoreCase = true) ||
                    txt.contains("basicsr", ignoreCase = true)
            }
            .map { it.name }
            .toList()
        assertTrue("tiny-voca and BasicSR/Real-ESRGAN are hard-blocked; found hits: $blockedHits", blockedHits.isEmpty())

        // 4. #4254 localization nit fixed: Voice NPU/CPU title & subtitle no longer falsely advertise Hexagon HMX Voice
        assertFalse(EnglishStrings.devV41VoiceNpuTitle.contains("Hexagon", ignoreCase = true))
        assertTrue(EnglishStrings.devV41VoiceNpuTitle.contains("CPU", ignoreCase = true))
        assertFalse(EnglishStrings.devV41VoiceNpuSubtitle.contains("Hexagon HMX", ignoreCase = true))
        assertFalse(ArabicStrings.devV41VoiceNpuSubtitle.contains("Hexagon HMX", ignoreCase = true))

        // 5. All PR-3 bilingual localization strings are populated in both EN and AR & v5 Setup title updated (#4294)
        assertEquals("Harmony v5 Setup", EnglishStrings.onboardingTitle)
        assertEquals("إعداد هارموني v5", ArabicStrings.onboardingTitle)
        listOf(EnglishStrings, ArabicStrings).forEach { s ->
            assertTrue(s.devV5AsrEngineTitle.isNotBlank())
            assertTrue(s.devV5WordTimestampsTitle.isNotBlank())
            assertTrue(s.devV5HotwordsTitle.isNotBlank())
            assertTrue(s.voiceNoteCopyWithTimestampsBtn.isNotBlank())
            assertTrue(s.devV5Taef2PreviewTitle.isNotBlank())
            assertTrue(s.imageLivePreviewTaef2Badge.isNotBlank())
            assertTrue(s.devV5UpscalerTitle.isNotBlank())
            assertTrue(s.imageActionUpscale4xLabel.isNotBlank())
        }

        // 6. Official NDGuard (arXiv:2612.40881) research citation present in README.md and NOTICE (#4295)
        val readme = locateProjectFile("README.md").readText()
        val notice = locateProjectFile("NOTICE").readText()
        assertTrue(readme.contains("arXiv:2612.40881") && readme.contains("Shubham Gupta"))
        assertTrue(notice.contains("arXiv:2612.40881") && notice.contains("Shubham Gupta"))
        assertFalse("README must not link deleted BIGSCIENCE_OPEN_RAIL_M.txt", readme.contains("BIGSCIENCE_OPEN_RAIL_M.txt"))
        assertFalse("README must not link deleted AUDARAI_OPEN_LICENSE_1_0.txt", readme.contains("AUDARAI_OPEN_LICENSE_1_0.txt"))

        // 7. Single-ASR UI lock (#4307): Settings/Developer Options must NOT expose an ASR engine picker
        val settingsUi = locateProjectFile("app/src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertFalse("Settings/DevOps must not expose OfflineAsrEnginePreference picker", settingsUi.contains("OfflineAsrEnginePreference"))
        assertFalse("Settings/DevOps must not expose TinyAsrArabicDialect picker", settingsUi.contains("TinyAsrArabicDialect"))
    }
}
