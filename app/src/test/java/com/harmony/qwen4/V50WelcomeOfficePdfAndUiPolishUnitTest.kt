// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.SlashCommand
import com.harmony.qwen4.engine.ImageHandoffPhase
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.office.DocxParagraphSpec
import com.harmony.qwen4.office.DocxTableSpec
import com.harmony.qwen4.office.OfficeDocumentToolset
import com.harmony.qwen4.office.OfficeFormat
import com.harmony.qwen4.office.OfficePackageSecurity
import com.harmony.qwen4.office.OfficeTouchedFile
import com.harmony.qwen4.office.PdfEngine
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.ImageGenerationUiState
import com.harmony.qwen4.ui.PendingEphemeralBatch
import com.harmony.qwen4.ui.clearImageGenStateForJob
import com.harmony.qwen4.ui.devV5Taef2PreviewSubtitle
import com.harmony.qwen4.ui.devV5Taef2PreviewTitle
import com.harmony.qwen4.ui.formatImageGenPhaseLabel
import com.harmony.qwen4.ui.imageLivePreviewTaef2Badge
import com.harmony.qwen4.ui.imageUpscalingInProgressLabel
import com.harmony.qwen4.ui.resolveImageProgressPhase
import com.harmony.qwen4.ui.shouldWriteProgressToMessageImageGenState
import com.harmony.qwen4.ui.starterDocsPrefix
import com.harmony.qwen4.ui.starterDocsSubtitle
import com.harmony.qwen4.ui.starterDocsTitle
import com.harmony.qwen4.ui.starterImagePrefix
import com.harmony.qwen4.ui.starterImageSubtitle
import com.harmony.qwen4.ui.starterImageTitle
import com.harmony.qwen4.ui.starterPptxPrefix
import com.harmony.qwen4.ui.starterPptxSubtitle
import com.harmony.qwen4.ui.starterPptxTitle
import com.harmony.qwen4.ui.starterQuranSubtitle
import com.harmony.qwen4.ui.starterQuranTitle
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Regression verification for Harmony v5.0.1 live QA fixes:
 * - B28: Flagship 2x2 Welcome Screen tiles (PowerPoint, PDF/Word/Excel, Quran & Hifz, Create Image)
 *   + Real offline `.pdf` creation in [OfficeDocumentToolset] / [PdfEngine] + Open/Share artifact card
 * - B29: Consumer UI removal of internal `TAEF2` jargon (`"Preview"` / `"معاينة"`)
 * - B30: Dedicated `4× Upscale` progress phase (`"Upscaling 4×…"` / `"جارٍ التكبير 4×…"`)
 */
class V50WelcomeOfficePdfAndUiPolishUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("..", "app/$relativePath"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // =========================================================================
    // 1. B28 Part A — Welcome Screen 2x2 Flagship Tiles (EN & AR RTL)
    // =========================================================================

    @Test
    fun b28WelcomeScreenFlagshipTilesAreBilingualNonDuplicateAndRouteCleanly() {
        // English flagship 2x2 tiles
        assertEquals("Create PowerPoint", EnglishStrings.starterPptxTitle)
        assertTrue(EnglishStrings.starterPptxSubtitle.contains(".pptx"))
        assertEquals("Create PDF, Word & Excel", EnglishStrings.starterDocsTitle)
        assertTrue(EnglishStrings.starterDocsSubtitle.contains(".pdf"))
        assertEquals("Quran & Hifz", EnglishStrings.starterQuranTitle)
        assertEquals("Create Image", EnglishStrings.starterImageTitle)

        // Arabic flagship 2x2 tiles
        assertTrue(ArabicStrings.starterPptxTitle.contains("PowerPoint"))
        assertTrue(OfficePackageSecurity.containsArabicScript(ArabicStrings.starterPptxTitle))
        assertTrue(OfficePackageSecurity.containsArabicScript(ArabicStrings.starterDocsTitle))
        assertTrue(ArabicStrings.starterDocsTitle.contains("PDF"))
        assertEquals("القرآن والتسميع", ArabicStrings.starterQuranTitle)
        assertEquals("توليد صورة", ArabicStrings.starterImageTitle)

        // Prefilled prompts MUST reliably trigger their respective offline tool/image pipelines!
        assertTrue(
            "EN PPTX prefix must activate Office tools",
            OfficeDocumentToolset.shouldExposeToolsForTurn(EnglishStrings.starterPptxPrefix + "AI on Android"),
        )
        assertTrue(
            "AR PPTX prefix must activate Office tools",
            OfficeDocumentToolset.shouldExposeToolsForTurn(ArabicStrings.starterPptxPrefix + "الذكاء الاصطناعي"),
        )
        assertTrue(
            "EN PDF prefix must activate Office tools",
            OfficeDocumentToolset.shouldExposeToolsForTurn(EnglishStrings.starterDocsPrefix + "Q4 results"),
        )
        assertTrue(
            "AR PDF prefix must activate Office tools",
            OfficeDocumentToolset.shouldExposeToolsForTurn(ArabicStrings.starterDocsPrefix + "نتائج الربع الرابع"),
        )
        assertNotNull(
            "EN Create Image prefix must activate offline image generation intent",
            ImageOrchestrator.detectUserImageIntent(
                prompt = EnglishStrings.starterImagePrefix + "a desert sunset oasis",
                hasAttachedPhoto = false,
                latestGeneratedImageRef = null,
            ),
        )
        assertNotNull(
            "AR Create Image prefix must activate offline image generation intent",
            ImageOrchestrator.detectUserImageIntent(
                prompt = ArabicStrings.starterImagePrefix + "واحة صحراوية عند الغروب",
                hasAttachedPhoto = false,
                latestGeneratedImageRef = null,
            ),
        )

        // SlashCommand.SNAP MUST remain intact (still references starterSnapTitle)
        assertEquals("Snap & Ask", EnglishStrings.starterSnapTitle)
        assertEquals("صوّر واسأل", ArabicStrings.starterSnapTitle)
        assertTrue(ArabicStrings.localizeSlashCommand(SlashCommand.SNAP).first.isNotBlank())

        // ChatScreen.kt EmptyChatStarterView wires all 4 flagship tiles + direct 1-tap Quran Hifz launch
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText(Charsets.UTF_8)
        val starterBlock = chatSrc.substringAfter("private fun EmptyChatStarterView(")
            .substringBefore("private fun StarterActionTile(")
        assertTrue(starterBlock.contains("strings.starterPptxTitle"))
        assertTrue(starterBlock.contains("strings.starterDocsTitle"))
        assertTrue(starterBlock.contains("strings.starterQuranTitle"))
        assertTrue(starterBlock.contains("strings.starterImageTitle"))
        assertTrue(starterBlock.contains("onOpenQuranHifz"))
        assertFalse("Removed Snap & Ask from EmptyChatStarterView", starterBlock.contains("starterSnapTitle"))
        assertFalse("Removed Ask about a photo from EmptyChatStarterView", starterBlock.contains("starterPhotoTitle"))
        assertFalse("Removed Explain simply from EmptyChatStarterView", starterBlock.contains("starterExplainTitle"))

        val callSite = chatSrc.substringAfter("EmptyChatStarterView(").substringBefore(") {")
        assertTrue(
            "Quran & Hifz tile must launch vm.openQuranHifz(state.lastMushafPassage) directly",
            callSite.contains("vm.openQuranHifz(state.lastMushafPassage)"),
        )
    }

    // =========================================================================
    // 2. B28 Part B — Real Offline .pdf Creation, Arabic RTL, Validation & Card
    // =========================================================================

    @Test
    fun b28PdfEngineAndOfficeToolsetCreateInspectValidateEnglishAndArabicRtlPdfs() {
        val ws = tempFolder.newFolder("pdf_office_ws")
        val touched = mutableListOf<OfficeTouchedFile>()
        val toolset = OfficeDocumentToolset(
            workspaceDirProvider = { ws },
            onFileTouched = { touched += it },
        )

        // OpenAI schema & Qwen prompt advertise .pdf cleanly
        val prompt = toolset.buildQwenToolSystemPrompt()
        assertTrue(prompt.contains(".pdf"))

        // 1. Create English multi-section + table .pdf via Qwen4 <tool_call>
        val enCreateCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_create","arguments":{"file":"quarterly_brief.pdf","title":"Q4 Engineering Brief","paragraphs":[{"text":"Executive Summary","heading_level":1},{"text":"100% offline PDF export with zero cloud calls.","is_bullet":true},{"text":"Multi-page A4 layout with tables & RTL support.","is_bullet":true}],"tables":[{"rows":[["Metric","Value"],["Latency","14 ms"],["Offline","100%"]],"header_bold":true}]}}</tool_call>""",
        )[0]
        val enOut = toolset.execute(enCreateCall)
        assertFalse("EN PDF creation must succeed: ${enOut.textSummary}", enOut.isError)
        val enJson = JSONObject(enOut.textSummary)
        assertTrue(enJson.getBoolean("ok"))
        assertEquals("pdf", enJson.getString("format"))
        assertEquals("application/pdf", enJson.getString("mime_type"))
        assertTrue(enJson.getBoolean("validated"))

        val enPdf = File(ws, "quarterly_brief.pdf")
        assertTrue(enPdf.isFile && enPdf.length() > 200L)
        val enBytes = enPdf.readBytes()
        val enAscii = String(enBytes, StandardCharsets.ISO_8859_1)
        assertTrue("Must begin with %PDF-1.4", enAscii.startsWith("%PDF-1.4"))
        assertTrue("Must end with %%EOF", enAscii.trimEnd().endsWith("%%EOF"))
        assertTrue("Must include valid xref table", enAscii.contains("xref\n0 "))
        assertTrue("OfficePackageSecurity.validateFile must accept created PDF", OfficePackageSecurity.validateFile(enPdf).ok)

        // 2. Create Arabic RTL + mixed English .pdf via PdfEngine & verify UTF-16BE metadata/text + RTL detection
        val arPdf = File(ws, "تقرير_أداء.pdf")
        val arBytesWritten = PdfEngine.create(
            outFile = arPdf,
            title = "تقرير الأداء للربع الرابع 2026",
            paragraphs = listOf(
                DocxParagraphSpec(text = "الملخص التنفيذي", headingLevel = 1),
                DocxParagraphSpec(text = "يعمل هارموني 100% دون إنترنت مع دعم كامل للغة العربية.", isBullet = true),
            ),
            tables = listOf(
                DocxTableSpec(
                    rows = listOf(
                        listOf("البند", "القيمة"),
                        listOf("الخصوصية", "100% محلي"),
                    ),
                ),
            ),
        )
        assertTrue(arBytesWritten > 200L)
        assertTrue(OfficePackageSecurity.validateFile(arPdf).ok)

        val arInspectCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_inspect","arguments":{"file":"تقرير_أداء.pdf","mode":"outline"}}</tool_call>""",
        )[0]
        val arInspect = JSONObject(toolset.execute(arInspectCall).textSummary)
        assertTrue(arInspect.getBoolean("ok"))
        assertEquals("pdf", arInspect.getString("format"))
        assertTrue("Arabic PDF must auto-detect RTL", arInspect.getBoolean("rtl_detected"))
        assertEquals("تقرير الأداء للربع الرابع 2026", arInspect.getString("title"))
        assertTrue(arInspect.getInt("page_count") >= 1)

        val arReadCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_read","arguments":{"file":"تقرير_أداء.pdf"}}</tool_call>""",
        )[0]
        val arRead = JSONObject(toolset.execute(arReadCall).textSummary)
        assertTrue(arRead.getBoolean("ok"))
        assertTrue(arRead.getString("text").contains("يعمل هارموني 100% دون إنترنت"))

        // 2b. Multi-page PDF pagination + body-string fallback + exact xref byte-offset verification
        val longParagraphs = (1..75).map { idx ->
            "Paragraph $idx: Harmony offline PDF generation wraps and paginates multi-page A4 documents deterministically."
        }
        val multiPagePdf = File(ws, "multi_page.pdf")
        PdfEngine.create(
            outFile = multiPagePdf,
            title = "Multi-Page Report",
            paragraphs = longParagraphs.map { DocxParagraphSpec(text = it) },
        )
        assertTrue(OfficePackageSecurity.validateFile(multiPagePdf).ok)
        val multiInspect = PdfEngine.inspect(multiPagePdf)
        assertTrue("75 paragraphs must span >= 2 A4 pages", multiInspect.getInt("page_count") >= 2)
        // Verify startxref points to exact "xref" byte offset in file!
        val multiBytes = multiPagePdf.readBytes()
        val multiLatin = String(multiBytes, StandardCharsets.ISO_8859_1)
        val startXrefOffset = Regex("startxref\\s+(\\d+)").find(multiLatin)!!.groupValues[1].toInt()
        assertEquals("xref", String(multiBytes, startXrefOffset, 4, StandardCharsets.ISO_8859_1))

        val bodyFallbackCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_create","arguments":{"file":"note.pdf","title":"Quick Note","body":"Line one\nLine two"}}</tool_call>""",
        )[0]
        val bodyFallbackOut = toolset.execute(bodyFallbackCall)
        assertFalse("PDF body fallback must succeed: ${bodyFallbackOut.textSummary}", bodyFallbackOut.isError)
        assertTrue(PdfEngine.read(File(ws, "note.pdf")).getString("text").contains("Line two"))

        // 3. office_list_files lists all generated .pdf files
        val listCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_list_files","arguments":{}}</tool_call>""",
        )[0]
        val listJson = JSONObject(toolset.execute(listCall).textSummary)
        assertEquals(4, listJson.getInt("count"))

        // 4. office_edit & office_search_replace return clear export-only error on .pdf (no crash/corruption)
        val editPdfCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_edit","arguments":{"file":"quarterly_brief.pdf","op":"append_paragraph","text":"nope"}}</tool_call>""",
        )[0]
        val editPdfOut = toolset.execute(editPdfCall)
        assertTrue(editPdfOut.isError)
        assertTrue(editPdfOut.textSummary.contains("export-only"))

        // 5. Security: reject traversal & forged non-PDF bytes masquerading as .pdf
        val traversalCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_create","arguments":{"file":"../escape.pdf","title":"Bad"}}</tool_call>""",
        )[0]
        assertTrue(toolset.execute(traversalCall).isError)

        val fakePdf = File(ws, "fake.pdf").apply { writeText("not a pdf at all") }
        assertFalse(OfficePackageSecurity.validateFile(fakePdf).ok)

        // 6. .q4pc cache preservation: PDF creation intent matches, casual/reading PDF queries do NOT!
        assertTrue(OfficeDocumentToolset.shouldExposeToolsForTurn("Create a PDF document about solar energy"))
        assertTrue(OfficeDocumentToolset.shouldExposeToolsForTurn("Export this report to PDF"))
        assertTrue(OfficeDocumentToolset.shouldExposeToolsForTurn("أنشئ ملف PDF عن الطاقة الشمسية"))
        assertFalse(OfficeDocumentToolset.shouldExposeToolsForTurn("What is a PDF?"))
        assertFalse(
            "Attaching an external PDF to read must NOT pollute .q4pc prefix cache with Office tools",
            OfficeDocumentToolset.shouldExposeToolsForTurn(
                userPrompt = "Summarize this document",
                attachedOfficeFileNames = listOf("textbook.pdf"),
            ),
        )
        assertFalse(
            HarmonyViewModel.hasConversationOfficeContext(
                listOf(ChatMessage(role = "user", content = "Summarize", attachmentLabels = listOf("textbook.pdf"))),
            ),
        )
        assertTrue(
            HarmonyViewModel.hasConversationOfficeContext(
                listOf(ChatMessage(role = "assistant", officeArtifactPaths = listOf(enPdf.absolutePath))),
            ),
        )

        // 7. Artifact card wires Open (ACTION_VIEW + FLAG_GRANT_READ_URI_PERMISSION) + Share + PDF icon + bilingual strings
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText(Charsets.UTF_8)
        assertTrue(chatSrc.contains("Icons.Default.PictureAsPdf"))
        assertTrue(chatSrc.contains("Intent(Intent.ACTION_VIEW)"))
        assertTrue(chatSrc.contains("officeDocOpenBtn"))
        assertEquals("Open", EnglishStrings.files.officeDocOpenBtn)
        assertEquals("فتح", ArabicStrings.files.officeDocOpenBtn)
        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText(Charsets.UTF_8)
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText(Charsets.UTF_8)
        for (key in listOf("office_doc_open_btn", "office_doc_open_failed_toast", "office_doc_pdf_label")) {
            assertTrue("Missing $key in values/strings.xml", enXml.contains("name=\"$key\""))
            assertTrue("Missing $key in values-ar/strings.xml", arXml.contains("name=\"$key\""))
        }
    }

    // =========================================================================
    // 3. B29 — Consumer UI removes internal TAEF2 jargon ("Preview" / "معاينة")
    // =========================================================================

    @Test
    fun b29ConsumerImagePreviewStringsStripTaef2JargonWhileKeepingDevSearchKeyword() {
        assertEquals("Preview", EnglishStrings.imageLivePreviewTaef2Badge)
        assertEquals("معاينة", ArabicStrings.imageLivePreviewTaef2Badge)
        assertEquals("Live Step-by-Step Image Preview", EnglishStrings.devV5Taef2PreviewTitle)
        assertEquals("معاينة مباشرة خطوة بخطوة", ArabicStrings.devV5Taef2PreviewTitle)

        listOf(EnglishStrings, ArabicStrings).forEach { s ->
            assertFalse("Badge must not expose TAEF2", s.imageLivePreviewTaef2Badge.contains("TAEF2", ignoreCase = true))
            assertFalse("Dev title must not expose TAEF2", s.devV5Taef2PreviewTitle.contains("TAEF2", ignoreCase = true))
            assertFalse("Dev subtitle must not expose TAEF2", s.devV5Taef2PreviewSubtitle.contains("taef2", ignoreCase = true))
        }

        val searchSupport = resolveAppFile("src/main/java/com/harmony/qwen4/ui/PocketAgentUxSupport.kt").readText(Charsets.UTF_8)
        assertTrue("Search keyword index keeps taef2 discoverable", searchSupport.contains("\"taef2\""))
    }

    // =========================================================================
    // 4. B30 — 4x Upscale Progress Label ("Upscaling 4×…" / "جارٍ التكبير 4×…")
    // =========================================================================

    @Test
    fun b30Upscale4xShowsDedicatedUpscalingLabelNeverCreatingImageStep0Of1() {
        // 1. PendingEphemeralBatch(isUpscaleOnly = true) MUST NOT write "Creating image (step 0/1)..." to m.imageGenState
        val upscalePending = PendingEphemeralBatch(
            jobId = "upscale4x_abc123",
            messageId = "msg-1",
            aspectRatio = "1:1",
            resultDeferred = CompletableDeferred(),
            onProgress = { _, _, _, _, _ -> },
            isUpscaleOnly = true,
        )
        assertFalse(
            "Upscale-only batch must skip writing progress onto m.imageGenState",
            shouldWriteProgressToMessageImageGenState(upscalePending, upscalePending.jobId),
        )
        val genPending = PendingEphemeralBatch(
            jobId = "img_gen_999",
            messageId = "msg-2",
            aspectRatio = "1:1",
            resultDeferred = CompletableDeferred(),
            onProgress = { _, _, _, _, _ -> },
            isUpscaleOnly = false,
        )
        assertTrue(
            "Normal image generation batch must continue updating m.imageGenState",
            shouldWriteProgressToMessageImageGenState(genPending, genPending.jobId),
        )

        // 2. clearImageGenStateForJob (run in upscaleGeneratedImage4x finally) MUST clear stale imageGenState
        val staleMsg = ChatMessage(
            id = "msg-1",
            role = "assistant",
            imageGenState = ImageGenerationUiState(
                jobId = "upscale4x_abc123",
                phase = ImageGenPhase.CREATING_IMAGE,
                step = 0,
                totalSteps = 1,
            ),
        )
        assertNull(
            "Finally cleanup MUST clear imageGenState for completed/failed upscale job",
            clearImageGenStateForJob(staleMsg, "upscale4x_abc123").imageGenState,
        )
        assertNotNull(
            "Finally cleanup MUST leave an unrelated jobId untouched",
            clearImageGenStateForJob(staleMsg, "other_job_id").imageGenState,
        )

        // 3. Defense-in-depth phase mapping & localized EN/AR upscaling labels
        assertEquals(
            ImageGenPhase.UPSCALING_4X,
            resolveImageProgressPhase(ImageHandoffPhase.RUNNING_IMAGE.wire, isUpscaleJob = true),
        )
        assertEquals(
            ImageGenPhase.UPSCALING_4X,
            resolveImageProgressPhase(ImageHandoffPhase.SUSPENDING_ENGINE.wire, isUpscaleJob = true),
        )
        assertEquals(
            ImageGenPhase.CREATING_IMAGE,
            resolveImageProgressPhase(ImageHandoffPhase.RUNNING_IMAGE.wire, isUpscaleJob = false),
        )

        val upscaleState = ImageGenerationUiState(
            jobId = "upscale4x_abc123",
            phase = ImageGenPhase.UPSCALING_4X,
            step = 0,
            totalSteps = 1,
        )
        val enLabel = formatImageGenPhaseLabel(upscaleState, EnglishStrings)
        val arLabel = formatImageGenPhaseLabel(upscaleState, ArabicStrings)
        assertEquals("Upscaling 4×…", enLabel)
        assertEquals("جارٍ التكبير 4×…", arLabel)
        assertEquals("Upscaling 4×…", EnglishStrings.imageUpscalingInProgressLabel)
        assertEquals("جارٍ التكبير 4×…", ArabicStrings.imageUpscalingInProgressLabel)
        assertFalse(enLabel.contains("Creating image", ignoreCase = true))
        assertFalse(enLabel.contains("0/1"))
        assertFalse(arLabel.contains("0/1"))
    }

    // =========================================================================
    // 5. B31 — Brush Inpaint Dialog Layout & Zero PSNR/FLUX.2 Consumer Jargon
    // =========================================================================

    @Test
    fun b31BrushInpaintDialogRemovesResearchJargonAndProtectsScrollPadding() {
        val en = EnglishStrings.imageGen
        val ar = ArabicStrings.imageGen
        assertEquals("Brush Inpaint", en.flux2InpaintTitle)
        assertEquals("تعديل بالفرشاة", ar.flux2InpaintTitle)
        assertEquals("Keep unpainted areas unchanged", en.flux2SnapbackTitle)
        assertEquals("الحفاظ على المناطق غير المحددة كما هي", ar.flux2SnapbackTitle)

        val consumerStrings = listOf(
            en.flux2InpaintTitle,
            en.flux2InpaintSubtitle,
            en.flux2SnapbackTitle,
            en.flux2SnapbackSubtitle,
            en.flux2InpaintStartedToast,
            en.flux2MaskCoverageBadge(isArabic = false, maskedPct = 12, snapbackLocked = true),
            ar.flux2InpaintTitle,
            ar.flux2InpaintSubtitle,
            ar.flux2SnapbackTitle,
            ar.flux2SnapbackSubtitle,
            ar.flux2InpaintStartedToast,
            ar.flux2MaskCoverageBadge(isArabic = true, maskedPct = 12, snapbackLocked = true),
        )
        for (s in consumerStrings) {
            assertFalse("Consumer Inpaint UI must not expose PSNR jargon: '$s'", s.contains("PSNR", ignoreCase = true))
            assertFalse("Consumer Inpaint UI must not expose FLUX.2 jargon: '$s'", s.contains("FLUX.2", ignoreCase = true))
            assertFalse("Consumer Inpaint UI must not expose Snapback jargon: '$s'", s.contains("Snapback", ignoreCase = true))
        }

        val sheetSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/Flux2InpaintEditorSheet.kt").readText(Charsets.UTF_8)
        assertTrue("Inpaint dialog must apply imePadding()", sheetSrc.contains(".imePadding()"))
        assertTrue("Inpaint dialog must add bottom scroll padding", sheetSrc.contains(".padding(bottom = 12.dp)"))
    }
}
