// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.arabic.ArabicRunGlyphShaper
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelCpalPalette
import com.harmony.qwen4.arabic.TashkeelFontFormat
import com.harmony.qwen4.arabic.TashkeelFontGlyphMap
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.arabic.TashkeelKitabPreDiacritizer
import com.harmony.qwen4.arabic.TashkeelPaletteChoice
import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.image.ArabicPromptTypographyParser
import com.harmony.qwen4.image.ArabicTypographyHarmonizer
import com.harmony.qwen4.image.ArabicTypographyPreset
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.PcmChunkCallback
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Comprehensive JVM unit tests for Harmony v4.1 Track 3C & Founding Contributor Acknowledgment:
 * 1. OpenType `post` (Format 2.0) + `cmap` (Format 4) + `GDEF` (`ClassDef` Format 2) parsing
 *    and cluster-free RTL Arabic pre-diacritizer reconstruction (`0` Supertonic-3 OOV).
 * 2. Strict Sacred Quran (`QuranQuoteGuard`) bypass, `>= 30%` already-diacritized bypass,
 *    non-Arabic pass-through, and fail-closed missing/corrupt font fallback.
 * 3. `OfflineTtsController`, `OfflineAudioOrchestrator`, and `FullDuplexVoiceSession` Arabic
 *    pre-diacritizer hook wiring (right after `stripMarkdownForSpeech`, ahead of `Supertonic-3`).
 * 4. `#192` `FLUX.2-klein-4B` vocalized Arabic calligraphy (`ArabicTypographyHarmonizer`) font,
 *    `fontFeatureSettings`, WCAG `>= 4.5:1` `CPAL` palette, `QuranQuoteGuard` fallback to
 *    `Fasila Sans`, and `CER == 0%` OCR verification parity.
 * 5. Permanent Community Contributor Acknowledgment (`CONTRIBUTORS.md`, `README.md`, `NOTICE`)
 *    hygiene & 5-item Consumer Settings preservation.
 */
class V41TashkeelTtsFluxContribUnitTest {

    @After
    fun tearDown() {
        TashkeelKitabPreDiacritizer.configureRuntime(AutoTashkeelMode.OFF, null)
        TashkeelKitabPreDiacritizer.clearCaches()
    }

    // =========================================================================
    // 1. OpenType SFNT `post` / `cmap` / `GDEF` Parsing & Reconstruction
    // =========================================================================

    @Test
    fun parsesSyntheticOpenTypePost20Cmap4AndGdef2TablesMatchingTashkeelKitabStructure() {
        val dir = Files.createTempDirectory("tashkeel_sfnt_test").toFile()
        try {
            val ttf = File(dir, TashkeelFontFormat.TTF.filename)
            val fixture = buildSyntheticTashkeelTtfBytes()
            ttf.writeBytes(fixture.bytes)

            val map = TashkeelKitabPreDiacritizer.parseGlyphMap(ttf)
            assertNotNull("OpenType parser must parse valid TTF with post 2.0 + cmap 4 + GDEF 2", map)
            map!!

            // Verify all 33 GLYPH_NAME_TO_DIACRITIC entries parsed accurately
            var diacCount = 0
            for ((gname, expectedDiac) in TashkeelKitabPreDiacritizer.GLYPH_NAME_TO_DIACRITIC) {
                val gid = fixture.glyphIds.getValue(gname)
                assertEquals("Glyph $gname must map to exact haraka", expectedDiac, map.diacriticForGlyphId(gid))
                assertEquals(gname, map.glyphNameForId(gid))
                diacCount++
            }
            assertEquals(33, diacCount)

            // Verify all 9 Supertonic-3 supported diacritics exist in cmap and map cleanly
            for (ch in TashkeelKitabPreDiacritizer.SUPERTONIC3_SUPPORTED_DIACRITICS) {
                assertTrue("cmap must cover U+${"%04X".format(ch.code)}", map.hasCodepoint(ch.code))
                val gid = map.glyphIdForCodepoint(ch.code)
                assertTrue(gid > 0)
                assertEquals("$ch", map.diacriticForGlyphId(gid))
            }

            // Verify non-haraka GDEF Class 3 marks (hamza/madda/blank) do not emit diacritics or advance bases
            for (nonDiacMark in listOf("uni0654", "uni0655", "uni0653.small", "tashkeel.blank")) {
                val gid = fixture.glyphIds.getValue(nonDiacMark)
                assertNull("$nonDiacMark must not emit haraka string", map.diacriticForGlyphId(gid))
                assertEquals(
                    TashkeelFontGlyphMap.KIND_MARK_OR_BLANK,
                    map.kindForGlyphId(gid),
                )
            }

            // Verify Allah & Fallah ligature glyphs recognized
            assertEquals(
                TashkeelFontGlyphMap.KIND_LIG_ALLAH,
                map.kindForGlyphId(fixture.glyphIds.getValue("uni064406440647")),
            )
            assertEquals(
                TashkeelFontGlyphMap.KIND_LIG_FALLAH,
                map.kindForGlyphId(fixture.glyphIds.getValue("uni0641064406440647")),
            )

            // Optional local verification against real 10.87 MiB TashkeelKitab-Harmony.ttf if provided via env var
            val realTtfPath = System.getenv("HARMONY_REAL_TASHKEEL_TTF")?.trim().orEmpty()
            if (realTtfPath.isNotEmpty()) {
                val realFile = File(realTtfPath)
                if (realFile.isFile) {
                    val realMap = TashkeelKitabPreDiacritizer.parseGlyphMap(realFile)
                    assertNotNull("Real TashkeelKitab-Harmony.ttf must parse cleanly", realMap)
                    realMap!!
                    assertEquals(2325, realMap.numGlyphs)
                    assertEquals("\u064B", realMap.diacriticForGlyphId(282))
                    assertEquals("\u064E", realMap.diacriticForGlyphId(285))
                    assertEquals("\u0652", realMap.diacriticForGlyphId(289))
                    assertEquals("\u0670", realMap.diacriticForGlyphId(319))
                    assertEquals("\u0651\u064E", realMap.diacriticForGlyphId(1340))
                    assertEquals("\u064E", realMap.diacriticForGlyphId(1345))
                    assertEquals(TashkeelFontGlyphMap.KIND_LIG_ALLAH, realMap.kindForGlyphId(1438))
                    assertEquals(TashkeelFontGlyphMap.KIND_LIG_FALLAH, realMap.kindForGlyphId(1440))
                    assertEquals(TashkeelFontGlyphMap.KIND_MARK_OR_BLANK, realMap.kindForGlyphId(2209))
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reconstructsArabicRunsIncludingHamzaAllahLigaturesSs01MixedEnArAndFailsClosedOnDesync() {
        val dir = Files.createTempDirectory("tashkeel_recon_test").toFile()
        try {
            val ttf = File(dir, TashkeelFontFormat.TTF.filename)
            val fixture = buildSyntheticTashkeelTtfBytes()
            ttf.writeBytes(fixture.bytes)
            val sha = sha256Hex(fixture.bytes)
            val map = TashkeelKitabPreDiacritizer.parseGlyphMap(ttf)!!

            fun gid(name: String): Int = fixture.glyphIds.getValue(name)
            fun charGid(ch: Char): Int = map.glyphIdForCodepoint(ch.code)

            // 1. Standard MSA phrase + hamza-vowel (`أكل` -> `أَكَلَ`) via visual LTR glyph IDs (reversed logical)
            val logicalAkal = intArrayOf(
                charGid('ا'), gid("uni0654064E"), // أ -> alef + hamza-fatha
                charGid('ك'), gid("uni064E"),
                charGid('ل'), gid("uni064E"),
            )
            val visualAkal = logicalAkal.reversedArray()
            val outAkal = TashkeelKitabPreDiacritizer.reconstructArabicRunFromVisualGlyphs("أكل", visualAkal, map)
            assertEquals("أَكَلَ", outAkal)
            assertTrue(TashkeelKitabPreDiacritizer.hasOnlySupertonic3CoveredDiacritics(outAkal))

            // 2. Allah (`ولله` -> `وَلِلَّٰهِ`) & Fallah (`فلله` -> `فَلِلَّٰهِ`) ligatures
            val logicalWallah = intArrayOf(
                charGid('و'), gid("uni064E"),
                gid("uni064406440647"), gid("uni0650"), gid("uni0651064E"), gid("uni0670"), gid("uni0650"),
            )
            assertEquals(
                "وَلِلَّٰهِ",
                TashkeelKitabPreDiacritizer.reconstructArabicRunFromVisualGlyphs(
                    "ولله",
                    logicalWallah.reversedArray(),
                    map,
                ),
            )

            val logicalFallah = intArrayOf(
                gid("uni0641064406440647"), gid("uni064E"), gid("uni0650"), gid("uni0651064E"), gid("uni0670"), gid("uni0650"),
            )
            assertEquals(
                "فَلِلَّٰهِ",
                TashkeelKitabPreDiacritizer.reconstructArabicRunFromVisualGlyphs(
                    "فلله",
                    logicalFallah.reversedArray(),
                    map,
                ),
            )

            // 3. ss01 blank mark suppresses word-final case ending without shifting base indices
            val logicalSs01 = intArrayOf(
                charGid('ك'), gid("uni064E"),
                charGid('ت'), gid("uni064E"),
                charGid('ب'), gid("tashkeel.blank"),
            )
            assertEquals(
                "كَتَب",
                TashkeelKitabPreDiacritizer.reconstructArabicRunFromVisualGlyphs(
                    "كتب",
                    logicalSs01.reversedArray(),
                    map,
                ),
            )

            // 4. Mixed bilingual EN/AR/digits: Arabic runs vocalized, English & numbers untouched verbatim!
            val observedFeatureSettings = mutableListOf<String?>()
            val fakeShaper = ArabicRunGlyphShaper { runText, features ->
                observedFeatureSettings += features
                when (runText) {
                    "كتب" -> intArrayOf(
                        charGid('ك'), gid("uni064E"),
                        charGid('ت'), gid("uni064E"),
                        charGid('ب'), if (features?.contains("ss01") == true) gid("tashkeel.blank") else gid("uni064E"),
                    ).reversedArray()

                    "الدرس" -> intArrayOf(
                        charGid('ا'),
                        charGid('ل'),
                        charGid('د'), gid("uni0651064E"),
                        charGid('ر'), gid("uni0652"),
                        charGid('س'), if (features?.contains("ss01") == true) gid("tashkeel.blank") else gid("uni064E"),
                    ).reversedArray()

                    else -> null
                }
            }
            val mixed = "كتب Harmony 4.1 (2026) الدرس!"
            val vocalizedFull = TashkeelKitabPreDiacritizer.preDiacritize(
                text = mixed,
                mode = AutoTashkeelMode.FULL,
                ttfFile = ttf,
                expectedSha256 = sha,
                expectedSizeBytes = fixture.bytes.size.toLong(),
                shaperOverride = fakeShaper,
            )
            assertEquals("كَتَبَ Harmony 4.1 (2026) الدَّرْسَ!", vocalizedFull)
            assertTrue(TashkeelKitabPreDiacritizer.hasOnlySupertonic3CoveredDiacritics(vocalizedFull))
            assertTrue(observedFeatureSettings.all { it == AutoTashkeelMode.FULL.fontFeatureSettings })

            observedFeatureSettings.clear()
            val vocalizedSs01 = TashkeelKitabPreDiacritizer.preDiacritize(
                text = mixed,
                mode = AutoTashkeelMode.INTERNAL_SS01,
                ttfFile = ttf,
                expectedSha256 = sha,
                expectedSizeBytes = fixture.bytes.size.toLong(),
                shaperOverride = fakeShaper,
            )
            assertEquals("كَتَب Harmony 4.1 (2026) الدَّرْس!", vocalizedSs01)
            assertTrue(observedFeatureSettings.all { it == AutoTashkeelMode.INTERNAL_SS01.fontFeatureSettings })

            // 5. Fail-closed desync guard (too few/many bases or out-of-range glyph ID returns input verbatim)
            assertEquals(
                "كتب",
                TashkeelKitabPreDiacritizer.reconstructArabicRunFromVisualGlyphs(
                    "كتب",
                    intArrayOf(charGid('ك'), charGid('ت')),
                    map,
                ),
            )
            assertEquals(
                "كتب",
                TashkeelKitabPreDiacritizer.reconstructArabicRunFromVisualGlyphs(
                    "كتب",
                    intArrayOf(99_999, charGid('ت'), charGid('ب')),
                    map,
                ),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // 2. Safety Guards: QuranQuoteGuard, >= 30% Diacritized, Non-Arabic, Fail-Closed
    // =========================================================================

    @Test
    fun safetyGuardsBypassSacredQuranAlreadyVocalizedNonArabicOffAndCorruptOrMissingFont() {
        val dir = Files.createTempDirectory("tashkeel_guards_test").toFile()
        try {
            val ttf = File(dir, TashkeelFontFormat.TTF.filename)
            val fixture = buildSyntheticTashkeelTtfBytes()
            ttf.writeBytes(fixture.bytes)
            val sha = sha256Hex(fixture.bytes)

            var shaperCalls = 0
            val countingShaper = ArabicRunGlyphShaper { _, _ ->
                shaperCalls++
                intArrayOf()
            }

            // (a) Sacred Quran ornate quotes (QuranQuoteGuard) MUST bypass completely
            val ornateQuran = "قال الله تعالى: \uFD3Fقل هو الله أحد\uFD3E في سورة الإخلاص"
            assertFalse(TashkeelKitabPreDiacritizer.isEligibleForPreDiacritization(ornateQuran, AutoTashkeelMode.FULL))
            assertEquals(
                ornateQuran,
                TashkeelKitabPreDiacritizer.preDiacritize(
                    text = ornateQuran,
                    mode = AutoTashkeelMode.FULL,
                    ttfFile = ttf,
                    expectedSha256 = sha,
                    expectedSizeBytes = fixture.bytes.size.toLong(),
                    shaperOverride = countingShaper,
                ),
            )

            // (b) Mushaf waqf marks (U+06D6..U+06ED) and hqur_v1.q4qr markers MUST bypass completely
            val waqfQuran = "بسم الله الرحمن الرحيم \u06DD"
            val taggedQuran = "<quran_verification>الحمد لله رب العالمين</quran_verification>"
            assertFalse(TashkeelKitabPreDiacritizer.isEligibleForPreDiacritization(waqfQuran, AutoTashkeelMode.FULL))
            assertFalse(TashkeelKitabPreDiacritizer.isEligibleForPreDiacritization(taggedQuran, AutoTashkeelMode.FULL))

            // (c) Already densely vocalized Arabic (>= 30% of Arabic base letters carry harakat) MUST bypass
            val denseVocalized = "كَتَبَ الطَّالِبُ الدَّرْسَ فِي الْمَدْرَسَةِ"
            val density = TashkeelKitabPreDiacritizer.measureArabicVocalizationRatio(denseVocalized)
            assertTrue("Dense text ratio (${density.vocalizedRatio}) must be >= 0.30", density.vocalizedRatio >= 0.30f)
            assertFalse(TashkeelKitabPreDiacritizer.isEligibleForPreDiacritization(denseVocalized, AutoTashkeelMode.FULL))
            assertEquals(
                denseVocalized,
                TashkeelKitabPreDiacritizer.preDiacritize(
                    text = denseVocalized,
                    mode = AutoTashkeelMode.FULL,
                    ttfFile = ttf,
                    expectedSha256 = sha,
                    expectedSizeBytes = fixture.bytes.size.toLong(),
                    shaperOverride = countingShaper,
                ),
            )

            // Exact 30% boundary (3 vocalized out of 10 base letters) -> bypassed!
            val boundary30 = "كَتَبَ الطالب" // كَ تَ بَ + ا ل ط ا ل ب (9 bases, 3 voc = 33.3% >= 30%)
            assertFalse(TashkeelKitabPreDiacritizer.isEligibleForPreDiacritization(boundary30, AutoTashkeelMode.FULL))
            // Below 30% (1 vocalized out of 10 base letters = 10%) -> eligible!
            val sparse10 = "بِسم الطالب"
            val sparseDensity = TashkeelKitabPreDiacritizer.measureArabicVocalizationRatio(sparse10)
            assertTrue("Sparse text ratio (${sparseDensity.vocalizedRatio}) must be < 0.30", sparseDensity.vocalizedRatio < 0.30f)
            assertTrue(TashkeelKitabPreDiacritizer.isEligibleForPreDiacritization(sparse10, AutoTashkeelMode.FULL))

            // (d) Non-Arabic text passes through verbatim with 0 shaper calls
            val englishOnly = "Harmony v4.1 runs Supertonic-3 at 44.1 kHz with 0% NPU overhead!"
            assertFalse(TashkeelKitabPreDiacritizer.isEligibleForPreDiacritization(englishOnly, AutoTashkeelMode.FULL))
            assertEquals(
                englishOnly,
                TashkeelKitabPreDiacritizer.preDiacritize(
                    text = englishOnly,
                    mode = AutoTashkeelMode.FULL,
                    ttfFile = ttf,
                    expectedSha256 = sha,
                    expectedSizeBytes = fixture.bytes.size.toLong(),
                    shaperOverride = countingShaper,
                ),
            )

            // (e) OFF mode bypasses cleanly
            val plainArabic = "كتب الطالب الدرس في المدرسة"
            assertEquals(
                plainArabic,
                TashkeelKitabPreDiacritizer.preDiacritize(
                    text = plainArabic,
                    mode = AutoTashkeelMode.OFF,
                    ttfFile = ttf,
                    expectedSha256 = sha,
                    expectedSizeBytes = fixture.bytes.size.toLong(),
                    shaperOverride = countingShaper,
                ),
            )

            // (f) Missing font, wrong SHA-256, and ELF-disguised file all fail closed verbatim
            assertEquals(
                plainArabic,
                TashkeelKitabPreDiacritizer.preDiacritize(
                    text = plainArabic,
                    mode = AutoTashkeelMode.FULL,
                    ttfFile = File(dir, "missing.ttf"),
                    shaperOverride = countingShaper,
                ),
            )
            assertEquals(
                plainArabic,
                TashkeelKitabPreDiacritizer.preDiacritize(
                    text = plainArabic,
                    mode = AutoTashkeelMode.FULL,
                    ttfFile = ttf,
                    expectedSha256 = "0".repeat(64),
                    expectedSizeBytes = fixture.bytes.size.toLong(),
                    shaperOverride = countingShaper,
                ),
            )
            val elfFake = File(dir, "fake_elf.ttf").apply {
                writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0, 1, 2, 3))
            }
            assertEquals(
                plainArabic,
                TashkeelKitabPreDiacritizer.preDiacritize(
                    text = plainArabic,
                    mode = AutoTashkeelMode.FULL,
                    ttfFile = elfFake,
                    expectedSha256 = sha256Hex(elfFake.readBytes()),
                    expectedSizeBytes = elfFake.length(),
                    shaperOverride = countingShaper,
                ),
            )
            assertEquals("None of the guarded/rejected paths may invoke the shaper", 0, shaperCalls)
        } finally {
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // 3. OfflineTtsController, OfflineAudioOrchestrator & FullDuplexVoiceSession Hooks
    // =========================================================================

    @Test
    fun offlineTtsControllerOrchestratorAndFullDuplexInvokePreDiacritizerBeforeSupertonic3() {
        // (a) OfflineTtsController.prepareTextForSpeech strips Markdown FIRST, then pre-diacritizes
        val observedInputs = mutableListOf<String>()
        val prepared = OfflineTtsController.prepareTextForSpeech(
            markdownText = "**كتب الطالب** [الدرس](https://example.com)",
            arabicPreDiacritizer = { stripped ->
                observedInputs += stripped
                "كَتَبَ الطَّالِبُ الدَّرْسَ"
            },
        )
        assertEquals(listOf("كتب الطالب الدرس"), observedInputs)
        assertEquals("كَتَبَ الطَّالِبُ الدَّرْسَ", prepared)

        // Fail-closed if pre-diacritizer throws -> still returns stripped spoken text
        val fallbackOnError = OfflineTtsController.prepareTextForSpeech(
            markdownText = "## كتب الطالب",
            arabicPreDiacritizer = { throw IllegalStateException("simulated shaper failure") },
        )
        assertEquals("كتب الطالب", fallbackOnError)

        // (b) OfflineAudioOrchestrator.speakOrFallback runs pre-diacritizer before sanitizeTextForSupertonic3 & backend
        val modelsDir = Files.createTempDirectory("st3_orch_models").toFile()
        val scratchDir = Files.createTempDirectory("st3_orch_scratch").toFile()
        try {
            val st3Pack = File(modelsDir, "byom_supertonic3_test.q4aud")
            st3Pack.writeBytes(buildValidQ4AuHeaderBytes(modelKind = AudioModelKind.SUPERTONIC3_TTS.headerCode, sampleRate = 44_100))

            var capturedBackendText = ""
            val fakeBackend = object : HarmonyAudioBackend {
                override val isAvailable: Boolean = true
                override val unavailableReason: String = ""
                override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 9L
                override fun close(handle: Long) {}
                override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = ""
                override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
                override fun getCapabilities(handle: Long): String = "{}"
                override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = 0f
                override fun vadReset(handle: Long) {}
                override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String = "{}"
                override fun synthesizePcm16(
                    handle: Long,
                    text: String,
                    langHint: String,
                    speed: Float,
                    odeSteps: Int,
                    useMidpoint: Boolean,
                    outSampleRate: Int,
                ): ShortArray {
                    capturedBackendText = text
                    return ShortArray(441) { 42 }
                }
            }

            val orchestrator = OfflineAudioOrchestrator(
                audioModelsDir = modelsDir,
                scratchDir = scratchDir,
                backend = fakeBackend,
                pcmPlayer = { _, _ -> true },
                arabicPreDiacritizer = { input ->
                    // Simulates TashkeelKitab output with Alif Wasla + dagger alif + standard harakat
                    if (input.contains("كتب")) "كَتَبَ ٱلطَّالِبُ الدَّرْسَ بِرَحْمَٰنٍ" else input
                },
            )
            val outcome = orchestrator.speakOrFallback(
                text = "**كتب الطالب الدرس**",
                neuralVoiceEnabled = true,
                onFallbackToSystemTts = {},
            )
            assertTrue(outcome.usedNeuralEngine)
            assertEquals("Supertonic-3 must receive pre-diacritized text with U+0671 folded to U+0627", "كَتَبَ الطَّالِبُ الدَّرْسَ بِرَحْمَٰنٍ", capturedBackendText)
            assertTrue(TashkeelKitabPreDiacritizer.hasOnlySupertonic3CoveredDiacritics(capturedBackendText))
            orchestrator.close()
        } finally {
            modelsDir.deleteRecursively()
            scratchDir.deleteRecursively()
        }

        // (c) FullDuplexVoiceSession applies pre-diacritizer ahead of Supertonic-3 synthesis while keeping raw caption text
        var capturedDuplexText = ""
        val duplexBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 11L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = ""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = 0f
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String = "{}"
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
                capturedDuplexText = text
                callback.onPcmChunk(ShortArray(320) { 10 }, outSampleRate, true)
                return HarmonyAudioNative.RC_OK
            }
        }
        val sink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }
        val bargeIns = mutableListOf<String>()
        val session = FullDuplexVoiceSession(
            backend = duplexBackend,
            playbackSink = sink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {
                    bargeIns += interruptedSnippet
                }

                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {}
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 11L },
            arabicPreDiacritizer = { clause ->
                if (clause.contains("مرحبا")) "مَرْحَباً بِكُمْ فِي هَارْمُونِي!" else clause
            },
        )
        session.setActiveTtsModelKind(AudioModelKind.SUPERTONIC3_TTS)
        session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
        val ep = session.beginAssistantTurn()
        session.onAssistantTokenDelta(ep, "مرحبا بكم في هارموني! ")
        assertTrue(session.awaitPendingTtsIdle())
        assertEquals("مَرْحَباً بِكُمْ فِي هَارْمُونِي!", capturedDuplexText)
        assertTrue(TashkeelKitabPreDiacritizer.hasOnlySupertonic3CoveredDiacritics(capturedDuplexText))

        // Interrupted caption retains clean original spoken clause
        session.triggerManualInterruptOrSend()
        assertEquals(1, bargeIns.size)
        assertTrue("Interrupted caption should keep clean unmutated clause", bargeIns.first().contains("مرحبا بكم في هارموني!"))
        session.stop()
    }

    // =========================================================================
    // 4. #192 FLUX.2-klein-4B Vocalized Arabic Calligraphy (ArabicTypographyHarmonizer)
    // =========================================================================

    @Test
    fun arabicTypographyHarmonizerSelectsTashkeelKitabPreservesQuranFallbackWcagAndCerZero() {
        val dir = Files.createTempDirectory("tashkeel_flux_test").toFile()
        try {
            val verifiedTtf = File(dir, TashkeelFontFormat.TTF.filename).apply {
                writeBytes(buildSyntheticTashkeelTtfBytes().bytes)
            }

            // (a) Enabled + verified font + non-Quran Arabic -> uses TashkeelKitab + exact feature settings across all 7 presets
            for (preset in ArabicTypographyPreset.entries) {
                val palette = ArabicTypographyHarmonizer.paletteForPreset(preset)
                val specFull = ArabicTypographyHarmonizer.resolveCalligraphyFontSpec(
                    arabicText = "طريق الملك فهد",
                    preset = preset,
                    panelBgArgb = palette.panelBgArgb,
                    tashkeelMode = AutoTashkeelMode.FULL,
                    tashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
                    verifiedTashkeelTtfFile = verifiedTtf,
                    forReferenceCard = true,
                )
                assertTrue("Preset $preset should enable TashkeelKitab", specFull.useTashkeelKitab)
                assertEquals(verifiedTtf, specFull.verifiedTtfFile)
                assertEquals(AutoTashkeelMode.FULL.fontFeatureSettings, specFull.fontFeatureSettings)
                assertNull("Static Kitab font must clear variable 'wght' axis", specFull.fontVariationSettings)
                assertTrue("Generous line height >= 1.35 prevents haraka clipping", specFull.lineHeightMultiplier >= 1.35f)
                assertNotNull(specFull.cpalPalette)

                // Verify selected CPAL haraka palette achieves WCAG >= 4.5:1 against every preset panel!
                val cpalArgb = when (specFull.cpalPalette!!) {
                    TashkeelCpalPalette.BLUE -> 0xFF2563EB.toInt()
                    TashkeelCpalPalette.BLACK -> 0xFF111827.toInt()
                    TashkeelCpalPalette.WHITE -> 0xFFF3F4F6.toInt()
                    TashkeelCpalPalette.AMBER -> 0xFFD97706.toInt()
                    TashkeelCpalPalette.EMERALD -> 0xFF059669.toInt()
                }
                val contrast = ArabicTextOverlayCompositor.contrastRatio(cpalArgb, palette.panelBgArgb)
                assertTrue(
                    "Preset $preset CPAL palette ${specFull.cpalPalette} contrast ($contrast) must be >= 4.5:1",
                    contrast >= 4.5f,
                )

                val specSs01 = ArabicTypographyHarmonizer.resolveCalligraphyFontSpec(
                    arabicText = "طريق الملك فهد",
                    preset = preset,
                    panelBgArgb = palette.panelBgArgb,
                    tashkeelMode = AutoTashkeelMode.INTERNAL_SS01,
                    verifiedTashkeelTtfFile = verifiedTtf,
                )
                assertTrue(specSs01.useTashkeelKitab)
                assertEquals(AutoTashkeelMode.INTERNAL_SS01.fontFeatureSettings, specSs01.fontFeatureSettings)
            }

            // (b) Sacred Quran quotes MUST NEVER use TashkeelKitab — fall back cleanly to Fasila Sans!
            val quranSpec = ArabicTypographyHarmonizer.resolveCalligraphyFontSpec(
                arabicText = "\uFD3Fقُلْ هُوَ ٱللَّهُ أَحَدٌ\uFD3E",
                preset = ArabicTypographyPreset.CLASSIC_NASKH,
                panelBgArgb = ArabicTypographyHarmonizer.paletteForPreset(ArabicTypographyPreset.CLASSIC_NASKH).panelBgArgb,
                tashkeelMode = AutoTashkeelMode.FULL,
                verifiedTashkeelTtfFile = verifiedTtf,
            )
            assertFalse("Sacred Quran text MUST stay on Fasila Sans", quranSpec.useTashkeelKitab)
            assertNull(quranSpec.fontFeatureSettings)
            assertEquals("'wght' 560", quranSpec.fontVariationSettings)

            // (c) OFF mode or missing font falls back cleanly to Fasila Sans with zero layout/contrast regression
            val offSpec = ArabicTypographyHarmonizer.resolveCalligraphyFontSpec(
                arabicText = "قهوة عربية",
                preset = ArabicTypographyPreset.WOOD_CAFE,
                panelBgArgb = 0xFF4A2E1B.toInt(),
                tashkeelMode = AutoTashkeelMode.OFF,
                verifiedTashkeelTtfFile = verifiedTtf,
            )
            assertFalse(offSpec.useTashkeelKitab)
            assertEquals("'wght' 680", offSpec.fontVariationSettings)
            assertEquals(1.16f, offSpec.lineHeightMultiplier, 0.001f)

            val missingSpec = ArabicTypographyHarmonizer.resolveCalligraphyFontSpec(
                arabicText = "قهوة عربية",
                preset = ArabicTypographyPreset.WOOD_CAFE,
                panelBgArgb = 0xFF4A2E1B.toInt(),
                tashkeelMode = AutoTashkeelMode.FULL,
                verifiedTashkeelTtfFile = File(dir, "does_not_exist.ttf"),
                forReferenceCard = false,
            )
            assertFalse(missingSpec.useTashkeelKitab)
            assertEquals("'wght' 680", missingSpec.fontVariationSettings)
            assertEquals(1.14f, missingSpec.lineHeightMultiplier, 0.001f)

            // (d) Waraqa OCR CER == 0% check: default still rejects spurious harakat; Tashkeel mode allows harakat while still rejecting any altered base letter!
            val relit = "RELIT_PNG".toByteArray()
            val fallback = "HB_FALLBACK".toByteArray()

            val defaultRejectsSpurious = ArabicTypographyHarmonizer.evaluateOcrRelightGuard(
                expectedArabic = "طريق الملك فهد",
                ocrObservedText = "طَرِيقُ الْمَلِكِ فَهْدٍ",
                relightPngBytes = relit,
                harfBuzzFallbackPngBytes = fallback,
                allowAutoTashkeelDiacritics = false,
            )
            assertFalse("Default non-Tashkeel mode must still reject hallucinated harakat", defaultRejectsSpurious.accepted)

            val tashkeelAcceptsVocalized = ArabicTypographyHarmonizer.evaluateOcrRelightGuard(
                expectedArabic = "طريق الملك فهد",
                ocrObservedText = "طَرِيقُ الْمَلِكِ فَهْدٍ",
                relightPngBytes = relit,
                harfBuzzFallbackPngBytes = fallback,
                allowAutoTashkeelDiacritics = true,
            )
            assertTrue("Tashkeel calligraphy mode must accept CER == 0% vocalized OCR output", tashkeelAcceptsVocalized.accepted)
            assertEquals(0.0f, tashkeelAcceptsVocalized.cer, 0.0001f)
            assertArrayEquals(relit, tashkeelAcceptsVocalized.finalPngBytes)

            val tashkeelStillRejectsTypo = ArabicTypographyHarmonizer.evaluateOcrRelightGuard(
                expectedArabic = "طريق الملك فهد",
                ocrObservedText = "طَرِيقُ الْمَلِكِ فَهْذٍ",
                relightPngBytes = relit,
                harfBuzzFallbackPngBytes = fallback,
                allowAutoTashkeelDiacritics = true,
            )
            assertFalse("Tashkeel mode MUST still reject even 1 corrupted base letter (CER > 0%)", tashkeelStillRejectsTypo.accepted)
            assertArrayEquals(fallback, tashkeelStillRejectsTypo.finalPngBytes)

            // Reference card layout remains 100% invariant
            val plan = ArabicPromptTypographyParser.parseAndRewrite("Modern poster reading \"هارموني ٢٠٢٦\"")
            val layout = ArabicTypographyHarmonizer.computeReferenceCardLayout(plan, 512, 512)
            assertTrue(layout.palette.contrastRatio >= 4.5f)
            assertEquals("هارموني ٢٠٢٦", layout.arabicText)
        } finally {
            dir.deleteRecursively()
        }
    }

    // =========================================================================
    // 5. Community Contributor Acknowledgments (CONTRIBUTORS.md, README.md, NOTICE) & UX Gate
    // =========================================================================

    @Test
    fun contributorsReadmeNoticeAndInAppStringsHonorAbualheshWithCleanHygieneAndFiveItemSettings() {
        // 1. CONTRIBUTORS.md completeness, SPDX, LF-only, all 28 issues (16 hexagon + 12 android)
        val contributorsFile = resolveRepoFile("CONTRIBUTORS.md")
        assertTrue("CONTRIBUTORS.md must exist at repo root", contributorsFile.isFile)
        val contribBytes = contributorsFile.readBytes()
        assertFalse("CONTRIBUTORS.md must be LF-only (zero CRLF)", contribBytes.contains('\r'.code.toByte()))
        val contribText = contribBytes.toString(Charsets.UTF_8)
        assertTrue(contribText.take(200).contains("SPDX-License-Identifier: Apache-2.0"))
        assertTrue(contribText.contains("Hashem Alamoudi"))
        assertTrue(contribText.contains("@abualhesh"))
        assertTrue(contribText.contains("28 community issues"))
        assertTrue(contribText.contains("16 issues"))
        assertTrue(contribText.contains("12 issues"))
        for (hexIssue in listOf(170, 171, 172, 173, 174, 175, 181, 189, 197, 200, 205, 206, 209, 212, 214, 215)) {
            assertTrue(
                "CONTRIBUTORS.md must list harmony-hexagon-v81 #$hexIssue",
                contribText.contains("harmony-hexagon-v81/issues/$hexIssue"),
            )
        }
        for (andIssue in listOf(149, 150, 151, 154, 155, 156, 158, 159, 160, 163, 164, 165)) {
            assertTrue(
                "CONTRIBUTORS.md must list harmony-android #$andIssue",
                contribText.contains("harmony-android/issues/$andIssue"),
            )
        }

        // 2. README.md Community Acknowledgments linking CONTRIBUTORS.md
        val readmeFile = resolveRepoFile("README.md")
        val readmeBytes = readmeFile.readBytes()
        assertFalse("README.md must be LF-only", readmeBytes.contains('\r'.code.toByte()))
        val readmeText = readmeBytes.toString(Charsets.UTF_8)
        assertTrue(readmeText.contains("## Community Acknowledgments"))
        assertTrue(readmeText.contains("Hashem Alamoudi"))
        assertTrue(readmeText.contains("@abualhesh"))
        assertTrue(readmeText.contains("CONTRIBUTORS.md"))
        assertTrue(readmeText.contains("28"))

        // 3. NOTICE Community Contributors section preserving all existing notices & zero duplicate consecutive lines
        val noticeFile = resolveRepoFile("NOTICE")
        val noticeBytes = noticeFile.readBytes()
        assertFalse("NOTICE must be LF-only", noticeBytes.contains('\r'.code.toByte()))
        val noticeText = noticeBytes.toString(Charsets.UTF_8)
        for (req in listOf(
            "COMMUNITY CONTRIBUTORS",
            "Hashem Alamoudi",
            "@abualhesh",
            "28 community issues",
            "#205",
            "CONTRIBUTORS.md",
            "MidhatN/Harmony-v4",
            "iEasyBooks / Tashkeel Kitab",
            "Supertone/supertonic-3",
            "tanzil.net",
        )) {
            assertTrue("NOTICE must contain '$req'", noticeText.contains(req))
        }
        val noticeLines = noticeText.lines()
        for (i in 1 until noticeLines.size) {
            if (noticeLines[i].isNotBlank()) {
                assertNotEquals("NOTICE must have zero consecutive duplicate lines", noticeLines[i - 1], noticeLines[i])
            }
        }

        // 4. In-app Licenses/Notices localization strings honor @abualhesh in both EN and AR
        assertTrue(EnglishStrings.audioWorkflow.aboutVoiceLicensesBody.contains("Hashem Alamoudi"))
        assertTrue(EnglishStrings.audioWorkflow.aboutVoiceLicensesBody.contains("@abualhesh"))
        assertTrue(ArabicStrings.audioWorkflow.aboutVoiceLicensesBody.contains("@abualhesh"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.audioWorkflow.aboutVoiceLicensesBody))

        // 5. 5-item Consumer Settings screen MUST remain strictly untouched
        assertEquals(5, SettingsSurfaceSpec.NORMAL_USER_SECTION_COUNT)
        assertEquals(5, NormalSettingsSection.entries.size)
        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val normalBody = settingsSrc.substring(
            settingsSrc.indexOf("fun ApiIntegrationsScreen("),
            settingsSrc.indexOf("fun DeveloperOptionsScreen("),
        )
        assertFalse(normalBody.contains("PreDiacritizer"))
        assertFalse(normalBody.contains("AutoTashkeel"))

        // 6. Verify HarmonyViewModel wires runtime pre-diacritizer and ArabicTypographyHarmonizer
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("TashkeelKitabPreDiacritizer.configureRuntime("))
        assertTrue(vmSrc.contains("verifiedTashkeelTtfFile = tashkeelState.verifiedTtfFile"))
    }

    // =========================================================================
    // Synthetic OpenType TTF & Q4AU Test Fixtures (Zero Binary Blobs in Git!)
    // =========================================================================

    private data class SyntheticTtfFixture(
        val bytes: ByteArray,
        val glyphIds: Map<String, Int>,
    )

    private fun buildSyntheticTashkeelTtfBytes(): SyntheticTtfFixture {
        val glyphNames = mutableListOf(".notdef", ".null", "nonmarkingreturn", "space")
        val cmapEntries = sortedMapOf<Int, Int>()
        cmapEntries[' '.code] = 3

        val arabicCodepoints = buildList {
            for (ch in "ابتثجحخدذرزسشصضطظعغفقكلمنهوىيءآأؤإئة\u0671\u06CC\u06A9\u0640\u060C\u061B\u061F") {
                add(ch.code)
            }
            for (ch in TashkeelKitabPreDiacritizer.SUPERTONIC3_SUPPORTED_DIACRITICS) {
                add(ch.code)
            }
        }.distinct().sorted()

        for (cp in arabicCodepoints) {
            val gid = glyphNames.size
            glyphNames += "uni%04X".format(cp)
            cmapEntries[cp] = gid
        }

        val extraNames = buildList {
            for (name in TashkeelKitabPreDiacritizer.GLYPH_NAME_TO_DIACRITIC.keys) {
                if (name !in glyphNames) add(name)
            }
            for (name in listOf(
                "uni0654",
                "uni0655",
                "uni0653.small",
                "tashkeel.blank",
                "uni064406440647",
                "uni064406440647.alt",
                "uni0641064406440647",
                "uni0641064406440647.alt",
            )) {
                if (name !in glyphNames) add(name)
            }
        }
        glyphNames += extraNames

        val glyphIds = glyphNames.withIndex().associate { (i, n) -> n to i }
        val numGlyphs = glyphNames.size

        // 1. maxp table (version 1.0, 6 bytes)
        val maxp = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
            .putInt(0x00010000)
            .putShort(numGlyphs.toShort())
            .array()

        // 2. post Format 2.0 table
        val postOut = ByteArrayOutputStream()
        val postDos = DataOutputStream(postOut)
        postDos.writeInt(0x00020000) // version 2.0
        postDos.writeInt(0) // italicAngle
        postDos.writeShort(0) // underlinePosition
        postDos.writeShort(0) // underlineThickness
        postDos.writeInt(0) // isFixedPitch
        postDos.writeInt(0) // minMemType42
        postDos.writeInt(0) // maxMemType42
        postDos.writeInt(0) // minMemType1
        postDos.writeInt(0) // maxMemType1
        postDos.writeShort(numGlyphs)
        val extraStrings = mutableListOf<String>()
        for (name in glyphNames) {
            when (name) {
                ".notdef" -> postDos.writeShort(0)
                ".null" -> postDos.writeShort(1)
                "nonmarkingreturn" -> postDos.writeShort(2)
                "space" -> postDos.writeShort(3)
                else -> {
                    postDos.writeShort(258 + extraStrings.size)
                    extraStrings += name
                }
            }
        }
        for (s in extraStrings) {
            val raw = s.toByteArray(Charsets.ISO_8859_1)
            postDos.writeByte(raw.size)
            postDos.write(raw)
        }
        val post = postOut.toByteArray()

        // 3. cmap Format 4 (Platform 3, Encoding 1)
        val segs = mutableListOf<Triple<Int, Int, Int>>() // start, end, idDelta
        for ((cp, gid) in cmapEntries) {
            val delta = (gid - cp) and 0xFFFF
            segs += Triple(cp, cp, delta)
        }
        segs += Triple(0xFFFF, 0xFFFF, 1)
        val segCount = segs.size
        val segCountX2 = segCount * 2
        val subLen = 14 + segCountX2 * 4 + 2
        val cmapOut = ByteArrayOutputStream()
        val cmapDos = DataOutputStream(cmapOut)
        cmapDos.writeShort(0) // version
        cmapDos.writeShort(1) // numTables
        cmapDos.writeShort(3) // platformID = Windows
        cmapDos.writeShort(1) // encodingID = Unicode BMP
        cmapDos.writeInt(12) // subtable offset
        cmapDos.writeShort(4) // format 4
        cmapDos.writeShort(subLen)
        cmapDos.writeShort(0) // language
        cmapDos.writeShort(segCountX2)
        cmapDos.writeShort(2) // searchRange
        cmapDos.writeShort(0) // entrySelector
        cmapDos.writeShort(0) // rangeShift
        for (s in segs) cmapDos.writeShort(s.second) // endCode
        cmapDos.writeShort(0) // reservedPad
        for (s in segs) cmapDos.writeShort(s.first) // startCode
        for (s in segs) cmapDos.writeShort(s.third) // idDelta
        for (s in segs) cmapDos.writeShort(0) // idRangeOffset
        val cmap = cmapOut.toByteArray()

        // 4. GDEF table (ClassDef Format 2 marking all diacritics + hamza/madda/blank as Class 3)
        val markGids = buildList {
            for (name in TashkeelKitabPreDiacritizer.GLYPH_NAME_TO_DIACRITIC.keys) {
                glyphIds[name]?.let { add(it) }
            }
            for (name in listOf("uni0654", "uni0655", "uni0653.small", "tashkeel.blank")) {
                glyphIds[name]?.let { add(it) }
            }
        }.distinct().sorted()
        val gdefOut = ByteArrayOutputStream()
        val gdefDos = DataOutputStream(gdefOut)
        gdefDos.writeInt(0x00010002) // version 1.2
        gdefDos.writeShort(14) // glyphClassDefOffset
        gdefDos.writeShort(0) // attachListOffset
        gdefDos.writeShort(0) // ligCaretListOffset
        gdefDos.writeShort(0) // markAttachClassDefOffset
        gdefDos.writeShort(0) // markGlyphSetsDefOffset
        gdefDos.writeShort(2) // ClassDef Format 2
        gdefDos.writeShort(markGids.size) // rangeCount
        for (mg in markGids) {
            gdefDos.writeShort(mg)
            gdefDos.writeShort(mg)
            gdefDos.writeShort(3) // Class 3 = Mark
        }
        val gdef = gdefOut.toByteArray()

        val tables = listOf(
            "GDEF" to gdef,
            "cmap" to cmap,
            "maxp" to maxp,
            "post" to post,
        ).sortedBy { it.first }

        val dirSize = 12 + tables.size * 16
        var offset = dirSize
        val padded = tables.map { (tag, data) ->
            val padLen = (data.size + 3) and 3.inv()
            val copy = data.copyOf(padLen)
            val rec = Triple(tag, offset, data.size) to copy
            offset += padLen
            rec
        }
        val out = ByteArrayOutputStream()
        val dos = DataOutputStream(out)
        dos.writeInt(0x00010000) // TrueType SFNT magic
        dos.writeShort(tables.size)
        dos.writeShort(64)
        dos.writeShort(2)
        dos.writeShort(0)
        for ((meta, copy) in padded) {
            val (tag, off, len) = meta
            dos.write(tag.toByteArray(Charsets.US_ASCII))
            dos.writeInt(computeChecksum(copy))
            dos.writeInt(off)
            dos.writeInt(len)
        }
        for ((_, copy) in padded) {
            dos.write(copy)
        }
        return SyntheticTtfFixture(bytes = out.toByteArray(), glyphIds = glyphIds)
    }

    private fun buildValidQ4AuHeaderBytes(modelKind: Int, sampleRate: Int): ByteArray {
        val buf = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('Q'.code.toByte())
        buf.put('4'.code.toByte())
        buf.put('A'.code.toByte())
        buf.put('U'.code.toByte())
        buf.putInt(1) // version
        buf.putInt(modelKind) // model_kind
        buf.putInt(0) // flags
        buf.putInt(8) // n_tensors (> 0 required)
        buf.putInt(sampleRate) // sample_rate
        buf.putInt(80) // n_mel_bins
        buf.putInt(1024) // n_fft
        buf.putInt(256) // hop_length
        return buf.array()
    }

    private fun computeChecksum(data: ByteArray): Int {
        var sum = 0L
        var i = 0
        while (i < data.size) {
            val b0 = (data[i].toInt() and 0xFF).toLong()
            val b1 = if (i + 1 < data.size) (data[i + 1].toInt() and 0xFF).toLong() else 0L
            val b2 = if (i + 2 < data.size) (data[i + 2].toInt() and 0xFF).toLong() else 0L
            val b3 = if (i + 3 < data.size) (data[i + 3].toInt() and 0xFF).toLong() else 0L
            sum = (sum + ((b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3)) and 0xFFFFFFFFL
            i += 4
        }
        return sum.toInt()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
        )
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File("app", relativePath),
            File(relativePath),
        )
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }
}
