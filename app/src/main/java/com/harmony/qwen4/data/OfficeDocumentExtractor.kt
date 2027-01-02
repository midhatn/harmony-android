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
import java.io.PushbackInputStream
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
    const val MAX_XML_DEPTH: Int = 256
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
    private val DOCX_HEADER_RE = Regex("^word/header(\\d*)\\.xml$", RegexOption.IGNORE_CASE)
    private val DOCX_FOOTER_RE = Regex("^word/footer(\\d*)\\.xml$", RegexOption.IGNORE_CASE)
    private val SLIDE_NUM_RE = Regex("^ppt/slides/slide(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
    private val SLIDE_XML_RE = Regex("^ppt/slides/[^/]+\\.xml$", RegexOption.IGNORE_CASE)
    private val SLIDE_RELS_RE = Regex("^ppt/slides/_rels/[^/]+\\.xml\\.rels$", RegexOption.IGNORE_CASE)
    private val NOTES_SLIDE_RE = Regex("^ppt/notesslides/[^/]+\\.xml$", RegexOption.IGNORE_CASE)
    private val SHEET_NUM_RE = Regex("^xl/worksheets/sheet(\\d+)\\.xml$", RegexOption.IGNORE_CASE)
    private val SHEET_XML_RE = Regex("^xl/worksheets/[^/]+\\.xml$", RegexOption.IGNORE_CASE)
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
            Format.DOCX -> lower == "word/document.xml" ||
                lower == "word/footnotes.xml" ||
                lower == "word/endnotes.xml" ||
                DOCX_HEADER_RE.matches(lower) ||
                DOCX_FOOTER_RE.matches(lower)
            Format.XLSX -> lower == "xl/sharedstrings.xml" ||
                lower == "xl/workbook.xml" ||
                lower == "xl/_rels/workbook.xml.rels" ||
                SHEET_XML_RE.matches(lower)
            Format.PPTX -> lower == "ppt/presentation.xml" ||
                lower == "ppt/_rels/presentation.xml.rels" ||
                SLIDE_XML_RE.matches(lower) ||
                SLIDE_RELS_RE.matches(lower) ||
                NOTES_SLIDE_RE.matches(lower)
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
        val pushback = PushbackInputStream(bounded, 4)
        val magic = ByteArray(4)
        var magicRead = 0
        while (magicRead < 4) {
            val n = pushback.read(magic, magicRead, 4 - magicRead)
            if (n <= 0) break
            magicRead += n
        }
        val isOle2 = magicRead == 4 &&
            (magic[0].toInt() and 0xFF) == 0xD0 &&
            (magic[1].toInt() and 0xFF) == 0xCF &&
            (magic[2].toInt() and 0xFF) == 0x11 &&
            (magic[3].toInt() and 0xFF) == 0xE0
        if (isOle2) {
            throw IOException("This ${format.label} file is password-protected or uses legacy binary format and cannot be opened.")
        }
        val isZipMagic = magicRead == 4 &&
            (magic[0].toInt() and 0xFF) == 0x50 &&
            (magic[1].toInt() and 0xFF) == 0x4B &&
            (magic[2].toInt() and 0xFF) == 0x03 &&
            (magic[3].toInt() and 0xFF) == 0x04
        if (!isZipMagic) {
            throw UnsafeArchiveException("Invalid or non-ZIP ${format.label} archive (missing ZIP PK header)")
        }
        pushback.unread(magic, 0, magicRead)

        val kept = LinkedHashMap<String, ByteArray>()
        var entryCount = 0
        var retainedDecompressed = 0L
        var totalDecompressed = 0L
        val maxTotalScanBytes = maxOf(maxDecompressedBytes, maxCompressedBytes * 2L)
        val buf = ByteArray(8192)

        ZipInputStream(pushback).use { zis ->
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

    private enum class DetectedXmlEncoding { UTF8, UTF16_LE, UTF16_BE, UTF32_LE, UTF32_BE }

    private fun detectXmlEncoding(xmlBytes: ByteArray): DetectedXmlEncoding {
        fun isXmlLeadAscii(b: Int): Boolean =
            b == '<'.code || b == ' '.code || b == '\t'.code || b == '\r'.code || b == '\n'.code

        // Check 4-byte UTF-32 BOMs & BOM-less patterns FIRST (FF FE 00 00 shares prefix with UTF-16LE BOM!)
        if (xmlBytes.size >= 4) {
            val b0 = xmlBytes[0].toInt() and 0xFF
            val b1 = xmlBytes[1].toInt() and 0xFF
            val b2 = xmlBytes[2].toInt() and 0xFF
            val b3 = xmlBytes[3].toInt() and 0xFF
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF) return DetectedXmlEncoding.UTF32_BE
            if (b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00) return DetectedXmlEncoding.UTF32_LE
            if (b0 == 0x00 && b1 == 0x00 && b2 == 0x00 && isXmlLeadAscii(b3)) return DetectedXmlEncoding.UTF32_BE
            if (isXmlLeadAscii(b0) && b1 == 0x00 && b2 == 0x00 && b3 == 0x00) return DetectedXmlEncoding.UTF32_LE
        }
        if (xmlBytes.size >= 2) {
            val b0 = xmlBytes[0].toInt() and 0xFF
            val b1 = xmlBytes[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return DetectedXmlEncoding.UTF16_LE
            if (b0 == 0xFE && b1 == 0xFF) return DetectedXmlEncoding.UTF16_BE
        }
        if (xmlBytes.size >= 4) {
            val b0 = xmlBytes[0].toInt() and 0xFF
            val b1 = xmlBytes[1].toInt() and 0xFF
            val b2 = xmlBytes[2].toInt() and 0xFF
            val b3 = xmlBytes[3].toInt() and 0xFF
            if (b0 == 0x00 && isXmlLeadAscii(b1) && b2 == 0x00 && (isXmlLeadAscii(b3) || b3 in 0x20..0x7E)) {
                return DetectedXmlEncoding.UTF16_BE
            }
            if (isXmlLeadAscii(b0) && b1 == 0x00 && (isXmlLeadAscii(b2) || b2 in 0x20..0x7E) && b3 == 0x00) {
                return DetectedXmlEncoding.UTF16_LE
            }
        }
        return DetectedXmlEncoding.UTF8
    }

    private fun decodeUtf32Portable(bytes: ByteArray, bigEndian: Boolean): String {
        val sb = StringBuilder(bytes.size / 4)
        var i = 0
        if (bytes.size >= 4) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            val b2 = bytes[2].toInt() and 0xFF
            val b3 = bytes[3].toInt() and 0xFF
            if ((bigEndian && b0 == 0x00 && b1 == 0x00 && b2 == 0xFE && b3 == 0xFF) ||
                (!bigEndian && b0 == 0xFF && b1 == 0xFE && b2 == 0x00 && b3 == 0x00)
            ) {
                i = 4
            }
        }
        while (i + 3 < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val b1 = bytes[i + 1].toInt() and 0xFF
            val b2 = bytes[i + 2].toInt() and 0xFF
            val b3 = bytes[i + 3].toInt() and 0xFF
            val cp = if (bigEndian) {
                (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
            } else {
                (b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0
            }
            if (cp in 0..0x10FFFF && cp !in 0xD800..0xDFFF) {
                sb.appendCodePoint(cp)
            } else {
                sb.append('\uFFFD')
            }
            i += 4
        }
        return sb.toString()
    }

    internal fun detectXmlCharset(xmlBytes: ByteArray): java.nio.charset.Charset = when (detectXmlEncoding(xmlBytes)) {
        DetectedXmlEncoding.UTF32_BE -> runCatching { java.nio.charset.Charset.forName("UTF-32BE") }.getOrDefault(Charsets.UTF_8)
        DetectedXmlEncoding.UTF32_LE -> runCatching { java.nio.charset.Charset.forName("UTF-32LE") }.getOrDefault(Charsets.UTF_8)
        DetectedXmlEncoding.UTF16_BE -> Charsets.UTF_16BE
        DetectedXmlEncoding.UTF16_LE -> Charsets.UTF_16LE
        DetectedXmlEncoding.UTF8 -> Charsets.UTF_8
    }

    private fun decodeXmlBytesForSecurityScan(xmlBytes: ByteArray): String = when (detectXmlEncoding(xmlBytes)) {
        DetectedXmlEncoding.UTF32_BE -> decodeUtf32Portable(xmlBytes, bigEndian = true)
        DetectedXmlEncoding.UTF32_LE -> decodeUtf32Portable(xmlBytes, bigEndian = false)
        DetectedXmlEncoding.UTF16_BE -> String(xmlBytes, Charsets.UTF_16BE)
        DetectedXmlEncoding.UTF16_LE -> String(xmlBytes, Charsets.UTF_16LE)
        DetectedXmlEncoding.UTF8 -> String(xmlBytes, Charsets.UTF_8)
    }

    /**
     * Parses XML bytes strictly safely: detects UTF-8, UTF-16, and UTF-32 BOM/encodings before
     * rejecting `<!DOCTYPE` / `<!ENTITY` upfront, enforces [MAX_XML_DEPTH] nesting cap, attaches
     * a `LexicalHandler.startDTD` blocker, and disables external XML entities, DTDs, and XInclude.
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
            private var depth = 0

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
                throw UnsafeArchiveException("External XML entity resolution blocked")
            }

            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                depth++
                if (depth > MAX_XML_DEPTH) {
                    throw UnsafeArchiveException("XML nesting depth exceeds maximum $MAX_XML_DEPTH levels")
                }
                handler.startElement(uri, localName, qName, attributes)
            }

            override fun endElement(uri: String?, localName: String?, qName: String?) {
                depth = (depth - 1).coerceAtLeast(0)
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

    private fun findRelIdAttr(attrs: Attributes?): String? {
        if (attrs == null) return null
        // Match OOXML relationships namespace (r:id) explicitly before falling back to local "id",
        // since elements like <p:sldId id="256" r:id="rId2"/> carry BOTH id and r:id attributes!
        for (i in 0 until attrs.length) {
            val uri = attrs.getURI(i).orEmpty()
            val qName = attrs.getQName(i).orEmpty()
            val loc = localTag(attrs.getLocalName(i), qName)
            if (loc.equals("id", ignoreCase = true) &&
                (uri.contains("relationships", ignoreCase = true) || qName.equals("r:id", ignoreCase = true))
            ) {
                return attrs.getValue(i)
            }
        }
        return findAttrByLocal(attrs, "id")
    }

    private class TableParseFrame(
        val rows: MutableList<List<String>> = ArrayList(),
        var curRow: MutableList<String>? = null,
        var curCell: StringBuilder? = null,
    )

    private class ParaParseFrame(
        val text: StringBuilder = StringBuilder(),
        var headingLevel: Int = 0,
        var isListItem: Boolean = false,
        val nestedBlocks: MutableList<String> = ArrayList(),
    )

    // ---- DOCX ----

    private fun extractDocxXmlBlocks(
        xmlBytes: ByteArray,
        skipSeparatorNotes: Boolean = false,
    ): List<String> {
        val blocks = ArrayList<String>()
        val tableStack = ArrayDeque<TableParseFrame>()
        val paraStack = ArrayDeque<ParaParseFrame>()
        var textRunDepth = 0
        var skipDepth = 0

        parseXmlSafe(
            xmlBytes,
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    val tag = localTag(localName, qName)
                    if (skipDepth > 0) {
                        skipDepth++
                        return
                    }
                    // Skip AlternateContent mc:Fallback branches so text boxes / shapes are never duplicated
                    if (tag == "Fallback" && (
                            uri.equals("http://schemas.openxmlformats.org/markup-compatibility/2006", ignoreCase = true) ||
                                qName.orEmpty().endsWith(":Fallback", ignoreCase = true)
                            )
                    ) {
                        skipDepth = 1
                        return
                    }
                    if (skipSeparatorNotes && (tag == "footnote" || tag == "endnote")) {
                        val noteType = findAttrByLocal(attributes, "type").orEmpty().lowercase(Locale.ROOT)
                        if (noteType == "separator" || noteType == "continuationseparator" || noteType == "continuationnotice") {
                            skipDepth = 1
                            return
                        }
                    }
                    val activeTable = tableStack.lastOrNull()
                    when (tag) {
                        "tbl" -> tableStack.addLast(TableParseFrame())
                        "tr" -> if (activeTable != null) activeTable.curRow = ArrayList()
                        "tc" -> if (activeTable != null) activeTable.curCell = StringBuilder()
                        "p" -> {
                            if (activeTable == null) {
                                paraStack.addLast(ParaParseFrame())
                            }
                        }
                        "pStyle" -> {
                            val activePara = paraStack.lastOrNull()
                            if (activeTable == null && activePara != null) {
                                val v = findAttrByLocal(attributes, "val").orEmpty()
                                if (v.equals("Title", ignoreCase = true)) {
                                    activePara.headingLevel = 1
                                } else {
                                    val m = Regex("(?i)Heading([1-6])").find(v)
                                    if (m != null) activePara.headingLevel = m.groupValues[1].toIntOrNull() ?: 0
                                }
                            }
                        }
                        "numPr" -> if (activeTable == null) paraStack.lastOrNull()?.isListItem = true
                        "t" -> textRunDepth++
                        "tab" -> (activeTable?.curCell ?: paraStack.lastOrNull()?.text)?.append('\t')
                        "br", "cr" -> (activeTable?.curCell ?: paraStack.lastOrNull()?.text)?.append(if (activeTable != null) " " else "\n")
                    }
                }

                override fun characters(ch: CharArray?, start: Int, length: Int) {
                    if (skipDepth > 0 || textRunDepth <= 0 || ch == null || length <= 0) return
                    val dst = tableStack.lastOrNull()?.curCell ?: paraStack.lastOrNull()?.text
                    dst?.append(ch, start, length)
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    if (skipDepth > 0) {
                        skipDepth--
                        return
                    }
                    val activeTable = tableStack.lastOrNull()
                    when (localTag(localName, qName)) {
                        "t" -> textRunDepth = (textRunDepth - 1).coerceAtLeast(0)
                        "p" -> {
                            if (activeTable != null) {
                                activeTable.curCell?.let { if (it.isNotEmpty() && !it.endsWith(" ")) it.append(' ') }
                            } else {
                                val finished = if (paraStack.isNotEmpty()) paraStack.removeLast() else null
                                if (finished != null) {
                                    val text = finished.text.toString().trim()
                                    val formatted = if (text.isNotEmpty()) {
                                        when {
                                            finished.headingLevel in 1..6 -> "${"#".repeat(finished.headingLevel)} $text"
                                            finished.isListItem -> "- $text"
                                            else -> text
                                        }
                                    } else {
                                        null
                                    }
                                    val parentPara = paraStack.lastOrNull()
                                    if (parentPara != null) {
                                        if (formatted != null) parentPara.nestedBlocks += formatted
                                        parentPara.nestedBlocks += finished.nestedBlocks
                                    } else {
                                        if (formatted != null) blocks += formatted
                                        blocks += finished.nestedBlocks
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
                                    val mdTable = formatMarkdownTable(finished.rows)
                                    val parentPara = paraStack.lastOrNull()
                                    if (parentPara != null) {
                                        parentPara.nestedBlocks += mdTable
                                    } else {
                                        blocks += mdTable
                                    }
                                }
                            }
                        }
                    }
                }
            },
        )
        return blocks
    }

    private fun extractDocx(entries: Map<String, ByteArray>): ExtractionResult {
        val docBytes = entries.entries.firstOrNull { it.key.equals("word/document.xml", ignoreCase = true) }?.value
            ?: throw IOException("DOCX archive is missing word/document.xml")

        val allBlocks = ArrayList<String>()

        // 1. Headers (sorted numerically, deduplicated)
        val headerBlocks = entries.entries
            .mapNotNull { (k, v) ->
                val m = DOCX_HEADER_RE.matchEntire(k) ?: return@mapNotNull null
                Pair(m.groupValues[1].toIntOrNull() ?: 0, v)
            }
            .sortedBy { it.first }
            .flatMap { extractDocxXmlBlocks(it.second) }
            .distinct()
        if (headerBlocks.isNotEmpty()) {
            allBlocks += "[Header]\n${headerBlocks.joinToString("\n")}"
        }

        // 2. Main document body
        val bodyBlocks = extractDocxXmlBlocks(docBytes)
        allBlocks += bodyBlocks

        // 3. Footnotes & endnotes (skipping Word separator boilerplate)
        val noteBlocks = ArrayList<String>()
        entries.entries.firstOrNull { it.key.equals("word/footnotes.xml", ignoreCase = true) }?.value?.let { fnBytes ->
            noteBlocks += extractDocxXmlBlocks(fnBytes, skipSeparatorNotes = true)
        }
        entries.entries.firstOrNull { it.key.equals("word/endnotes.xml", ignoreCase = true) }?.value?.let { enBytes ->
            noteBlocks += extractDocxXmlBlocks(enBytes, skipSeparatorNotes = true)
        }
        if (noteBlocks.isNotEmpty()) {
            allBlocks += "### Footnotes\n${noteBlocks.joinToString("\n")}"
        }

        // 4. Footers (sorted numerically, deduplicated)
        val footerBlocks = entries.entries
            .mapNotNull { (k, v) ->
                val m = DOCX_FOOTER_RE.matchEntire(k) ?: return@mapNotNull null
                Pair(m.groupValues[1].toIntOrNull() ?: 0, v)
            }
            .sortedBy { it.first }
            .flatMap { extractDocxXmlBlocks(it.second) }
            .distinct()
        if (footerBlocks.isNotEmpty()) {
            allBlocks += "[Footer]\n${footerBlocks.joinToString("\n")}"
        }

        val md = allBlocks.joinToString("\n\n").trim()
        return ExtractionResult(
            markdown = md,
            formatLabel = Format.DOCX.label,
            sectionCount = allBlocks.size.coerceAtLeast(1),
            sectionUnit = "sections",
        )
    }

    // ---- XLSX ----

    private fun extractXlsx(entries: Map<String, ByteArray>): ExtractionResult {
        val sharedStrings = ArrayList<String>()
        entries.entries.firstOrNull { it.key.equals("xl/sharedStrings.xml", ignoreCase = true) }?.value?.let { ssBytes ->
            var inSi = false
            var inT = false
            var rPhDepth = 0
            val cur = StringBuilder()
            parseXmlSafe(
                ssBytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        when (localTag(localName, qName)) {
                            "si" -> {
                                inSi = true
                                rPhDepth = 0
                                cur.setLength(0)
                            }
                            "rPh" -> if (inSi) rPhDepth++
                            "t" -> if (inSi && rPhDepth == 0) inT = true
                        }
                    }

                    override fun characters(ch: CharArray?, start: Int, length: Int) {
                        if (inT && rPhDepth == 0 && ch != null && length > 0) cur.append(ch, start, length)
                    }

                    override fun endElement(uri: String?, localName: String?, qName: String?) {
                        when (localTag(localName, qName)) {
                            "t" -> inT = false
                            "rPh" -> if (rPhDepth > 0) rPhDepth--
                            "si" -> {
                                sharedStrings += cur.toString()
                                inSi = false
                                rPhDepth = 0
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
                            val rId = findRelIdAttr(attributes)?.trim().orEmpty()
                            if (name.isNotEmpty()) {
                                workbookSheetDefs += name to relTargets[rId]
                            }
                        }
                    }
                },
            )
        }

        val entriesByLower = entries.entries.associateBy { it.key.lowercase(Locale.ROOT) }
        val numericSheets = entries.entries
            .mapNotNull { (k, v) ->
                val m = SHEET_NUM_RE.matchEntire(k) ?: return@mapNotNull null
                val num = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                Triple(num, k, v)
            }
            .sortedBy { it.first }

        val orderedSheets = ArrayList<Triple<String, Int, ByteArray>>()
        val usedPaths = HashSet<String>()
        if (workbookSheetDefs.any { it.second != null }) {
            for ((name, targetPath) in workbookSheetDefs) {
                val key = targetPath?.lowercase(Locale.ROOT) ?: continue
                val found = entriesByLower[key] ?: continue
                if (usedPaths.add(key)) {
                    val sheetNum = SHEET_NUM_RE.matchEntire(found.key)?.groupValues?.get(1)?.toIntOrNull()
                        ?: (orderedSheets.size + 1)
                    orderedSheets += Triple(name, sheetNum, found.value)
                }
            }
        }
        // Fallback / append any remaining numeric worksheets in numeric order
        numericSheets.forEachIndexed { idx, (sheetNum, path, bytes) ->
            if (usedPaths.add(path.lowercase(Locale.ROOT))) {
                val label = workbookSheetDefs.getOrNull(idx)?.first ?: "Sheet $sheetNum"
                orderedSheets += Triple(label, sheetNum, bytes)
            }
        }
        if (orderedSheets.isEmpty()) {
            throw IOException("XLSX archive contains no worksheets")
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
            var inFormula = false
            val valBuf = StringBuilder()
            val formulaBuf = StringBuilder()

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
                                    formulaBuf.setLength(0)
                                }
                            }
                            "v" -> if (curRowCells != null) inVal = true
                            "f" -> if (curRowCells != null) inFormula = true
                            "t" -> if (curRowCells != null && curCellType == "inlineStr") inInlineT = true
                        }
                    }

                    override fun characters(ch: CharArray?, start: Int, length: Int) {
                        if (ch == null || length <= 0) return
                        if (inVal || inInlineT) {
                            valBuf.append(ch, start, length)
                        } else if (inFormula) {
                            formulaBuf.append(ch, start, length)
                        }
                    }

                    override fun endElement(uri: String?, localName: String?, qName: String?) {
                        when (localTag(localName, qName)) {
                            "v" -> inVal = false
                            "f" -> inFormula = false
                            "t" -> inInlineT = false
                            "c" -> {
                                val map = curRowCells ?: return
                                val raw = valBuf.toString().trim()
                                val decodedVal = when (curCellType) {
                                    "s" -> raw.toIntOrNull()?.let { sharedStrings.getOrNull(it) }.orEmpty()
                                    "b" -> if (raw == "1") "TRUE" else "FALSE"
                                    else -> raw
                                }
                                val rawFormula = formulaBuf.toString().trim()
                                val effective = if (decodedVal.isNotEmpty()) {
                                    decodedVal
                                } else if (rawFormula.isNotEmpty()) {
                                    if (rawFormula.startsWith("=")) rawFormula else "=$rawFormula"
                                } else {
                                    ""
                                }
                                val decoded = effective.replace(Regex("\\s+"), " ").trim().replace("|", "\\|")
                                if (decoded.isNotEmpty()) {
                                    if (curColIdx in 0..63) {
                                        map[curColIdx] = decoded
                                    } else {
                                        anyTruncated = true
                                    }
                                }
                                if (curColIdx < 16_384) curColIdx++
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
        val m = CELL_COL_RE.find(cellRef.trim().uppercase(Locale.ROOT)) ?: return fallback
        val letters = m.groupValues[1]
        if (letters.length > 3) return 16_384 // Exceeds Excel max column XFD; safely triggers truncation without Int32 overflow
        var col = 0
        for (ch in letters) {
            col = col * 26 + (ch - 'A' + 1)
        }
        val zeroBased = col - 1
        return if (zeroBased in 0..16_383) zeroBased else 16_384
    }

    // ---- PPTX ----

    private fun extractPptxNotesText(notesBytes: ByteArray): String {
        val paras = ArrayList<String>()
        var curPara: StringBuilder? = null
        var inAT = false
        var inSlideNumField = false

        parseXmlSafe(
            notesBytes,
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    when (localTag(localName, qName)) {
                        "fld" -> {
                            val t = findAttrByLocal(attributes, "type").orEmpty().lowercase(Locale.ROOT)
                            if (t == "slidenum") inSlideNumField = true
                        }
                        "p" -> curPara = StringBuilder()
                        "t" -> if (!inSlideNumField) inAT = true
                        "br" -> if (!inSlideNumField) curPara?.append('\n')
                    }
                }

                override fun characters(ch: CharArray?, start: Int, length: Int) {
                    if (inAT && !inSlideNumField && ch != null && length > 0) {
                        curPara?.append(ch, start, length)
                    }
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    when (localTag(localName, qName)) {
                        "fld" -> inSlideNumField = false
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
        return paras.joinToString("\n").trim()
    }

    private fun extractPptx(entries: Map<String, ByteArray>): ExtractionResult {
        val entriesByLower = entries.entries.associateBy { it.key.lowercase(Locale.ROOT) }

        // Resolve true presentation.xml slide order via ppt/_rels/presentation.xml.rels
        val presRelTargets = LinkedHashMap<String, String>()
        entriesByLower["ppt/_rels/presentation.xml.rels"]?.value?.let { relBytes ->
            parseXmlSafe(
                relBytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        if (localTag(localName, qName) == "Relationship") {
                            val id = findAttrByLocal(attributes, "Id")?.trim().orEmpty()
                            val target = findAttrByLocal(attributes, "Target")?.trim().orEmpty()
                            if (id.isNotEmpty() && target.isNotEmpty()) {
                                val resolved = resolveRelativeZipPath("ppt", target)
                                if (resolved != null) presRelTargets[id] = resolved
                            }
                        }
                    }
                },
            )
        }

        val orderedSlidePathsFromPres = ArrayList<String>()
        entriesByLower["ppt/presentation.xml"]?.value?.let { presBytes ->
            parseXmlSafe(
                presBytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        if (localTag(localName, qName) == "sldId") {
                            val rId = findRelIdAttr(attributes)?.trim().orEmpty()
                            val target = presRelTargets[rId]
                            if (target != null && target.lowercase(Locale.ROOT) in entriesByLower) {
                                orderedSlidePathsFromPres += target
                            }
                        }
                    }
                },
            )
        }

        data class SlideSpec(val headingNum: Int, val path: String, val bytes: ByteArray, val fileNum: Int?)

        val slides = ArrayList<SlideSpec>()
        val usedLower = HashSet<String>()
        val hasPresentationOrder = orderedSlidePathsFromPres.isNotEmpty()

        if (hasPresentationOrder) {
            orderedSlidePathsFromPres.forEachIndexed { idx, path ->
                val lower = path.lowercase(Locale.ROOT)
                val entry = entriesByLower[lower] ?: return@forEachIndexed
                if (usedLower.add(lower)) {
                    val fNum = SLIDE_NUM_RE.find(entry.key)?.groupValues?.get(1)?.toIntOrNull()
                    slides += SlideSpec(headingNum = idx + 1, path = entry.key, bytes = entry.value, fileNum = fNum)
                }
            }
        }
        // Fallback / append any remaining slides sorted numerically
        val numericRemaining = entries.entries
            .mapNotNull { (k, v) ->
                val m = SLIDE_NUM_RE.find(k) ?: return@mapNotNull null
                val num = m.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                Triple(num, k, v)
            }
            .sortedBy { it.first }
        for ((num, key, bytes) in numericRemaining) {
            if (usedLower.add(key.lowercase(Locale.ROOT))) {
                val heading = if (hasPresentationOrder) slides.size + 1 else num
                slides += SlideSpec(headingNum = heading, path = key, bytes = bytes, fileNum = num)
            }
        }

        if (slides.isEmpty()) {
            throw IOException("PPTX archive contains no slides")
        }

        val anySlideRelsPresent = entries.keys.any { SLIDE_RELS_RE.containsMatchIn(it) }
        val out = ArrayList<String>(slides.size)

        for (slide in slides) {
            val blocks = ArrayList<String>()
            val tableStack = ArrayDeque<TableParseFrame>()
            var curPara: StringBuilder? = null
            var inAT = false

            parseXmlSafe(
                slide.bytes,
                object : DefaultHandler() {
                    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                        val activeTable = tableStack.lastOrNull()
                        when (localTag(localName, qName)) {
                            "tbl" -> tableStack.addLast(TableParseFrame())
                            "tr" -> if (activeTable != null) activeTable.curRow = ArrayList()
                            "tc" -> if (activeTable != null) activeTable.curCell = StringBuilder()
                            "p" -> if (activeTable == null) curPara = StringBuilder()
                            "t" -> inAT = true
                            "br" -> (activeTable?.curCell ?: curPara)?.append(if (activeTable != null) " " else "\n")
                        }
                    }

                    override fun characters(ch: CharArray?, start: Int, length: Int) {
                        if (!inAT || ch == null || length <= 0) return
                        val dst = tableStack.lastOrNull()?.curCell ?: curPara
                        dst?.append(ch, start, length)
                    }

                    override fun endElement(uri: String?, localName: String?, qName: String?) {
                        val activeTable = tableStack.lastOrNull()
                        when (localTag(localName, qName)) {
                            "t" -> inAT = false
                            "p" -> {
                                if (activeTable != null) {
                                    activeTable.curCell?.let { if (it.isNotEmpty() && !it.endsWith(" ")) it.append(' ') }
                                } else {
                                    val txt = curPara?.toString()?.trim().orEmpty()
                                    curPara = null
                                    if (txt.isNotEmpty()) blocks += txt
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
                                    blocks += formatMarkdownTable(finished.rows)
                                }
                            }
                        }
                    }
                },
            )

            // Resolve linked speaker notes via slide .rels (falling back to matching notesSlideN.xml if archive has no slide .rels)
            val slideFileName = slide.path.substringAfterLast('/')
            val slideDir = slide.path.substringBeforeLast('/', "ppt/slides")
            val relsPath = "$slideDir/_rels/$slideFileName.rels".lowercase(Locale.ROOT)
            var notesBytes: ByteArray? = null
            entriesByLower[relsPath]?.value?.let { relBytes ->
                var notesTarget: String? = null
                parseXmlSafe(
                    relBytes,
                    object : DefaultHandler() {
                        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                            if (localTag(localName, qName) == "Relationship" && notesTarget == null) {
                                val type = findAttrByLocal(attributes, "Type").orEmpty().lowercase(Locale.ROOT)
                                val target = findAttrByLocal(attributes, "Target")?.trim().orEmpty()
                                if (target.isNotEmpty() && (type.endsWith("/notesslide") || target.lowercase(Locale.ROOT).contains("notesslide"))) {
                                    notesTarget = resolveRelativeZipPath(slideDir, target)
                                }
                            }
                        }
                    },
                )
                notesBytes = notesTarget?.lowercase(Locale.ROOT)?.let { entriesByLower[it]?.value }
            }
            if (notesBytes == null && !anySlideRelsPresent && slide.fileNum != null) {
                notesBytes = entriesByLower["ppt/notesslides/notesslide${slide.fileNum}.xml"]?.value
            }
            val notesText = notesBytes?.let { extractPptxNotesText(it) }.orEmpty()
            if (notesText.isNotEmpty()) {
                blocks += "_Speaker Notes:_ $notesText"
            }

            if (blocks.isNotEmpty()) {
                out += "## Slide ${slide.headingNum}\n\n${blocks.joinToString("\n\n")}"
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
        val tableStack = ArrayDeque<TableParseFrame>()
        val blockStack = ArrayDeque<Pair<Int, StringBuilder>>() // (headingLevel, text)
        var listDepth = 0

        parseXmlSafe(
            contentBytes,
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    val activeTable = tableStack.lastOrNull()
                    when (localTag(localName, qName)) {
                        "table" -> tableStack.addLast(TableParseFrame())
                        "table-row" -> if (activeTable != null) activeTable.curRow = ArrayList()
                        "table-cell" -> if (activeTable != null) activeTable.curCell = StringBuilder()
                        "list" -> listDepth++
                        "h" -> {
                            val lvl = findAttrByLocal(attributes, "outline-level")?.toIntOrNull()?.coerceIn(1, 6) ?: 2
                            if (activeTable == null) blockStack.addLast(lvl to StringBuilder())
                        }
                        "p" -> {
                            if (activeTable == null) blockStack.addLast(0 to StringBuilder())
                        }
                        "s" -> (activeTable?.curCell ?: blockStack.lastOrNull()?.second)?.append(' ')
                        "tab" -> (activeTable?.curCell ?: blockStack.lastOrNull()?.second)?.append('\t')
                        "line-break" -> (activeTable?.curCell ?: blockStack.lastOrNull()?.second)?.append(
                            if (activeTable != null) " " else "\n",
                        )
                    }
                }

                override fun characters(ch: CharArray?, start: Int, length: Int) {
                    if (ch == null || length <= 0) return
                    val dst = tableStack.lastOrNull()?.curCell ?: blockStack.lastOrNull()?.second
                    dst?.append(ch, start, length)
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    val activeTable = tableStack.lastOrNull()
                    when (localTag(localName, qName)) {
                        "list" -> listDepth = (listDepth - 1).coerceAtLeast(0)
                        "h", "p" -> {
                            if (activeTable != null) {
                                activeTable.curCell?.let { if (it.isNotEmpty() && !it.endsWith(" ")) it.append(' ') }
                            } else {
                                val finished = if (blockStack.isNotEmpty()) blockStack.removeLast() else null
                                if (finished != null) {
                                    val text = finished.second.toString().trim()
                                    if (text.isNotEmpty()) {
                                        blocks += when {
                                            finished.first in 1..6 -> "${"#".repeat(finished.first)} $text"
                                            listDepth > 0 -> "- $text"
                                            else -> text
                                        }
                                    }
                                }
                            }
                        }
                        "table-cell" -> {
                            if (activeTable != null) {
                                val txt = activeTable.curCell?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
                                    .replace("|", "\\|")
                                activeTable.curRow?.add(txt)
                                activeTable.curCell = null
                            }
                        }
                        "table-row" -> {
                            if (activeTable != null) {
                                val row = activeTable.curRow
                                activeTable.curRow = null
                                if (!row.isNullOrEmpty() && row.any { it.isNotBlank() }) {
                                    activeTable.rows += row
                                }
                            }
                        }
                        "table" -> {
                            val finished = if (tableStack.isNotEmpty()) tableStack.removeLast() else null
                            if (finished != null && finished.rows.isNotEmpty()) {
                                val parentCell = tableStack.lastOrNull()?.curCell
                                if (parentCell != null) {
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
                val htmlText = decodeXmlBytesForSecurityScan(rawBytes).removePrefix("\uFEFF")
                val md = HtmlToMarkdown.convert(htmlText)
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
