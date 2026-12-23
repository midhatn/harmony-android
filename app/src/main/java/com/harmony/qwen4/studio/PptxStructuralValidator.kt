// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Faithfully ported from inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — image-to-editable-ppt/scripts/validate_pptx.py).
package com.harmony.qwen4.studio

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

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
 * 1. ZIP readability & required OOXML parts (`[Content_Types].xml`, `_rels/.rels`, `ppt/presentation.xml`).
 * 2. XML well-formedness of every `.xml` and `.rels` part.
 * 3. Relationship target integrity & media existence across all `.rels` parts.
 * 4. Minimum non-zero `requireText`, `requireShapes`, and `requireImages` object counts.
 * 5. Non-full-canvas foreground bitmap crop check (rejects foreground `<p:pic>` / image-filled
 *    `<p:sp>` covering `>= 95%` of slide area so foreground artwork is always physically cropped).
 */
object PptxStructuralValidator {

    private val REQUIRED_PARTS = setOf("[Content_Types].xml", "_rels/.rels", "ppt/presentation.xml")
    private const val FULL_CANVAS_FOREGROUND_THRESHOLD = 0.95
    const val MAX_ZIP_ENTRIES: Int = 512
    const val MAX_TOTAL_UNCOMPRESSED_BYTES: Long = 64L * 1024L * 1024L
    const val MAX_SINGLE_ENTRY_BYTES: Long = 32L * 1024L * 1024L
    private val XML_DOCTYPE_OR_ENTITY_RE = Regex("""(?is)<!\s*(?:DOCTYPE|ENTITY)\b""")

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
        return validateBytes(
            pptxBytes = pptxFile.readBytes(),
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
        val errors = mutableListOf<String>()
        val entries = linkedMapOf<String, ByteArray>()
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
                    if (!entry.isDirectory) {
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
                        entries[entry.name] = baos.toByteArray()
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

        val missing = REQUIRED_PARTS.filter { it !in entries }.sorted()
        if (missing.isNotEmpty()) {
            errors += "Missing required parts: ${missing.joinToString(", ")}"
        }

        val dbf = createHardenedDocumentBuilderFactory()
        val parsedXml = linkedMapOf<String, Document>()
        for (name in entries.keys.sorted()) {
            if (!name.endsWith(".xml") && !name.endsWith(".rels")) continue
            val xmlBytes = entries.getValue(name)
            val xmlSample = decodeXmlForSecurityPreScan(xmlBytes)
            if (XML_DOCTYPE_OR_ENTITY_RE.containsMatchIn(xmlSample)) {
                errors += "Unsafe XML DOCTYPE/ENTITY declaration rejected in $name"
                continue
            }
            try {
                val doc = dbf.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
                parsedXml[name] = doc
            } catch (t: Throwable) {
                errors += "Malformed XML $name: ${t.message ?: t.javaClass.simpleName}"
            }
        }

        // Verify every internal relationship target resolves to a real part in the ZIP
        for ((name, doc) in parsedXml) {
            if (!name.endsWith(".rels")) continue
            val source = sourceForRels(name)
            val baseDir = source.substringBeforeLast('/', "")
            val relNodes = doc.getElementsByTagNameNS(NativePptxCompiler.REL_NS, "Relationship")
            for (i in 0 until relNodes.length) {
                val el = relNodes.item(i) as Element
                if (el.getAttribute("TargetMode") == "External") continue
                val target = el.getAttribute("Target").substringBefore('#')
                val resolved = resolvePosixPath(baseDir, target)
                if (resolved.isNotEmpty() && resolved !in entries) {
                    errors += "Broken relationship $name -> $target (resolved='$resolved')"
                }
            }
        }

        // Read slide dimensions from presentation.xml for foreground full-canvas crop check
        var slideCx = 0L
        var slideCy = 0L
        parsedXml["ppt/presentation.xml"]?.let { presDoc ->
            val szNodes = presDoc.getElementsByTagNameNS(NativePptxCompiler.P_NS, "sldSz")
            if (szNodes.length > 0) {
                val szEl = szNodes.item(0) as Element
                slideCx = szEl.getAttribute("cx").toLongOrNull() ?: 0L
                slideCy = szEl.getAttribute("cy").toLongOrNull() ?: 0L
            }
        }
        val slideArea = slideCx.toDouble() * slideCy.toDouble()

        val slideParts = entries.keys
            .filter { it.startsWith("ppt/slides/slide") && it.endsWith(".xml") && "/_rels/" !in it }
            .sorted()
        if (slideParts.isEmpty()) {
            errors += "No slide XML parts found"
        }

        val stats = mutableListOf<SlideValidationStats>()
        for (slideName in slideParts) {
            val doc = parsedXml[slideName] ?: continue
            var textBoxes = 0
            var nativeShapes = 0
            var imageFilledShapes = 0
            var fullCanvasFgBitmaps = 0

            val spNodes = doc.getElementsByTagNameNS(NativePptxCompiler.P_NS, "sp")
            for (i in 0 until spNodes.length) {
                val sp = spNodes.item(i) as Element
                val cNvSpPr = firstDescendant(sp, NativePptxCompiler.P_NS, "cNvSpPr")
                val isTextBox = cNvSpPr?.getAttribute("txBox") in setOf("1", "true")
                val spPr = firstDirectChild(sp, NativePptxCompiler.P_NS, "spPr")
                val isImageFill = spPr != null && firstDirectChild(spPr, NativePptxCompiler.A_NS, "blipFill") != null
                if (isImageFill) {
                    imageFilledShapes++
                    if (isFullCanvasExtent(spPr, slideArea)) fullCanvasFgBitmaps++
                } else if (!isTextBox) {
                    nativeShapes++
                }
                val txBody = firstDirectChild(sp, NativePptxCompiler.P_NS, "txBody")
                if (txBody != null && txBody.getElementsByTagNameNS(NativePptxCompiler.A_NS, "t").length > 0) {
                    textBoxes++
                }
            }

            val picNodes = doc.getElementsByTagNameNS(NativePptxCompiler.P_NS, "pic")
            val picCount = picNodes.length
            for (i in 0 until picCount) {
                val pic = picNodes.item(i) as Element
                val spPr = firstDirectChild(pic, NativePptxCompiler.P_NS, "spPr")
                if (spPr != null && isFullCanvasExtent(spPr, slideArea)) {
                    fullCanvasFgBitmaps++
                }
            }

            val bgCount = doc.getElementsByTagNameNS(NativePptxCompiler.P_NS, "bg").length
            if (rejectFullCanvasForegroundBitmap && fullCanvasFgBitmaps > 0) {
                errors += "Slide $slideName contains $fullCanvasFgBitmaps full-canvas foreground bitmap(s); foreground artwork MUST be physically cropped"
            }

            stats += SlideValidationStats(
                partName = slideName,
                textBoxes = textBoxes,
                nativeShapes = nativeShapes,
                imageFilledShapes = imageFilledShapes,
                pictures = picCount,
                backgrounds = bgCount,
                fullCanvasForegroundBitmaps = fullCanvasFgBitmaps,
            )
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

    private fun createHardenedDocumentBuilderFactory(): DocumentBuilderFactory =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { isXIncludeAware = false }
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }

    private fun decodeXmlForSecurityPreScan(bytes: ByteArray): String {
        val charset = when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> Charsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> Charsets.UTF_16BE
            bytes.size >= 4 && bytes[0] == 0x00.toByte() && bytes[1] == '<'.code.toByte() -> Charsets.UTF_16BE
            bytes.size >= 4 && bytes[0] == '<'.code.toByte() && bytes[1] == 0x00.toByte() -> Charsets.UTF_16LE
            else -> Charsets.UTF_8
        }
        return String(bytes, 0, minOf(bytes.size, 64 * 1024), charset)
    }

    private fun isFullCanvasExtent(spPr: Element?, slideArea: Double): Boolean {
        if (spPr == null || slideArea <= 0.0) return false
        val ext = firstDescendant(spPr, NativePptxCompiler.A_NS, "ext") ?: return false
        val cx = ext.getAttribute("cx").toLongOrNull() ?: return false
        val cy = ext.getAttribute("cy").toLongOrNull() ?: return false
        val frac = (cx.toDouble() * cy.toDouble()) / slideArea
        return frac >= FULL_CANVAS_FOREGROUND_THRESHOLD
    }

    private fun firstDirectChild(parent: Element, ns: String, localName: String): Element? {
        var child = parent.firstChild
        while (child != null) {
            if (child is Element && child.namespaceURI == ns && child.localName == localName) {
                return child
            }
            child = child.nextSibling
        }
        return null
    }

    private fun firstDescendant(parent: Element, ns: String, localName: String): Element? {
        val list = parent.getElementsByTagNameNS(ns, localName)
        return if (list.length > 0) list.item(0) as Element else null
    }

    private fun sourceForRels(relsPartName: String): String {
        if (relsPartName == "_rels/.rels") return ""
        val marker = "/_rels/"
        val idx = relsPartName.indexOf(marker)
        if (idx < 0 || !relsPartName.endsWith(".rels")) return ""
        val before = relsPartName.substring(0, idx)
        val after = relsPartName.substring(idx + marker.length).removeSuffix(".rels")
        return if (before.isEmpty()) after else "$before/$after"
    }

    private fun resolvePosixPath(baseDir: String, target: String): String {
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
                ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(part)
            }
        }
        return stack.joinToString("/")
    }
}
