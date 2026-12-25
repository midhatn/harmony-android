// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.arabic.ArabicProsodyEngine
import com.harmony.qwen4.arabic.ArabicProsodyToolset
import com.harmony.qwen4.arabic.BrokenSide
import com.harmony.qwen4.arabic.ClassicalArabicMeter
import com.harmony.qwen4.arabic.PoetryCouplet
import com.harmony.qwen4.arabic.ProsodyVerdict
import com.harmony.qwen4.data.ClauseStreamSplitter
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.IncrementalMarkdownParser
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.MdBlock
import com.harmony.qwen4.ui.poetryBrokenPillLabel
import com.harmony.qwen4.ui.poetryCardDefaultTitle
import com.harmony.qwen4.ui.poetryCopyPoemDesc
import com.harmony.qwen4.ui.poetryCoupletContentDescription
import com.harmony.qwen4.ui.poetryHeaderContentDescription
import com.harmony.qwen4.ui.poetryMeterPillLabel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Comprehensive verification suite for Harmony's Classical Arabic Poetry (`علم العروض`)
 * 16-meter Al-Khalil 342-state DFA, responsive `صدر وعجز` Markdown parser, rhythmic TTS
 * cadence preservation, and local deterministic `verify_arabic_meter` tool.
 */
class ArabicProsodyEngineUnitTest {

    private data class CanonicalWitness(
        val meter: ClassicalArabicMeter,
        val sadr: String,
        val ajuz: String,
    )

    // All 16 canonical classical public-domain Arabic prosody witnesses (from MIT poetry-kitab gallery)
    private val canonical16Witnesses = listOf(
        CanonicalWitness(
            ClassicalArabicMeter.TAWIL,
            "قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ",
            "بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.BASIT,
            "الْخَيْلُ وَاللَّيْلُ وَالْبَيْدَاءُ تَعْرِفُنِي",
            "وَالسَّيْفُ وَالرُّمْحُ وَالْقِرْطَاسُ وَالْقَلَمُ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.KAMIL,
            "وَلَقَدْ ذَكَرْتُكِ وَالرِّمَاحُ نَوَاهِلُ",
            "مِنِّي وَبِيضُ الْهِنْدِ تَقْطُرُ مِنْ دَمِي",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.WAFIR,
            "أَلا هُبِّي بِصَحْنِكِ فَاصْبَحِينَا",
            "وَلا تُبْقِي خُمُورَ الأَنْدَرِينَا",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.KHAFIF,
            "صُنْتُ نَفْسِي عَمَّا يُدَنِّسُ نَفْسِي",
            "وَتَرَفَّعْتُ عَنْ جَدَا كُلِّ جِبْسِ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.RAMAL,
            "جَادَكَ الْغَيْثُ إِذَا الْغَيْثُ هَمَى",
            "يَا زَمَانَ الْوَصْلِ بِالأَنْدَلُسِ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.MUTAQARIB,
            "إِذَا الشَّعْبُ يَوْماً أَرَادَ الْحَيَاةَ",
            "فَلا بُدَّ أَنْ يَسْتَجِيبَ الْقَدَرْ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.RAJAZ,
            "قَالَ مُحَمَّدٌ هُوَ ابْنُ مَالِكِ",
            "أَحْمَدُ رَبِّي اللَّهَ خَيْرَ مَالِكِ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.SARI,
            "إِنَّ الثَّمَانِينَ وَبُلِّغْتَهَا",
            "قَدْ أَحْوَجَتْ سَمْعِي إِلَى تَرْجُمَانْ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.MUNSARIH,
            "إِنَّ ابْنَ زَيْدٍ لا زَالَ مُسْتَعْمِلاً",
            "لِلْخَيْرِ يُفْشِي فِي مِصْرِهِ الْعُرُفَا",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.MADID,
            "يَا لَبَكْرٍ أَنْشِرُوا لِي كُلَيْباً",
            "يَا لَبَكْرٍ أَيْنَ أَيْنَ الْفِرَارُ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.HAZAJ,
            "صَفَحْنَا عَنْ بَنِي ذُهْلٍ",
            "وَقُلْنَا الْقَوْمُ إِخْوَانُ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.MUTADARIK,
            "يَا لَيْلُ الصَّبُّ مَتَى غَدُهُ",
            "أَقِيَامُ السَّاعَةِ مَوْعِدُهُ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.MUJTATH,
            "الْبَطْنُ مِنْهَا خَمِيصٌ",
            "وَالْوَجْهُ مِثْلُ الْهِلالِ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.MUQTADAB,
            "أَقْبَلَتْ فَلَاحَ لَهَا",
            "عَارِضَانِ كَالسَّبَجِ",
        ),
        CanonicalWitness(
            ClassicalArabicMeter.MUDARI,
            "دَعَانِي إِلَى سُعَادَ",
            "دَوَاعِي هَوَى سُعَادِ",
        ),
    )

    private fun stripAllDiacritics(text: String): String =
        text.replace(Regex("[\u064B-\u0652\u0670]"), "")

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val parent = File("..", relativePath)
        if (parent.isFile) return parent
        error("Could not locate repo file $relativePath from ${File(".").absolutePath}")
    }

    // ---- 1. Exact 342-State Hopcroft DFA Geometry & Compact Table Footprint ----

    @Test
    fun exactHopcroftDfaMatchesPoetryKitab342States25SubmetersAndCompactTableSize() {
        val stats = ArabicProsodyEngine.dfaStats
        assertEquals("Expected exact 342 Hopcroft DFA states", 342, stats.stateCount)
        assertEquals("Expected exact 25 canonical sub-meters", 25, stats.submeterCount)
        assertEquals("Expected exact 40 unique accept subsets", 40, stats.uniqueAcceptSubsets)
        assertEquals("Expected dead state index 1 under canonical BFS", 1, stats.deadState)
        assertEquals("Core transition + accept table must be 1,710 bytes (~1.67 KiB)", 1710, stats.coreTableBytes)
        assertTrue("Total DFA table memory must stay under 2 KiB (was ${stats.totalTableBytes})", stats.totalTableBytes < 2048)
        assertEquals(16, ClassicalArabicMeter.entries.size)
    }

    // ---- 2. All 16/16 Canonical Classical Arabic Meters (Full + Al-Diwan No-Sukun) ----

    @Test
    fun verifiesAll16CanonicalClassicalMetersFullDiacritizedAndAlDiwanNoSukun() {
        assertEquals(16, canonical16Witnesses.size)
        for (w in canonical16Witnesses) {
            // Full diacritized
            val res = ArabicProsodyEngine.analyzeBayt(w.sadr, w.ajuz)
            assertTrue(
                "Expected SOUND for ${w.meter.arabicName}, got ${res.verdict} (meter=${res.meter}, side=${res.brokenSide})",
                res.isSound,
            )
            assertEquals("Meter mismatch for ${w.meter.arabicName}", w.meter, res.meter)
            assertNull("Sound bayt must have brokenSide=null", res.brokenSide)
            assertTrue("Expected tashkeelRatio >= 0.25 for ${w.meter.arabicName}", res.tashkeelRatio >= 0.25f)
            assertFalse("Expected non-blank sadr tafila for ${w.meter.arabicName}", res.sadrTafila.isNullOrBlank())
            assertFalse("Expected non-blank ajuz tafila for ${w.meter.arabicName}", res.ajuzTafila.isNullOrBlank())

            // Al-Diwan omitted-sukun style
            val sadrNoSuk = w.sadr.replace("\u0652", "")
            val ajuzNoSuk = w.ajuz.replace("\u0652", "")
            val resNoSuk = ArabicProsodyEngine.analyzeBayt(sadrNoSuk, ajuzNoSuk)
            assertTrue(
                "Expected SOUND (no-sukun) for ${w.meter.arabicName}, got ${resNoSuk.verdict} (side=${resNoSuk.brokenSide})",
                resNoSuk.isSound,
            )
            assertEquals("No-sukun meter mismatch for ${w.meter.arabicName}", w.meter, resNoSuk.meter)
        }
    }

    // ---- 3. Strict Tashkeel Gate (Zero False Alarms on Undiacritized Text) ----

    @Test
    fun undiacritizedAndSparselyDiacritizedVersesProduceZeroFalseBrokenAlarms() {
        for (w in canonical16Witnesses) {
            val bareSadr = stripAllDiacritics(w.sadr)
            val bareAjuz = stripAllDiacritics(w.ajuz)
            val res = ArabicProsodyEngine.analyzeBayt(bareSadr, bareAjuz)
            assertEquals(
                "Undiacritized ${w.meter.arabicName} MUST NOT trigger BROKEN",
                ProsodyVerdict.UNVERIFIED_UNDIACRITIZED,
                res.verdict,
            )
            assertFalse(res.isBroken)
            assertNull(res.brokenSide)
            assertEquals(0f, res.tashkeelRatio, 0.001f)
        }

        // Sparse partial tashkeel (< 0.25 ratio): only 2 marks across 45+ letters
        val sparse = ArabicProsodyEngine.analyzeBayt(
            "قفا نبك مِنْ ذكرى حبيب ومنزل",
            "بسقط اللوى بين الدخول فحومل",
        )
        assertTrue("Sparse ratio should be < 0.25, got ${sparse.tashkeelRatio}", sparse.tashkeelRatio < 0.25f)
        assertEquals(ProsodyVerdict.UNVERIFIED_UNDIACRITIZED, sparse.verdict)
        assertFalse(sparse.isBroken)
        assertNull(sparse.brokenSide)

        // Half-diacritized bayt (full Tashkeel on sadr, bare ajuz) must NOT falsely flag ajuz broken
        val halfBare = ArabicProsodyEngine.analyzeBayt(
            canonical16Witnesses[0].sadr,
            stripAllDiacritics(canonical16Witnesses[0].ajuz),
        )
        assertEquals(ProsodyVerdict.UNVERIFIED_UNDIACRITIZED, halfBare.verdict)
        assertFalse(halfBare.isBroken)
        assertNull(halfBare.brokenSide)

        // Single hemistich undiacritized gate
        val hemi = ArabicProsodyEngine.analyzeHemistich("قفا نبك من ذكرى حبيب ومنزل")
        assertEquals(ProsodyVerdict.UNVERIFIED_UNDIACRITIZED, hemi.verdict)
        assertFalse(hemi.isBroken)
    }

    // ---- 4. Broken-Meter Detection Across All 4 Broken Modes + Ha-Wasl Rule ----

    @Test
    fun detectsBrokenSadrBrokenAjuzBrokenBothAndCrossMeterMismatch() {
        val tawil = canonical16Witnesses[0]
        val basit = canonical16Witnesses[1]

        // 1. Broken sadr (dropped word)
        val brokenSadr = ArabicProsodyEngine.analyzeBayt(
            "قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ",
            tawil.ajuz,
        )
        assertTrue(brokenSadr.isBroken)
        assertEquals(BrokenSide.SADR, brokenSadr.brokenSide)
        assertFalse(brokenSadr.sadrSound)
        assertTrue(brokenSadr.ajuzSound)
        assertEquals(ClassicalArabicMeter.TAWIL, brokenSadr.ajuzMeter)

        // 2. Broken ajuz (inserted extra word)
        val brokenAjuz = ArabicProsodyEngine.analyzeBayt(
            tawil.sadr,
            "بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ وَالدَّارِ فَحَوْمَلِ",
        )
        assertTrue(brokenAjuz.isBroken)
        assertEquals(BrokenSide.AJUZ, brokenAjuz.brokenSide)
        assertTrue(brokenAjuz.sadrSound)
        assertFalse(brokenAjuz.ajuzSound)
        assertEquals(ClassicalArabicMeter.TAWIL, brokenAjuz.sadrMeter)

        // 3. Both hemistichs broken
        val brokenBoth = ArabicProsodyEngine.analyzeBayt(
            "قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ",
            "بِسِقْطِ اللِّوَى فَحَوْمَلِ",
        )
        assertTrue(brokenBoth.isBroken)
        assertEquals(BrokenSide.BOTH, brokenBoth.brokenSide)
        assertFalse(brokenBoth.sadrSound)
        assertFalse(brokenBoth.ajuzSound)

        // 4. Cross-meter mismatch (valid Tawil sadr + valid Basit ajuz)
        val mismatch = ArabicProsodyEngine.analyzeBayt(tawil.sadr, basit.ajuz)
        assertTrue(mismatch.isBroken)
        assertEquals(BrokenSide.MISMATCH, mismatch.brokenSide)
        assertTrue(mismatch.sadrSound)
        assertTrue(mismatch.ajuzSound)
        assertEquals(ClassicalArabicMeter.TAWIL, mismatch.sadrMeter)
        assertEquals(ClassicalArabicMeter.BASIT, mismatch.ajuzMeter)

        // 5. Multi-bayt poem analysis aggregates dominant meter + exact broken count
        val poemAnalysis = ArabicProsodyEngine.analyzePoem(
            listOf(
                PoetryCouplet(tawil.sadr, tawil.ajuz),
                PoetryCouplet(tawil.sadr, "بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ وَالدَّارِ فَحَوْمَلِ"),
            ),
        )
        assertEquals(ClassicalArabicMeter.TAWIL, poemAnalysis.dominantMeter)
        assertEquals(1, poemAnalysis.soundCount)
        assertEquals(1, poemAnalysis.brokenCount)
        assertEquals(0, poemAnalysis.unverifiedCount)
        assertFalse(poemAnalysis.allSound)
        assertTrue(poemAnalysis.hasBroken)

        // 6. Tie-break in analyzePoem selects canonical lowest-ordinal priority meter (TAWIL over MUTADARIK)
        val mutadarik = canonical16Witnesses.first { it.meter == ClassicalArabicMeter.MUTADARIK }
        val tieAnalysis = ArabicProsodyEngine.analyzePoem(
            listOf(
                PoetryCouplet(mutadarik.sadr, mutadarik.ajuz),
                PoetryCouplet(tawil.sadr, tawil.ajuz),
            ),
        )
        assertEquals(ClassicalArabicMeter.TAWIL, tieAnalysis.dominantMeter)

        // 7. Flexible Arabic meter name lookup accepts both "بحر الطويل" and "البحر الطويل" / "البحر الكامل"
        assertEquals(ClassicalArabicMeter.TAWIL, ClassicalArabicMeter.fromFlexibleName("بحر الطويل"))
        assertEquals(ClassicalArabicMeter.TAWIL, ClassicalArabicMeter.fromFlexibleName("البحر الطويل"))
        assertEquals(ClassicalArabicMeter.KAMIL, ClassicalArabicMeter.fromFlexibleName("البحر الكامل"))
        assertEquals(ClassicalArabicMeter.MUTADARIK, ClassicalArabicMeter.fromFlexibleName("البحر الخبب"))
    }

    @Test
    fun performanceBenchmarkStaysSubMillisecondPerBayt() {
        // Warm up lazy DFA once
        val first = canonical16Witnesses[0]
        assertTrue(ArabicProsodyEngine.analyzeBayt(first.sadr, first.ajuz).isSound)

        val iterations = 1600
        val startNs = System.nanoTime()
        var soundTotal = 0
        for (i in 0 until iterations) {
            val w = canonical16Witnesses[i % canonical16Witnesses.size]
            if (ArabicProsodyEngine.analyzeBayt(w.sadr, w.ajuz).isSound) soundTotal++
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        val msPerBayt = elapsedMs / iterations
        assertEquals(iterations, soundTotal)
        assertTrue("Expected < 0.5 ms/bayt on JVM (measured ${"%.4f".format(msPerBayt)} ms/bayt)", msPerBayt < 0.5)
    }

    // ---- 5. Responsive Poetry Couplet Detection in MarkdownParser & IncrementalMarkdownParser ----

    @Test
    fun markdownParserDetectsFencedAndUnfencedArabicPoetryWithoutBreakingProseCodeOrTables() {
        // Fenced ```poetry and ```شعر blocks
        val fencedMd = """
            مقدمة عن معلقة امرئ القيس:

            ```شعر
            قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ   بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ
            الْخَيْلُ وَاللَّيْلُ وَالْبَيْدَاءُ تَعْرِفُنِي ... وَالسَّيْفُ وَالرُّمْحُ وَالْقِرْطَاسُ وَالْقَلَمُ
            ```

            ```kotlin
            val ok = true
            ```
        """.trimIndent()
        val fencedBlocks = MarkdownParser.parse(fencedMd)
        assertEquals(3, fencedBlocks.size)
        assertTrue(fencedBlocks[0] is MdBlock.Paragraph)
        val poetry = fencedBlocks[1] as MdBlock.PoetryBlock
        assertEquals(2, poetry.couplets.size)
        assertEquals("قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ", poetry.couplets[0].sadr)
        assertEquals("بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ", poetry.couplets[0].ajuz)
        assertEquals("الْخَيْلُ وَاللَّيْلُ وَالْبَيْدَاءُ تَعْرِفُنِي", poetry.couplets[1].sadr)
        assertEquals("وَالسَّيْفُ وَالرُّمْحُ وَالْقِرْطَاسُ وَالْقَلَمُ", poetry.couplets[1].ajuz)
        assertTrue(fencedBlocks[2] is MdBlock.CodeBlock)

        // Unfenced couplets with 3+ spaces and multi-line ...
        val unfencedMd = """
            إليك بيتين من الشعر العربي:

            قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ   بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ
            الْخَيْلُ وَاللَّيْلُ وَالْبَيْدَاءُ تَعْرِفُنِي   وَالسَّيْفُ وَالرُّمْحُ وَالْقِرْطَاسُ وَالْقَلَمُ
        """.trimIndent()
        val unfencedBlocks = MarkdownParser.parse(unfencedMd)
        assertEquals(2, unfencedBlocks.size)
        assertTrue(unfencedBlocks[0] is MdBlock.Paragraph)
        assertTrue(unfencedBlocks[1] is MdBlock.PoetryBlock)
        assertEquals(2, (unfencedBlocks[1] as MdBlock.PoetryBlock).couplets.size)

        // Prose, tables, horizontal rules, bilingual glossary, and code MUST NOT become PoetryBlock
        val nonPoetryMd = """
            هذا نص عربي عادي يتحدث عن اللغة العربية وآدابها.

            كان المسافر يسير في الطريق الطويل ... ثم توقف للراحة قليلاً.

            | البحر | التفعيلة |
            | --- | --- |
            | الطويل | فعولن مفاعيلن |

            ***

            الذكاء الاصطناعي   Artificial Intelligence

            شرح البيت الأول من القصيدة ** شرح البيت الثاني من القصيدة
        """.trimIndent()
        val nonPoetryBlocks = MarkdownParser.parse(nonPoetryMd)
        assertFalse(
            "Ordinary prose, tables, HRs, and bilingual pairs must NOT parse as PoetryBlock: $nonPoetryBlocks",
            nonPoetryBlocks.any { it is MdBlock.PoetryBlock },
        )
        assertTrue(nonPoetryBlocks.any { it is MdBlock.Table })
        assertTrue(nonPoetryBlocks.any { it is MdBlock.Paragraph && it.isHorizontalRule })
    }

    @Test
    fun incrementalMarkdownParserMatchesFullParseAcrossEveryStreamingPrefixWithArabicPoetry() {
        val doc = """
            # قصيدة مختارة

            إليك هذه الأبيات الموزونة:

            ```poetry
            قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ   بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ
            ```

            الْخَيْلُ وَاللَّيْلُ وَالْبَيْدَاءُ تَعْرِفُنِي ... وَالسَّيْفُ وَالرُّمْحُ وَالْقِرْطَاسُ وَالْقَلَمُ
            صُنْتُ نَفْسِي عَمَّا يُدَنِّسُ نَفْسِي ... وَتَرَفَّعْتُ عَنْ جَدَا كُلِّ جِبْسِ

            خاتمة عادية.
        """.trimIndent()

        val inc = IncrementalMarkdownParser()
        var cursor = 0
        var step = 0
        while (cursor < doc.length) {
            cursor = (cursor + (step % 5) + 1).coerceAtMost(doc.length)
            step++
            val prefix = doc.substring(0, cursor)
            assertEquals(
                "Incremental parser drifted from full parse at prefix len=$cursor",
                MarkdownParser.parse(prefix),
                inc.parseIncremental(prefix),
            )
        }
    }

    // ---- 6. OfflineTtsController, SentenceSpeechQueue & ClauseStreamSplitter Rhythmic Cadence ----

    @Test
    fun offlineTtsPreservesArabicPoetryHemistichAndBaytRhythmicCadence() {
        val bayt1Sadr = "قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ"
        val bayt1Ajuz = "بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ"
        val bayt2Sadr = "الْخَيْلُ وَاللَّيْلُ وَالْبَيْدَاءُ تَعْرِفُنِي"
        val bayt2Ajuz = "وَالسَّيْفُ وَالرُّمْحُ وَالْقِرْطَاسُ وَالْقَلَمُ"

        val unfencedPoem = "$bayt1Sadr   $bayt1Ajuz\n$bayt2Sadr   $bayt2Ajuz"
        val spokenUnfenced = OfflineTtsController.stripMarkdownForSpeech(unfencedPoem)
        assertEquals(
            "$bayt1Sadr\u060C $bayt1Ajuz.\n$bayt2Sadr\u060C $bayt2Ajuz.\n",
            spokenUnfenced,
        )

        // Fenced ```poetry / ```شعر must be recited with rhythmic cadence, NEVER silenced as "code snippet."
        val fencedPoem = """
            ```شعر
            $bayt1Sadr   $bayt1Ajuz
            $bayt2Sadr ... $bayt2Ajuz
            ```
        """.trimIndent()
        val spokenFenced = OfflineTtsController.stripMarkdownForSpeech(fencedPoem)
        assertFalse("Fenced poetry must never be replaced with 'code snippet.'", spokenFenced.contains("code snippet"))
        assertTrue(spokenFenced.contains("$bayt1Sadr\u060C $bayt1Ajuz.\n"))
        assertTrue(spokenFenced.contains("$bayt2Sadr\u060C $bayt2Ajuz.\n"))

        // SentenceSpeechQueue streams fenced poetry verse-by-verse with hemistich pause, while still skipping code fences
        val q = SentenceSpeechQueue()
        val streamed = q.pushDelta(
            "مقدمة.\n```poetry\n$bayt1Sadr   $bayt1Ajuz\n```\n```kotlin\nval hidden = 1\n```\n",
        )
        assertTrue(streamed.any { it.contains("$bayt1Sadr\u060C $bayt1Ajuz.") })
        assertEquals(1, streamed.count { it == "code snippet." })
        assertFalse(streamed.any { it.contains("hidden") })

        // SentenceSpeechQueue: fenced ellipsis, mid-bayt question mark, and closing fence without preceding newline
        val qEllipsis = SentenceSpeechQueue()
        val sEllipsis = qEllipsis.pushDelta("```poetry\n$bayt2Sadr ... $bayt2Ajuz\n```\n")
        assertEquals(listOf("$bayt2Sadr\u060C $bayt2Ajuz."), sEllipsis)

        val qMarkSadr = "هَلْ غَادَرَ الشُّعَرَاءُ مِنْ مُتَرَدَّمِ؟"
        val qMarkAjuz = "أَمْ هَلْ عَرَفْتَ الدَّارَ بَعْدَ تَوَهُّمِ"
        val qMark = SentenceSpeechQueue()
        val sQMark = qMark.pushDelta("```poetry\n$qMarkSadr   $qMarkAjuz\n```\n")
        assertEquals(listOf("$qMarkSadr\u060C $qMarkAjuz."), sQMark)

        val qNoNlClose = SentenceSpeechQueue()
        val sNoNlClose = qNoNlClose.pushDelta("```poetry\n$bayt1Sadr | $bayt1Ajuz```")
        assertEquals(listOf("$bayt1Sadr\u060C $bayt1Ajuz."), sNoNlClose)

        val qUnfencedEllipsis = SentenceSpeechQueue()
        val sUnfencedEllipsis = qUnfencedEllipsis.pushDelta("$bayt2Sadr ... $bayt2Ajuz\n")
        assertEquals(listOf("$bayt2Sadr\u060C $bayt2Ajuz."), sUnfencedEllipsis)

        // Full-Duplex Audar-TTS ClauseStreamSplitter: unfenced spaces, unfenced ellipsis, and fenced ```شعر
        val splitter = ClauseStreamSplitter()
        val clauses = splitter.pushDelta("$bayt1Sadr   $bayt1Ajuz\n")
        assertEquals(1, clauses.size)
        assertEquals("$bayt1Sadr\u060C $bayt1Ajuz.", clauses[0])

        val splitterEllipsis = ClauseStreamSplitter()
        val ellipsisClauses = splitterEllipsis.pushDelta("$bayt2Sadr ... $bayt2Ajuz\n")
        assertEquals(listOf("$bayt2Sadr\u060C $bayt2Ajuz."), ellipsisClauses)

        val splitterFenced = ClauseStreamSplitter()
        val fencedClauses = splitterFenced.pushDelta("```شعر\n$bayt1Sadr   $bayt1Ajuz\n```\n") + splitterFenced.flush()
        assertEquals(listOf("$bayt1Sadr\u060C $bayt1Ajuz."), fencedClauses)

        val splitterFencedNoNl = ClauseStreamSplitter()
        val fencedNoNlClauses = splitterFencedNoNl.pushDelta("```poetry\n$bayt1Sadr | $bayt1Ajuz```") + splitterFencedNoNl.flush()
        assertEquals(listOf("$bayt1Sadr\u060C $bayt1Ajuz."), fencedNoNlClauses)
    }

    // ---- 7. Local Deterministic verify_arabic_meter Tool JSON & Turn Gating ----

    @Test
    fun verifyArabicMeterToolReturnsExactJsonForSoundBrokenAndUndiacritizedPoems() {
        // Tool schema & name checks
        assertTrue(ArabicProsodyToolset.isProsodyTool("verify_arabic_meter"))
        assertFalse(ArabicProsodyToolset.isProsodyTool("office_create"))
        val openAiTools = ArabicProsodyToolset.buildOpenAiToolsJson()
        assertEquals(1, openAiTools.length())
        assertEquals(
            "verify_arabic_meter",
            openAiTools.getJSONObject(0).getJSONObject("function").getString("name"),
        )

        // 1. Sound poem via Qwen4 <tool_call> envelope
        val soundRaw = """
            <tool_call>{"name":"verify_arabic_meter","arguments":{"poem":"قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ   بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ","expected_meter":"الطويل"}}</tool_call>
        """.trimIndent()
        val soundCalls = McpToolBridge.parseToolCalls(soundRaw)
        assertEquals(1, soundCalls.size)
        val soundOut = ArabicProsodyToolset.execute(soundCalls[0])
        assertFalse(soundOut.isError)
        assertTrue(soundOut.allowed)
        assertEquals("AUTO_ALLOW_LOCAL_PROSODY", soundOut.decisionLabel)

        val soundJson = JSONObject(soundOut.textSummary)
        assertTrue(soundJson.getBoolean("ok"))
        assertTrue(soundJson.getBoolean("all_sound"))
        assertEquals("الطويل", soundJson.getString("meter_ar"))
        assertEquals("tawil", soundJson.getString("meter_en"))
        assertTrue(soundJson.getBoolean("expected_meter_match"))
        assertTrue(soundJson.getBoolean("diacritization_sufficient"))
        val bayt0 = soundJson.getJSONArray("abyat").getJSONObject(0)
        assertEquals("sound", bayt0.getString("verdict"))
        assertTrue(bayt0.getBoolean("sadr_sound"))
        assertTrue(bayt0.getBoolean("ajuz_sound"))
        assertFalse(bayt0.isNull("sadr_tafila"))
        assertFalse(bayt0.isNull("ajuz_tafila"))
        assertTrue(bayt0.isNull("broken_side"))

        // 2. Broken poem via direct sadr + ajuz arguments
        val brokenJson = ArabicProsodyToolset.verifyJson(
            JSONObject()
                .put("sadr", "قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ")
                .put("ajuz", "بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ وَالدَّارِ فَحَوْمَلِ")
                .put("expected_meter", "tawil"),
        )
        assertTrue(brokenJson.getBoolean("ok"))
        assertFalse(brokenJson.getBoolean("all_sound"))
        assertFalse(brokenJson.getBoolean("expected_meter_match"))
        assertEquals(1, brokenJson.getJSONObject("summary").getInt("broken"))
        assertEquals("ajuz", brokenJson.getJSONArray("abyat").getJSONObject(0).getString("broken_side"))
        assertTrue(brokenJson.getString("guidance").contains("#1(ajuz)"))

        // 3. Undiacritized poem gets ZERO false broken verdicts and asks for Tashkeel
        val bareJson = ArabicProsodyToolset.verifyJson(
            JSONObject().put(
                "poem",
                "قفا نبك من ذكرى حبيب ومنزل   بسقط اللوى بين الدخول فحومل",
            ),
        )
        assertTrue(bareJson.getBoolean("ok"))
        assertFalse(bareJson.getBoolean("diacritization_sufficient"))
        assertEquals(0, bareJson.getJSONObject("summary").getInt("broken"))
        assertEquals(1, bareJson.getJSONObject("summary").getInt("unverified_undiacritized"))
        val bareBayt = bareJson.getJSONArray("abyat").getJSONObject(0)
        assertEquals("unverified_undiacritized", bareBayt.getString("verdict"))
        assertTrue(bareBayt.isNull("broken_side"))

        // 4. Turn exposure gating preserves .q4pc L0 cache on casual/coding chats (incl. Arabic homograph "شعر")
        assertFalse(ArabicProsodyToolset.shouldExposeToolForTurn("What is the capital of France?"))
        assertFalse(ArabicProsodyToolset.shouldExposeToolForTurn("Write a Kotlin quicksort function"))
        assertFalse(ArabicProsodyToolset.shouldExposeToolForTurn("شعر الرجل بالبرد الشديد اليوم"))
        assertTrue(ArabicProsodyToolset.shouldExposeToolForTurn("اكتب لي قصيدة عربية على بحر الطويل"))
        assertTrue(ArabicProsodyToolset.shouldExposeToolForTurn("Compose a classical Arabic poem in Al-Kamil meter"))
        assertTrue(
            ArabicProsodyToolset.shouldExposeToolForTurn(
                "قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ   بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ",
            ),
        )
        assertTrue(
            HarmonyViewModel.hasConversationPoetryContext(
                listOf(ChatMessage(role = "user", content = "انظم بيتين من الشعر الفصيح")),
            ),
        )
        assertFalse(
            HarmonyViewModel.hasConversationPoetryContext(
                listOf(ChatMessage(role = "user", content = "How does SQLite WAL work?")),
            ),
        )
    }

    // ---- 8. Bilingual TalkBack Semantics, Compose Stability, Attribution & Zero-Bloat Guards ----

    @Test
    fun bilingualSemanticsLicenseAttributionAndZeroBloatGuardsHold() {
        // Bilingual EN/AR TalkBack helpers
        assertEquals("البحر: الطويل", ArabicStrings.poetryMeterPillLabel("الطويل", "Al-Tawil"))
        assertEquals("الطويل · Al-Tawil", EnglishStrings.poetryMeterPillLabel("الطويل", "Al-Tawil"))
        assertEquals("مكسور", ArabicStrings.poetryBrokenPillLabel)
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.poetryCardDefaultTitle))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.poetryCopyPoemDesc))
        assertTrue(
            OfflineTtsController.containsArabicScript(
                ArabicStrings.poetryHeaderContentDescription("الطويل", "Al-Tawil", brokenCount = 0, totalCount = 2),
            ),
        )
        assertTrue(
            EnglishStrings.poetryHeaderContentDescription("الطويل", "Al-Tawil", brokenCount = 1, totalCount = 2)
                .contains("meter break"),
        )
        assertTrue(
            ArabicStrings.poetryCoupletContentDescription(1, "صدر", "عجز", "ajuz")
                .contains("العجز"),
        )
        assertTrue(
            EnglishStrings.poetryCoupletContentDescription(1, "صدر", "عجز", "sadr")
                .contains("first hemistich"),
        )

        // Proper MIT attribution in NOTICE and ZERO noncommercial shawared references
        val notice = resolveRepoFile("NOTICE").readText(Charsets.UTF_8)
        assertTrue("NOTICE must attribute ieasybooks/poetry-kitab", notice.contains("ieasybooks/poetry-kitab"))
        assertTrue("NOTICE must cite MIT License for poetry-kitab", notice.contains("MIT License"))
        assertFalse("NOTICE must NEVER reference shawared", notice.contains("shawared", ignoreCase = true))

        val engineSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/arabic/ArabicProsodyEngine.kt").readText(Charsets.UTF_8)
        val toolSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/arabic/ArabicProsodyToolset.kt").readText(Charsets.UTF_8)
        val mdSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/ui/MarkdownMessage.kt").readText(Charsets.UTF_8)
        assertTrue(engineSrc.startsWith("// SPDX-License-Identifier: Apache-2.0"))
        assertTrue(toolSrc.startsWith("// SPDX-License-Identifier: Apache-2.0"))
        assertFalse(engineSrc.contains("shawared", ignoreCase = true))
        assertFalse(toolSrc.contains("shawared", ignoreCase = true))

        val vmSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText(Charsets.UTF_8)
        assertTrue(
            "verify_arabic_meter execution must run off the main thread on Dispatchers.Default",
            vmSrc.contains("withContext(Dispatchers.Default) { ArabicProsodyToolset.execute(call) }"),
        )

        // Typography & RTL invariants in MarkdownMessage.kt
        assertTrue(mdSrc.contains("FasilaSansArabic"))
        assertTrue(mdSrc.contains("1.75.em"))
        assertTrue(mdSrc.contains("TextUnit.Unspecified"))
        assertTrue(mdSrc.contains("LocalLayoutDirection provides LayoutDirection.Rtl"))
        assertTrue(Regex("@Immutable\\s+data class PoetryBlock\\b").containsMatchIn(mdSrc))
    }
}
