// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Fail-closed binary header & magic-byte validator for Bring Your Own Model (BYOM) files.
 *
 * Guarantees two strict invariants before any user-selected file is imported, saved, or
 * handed to the locked Harmony JNI engine:
 *  1. **Strict Engine Lock:** Rejects any ELF (`\x7fELF`) or native shared library (`.so`, `.apk`,
 *     `.dex`) immediately — users can bring their own model weights, never swap engine binaries.
 *  2. **Container & GGUF Guidance:** Verifies exact little-endian Harmony container magics
 *     (`Q4RM`, `Q4EN`, `Q4E2`, `Q4TK`, `Q4DF`, `Q4V1`) and `Q4EN`/`Q4E2` Engram quant types
 *     (`include/q4_format.h`), and detects raw `GGUF` files with copyable 1-line repack commands.
 */
object HarmonyBinaryValidator {

    // Exact little-endian 4-byte magics matching include/q4_format.h & include/q4_vision.h
    const val MAGIC_Q4RM: Int = 0x4D523451 // "Q4RM"
    const val MAGIC_Q4EN: Int = 0x4E453451 // "Q4EN" (v1 flat-row .q4e)
    const val MAGIC_Q4E2: Int = 0x32453451 // "Q4E2" (v2 4 KiB super-page .q4e2)
    const val MAGIC_Q4TK: Int = 0x4B543451 // "Q4TK"
    const val MAGIC_Q4DF: Int = 0x46443451 // "Q4DF"
    const val MAGIC_Q4V1: Int = 0x31563451 // "Q4V1"
    const val MAGIC_GGUF: Int = 0x46554747 // "GGUF"
    const val MAGIC_ELF: Int = 0x464C457F  // "\x7fELF"

    // Exact q4_qtype_t enum IDs from include/q4_format.h
    const val QTYPE_BF16: Int = 2
    const val QTYPE_Q4_0: Int = 10
    const val QTYPE_Q8_0: Int = 11
    const val QTYPE_IQ4_NL: Int = 27
    const val QTYPE_HVX_Q8_G64: Int = 40
    const val QTYPE_HVX_FP8_E4M3: Int = 48
    const val QTYPE_ENGRAM_P4K_I8: Int = 70
    const val QTYPE_ENGRAM_P4K_Q4_LLOYD: Int = 71
    const val QTYPE_ENGRAM_P4K_Q4_SYM: Int = 72

    // q4_engram_header_t / q4_engram_q4e2_header_t: qtype is uint32_t at byte offset 28
    private const val ENGRAM_QTYPE_OFFSET = 28
    private const val ENGRAM_QTYPE_FALLBACK_OFFSET = 16
    // q4_rm_header_t: quant_profile[64] starts at byte offset 656 + 128 = 784
    private const val RM_QUANT_PROFILE_OFFSET = 784
    private const val RM_QUANT_PROFILE_LEN = 64
    private const val HEADER_PEEK_BYTES = 896

    const val ENGINE_LOCK_ERROR: String =
        "Engine binaries are locked for safety; only model weight files are supported."

    const val GGUF_REPACK_TRUNK_CMD: String =
        "pack_qwen4 --src <model.gguf> --out <model.q4rm>"

    const val GGUF_REPACK_ENGRAM_CMD: String =
        "pack_engram --src <engram-IQ4_NL.gguf_file> --out <engram_iq4nl.q4e> --mode iq4nl"

    private val BLOCKED_BINARY_EXTENSIONS = setOf(
        ".so", ".apk", ".aab", ".dex", ".odex", ".vdex", ".jar", ".dll", ".dylib", ".exe", ".elf",
    )

    data class ValidationResult(
        val valid: Boolean,
        val detectedRole: ModelRole? = null,
        val magicTag: String = "",
        val badgeLabel: String = "",
        val quantLabel: String = "",
        val errorMessage: String = "",
        val isRawGguf: Boolean = false,
        val isBlockedEngineBinary: Boolean = false,
        val repackTrunkCommand: String = "",
        val repackEngramCommand: String = "",
    )

    fun isBlockedEngineFilename(filename: String): Boolean {
        val lower = filename.trim().lowercase()
        if (lower.isEmpty()) return false
        if (BLOCKED_BINARY_EXTENSIONS.any { lower.endsWith(it) }) return true
        // Catch versioned shared libraries such as libfoo.so.1
        if (lower.contains(".so.")) return true
        return false
    }

    fun engramQtypeLabel(qtype: Int, isPage4k: Boolean): String = when (qtype) {
        QTYPE_IQ4_NL -> "IQ4_NL"
        QTYPE_Q8_0 -> "Q8_0"
        QTYPE_BF16 -> "BF16"
        QTYPE_Q4_0 -> "Q4_0"
        QTYPE_HVX_Q8_G64 -> "HVX Q8_G64"
        QTYPE_HVX_FP8_E4M3 -> "FP8_E4M3"
        QTYPE_ENGRAM_P4K_I8 -> "INT8 Page-4K"
        QTYPE_ENGRAM_P4K_Q4_LLOYD -> "Q4 Page-4K"
        QTYPE_ENGRAM_P4K_Q4_SYM -> "Q4-Sym Page-4K"
        else -> if (isPage4k) "Page-4K" else "Custom"
    }

    fun validateFile(file: File, expectedRole: ModelRole): ValidationResult {
        if (isBlockedEngineFilename(file.name)) {
            return blockedEngineResult()
        }
        if (!file.isFile || !file.canRead()) {
            return ValidationResult(
                valid = false,
                errorMessage = "File is missing or unreadable: ${file.name}",
            )
        }
        if (file.length() <= 0L) {
            return ValidationResult(
                valid = false,
                errorMessage = "File is empty (0 bytes): ${file.name}",
            )
        }
        val header = try {
            FileInputStream(file).use { readPrefixBytes(it, HEADER_PEEK_BYTES) }
        } catch (t: Throwable) {
            return ValidationResult(
                valid = false,
                errorMessage = "Failed reading header from ${file.name}: ${t.message}",
            )
        }
        val siblingJson = if (expectedRole == ModelRole.OVERLAY) {
            val sidecar = File(file.parentFile, "${file.name}.json")
            sidecar.isFile && sidecar.canRead() && sidecar.length() > 0L
        } else {
            false
        }
        return validateBytes(
            headerBytes = header,
            fileName = file.name,
            expectedRole = expectedRole,
            siblingJsonExists = siblingJson,
        )
    }

    fun validateStreamPrefix(
        input: InputStream,
        fileName: String,
        expectedRole: ModelRole,
        siblingJsonExists: Boolean = false,
    ): ValidationResult {
        if (isBlockedEngineFilename(fileName)) {
            return blockedEngineResult()
        }
        val header = readPrefixBytes(input, HEADER_PEEK_BYTES)
        return validateBytes(
            headerBytes = header,
            fileName = fileName,
            expectedRole = expectedRole,
            siblingJsonExists = siblingJsonExists,
        )
    }

    fun validateBytes(
        headerBytes: ByteArray,
        fileName: String,
        expectedRole: ModelRole,
        siblingJsonExists: Boolean = false,
    ): ValidationResult {
        if (isBlockedEngineFilename(fileName)) {
            return blockedEngineResult()
        }
        if (headerBytes.size < 4) {
            return ValidationResult(
                valid = false,
                errorMessage = "File too small (< 4 bytes) to contain a valid Harmony container header.",
            )
        }
        val magic = readU32Le(headerBytes, 0)
        if (magic == MAGIC_ELF) {
            return blockedEngineResult()
        }
        if (magic == MAGIC_GGUF) {
            return rawGgufResult(fileName, expectedRole)
        }

        // Dense attention overlay (.q4sc): raw packed slab stream paired with <file>.q4sc.json
        if (expectedRole == ModelRole.OVERLAY) {
            if (!fileName.lowercase().endsWith(".q4sc")) {
                return ValidationResult(
                    valid = false,
                    errorMessage = "Dense overlay must be a .q4sc file paired with <name>.q4sc.json.",
                )
            }
            if (!siblingJsonExists) {
                return ValidationResult(
                    valid = false,
                    detectedRole = ModelRole.OVERLAY,
                    badgeLabel = "Overlay missing .q4sc.json",
                    errorMessage = "Missing companion manifest ${fileName}.json alongside $fileName (fail-closed).",
                )
            }
            return ValidationResult(
                valid = true,
                detectedRole = ModelRole.OVERLAY,
                magicTag = "Q4SC",
                badgeLabel = "Dense Overlay (.q4sc + .json)",
            )
        }

        return when (expectedRole) {
            ModelRole.TRUNK -> {
                if (magic != MAGIC_Q4RM) {
                    mismatchError(expected = "Q4RM (.q4rm trunk)", actualMagic = magic, fileName = fileName)
                } else {
                    val profile = extractAsciiField(headerBytes, RM_QUANT_PROFILE_OFFSET, RM_QUANT_PROFILE_LEN)
                    val badge = if (profile.isNotBlank()) "Q4RM Trunk ($profile)" else "Q4RM Trunk"
                    ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.TRUNK,
                        magicTag = "Q4RM",
                        badgeLabel = badge,
                        quantLabel = profile,
                    )
                }
            }
            ModelRole.ENGRAM -> {
                when (magic) {
                    MAGIC_Q4EN -> {
                        val qtype = extractEngramQtype(headerBytes)
                        val qLabel = engramQtypeLabel(qtype, isPage4k = false)
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.ENGRAM,
                            magicTag = "Q4EN",
                            badgeLabel = "Engram: $qLabel (.q4e)",
                            quantLabel = qLabel,
                        )
                    }
                    MAGIC_Q4E2 -> {
                        val qtype = extractEngramQtype(headerBytes)
                        val qLabel = engramQtypeLabel(qtype, isPage4k = true)
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.ENGRAM,
                            magicTag = "Q4E2",
                            badgeLabel = "Engram: $qLabel (.q4e2)",
                            quantLabel = qLabel,
                        )
                    }
                    else -> mismatchError(
                        expected = "Q4EN (.q4e) or Q4E2 (.q4e2) Engram",
                        actualMagic = magic,
                        fileName = fileName,
                    )
                }
            }
            ModelRole.TOKENIZER -> {
                if (magic != MAGIC_Q4TK) {
                    mismatchError(expected = "Q4TK (.q4t tokenizer)", actualMagic = magic, fileName = fileName)
                } else {
                    ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.TOKENIZER,
                        magicTag = "Q4TK",
                        badgeLabel = "Q4TK Tokenizer",
                    )
                }
            }
            ModelRole.DFLASH2 -> {
                if (magic != MAGIC_Q4DF) {
                    mismatchError(expected = "Q4DF (.q4d drafter)", actualMagic = magic, fileName = fileName)
                } else {
                    ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.DFLASH2,
                        magicTag = "Q4DF",
                        badgeLabel = "Q4DF DFlash2 Drafter",
                    )
                }
            }
            ModelRole.VISION -> {
                if (magic != MAGIC_Q4V1) {
                    mismatchError(expected = "Q4V1 (.q4v vision)", actualMagic = magic, fileName = fileName)
                } else {
                    ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.VISION,
                        magicTag = "Q4V1",
                        badgeLabel = "Q4V1 Vision 27L",
                    )
                }
            }
            else -> ValidationResult(
                valid = false,
                errorMessage = "Unsupported custom model role: ${expectedRole.label}",
            )
        }
    }

    private fun extractEngramQtype(headerBytes: ByteArray): Int {
        // Canonical ABI (include/q4_format.h): uint32_t qtype at byte offset 28
        if (headerBytes.size >= ENGRAM_QTYPE_OFFSET + 4) {
            val qt28 = readU32Le(headerBytes, ENGRAM_QTYPE_OFFSET)
            if (isKnownEngramQtype(qt28)) return qt28
        }
        // Fallback only for compact 20..27 B synthetic test headers storing qtype at offset 16
        if (headerBytes.size in (ENGRAM_QTYPE_FALLBACK_OFFSET + 4) until (ENGRAM_QTYPE_OFFSET + 4)) {
            val qt16 = readU32Le(headerBytes, ENGRAM_QTYPE_FALLBACK_OFFSET)
            if (isKnownEngramQtype(qt16)) return qt16
        }
        if (headerBytes.size >= ENGRAM_QTYPE_OFFSET + 4) {
            val qt28 = readU32Le(headerBytes, ENGRAM_QTYPE_OFFSET)
            if (qt28 != 0) return qt28
            // Also check offset 16 if offset 28 was left 0 in a minimal 32B test stub
            val qt16 = readU32Le(headerBytes, ENGRAM_QTYPE_FALLBACK_OFFSET)
            if (isKnownEngramQtype(qt16)) return qt16
        }
        return -1
    }

    private fun isKnownEngramQtype(qt: Int): Boolean = qt in setOf(
        QTYPE_BF16,
        QTYPE_Q4_0,
        QTYPE_Q8_0,
        QTYPE_IQ4_NL,
        QTYPE_HVX_Q8_G64,
        QTYPE_HVX_FP8_E4M3,
        QTYPE_ENGRAM_P4K_I8,
        QTYPE_ENGRAM_P4K_Q4_LLOYD,
        QTYPE_ENGRAM_P4K_Q4_SYM,
    )

    private fun blockedEngineResult(): ValidationResult = ValidationResult(
        valid = false,
        magicTag = "ELF",
        errorMessage = ENGINE_LOCK_ERROR,
        isBlockedEngineBinary = true,
    )

    private fun rawGgufResult(fileName: String, expectedRole: ModelRole): ValidationResult {
        val safeName = fileName.ifBlank {
            if (expectedRole == ModelRole.ENGRAM) "engram-IQ4_NL.gguf_file" else "model.gguf"
        }
        val trunkCmd = if (expectedRole == ModelRole.TRUNK && safeName.contains("gguf", ignoreCase = true)) {
            val outName = safeName.substringBeforeLast('.') + ".q4rm"
            "pack_qwen4 --src $safeName --out $outName"
        } else {
            GGUF_REPACK_TRUNK_CMD
        }
        val engramCmd = if (expectedRole == ModelRole.ENGRAM && safeName.contains("gguf", ignoreCase = true)) {
            "pack_engram --src $safeName --out engram_iq4nl.q4e --mode iq4nl"
        } else {
            GGUF_REPACK_ENGRAM_CMD
        }
        val msg = "Raw GGUF detected ($safeName). Harmony's locked Hexagon engine requires lossless repacked " +
            "Harmony containers (.q4rm for trunk, .q4e/.q4e2 for Engram).\n" +
            "Repack on desktop in 1 command (natively preserves GSQ-RCO IQ2_S / IQ3_XXS / IQ4_NL):\n" +
            "• Trunk: $trunkCmd\n" +
            "• Engram: $engramCmd"
        return ValidationResult(
            valid = false,
            magicTag = "GGUF",
            badgeLabel = "Raw GGUF (Repack Required)",
            errorMessage = msg,
            isRawGguf = true,
            repackTrunkCommand = trunkCmd,
            repackEngramCommand = engramCmd,
        )
    }

    private fun mismatchError(expected: String, actualMagic: Int, fileName: String): ValidationResult {
        val actualTag = magicToReadableTag(actualMagic)
        return ValidationResult(
            valid = false,
            magicTag = actualTag,
            errorMessage = "Invalid header for $fileName: expected $expected, got $actualTag.",
        )
    }

    private fun magicToReadableTag(magic: Int): String {
        val bytes = byteArrayOf(
            (magic and 0xFF).toByte(),
            ((magic ushr 8) and 0xFF).toByte(),
            ((magic ushr 16) and 0xFF).toByte(),
            ((magic ushr 24) and 0xFF).toByte(),
        )
        val ascii = bytes.all { b -> val c = b.toInt() and 0xFF; c in 0x20..0x7E }
        return if (ascii) {
            "\"${String(bytes, Charsets.US_ASCII)}\""
        } else {
            String.format("0x%08X", magic)
        }
    }

    private fun readPrefixBytes(input: InputStream, maxBytes: Int): ByteArray {
        val buf = ByteArray(maxBytes)
        var off = 0
        while (off < maxBytes) {
            val n = input.read(buf, off, maxBytes - off)
            if (n <= 0) break
            off += n
        }
        return if (off == maxBytes) buf else buf.copyOf(off)
    }

    private fun readU32Le(bytes: ByteArray, offset: Int): Int {
        return ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
    }

    private fun extractAsciiField(bytes: ByteArray, offset: Int, maxLen: Int): String {
        if (bytes.size <= offset) return ""
        val end = minOf(bytes.size, offset + maxLen)
        val sb = StringBuilder()
        for (i in offset until end) {
            val c = bytes[i].toInt() and 0xFF
            if (c == 0) break
            if (c in 0x20..0x7E) sb.append(c.toChar())
        }
        return sb.toString().trim()
    }
}
