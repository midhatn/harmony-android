// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.DocumentChunker
import com.harmony.qwen4.data.DocumentKind
import com.harmony.qwen4.data.DocumentPromptComposer
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.HtmlToMarkdown
import com.harmony.qwen4.data.InMemoryDocumentChunkIndex
import com.harmony.qwen4.data.OfficeDocumentExtractor
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class UniversalFileReaderUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun decodesUtf8Utf16BomAndWindows1256ArabicAndRejectsBinaryFiles() {
        // UTF-8 with BOM
        val utf8Text = "Hello Harmony — مرحباً بالعالم"
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + utf8Text.toByteArray(Charsets.UTF_8)
        assertEquals(utf8Text, DocumentReader.decodeTextWithFallback(utf8Bom))

        // UTF-16LE with BOM (must NOT trigger binary NUL detector!)
        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + utf8Text.toByteArray(Charsets.UTF_16LE)
        assertFalse(DocumentReader.isLikelyBinary(utf16Le))
        assertEquals(utf8Text, DocumentReader.decodeTextWithFallback(utf16Le))

        // Legacy Arabic windows-1256 (invalid UTF-8 bytes -> clean Arabic fallback)
        val arabicLegacy = "تقرير المبيعات السنوي للربع الرابع"
        val cp1256Bytes = arabicLegacy.toByteArray(Charset.forName("windows-1256"))
        assertFalse(DocumentReader.isLikelyBinary(cp1256Bytes))
        assertEquals(arabicLegacy, DocumentReader.decodeTextWithFallback(cp1256Bytes))

        // Binary ELF / NUL-byte payload rejected cleanly
        val elfHeader = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0x02, 0x01, 0x01, 0x00)
        assertTrue(DocumentReader.isLikelyBinary(elfHeader))
        try {
            DocumentReader.parseTextBytes("payload.bin", elfHeader)
            fail("Expected binary payload rejection")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("binary", ignoreCase = true))
        }
    }

    @Test
    fun parsesCsvToGfmTableAndFencesCodeFilesAndNormalizesArabicPresentationForms() {
        val csv = "المنتج,السعر,\"ملاحظة, خاصة\"\nقهوة,25,\"محمصة | طازجة\"\nشاي,15,عضوي\n"
        val csvDoc = DocumentReader.parseTextBytes("sales.csv", csv.toByteArray(Charsets.UTF_8))
        assertEquals(DocumentKind.CSV, csvDoc.kind)
        assertEquals("CSV · 3 rows", csvDoc.badgeText)
        assertTrue(csvDoc.extractedText.contains("| المنتج | السعر | ملاحظة, خاصة |"))
        assertTrue(csvDoc.extractedText.contains("| --- | --- | --- |"))
        assertTrue(csvDoc.extractedText.contains("| قهوة | 25 | محمصة \\| طازجة |"))

        val pyCode = "def add(a, b):\n    return a + b\n"
        val codeDoc = DocumentReader.parseTextBytes("math_utils.py", pyCode.toByteArray(Charsets.UTF_8))
        assertEquals(DocumentKind.CODE, codeDoc.kind)
        assertTrue(codeDoc.extractedText.startsWith("```python\n"))
        assertTrue(codeDoc.extractedText.endsWith("\n```"))

        // Arabic Presentation Forms-B (U+FE8D..U+FEFC) normalized via NFKC to canonical Arabic
        val presentationForms = "\uFE92\uFEAE\uFEE3\uFEA0\uFE94"
        val normalized = DocumentReader.normalizeArabicPresentationForms(presentationForms)
        assertEquals("برمجة", normalized)

        // Plain consumer badges
        assertEquals("PDF · 12 pages", DocumentReader.buildBadgeText("PDF", pageCount = 12, wordCount = 3500))
        assertEquals(
            "PDF · 3 scanned pages (Vision)",
            DocumentReader.buildBadgeText("PDF", pageCount = 3, scannedCount = 3, wordCount = 0),
        )
        assertEquals("DOCX · 1.8K words", DocumentReader.buildBadgeText("DOCX", wordCount = 1800))
    }

    @Test
    fun htmlToMarkdownStripsScriptsStylesNavAndPreservesTablesListsCodeLinksAndArabic() {
        val html = """
            <!DOCTYPE html>
            <html dir="rtl">
            <head>
              <title>تقرير تقني</title>
              <style>body { color: red; }</style>
              <script>alert("secret_xss_payload")</script>
            </head>
            <body>
              <nav>Menu Home Contact</nav>
              <header>Site Banner</header>
              <main>
                <h1>عنوان المقال الرئيسي</h1>
                <p>هذه فقرة عربية مع <a href="https://example.org/docs">رابط آمن</a> و<a href="javascript:evil()">رابط خطر</a>.</p>
                <ul>
                  <li>النقطة الأولى</li>
                  <li>النقطة الثانية</li>
                </ul>
                <table>
                  <tr><th>Model</th><th>Speed</th></tr>
                  <tr><td>Qwen4-35B</td><td>188 tok/s</td></tr>
                </table>
                <pre><code class="language-kotlin">val x = 1 &lt; 2 &amp;&amp; 3 &gt; 0</code></pre>
                <blockquote>ملاحظة مهمة للقارئ</blockquote>
              </main>
              <aside>Sidebar Ad</aside>
              <footer>Copyright 2026</footer>
            </body>
            </html>
        """.trimIndent()

        val md = HtmlToMarkdown.convert(html)
        assertFalse("Must strip <script>", md.contains("secret_xss_payload"))
        assertFalse("Must strip <style>", md.contains("color: red"))
        assertFalse("Must strip <nav>", md.contains("Menu Home Contact"))
        assertFalse("Must strip <header>", md.contains("Site Banner"))
        assertFalse("Must strip <aside>", md.contains("Sidebar Ad"))
        assertFalse("Must strip <footer>", md.contains("Copyright 2026"))
        assertFalse("Must strip javascript: links", md.contains("javascript:evil"))

        assertTrue(md.contains("# عنوان المقال الرئيسي"))
        assertTrue(md.contains("[رابط آمن](https://example.org/docs)"))
        assertTrue(md.contains("- النقطة الأولى"))
        assertTrue(md.contains("| Model | Speed |"))
        assertTrue(md.contains("| Qwen4-35B | 188 tok/s |"))
        assertTrue(md.contains("```kotlin\nval x = 1 < 2 && 3 > 0\n```"))
        assertTrue(md.contains("> ملاحظة مهمة للقارئ"))
    }

    @Test
    fun extractsDocxXlsxPptxOdtAndEpubInStreamCleanly() {
        // 1. DOCX
        val docxXml = """
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Project Spec</w:t></w:r></w:p>
                <w:p><w:r><w:t>مرحباً من ملف وورد</w:t></w:r></w:p>
                <w:tbl>
                  <w:tr><w:tc><w:p><w:r><w:t>Key</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>Val</w:t></w:r></w:p></w:tc></w:tr>
                  <w:tr><w:tc><w:p><w:r><w:t>Engine</w:t></w:r></w:p></w:tc><w:tc><w:p><w:r><w:t>v1.1.0</w:t></w:r></w:p></w:tc></w:tr>
                </w:tbl>
              </w:body>
            </w:document>
        """.trimIndent()
        val docxRes = OfficeDocumentExtractor.extract(
            ByteArrayInputStream(buildZipBytes(mapOf("word/document.xml" to docxXml.toByteArray()))),
            OfficeDocumentExtractor.Format.DOCX,
        )
        assertTrue(docxRes.markdown.contains("# Project Spec"))
        assertTrue(docxRes.markdown.contains("مرحباً من ملف وورد"))
        assertTrue(docxRes.markdown.contains("| Engine | v1.1.0 |"))

        // 2. XLSX (sharedStrings + workbook sheet name)
        val sharedStrings = """
            <sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <si><t>Region</t></si>
              <si><t>Revenue</t></si>
              <si><t>Riyadh</t></si>
            </sst>
        """.trimIndent()
        val workbook = """
            <workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheets><sheet name="Q4 Summary" sheetId="1"/></sheets>
            </workbook>
        """.trimIndent()
        val sheet1 = """
            <worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
              <sheetData>
                <row r="1"><c r="A1" t="s"><v>0</v></c><c r="B1" t="s"><v>1</v></c></row>
                <row r="2"><c r="A2" t="s"><v>2</v></c><c r="B2"><v>4200</v></c></row>
              </sheetData>
            </worksheet>
        """.trimIndent()
        val xlsxRes = OfficeDocumentExtractor.extract(
            ByteArrayInputStream(
                buildZipBytes(
                    mapOf(
                        "xl/sharedStrings.xml" to sharedStrings.toByteArray(),
                        "xl/workbook.xml" to workbook.toByteArray(),
                        "xl/worksheets/sheet1.xml" to sheet1.toByteArray(),
                    ),
                ),
            ),
            OfficeDocumentExtractor.Format.XLSX,
        )
        assertTrue(xlsxRes.markdown.contains("## Sheet: Q4 Summary"))
        assertTrue(xlsxRes.markdown.contains("| Region | Revenue |"))
        assertTrue(xlsxRes.markdown.contains("| Riyadh | 4200 |"))

        // 3. PPTX (numerically sorted: slide2 before slide10!)
        val slide2 = """<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>Second Slide</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"""
        val slide10 = """<p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"><p:cSld><p:spTree><p:sp><p:txBody><a:p><a:r><a:t>Tenth Slide</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"""
        val pptxRes = OfficeDocumentExtractor.extract(
            ByteArrayInputStream(
                buildZipBytes(
                    mapOf(
                        "ppt/slides/slide10.xml" to slide10.toByteArray(),
                        "ppt/slides/slide2.xml" to slide2.toByteArray(),
                    ),
                ),
            ),
            OfficeDocumentExtractor.Format.PPTX,
        )
        assertEquals(2, pptxRes.sectionCount)
        assertTrue(pptxRes.markdown.indexOf("## Slide 2") < pptxRes.markdown.indexOf("## Slide 10"))
        assertTrue(pptxRes.markdown.contains("Tenth Slide"))

        // 4. ODT
        val odtXml = """
            <office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                                     xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
              <office:body><office:text>
                <text:h text:outline-level="2">ODT Heading</text:h>
                <text:p>Clean ODT paragraph.</text:p>
              </office:text></office:body>
            </office:document-content>
        """.trimIndent()
        val odtRes = OfficeDocumentExtractor.extract(
            ByteArrayInputStream(buildZipBytes(mapOf("content.xml" to odtXml.toByteArray()))),
            OfficeDocumentExtractor.Format.ODT,
        )
        assertTrue(odtRes.markdown.contains("## ODT Heading"))
        assertTrue(odtRes.markdown.contains("Clean ODT paragraph."))

        // 5. EPUB (container.xml -> content.opf spine -> XHTML chapters in spine order!)
        val containerXml = """
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
            </container>
        """.trimIndent()
        val opfXml = """
            <package xmlns="http://www.idpf.org/2007/opf">
              <manifest>
                <item id="ch2" href="ch2.xhtml" media-type="application/xhtml+xml"/>
                <item id="ch1" href="ch1.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine><itemref idref="ch1"/><itemref idref="ch2"/></spine>
            </package>
        """.trimIndent()
        val ch1 = """<html><body><h1>Chapter One</h1><p>Opening scene.</p></body></html>"""
        val ch2 = """<html><body><h1>Chapter Two</h1><p>Ending scene.</p></body></html>"""
        val epubRes = OfficeDocumentExtractor.extract(
            ByteArrayInputStream(
                buildZipBytes(
                    mapOf(
                        "META-INF/container.xml" to containerXml.toByteArray(),
                        "OEBPS/content.opf" to opfXml.toByteArray(),
                        "OEBPS/ch2.xhtml" to ch2.toByteArray(),
                        "OEBPS/ch1.xhtml" to ch1.toByteArray(),
                    ),
                ),
            ),
            OfficeDocumentExtractor.Format.EPUB,
        )
        assertEquals(2, epubRes.sectionCount)
        assertTrue(epubRes.markdown.indexOf("# Chapter One") < epubRes.markdown.indexOf("# Chapter Two"))
    }

    @Test
    fun rejectsZipBombsHighRatioPathTraversalExcessEntriesAndXxePayloads() {
        // 1. ZIP bomb exceeding >100x compression ratio (highly compressible zeroes)
        val bombPayload = ByteArray(2 * 1024 * 1024) { 'A'.code.toByte() }
        val bombZip = buildZipBytes(mapOf("word/document.xml" to bombPayload))
        assertTrue("Test bomb must compress >100x", bombPayload.size.toDouble() / bombZip.size.toDouble() > 100.0)
        try {
            OfficeDocumentExtractor.extract(ByteArrayInputStream(bombZip), OfficeDocumentExtractor.Format.DOCX)
            fail("Expected ZIP-bomb compression ratio rejection")
        } catch (expected: OfficeDocumentExtractor.UnsafeArchiveException) {
            assertTrue(expected.message.orEmpty().contains("ratio", ignoreCase = true))
        }

        // 2. Decompressed byte cap enforcement (custom small cap verifies actual read counting)
        val mediumXml = "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">" +
            "x".repeat(4096) + "</w:document>"
        val mediumZip = buildZipBytes(mapOf("word/document.xml" to mediumXml.toByteArray()))
        try {
            OfficeDocumentExtractor.extract(
                ByteArrayInputStream(mediumZip),
                OfficeDocumentExtractor.Format.DOCX,
                maxDecompressedBytes = 1024L,
            )
            fail("Expected decompressed size limit rejection")
        } catch (expected: OfficeDocumentExtractor.UnsafeArchiveException) {
            assertTrue(expected.message.orEmpty().contains("Decompressed", ignoreCase = true))
        }

        // 3. Path traversal rejection (../ and leading /)
        val traversalZip = buildZipBytes(mapOf("../evil.xml" to "<x/>".toByteArray()))
        try {
            OfficeDocumentExtractor.extract(ByteArrayInputStream(traversalZip), OfficeDocumentExtractor.Format.DOCX)
            fail("Expected path traversal rejection")
        } catch (expected: OfficeDocumentExtractor.UnsafeArchiveException) {
            assertTrue(expected.message.orEmpty().contains("traversal", ignoreCase = true))
        }
        try {
            OfficeDocumentExtractor.validateZipEntryPath("/etc/passwd")
            fail("Expected absolute path rejection")
        } catch (_: OfficeDocumentExtractor.UnsafeArchiveException) {
            // Expected
        }

        // 4. Excess entries (> 500) rejection
        val manyEntries = (1..505).associate { "entry_$it.txt" to "hi".toByteArray() }
        val manyZip = buildZipBytes(manyEntries)
        try {
            OfficeDocumentExtractor.extract(ByteArrayInputStream(manyZip), OfficeDocumentExtractor.Format.DOCX)
            fail("Expected max entries rejection")
        } catch (expected: OfficeDocumentExtractor.UnsafeArchiveException) {
            assertTrue(expected.message.orEmpty().contains("500"))
        }

        // 5. XXE DOCTYPE/ENTITY injection rejection
        val xxeDocx = """
            <?xml version="1.0"?>
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body><w:p><w:r><w:t>&xxe;</w:t></w:r></w:p></w:body>
            </w:document>
        """.trimIndent()
        val xxeZip = buildZipBytes(mapOf("word/document.xml" to xxeDocx.toByteArray()))
        try {
            OfficeDocumentExtractor.extract(ByteArrayInputStream(xxeZip), OfficeDocumentExtractor.Format.DOCX)
            fail("Expected XXE DOCTYPE/ENTITY rejection")
        } catch (expected: OfficeDocumentExtractor.UnsafeArchiveException) {
            assertTrue(expected.message.orEmpty().contains("XXE", ignoreCase = true))
        }
    }

    @Test
    fun largeDocumentBilingualChunkingSessionDedupIncognitoRamCapAndWebQueryIsolationWorkEndToEnd() {
        // Build a large bilingual EN+Arabic 18-page document (> 3,000 tokens)
        val fullText = buildString {
            for (p in 1..18) {
                appendLine("[Page $p]")
                if (p == 7) {
                    appendLine("سياسة الضرائب والزكاة السنوية للمنشآت الصغيرة بنسبة 15% وتقارير المراجعة المالية.")
                } else if (p == 14) {
                    appendLine("Quantum Error Correction: Surface code threshold analysis achieves 0.99% logical error rate.")
                } else {
                    appendLine("General background section number $p discussing architecture milestones and operational notes. ".repeat(14))
                }
                appendLine()
            }
        }
        val doc = AttachedDocument(
            id = "doc-big-1",
            displayName = "annual_report_2026.pdf",
            kind = DocumentKind.PDF,
            badgeText = "PDF · 18 pages",
            extractedText = fullText,
            estimatedTokens = 5_200,
            pageOrSectionCount = 18,
            wordCount = DocumentReader.countWords(fullText),
            isLargeDocument = true,
        )
        val convId = "conv-test-1"
        val chunks = DocumentChunker.chunkDocument(convId = convId, doc = doc)
        assertTrue("Large doc must produce multiple chunks", chunks.size >= 8)
        assertTrue(chunks.any { it.sectionLabel == "Page 7" })

        val ramIndex = InMemoryDocumentChunkIndex()
        ramIndex.insertDocumentChunks(chunks)
        assertTrue(ramIndex.hasDocumentChunks(convId))
        assertTrue(ramIndex.currentEstimatedBytes() in 1..InMemoryDocumentChunkIndex.MAX_RAM_BYTES)

        // Turn 1: Arabic query with proclitic/diacritics hits Page 7 via ArabicTextNormalizer BM25!
        val turn1Block = DocumentPromptComposer.selectAndBuildLargeDocumentBlock(
            doc = doc,
            allChunks = chunks,
            backend = ramIndex,
            convId = convId,
            userPrompt = "ما هي سياسة الضَّرائب والزكاة؟",
            alreadyInjectedIds = emptySet(),
            isInitialAttach = true,
        )
        assertTrue(turn1Block.contains("<document_chunks "))
        assertTrue(turn1Block.contains("15%"))
        val injectedAfterTurn1 = DocumentPromptComposer.collectAlreadyInjectedChunkIds(listOf(turn1Block))
        assertTrue(injectedAfterTurn1.isNotEmpty())

        // Turn 2: English follow-up hits Page 14 and NEVER re-injects any Turn 1 chunk IDs (100% Q4PC prefix reuse!)
        val turn2Block = DocumentPromptComposer.retrieveFollowUpChunksBlock(
            backend = ramIndex,
            convId = convId,
            userPrompt = "What is the surface code threshold?",
            alreadyInjectedIds = injectedAfterTurn1,
        )
        assertTrue(turn2Block.contains("Surface code threshold"))
        val injectedTurn2 = DocumentPromptComposer.collectAlreadyInjectedChunkIds(listOf(turn2Block))
        assertTrue(injectedTurn2.isNotEmpty())
        assertTrue(
            "Follow-up MUST deduplicate prior chunk IDs",
            injectedTurn2.intersect(injectedAfterTurn1).isEmpty(),
        )

        // Incognito strips <memory_context> while preserving <attached_file> and <document_chunks>
        val mixedContext = "<memory_context>\nRelevant remembered context:\n- Private user rule\n</memory_context>\n\n$turn1Block"
        val incognitoClean = DocumentPromptComposer.stripMemoryContextForIncognito(mixedContext)
        assertFalse(incognitoClean.contains("Private user rule"))
        assertTrue(incognitoClean.contains("<document_chunks "))

        // WebResearchEngine sanitizer guarantees attached files & chunks NEVER leak into web queries!
        val smallBlock = DocumentPromptComposer.buildSmallDocumentBlock(
            doc.copy(extractedText = "CONFIDENTIAL_DOC_SECRET_999", isLargeDocument = false),
        )
        val cleanWebQuery = DocumentPromptComposer.stripDocumentTagsForWebQuery("$smallBlock\n\nWhat is the weather in Riyadh?")
        assertFalse(cleanWebQuery.contains("CONFIDENTIAL_DOC_SECRET_999"))
        assertEquals("What is the weather in Riyadh?", cleanWebQuery)

        // Wire message keeps attached doc silent in recalledContext (never shown in UI bubble / Markdown export!)
        val wire = ConversationCompactor.buildCompactedWireMessages(
            allMessages = listOf(
                ConversationCompactor.CompactableMessage(
                    seq = 0,
                    role = "user",
                    content = "Summarize this",
                    recalledContext = smallBlock,
                ),
            ),
            compactedSummary = "",
            compactedUpToSeq = -1,
        )
        assertEquals(1, wire.size)
        assertTrue(wire[0].content.contains("<attached_file name=\"annual_report_2026.pdf\""))
        assertTrue(wire[0].content.endsWith("Summarize this"))

        // Hard 2 MiB RAM cap enforced on InMemoryDocumentChunkIndex
        val tinyCap = InMemoryDocumentChunkIndex(maxRamBytes = 4_096)
        tinyCap.insertDocumentChunks(chunks)
        assertTrue(tinyCap.currentEstimatedBytes() <= 4_096)
        tinyCap.clearAllDocumentChunks()
        assertFalse(tinyCap.hasDocumentChunks(convId))
        assertEquals(0, tinyCap.currentEstimatedBytes())
    }

    @Test
    fun schemaV5BilingualUiShareSheetManifestAndViewModelIsolationAreWiredCleanly() {
        assertTrue(ChatHistoryStore.DB_VERSION >= 5)

        // Bilingual EN + Arabic strings
        assertEquals("Attach File", EnglishStrings.attachFileTitle)
        assertEquals("Summarize", EnglishStrings.quickChipSummarize)
        assertEquals("Key points", EnglishStrings.quickChipKeyPoints)
        assertEquals("Translate", EnglishStrings.quickChipTranslate)
        assertEquals("إرفاق ملف", ArabicStrings.attachFileTitle)
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.attachFileSubtitle))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.quickChipSummarize))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.quickChipKeyPoints))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.quickChipTranslate))

        // Default prompt resolution for document-only send
        assertEquals(
            HarmonyViewModel.DEFAULT_DOC_PROMPT,
            HarmonyViewModel.resolveEffectivePrompt("", hasAttachments = false, hasDocuments = true),
        )

        // AndroidManifest.xml supports ACTION_SEND for PDF/Office/EPUB/text with ZERO storage perms!
        val manifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("application/pdf"))
        assertTrue(manifest.contains("application/epub+zip"))
        assertTrue(manifest.contains("wordprocessingml.document"))
        assertTrue(manifest.contains("spreadsheetml.sheet"))
        assertTrue(manifest.contains("presentationml.presentation"))
        assertTrue(manifest.contains("opendocument.text"))
        assertFalse(manifest.contains("android:name=\"android.permission.READ_EXTERNAL_STORAGE\""))
        assertFalse(manifest.contains("android:name=\"android.permission.MANAGE_EXTERNAL_STORAGE\""))

        // ChatScreen wires OpenDocument picker ("*/*") + reading indicator + doc quick chips
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("ActivityResultContracts.OpenDocument()"))
        assertTrue(chatSrc.contains("strings.attachFileTitle"))
        assertTrue(chatSrc.contains("state.readingDocumentName"))
        assertTrue(chatSrc.contains("state.pendingDocuments"))
        assertTrue(chatSrc.contains("QUICK_DOC_SUMMARIZE_PROMPT"))

        // MainActivity handles EXTRA_STREAM for shared files
        val mainSrc = resolveAppFile("src/main/java/com/harmony/qwen4/MainActivity.kt").readText()
        assertTrue(mainSrc.contains("vm.attachDocumentUri("))

        // ChatHistoryStore cascades doc_chunks + doc_chunks_fts on deleteConversation & clearAllConversations
        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("CREATE TABLE IF NOT EXISTS doc_chunks"))
        assertTrue(storeSrc.contains("doc_chunks_fts USING fts5"))
        assertTrue(storeSrc.contains("db.delete(\"doc_chunks\""))

        // HarmonyViewModel uses InMemoryDocumentChunkIndex for Incognito & sanitizes WebResearch queries
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("incognitoDocIndex"))
        assertTrue(vmSrc.contains("DocumentPromptComposer.stripMemoryContextForIncognito("))
        assertTrue(vmSrc.contains("DocumentPromptComposer.stripDocumentTagsForWebQuery("))
    }
}
