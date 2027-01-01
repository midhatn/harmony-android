// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.graphics.Color
import com.harmony.qwen4.data.SlashCommand
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelDownloadWorker
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.quran.QuranTajweedByteSpan
import com.harmony.qwen4.quran.QuranWordSpanMapper
import com.harmony.qwen4.quran.TajweedPaletteTheme
import com.harmony.qwen4.quran.TilawaErrorClassLabels
import com.harmony.qwen4.quran.TilawaEvent
import com.harmony.qwen4.quran.TilawaLiteRtRuntime
import com.harmony.qwen4.quran.TilawaPassage
import com.harmony.qwen4.quran.TilawaRecitationEngine
import com.harmony.qwen4.quran.TilawaSessionPolicy
import com.harmony.qwen4.quran.TilawaWordRef
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.QuranHifzErrorFormatter
import com.harmony.qwen4.ui.QuranHifzMistakeReducer
import com.harmony.qwen4.ui.QuranHifzVerdictPolicy
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.ui.packVoiceSubtitle
import com.harmony.qwen4.ui.parseTypedSlashCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class V42TilawaHifzUnitTest {

    @Test
    fun tilawaVoicePackBundlingPreservesThreePacksAndFiveItemSettings() {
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

        // Exact pinned Tilawa v6 LiteRT sizes & SHA-256 hashes (MIT + Tanzil CC-BY-3.0)
        assertEquals(3, AudioModelCatalog.TILAWA_PACK_ARTIFACTS.size)
        assertEquals(25_249_016L, AudioModelCatalog.V42_TILAWA_STREAM_SIZE_BYTES)
        assertEquals(15_874_984L, AudioModelCatalog.V42_TILAWA_VERIFIER_SIZE_BYTES)
        assertEquals(2_274_422L, AudioModelCatalog.V42_TILAWA_REF_SIZE_BYTES)
        assertEquals(43_398_422L, AudioModelCatalog.TILAWA_PACK_TOTAL_BYTES)
        assertEquals(
            43_398_422L,
            AudioModelCatalog.TILAWA_PACK_ARTIFACTS.sumOf { it.sizeBytes },
        )

        val voiceArts = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.VOICE)
        assertEquals(10, voiceArts.size)
        assertTrue(voiceArts.all { it.role == ModelRole.AUDIO_PACK })
        assertTrue(voiceArts.all { ModelCatalog.isAllowedDownloadUrl(it.downloadUrl) })
        assertEquals(AudioModelCatalog.DEFAULT_VOICE_BUNDLE_TOTAL_BYTES, voiceArts.sumOf { it.sizeBytes })
        assertEquals(401_664_726L, AudioModelCatalog.DEFAULT_VOICE_BUNDLE_TOTAL_BYTES)

        // ModelRole.fromWire maps .tflite and tilawa_ref_v6_45.json to AUDIO_PACK
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", AudioModelCatalog.V42_TILAWA_STREAM_FILENAME))
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", AudioModelCatalog.V42_TILAWA_VERIFIER_FILENAME))
        assertEquals(ModelRole.AUDIO_PACK, ModelRole.fromWire("", AudioModelCatalog.V42_TILAWA_REF_FILENAME))
    }

    @Test
    fun binaryValidatorEnforcesTfl3MagicAndRejectsElfOrGarbageInTflite() {
        // Valid FlatBuffer TFL3 header (bytes 4..7 == "TFL3")
        val validTfl3 = byteArrayOf(0x1C, 0x00, 0x00, 0x00, 'T'.code.toByte(), 'F'.code.toByte(), 'L'.code.toByte(), '3'.code.toByte(), 0, 0, 0, 0)
        val ok = HarmonyBinaryValidator.validateBytes(
            headerBytes = validTfl3,
            fileName = AudioModelCatalog.V42_TILAWA_STREAM_FILENAME,
            expectedRole = ModelRole.AUDIO_PACK,
        )
        assertTrue("Expected TFL3 header valid: ${ok.errorMessage}", ok.valid)
        assertEquals("TFL3", ok.magicTag)

        // ELF disguised as .tflite MUST fail closed
        val elf = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0)
        val elfRes = HarmonyBinaryValidator.validateBytes(
            headerBytes = elf,
            fileName = AudioModelCatalog.V42_TILAWA_STREAM_FILENAME,
            expectedRole = ModelRole.AUDIO_PACK,
        )
        assertFalse(elfRes.valid)

        // HTML error page disguised as .tflite MUST fail closed
        val html = "<html><body>404</body></html>".toByteArray(Charsets.UTF_8)
        val htmlRes = HarmonyBinaryValidator.validateBytes(
            headerBytes = html,
            fileName = AudioModelCatalog.V42_TILAWA_VERIFIER_FILENAME,
            expectedRole = ModelRole.AUDIO_PACK,
        )
        assertFalse(htmlRes.valid)
    }

    @Test
    fun wordSpanMapperSkipsStandaloneWaqfMarksAndPreservesSacredUthmaniVerbatim() {
        // Ayat al-Kursi excerpt containing standalone Waqf mark ۚ (U+06DA) between words
        val uthmaniWithWaqf = "ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ ۚ لَا تَأْخُذُهُۥ سِنَةٌ وَلَا نَوْمٌ"
        val ranges = QuranWordSpanMapper.lexicalWordRanges(uthmaniWithWaqf)
        // Lexical words: 1:ٱللَّهُ 2:لَآ 3:إِلَـٰهَ 4:إِلَّا 5:هُوَ 6:ٱلْحَىُّ 7:ٱلْقَيُّومُ (skip ۚ!) 8:لَا 9:تَأْخُذُهُۥ 10:سِنَةٌ 11:وَلَا 12:نَوْمٌ
        assertEquals(12, ranges.size)
        assertEquals("ٱلْقَيُّومُ", QuranWordSpanMapper.extractCanonicalWord(uthmaniWithWaqf, 7))
        assertEquals("لَا", QuranWordSpanMapper.extractCanonicalWord(uthmaniWithWaqf, 8))
        assertEquals("نَوْمٌ", QuranWordSpanMapper.extractCanonicalWord(uthmaniWithWaqf, 12))
        assertNull(QuranWordSpanMapper.extractCanonicalWord(uthmaniWithWaqf, 0))
        assertNull(QuranWordSpanMapper.extractCanonicalWord(uthmaniWithWaqf, 13))

        // Surah Ya-Sin 36:2 & 36:5 exact word positions verified in Rule-1 audio suite
        val yasin2 = "وَٱلْقُرْءَانِ ٱلْحَكِيمِ"
        assertEquals("وَٱلْقُرْءَانِ", QuranWordSpanMapper.extractCanonicalWord(yasin2, 1))
        assertEquals("ٱلْحَكِيمِ", QuranWordSpanMapper.extractCanonicalWord(yasin2, 2))

        val yasin5 = "تَنزِيلَ ٱلْعَزِيزِ ٱلرَّحِيمِ"
        assertEquals("تَنزِيلَ", QuranWordSpanMapper.extractCanonicalWord(yasin5, 1))
        assertEquals("ٱلْعَزِيزِ", QuranWordSpanMapper.extractCanonicalWord(yasin5, 2))
        assertEquals("ٱلرَّحِيمِ", QuranWordSpanMapper.extractCanonicalWord(yasin5, 3))

        // Live rendering preserves verbatim Uthmani text byte-for-byte while layering Tajweed + highlights
        val tajweedSpan = QuranTajweedByteSpan(
            ruleCode = "ikhfa_haqiqi",
            byteStart = 0,
            byteEnd = "تَنزِيلَ".toByteArray(Charsets.UTF_8).size,
            colorBucket = "ekhfa",
        )
        val rendered = QuranWordSpanMapper.renderLiveRecitationAyah(
            uthmaniText = yasin5,
            tajweedSpans = listOf(tajweedSpan),
            theme = TajweedPaletteTheme.DARK,
            baseColor = Color.White,
            activeWordIndex1Based = 3,
            completedUpToWord1Based = 1,
            mistakeWordIndices1Based = setOf(2),
        )
        assertEquals(yasin5, rendered.text)
        assertTrue(rendered.spanStyles.size >= 4)
    }

    @Test
    fun parseHifzPassageArgAndSlashCommandWorkCleanlyInEnglishAndArabic() {
        assertEquals(listOf(SlashCommand.HIFZ), SlashCommand.matching("/h"))
        assertEquals(listOf(SlashCommand.HIFZ), SlashCommand.matching("/hifz"))
        val parsed = parseTypedSlashCommand("/hifz 36:1-5")
        assertNotNull(parsed)
        assertEquals(SlashCommand.HIFZ, parsed!!.first)
        assertEquals("36:1-5", parsed.second)

        assertEquals(TilawaPassage(36, 1, 5), QuranWordSpanMapper.parseHifzPassageArg("36:1-5"))
        assertEquals(TilawaPassage(2, 255, 255), QuranWordSpanMapper.parseHifzPassageArg("2:255"))
        assertEquals(TilawaPassage(112, 1, 4), QuranWordSpanMapper.parseHifzPassageArg("112"))
        assertEquals(TilawaPassage(36, 1, 5), QuranWordSpanMapper.parseHifzPassageArg("36"))
        assertEquals(TilawaPassage(36, 1, 5), QuranWordSpanMapper.parseHifzPassageArg("Ya-Sin 1-5"))
        assertEquals(TilawaPassage(36, 1, 5), QuranWordSpanMapper.parseHifzPassageArg("يس 1-5"))
        assertEquals(TilawaPassage(112, 1, 4), QuranWordSpanMapper.parseHifzPassageArg("الإخلاص"))
        assertNull(QuranWordSpanMapper.parseHifzPassageArg("999:1-5"))
        assertNull(QuranWordSpanMapper.parseHifzPassageArg(""))

        val (enTitle, enSub) = EnglishStrings.localizeSlashCommand(SlashCommand.HIFZ)
        val (arTitle, arSub) = ArabicStrings.localizeSlashCommand(SlashCommand.HIFZ)
        assertTrue(enTitle.isNotBlank() && enSub.isNotBlank())
        assertTrue(arTitle.isNotBlank() && arSub.isNotBlank())
    }

    @Test
    fun tilawaEventParserAndMistakeReducerHandleConfirmationAndSelfCorrection() {
        val posJson = """
            {"type":"position","v":1,"timeMs":6320,"referenceVersion":"ref-v6-45",
             "expected":{"surah":36,"ayah":2,"word":2},
             "observed":[{"word":{"surah":36,"ayah":2,"word":2},
             "span":{"start":{"surah":36,"ayah":1,"word":1},"end":{"surah":36,"ayah":2,"word":2}},
             "confidence":1,"cost":0,"per":0}],"state":"locked"}
        """.trimIndent()
        val pos = TilawaEvent.parse(posJson) as TilawaEvent.Position
        assertEquals("locked", pos.state)
        assertEquals(TilawaWordRef(36, 2, 2), pos.primaryWord)

        val suspectedNotDue = TilawaEvent.parse(
            """{"type":"checker","v":1,"id":"36:2:2#1","timeMs":8920,"state":"suspected","errorClass":"wrong_word",
               "location":{"surah":36,"ayah":2,"word":2},"expected":"لحaكīم","observed":"ʀaحīم","confidence":0.9815,"occurrence":1,"due":false}""",
        ) as TilawaEvent.Checker
        val confirmed = TilawaEvent.parse(
            """{"type":"checker","v":1,"id":"36:2:2#1","timeMs":11440,"state":"confirmed","errorClass":"wrong_word",
               "location":{"surah":36,"ayah":2,"word":2},"expected":"لحaكīم","observed":"ʀaحīم","confidence":0.9815,"occurrence":1,"due":false}""",
        ) as TilawaEvent.Checker
        val resolved = TilawaEvent.parse(
            """{"type":"checker","v":1,"id":"36:2:2#1","timeMs":13000,"state":"resolved","errorClass":"wrong_word",
               "location":{"surah":36,"ayah":2,"word":2},"expected":"لحaكīم","observed":"ʀaحīم","confidence":0.9815,"occurrence":1,"due":false}""",
        ) as TilawaEvent.Checker

        var map: Map<String, TilawaEvent.Checker> = emptyMap()
        map = QuranHifzMistakeReducer.applyCheckerEvent(map, suspectedNotDue)
        assertTrue("Suspected non-due mistake must stay hidden until due or confirmed", map.isEmpty())
        map = QuranHifzMistakeReducer.applyCheckerEvent(map, confirmed)
        assertEquals(1, map.size)
        assertEquals("Wrong word", TilawaErrorClassLabels.label(confirmed.errorClass, isArabic = false))
        assertEquals("كلمة مختلفة", TilawaErrorClassLabels.label(confirmed.errorClass, isArabic = true))
        map = QuranHifzMistakeReducer.applyCheckerEvent(map, resolved)
        assertTrue("Self-corrected resolved mistake must clear automatically", map.isEmpty())

        // Session policy defaults pronunciation OFF, confirmAfterNextWord OFF (#156), and passageHold FALSE (#179 freeze!)
        val defaultPolicy = TilawaSessionPolicy()
        assertFalse(defaultPolicy.confirmAfterNextWord)
        assertFalse(defaultPolicy.passageHoldEnabled)
        assertFalse(defaultPolicy.toJson().has("confirm"))
        assertFalse(defaultPolicy.toJson().has("pronunciation"))
        assertFalse(defaultPolicy.toJson().getJSONObject("refinements").getBoolean("passageHold"))
        assertTrue(TilawaSessionPolicy(pronunciationEnabled = true).toJson().getBoolean("pronunciation"))

        // NDGuard isolation: TilawaLiteRtRuntime MUST remain strictly CPU-only (zero GPU/QNN/NPU delegates)
        val runtimeSrc = File(findRepoRoot(), "app/src/main/java/com/harmony/qwen4/quran/TilawaLiteRtRuntime.kt").readText(Charsets.UTF_8)
        assertTrue("LiteRT runtime must explicitly configure XNNPACK toggle", runtimeSrc.contains("setUseXNNPACK(useXnnpack)"))
        assertFalse("LiteRT runtime must never attach custom delegates", runtimeSrc.contains("addDelegate("))
        assertFalse("LiteRT runtime must never attach GPU delegate", runtimeSrc.contains("GpuDelegate"))
        assertFalse("LiteRT runtime must never attach QNN/NPU delegate", runtimeSrc.contains("QnnDelegate"))

        // x86_64 libndk_translation crash guard: positive x86 detection only, zero false positives on native ARM64
        val sm8850CpuInfo = "processor\t: 0\nBogoMIPS\t: 38.40\nFeatures\t: fp asimd evtstrm aes pmull sha1 sha2 crc32\nCPU implementer\t: 0x51\nCPU architecture: 8\nCPU part\t: 0x001\n"
        assertFalse(
            "Native SM8850 ARM64 must never be blocked",
            TilawaLiteRtRuntime.isX86BinaryTranslationHost(sm8850CpuInfo, arrayOf("arm64-v8a", "armeabi-v7a")),
        )
        assertFalse(
            "Pure ARM64 phone with empty/restricted /proc/cpuinfo must never be blocked",
            TilawaLiteRtRuntime.isX86BinaryTranslationHost("", arrayOf("arm64-v8a")),
        )
        val x86EmulatorCpuInfo = "processor\t: 0\nvendor_id\t: GenuineIntel\nmodel name\t: Android Virtual CPU\n"
        assertTrue(
            "x86_64 emulator running libndk_translation must fail closed cleanly before LiteRT cpuinfo SIGSEGV",
            TilawaLiteRtRuntime.isX86BinaryTranslationHost(x86EmulatorCpuInfo, arrayOf("x86_64", "arm64-v8a")),
        )
        assertTrue(
            "x86 /proc/cpuinfo without ARM implementer must fail closed even if arm64-v8a listed first",
            TilawaLiteRtRuntime.isX86BinaryTranslationHost(x86EmulatorCpuInfo, arrayOf("arm64-v8a")),
        )

        // Option 2 Voice Pack subtitle mentions Quran Hifz in EN & AR
        assertTrue(EnglishStrings.packVoiceSubtitle.contains("Quran Hifz"))
        assertTrue(ArabicStrings.packVoiceSubtitle.contains("تسميع القرآن"))

        // Localized user-friendly error formatting for wrapped QuickJS UnsupportedCpuAbi (#3354/#3355)
        val wrappedAbiErr = com.harmony.qwen4.quran.TilawaEngineException(
            code = "TilawaLoadError",
            message = "Could not load the model: com.harmony.qwen4.quran.TilawaEngineException: UnsupportedCpuAbi: x86_64",
        )
        val enAbiMsg = QuranHifzErrorFormatter.format(wrappedAbiErr, isArabic = false)
        val arAbiMsg = QuranHifzErrorFormatter.format(wrappedAbiErr, isArabic = true)
        assertTrue(enAbiMsg.contains("native ARM64"))
        assertFalse(enAbiMsg.contains("com.harmony.qwen4"))
        assertTrue(arAbiMsg.contains("ARM64") && arAbiMsg.contains("تسميع القرآن"))
        assertFalse(arAbiMsg.contains("com.harmony.qwen4"))
    }

    @Test
    fun offlineFenceAndCleanBundleAssetsVerifyZeroLocalPathsAndZeroTelemetry() {
        val repoRoot = findRepoRoot()
        val bundleFile = File(repoRoot, "app/src/main/assets/${TilawaRecitationEngine.ASSET_BUNDLE_PATH}")
        assertTrue("Missing clean-room asset ${bundleFile.path}", bundleFile.isFile)
        val bundle = bundleFile.readText(Charsets.UTF_8)
        assertTrue("Bundle must keep native C __fbank hook", bundle.contains("__fbank"))
        assertTrue("Bundle must include v3.2.0 passageHold refinement support (#179)", bundle.contains("passageHold"))
        assertFalse("Bundle must NOT contain developer local path leaks", Regex("""[A-Za-z]:\\(Users|AI)\\|/home/|\.gemini""").containsMatchIn(bundle))

        // Verify manifests exist & match pinned SHA-256s
        val streamMan = File(repoRoot, "app/src/main/assets/${TilawaRecitationEngine.ASSET_STREAM_MANIFEST_PATH}").readText(Charsets.UTF_8)
        val verMan = File(repoRoot, "app/src/main/assets/${TilawaRecitationEngine.ASSET_VERIFIER_MANIFEST_PATH}").readText(Charsets.UTF_8)
        assertTrue(streamMan.contains(AudioModelCatalog.V42_TILAWA_STREAM_SHA256))
        assertTrue(verMan.contains(AudioModelCatalog.V42_TILAWA_VERIFIER_SHA256))

        // Verify offline-only engine source contains ZERO outbound HTTP client imports or report upload URLs
        val engineSrc = File(repoRoot, "app/src/main/java/com/harmony/qwen4/quran/TilawaRecitationEngine.kt").readText(Charsets.UTF_8)
        assertFalse("Offline engine must not import java.net", engineSrc.contains("import java.net."))
        assertFalse("Offline engine must not import okhttp3", engineSrc.contains("import okhttp3."))
        assertFalse("Offline engine must not open network connections", engineSrc.contains("openConnection("))
        assertFalse("Offline engine must not reference tilawa.dev report/telemetry endpoints", engineSrc.contains("tilawa.dev"))
        assertFalse("Offline engine must not contain https:// URLs", engineSrc.contains("https://"))
        assertTrue("Offline engine must hard-lock telemetry=false", engineSrc.contains("telemetry: false"))

        // Verify CMakeLists enforces 16 KB PT_LOAD alignment and native search
        val cmake = File(repoRoot, "app/src/main/cpp/tilawa/CMakeLists.txt").readText(Charsets.UTF_8)
        assertTrue(cmake.contains("-Wl,-z,max-page-size=16384"))
        assertTrue(cmake.contains("TILAWA_NATIVE_SEARCH"))

        // Verify fallback ref-v6-45 verbatim loader fails closed on unverified SHA-256 and parses + caches when verified
        val tmpRef = Files.createTempFile("ref_v6_test", ".json").toFile()
        try {
            QuranWordSpanMapper.clearTilawaRefCacheForTest()
            tmpRef.writeText(
                """{"dict":[["بِسْمِ","b"],["ٱللَّهِ","a"],["ٱلرَّحْمَـٰنِ","r"],["ٱلرَّحِيمِ","m"]],"packedAyahs":[[1,1,[0,1,2,3],"m"]]}""",
                Charsets.UTF_8,
            )
            // Fail-closed SHA-256 rejection when not matching pinned ref-v6-45 hash (#224 P2-3)
            assertTrue(QuranWordSpanMapper.loadVerbatimAyahsFromTilawaRef(tmpRef, 1, 1, 1).isEmpty())
            val ayahs = QuranWordSpanMapper.loadVerbatimAyahsFromTilawaRef(
                tmpRef,
                1,
                1,
                1,
                skipSha256VerificationForTest = true,
            )
            assertEquals("بِسْمِ ٱللَّهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ", ayahs[1])
            // Second call hits cache even without re-parsing
            val ayahsCached = QuranWordSpanMapper.loadVerbatimAyahsFromTilawaRef(
                tmpRef,
                1,
                1,
                1,
                skipSha256VerificationForTest = true,
            )
            assertEquals("بِسْمِ ٱللَّهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ", ayahsCached[1])
        } finally {
            QuranWordSpanMapper.clearTilawaRefCacheForTest()
            tmpRef.delete()
        }
    }

    @Test
    fun issue224RegressionFixesForDownloadValidationVerdictLockDigitsErrorsAndNativeSafety() {
        val repoRoot = findRepoRoot()

        // [P0-1] ModelDownloadWorker.validateDownloadedArtifact() MUST accept .tflite (TFL3) and tilawa_ref_v6_45.json
        val tmpDir = Files.createTempDirectory("tilawa_dl_val").toFile()
        try {
            val validTflite = File(tmpDir, AudioModelCatalog.V42_TILAWA_STREAM_FILENAME)
            validTflite.writeBytes(
                byteArrayOf(0x1C, 0x00, 0x00, 0x00, 'T'.code.toByte(), 'F'.code.toByte(), 'L'.code.toByte(), '3'.code.toByte(), 0, 0, 0, 0),
            )
            val tflOk = ModelDownloadWorker.validateDownloadedArtifact(validTflite, ModelRole.AUDIO_PACK)
            assertTrue("ModelDownloadWorker MUST accept valid TFL3 .tflite: ${tflOk.errorMessage}", tflOk.valid)
            assertEquals("TFL3", tflOk.magicTag)

            val corruptTflite = File(tmpDir, AudioModelCatalog.V42_TILAWA_VERIFIER_FILENAME)
            corruptTflite.writeBytes("<html>404</html>".toByteArray(Charsets.UTF_8))
            assertFalse(ModelDownloadWorker.validateDownloadedArtifact(corruptTflite, ModelRole.AUDIO_PACK).valid)

            val shortTflite = File(tmpDir, "short.tflite")
            shortTflite.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6))
            assertFalse(ModelDownloadWorker.validateDownloadedArtifact(shortTflite, ModelRole.AUDIO_PACK).valid)

            val validRefJson = File(tmpDir, AudioModelCatalog.V42_TILAWA_REF_FILENAME)
            validRefJson.writeText("""{"version":"ref-v6-45","dict":[],"packedAyahs":[]}""", Charsets.UTF_8)
            val refOk = ModelDownloadWorker.validateDownloadedArtifact(validRefJson, ModelRole.AUDIO_PACK)
            assertTrue("ModelDownloadWorker MUST accept tilawa_ref_v6_45.json: ${refOk.errorMessage}", refOk.valid)
        } finally {
            tmpDir.deleteRecursively()
        }

        // [P1-6] HarmonyViewModel.isAudioPackFilename recognizes all 3 Tilawa Option-2 files
        assertTrue(HarmonyViewModel.isAudioPackFilename(AudioModelCatalog.V42_TILAWA_STREAM_FILENAME))
        assertTrue(HarmonyViewModel.isAudioPackFilename(AudioModelCatalog.V42_TILAWA_VERIFIER_FILENAME))
        assertTrue(HarmonyViewModel.isAudioPackFilename(AudioModelCatalog.V42_TILAWA_REF_FILENAME))

        // [P1-7] Position.lockedWord returns null unless state == "locked"; VerdictPolicy prevents false-green banners
        val acquiringPos = TilawaEvent.Position(
            timeMs = 1_000L,
            referenceVersion = "ref-v6-45",
            state = "acquiring",
            expected = null,
            observed = listOf(
                TilawaEvent.Candidate(
                    word = TilawaWordRef(1, 1, 1),
                    spanStart = TilawaWordRef(1, 1, 1),
                    spanEnd = TilawaWordRef(1, 1, 1),
                    confidence = 0.4,
                    cost = 1.0,
                    per = 0.5,
                ),
            ),
            json = "{}",
        )
        assertFalse(acquiringPos.isLocked)
        assertNull("Acquiring position must NEVER expose lockedWord", acquiringPos.lockedWord)
        val lockedPos = acquiringPos.copy(state = "locked")
        assertTrue(lockedPos.isLocked)
        assertEquals(TilawaWordRef(1, 1, 1), lockedPos.lockedWord)

        assertFalse(
            "Never show false-green clean verdict when never locked",
            QuranHifzVerdictPolicy.shouldShowCleanVerdict(
                isListening = false,
                everLocked = false,
                trackingState = "acquiring",
                activeMistakeCount = 0,
                isMemorizationMode = false,
                reachedPassageEnd = false,
            ),
        )
        assertFalse(
            "Never show clean verdict when tracking state is lost",
            QuranHifzVerdictPolicy.shouldShowCleanVerdict(
                isListening = false,
                everLocked = true,
                trackingState = "lost",
                activeMistakeCount = 0,
                isMemorizationMode = false,
                reachedPassageEnd = true,
            ),
        )
        assertFalse(
            "Memorization mode requires reaching passage end before green clean verdict",
            QuranHifzVerdictPolicy.shouldShowCleanVerdict(
                isListening = false,
                everLocked = true,
                trackingState = "locked",
                activeMistakeCount = 0,
                isMemorizationMode = true,
                reachedPassageEnd = false,
            ),
        )
        assertTrue(
            QuranHifzVerdictPolicy.shouldShowCleanVerdict(
                isListening = false,
                everLocked = true,
                trackingState = "locked",
                activeMistakeCount = 0,
                isMemorizationMode = true,
                reachedPassageEnd = true,
            ),
        )
        assertTrue(
            QuranHifzVerdictPolicy.shouldShowCleanVerdict(
                isListening = false,
                everLocked = true,
                trackingState = "locked",
                activeMistakeCount = 0,
                isMemorizationMode = false,
                reachedPassageEnd = false,
            ),
        )

        // [P2-4] Eastern Arabic digits ٠–٩ & case-insensitive "SURAH " prefix in parseHifzPassageArg
        assertEquals(TilawaPassage(36, 1, 5), QuranWordSpanMapper.parseHifzPassageArg("٣٦:١-٥"))
        assertEquals(TilawaPassage(36, 1, 5), QuranWordSpanMapper.parseHifzPassageArg("يس ١-٥"))
        assertEquals(TilawaPassage(112, 1, 4), QuranWordSpanMapper.parseHifzPassageArg("١١٢"))
        assertEquals(TilawaPassage(36, 1, 5), QuranWordSpanMapper.parseHifzPassageArg("SURAH Ya-Sin 1-5"))
        assertEquals(TilawaPassage(112, 1, 4), QuranWordSpanMapper.parseHifzPassageArg("SURA Al-Ikhlas"))

        // [P2-4] Bilingual localization for all TilawaEngineException codes
        for (code in listOf("PackMissingError", "NativeLoadError", "MicrophoneError", "RangeError", "SessionEndedError", "TilawaRuntimeError")) {
            val ex = com.harmony.qwen4.quran.TilawaEngineException(code, "raw $code")
            val ar = QuranHifzErrorFormatter.format(ex, isArabic = true)
            val en = QuranHifzErrorFormatter.format(ex, isArabic = false)
            assertTrue("Arabic message for $code must be localized Arabic: $ar", ar.any { it in '\u0600'..'\u06FF' })
            assertFalse("Arabic message for $code must not leak raw exception code: $ar", ar.contains(code))
            assertTrue("English message for $code must be non-blank", en.isNotBlank())
        }

        // [P1-5, P1-8, P2-1, P2-4] Native & runtime safety invariants
        val jniC = File(repoRoot, "app/src/main/cpp/tilawa/tilawa_jni.c").readText(Charsets.UTF_8)
        assertTrue("tilawa_jni.c must use pthread_once for fb_init()", jniC.contains("pthread_once(&fb_once, fb_init_once)"))
        assertTrue("tilawa_jni.c must validate host_call argc >= 1", jniC.contains("if (argc < 1)"))
        assertTrue("tilawa_jni.c must check calloc/JS_NewRuntime OOM", jniC.contains("if (!b->rt)"))

        val bundleJs = File(repoRoot, "app/src/main/assets/${TilawaRecitationEngine.ASSET_BUNDLE_PATH}").readText(Charsets.UTF_8)
        assertTrue(
            "RunningCmvnBuffer must cap retained frames",
            bundleJs.contains("RUNNING_CMVN_WINDOW_FRAMES") || bundleJs.contains("RUNNING_CMVN_MAX_RETAINED_FRAMES"),
        )

        val engineSrc = File(repoRoot, "app/src/main/java/com/harmony/qwen4/quran/TilawaRecitationEngine.kt").readText(Charsets.UTF_8)
        assertTrue("dispose() must use AtomicBoolean", engineSrc.contains("AtomicBoolean(false)"))
        assertTrue("TilawaForegroundMic.halt() must stop AudioRecord", engineSrc.contains("runCatching { record.stop() }"))
        assertTrue("TilawaForegroundMic must manage AudioFocus", engineSrc.contains("AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE"))
    }

    private fun findRepoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "app/build.gradle.kts").isFile) return dir
            dir = dir.parentFile
        }
        return File(".").absoluteFile
    }
}
