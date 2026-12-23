// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32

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
    const val XMP_ITXT_KEYWORD = "XML:com.adobe.xmp"
    const val DEFAULT_CREATOR_TOOL = "Harmony On-Device AI"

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
        val safeModel = escapeXml(modelLabel.trim().take(64))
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

            val isExistingXmp = typeStr == "iTXt" && isXmpItxtPayload(pngBytes, dataStart, length)
            if (!isExistingXmp) {
                out.write(pngBytes, pos, 12 + length)
            }

            if (typeStr == "IHDR") {
                sawIhdr = true
                if (!inserted) {
                    out.write(xmpChunk)
                    inserted = true
                }
            } else if (typeStr == "IEND") {
                sawIend = true
                pos = crcStart + 4
                break
            }

            pos = crcStart + 4
            chunkIndex++
        }

        require(sawIhdr && sawIend && inserted) { "PNG missing mandatory IHDR or IEND chunk" }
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
        return runCatching {
            injectTrainedAlgorithmicMedia(bytes, creatorTool = creatorTool, modelLabel = modelLabel)
        }.getOrDefault(bytes)
    }

    /**
     * Atomically injects IPTC XMP provenance into a PNG file on disk via unique sibling `.tmp` + fsync + rename.
     */
    fun injectTrainedAlgorithmicMediaInPlace(
        pngFile: File,
        creatorTool: String = DEFAULT_CREATOR_TOOL,
        modelLabel: String = "",
    ): Boolean {
        if (!pngFile.isFile || pngFile.length() <= 8L) return false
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
            if (!tmp.renameTo(pngFile)) {
                FileOutputStream(pngFile, false).use { fos ->
                    fos.write(updated)
                    fos.fd.sync()
                }
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    /**
     * Structurally verifies a PNG buffer, validating every chunk's CRC32, strict `IHDR`/`IEND`
     * framing, absence of trailing polyglot bytes after `IEND`, and exact uncompressed XMP `iTXt`
     * `iptcExt:DigitalSourceType` provenance outside XML comments.
     */
    fun verifyPngProvenance(pngBytes: ByteArray): VerificationResult {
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
            if (typeStr == "iTXt" && storedCrc == computedCrc) {
                val xmpText = extractUncompressedXmpItxtText(pngBytes, dataStart, length)
                if (xmpText != null) {
                    val uncommented = XML_COMMENT_RE.replace(xmpText, "")
                    if (XMP_DIGITAL_SOURCE_ATTR_RE.containsMatchIn(uncommented) ||
                        XMP_DIGITAL_SOURCE_ELEM_RE.containsMatchIn(uncommented)
                    ) {
                        hasXmpAi = true
                    }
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
        val valid = sawIhdr && sawIend && allCrcsOk && !hasTrailingPolyglot
        return VerificationResult(
            validPng = valid,
            allChunkCrcsValid = allCrcsOk,
            hasTrainedAlgorithmicMediaXmp = hasXmpAi && valid,
            chunkTypes = chunks,
            errorMessage = when {
                hasTrailingPolyglot -> "Trailing data (${pngBytes.size - pos} bytes) after PNG IEND rejected (polyglot guard)"
                valid -> ""
                else -> "Invalid PNG structure or CRC mismatch"
            },
        )
    }

    private const val IHDR_EXPECTED_LENGTH = 13
    private val XML_COMMENT_RE = Regex("<!--[\\s\\S]*?-->")
    private val XMP_DIGITAL_SOURCE_ATTR_RE = Regex(
        """iptcExt:DigitalSourceType\s*=\s*["']http://cv\.iptc\.org/newscodes/digitalsourcetype/trainedAlgorithmicMedia["']""",
    )
    private val XMP_DIGITAL_SOURCE_ELEM_RE = Regex(
        """<iptcExt:DigitalSourceType>\s*http://cv\.iptc\.org/newscodes/digitalsourcetype/trainedAlgorithmicMedia\s*</iptcExt:DigitalSourceType>""",
    )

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

    private fun isXmpItxtPayload(buf: ByteArray, offset: Int, length: Int): Boolean {
        val kw = XMP_ITXT_KEYWORD.toByteArray(Charsets.ISO_8859_1)
        if (length <= kw.size + 4) return false
        for (i in kw.indices) {
            if (buf[offset + i] != kw[i]) return false
        }
        return buf[offset + kw.size] == 0.toByte()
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

    private fun escapeXml(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val code = ch.code
            // Strip illegal XML 1.0 control characters
            if ((code in 0x00..0x08) || code == 0x0B || code == 0x0C || (code in 0x0E..0x1F) || code == 0x7F) {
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
        }
        return sb.toString()
            .replace("?>", "?&gt;")
            .replace("--", "&#45;&#45;")
    }
}
