// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.arabic.ArabicProsodyEngine
import com.harmony.qwen4.arabic.ArabicProsodyToolset
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.LaunchableAppEntry
import com.harmony.qwen4.data.OfficeDocumentExtractor
import com.harmony.qwen4.data.SafeAndroidIntents
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.HarmonyPackStatus
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelDownloadWorker
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.Q4pcCacheManager
import com.harmony.qwen4.models.ResumableHttpDownloader
import com.harmony.qwen4.models.StoragePreflight
import com.harmony.qwen4.office.DocxEngine
import com.harmony.qwen4.office.OfficeDocumentToolset
import com.harmony.qwen4.office.OfficePackageSecurity
import com.harmony.qwen4.office.OfficeSecurityException
import com.harmony.qwen4.office.PptxEngine
import com.harmony.qwen4.office.PptxSlideInput
import com.harmony.qwen4.office.XlsxCellRecord
import com.harmony.qwen4.office.XlsxEngine
import com.harmony.qwen4.office.XlsxSheetInput
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ArtifactExtractor
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.IncrementalMarkdownParser
import com.harmony.qwen4.ui.LiveCanvasBlock
import com.harmony.qwen4.ui.LiveCanvasSandboxPolicy
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.StreamingTableSplitter
import com.harmony.qwen4.ui.clearSessionCacheDoneToast
import com.harmony.qwen4.ui.clearSessionCacheFilesBtn
import com.harmony.qwen4.ui.clearSessionCacheMbBtn
import com.harmony.qwen4.ui.formatDownloadEtaLabel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Regression test suite covering all standalone subsystem fixes contributed/reported by
 * Hashem Alamoudi (@abualhesh) across midhatn/harmony-android issues
 * #149, #150, #155, #156, #158, #159, #160, #163, #164, and #165.
 */
class CommunitySubsystemsRegressionUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun buildValidQ4ImgHeader(archId: Int, compKind: Int, spdx: String = "MIT"): ByteArray {
        val hdr = ByteArray(4096)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, HarmonyBinaryValidator.MAGIC_Q4IM)
        bb.putInt(4, HarmonyBinaryValidator.Q4IMG_FMT_VERSION)
        bb.putInt(8, HarmonyBinaryValidator.Q4IMG_HEADER_BYTES)
        bb.putInt(12, archId)
        bb.putInt(16, compKind)
        bb.putInt(20, HarmonyBinaryValidator.Q4IMG_FLAG_COMMERCIAL_OK)
        val spdxBytes = spdx.toByteArray(Charsets.US_ASCII)
        System.arraycopy(spdxBytes, 0, hdr, 208, minOf(spdxBytes.size, 31))
        return hdr
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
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

    // -------------------------------------------------------------------------
    // Issue #149: JSON-array .q4sc.json acceptance & build_apk.ps1 SDK auto-detect
    // -------------------------------------------------------------------------

    @Test
    fun issue149_acceptsJsonArrayQ4scManifestsAcrossValidatorsAndRejectsHtmlOrMalformedJson() {
        val dir = tempFolder.newFolder("issue149")
        val arrayJson = """[{"name":"lm_head.weight","offset":0,"bytes":127636480}]"""
        val bomArrayJson = "\uFEFF  \n  $arrayJson"
        val q4scManifest = File(dir, "lm_head_2bit_fwht128_v6b.q4sc.json").apply {
            writeText(bomArrayJson, Charsets.UTF_8)
        }
        val htmlError = File(dir, "bad.q4sc.json").apply {
            writeText("<!DOCTYPE html><html>502 Bad Gateway</html>", Charsets.UTF_8)
        }
        val truncatedJson = File(dir, "truncated.q4sc.json").apply {
            writeText("""[{"name":"lm_head"""", Charsets.UTF_8)
        }
        val trailingGarbage = File(dir, "trailing.q4sc.json").apply {
            writeText("""[{"name":"lm_head"}] garbage""", Charsets.UTF_8)
        }

        // 1. ModelDownloadWorker.validateDownloadedArtifact
        assertTrue(ModelDownloadWorker.validateDownloadedArtifact(q4scManifest, ModelRole.OVERLAY).valid)
        assertFalse(ModelDownloadWorker.validateDownloadedArtifact(htmlError, ModelRole.OVERLAY).valid)
        assertFalse(ModelDownloadWorker.validateDownloadedArtifact(truncatedJson, ModelRole.OVERLAY).valid)
        assertFalse(ModelDownloadWorker.validateDownloadedArtifact(trailingGarbage, ModelRole.OVERLAY).valid)

        // 2. ModelRepository SAF validation (bytes + file)
        assertTrue(ModelRepository.validateSafImportBytes(bomArrayJson.toByteArray(), q4scManifest.name).valid)
        assertTrue(ModelRepository.validateSafImportFile(q4scManifest, q4scManifest.name).valid)
        assertFalse(ModelRepository.validateSafImportBytes("<html>404</html>".toByteArray(), q4scManifest.name).valid)
        assertFalse(ModelRepository.validateSafImportFile(truncatedJson, "lm_head.q4sc.json").valid)

        // 3. HarmonyBinaryValidator direct overlay & image/audio JSON validation
        assertTrue(HarmonyBinaryValidator.validateBytes(bomArrayJson.toByteArray(), q4scManifest.name, ModelRole.OVERLAY).valid)
        assertTrue(HarmonyBinaryValidator.validateFile(q4scManifest, ModelRole.OVERLAY).valid)
        assertFalse(HarmonyBinaryValidator.validateFile(htmlError, ModelRole.OVERLAY).valid)

        // 4. build_apk.ps1 auto-detects standard Windows Android Studio SDK
        val buildScript = resolveRepoFile("build_apk.ps1").readText()
        assertTrue(buildScript.contains("LOCALAPPDATA"))
        assertTrue(buildScript.contains("Android\\Sdk"))
    }

    // -------------------------------------------------------------------------
    // Issue #150: Lower streaming image pack RAM admission gate (12 GB & >= 8 GB)
    // -------------------------------------------------------------------------

    @Test
    fun issue150_streamingImagePacksUse2048MiBAdmissionWhilePreserving8GbUnlock() {
        assertEquals(2_048L, ImageModelCatalog.MING_IMAGE_02_PACK.minStreamingStageRamMb)
        assertEquals(2_048L, ImageModelCatalog.MING_IMAGE_02_LAYER_PACK.minStreamingStageRamMb)
        assertEquals(2_048L, ImageModelCatalog.FLUX2_KLEIN_4B_PACK.minStreamingStageRamMb)
        assertEquals(2_048L, ImageModelCatalog.FIRERED_EDIT_11_PACK.minStreamingStageRamMb)
        assertEquals(2_048L, ImageModelCatalog.Z_IMAGE_TURBO_PACK.minStreamingStageRamMb)

        val imgDir = tempFolder.newFolder("issue150_img")
        File(imgDir, ImageModelCatalog.MING_IMAGE_02_PACK.ditFilename).writeBytes(
            buildValidQ4ImgHeader(HarmonyBinaryValidator.Q4IMG_ARCH_MING_IMAGE_02, HarmonyBinaryValidator.Q4IMG_COMP_DIT),
        )
        File(imgDir, ImageModelCatalog.MING_IMAGE_02_PACK.teFilename).writeBytes(
            buildValidQ4ImgHeader(HarmonyBinaryValidator.Q4IMG_ARCH_MING_BAILING_TE, HarmonyBinaryValidator.Q4IMG_COMP_TE),
        )
        File(imgDir, ImageModelCatalog.MING_IMAGE_02_PACK.vaeFilename).writeBytes(
            buildValidQ4ImgHeader(HarmonyBinaryValidator.Q4IMG_ARCH_VAE_QWEN_WAN, HarmonyBinaryValidator.Q4IMG_COMP_VAE, "Apache-2.0"),
        )

        val installed = ImageModelCatalog.findAllInstalledOfficialPacks(imgDir)
        assertEquals(1, installed.size)
        val requiredMb = installed.first().requiredRamMb
        assertEquals(2_048L, requiredMb)

        val admissionFloorMb = requiredMb + ImageModelCatalog.RAM_HEADROOM_FLOOR_MB // 2,816 MiB
        assertEquals(2_816L, admissionFloorMb)
        assertTrue("Healthy 12 GB device with 5,289 MiB free MUST be admitted", 5_289L >= admissionFloorMb)
        assertFalse("Critically low memory (2,000 MiB) MUST stay blocked", 2_000L >= admissionFloorMb)

        // v4.0.0 >= 8 GB unlock remains intact
        assertTrue(HarmonyPackCatalog.isImageGenerationSupportedForRam(8L * 1024L * 1024L * 1024L))
        assertFalse(HarmonyPackCatalog.isImageGenerationSupportedForRam(4L * 1024L * 1024L * 1024L))
    }

    // -------------------------------------------------------------------------
    // Issue #155 & #159: OOXML XLSX/DOCX/PPTX hardening + 3-Pack companion / V7 / subdir paths
    // -------------------------------------------------------------------------

    @Test
    fun issue155_xlsxBoundsSparse17BCellFormulaAndReadRangeCap() {
        // Strict Excel bounds: 1..1,048,576 rows, A..XFD (0..16,383) cols
        assertEquals(1_048_576 to 16_383, XlsxEngine.parseCellRef("XFD1048576"))
        assertNull("Row > 1,048,576 must be rejected", XlsxEngine.parseCellRef("A1048577"))
        assertNull("Col > XFD must be rejected", XlsxEngine.parseCellRef("XFE1"))
        assertNull("Col ZZZ must be rejected", XlsxEngine.parseCellRef("ZZZ1"))

        // Sparse 17.18B-cell formula =SUM(B1:XFD1048576) completes in milliseconds without hanging
        val grid = TreeMap<Int, TreeMap<Int, XlsxCellRecord>>()
        grid[1] = TreeMap<Int, XlsxCellRecord>().apply {
            put(1, XlsxCellRecord(row = 1, col = 1, value = "12.5", type = "number"))
            put(16_383, XlsxCellRecord(row = 1, col = 16_383, value = "7.5", type = "number"))
        }
        grid[1_048_576] = TreeMap<Int, XlsxCellRecord>().apply {
            put(16_383, XlsxCellRecord(row = 1_048_576, col = 16_383, value = "20", type = "number"))
        }
        grid[2] = TreeMap<Int, XlsxCellRecord>().apply {
            put(0, XlsxCellRecord(row = 2, col = 0, value = "", type = "formula", formula = "SUM(B1:XFD1048576)"))
        }
        val t0 = System.nanoTime()
        XlsxEngine.evaluateAllFormulasInGrid(grid)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertEquals("40", grid[2]?.get(0)?.value)
        assertTrue("Sparse 17B-cell formula must run fast (< 500 ms), took ${elapsedMs}ms", elapsedMs < 500L)

        // readRange caps giant column spans (A1:XFD200) cleanly
        val xlsx = File(tempFolder.newFolder("issue155_xlsx"), "wide.xlsx")
        XlsxEngine.create(xlsx, listOf(XlsxSheetInput("Data", listOf(listOf("H1", "H2"), listOf(1, 2)))))
        val res = XlsxEngine.readRange(xlsx, rangeA1 = "A1:XFD200")
        assertTrue(res.optBoolean("truncated", false))
        assertTrue(res.getInt("col_count") <= XlsxEngine.MAX_READ_RANGE_COLS)
        assertTrue(res.getInt("row_count") * res.getInt("col_count") <= XlsxEngine.MAX_READ_RANGE_CELLS)
    }

    @Test
    fun issue155_and_159_ooxmlUtf16WhitespaceXxeZipRatioAndWorkspaceSecurity() {
        // BOM-less whitespace-prefixed UTF-16LE & UTF-16BE DOCTYPE blocked in both OfficePackageSecurity & OfficeDocumentExtractor
        val xxePayload = "   \n  <!DOCTYPE foo [<!ENTITY e \"x\">]><root>&e;</root>"
        val utf16LeNoBom = xxePayload.toByteArray(Charsets.UTF_16LE)
        val utf16BeNoBom = xxePayload.toByteArray(Charsets.UTF_16BE)

        for (payload in listOf(utf16LeNoBom, utf16BeNoBom)) {
            try {
                OfficePackageSecurity.parseXmlDomSafe(payload)
                fail("OfficePackageSecurity must block BOM-less whitespace-prefixed UTF-16 DOCTYPE")
            } catch (_: OfficeSecurityException) {
                // expected
            }
            try {
                OfficeDocumentExtractor.parseXmlSafe(payload, org.xml.sax.helpers.DefaultHandler())
                fail("OfficeDocumentExtractor must block BOM-less whitespace-prefixed UTF-16 DOCTYPE")
            } catch (_: OfficeDocumentExtractor.UnsafeArchiveException) {
                // expected
            }
        }

        // Legitimate moderately repetitive XML (~90 KiB) after a small first entry must NOT false-positive on 512 B prefetch
        val xmlSb = StringBuilder("<root>")
        for (i in 0 until 2200) {
            xmlSb.append("<row id=\"").append(i).append("\">value_").append(i * 37).append("_text</row>")
        }
        xmlSb.append("</root>")
        val legitXml = xmlSb.toString().toByteArray(Charsets.UTF_8)
        assertTrue("Expected legitXml >= 64 KiB, got ${legitXml.size}", legitXml.size >= 64 * 1024)
        val legitZip = buildZipBytes(
            mapOf(
                "[Content_Types].xml" to "<Types/>".toByteArray(Charsets.UTF_8),
                "word/document.xml" to legitXml,
            ),
        )
        val parsed = OfficePackageSecurity.readZipSafely(legitZip)
        assertEquals(legitXml.size, parsed.getValue("word/document.xml").size)

        // Real ZIP bomb (> 100x) still rejected
        val bombZip = buildZipBytes(mapOf("word/document.xml" to ByteArray(2 * 1024 * 1024) { '0'.code.toByte() }))
        try {
            OfficePackageSecurity.readZipSafely(bombZip)
            fail("Real ZIP bomb must still be rejected")
        } catch (_: OfficeSecurityException) {
            // expected
        }

        // [OFFICE-04] Reject '?' and '#' extension allowlist bypass
        val ws = tempFolder.newFolder("issue159_ws")
        for (bad in listOf("report.docx?.so", "report.docx#.apk", "sub/a?b.xlsx")) {
            try {
                OfficePackageSecurity.resolveSafeWorkspaceFile(ws, bad)
                fail("Expected OfficeSecurityException for $bad")
            } catch (_: OfficeSecurityException) {
                // expected
            }
        }

        // [OFFICE-05] execAtomicBatch rejects oversized files before reading into memory
        val bigFile = File(ws, "huge.docx")
        java.io.RandomAccessFile(bigFile, "rw").use { it.setLength(OfficePackageSecurity.MAX_COMPRESSED_BYTES + 1024L) }
        val toolset = OfficeDocumentToolset(workspaceDirProvider = { ws })
        val batchOutcome = toolset.execute(
            com.harmony.qwen4.mcp.ParsedMcpToolCall(
                id = "c1",
                rawName = "office_edit",
                arguments = JSONObject()
                    .put("file", "huge.docx")
                    .put("op", "batch")
                    .put("operations", JSONArray().put(JSONObject().put("op", "append_paragraph").put("text", "x"))),
            ),
        )
        assertTrue(batchOutcome.isError)
        assertTrue(batchOutcome.textSummary.contains("exceeds"))
    }

    @Test
    fun issue159_docxPreservesMediaAndHyperlinksAndPptxAlignsShapesAndCaseInsensitiveRemove() {
        val dir = tempFolder.newFolder("issue159_office")

        // [OFFICE-06] DocxEngine searchReplace preserves <w:drawing>, <w:hyperlink>, and bookmarks
        val docx = File(dir, "rich.docx")
        DocxEngine.create(docx, title = "Doc")
        val docxEntries = OfficePackageSecurity.readZipSafely(docx)
        val customDocXml = OfficePackageSecurity.XML_DECL +
            """<w:document xmlns:w="${DocxEngine.W_NS}" xmlns:r="${OfficePackageSecurity.DOC_REL_NS}">""" +
            """<w:body><w:p>""" +
            """<w:bookmarkStart w:id="0" w:name="bm1"/>""" +
            """<w:r><w:t xml:space="preserve">Hello {{</w:t></w:r>""" +
            """<w:r><w:t xml:space="preserve">name}}</w:t></w:r>""" +
            """<w:r><w:drawing><w:t>img</w:t></w:drawing></w:r>""" +
            """<w:hyperlink r:id="rId1"><w:r><w:t>Link {{name}}</w:t></w:r></w:hyperlink>""" +
            """<w:bookmarkEnd w:id="0"/>""" +
            """</w:p></w:body></w:document>"""
        docxEntries["word/document.xml"] = customDocXml.toByteArray(Charsets.UTF_8)
        OfficePackageSecurity.writeZipAtomically(docx, docxEntries)

        val sr = DocxEngine.searchReplace(docx, "{{name}}", "Hashem")
        assertEquals(2, sr.replacedCount)
        val updatedDocXml = String(OfficePackageSecurity.readZipSafely(docx).getValue("word/document.xml"), Charsets.UTF_8)
        assertTrue("Must preserve <w:drawing>", updatedDocXml.contains("drawing"))
        assertTrue("Must preserve <w:hyperlink>", updatedDocXml.contains("hyperlink"))
        assertTrue("Must preserve <w:bookmarkStart>", updatedDocXml.contains("bookmarkStart"))
        assertTrue("Must preserve <w:bookmarkEnd>", updatedDocXml.contains("bookmarkEnd"))
        assertTrue(updatedDocXml.contains("Hello Hashem"))
        assertTrue(updatedDocXml.contains("Link Hashem"))
        assertFalse("Hyperlink text must not be duplicated into direct runs", updatedDocXml.contains("Hello HashemLink"))

        // [OFFICE-02] PptxEngine shapeIndex aligns 1-to-1 with extractSlideShapes when an empty <p:txBody> precedes real text
        val pptx = File(dir, "deck.pptx")
        PptxEngine.create(
            pptx,
            slides = listOf(
                PptxSlideInput(title = "Slide One", bullets = listOf("Point A")),
                PptxSlideInput(title = "Slide Two", bullets = listOf("Point B")),
            ),
        )
        val pptEntries = OfficePackageSecurity.readZipSafely(pptx)
        val slide1Xml = String(pptEntries.getValue("ppt/slides/slide1.xml"), Charsets.UTF_8)
        val emptyPlaceholderShape =
            """<p:sp><p:nvSpPr><p:cNvPr id="99" name="Empty"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/><a:p/></p:txBody></p:sp>"""
        val injectedSlide1 = slide1Xml.replaceFirst("<p:sp>", "$emptyPlaceholderShape<p:sp>")
        pptEntries["ppt/slides/slide1.xml"] = injectedSlide1.toByteArray(Charsets.UTF_8)
        // Also rename slide2 rels to mixed case to verify [OFFICE-03] case-insensitive removal
        val s2RelsBytes = pptEntries.remove("ppt/slides/_rels/slide2.xml.rels")!!
        pptEntries["ppt/slides/_rels/Slide2.xml.rels"] = s2RelsBytes
        OfficePackageSecurity.writeZipAtomically(pptx, pptEntries)

        val beforeRead = PptxEngine.readSlide(pptx, 1)
        assertEquals(2, beforeRead.getJSONArray("shapes").length())
        PptxEngine.updateSlide(pptx, slideNumber = 1, shapeIndex = 2, text = "Updated Body")
        val afterRead = PptxEngine.readSlide(pptx, 1)
        assertEquals("Slide One", afterRead.getJSONArray("shapes").getJSONObject(0).getString("text"))
        assertEquals("Updated Body", afterRead.getJSONArray("shapes").getJSONObject(1).getString("text"))

        // [OFFICE-03] removeSlide removes mixed-case Slide2.xml.rels cleanly
        PptxEngine.removeSlide(pptx, 2)
        val remainingKeys = OfficePackageSecurity.readZipSafely(pptx).keys.map { it.lowercase(Locale.ROOT) }
        assertFalse(remainingKeys.contains("ppt/slides/_rels/slide2.xml.rels"))
    }

    @Test
    fun issue155_threePackCompanionProgressV7W2PairingAndSubdirManifestPaths() {
        // 1. Missing .q4img.json companions keep Image Generation PAUSED_PARTIAL instead of falsely INSTALLED
        val imgArts = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.IMAGE_GENERATION)
        val primaryOnlyInstalled = imgArts.associate { it.filename to it.sizeBytes }
        val pMissingComp = HarmonyPackCatalog.computePackProgress(
            packId = HarmonyPackId.IMAGE_GENERATION,
            artifacts = imgArts,
            installedSizesByFilename = primaryOnlyInstalled,
        )
        val expectedCompanions = imgArts.mapNotNull { it.companionArtifact }
        assertEquals(3, expectedCompanions.size)
        assertEquals(HarmonyPackStatus.PAUSED_PARTIAL, pMissingComp.status)
        assertTrue("Missing companion must leave remainingBytes > 0", pMissingComp.remainingBytes > 0L)
        assertEquals(imgArts.size + expectedCompanions.size, pMissingComp.totalCount)
        assertEquals(imgArts.size, pMissingComp.installedCount)

        val withComp = primaryOnlyInstalled + expectedCompanions.associate { it.filename to it.sizeBytes }
        val pComplete = HarmonyPackCatalog.computePackProgress(
            packId = HarmonyPackId.IMAGE_GENERATION,
            artifacts = imgArts,
            installedSizesByFilename = withComp,
        )
        assertEquals(HarmonyPackStatus.INSTALLED, pComplete.status)
        assertEquals(100, pComplete.percent)
        assertEquals(0L, pComplete.remainingBytes)

        // 2. V7 trunk pairs with V7 / SHARED lm_head W2 overlay
        val dir = tempFolder.newFolder("issue155_v7")
        val v7Trunk = File(dir, "Qwen4-35B-A3B-Harmony-V7_fitq2.q4rm").apply { writeBytes(ByteArray(16)) }
        val v7LmHead = File(dir, "lm_head_2bit_fwht128_v7.q4sc").apply { writeBytes(ByteArray(16)) }
        val paired = ModelRepository.resolvePairedLocalArtifacts(
            listOf(
                LocalModelFile(v7Trunk, ModelRole.TRUNK, 16L),
                LocalModelFile(v7LmHead, ModelRole.OVERLAY, 16L),
            ),
        )
        assertEquals(ModelGeneration.V7, paired.trunkGeneration)
        assertEquals(v7LmHead.name, paired.lmHeadW2Overlay?.file?.name)

        // 3. parseManifestJson preserves subdirectory paths in remoteRelativePath / downloadUrl
        val manifestJson = """
            {
              "files": [
                {
                  "id": "v7_trunk",
                  "filename": "v7/Qwen4-35B-A3B-Harmony-V7.q4rm",
                  "role": "trunk",
                  "size_bytes": 12000000000,
                  "sha256": "${"a".repeat(64)}"
                }
              ]
            }
        """.trimIndent()
        val parsed = ModelCatalog.parseManifestJson(manifestJson)
        assertEquals(1, parsed.size)
        assertEquals("Qwen4-35B-A3B-Harmony-V7.q4rm", parsed[0].filename)
        assertEquals("v7/Qwen4-35B-A3B-Harmony-V7.q4rm", parsed[0].remoteRelativePath)
        assertEquals("${ModelCatalog.HF_BASE_URL}v7/Qwen4-35B-A3B-Harmony-V7.q4rm", parsed[0].downloadUrl)
    }

    // -------------------------------------------------------------------------
    // Issue #156: Markdown incremental parser GFM table code-fence parity & StreamingTableSplitter
    // -------------------------------------------------------------------------

    @Test
    fun issue156_markdownGfmTableTripleBackticksAndStreamingCodeFenceSuppression() {
        val md = """
            | Token | Meaning |
            | --- | --- |
            ```code``` | inline triple backticks

            ```python
            print("hello")
            ```
        """.trimIndent()

        val fullBlocks = MarkdownParser.parse(md)
        val inc = IncrementalMarkdownParser()
        var latest = emptyList<com.harmony.qwen4.ui.MdBlock>()
        for (i in 1..md.length) {
            latest = inc.parseIncremental(md.substring(0, i))
        }
        assertEquals("Incremental parse must match full parse 1:1", fullBlocks, latest)

        // Streaming pipe table INSIDE an unclosed code fence must NOT be split as a live GFM table row
        val insideFence = "```markdown\n| ColA | ColB |\n| --- | --- |\n| partial | row"
        assertFalse(StreamingTableSplitter.isTailInsideGfmTable("```markdown\n| ColA | ColB |\n| --- | --- |\n"))
        val split = StreamingTableSplitter.splitForStreaming(insideFence, isStreaming = true)
        assertEquals("", split.trailingTableLine)
        assertEquals(insideFence, split.committedMarkdown)
    }

    // -------------------------------------------------------------------------
    // Issue #158: Q4DY DFly2 magic, StoragePreflight, Q4pcCacheManager, ResumableHttpDownloader
    // -------------------------------------------------------------------------

    @Test
    fun issue158_q4dyMagicStoragePreflightDeleteAndQ4pcCacheMonotonicity() {
        // 1. Q4DY magic accepted for ModelRole.DFLASH2
        val q4dyHeader = ByteArray(64)
        ByteBuffer.wrap(q4dyHeader).order(ByteOrder.LITTLE_ENDIAN).putInt(0, HarmonyBinaryValidator.MAGIC_Q4DY)
        val q4dyRes = HarmonyBinaryValidator.validateBytes(q4dyHeader, "dfly2_shisuiki_v2_hc3_w4.q4d", ModelRole.DFLASH2)
        assertTrue(q4dyRes.valid)
        assertEquals("Q4DY", q4dyRes.magicTag)

        // 2. [DL-02] StoragePreflight sets mustDeleteCorruptFile=true for missing/malformed expected SHA-256
        val missingRes = StoragePreflight.verifySupplementalArtifactStrict(
            filename = "dflash2.q4d",
            role = ModelRole.DFLASH2,
            expectedSha256 = "",
            actualSha256 = "a".repeat(64),
            requirePinnedHash = true,
        )
        assertFalse(missingRes.ok)
        assertTrue(missingRes.mustDeleteCorruptFile)

        val malformedRes = StoragePreflight.verifySupplementalArtifactStrict(
            filename = "dflash2.q4d",
            role = ModelRole.DFLASH2,
            expectedSha256 = "not_a_valid_sha",
            actualSha256 = "a".repeat(64),
            requirePinnedHash = false,
        )
        assertFalse(malformedRes.ok)
        assertTrue(malformedRes.mustDeleteCorruptFile)

        // 3. [DL-08] Q4pcCacheManager.resolveBudget is monotonic with requireDefaultOnFreeFloor = true
        val gib = 1024L * 1024L * 1024L
        val b25Floor = Q4pcCacheManager.resolveBudget(
            prefEnabled = true,
            availableBytes = (2.5 * gib).toLong(),
            totalStorageBytes = 256L * gib,
            requireDefaultOnFreeFloor = true,
        )
        assertFalse("2.5 GiB must be disabled when 4 GiB default-ON floor is required", b25Floor.effectiveEnabled)
        assertTrue(b25Floor.pauseDiskWrites)

        // 4. [DL-08] maintainCacheDir purges corrupt .q4state files (fileFp == null)
        val cacheDir = tempFolder.newFolder("issue158_q4pc")
        val corruptFile = File(cacheDir, "corrupt_truncated.q4state").apply { writeBytes(ByteArray(32) { 0x55 }) }
        val maint = Q4pcCacheManager.maintainCacheDir(
            q4pcDir = cacheDir,
            activeModelFpSha256Hex = "a".repeat(64),
            availableBytes = 20L * gib,
            totalStorageBytes = 256L * gib,
        )
        assertFalse("Corrupt .q4state must be purged", corruptFile.exists())
        assertEquals(1, maint.deletedFpMismatch)
    }

    @Test
    fun issue158_resumableHttpDownloaderDl01Dl03Dl04Dl06Guards() {
        // [DL-04] finalizeAndVerify returns failure Result instead of throwing on missing .part file
        val dir = tempFolder.newFolder("issue158_dl")
        val missingPart = File(dir, "missing.bin.part")
        val finalizeRes = ResumableHttpDownloader.finalizeAndVerify(
            partFile = missingPart,
            metaFile = File(dir, "missing.bin.part.meta"),
            destFile = File(dir, "missing.bin"),
            expectedSha256 = "",
            usedUrl = "https://example.com/missing.bin",
            parallelUsed = false,
            chunksDownloaded = 1,
        )
        assertFalse(finalizeRes.success)
        assertTrue(finalizeRes.error.contains("Storage I/O error"))

        // [DL-01] Blocked non-official URL fails without allowCustomValidatedUrl; invalid custom URL also fails
        val blockedCustom = ResumableHttpDownloader.download(
            url = "http://insecure.example.com/model.q4rm",
            destFile = File(dir, "blocked.q4rm"),
            expectedSizeBytes = 0L,
            expectedSha256 = "",
            isCancelled = { false },
            onProgress = {},
            allowCustomValidatedUrl = true,
            customExpectedRole = ModelRole.TRUNK,
        )
        assertFalse(blockedCustom.success)

        // Local ServerSocket HTTP test server for [DL-03] & [DL-06] (zero com.sun.* dependency)
        val payload = "0123456789ABCDEFGHIJ".toByteArray(Charsets.US_ASCII) // 20 bytes
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val serverThread = Thread {
            while (running.get()) {
                val sock = try {
                    server.accept()
                } catch (_: Throwable) {
                    break
                }
                try {
                    sock.soTimeout = 3000
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
                    val reqLine = reader.readLine() ?: continue
                    val path = reqLine.split(' ').getOrNull(1).orEmpty()
                    var rangeHeader = ""
                    while (true) {
                        val h = reader.readLine() ?: break
                        if (h.isEmpty()) break
                        if (h.startsWith("Range:", ignoreCase = true)) {
                            rangeHeader = h.substringAfter(':').trim()
                        }
                    }
                    val out = sock.getOutputStream()
                    when (path) {
                        "/no_cr" -> {
                            out.write("HTTP/1.1 206 Partial Content\r\nContent-Length: 1\r\nConnection: close\r\n\r\n0".toByteArray(Charsets.US_ASCII))
                        }
                        "/bad_cr_start" -> {
                            if (rangeHeader == "bytes=0-0") {
                                out.write(
                                    ("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/${payload.size}\r\n" +
                                        "Content-Length: 1\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                                )
                                out.write(byteArrayOf(payload[0]))
                            } else {
                                out.write(
                                    ("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-${payload.size - 1}/${payload.size}\r\n" +
                                        "Content-Length: ${payload.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                                )
                                out.write(payload)
                            }
                        }
                        "/truncated" -> {
                            out.write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
                                    .toByteArray(Charsets.US_ASCII),
                            )
                            out.write(payload, 0, 5)
                        }
                        "/fallback_200" -> {
                            out.write(
                                ("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
                                    .toByteArray(Charsets.US_ASCII),
                            )
                            out.write(payload)
                        }
                        else -> {
                            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                        }
                    }
                    out.flush()
                } catch (_: Throwable) {
                    // ignore test teardown sockets
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val base = "http://127.0.0.1:${server.localPort}"

            // [DL-06a] resolveEndpointOnce on 206 without Content-Range must NOT return 1L
            val ep = ResumableHttpDownloader.resolveEndpointOnce("$base/no_cr")
            assertNotNull(ep)
            assertEquals(-1L, ep!!.totalBytes)
            assertFalse(ep.acceptsRanges)

            // [DL-06b] downloadSingleStream rejects 206 with mismatched Content-Range start offset
            val destBadCr = File(dir, "bad_cr.bin")
            File(dir, "bad_cr.bin.part").writeBytes(payload.copyOf(5))
            val badCrRes = ResumableHttpDownloader.download(
                url = "$base/bad_cr_start",
                destFile = destBadCr,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = "",
                isCancelled = { false },
                onProgress = {},
                maxStreams = 1,
                allowLoopbackForTest = true,
            )
            assertFalse(badCrRes.success)
            assertTrue(badCrRes.error.contains("Content-Range"))

            // [DL-06c] downloadSingleStream detects truncated EOF read (written < totalBytes)
            val destTrunc = File(dir, "trunc.bin")
            val truncRes = ResumableHttpDownloader.download(
                url = "$base/truncated",
                destFile = destTrunc,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = "",
                isCancelled = { false },
                onProgress = {},
                maxStreams = 1,
                allowLoopbackForTest = true,
            )
            assertFalse(truncRes.success)

            // [DL-03] Fallback from parallel to single-stream deletes BOTH .part.meta and sparse zero-filled .part
            val destFb = File(dir, "fallback.bin")
            val sparsePart = File(dir, "fallback.bin.part").apply { writeBytes(ByteArray(payload.size)) }
            val metaFile = File(dir, "fallback.bin.part.meta")
            ResumableHttpDownloader.ChunkMeta.save(
                metaFile,
                ResumableHttpDownloader.ChunkMeta(payload.size.toLong(), 10L, emptySet(), "$base/fallback_200"),
            )
            val fbRes = ResumableHttpDownloader.download(
                url = "$base/fallback_200",
                destFile = destFb,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = "",
                isCancelled = { false },
                onProgress = {},
                maxStreams = 4,
                allowLoopbackForTest = true,
            )
            assertTrue("Fallback download should succeed cleanly: ${fbRes.error}", fbRes.success)
            assertEquals(String(payload, Charsets.US_ASCII), destFb.readText(Charsets.US_ASCII))
            assertFalse(metaFile.exists())
            assertFalse(sparsePart.exists())
        } finally {
            running.set(false)
            runCatching { server.close() }
            runCatching { serverThread.join(1000) }
        }
    }

    // -------------------------------------------------------------------------
    // Issue #160 & #163: Arabic RTL / Localization, WebResearch SSRF, DocumentReader
    // -------------------------------------------------------------------------

    @Test
    fun issue160_and_163_webResearchOctalHexSsrfDocumentReaderAndArabicLocalization() {
        // [C5-AND-7] Octal, hex, shorthand, and out-of-range IPv4 SSRF bypasses blocked
        val blockedUrls = listOf(
            "https://0177.0.0.1/",
            "https://012.0.0.1/",
            "https://0144.0100.0.1/",
            "https://0x7f.0.0.1/",
            "https://127.1/",
            "https://127.0.1/",
            "https://300.0.0.1/",
            "https://00.0.0.1/",
        )
        for (u in blockedUrls) {
            assertFalse("SSRF guard MUST block $u", WebResearchEngine.isSafePublicHttpsUrl(u))
        }
        assertTrue(WebResearchEngine.isSafePublicHttpsUrl("https://1.1.1.1/"))
        assertTrue(WebResearchEngine.isSafePublicHttpsUrl("https://en.wikipedia.org/wiki/Al-Khalil"))

        // [C5-AND-10] DocumentReader Arabic localization + Locale.US preservation
        assertEquals("1.8K words", DocumentReader.formatWordCount(1800))
        assertEquals("Text · 14 words", DocumentReader.buildBadgeText("Text", wordCount = 14))
        val arBadge = DocumentReader.buildBadgeText("Text", wordCount = 14, isArabic = true)
        assertTrue("Arabic badge must use Arabic 'نص' and 'كلمة'", arBadge.contains("نص") && arBadge.contains("كلمة"))
        assertTrue("Arabic badge must isolate numbers with LRI/PDI", arBadge.contains("\u206614\u2069"))

        // [LIVE-AR-6] Arabic Supertonic-3 isolation & Clear Session Cache + ETA helpers
        assertTrue(ArabicStrings.audioWorkflow.neuralVoiceTitle.contains("\u2066Supertonic-3\u2069"))
        assertTrue(ArabicStrings.imageGen.installPackWifiHint.contains("\u2066~6.2 GiB\u2069"))
        assertTrue(ArabicStrings.clearSessionCacheMbBtn(410.0).contains("مسح ذاكرة الجلسة المؤقتة"))
        assertTrue(ArabicStrings.clearSessionCacheMbBtn(410.0).contains("\u2066410 MB\u2069"))
        assertTrue(ArabicStrings.clearSessionCacheFilesBtn(3, "410 MB").contains("مسح ذاكرة الجلسة المؤقتة"))
        assertEquals("Clear Session Cache (410 MB)", EnglishStrings.clearSessionCacheMbBtn(410.0))
        assertTrue(ArabicStrings.clearSessionCacheDoneToast.contains("تم مسح"))
        assertTrue(ArabicStrings.formatDownloadEtaLabel(513L).contains("متبقي"))
        assertEquals("8m 33s left", EnglishStrings.formatDownloadEtaLabel(513L))

        // values-ar/strings.xml BiDi isolates on endpoint meta & USB-C loopback
        val arXml = resolveRepoFile("app/src/main/res/values-ar/strings.xml").readText()
        assertTrue(arXml.contains("الربط \\u2066%1\$s\\u2069 · المنفذ \\u2066%2\$d\\u2069 · النموذج \\u2066%3\$s\\u2069"))
        assertTrue(arXml.contains("كابل \\u2066USB-C (127.0.0.1)\\u2069"))
    }

    // -------------------------------------------------------------------------
    // Issue #164: O(N^2) Arabic poetry ReDoS & verify_arabic_meter unbounded DoS
    // -------------------------------------------------------------------------

    @Test
    fun issue164_arabicProsodyReDosLinearTimeAndToolsetInputCaps() {
        // Adversarial 10 KB whitespace line (previously took 2,624 ms -> Android ANR!)
        val adversarial = "أ" + " ".repeat(5000) + "ب" + " ".repeat(5000) + "ج"
        val t0 = System.nanoTime()
        assertNull(ArabicProsodyEngine.parseUnfencedCoupletLine(adversarial))
        val fenced = ArabicProsodyEngine.parseFencedPoetryLines(adversarial)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("ReDoS guard MUST finish in < 200 ms, took ${elapsedMs}ms", elapsedMs < 200L)
        assertEquals(1, fenced.size)
        assertTrue(fenced[0].sadr.length <= ArabicProsodyEngine.MAX_COUPLET_LINE_CHARS)

        // Legitimate multi-space & ornament dividers still split identically
        val couplet = ArabicProsodyEngine.parseUnfencedCoupletLine(
            "قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ   ***   بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ",
        )
        assertNotNull(couplet)
        assertEquals("قِفَا نَبْكِ مِنْ ذِكْرَى حَبِيبٍ وَمَنْزِلِ", couplet!!.couplet.sadr)
        assertEquals("بِسِقْطِ اللِّوَى بَيْنَ الدَّخُولِ فَحَوْمَلِ", couplet.couplet.ajuz)

        // Fenced poetry count capped at 256
        val manyLines = (1..400).joinToString("\n") { "قِفَا نَبْكِ   بِسِقْطِ اللِّوَى" }
        assertEquals(ArabicProsodyEngine.MAX_FENCED_POETRY_COUPLETS, ArabicProsodyEngine.parseFencedPoetryLines(manyLines).size)

        // ArabicProsodyToolset rejects oversized poem, abyat, and hemistich payloads
        val bigPoem = ArabicProsodyToolset.verifyJson(JSONObject().put("poem", "أ".repeat(ArabicProsodyToolset.MAX_POEM_CHARS + 10)))
        assertFalse(bigPoem.getBoolean("ok"))

        val manyAbyat = JSONArray().apply {
            for (i in 0..ArabicProsodyToolset.MAX_ABYAT) {
                put(JSONObject().put("sadr", "قِفَا نَبْكِ").put("ajuz", "بِسِقْطِ اللِّوَى"))
            }
        }
        val bigAbyat = ArabicProsodyToolset.verifyJson(JSONObject().put("abyat", manyAbyat))
        assertFalse(bigAbyat.getBoolean("ok"))

        val longHemistich = ArabicProsodyToolset.verifyJson(
            JSONObject().put("sadr", "ق".repeat(ArabicProsodyToolset.MAX_HEMISTICH_CHARS + 1)).put("ajuz", "بِسِقْطِ"),
        )
        assertFalse(longHemistich.getBoolean("ok"))
    }

    // -------------------------------------------------------------------------
    // Issue #165: HTML5 abrupt/bang comment CSP bypass & SafeAndroidIntents JSON null
    // -------------------------------------------------------------------------

    @Test
    fun issue165_html5AbruptAndBangCommentsCannotBypassCspOrRtlDetection() {
        val payloads = listOf(
            """<!--><script>alert(1)</script><head></head>""",
            """<!---><iframe src="data:text/html,x"></iframe><head></head>""",
            """<!-- benign --!><script>alert(1)</script><head></head>""",
        )
        for (raw in payloads) {
            val injected = ArtifactExtractor.injectStrictOfflineCsp(raw)
            val cspIdx = injected.indexOf("Content-Security-Policy")
            val activeIdx = minOf(
                injected.indexOf("<script").takeIf { it >= 0 } ?: Int.MAX_VALUE,
                injected.indexOf("<iframe").takeIf { it >= 0 } ?: Int.MAX_VALUE,
            )
            assertTrue("CSP meta MUST be injected BEFORE active tag in: $injected", cspIdx in 0 until activeIdx)
        }

        // RTL <html lang="ar" dir="rtl"> after abrupt/bang comment must be detected without double-wrapping
        val arDoc = """<!--><html lang="ar" dir="rtl"><head><title>مرحبا</title></head><body>مرحبا بالعالم</body></html>"""
        val built = LiveCanvasSandboxPolicy.buildSandboxedDocument(
            LiveCanvasBlock(kind = LiveCanvasBlock.Kind.HTML, title = "AR", source = arDoc, isRtl = true),
        )
        assertEquals("Must not double-wrap <html> tag", 1, Regex("<html\\b", RegexOption.IGNORE_CASE).findAll(built).count())
        assertTrue(built.indexOf("Content-Security-Policy") < built.indexOf("<body>"))
    }

    @Test
    fun issue165_safeAndroidIntentsIgnoresExplicitJsonNullValues() {
        val apps = listOf(LaunchableAppEntry("com.android.deskclock", "Clock"))

        // open_app with package_name: null must fall back cleanly to app_name
        val openRes = SafeAndroidIntents.dispatchToolCall(
            toolName = SafeAndroidIntents.TOOL_OPEN_APP,
            argsJson = """{"package_name": null, "app_name": "Clock"}""",
            installedApps = apps,
        )
        assertTrue("Expected open_app to succeed when package_name is JSON null: ${openRes.message}", openRes.ok)
        assertEquals("com.android.deskclock", openRes.spec?.targetPackage)

        // add_calendar_event with null optional fields must NOT inject "null" or 0L epoch timestamps
        val calRes = SafeAndroidIntents.dispatchToolCall(
            toolName = SafeAndroidIntents.TOOL_ADD_CALENDAR_EVENT,
            argsJson = """{"title": "Standup", "description": null, "location": null, "begin_time_ms": null, "end_time_ms": null}""",
        )
        assertTrue(calRes.ok)
        val calExtras = calRes.spec!!.extras
        assertFalse(calExtras.containsKey(SafeAndroidIntents.EXTRA_CALENDAR_DESCRIPTION_SAFE))
        assertFalse(calExtras.containsKey(SafeAndroidIntents.EXTRA_CALENDAR_LOCATION_SAFE))
        assertFalse(calExtras.containsKey(SafeAndroidIntents.EXTRA_CALENDAR_BEGIN_TIME_SAFE))
        assertFalse(calExtras.containsKey(SafeAndroidIntents.EXTRA_CALENDAR_END_TIME_SAFE))

        // set_timer & draft_sms with null label/body must NOT inject literal "null"
        val timerRes = SafeAndroidIntents.dispatchToolCall(
            toolName = SafeAndroidIntents.TOOL_SET_TIMER,
            argsJson = """{"seconds": 60, "label": null}""",
        )
        assertTrue(timerRes.ok)
        assertFalse(timerRes.spec!!.extras.containsKey(SafeAndroidIntents.EXTRA_MESSAGE_SAFE))

        val smsRes = SafeAndroidIntents.dispatchToolCall(
            toolName = SafeAndroidIntents.TOOL_DRAFT_SMS,
            argsJson = """{"recipient": "+15551234567", "body": null}""",
        )
        assertTrue(smsRes.ok)
        assertEquals("", smsRes.spec!!.extras[SafeAndroidIntents.EXTRA_SMS_BODY])
    }

    @Test
    fun round2_docxPreservesTextOrderAroundHyperlinksAndDrawingsWithoutPhantomMatches() {
        val dir = tempFolder.newFolder("round2_docx")
        val docx = File(dir, "order.docx")
        DocxEngine.create(docx, title = "Doc")

        // 1. Text on BOTH sides of <w:hyperlink>
        val entries = OfficePackageSecurity.readZipSafely(docx)
        val hlDocXml = OfficePackageSecurity.XML_DECL +
            """<w:document xmlns:w="${DocxEngine.W_NS}" xmlns:r="${OfficePackageSecurity.DOC_REL_NS}">""" +
            """<w:body><w:p>""" +
            """<w:r><w:t xml:space="preserve">Visit </w:t></w:r>""" +
            """<w:hyperlink r:id="rId1"><w:r><w:t>Harmony</w:t></w:r></w:hyperlink>""" +
            """<w:r><w:t xml:space="preserve"> for old docs.</w:t></w:r>""" +
            """</w:p></w:body></w:document>"""
        entries["word/document.xml"] = hlDocXml.toByteArray(Charsets.UTF_8)
        OfficePackageSecurity.writeZipAtomically(docx, entries)

        // Must NOT falsely match across the intervening <w:hyperlink>
        val phantom = DocxEngine.searchReplace(docx, "Visit  for", "X")
        assertEquals(0, phantom.matchedCount)
        assertEquals(0, phantom.replacedCount)

        // Replacing text after <w:hyperlink> must keep exact DOM & reading order
        val replaced = DocxEngine.searchReplace(docx, "old", "new")
        assertEquals(1, replaced.replacedCount)
        val readBack = DocxEngine.read(docx)
        assertEquals("Visit Harmony for new docs.", readBack.getJSONArray("paragraphs").getJSONObject(0).getString("text"))
        val xmlAfterHl = String(OfficePackageSecurity.readZipSafely(docx).getValue("word/document.xml"), Charsets.UTF_8)
        assertTrue(xmlAfterHl.indexOf("Visit ") < xmlAfterHl.indexOf("<w:hyperlink"))
        assertTrue(xmlAfterHl.indexOf("</w:hyperlink>") < xmlAfterHl.indexOf(" for new docs."))

        // 2. Text on BOTH sides of <w:drawing> AND mixed run containing <w:t> + <w:drawing> + <w:t>
        val drawEntries = OfficePackageSecurity.readZipSafely(docx)
        val drawDocXml = OfficePackageSecurity.XML_DECL +
            """<w:document xmlns:w="${DocxEngine.W_NS}" xmlns:r="${OfficePackageSecurity.DOC_REL_NS}">""" +
            """<w:body>""" +
            """<w:p>""" +
            """<w:r><w:t xml:space="preserve">Before old </w:t></w:r>""" +
            """<w:r><w:drawing><w:t>img</w:t></w:drawing></w:r>""" +
            """<w:r><w:t xml:space="preserve"> after old.</w:t></w:r>""" +
            """</w:p>""" +
            """<w:p>""" +
            """<w:r><w:t xml:space="preserve">Pre old </w:t><w:drawing/><w:t xml:space="preserve"> post old</w:t></w:r>""" +
            """</w:p>""" +
            """</w:body></w:document>"""
        drawEntries["word/document.xml"] = drawDocXml.toByteArray(Charsets.UTF_8)
        OfficePackageSecurity.writeZipAtomically(docx, drawEntries)

        // Must NOT match across <w:drawing> in either separate or mixed runs
        assertEquals(0, DocxEngine.searchReplace(docx, "old  after", "X").matchedCount)
        assertEquals(0, DocxEngine.searchReplace(docx, "old  post", "X").matchedCount)

        val drawRep = DocxEngine.searchReplace(docx, "old", "new")
        assertEquals(4, drawRep.replacedCount)
        val xmlAfterDraw = String(OfficePackageSecurity.readZipSafely(docx).getValue("word/document.xml"), Charsets.UTF_8)
        assertTrue(xmlAfterDraw.indexOf("Before new ") < xmlAfterDraw.indexOf("<w:drawing>"))
        assertTrue(xmlAfterDraw.indexOf("</w:drawing>") < xmlAfterDraw.indexOf(" after new."))
        assertTrue(xmlAfterDraw.indexOf("Pre new ") < xmlAfterDraw.indexOf("<w:drawing/>"))
        assertTrue(xmlAfterDraw.indexOf("<w:drawing/>") < xmlAfterDraw.indexOf(" post new"))
    }

    @Test
    fun round2_pptxUpdateSlidePopulatesEmptyBodyPlaceholderWithoutDuplicatingOrClobberingTitle() {
        val dir = tempFolder.newFolder("round2_pptx")
        val pptx = File(dir, "placeholder.pptx")
        PptxEngine.create(pptx, slides = listOf(PptxSlideInput(title = "Main Title", bullets = emptyList())))

        fun writeSlideWithEmptyBody(leadingEmptyDecor: Boolean) {
            val entries = OfficePackageSecurity.readZipSafely(pptx)
            val decorShape = if (leadingEmptyDecor) {
                """<p:sp><p:nvSpPr><p:cNvPr id="50" name="Decor"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/><a:p/></p:txBody></p:sp>"""
            } else {
                ""
            }
            val slideXml = OfficePackageSecurity.XML_DECL +
                """<p:sld xmlns:p="${PptxEngine.P_NS}" xmlns:a="${PptxEngine.A_NS}" xmlns:r="${OfficePackageSecurity.DOC_REL_NS}">""" +
                """<p:cSld><p:spTree>""" +
                """<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>""" +
                decorShape +
                """<p:sp><p:nvSpPr><p:cNvPr id="2" name="Title 1"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:t>Main Title</a:t></a:r></a:p></p:txBody></p:sp>""" +
                """<p:sp><p:nvSpPr><p:cNvPr id="3" name="Content Placeholder 2"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:lstStyle/><a:p/></p:txBody></p:sp>""" +
                """</p:spTree></p:cSld></p:sld>"""
            entries["ppt/slides/slide1.xml"] = slideXml.toByteArray(Charsets.UTF_8)
            OfficePackageSecurity.writeZipAtomically(pptx, entries)
        }

        // 1. updateSlide(bullets = ...) reuses empty body placeholder instead of creating a duplicate 3rd shape
        writeSlideWithEmptyBody(leadingEmptyDecor = false)
        PptxEngine.updateSlide(pptx, slideNumber = 1, bullets = listOf("Point 1", "Point 2"))
        val afterBullets = PptxEngine.readSlide(pptx, 1)
        assertEquals(2, afterBullets.getJSONArray("shapes").length())
        assertEquals("Main Title", afterBullets.getJSONArray("shapes").getJSONObject(0).getString("text"))
        assertEquals("• Point 1\n• Point 2", afterBullets.getJSONArray("shapes").getJSONObject(1).getString("text"))
        val xmlBullets = String(OfficePackageSecurity.readZipSafely(pptx).getValue("ppt/slides/slide1.xml"), Charsets.UTF_8)
        assertEquals(2, Regex("<p:sp\\b").findAll(xmlBullets).count())

        // 2. updateSlide(text = "Body") with title == null && bullets == null populates empty body, NOT Title!
        writeSlideWithEmptyBody(leadingEmptyDecor = false)
        PptxEngine.updateSlide(pptx, slideNumber = 1, text = "Populated Body")
        val afterText = PptxEngine.readSlide(pptx, 1)
        assertEquals(2, afterText.getJSONArray("shapes").length())
        assertEquals("Main Title", afterText.getJSONArray("shapes").getJSONObject(0).getString("text"))
        assertEquals("Populated Body", afterText.getJSONArray("shapes").getJSONObject(1).getString("text"))

        // 3. Leading empty decorative shape before Title + empty body placeholder after Title does NOT clobber Title
        writeSlideWithEmptyBody(leadingEmptyDecor = true)
        PptxEngine.updateSlide(pptx, slideNumber = 1, bullets = listOf("Safe Item"))
        val afterDecor = PptxEngine.readSlide(pptx, 1)
        assertEquals(2, afterDecor.getJSONArray("shapes").length())
        assertEquals("Main Title", afterDecor.getJSONArray("shapes").getJSONObject(0).getString("text"))
        assertEquals("• Safe Item", afterDecor.getJSONArray("shapes").getJSONObject(1).getString("text"))
        val xmlDecor = String(OfficePackageSecurity.readZipSafely(pptx).getValue("ppt/slides/slide1.xml"), Charsets.UTF_8)
        assertEquals(3, Regex("<p:sp\\b").findAll(xmlDecor).count())
    }

    @Test
    fun round2_liveCanvasSheetScopesWebViewRefInsideKeyAndModelDownloadWorkerPropagatesByomProfileId() {
        // 1. LiveCanvasSheet must scope per-generation localWebViewRef, localDisposed, and DisposableEffect(Unit)
        // INSIDE key(block, renderGeneration, isDark) so a forgotten effect can never destroy the next WebView.
        val canvasSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/ui/LiveCanvasSheet.kt").readText()
        val keyIdx = canvasSrc.indexOf("key(block, renderGeneration, isDark)")
        assertTrue("Expected key(block, renderGeneration, isDark)", keyIdx > 0)
        val beforeKey = canvasSrc.substring(0, keyIdx)
        val afterKey = canvasSrc.substring(keyIdx)
        assertFalse("Must not keep unkeyed outer webViewRef before key(...)", beforeKey.contains("AtomicReference<WebView?>"))
        assertFalse("Must not keep outer DisposableEffect before key(...)", beforeKey.contains("DisposableEffect("))
        assertTrue("Expected localWebViewRef inside key(...)", afterKey.contains("val localWebViewRef = remember { AtomicReference<WebView?>(null) }"))
        assertTrue("Expected localDisposed inside key(...)", afterKey.contains("val localDisposed = remember { AtomicBoolean(false) }"))
        assertTrue("Expected DisposableEffect inside key(...)", afterKey.contains("DisposableEffect(block, renderGeneration, showCode, isDark)"))

        // 2. Every DownloadProgressBus.update inside ModelDownloadWorker.doWork() must forward profileId = byomProfileId
        val workerSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/models/ModelDownloadWorker.kt").readText()
        val doWorkStart = workerSrc.indexOf("override suspend fun doWork(): Result")
        val companionStart = workerSrc.indexOf("companion object {", startIndex = doWorkStart)
        assertTrue(doWorkStart > 0 && companionStart > doWorkStart)
        val doWorkBody = workerSrc.substring(doWorkStart, companionStart)
        val updateCallCount = Regex("DownloadProgressBus\\.update\\(").findAll(doWorkBody).count()
        val profileIdCount = Regex("profileId\\s*=\\s*byomProfileId").findAll(doWorkBody).count()
        assertTrue("Expected >= 7 DownloadProgressBus.update calls in doWork(), found $updateCallCount", updateCallCount >= 7)
        assertEquals(
            "Every DownloadProgressBus.update in ModelDownloadWorker.doWork() must propagate profileId = byomProfileId",
            updateCallCount,
            profileIdCount,
        )
    }
}
