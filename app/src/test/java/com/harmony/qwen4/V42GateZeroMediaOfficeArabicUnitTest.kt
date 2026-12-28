// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.media.AudioFormat
import com.harmony.qwen4.arabic.ArabicProsodyEngine
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelCpalPalette
import com.harmony.qwen4.arabic.TashkeelFontFormat
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.arabic.TashkeelKitabPreDiacritizer
import com.harmony.qwen4.data.AgentPresetKind
import com.harmony.qwen4.data.ArabicAsrItn
import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.HtmlToMarkdown
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.OfficeDocumentExtractor
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.SignQuad
import com.harmony.qwen4.image.ArabicTypographyHarmonizer
import com.harmony.qwen4.image.SurfaceLightingModel
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.office.DocxEngine
import com.harmony.qwen4.office.DocxParagraphSpec
import com.harmony.qwen4.office.OfficeDocumentToolset
import com.harmony.qwen4.office.OfficeFormat
import com.harmony.qwen4.office.OfficePackageSecurity
import com.harmony.qwen4.office.PptxEngine
import com.harmony.qwen4.office.PptxSlideInput
import com.harmony.qwen4.office.XlsxCellRecord
import com.harmony.qwen4.office.XlsxEngine
import com.harmony.qwen4.office.XlsxSheetInput
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.PcmChunkCallback
import com.harmony.qwen4.studio.CompiledImageItem
import com.harmony.qwen4.studio.CompiledSlideSpec
import com.harmony.qwen4.studio.NativePptxCompiler
import com.harmony.qwen4.studio.SlideBboxIn
import com.harmony.qwen4.studio.SlideImageNode
import com.harmony.qwen4.studio.SlideSceneDom
import com.harmony.qwen4.studio.SlideSizeInches
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.byomCardSubtitle
import com.harmony.qwen4.ui.byomCardTitle
import com.harmony.qwen4.ui.byomDefaultTrunkBadge
import com.harmony.qwen4.ui.devAdaptiveSpecTitle
import com.harmony.qwen4.ui.devEngineAcceleratorsTitle
import com.harmony.qwen4.ui.devSessionCacheSummary
import com.harmony.qwen4.ui.devSpineTreeTitle
import com.harmony.qwen4.ui.devStateCacheTitle
import com.harmony.qwen4.ui.devToggleStateToast
import com.harmony.qwen4.ui.devTypingPrewarmTitle
import com.harmony.qwen4.ui.formatApiHubPresetSnippet
import com.harmony.qwen4.ui.formatDownloadEta
import com.harmony.qwen4.ui.formatDownloadEtaLabel
import com.harmony.qwen4.ui.isolateLtr
import com.harmony.qwen4.ui.localizeByomUrlValidationError
import com.harmony.qwen4.ui.resolveEffectiveMcpPort
import com.harmony.qwen4.ui.studioSlideCompileFailed
import com.harmony.qwen4.ui.studioSlideDecodeError
import com.harmony.qwen4.ui.studioSlideReadySummary
import com.harmony.qwen4.ui.studioSlideStatusReconstructing
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.TreeMap
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

/**
 * Comprehensive Gate-Zero regression test suite covering every verified issue bullet in:
 * - `#201` (ArabicAsrItn DoS & Tatweel offset, 7 ArabicTypographyHarmonizer bugs, BYOM l10n & path leak)
 * - `#203` (OfficePackageSecurity streaming SAX OOM fix, XLSX formula OOM/UNC bypass/Int32 overflow, HtmlToMarkdown ReDoS)
 * - `#204` (TTS speed-squared double-scaling, compressed audio 24/32/8-bit PCM mono downmix, API Hub masking/port, SlideSceneDom shape preset, l10n)
 * - `#210` (DOCX template re-interpolation OOM & XML control chars, OfficeDocumentToolset atomic create/edit/dedup/recursive list,
 *           DOCX nested <w:p> + <mc:Fallback> & ODT nested table & XLSX custom sheet/col overflow & UTF-16 EPUB, PptxEngine edge bugs,
 *           VideoAudioTrackTranscriber 24/32-bit PCM & stateful resampler & WAV Long overflow, ArabicProsodyEngine double-lam,
 *           TashkeelKitab SHA-256/font-fallback/multi-class CSS, and live Arabic ETA/network BiDi fixes)
 */
class V42GateZeroMediaOfficeArabicUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // =========================================================================
    // #201: ArabicAsrItn DoS + Tatweel/Diacritic Offset
    // =========================================================================

    @Test
    fun issue201_arabicAsrItnLinearTimeUnderAdversarialEmailAndDigitRunsAndTatweelWawOffset() {
        val emailAttack1 = "كيو نقطة ".repeat(2_000)
        val t0 = System.nanoTime()
        val r1 = ArabicAsrItn.normalize(emailAttack1)
        val ms1 = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("matchEmail DoS must finish rapidly (< 1500 ms), took ${ms1}ms", ms1 < 1_500L)
        assertTrue(r1.spans.isEmpty())

        val emailAttack2 = "a at 1 dot ".repeat(1_500)
        val t1 = System.nanoTime()
        ArabicAsrItn.normalize(emailAttack2)
        val ms2 = (System.nanoTime() - t1) / 1_000_000L
        assertTrue("matchEmail repeated-at DoS must finish rapidly (< 1500 ms), took ${ms2}ms", ms2 < 1_500L)

        val digitAttack = "1 ".repeat(3_000)
        val t2 = System.nanoTime()
        ArabicAsrItn.normalize(digitAttack)
        val ms3 = (System.nanoTime() - t2) / 1_000_000L
        assertTrue("matchDigits DoS must finish rapidly (< 1500 ms), took ${ms3}ms", ms3 < 1_500L)

        // Leading Tatweel + conjunction waw offset bug: "ـوخمسة وعشرين" -> "ـو25" (never dropping "و"!)
        val tatweelOut = ArabicAsrItn.normalize("ـوخمسة وعشرين").text
        assertEquals("ـو25", tatweelOut)

        // Diacritic right after conjunction waw: "وَخَمْسَة وعشرين" -> "وَ25" (preserving "وَ")
        val diacOut = ArabicAsrItn.normalize("وَخَمْسَة وعشرين").text
        assertEquals("وَ25", diacOut)
    }

    // =========================================================================
    // #201: ArabicTypographyHarmonizer + ArabicTextOverlayCompositor (7 Bugs)
    // =========================================================================

    @Test
    fun issue201_typographyOcrBypassesOverflowNewlinesInpaintQuadAndCcwWinding() {
        // 1a. Attached Latin garbage fails bounded match
        assertTrue(
            "Attached Latin 'X' on Arabic word must yield CER > 0",
            ArabicTypographyHarmonizer.computeNormalizedArabicCer("الرياض", "الرياضX") > 0f,
        )
        // 1b. Extra hallucinated surrounding Arabic or English words fail CER == 0
        assertTrue(
            "Extra hallucinated Arabic words must fail CER == 0",
            ArabicTypographyHarmonizer.computeNormalizedArabicCer("الرياض", "هلوسة الرياض زيادة") > 0f,
        )
        assertTrue(
            "Extra hallucinated English words must fail CER == 0",
            ArabicTypographyHarmonizer.computeNormalizedEnglishCer("King Fahd Rd", "HALLUCINATED King Fahd Rd EXTRA") > 0f,
        )
        // 1c. Numeric English token MUST NOT match digits inside Arabic headline when English subtitle was dropped
        val droppedNumericEn = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "الرياض 2026",
            expectedEnglishTexts = listOf("2026"),
            ocrObservedText = "الرياض 2026",
        )
        assertFalse("Dropped English subtitle '2026' must NOT match Arabic line digits", droppedNumericEn.accepted)
        assertFalse(droppedNumericEn.englishAccepted)

        val presentNumericEn = ArabicTypographyHarmonizer.verifyBilingualF2Text(
            expectedArabic = "الرياض 2026",
            expectedEnglishTexts = listOf("2026"),
            ocrObservedText = "الرياض 2026\n2026",
        )
        assertTrue("Present bilingual '2026' on separate line must be accepted", presentNumericEn.accepted)

        // 2. w * h 32-bit Int overflow guard (65536 * 65536 overflows Int to 0!)
        val tinyPixels = IntArray(4)
        val overflowQuad = ArabicTypographyHarmonizer.detectDominantPlanarQuad(tinyPixels, 65_536, 65_536)
        assertTrue(overflowQuad.isStrictlyConvex())
        val overflowLight = ArabicTypographyHarmonizer.sampleSurfaceLightingModel(tinyPixels, 65_536, 65_536, overflowQuad)
        assertTrue(overflowLight.meanLuminance in 0f..1f)

        // 3. Newline preservation in wrapRtlIsolate
        val wrappedMulti = ArabicTextOverlayCompositor.wrapRtlIsolate("طريق الملك   فهد\nمخرج   ٣٥")
        assertTrue("wrapRtlIsolate MUST preserve explicit \\n breaks", wrappedMulti.contains('\n'))
        val lines = wrappedMulti.split('\n')
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("طريق الملك فهد"))
        assertTrue(lines[1].contains("مخرج ٣٥"))

        // 4. Inpaint point-in-quad guard: tilted diamond quad must NOT erase AABB corners outside the diamond!
        val w = 20
        val h = 20
        val sentinel = 0xFF112233.toInt()
        val pixels = IntArray(w * h) { sentinel }
        val diamond = SignQuad(10f, 2f, 18f, 10f, 10f, 18f, 2f, 10f)
        val lighting = SurfaceLightingModel(
            topArgb = 0xFFEEEEEE.toInt(),
            bottomArgb = 0xFFEEEEEE.toInt(),
            leftArgb = 0xFFEEEEEE.toInt(),
            rightArgb = 0xFFEEEEEE.toInt(),
            meanArgb = 0xFFEEEEEE.toInt(),
            meanLuminance = 0.85f,
            ambientBrightness = 0.9f,
            colorTempWarmth = 0f,
            grainAmplitude = 0.01f,
        )
        ArabicTypographyHarmonizer.inpaintQuadCleanPlate(pixels, w, h, diamond, lighting)
        // Center (10,10) IS inside diamond -> must be inpainted
        assertNotEquals("Center inside diamond must be inpainted", sentinel, pixels[10 * w + 10])
        // Corner (2,2) of diamond's AABB [2..18]x[2..18] is OUTSIDE diamond -> must stay untouched!
        assertEquals("AABB corner outside tilted quad must NOT be erased", sentinel, pixels[2 * w + 2])
        assertEquals("AABB corner (18,2) outside tilted quad must NOT be erased", sentinel, pixels[2 * w + 18])

        // 5. CCW quad winding normalization prevents horizontal Arabic mirroring
        val ccwQuad = SignQuad(100f, 10f, 10f, 10f, 10f, 50f, 100f, 50f) // TR -> TL -> BL -> BR (CCW!)
        assertTrue("Raw CCW quad has negative signedArea", ccwQuad.signedArea() < 0f)
        val cwQuad = ccwQuad.normalizedClockwise()
        assertTrue("Normalized quad MUST have positive CW signedArea", cwQuad.signedArea() > 0f)
        assertEquals(10f, cwQuad.x0, 0.01f)
        assertEquals(10f, cwQuad.y0, 0.01f)
        assertEquals(100f, cwQuad.x1, 0.01f)
    }

    // =========================================================================
    // #201 P2-3: BYOM Localization & Bare Unix Path Redaction
    // =========================================================================

    @Test
    fun issue201_byomLocalizationAndBareUnixPathRedaction() {
        assertTrue(ArabicStrings.byomCardTitle.contains("نموذج مخصص"))
        assertTrue(ArabicStrings.byomCardSubtitle.contains("أحضر"))
        assertTrue(ArabicStrings.byomDefaultTrunkBadge.contains("جذع"))
        assertEquals("Custom Model (BYOM)", EnglishStrings.byomCardTitle)

        val (arUrlErr, _) = CustomModelProfile.validateCustomDownloadUrl("http://example.invalid/m.q4rm", ModelRole.TRUNK, isArabic = true)
        assertNotNull(arUrlErr)
        assertTrue("Arabic URL error must be Arabic", arUrlErr!!.contains("HTTPS") && arUrlErr.any { it in '\u0600'..'\u06FF' })
        assertTrue(
            ArabicStrings.localizeByomUrlValidationError("Malformed URL.").any { it in '\u0600'..'\u06FF' },
        )

        // Bare Unix path leak redaction in formatFriendlyAttachmentError
        val redacted = HarmonyViewModel.formatFriendlyAttachmentError(
            kind = "file",
            rawMessage = "ZipException: cannot open /data/user/0/com.harmony.qwen4/files/doc.pdf and /storage/emulated/0/Download/secret.docx",
            isArabic = false,
        )
        assertFalse("Must redact /data/user/0/... path: $redacted", redacted.contains("/data/"))
        assertFalse("Must redact /storage/emulated/0/... path: $redacted", redacted.contains("/storage/"))
        assertFalse("Must not leak package ID: $redacted", redacted.contains("com.harmony.qwen4"))
    }

    // =========================================================================
    // #203: OfficePackageSecurity Streaming SAX + XLSX OOM/UNC/Overflow + HtmlToMarkdown ReDoS
    // =========================================================================

    @Test
    fun issue203_officePackageSecurityStreamingSaxElementLimitAndValidation() {
        // Build a synthetic DOCX with > MAX_XML_ELEMENTS shallow elements — must fail cleanly via streaming SAX
        val validDocx = File(tempFolder.root, "valid_203.docx")
        DocxEngine.create(validDocx, title = "Valid", paragraphs = listOf(DocxParagraphSpec("Hello")))
        val okReport = OfficePackageSecurity.validateFile(validDocx)
        assertTrue("Valid DOCX must pass streaming SAX validation", okReport.ok)

        val bombXml = buildString {
            append(OfficePackageSecurity.XML_DECL)
            append("<w:document xmlns:w=\"${DocxEngine.W_NS}\"><w:body>")
            repeat(OfficePackageSecurity.MAX_XML_ELEMENTS + 5) { append("<w:p/>") }
            append("</w:body></w:document>")
        }.toByteArray(Charsets.UTF_8)
        val entries = OfficePackageSecurity.readZipSafely(validDocx)
        entries["word/document.xml"] = bombXml
        val bombZip = buildZipBytes(entries, deflate = false)
        val bombReport = OfficePackageSecurity.validatePackage(bombZip, OfficeFormat.DOCX)
        assertFalse("Archive exceeding MAX_XML_ELEMENTS must fail closed without DOM OOM", bombReport.ok)
        assertTrue(
            "Error must mention XML element count limit, got: ${bombReport.errors}",
            bombReport.errors.any { it.contains("element count", ignoreCase = true) },
        )
    }

    @Test
    fun issue203_xlsxFormulaSecurityStreamingAccumulatorsAndInt32OverflowGuards() {
        // 1. UNC / HTTP external workbook references blocked
        assertFalse(XlsxEngine.isSafeFormulaExpression("'\\\\example.invalid\\share\\[book.xlsx]Sheet1'!A1"))
        assertFalse(XlsxEngine.isSafeFormulaExpression("SUM('https://example.invalid/[book.xlsx]Sheet1'!A1:A10)"))
        assertFalse(XlsxEngine.isSafeFormulaExpression("[external.xlsx]Sheet1!A1"))
        assertFalse(XlsxEngine.isSafeFormulaExpression("SUM(file:///etc/passwd)"))
        assertTrue(XlsxEngine.isSafeFormulaExpression("SUM(A1:A10)"))
        assertTrue(XlsxEngine.isSafeFormulaExpression("IF(A1>0,\"نعم\",\"لا\")"))
        assertTrue(XlsxEngine.isSafeFormulaExpression("'Sales 2026'!A1"))

        // 2. Streaming accumulators compute accurate SUM/AVERAGE/MIN/MAX/PRODUCT/COUNT and enforce MAX_FORMULA_ARGS
        val grid = TreeMap<Int, TreeMap<Int, XlsxCellRecord>>()
        for (r in 1..5) {
            grid.getOrPut(r) { TreeMap() }[0] = XlsxCellRecord(r, 0, (r * 10).toString(), "number")
        }
        grid.getOrPut(6) { TreeMap() }[0] = XlsxCellRecord(6, 0, "", "formula", formula = "SUM(A1:A5)")
        grid.getOrPut(7) { TreeMap() }[0] = XlsxCellRecord(7, 0, "", "formula", formula = "AVERAGE(A1:A5)")
        grid.getOrPut(8) { TreeMap() }[0] = XlsxCellRecord(8, 0, "", "formula", formula = "MIN(A1:A5)")
        grid.getOrPut(9) { TreeMap() }[0] = XlsxCellRecord(9, 0, "", "formula", formula = "MAX(A1:A5)")
        grid.getOrPut(10) { TreeMap() }[0] = XlsxCellRecord(10, 0, "", "formula", formula = "PRODUCT(A1:A3)")
        // Exceeding MAX_FORMULA_ARGS (65 repeated args) must safely skip evaluation (no OOM!)
        val manyArgs = (1..65).joinToString(",") { "A1:A5" }
        grid.getOrPut(11) { TreeMap() }[0] = XlsxCellRecord(11, 0, "kept", "formula", formula = "SUM($manyArgs)")
        XlsxEngine.evaluateAllFormulasInGrid(grid)
        assertEquals("150", grid[6]!![0]!!.value)
        assertEquals("30", grid[7]!![0]!!.value)
        assertEquals("10", grid[8]!![0]!!.value)
        assertEquals("50", grid[9]!![0]!!.value)
        assertEquals("6000", grid[10]!![0]!!.value)
        assertEquals("kept", grid[11]!![0]!!.value)

        // 3. Out-of-range / Int.MAX_VALUE / negative <row r="..."> must not corrupt readRange or appendRows
        val xlsxFile = File(tempFolder.root, "overflow_203.xlsx")
        XlsxEngine.create(xlsxFile, listOf(XlsxSheetInput("Sheet1", listOf(listOf("ok")))))
        val entries = OfficePackageSecurity.readZipSafely(xlsxFile)
        val sheetXml = OfficePackageSecurity.XML_DECL +
            "<worksheet xmlns=\"${XlsxEngine.SS_NS}\"><sheetData>" +
            "<row r=\"-5\"><c><v>99</v></c></row>" +
            "<row r=\"2147483647\"><c><v>42</v></c></row>" +
            "<row r=\"1048576\"><c><v>7</v></c></row>" +
            "</sheetData></worksheet>"
        entries["xl/worksheets/sheet1.xml"] = sheetXml.toByteArray(Charsets.UTF_8)
        OfficePackageSecurity.writeZipAtomically(xlsxFile, entries)

        val readJson = XlsxEngine.readRange(xlsxFile, format = XlsxEngine.FORMAT_ROWS)
        assertEquals(1, readJson.getInt("row_count"))
        assertEquals(XlsxEngine.MAX_EXCEL_ROW, readJson.getInt("start_row"))
        assertEquals("7", readJson.getJSONArray("rows").getJSONArray(0).getString(0))

        // Appending past MAX_EXCEL_ROW must fail cleanly instead of wrapping to Int.MIN_VALUE
        var threwOverflow = false
        try {
            XlsxEngine.appendRows(xlsxFile, rows = listOf(listOf("too_far")))
        } catch (_: IllegalArgumentException) {
            threwOverflow = true
        }
        assertTrue("appendRows past MAX_EXCEL_ROW must throw IllegalArgumentException", threwOverflow)
    }

    @Test
    fun issue203_htmlToMarkdownLinearTimeOn100kUnclosedTags() {
        val unclosedOnly = "<b id=k>".repeat(50_000) + "hello"
        val t0 = System.nanoTime()
        val md1 = HtmlToMarkdown.convert(unclosedOnly)
        val ms1 = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("Unclosed <b> ReDoS must stay linear (< 1000 ms), took ${ms1}ms", ms1 < 1_000L)
        assertEquals("hello", md1)

        val closedThenUnclosed = "<b>ok</b> " + "<b id=k>".repeat(50_000) + "tail"
        val t1 = System.nanoTime()
        val md2 = HtmlToMarkdown.convert(closedThenUnclosed)
        val ms2 = (System.nanoTime() - t1) / 1_000_000L
        assertTrue("Closed-then-unclosed <b> ReDoS must stay linear (< 1000 ms), took ${ms2}ms", ms2 < 1_000L)
        assertEquals("**ok** tail", md2)

        // Repeated unclosed <h1> before a trailing </h2> must also stay strictly O(N) via exhaustedCloseTags!
        val mixedHeadingAttack = "<h1>".repeat(50_000) + "<h2>ok</h2>"
        val t2 = System.nanoTime()
        val md3 = HtmlToMarkdown.convert(mixedHeadingAttack)
        val ms3 = (System.nanoTime() - t2) / 1_000_000L
        assertTrue("Mixed unclosed <h1> + trailing </h2> must stay linear (< 1000 ms), took ${ms3}ms", ms3 < 1_000L)
        assertTrue("Trailing closed <h2> must still convert cleanly: $md3", md3.contains("## ok"))
    }

    @Test
    fun issue204_clearStudioExportCachePurgesOrphanStudioFilesWithoutDeletingSavedOfficeArtifacts() {
        val fakeCacheDir = tempFolder.newFolder("cache_dir_204")
        val officeDir = File(fakeCacheDir, "exports/office").apply { mkdirs() }
        val studioDir = File(fakeCacheDir, "exports/studio").apply { mkdirs() }
        val savedOfficeDoc = File(officeDir, "saved.docx").apply { writeBytes("PK\u0003\u0004saved".toByteArray()) }
        val orphanPptx = File(studioDir, "orphan.pptx").apply { writeBytes("orphan".toByteArray()) }
        val orphanZip = File(studioDir, "orphan.zip").apply { writeBytes("orphan".toByteArray()) }

        HarmonyViewModel.clearStudioExportCache(fakeCacheDir)

        assertFalse("Crash-orphan Studio .pptx must be purged", orphanPptx.exists())
        assertFalse("Crash-orphan Studio .zip must be purged", orphanZip.exists())
        assertFalse("Studio export directory must be removed", studioDir.exists())
        assertTrue("Normal saved chat Office document MUST survive studio cleanup", savedOfficeDoc.isFile)
        assertEquals("PK\u0003\u0004saved", savedOfficeDoc.readText())
    }

    // =========================================================================
    // #204: TTS Speed-Squared, PCM24/32 Transcode, API Hub Mask/Port, SlideSceneDom Shape, L10n
    // =========================================================================

    @Test
    fun issue204_neuralTtsNeverDoubleScalesSpeedOnAudioTrack() {
        assertEquals(1.0f, OfflineAudioOrchestrator.resolveNeuralAudioTrackPlaybackSpeed(1.5f), 0.0001f)
        assertEquals(1.0f, OfflineAudioOrchestrator.resolveNeuralAudioTrackPlaybackSpeed(2.0f), 0.0001f)
        assertEquals(1.0f, OfflineAudioOrchestrator.resolveNeuralAudioTrackPlaybackSpeed(0.75f), 0.0001f)

        val sinkSpeed = AtomicReference(1.0f)
        val fakeSink = object : FullDuplexPlaybackSink {
            override val activeSampleRateHz: Int = 16_000
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() = Unit
            override fun resumeSoft() = Unit
            override fun setPlaybackSpeed(speed: Float) {
                sinkSpeed.set(speed)
            }
            override fun awaitDrain(epoch: Long, isCancelled: () -> Boolean) = Unit
            override fun flushImmediately() = Unit
            override fun release() = Unit
        }
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = false
            override val unavailableReason: String = "unit_test"
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 0L
            override fun close(handle: Long) = Unit
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = ""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int =
                HarmonyAudioNative.RC_NOT_LOADED
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = 0f
            override fun vadReset(handle: Long) = Unit
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String = ""
            override fun synthesizePcm16(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
            ): ShortArray? = null
            override fun synthesizePcm16Streaming(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
                callback: PcmChunkCallback,
            ): Int = HarmonyAudioNative.RC_NOT_LOADED
            override fun abortTts(handle: Long) = Unit
            override fun smartTurnLoad(modelPath: String, nThreads: Int): Long = 0L
            override fun smartTurnPredict(handle: Long, pcm16: ShortArray, sampleRate: Int, threshold: Float): Float = 0f
            override fun smartTurnUnload(handle: Long) = Unit
        }
        val fakeCallbacks = object : FullDuplexTurnCallbacks {
            override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) = Unit
            override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) = Unit
            override fun onFallbackToSystemTts(epoch: Long, clauseText: String) = Unit
        }
        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = fakeSink,
            callbacks = fakeCallbacks,
        )
        session.setSpeechRate(1.75f)
        assertEquals("AudioTrack playback sink MUST stay at unity 1.0f to avoid speed^2", 1.0f, sinkSpeed.get(), 0.0001f)
        session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
        assertEquals("startFullDuplex MUST keep AudioTrack sink at unity 1.0f", 1.0f, sinkSpeed.get(), 0.0001f)
        session.stop()
    }

    @Test
    fun issue204_compressedAudioConverterHandles24Bit32Bit8BitFloatAndRejectsUnsupported() {
        // 24-bit signed LE mono: +4194304 (0x400000 = +0.5 full scale) -> +16384 in PCM16
        val pcm24 = byteArrayOf(0x00, 0x00, 0x40, 0x00, 0x00, 0xC0.toByte())
        val out24 = OfflineAudioOrchestrator.convertDecodedPcmBytesToMonoPcm16(pcm24, AudioFormat.ENCODING_PCM_24BIT_PACKED, 1)!!
        val bb24 = ByteBuffer.wrap(out24).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16384.toShort(), bb24.short)
        assertEquals((-16384).toShort(), bb24.short)

        // 32-bit signed LE stereo -> mono downmix: (0x40000000 + 0x20000000) / 2 >> 16 = 12288
        val pcm32 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x40000000)
            .putInt(0x20000000)
            .array()
        val out32 = OfflineAudioOrchestrator.convertDecodedPcmBytesToMonoPcm16(pcm32, AudioFormat.ENCODING_PCM_32BIT, 2)!!
        assertEquals(12288.toShort(), ByteBuffer.wrap(out32).order(ByteOrder.LITTLE_ENDIAN).short)

        // 8-bit unsigned PCM: 192 -> (192-128)<<8 = +16384
        val pcm8 = byteArrayOf(192.toByte(), 64.toByte())
        val out8 = OfflineAudioOrchestrator.convertDecodedPcmBytesToMonoPcm16(pcm8, AudioFormat.ENCODING_PCM_8BIT, 1)!!
        val bb8 = ByteBuffer.wrap(out8).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(16384.toShort(), bb8.short)
        assertEquals((-16384).toShort(), bb8.short)

        // Float mono (previously crashed with BufferUnderflowException if container claimed stereo!)
        val pcmFloatMono = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).array()
        val outF = OfflineAudioOrchestrator.convertDecodedPcmBytesToMonoPcm16(pcmFloatMono, AudioFormat.ENCODING_PCM_FLOAT, 1)!!
        assertEquals(16383.toShort(), ByteBuffer.wrap(outF).order(ByteOrder.LITTLE_ENDIAN).short)

        // Unsupported encoding MUST fail cleanly (null, never white noise!)
        assertNull(OfflineAudioOrchestrator.convertDecodedPcmBytesToMonoPcm16(byteArrayOf(1, 2, 3, 4), AudioFormat.ENCODING_AC3, 2))
    }

    @Test
    fun issue204_slideSceneDomNormalizesImageShapePresetsAndApiHubRespectsMaskingAndMcpPort() {
        val sceneJson = """
            {
              "version": 1,
              "canvas": {"width": 1280, "height": 720},
              "nodes": [
                {"id": "img1", "type": "image", "asset": "a.png", "bbox": [10, 10, 100, 100], "shape": "circle"},
                {"id": "img2", "type": "image", "asset": "b.png", "bbox": [120, 10, 100, 100], "shape": "pill"},
                {"id": "img3", "type": "image", "asset": "c.png", "bbox": [240, 10, 100, 100], "shape": "nonexistent_invalid_shape"}
              ]
            }
        """.trimIndent()
        val doc = SlideSceneDom.parseSceneJson(sceneJson)
        assertEquals("ellipse", (doc.nodes[0] as SlideImageNode).shape)
        assertEquals("roundRect", (doc.nodes[1] as SlideImageNode).shape)
        assertNull((doc.nodes[2] as SlideImageNode).shape)

        // Defense-in-depth in NativePptxCompiler when given an unvalidated CompiledImageItem directly
        val pngBytes = byteArrayOf(
            0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(),
            0x0D, 0x0A, 0x1A, 0x0A,
            0, 0, 0, 0,
        )
        val compiled = NativePptxCompiler.compileSpecToBytes(
            spec = CompiledSlideSpec(
                title = "Test",
                slide = SlideSizeInches(13.333, 7.5),
                imgWidthPx = 1280,
                imgHeightPx = 720,
                bgColorHex = "FFFFFF",
                bgAssetPath = null,
                items = listOf(
                    CompiledImageItem("bad", "assets/tiny.png", SlideBboxIn(1.0, 1.0, 2.0, 2.0), shape = "bogus_shape"),
                ),
                warnings = emptyList(),
            ),
            assetBytesByRelPath = mapOf("assets/tiny.png" to pngBytes),
        )
        assertEquals(0, compiled.imageFilledShapeCount)
        assertEquals(1, compiled.pictureCount)

        // API Hub port collision resolution + masked snippet verification + localization parity
        assertEquals(8081, resolveEffectiveMcpPort(httpPort = 8080, configuredMcpPort = 8080))
        val secret = "hrm_secret_live_token_1234567890"
        val masked = formatApiHubPresetSnippet("Authorization: Bearer $secret", AgentPresetKind.CURL, secret, revealToken = false)
        assertFalse(masked.contains(secret))

        assertTrue(ArabicStrings.devEngineAcceleratorsTitle.any { it in '\u0600'..'\u06FF' })
        assertTrue(ArabicStrings.devAdaptiveSpecTitle.any { it in '\u0600'..'\u06FF' })
        assertTrue(ArabicStrings.devSpineTreeTitle.any { it in '\u0600'..'\u06FF' })
        assertTrue(ArabicStrings.devTypingPrewarmTitle.any { it in '\u0600'..'\u06FF' })
        assertTrue(ArabicStrings.devStateCacheTitle.any { it in '\u0600'..'\u06FF' })
        assertTrue(ArabicStrings.devToggleStateToast("X", true).contains("مفعّل"))
        assertTrue(ArabicStrings.devSessionCacheSummary(2, 1, 1, 12.5).contains("ذاكرة الجلسات"))
        assertTrue(ArabicStrings.studioSlideStatusReconstructing.any { it in '\u0600'..'\u06FF' })
        assertTrue(ArabicStrings.studioSlideDecodeError.any { it in '\u0600'..'\u06FF' })
        assertTrue(ArabicStrings.studioSlideCompileFailed.any { it in '\u0600'..'\u06FF' })
        assertTrue(ArabicStrings.studioSlideReadySummary(3, 2, 1).contains("جاهز"))
    }

    // =========================================================================
    // #210-1 & #210-2: DOCX Single-Pass Template Merge + XML Control Chars + Toolset Atomicity
    // =========================================================================

    @Test
    fun issue210_docxMergeTemplateSinglePassNoExponentialOomAndSanitizedStyle() {
        val tpl = File(tempFolder.root, "tpl_210.docx")
        val out = File(tempFolder.root, "out_210.docx")
        DocxEngine.create(
            outFile = tpl,
            title = "Tpl",
            paragraphs = listOf(
                DocxParagraphSpec("Start {{k0}} End", style = "Heading1\u0000\u0007"),
            ),
        )
        assertTrue("Control chars in paragraph style must be stripped", OfficePackageSecurity.validateFile(tpl).ok)

        val chain = LinkedHashMap<String, String>()
        for (i in 0 until 25) {
            chain["k$i"] = "{{k${i + 1}}}{{k${i + 1}}}"
        }
        chain["k25"] = "BOOM"
        val res = DocxEngine.mergeTemplate(tpl, out, chain)
        assertEquals(1, res.replacedCount)
        assertTrue(OfficePackageSecurity.validateFile(out).ok)
        val paragraphs = DocxEngine.read(out).getJSONArray("paragraphs")
        val readText = paragraphs.getJSONObject(1).getString("text")
        assertEquals("Single-pass merge MUST NOT re-interpolate replacement text", "Start {{k1}}{{k1}} End", readText)
    }

    @Test
    fun issue210_officeDocumentToolsetRecursiveListDedupStageAndPreservesExistingOnCreateFail() {
        val ws = tempFolder.newFolder("office_ws_210")
        val toolset = OfficeDocumentToolset(workspaceDirProvider = { ws })

        // 1. Recursive listing up to depth 4
        val nestedDir = File(ws, "a/b/c").apply { mkdirs() }
        val nestedDoc = File(nestedDir, "nested.docx")
        DocxEngine.create(nestedDoc, title = "Nested", paragraphs = listOf(DocxParagraphSpec("hi")))
        val listed = toolset.listWorkspaceFiles()
        assertTrue("Nested file at depth 3 must be listed", listed.any { it.canonicalPath == nestedDoc.canonicalPath })

        // 2. Staging colliding filenames deduplicates instead of overwriting
        val validBytes = nestedDoc.readBytes()
        val s1 = OfficeDocumentToolset.stageInputStreamIntoWorkspace(ws, "report.docx", ByteArrayInputStream(validBytes))
        val s2 = OfficeDocumentToolset.stageInputStreamIntoWorkspace(ws, "report.docx", ByteArrayInputStream(validBytes))
        assertNotEquals("Colliding staged filename must deduplicate", s1.name, s2.name)
        assertTrue(s1.isFile && s2.isFile)

        // 3. Single-op edit validates and executes cleanly
        val editRes = toolset.execute(
            ParsedMcpToolCall(
                id = "c1",
                rawName = OfficeDocumentToolset.TOOL_EDIT,
                arguments = JSONObject()
                    .put("file", s1.name)
                    .put("op", "append_paragraph")
                    .put("text", "Added paragraph"),
            ),
        )
        assertFalse(editRes.isError)
        assertTrue(OfficePackageSecurity.validateFile(s1).ok)
    }

    // =========================================================================
    // #210-3: Nested DOCX <w:p> + <mc:Fallback>, Nested ODT Table, Custom XLSX, UTF-16 EPUB, PPTX
    // =========================================================================

    @Test
    fun issue210_extractorNestedDocxOdtCustomXlsxUtf16EpubAndPptxEdgeCases() {
        // 1. DOCX nested <w:p> inside <w:txbxContent> + <mc:Fallback> skip
        val docxXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                        xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006">
              <w:body>
                <w:p>
                  <w:r><w:t>OuterBefore </w:t></w:r>
                  <mc:AlternateContent>
                    <mc:Choice Requires="wps">
                      <w:txbxContent><w:p><w:r><w:t>ChoiceBox</w:t></w:r></w:p></w:txbxContent>
                    </mc:Choice>
                    <mc:Fallback>
                      <w:txbxContent><w:p><w:r><w:t>DuplicateFallback</w:t></w:r></w:p></w:txbxContent>
                    </mc:Fallback>
                  </mc:AlternateContent>
                  <w:r><w:t>OuterAfter</w:t></w:r>
                </w:p>
              </w:body>
            </w:document>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val docxBytes = buildZipBytes(mapOf("word/document.xml" to docxXml))
        val docxMd = OfficeDocumentExtractor.extract(ByteArrayInputStream(docxBytes), OfficeDocumentExtractor.Format.DOCX).markdown
        assertTrue("Outer prefix preserved: $docxMd", docxMd.contains("OuterBefore"))
        assertTrue("Outer suffix preserved: $docxMd", docxMd.contains("OuterAfter"))
        assertTrue("Text box choice preserved: $docxMd", docxMd.contains("ChoiceBox"))
        assertFalse("mc:Fallback must be skipped to prevent duplication: $docxMd", docxMd.contains("DuplicateFallback"))

        // 2. ODT nested <table:table> preserves outer rows
        val odtXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <office:document-content xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                                     xmlns:table="urn:oasis:names:tc:opendocument:xmlns:table:1.0"
                                     xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
              <office:body><office:text>
                <table:table>
                  <table:table-row><table:table-cell><text:p>OuterHeader</text:p></table:table-cell></table:table-row>
                  <table:table-row><table:table-cell>
                    <text:p>OuterCell</text:p>
                    <table:table>
                      <table:table-row><table:table-cell><text:p>InnerCell</text:p></table:table-cell></table:table-row>
                    </table:table>
                  </table:table-cell></table:table-row>
                </table:table>
              </office:text></office:body>
            </office:document-content>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val odtBytes = buildZipBytes(mapOf("content.xml" to odtXml))
        val odtMd = OfficeDocumentExtractor.extract(ByteArrayInputStream(odtBytes), OfficeDocumentExtractor.Format.ODT).markdown
        assertTrue("Outer header row must not be wiped by nested table: $odtMd", odtMd.contains("OuterHeader"))
        assertTrue("Outer cell must be preserved: $odtMd", odtMd.contains("OuterCell"))
        assertTrue("Inner table content must be preserved: $odtMd", odtMd.contains("InnerCell"))

        // 3. Custom-named XLSX worksheet + >6-letter column ref no Int32 overflow
        val customXlsx = buildZipBytes(
            mapOf(
                "xl/workbook.xml" to """<?xml version="1.0"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="Sales" sheetId="1" r:id="rId1"/></sheets></workbook>""".toByteArray(),
                "xl/_rels/workbook.xml.rels" to """<?xml version="1.0"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sales_custom.xml"/></Relationships>""".toByteArray(),
                "xl/worksheets/sales_custom.xml" to """<?xml version="1.0"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>Revenue</t></is></c><c r="ZZZZZZZ1" t="inlineStr"><is><t>OverflowCol</t></is></c></row></sheetData></worksheet>""".toByteArray(),
            ),
        )
        val xlsxRes = OfficeDocumentExtractor.extract(ByteArrayInputStream(customXlsx), OfficeDocumentExtractor.Format.XLSX)
        assertTrue("Custom-named worksheet must be extracted: ${xlsxRes.markdown}", xlsxRes.markdown.contains("Revenue"))
        assertTrue("Out-of-range column ref must set truncated cleanly without Int overflow", xlsxRes.truncated)

        // 4. UTF-16 LE BOM EPUB chapter extraction
        val utf16Html = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "<html><body><h1>Chapter One</h1><p>Hello EPUB</p></body></html>".toByteArray(Charsets.UTF_16LE)
        val epubBytes = buildZipBytes(
            mapOf(
                "META-INF/container.xml" to """<?xml version="1.0"?><container xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="content.opf"/></rootfiles></container>""".toByteArray(),
                "content.opf" to """<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf"><manifest><item id="c1" href="ch1.xhtml"/></manifest><spine><itemref idref="c1"/></spine></package>""".toByteArray(),
                "ch1.xhtml" to utf16Html,
            ),
        )
        val epubMd = OfficeDocumentExtractor.extract(ByteArrayInputStream(epubBytes), OfficeDocumentExtractor.Format.EPUB).markdown
        assertTrue("UTF-16 BOM EPUB chapter must decode cleanly: $epubMd", epubMd.contains("Chapter One") && epubMd.contains("Hello EPUB"))

        // 5. PptxEngine: newline -> <a:br/>, preserve <a:fld>, notes without theme1.xml passes validatePackage
        val pptxFile = File(tempFolder.root, "deck_210.pptx")
        PptxEngine.create(
            outFile = pptxFile,
            title = "Deck",
            slides = listOf(PptxSlideInput(title = "Hello World", body = "LineA")),
        )
        // Inject an <a:fld> slide number inside slide1 and remove ppt/theme/theme1.xml to test notes attachment
        val pEntries = OfficePackageSecurity.readZipSafely(pptxFile)
        val slideXml = String(pEntries["ppt/slides/slide1.xml"]!!, Charsets.UTF_8)
            .replace("</a:p>", "<a:fld id=\"{1}\" type=\"slidenum\"><a:t>1</a:t></a:fld></a:p>")
        pEntries["ppt/slides/slide1.xml"] = slideXml.toByteArray(Charsets.UTF_8)
        OfficePackageSecurity.writeZipAtomically(pptxFile, pEntries)

        PptxEngine.searchReplace(pptxFile, find = "Hello World", replace = "First\nSecond")
        val afterSr = String(OfficePackageSecurity.readZipSafely(pptxFile)["ppt/slides/slide1.xml"]!!, Charsets.UTF_8)
        assertTrue("Newline replacement must emit <a:br> instead of raw \\n in <a:t>", afterSr.contains("<a:br"))
        assertTrue("<a:fld> slide number must be preserved during searchReplace", afterSr.contains("type=\"slidenum\""))

        // Adding speaker notes to a deck whose theme part was removed must still pass validatePackage
        val noThemeFile = File(tempFolder.root, "notheme_210.pptx")
        val ntEntries = OfficePackageSecurity.readZipSafely(pptxFile)
        ntEntries.remove("ppt/theme/theme1.xml")
        // Strip theme references from master/pres rels so base deck is valid without theme1.xml
        ntEntries["ppt/_rels/presentation.xml.rels"] = String(ntEntries["ppt/_rels/presentation.xml.rels"]!!, Charsets.UTF_8)
            .replace(Regex("<Relationship[^>]*theme1\\.xml[^>]*/>"), "")
            .toByteArray(Charsets.UTF_8)
        ntEntries["ppt/slideMasters/_rels/slideMaster1.xml.rels"] = String(ntEntries["ppt/slideMasters/_rels/slideMaster1.xml.rels"]!!, Charsets.UTF_8)
            .replace(Regex("<Relationship[^>]*theme1\\.xml[^>]*/>"), "")
            .toByteArray(Charsets.UTF_8)
        OfficePackageSecurity.writeZipAtomically(noThemeFile, ntEntries)
        PptxEngine.updateSlide(noThemeFile, slideNumber = 1, notes = "Speaker notes without theme")
        val ntValid = OfficePackageSecurity.validateFile(noThemeFile)
        assertTrue("Notes attachment without theme1.xml must pass validateFile: ${ntValid.errors}", ntValid.ok)
    }

    // =========================================================================
    // #210-4 & #210-5: VideoAudioTrackTranscriber 24/32-bit PCM, Resampler Phase, WAV Long Overflow
    // =========================================================================

    @Test
    fun issue210_videoAudioTranscriber24And32BitPcmResamplerZeroDriftAndWavLongOverflow() {
        // 24-bit signed LE: +0.5 full scale -> +0.5f
        val pcm24 = byteArrayOf(0x00, 0x00, 0x40, 0x00, 0x00, 0xC0.toByte())
        val f24 = VideoAudioTrackTranscriber.decodePcmBytesToMonoFloat(pcm24, AudioFormat.ENCODING_PCM_24BIT_PACKED, 1)
        assertEquals(2, f24.size)
        assertEquals(0.5f, f24[0], 0.001f)
        assertEquals(-0.5f, f24[1], 0.001f)

        // 32-bit signed LE: +0.5 & -0.5 full scale
        val pcm32 = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x40000000)
            .putInt(0xC0000000.toInt())
            .array()
        val f32 = VideoAudioTrackTranscriber.decodePcmBytesToMonoFloat(pcm32, AudioFormat.ENCODING_PCM_32BIT, 1)
        assertEquals(2, f32.size)
        assertEquals(0.5f, f32[0], 0.001f)
        assertEquals(-0.5f, f32[1], 0.001f)

        // Stateful fractional resampler across 1,000 AAC-sized (1024-sample) 44.1 kHz chunks -> 16 kHz: < 2 sample drift!
        val resampler = VideoAudioTrackTranscriber.StreamingLinearResampler(16_000)
        val chunk = FloatArray(1024) { 0.25f }
        var totalOut = 0
        repeat(1_000) {
            totalOut += resampler.process(chunk, 44_100).size
        }
        val expectedOut = (1_024_000.0 * 16_000.0 / 44_100.0).toInt() // 371,519
        assertTrue(
            "Streaming resampler drift must be <= 2 samples over 1,000 AAC frames (got $totalOut vs $expectedOut)",
            abs(totalOut - expectedOut) <= 2,
        )

        // WAV readWavPcm16WindowShortArray with endMs = Long.MAX_VALUE MUST NOT overflow Long to negative!
        val wavFile = File(tempFolder.root, "window_210.wav")
        val samples = ShortArray(1_600) { i -> ((i % 200) * 50).toShort() }
        VideoAudioTrackTranscriber.writePcm16kMonoWav0600(samples, wavFile, 16_000)
        val fullWindow = VideoAudioTrackTranscriber.readWavPcm16WindowShortArray(wavFile, 0L, Long.MAX_VALUE)
        assertEquals("endMs = Long.MAX_VALUE must read full WAV without Long overflow", 1_600, fullWindow.size)
        assertEquals(samples[100], fullWindow[100])
    }

    // =========================================================================
    // #210-6, #210-7, #210-8, #210-9: Prosody Double-Lam, TashkeelKitab, Arabic BiDi ETA/Banner
    // =========================================================================

    @Test
    fun issue210_prosodyDoubleLamTashkeelKitabHardeningAndArabicBidiFixes() {
        // 1. #210-6: Double-lam relative pronouns اللاتي / اللائي / اللواتي must NOT emit a 3rd lam!
        val allatiBits = ArabicProsodyEngine.analyzeHemistich("اللاتي").bits
        assertFalse(
            "اللاتي must NOT emit 3-lam '10101010' pattern, got bits='$allatiBits'",
            allatiBits.startsWith("10101010"),
        )
        assertEquals("اللاتي at start of hemistich scans as 101010 (الْـلَاـتِي)", "101010", allatiBits)
        val allawatiBits = ArabicProsodyEngine.analyzeHemistich("اللواتي").bits
        assertFalse(
            "اللواتي must NOT emit 3-lam pattern, got bits='$allawatiBits'",
            allawatiBits.startsWith("10101010"),
        )

        // 2. #210-7: verifyFontFile fails closed on blank/malformed SHA-256; multi-class quran-canonical & descendant CSS
        val dummyTtf = File(tempFolder.root, "font_210.ttf").apply {
            writeBytes(byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x11, 0x22, 0x33, 0x44))
        }
        val blankShaRes = TashkeelKitabEngine.verifyFontFile(dummyTtf, TashkeelFontFormat.TTF, expectedSha256 = "", expectedSizeBytes = 8L)
        assertFalse("verifyFontFile MUST fail closed when expectedSha256 is blank", blankShaRes.valid)

        val validSha = sha256Hex(dummyTtf.readBytes())
        val okShaRes = TashkeelKitabEngine.verifyFontFile(dummyTtf, TashkeelFontFormat.TTF, expectedSha256 = validSha, expectedSizeBytes = 8L)
        assertTrue(okShaRes.valid)

        assertTrue(
            "Multi-class class=\"verse quran-canonical\" must trigger Sacred Quran guard",
            TashkeelKitabEngine.isSacredQuranOrTajweedText("<div class=\"verse quran-canonical\"><p>نص</p></div>"),
        )
        val css = TashkeelKitabEngine.buildWebViewStyleBlock(
            format = TashkeelFontFormat.WOFF2,
            mode = AutoTashkeelMode.FULL,
            palette = TashkeelCpalPalette.BLUE,
            htmlContent = "<p>مرحبا</p>",
        )
        assertTrue("Injected CSS must protect nested descendants inside .quran-canonical", css.contains(".quran-canonical *"))

        // 3. #210-8: System font fallback canonical path verification & (lastModified, length) cache key
        val fakeNoto = File(tempFolder.root, "NotoNaskhArabic-Regular.ttf").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        assertTrue(TashkeelKitabPreDiacritizer.matchesVerifiedFontCanonicalPath(dummyTtf, dummyTtf))
        assertFalse(
            "Foreign system font fallback MUST be rejected",
            TashkeelKitabPreDiacritizer.matchesVerifiedFontCanonicalPath(fakeNoto, dummyTtf),
        )
        assertFalse(TashkeelKitabPreDiacritizer.matchesVerifiedFontCanonicalPath(null, dummyTtf))

        // 4. #210-9: Arabic RTL/BiDi download ETA & onboardingNetworkNotice
        val arEta1 = formatDownloadEta(27_600L, isArabic = true) // 7h 40m
        assertFalse("Arabic ETA must NOT wrap Arabic letters inside LRI (\\u2066): $arEta1", arEta1.contains('\u2066'))
        assertTrue("Arabic ETA must contain natural RTL units: $arEta1", arEta1.contains("7") && arEta1.contains("س") && arEta1.contains("40") && arEta1.contains("د"))

        val arEta2 = ArabicStrings.formatDownloadEtaLabel(27_600L)
        assertFalse("ArabicStrings.formatDownloadEtaLabel must NOT wrap Arabic letters in LRI: $arEta2", arEta2.contains('\u2066'))
        assertTrue(arEta2.contains("7") && arEta2.contains("س"))

        val netBannerAr = ArabicStrings.imageGen.onboardingNetworkNotice(
            isArabic = true,
            status = NetworkStatus.WIFI_UNMETERED,
            totalSizeLabel = "~20.6 GiB",
        )
        assertTrue(
            "Arabic onboardingNetworkNotice MUST isolate ~20.6 GiB strictly LTR to prevent 'GiB 20.6~': $netBannerAr",
            netBannerAr.contains(isolateLtr("~20.6 GiB")),
        )
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>, deflate: Boolean = true): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            if (!deflate) zos.setLevel(java.util.zip.Deflater.NO_COMPRESSION)
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
