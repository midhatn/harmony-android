// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import kotlinx.coroutines.CancellationException
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.CRC32
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Pure-Kotlin, zero-dependency PNG `iTXt` XMP provenance writer aligned with Google Play's
 * AI-Generated Content policy and IPTC Photo Metadata Standard.
 *
 * Embeds a CRC32-verified `iTXt` XMP packet setting:
 *   `iptcExt:DigitalSourceType = http://cv.iptc.org/newscodes/digitalsourcetype/trainedAlgorithmicMedia`
 * immediately after `IHDR` without re-encoding pixels and without writing user prompts or PII.
 */
object PngProvenanceWriter {

    const val IPTC_DIGITAL_SOURCE_TYPE_AI =
        "http://cv.iptc.org/newscodes/digitalsourcetype/trainedAlgorithmicMedia"
    const val IPTC_EXT_NAMESPACE = "http://iptc.org/std/Iptc4xmpExt/2008-02-29/"
    const val RDF_NAMESPACE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
    const val XMP_ITXT_KEYWORD = "XML:com.adobe.xmp"
    const val DEFAULT_CREATOR_TOOL = "Harmony On-Device AI"
    const val MAX_PNG_BYTES: Long = 64L * 1024L * 1024L
    private const val MAX_XMP_PACKET_CHARS: Int = 1_048_576

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    data class VerificationResult(
        val validPng: Boolean,
        val allChunkCrcsValid: Boolean,
        val hasTrainedAlgorithmicMediaXmp: Boolean,
        val chunkTypes: List<String> = emptyList(),
        val errorMessage: String = "",
    )

    fun isPngBytes(bytes: ByteArray): Boolean {
        if (bytes.size < PNG_SIGNATURE.size) return false
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i]) return false
        }
        return true
    }

    /**
     * Builds the minimal standards-compliant XMP RDF packet carrying IPTC `DigitalSourceType`.
     * Strictly contains zero user prompt text, zero device identifiers, and zero PII.
     */
    fun buildXmpPacket(
        creatorTool: String = DEFAULT_CREATOR_TOOL,
        modelLabel: String = "",
    ): String {
        val safeTool = escapeXml(creatorTool.ifBlank { DEFAULT_CREATOR_TOOL })
        val safeModel = escapeXml(takeUtf16Safe(modelLabel.trim(), 64))
        val descAttr = if (safeModel.isNotEmpty()) {
            " dc:description=\"Generated locally by $safeModel\""
        } else {
            ""
        }
        return buildString {
            append("<?xpacket begin=\"\uFEFF\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>\n")
            append("<x:xmpmeta xmlns:x=\"adobe:ns:meta/\">\n")
            append(" <rdf:RDF xmlns:rdf=\"http://www.w3.org/1999/02/22-rdf-syntax-ns#\">\n")
            append("  <rdf:Description rdf:about=\"\"")
            append(" xmlns:xmp=\"http://ns.adobe.com/xap/1.0/\"")
            append(" xmlns:dc=\"http://purl.org/dc/elements/1.1/\"")
            append(" xmlns:iptcExt=\"http://iptc.org/std/Iptc4xmpExt/2008-02-29/\"")
            append(" xmp:CreatorTool=\"").append(safeTool).append('"')
            append(" iptcExt:DigitalSourceType=\"").append(IPTC_DIGITAL_SOURCE_TYPE_AI).append('"')
            append(descAttr)
            append("/>\n")
            append(" </rdf:RDF>\n")
            append("</x:xmpmeta>\n")
            append("<?xpacket end=\"r\"?>")
        }
    }

    /**
     * Injects (or replaces) the `XML:com.adobe.xmp` `iTXt` chunk with IPTC `trainedAlgorithmicMedia`
     * right after `IHDR`. Returns a valid PNG byte array with exact IEEE CRC32 checksums.
     *
     * Throws [IllegalArgumentException] if [pngBytes] is not a structurally valid PNG.
     */
    fun injectTrainedAlgorithmicMedia(
        pngBytes: ByteArray,
        creatorTool: String = DEFAULT_CREATOR_TOOL,
        modelLabel: String = "",
    ): ByteArray {
        require(pngBytes.size.toLong() <= MAX_PNG_BYTES) {
            "PNG payload exceeds ${MAX_PNG_BYTES / (1024L * 1024L)} MiB safety cap (${pngBytes.size} bytes)"
        }
        require(isPngBytes(pngBytes)) { "Input bytes do not start with a valid 8-byte PNG signature" }

        val out = ByteArrayOutputStream(pngBytes.size + 768)
        out.write(PNG_SIGNATURE)

        val xmpChunk = buildItxtChunk(
            keyword = XMP_ITXT_KEYWORD,
            utf8Text = buildXmpPacket(creatorTool = creatorTool, modelLabel = modelLabel),
        )

        var pos = PNG_SIGNATURE.size
        var inserted = false
        var sawIhdr = false
        var sawIdat = false
        var sawIend = false
        var chunkIndex = 0

        while (pos + 12 <= pngBytes.size) {
            val length = readIntBe(pngBytes, pos)
            if (length < 0 || pos.toLong() + 12L + length.toLong() > pngBytes.size.toLong()) {
                throw IllegalArgumentException("Truncated or malformed PNG chunk at offset $pos")
            }
            if (!isValidChunkType(pngBytes, pos + 4)) {
                throw IllegalArgumentException("Invalid non-ASCII PNG chunk type at offset $pos")
            }
            val typeStr = String(pngBytes, pos + 4, 4, Charsets.US_ASCII)
            if (chunkIndex == 0 && typeStr != "IHDR") {
                throw IllegalArgumentException("PNG must start with IHDR chunk, found $typeStr")
            }
            if (typeStr == "IHDR") {
                if (sawIhdr || length != IHDR_EXPECTED_LENGTH) {
                    throw IllegalArgumentException("Duplicate or invalid-length IHDR chunk ($length bytes)")
                }
            }
            if (typeStr == "IEND" && length != 0) {
                throw IllegalArgumentException("Non-empty IEND chunk ($length bytes) rejected")
            }
            val dataStart = pos + 8
            val crcStart = dataStart + length
            val storedCrc = readIntBe(pngBytes, crcStart)
            val computedCrc = computeChunkCrc(pngBytes, pos + 4, 4 + length)
            if (storedCrc != computedCrc) {
                throw IllegalArgumentException("Invalid CRC32 on PNG chunk $typeStr at offset $pos")
            }

            // Strip any prior iTXt, tEXt, or zTXt XMP chunks so conflicting legacy XMP cannot linger.
            val isExistingXmp = when (typeStr) {
                "iTXt" -> isXmpItxtPayload(pngBytes, dataStart, length)
                "tEXt", "zTXt" -> hasXmpKeywordPrefix(pngBytes, dataStart, length)
                else -> false
            }
            if (!isExistingXmp) {
                out.write(pngBytes, pos, 12 + length)
            }

            if (typeStr == "IHDR") {
                sawIhdr = true
                if (!inserted) {
                    out.write(xmpChunk)
                    inserted = true
                }
            } else if (typeStr == "IDAT") {
                sawIdat = true
            } else if (typeStr == "IEND") {
                sawIend = true
                pos = crcStart + 4
                break
            }

            pos = crcStart + 4
            chunkIndex++
        }

        require(sawIhdr && sawIdat && sawIend && inserted) {
            "PNG missing mandatory IHDR, IDAT, or IEND chunk"
        }
        require(pos == pngBytes.size) { "Rejected trailing polyglot data (${pngBytes.size - pos} bytes) after PNG IEND" }
        return out.toByteArray()
    }

    /**
     * Convenience wrapper that ensures PNG bytes carry IPTC `trainedAlgorithmicMedia` provenance
     * if they are valid PNG bytes, returning the original bytes untouched for non-PNG payloads.
     */
    fun ensureTrainedAlgorithmicMediaIfPng(
        bytes: ByteArray,
        creatorTool: String = DEFAULT_CREATOR_TOOL,
        modelLabel: String = "",
    ): ByteArray {
        if (!isPngBytes(bytes)) return bytes
        return try {
            injectTrainedAlgorithmicMedia(bytes, creatorTool = creatorTool, modelLabel = modelLabel)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Error) {
            throw err
        } catch (_: Throwable) {
            bytes
        }
    }

    /**
     * Atomically injects IPTC XMP provenance into a PNG file on disk via unique sibling `.tmp` + fsync + atomic rename,
     * never destructively truncating [pngFile] if the rename fails.
     */
    fun injectTrainedAlgorithmicMediaInPlace(
        pngFile: File,
        creatorTool: String = DEFAULT_CREATOR_TOOL,
        modelLabel: String = "",
    ): Boolean {
        val len = pngFile.length()
        if (!pngFile.isFile || len <= 8L || len > MAX_PNG_BYTES) return false
        val tmp = File(pngFile.parentFile ?: File("."), "${pngFile.name}.${UUID.randomUUID()}.xmp.tmp")
        return try {
            val updated = injectTrainedAlgorithmicMedia(
                pngBytes = pngFile.readBytes(),
                creatorTool = creatorTool,
                modelLabel = modelLabel,
            )
            FileOutputStream(tmp, false).use { fos ->
                fos.write(updated)
                fos.fd.sync()
            }
            moveAtomicallyWithoutDestructiveOverwrite(tmp, pngFile)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Error) {
            throw err
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    internal fun moveAtomicallyWithoutDestructiveOverwrite(tmp: File, dest: File): Boolean {
        val srcPath = tmp.toPath()
        val dstPath = dest.toPath()
        return try {
            Files.move(
                srcPath,
                dstPath,
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
            true
        } catch (_: AtomicMoveNotSupportedException) {
            try {
                Files.move(srcPath, dstPath, StandardCopyOption.REPLACE_EXISTING)
                true
            } catch (_: Exception) {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Structurally verifies a PNG buffer, validating every chunk's CRC32, strict `IHDR`/`IDAT`/`IEND`
     * framing, 64 MiB size cap, absence of trailing polyglot bytes after `IEND`, and exact
     * namespace-validated uncompressed XMP `iTXt` `iptcExt:DigitalSourceType` provenance outside
     * XML comments and CDATA sections.
     */
    fun verifyPngProvenance(pngBytes: ByteArray): VerificationResult {
        if (pngBytes.size.toLong() > MAX_PNG_BYTES) {
            return VerificationResult(
                validPng = false,
                allChunkCrcsValid = false,
                hasTrainedAlgorithmicMediaXmp = false,
                errorMessage = "PNG payload exceeds ${MAX_PNG_BYTES / (1024L * 1024L)} MiB safety cap (${pngBytes.size} bytes)",
            )
        }
        if (!isPngBytes(pngBytes)) {
            return VerificationResult(
                validPng = false,
                allChunkCrcsValid = false,
                hasTrainedAlgorithmicMediaXmp = false,
                errorMessage = "Missing 8-byte PNG signature",
            )
        }
        val chunks = mutableListOf<String>()
        var allCrcsOk = true
        var hasXmpAi = false
        var sawIhdr = false
        var sawIdat = false
        var sawIend = false
        var pos = PNG_SIGNATURE.size
        var chunkIndex = 0

        while (pos + 12 <= pngBytes.size) {
            val length = readIntBe(pngBytes, pos)
            if (length < 0 || pos.toLong() + 12L + length.toLong() > pngBytes.size.toLong()) {
                return VerificationResult(
                    validPng = false,
                    allChunkCrcsValid = false,
                    hasTrainedAlgorithmicMediaXmp = hasXmpAi,
                    chunkTypes = chunks,
                    errorMessage = "Malformed chunk length at offset $pos",
                )
            }
            if (!isValidChunkType(pngBytes, pos + 4)) {
                return VerificationResult(
                    validPng = false,
                    allChunkCrcsValid = false,
                    hasTrainedAlgorithmicMediaXmp = hasXmpAi,
                    chunkTypes = chunks,
                    errorMessage = "Invalid non-ASCII chunk type at offset $pos",
                )
            }
            val typeStr = String(pngBytes, pos + 4, 4, Charsets.US_ASCII)
            if (chunkIndex == 0 && typeStr != "IHDR") {
                return VerificationResult(
                    validPng = false,
                    allChunkCrcsValid = allCrcsOk,
                    hasTrainedAlgorithmicMediaXmp = hasXmpAi,
                    chunkTypes = chunks,
                    errorMessage = "First chunk must be IHDR, found $typeStr",
                )
            }
            if (typeStr == "IHDR" && (sawIhdr || length != IHDR_EXPECTED_LENGTH)) {
                return VerificationResult(
                    validPng = false,
                    allChunkCrcsValid = allCrcsOk,
                    hasTrainedAlgorithmicMediaXmp = hasXmpAi,
                    chunkTypes = chunks,
                    errorMessage = "Duplicate or malformed IHDR chunk",
                )
            }
            if (typeStr == "IEND" && length != 0) {
                return VerificationResult(
                    validPng = false,
                    allChunkCrcsValid = allCrcsOk,
                    hasTrainedAlgorithmicMediaXmp = hasXmpAi,
                    chunkTypes = chunks,
                    errorMessage = "Non-empty IEND chunk rejected (polyglot guard)",
                )
            }
            chunks += typeStr
            val dataStart = pos + 8
            val crcStart = dataStart + length
            val storedCrc = readIntBe(pngBytes, crcStart)
            val computedCrc = computeChunkCrc(pngBytes, pos + 4, 4 + length)
            if (storedCrc != computedCrc) {
                allCrcsOk = false
            }
            if (typeStr == "IHDR") sawIhdr = true
            if (typeStr == "IDAT") sawIdat = true
            if (typeStr == "iTXt" && storedCrc == computedCrc) {
                val xmpText = extractUncompressedXmpItxtText(pngBytes, dataStart, length)
                if (xmpText != null && verifyXmpHasTrainedAlgorithmicMedia(xmpText)) {
                    hasXmpAi = true
                }
            }
            if (typeStr == "IEND") {
                sawIend = true
                pos = crcStart + 4
                break
            }
            pos = crcStart + 4
            chunkIndex++
        }

        val hasTrailingPolyglot = sawIend && pos != pngBytes.size
        val valid = sawIhdr && sawIdat && sawIend && allCrcsOk && !hasTrailingPolyglot
        return VerificationResult(
            validPng = valid,
            allChunkCrcsValid = allCrcsOk,
            hasTrainedAlgorithmicMediaXmp = hasXmpAi && valid,
            chunkTypes = chunks,
            errorMessage = when {
                hasTrailingPolyglot -> "Trailing data (${pngBytes.size - pos} bytes) after PNG IEND rejected (polyglot guard)"
                !sawIdat -> "PNG missing mandatory IDAT chunk"
                valid -> ""
                else -> "Invalid PNG structure or CRC mismatch"
            },
        )
    }

    private const val IHDR_EXPECTED_LENGTH = 13
    private val XML_DOCTYPE_OR_ENTITY_RE = Regex("""<!(?:DOCTYPE|ENTITY)\b""", RegexOption.IGNORE_CASE)

    /**
     * Parses the XMP packet with a hardened, XXE-disabled, namespace-aware XML DOM parser so:
     * - XML comments (`<!-- ... -->`) and `<![CDATA[...]]>` payloads cannot spoof provenance.
     * - `iptcExt:DigitalSourceType` MUST be bound to the authoritative IPTC extension namespace
     *   (`http://iptc.org/std/Iptc4xmpExt/2008-02-29/`) on an `<rdf:Description>` element.
     */
    internal fun verifyXmpHasTrainedAlgorithmicMedia(xmpText: String): Boolean {
        if (xmpText.isBlank() || xmpText.length > MAX_XMP_PACKET_CHARS) return false
        if (XML_DOCTYPE_OR_ENTITY_RE.containsMatchIn(xmpText)) return false
        val cleaned = xmpText.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (cleaned.isEmpty()) return false
        return try {
            val dbf = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isXIncludeAware = false
                isExpandEntityReferences = false
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            }
            val builder = dbf.newDocumentBuilder()
            builder.setErrorHandler(
                object : org.xml.sax.ErrorHandler {
                    override fun warning(exception: org.xml.sax.SAXParseException) {}
                    override fun error(exception: org.xml.sax.SAXParseException) = throw exception
                    override fun fatalError(exception: org.xml.sax.SAXParseException) = throw exception
                },
            )
            val doc = builder.parse(InputSource(StringReader(cleaned)))
            val descriptions = doc.getElementsByTagNameNS(RDF_NAMESPACE, "Description")
            for (i in 0 until descriptions.length) {
                val desc = descriptions.item(i) as? Element ?: continue
                if (desc.hasAttributeNS(IPTC_EXT_NAMESPACE, "DigitalSourceType")) {
                    val attrVal = desc.getAttributeNS(IPTC_EXT_NAMESPACE, "DigitalSourceType").trim()
                    if (attrVal == IPTC_DIGITAL_SOURCE_TYPE_AI) return true
                }
                var child = desc.firstChild
                while (child != null) {
                    if (child.nodeType == Node.ELEMENT_NODE &&
                        child.namespaceURI == IPTC_EXT_NAMESPACE &&
                        child.localName == "DigitalSourceType"
                    ) {
                        val textBuf = StringBuilder()
                        var hasCdata = false
                        var textNode = child.firstChild
                        while (textNode != null) {
                            when (textNode.nodeType) {
                                Node.TEXT_NODE -> textBuf.append(textNode.nodeValue.orEmpty())
                                Node.CDATA_SECTION_NODE -> hasCdata = true
                            }
                            textNode = textNode.nextSibling
                        }
                        if (!hasCdata && textBuf.toString().trim() == IPTC_DIGITAL_SOURCE_TYPE_AI) {
                            return true
                        }
                    }
                    child = child.nextSibling
                }
            }
            false
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Error) {
            throw err
        } catch (_: Throwable) {
            false
        }
    }

    private fun isValidChunkType(buf: ByteArray, offset: Int): Boolean {
        for (i in 0 until 4) {
            val b = buf[offset + i].toInt() and 0xFF
            val isUpper = b in 'A'.code..'Z'.code
            val isLower = b in 'a'.code..'z'.code
            if (!isUpper && !isLower) return false
        }
        return true
    }

    private fun extractUncompressedXmpItxtText(buf: ByteArray, offset: Int, length: Int): String? {
        if (!isXmpItxtPayload(buf, offset, length)) return null
        val kwLen = XMP_ITXT_KEYWORD.length
        val end = offset + length
        val flagPos = offset + kwLen + 1 // right after keyword + NUL
        if (flagPos + 3 >= end) return null
        val compressionFlag = buf[flagPos].toInt() and 0xFF
        val compressionMethod = buf[flagPos + 1].toInt() and 0xFF
        if (compressionFlag != 0 || compressionMethod != 0) return null
        // Advance past language tag NUL and translated keyword NUL
        var p = flagPos + 2
        while (p < end && buf[p] != 0.toByte()) p++
        if (p >= end) return null
        p++ // skip language tag NUL
        while (p < end && buf[p] != 0.toByte()) p++
        if (p >= end) return null
        p++ // skip translated keyword NUL
        if (p >= end) return null
        return String(buf, p, end - p, Charsets.UTF_8)
    }

    private fun buildItxtChunk(keyword: String, utf8Text: String): ByteArray {
        val keywordBytes = keyword.toByteArray(Charsets.ISO_8859_1)
        val textBytes = utf8Text.toByteArray(Charsets.UTF_8)
        // PNG iTXt payload: keyword + NUL + compressionFlag(0) + compressionMethod(0) + lang("") + NUL + translatedKeyword("") + NUL + utf8Text
        val payloadLen = keywordBytes.size + 5 + textBytes.size
        val buf = ByteBuffer.allocate(12 + payloadLen).order(ByteOrder.BIG_ENDIAN)
        buf.putInt(payloadLen)
        val typeBytes = "iTXt".toByteArray(Charsets.US_ASCII)
        buf.put(typeBytes)
        buf.put(keywordBytes)
        buf.put(0) // NUL terminator after keyword
        buf.put(0) // compression flag = 0 (uncompressed)
        buf.put(0) // compression method = 0
        buf.put(0) // empty language tag NUL
        buf.put(0) // empty translated keyword NUL
        buf.put(textBytes)
        val arr = buf.array()
        val crc = computeChunkCrc(arr, 4, 4 + payloadLen)
        buf.putInt(crc)
        return arr
    }

    private fun hasXmpKeywordPrefix(buf: ByteArray, offset: Int, length: Int): Boolean {
        val kw = XMP_ITXT_KEYWORD.toByteArray(Charsets.ISO_8859_1)
        if (length <= kw.size) return false
        for (i in kw.indices) {
            if (buf[offset + i] != kw[i]) return false
        }
        return buf[offset + kw.size] == 0.toByte()
    }

    private fun isXmpItxtPayload(buf: ByteArray, offset: Int, length: Int): Boolean {
        val kw = XMP_ITXT_KEYWORD.toByteArray(Charsets.ISO_8859_1)
        if (length <= kw.size + 4) return false
        return hasXmpKeywordPrefix(buf, offset, length)
    }

    private fun readIntBe(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 24) or
            ((buf[offset + 1].toInt() and 0xFF) shl 16) or
            ((buf[offset + 2].toInt() and 0xFF) shl 8) or
            (buf[offset + 3].toInt() and 0xFF)

    private fun computeChunkCrc(buf: ByteArray, offset: Int, length: Int): Int {
        val crc = CRC32()
        crc.update(buf, offset, length)
        return crc.value.toInt()
    }

    internal fun takeUtf16Safe(input: String, maxUnits: Int): String {
        if (input.length <= maxUnits) return input
        if (maxUnits <= 0) return ""
        var end = maxUnits
        if (Character.isHighSurrogate(input[end - 1]) && Character.isLowSurrogate(input[end])) {
            end--
        }
        return input.substring(0, end)
    }

    private fun escapeXml(input: String): String {
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val ch = input[i]
            val code = ch.code
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 < input.length && Character.isLowSurrogate(input[i + 1])) {
                    sb.append(ch)
                    sb.append(input[i + 1])
                    i += 2
                } else {
                    i++
                }
                continue
            }
            if (Character.isLowSurrogate(ch)) {
                i++
                continue
            }
            // Strip illegal XML 1.0 control characters and non-characters 0xFFFE / 0xFFFF
            if ((code in 0x00..0x08) ||
                code == 0x0B ||
                code == 0x0C ||
                (code in 0x0E..0x1F) ||
                code == 0x7F ||
                code == 0xFFFE ||
                code == 0xFFFF
            ) {
                i++
                continue
            }
            when (ch) {
                '&' -> sb.append("&amp;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                else -> sb.append(ch)
            }
            i++
        }
        return sb.toString()
            .replace("?>", "?&gt;")
            .replace("--", "&#45;&#45;")
    }
}
