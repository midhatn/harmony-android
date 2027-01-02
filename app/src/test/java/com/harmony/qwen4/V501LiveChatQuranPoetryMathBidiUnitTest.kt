// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.LayoutDirection
import com.harmony.qwen4.arabic.ArabicProsodyToolset
import com.harmony.qwen4.data.QuranChatGrounder
import com.harmony.qwen4.data.QuranQuoteGuard
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.mcp.McpToolExecutionOutcome
import com.harmony.qwen4.ocr.QuranLookupResult
import com.harmony.qwen4.ocr.QuranLookupVerse
import com.harmony.qwen4.ocr.QuranVerifyEndpointClient
import com.harmony.qwen4.ocr.QuranVerifyResult
import com.harmony.qwen4.ocr.QuranVerifyStatus
import com.harmony.qwen4.quran.TilawaPassage
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.LatexMathFormatter
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.MdBlock
import com.harmony.qwen4.ui.appendTailNoteToLastUserWireMessage
import com.harmony.qwen4.ui.buildInlineMarkdown
import com.harmony.qwen4.ui.buildLanguageSwitchDirectiveIfNeeded
import com.harmony.qwen4.ui.formatProsodyCheckReasoningEntry
import com.harmony.qwen4.ui.isArabicDominantTable
import com.harmony.qwen4.ui.resolveTableLayoutDirection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class V501LiveChatQuranPoetryMathBidiUnitTest {

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- B12a: Chat Sacred Quran hqur_v1 Grounding + Bare-۝ Guard ----

    @Test
    fun b12a_quranChatGrounderExtractsSurahsAndNamedVersesAndBuildsHqurGrounding() = runBlocking {
        val arPassages = QuranChatGrounder.extractRequestedPassages(
            "اكتب لي سورة الإخلاص وآية الكرسي بالتشكيل الكامل",
        )
        assertTrue(arPassages.contains(TilawaPassage(2, 255, 255)))
        assertTrue(arPassages.contains(TilawaPassage(112, 1, 4)))

        val enPassages = QuranChatGrounder.extractRequestedPassages(
            "Quote Surah Al-Fatihah and Ayat al-Kursi",
        )
        assertTrue(enPassages.contains(TilawaPassage(2, 255, 255)))
        assertTrue(enPassages.contains(TilawaPassage(1, 1, 7)))

        val numPassages = QuranChatGrounder.extractRequestedPassages("Explain 36:1-5 please")
        assertEquals(listOf(TilawaPassage(36, 1, 5)), numPassages)

        assertTrue(QuranChatGrounder.extractRequestedPassages("Write a Kotlin coroutine example").isEmpty())

        val fakeClient = object : QuranVerifyEndpointClient {
            override suspend fun verifyText(
                text: String,
                port: Int,
                apiKey: String,
                expectedRef: String?,
            ): QuranVerifyResult = QuranVerifyResult(status = QuranVerifyStatus.NOT_QURAN)

            override suspend fun lookupAyah(
                ref: String?,
                surah: Int?,
                ayah: Int?,
                ayahEnd: Int?,
                query: String?,
                port: Int,
                apiKey: String,
            ): QuranLookupResult = when (surah) {
                112 -> QuranLookupResult(
                    ok = true,
                    verses = listOf(
                        QuranLookupVerse(112, 1, "112:1", "قُلْ هُوَ ٱللَّهُ أَحَدٌ", 604, 30),
                        QuranLookupVerse(112, 2, "112:2", "ٱللَّهُ ٱلصَّمَدُ", 604, 30),
                    ),
                )
                else -> QuranLookupResult(ok = false)
            }
        }

        val block = QuranChatGrounder.buildDeterministicGroundingBlock(
            userPrompt = "اكتب سورة الإخلاص",
            client = fakeClient,
            port = 8080,
            apiKey = "",
        )
        assertTrue(block.contains("<verified_quran_reference source=\"hqur_v1\">"))
        assertTrue(block.contains("قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD\u0661"))
        assertTrue(block.contains("ٱللَّهُ ٱلصَّمَدُ \u06DD\u0662"))
    }

    @Test
    fun b12a_quranQuoteGuardRepairsBareAyahEndCirclesAndNeverLeavesEmptyHollowCircles() = runBlocking {
        assertTrue(QuranQuoteGuard.containsBareAyahEndMarker("قُلْ هُوَ اللَّهُ أَحَدٌ ۝"))
        assertTrue(QuranQuoteGuard.needsGuard("قُلْ هُوَ اللَّهُ أَحَدٌ ۝"))
        assertFalse(QuranQuoteGuard.containsBareAyahEndMarker("قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD\u0661"))
        assertFalse(QuranQuoteGuard.containsBareAyahEndMarker("```\nقُلْ هُوَ اللَّهُ أَحَدٌ ۝\n```"))

        val rawBareReply = "سورة الإخلاص:\nقُلْ هُوَ اللَّهُ أَحَدٌ ۝ اللَّهُ الصَّمَدُ ۝"
        val guarded = QuranQuoteGuard.verifyAndGuardAssistantOutput(rawBareReply) { seg ->
            when {
                seg.contains("أَحَدٌ") -> QuranVerifyResult(
                    status = QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS,
                    surah = 112,
                    ayahStart = 1,
                    ayahEnd = 1,
                    verseKey = "112:1",
                    madaniPage = 604,
                    canonicalUthmani = "قُلْ هُوَ ٱللَّهُ أَحَدٌ",
                )
                seg.contains("الصَّمَدُ") -> QuranVerifyResult(
                    status = QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS,
                    surah = 112,
                    ayahStart = 2,
                    ayahEnd = 2,
                    verseKey = "112:2",
                    madaniPage = 604,
                    canonicalUthmani = "ٱللَّهُ ٱلصَّمَدُ",
                )
                else -> QuranVerifyResult(status = QuranVerifyStatus.NOT_QURAN)
            }
        }
        assertTrue(guarded.modified)
        assertEquals(2, guarded.repairedCount)
        assertFalse("Zero hollow bare ۝ circles may survive", QuranQuoteGuard.containsBareAyahEndMarker(guarded.outputText))
        assertTrue(guarded.outputText.contains("قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD\u0661"))
        assertTrue(guarded.outputText.contains("ٱللَّهُ ٱلصَّمَدُ \u06DD\u0662"))
        assertTrue(guarded.outputText.contains("[✓ 112:1-2 · p.604]"))

        // Offline / NOT_QURAN bare ۝ MUST strip the empty circle and emit fail-closed warning
        val offlineRes = QuranQuoteGuard.verifyAndGuardAssistantOutput("نص غير موثق ۝") {
            QuranVerifyResult(status = QuranVerifyStatus.UNAVAILABLE, endpointAvailable = false, dbLoaded = false)
        }
        assertFalse("Offline path must strip empty bare ۝", QuranQuoteGuard.containsBareAyahEndMarker(offlineRes.outputText))
        assertTrue(offlineRes.outputText.contains("[⚠ Unverified"))

        // Mixed numbered + bare ۝ on same line isolates ONLY the trailing bare verse without dragging ayah 1!
        val seenMixedSegments = mutableListOf<String>()
        val mixedRes = QuranQuoteGuard.verifyAndGuardAssistantOutput(
            "قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD\u0661 اللَّهُ الصَّمَدُ ۝",
        ) { seg ->
            seenMixedSegments += seg
            QuranVerifyResult(
                status = QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS,
                surah = 112,
                ayahStart = 2,
                ayahEnd = 2,
                verseKey = "112:2",
                madaniPage = 604,
                canonicalUthmani = "ٱللَّهُ ٱلصَّمَدُ",
            )
        }
        assertEquals(listOf("اللَّهُ الصَّمَدُ"), seenMixedSegments)
        assertTrue(mixedRes.outputText.contains("قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD\u0661 ٱللَّهُ ٱلصَّمَدُ \u06DD\u0662"))
        assertFalse(QuranQuoteGuard.containsBareAyahEndMarker(mixedRes.outputText))

        // Multi-ayah match uses ayahEnd (not ayahStart) for the trailing ۝ marker and badge range!
        val multiRes = QuranQuoteGuard.verifyAndGuardAssistantOutput("قُلْ هُوَ اللَّهُ أَحَدٌ اللَّهُ الصَّمَدُ ۝") {
            QuranVerifyResult(
                status = QuranVerifyStatus.EXACT_MATCH,
                surah = 112,
                ayahStart = 1,
                ayahEnd = 2,
                verseKey = "112:1-2",
                madaniPage = 604,
                canonicalUthmani = "قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD\u0661 ٱللَّهُ ٱلصَّمَدُ",
            )
        }
        assertTrue(multiRes.outputText.contains("ٱللَّهُ ٱلصَّمَدُ \u06DD\u0662"))
        assertTrue(multiRes.outputText.contains("[✓ 112:1-2 · p.604]"))
    }

    // ---- B18: Poetry Meter Check Hidden in Collapsible Reasoning Dropdown ----

    @Test
    fun b18_prosodyCheckRoutesToCollapsibleReasoningAndSystemPromptEnforcesCleanPoetryCard() {
        val sysPrompt = ArabicProsodyToolset.buildQwenToolSystemPrompt()
        assertTrue(sysPrompt.contains("NEVER apologize"))
        assertTrue(sysPrompt.contains("```poetry"))
        assertTrue(sysPrompt.contains("pure Arabic"))

        val outcome = McpToolExecutionOutcome(
            callId = "c1",
            serverId = ArabicProsodyToolset.LOCAL_PROSODY_SERVER_ID,
            serverName = ArabicProsodyToolset.LOCAL_PROSODY_SERVER_NAME,
            toolName = ArabicProsodyToolset.TOOL_VERIFY_ARABIC_METER,
            allowed = true,
            decisionLabel = "AUTO_ALLOW_LOCAL_PROSODY",
            isError = false,
            textSummary = """{"ok":true,"guidance":"All 4 bayt(s) are metrically sound on بحر الكامل."}""",
        )
        val entryAr = formatProsodyCheckReasoningEntry(
            round = 1,
            rawDraftContent = "مسودة أولية\n<tool_call>{\"name\":\"verify_arabic_meter\"}</tool_call>",
            outcomes = listOf(outcome),
            isArabic = true,
        )
        assertTrue(entryAr.contains("التحقق من الوزن والعروض"))
        assertTrue(entryAr.contains("بحر الكامل"))
        assertFalse("Raw <tool_call> XML must be stripped from reasoning dropdown", entryAr.contains("<tool_call>"))

        val ctrlSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/ui/HarmonyChatGenerationController.kt").readText()
        assertTrue(ctrlSrc.contains("formatProsodyCheckReasoningEntry("))
        assertTrue(ctrlSrc.contains("coalescer.clearContent(forceFlush = isProsodyCheckRound)"))
    }

    // ---- B24: Arabic Markdown Table RTL Layout ----

    @Test
    fun b24_arabicDominantTablesResolveRtlInEnglishUiAndEnglishTablesResolveLtrInArabicUi() {
        val arHeaders = listOf("المعيار", "الرياض", "جدة", "الدمام")
        val arRows = listOf(
            listOf("السكان", "7.8 مليون", "4.7 مليون", "1.5 مليون"),
            listOf("الميزة", "العاصمة", "عروس البحر الأحمر", "عاصمة النفط"),
        )
        assertTrue(isArabicDominantTable(arHeaders, arRows))
        assertEquals(LayoutDirection.Rtl, resolveTableLayoutDirection(arHeaders, arRows, LayoutDirection.Ltr))

        val mixedArHeaders = listOf("المعيار", "AsyncTask", "Kotlin Coroutines")
        val mixedArRows = listOf(listOf("الأداء", "أبطأ", "أسرع وخفيف"))
        assertTrue(isArabicDominantTable(mixedArHeaders, mixedArRows))
        assertEquals(LayoutDirection.Rtl, resolveTableLayoutDirection(mixedArHeaders, mixedArRows, LayoutDirection.Ltr))

        val enHeaders = listOf("Model", "Score", "Size")
        val enRows = listOf(listOf("Qwen4-35B", "88.2%", "19.3 GiB"))
        assertFalse(isArabicDominantTable(enHeaders, enRows))
        assertEquals(LayoutDirection.Ltr, resolveTableLayoutDirection(enHeaders, enRows, LayoutDirection.Rtl))
    }

    // ---- B25: Multi-Turn Language Switch Detection ----

    @Test
    fun b25_multiTurnLanguageSwitchInjectsDirectiveOnlyOnOppositeScriptFlip() {
        val arPrior = listOf(
            ChatMessage(id = "1", seq = 1, role = "user", content = "اعمل جدول مقارنة بين الرياض وجدة والدمام"),
            ChatMessage(id = "2", seq = 2, role = "assistant", content = "إليك جدول المقارنة بين المدن الثلاث في المملكة."),
            ChatMessage(id = "3", seq = 3, role = "user", content = "A bat and a ball cost $1.10 in total. How much does the ball cost?"),
        )
        val enDirective = buildLanguageSwitchDirectiveIfNeeded(
            promptHistory = arPrior,
            latestUserPrompt = arPrior.last().content,
        )
        assertNotNull(enDirective)
        assertTrue(enDirective!!.contains("English", ignoreCase = true))

        val enPrior = listOf(
            ChatMessage(id = "1", seq = 1, role = "user", content = "Explain Kotlin Coroutines briefly."),
            ChatMessage(id = "2", seq = 2, role = "assistant", content = "Coroutines provide lightweight structured concurrency on Kotlin."),
            ChatMessage(id = "3", seq = 3, role = "user", content = "اشرح لي سبب زرقة السماء ببساطة"),
        )
        val arDirective = buildLanguageSwitchDirectiveIfNeeded(
            promptHistory = enPrior,
            latestUserPrompt = enPrior.last().content,
        )
        assertNotNull(arDirective)
        assertTrue(arDirective!!.contains("العربية"))

        // Same-language turns -> null (0 extra tokens, preserves .q4pc prefix cache!)
        val sameEn = listOf(
            ChatMessage(id = "1", seq = 1, role = "user", content = "Hello"),
            ChatMessage(id = "2", seq = 2, role = "assistant", content = "Hi there!"),
            ChatMessage(id = "3", seq = 3, role = "user", content = "Tell me a fun fact."),
        )
        assertNull(buildLanguageSwitchDirectiveIfNeeded(sameEn, sameEn.last().content))

        // Explicit translation request -> null (respects requested target language!)
        val explicitTranslate = arPrior.dropLast(1) + ChatMessage(
            id = "3",
            seq = 3,
            role = "user",
            content = "Translate that summary into English and reply in Arabic",
        )
        assertNull(buildLanguageSwitchDirectiveIfNeeded(explicitTranslate, explicitTranslate.last().content))

        // Tail note touches only the final user wire message (never invalidating system prefix!)
        val wire = listOf(
            WireChatMessage(role = "system", content = "SYS"),
            WireChatMessage(role = "user", content = "First"),
            WireChatMessage(role = "assistant", content = "Reply"),
            WireChatMessage(role = "user", content = "Second"),
        )
        val updated = appendTailNoteToLastUserWireMessage(wire, "[Language instruction: Reply strictly in English]")
        assertEquals("SYS", updated[0].content)
        assertEquals("First", updated[1].content)
        assertTrue(updated[3].content.startsWith("Second"))
        assertTrue(updated[3].content.contains("Reply strictly in English"))
    }

    // ---- B26: General Unicode Currency & Signed Number BiDi Isolation in RTL ----

    @Test
    fun b26_unicodeCurrencySymbolsAndSignedNumbersIsolateLtrInArabicWithoutTouchingPostfixOrEnglish() {
        val lri = '\u2066'
        val pdi = '\u2069'

        val arDollar = buildInlineMarkdown("الكرة تكلف \$0.10 والمجموع \$1.10!", Color.Gray, Color.Cyan).text
        assertTrue("Expected LRI-wrapped \$0.10, got: $arDollar", arDollar.contains("${lri}\$0.10$pdi"))
        assertTrue("Expected LRI-wrapped \$1.10, got: $arDollar", arDollar.contains("${lri}\$1.10$pdi"))

        val arEuroPound = buildInlineMarkdown("السعر €50.00 أو £20 أو ¥1,000 أو ₹500.", Color.Gray, Color.Cyan).text
        assertTrue(arEuroPound.contains("${lri}€50.00$pdi"))
        assertTrue(arEuroPound.contains("${lri}£20$pdi"))
        assertTrue(arEuroPound.contains("${lri}¥1,000$pdi"))
        assertTrue(arEuroPound.contains("${lri}₹500$pdi"))

        val arSigned = buildInlineMarkdown("التغيّر -\$5 أو +15% أو -3.14.", Color.Gray, Color.Cyan).text
        assertTrue(arSigned.contains("${lri}-\$5$pdi"))
        assertTrue(arSigned.contains("${lri}+15%$pdi"))
        assertTrue(arSigned.contains("${lri}-3.14$pdi"))

        // Postfix currency (10,000 ﷼) MUST stay untouched!
        val arPostfix = buildInlineMarkdown("التكلفة 10,000 ﷼ تقريباً.", Color.Gray, Color.Cyan).text
        assertFalse("Postfix currency 10,000 ﷼ must not be wrapped: $arPostfix", arPostfix.contains(lri))

        // Hyphenated model/standard identifiers inside Arabic must not split on hyphen
        val arIdent = buildInlineMarkdown("نستخدم Qwen4-35B و UTF-8.", Color.Gray, Color.Cyan).text
        assertFalse("Word-internal hyphens must not be wrapped: $arIdent", arIdent.contains(lri))

        // Standalone RTL table cell with currency isolates LTR cleanly
        val rtlCell = buildInlineMarkdown("\$0.10", Color.Gray, Color.Cyan, inRtlContext = true).text
        assertEquals("${lri}\$0.10$pdi", rtlCell)

        // Currency ranges and Arabic prose containing multiple '$' must NEVER be misparsed as inline LaTeX!
        val rangeAr = buildInlineMarkdown("النطاق \$10-\$20 والفرق \$0.05 - (\$1.05).", Color.Gray, Color.Cyan).text
        assertTrue("Expected \$10 preserved, got: $rangeAr", rangeAr.contains("\$10"))
        assertTrue("Expected \$20 preserved, got: $rangeAr", rangeAr.contains("\$20"))
        assertTrue("Expected \$0.05 preserved, got: $rangeAr", rangeAr.contains("\$0.05"))
        assertTrue("Expected \$1.05 preserved, got: $rangeAr", rangeAr.contains("\$1.05"))
    }

    // ---- B27: Display & Inline LaTeX Math Rendering ----

    @Test
    fun b27_displayAndInlineLatexMathStripRawDelimitersAndFormatUnicodeTypography() {
        val lri = '\u2066'
        val pdi = '\u2069'
        val dd = "\$\$"

        val blocks = MarkdownParser.parse(
            "المعادلة الأولى:\n${dd}x + (x + 1.00) = 1.10${dd}\n\n\\[\n\\frac{x + 1}{2} = \\sqrt{9}\n\\]",
        )
        val mathBlocks = blocks.filterIsInstance<MdBlock.Paragraph>().filter { it.isDisplayMath }
        assertEquals(2, mathBlocks.size)
        assertEquals("x + (x + 1.00) = 1.10", mathBlocks[0].text)
        assertEquals("(x + 1) / 2 = √9", LatexMathFormatter.formatToUnicode(mathBlocks[1].text))

        assertEquals(
            "α + β ≤ ∞, x² + y₀ ≠ 0, 2 × 3 = 6",
            LatexMathFormatter.formatToUnicode("""\alpha + \beta \leq \infty, x^{2} + y_{0} \neq 0, 2 \times 3 = 6"""),
        )

        val inline = buildInlineMarkdown(
            "الحل \\(2 \\times x = 0.10\\) ثم ${dd}x = 0.05${dd} وكذلك \$a + b = c\$.",
            Color.Gray,
            Color.Cyan,
        ).text
        assertFalse("Raw $$ delimiters must never leak: $inline", inline.contains(dd))
        assertFalse("Raw \\( delimiters must never leak: $inline", inline.contains("\\(") || inline.contains("\\)"))
        assertTrue(inline.contains("${lri}2 × x = 0.10$pdi"))
        assertTrue(inline.contains("${lri}x = 0.05$pdi"))
        assertTrue(inline.contains("${lri}a + b = c$pdi"))

        // Streaming IncrementalMarkdownParser keeps multi-line $$...$$ intact even across blank lines
        val inc = com.harmony.qwen4.ui.IncrementalMarkdownParser()
        val streamed = inc.parseIncremental("مقدمة\n\n${dd}\nx + 1 = 2\n\n2x = 2\n${dd}\n")
        val streamedMath = streamed.filterIsInstance<MdBlock.Paragraph>().filter { it.isDisplayMath }
        assertEquals(1, streamedMath.size)
        assertEquals("x + 1 = 2\n2x = 2", streamedMath[0].text)

        // Leading $$...$$ with trailing Arabic prose or multiple $$...$$ on one line MUST NOT drop prose!
        val trailingProseLine = "${dd}x = 0.05${dd} هي تكلفة الكرة."
        val trailingBlocks = MarkdownParser.parse(trailingProseLine)
        assertEquals(1, trailingBlocks.size)
        val trailingPara = trailingBlocks[0] as MdBlock.Paragraph
        assertFalse("Line with trailing prose must parse as normal paragraph, not display-math block", trailingPara.isDisplayMath)
        assertEquals(trailingProseLine, trailingPara.text)
        val renderedTrailing = buildInlineMarkdown(trailingPara.text, Color.Gray, Color.Cyan).text
        assertTrue(renderedTrailing.contains("${lri}x = 0.05$pdi"))
        assertTrue(renderedTrailing.contains("هي تكلفة الكرة."))
        assertFalse(renderedTrailing.contains(dd))

        val multiInlineLine = "${dd}x = 1${dd} و ${dd}y = 2${dd}"
        val multiBlocks = MarkdownParser.parse(multiInlineLine)
        assertEquals(1, multiBlocks.size)
        val multiPara = multiBlocks[0] as MdBlock.Paragraph
        assertFalse("Line with multiple $$...$$ must parse as normal paragraph", multiPara.isDisplayMath)
        val renderedMulti = buildInlineMarkdown(multiPara.text, Color.Gray, Color.Cyan).text
        assertTrue(renderedMulti.contains("${lri}x = 1$pdi"))
        assertTrue(renderedMulti.contains(" و "))
        assertTrue(renderedMulti.contains("${lri}y = 2$pdi"))
        assertFalse(renderedMulti.contains(dd))
    }
}
