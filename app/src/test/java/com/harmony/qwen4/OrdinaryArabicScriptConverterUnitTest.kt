// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.ocr.OcrScriptPolicy
import com.harmony.qwen4.ocr.OrdinaryArabicScriptConverter
import com.harmony.qwen4.ocr.QuranMushafPipeline
import com.harmony.qwen4.ocr.QuranTajweedAnnotationResult
import com.harmony.qwen4.ocr.QuranTajweedEndpointClient
import com.harmony.qwen4.ocr.QuranVerifyEndpointClient
import com.harmony.qwen4.ocr.QuranVerifyResult
import com.harmony.qwen4.ocr.QuranVerifyStatus
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive JVM unit test suite for Track 4.2-1B [OrdinaryArabicScriptConverter] (`H2` spec)
 * and `#204-3` Sacred Quran Mushaf OCR fail-safe isolation & SHA-256 / warm-handle verification.
 */
class OrdinaryArabicScriptConverterUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // 1. Upstream nuqta-ocr#6 12 Golden Cases (Mushaf -> Ordinary Imla'i)
    // =========================================================================

    @Test
    fun convertsAllTwelveMushafGoldenCasesToOrdinaryArabicSpelling() {
        fun stripDiacriticsForBaseCheck(s: String): String =
            s.replace(Regex("[\\u064B-\\u065F\\u0670\\u0640\\u06D6-\\u06ED]"), "")

        // 1:2 Al-Fatihah: ٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَٰلَمِينَ -> الحمد لله رب العالمين
        val fatiha = OrdinaryArabicScriptConverter.toOrdinaryScript("ٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَٰلَمِينَ")
        assertEquals("الحمد لله رب العالمين", stripDiacriticsForBaseCheck(fatiha))

        // 2:3: ٱلَّذِينَ يُؤْمِنُونَ بِٱلْغَيْبِ وَيُقِيمُونَ ٱلصَّلَوٰةَ -> الذين يؤمنون بالغيب ويقيمون الصلاة
        val baqarah3 = OrdinaryArabicScriptConverter.toOrdinaryScript(
            "ٱلَّذِينَ يُؤْمِنُونَ بِٱلْغَيْبِ وَيُقِيمُونَ ٱلصَّلَوٰةَ",
        )
        assertEquals("الذين يؤمنون بالغيب ويقيمون الصلاة", stripDiacriticsForBaseCheck(baqarah3))

        // 2:4: وَٱلَّذِينَ يُؤْمِنُونَ بِمَآ أُنزِلَ إِلَيْكَ -> والذين يؤمنون بما أنزل إليك
        val baqarah4 = OrdinaryArabicScriptConverter.toOrdinaryScript(
            "وَٱلَّذِينَ يُؤْمِنُونَ بِمَآ أُنزِلَ إِلَيْكَ",
        )
        assertEquals("والذين يؤمنون بما أنزل إليك", stripDiacriticsForBaseCheck(baqarah4))

        // 2:124: إِبْرَٰهِۦمَ -> إبراهيم
        val ibrahim = OrdinaryArabicScriptConverter.toOrdinaryScript("وَإِذِ ٱبْتَلَىٰٓ إِبْرَٰهِۦمَ رَبُّهُۥ")
        assertEquals("وإذ ابتلى إبراهيم ربه", stripDiacriticsForBaseCheck(ibrahim))

        // 2:189: يَسْـَٔلُونَكَ -> يسألونك
        val yasalun = OrdinaryArabicScriptConverter.toOrdinaryScript("يَسْـَٔلُونَكَ عَنِ ٱلْأَهِلَّةِ")
        assertEquals("يسألونك عن الأهلة", stripDiacriticsForBaseCheck(yasalun))

        // 6:46: أَرَءَيْتُمْ -> أرأيتم
        val araaytum = OrdinaryArabicScriptConverter.toOrdinaryScript("قُلْ أَرَءَيْتُمْ إِنْ أَخَذَ ٱللَّهُ")
        assertEquals("قل أرأيتم إن أخذ الله", stripDiacriticsForBaseCheck(araaytum))

        // 2:21: يَٰٓأَيُّهَا ٱلنَّاسُ -> يا أيها الناس (vocative word split!)
        val yaAyyuha = OrdinaryArabicScriptConverter.toOrdinaryScript("يَٰٓأَيُّهَا ٱلنَّاسُ ٱعْبُدُوا۟ رَبَّكُمُ")
        assertEquals("يا أيها الناس اعبدوا ربكم", stripDiacriticsForBaseCheck(yaAyyuha))

        // 2:40: يَٰبَنِىٓ إِسْرَٰٓءِيلَ -> يا بني إسرائيل
        val israel = OrdinaryArabicScriptConverter.toOrdinaryScript("يَٰبَنِىٓ إِسْرَٰٓءِيلَ")
        assertEquals("يا بني إسرائيل", stripDiacriticsForBaseCheck(israel))

        // 2:61: ٱلنَّبِيِّۦنَ -> النبيين
        val nabiyyin = OrdinaryArabicScriptConverter.toOrdinaryScript("وَيَقْتُلُونَ ٱلنَّبِيِّۦنَ")
        assertEquals("ويقتلون النبيين", stripDiacriticsForBaseCheck(nabiyyin))

        // 2:2 KFGQPC: ذَٰلِكَ ٱلْكِتَٰبُ لَا رَيْبَۛ فِيهِۛ هُدًى لِّلْمُتَّقِينَ
        val baqarah2 = OrdinaryArabicScriptConverter.toOrdinaryScript(
            "ذَٰلِكَ ٱلْكِتَٰبُ لَا رَيْبَ\u06DB فِيهِ\u06DB هُدًى لِّلْمُتَّقِينَ",
        )
        assertEquals("ذلك الكتاب لا ريب فيه هدى للمتقين", stripDiacriticsForBaseCheck(baqarah2))
        assertTrue("Defective alef in ذَٰلِكَ must NOT become ذالك", !baqarah2.contains("ذالك"))

        // 2:164 KFGQPC (doubled lam in ٱلَّيْلِ + open tanween U+08F0)
        val baqarah164 = OrdinaryArabicScriptConverter.toOrdinaryScript(
            "وَٱخْتِلَٰفِ ٱلَّيْلِ وَٱلنَّهَارِ لَءَايَٰت\u08F2",
        )
        assertEquals("واختلاف الليل والنهار لآيات", stripDiacriticsForBaseCheck(baqarah164))
        assertFalse("Open tanween U+08F2 must be normalized to standard kasratan", baqarah164.contains('\u08F2'))

        // ٱلَّذِينَ ءَامَنُوا۟ -> الذين آمنوا + tatweel-hamza شَيْـًٔا / بِـَٔايَٰتِ + الرِّبَوٰا۟ / التَّوْرَىٰةَ
        val amanu = OrdinaryArabicScriptConverter.toOrdinaryScript(
            "ٱلَّذِينَ ءَامَنُوا۟ شَيْـًٔا بِـَٔايَٰتِ ٱلرِّبَوٰا۟ ٱلتَّوْرَىٰةَ",
        )
        assertEquals("الذين آمنوا شيئا بآيات الربا التوراة", stripDiacriticsForBaseCheck(amanu))
    }

    // =========================================================================
    // 2. All Five Rule-1 H2 Bug-Fix Regressions
    // =========================================================================

    @Test
    fun bug1NeverCorruptsDivineNameAllahOrAilahIntoExtraAlef() {
        val cases = listOf(
            "بِسْمِ ٱللَّـٰهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ",
            "بِسْمِ ٱللَّٰهِ",
            "لِلَّٰهِ",
            "بِٱللَّٰهِ",
            "وَٱللَّٰهُ",
            "ٱللَّٰهُمَّ",
            "قال اللّٰه تعالى في كتابه: ٱلْحَمْدُ لِلَّهِ",
        )
        for (input in cases) {
            val out = OrdinaryArabicScriptConverter.toOrdinaryScript(input)
            assertFalse("Divine Name MUST NEVER become اللَّاه ($input -> $out)", out.contains("لاه"))
            assertFalse("Divine Name MUST NEVER become اللّاه ($input -> $out)", out.contains("لّاه"))
            assertFalse("Divine Name MUST NEVER become اللَّاه ($input -> $out)", out.contains("لَّاه"))
            assertFalse("Divine Name MUST NEVER become اللَاه ($input -> $out)", out.contains("لَاه"))
        }

        // أَءِلَٰهٌ -> أَئِلَٰهٌ (NEVER أَئِلَاهٌ!)
        val ailah = OrdinaryArabicScriptConverter.toOrdinaryScript("أَءِلَٰهٌ مَّعَ ٱللَّهِ")
        assertFalse("أَءِلَٰهٌ must NEVER become أَئِلَاهٌ ($ailah)", ailah.contains("لاه"))
        assertFalse("أَءِلَٰهٌ must NEVER become أَئِلَاهٌ ($ailah)", ailah.contains("لَاه"))
        assertTrue("أَءِلَٰهٌ should seat hamza on yeh (أَئِلَٰهٌ), got: $ailah", ailah.contains("أَئِلَٰهٌ"))
    }

    @Test
    fun bug2PreservesGenuineMsaMaddahWordsOnMixedPages() {
        // Real Tashkeela line 312 + Tanzil Simple 10:87/60:4 + curated MSA pause/shadda probes
        val mixedPage = "ٱ الْآمَّةَ الآنْ قُرْآنْ تَآلُّفٌ مُفَاجَآتْ تَبَوَّآ بُرَآءُ"
        val out = OrdinaryArabicScriptConverter.toOrdinaryScript(mixedPage)
        assertTrue("الْآمَّةَ must stay verbatim, got: $out", out.contains("الْآمَّةَ"))
        assertTrue("الآنْ must stay verbatim, got: $out", out.contains("الآنْ"))
        assertTrue("قُرْآنْ must stay verbatim, got: $out", out.contains("قُرْآنْ"))
        assertTrue("تَآلُّفٌ must stay verbatim, got: $out", out.contains("تَآلُّفٌ"))
        assertTrue("مُفَاجَآتْ must stay verbatim, got: $out", out.contains("مُفَاجَآتْ"))
        assertTrue("تَبَوَّآ must stay verbatim, got: $out", out.contains("تَبَوَّآ"))
        assertTrue("بُرَآءُ must stay verbatim, got: $out", out.contains("بُرَآءُ"))
    }

    @Test
    fun bug3PreservesTanweenAfterAlefMaqsuraOnMixedPagesWhileFixingConsonantalDotlessYeh() {
        val mixed = "ٱ هُدىً وَفَتىً وَقُرىً وَمَعْنىً وَمُسْتَشْفىً فِى شَىْء ٱلْحَىَّ"
        val out = OrdinaryArabicScriptConverter.toOrdinaryScript(mixed)
        assertTrue("هُدىً must NOT become هُديً, got: $out", out.contains("هُدىً"))
        assertTrue("فَتىً must stay verbatim, got: $out", out.contains("فَتىً"))
        assertTrue("قُرىً must stay verbatim, got: $out", out.contains("قُرىً"))
        assertTrue("مَعْنىً must stay verbatim, got: $out", out.contains("مَعْنىً"))
        assertTrue("مُسْتَشْفىً must stay verbatim, got: $out", out.contains("مُسْتَشْفىً"))
        assertTrue("فِى must convert to فِي, got: $out", out.contains("فِي"))
        assertTrue("شَىْء must convert to شَيْء, got: $out", out.contains("شَيْء"))
        assertTrue("ٱلْحَىَّ must convert to الْحَيَّ, got: $out", out.contains("الْحَيَّ"))
    }

    @Test
    fun bug4PreservesMuqattaatTahaAndYasinWithoutVocativeSplit() {
        val out = OrdinaryArabicScriptConverter.toOrdinaryScript("ٱ طٰهٰ يَٰسٓ")
        assertEquals("ا طه يس", out)
    }

    @Test
    fun bug5ZeroUnintendedNfcMutationOnPlainPagesAndUntouchedMixedTokens() {
        // Plain Arabic with shadda-before-fatha (\u0651\u064E): fast-path returns exact reference!
        val plain = "مُحَم\u0651\u064Eدٌ رَسُولٌ كَرِيمٌ"
        assertEquals(plain, OrdinaryArabicScriptConverter.toOrdinaryScript(plain))

        // Mixed page: untouched non-Uthmani token keeps its exact combining mark order (\u0651\u064E)
        val mixed = "ٱلْكِتَٰبُ مُحَم\u0651\u064Eدٌ"
        val out = OrdinaryArabicScriptConverter.toOrdinaryScript(mixed)
        assertTrue(
            "Untouched mixed-page token must retain exact Unicode combining order, got: $out",
            out.contains("مُحَم\u0651\u064Eدٌ"),
        )
    }

    // =========================================================================
    // 3. Sacred Quran Fail-Safe Isolation & #204-3 SHA-256 / Warm-Handle / Cancel
    // =========================================================================

    @Test
    fun sacredQuranPolicyStructurallyRefusesConversionEvenWhenRequested() {
        val ayatAlKursi =
            "ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ ۚ لَا تَأْخُذُهُۥ سِنَةٌ وَلَا نَوْمٌ ۖ يَـُٔودُهُۥ"

        assertEquals(
            ayatAlKursi,
            OrdinaryArabicScriptConverter.convertIfPermitted(
                text = ayatAlKursi,
                policy = OcrScriptPolicy.SACRED_QURAN_UTHMANI_VERBATIM,
                isVerifiedSacredQuran = false,
            ),
        )
        assertEquals(
            ayatAlKursi,
            OrdinaryArabicScriptConverter.convertIfPermitted(
                text = ayatAlKursi,
                policy = OcrScriptPolicy.AS_WRITTEN,
                isVerifiedSacredQuran = false,
            ),
        )
        assertEquals(
            "Fail-closed: verified Sacred Quran MUST stay verbatim even under ORDINARY_BOOK_IMLAI",
            ayatAlKursi,
            OrdinaryArabicScriptConverter.convertIfPermitted(
                text = ayatAlKursi,
                policy = OcrScriptPolicy.ORDINARY_BOOK_IMLAI,
                isVerifiedSacredQuran = true,
            ),
        )
    }

    @Test
    fun quranMushafPipelineEnforcesSha256ReusesWarmHandleLocksUthmaniAndPropagatesCancel() = runBlocking {
        val dir = tempFolder.newFolder("mushaf_204_3")
        val nuqtaModel = File(dir, "nuqta_test.q4vlocr").apply {
            writeBytes("Q4VO\u0001\u0000\u0000\u0000valid_pack_bytes".toByteArray(Charsets.US_ASCII))
        }
        val uthmaniText = "ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ ۚ يَـُٔودُهُۥ"
        val openCalls = AtomicInteger(0)
        val fakeBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 0L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String = "{}"
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun destroy(handle: Long) {}
            override fun vlocrOpen(q4vlocrPath: String, numThreads: Int, verifyCrc32: Boolean): Long {
                openCalls.incrementAndGet()
                return 888L
            }
            override fun vlocrRecognizeTiledRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, maxTokens: Int, maxStrips: Int): String =
                JSONObject().put("text", uthmaniText).put("elapsed_ms", 120.0).put("tile_count", 2).toString()
            override fun vlocrClose(handle: Long) {}
        }

        val sharedSession = WaraqaOcrSessionManager(backend = fakeBackend, vlocrIdleTtlMs = 0L)
        // Even if global Uthmani normalization toggle is flipped ON, Sacred Quran Mushaf MUST keep verbatim Uthmani!
        sharedSession.setUthmaniNormalize(true)

        val wrongSha = "0".repeat(64)
        val rejectedRes = QuranMushafPipeline.runThreeStagePipeline(
            vlocrModelPath = nuqtaModel.absolutePath,
            rgbaBytes = ByteArray(10 * 16 * 4),
            width = 10,
            height = 16,
            userPrompt = "اقرأ هذه الآية",
            enginePort = 8080,
            backend = fakeBackend,
            verifyClient = null,
            tajweedClient = QuranTajweedEndpointClient.Unavailable,
            sessionManager = sharedSession,
            expectedSha256 = wrongSha,
        )
        assertFalse("Tampered/mismatched SHA-256 pack MUST fail closed", rejectedRes.triggered)
        assertEquals("Native vlocrOpen must NEVER be called when SHA-256 verification fails", 0, openCalls.get())

        // Valid SHA-256 across 2 scans must reuse ONE warm native handle (no duplicate ~1.01 GiB mapping!)
        val okVerify = object : QuranVerifyEndpointClient {
            override suspend fun verifyText(text: String, port: Int, apiKey: String, expectedRef: String?): QuranVerifyResult =
                QuranVerifyResult(status = QuranVerifyStatus.EXACT_MATCH, canonicalUthmani = text, surah = 2, ayahStart = 255, ayahEnd = 255)
            override suspend fun lookupAyah(ref: String?, surah: Int?, ayah: Int?, ayahEnd: Int?, query: String?, port: Int, apiKey: String) =
                com.harmony.qwen4.ocr.QuranLookupResult(ok = false)
        }
        val okTajweed = object : QuranTajweedEndpointClient {
            override suspend fun annotateUthmani(uthmaniText: String, port: Int, apiKey: String, maxBytes: Int) =
                QuranTajweedAnnotationResult(ok = true, contextBlock = "<quran_tajweed_analysis>{}</quran_tajweed_analysis>")
        }

        val scan1 = QuranMushafPipeline.runThreeStagePipeline(
            vlocrModelPath = nuqtaModel.absolutePath,
            rgbaBytes = ByteArray(10 * 16 * 4),
            width = 10,
            height = 16,
            userPrompt = "تجويد",
            enginePort = 8080,
            backend = fakeBackend,
            verifyClient = okVerify,
            tajweedClient = okTajweed,
            sessionManager = sharedSession,
        )
        val scan2 = QuranMushafPipeline.runThreeStagePipeline(
            vlocrModelPath = nuqtaModel.absolutePath,
            rgbaBytes = ByteArray(10 * 16 * 4),
            width = 10,
            height = 16,
            userPrompt = "تجويد",
            enginePort = 8080,
            backend = fakeBackend,
            verifyClient = okVerify,
            tajweedClient = okTajweed,
            sessionManager = sharedSession,
        )
        assertTrue(scan1.triggered)
        assertTrue(scan2.triggered)
        assertEquals("Exact Uthmani must stay 100% verbatim even with global toggle ON", uthmaniText, scan1.rawOcrText)
        assertEquals("Warm Q4VLOCR handle must be opened ONCE across repeated Mushaf scans", 1, openCalls.get())

        // CancellationException inside Stage 1.5 verifyClient MUST propagate (never swallowed!)
        var caughtCancel = false
        try {
            QuranMushafPipeline.runThreeStagePipeline(
                vlocrModelPath = nuqtaModel.absolutePath,
                rgbaBytes = ByteArray(10 * 16 * 4),
                width = 10,
                height = 16,
                userPrompt = "تجويد",
                enginePort = 8080,
                backend = fakeBackend,
                verifyClient = object : QuranVerifyEndpointClient {
                    override suspend fun verifyText(text: String, port: Int, apiKey: String, expectedRef: String?): QuranVerifyResult {
                        throw CancellationException("user cancelled")
                    }
                    override suspend fun lookupAyah(ref: String?, surah: Int?, ayah: Int?, ayahEnd: Int?, query: String?, port: Int, apiKey: String) =
                        com.harmony.qwen4.ocr.QuranLookupResult(ok = false)
                },
                tajweedClient = okTajweed,
                sessionManager = sharedSession,
            )
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException in verifyClient MUST propagate cleanly", caughtCancel)
        sharedSession.close()
    }
}
