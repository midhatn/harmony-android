// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.OfficeDocumentExtractor
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.office.DocxEngine
import com.harmony.qwen4.office.DocxParagraphSpec
import com.harmony.qwen4.office.DocxTableSpec
import com.harmony.qwen4.office.OfficeDocumentToolset
import com.harmony.qwen4.office.OfficeFormat
import com.harmony.qwen4.office.OfficePackageSecurity
import com.harmony.qwen4.office.OfficeSecurityException
import com.harmony.qwen4.office.OfficeTouchedFile
import com.harmony.qwen4.office.PptxEngine
import com.harmony.qwen4.office.PptxSlideInput
import com.harmony.qwen4.office.XlsxEngine
import com.harmony.qwen4.office.XlsxSheetInput
import com.harmony.qwen4.studio.PptxStructuralValidator
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Comprehensive unit tests for Harmony's native pure-Kotlin OOXML Office document engine &
 * agent toolset (`.docx`, `.xlsx`, `.pptx`) extrapolated from `iOfficeAI/OfficeCLI`:
 * - Full create -> inspect -> read -> edit -> re-read -> validate round-trips
 * - Cross-run Word search/replace, template merge, Excel formula eval, PowerPoint notes
 * - Strict ZIP-bomb, zip-slip, XXE (UTF-8 + UTF-16), workspace sandbox & atomic rollback guards
 * - XML special-character escaping & full Arabic UTF-8 + RTL OOXML round-trip
 * - Qwen4 `<tool_call>` dispatcher integration, EN+AR string parity, and zero extra permissions
 */
class OfficeDocumentToolsUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun buildRawZip(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, bytes) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    // =========================================================================
    // 1. Word (.docx) Full Round-Trip + Cross-Run Search/Replace + Merge
    // =========================================================================

    @Test
    fun docxCreateInspectReadEditCrossRunSearchReplaceAndTemplateMergeRoundTrip() {
        val docFile = File(tempFolder.root, "quarterly_report.docx")

        // Create
        val size = DocxEngine.create(
            outFile = docFile,
            title = "Q4 Executive Report",
            paragraphs = listOf(
                DocxParagraphSpec(text = "Overview", headingLevel = 1),
                DocxParagraphSpec(text = "Revenue grew 25% in Q4 with draft targets exceeded."),
                DocxParagraphSpec(text = "Launch v3.0.2 on schedule", isBullet = true),
            ),
            tables = listOf(
                DocxTableSpec(
                    rows = listOf(
                        listOf("Region", "Revenue", "Status"),
                        listOf("MENA", "1,250,000", "Draft"),
                        listOf("Europe", "980,000", "Final"),
                    ),
                ),
            ),
        )
        assertTrue(size > 500L)

        // Structural OOXML validation
        val validation = OfficePackageSecurity.validateFile(docFile)
        assertTrue("Generated DOCX must pass validation: ${validation.errors}", validation.ok)
        assertEquals(OfficeFormat.DOCX, validation.format)
        assertTrue(validation.partCount >= 7)

        // Inspect outline & stats
        val outline = DocxEngine.inspect(docFile)
        assertEquals(4, outline.paragraphCount)
        assertEquals(1, outline.tableCount)
        assertTrue(outline.wordCount >= 18)
        assertEquals(2, outline.headings.size) // Title + Heading1
        assertTrue(outline.outlineText.contains("/body/p[2] [Heading1]: Overview"))
        assertTrue(outline.outlineText.contains("/body/tbl[1] [Table 3x3]"))

        // Read by structured paths
        val bodyRead = DocxEngine.read(docFile, "/body")
        assertEquals(4, bodyRead.getInt("total_paragraphs"))
        assertEquals(1, bodyRead.getInt("total_tables"))
        assertTrue(bodyRead.getString("markdown").contains("# Q4 Executive Report"))
        assertTrue(bodyRead.getString("markdown").contains("| MENA | 1,250,000 | Draft |"))

        val cellRead = DocxEngine.read(docFile, "/body/tbl[1]/tr[2]/tc[1]")
        assertEquals("MENA", cellRead.getString("text"))

        // Append paragraph + edit cell + remove row
        val appendedPath = DocxEngine.appendParagraph(
            docFile,
            DocxParagraphSpec(text = "Client: {{client}} — Approved: {{status}}"),
        )
        assertEquals("/body/p[5]", appendedPath)

        DocxEngine.setByPath(docFile, "/body/tbl[1]/tr[2]/tc[3]", "Approved", bold = true)
        assertEquals("Approved", DocxEngine.read(docFile, "/body/tbl[1]/tr[2]/tc[3]").getString("text"))

        DocxEngine.setByPath(docFile, "/body/p[3]", "Revenue grew 28% in Q4 with draft targets exceeded.")
        assertTrue(DocxEngine.read(docFile, "/body/p[3]").getString("text").contains("28%"))

        // Search & replace (case-insensitive)
        val sr = DocxEngine.searchReplace(docFile, find = "draft", replace = "verified", caseSensitive = false)
        assertEquals(1, sr.replacedCount)
        assertTrue(DocxEngine.read(docFile, "/body/p[3]").getString("text").contains("verified"))

        // Remove last table row
        assertTrue(DocxEngine.removeByPath(docFile, "/body/tbl[1]/tr[3]"))
        assertEquals(2, DocxEngine.read(docFile, "/body/tbl[1]").getInt("row_count"))

        // Template merge into new file
        val mergedFile = File(tempFolder.root, "quarterly_merged.docx")
        val mergeRes = DocxEngine.mergeTemplate(
            templateFile = docFile,
            outFile = mergedFile,
            variables = mapOf("client" to "Acme Corp", "status" to "YES"),
        )
        assertEquals(2, mergeRes.replacedCount)
        assertEquals("Client: Acme Corp — Approved: YES", DocxEngine.read(mergedFile, "/body/p[5]").getString("text"))
        assertTrue(OfficePackageSecurity.validateFile(mergedFile).ok)

        // Verify cross-compatibility with Harmony's existing OfficeDocumentExtractor
        val extracted = mergedFile.inputStream().use { OfficeDocumentExtractor.extract(it, OfficeDocumentExtractor.Format.DOCX) }
        assertTrue(extracted.markdown.contains("Client: Acme Corp — Approved: YES"))
        assertTrue(extracted.markdown.contains("| MENA | 1,250,000 | Approved |"))

        // Cross-run fragmented search/replace test (<w:r><w:t>Split</w:t></w:r><w:r><w:t>Token</w:t></w:r>)
        val splitDocx = File(tempFolder.root, "split_runs.docx")
        val splitDocXml = """
            <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p>
                  <w:r><w:t>Hello </w:t></w:r>
                  <w:r><w:t>Split</w:t></w:r>
                  <w:r><w:t>Token</w:t></w:r>
                  <w:r><w:t> world</w:t></w:r>
                </w:p>
              </w:body>
            </w:document>
        """.trimIndent()
        val entries = OfficePackageSecurity.readZipSafely(docFile)
        entries["word/document.xml"] = splitDocXml.toByteArray(Charsets.UTF_8)
        OfficePackageSecurity.writeZipAtomically(splitDocx, entries)

        val splitRes = DocxEngine.searchReplace(splitDocx, find = "SplitToken", replace = "UnifiedToken")
        assertEquals(1, splitRes.replacedCount)
        assertEquals("Hello UnifiedToken world", DocxEngine.read(splitDocx, "/body/p[1]").getString("text"))
    }

    // =========================================================================
    // 2. Excel (.xlsx) Full Round-Trip + Formulas + Multi-Sheet
    // =========================================================================

    @Test
    fun xlsxCreateInspectReadFormulasSetCellsAppendRowsAddSheetAndSearchReplaceRoundTrip() {
        val xlsxFile = File(tempFolder.root, "budget.xlsx")

        XlsxEngine.create(
            outFile = xlsxFile,
            sheets = listOf(
                XlsxSheetInput(
                    name = "Q4 Budget",
                    rows = listOf(
                        listOf("Item", "Cost", "Approved"),
                        listOf("Servers", 1200, true),
                        listOf("Storage", 800, true),
                        listOf("Network", 500, false),
                        listOf("Total", "=SUM(B2:B4)", ""),
                        listOf("Average", "=AVERAGE(B2:B4)", ""),
                    ),
                ),
            ),
        )

        val validation = OfficePackageSecurity.validateFile(xlsxFile)
        assertTrue("Generated XLSX must pass validation: ${validation.errors}", validation.ok)
        assertEquals(OfficeFormat.XLSX, validation.format)

        // Inspect
        val inspected = XlsxEngine.inspect(xlsxFile)
        assertEquals(1, inspected.getInt("sheet_count"))
        val sh0 = inspected.getJSONArray("sheets").getJSONObject(0)
        assertEquals("Q4 Budget", sh0.getString("name"))
        assertEquals("A1:C6", sh0.getString("dimension"))
        assertEquals(2, sh0.getInt("formulas"))

        // Read & verify cached formula auto-evaluation (explicit full format for multi-view round-trip check)
        val rangeRead = XlsxEngine.readRange(xlsxFile, sheetSelector = "Q4 Budget", rangeA1 = "A1:C6", format = XlsxEngine.FORMAT_FULL)
        val rows = rangeRead.getJSONArray("rows")
        assertEquals(6, rows.length())
        assertEquals("2500", rows.getJSONArray(4).getString(1))
        assertTrue(rows.getJSONArray(5).getString(1).startsWith("833.33"))
        assertTrue(rangeRead.getString("csv").contains("Servers,1200,TRUE"))
        assertTrue(rangeRead.getString("markdown").contains("| Total | 2500 |"))

        // Update cell B3 -> 1300 and verify formula B5 recalculates from 2500 -> 3000!
        XlsxEngine.setCells(
            file = xlsxFile,
            sheetSelector = "Q4 Budget",
            cells = mapOf("B3" to 1300, "D1" to "DoubleTotal", "D2" to "=B5*2"),
        )
        val afterSet = XlsxEngine.readRange(xlsxFile, rangeA1 = "Q4 Budget!A1:D6", format = XlsxEngine.FORMAT_ROWS)
        assertEquals("3000", afterSet.getJSONArray("rows").getJSONArray(4).getString(1))
        assertEquals("6000", afterSet.getJSONArray("rows").getJSONArray(1).getString(3))

        // Append rows + add second sheet
        val appRes = XlsxEngine.appendRows(
            file = xlsxFile,
            sheetSelector = "Q4 Budget",
            rows = listOf(listOf("Contingency", 250, true)),
        )
        assertEquals(7, appRes.getInt("start_row"))

        XlsxEngine.addSheet(
            file = xlsxFile,
            sheetInput = XlsxSheetInput(
                name = "Summary",
                rows = listOf(
                    listOf("Metric", "Value"),
                    listOf("Status", "Draft Plan"),
                ),
            ),
        )
        assertEquals(2, XlsxEngine.inspect(xlsxFile).getInt("sheet_count"))

        // Search & replace
        val sr = XlsxEngine.searchReplace(xlsxFile, find = "Draft", replace = "Final")
        assertEquals(1, sr.getInt("replaced"))
        val summaryRead = XlsxEngine.readRange(xlsxFile, rangeA1 = "/Summary/A1:B2", format = XlsxEngine.FORMAT_ROWS)
        assertEquals("Final Plan", summaryRead.getJSONArray("rows").getJSONArray(1).getString(1))

        // Re-validate + verify existing OfficeDocumentExtractor reads both sheets cleanly
        assertTrue(OfficePackageSecurity.validateFile(xlsxFile).ok)
        val extracted = xlsxFile.inputStream().use { OfficeDocumentExtractor.extract(it, OfficeDocumentExtractor.Format.XLSX) }
        assertTrue(extracted.markdown.contains("## Sheet: Q4 Budget"))
        assertTrue(extracted.markdown.contains("## Sheet: Summary"))
        assertTrue(extracted.markdown.contains("Final Plan"))
    }

    // =========================================================================
    // 3. PowerPoint (.pptx) Full Round-Trip + Notes + Structural Validation
    // =========================================================================

    @Test
    fun pptxCreateInspectReadNotesAddUpdateRemoveSlideAndSearchReplaceRoundTrip() {
        val pptxFile = File(tempFolder.root, "launch_deck.pptx")

        PptxEngine.create(
            outFile = pptxFile,
            title = "Harmony v3.0.2 Launch",
            slides = listOf(
                PptxSlideInput(
                    title = "Harmony Offline Office",
                    bullets = listOf("Zero cloud uploads", "Pure Kotlin OOXML"),
                    notes = "Welcome everyone to the demo.",
                ),
                PptxSlideInput(
                    title = "Key Metrics",
                    bullets = listOf("Sub-50ms edits", "Full Arabic RTL"),
                    notes = "Highlight draft latency numbers.",
                ),
            ),
        )

        // Validate with BOTH OfficePackageSecurity AND existing PptxStructuralValidator!
        val v1 = OfficePackageSecurity.validateFile(pptxFile)
        assertTrue("Generated PPTX must pass OfficePackageSecurity: ${v1.errors}", v1.ok)
        val v2 = PptxStructuralValidator.validateFile(pptxFile, requireText = 2)
        assertTrue("Generated PPTX must pass PptxStructuralValidator: ${v2.errors}", v2.ok)

        // Inspect & read slides + speaker notes
        val inspected = PptxEngine.inspect(pptxFile)
        assertEquals(2, inspected.getInt("slide_count"))
        assertTrue(inspected.getJSONArray("slides").getJSONObject(0).getBoolean("has_notes"))

        val s1 = PptxEngine.readSlide(pptxFile, 1)
        assertEquals("Harmony Offline Office", s1.getString("title"))
        assertEquals("Welcome everyone to the demo.", s1.getString("notes"))

        // Add slide 3 with speaker notes
        val added = PptxEngine.addSlide(
            pptxFile,
            PptxSlideInput(
                title = "Roadmap",
                bullets = listOf("Q1 Ship", "Q2 Expand"),
                notes = "Closing slide notes.",
            ),
        )
        assertEquals(3, added.getInt("slide"))
        assertEquals(3, PptxEngine.inspect(pptxFile).getInt("slide_count"))

        // Update slide 2 title, bullets, and notes
        PptxEngine.updateSlide(
            file = pptxFile,
            slideNumber = 2,
            title = "Verified Metrics",
            bullets = listOf("100% offline", "Zero extra permissions"),
            notes = "Updated draft presenter notes.",
        )
        val s2 = PptxEngine.readSlide(pptxFile, 2)
        assertEquals("Verified Metrics", s2.getString("title"))
        assertTrue(s2.getJSONArray("shapes").getJSONObject(1).getString("text").contains("Zero extra permissions"))
        assertEquals("Updated draft presenter notes.", s2.getString("notes"))

        // Search & replace across slides & notes
        val sr = PptxEngine.searchReplace(pptxFile, find = "draft", replace = "final", caseSensitive = false)
        assertEquals(1, sr.getInt("replaced"))
        assertEquals("Updated final presenter notes.", PptxEngine.readSlide(pptxFile, 2).getString("notes"))

        // Remove slide 3 and validate cleanly
        val rem = PptxEngine.removeSlide(pptxFile, 3)
        assertEquals(2, rem.getInt("remaining_slides"))
        assertTrue(OfficePackageSecurity.validateFile(pptxFile).ok)
        assertTrue(PptxStructuralValidator.validateFile(pptxFile, requireText = 2).ok)

        // Cross-compatibility with OfficeDocumentExtractor
        val extracted = pptxFile.inputStream().use { OfficeDocumentExtractor.extract(it, OfficeDocumentExtractor.Format.PPTX) }
        assertEquals(2, extracted.sectionCount)
        assertTrue(extracted.markdown.contains("Verified Metrics"))
    }

    // =========================================================================
    // 4. Security Guards: Zip-Slip, Zip-Bomb, XXE, XML Escaping & Arabic RTL
    // =========================================================================

    @Test
    fun rejectsZipSlipPathTraversalZipBombsExcessEntriesAndXxePayloads() {
        // 1. Zip-slip entry paths
        for (badEntry in listOf(
            "../evil.xml",
            "word/../../escape.xml",
            "/etc/passwd",
            "C:\\Windows\\system.ini",
            "word/%2e%2e/secret.xml",
            "word/doc\u0000.xml",
        )) {
            try {
                OfficePackageSecurity.validateZipEntryPath(badEntry)
                fail("Expected zip-slip rejection for '$badEntry'")
            } catch (_: OfficeSecurityException) {
                // expected
            }
        }
        val slipZip = buildRawZip(mapOf("../outside.xml" to "<a/>".toByteArray()))
        try {
            OfficePackageSecurity.readZipSafely(slipZip)
            fail("Expected readZipSafely to reject zip-slip entry")
        } catch (_: OfficeSecurityException) {
            // expected
        }

        // 2. Workspace sandbox traversal + unsupported extensions + bidi spoofing
        val ws = tempFolder.newFolder("office_ws")
        for (badPath in listOf(
            "../escape.docx",
            "/abs/report.docx",
            "C:\\report.xlsx",
            "sub/../../escape.pptx",
            "notes.txt",
            "shell.sh",
            ".hidden.docx",
            "report\u202Excod.docx",
        )) {
            try {
                OfficePackageSecurity.resolveSafeWorkspaceFile(ws, badPath)
                fail("Expected workspace sandbox rejection for '$badPath'")
            } catch (_: OfficeSecurityException) {
                // expected
            }
        }

        // 3. ZIP bomb: high compression ratio (> 100x)
        val bombBytes = ByteArray(2 * 1024 * 1024) { 'A'.code.toByte() }
        val bombZip = buildRawZip(mapOf("word/document.xml" to bombBytes))
        assertTrue(bombBytes.size.toDouble() / bombZip.size.toDouble() > 100.0)
        try {
            OfficePackageSecurity.readZipSafely(bombZip)
            fail("Expected ZIP-bomb compression ratio rejection")
        } catch (_: OfficeSecurityException) {
            // expected
        }

        // 4. ZIP bomb: uncompressed size cap exceeded
        val smallCapZip = buildRawZip(mapOf("word/document.xml" to ByteArray(4096) { (it % 251).toByte() }))
        try {
            OfficePackageSecurity.readZipSafely(smallCapZip, maxUncompressedBytes = 1024L, maxSingleEntryBytes = 1024L)
            fail("Expected uncompressed size cap rejection")
        } catch (_: OfficeSecurityException) {
            // expected
        }

        // 5. ZIP bomb: entry count cap exceeded
        val manyEntries = (1..25).associate { "entry_$it.xml" to "<x/>".toByteArray() }
        val manyZip = buildRawZip(manyEntries)
        try {
            OfficePackageSecurity.readZipSafely(manyZip, maxEntries = 20)
            fail("Expected maxEntries cap rejection")
        } catch (_: OfficeSecurityException) {
            // expected
        }

        // 6. XXE / DOCTYPE / ENTITY rejection (both UTF-8 and UTF-16LE!)
        val xxeUtf8 = """<?xml version="1.0"?><!DOCTYPE foo [<!ENTITY xxe SYSTEM "file:///etc/passwd">]><root>&xxe;</root>"""
            .toByteArray(Charsets.UTF_8)
        try {
            OfficePackageSecurity.parseXmlDomSafe(xxeUtf8)
            fail("Expected UTF-8 XXE rejection")
        } catch (_: OfficeSecurityException) {
            // expected
        }

        val xxeUtf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            """<!DOCTYPE x [<!ENTITY e "boom">]><r>&e;</r>""".toByteArray(Charsets.UTF_16LE)
        try {
            OfficePackageSecurity.parseXmlDomSafe(xxeUtf16)
            fail("Expected UTF-16LE XXE rejection")
        } catch (_: OfficeSecurityException) {
            // expected
        }
    }

    @Test
    fun xmlSpecialCharactersAndArabicUtf8RtlRoundTripCleanlyAcrossAllFormats() {
        val tricky = "R&D <Alpha> \"Quoted\" & 'Single' — تقرير المبيعات للربع الرابع 2026 \u0007"
        val expectedClean = "R&D <Alpha> \"Quoted\" & 'Single' — تقرير المبيعات للربع الرابع 2026 "

        // 1. Arabic + special-char DOCX (including Arabic filename!)
        val arDocx = File(tempFolder.root, "تقرير_المبيعات.docx")
        DocxEngine.create(
            outFile = arDocx,
            title = "تقرير الأداء المالي",
            paragraphs = listOf(DocxParagraphSpec(text = tricky)),
            tables = listOf(DocxTableSpec(rows = listOf(listOf("البند", "القيمة"), listOf("A & B <C>", "١٥٠٠ ريال")))),
        )
        assertTrue(OfficePackageSecurity.validateFile(arDocx).ok)
        val docxEntries = OfficePackageSecurity.readZipSafely(arDocx)
        val docXmlStr = String(docxEntries.getValue("word/document.xml"), Charsets.UTF_8)
        assertTrue("Arabic DOCX must emit <w:bidi/>", docXmlStr.contains("<w:bidi/>"))
        assertTrue("Arabic DOCX must emit <w:rtl/>", docXmlStr.contains("<w:rtl/>"))
        assertEquals(expectedClean, DocxEngine.read(arDocx, "/body/p[2]").getString("text"))
        assertEquals("A & B <C>", DocxEngine.read(arDocx, "/body/tbl[1]/tr[2]/tc[1]").getString("text"))

        // 2. Arabic + special-char XLSX
        val arXlsx = File(tempFolder.root, "ميزانية.xlsx")
        XlsxEngine.create(
            outFile = arXlsx,
            sheets = listOf(
                XlsxSheetInput(
                    name = "الميزانية",
                    rows = listOf(
                        listOf("البند", "المبلغ"),
                        listOf("خوادم & شبكة <أ>", 4500),
                        listOf("الإجمالي", "=SUM(B2:B2)"),
                    ),
                ),
            ),
        )
        assertTrue(OfficePackageSecurity.validateFile(arXlsx).ok)
        val xlsxInspect = XlsxEngine.inspect(arXlsx)
        assertTrue("Arabic XLSX sheet must enable rightToLeft", xlsxInspect.getJSONArray("sheets").getJSONObject(0).getBoolean("rtl"))
        val xlsxRead = XlsxEngine.readRange(arXlsx, sheetSelector = "الميزانية", format = XlsxEngine.FORMAT_ROWS)
        assertEquals("خوادم & شبكة <أ>", xlsxRead.getJSONArray("rows").getJSONArray(1).getString(0))
        assertEquals("4500", xlsxRead.getJSONArray("rows").getJSONArray(2).getString(1))

        // 3. Arabic + special-char PPTX
        val arPptx = File(tempFolder.root, "عرض_تقديمي.pptx")
        PptxEngine.create(
            outFile = arPptx,
            title = "خطة التوسع",
            slides = listOf(
                PptxSlideInput(
                    title = "ملخص الربع الرابع & الأهداف <2026>",
                    bullets = listOf("نمو بنسبة 35% في المنطقة العربية", "تشغيل 100% دون إنترنت"),
                    notes = "ملاحظات المتحدث: تأكيد الخصوصية الكاملة.",
                ),
            ),
        )
        assertTrue(OfficePackageSecurity.validateFile(arPptx).ok)
        val pptxEntries = OfficePackageSecurity.readZipSafely(arPptx)
        val slide1Xml = String(pptxEntries.getValue("ppt/slides/slide1.xml"), Charsets.UTF_8)
        assertTrue("Arabic PPTX must emit rtl=\"1\"", slide1Xml.contains("rtl=\"1\""))
        assertTrue("Arabic PPTX must emit lang=\"ar-SA\"", slide1Xml.contains("ar-SA"))
        val pptxRead = PptxEngine.readSlide(arPptx, 1)
        assertEquals("ملخص الربع الرابع & الأهداف <2026>", pptxRead.getString("title"))
        assertEquals("ملاحظات المتحدث: تأكيد الخصوصية الكاملة.", pptxRead.getString("notes"))
    }

    // =========================================================================
    // 5. Agent Tool-Call Dispatcher + Atomic Batch Rollback + APK Integration
    // =========================================================================

    @Test
    fun toolsetDispatchesQwenToolCallsHandlesAtomicRollbackAndStagedAttachments() {
        val ws = tempFolder.newFolder("agent_office_ws")
        val touched = mutableListOf<OfficeTouchedFile>()
        val toolset = OfficeDocumentToolset(
            workspaceDirProvider = { ws },
            onFileTouched = { touched += it },
        )

        // OpenAI schemas & Qwen prompt
        val openAiSchemas = toolset.buildOpenAiToolsJson()
        assertEquals(6, openAiSchemas.length())
        val prompt = toolset.buildQwenToolSystemPrompt()
        assertTrue(prompt.contains("office_create"))
        assertTrue(prompt.contains("office_edit"))

        // 1. Parse inline Qwen4 <tool_call> JSON to create a DOCX
        val createCalls = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_create","arguments":{"file":"plan.docx","title":"Launch Plan","paragraphs":["Initial draft paragraph."]}}</tool_call>""",
        )
        assertEquals(1, createCalls.size)
        assertTrue(OfficeDocumentToolset.isOfficeTool(createCalls[0].rawName))

        val createOut = toolset.execute(createCalls[0])
        assertFalse(createOut.isError)
        assertTrue(JSONObject(createOut.textSummary).getBoolean("validated"))
        assertEquals(1, touched.size)
        assertEquals("plan.docx", touched[0].file.name)

        // 2. Parse Qwen4 native XML tool call to list & inspect
        val listCalls = McpToolBridge.parseToolCalls(
            """<tool_call><function=office_list_files></function></tool_call>""",
        )
        val listOut = toolset.execute(listCalls[0])
        assertFalse(listOut.isError)
        assertEquals(1, JSONObject(listOut.textSummary).getInt("count"))

        val inspectCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_inspect","arguments":{"file":"plan.docx","mode":"validate"}}</tool_call>""",
        )[0]
        assertTrue(JSONObject(toolset.execute(inspectCall).textSummary).getBoolean("ok"))

        // 3. Atomic batch rollback: op #0 appends a paragraph, op #1 targets an invalid path -> MUST roll back byte-identically!
        val planFile = File(ws, "plan.docx")
        val bytesBeforeFailedBatch = planFile.readBytes()
        val failBatchCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_edit","arguments":{"file":"plan.docx","op":"batch","operations":[{"op":"append_paragraph","text":"Temp line"},{"op":"set_path","path":"/body/p[99]","text":"Boom"}]}}</tool_call>""",
        )[0]
        val failBatchOut = toolset.execute(failBatchCall)
        assertTrue("Failed atomic batch MUST set isError=true", failBatchOut.isError)
        assertEquals("LOCAL_OFFICE_ERROR", failBatchOut.decisionLabel)
        val failJson = JSONObject(failBatchOut.textSummary)
        assertFalse(failJson.getBoolean("ok"))
        assertTrue(failJson.getBoolean("atomic_rolled_back"))
        assertArrayEquals(
            "Failed atomic batch MUST restore file byte-for-byte",
            bytesBeforeFailedBatch,
            planFile.readBytes(),
        )

        // 3b. merge_template is rejected inside atomic batch so no orphan output_file can be left behind
        val orphanMergeBatch = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_edit","arguments":{"file":"plan.docx","op":"batch","operations":[{"op":"merge_template","output_file":"orphan.docx","variables":{"k":"v"}}]}}</tool_call>""",
        )[0]
        val orphanMergeOut = toolset.execute(orphanMergeBatch)
        assertTrue(orphanMergeOut.isError)
        assertFalse("Orphan merge output must not be created inside batch", File(ws, "orphan.docx").exists())

        // 4. Successful atomic batch (append + search_replace)
        val okBatchCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_edit","arguments":{"file":"plan.docx","op":"batch","operations":[{"op":"append_paragraph","text":"Second line"},{"op":"search_replace","find":"draft","replace":"final"}]}}</tool_call>""",
        )[0]
        val okBatchOut = toolset.execute(okBatchCall)
        assertFalse(okBatchOut.isError)
        val okJson = JSONObject(okBatchOut.textSummary)
        assertTrue(okJson.getBoolean("ok"))
        assertEquals(2, okJson.getInt("succeeded"))
        assertEquals("Initial final paragraph.", DocxEngine.read(planFile, "/body/p[2]").getString("text"))
        assertEquals("Second line", DocxEngine.read(planFile, "/body/p[3]").getString("text"))

        // 5. Reject path traversal through tool call cleanly (returns error outcome, never escapes sandbox)
        val escapeCall = McpToolBridge.parseToolCalls(
            """<tool_call>{"name":"office_read","arguments":{"file":"../secret.docx"}}</tool_call>""",
        )[0]
        val escapeOut = toolset.execute(escapeCall)
        assertTrue(escapeOut.isError)

        // 6. Stage attached Office stream safely & verify shouldExposeToolsForTurn gating
        val staged = OfficeDocumentToolset.stageInputStreamIntoWorkspace(
            workspaceDir = ws,
            displayName = "shared_copy.docx",
            input = ByteArrayInputStream(planFile.readBytes()),
        )
        assertTrue(staged.isFile)
        assertEquals("shared_copy.docx", staged.name)

        assertFalse(OfficeDocumentToolset.shouldExposeToolsForTurn("What is the capital of France?"))
        assertTrue(OfficeDocumentToolset.shouldExposeToolsForTurn("Create a Q4 budget Excel spreadsheet"))
        assertTrue(OfficeDocumentToolset.shouldExposeToolsForTurn("أعد عرض تقديمي باوربوينت عن المشروع"))
        assertTrue(OfficeDocumentToolset.shouldExposeToolsForTurn("Summarize this", attachedOfficeFileNames = listOf("brief.docx")))
        assertTrue(OfficeDocumentToolset.shouldExposeToolsForTurn("Edit it", workspaceHasOfficeFiles = true))

        // 7. Conversation-scoped Office context prevents global workspace from invalidating .q4pc L0 cache
        val casualChat = listOf(
            ChatMessage(role = "user", content = "What is the capital of France?"),
            ChatMessage(role = "assistant", content = "Paris."),
        )
        assertFalse(HarmonyViewModel.hasConversationOfficeContext(casualChat))
        val officeArtifactChat = casualChat + ChatMessage(role = "assistant", officeArtifactPaths = listOf(planFile.absolutePath))
        assertTrue(HarmonyViewModel.hasConversationOfficeContext(officeArtifactChat))
        val attachedDocxChat = listOf(ChatMessage(role = "user", content = "Edit this", attachmentLabels = listOf("report.docx")))
        assertTrue(HarmonyViewModel.hasConversationOfficeContext(attachedDocxChat))

        // 8. Merge OpenAI tool arrays cleanly
        val extra = JSONArray().put(JSONObject().put("type", "function").put("function", JSONObject().put("name", "mcp__pc__ping")))
        val merged = HarmonyViewModel.mergeOpenAiToolsJson(openAiSchemas, extra)
        assertNotNull(merged)
        assertEquals(7, merged!!.length())
    }

    @Test
    fun roundTripPreservesStringAndBoolFormulasMultiHopChainsAndLtrToArabicDocxRunRtl() {
        // 1. XLSX string-valued formula (t="str"), boolean formula (t="b"), and 4-hop chain (B1->B2->B3->B4->B5)
        val xlsxFile = File(tempFolder.root, "formula_edge_cases.xlsx")
        XlsxEngine.create(
            outFile = xlsxFile,
            sheets = listOf(
                XlsxSheetInput(
                    name = "Calc",
                    headerBold = false,
                    rows = listOf(
                        listOf("Base", 10),
                        listOf("Hop1", "=B1+5"),
                        listOf("Hop2", "=B2*2"),
                        listOf("Hop3", "=B3+10"),
                        listOf("Hop4", "=B4*3"),
                    ),
                ),
            ),
        )
        val readChain = XlsxEngine.readRange(xlsxFile, sheetSelector = "Calc", format = XlsxEngine.FORMAT_ROWS)
        assertEquals("120", readChain.getJSONArray("rows").getJSONArray(4).getString(1))

        // Inject existing string-result formula (t="str") & boolean-result formula (t="b") into worksheet XML,
        // then edit an unrelated cell via setCells and verify t="str" and t="b" are preserved (never emitted as numeric!).
        val entries = OfficePackageSecurity.readZipSafely(xlsxFile)
        val sheetXml = String(entries.getValue("xl/worksheets/sheet1.xml"), Charsets.UTF_8)
        val injectedSheetXml = sheetXml.replace(
            "</sheetData>",
            "<row r=\"6\"><c r=\"A6\" t=\"str\"><f>IF(B1&gt;5,\"Pass\",\"Fail\")</f><v>Pass</v></c>" +
                "<c r=\"B6\" t=\"b\"><f>B1&gt;5</f><v>1</v></c></row></sheetData>",
        )
        entries["xl/worksheets/sheet1.xml"] = injectedSheetXml.toByteArray(Charsets.UTF_8)
        OfficePackageSecurity.writeZipAtomically(xlsxFile, entries)

        XlsxEngine.setCells(xlsxFile, sheetSelector = "Calc", cells = mapOf("B1" to 20))
        val afterEntries = OfficePackageSecurity.readZipSafely(xlsxFile)
        val afterXml = String(afterEntries.getValue("xl/worksheets/sheet1.xml"), Charsets.UTF_8)
        assertTrue("String formula cell MUST preserve t=\"str\" on re-save", afterXml.contains("<c r=\"A6\" t=\"str\"><f>"))
        assertTrue("Boolean formula cell MUST preserve t=\"b\" on re-save", afterXml.contains("<c r=\"B6\" t=\"b\"><f>"))
        // 4-hop chain also recalculated from B1=20: 20 -> 25 -> 50 -> 60 -> 180!
        val afterRead = XlsxEngine.readRange(xlsxFile, sheetSelector = "Calc", format = XlsxEngine.FORMAT_ROWS)
        assertEquals("180", afterRead.getJSONArray("rows").getJSONArray(4).getString(1))
        assertEquals("Pass", afterRead.getJSONArray("rows").getJSONArray(5).getString(0))
        assertEquals("TRUE", afterRead.getJSONArray("rows").getJSONArray(5).getString(1))
        assertTrue(OfficePackageSecurity.validateFile(xlsxFile).ok)

        // 2. DOCX editing an existing styled LTR paragraph (existingRPr != null, bold/italic omitted) to Arabic adds <w:rtl/>
        val docxFile = File(tempFolder.root, "ltr_to_arabic_edit.docx")
        DocxEngine.create(
            outFile = docxFile,
            paragraphs = listOf(
                DocxParagraphSpec(text = "Styled English Heading", bold = true, rtl = false),
            ),
            rtl = false,
        )
        DocxEngine.setByPath(docxFile, "/body/p[1]", "عنوان عربي محدّث")
        val editedDocXml = String(OfficePackageSecurity.readZipSafely(docxFile).getValue("word/document.xml"), Charsets.UTF_8)
        assertTrue("Editing existing LTR bold run to Arabic MUST emit <w:bidi/>", editedDocXml.contains("<w:bidi"))
        assertTrue("Editing existing LTR bold run to Arabic MUST emit <w:rtl/> inside cloned <w:rPr>", editedDocXml.contains("<w:rtl"))
        assertEquals("عنوان عربي محدّث", DocxEngine.read(docxFile, "/body/p[1]").getString("text"))
        assertTrue(OfficePackageSecurity.validateFile(docxFile).ok)
    }

    @Test
    fun bilingualOfficeStringsAndZeroExtraPermissionsInvariantsHold() {
        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText(Charsets.UTF_8)
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText(Charsets.UTF_8)
        val requiredKeys = listOf(
            "office_doc_ready_label",
            "office_doc_share_btn",
            "office_doc_save_folder_btn",
            "office_doc_word_label",
            "office_doc_excel_label",
            "office_doc_powerpoint_label",
            "office_doc_share_failed_toast",
        )
        for (k in requiredKeys) {
            assertTrue("Missing $k in values/strings.xml", enXml.contains("name=\"$k\""))
            assertTrue("Missing $k in values-ar/strings.xml", arXml.contains("name=\"$k\""))
        }

        // Verify Compose bilingual FileReaderStrings parity & Arabic script
        assertTrue(EnglishStrings.files.officeDocReadyLabel.isNotBlank())
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.files.officeDocReadyLabel))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.files.officeDocShareBtn))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.files.officeDocSaveFolderBtn))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.files.officeDocShareFailedToast))

        // Verify AndroidManifest.xml declares zero forbidden storage permissions
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val manifest = manifestFile.readText(Charsets.UTF_8)
        val manifestDoc = OfficePackageSecurity.parseXmlDomSafe(manifestFile.readBytes())
        val permNodes = manifestDoc.getElementsByTagName("uses-permission")
        val declaredPerms = (0 until permNodes.length).map { i ->
            (permNodes.item(i) as org.w3c.dom.Element)
                .getAttributeNS("http://schemas.android.com/apk/res/android", "name")
        }.toSet()
        assertFalse("MANAGE_EXTERNAL_STORAGE must not be declared", "android.permission.MANAGE_EXTERNAL_STORAGE" in declaredPerms)
        assertFalse("WRITE_EXTERNAL_STORAGE must not be declared", "android.permission.WRITE_EXTERNAL_STORAGE" in declaredPerms)
        assertFalse("READ_EXTERNAL_STORAGE must not be declared", "android.permission.READ_EXTERNAL_STORAGE" in declaredPerms)
        // And supports sharing/receiving .docx, .xlsx, .pptx
        assertTrue(manifest.contains(OfficeFormat.DOCX.mimeType))
        assertTrue(manifest.contains(OfficeFormat.XLSX.mimeType))
        assertTrue(manifest.contains(OfficeFormat.PPTX.mimeType))
    }
}
