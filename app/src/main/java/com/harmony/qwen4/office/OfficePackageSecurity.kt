// SPDX-License-Identifier: Apache-2.0
// Clean-room pure-Kotlin OOXML package engine inspired by iOfficeAI/OfficeCLI (Apache-2.0).
package com.harmony.qwen4.office

import org.json.JSONArray
import org.json.JSONObject
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringWriter
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Supported native OOXML document formats (`.docx`, `.xlsx`, `.pptx`).
 */
enum class OfficeFormat(
    val extension: String,
    val label: String,
    val mimeType: String,
    val mainPartPath: String,
) {
    DOCX(
        extension = "docx",
        label = "DOCX",
        mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        mainPartPath = "word/document.xml",
    ),
    XLSX(
        extension = "xlsx",
        label = "XLSX",
        mimeType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        mainPartPath = "xl/workbook.xml",
    ),
    PPTX(
        extension = "pptx",
        label = "PPTX",
        mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        mainPartPath = "ppt/presentation.xml",
    );

    companion object {
        fun fromFileName(nameOrPath: String): OfficeFormat? {
            val clean = nameOrPath.substringBefore('?').substringBefore('#').trim()
            val ext = clean.substringAfterLast('.', "").lowercase(Locale.ROOT)
            return entries.firstOrNull { it.extension == ext }
        }

        fun fromMimeType(mimeType: String?): OfficeFormat? {
            val lower = mimeType.orEmpty().trim().lowercase(Locale.ROOT)
            return entries.firstOrNull { it.mimeType == lower }
        }

        fun fromFormatHint(hint: String?): OfficeFormat? {
            return when (hint.orEmpty().trim().lowercase(Locale.ROOT).removePrefix(".")) {
                "docx", "word" -> DOCX
                "xlsx", "excel" -> XLSX
                "pptx", "ppt", "powerpoint" -> PPTX
                else -> null
            }
        }
    }
}

/**
 * Thrown whenever an OOXML archive, XML payload, or workspace path violates security invariants
 * (ZIP bomb, zip-slip traversal, XXE/DTD injection, or workspace sandbox escape).
 */
class OfficeSecurityException(message: String) : SecurityException(message)

/**
 * Result of validating an OOXML `.docx` / `.xlsx` / `.pptx` package (extrapolated from
 * `officecli validate`).
 */
data class OfficeValidationReport(
    val ok: Boolean,
    val format: OfficeFormat?,
    val partCount: Int,
    val errors: List<String>,
    val warnings: List<String>,
    val sizeBytes: Long,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ok", ok)
        put("format", format?.extension ?: "unknown")
        put("part_count", partCount)
        put("size_bytes", sizeBytes)
        put("errors", JSONArray(errors))
        put("warnings", JSONArray(warnings))
    }
}

/**
 * Hardened OOXML ZIP/XML I/O, path-sandbox, XXE defense, atomic write, and package validation
 * foundation shared by [DocxEngine], [XlsxEngine], and [PptxEngine].
 */
object OfficePackageSecurity {

    const val MAX_COMPRESSED_BYTES: Long = 25L * 1024L * 1024L
    const val MAX_UNCOMPRESSED_BYTES: Long = 32L * 1024L * 1024L
    const val MAX_SINGLE_ENTRY_BYTES: Long = 16L * 1024L * 1024L
    const val MAX_ENTRIES: Int = 500
    const val MAX_COMPRESSION_RATIO: Double = 100.0
    const val RATIO_CHECK_MIN_BYTES: Long = 64L * 1024L
    // Java ZipInputStream wraps the underlying stream in a 512 B PushbackInputStream prefetch buffer.
    private const val ZIP_PREFETCH_BUFFER_BYTES: Long = 512L

    const val XML_DECL = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
    const val REL_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
    const val CT_NS = "http://schemas.openxmlformats.org/package/2006/content-types"
    const val DOC_REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

    private val DOCTYPE_OR_ENTITY_RE = Regex("(?i)<!\\s*(?:DOCTYPE|ENTITY)\\b")
    private val ARABIC_RE = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")
    private val FORBIDDEN_ENCODED_TRAVERSAL = listOf("%2e%2e", "%2f", "%5c", "%00")

    fun containsArabicScript(text: String): Boolean = ARABIC_RE.containsMatchIn(text)

    /**
     * Escapes XML 1.0 special characters (`& < > " '`) and strips illegal XML 1.0 control
     * characters so generated OOXML parts are guaranteed strictly well-formed.
     */
    fun escapeXml(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                '\t', '\n', '\r' -> sb.append(ch)
                else -> {
                    val code = ch.code
                    if (code >= 0x20 && code != 0xFFFE && code != 0xFFFF) {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * Strips illegal XML 1.0 control characters from plain text before inserting into DOM text
     * nodes (`Document.createTextNode` handles entity escaping automatically during serialization).
     */
    fun stripIllegalXmlChars(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            val code = ch.code
            if (ch == '\t' || ch == '\n' || ch == '\r' || (code >= 0x20 && code != 0xFFFE && code != 0xFFFF)) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Strictly validates a ZIP entry path against zip-slip traversal (`..`), absolute paths
     * (`/` or `\`), NUL bytes, Windows drive prefixes (`:`), and encoded traversal sequences.
     */
    fun validateZipEntryPath(rawName: String): String {
        if (rawName.isEmpty() || rawName.indexOf('\u0000') >= 0) {
            throw OfficeSecurityException("ZIP archive contains an invalid empty or NUL entry path")
        }
        val normalized = rawName.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.contains(':')) {
            throw OfficeSecurityException("ZIP entry uses disallowed absolute or drive path: $rawName")
        }
        val lower = normalized.lowercase(Locale.ROOT)
        for (bad in FORBIDDEN_ENCODED_TRAVERSAL) {
            if (lower.contains(bad)) {
                throw OfficeSecurityException("ZIP entry contains disallowed encoded traversal sequence: $rawName")
            }
        }
        val segments = normalized.split('/')
        for (seg in segments) {
            if (seg == ".." || seg == ".") {
                throw OfficeSecurityException("ZIP entry attempts directory traversal: $rawName")
            }
        }
        return normalized
    }

    /**
     * Resolves a user- or agent-supplied Office document path strictly inside [workspaceDir],
     * blocking `..`, absolute paths, drive letters, NUL bytes, symlink/canonical escapes, and
     * unsupported file extensions.
     */
    fun resolveSafeWorkspaceFile(
        workspaceDir: File,
        requestedName: String,
        allowedFormats: Set<OfficeFormat> = OfficeFormat.entries.toSet(),
    ): File {
        val raw = requestedName.trim()
        if (raw.isEmpty() || raw.indexOf('\u0000') >= 0) {
            throw OfficeSecurityException("File path must not be blank or contain NUL characters")
        }
        if (raw.contains('\\') || raw.contains(':') || raw.startsWith("/")) {
            throw OfficeSecurityException("Absolute or backslash paths are not allowed: $requestedName")
        }
        if (raw.contains('?') || raw.contains('#')) {
            throw OfficeSecurityException("Query or fragment characters ('?', '#') are not allowed in workspace path: $requestedName")
        }
        val lower = raw.lowercase(Locale.ROOT)
        for (bad in FORBIDDEN_ENCODED_TRAVERSAL) {
            if (lower.contains(bad)) {
                throw OfficeSecurityException("Encoded path traversal rejected: $requestedName")
            }
        }
        val segments = raw.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty() || segments.size > 4) {
            throw OfficeSecurityException("Invalid relative workspace path: $requestedName")
        }
        for (seg in segments) {
            if (seg == "." || seg == ".." || seg.startsWith(".") || seg.length > 120) {
                throw OfficeSecurityException("Disallowed path segment '$seg' in '$requestedName'")
            }
            if (seg.any { ch ->
                    ch.code < 0x20 || ch.code == 0x7F ||
                        ch in '\u202A'..'\u202E' || ch in '\u2066'..'\u2069'
                }
            ) {
                throw OfficeSecurityException("Disallowed control or bidi-override character in '$requestedName'")
            }
        }
        val format = OfficeFormat.fromFileName(segments.last())
            ?: throw OfficeSecurityException(
                "Unsupported file extension in '$requestedName'; expected .docx, .xlsx, or .pptx",
            )
        if (format !in allowedFormats) {
            throw OfficeSecurityException("Format .${format.extension} is not allowed for this operation")
        }

        val canonicalBase = workspaceDir.canonicalFile
        val candidate = File(canonicalBase, segments.joinToString(File.separator)).canonicalFile
        val basePrefix = canonicalBase.path.trimEnd(File.separatorChar) + File.separatorChar
        if (!candidate.path.startsWith(basePrefix)) {
            throw OfficeSecurityException("Resolved path escapes workspace sandbox: $requestedName")
        }
        return candidate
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
                    throw OfficeSecurityException(
                        "Compressed Office archive exceeds ${maxBytes / (1024L * 1024L)} MiB limit",
                    )
                }
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = super.read(b, off, len)
            if (n > 0) {
                bytesRead += n.toLong()
                if (bytesRead > maxBytes) {
                    throw OfficeSecurityException(
                        "Compressed Office archive exceeds ${maxBytes / (1024L * 1024L)} MiB limit",
                    )
                }
            }
            return n
        }
    }

    /**
     * Reads all non-directory ZIP entries safely into memory while enforcing compressed byte cap,
     * entry count cap, single-entry & total actual decompressed byte caps, compression ratio cap,
     * and zip-slip path validation.
     */
    fun readZipSafely(
        input: InputStream,
        maxCompressedBytes: Long = MAX_COMPRESSED_BYTES,
        maxUncompressedBytes: Long = MAX_UNCOMPRESSED_BYTES,
        maxSingleEntryBytes: Long = MAX_SINGLE_ENTRY_BYTES,
        maxCompressionRatio: Double = MAX_COMPRESSION_RATIO,
        maxEntries: Int = MAX_ENTRIES,
    ): LinkedHashMap<String, ByteArray> {
        val bounded = BoundedCountingInputStream(input, maxCompressedBytes)
        val entries = LinkedHashMap<String, ByteArray>()
        var entryCount = 0
        var totalUncompressed = 0L
        val buf = ByteArray(8192)

        ZipInputStream(bounded).use { zis ->
            while (true) {
                // Sample compressed byte count BEFORE nextEntry so ZipInputStream's local-header +
                // 512 B PushbackInputStream prefetch doesn't under-count compressed bytes on normal XML entries.
                val compressedBefore = bounded.bytesRead
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > maxEntries) {
                    throw OfficeSecurityException("Office archive exceeds maximum $maxEntries ZIP entries")
                }
                val safePath = validateZipEntryPath(entry.name)
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                val baos = ByteArrayOutputStream()
                var entryUncompressed = 0L
                while (true) {
                    val n = zis.read(buf)
                    if (n <= 0) break
                    entryUncompressed += n.toLong()
                    totalUncompressed += n.toLong()
                    if (entryUncompressed > maxSingleEntryBytes) {
                        throw OfficeSecurityException(
                            "Archive entry '$safePath' exceeds ${maxSingleEntryBytes / (1024L * 1024L)} MiB limit",
                        )
                    }
                    if (totalUncompressed > maxUncompressedBytes) {
                        throw OfficeSecurityException(
                            "Decompressed Office archive exceeds ${maxUncompressedBytes / (1024L * 1024L)} MiB limit",
                        )
                    }
                    if (entryUncompressed >= RATIO_CHECK_MIN_BYTES) {
                        val compressedDelta = ((bounded.bytesRead - compressedBefore).coerceAtLeast(0L) + ZIP_PREFETCH_BUFFER_BYTES)
                            .coerceAtLeast(1L)
                        val entryRatio = entryUncompressed.toDouble() / compressedDelta.toDouble()
                        if (entryRatio > maxCompressionRatio) {
                            throw OfficeSecurityException(
                                "Suspicious ZIP compression ratio in '$safePath' " +
                                    "(${String.format(Locale.US, "%.1f", entryRatio)}x > ${maxCompressionRatio.toInt()}x)",
                            )
                        }
                    }
                    if (totalUncompressed >= RATIO_CHECK_MIN_BYTES) {
                        val totalRatio = totalUncompressed.toDouble() / bounded.bytesRead.coerceAtLeast(1L).toDouble()
                        if (totalRatio > maxCompressionRatio) {
                            throw OfficeSecurityException(
                                "Suspicious total ZIP compression ratio " +
                                    "(${String.format(Locale.US, "%.1f", totalRatio)}x > ${maxCompressionRatio.toInt()}x)",
                            )
                        }
                    }
                    baos.write(buf, 0, n)
                }
                zis.closeEntry()
                entries[safePath] = baos.toByteArray()
            }
        }
        return entries
    }

    fun readZipSafely(
        bytes: ByteArray,
        maxCompressedBytes: Long = MAX_COMPRESSED_BYTES,
        maxUncompressedBytes: Long = MAX_UNCOMPRESSED_BYTES,
        maxSingleEntryBytes: Long = MAX_SINGLE_ENTRY_BYTES,
        maxCompressionRatio: Double = MAX_COMPRESSION_RATIO,
        maxEntries: Int = MAX_ENTRIES,
    ): LinkedHashMap<String, ByteArray> {
        if (bytes.size.toLong() > maxCompressedBytes) {
            throw OfficeSecurityException(
                "Compressed Office archive exceeds ${maxCompressedBytes / (1024L * 1024L)} MiB limit",
            )
        }
        return readZipSafely(
            input = ByteArrayInputStream(bytes),
            maxCompressedBytes = maxCompressedBytes,
            maxUncompressedBytes = maxUncompressedBytes,
            maxSingleEntryBytes = maxSingleEntryBytes,
            maxCompressionRatio = maxCompressionRatio,
            maxEntries = maxEntries,
        )
    }

    fun readZipSafely(
        file: File,
        maxCompressedBytes: Long = MAX_COMPRESSED_BYTES,
        maxUncompressedBytes: Long = MAX_UNCOMPRESSED_BYTES,
        maxSingleEntryBytes: Long = MAX_SINGLE_ENTRY_BYTES,
        maxCompressionRatio: Double = MAX_COMPRESSION_RATIO,
        maxEntries: Int = MAX_ENTRIES,
    ): LinkedHashMap<String, ByteArray> {
        if (!file.isFile) {
            throw IOException("Office file not found: ${file.name}")
        }
        if (file.length() > maxCompressedBytes) {
            throw OfficeSecurityException(
                "Office file '${file.name}' exceeds ${maxCompressedBytes / (1024L * 1024L)} MiB limit",
            )
        }
        return file.inputStream().buffered().use { ins ->
            readZipSafely(
                input = ins,
                maxCompressedBytes = maxCompressedBytes,
                maxUncompressedBytes = maxUncompressedBytes,
                maxSingleEntryBytes = maxSingleEntryBytes,
                maxCompressionRatio = maxCompressionRatio,
                maxEntries = maxEntries,
            )
        }
    }

    fun writeZipToBytes(entries: Map<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((rawPath, data) in entries) {
                val safePath = validateZipEntryPath(rawPath)
                val entry = ZipEntry(safePath)
                zos.putNextEntry(entry)
                zos.write(data)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    /**
     * Atomically writes an OOXML ZIP archive via sibling temp file + `fsync` + atomic move so
     * partial writes or crashes can never leave a corrupted document on disk.
     */
    fun writeZipAtomically(targetFile: File, entries: Map<String, ByteArray>): Long {
        val zipBytes = writeZipToBytes(entries)
        writeBytesAtomically(targetFile, zipBytes)
        return zipBytes.size.toLong()
    }

    fun writeBytesAtomically(targetFile: File, data: ByteArray) {
        val parent = targetFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent ?: File("."), ".${targetFile.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(data)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            try {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmpFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } catch (t: Throwable) {
            runCatching { if (tmpFile.exists()) tmpFile.delete() }
            throw t
        }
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

    fun createHardenedDocumentBuilderFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            isExpandEntityReferences = false
            runCatching { isXIncludeAware = false }
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }

    /**
     * Parses XML into a namespace-aware DOM [Document] with strict XXE/DTD blocking across UTF-8
     * and UTF-16 encodings.
     */
    fun parseXmlDomSafe(xmlBytes: ByteArray): Document {
        val preScan = decodeXmlBytesForSecurityScan(xmlBytes)
        if (DOCTYPE_OR_ENTITY_RE.containsMatchIn(preScan)) {
            throw OfficeSecurityException("XML contains disallowed DOCTYPE or ENTITY declaration (XXE guard)")
        }
        val builder = createHardenedDocumentBuilderFactory().newDocumentBuilder()
        builder.setEntityResolver(
            EntityResolver { _, _ ->
                throw OfficeSecurityException("External XML entity resolution blocked (XXE guard)")
            },
        )
        val doc = builder.parse(ByteArrayInputStream(xmlBytes))
        if (doc.doctype != null) {
            throw OfficeSecurityException("XML DTD declaration blocked (XXE guard)")
        }
        return doc
    }

    /**
     * Serializes a DOM [Document] back to UTF-8 XML bytes without external DTD/stylesheet access.
     */
    fun serializeXmlDom(doc: Document): ByteArray {
        val tf = TransformerFactory.newInstance().apply {
            runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
            runCatching { setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "") }
            runCatching { setAttribute("http://javax.xml.XMLConstants/property/accessExternalStylesheet", "") }
        }
        val transformer = tf.newTransformer().apply {
            setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no")
            setOutputProperty(OutputKeys.STANDALONE, "yes")
            setOutputProperty(OutputKeys.INDENT, "no")
        }
        val sw = StringWriter()
        transformer.transform(DOMSource(doc), StreamResult(sw))
        return sw.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * Looks up a ZIP entry case-insensitively while returning its actual key and bytes.
     */
    fun findEntryIgnoreCase(entries: Map<String, ByteArray>, path: String): Map.Entry<String, ByteArray>? =
        entries.entries.firstOrNull { it.key.equals(path, ignoreCase = true) }

    fun relsXml(rels: List<Triple<String, String, String>>): String {
        val sb = StringBuilder()
        sb.append(XML_DECL)
        sb.append("<Relationships xmlns=\"").append(REL_NS).append("\">")
        for ((id, type, target) in rels) {
            sb.append("<Relationship Id=\"").append(escapeXml(id))
                .append("\" Type=\"").append(escapeXml(type))
                .append("\" Target=\"").append(escapeXml(target)).append("\"/>")
        }
        sb.append("</Relationships>")
        return sb.toString()
    }

    fun corePropsXml(title: String, creator: String = "Harmony Office"): String =
        XML_DECL +
            "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" " +
            "xmlns:dcterms=\"http://purl.org/dc/terms/\" " +
            "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">" +
            "<dc:title>${escapeXml(title)}</dc:title>" +
            "<dc:creator>${escapeXml(creator)}</dc:creator>" +
            "<cp:lastModifiedBy>${escapeXml(creator)}</cp:lastModifiedBy>" +
            "<dcterms:created xsi:type=\"dcterms:W3CDTF\">2026-01-01T00:00:00Z</dcterms:created>" +
            "<dcterms:modified xsi:type=\"dcterms:W3CDTF\">2026-01-01T00:00:00Z</dcterms:modified>" +
            "</cp:coreProperties>"

    /**
     * Resolves an internal OOXML relationship target relative to its `.rels` owner directory.
     */
    fun resolveRelationshipTarget(relsPartPath: String, target: String): String {
        val cleanTarget = target.substringBefore('#').trim()
        if (cleanTarget.isEmpty()) return ""
        if (cleanTarget.startsWith("/")) return cleanTarget.trimStart('/')
        val sourcePart = sourcePartForRels(relsPartPath)
        val baseDir = sourcePart.substringBeforeLast('/', "")
        val joined = if (baseDir.isEmpty()) cleanTarget else "$baseDir/$cleanTarget"
        val stack = ArrayDeque<String>()
        for (part in joined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }

    fun sourcePartForRels(relsPartPath: String): String {
        if (relsPartPath == "_rels/.rels") return ""
        val marker = "/_rels/"
        val idx = relsPartPath.indexOf(marker)
        if (idx < 0 || !relsPartPath.endsWith(".rels")) return ""
        val before = relsPartPath.substring(0, idx)
        val after = relsPartPath.substring(idx + marker.length).removeSuffix(".rels")
        return if (before.isEmpty()) after else "$before/$after"
    }

    /**
     * Validates an OOXML `.docx`, `.xlsx`, or `.pptx` package structurally:
     * 1. ZIP security & readability.
     * 2. Required root parts (`[Content_Types].xml`, `_rels/.rels`, format main part).
     * 3. XXE-safe XML well-formedness of every `.xml` and `.rels` part.
     * 4. Internal relationship integrity across every `.rels` part.
     * 5. Format-specific root element sanity checks.
     */
    fun validatePackage(
        bytes: ByteArray,
        expectedFormat: OfficeFormat? = null,
    ): OfficeValidationReport {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val entries = try {
            readZipSafely(bytes)
        } catch (t: Throwable) {
            return OfficeValidationReport(
                ok = false,
                format = expectedFormat,
                partCount = 0,
                errors = listOf(t.message ?: t.javaClass.simpleName),
                warnings = emptyList(),
                sizeBytes = bytes.size.toLong(),
            )
        }

        val entryKeysLower = entries.keys.associateBy { it.lowercase(Locale.ROOT) }
        val detectedFormat = expectedFormat ?: when {
            "word/document.xml" in entryKeysLower -> OfficeFormat.DOCX
            "xl/workbook.xml" in entryKeysLower -> OfficeFormat.XLSX
            "ppt/presentation.xml" in entryKeysLower -> OfficeFormat.PPTX
            else -> null
        }

        if ("[content_types].xml" !in entryKeysLower) {
            errors += "Missing required OOXML part: [Content_Types].xml"
        }
        if ("_rels/.rels" !in entryKeysLower) {
            errors += "Missing required OOXML part: _rels/.rels"
        }
        if (detectedFormat == null) {
            errors += "Unable to identify OOXML main part (word/document.xml, xl/workbook.xml, or ppt/presentation.xml)"
        } else if (detectedFormat.mainPartPath.lowercase(Locale.ROOT) !in entryKeysLower) {
            errors += "Missing required ${detectedFormat.label} main part: ${detectedFormat.mainPartPath}"
        }

        val parsedDocs = LinkedHashMap<String, Document>()
        for ((name, partBytes) in entries) {
            val lower = name.lowercase(Locale.ROOT)
            if (!lower.endsWith(".xml") && !lower.endsWith(".rels")) continue
            try {
                parsedDocs[name] = parseXmlDomSafe(partBytes)
            } catch (t: Throwable) {
                errors += "Invalid XML in '$name': ${t.message ?: t.javaClass.simpleName}"
            }
        }

        for ((relsName, doc) in parsedDocs) {
            if (!relsName.endsWith(".rels", ignoreCase = true)) continue
            val nodes = doc.getElementsByTagNameNS(REL_NS, "Relationship")
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as? Element ?: continue
                if (el.getAttribute("TargetMode").equals("External", ignoreCase = true)) continue
                val target = el.getAttribute("Target")
                val resolved = resolveRelationshipTarget(relsName, target)
                if (resolved.isNotEmpty() && resolved.lowercase(Locale.ROOT) !in entryKeysLower) {
                    errors += "Broken relationship in '$relsName': target '$target' (resolved '$resolved') missing"
                }
            }
        }

        when (detectedFormat) {
            OfficeFormat.DOCX -> {
                val docPart = entryKeysLower["word/document.xml"]?.let { parsedDocs[it] }
                if (docPart != null) {
                    val bodies = docPart.getElementsByTagNameNS(DocxEngine.W_NS, "body")
                    if (bodies.length == 0) errors += "word/document.xml is missing <w:body>"
                }
            }
            OfficeFormat.XLSX -> {
                val wbPart = entryKeysLower["xl/workbook.xml"]?.let { parsedDocs[it] }
                if (wbPart != null) {
                    val sheets = wbPart.getElementsByTagNameNS(XlsxEngine.SS_NS, "sheet")
                    if (sheets.length == 0) errors += "xl/workbook.xml contains zero <sheet> entries"
                }
            }
            OfficeFormat.PPTX -> {
                val presPart = entryKeysLower["ppt/presentation.xml"]?.let { parsedDocs[it] }
                if (presPart != null) {
                    val sldIds = presPart.getElementsByTagNameNS(PptxEngine.P_NS, "sldId")
                    if (sldIds.length == 0) warnings += "ppt/presentation.xml contains zero slides"
                }
            }
            null -> Unit
        }

        return OfficeValidationReport(
            ok = errors.isEmpty(),
            format = detectedFormat,
            partCount = entries.size,
            errors = errors,
            warnings = warnings,
            sizeBytes = bytes.size.toLong(),
        )
    }

    fun validateFile(file: File): OfficeValidationReport {
        if (!file.isFile) {
            return OfficeValidationReport(
                ok = false,
                format = OfficeFormat.fromFileName(file.name),
                partCount = 0,
                errors = listOf("File does not exist: ${file.name}"),
                warnings = emptyList(),
                sizeBytes = 0L,
            )
        }
        val expected = OfficeFormat.fromFileName(file.name)
        return try {
            if (file.length() > MAX_COMPRESSED_BYTES) {
                OfficeValidationReport(
                    ok = false,
                    format = expected,
                    partCount = 0,
                    errors = listOf("File exceeds ${MAX_COMPRESSED_BYTES / (1024L * 1024L)} MiB cap"),
                    warnings = emptyList(),
                    sizeBytes = file.length(),
                )
            } else {
                validatePackage(file.readBytes(), expected)
            }
        } catch (t: Throwable) {
            OfficeValidationReport(
                ok = false,
                format = expected,
                partCount = 0,
                errors = listOf(t.message ?: t.javaClass.simpleName),
                warnings = emptyList(),
                sizeBytes = file.length(),
            )
        }
    }
}
