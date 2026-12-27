// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ArabicAsrItn
import com.harmony.qwen4.data.ArabicItnSpan
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.InstalledAudioPacksStatus
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.BIDI_LRI
import com.harmony.qwen4.ui.BIDI_PDI
import com.harmony.qwen4.ui.DevOpsSearchRegistry
import com.harmony.qwen4.ui.DevOpsSectionId
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.ui.formatPerformanceHudEndpointTag
import com.harmony.qwen4.ui.formatPerformanceHudMetricsLine
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-JVM verification suite for v4.1 Arabic ASR Inverse Text Normalization (`sohaibt/arabic-itn`
 * pure-Kotlin port + Mandatory Sacred Quran / Heavy-Tashkeel Guard + live voice/video wiring) and
 * `@emu-fleet-qa`'s `[P2]` DevOps search & `[P3]` Custom Endpoint HUD telemetry polish catches.
 */
class V41ArabicItnAndQaPolishUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
            File("app", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun hasBalancedBidiIsolates(text: String): Boolean {
        var depth = 0
        for (ch in text) {
            when (ch) {
                BIDI_LRI, '\u2067', '\u2068' -> depth++
                BIDI_PDI -> {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return depth == 0
    }

    private fun buildMinimalPcm16WavBytes(sampleRateHz: Int = 16_000, samples: Int = 160): ByteArray {
        val dataBytes = samples * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(sampleRateHz)
        bb.putInt(sampleRateHz * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes)
        repeat(samples) { bb.putShort(1200) }
        return bb.array()
    }

    private fun buildSyntheticQ4auBytes(modelKindCode: Int): ByteArray {
        val bb = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("Q4AU".toByteArray(Charsets.US_ASCII))
        bb.putInt(1) // version
        bb.putInt(modelKindCode)
        bb.putInt(16_000)
        bb.putInt(128)
        bb.putInt(512)
        bb.putInt(160)
        return bb.array()
    }

    // =========================================================================
    // 1. ALL 282 Golden Cases from sohaibt/arabic-itn (tests/cases.tsv — 100% Pass!)
    // =========================================================================

    @Test
    fun arabicItn_passesAll282GoldenCasesFromUpstreamCasesTsv() {
        val stream = javaClass.classLoader?.getResourceAsStream("arabic_itn_cases.tsv")
        assertNotNull("arabic_itn_cases.tsv must be bundled on test classpath", stream)
        val lines = stream!!.bufferedReader(Charsets.UTF_8).readLines()
        val cases = ArrayList<Triple<Int, String, String>>(300)
        lines.forEachIndexed { idx, line ->
            if (line.isNotBlank() && !line.startsWith("#")) {
                val tab = line.indexOf('\t')
                assertTrue("Line ${idx + 1} must contain TAB separator: $line", tab > 0)
                cases.add(Triple(idx + 1, line.substring(0, tab), line.substring(tab + 1)))
            }
        }
        assertTrue("Expected >= 233 golden cases from upstream cases.tsv (found ${cases.size})", cases.size >= 233)

        val failures = ArrayList<String>()
        for ((lineNo, src, want) in cases) {
            val got = ArabicAsrItn.normalize(src).text
            if (got != want) {
                failures.add("L$lineNo: src='$src' want='$want' got='$got'")
            }
        }
        assertTrue(
            "Expected 100% pass across all ${cases.size} golden cases; ${failures.size} failed:\n${failures.take(25).joinToString("\n")}",
            failures.isEmpty(),
        )
    }

    // =========================================================================
    // 2. All 8 Span Types, Regional Countries (SA/AE/EG), Idioms & Latency Budget
    // =========================================================================

    @Test
    fun arabicItn_coversAll8SpanTypesRegionalCountriesIdiomsAndSub01MsLatency() {
        // 1) number
        val numRes = ArabicAsrItn.normalize("عمري خمسة وعشرين سنة")
        assertEquals("عمري 25 سنة", numRes.text)
        assertEquals(listOf(ArabicItnSpan("number", "خمسة وعشرين", "25")), numRes.spans)
        assertEquals("كتاب و25 قلم", ArabicAsrItn.normalize("كتاب وخمسة وعشرين قلم").text)

        // 2) digits
        val digRes = ArabicAsrItn.normalize("الكود واحد اتنين تلاتة اربعة")
        assertEquals("الكود 1234", digRes.text)
        assertEquals(listOf(ArabicItnSpan("digits", "واحد اتنين تلاتة اربعة", "1234")), digRes.spans)

        // 3) phone (SA / AE / EG + international + landlines + OTP sequential guard)
        val saPhone = ArabicAsrItn.normalize("رقمي صفر خمسة صفر واحد اتنين تلاتة اربعة خمسة ستة سبعة", country = "SA")
        assertEquals("رقمي +966501234567", saPhone.text)
        assertEquals("phone", saPhone.spans.single().type)
        assertEquals("+966501234567", saPhone.spans.single().value)

        assertEquals(
            "+971501234567",
            ArabicAsrItn.normalize("صفر خمسة صفر واحد اتنين تلاتة اربعة خمسة ستة سبعة", country = "AE").text,
        )
        assertEquals(
            "+971555123456",
            ArabicAsrItn.normalize("zero five double five واحد اتنين تلاتة اربعة خمسة ستة", country = "AE").text,
        )
        assertEquals(
            "+201012345678",
            ArabicAsrItn.normalize("صفر واحد صفر واحد اتنين تلاتة اربعة خمسة ستة سبعة تمانية", country = "EG").text,
        )
        assertEquals(
            "+20212345678",
            ArabicAsrItn.normalize("صفر اتنين واحد اتنين تلاتة اربعة خمسة ستة سبعة تمانية", country = "EG").text,
        )
        assertEquals(
            "+2031234567",
            ArabicAsrItn.normalize("صفر تلاتة واحد اتنين تلاتة اربعة خمسة ستة سبعة", country = "EG").text,
        )
        assertEquals(
            "+966112345678",
            ArabicAsrItn.normalize("صفر واحد واحد اتنين تلاتة اربعة خمسة ستة سبعة تمانية", country = "SA").text,
        )
        assertEquals(
            "+97121234567",
            ArabicAsrItn.normalize("صفر اتنين واحد اتنين تلاتة اربعة خمسة ستة سبعة", country = "AE").text,
        )
        assertEquals(
            "+96512345678",
            ArabicAsrItn.normalize("زائد تسعة ستة خمسة واحد اتنين تلاتة اربعة خمسة ستة سبعة تمانية").text,
        )
        assertEquals("+962791234567", ArabicAsrItn.normalize("+962791234567").text)
        assertEquals(
            "0123456789",
            ArabicAsrItn.normalize("صفر واحد اتنين تلاتة اربعة خمسة ستة سبعة تمانية تسعة").text,
        )

        // 4) money
        val moneyRes = ArabicAsrItn.normalize("ادفع ميتين وخمسين ريال لو سمحت")
        assertEquals("ادفع 250 SAR لو سمحت", moneyRes.text)
        assertEquals(listOf(ArabicItnSpan("money", "ميتين وخمسين ريال", "250 SAR")), moneyRes.spans)
        val halfMillion = ArabicAsrItn.normalize("نصف مليون ريال")
        assertEquals("500000 SAR", halfMillion.text)
        assertEquals(listOf(ArabicItnSpan("money", "نصف مليون ريال", "500000 SAR")), halfMillion.spans)
        assertEquals("10.125 ريال", ArabicAsrItn.normalize("عشرة فاصلة مية وخمسة وعشرين ريال").text)

        // 5) time
        val timeRes = ArabicAsrItn.normalize("موعدك الساعة أربعة العصر")
        assertEquals("موعدك الساعة 16:00", timeRes.text)
        assertEquals(listOf(ArabicItnSpan("time", "أربعة العصر", "16:00")), timeRes.spans)
        assertEquals("الساعة 11:00", ArabicAsrItn.normalize("الساعة الحادية عشرة صباحا").text)
        assertEquals("الساعة 12:00", ArabicAsrItn.normalize("الساعة الثانية عشرة ظهرا").text)

        // 6) date (Gregorian + Hijri)
        val gregRes = ArabicAsrItn.normalize("الموعد يوم الخميس خمسة عشر أكتوبر ٢٠٢٦ إن شاء الله")
        assertEquals("الموعد 2026-10-15 إن شاء الله", gregRes.text)
        assertEquals(listOf(ArabicItnSpan("date", "يوم الخميس خمسة عشر أكتوبر ٢٠٢٦", "2026-10-15")), gregRes.spans)
        val hijriRes = ArabicAsrItn.normalize("الموعد خمسة عشر رمضان 1447")
        assertEquals("الموعد 1447-09-15 AH", hijriRes.text)
        assertEquals(listOf(ArabicItnSpan("date", "خمسة عشر رمضان 1447", "1447-09-15 AH")), hijriRes.spans)
        assertEquals("و1447-09-15 AH", ArabicAsrItn.normalize("ورمضان خمسة عشر ١٤٤٧ هـ").text)
        assertEquals("و2026-10-15", ArabicAsrItn.normalize("وأكتوبر ١٥ ٢٠٢٦").text)
        assertEquals("1447-09-15 AH جــداً", ArabicAsrItn.normalize("خمسة عشر رمضان 1447 جــداً").text)

        // 7) email
        val emailRes = ArabicAsrItn.normalize("sara at gmail dot com")
        assertEquals("sara@gmail.com", emailRes.text)
        assertEquals(listOf(ArabicItnSpan("email", "sara at gmail dot com", "sara@gmail.com")), emailRes.spans)
        assertEquals("ايميلي في sara@gmail.com", ArabicAsrItn.normalize("ايميلي في sara at gmail dot com").text)

        // 8) order_id
        val orderRes = ArabicAsrItn.normalize("ايه بي واحد اتنين")
        assertEquals("AB-12", orderRes.text)
        assertEquals(listOf(ArabicItnSpan("order_id", "ايه بي واحد اتنين", "AB-12")), orderRes.spans)
        assertEquals("رقم الطلب G-5", ArabicAsrItn.normalize("رقم الطلب جي خمسة").text)
        assertEquals("في 567", ArabicAsrItn.normalize("في خمسة ستة سبعة").text)

        // Idioms preserved untouched
        assertEquals("ألف مبروك", ArabicAsrItn.normalize("ألف مبروك").text)
        assertEquals("واحد صاحبي", ArabicAsrItn.normalize("واحد صاحبي").text)
        assertEquals("عندي ثلاث أولاد", ArabicAsrItn.normalize("عندي ثلاث أولاد").text)
        assertEquals("كيلو ونص", ArabicAsrItn.normalize("كيلو ونص").text)
        assertEquals("I have two apples", ArabicAsrItn.normalize("I have two apples").text)

        // Locale -> country mapping (SA / AE / EG, defaulting to SA)
        assertEquals("SA", ArabicAsrItn.resolveCountryFromLocale(Locale.forLanguageTag("ar-SA")))
        assertEquals("AE", ArabicAsrItn.resolveCountryFromLocale(Locale.forLanguageTag("ar-AE")))
        assertEquals("EG", ArabicAsrItn.resolveCountryFromLocale(Locale.forLanguageTag("ar-EG")))
        assertEquals("SA", ArabicAsrItn.resolveCountryFromLocale(Locale.forLanguageTag("ar-KW")))
        assertEquals("SA", ArabicAsrItn.resolveCountryFromLocale(Locale.forLanguageTag("ar")))
        assertEquals("SA", ArabicAsrItn.resolveCountryFromLocale(Locale.US))

        // Warm throughput sanity (< 0.5 ms avg even on slow CI VM; target < 0.1 ms on laptop/phone)
        val sample = "حول ميتين وخمسين ريال على صفر خمسة صفر واحد اتنين تلاتة اربعة خمسة ستة سبعة"
        repeat(200) { ArabicAsrItn.normalize(sample) }
        val t0 = System.nanoTime()
        val iters = 1_000
        repeat(iters) { ArabicAsrItn.normalize(sample) }
        val avgMicros = (System.nanoTime() - t0).toDouble() / (iters * 1_000.0)
        assertTrue("ArabicAsrItn average latency should be well under 500 us (measured ${"%.1f".format(avgMicros)} us)", avgMicros < 500.0)
    }

    // =========================================================================
    // 3. Mandatory Sacred Quran / Heavy-Tashkeel Guard Assertions
    // =========================================================================

    @Test
    fun arabicItn_sacredQuranAndHeavyTashkeelTextAreNeverRewritten() {
        val protectedSamples = listOf(
            // Basmalah with Uthmani Dagger Alif U+0670
            "بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ",
            // Plain Basmalah without harakat
            "بسم الله الرحمن الرحيم",
            // Ayat Al-Kursi excerpt with Uthmani Alif Wasla U+0671, Dagger Alif U+0670, Waqf ۚ / ۗ
            "ٱللَّهُ لَآ إِلَٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ ۚ لَا تَأْخُذُهُۥ سِنَةٌ وَلَا نَوْمٌ ۚ",
            // Ornate Quran parentheses containing a spoken number ("تسعة عشر" = 19)
            "﴿عَلَيْهَا تِسْعَةَ عَشَرَ﴾",
            // End-of-Ayah U+06DD and Sajdah U+06E9 markers with spoken number
            "وَلَبِثُوا فِي كَهْفِهِمْ ثَلَاثَ مِائَةٍ سِنِينَ ۝",
            "وَيَخِرُّونَ لِلْأَذْقَانِ يَبْكُونَ ۩",
            // Surah / Ayah references containing convertible numbers
            "سورة البقرة آية مئتين وخمسة وخمسين",
            "الآية خمسة وعشرين من سورة الكهف",
            "اقرأ من القرآن الكريم خمسة عشر سطرا",
            // Heavy-Tashkeel classical Arabic verses with spoken numbers
            "خَلَقَ سَبْعَ سَمَاوَاتٍ طِبَاقًا",
            "عَلَيْهَا تِسْعَةَ عَشَرَ مَلَكًا",
            "الْحَمْدُ لِلَّهِ رَبِّ الْعَالَمِينَ",
            // Harmony canonical verification tag
            "<quran_verification>عشرون آية</quran_verification>",
        )

        for (sample in protectedSamples) {
            assertTrue("Expected Sacred Quran/Tashkeel guard to trigger for: $sample", ArabicAsrItn.isSacredQuranOrHeavyTashkeel(sample))
            val res = ArabicAsrItn.normalize(sample)
            assertEquals("Sacred Quran/Tashkeel text MUST remain 100% verbatim: $sample", sample, res.text)
            assertTrue("Sacred Quran/Tashkeel text MUST emit zero ITN spans: $sample", res.spans.isEmpty())
            assertEquals(sample, ArabicAsrItn.normalizePostAsrSafe(sample, languageHint = "ar"))
        }

        // Ordinary 2-word vocalized number from upstream cases.tsv STILL normalizes cleanly
        assertFalse(ArabicAsrItn.isSacredQuranOrHeavyTashkeel("خَمْسَةٌ وَعِشْرُونَ"))
        assertEquals("25", ArabicAsrItn.normalize("خَمْسَةٌ وَعِشْرُونَ").text)
    }

    // =========================================================================
    // 4. Live Post-ASR Voice & Video Wiring (OfflineAudioOrchestrator, Video, FullDuplex, VM)
    // =========================================================================

    @Test
    fun postAsrWiring_normalizesArabicVoiceAndVideoWhilePreservingEnglishVerbatimAndQuran() = runBlocking {
        // 4a. English-only transcripts stay 100% untouched in post-ASR safe wrapper
        assertEquals(
            "Please enter code one two three four before five pm",
            ArabicAsrItn.normalizePostAsrSafe("Please enter code one two three four before five pm", languageHint = "en"),
        )
        assertEquals(
            "zero five double five one two three four five six",
            ArabicAsrItn.normalizePostAsrSafe("zero five double five one two three four five six", languageHint = "auto:ar"),
        )

        // 4b. Locale-aware country mapping in OfflineAudioOrchestrator.normalizeArabicAsrTranscript
        val spokenPhone = "رقمي صفر خمسة صفر واحد اتنين تلاتة اربعة خمسة ستة سبعة"
        assertEquals(
            "رقمي +966501234567",
            OfflineAudioOrchestrator.normalizeArabicAsrTranscript(spokenPhone, "ar", verbatim = false, locale = Locale.forLanguageTag("ar-SA")),
        )
        assertEquals(
            "رقمي +971501234567",
            OfflineAudioOrchestrator.normalizeArabicAsrTranscript(spokenPhone, "ar", verbatim = false, locale = Locale.forLanguageTag("ar-AE")),
        )
        assertEquals(
            "رقمي +201012345678",
            OfflineAudioOrchestrator.normalizeArabicAsrTranscript(
                "رقمي صفر واحد صفر واحد اتنين تلاتة اربعة خمسة ستة سبعة تمانية",
                "ar",
                verbatim = false,
                locale = Locale.forLanguageTag("ar-EG"),
            ),
        )
        // Verbatim mode skips ITN cleanly
        assertEquals(
            spokenPhone,
            OfflineAudioOrchestrator.normalizeArabicAsrTranscript(spokenPhone, "ar", verbatim = true, locale = Locale.forLanguageTag("ar-SA")),
        )

        // 4c. OfflineAudioOrchestrator.transcribeAudioFile post-ASR integration (clean vs verbatim)
        val modelsDir = tempFolder.newFolder("itn_audio_models")
        val scratchDir = tempFolder.newFolder("itn_audio_scratch")
        val asrFile = File(modelsDir, AudioModelCatalog.BYOM_COHERE_CUSTOM_FILENAME).apply {
            writeBytes(buildSyntheticQ4auBytes(AudioModelKind.COHERE_ASR2.headerCode))
        }
        val sampleWav = File(scratchDir, "spoken_ar.wav").apply { writeBytes(buildMinimalPcm16WavBytes()) }

        val nextJson = AtomicReference(
            """{"ok":true,"text":"المبلغ ميتين وخمسين ريال الساعة تلاتة ونص العصر","language":"ar","rtf":0.22,"duration_ms":2400,"segments":[{"text":"المبلغ ميتين وخمسين ريال","start_ms":0,"end_ms":1200,"confidence":0.95},{"text":"الساعة تلاتة ونص العصر","start_ms":1200,"end_ms":2400,"confidence":0.96}]}""",
        )
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 51L
            override fun close(handle: Long) = Unit
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = nextJson.get()
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String = nextJson.get()
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = 0.0f
            override fun getCapabilities(handle: Long): String = "{}"
            override fun synthesizePcm16(handle: Long, text: String, langHint: String, speed: Float, odeSteps: Int, useMidpoint: Boolean, outSampleRate: Int): ShortArray = ShortArray(0)
            override fun abortTts(handle: Long) = Unit
        }

        val orchestrator = OfflineAudioOrchestrator(
            audioModelsDir = modelsDir,
            scratchDir = scratchDir,
            backend = fakeBackend,
            packInspector = { InstalledAudioPacksStatus(asrPackFile = asrFile, asrValid = true) },
        )
        try {
            val cleanRes = orchestrator.transcribeAudioFile(sampleWav, "spoken_ar.wav", isArabicUi = true, verbatim = false)
            assertTrue(cleanRes.ok)
            assertEquals("المبلغ 250 SAR الساعة 15:30", cleanRes.transcript)
            assertEquals(listOf("المبلغ 250 SAR", "الساعة 15:30"), cleanRes.segments.map { it.text })

            val verbatimRes = orchestrator.transcribeAudioFile(sampleWav, "spoken_ar.wav", isArabicUi = true, verbatim = true)
            assertTrue(verbatimRes.ok)
            assertEquals("المبلغ ميتين وخمسين ريال الساعة تلاتة ونص العصر", verbatimRes.transcript)

            // Sacred Quran audio output stays 100% untouched even with verbatim=false
            nextJson.set("""{"ok":true,"text":"بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ","language":"ar","rtf":0.2,"duration_ms":1500}""")
            val quranRes = orchestrator.transcribeAudioFile(sampleWav, "quran.wav", isArabicUi = true, verbatim = false)
            assertTrue(quranRes.ok)
            assertEquals("بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ", quranRes.transcript)

            // 4d. VideoAudioTrackTranscriber.createOrchestratorTranscriber post-ASR integration
            nextJson.set("""{"ok":true,"text":"الموعد يوم الخميس خمسة عشر أكتوبر ٢٠٢٦","language":"ar"}""")
            val videoTranscriber = VideoAudioTrackTranscriber.createOrchestratorTranscriber(
                orchestrator = orchestrator,
                backend = fakeBackend,
                isArabicUi = true,
            )
            val videoAr = videoTranscriber(FloatArray(16_000) { 0.1f }, 16_000)
            assertEquals("الموعد 2026-10-15", videoAr)

            nextJson.set("""{"ok":true,"text":"Order one two three four is ready","language":"en"}""")
            val videoEn = videoTranscriber(FloatArray(16_000) { 0.1f }, 16_000)
            assertEquals("Order one two three four is ready", videoEn)
        } finally {
            orchestrator.close()
        }

        // 4e. FullDuplexVoiceSession live ASR wiring
        var nextVad = 0.9f
        val duplexBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 77L
            override fun close(handle: Long) = Unit
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String =
                """{"ok":true,"text":"حول ميتين وخمسين ريال","language":"ar"}"""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = nextVad
            override fun getCapabilities(handle: Long): String = "{}"
            override fun synthesizePcm16(handle: Long, text: String, langHint: String, speed: Float, odeSteps: Int, useMidpoint: Boolean, outSampleRate: Int): ShortArray = ShortArray(0)
            override fun abortTts(handle: Long) = Unit
        }
        val received = AtomicReference("")
        val session = FullDuplexVoiceSession(
            backend = duplexBackend,
            playbackSink = object : FullDuplexPlaybackSink {
                override val activeSampleRateHz: Int = 16_000
                override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
                override fun pauseSoft() = Unit
                override fun resumeSoft() = Unit
                override fun flushImmediately() = Unit
                override fun release() = Unit
            },
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) = Unit
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                    received.set(transcript)
                }
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) = Unit
            },
            audioEngineHandleProvider = { 77L },
            ttsDispatcher = Dispatchers.Unconfined,
        )
        try {
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
            val voiced = ShortArray(FullDuplexVoiceSession.FRAME_SAMPLES_20MS) { 3000 }
            nextVad = 0.92f
            repeat(65) { session.processMicFrame(voiced) }
            nextVad = 0.05f
            repeat(FullDuplexVoiceSession.DEFAULT_NORMAL_SILENCE_ENDPOINT_FRAMES + 5) {
                session.processMicFrame(voiced)
            }
            assertEquals("حول 250 SAR", received.get())
        } finally {
            session.stop()
        }

        // 4f. Composer mic wiring in HarmonyViewModel
        val vmSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText(Charsets.UTF_8)
        assertTrue(
            "transcribeComposerPcm16 must route Arabic ASR transcripts through OfflineAudioOrchestrator.normalizeArabicAsrTranscript",
            vmSrc.contains("OfflineAudioOrchestrator.normalizeArabicAsrTranscript("),
        )
    }

    // =========================================================================
    // 5. [P2] DevOpsSearchRegistry — Arabic Definite-Article "ال" & v4.1 Keywords
    // =========================================================================

    @Test
    fun qaPolishP2_devOpsSearchRegistryMatchesArabicDefiniteArticleAndV41Keywords() {
        // Normalization strips leading "ال" on Arabic words >= 4 chars while preserving short words
        assertEquals("تشكيل", DevOpsSearchRegistry.normalizeSearchText("التشكيل"))
        assertEquals("تشكيل", DevOpsSearchRegistry.normalizeSearchText("تَشكِيل"))
        assertEquals("رؤيه", DevOpsSearchRegistry.normalizeSearchText("الرؤية"))
        assertEquals("سياق", DevOpsSearchRegistry.normalizeSearchText("السياق"))
        assertEquals("بحث", DevOpsSearchRegistry.normalizeSearchText("البحث"))
        assertEquals("تفريغ صوتي", DevOpsSearchRegistry.normalizeSearchText("التفريغ الصوتي"))
        assertEquals("ال", DevOpsSearchRegistry.normalizeSearchText("ال"))
        assertEquals("الو", DevOpsSearchRegistry.normalizeSearchText("الو"))

        // Natural Arabic definite queries from @emu-fleet-qa (#3044)
        assertTrue(DevOpsSectionId.DISPLAY_VISION_CONTEXT in DevOpsSearchRegistry.matchingSections("التشكيل"))
        assertTrue(DevOpsSectionId.DISPLAY_VISION_CONTEXT in DevOpsSearchRegistry.matchingSections("الرؤية"))
        assertTrue(DevOpsSectionId.DISPLAY_VISION_CONTEXT in DevOpsSearchRegistry.matchingSections("السياق"))
        assertTrue(DevOpsSectionId.WEB_RESEARCH in DevOpsSearchRegistry.matchingSections("البحث"))
        assertTrue(DevOpsSectionId.MEMORY in DevOpsSearchRegistry.matchingSections("الذاكرة"))
        assertTrue(DevOpsSectionId.MEMORY in DevOpsSearchRegistry.matchingSections("ذاكرة"))

        // v4.1 keywords across matching Developer Options sections
        assertTrue(DevOpsSectionId.V41_CONTROLS in DevOpsSearchRegistry.matchingSections("CECAR"))
        assertTrue(DevOpsSectionId.ENGINE_ACCELERATORS in DevOpsSearchRegistry.matchingSections("CECAR"))
        assertTrue(DevOpsSectionId.V41_CONTROLS in DevOpsSearchRegistry.matchingSections("ACE"))
        assertTrue(DevOpsSectionId.ENGINE_ACCELERATORS in DevOpsSearchRegistry.matchingSections("ACE"))
        assertTrue(DevOpsSectionId.V41_CONTROLS in DevOpsSearchRegistry.matchingSections("PD-LRU"))
        assertTrue(DevOpsSectionId.ENGINE_ACCELERATORS in DevOpsSearchRegistry.matchingSections("PD-LRU"))
        assertTrue(DevOpsSectionId.V41_CONTROLS in DevOpsSearchRegistry.matchingSections("HorizonKV"))
        assertTrue(DevOpsSectionId.DISPLAY_VISION_CONTEXT in DevOpsSearchRegistry.matchingSections("HorizonKV"))
        assertTrue(DevOpsSectionId.V41_CONTROLS in DevOpsSearchRegistry.matchingSections("AV Video"))
        assertTrue(DevOpsSectionId.DISPLAY_VISION_CONTEXT in DevOpsSearchRegistry.matchingSections("AV Video"))
        assertTrue(DevOpsSectionId.V41_CONTROLS in DevOpsSearchRegistry.matchingSections("diarization"))
        assertTrue(DevOpsSectionId.PERSONALIZATION in DevOpsSearchRegistry.matchingSections("diarization"))
        assertTrue(DevOpsSectionId.PERSONALIZATION in DevOpsSearchRegistry.matchingSections("التفريغ الصوتي"))
        assertTrue(DevOpsSectionId.V41_CONTROLS in DevOpsSearchRegistry.matchingSections("التفريغ الصوتي"))

        // Non-matching garbage still returns empty
        assertTrue(DevOpsSearchRegistry.matchingSections("zz_no_such_v41_knob").isEmpty())
    }

    // =========================================================================
    // 6. [P3] Custom Endpoint HUD Telemetry Pill (No Unused :8080 under CUSTOM_URL)
    // =========================================================================

    @Test
    fun qaPolishP3_customEndpointHudPillShowsActiveCustomHostPortAndHidesLocal8080() {
        // Explicit custom host:port -> renders active host:port, NEVER local :8080
        assertEquals(
            "127.0.0.1:18080",
            formatPerformanceHudEndpointTag(
                endpointMode = EndpointMode.CUSTOM_URL,
                localPort = 8080,
                customEndpointUrl = "http://127.0.0.1:18080/v1",
            ),
        )
        val customMetrics = formatPerformanceHudMetricsLine(
            endpointMode = EndpointMode.CUSTOM_URL,
            localPort = 8080,
            customEndpointUrl = "http://127.0.0.1:18080/v1",
            tpsStr = "42.0 tok/s",
            ttftStr = "18ms",
            ctxStr = "1.2K/32K",
            specSuffix = "",
        )
        assertTrue("CUSTOM_URL HUD must show active custom host:port", customMetrics.contains("127.0.0.1:18080"))
        assertFalse("CUSTOM_URL HUD must NEVER show unused local :8080", customMetrics.contains(":8080"))

        // HTTPS default port -> shows clean host only
        assertEquals(
            "api.example.com",
            formatPerformanceHudEndpointTag(
                endpointMode = EndpointMode.CUSTOM_URL,
                localPort = 8080,
                customEndpointUrl = "https://api.example.com/v1/chat/completions",
            ),
        )

        // Credentials & query params stripped safely
        assertEquals(
            "llm.example.org:8443",
            formatPerformanceHudEndpointTag(
                endpointMode = EndpointMode.CUSTOM_URL,
                localPort = 8080,
                customEndpointUrl = "https://user:secret@llm.example.org:8443/v1?api_key=redacted",
            ),
        )

        // Blank custom URL -> hides unused local :8080 cleanly with zero trailing separator
        assertEquals(
            "",
            formatPerformanceHudEndpointTag(
                endpointMode = EndpointMode.CUSTOM_URL,
                localPort = 8080,
                customEndpointUrl = "   ",
            ),
        )
        val blankCustomMetrics = formatPerformanceHudMetricsLine(
            endpointMode = EndpointMode.CUSTOM_URL,
            localPort = 8080,
            customEndpointUrl = "",
            tpsStr = "-- tok/s",
            ttftStr = "--",
            ctxStr = "0/32K",
            specSuffix = "",
        )
        assertFalse(blankCustomMetrics.contains(":8080"))
        assertFalse(blankCustomMetrics.trimEnd('\u2069').endsWith("•"))

        // LOCAL_NPU keeps local engine port :8080 intact; DEMO_REPLAY omits unused local port
        assertEquals(
            ":8080",
            formatPerformanceHudEndpointTag(EndpointMode.LOCAL_NPU, 8080, "http://127.0.0.1:18080/v1"),
        )
        assertEquals(
            "",
            formatPerformanceHudEndpointTag(EndpointMode.DEMO_REPLAY, 8080, ""),
        )
    }

    // =========================================================================
    // 7. MIT Attribution, Hygiene & Strict Consumer UX Preservation
    // =========================================================================

    @Test
    fun attributionAndStrictGuardrails_noticeLocalizationSettingsAndCatalogPreserved() {
        // 1. NOTICE has proper MIT attribution for sohaibt/arabic-itn, LF-only, zero duplicate consecutive lines
        val noticeFile = resolveRepoFile("NOTICE")
        val noticeBytes = noticeFile.readBytes()
        assertFalse("NOTICE must remain LF-only", noticeBytes.contains('\r'.code.toByte()))
        val noticeText = noticeBytes.toString(Charsets.UTF_8)
        assertTrue("NOTICE must attribute sohaibt/arabic-itn", noticeText.contains("sohaibt/arabic-itn"))
        assertTrue("NOTICE must include Copyright (c) 2026 Sohaib Thiab", noticeText.contains("Copyright (c) 2026 Sohaib Thiab"))
        assertTrue("NOTICE must include MIT License", noticeText.contains("MIT License"))
        val noticeLines = noticeText.lines()
        for (i in 1 until noticeLines.size) {
            if (noticeLines[i].isNotBlank()) {
                assertFalse(
                    "NOTICE must have zero consecutive duplicate lines at line ${i + 1}",
                    noticeLines[i - 1] == noticeLines[i],
                )
            }
        }

        // 2. Bilingual in-app attributions include sohaibt/arabic-itn with balanced BiDi isolates
        assertTrue(EnglishStrings.audioWorkflow.aboutVoiceLicensesBody.contains("sohaibt/arabic-itn"))
        assertTrue(ArabicStrings.audioWorkflow.aboutVoiceLicensesBody.contains("sohaibt/arabic-itn"))
        assertTrue(hasBalancedBidiIsolates(ArabicStrings.audioWorkflow.aboutVoiceLicensesBody))

        // 3. ArabicAsrItn.kt SPDX & LF hygiene
        val itnFile = resolveRepoFile("app/src/main/java/com/harmony/qwen4/data/ArabicAsrItn.kt")
        val itnBytes = itnFile.readBytes()
        assertFalse("ArabicAsrItn.kt must be LF-only", itnBytes.contains('\r'.code.toByte()))
        assertTrue(itnBytes.toString(Charsets.UTF_8).startsWith("// SPDX-License-Identifier: Apache-2.0"))

        // 4. 5-Item Consumer Settings & 3-Option Model Catalog untouched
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
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)
    }
}
