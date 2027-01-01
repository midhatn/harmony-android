// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Faithfully ported from inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — image-to-editable-ppt/scripts/validate_pptx.py).
package com.harmony.qwen4.studio

import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.ext.DefaultHandler2
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.util.Locale
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory

data class SlideValidationStats(
    val partName: String,
    val textBoxes: Int,
    val nativeShapes: Int,
    val imageFilledShapes: Int,
    val pictures: Int,
    val backgrounds: Int,
    val fullCanvasForegroundBitmaps: Int,
)

data class PptxValidationReport(
    val ok: Boolean,
    val errors: List<String>,
    val slides: List<SlideValidationStats>,
    val totalTextBoxes: Int,
    val totalNativeShapes: Int,
    val totalImages: Int,
    val sizeBytes: Long,
)

/**
 * Pure-Kotlin OOXML `.pptx` structural validator (faithful port of `validate_pptx.py`).
 *
 * Verifies:
 * 1. ZIP readability, duplicate/traversal entry rejection, bounded decompression, & required OOXML
 *    parts (`[Content_Types].xml`, `_rels/.rels`, `ppt/presentation.xml`).
 * 2. Hardened full-stream XXE pre-scan & streaming SAX XML well-formedness of every `.xml` and
 *    `.rels` part (zero multi-DOM retention).
 * 3. Relationship target integrity, path-traversal rejection, & media existence across all `.rels` parts.
 * 4. Minimum non-zero `requireText`, `requireShapes`, and `requireImages` object counts.
 * 5. Fail-closed slide dimension & non-full-canvas foreground bitmap crop check (rejects foreground
 *    `<p:pic>` / image-filled `<p:sp>` covering `>= 95%` of slide area so foreground artwork is
 *    always physically cropped).
 */
object PptxStructuralValidator {

    private val REQUIRED_PARTS = listOf("[Content_Types].xml", "_rels/.rels", "ppt/presentation.xml")
    private const val FULL_CANVAS_FOREGROUND_THRESHOLD = 0.95
    const val MAX_ZIP_ENTRIES: Int = 512
    const val MAX_TOTAL_UNCOMPRESSED_BYTES: Long = 64L * 1024L * 1024L
    const val MAX_SINGLE_ENTRY_BYTES: Long = 32L * 1024L * 1024L
    private val STANDARD_XML_PREDEFINED_ENTITIES = setOf("amp", "lt", "gt", "quot", "apos")

    fun validateFile(
        pptxFile: File,
        requireText: Int = 0,
        requireShapes: Int = 0,
        requireImages: Int = 0,
        rejectFullCanvasForegroundBitmap: Boolean = true,
    ): PptxValidationReport {
        if (!pptxFile.isFile || !pptxFile.name.endsWith(".pptx", ignoreCase = true)) {
            return PptxValidationReport(
                ok = false,
                errors = listOf("PPTX file does not exist or has wrong extension: ${pptxFile.name}"),
                slides = emptyList(),
                totalTextBoxes = 0,
                totalNativeShapes = 0,
                totalImages = 0,
                sizeBytes = 0L,
            )
        }
        val fileLen = pptxFile.length()
        if (fileLen > MAX_TOTAL_UNCOMPRESSED_BYTES) {
            return PptxValidationReport(
                ok = false,
                errors = listOf(
                    "PPTX file exceeds safe size cap (${MAX_TOTAL_UNCOMPRESSED_BYTES / (1024 * 1024)} MiB): $fileLen bytes",
                ),
                slides = emptyList(),
                totalTextBoxes = 0,
                totalNativeShapes = 0,
                totalImages = 0,
                sizeBytes = fileLen,
            )
        }
        val fileBytes = try {
            readFileBounded(pptxFile, MAX_TOTAL_UNCOMPRESSED_BYTES)
        } catch (t: Throwable) {
            return PptxValidationReport(
                ok = false,
                errors = listOf(t.message ?: "Failed to read PPTX file safely"),
                slides = emptyList(),
                totalTextBoxes = 0,
                totalNativeShapes = 0,
                totalImages = 0,
                sizeBytes = fileLen,
            )
        }
        return validateBytes(
            pptxBytes = fileBytes,
            requireText = requireText,
            requireShapes = requireShapes,
            requireImages = requireImages,
            rejectFullCanvasForegroundBitmap = rejectFullCanvasForegroundBitmap,
        )
    }

    fun validateBytes(
        pptxBytes: ByteArray,
        requireText: Int = 0,
        requireShapes: Int = 0,
        requireImages: Int = 0,
        rejectFullCanvasForegroundBitmap: Boolean = true,
    ): PptxValidationReport {
        if (pptxBytes.size.toLong() > MAX_TOTAL_UNCOMPRESSED_BYTES) {
            return PptxValidationReport(
                ok = false,
                errors = listOf(
                    "PPTX payload exceeds safe size cap (${MAX_TOTAL_UNCOMPRESSED_BYTES / (1024 * 1024)} MiB)",
                ),
                slides = emptyList(),
                totalTextBoxes = 0,
                totalNativeShapes = 0,
                totalImages = 0,
                sizeBytes = pptxBytes.size.toLong(),
            )
        }

        val errors = mutableListOf<String>()
        val entries = linkedMapOf<String, ByteArray>()
        val entriesByLower = hashMapOf<String, String>()
        try {
            var entryCount = 0
            var totalUncompressed = 0L
            val buf = ByteArray(16 * 1024)
            ZipInputStream(ByteArrayInputStream(pptxBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        throw IllegalArgumentException("ZIP package exceeds maximum entry count ($MAX_ZIP_ENTRIES)")
                    }
                    val rawName = entry.name
                    if (isUnsafeZipEntryName(rawName)) {
                        throw IllegalArgumentException("Unsafe ZIP entry path rejected: $rawName")
                    }
                    if (!entry.isDirectory) {
                        val lowerName = rawName.lowercase(Locale.ROOT)
                        if (lowerName in entriesByLower) {
                            throw IllegalArgumentException("Duplicate ZIP entry rejected: $rawName")
                        }
                        val baos = ByteArrayOutputStream()
                        var entryBytes = 0L
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            entryBytes += n.toLong()
                            totalUncompressed += n.toLong()
                            if (entryBytes > MAX_SINGLE_ENTRY_BYTES || totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                                throw IllegalArgumentException(
                                    "ZIP package exceeds safe decompressed size cap (${MAX_TOTAL_UNCOMPRESSED_BYTES / (1024 * 1024)} MiB)",
                                )
                            }
                            baos.write(buf, 0, n)
                        }
                        entries[rawName] = baos.toByteArray()
                        entriesByLower[lowerName] = rawName
                    }
                    zis.closeEntry()
                }
            }
        } catch (t: Throwable) {
            return PptxValidationReport(
                ok = false,
                errors = listOf("Invalid ZIP package: ${t.message ?: t.javaClass.simpleName}"),
                slides = emptyList(),
                totalTextBoxes = 0,
                totalNativeShapes = 0,
                totalImages = 0,
                sizeBytes = pptxBytes.size.toLong(),
            )
        }

        val missing = REQUIRED_PARTS.filter { it.lowercase(Locale.ROOT) !in entriesByLower }.sorted()
        if (missing.isNotEmpty()) {
            errors += "Missing required parts: ${missing.joinToString(", ")}"
        }

        val spf = createHardenedSaxParserFactory()

        // First stream-parse ppt/presentation.xml (if present) so slide dimensions are known before
        // streaming slide parts, while never keeping multiple XML trees in memory.
        var slideCx = 0L
        var slideCy = 0L
        var presentationValid = false
        val presPartName = entriesByLower["ppt/presentation.xml"]
        if (presPartName != null) {
            val presBytes = entries.getValue(presPartName)
            if (containsUnsafeXmlDtdOrEntity(presBytes)) {
                errors += "Unsafe XML DOCTYPE/ENTITY declaration rejected in $presPartName"
            } else {
                val presHandler = PresentationSizeSaxHandler()
                try {
                    parseXmlStreaming(spf, presBytes, presHandler)
                    slideCx = presHandler.slideCx
                    slideCy = presHandler.slideCy
                    presentationValid = true
                } catch (e: UnsafeXmlDtdException) {
                    errors += "Unsafe XML DOCTYPE/ENTITY declaration rejected in $presPartName"
                } catch (t: Throwable) {
                    errors += "Malformed XML $presPartName: ${t.message ?: t.javaClass.simpleName}"
                }
            }
        }
        val slideArea = slideCx.toDouble() * slideCy.toDouble()
        if (presentationValid && (slideCx <= 0L || slideCy <= 0L || !slideArea.isFinite() || slideArea <= 0.0)) {
            errors += "Missing or invalid slide dimensions (<p:sldSz cx/cy>) in $presPartName"
        }

        val stats = mutableListOf<SlideValidationStats>()
        var slidePartCount = 0

        for (name in entries.keys.sorted()) {
            val lower = name.lowercase(Locale.ROOT)
            val isXml = lower.endsWith(".xml")
            val isRels = lower.endsWith(".rels")
            if (!isXml && !isRels) continue
            if (presPartName != null && name == presPartName) continue

            val isSlide = lower.startsWith("ppt/slides/slide") && isXml && "/_rels/" !in lower
            if (isSlide) slidePartCount++

            val xmlBytes = entries.getValue(name)
            if (containsUnsafeXmlDtdOrEntity(xmlBytes)) {
                errors += "Unsafe XML DOCTYPE/ENTITY declaration rejected in $name"
                continue
            }

            try {
                when {
                    isRels -> {
                        val source = sourceForRels(name)
                        val baseDir = source.substringBeforeLast('/', "")
                        val relsHandler = RelsSaxHandler(
                            relsPartName = name,
                            baseDir = baseDir,
                            entriesByLower = entriesByLower,
                            errors = errors,
                        )
                        parseXmlStreaming(spf, xmlBytes, relsHandler)
                    }
                    isSlide -> {
                        val slideHandler = SlideSaxHandler(
                            slidePartName = name,
                            slideArea = slideArea,
                        )
                        parseXmlStreaming(spf, xmlBytes, slideHandler)
                        val slideStats = slideHandler.toStats()
                        if (rejectFullCanvasForegroundBitmap && slideStats.fullCanvasForegroundBitmaps > 0) {
                            errors += "Slide $name contains ${slideStats.fullCanvasForegroundBitmaps} full-canvas foreground bitmap(s); foreground artwork MUST be physically cropped"
                        }
                        stats += slideStats
                    }
                    else -> {
                        parseXmlStreaming(spf, xmlBytes, HardenedSaxHandler())
                    }
                }
            } catch (_: UnsafeXmlDtdException) {
                errors += "Unsafe XML DOCTYPE/ENTITY declaration rejected in $name"
            } catch (t: Throwable) {
                errors += "Malformed XML $name: ${t.message ?: t.javaClass.simpleName}"
            }
        }

        if (slidePartCount == 0) {
            errors += "No slide XML parts found"
        }

        val totalText = stats.sumOf { it.textBoxes }
        val totalShapes = stats.sumOf { it.nativeShapes }
        val totalImages = stats.sumOf { it.pictures + it.imageFilledShapes }
        if (totalText < requireText) {
            errors += "Expected at least $requireText editable text box(es), got $totalText"
        }
        if (totalShapes < requireShapes) {
            errors += "Expected at least $requireShapes native shape(s), got $totalShapes"
        }
        if (totalImages < requireImages) {
            errors += "Expected at least $requireImages cropped image(s), got $totalImages"
        }

        return PptxValidationReport(
            ok = errors.isEmpty(),
            errors = errors,
            slides = stats,
            totalTextBoxes = totalText,
            totalNativeShapes = totalShapes,
            totalImages = totalImages,
            sizeBytes = pptxBytes.size.toLong(),
        )
    }

    private fun readFileBounded(file: File, maxBytes: Long): ByteArray {
        val baos = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        FileInputStream(file).use { fis ->
            while (true) {
                val n = fis.read(buf)
                if (n <= 0) break
                total += n.toLong()
                if (total > maxBytes) {
                    throw IllegalArgumentException(
                        "PPTX file exceeds safe size cap (${maxBytes / (1024 * 1024)} MiB)",
                    )
                }
                baos.write(buf, 0, n)
            }
        }
        return baos.toByteArray()
    }

    private fun isUnsafeZipEntryName(rawName: String): Boolean {
        if (rawName.isEmpty()) return true
        if (rawName.indexOf('\u0000') >= 0) return true
        if (rawName.startsWith("/") || rawName.startsWith("\\")) return true
        if (rawName.contains('\\')) return true
        val trimmed = rawName.trimEnd('/')
        if (trimmed.isEmpty()) return true
        for (seg in trimmed.split('/')) {
            if (seg.isEmpty() || seg == "." || seg == "..") return true
        }
        return false
    }

    private fun createHardenedSaxParserFactory(): SAXParserFactory =
        SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            runCatching { isXIncludeAware = false }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }

    private fun parseXmlStreaming(
        spf: SAXParserFactory,
        xmlBytes: ByteArray,
        handler: HardenedSaxHandler,
    ) {
        val parser = spf.newSAXParser()
        val reader = parser.xmlReader
        reader.contentHandler = handler
        reader.errorHandler = handler
        reader.dtdHandler = handler
        reader.entityResolver = handler
        runCatching { reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler) }
        runCatching { reader.setProperty("http://xml.org/sax/properties/declaration-handler", handler) }
        val inputSource = InputSource(ByteArrayInputStream(xmlBytes))
        val detected = detectXmlCharset(xmlBytes)
        if (detected != Charsets.UTF_8) {
            inputSource.encoding = detected.name()
        }
        reader.parse(inputSource)
    }

    private fun isXmlAsciiWhitespaceByte(b: Byte): Boolean = when (b.toInt() and 0xFF) {
        0x20, 0x09, 0x0A, 0x0D -> true
        else -> false
    }

    internal fun detectXmlCharset(bytes: ByteArray): Charset {
        if (bytes.size >= 4) {
            if (bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() &&
                bytes[2] == 0xFE.toByte() && bytes[3] == 0xFF.toByte()
            ) {
                return runCatching { Charset.forName("UTF-32BE") }.getOrDefault(Charsets.UTF_16BE)
            }
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() &&
                bytes[2] == 0x00.toByte() && bytes[3] == 0x00.toByte()
            ) {
                return runCatching { Charset.forName("UTF-32LE") }.getOrDefault(Charsets.UTF_16LE)
            }
        }
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return Charsets.UTF_16LE
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return Charsets.UTF_16BE
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            return Charsets.UTF_8
        }
        // BOM-less UTF-32BE / UTF-32LE with optional leading XML whitespace before '<'
        if (bytes.size >= 4) {
            var i = 0
            while (i + 3 < bytes.size &&
                bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 0.toByte() &&
                isXmlAsciiWhitespaceByte(bytes[i + 3])
            ) {
                i += 4
            }
            if (i + 3 < bytes.size &&
                bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte() && bytes[i + 2] == 0.toByte() &&
                bytes[i + 3] == '<'.code.toByte()
            ) {
                return runCatching { Charset.forName("UTF-32BE") }.getOrDefault(Charsets.UTF_16BE)
            }
            i = 0
            while (i + 3 < bytes.size &&
                isXmlAsciiWhitespaceByte(bytes[i]) &&
                bytes[i + 1] == 0.toByte() && bytes[i + 2] == 0.toByte() && bytes[i + 3] == 0.toByte()
            ) {
                i += 4
            }
            if (i + 3 < bytes.size &&
                bytes[i] == '<'.code.toByte() &&
                bytes[i + 1] == 0.toByte() && bytes[i + 2] == 0.toByte() && bytes[i + 3] == 0.toByte()
            ) {
                return runCatching { Charset.forName("UTF-32LE") }.getOrDefault(Charsets.UTF_16LE)
            }
        }
        // BOM-less UTF-16BE / UTF-16LE with optional leading XML whitespace before '<'
        if (bytes.size >= 2) {
            var i = 0
            while (i + 1 < bytes.size &&
                bytes[i] == 0.toByte() && isXmlAsciiWhitespaceByte(bytes[i + 1])
            ) {
                i += 2
            }
            if (i + 1 < bytes.size && bytes[i] == 0.toByte() && bytes[i + 1] == '<'.code.toByte()) {
                return Charsets.UTF_16BE
            }
            i = 0
            while (i + 1 < bytes.size &&
                isXmlAsciiWhitespaceByte(bytes[i]) && bytes[i + 1] == 0.toByte()
            ) {
                i += 2
            }
            if (i + 1 < bytes.size && bytes[i] == '<'.code.toByte() && bytes[i + 1] == 0.toByte()) {
                return Charsets.UTF_16LE
            }
        }
        // Fallback interleaved-NUL heuristic for BOM-less UTF-16 without ASCII leading prefix
        if (bytes.size >= 4) {
            val samplePairs = minOf(bytes.size, 256) / 2
            var evenZeros = 0
            var oddZeros = 0
            for (p in 0 until samplePairs) {
                if (bytes[p * 2] == 0.toByte()) evenZeros++
                if (bytes[p * 2 + 1] == 0.toByte()) oddZeros++
            }
            if (evenZeros >= (samplePairs + 1) / 2 && oddZeros == 0) return Charsets.UTF_16BE
            if (oddZeros >= (samplePairs + 1) / 2 && evenZeros == 0) return Charsets.UTF_16LE
        }
        return Charsets.UTF_8
    }

    /**
     * Full-stream O(n) / O(1)-memory XML security pre-scanner rejecting any `<!\s*(?:DOCTYPE|ENTITY)\b`
     * declaration anywhere in [bytes] (regardless of size, comment padding, or BOM-less UTF-16/UTF-32
     * leading whitespace).
     */
    internal fun containsUnsafeXmlDtdOrEntity(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        val charset = detectXmlCharset(bytes)
        val chunkBuf = CharArray(16 * 1024)
        // State: 0 = idle, 1 = saw '<', 2 = saw '<!' (+ whitespace), 3 = reading keyword chars
        var state = 0
        val token = StringBuilder(16)

        fun isKeywordChar(c: Char): Boolean =
            (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_'

        fun isMatchToken(): Boolean {
            if (token.length != 6 && token.length != 7) return false
            val kw = token.toString()
            return kw.equals("DOCTYPE", ignoreCase = true) || kw.equals("ENTITY", ignoreCase = true)
        }

        InputStreamReader(ByteArrayInputStream(bytes), charset).use { reader ->
            while (true) {
                val n = reader.read(chunkBuf)
                if (n <= 0) break
                for (i in 0 until n) {
                    val c = chunkBuf[i]
                    when (state) {
                        0 -> if (c == '<') state = 1
                        1 -> state = when (c) {
                            '!' -> 2
                            '<' -> 1
                            else -> 0
                        }
                        2 -> when {
                            c.isWhitespace() -> Unit
                            isKeywordChar(c) -> {
                                token.setLength(0)
                                token.append(c)
                                state = 3
                            }
                            c == '<' -> state = 1
                            else -> state = 0
                        }
                        3 -> {
                            if (isKeywordChar(c)) {
                                if (token.length < 8) token.append(c)
                            } else {
                                if (isMatchToken()) return true
                                token.setLength(0)
                                state = if (c == '<') 1 else 0
                            }
                        }
                    }
                }
            }
        }
        return state == 3 && isMatchToken()
    }

    private fun isFullCanvasExtent(cx: Long?, cy: Long?, slideArea: Double): Boolean {
        // Fail closed when slide dimensions are missing/non-positive so omitting <p:sldSz>
        // can never silently bypass foreground full-canvas bitmap rejection.
        if (slideArea <= 0.0 || !slideArea.isFinite()) return true
        if (cx == null || cy == null) return false
        if (cx <= 0L || cy <= 0L) return false
        val frac = (cx.toDouble() * cy.toDouble()) / slideArea
        return frac >= FULL_CANVAS_FOREGROUND_THRESHOLD
    }

    private fun sourceForRels(relsPartName: String): String {
        if (relsPartName.equals("_rels/.rels", ignoreCase = true)) return ""
        val marker = "/_rels/"
        val idx = relsPartName.indexOf(marker, ignoreCase = true)
        if (idx < 0 || !relsPartName.endsWith(".rels", ignoreCase = true)) return ""
        val before = relsPartName.substring(0, idx)
        val after = relsPartName.substring(idx + marker.length)
            .let { it.substring(0, it.length - ".rels".length) }
        return if (before.isEmpty()) after else "$before/$after"
    }

    private fun resolvePosixPath(baseDir: String, target: String): String? {
        if (target.indexOf('\u0000') >= 0 || target.contains('\\')) return null
        val joined = if (target.startsWith("/")) {
            target.trimStart('/')
        } else if (baseDir.isEmpty()) {
            target
        } else {
            "$baseDir/$target"
        }
        val stack = ArrayDeque<String>()
        for (part in joined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    if (stack.isEmpty()) return null
                    stack.removeLast()
                }
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }

    private class UnsafeXmlDtdException(message: String) : SAXException(message)

    private open class HardenedSaxHandler : DefaultHandler2() {
        protected fun elemName(localName: String?, qName: String?): String =
            if (!localName.isNullOrEmpty()) localName else qName.orEmpty().substringAfter(':')

        override fun startDTD(name: String?, publicId: String?, systemId: String?) {
            throw UnsafeXmlDtdException("XML DOCTYPE declaration rejected")
        }

        override fun startEntity(name: String?) {
            if (name != null && name !in STANDARD_XML_PREDEFINED_ENTITIES) {
                throw UnsafeXmlDtdException("XML ENTITY reference rejected: $name")
            }
        }

        override fun externalEntityDecl(name: String?, publicId: String?, systemId: String?) {
            throw UnsafeXmlDtdException("XML external ENTITY declaration rejected")
        }

        override fun internalEntityDecl(name: String?, value: String?) {
            throw UnsafeXmlDtdException("XML internal ENTITY declaration rejected")
        }

        override fun unparsedEntityDecl(name: String?, publicId: String?, systemId: String?, notationName: String?) {
            throw UnsafeXmlDtdException("XML unparsed ENTITY declaration rejected")
        }

        override fun notationDecl(name: String?, publicId: String?, systemId: String?) {
            throw UnsafeXmlDtdException("XML NOTATION declaration rejected")
        }

        override fun resolveEntity(publicId: String?, systemId: String?): InputSource {
            throw UnsafeXmlDtdException("External XML entity resolution rejected")
        }

        override fun resolveEntity(
            name: String?,
            publicId: String?,
            baseURI: String?,
            systemId: String?,
        ): InputSource {
            throw UnsafeXmlDtdException("External XML entity resolution rejected")
        }
    }

    private class PresentationSizeSaxHandler : HardenedSaxHandler() {
        var slideCx: Long = 0L
        var slideCy: Long = 0L
        private var sawSldSz = false

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
            if (!sawSldSz && uri == NativePptxCompiler.P_NS && elemName(localName, qName) == "sldSz") {
                sawSldSz = true
                slideCx = attributes?.getValue("cx")?.toLongOrNull() ?: 0L
                slideCy = attributes?.getValue("cy")?.toLongOrNull() ?: 0L
            }
        }
    }

    private class RelsSaxHandler(
        private val relsPartName: String,
        private val baseDir: String,
        private val entriesByLower: Map<String, String>,
        private val errors: MutableList<String>,
    ) : HardenedSaxHandler() {
        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
            if (uri == NativePptxCompiler.REL_NS && elemName(localName, qName) == "Relationship") {
                val targetMode = attributes?.getValue("TargetMode").orEmpty()
                if (targetMode.equals("External", ignoreCase = true)) return
                val target = attributes?.getValue("Target").orEmpty().substringBefore('#')
                val resolved = resolvePosixPath(baseDir, target)
                if (resolved == null) {
                    errors += "Unsafe path traversal in relationship $relsPartName -> $target"
                } else if (resolved.isNotEmpty() && resolved.lowercase(Locale.ROOT) !in entriesByLower) {
                    errors += "Broken relationship $relsPartName -> $target (resolved='$resolved')"
                }
            }
        }
    }

    private class SlideSaxHandler(
        private val slidePartName: String,
        private val slideArea: Double,
    ) : HardenedSaxHandler() {
        private class SpFrame(val depth: Int) {
            var sawCNvSpPr = false
            var isTextBox = false
            var sawDirectSpPr = false
            var directSpPrDepth = -1
            var hasDirectBlipFill = false
            var sawSpPrExt = false
            var extCx: Long? = null
            var extCy: Long? = null
            var sawDirectTxBody = false
            var directTxBodyDepth = -1
            var hasTextRun = false
        }

        private class PicFrame(val depth: Int) {
            var sawDirectSpPr = false
            var directSpPrDepth = -1
            var sawSpPrExt = false
            var extCx: Long? = null
            var extCy: Long? = null
        }

        private var depth = 0
        private val spStack = ArrayDeque<SpFrame>()
        private val picStack = ArrayDeque<PicFrame>()

        private var textBoxes = 0
        private var nativeShapes = 0
        private var imageFilledShapes = 0
        private var pictures = 0
        private var backgrounds = 0
        private var fullCanvasForegroundBitmaps = 0

        override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
            depth++
            val name = elemName(localName, qName)
            if (uri == NativePptxCompiler.P_NS && name == "bg") {
                backgrounds++
            }
            if (uri == NativePptxCompiler.P_NS && name == "sp") {
                spStack.addLast(SpFrame(depth))
                return
            }
            if (uri == NativePptxCompiler.P_NS && name == "pic") {
                pictures++
                picStack.addLast(PicFrame(depth))
                return
            }

            val sp = spStack.lastOrNull()
            if (sp != null) {
                if (!sp.sawCNvSpPr && uri == NativePptxCompiler.P_NS && name == "cNvSpPr") {
                    sp.sawCNvSpPr = true
                    val txBox = attributes?.getValue("txBox")
                    sp.isTextBox = txBox == "1" || txBox == "true"
                }
                if (!sp.sawDirectSpPr && depth == sp.depth + 1 && uri == NativePptxCompiler.P_NS && name == "spPr") {
                    sp.sawDirectSpPr = true
                    sp.directSpPrDepth = depth
                } else if (sp.directSpPrDepth > 0 && depth > sp.directSpPrDepth) {
                    if (depth == sp.directSpPrDepth + 1 && uri == NativePptxCompiler.A_NS && name == "blipFill") {
                        sp.hasDirectBlipFill = true
                    }
                    if (!sp.sawSpPrExt && uri == NativePptxCompiler.A_NS && name == "ext") {
                        sp.sawSpPrExt = true
                        sp.extCx = attributes?.getValue("cx")?.toLongOrNull()
                        sp.extCy = attributes?.getValue("cy")?.toLongOrNull()
                    }
                }
                if (!sp.sawDirectTxBody && depth == sp.depth + 1 && uri == NativePptxCompiler.P_NS && name == "txBody") {
                    sp.sawDirectTxBody = true
                    sp.directTxBodyDepth = depth
                } else if (sp.directTxBodyDepth > 0 && depth > sp.directTxBodyDepth &&
                    uri == NativePptxCompiler.A_NS && name == "t"
                ) {
                    sp.hasTextRun = true
                }
            }

            val pic = picStack.lastOrNull()
            if (pic != null) {
                if (!pic.sawDirectSpPr && depth == pic.depth + 1 && uri == NativePptxCompiler.P_NS && name == "spPr") {
                    pic.sawDirectSpPr = true
                    pic.directSpPrDepth = depth
                } else if (pic.directSpPrDepth > 0 && depth > pic.directSpPrDepth &&
                    !pic.sawSpPrExt && uri == NativePptxCompiler.A_NS && name == "ext"
                ) {
                    pic.sawSpPrExt = true
                    pic.extCx = attributes?.getValue("cx")?.toLongOrNull()
                    pic.extCy = attributes?.getValue("cy")?.toLongOrNull()
                }
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String?) {
            val sp = spStack.lastOrNull()
            if (sp != null) {
                if (depth == sp.directSpPrDepth) sp.directSpPrDepth = -1
                if (depth == sp.directTxBodyDepth) sp.directTxBodyDepth = -1
                if (depth == sp.depth) {
                    spStack.removeLast()
                    if (sp.hasDirectBlipFill) {
                        imageFilledShapes++
                        if (isFullCanvasExtent(sp.extCx, sp.extCy, slideArea)) {
                            fullCanvasForegroundBitmaps++
                        }
                    } else if (!sp.isTextBox) {
                        nativeShapes++
                    }
                    if (sp.hasTextRun) {
                        textBoxes++
                    }
                }
            }
            val pic = picStack.lastOrNull()
            if (pic != null) {
                if (depth == pic.directSpPrDepth) pic.directSpPrDepth = -1
                if (depth == pic.depth) {
                    picStack.removeLast()
                    if (pic.sawDirectSpPr && isFullCanvasExtent(pic.extCx, pic.extCy, slideArea)) {
                        fullCanvasForegroundBitmaps++
                    }
                }
            }
            depth--
        }

        fun toStats(): SlideValidationStats = SlideValidationStats(
            partName = slidePartName,
            textBoxes = textBoxes,
            nativeShapes = nativeShapes,
            imageFilledShapes = imageFilledShapes,
            pictures = pictures,
            backgrounds = backgrounds,
            fullCanvasForegroundBitmaps = fullCanvasForegroundBitmaps,
        )
    }
}
