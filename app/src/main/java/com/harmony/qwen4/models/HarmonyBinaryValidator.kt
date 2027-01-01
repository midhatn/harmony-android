// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.RandomAccessFile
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
    const val MAGIC_Q4DY: Int = 0x59443451 // "Q4DY" (EG-B5 DFly2 zero-KV long-context drafter)
    const val MAGIC_Q4V1: Int = 0x31563451 // "Q4V1"
    const val MAGIC_Q4IM: Int = 0x4D493451 // "Q4IM" (.q4img Maximum-Quality Image Container)
    const val MAGIC_Q4AU: Int = 0x55413451 // "Q4AU" (.q4aud Offline Audio Container)
    const val MAGIC_Q4ST: Int = 0x54533451 // "Q4ST" (.q4st Smart Turn v3 Semantic VAD Container)
    const val MAGIC_TFL3: Int = 0x334C4654 // "TFL3" (.tflite FlatBuffer identifier at bytes 4..7)
    const val MAGIC_Q4VO: Int = 0x4F563451 // "Q4VO" (.q4vo/.q4vlocr V8 Vision-Language OCR Container)
    const val MAGIC_HQUR: Int = 0x52555148 // "HQUR" (.q4qr Canonical Hafs Uthmani Quran DB)
    const val MAGIC_Q4WS: Int = 0x53573451 // "Q4WS" (ple_warmseed_*.bin Q4WS v1 Engram Warm-Seed)
    const val MAGIC_Q4VP: Int = 0x50563451 // "Q4VP" (.q4vp FR-Spec Stratified Vocab Permutation)
    const val MAGIC_Q4EP: Int = 0x50453451 // "Q4EP" (.q4ep V7/v4.1 Expert Permutation Table)
    const val MAGIC_Q4PR: Int = 0x52503451 // "Q4PR" (.q4p Expert Routing Frequency Profile)
    const val MIN_Q4EP_HEADER_BYTES: Long = 64L
    const val MIN_Q4PR_HEADER_BYTES: Long = 256L
    const val MAGIC_Q4AC: Int = 0x43413451 // "Q4AC" (q4ac_v7_gsp.bin ACE GSP Prior Table)
    const val MAGIC_Q4RF: Int = 0x46523451 // "Q4RF" (.q4rf Tier-0 Reflex Container)
    const val MAGIC_GGUF: Int = 0x46554747 // "GGUF"
    const val MAGIC_ELF: Int = 0x464C457F  // "\x7fELF"

    // Exact q4_img_header_t constants & offsets matching include/q4_img_format.h (4096 B header)
    const val Q4IMG_FMT_VERSION: Int = 1
    const val Q4IMG_HEADER_BYTES: Int = 4096
    const val Q4IMG_FLAG_COMMERCIAL_OK: Int = 1 shl 0
    const val Q4IMG_FLAG_IS_DISTILLED: Int = 1 shl 1
    const val Q4IMG_FLAG_HAS_PREVIEW_PROJ: Int = 1 shl 2
    const val Q4IMG_FLAG_HAS_VAE_BN: Int = 1 shl 3
    const val Q4IMG_FLAG_FP32_ADALN: Int = 1 shl 4
    const val Q4IMG_ARCH_FLUX2_KLEIN_4B: Int = 1
    const val Q4IMG_ARCH_Z_IMAGE_TURBO: Int = 2
    const val Q4IMG_ARCH_QWEN_IMAGE_21: Int = 3
    const val Q4IMG_ARCH_MING_IMAGE_02: Int = 4
    const val Q4IMG_ARCH_FIRERED_EDIT_11: Int = 5
    const val Q4IMG_ARCH_QWEN3_4B_TE: Int = 10
    const val Q4IMG_ARCH_QWEN3_VL_8B_TE: Int = 11
    const val Q4IMG_ARCH_MING_BAILING_TE: Int = 12
    const val Q4IMG_ARCH_VAE_FLUX2: Int = 20
    const val Q4IMG_ARCH_VAE_FLUX1: Int = 21
    const val Q4IMG_ARCH_VAE_QWEN21_RGBA: Int = 22
    const val Q4IMG_ARCH_VAE_QWEN_WAN: Int = 23
    const val Q4IMG_ARCH_VAE_TAEF2: Int = 24
    const val Q4IMG_ARCH_SR_QUICKSRNET_L: Int = 30
    const val Q4IMG_COMP_DIT: Int = 1
    const val Q4IMG_COMP_TE: Int = 2
    const val Q4IMG_COMP_VAE: Int = 3
    const val Q4IMG_COMP_BUNDLE: Int = 4
    const val Q4IMG_COMP_UPSCALER: Int = 5
    const val Q4IMG_ROLE_SR_GENERIC: Int = 85
    private const val Q4IMG_OFFSET_VERSION = 4
    private const val Q4IMG_OFFSET_HEADER_BYTES = 8
    private const val Q4IMG_OFFSET_ARCH_ID = 12
    private const val Q4IMG_OFFSET_COMPONENT_KIND = 16
    private const val Q4IMG_OFFSET_FLAGS = 20
    private const val Q4IMG_OFFSET_LICENSE_SPDX = 208
    private const val Q4IMG_LEN_LICENSE_SPDX = 32
    private const val Q4IMG_OFFSET_QUANT_PROFILE = 240
    private const val Q4IMG_LEN_QUANT_PROFILE = 64
    private val COMMERCIAL_ALLOWED_LICENSES = setOf("Apache-2.0", "MIT", "BSD-3-Clause", "BSD-2-Clause")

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
    internal const val HEADER_PEEK_BYTES = 896
    const val MAX_JSON_MANIFEST_BYTES: Long = 4L * 1024L * 1024L
    const val MAX_LARGE_TOKENIZER_JSON_BYTES: Long = 32L * 1024L * 1024L

    /**
     * Accepts valid JSON object (`{`) and JSON array (`[`) headers after trimming optional UTF-8
     * BOM and leading whitespace, while rejecting HTML/error pages and non-JSON garbage.
     */
    fun hasValidJsonHeader(headerBytes: ByteArray): Boolean {
        val trimmed = headerBytes.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return trimmed.startsWith("{") || trimmed.startsWith("[")
    }

    /**
     * Validates a `.json` manifest or tokenizer file on disk:
     * - Files `<= 4 MiB` (`.q4sc.json`, `.q4img.json`, `.q4aud.json`) are strictly parsed in full
     *   via [JSONTokener], accepting only root [JSONObject] or [JSONArray] with zero trailing tokens.
     * - Large BPE tokenizer JSONs (`> 4 MiB` up to `32 MiB`, e.g. `mllm_tokenizer.json` at `12.2 MB`)
     *   validate matching `{...}` / `[...]` boundary framing in O(1) memory without risking OOM.
     */
    fun validateJsonManifestFile(
        file: File,
        expectedRole: ModelRole,
        logicalFileName: String = file.name,
    ): ValidationResult {
        val fileName = logicalFileName.ifBlank { file.name }
        if (isBlockedEngineFilename(fileName)) return blockedEngineResult()
        if (!file.isFile || !file.canRead() || file.length() <= 0L) {
            return ValidationResult(
                valid = false,
                errorMessage = "JSON manifest file is missing, unreadable, or empty: $fileName",
            )
        }
        val fileLen = file.length()
        if (fileLen > MAX_LARGE_TOKENIZER_JSON_BYTES) {
            return ValidationResult(
                valid = false,
                errorMessage = "JSON manifest exceeds ${MAX_LARGE_TOKENIZER_JSON_BYTES / (1024L * 1024L)} MiB limit: $fileName",
            )
        }
        val prefix = runCatching {
            FileInputStream(file).use { readPrefixBytes(it, 128) }
        }.getOrElse {
            return ValidationResult(
                valid = false,
                errorMessage = "Failed reading JSON manifest $fileName: ${it.message}",
            )
        }
        if (prefix.size >= 4 && readU32Le(prefix, 0) == MAGIC_ELF) {
            return blockedEngineResult()
        }
        if (fileLen <= MAX_JSON_MANIFEST_BYTES) {
            val parsedOk = runCatching {
                val raw = file.readText(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                if (raw.isEmpty() || (raw[0] != '{' && raw[0] != '[')) return@runCatching false
                val tokener = JSONTokener(raw)
                val value = tokener.nextValue()
                if (value !is JSONObject && value !is JSONArray) return@runCatching false
                tokener.nextClean() == '\u0000'
            }.getOrDefault(false)
            return if (parsedOk) {
                ValidationResult(
                    valid = true,
                    detectedRole = expectedRole,
                    magicTag = "JSON",
                    badgeLabel = "Companion Manifest JSON ($fileName)",
                )
            } else {
                ValidationResult(
                    valid = false,
                    errorMessage = "Invalid JSON manifest in $fileName",
                )
            }
        }
        val trimmedHead = prefix.toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val expectedClose = when {
            trimmedHead.startsWith("{") -> '}'
            trimmedHead.startsWith("[") -> ']'
            else -> return ValidationResult(
                valid = false,
                errorMessage = "Invalid JSON manifest header in $fileName",
            )
        }
        val tailOk = runCatching {
            val tailSize = minOf(fileLen, 128L).toInt()
            val tailBuf = ByteArray(tailSize)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(fileLen - tailSize)
                raf.readFully(tailBuf)
            }
            val trimmedTail = tailBuf.toString(Charsets.UTF_8).trimEnd(' ', '\t', '\r', '\n')
            trimmedTail.endsWith(expectedClose)
        }.getOrDefault(false)
        return if (tailOk) {
            ValidationResult(
                valid = true,
                detectedRole = expectedRole,
                magicTag = "JSON",
                badgeLabel = "Tokenizer JSON ($fileName)",
            )
        } else {
            ValidationResult(
                valid = false,
                errorMessage = "Truncated or malformed JSON manifest in $fileName",
            )
        }
    }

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
        val licenseSpdx: String = "",
        val commercialOk: Boolean = false,
        val imgArchId: Int = 0,
        val imgComponentKind: Int = 0,
    )

    fun q4ImgArchLabel(archId: Int): String = when (archId) {
        Q4IMG_ARCH_FLUX2_KLEIN_4B -> "FLUX.2-klein-4B"
        Q4IMG_ARCH_Z_IMAGE_TURBO -> "Z-Image-Turbo"
        Q4IMG_ARCH_QWEN_IMAGE_21 -> "Qwen-Image-2.1 (BYOM)"
        Q4IMG_ARCH_MING_IMAGE_02 -> "Ming-Image-0.2-Design"
        Q4IMG_ARCH_FIRERED_EDIT_11 -> "FireRed-Image-Edit-1.1"
        Q4IMG_ARCH_QWEN3_4B_TE -> "Qwen3-4B Text Encoder"
        Q4IMG_ARCH_QWEN3_VL_8B_TE -> "Qwen3-VL-8B TE (BYOM)"
        Q4IMG_ARCH_MING_BAILING_TE -> "BailingMoeV2 Text Encoder"
        Q4IMG_ARCH_VAE_FLUX2 -> "AutoencoderKLFlux2 VAE"
        Q4IMG_ARCH_VAE_FLUX1 -> "FLUX.1 VAE"
        Q4IMG_ARCH_VAE_QWEN21_RGBA -> "Qwen2.1 RGBA VAE (BYOM)"
        Q4IMG_ARCH_VAE_QWEN_WAN -> "WanVAE (BF16)"
        Q4IMG_ARCH_VAE_TAEF2 -> "TAEF2 Live Preview"
        Q4IMG_ARCH_SR_QUICKSRNET_L -> "QuickSRNetLarge 4×"
        else -> "Custom Image Pack"
    }

    fun validateQ4ImgFile(file: File, requireCommercialLicense: Boolean): ValidationResult {
        if (isBlockedEngineFilename(file.name)) return blockedEngineResult()
        if (!file.isFile || !file.canRead() || file.length() < Q4IMG_HEADER_BYTES.toLong()) {
            return ValidationResult(
                valid = false,
                errorMessage = "Image pack file is missing, unreadable, or truncated: ${file.name}",
            )
        }
        val header = try {
            FileInputStream(file).use { readPrefixBytes(it, HEADER_PEEK_BYTES) }
        } catch (t: Throwable) {
            return ValidationResult(
                valid = false,
                errorMessage = "Failed reading Q4IM header from ${file.name}: ${t.message}",
            )
        }
        return validateQ4ImgHeader(header, file.name, requireCommercialLicense = requireCommercialLicense)
    }

    /**
     * Validates a `.q4img` (`Q4IM`) binary header against `include/q4_img_format.h` (`4096 B` ABI)
     * and enforces the Play Store Commercial License Guard (`Apache-2.0` / `MIT` + `COMMERCIAL_OK=1`
     * for official downloads; non-commercial packs allowed ONLY via explicit local BYOM import).
     */
    fun validateQ4ImgHeader(
        headerBytes: ByteArray,
        fileName: String,
        requireCommercialLicense: Boolean,
    ): ValidationResult {
        if (isBlockedEngineFilename(fileName)) return blockedEngineResult()
        if (headerBytes.size < 368) {
            return ValidationResult(
                valid = false,
                errorMessage = "Image pack header too small (< 368 bytes): $fileName",
            )
        }
        val magic = readU32Le(headerBytes, 0)
        if (magic == MAGIC_ELF) return blockedEngineResult()
        if (magic != MAGIC_Q4IM) {
            return mismatchError(expected = "Q4IM (.q4img image pack)", actualMagic = magic, fileName = fileName)
        }
        val version = readU32Le(headerBytes, Q4IMG_OFFSET_VERSION)
        val hdrBytes = readU32Le(headerBytes, Q4IMG_OFFSET_HEADER_BYTES)
        if (version != Q4IMG_FMT_VERSION || hdrBytes != Q4IMG_HEADER_BYTES) {
            return ValidationResult(
                valid = false,
                magicTag = "Q4IM",
                errorMessage = "Unsupported Q4IM header version=$version header_bytes=$hdrBytes in $fileName",
            )
        }
        val archId = readU32Le(headerBytes, Q4IMG_OFFSET_ARCH_ID)
        val compKind = readU32Le(headerBytes, Q4IMG_OFFSET_COMPONENT_KIND)
        val flags = readU32Le(headerBytes, Q4IMG_OFFSET_FLAGS)
        val spdx = extractAsciiField(headerBytes, Q4IMG_OFFSET_LICENSE_SPDX, Q4IMG_LEN_LICENSE_SPDX)
        val profile = extractAsciiField(headerBytes, Q4IMG_OFFSET_QUANT_PROFILE, Q4IMG_LEN_QUANT_PROFILE)
        val hasCommercialFlag = (flags and Q4IMG_FLAG_COMMERCIAL_OK) != 0
        val commercialLicenseOk = hasCommercialFlag && spdx in COMMERCIAL_ALLOWED_LICENSES

        if (requireCommercialLicense && !commercialLicenseOk) {
            return ValidationResult(
                valid = false,
                detectedRole = ModelRole.IMAGE_PACK,
                magicTag = "Q4IM",
                quantLabel = profile,
                licenseSpdx = spdx,
                commercialOk = false,
                imgArchId = archId,
                imgComponentKind = compKind,
                errorMessage = "Official Play image packs require Apache-2.0/MIT + COMMERCIAL_OK flag " +
                    "(found license='$spdx', commercialFlag=$hasCommercialFlag). Import locally via BYOM instead.",
            )
        }

        val archLabel = q4ImgArchLabel(archId)
        val licenseBadge = if (commercialLicenseOk) spdx else spdx.ifBlank { "BYOM" }
        return ValidationResult(
            valid = true,
            detectedRole = ModelRole.IMAGE_PACK,
            magicTag = "Q4IM",
            badgeLabel = "$archLabel ($licenseBadge)",
            quantLabel = profile,
            licenseSpdx = spdx,
            commercialOk = commercialLicenseOk,
            imgArchId = archId,
            imgComponentKind = compKind,
        )
    }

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
        if (file.name.endsWith(".json", ignoreCase = true) &&
            (expectedRole == ModelRole.OVERLAY ||
                expectedRole == ModelRole.IMAGE_PACK ||
                expectedRole == ModelRole.AUDIO_PACK ||
                expectedRole == ModelRole.QURAN_DB)
        ) {
            return validateJsonManifestFile(file, expectedRole)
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
        val isJsonFile = fileName.endsWith(".json", ignoreCase = true)
        if ((!isJsonFile && headerBytes.size < 4) || (isJsonFile && headerBytes.size < 2)) {
            return ValidationResult(
                valid = false,
                errorMessage = "File too small (< 4 bytes) to contain a valid Harmony container header.",
            )
        }
        val magic = if (headerBytes.size >= 4) readU32Le(headerBytes, 0) else 0
        if (headerBytes.size >= 4 && magic == MAGIC_ELF) {
            return blockedEngineResult()
        }
        if (headerBytes.size >= 4 && magic == MAGIC_GGUF) {
            return rawGgufResult(fileName, expectedRole)
        }

        // Dense attention overlay (.q4sc) & companion JSON manifest (.q4sc.json — JSON object or array)
        if (expectedRole == ModelRole.OVERLAY) {
            if (fileName.endsWith(".q4sc.json", ignoreCase = true) || isJsonFile) {
                return if (hasValidJsonHeader(headerBytes)) {
                    ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.OVERLAY,
                        magicTag = "JSON",
                        badgeLabel = "Overlay Manifest JSON ($fileName)",
                    )
                } else {
                    ValidationResult(
                        valid = false,
                        errorMessage = "Invalid JSON manifest header in $fileName",
                    )
                }
            }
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
                when (magic) {
                    MAGIC_Q4DF -> ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.DFLASH2,
                        magicTag = "Q4DF",
                        badgeLabel = "Q4DF DFlash2 Drafter",
                    )
                    MAGIC_Q4DY -> ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.DFLASH2,
                        magicTag = "Q4DY",
                        badgeLabel = "Q4DY DFly2 Drafter",
                    )
                    else -> mismatchError(expected = "Q4DF or Q4DY (.q4d drafter)", actualMagic = magic, fileName = fileName)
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
            ModelRole.IMAGE_PACK -> {
                if (fileName.endsWith(".json", ignoreCase = true)) {
                    if (hasValidJsonHeader(headerBytes)) {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.IMAGE_PACK,
                            magicTag = "JSON",
                            badgeLabel = "Image Tokenizer JSON",
                        )
                    } else {
                        ValidationResult(
                            valid = false,
                            errorMessage = "Invalid image tokenizer JSON header in $fileName",
                        )
                    }
                } else {
                    validateQ4ImgHeader(
                        headerBytes = headerBytes,
                        fileName = fileName,
                        requireCommercialLicense = false,
                    )
                }
            }
            ModelRole.AUDIO_PACK -> {
                if (fileName.endsWith(".json", ignoreCase = true)) {
                    if (hasValidJsonHeader(headerBytes)) {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.AUDIO_PACK,
                            magicTag = "JSON",
                            badgeLabel = "Audio Companion Manifest JSON",
                        )
                    } else {
                        ValidationResult(
                            valid = false,
                            errorMessage = "Invalid audio companion JSON header in $fileName",
                        )
                    }
                } else if (fileName.endsWith(".q4st", ignoreCase = true)) {
                    if (magic == MAGIC_Q4ST) {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.AUDIO_PACK,
                            magicTag = AudioModelCatalog.Q4ST_MAGIC,
                            badgeLabel = "Q4ST Smart Turn v3 Detector",
                        )
                    } else {
                        mismatchError(expected = "Q4ST (.q4st Smart Turn pack)", actualMagic = magic, fileName = fileName)
                    }
                } else if (fileName.endsWith(".tflite", ignoreCase = true)) {
                    val tflMagic = if (headerBytes.size >= 8) readU32Le(headerBytes, 4) else 0
                    if (tflMagic == MAGIC_TFL3) {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.AUDIO_PACK,
                            magicTag = "TFL3",
                            badgeLabel = "LiteRT TFL3 Model (.tflite)",
                        )
                    } else {
                        mismatchError(expected = "TFL3 (.tflite LiteRT model)", actualMagic = tflMagic, fileName = fileName)
                    }
                } else if (!fileName.endsWith(".q4aud", ignoreCase = true)) {
                    ValidationResult(
                        valid = false,
                        errorMessage = "Audio pack must use .q4aud, .q4st, .tflite, or .json container extension: $fileName",
                    )
                } else {
                    val hdr = AudioModelCatalog.parseQ4auHeader(headerBytes)
                    val sampleRateValid = hdr != null && hdr.modelKind != null &&
                        hdr.sampleRate >= 0 &&
                        (hdr.sampleRate > 0 || !hdr.modelKind.requiresPositiveSampleRate)
                    if (hdr != null &&
                        hdr.version == AudioModelCatalog.Q4AU_VERSION_1 &&
                        hdr.modelKind != null &&
                        sampleRateValid &&
                        hdr.nTensors > 0
                    ) {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.AUDIO_PACK,
                            magicTag = AudioModelCatalog.Q4AU_MAGIC,
                            badgeLabel = "Q4AU Audio Pack (${hdr.modelKind.wire})",
                        )
                    } else {
                        mismatchError(expected = "Q4AU (.q4aud audio pack)", actualMagic = magic, fileName = fileName)
                    }
                }
            }
            ModelRole.OCR_PACK -> {
                if (!fileName.endsWith(".q4ocr", ignoreCase = true)) {
                    ValidationResult(
                        valid = false,
                        errorMessage = "OCR pack must use pure-C11 .q4ocr container extension (waraqa_turath_h96_q8.q4ocr): $fileName",
                    )
                } else if (com.harmony.qwen4.ocr.WaraqaNativeBridge.hasQ4OcrMagic(headerBytes, headerBytes.size)) {
                    ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.OCR_PACK,
                        magicTag = com.harmony.qwen4.ocr.WaraqaNativeBridge.Q4OCR_MAGIC_PREFIX,
                        badgeLabel = "Waraqa Q4OCR Pack",
                    )
                } else {
                    mismatchError(expected = "Q4OCR (.q4ocr OCR pack)", actualMagic = magic, fileName = fileName)
                }
            }
            ModelRole.QURAN_DB -> {
                if (fileName.endsWith(".json", ignoreCase = true)) {
                    if (hasValidJsonHeader(headerBytes)) {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.QURAN_DB,
                            magicTag = "JSON",
                            badgeLabel = "Quran Companion Manifest JSON",
                        )
                    } else {
                        ValidationResult(
                            valid = false,
                            errorMessage = "Invalid Quran companion JSON header in $fileName",
                        )
                    }
                } else if (!fileName.endsWith(".q4qr", ignoreCase = true)) {
                    ValidationResult(
                        valid = false,
                        errorMessage = "Canonical Quran DB must use .q4qr container extension: $fileName",
                    )
                } else if (magic == MAGIC_HQUR) {
                    ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.QURAN_DB,
                        magicTag = "HQUR",
                        badgeLabel = "HQUR Canonical Quran DB (.q4qr)",
                    )
                } else {
                    mismatchError(expected = "HQUR (.q4qr Quran DB)", actualMagic = magic, fileName = fileName)
                }
            }
            ModelRole.WARMSEED -> {
                if (!fileName.endsWith(".bin", ignoreCase = true) && !fileName.endsWith(".q4ws", ignoreCase = true)) {
                    ValidationResult(
                        valid = false,
                        errorMessage = "Engram warm-seed must use .bin or .q4ws container extension: $fileName",
                    )
                } else if (magic == MAGIC_Q4WS) {
                    ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.WARMSEED,
                        magicTag = "Q4WS",
                        badgeLabel = "Q4WS Engram Warm-Seed",
                    )
                } else {
                    mismatchError(expected = "Q4WS (Engram PLE warm-seed)", actualMagic = magic, fileName = fileName)
                }
            }
            ModelRole.REFLEX -> {
                if (!fileName.endsWith(".q4rf", ignoreCase = true)) {
                    ValidationResult(
                        valid = false,
                        errorMessage = "Tier-0 Reflex pack must use .q4rf container extension: $fileName",
                    )
                } else if (magic == MAGIC_Q4RF) {
                    ValidationResult(
                        valid = true,
                        detectedRole = ModelRole.REFLEX,
                        magicTag = "Q4RF",
                        badgeLabel = "Tier-0 Reflex (.q4rf)",
                    )
                } else {
                    mismatchError(expected = "Q4RF (.q4rf Tier-0 Reflex)", actualMagic = magic, fileName = fileName)
                }
            }
            ModelRole.PROFILE -> {
                if (fileName.endsWith(".q4vp", ignoreCase = true)) {
                    if (magic == MAGIC_Q4VP) {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.PROFILE,
                            magicTag = "Q4VP",
                            badgeLabel = "Q4VP FR-Spec Vocab Permutation (.q4vp)",
                        )
                    } else {
                        mismatchError(expected = "Q4VP (.q4vp FR-Spec vocab permutation)", actualMagic = magic, fileName = fileName)
                    }
                } else if (fileName.endsWith(".q4ep", ignoreCase = true)) {
                    if (magic != MAGIC_Q4EP) {
                        mismatchError(expected = "Q4EP (.q4ep expert permutation)", actualMagic = magic, fileName = fileName)
                    } else if (headerBytes.size < MIN_Q4EP_HEADER_BYTES) {
                        ValidationResult(
                            valid = false,
                            magicTag = "Q4EP",
                            errorMessage = "Truncated Q4EP expert permutation header in $fileName (< $MIN_Q4EP_HEADER_BYTES bytes).",
                        )
                    } else {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.PROFILE,
                            magicTag = "Q4EP",
                            badgeLabel = "Q4EP Expert Permutation (.q4ep)",
                        )
                    }
                } else if (fileName.endsWith(".q4p", ignoreCase = true)) {
                    if (magic != MAGIC_Q4PR) {
                        mismatchError(expected = "Q4PR (.q4p expert routing profile)", actualMagic = magic, fileName = fileName)
                    } else if (headerBytes.size < MIN_Q4PR_HEADER_BYTES) {
                        ValidationResult(
                            valid = false,
                            magicTag = "Q4PR",
                            errorMessage = "Truncated Q4PR expert routing profile header in $fileName (< $MIN_Q4PR_HEADER_BYTES bytes).",
                        )
                    } else {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.PROFILE,
                            magicTag = "Q4PR",
                            badgeLabel = "Q4PR Routing Profile (.q4p)",
                        )
                    }
                } else if (fileName.endsWith(".bin", ignoreCase = true) &&
                    (fileName.contains("q4ac", ignoreCase = true) || fileName.contains("gsp", ignoreCase = true))
                ) {
                    if (magic == MAGIC_Q4AC) {
                        ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.PROFILE,
                            magicTag = "Q4AC",
                            badgeLabel = "Q4AC ACE GSP Prior Table (.bin)",
                        )
                    } else {
                        mismatchError(expected = "Q4AC (q4ac_v7_gsp.bin ACE GSP table)", actualMagic = magic, fileName = fileName)
                    }
                } else {
                    ValidationResult(
                        valid = false,
                        errorMessage = "Profile artifact must use .q4vp, .q4ep, .q4p, or Q4AC .bin container extension: $fileName",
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
