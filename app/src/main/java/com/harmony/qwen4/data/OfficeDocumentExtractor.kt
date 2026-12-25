// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.ext.LexicalHandler
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder
import java.util.Locale
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

/**
 * Pure-Kotlin, zero-dependency in-stream extractor for ZIP-based Office & Ebook documents
 * (`.docx`, `.xlsx`, `.pptx`, `.odt`, `.epub`) with strict ZIP-bomb, path-traversal, and XXE guards:
 * - Never extracts files to disk (100% in-stream `ZipInputStream`).
 * - Enforces hard compressed (`25 MiB`), actual decompressed (`16 MiB`, never trusting `ZipEntry.size`),
 *   compression ratio (`100x`), and entry count (`500`) limits.
 * - Rejects `..` path traversal, absolute `/` or `\` entry paths, and drive-letter paths.
 * - Rejects `<!DOCTYPE` / `<!ENTITY` declarations and disables external XML entities & DTDs in SAX.
 */
object OfficeDocumentExtractor {

    const val MAX_COMPRESSED_BYTES: Long = 25L * 1024L * 1024L
    const val MAX_DECOMPRESSED_BYTES: Long = 16L * 1024L * 1024L
    const val MAX_COMPRESSION_RATIO: Double = 100.0
    const val MAX_ENTRIES: Int = 500
    const val MAX_XLSX_ROWS_PER_SHEET: Int = 500
    const val RATIO_CHECK_MIN_BYTES: Long = 64L * 1024L
    private const val ZIP_PREFETCH_BUFFER_BYTES: Long = 512L

    enum class Format(val label: String) {
        DOCX("DOCX"),
        XLSX("XLSX"),
        PPTX("PPTX"),
        ODT("ODT"),
        EPUB("EPUB"),
    }

    data class ExtractionResult(
        val markdown: String,
        val formatLabel: String,
        val sectionCount: Int,
        val sectionUnit: String,
        val truncated: Boolean = false,
    )

    class UnsafeArchiveException(message: String) : SecurityException(message)

    private val DOCTYPE_OR_ENTITY_RE = Regex("(?i)<!\\s*(?:DOCTYPE|ENTITY)\\b")
    private val SLIDE_NUM_RE = Regex("ppt/slides/slide(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
    private val SHEET_NUM_RE = Regex("xl/worksheets/sheet(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
    private val CELL_COL_RE = Regex("^([A-Z]+)(\\d+)$")

    fun extract(
        input: InputStream,
        format: Format,
        maxCompressedBytes: Long = MAX_COMPRESSED_BYTES,
        maxDecompressedBytes: Long = MAX_DECOMPRESSED_BYTES,
        maxCompressionRatio: Double = MAX_COMPRESSION_RATIO,
        maxEntries: Int = MAX_ENTRIES,
    ): ExtractionResult {
        val entries = readSafeZipEntries(
            input = input,
            format = format,
            maxCompressedBytes = maxCompressedBytes,
            maxDecompressedBytes = maxDecompressedBytes,
            maxCompressionRatio = maxCompressionRatio,
            maxEntries = maxEntries,
        )
        return when (format) {
            Format.DOCX -> extractDocx(entries)
            Format.XLSX -> extractXlsx(entries)
            Format.PPTX -> extractPptx(entries)
            Format.ODT -> extractOdt(entries)
            Format.EPUB -> extractEpub(entries)
        }
    }

    /**
     * Validates a ZIP entry path against directory traversal (`..`), absolute paths (`/`, `\`),
     * NUL bytes, and Windows drive prefixes (`:`).
     */
    fun validateZipEntryPath(rawName: String): String {
        if (rawName.isEmpty() || rawName.indexOf('\u0000') >= 0) {
            throw UnsafeArchiveException("Archive contains an invalid empty or NUL entry path")
        }
        val normalized = rawName.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.contains(':')) {
            throw UnsafeArchiveException("Archive entry uses disallowed absolute path: $rawName")
        }
        val parts = normalized.split('/')
        if (parts.any { it == ".." }) {
            throw UnsafeArchiveException("Archive entry attempts path traversal: $rawName")
        }
        return normalized
    }

    private fun shouldRetainEntry(format: Format, path: String): Boolean {
        val lower = path.lowercase(Locale.ROOT)
        return when (format) {
            Format.DOCX -> lower == "word/document.xml"
            Format.XLSX -> lower == "xl/sharedstrings.xml" ||
                lower == "xl/workbook.xml" ||
                lower == "xl/_rels/workbook.xml.rels" ||
                SHEET_NUM_RE.containsMatchIn(lower)
            Format.PPTX -> SLIDE_NUM_RE.containsMatchIn(lower)
            Format.ODT -> lower == "content.xml"
            Format.EPUB -> lower == "meta-inf/container.xml" ||
                lower.endsWith(".opf") ||
                lower.endsWith(".xhtml") ||
                lower.endsWith(".html") ||
                lower.endsWith(".htm")
        }
    }

    private class BoundedCountingInputStream(
        delegate: InputStream,
        private val maxBytes: Long,
    ) : FilterInputStream(delegate) {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = super.read()
            if (b >= 0) {
                bytesRead++
                if (bytesRead > maxBytes) {
                    throw UnsafeArchiveException("Compressed archive exceeds ${maxBytes / (1024 * 1024)} MiB limit")
                }
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                bytesRead += n.toLong()
                if (bytesRead > maxBytes) {
                    throw UnsafeArchiveException("Compressed archive exceeds ${maxBytes / (1024 * 1024)} MiB limit")
                }
            }
            return n
        }
    }

    private fun readSafeZipEntries(
        input: InputStream,
        format: Format,
        maxCompressedBytes: Long,
        maxDecompressedBytes: Long,
        maxCompressionRatio: Double,
        maxEntries: Int,
    ): Map<String, ByteArray> {
        val bounded = BoundedCountingInputStream(input, maxCompressedBytes)
        val kept = LinkedHashMap<String, ByteArray>()
        var entryCount = 0
        var retainedDecompressed = 0L
        var totalDecompressed = 0L
        val maxTotalScanBytes = maxOf(maxDecompressedBytes, maxCompressedBytes * 2L)
        val buf = ByteArray(8192)

        ZipInputStream(bounded).use { zis ->
            while (true) {
                val compressedBefore = bounded.bytesRead
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > maxEntries) {
                    throw UnsafeArchiveException("Archive exceeds maximum $maxEntries entries")
                }
                val safePath = validateZipEntryPath(entry.name)
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val keep = shouldRetainEntry(format, safePath)
                val baos = if (keep) ByteArrayOutputStream() else null
                var entryDecompressed = 0L

                while (true) {
                    val n = zis.read(buf)
                    if (n <= 0) break
                    entryDecompressed += n.toLong()
                    totalDecompressed += n.toLong()
                    if (keep) {
                        retainedDecompressed += n.toLong()
                        if (retainedDecompressed > maxDecompressedBytes) {
                            throw UnsafeArchiveException(
                                "Decompressed archive content exceeds ${maxDecompressedBytes / (1024 * 1024)} MiB limit",
                            )
                        }
                    } else if (totalDecompressed > maxTotalScanBytes) {
                        throw UnsafeArchiveException(
                            "Decompressed archive content exceeds ${maxTotalScanBytes / (1024 * 1024)} MiB limit",
                        )
                    }
                    val entryCompressedDelta = ((bounded.bytesRead - compressedBefore).coerceAtLeast(0L) + ZIP_PREFETCH_BUFFER_BYTES)
                        .coerceAtLeast(1L)
                    if (entryDecompressed >= RATIO_CHECK_MIN_BYTES) {
                        val entryRatio = entryDecompressed.toDouble() / entryCompressedDelta.toDouble()
                        if (entryRatio > maxCompressionRatio) {
                            throw UnsafeArchiveException(
                                "Suspicious ZIP compression ratio (${String.format(Locale.US, "%.1f", entryRatio)}x > ${maxCompressionRatio.toInt()}x)",
                            )
                        }
                    }
                    if (totalDecompressed >= RATIO_CHECK_MIN_BYTES) {
                        val totalRatio = totalDecompressed.toDouble() / bounded.bytesRead.coerceAtLeast(1L).toDouble()
                        if (totalRatio > maxCompressionRatio) {
                            throw UnsafeArchiveException(
                                "Suspicious archive compression ratio (${String.format(Locale.US, "%.1f", totalRatio)}x > ${maxCompressionRatio.toInt()}x)",
                            )
                        }
                    }
                    baos?.write(buf, 0, n)
                }
                zis.closeEntry()
                if (keep && baos != null) {
                    kept[safePath] = baos.toByteArray()
                }
            }
        }
        return kept
    }

    internal fun detectXmlCharset(xmlBytes: ByteArray): java.nio.charset.Charset {
        if (xmlBytes.size >= 2) {
            val b0 = xmlBytes[0].toInt() and 0xFF
            val b1 = xmlBytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
            if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
        }
        if (xmlBytes.size >= 4) {
            fun isXmlLeadAscii(b: Int): Boolean =
                b == '<'.code || b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code
            val b0 = xmlBytes[0].toInt() and 0xFF
            val b1 = xmlBytes[1].toInt() and 0xFF
            val b2 = xmlBytes[2].toInt() and 0xFF
            val b3 = xmlBytes[3].toInt() and 0xFF
            if (b0 == 0x00 && isXmlLeadAscii(b1) && b2 == 0x00 && (isXmlLeadAscii(b3) || b3 in 0x20..0x7E)) {
                return Charsets.UTF_16BE
            }
            if (isXmlLeadAscii(b0) && b1 == 0x00 && (isXmlLeadAscii(b2) || b2 in 0x20..0x7E) && b3 == 0x00) {
                return Charsets.UTF_16LE
            }
        }
        return Charsets.UTF_8
    }

    private fun decodeXmlBytesForSecurityScan(xmlBytes: ByteArray): String =
        String(xmlBytes, detectXmlCharset(xmlBytes))

    /**
     * Parses XML bytes strictly safely: detects UTF-8 & UTF-16 BOM/encodings before rejecting
     * `<!DOCTYPE` / `<!ENTITY` upfront, attaches a `LexicalHandler.startDTD` blocker, and
     * configures SAX with external entities, DTDs, and XInclude disabled.
     */
    fun parseXmlSafe(xmlBytes: ByteArray, handler: DefaultHandler) {
        val rawStr = decodeXmlBytesForSecurityScan(xmlBytes)
        if (DOCTYPE_OR_ENTITY_RE.containsMatchIn(rawStr)) {
            throw UnsafeArchiveException("XML contains disallowed DOCTYPE or ENTITY declaration (XXE guard)")
        }
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            runCatching { isXIncludeAware = false }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val parser = factory.newSAXParser()
        val xmlReader = parser.xmlReader
        runCatching {
            xmlReader.setProperty(
                "http://xml.org/sax/properties/lexical-handler",
                object : LexicalHandler {
                    override fun startDTD(name: String?, publicId: String?, systemId: String?) {
                        throw UnsafeArchiveException("XML DTD declaration blocked (XXE guard)")
                    }
                    override fun endDTD() = Unit
                    override fun startEntity(name: String?) = Unit
                    override fun endEntity(name: String?) = Unit
                    override fun startCDATA() = Unit
                    override fun endCDATA() = Unit
                    override fun comment(ch: CharArray?, start: Int, length: Int) = Unit
                },
            )
        }
        val guarded = object : DefaultHandler() {
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
                throw UnsafeArchiveException("External XML entity resolution blocked")
            }

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                handler.startElement(uri, localName, qName, attributes)
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                handler.endElement(uri, localName, qName)
            }

            override fun characters(ch: CharArray?, start: Int, length: Int) {
                handler.characters(ch, start, length)
            }
        }
        parser.parse(ByteArrayInputStream(xmlBytes), guarded)
    }

    private fun localTag(localName: String?, qName: String?): String {
        val n = localName?.takeIf { it.isNotEmpty() } ?: qName.orEmpty()
        val colon = n.indexOf(':')
        return if (colon >= 0) n.substring(colon + 1) else n
    }

    private fun findAttrByLocal(attrs: Attributes?, target: String): String? {
        if (attrs == null) return null
        for (i in 0 until attrs.length) {
            val loc = localTag(attrs.getLocalName(i), attrs.getQName(i))
            if (loc.equals(target, ignoreCase = true)) {
                return attrs.getValue(i)
            }
        }
        return null
    }

    private class TableParseFrame(
        val rows: MutableList<List<String>> = ArrayList(),
        var curRow: MutableList<String>? = null,
        var curCell: StringBuilder? = null,
    )

    // ---- DOCX ----

    private fun extractDocx(entries: Map<String, ByteArray>): ExtractionResult {
        val docBytes = entries.entries.firstOrNull { it.key.equals("word/document.xml", ignoreCase = true) }?.value
            ?: throw IOException("DOCX archive is missing word/document.xml")

        val blocks = ArrayList<String>()
        val tableStack = ArrayDeque<TableParseFrame>()
        var curPara: StringBuilder? = null
        var headingLevel = 0
        var isListItem = false
        var inTextRun = false

        parseXmlSafe(
            docBytes,
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    val activeTable = tableStack.lastOrNull()
                    when (localTag(localName, qName)) {
                        "tbl" -> tableStack.addLast(TableParseFrame())
                        "tr" -> if (activeTable != null) activeTable.curRow = ArrayList()
                        "tc" -> if (activeTable != null) activeTable.curCell = StringBuilder()
                        "p" -> {
                            headingLevel = 0
                            isListItem = false
                            if (activeTable == null) curPara = StringBuilder()
                        }
                        "pStyle" -> {
                            val v = findAttrByLocal(attributes, "val").orEmpty()
                            val m = Regex("(?i)Heading([1-6])").find(v)
                            if (m != null) headingLevel = m.groupValues[1].toIntOrNull() ?: 0
                        }
                        "numPr" -> isListItem = true
                        "t" -> inTextRun = true
                        "tab" -> (activeTable?.curCell ?: curPara)?.append('\t')
                        "br" -> (activeTable?.curCell ?: curPara)?.append(if (activeTable != null) " " else "\n")
                    }
                }

                override fun characters(ch: CharArray?, start: Int, length: Int) {
                    if (!inTextRun || ch == null || length <= 0) return
                    val dst = tableStack.lastOrNull()?.curCell ?: curPara
                    dst?.append(ch, start, length)
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    val activeTable = tableStack.lastOrNull()
                    when (localTag(localName, qName)) {
                        "t" -> inTextRun = false
                        "p" -> {
                            if (activeTable != null) {
                                activeTable.curCell?.let { if (it.isNotEmpty() && !it.endsWith(" ")) it.append(' ') }
                            } else {
                                val text = curPara?.toString()?.trim().orEmpty()
                                curPara = null
                                if (text.isNotEmpty()) {
                                    blocks += when {
                                        headingLevel in 1..6 -> "${"#".repeat(headingLevel)} $text"
                                        isListItem -> "- $text"
                                        else -> text
                                    }
                                }
                            }
                        }
                        "tc" -> {
                            if (activeTable != null) {
                                val cellTxt = activeTable.curCell?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                                    .replace("|", "\\|")
                                activeTable.curRow?.add(cellTxt)
                                activeTable.curCell = null
                            }
                        }
                        "tr" -> {
                            if (activeTable != null) {
                                val row = activeTable.curRow
                                activeTable.curRow = null
                                if (!row.isNullOrEmpty() && row.any { it.isNotBlank() }) {
                                    activeTable.rows += row
                                }
                            }
                        }
                        "tbl" -> {
                            val finished = if (tableStack.isNotEmpty()) tableStack.removeLast() else null
                            if (finished != null && finished.rows.isNotEmpty()) {
                                val parentCell = tableStack.lastOrNull()?.curCell
                                if (parentCell != null) {
                                    // Flatten nested table cleanly into its parent cell without corrupting outer rows (#112)
                                    val nestedFlat = finished.rows.joinToString("; ") { r ->
                                        r.filter { it.isNotBlank() }.joinToString(" / ")
                                    }
                                    if (nestedFlat.isNotBlank()) {
                                        if (parentCell.isNotEmpty() && !parentCell.endsWith(" ")) parentCell.append(' ')
                                        parentCell.append(nestedFlat)
                                    }
                                } else {
                                    blocks += formatMarkdownTable(finished.rows)
                                }
                            }
                        }
                    }
                }
            },
        )

        val md = blocks.joinToString("\n\n").trim()
        return ExtractionResult(
            markdown = md,
            formatLabel = Format.DOCX.label,
            sectionCount = blocks.size.coerceAtLeast(1),
            sectionUnit = "sections",
        )
    }

    // ---- XLSX ----

    private fun extractXlsx(entries: Map<String, ByteArray>): ExtractionResult {
        val sharedStrings = ArrayList<String>()
        entries.entries.firstOrNull { it.key.equals("xl/sharedStrings.xml", ignoreCase = true) }?.value?.let { ssBytes ->
            var inSi = false
            var inT = false
            val cur = StringBuilder()
            parseXmlSafe(
                ssBytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        when (localTag(localName, qName)) {
                            "si" -> {
                                inSi = true
                                cur.setLength(0)
                            }
                            "t" -> if (inSi) inT = true
                        }
                    }

                    override fun characters(ch: CharArray?, start: Int, length: Int) {
                        if (inT && ch != null && length > 0) cur.append(ch, start, length)
                    }

                    override fun endElement(uri: String?, localName: String?, qName: String?) {
                        when (localTag(localName, qName)) {
                            "t" -> inT = false
                            "si" -> {
                                sharedStrings += cur.toString()
                                inSi = false
                            }
                        }
                    }
                },
            )
        }

        // Map rId -> normalized worksheet path via xl/_rels/workbook.xml.rels so reordered/deleted sheets stay labeled accurately (#112)
        val relTargets = LinkedHashMap<String, String>()
        entries.entries.firstOrNull { it.key.equals("xl/_rels/workbook.xml.rels", ignoreCase = true) }?.value?.let { relBytes ->
            parseXmlSafe(
                relBytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        if (localTag(localName, qName) == "Relationship") {
                            val id = findAttrByLocal(attributes, "Id")?.trim().orEmpty()
                            val target = findAttrByLocal(attributes, "Target")?.trim().orEmpty()
                            if (id.isNotEmpty() && target.isNotEmpty()) {
                                val resolved = resolveRelativeZipPath("xl", target)
                                if (resolved != null) relTargets[id] = resolved
                            }
                        }
                    }
                },
            )
        }

        val workbookSheetDefs = ArrayList<Pair<String, String?>>() // (sheetName, resolvedPath?)
        entries.entries.firstOrNull { it.key.equals("xl/workbook.xml", ignoreCase = true) }?.value?.let { wbBytes ->
            parseXmlSafe(
                wbBytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        if (localTag(localName, qName) == "sheet") {
                            val name = findAttrByLocal(attributes, "name")?.trim().orEmpty()
                            val rId = findAttrByLocal(attributes, "id")?.trim().orEmpty()
                            if (name.isNotEmpty()) {
                                workbookSheetDefs += name to relTargets[rId]
                            }
                        }
                    }
                },
            )
        }

        val sheetsByLowerPath = LinkedHashMap<String, Triple<Int, String, ByteArray>>()
        val numericSheets = entries.entries
            .mapNotNull { (k, v) ->
                val m = SHEET_NUM_RE.find(k) ?: return@mapNotNull null
                val num = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                Triple(num, k, v).also { sheetsByLowerPath[k.lowercase(Locale.ROOT)] = it }
            }
            .sortedBy { it.first }

        if (numericSheets.isEmpty()) {
            throw IOException("XLSX archive contains no worksheets")
        }

        val orderedSheets = ArrayList<Triple<String, Int, ByteArray>>()
        val usedPaths = HashSet<String>()
        if (workbookSheetDefs.any { it.second != null }) {
            for ((name, targetPath) in workbookSheetDefs) {
                val key = targetPath?.lowercase(Locale.ROOT) ?: continue
                val found = sheetsByLowerPath[key] ?: continue
                if (usedPaths.add(key)) {
                    orderedSheets += Triple(name, found.first, found.third)
                }
            }
        }
        // Fallback / append any remaining worksheets in numeric order
        numericSheets.forEachIndexed { idx, (sheetNum, path, bytes) ->
            if (usedPaths.add(path.lowercase(Locale.ROOT))) {
                val label = workbookSheetDefs.getOrNull(idx)?.first ?: "Sheet $sheetNum"
                orderedSheets += Triple(label, sheetNum, bytes)
            }
        }

        val sections = ArrayList<String>()
        var anyTruncated = false

        orderedSheets.forEach { (label, _, sheetBytes) ->
            val rows = ArrayList<List<String>>()
            var curRowCells: MutableMap<Int, String>? = null
            var curColIdx = 0
            var curCellType = ""
            var inVal = false
            var inInlineT = false
            val valBuf = StringBuilder()

            parseXmlSafe(
                sheetBytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        when (localTag(localName, qName)) {
                            "row" -> {
                                if (rows.size < MAX_XLSX_ROWS_PER_SHEET) {
                                    curRowCells = LinkedHashMap()
                                    curColIdx = 0
                                } else {
                                    anyTruncated = true
                                    curRowCells = null
                                }
                            }
                            "c" -> {
                                if (curRowCells != null) {
                                    val ref = findAttrByLocal(attributes, "r").orEmpty()
                                    curColIdx = parseExcelColumnIndex(ref, curColIdx)
                                    curCellType = findAttrByLocal(attributes, "t").orEmpty()
                                    valBuf.setLength(0)
                                }
                            }
                            "v" -> if (curRowCells != null) inVal = true
                            "t" -> if (curRowCells != null && curCellType == "inlineStr") inInlineT = true
                        }
                    }

                    override fun characters(ch: CharArray?, start: Int, length: Int) {
                        if ((inVal || inInlineT) && ch != null && length > 0) {
                            valBuf.append(ch, start, length)
                        }
                    }

                    override fun endElement(uri: String?, localName: String?, qName: String?) {
                        when (localTag(localName, qName)) {
                            "v" -> inVal = false
                            "t" -> inInlineT = false
                            "c" -> {
                                val map = curRowCells ?: return
                                val raw = valBuf.toString().trim()
                                val decoded = when (curCellType) {
                                    "s" -> raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) }.orEmpty()
                                    "b" -> if (raw == "1") "TRUE" else "FALSE"
                                    else -> raw
                                }.replace(Regex("\\s+"), " ").trim().replace("|", "\\|")
                                if (decoded.isNotEmpty()) {
                                    if (curColIdx in 0..63) {
                                        map[curColIdx] = decoded
                                    } else {
                                        anyTruncated = true
                                    }
                                }
                                curColIdx++
                            }
                            "row" -> {
                                val map = curRowCells ?: return
                                curRowCells = null
                                if (map.isNotEmpty()) {
                                    val maxCol = map.keys.max().coerceAtMost(63)
                                    rows += (0..maxCol).map { map[it].orEmpty() }
                                }
                            }
                        }
                    }
                },
            )

            if (rows.isNotEmpty()) {
                val note = if (rows.size >= MAX_XLSX_ROWS_PER_SHEET) "\n_(Showing first $MAX_XLSX_ROWS_PER_SHEET rows)_" else ""
                sections += "## Sheet: $label\n\n${formatMarkdownTable(rows, maxCols = 64)}$note"
            }
        }

        return ExtractionResult(
            markdown = sections.joinToString("\n\n").trim(),
            formatLabel = Format.XLSX.label,
            sectionCount = orderedSheets.size,
            sectionUnit = if (orderedSheets.size == 1) "sheet" else "sheets",
            truncated = anyTruncated,
        )
    }

    private fun parseExcelColumnIndex(cellRef: String, fallback: Int): Int {
        val m = CELL_COL_RE.find(cellRef) ?: return fallback
        var col = 0
        for (ch in m.groupValues[1]) {
            col = col * 26 + (ch - 'A' + 1)
        }
        return (col - 1).coerceAtLeast(0)
    }

    // ---- PPTX ----

    private fun extractPptx(entries: Map<String, ByteArray>): ExtractionResult {
        val slides = entries.entries
            .mapNotNull { (k, v) ->
                val m = SLIDE_NUM_RE.find(k) ?: return@mapNotNull null
                val num = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                Pair(num, v)
            }
            .sortedBy { it.first }

        if (slides.isEmpty()) {
            throw IOException("PPTX archive contains no slides")
        }

        val out = ArrayList<String>(slides.size)
        for ((slideNum, slideBytes) in slides) {
            val paras = ArrayList<String>()
            var curPara: StringBuilder? = null
            var inAT = false

            parseXmlSafe(
                slideBytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        when (localTag(localName, qName)) {
                            "p" -> curPara = StringBuilder()
                            "t" -> inAT = true
                            "br" -> curPara?.append('\n')
                        }
                    }

                    override fun characters(ch: CharArray?, start: Int, length: Int) {
                        if (inAT && ch != null && length > 0) curPara?.append(ch, start, length)
                    }

                    override fun endElement(uri: String?, localName: String?, qName: String?) {
                        when (localTag(localName, qName)) {
                            "t" -> inAT = false
                            "p" -> {
                                val txt = curPara?.toString()?.trim().orEmpty()
                                curPara = null
                                if (txt.isNotEmpty()) paras += txt
                            }
                        }
                    }
                },
            )
            if (paras.isNotEmpty()) {
                out += "## Slide $slideNum\n\n${paras.joinToString("\n\n")}"
            }
        }

        return ExtractionResult(
            markdown = out.joinToString("\n\n").trim(),
            formatLabel = Format.PPTX.label,
            sectionCount = slides.size,
            sectionUnit = if (slides.size == 1) "slide" else "slides",
        )
    }

    // ---- ODT ----

    private fun extractOdt(entries: Map<String, ByteArray>): ExtractionResult {
        val contentBytes = entries.entries.firstOrNull { it.key.equals("content.xml", ignoreCase = true) }?.value
            ?: throw IOException("ODT archive is missing content.xml")

        val blocks = ArrayList<String>()
        var inTable = false
        val tableRows = ArrayList<List<String>>()
        var curRow: MutableList<String>? = null
        var curCell: StringBuilder? = null
        var curBlock: StringBuilder? = null
        var curHeadingLevel = 0
        var listDepth = 0

        parseXmlSafe(
            contentBytes,
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    when (localTag(localName, qName)) {
                        "table" -> {
                            inTable = true
                            tableRows.clear()
                        }
                        "table-row" -> if (inTable) curRow = ArrayList()
                        "table-cell" -> if (inTable) curCell = StringBuilder()
                        "list" -> listDepth++
                        "h" -> {
                            curHeadingLevel = findAttrByLocal(attributes, "outline-level")?.toIntOrNull()?.coerceIn(1, 6) ?: 2
                            if (!inTable) curBlock = StringBuilder()
                        }
                        "p" -> {
                            curHeadingLevel = 0
                            if (!inTable) curBlock = StringBuilder()
                        }
                        "s" -> (if (inTable) curCell else curBlock)?.append(' ')
                        "tab" -> (if (inTable) curCell else curBlock)?.append('\t')
                        "line-break" -> (if (inTable) curCell else curBlock)?.append(if (inTable) " " else "\n")
                    }
                }

                override fun characters(ch: CharArray?, start: Int, length: Int) {
                    if (ch == null || length <= 0) return
                    val dst = if (inTable) curCell else curBlock
                    dst?.append(ch, start, length)
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    when (localTag(localName, qName)) {
                        "list" -> listDepth = (listDepth - 1).coerceAtLeast(0)
                        "h", "p" -> {
                            if (inTable) {
                                curCell?.let { if (it.isNotEmpty() && !it.endsWith(" ")) it.append(' ') }
                            } else {
                                val text = curBlock?.toString()?.trim().orEmpty()
                                curBlock = null
                                if (text.isNotEmpty()) {
                                    blocks += when {
                                        curHeadingLevel in 1..6 -> "${"#".repeat(curHeadingLevel)} $text"
                                        listDepth > 0 -> "- $text"
                                        else -> text
                                    }
                                }
                            }
                        }
                        "table-cell" -> {
                            if (inTable) {
                                val txt = curCell?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                                    .replace("|", "\\|")
                                curRow?.add(txt)
                                curCell = null
                            }
                        }
                        "table-row" -> {
                            if (inTable) {
                                val row = curRow
                                curRow = null
                                if (!row.isNullOrEmpty() && row.any { it.isNotBlank() }) tableRows += row
                            }
                        }
                        "table" -> {
                            inTable = false
                            if (tableRows.isNotEmpty()) {
                                blocks += formatMarkdownTable(tableRows)
                                tableRows.clear()
                            }
                        }
                    }
                }
            },
        )

        return ExtractionResult(
            markdown = blocks.joinToString("\n\n").trim(),
            formatLabel = Format.ODT.label,
            sectionCount = blocks.size.coerceAtLeast(1),
            sectionUnit = "sections",
        )
    }

    // ---- EPUB ----

    private fun percentDecodeUriPath(raw: String): String {
        val stripped = raw.substringBefore('#').substringBefore('?').trim()
        if (stripped.isEmpty()) return ""
        return runCatching {
            URLDecoder.decode(stripped.replace("+", "%2B"), Charsets.UTF_8.name())
        }.getOrDefault(stripped)
    }

    private fun resolveRelativeZipPath(baseDir: String, rawHref: String): String? {
        val decoded = percentDecodeUriPath(rawHref).replace('\\', '/')
        if (decoded.isEmpty() || decoded.contains('\u0000') || decoded.contains(':')) return null
        val combined = if (decoded.startsWith("/")) {
            decoded.trimStart('/')
        } else if (baseDir.isEmpty()) {
            decoded
        } else {
            "$baseDir/$decoded"
        }
        val stack = ArrayDeque<String>()
        for (seg in combined.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> {
                    if (stack.isEmpty()) return null // Escapes archive root!
                    stack.removeLast()
                }
                else -> stack.addLast(seg)
            }
        }
        val normalized = stack.joinToString("/")
        if (normalized.isEmpty()) return null
        return runCatching { validateZipEntryPath(normalized) }.getOrNull()
    }

    private fun extractEpub(entries: Map<String, ByteArray>): ExtractionResult {
        var opfPath: String? = null
        entries.entries.firstOrNull { it.key.equals("META-INF/container.xml", ignoreCase = true) }?.value?.let { containerBytes ->
            parseXmlSafe(
                containerBytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        if (localTag(localName, qName) == "rootfile" && opfPath == null) {
                            val fullPath = findAttrByLocal(attributes, "full-path")?.trim()
                            if (!fullPath.isNullOrEmpty()) {
                                opfPath = resolveRelativeZipPath("", fullPath)
                                    ?: validateZipEntryPath(percentDecodeUriPath(fullPath))
                            }
                        }
                    }
                },
            )
        }
        val resolvedOpfPath = opfPath
            ?: entries.keys.firstOrNull { it.lowercase(Locale.ROOT).endsWith(".opf") }
            ?: throw IOException("EPUB archive is missing package .opf manifest")

        val opfBytes = entries.entries.firstOrNull { it.key.equals(resolvedOpfPath, ignoreCase = true) }?.value
            ?: throw IOException("EPUB .opf file not found: $resolvedOpfPath")

        val opfDir = resolvedOpfPath.substringBeforeLast('/', "")
        val manifest = LinkedHashMap<String, String>()
        val spineIds = ArrayList<String>()

        parseXmlSafe(
            opfBytes,
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    when (localTag(localName, qName)) {
                        "item" -> {
                            val id = findAttrByLocal(attributes, "id").orEmpty()
                            val href = findAttrByLocal(attributes, "href").orEmpty()
                            if (id.isNotEmpty() && href.isNotEmpty()) {
                                manifest[id] = href
                            }
                        }
                        "itemref" -> {
                            val idref = findAttrByLocal(attributes, "idref").orEmpty()
                            if (idref.isNotEmpty()) spineIds += idref
                        }
                    }
                }
            },
        )

        val orderedChapterPaths = ArrayList<String>()
        for (idref in spineIds) {
            val href = manifest[idref] ?: continue
            val safe = resolveRelativeZipPath(opfDir, href) ?: continue
            orderedChapterPaths += safe
        }

        val chapters = ArrayList<String>()
        fun appendChaptersFromPaths(paths: List<String>) {
            for (chapPath in paths) {
                val rawBytes = entries.entries.firstOrNull { it.key.equals(chapPath, ignoreCase = true) }?.value ?: continue
                val md = HtmlToMarkdown.convert(rawBytes.toString(Charsets.UTF_8))
                if (md.isNotBlank()) {
                    chapters += md
                }
            }
        }

        appendChaptersFromPaths(orderedChapterPaths)
        // Fallback if spine was empty OR no spine paths resolved to readable entries (#97)
        if (chapters.isEmpty()) {
            val fallbackPaths = entries.keys
                .filter { k ->
                    val l = k.lowercase(Locale.ROOT)
                    l.endsWith(".xhtml") || l.endsWith(".html") || l.endsWith(".htm")
                }
                .sorted()
            appendChaptersFromPaths(fallbackPaths)
        }

        return ExtractionResult(
            markdown = chapters.joinToString("\n\n---\n\n").trim(),
            formatLabel = Format.EPUB.label,
            sectionCount = chapters.size.coerceAtLeast(1),
            sectionUnit = if (chapters.size == 1) "chapter" else "chapters",
        )
    }

    private fun formatMarkdownTable(rows: List<List<String>>, maxCols: Int = 32): String {
        if (rows.isEmpty()) return ""
        val colCount = rows.maxOf { it.size }.coerceIn(1, maxCols.coerceAtLeast(1))
        val sb = StringBuilder()
        fun pad(r: List<String>): String = (0 until colCount).joinToString(" | ", "| ", " |") { i ->
            r.getOrElse(i) { "" }
        }
        sb.appendLine(pad(rows[0]))
        sb.appendLine((0 until colCount).joinToString(" | ", "| ", " |") { "---" })
        for (i in 1 until rows.size) {
            sb.appendLine(pad(rows[i]))
        }
        return sb.toString().trimEnd()
    }
}
