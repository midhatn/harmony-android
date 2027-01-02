// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.DocumentKind
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.OfficeDocumentExtractor
import com.harmony.qwen4.ocr.WaraqaDocumentResult
import com.harmony.qwen4.office.DocxEngine
import com.harmony.qwen4.office.DocxParagraphSpec
import com.harmony.qwen4.office.DocxTableSpec
import com.harmony.qwen4.office.OfficePackageSecurity
import com.harmony.qwen4.office.PptxEngine
import com.harmony.qwen4.office.PptxSlideInput
import com.harmony.qwen4.office.XlsxEngine
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ArtifactExtractor
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.WebArtifact
import com.harmony.qwen4.ui.devInvalidPortError
import com.harmony.qwen4.ui.devV41AceImportBtn
import com.harmony.qwen4.ui.devV41SectionTitle
import com.harmony.qwen4.ui.devV41VoiceNpuSubtitle
import com.harmony.qwen4.ui.poetryBrokenPillLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class V50OfficeRtlCanvasDocsI18nUnitTest {

    private fun resolveAppFile(relPath: String): File {
        val candidates = listOf(File(relPath), File("app", relPath))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not resolve app file '$relPath' from ${File(".").absolutePath}")
    }

    private fun zipEntries(parts: Map<String, String>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, body) in parts) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun hasBalancedLriPdi(s: String): Boolean {
        var depth = 0
        for (ch in s) {
            when (ch) {
                '\u2066' -> depth++
                '\u2069' -> {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return depth == 0
    }

    // ---- B13: Mixed EN+AR DOCX & PPTX RTL + Edit Cleanup ----

    @Test
    fun b13_docxMixedEnArPreservesLtrEnglishParagraphsAndRtlListIndent() {
        val tmpDir = Files.createTempDirectory("v50_b13_docx").toFile()
        try {
            val out = File(tmpDir, "bilingual.docx")
            DocxEngine.create(
                outFile = out,
                title = "خطة مشروع هارموني",
                paragraphs = listOf(
                    DocxParagraphSpec(text = "Pure English summary with (Kotlin) and v5.0."),
                    DocxParagraphSpec(text = "ملخص عربي كامل للتنفيذ المحلي."),
                    DocxParagraphSpec(text = "نقطة عربية", isBullet = true),
                ),
                tables = listOf(
                    DocxTableSpec(
                        rows = listOf(
                            listOf("البند", "Status"),
                            listOf("النواة", "Ready"),
                        ),
                    ),
                ),
            )

            val entries = OfficePackageSecurity.readZipSafely(out)
            val docXml = String(entries.getValue("word/document.xml"), Charsets.UTF_8)
            val stylesXml = String(entries.getValue("word/styles.xml"), Charsets.UTF_8)

            // docDefaults stays bidi-neutral so LTR English paragraphs are never forced RTL
            val docDefaults = stylesXml.substringAfter("<w:docDefaults>").substringBefore("</w:docDefaults>")
            assertFalse("docDefaults must not force global <w:bidi/>", docDefaults.contains("<w:bidi"))
            assertFalse("docDefaults must not force global <w:rtl/>", docDefaults.contains("<w:rtl"))
            assertTrue("RTL document ListParagraph must indent from right", stylesXml.contains("w:right=\"360\""))

            // Extract paragraphs from word/document.xml
            val paraMatches = Regex("<w:p>.*?</w:p>").findAll(docXml).map { it.value }.toList()
            val enPara = paraMatches.first { it.contains("Pure English summary") }
            val arPara = paraMatches.first { it.contains("ملخص عربي") }
            assertFalse("Pure English paragraph in bilingual DOCX must stay LTR (no <w:bidi/>)", enPara.contains("<w:bidi"))
            assertFalse("Pure English paragraph in bilingual DOCX must stay LTR (no <w:rtl/>)", enPara.contains("<w:rtl"))
            assertTrue("Arabic paragraph in bilingual DOCX must emit <w:bidi/>", arPara.contains("<w:bidi"))
            assertTrue("Arabic paragraph in bilingual DOCX must emit <w:rtl/>", arPara.contains("<w:rtl"))

            // Replacing Arabic paragraph with pure English strips stale <w:bidi/> and <w:rtl/>
            DocxEngine.setByPath(out, "/body/p[3]", "Now replaced with English text.")
            val updatedDocXml = String(OfficePackageSecurity.readZipSafely(out).getValue("word/document.xml"), Charsets.UTF_8)
            val updatedEnPara = Regex("<w:p>.*?</w:p>").findAll(updatedDocXml)
                .map { it.value }
                .first { it.contains("Now replaced with English text.") }
            assertFalse("Replacing Arabic with English must strip stale <w:bidi/>", updatedEnPara.contains("<w:bidi"))
            assertFalse("Replacing Arabic with English must strip stale <w:rtl/>", updatedEnPara.contains("<w:rtl"))

            // Replacing English paragraph with bold Arabic emits <w:lang w:bidi="ar-SA"/>
            DocxEngine.setByPath(out, "/body/p[2]", "نص عربي غامق", bold = true)
            val boldArDocXml = String(OfficePackageSecurity.readZipSafely(out).getValue("word/document.xml"), Charsets.UTF_8)
            val boldArPara = Regex("<w:p>.*?</w:p>").findAll(boldArDocXml)
                .map { it.value }
                .first { it.contains("نص عربي غامق") }
            assertTrue("Bold Arabic edit must emit ar-SA bidi lang", boldArPara.contains("ar-SA"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun b13_pptxMixedBulletsKeepPerLineRtlAndEmitBrAndCsFontOnUpdate() {
        val tmpDir = Files.createTempDirectory("v50_b13_pptx").toFile()
        try {
            val out = File(tmpDir, "bilingual.pptx")
            PptxEngine.create(
                outFile = out,
                slides = listOf(
                    PptxSlideInput(
                        title = "Line 1\nLine 2",
                        bullets = listOf(
                            "English bullet item",
                            "نقطة عربية\nالسطر الثاني",
                        ),
                    ),
                ),
            )
            val slide1Xml = String(OfficePackageSecurity.readZipSafely(out).getValue("ppt/slides/slide1.xml"), Charsets.UTF_8)
            assertTrue("Multiline title/bullet must emit DrawingML <a:br>", slide1Xml.contains("<a:br>"))
            val paraMatches = Regex("<a:p>.*?</a:p>").findAll(slide1Xml).map { it.value }.toList()
            val enBullet = paraMatches.first { it.contains("English bullet item") }
            val arBullet = paraMatches.first { it.contains("نقطة عربية") }
            assertTrue("English bullet on mixed slide must stay algn=\"l\"", enBullet.contains("algn=\"l\""))
            assertFalse("English bullet on mixed slide must not force rtl=\"1\"", enBullet.contains("rtl=\"1\""))
            assertTrue("Arabic bullet on mixed slide must be algn=\"r\" rtl=\"1\"", arBullet.contains("algn=\"r\" rtl=\"1\""))

            // Updating English title to Arabic updates cloned rPr lang to ar-SA + adds <a:cs>
            PptxEngine.updateSlide(out, slideNumber = 1, title = "عنوان عربي محدث")
            val updatedSlide1 = String(OfficePackageSecurity.readZipSafely(out).getValue("ppt/slides/slide1.xml"), Charsets.UTF_8)
            val updatedTitleP = Regex("<a:p>.*?</a:p>").findAll(updatedSlide1)
                .map { it.value }
                .first { it.contains("عنوان عربي محدث") }
            assertTrue("Updating English shape to Arabic must set lang=\"ar-SA\"", updatedTitleP.contains("lang=\"ar-SA\""))
            assertTrue("Updating English shape to Arabic must add <a:cs>", updatedTitleP.contains("<a:cs"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    // ---- B14: Live Canvas / Artifact Arabic RTL Export & Split-Pane Parity ----

    @Test
    fun b14_arabicHtmlExportAndSandboxedPreviewInjectRtlAndLocalizeCsv() {
        val arFragment = WebArtifact(
            kind = WebArtifact.Kind.HTML,
            title = "مؤقت بومودورو",
            htmlBody = "<main><h1>مؤقت بومودورو</h1><p>ابدأ جلسة التركيز الآن.</p></main>",
        )
        val exportedFrag = ArtifactExtractor.buildExportableHtml(arFragment)
        assertTrue("Exported Arabic HTML fragment must set lang=\"ar\" dir=\"rtl\"", exportedFrag.contains("lang=\"ar\" dir=\"rtl\""))

        val arFullDoc = WebArtifact(
            kind = WebArtifact.Kind.HTML,
            title = "لوحة عربية",
            htmlBody = "<!DOCTYPE html><html lang=\"en\"><head><title>لوحة</title></head><body><h1>مرحباً بالعالم</h1></body></html>",
        )
        val exportedFull = ArtifactExtractor.buildExportableHtml(arFullDoc)
        assertTrue("Exported full Arabic HTML doc must inject dir=\"rtl\"", exportedFull.contains("dir=\"rtl\""))
        assertTrue("Exported full Arabic HTML doc must switch lang=\"en\" to lang=\"ar\"", exportedFull.contains("lang=\"ar\""))

        val sandboxedFull = ArtifactExtractor.buildSandboxedHtml(arFullDoc, isDarkTheme = true)
        assertTrue("Sandboxed full Arabic HTML doc (split-pane/dialog) must inject dir=\"rtl\"", sandboxedFull.contains("dir=\"rtl\""))
        assertTrue("Sandboxed full Arabic HTML doc must inject lang=\"ar\"", sandboxedFull.contains("lang=\"ar\""))

        val csvArt = WebArtifact(
            kind = WebArtifact.Kind.CSV,
            title = "المدن",
            htmlBody = "المدينة,السكان\nالرياض,7000000",
        )
        val arCsvHtml = ArtifactExtractor.buildSandboxedHtml(csvArt, isArabicUi = true)
        assertTrue("Arabic CSV preview must localize sort hint", arCsvHtml.contains("اضغط على أي عنوان عمود للفرز"))
        assertFalse("Arabic CSV preview must not leak English sort hint", arCsvHtml.contains("Tap any column header to sort"))
    }

    // ---- B15: Document Import Arabic Localization, OLE2 Guard, DOCX Title/CR, XLSX rPh, Non-Standard PPTX ----

    @Test
    fun b15_documentReaderAndCreativeMediaControllerRespectArabicLocale() {
        val controllerSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyCreativeMediaController.kt").readText()
        assertTrue(
            "HarmonyCreativeMediaController.attachDocumentUri must pass isArabic to DocumentReader.readFromUri",
            controllerSrc.contains("isArabic = isArabicUi"),
        )

        val csvDoc = DocumentReader.parseTextBytes(
            displayName = "data.csv",
            bytes = ("a,b\n" + (1..1005).joinToString("\n") { "$it,$it" }).toByteArray(Charsets.UTF_8),
            kind = DocumentKind.CSV,
            truncated = true,
            isArabic = true,
        )
        assertTrue("Arabic CSV truncated warning must be localized", csvDoc.warningNote.contains("تم اقتصار"))
        assertFalse("Arabic CSV warning must not leak English", csvDoc.warningNote.contains("Large CSV capped"))

        val arPdf = DocumentReader.assemblePdfDocument(
            displayName = "scan.pdf",
            totalPages = 20,
            extractedPageBlocks = emptyList(),
            extractedNonWsChars = 0,
            scannedCount = 20,
            scannedImages = emptyList(),
            runOfflineWaraqaOcr = {
                WaraqaDocumentResult(
                    pages = emptyList(),
                    markdown = "بسم الله الرحمن الرحيم",
                    totalPdfPages = 20,
                    processedPages = 8,
                    truncatedByPageCap = true,
                    totalElapsedMs = 950.0,
                    available = true,
                    error = "",
                )
            },
            isArabic = true,
        )
        assertTrue(
            "Arabic Waraqa PDF badge must be Arabic",
            arPdf.badgeText.contains("PDF ممسوح") && arPdf.badgeText.contains("صفحة"),
        )
        assertTrue("Arabic Waraqa cap warning must be Arabic", arPdf.warningNote.contains("عالجت ورقة"))
        assertFalse("Arabic Waraqa cap warning must not leak English", arPdf.warningNote.contains("processed first"))
    }

    @Test
    fun b15_officeExtractorHandlesOle2PasswordTitleCrRphAndCustomSlideNames() {
        // 1. OLE2 password-protected / legacy binary magic returns actionable error
        val ole2 = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0xA1.toByte(), 0xB1.toByte(), 0x1A, 0xE1.toByte())
        try {
            OfficeDocumentExtractor.extract(ByteArrayInputStream(ole2), OfficeDocumentExtractor.Format.DOCX)
            fail("Expected IOException for OLE2 encrypted Office file")
        } catch (e: IOException) {
            assertTrue("Expected password-protected guidance, got: ${e.message}", e.message.orEmpty().contains("password-protected"))
        }

        // 2. DOCX Title style -> # heading and <w:cr/> -> newline
        val docxBytes = zipEntries(
            mapOf(
                "word/document.xml" to """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                      <w:body>
                        <w:p><w:pPr><w:pStyle w:val="Title"/></w:pPr><w:r><w:t>My Report Title</w:t></w:r></w:p>
                        <w:p><w:r><w:t>Alpha</w:t><w:cr/><w:t>Beta</w:t></w:r></w:p>
                      </w:body>
                    </w:document>
                """.trimIndent(),
            ),
        )
        val docxRes = OfficeDocumentExtractor.extract(ByteArrayInputStream(docxBytes), OfficeDocumentExtractor.Format.DOCX)
        assertTrue("DOCX Title style must render as H1 markdown", docxRes.markdown.contains("# My Report Title"))
        assertTrue("DOCX <w:cr/> must produce newline", docxRes.markdown.contains("Alpha\nBeta"))

        // 3. XLSX <rPh> phonetic ruby runs skipped in both OfficeDocumentExtractor and XlsxEngine
        val xlsxBytes = zipEntries(
            mapOf(
                "[Content_Types].xml" to """<?xml version="1.0" encoding="UTF-8"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/></Types>""",
                "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
                "xl/workbook.xml" to """<?xml version="1.0" encoding="UTF-8"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="S1" sheetId="1" r:id="rId1"/></sheets></workbook>""",
                "xl/_rels/workbook.xml.rels" to """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>""",
                "xl/sharedStrings.xml" to """<?xml version="1.0" encoding="UTF-8"?><sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="1" uniqueCount="1"><si><t>東京</t><rPh sb="0" eb="2"><t>トウキョウ</t></rPh></si></sst>""",
                "xl/worksheets/sheet1.xml" to """<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="s"><v>0</v></c></row></sheetData></worksheet>""",
            ),
        )
        val xlsxRes = OfficeDocumentExtractor.extract(ByteArrayInputStream(xlsxBytes), OfficeDocumentExtractor.Format.XLSX)
        assertTrue("XLSX must extract base string", xlsxRes.markdown.contains("東京"))
        assertFalse("XLSX extractor must ignore <rPh> ruby text", xlsxRes.markdown.contains("トウキョウ"))
        val tmpDir = Files.createTempDirectory("v50_b15_xlsx").toFile()
        try {
            val f = File(tmpDir, "ruby.xlsx").apply { writeBytes(xlsxBytes) }
            val readJson = XlsxEngine.readRange(f, format = XlsxEngine.FORMAT_MARKDOWN)
            assertFalse("XlsxEngine must ignore <rPh> ruby text", readJson.getString("markdown").contains("トウキョウ"))
        } finally {
            tmpDir.deleteRecursively()
        }

        // 4. Non-standard PPTX slide filename retained via presentation.xml.rels
        val pptxBytes = zipEntries(
            mapOf(
                "ppt/presentation.xml" to """<?xml version="1.0" encoding="UTF-8"?><p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst></p:presentation>""",
                "ppt/_rels/presentation.xml.rels" to """<?xml version="1.0" encoding="UTF-8"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/introDeck.xml"/></Relationships>""",
                "ppt/slides/introDeck.xml" to """<?xml version="1.0" encoding="UTF-8"?><p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>Custom Named Slide OK</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>""",
            ),
        )
        val pptxRes = OfficeDocumentExtractor.extract(ByteArrayInputStream(pptxBytes), OfficeDocumentExtractor.Format.PPTX)
        assertTrue("Non-standard PPTX slide filename must be extracted", pptxRes.markdown.contains("Custom Named Slide OK"))
    }

    // ---- B16: ACTION_SEND_MULTIPLE Manifest MIME Coverage ----

    @Test
    fun b16_shareTrampolineSendMultipleSupportsPdfOfficeAndVideo() {
        val manifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        val sendMultipleBlock = manifest
            .substringAfter("android.intent.action.SEND_MULTIPLE")
            .substringBefore("</intent-filter>")
        for (mime in listOf(
            "image/*",
            "video/*",
            "text/plain",
            "application/pdf",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        )) {
            assertTrue("ACTION_SEND_MULTIPLE must declare mimeType $mime", sendMultipleBlock.contains("android:mimeType=\"$mime\""))
        }
    }

    // ---- B17: HarmonyLocalization v5.0 / Poetry / BiDi Parity ----

    @Test
    fun b17_harmonyLocalizationV50StringsPoetryLabelAndBidiMarks() {
        assertEquals("Broken", EnglishStrings.poetryBrokenPillLabel)
        assertEquals("مكسور", ArabicStrings.poetryBrokenPillLabel)

        assertTrue(EnglishStrings.devV41SectionTitle.contains("v5.0"))
        assertTrue(ArabicStrings.devV41SectionTitle.contains("v5.0"))
        assertFalse(EnglishStrings.imageGen.flux2DevSectionTitle.contains("v4.2"))
        assertFalse(ArabicStrings.imageGen.flux2DevSectionTitle.contains("v4.2"))
        assertTrue(EnglishStrings.devV41AceImportBtn.contains("q4ac_v50_gsp.bin"))
        assertTrue(ArabicStrings.devV41AceImportBtn.contains("q4ac_v50_gsp.bin"))
        assertTrue(EnglishStrings.mcp.pcPresetSubtitle.contains("harmony_mcp"))
        assertFalse(EnglishStrings.mcp.pcPresetSubtitle.contains("gemini-pc-mcp"))
        assertTrue(ArabicStrings.mcp.pcPresetSubtitle.contains("harmony_mcp"))
        assertFalse(ArabicStrings.mcp.pcPresetSubtitle.contains("gemini-pc-mcp"))

        val arBidiChecked = listOf(
            ArabicStrings.bannerDisableApiBeforeClearKey,
            ArabicStrings.searxngUrlHelper,
            ArabicStrings.tavilyApiKeyHelper,
            ArabicStrings.devV41VoiceNpuSubtitle,
            ArabicStrings.devInvalidPortError,
        )
        for (s in arBidiChecked) {
            assertTrue("Arabic string ending with Latin/digit + '.' must terminate with RLM: $s", s.endsWith("\u200F"))
            assertTrue("Arabic string must have balanced LRI/PDI isolates: $s", hasBalancedLriPdi(s))
        }
    }
}
