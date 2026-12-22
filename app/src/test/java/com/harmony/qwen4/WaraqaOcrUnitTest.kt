// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.ComponentCallbacks2
import com.harmony.qwen4.data.DocumentKind
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.ocr.WaraqaAssetExtractor
import com.harmony.qwen4.ocr.WaraqaDocumentPage
import com.harmony.qwen4.ocr.WaraqaDocumentResult
import com.harmony.qwen4.ocr.WaraqaLineResult
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.ocr.WaraqaPageProgress
import com.harmony.qwen4.ocr.WaraqaPageResult
import com.harmony.qwen4.ocr.WaraqaVisionGrounder
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.lang.reflect.Modifier

class WaraqaOcrUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate repo file $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate app file $relativePath from cwd=${File(".").absolutePath}")
    }

    private class FakeWaraqaBackend(
        override val isAvailable: Boolean = true,
        override val unavailableReason: String = "",
        var initReturnHandle: Long = 101L,
        var onRecognizePage: (Long, ByteArray, Int, Int, Boolean) -> String = { _, _, _, _, _ ->
            """{"text":"بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ","lines":[{"text":"بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ","conf":0.992,"box":[12.5,20.0,480.0,64.5]}],"elapsed_ms":142.6,"backend":"arm64_i8mm"}"""
        },
        var onRecognizeLine: (Long, ByteArray, Int, Int) -> String = { _, _, _, _ ->
            """{"text":"اللُّغَةُ العَرَبِيَّةُ","lines":[{"text":"اللُّغَةُ العَرَبِيَّةُ","conf":0.985,"box":[0,0,320,64]}],"elapsed_ms":18.4,"backend":"arm64_i8mm"}"""
        },
    ) : WaraqaOcrBackend {
        var initCalls = 0
        var destroyCalls = 0
        var lastInitPath = ""
        var lastInitThreads = 0
        var lastAutoOrient = false
        val destroyedHandles = mutableListOf<Long>()

        override fun init(q4ocrPath: String, numThreads: Int): Long {
            initCalls++
            lastInitPath = q4ocrPath
            lastInitThreads = numThreads
            return initReturnHandle
        }

        override fun recognizePageRgba(
            handle: Long,
            rgbaBytes: ByteArray,
            width: Int,
            height: Int,
            autoOrient: Boolean,
        ): String {
            lastAutoOrient = autoOrient
            return onRecognizePage(handle, rgbaBytes, width, height, autoOrient)
        }

        override fun recognizeLineRgba(
            handle: Long,
            rgbaBytes: ByteArray,
            width: Int,
            height: Int,
        ): String = onRecognizeLine(handle, rgbaBytes, width, height)

        override fun destroy(handle: Long) {
            destroyCalls++
            destroyedHandles += handle
        }
    }

    @Test
    fun parsesFrozenJniJsonResponseWithArabicTashkeelAndQuranicGlyphs() {
        val raw = """
            {
              "text": "﴿بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ﴾\nقَالَ رَسُولُ اللَّهِ ﷺ: طَلَبُ العِلْمِ فَرِيضَةٌ",
              "lines": [
                {"text": "﴿بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ﴾", "conf": 0.994, "box": [16.5, 24.0, 512.0, 72.5]},
                {"text": "قَالَ رَسُولُ اللَّهِ ﷺ: طَلَبُ العِلْمِ فَرِيضَةٌ", "conf": 0.986, "box": [14.0, 88.0, 520.0, 138.0]}
              ],
              "elapsed_ms": 154.8,
              "backend": "arm64_i8mm",
              "rotation": 0
            }
        """.trimIndent()

        val parsed = WaraqaNativeBridge.parseRecognitionJson(raw)
        assertTrue(parsed.isSuccess)
        assertEquals(2, parsed.lines.size)
        assertTrue("Must preserve tashkeel", parsed.text.contains("\u064E") && parsed.text.contains("\u0651"))
        assertTrue("Must preserve Quranic ornate parentheses", parsed.text.contains("﴿") && parsed.text.contains("﴾"))
        assertTrue("Must preserve ﷺ ligature", parsed.text.contains("ﷺ"))
        assertEquals(154.8, parsed.elapsedMs, 0.01)
        assertEquals("arm64_i8mm", parsed.backend)
        assertEquals(0.99f, parsed.meanConfidence, 0.005f)

        val firstBox = parsed.lines[0].box
        assertNotNull(firstBox)
        assertEquals(16.5f, firstBox!!.x0, 0.01f)
        assertEquals(495.5f, firstBox.width, 0.01f)
        assertEquals(48.5f, firstBox.height, 0.01f)
    }

    @Test
    fun parsesJsonErrorMalformedEmptyAndClampsConfidenceSafely() {
        val emptyRes = WaraqaNativeBridge.parseRecognitionJson("   ")
        assertFalse(emptyRes.isSuccess)
        assertTrue(emptyRes.error.contains("Empty"))

        val invalidRes = WaraqaNativeBridge.parseRecognitionJson("{not valid json")
        assertFalse(invalidRes.isSuccess)
        assertTrue(invalidRes.error.contains("Invalid OCR JSON"))

        val errRes = WaraqaNativeBridge.parseRecognitionJson("""{"error":"model corrupt","elapsed_ms":1.2,"backend":"scalar"}""")
        assertFalse(errRes.isSuccess)
        assertEquals("model corrupt", errRes.error)

        // Missing top-level text falls back cleanly to joining lines; out-of-range conf clamps to [0, 1]
        val lineOnly = WaraqaNativeBridge.parseRecognitionJson(
            """{"lines":[{"text":"السطر الأول","conf":1.4},{"text":"السطر الثاني","conf":-0.2}],"elapsed_ms":-5.0}""",
        )
        assertTrue(lineOnly.isSuccess)
        assertEquals("السطر الأول\nالسطر الثاني", lineOnly.text)
        assertEquals(1.0f, lineOnly.lines[0].confidence, 0.001f)
        assertEquals(0.0f, lineOnly.lines[1].confidence, 0.001f)
        assertEquals(0.0, lineOnly.elapsedMs, 0.001)
    }

    @Test
    fun scannedPdfAutoOcrThresholdTriggersStrictlyBelowThirtyCharsPerPage() {
        assertEquals(30, WaraqaOcrService.SCANNED_PDF_MIN_CHARS_PER_PAGE)
        // Image-only scanned PDFs (0 chars/page) trigger OCR
        assertTrue(WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(nonWhitespaceChars = 0, pageCount = 1))
        assertTrue(WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(nonWhitespaceChars = 0, pageCount = 12))
        // Sparse header/page-number-only scans (< 30 chars/page) trigger OCR
        assertTrue(WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(nonWhitespaceChars = 29, pageCount = 1))
        assertTrue(WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(nonWhitespaceChars = 299, pageCount = 10))
        // Selectable-text PDFs (>= 30 chars/page) bypass Waraqa OCR completely!
        assertFalse(WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(nonWhitespaceChars = 30, pageCount = 1))
        assertFalse(WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(nonWhitespaceChars = 300, pageCount = 10))
        assertFalse(WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(nonWhitespaceChars = 5400, pageCount = 5))
        // Zero pages never triggers
        assertFalse(WaraqaOcrSessionManager.shouldTriggerScannedPdfOcr(nonWhitespaceChars = 0, pageCount = 0))
    }

    @Test
    fun pdfRenderDimensionsTarget200DpiAndCapMaxSideAt2048Px() {
        // US Letter 612 x 792 pt @ 200 DPI -> 1700 x 2200 -> capped so height == 2048!
        val (wLetter, hLetter) = WaraqaOcrSessionManager.computePdfRenderDimensions(612, 792)
        assertEquals(2048, hLetter)
        assertTrue("Aspect ratio preserved", wLetter in 1570..1595)

        // Small book page 360 x 504 pt @ 200 DPI -> 1000 x 1400 (no capping needed)
        val (wBook, hBook) = WaraqaOcrSessionManager.computePdfRenderDimensions(360, 504)
        assertEquals(1000, wBook)
        assertEquals(1400, hBook)

        // Landscape wide spread 1200 x 800 pt -> capped on width at 2048
        val (wSpread, hSpread) = WaraqaOcrSessionManager.computePdfRenderDimensions(1200, 800)
        assertEquals(2048, wSpread)
        assertTrue(hSpread in 1355..1375)
    }

    @Test
    fun argbPixelsConvertToRgbaWithEndianSafetyAndWhiteAlphaCompositing() {
        // 2x1: opaque red (0xFFFF2010), 50% transparent black (0x80000000 -> ~127 gray on white)
        val pixels = intArrayOf(
            0xFFFF2010.toInt(),
            0x80000000.toInt(),
        )
        val rgba = WaraqaOcrSessionManager.argbPixelsToRgbaBytes(pixels, width = 2, height = 1)
        assertEquals(8, rgba.size)
        // Pixel 0: R=255, G=32, B=16, A=255
        assertEquals(255, rgba[0].toInt() and 0xFF)
        assertEquals(32, rgba[1].toInt() and 0xFF)
        assertEquals(16, rgba[2].toInt() and 0xFF)
        assertEquals(255, rgba[3].toInt() and 0xFF)
        // Pixel 1: composited onto white -> ~127 gray, opaque alpha 255
        val r1 = rgba[4].toInt() and 0xFF
        val g1 = rgba[5].toInt() and 0xFF
        val b1 = rgba[6].toInt() and 0xFF
        assertTrue("Composited half-transparent black onto white should be ~127, got $r1", r1 in 126..128)
        assertEquals(r1, g1)
        assertEquals(r1, b1)
        assertEquals(255, rgba[7].toInt() and 0xFF)
    }

    @Test
    fun documentMarkdownFormatterEmitsBilingualPageHeadingsAndSkipsBlankPages() {
        val pages = listOf(
            WaraqaDocumentPage(pageNumber = 1, text = "بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ", lineCount = 1, elapsedMs = 120.0),
            WaraqaDocumentPage(pageNumber = 2, text = "   ", lineCount = 0, elapsedMs = 80.0),
            WaraqaDocumentPage(pageNumber = 3, text = "الفصل الأول: مقدمة في النحو العربي", lineCount = 1, elapsedMs = 150.0),
        )
        val md = WaraqaOcrSessionManager.formatDocumentMarkdown(pages)
        assertTrue(md.contains("## ص 1 — Page 1\nبِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ"))
        assertFalse("Blank page 2 must be omitted", md.contains("## ص 2 — Page 2"))
        assertTrue(md.contains("## ص 3 — Page 3\nالفصل الأول: مقدمة في النحو العربي"))
    }

    @Test
    fun scannedPdfBadgeAndImageBadgeFormatTimingCleanlyInEnglishAndArabic() {
        assertEquals(
            "Scanned PDF · 12 pages · Waraqa OCR (1.8 s)",
            WaraqaOcrSessionManager.formatScannedPdfOcrBadge(12, 1820.0, isArabic = false),
        )
        assertEquals(
            "Scanned PDF · 1 page · Waraqa OCR (0.3 s)",
            WaraqaOcrSessionManager.formatScannedPdfOcrBadge(1, 310.0, isArabic = false),
        )
        val arPdfBadge = WaraqaOcrSessionManager.formatScannedPdfOcrBadge(12, 1820.0, isArabic = true)
        assertTrue(OfflineTtsController.containsArabicScript(arPdfBadge))
        assertTrue(arPdfBadge.contains("12") && arPdfBadge.contains("1.8"))

        assertEquals(
            "Waraqa OCR · 8 lines (0.4 s)",
            WaraqaOcrSessionManager.formatImageOcrBadge(8, 412.0, isArabic = false),
        )
        val arImgBadge = WaraqaOcrSessionManager.formatImageOcrBadge(8, 412.0, isArabic = true)
        assertTrue(OfflineTtsController.containsArabicScript(arImgBadge))
        assertTrue(arImgBadge.contains("8") && arImgBadge.contains("0.4"))
    }

    @Test
    fun sessionManagerLazyInitsOnceReusesHandleAndReleasesOnTrimMemory() {
        val backend = FakeWaraqaBackend()
        val mgr = WaraqaOcrSessionManager(backend = backend, numThreads = 4)
        val rgba = ByteArray(16 * 16 * 4)

        assertFalse(mgr.isInitialized)
        val r1 = mgr.recognizePageRgba("/data/waraqa_v1_q8.q4ocr", rgba, 16, 16, autoOrient = true)
        assertTrue(r1.isSuccess)
        assertTrue(mgr.isInitialized)
        assertEquals(1, backend.initCalls)
        assertEquals(4, backend.lastInitThreads)
        assertTrue(backend.lastAutoOrient)

        // Second call reuses warm native handle without re-init
        val r2 = mgr.recognizeLineRgba("/data/waraqa_v1_q8.q4ocr", rgba, 16, 16)
        assertTrue(r2.isSuccess)
        assertEquals(1, backend.initCalls)
        assertTrue(r2.text.contains("العَرَبِيَّةُ"))

        // Low trim level keeps handle; TRIM_MEMORY_UI_HIDDEN releases it cleanly
        mgr.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN - 1)
        assertTrue(mgr.isInitialized)
        assertEquals(0, backend.destroyCalls)

        mgr.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        assertFalse(mgr.isInitialized)
        assertEquals(1, backend.destroyCalls)
        assertEquals(listOf(101L), backend.destroyedHandles)
    }

    @Test
    fun sessionManagerPdfPipelineEnforces30PageCapAndReportsProgress() {
        val backend = FakeWaraqaBackend(
            onRecognizePage = { _, _, _, _, _ ->
                """{"text":"سَطْرٌ عَرَبِيٌّ","lines":[{"text":"سَطْرٌ عَرَبِيٌّ","conf":0.97,"box":[0,0,100,20]}],"elapsed_ms":100.0,"backend":"arm64_i8mm"}"""
            },
        )
        val mgr = WaraqaOcrSessionManager(backend = backend, numThreads = 4)
        val progressEvents = mutableListOf<WaraqaPageProgress>()
        val renderedIndices = mutableListOf<Int>()

        val docRes = mgr.recognizeRgbaPages(
            modelPath = "/data/waraqa_v1_q8.q4ocr",
            totalPages = 42,
            maxPages = WaraqaOcrService.DEFAULT_MAX_PDF_PAGES,
            onPageProgress = { progressEvents += it },
        ) { pageIdx ->
            renderedIndices += pageIdx
            Triple(ByteArray(8 * 8 * 4), 8, 8)
        }

        assertTrue(docRes.isSuccess)
        assertEquals(42, docRes.totalPdfPages)
        assertEquals(30, docRes.processedPages)
        assertTrue(docRes.truncatedByPageCap)
        assertEquals(30, renderedIndices.size)
        assertEquals(30, progressEvents.size)
        assertEquals(1, progressEvents.first().completedPages)
        assertEquals(30, progressEvents.last().completedPages)
        assertEquals(30, progressEvents.last().totalPages)
        assertEquals(3000.0, docRes.totalElapsedMs, 0.1)
        assertTrue(docRes.markdown.contains("## ص 1 — Page 1"))
        assertTrue(docRes.markdown.contains("## ص 30 — Page 30"))
        assertFalse(docRes.markdown.contains("## ص 31 — Page 31"))
    }

    @Test
    fun sessionManagerFailsGracefullyWhenNativeLibraryUnavailableOrBufferInvalid() {
        val unavailable = FakeWaraqaBackend(isAvailable = false, unavailableReason = "x86_64 JVM")
        val mgr = WaraqaOcrSessionManager(backend = unavailable)
        val res = mgr.recognizePageRgba("/data/waraqa_v1_q8.q4ocr", ByteArray(4 * 4 * 4), 4, 4)
        assertFalse(res.available)
        assertFalse(res.isSuccess)
        assertTrue(res.error.contains("x86_64 JVM"))

        val badBuf = WaraqaOcrSessionManager(backend = FakeWaraqaBackend())
            .recognizePageRgba("/data/waraqa_v1_q8.q4ocr", ByteArray(3), 4, 4)
        assertFalse(badBuf.isSuccess)
        assertTrue(badBuf.error.contains("Invalid RGBA"))
    }

    @Test
    fun assetExtractorExtractsCachesReExtractsOnVersionBumpAndRejectsElf() {
        val destDir = tempFolder.newFolder("waraqa_extract")
        val payloadV1 = ("Q4OCR001" + "A".repeat(120)).toByteArray(Charsets.UTF_8)
        var openCount = 0

        // 1. Fresh extraction on v15
        val first = WaraqaAssetExtractor.extractFromStream(
            destDir = destDir,
            versionKey = "v15-1.1.0",
            knownAssetSizeBytes = payloadV1.size.toLong(),
            openAssetStream = {
                openCount++
                ByteArrayInputStream(payloadV1)
            },
        )
        assertTrue(first.available)
        assertTrue(first.extractedFresh)
        assertEquals(payloadV1.size.toLong(), first.sizeBytes)
        assertEquals(1, openCount)
        assertTrue(first.modelFile!!.isFile)

        // 2. Instant < 1 ms cache hit on same version + size (0 stream opens!)
        val cached = WaraqaAssetExtractor.extractFromStream(
            destDir = destDir,
            versionKey = "v15-1.1.0",
            knownAssetSizeBytes = payloadV1.size.toLong(),
            openAssetStream = {
                openCount++
                ByteArrayInputStream(payloadV1)
            },
        )
        assertTrue(cached.available)
        assertFalse(cached.extractedFresh)
        assertEquals(1, openCount)

        // 3. App version bump forces clean re-extraction
        val payloadV2 = ("Q4OCR001" + "B".repeat(140)).toByteArray(Charsets.UTF_8)
        val upgraded = WaraqaAssetExtractor.extractFromStream(
            destDir = destDir,
            versionKey = "v16-1.1.1",
            knownAssetSizeBytes = payloadV2.size.toLong(),
            openAssetStream = {
                openCount++
                ByteArrayInputStream(payloadV2)
            },
        )
        assertTrue(upgraded.available)
        assertTrue(upgraded.extractedFresh)
        assertEquals(payloadV2.size.toLong(), upgraded.sizeBytes)
        assertEquals(2, openCount)

        // 4. Unstaged asset fails gracefully with available=false
        val emptyDir = tempFolder.newFolder("waraqa_unstaged")
        val missing = WaraqaAssetExtractor.extractFromStream(
            destDir = emptyDir,
            versionKey = "v15-1.1.0",
            knownAssetSizeBytes = -1L,
            openAssetStream = { null },
        )
        assertFalse(missing.available)
        assertNull(missing.modelFile)

        // 5. Rejects ELF binary disguised in Waraqa slot
        val elfDir = tempFolder.newFolder("waraqa_elf")
        val elfBytes = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0, 0, 0)
        val rejected = WaraqaAssetExtractor.extractFromStream(
            destDir = elfDir,
            versionKey = "v15-1.1.0",
            knownAssetSizeBytes = elfBytes.size.toLong(),
            openAssetStream = { ByteArrayInputStream(elfBytes) },
        )
        assertFalse(rejected.available)
        assertTrue(rejected.error.contains("ELF"))
    }

    @Test
    fun documentReaderAutoRunsWaraqaOcrOnScannedPdfAndBypassesSelectablePdf() {
        // 1. Selectable text PDF (>= 30 non-ws chars/page): must NOT call Waraqa OCR
        var ocrInvoked = false
        val selectableText = "This PDF already contains full selectable Unicode text across every page without needing OCR."
        val selectableDoc = DocumentReader.assemblePdfDocument(
            displayName = "report.pdf",
            totalPages = 2,
            extractedPageBlocks = listOf("[Page 1]\n$selectableText", "[Page 2]\n$selectableText"),
            extractedNonWsChars = selectableText.count { !it.isWhitespace() } * 2,
            scannedCount = 0,
            scannedImages = emptyList(),
            runOfflineWaraqaOcr = {
                ocrInvoked = true
                null
            },
        )
        assertFalse("Selectable PDF must bypass Waraqa OCR", ocrInvoked)
        assertEquals("PDF · 2 pages", selectableDoc.badgeText)
        assertTrue(selectableDoc.extractedText.contains(selectableText))

        // 2. Scanned image-only PDF (< 30 chars/page) with Waraqa available -> injects Markdown + OCR pill
        val fakeVisionPage = MediaAttachment(
            kind = MediaAttachment.Kind.IMAGE,
            label = "scan.pdf · p.1",
            dataUris = listOf("data:image/jpeg;base64,AAAA"),
        )
        val ocrDoc = DocumentReader.assemblePdfDocument(
            displayName = "kitab_scan.pdf",
            totalPages = 12,
            extractedPageBlocks = emptyList(),
            extractedNonWsChars = 0,
            scannedCount = 12,
            scannedImages = listOf(fakeVisionPage),
            runOfflineWaraqaOcr = {
                ocrInvoked = true
                WaraqaDocumentResult(
                    pages = listOf(
                        WaraqaDocumentPage(1, "بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ", 1, 150.0, "arm64_i8mm"),
                    ),
                    markdown = "## ص 1 — Page 1\nبِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ",
                    totalPdfPages = 12,
                    processedPages = 12,
                    truncatedByPageCap = false,
                    totalElapsedMs = 1800.0,
                    backend = "arm64_i8mm",
                    available = true,
                )
            },
        )
        assertTrue("Scanned PDF must trigger Waraqa OCR", ocrInvoked)
        assertEquals(DocumentKind.PDF, ocrDoc.kind)
        assertEquals("Scanned PDF · 12 pages · Waraqa OCR (1.8 s)", ocrDoc.badgeText)
        assertTrue(ocrDoc.extractedText.contains("## ص 1 — Page 1"))
        assertTrue(ocrDoc.extractedText.contains("بِسْمِ اللَّهِ"))
        assertTrue("Redundant Vision page attachments cleared when OCR succeeds", ocrDoc.scannedPageImages.isEmpty())

        // 3. Scanned PDF when Waraqa not yet staged -> graceful fallback to Vision page attachments
        val fallbackDoc = DocumentReader.assemblePdfDocument(
            displayName = "scan_fallback.pdf",
            totalPages = 3,
            extractedPageBlocks = emptyList(),
            extractedNonWsChars = 0,
            scannedCount = 3,
            scannedImages = listOf(fakeVisionPage),
            runOfflineWaraqaOcr = {
                WaraqaDocumentResult(
                    pages = emptyList(),
                    markdown = "",
                    totalPdfPages = 3,
                    processedPages = 0,
                    truncatedByPageCap = false,
                    totalElapsedMs = 0.0,
                    available = false,
                    error = "unstaged",
                )
            },
        )
        assertEquals(1, fallbackDoc.scannedPageImages.size)
        assertTrue(fallbackDoc.badgeText.contains("Vision"))
    }

    @Test
    fun gradleBuildProGuardNoticeAndBilingualStringsAreWiredForDayOneWaraqa() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertFalse("Must NOT depend on onnxruntime-android", gradle.contains("onnxruntime"))
        assertTrue("Must keep .q4ocr uncompressed in APK/AAB", gradle.contains("\"q4ocr\""))

        val proguard = resolveAppFile("proguard-rules.pro").readText()
        assertTrue("ProGuard must preserve WaraqaNativeBridge JNI methods", proguard.contains("com.harmony.qwen4.ocr.WaraqaNativeBridge"))

        val notice = resolveRepoFile("NOTICE").readText()
        assertTrue(notice.contains("Waraqa"))
        assertTrue(notice.contains("iEasyBooks"))
        assertTrue(notice.contains("Ketab OCR"))
        assertTrue(notice.contains("PP-OCRv5"))

        // Bilingual EN + AR strings parity (in-app & XML)
        assertTrue(EnglishStrings.quickChipExtractArabicOcr.contains("Waraqa"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.quickChipExtractArabicOcr))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.waraqaOcrResultTitle))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.waraqaOcrAttachBtn))

        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        for (key in listOf("waraqa_ocr_chip_label", "waraqa_ocr_running", "waraqa_ocr_result_title", "waraqa_ocr_attach_btn")) {
            assertTrue("Missing $key in values/strings.xml", enXml.contains("name=\"$key\""))
            assertTrue("Missing $key in values-ar/strings.xml", arXml.contains("name=\"$key\""))
        }

        // Play Store docs highlight built-in Day-One Waraqa OCR
        for (docPath in listOf(
            "play-store/PRIVACY_POLICY.md",
            "play-store/STORE_LISTING.md",
            "play-store/DATA_SAFETY_ANSWERS.md",
            "play-store/GENERATIVE_AI_COMPLIANCE.md",
        )) {
            val txt = resolveRepoFile(docPath).readText()
            assertTrue("Expected Waraqa mention in $docPath", txt.contains("Waraqa"))
        }
    }

    @Test
    fun waraqaOcrNeverUnloadsOrCouplesToQwen4EngineService() {
        val ocrDir = resolveAppFile("src/main/java/com/harmony/qwen4/ocr")
        val ocrFiles = ocrDir.listFiles()?.filter { it.extension == "kt" }.orEmpty()
        assertTrue("Expected 3 Waraqa OCR Kotlin files", ocrFiles.size >= 3)
        for (f in ocrFiles) {
            val src = f.readText()
            assertFalse("${f.name} must never couple to HarmonyEngineService", src.contains("HarmonyEngineService"))
            assertFalse("${f.name} must never invoke HarmonyNative", src.contains("HarmonyNative"))
            assertFalse("${f.name} must never reference onnxruntime", src.contains("onnxruntime", ignoreCase = true))
        }
    }

    @Test
    fun frozenJniContractSignaturesMatchNativeEngineSpecExactly() {
        val cls = WaraqaNativeBridge::class.java

        val mInit = cls.getDeclaredMethod("nativeInit", String::class.java, Int::class.javaPrimitiveType)
        assertTrue(Modifier.isStatic(mInit.modifiers) && Modifier.isNative(mInit.modifiers))
        assertEquals(Long::class.javaPrimitiveType, mInit.returnType)

        val mPage = cls.getDeclaredMethod(
            "nativeRecognizePageRgba",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mPage.modifiers) && Modifier.isNative(mPage.modifiers))
        assertEquals(String::class.java, mPage.returnType)

        val mLine = cls.getDeclaredMethod(
            "nativeRecognizeLineRgba",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        assertTrue(Modifier.isStatic(mLine.modifiers) && Modifier.isNative(mLine.modifiers))
        assertEquals(String::class.java, mLine.returnType)

        val mDestroy = cls.getDeclaredMethod("nativeDestroy", Long::class.javaPrimitiveType)
        assertTrue(Modifier.isStatic(mDestroy.modifiers) && Modifier.isNative(mDestroy.modifiers))
        assertEquals(Void.TYPE, mDestroy.returnType)
    }

    @Test
    fun sessionManagerReinitializesCleanlyWhenModelPathChanges() {
        val backend = FakeWaraqaBackend(initReturnHandle = 201L)
        val mgr = WaraqaOcrSessionManager(backend = backend, numThreads = 4)
        val rgba = ByteArray(8 * 8 * 4)

        assertTrue(mgr.recognizePageRgba("/data/v1.q4ocr", rgba, 8, 8).isSuccess)
        assertTrue(mgr.isReadyForModel("/data/v1.q4ocr"))
        assertEquals(1, backend.initCalls)
        assertEquals(0, backend.destroyCalls)

        backend.initReturnHandle = 202L
        assertTrue(mgr.recognizePageRgba("/data/v2.q4ocr", rgba, 8, 8).isSuccess)
        assertTrue(mgr.isReadyForModel("/data/v2.q4ocr"))
        assertFalse(mgr.isReadyForModel("/data/v1.q4ocr"))
        assertEquals(2, backend.initCalls)
        assertEquals(listOf(201L), backend.destroyedHandles)

        mgr.close()
        assertEquals(listOf(201L, 202L), backend.destroyedHandles)
    }

    @Test
    fun sessionManagerHandlesNullInitHandleAndBackendExceptionsSafely() {
        val nullInit = FakeWaraqaBackend(initReturnHandle = 0L)
        val mgr1 = WaraqaOcrSessionManager(backend = nullInit)
        val res1 = mgr1.recognizePageRgba("/data/v1.q4ocr", ByteArray(4 * 4 * 4), 4, 4)
        assertFalse(res1.available)
        assertFalse(res1.isSuccess)
        assertTrue(res1.error.contains("null handle"))

        val throwing = FakeWaraqaBackend(
            onRecognizePage = { _, _, _, _, _ -> throw IllegalStateException("simulated native fault") },
            onRecognizeLine = { _, _, _, _ -> throw IllegalStateException("simulated line fault") },
        )
        val mgr2 = WaraqaOcrSessionManager(backend = throwing)
        val pageErr = mgr2.recognizePageRgba("/data/v1.q4ocr", ByteArray(4 * 4 * 4), 4, 4)
        assertFalse(pageErr.isSuccess)
        assertTrue(pageErr.error.contains("simulated native fault"))
        val lineErr = mgr2.recognizeLineRgba("/data/v1.q4ocr", ByteArray(4 * 4 * 4), 4, 4)
        assertFalse(lineErr.isSuccess)
        assertTrue(lineErr.error.contains("simulated line fault"))
    }

    @Test
    fun sessionManagerRecognizeRgbaPagesHandlesEmptyPdfAndUnavailableBackend() {
        val mgrOk = WaraqaOcrSessionManager(backend = FakeWaraqaBackend())
        val emptyPdf = mgrOk.recognizeRgbaPages("/data/v1.q4ocr", totalPages = 0) { null }
        assertFalse(emptyPdf.isSuccess)
        assertTrue(emptyPdf.error.contains("no pages"))

        val mgrOff = WaraqaOcrSessionManager(backend = FakeWaraqaBackend(isAvailable = false, unavailableReason = "missing"))
        val offRes = mgrOff.recognizeRgbaPages("/data/v1.q4ocr", totalPages = 3) {
            Triple(ByteArray(4 * 4 * 4), 4, 4)
        }
        assertFalse(offRes.available)
        assertEquals(0, offRes.processedPages)
    }

    @Test
    fun sessionManagerRecognizeRgbaPagesSkipsNullRenderedPagesAndKeepsNumbering() {
        val backend = FakeWaraqaBackend(
            onRecognizePage = { _, _, _, _, _ ->
                """{"text":"نص عربي مقروء","lines":[{"text":"نص عربي مقروء","conf":0.95,"box":[0,0,50,15]}],"elapsed_ms":50.0,"backend":"arm64_sdot"}"""
            },
        )
        val mgr = WaraqaOcrSessionManager(backend = backend)
        val res = mgr.recognizeRgbaPages("/data/v1.q4ocr", totalPages = 3) { idx ->
            if (idx == 1) null else Triple(ByteArray(4 * 4 * 4), 4, 4)
        }
        assertTrue(res.isSuccess)
        assertEquals(2, res.pages.size)
        assertEquals(1, res.pages[0].pageNumber)
        assertEquals(3, res.pages[1].pageNumber)
        assertEquals("arm64_sdot", res.backend)
        assertTrue(res.markdown.contains("## ص 1 — Page 1"))
        assertFalse(res.markdown.contains("## ص 2 — Page 2"))
        assertTrue(res.markdown.contains("## ص 3 — Page 3"))
    }

    @Test
    fun isPageSparseForOcrClassifiesArabicLinesAndWhitespaceAccurately() {
        assertTrue(WaraqaOcrSessionManager.isPageSparseForOcr(""))
        assertTrue(WaraqaOcrSessionManager.isPageSparseForOcr("   \n\t  12  "))
        assertTrue(WaraqaOcrSessionManager.isPageSparseForOcr("صفحة ١"))
        assertFalse(
            WaraqaOcrSessionManager.isPageSparseForOcr(
                "بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ الحَمْدُ لِلَّهِ رَبِّ العَالَمِينَ",
            ),
        )
    }

    @Test
    fun assetExtractorRejectsTruncatedAndInvalidMagicPayloads() {
        val truncDir = tempFolder.newFolder("waraqa_trunc")
        val trunc = WaraqaAssetExtractor.extractFromStream(
            destDir = truncDir,
            versionKey = "v15-1.1.0",
            knownAssetSizeBytes = 4L,
            openAssetStream = { ByteArrayInputStream("Q4OC".toByteArray()) },
        )
        assertFalse(trunc.available)
        assertTrue(trunc.error.contains("truncated"))

        val badMagicDir = tempFolder.newFolder("waraqa_bad_magic")
        val badMagic = WaraqaAssetExtractor.extractFromStream(
            destDir = badMagicDir,
            versionKey = "v15-1.1.0",
            knownAssetSizeBytes = 32L,
            openAssetStream = { ByteArrayInputStream("NOT_Q4OCR_HEADER_000000000000000".toByteArray()) },
        )
        assertFalse(badMagic.available)
        assertTrue(badMagic.error.contains("Invalid Waraqa container magic"))
    }

    @Test
    fun documentReaderPropagatesTruncationWarningWhenScannedPdfExceedsThirtyPages() {
        val doc = DocumentReader.assemblePdfDocument(
            displayName = "large_manuscript.pdf",
            totalPages = 45,
            extractedPageBlocks = emptyList(),
            extractedNonWsChars = 0,
            scannedCount = 45,
            scannedImages = emptyList(),
            runOfflineWaraqaOcr = {
                WaraqaDocumentResult(
                    pages = listOf(WaraqaDocumentPage(1, "مقدمة الكتاب", 1, 100.0, "arm64_i8mm")),
                    markdown = "## ص 1 — Page 1\nمقدمة الكتاب",
                    totalPdfPages = 45,
                    processedPages = 30,
                    truncatedByPageCap = true,
                    totalElapsedMs = 4500.0,
                    backend = "arm64_i8mm",
                    available = true,
                )
            },
        )
        assertEquals("Scanned PDF · 30 pages · Waraqa OCR (4.5 s)", doc.badgeText)
        assertTrue(doc.warningNote.contains("30") && doc.warningNote.contains("45"))
        assertEquals(45, doc.pageOrSectionCount)
    }

    @Test
    fun hybridVisionGrounderFiresOnArabicTashkeelAndMixedNumerals() {
        val arabicPage = WaraqaPageResult(
            text = "بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ\nالفاتورة رقم ٤٥٠ بتاريخ 2026-12-16",
            lines = listOf(
                WaraqaLineResult("بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ", 0.99f),
                WaraqaLineResult("الفاتورة رقم ٤٥٠ بتاريخ 2026-12-16", 0.96f),
            ),
            elapsedMs = 216.0,
            backend = "arm64_i8mm",
        )
        val dec = WaraqaVisionGrounder.evaluate(arabicPage, enabled = true)
        assertTrue("Arabic page with high confidence must trigger grounding", dec.triggered)
        assertTrue(dec.arabicCharCount >= 20)
        assertEquals(0.975f, dec.meanConfidence, 0.005f)
        assertTrue(dec.groundingBlock.startsWith(WaraqaVisionGrounder.GROUNDING_OPEN_TAG))
        assertTrue(dec.groundingBlock.endsWith(WaraqaVisionGrounder.GROUNDING_CLOSE_TAG))
        assertTrue("Must preserve tashkeel", dec.groundingBlock.contains("\u064E") && dec.groundingBlock.contains("\u0651"))
        assertTrue("Must preserve Eastern & Western numerals", dec.groundingBlock.contains("٤٥٠") && dec.groundingBlock.contains("2026"))
    }

    @Test
    fun hybridVisionGrounderSkipsLandscapesNonArabicEnglishAndLowConfidenceNoise() {
        // 1. Landscape / blank photo (0 lines)
        val landscape = WaraqaPageResult(text = "", lines = emptyList(), elapsedMs = 180.0, backend = "arm64_i8mm")
        val dLandscape = WaraqaVisionGrounder.evaluate(landscape, enabled = true)
        assertFalse(dLandscape.triggered)
        assertEquals("no_lines", dLandscape.skipReason)

        // 2. English-only screenshot (high conf, 0 Arabic chars)
        val englishOnly = WaraqaPageResult(
            text = "Quarterly Revenue Report Q4 2026: +18.4%",
            lines = listOf(WaraqaLineResult("Quarterly Revenue Report Q4 2026: +18.4%", 0.98f)),
            elapsedMs = 190.0,
        )
        val dEng = WaraqaVisionGrounder.evaluate(englishOnly, enabled = true)
        assertFalse(dEng.triggered)
        assertEquals("non_arabic_or_sparse", dEng.skipReason)
        assertEquals(0, dEng.arabicCharCount)

        // 3. Too sparse (< 3 Arabic chars, e.g. stray 2-char noise)
        val sparse = WaraqaPageResult(
            text = "ص م 123",
            lines = listOf(WaraqaLineResult("ص م 123", 0.95f)),
            elapsedMs = 110.0,
        )
        val dSparse = WaraqaVisionGrounder.evaluate(sparse, enabled = true)
        assertFalse(dSparse.triggered)
        assertEquals("non_arabic_or_sparse", dSparse.skipReason)
        assertEquals(2, dSparse.arabicCharCount)

        // 4. Low confidence (< 0.72) even with Arabic text
        val lowConf = WaraqaPageResult(
            text = "نص مشوش غير واضح",
            lines = listOf(WaraqaLineResult("نص مشوش غير واضح", 0.71f)),
            elapsedMs = 140.0,
        )
        val dLow = WaraqaVisionGrounder.evaluate(lowConf, enabled = true)
        assertFalse(dLow.triggered)
        assertEquals("low_confidence", dLow.skipReason)

        // 5. Boundary: exact conf 0.72 and exact 3 Arabic chars passes cleanly!
        val exactBoundary = WaraqaPageResult(
            text = "باب 42",
            lines = listOf(WaraqaLineResult("باب 42", 0.72f)),
            elapsedMs = 95.0,
        )
        assertTrue(WaraqaVisionGrounder.evaluate(exactBoundary, enabled = true).triggered)
    }

    @Test
    fun hybridVisionGrounderRespectsSettingsToggleOffAndUnavailableErrorFallback() {
        val goodArabic = WaraqaPageResult(
            text = "اللغة العربية لغة جميلة وغنية.",
            lines = listOf(WaraqaLineResult("اللغة العربية لغة جميلة وغنية.", 0.99f)),
            elapsedMs = 120.0,
        )
        val disabled = WaraqaVisionGrounder.evaluate(goodArabic, enabled = false)
        assertFalse(disabled.triggered)
        assertEquals("disabled_by_setting", disabled.skipReason)
        assertEquals("", disabled.groundingBlock)

        val errored = WaraqaPageResult(text = "", available = false, error = "native missing")
        val dErr = WaraqaVisionGrounder.evaluate(errored, enabled = true)
        assertFalse(dErr.triggered)
        assertEquals("ocr_unavailable_or_error", dErr.skipReason)
    }

    @Test
    fun hybridVisionGrounderEnrichesOnlyWirePromptAndKeepsVisibleUserBubbleClean() {
        val imgAtt = MediaAttachment(
            kind = MediaAttachment.Kind.IMAGE,
            label = "book_page.jpg",
            dataUris = listOf("data:image/jpeg;base64,/9j/4AAQ"),
        )
        val visibleUserText = "Summarize this Arabic page"
        val wireHistory = listOf(
            WireChatMessage(role = "system", content = "You are Harmony."),
            WireChatMessage(role = "user", content = "Earlier question"),
            WireChatMessage(role = "assistant", content = "Earlier answer"),
            WireChatMessage(role = "user", content = visibleUserText, attachments = listOf(imgAtt)),
        )
        val dec = WaraqaVisionGrounder.evaluate(
            WaraqaPageResult(
                text = "بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ",
                lines = listOf(WaraqaLineResult("بِسْمِ اللَّهِ الرَّحْمَٰنِ الرَّحِيمِ", 0.999f)),
                elapsedMs = 216.0,
            ),
            enabled = true,
        )
        val enriched = WaraqaVisionGrounder.enrichWireMessages(wireHistory, dec)
        // Earlier messages untouched
        assertEquals("Earlier question", enriched[1].content)
        // Final user wire message includes BOTH original question, grounding block, AND image pixels!
        val lastWire = enriched.last()
        assertTrue(lastWire.content.startsWith(visibleUserText))
        assertTrue(lastWire.content.contains(WaraqaVisionGrounder.GROUNDING_OPEN_TAG))
        assertTrue(lastWire.content.contains("بِسْمِ اللَّهِ"))
        assertEquals(1, lastWire.attachments.size)
        assertEquals("data:image/jpeg;base64,/9j/4AAQ", lastWire.attachments[0].dataUris[0])
        // Visible UI bubble text string itself was never mutated
        assertFalse(visibleUserText.contains(WaraqaVisionGrounder.GROUNDING_OPEN_TAG))

        // When decision did not trigger, wire messages return completely untouched
        val skipped = WaraqaVisionGrounder.evaluate(WaraqaPageResult(text = ""), enabled = true)
        assertEquals(wireHistory, WaraqaVisionGrounder.enrichWireMessages(wireHistory, skipped))
    }

    @Test
    fun hybridVisionGrounderMultiPageFiltersNonArabicPhotosAndAggregatesArabicPages() {
        val landscape = WaraqaPageResult(text = "", lines = emptyList(), elapsedMs = 80.0)
        val page1 = WaraqaPageResult(
            text = "الصفحة الأولى من الكتاب",
            lines = listOf(WaraqaLineResult("الصفحة الأولى من الكتاب", 0.97f)),
            elapsedMs = 150.0,
        )
        val page2 = WaraqaPageResult(
            text = "الصفحة الثانية وفيها فوائد",
            lines = listOf(WaraqaLineResult("الصفحة الثانية وفيها فوائد", 0.95f)),
            elapsedMs = 170.0,
        )
        // 1 landscape + 1 Arabic -> grounds cleanly with single Arabic text (no extra headers)
        val mixed = WaraqaVisionGrounder.evaluateMultiPage(listOf(landscape, page1), enabled = true)
        assertTrue(mixed.triggered)
        assertEquals("الصفحة الأولى من الكتاب", mixed.extractedText)
        assertEquals(230.0, mixed.elapsedMs, 0.01)

        // 2 Arabic pages -> includes page markers for both
        val dual = WaraqaVisionGrounder.evaluateMultiPage(listOf(page1, page2), enabled = true)
        assertTrue(dual.triggered)
        assertTrue(dual.extractedText.contains("## ص 1 — Image 1"))
        assertTrue(dual.extractedText.contains("## ص 2 — Image 2"))
        assertEquals(320.0, dual.elapsedMs, 0.01)
    }

    @Test
    fun hybridVisionGrounderStatusPillDefaultOnPrefStringsAndGitignoreHygieneVerified() {
        assertTrue("Hybrid Arabic Vision Grounding must default ON", HarmonyPreferences.DEFAULT_HYBRID_ARABIC_VISION_GROUNDING)
        assertEquals("Vision + Waraqa OCR (0.2 s)", WaraqaVisionGrounder.formatStatusPill(216.0, isArabic = false))
        val arPill = WaraqaVisionGrounder.formatStatusPill(216.0, isArabic = true)
        assertTrue(OfflineTtsController.containsArabicScript(arPill))
        assertTrue(arPill.contains("0.2"))

        assertTrue(EnglishStrings.hybridVisionOcrTitle.contains("Hybrid Vision"))
        assertTrue(OfflineTtsController.containsArabicScript(ArabicStrings.hybridVisionOcrTitle))

        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        for (key in listOf("hybrid_vision_ocr_title", "hybrid_vision_ocr_subtitle", "hybrid_vision_ocr_pill")) {
            assertTrue("Missing $key in values/strings.xml", enXml.contains("name=\"$key\""))
            assertTrue("Missing $key in values-ar/strings.xml", arXml.contains("name=\"$key\""))
        }

        val gitignore = resolveRepoFile(".gitignore").readText()
        assertTrue(gitignore.contains("*.q4ocr"))
        assertTrue(gitignore.contains("app/src/main/assets/waraqa/*.q4ocr"))
        assertTrue(gitignore.contains("*.so"))

        val fetchSh = resolveRepoFile("scripts/fetch_engine.sh").readText()
        val fetchPs1 = resolveRepoFile("scripts/fetch_engine.ps1").readText()
        assertTrue(fetchSh.contains("libharmony_ocr_engine.so") && fetchSh.contains("waraqa_v1_q8.q4ocr"))
        assertTrue(fetchPs1.contains("libharmony_ocr_engine.so") && fetchPs1.contains("waraqa_v1_q8.q4ocr"))
    }

    @Test
    fun arabicScriptCharDetectorCoversStandardSupplementExtendedAndPresentationRanges() {
        for (ch in listOf('ب', 'ض', 'ة', 'ى', '\u064E', '٠', '﴿', 'ﷺ', '\u0750', '\u08A0', '\uFE8D')) {
            assertTrue("Expected Arabic script char for U+${ch.code.toString(16)}", WaraqaVisionGrounder.isArabicScriptChar(ch))
        }
        for (ch in listOf('A', 'z', '0', '9', ' ', '.', '!', '(', ')', '\n')) {
            assertFalse("Did not expect Arabic script char for '$ch'", WaraqaVisionGrounder.isArabicScriptChar(ch))
        }
    }

    @Test
    fun hybridVisionGrounderSettingsToggleIsWiredInSettingsUi() {
        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("strings.hybridVisionOcrTitle"))
        assertTrue(settingsSrc.contains("state.hybridArabicVisionGrounding"))
        assertTrue(settingsSrc.contains("vm.setHybridArabicVisionGrounding"))
    }
}
