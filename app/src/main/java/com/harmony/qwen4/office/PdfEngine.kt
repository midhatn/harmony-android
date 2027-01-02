// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.office

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Zero-dependency, 100% offline PDF creation, inspection, validation, and metadata/text reader
 * engine for Harmony's built-in Office document toolset.
 *
 * - On Android devices: renders crisp multi-page A4 (`595×842 pt`) PDFs via standard Android SDK
 *   [PdfDocument] + [StaticLayout] with native HarfBuzz Arabic RTL shaping, Tashkeel diacritics,
 *   mixed Arabic/English BiDi ordering, styled headings, bullet lists, and bordered RTL/LTR tables.
 * - On local JVM unit tests (where Android framework stubs throw unmocked errors): falls back
 *   cleanly to a standards-compliant pure-Kotlin `%PDF-1.4` writer with exact `xref` byte offsets,
 *   UTF-16BE metadata/ActualText preservation, and multi-page A4 pagination.
 */
object PdfEngine {

    const val A4_WIDTH_PT: Int = 595
    const val A4_HEIGHT_PT: Int = 842
    private const val MARGIN_X: Float = 48f
    private const val MARGIN_TOP: Float = 52f
    private const val MARGIN_BOTTOM: Float = 54f
    private const val CONTENT_WIDTH: Float = A4_WIDTH_PT - 2f * MARGIN_X

    const val MAX_PAGES: Int = 100
    const val MAX_PARAGRAPHS: Int = 500
    const val MAX_TABLES: Int = 50
    const val MAX_TABLE_ROWS: Int = 200
    const val MAX_TABLE_COLS: Int = 16
    const val MAX_TOTAL_TEXT_CHARS: Int = 250_000

    private val PDF_HEADER_RE = Regex("^%PDF-([12]\\.[0-9])")
    private val PDF_PAGE_OBJ_RE = Regex("/Type\\s*/Page\\b")
    private val PDF_TITLE_HEX_RE = Regex("/Title\\s*<([0-9A-Fa-f\\s]+)>")
    private val PDF_TITLE_LIT_RE = Regex("/Title\\s*\\(((?:\\\\.|[^\\\\)])*)\\)")
    private val PDF_ACTUAL_TEXT_HEX_RE = Regex("/ActualText\\s*<([0-9A-Fa-f\\s]+)>")
    private val PDF_TJ_LIT_RE = Regex("\\(((?:\\\\.|[^\\\\)])*)\\)\\s*Tj")

    fun hasPdfHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        return bytes[0] == '%'.code.toByte() &&
            bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'D'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[4] == '-'.code.toByte()
    }

    /**
     * Validates a PDF payload structurally (size bounds, `%PDF-1.x`/`2.x` header, `%%EOF` trailer
     * marker, and presence of at least one `/Type /Page` object).
     */
    fun validatePdfBytes(bytes: ByteArray): OfficeValidationReport {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        if (bytes.isEmpty()) {
            errors += "PDF file is empty"
            return OfficeValidationReport(
                ok = false,
                format = OfficeFormat.PDF,
                partCount = 0,
                errors = errors,
                warnings = warnings,
                sizeBytes = 0L,
            )
        }
        if (bytes.size.toLong() > OfficePackageSecurity.MAX_COMPRESSED_BYTES) {
            errors += "PDF file exceeds ${OfficePackageSecurity.MAX_COMPRESSED_BYTES / (1024L * 1024L)} MiB limit"
            return OfficeValidationReport(
                ok = false,
                format = OfficeFormat.PDF,
                partCount = 0,
                errors = errors,
                warnings = warnings,
                sizeBytes = bytes.size.toLong(),
            )
        }

        val headerStr = String(bytes, 0, minOf(bytes.size, 16), StandardCharsets.ISO_8859_1)
        if (!PDF_HEADER_RE.containsMatchIn(headerStr)) {
            errors += "Invalid PDF header (expected %PDF-1.x or %PDF-2.x)"
        }

        val tailStart = (bytes.size - 1024).coerceAtLeast(0)
        val tailStr = String(bytes, tailStart, bytes.size - tailStart, StandardCharsets.ISO_8859_1)
        if (!tailStr.contains("%%EOF")) {
            errors += "Missing PDF %%EOF trailer marker"
        }
        if (!tailStr.contains("startxref")) {
            errors += "Missing PDF startxref table pointer"
        }

        val latin = String(bytes, StandardCharsets.ISO_8859_1)
        if (!latin.contains("xref")) {
            errors += "Missing PDF xref table"
        }
        val pageCount = PDF_PAGE_OBJ_RE.findAll(latin).count()
        if (pageCount == 0) {
            errors += "PDF document contains zero /Type /Page objects"
        }

        return OfficeValidationReport(
            ok = errors.isEmpty(),
            format = OfficeFormat.PDF,
            partCount = pageCount,
            errors = errors,
            warnings = warnings,
            sizeBytes = bytes.size.toLong(),
        )
    }

    /**
     * Creates a standards-compliant, multi-page A4 offline `.pdf` document at [outFile] atomically.
     */
    fun create(
        outFile: File,
        title: String = "",
        paragraphs: List<DocxParagraphSpec> = emptyList(),
        tables: List<DocxTableSpec> = emptyList(),
        rtl: Boolean? = null,
    ): Long {
        val cleanTitle = sanitizePdfText(title)
        val safeParagraphs = paragraphs.take(MAX_PARAGRAPHS).map { p ->
            p.copy(text = sanitizePdfText(p.text))
        }
        val safeTables = tables.take(MAX_TABLES).mapNotNull { t ->
            val rows = t.rows.take(MAX_TABLE_ROWS).map { row ->
                row.take(MAX_TABLE_COLS).map { cell -> sanitizePdfText(cell) }
            }.filter { it.isNotEmpty() }
            if (rows.isEmpty()) null else t.copy(rows = rows)
        }

        var totalChars = cleanTitle.length
        for (p in safeParagraphs) totalChars += p.text.length
        for (t in safeTables) {
            for (r in t.rows) {
                for (c in r) totalChars += c.length
            }
        }
        if (totalChars > MAX_TOTAL_TEXT_CHARS) {
            throw IllegalArgumentException(
                "PDF content exceeds maximum $MAX_TOTAL_TEXT_CHARS characters (got $totalChars)",
            )
        }

        val docRtl = rtl ?: detectDocumentRtl(cleanTitle, safeParagraphs, safeTables)

        val pdfBytes = try {
            renderWithAndroidPdfDocument(
                title = cleanTitle,
                paragraphs = safeParagraphs,
                tables = safeTables,
                docRtl = docRtl,
            )
        } catch (e: RuntimeException) {
            if (isUnmockedAndroidStubError(e)) null else throw e
        } catch (_: LinkageError) {
            null
        } ?: renderPureJvmPdf(
            title = cleanTitle,
            paragraphs = safeParagraphs,
            tables = safeTables,
            docRtl = docRtl,
        )

        OfficePackageSecurity.writeBytesAtomically(outFile, pdfBytes)
        return pdfBytes.size.toLong()
    }

    fun inspect(file: File): JSONObject {
        val bytes = readBoundedPdfBytes(file)
        val report = validatePdfBytes(bytes)
        val latin = String(bytes, StandardCharsets.ISO_8859_1)
        val version = PDF_HEADER_RE.find(latin.take(16))?.groupValues?.getOrNull(1) ?: "unknown"
        val title = extractPdfTitle(latin)
        val lines = extractReadableLines(latin, maxLines = 20)
        val rtlDetected = OfficePackageSecurity.containsArabicScript(title) ||
            lines.any { OfficePackageSecurity.containsArabicScript(it) }
        return JSONObject()
            .put("file", file.name)
            .put("format", OfficeFormat.PDF.extension)
            .put("pdf_version", version)
            .put("page_count", report.partCount)
            .put("title", title)
            .put("rtl_detected", rtlDetected)
            .put("valid", report.ok)
            .put("size_bytes", bytes.size.toLong())
    }

    fun stats(file: File): JSONObject {
        val bytes = readBoundedPdfBytes(file)
        val report = validatePdfBytes(bytes)
        val latin = String(bytes, StandardCharsets.ISO_8859_1)
        val version = PDF_HEADER_RE.find(latin.take(16))?.groupValues?.getOrNull(1) ?: "unknown"
        return JSONObject()
            .put("file", file.name)
            .put("format", OfficeFormat.PDF.extension)
            .put("pdf_version", version)
            .put("page_count", report.partCount)
            .put("size_bytes", bytes.size.toLong())
    }

    fun read(file: File, maxLines: Int = 100): JSONObject {
        val bytes = readBoundedPdfBytes(file)
        val report = validatePdfBytes(bytes)
        val latin = String(bytes, StandardCharsets.ISO_8859_1)
        val title = extractPdfTitle(latin)
        val lines = extractReadableLines(latin, maxLines = maxLines.coerceIn(1, 200))
        return JSONObject()
            .put("file", file.name)
            .put("format", OfficeFormat.PDF.extension)
            .put("page_count", report.partCount)
            .put("title", title)
            .put("lines", JSONArray(lines))
            .put("text", lines.joinToString("\n"))
            .put("size_bytes", bytes.size.toLong())
    }

    fun query(file: File, textContains: String): JSONArray {
        val q = textContains.trim()
        val out = JSONArray()
        if (q.isEmpty()) return out
        val bytes = readBoundedPdfBytes(file)
        val latin = String(bytes, StandardCharsets.ISO_8859_1)
        val lines = extractReadableLines(latin, maxLines = 200)
        lines.forEachIndexed { idx, line ->
            if (line.contains(q, ignoreCase = true)) {
                out.put(
                    JSONObject()
                        .put("path", "/pdf/line[${idx + 1}]")
                        .put("text", line),
                )
            }
        }
        return out
    }

    // =========================================================================
    // Android SDK PdfDocument + StaticLayout Renderer (Full HarfBuzz Arabic RTL)
    // =========================================================================

    private fun renderWithAndroidPdfDocument(
        title: String,
        paragraphs: List<DocxParagraphSpec>,
        tables: List<DocxTableSpec>,
        docRtl: Boolean,
    ): ByteArray? {
        val pdf = PdfDocument()
        try {
            var pageNumber = 0
            var currentPage: PdfDocument.Page? = null
            var canvas: Canvas? = null
            var y = MARGIN_TOP
            val maxY = A4_HEIGHT_PT - MARGIN_BOTTOM

            val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(115, 125, 140)
                textSize = 9f
                textAlign = Paint.Align.CENTER
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            }
            val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(210, 218, 228)
                strokeWidth = 0.8f
            }
            val tableBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(190, 200, 214)
                style = Paint.Style.STROKE
                strokeWidth = 0.7f
            }
            val tableHeaderFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(236, 241, 248)
                style = Paint.Style.FILL
            }

            fun finishCurrentPage() {
                val p = currentPage ?: return
                val c = canvas
                if (c != null) {
                    val label = if (docRtl) toArabicDigits(pageNumber) else pageNumber.toString()
                    c.drawText(label, A4_WIDTH_PT / 2f, A4_HEIGHT_PT - 24f, footerPaint)
                }
                pdf.finishPage(p)
                currentPage = null
                canvas = null
            }

            fun startNewPage(): Boolean {
                finishCurrentPage()
                if (pageNumber >= MAX_PAGES) return false
                pageNumber++
                val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH_PT, A4_HEIGHT_PT, pageNumber).create()
                    ?: return false
                val p = pdf.startPage(pageInfo) ?: return false
                val c = p.canvas ?: return false
                currentPage = p
                canvas = c
                y = MARGIN_TOP
                return true
            }

            fun buildStaticLayout(
                text: String,
                paint: TextPaint,
                widthPx: Int,
                isRtl: Boolean,
            ): StaticLayout? {
                val safeWidth = widthPx.coerceAtLeast(16)
                val builder: StaticLayout.Builder? = StaticLayout.Builder.obtain(text, 0, text.length, paint, safeWidth)
                return builder
                    ?.setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    ?.setTextDirection(if (isRtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR)
                    ?.setLineSpacing(2.5f, 1.15f)
                    ?.setIncludePad(false)
                    ?.build()
            }

            fun drawStaticLayoutBlock(
                text: String,
                textSizeSp: Float,
                colorInt: Int,
                bold: Boolean,
                italic: Boolean,
                isRtl: Boolean,
                indentStart: Float = 0f,
                spaceBefore: Float = 0f,
                spaceAfter: Float = 8f,
            ): Boolean {
                if (text.isBlank()) return true
                val styleBits = when {
                    bold && italic -> Typeface.BOLD_ITALIC
                    bold -> Typeface.BOLD
                    italic -> Typeface.ITALIC
                    else -> Typeface.NORMAL
                }
                val tp = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = colorInt
                    textSize = textSizeSp
                    typeface = Typeface.create(Typeface.SANS_SERIF, styleBits)
                }
                val boxWidth = (CONTENT_WIDTH - indentStart).toInt().coerceAtLeast(48)
                val layout = buildStaticLayout(text, tp, boxWidth, isRtl) ?: return false
                val needed = spaceBefore + layout.height.toFloat()
                if (y > MARGIN_TOP && y + needed > maxY) {
                    if (!startNewPage()) return false
                } else {
                    y += spaceBefore
                }
                val c = canvas ?: return false
                val x = if (isRtl) MARGIN_X else (MARGIN_X + indentStart)
                // If single huge paragraph exceeds one page height, paginate line-by-line cleanly
                if (y + layout.height <= maxY) {
                    c.save()
                    c.translate(x, y)
                    layout.draw(c)
                    c.restore()
                    y += layout.height + spaceAfter
                } else {
                    var lineIdx = 0
                    while (lineIdx < layout.lineCount) {
                        val lineTop = layout.getLineTop(lineIdx)
                        val lineBottom = layout.getLineBottom(lineIdx)
                        val lineH = (lineBottom - lineTop).toFloat()
                        if (y > MARGIN_TOP && y + lineH > maxY) {
                            if (!startNewPage()) return false
                        }
                        val activeCanvas = canvas ?: return false
                        val start = layout.getLineStart(lineIdx)
                        val end = layout.getLineEnd(lineIdx)
                        val lineStr = text.substring(start, end).trimEnd('\n', '\r')
                        val singleLine = buildStaticLayout(lineStr, tp, boxWidth, isRtl) ?: return false
                        activeCanvas.save()
                        activeCanvas.translate(x, y)
                        singleLine.draw(activeCanvas)
                        activeCanvas.restore()
                        y += singleLine.height
                        lineIdx++
                    }
                    y += spaceAfter
                }
                return true
            }

            if (!startNewPage()) {
                return null
            }

            // Document Title
            if (title.isNotBlank()) {
                val titleRtl = OfficePackageSecurity.containsArabicScript(title) || docRtl
                drawStaticLayoutBlock(
                    text = title,
                    textSizeSp = 20f,
                    colorInt = Color.rgb(18, 28, 45),
                    bold = true,
                    italic = false,
                    isRtl = titleRtl,
                    spaceBefore = 0f,
                    spaceAfter = 6f,
                )
                canvas?.drawLine(MARGIN_X, y, A4_WIDTH_PT - MARGIN_X, y, dividerPaint)
                y += 14f
            }

            // Paragraphs
            var stopped = false
            for (p in paragraphs) {
                if (stopped) break
                val effectiveHeading = p.headingLevel.coerceIn(0, 6).let { lvl ->
                    if (lvl > 0) {
                        lvl
                    } else {
                        when {
                            p.style.equals("Title", ignoreCase = true) -> 1
                            p.style.equals("Heading1", ignoreCase = true) -> 1
                            p.style.equals("Heading2", ignoreCase = true) -> 2
                            p.style.equals("Heading3", ignoreCase = true) -> 3
                            else -> 0
                        }
                    }
                }
                val pRtl = p.rtl ?: (OfficePackageSecurity.containsArabicScript(p.text) || docRtl)
                val displayText = if (p.isBullet && !p.text.startsWith("•") && !p.text.startsWith("- ")) {
                    "• ${p.text}"
                } else {
                    p.text
                }
                val fontSize = when (effectiveHeading) {
                    1 -> 16f
                    2 -> 14f
                    3 -> 12.5f
                    in 4..6 -> 11.5f
                    else -> 11f
                }
                val isBold = p.bold || effectiveHeading > 0
                val colorInt = if (effectiveHeading > 0) Color.rgb(24, 38, 62) else Color.rgb(32, 37, 45)
                val indent = if (p.isBullet) 12f else 0f
                val before = if (effectiveHeading > 0 && y > MARGIN_TOP + 4f) 8f else 0f
                val after = if (effectiveHeading > 0) 6f else 7f
                if (!drawStaticLayoutBlock(displayText, fontSize, colorInt, isBold, p.italic, pRtl, indent, before, after)) {
                    stopped = true
                }
            }

            // Tables
            for (table in tables) {
                if (stopped) break
                val colCount = table.rows.maxOfOrNull { it.size }?.coerceIn(1, MAX_TABLE_COLS) ?: continue
                val tableRtl = table.rtl ?: (
                    table.rows.any { row -> row.any { OfficePackageSecurity.containsArabicScript(it) } } || docRtl
                    )
                val colWidth = CONTENT_WIDTH / colCount.toFloat()
                val cellPadX = 6f
                val cellPadY = 5f
                val cellInnerW = (colWidth - 2f * cellPadX).toInt().coerceAtLeast(24)

                y += 4f
                table.rows.forEachIndexed { rowIdx, rawRow ->
                    if (stopped) return@forEachIndexed
                    val isHeader = rowIdx == 0 && table.headerBold
                    val cellPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = if (isHeader) Color.rgb(18, 28, 45) else Color.rgb(32, 37, 45)
                        textSize = if (isHeader) 10f else 9.5f
                        typeface = Typeface.create(
                            Typeface.SANS_SERIF,
                            if (isHeader) Typeface.BOLD else Typeface.NORMAL,
                        )
                    }
                    val cellLayouts = ArrayList<StaticLayout>(colCount)
                    var maxCellH = 14f
                    for (cIdx in 0 until colCount) {
                        val cellText = rawRow.getOrNull(cIdx).orEmpty()
                        val cellRtl = OfficePackageSecurity.containsArabicScript(cellText) || tableRtl
                        val sl = buildStaticLayout(cellText, cellPaint, cellInnerW, cellRtl) ?: return null
                        cellLayouts += sl
                        if (sl.height > maxCellH) maxCellH = sl.height.toFloat()
                    }
                    val rowH = maxCellH + 2f * cellPadY
                    if (y > MARGIN_TOP && y + rowH > maxY) {
                        if (!startNewPage()) {
                            stopped = true
                            return@forEachIndexed
                        }
                    }
                    val activeCanvas = canvas ?: run {
                        stopped = true
                        return@forEachIndexed
                    }
                    if (isHeader) {
                        activeCanvas.drawRect(MARGIN_X, y, MARGIN_X + CONTENT_WIDTH, y + rowH, tableHeaderFillPaint)
                    }
                    for (cIdx in 0 until colCount) {
                        val visualCol = if (tableRtl) (colCount - 1 - cIdx) else cIdx
                        val left = MARGIN_X + visualCol * colWidth
                        activeCanvas.drawRect(left, y, left + colWidth, y + rowH, tableBorderPaint)
                        activeCanvas.save()
                        activeCanvas.translate(left + cellPadX, y + cellPadY)
                        cellLayouts[cIdx].draw(activeCanvas)
                        activeCanvas.restore()
                    }
                    y += rowH
                }
                y += 10f
            }

            finishCurrentPage()

            val baos = ByteArrayOutputStream()
            pdf.writeTo(baos)
            val bytes = baos.toByteArray()
            return bytes.takeIf { hasPdfHeader(it) }
        } finally {
            runCatching { pdf.close() }
        }
    }

    // =========================================================================
    // Pure-JVM Standards-Compliant %PDF-1.4 Fallback (for local JVM Unit Tests)
    // =========================================================================

    private data class JvmLine(
        val text: String,
        val font: String,
        val fontSize: Int,
        val leading: Int,
        val indentX: Int = 0,
    )

    internal fun renderPureJvmPdf(
        title: String,
        paragraphs: List<DocxParagraphSpec>,
        tables: List<DocxTableSpec>,
        docRtl: Boolean,
    ): ByteArray {
        val lines = mutableListOf<JvmLine>()
        if (title.isNotBlank()) {
            wrapPlainText(title, maxChars = 54).forEach { chunk ->
                lines += JvmLine(chunk, font = "/F2", fontSize = 18, leading = 24)
            }
            lines += JvmLine("", font = "/F1", fontSize = 11, leading = 10)
        }
        for (p in paragraphs) {
            val isHeading = p.headingLevel > 0 || p.style.startsWith("Heading", ignoreCase = true) ||
                p.style.equals("Title", ignoreCase = true)
            val prefix = if (p.isBullet && !p.text.startsWith("•") && !p.text.startsWith("- ")) "- " else ""
            val font = if (p.bold || isHeading) "/F2" else "/F1"
            val size = if (isHeading) 14 else 11
            val leading = if (isHeading) 20 else 16
            val indent = if (p.isBullet) 14 else 0
            wrapPlainText("$prefix${p.text}", maxChars = 76).forEach { chunk ->
                lines += JvmLine(chunk, font = font, fontSize = size, leading = leading, indentX = indent)
            }
            lines += JvmLine("", font = "/F1", fontSize = 11, leading = 6)
        }
        for (t in tables) {
            t.rows.forEachIndexed { rIdx, row ->
                val joined = row.joinToString(" | ")
                val font = if (rIdx == 0 && t.headerBold) "/F2" else "/F1"
                wrapPlainText(joined, maxChars = 78).forEach { chunk ->
                    lines += JvmLine(chunk, font = font, fontSize = 10, leading = 15)
                }
            }
            lines += JvmLine("", font = "/F1", fontSize = 11, leading = 8)
        }
        if (lines.isEmpty()) {
            lines += JvmLine(" ", font = "/F1", fontSize = 11, leading = 16)
        }

        // Paginate into A4 pages (usable vertical span ~730 pt)
        val pages = mutableListOf<List<JvmLine>>()
        var cur = mutableListOf<JvmLine>()
        var usedY = 0
        val usableHeight = A4_HEIGHT_PT - MARGIN_TOP.toInt() - MARGIN_BOTTOM.toInt()
        for (line in lines) {
            if (cur.isNotEmpty() && usedY + line.leading > usableHeight) {
                if (pages.size + 1 >= MAX_PAGES) break
                pages += cur
                cur = mutableListOf()
                usedY = 0
            }
            cur += line
            usedY += line.leading
        }
        if (cur.isNotEmpty() && pages.size < MAX_PAGES) {
            pages += cur
        }
        if (pages.isEmpty()) {
            pages += listOf(JvmLine(" ", font = "/F1", fontSize = 11, leading = 16))
        }

        // Object numbering:
        // 1: Catalog
        // 2: Pages
        // 3: Font /F1 (Helvetica)
        // 4: Font /F2 (Helvetica-Bold)
        // 5: Info
        // 6..: pairs of (PageObj, ContentStreamObj)
        val pageCount = pages.size
        val pageObjIds = (0 until pageCount).map { 6 + it * 2 }
        val totalObjCount = 5 + pageCount * 2

        val out = ByteArrayOutputStream()
        fun writeAscii(s: String) {
            out.write(s.toByteArray(StandardCharsets.ISO_8859_1))
        }

        // Header + binary comment
        writeAscii("%PDF-1.4\n")
        out.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))

        val offsets = IntArray(totalObjCount + 1) // 1-indexed

        fun writeObj(id: Int, body: String) {
            offsets[id] = out.size()
            writeAscii("$id 0 obj\n")
            writeAscii(body)
            if (!body.endsWith("\n")) writeAscii("\n")
            writeAscii("endobj\n")
        }

        writeObj(1, "<< /Type /Catalog /Pages 2 0 R >>")
        writeObj(2, "<< /Type /Pages /Kids [${pageObjIds.joinToString(" ") { "$it 0 R" }}] /Count $pageCount >>")
        writeObj(3, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>")
        writeObj(4, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>")

        val infoTitle = encodePdfString(title.ifBlank { "Harmony Document" })
        val infoSubject = encodePdfString(if (docRtl) "RTL" else "LTR")
        writeObj(
            5,
            "<< /Title $infoTitle /Producer (Harmony Offline PDF Engine) /Creator (Harmony) /Subject $infoSubject >>",
        )

        pages.forEachIndexed { idx, pageLines ->
            val pageObjId = 6 + idx * 2
            val contentObjId = pageObjId + 1
            val streamText = buildString {
                var cursorY = A4_HEIGHT_PT - MARGIN_TOP.toInt()
                for (ln in pageLines) {
                    cursorY -= ln.leading
                    if (ln.text.isEmpty()) continue
                    val x = MARGIN_X.toInt() + ln.indentX
                    val winAnsiSafe = toWinAnsiPrintable(ln.text)
                    val hexActual = encodeUtf16BeHex(ln.text)
                    append("/Span << /ActualText <").append(hexActual).append("> >> BDC\n")
                    append("BT ")
                    append(ln.font).append(' ').append(ln.fontSize).append(" Tf ")
                    append(x).append(' ').append(cursorY).append(" Td ")
                    append('(').append(escapePdfLiteral(winAnsiSafe)).append(") Tj ET\n")
                    append("EMC\n")
                }
                // Page footer
                append("BT /F1 9 Tf 290 24 Td (").append(idx + 1).append(") Tj ET\n")
            }
            val streamBytes = streamText.toByteArray(StandardCharsets.ISO_8859_1)
            writeObj(
                pageObjId,
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $A4_WIDTH_PT $A4_HEIGHT_PT] " +
                    "/Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents $contentObjId 0 R >>",
            )
            offsets[contentObjId] = out.size()
            writeAscii("$contentObjId 0 obj\n<< /Length ${streamBytes.size} >>\nstream\n")
            out.write(streamBytes)
            writeAscii("endstream\nendobj\n")
        }

        val xrefOffset = out.size()
        writeAscii("xref\n0 ${totalObjCount + 1}\n")
        writeAscii("0000000000 65535 f \n")
        for (id in 1..totalObjCount) {
            writeAscii(String.format(Locale.US, "%010d 00000 n \n", offsets[id]))
        }
        writeAscii(
            "trailer\n<< /Size ${totalObjCount + 1} /Root 1 0 R /Info 5 0 R >>\n" +
                "startxref\n$xrefOffset\n%%EOF\n",
        )
        return out.toByteArray()
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun isUnmockedAndroidStubError(e: Throwable): Boolean {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < 6) {
            val msg = cur.message.orEmpty()
            if (msg.contains("not mocked", ignoreCase = true) ||
                cur is UnsatisfiedLinkError ||
                cur is NoClassDefFoundError
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    private fun readBoundedPdfBytes(file: File): ByteArray {
        if (!file.isFile) throw IllegalArgumentException("PDF file '${file.name}' does not exist")
        if (file.length() > OfficePackageSecurity.MAX_COMPRESSED_BYTES) {
            throw OfficeSecurityException(
                "PDF file '${file.name}' exceeds ${OfficePackageSecurity.MAX_COMPRESSED_BYTES / (1024L * 1024L)} MiB limit",
            )
        }
        return file.readBytes()
    }

    private fun detectDocumentRtl(
        title: String,
        paragraphs: List<DocxParagraphSpec>,
        tables: List<DocxTableSpec>,
    ): Boolean {
        if (OfficePackageSecurity.containsArabicScript(title)) return true
        if (paragraphs.any { OfficePackageSecurity.containsArabicScript(it.text) }) return true
        return tables.any { t -> t.rows.any { row -> row.any { OfficePackageSecurity.containsArabicScript(it) } } }
    }

    private fun sanitizePdfText(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            val code = ch.code
            if (ch == '\t' || ch == '\n' || ch == '\r' || (code >= 0x20 && code != 0x7F && code != 0xFFFE && code != 0xFFFF)) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun wrapPlainText(text: String, maxChars: Int): List<String> {
        val out = mutableListOf<String>()
        for (hardLine in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            val trimmed = hardLine.trimEnd()
            if (trimmed.length <= maxChars) {
                out += trimmed
                continue
            }
            var start = 0
            while (start < trimmed.length) {
                val end = (start + maxChars).coerceAtMost(trimmed.length)
                if (end == trimmed.length) {
                    out += trimmed.substring(start, end)
                    break
                }
                val lastSpace = trimmed.lastIndexOf(' ', end)
                if (lastSpace > start + maxChars / 3) {
                    out += trimmed.substring(start, lastSpace)
                    start = lastSpace + 1
                } else {
                    out += trimmed.substring(start, end)
                    start = end
                }
            }
        }
        return out
    }

    private fun toWinAnsiPrintable(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val code = ch.code
            if (code in 0x20..0x7E) {
                sb.append(ch)
            } else if (ch == '\u2022') {
                sb.append('-')
            } else if (ch.isWhitespace()) {
                sb.append(' ')
            }
        }
        return sb.toString().ifBlank { " " }
    }

    private fun escapePdfLiteral(s: String): String = buildString(s.length + 8) {
        for (ch in s) {
            when (ch) {
                '\\' -> append("\\\\")
                '(' -> append("\\(")
                ')' -> append("\\)")
                '\r' -> append("\\r")
                '\n' -> append("\\n")
                else -> append(ch)
            }
        }
    }

    private fun encodeUtf16BeHex(s: String): String {
        val bytes = s.toByteArray(StandardCharsets.UTF_16BE)
        val sb = StringBuilder(4 + bytes.size * 2)
        sb.append("FEFF")
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append("0123456789ABCDEF"[v ushr 4])
            sb.append("0123456789ABCDEF"[v and 0x0F])
        }
        return sb.toString()
    }

    private fun encodePdfString(s: String): String {
        val allAscii = s.all { it.code in 0x20..0x7E }
        return if (allAscii) {
            "(${escapePdfLiteral(s)})"
        } else {
            "<${encodeUtf16BeHex(s)}>"
        }
    }

    private fun decodePdfHexString(hex: String): String {
        val clean = hex.replace(Regex("\\s+"), "")
        if (clean.length < 2 || clean.length % 2 != 0) return ""
        val bytes = ByteArray(clean.length / 2)
        for (i in bytes.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return ""
            bytes[i] = ((hi shl 4) or lo).toByte()
        }
        return if (bytes.size >= 2 && (bytes[0].toInt() and 0xFF) == 0xFE && (bytes[1].toInt() and 0xFF) == 0xFF) {
            String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
        } else {
            String(bytes, StandardCharsets.ISO_8859_1)
        }
    }

    private fun unescapePdfLiteral(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                i++
                when (val next = raw[i]) {
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    '(', ')', '\\' -> sb.append(next)
                    else -> sb.append(next)
                }
            } else {
                sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }

    private fun extractPdfTitle(latinPdf: String): String {
        PDF_TITLE_HEX_RE.find(latinPdf)?.groupValues?.getOrNull(1)?.let { hex ->
            val decoded = decodePdfHexString(hex).trim()
            if (decoded.isNotEmpty()) return decoded
        }
        PDF_TITLE_LIT_RE.find(latinPdf)?.groupValues?.getOrNull(1)?.let { lit ->
            val decoded = unescapePdfLiteral(lit).trim()
            if (decoded.isNotEmpty()) return decoded
        }
        return ""
    }

    private fun extractReadableLines(latinPdf: String, maxLines: Int): List<String> {
        val out = mutableListOf<String>()
        for (m in PDF_ACTUAL_TEXT_HEX_RE.findAll(latinPdf)) {
            if (out.size >= maxLines) break
            val decoded = decodePdfHexString(m.groupValues[1]).trim()
            if (decoded.isNotEmpty()) out += decoded
        }
        if (out.isEmpty()) {
            for (m in PDF_TJ_LIT_RE.findAll(latinPdf)) {
                if (out.size >= maxLines) break
                val decoded = unescapePdfLiteral(m.groupValues[1]).trim()
                if (decoded.isNotEmpty()) out += decoded
            }
        }
        return out
    }

    private fun toArabicDigits(n: Int): String {
        val digits = "٠١٢٣٤٥٦٧٨٩"
        return n.toString().map { ch ->
            if (ch in '0'..'9') digits[ch - '0'] else ch
        }.joinToString("")
    }
}
