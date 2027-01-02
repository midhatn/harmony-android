// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import androidx.compose.runtime.Immutable
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.CRC32

/**
 * Harmony v4.1 8 GB MoE Expert Cache Routing Mode mapped 1:1 to `q4_cecar_cfg_from_env()` in
 * `src/q4_8gb_stream.c` (`Q4_CECAR_MODE`, `Q4_CECAR_BETA`, `Q4_CECAR_KAPPA`):
 * - [LOSSLESS]: Default (`Q4_CECAR_OFF`, `FlashMoE`/`AdapMoE`, `0.000 KLD`, `+0 B`).
 * - [BALANCED_CECAR]: Opt-in `Q4_CECAR_MODE=fixed`, `Q4_CECAR_BETA=0.10` (`-24.3%` UFS misses,
 *   `+0 B`, top-1 expert unconditionally protected).
 * - [MAX_SPEED_PD_LRU]: Opt-in `Q4_CECAR_MODE=pdlru`, `Q4_CECAR_KAPPA=2.5` (`-28.6%` UFS misses,
 *   `+0 B`, top-1 expert unconditionally protected).
 */
enum class MoeCacheMode(
    val wire: String,
    val envMode: String?,
    val envBeta: String?,
    val envKappa: String?,
    val diagnosticLabel: String,
) {
    LOSSLESS(
        wire = "lossless",
        envMode = null,
        envBeta = null,
        envKappa = null,
        diagnosticLabel = "Lossless (FlashMoE/AdapMoE, 0.000 KLD)",
    ),
    BALANCED_CECAR(
        wire = "cecar",
        envMode = "fixed",
        envBeta = "0.10",
        envKappa = null,
        diagnosticLabel = "Balanced (CECAR beta=0.10, -24.3% UFS misses, top-1 protected)",
    ),
    MAX_SPEED_PD_LRU(
        wire = "pdlru",
        envMode = "pdlru",
        envBeta = null,
        envKappa = "2.5",
        diagnosticLabel = "Max Speed (Primal-Dual LRU kappa=2.5, -28.6% UFS misses, top-1 protected)",
    );

    companion object {
        val DEFAULT: MoeCacheMode = LOSSLESS

        fun fromWire(raw: String?): MoeCacheMode {
            val norm = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when (norm) {
                "cecar", "fixed", "balanced", "balanced_cecar" -> BALANCED_CECAR
                "pdlru", "pd_lru", "pdlru25", "max_speed", "max_speed_pd_lru" -> MAX_SPEED_PD_LRU
                "lossless", "off", "0", "" -> LOSSLESS
                else -> LOSSLESS
            }
        }
    }
}

/**
 * Fail-closed verifier for the Harmony v4.1 20,736-byte `Q4AC` v1 ACE Global Significance Prior
 * table (`q4ac_v7_gsp.bin`, matching `include/q4_8gb_ace_skip.h` & `src/q4_8gb_ace_skip.c`).
 *
 * Guarantees that `Q4_ACE_GSP_PATH` & `Q4_ACE_GSP_SHA256` are ONLY exported to `:engine` when
 * the toggle is enabled AND a verified, uncorrupted `q4ac_v7_gsp.bin` is present on disk
 * (preventing fail-closed `q4_engine_open` abort on missing/corrupt tables).
 */
object AceGspVerifier {
    const val FILENAME: String = "q4ac_v7_gsp.bin"
    const val V50_FILENAME: String = "q4ac_v50_gsp.bin"
    const val MAGIC_Q4AC: Int = 0x43413451 // "Q4AC" little-endian
    const val MAGIC_ELF: Int = 0x464C457F  // "\x7fELF"
    const val VERSION_V1: Int = 0x00010000
    const val HEADER_BYTES: Int = 256
    const val NUM_LAYERS: Int = 40
    const val NUM_EXPERTS: Int = 256
    const val GSP_PAYLOAD_BYTES: Int = NUM_LAYERS * NUM_EXPERTS * 2 // 20,480 B
    const val EXPECTED_FILE_BYTES: Long = (HEADER_BYTES + GSP_PAYLOAD_BYTES).toLong() // 20,736 B
    const val FLAG_HAS_CRC32: Int = 1 shl 0
    const val ENC_FP16: Int = 1
    const val ENC_UQ16: Int = 2
    const val MIN_PROTECTED_TOP_R: Int = 4
    const val MAX_PROTECTED_TOP_R: Int = 8
    const val MAX_ALLOWED_SKIPS: Int = 4
    const val EXPECTED_SHA256: String =
        "4de25983f9978b960b3ef49cf3f93680f4a65d8bc9eaa45ebed11eff2ef37672"
    const val V50_EXPECTED_SHA256: String =
        "8d675b59084c27fddf6f25b16592985a1601cab4bb129f9239f4ac81cf33ac79"

    val OFFICIAL_CANDIDATES_V50_FIRST: List<Pair<String, String>> = listOf(
        V50_FILENAME to V50_EXPECTED_SHA256,
        FILENAME to EXPECTED_SHA256,
    )

    fun expectedSha256ForFilename(filename: String): String? = when (filename.trim().lowercase(Locale.ROOT)) {
        V50_FILENAME -> V50_EXPECTED_SHA256
        FILENAME -> EXPECTED_SHA256
        else -> null
    }

    @Immutable
    data class VerificationResult(
        val verified: Boolean,
        val filePath: String = "",
        val reason: String = "missing",
        val actualSizeBytes: Long = 0L,
        val sha256Hex: String = "",
        val protectedTopR: Int = 0,
    )

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    fun crc32Ieee(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Int {
        val crc = CRC32()
        crc.update(bytes, offset, length)
        return crc.value.toInt()
    }

    fun verifyBytes(
        bytes: ByteArray,
        expectedSha256: String? = EXPECTED_SHA256,
        filePath: String = "",
    ): VerificationResult {
        if (bytes.size.toLong() != EXPECTED_FILE_BYTES) {
            return VerificationResult(
                verified = false,
                filePath = filePath,
                reason = "invalid_size",
                actualSizeBytes = bytes.size.toLong(),
            )
        }
        val bb = ByteBuffer.wrap(bytes, 0, HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        val magic = bb.getInt(0)
        if (magic == MAGIC_ELF) {
            return VerificationResult(
                verified = false,
                filePath = filePath,
                reason = "blocked_elf_binary",
                actualSizeBytes = bytes.size.toLong(),
            )
        }
        if (magic != MAGIC_Q4AC) {
            return VerificationResult(
                verified = false,
                filePath = filePath,
                reason = "bad_magic",
                actualSizeBytes = bytes.size.toLong(),
            )
        }
        val version = bb.getInt(4)
        val headerBytes = bb.getInt(8)
        val flags = bb.getInt(12)
        val nLayers = bb.getShort(16).toInt() and 0xFFFF
        val nExperts = bb.getShort(18).toInt() and 0xFFFF
        val gspEncoding = bb.getShort(20).toInt() and 0xFFFF
        val protectedTopR = bytes[22].toInt() and 0xFF
        val maxSkips = bytes[23].toInt() and 0xFF
        val storedHdrCrc = bb.getInt(24)
        val storedPayloadCrc = bb.getInt(28)
        val payloadBytes = bb.getInt(32)

        if (version != VERSION_V1 || headerBytes != HEADER_BYTES || payloadBytes != GSP_PAYLOAD_BYTES) {
            return VerificationResult(
                verified = false,
                filePath = filePath,
                reason = "invalid_header_geometry",
                actualSizeBytes = bytes.size.toLong(),
            )
        }
        if (nLayers != NUM_LAYERS || nExperts != NUM_EXPERTS || (gspEncoding != ENC_FP16 && gspEncoding != ENC_UQ16)) {
            return VerificationResult(
                verified = false,
                filePath = filePath,
                reason = "invalid_table_dimensions",
                actualSizeBytes = bytes.size.toLong(),
            )
        }
        if (protectedTopR !in MIN_PROTECTED_TOP_R..MAX_PROTECTED_TOP_R || maxSkips > MAX_ALLOWED_SKIPS) {
            return VerificationResult(
                verified = false,
                filePath = filePath,
                reason = "invalid_guardrails",
                actualSizeBytes = bytes.size.toLong(),
            )
        }
        if ((flags and FLAG_HAS_CRC32) != 0) {
            val hdrCopy = bytes.copyOfRange(0, HEADER_BYTES)
            hdrCopy[24] = 0
            hdrCopy[25] = 0
            hdrCopy[26] = 0
            hdrCopy[27] = 0
            val calcHdrCrc = crc32Ieee(hdrCopy, 0, HEADER_BYTES)
            val calcPayloadCrc = crc32Ieee(bytes, HEADER_BYTES, GSP_PAYLOAD_BYTES)
            if (calcHdrCrc != storedHdrCrc || calcPayloadCrc != storedPayloadCrc) {
                return VerificationResult(
                    verified = false,
                    filePath = filePath,
                    reason = "crc32_mismatch",
                    actualSizeBytes = bytes.size.toLong(),
                )
            }
        }
        val actualSha = sha256Hex(bytes)
        val expectedNorm = expectedSha256?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (expectedNorm.isNotEmpty() && actualSha != expectedNorm) {
            return VerificationResult(
                verified = false,
                filePath = filePath,
                reason = "sha256_mismatch",
                actualSizeBytes = bytes.size.toLong(),
                sha256Hex = actualSha,
                protectedTopR = protectedTopR,
            )
        }
        return VerificationResult(
            verified = true,
            filePath = filePath,
            reason = "verified",
            actualSizeBytes = bytes.size.toLong(),
            sha256Hex = actualSha,
            protectedTopR = protectedTopR,
        )
    }

    fun verifyFile(
        file: File?,
        expectedSha256: String? = EXPECTED_SHA256,
    ): VerificationResult {
        if (file == null || !file.isFile || !file.canRead()) {
            return VerificationResult(verified = false, reason = "missing")
        }
        val len = file.length()
        if (len != EXPECTED_FILE_BYTES) {
            return VerificationResult(
                verified = false,
                filePath = file.absolutePath,
                reason = "invalid_size",
                actualSizeBytes = len,
            )
        }
        val bytes = runCatching {
            FileInputStream(file).use { fis ->
                val buf = ByteArray(EXPECTED_FILE_BYTES.toInt())
                var off = 0
                while (off < buf.size) {
                    val n = fis.read(buf, off, buf.size - off)
                    if (n <= 0) break
                    off += n
                }
                if (off == buf.size) buf else buf.copyOf(off)
            }
        }.getOrElse {
            return VerificationResult(
                verified = false,
                filePath = file.absolutePath,
                reason = "io_error",
                actualSizeBytes = len,
            )
        }
        return verifyBytes(bytes, expectedSha256 = expectedSha256, filePath = file.absolutePath)
    }

    fun isVerifiedFile(
        file: File?,
        expectedSha256: String? = EXPECTED_SHA256,
    ): Boolean = verifyFile(file, expectedSha256).verified

    fun locateVerifiedInDirs(
        dirs: List<File>,
        expectedSha256: String? = EXPECTED_SHA256,
    ): VerificationResult {
        val candidateNames = if (expectedSha256.equals(V50_EXPECTED_SHA256, ignoreCase = true)) {
            listOf(V50_FILENAME, FILENAME)
        } else {
            listOf(FILENAME)
        }
        var firstFailure: VerificationResult? = null
        for (dir in dirs) {
            if (!dir.isDirectory || !dir.canRead()) continue
            for (name in candidateNames) {
                val candidate = File(dir, name)
                if (!candidate.isFile) continue
                val res = verifyFile(candidate, expectedSha256)
                if (res.verified) return res
                if (firstFailure == null) firstFailure = res
            }
        }
        return firstFailure ?: VerificationResult(verified = false, reason = "missing")
    }

    /**
     * Generation-aware fail-closed discovery for official Harmony `Q4AC` v1 GSP tables:
     * - When [requireGenerationMatch] is `true` and [preferV50] is `true`, strictly accepts
     *   `q4ac_v50_gsp.bin` pinned to [V50_EXPECTED_SHA256] (never cross-applying v4.1 onto v5.0).
     * - When [requireGenerationMatch] is `true` and [preferV50] is `false`, strictly accepts
     *   `q4ac_v7_gsp.bin` pinned to [EXPECTED_SHA256].
     * - When [requireGenerationMatch] is `false`, checks `q4ac_v50_gsp.bin` first and cleanly
     *   falls back to legacy `q4ac_v7_gsp.bin`.
     */
    fun locateVerifiedOfficialInDirs(
        dirs: List<File>,
        preferV50: Boolean = true,
        requireGenerationMatch: Boolean = false,
    ): VerificationResult {
        val candidates = when {
            requireGenerationMatch && preferV50 -> listOf(V50_FILENAME to V50_EXPECTED_SHA256)
            requireGenerationMatch && !preferV50 -> listOf(FILENAME to EXPECTED_SHA256)
            preferV50 -> OFFICIAL_CANDIDATES_V50_FIRST
            else -> listOf(FILENAME to EXPECTED_SHA256, V50_FILENAME to V50_EXPECTED_SHA256)
        }
        var firstFailure: VerificationResult? = null
        for ((name, pinnedSha) in candidates) {
            for (dir in dirs) {
                if (!dir.isDirectory || !dir.canRead()) continue
                val candidate = File(dir, name)
                if (!candidate.isFile) continue
                val res = verifyFile(candidate, expectedSha256 = pinnedSha)
                if (res.verified) return res
                if (firstFailure == null) firstFailure = res
            }
        }
        return firstFailure ?: VerificationResult(verified = false, reason = "missing")
    }

    fun formatRedactedStatus(
        enabled: Boolean,
        verified: Boolean,
        reason: String = "missing",
        filename: String = FILENAME,
    ): String = when {
        enabled && verified -> "ACTIVE ($filename verified, Eq. 4 variance-preserving)"
        enabled && !verified -> "REQUESTED_INACTIVE ($filename $reason — fail-closed OFF)"
        !enabled && verified -> "OFF ($filename verified & ready)"
        else -> "OFF ($filename not installed)"
    }
}

/**
 * Live runtime status for Voice Hexagon NPU Offload (CDSP Hypervisor HMX vs ARM64 CPU Fallback).
 */
enum class VoiceNpuStatus(val wire: String) {
    HEXAGON_NPU_ACTIVE("hexagon_npu_active"),
    AUTO_CPU_FALLBACK("auto_cpu_fallback"),
    DISABLED_CPU_ONLY("disabled_cpu_only"),
    AUDIO_ENGINE_UNAVAILABLE("audio_engine_unavailable"),
}

object VoiceNpuStatusResolver {
    /**
     * Production default aligned with merged Engine PR `#263` (`cd39c9d`):
     * `false` so fast 6-thread ARM64 CPU NEON (`0.10–0.51 RTF`) is the production default and
     * CDSP HMX audio offload remains strictly opt-in via Developer Options.
     */
    const val DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD: Boolean = false
    const val ENV_ENABLED: String = "1"
    const val ENV_CPU_ONLY: String = "0"
    const val ENV_AUTO: String = "auto"

    fun resolve(
        offloadEnabled: Boolean,
        audioNativeLoaded: Boolean,
        audioNpuHmxSupported: Boolean,
        hasCdsprpc: Boolean,
        forceCpuFallback: Boolean,
    ): VoiceNpuStatus = when {
        !audioNativeLoaded -> VoiceNpuStatus.AUDIO_ENGINE_UNAVAILABLE
        !offloadEnabled || forceCpuFallback -> VoiceNpuStatus.DISABLED_CPU_ONLY
        audioNpuHmxSupported && hasCdsprpc -> VoiceNpuStatus.HEXAGON_NPU_ACTIVE
        else -> VoiceNpuStatus.AUTO_CPU_FALLBACK
    }

    /**
     * Maps the Developer Options Voice Hexagon NPU toggle to `HARMONY_VOICE_NPU_OFFLOAD` matching
     * `q4_audio_npu_env_enabled()` in `src_audio/q4_audio_pipeline.c` (Engine PR `#263`):
     * - Explicit opt-in (`offloadEnabled == true && !forceCpuFallback`) -> `"1"`
     * - Default / disabled / forced CPU fallback -> `"0"` (note: `"auto"` resolves to `false` in C)
     */
    fun resolveEnvValue(
        offloadEnabled: Boolean,
        forceCpuFallback: Boolean = false,
    ): String = if (offloadEnabled && !forceCpuFallback) ENV_ENABLED else ENV_CPU_ONLY

    fun formatDiagnosticStatus(status: VoiceNpuStatus, audioBackend: String = ""): String {
        val cleanBackend = audioBackend.trim().take(48)
        val suffix = if (cleanBackend.isNotEmpty()) " [$cleanBackend]" else ""
        return when (status) {
            VoiceNpuStatus.HEXAGON_NPU_ACTIVE -> "Hexagon NPU Active (CDSP Hypervisor HMX)$suffix"
            VoiceNpuStatus.AUTO_CPU_FALLBACK -> "Auto / CPU Fallback Active (ARM64 NEON/i8mm)$suffix"
            VoiceNpuStatus.DISABLED_CPU_ONLY -> "CPU Fallback (NPU Offload Disabled)$suffix"
            VoiceNpuStatus.AUDIO_ENGINE_UNAVAILABLE -> "Audio Engine Unavailable (System Speech Fallback)"
        }
    }
}

/**
 * Structured, strictly PII-free telemetry snapshot for Harmony v4.1 `FlashAdapter-KV`
 * (`include/q4_flashadapter_kv.h`: Primal-Dual LRU flash-miss controller + 1-Bit XNOR+POPCNT
 * Hadamard sign index + Exact-Mean post-RoPE residual + 4 KiB O_DIRECT TQ-K4V3 spill).
 */
@Immutable
data class FlashAdapterKvTelemetry(
    val active: Boolean = false,
    val pdLruEnabled: Boolean = false,
    val pdLruHits: Long = 0L,
    val pdLruMisses: Long = 0L,
    val pdLruPi: Double = 0.0,
    val pdLruLambda: Double = 0.0,
    val xnor1BitActive: Boolean = false,
    val idxMode: String = "",
    val residualMeanEnabled: Boolean = false,
    val d0PrefetchHits: Long = 0L,
    val d0SyncColdMisses: Long = 0L,
    val pagesSpilled: Long = 0L,
    val oDirectActive: Boolean = false,
    val indexDramMb: Double = 0.0,
) {
    val hasLiveMetrics: Boolean
        get() = active ||
            pdLruEnabled ||
            xnor1BitActive ||
            pdLruHits > 0L ||
            pdLruMisses > 0L ||
            d0PrefetchHits > 0L ||
            d0SyncColdMisses > 0L ||
            pagesSpilled > 0L

    val pdLruTotalLookups: Long
        get() = pdLruHits.coerceAtLeast(0L) + pdLruMisses.coerceAtLeast(0L)

    val pdLruHitRatePct: Double
        get() {
            val total = pdLruTotalLookups
            if (total <= 0L) return 0.0
            return ((pdLruHits.coerceAtLeast(0L).toDouble() / total.toDouble()) * 100.0).coerceIn(0.0, 100.0)
        }

    val d0PrefetchTotal: Long
        get() = d0PrefetchHits.coerceAtLeast(0L) + d0SyncColdMisses.coerceAtLeast(0L)

    val d0PrefetchHitRatePct: Double
        get() {
            val total = d0PrefetchTotal
            if (total <= 0L) return 0.0
            return ((d0PrefetchHits.coerceAtLeast(0L).toDouble() / total.toDouble()) * 100.0).coerceIn(0.0, 100.0)
        }

    val resolvedIndexModeLabel: String
        get() = when {
            xnor1BitActive || idxMode.equals("xnor1b", ignoreCase = true) || idxMode == "1" ->
                "1-Bit XNOR (16 B/blk · 5.00 MiB @ 128K)"
            idxMode.equals("tq4b", ignoreCase = true) || idxMode == "0" ->
                "TQ-4b (68 B/blk · 21.25 MiB @ 128K)"
            else -> "Standby (1-Bit XNOR / TQ-4b)"
        }

    fun formatRedactedReportLine(contextMaxTokens: Int): String {
        val ctxCompact = formatCompactContext(contextMaxTokens)
        if (!hasLiveMetrics) {
            return "Standby (max_ctx=$ctxCompact; <4K in-RAM | >=4K 4 KiB O_DIRECT TQ-K4V3 + Primal-Dual LRU + 1-Bit XNOR ready)"
        }
        val pdPart = if (pdLruEnabled || pdLruTotalLookups > 0L) {
            if (pdLruTotalLookups > 0L) {
                String.format(
                    Locale.US,
                    "PD-LRU=ON (hits=%d, misses=%d, hit=%.1f%%, pi=%.3f)",
                    pdLruHits.coerceAtLeast(0L),
                    pdLruMisses.coerceAtLeast(0L),
                    pdLruHitRatePct,
                    sanitizeFinite(pdLruPi, 0.0, 1_000_000.0),
                )
            } else {
                String.format(
                    Locale.US,
                    "PD-LRU=ON (pi=%.3f, lambda=%.3f)",
                    sanitizeFinite(pdLruPi, 0.0, 1_000_000.0),
                    sanitizeFinite(pdLruLambda, 0.0, 1_000_000.0),
                )
            }
        } else {
            "PD-LRU=OFF"
        }
        val xnorPart = if (xnor1BitActive || idxMode.equals("xnor1b", ignoreCase = true) || idxMode == "1") {
            val dramSuffix = if (indexDramMb > 0.0) {
                String.format(Locale.US, " %.2f MiB", sanitizeFinite(indexDramMb, 0.0, 4096.0))
            } else {
                " 16 B/blk"
            }
            "XNOR-1b=ON ($dramSuffix)".replace("( ", "(")
        } else {
            val dramSuffix = if (indexDramMb > 0.0) {
                String.format(Locale.US, " %.2f MiB", sanitizeFinite(indexDramMb, 0.0, 4096.0))
            } else {
                " 68 B/blk"
            }
            "Index=TQ-4b ($dramSuffix)".replace("( ", "(")
        }
        val d0Part = if (d0PrefetchTotal > 0L) {
            String.format(
                Locale.US,
                " | d0_prefetch=%.1f%% (%d/%d)",
                d0PrefetchHitRatePct,
                d0PrefetchHits.coerceAtLeast(0L),
                d0PrefetchTotal,
            )
        } else {
            ""
        }
        val spillPart = if (pagesSpilled > 0L) " | spilled=${pagesSpilled}pg" else ""
        val resPart = if (residualMeanEnabled) " | residual_mean=ON" else ""
        val odPart = if (oDirectActive) " | O_DIRECT=ON" else ""
        return "$pdPart | $xnorPart$resPart$d0Part$spillPart$odPart | max_ctx=$ctxCompact"
    }

    fun formatUiSummary(contextMaxTokens: Int, isArabic: Boolean): String {
        val ctxCompact = formatCompactContext(contextMaxTokens)
        if (!hasLiveMetrics) {
            return if (isArabic) {
                "جاهز ($ctxCompact) · Primal-Dual LRU + فهرس XNOR 1-Bit جاهزان للسياقات الطويلة (>= 4K)"
            } else {
                "Standby ($ctxCompact) · Primal-Dual LRU + 1-Bit XNOR ready for long contexts (>= 4K)"
            }
        }
        val pdLabel = if (pdLruEnabled || pdLruTotalLookups > 0L) {
            if (pdLruTotalLookups > 0L) {
                String.format(
                    Locale.US,
                    "PD-LRU %.1f%% (%d/%d, pi=%.2f)",
                    pdLruHitRatePct,
                    pdLruHits.coerceAtLeast(0L),
                    pdLruTotalLookups,
                    sanitizeFinite(pdLruPi, 0.0, 1_000_000.0),
                )
            } else {
                "PD-LRU ON"
            }
        } else {
            "PD-LRU OFF"
        }
        val idxLabel = if (xnor1BitActive || idxMode.equals("xnor1b", ignoreCase = true) || idxMode == "1") {
            "1-Bit XNOR"
        } else {
            "TQ-4b"
        }
        val spillLabel = if (pagesSpilled > 0L) " · ${pagesSpilled}pg" else ""
        return if (isArabic) {
            "$pdLabel · فهرس $idxLabel$spillLabel"
        } else {
            "$pdLabel · $idxLabel index$spillLabel"
        }
    }

    companion object {
        private fun sanitizeFinite(v: Double, min: Double, max: Double): Double =
            if (v.isNaN() || v.isInfinite()) 0.0 else v.coerceIn(min, max)

        private fun formatCompactContext(tokens: Int): String {
            val safe = tokens.coerceAtLeast(0)
            return when {
                safe >= 1_048_576 -> "${safe / 1_048_576}M"
                safe >= 1024 -> "${safe / 1024}K"
                else -> "$safe"
            }
        }

        fun fromJsonObject(root: JSONObject): FlashAdapterKvTelemetry {
            val nested = root.optJSONObject("flashadapter_kv") ?: root.optJSONObject("flashadapter")
            fun optBool(nestedKey: String, flatKey: String): Boolean = when {
                nested != null && nested.has(nestedKey) -> nested.optBoolean(nestedKey, false)
                root.has(flatKey) -> root.optBoolean(flatKey, false)
                else -> false
            }
            fun optLong(nestedKey: String, flatKey: String): Long = when {
                nested != null && nested.has(nestedKey) -> nested.optLong(nestedKey, 0L)
                root.has(flatKey) -> root.optLong(flatKey, 0L)
                else -> 0L
            }.coerceAtLeast(0L)
            fun optDouble(nestedKey: String, flatKey: String): Double = when {
                nested != null && nested.has(nestedKey) -> nested.optDouble(nestedKey, 0.0)
                root.has(flatKey) -> root.optDouble(flatKey, 0.0)
                else -> 0.0
            }.let { sanitizeFinite(it, 0.0, 1_000_000.0) }
            fun optStr(nestedKey: String, flatKey: String): String = when {
                nested != null && nested.has(nestedKey) -> nested.optString(nestedKey, "")
                root.has(flatKey) -> root.optString(flatKey, "")
                else -> ""
            }.trim().take(32)

            val rawIdxMode = optStr("idx_mode", "flashadapter_idx_mode")
            val xnorExplicit = optBool("xnor_1b", "flashadapter_xnor_1b") ||
                optBool("xnor_1bit", "flashadapter_xnor_1bit") ||
                rawIdxMode.equals("xnor1b", ignoreCase = true) ||
                rawIdxMode == "1"

            return FlashAdapterKvTelemetry(
                active = optBool("active", "flashadapter_active"),
                pdLruEnabled = optBool("pd_lru_enabled", "flashadapter_pd_lru") ||
                    optBool("pd_lru", "flashadapter_pd_lru_enabled"),
                pdLruHits = optLong("pd_lru_hits", "flashadapter_pd_lru_hits"),
                pdLruMisses = optLong("pd_lru_misses", "flashadapter_pd_lru_misses"),
                pdLruPi = optDouble("pd_lru_pi", "flashadapter_pd_lru_pi"),
                pdLruLambda = optDouble("pd_lru_lambda", "flashadapter_pd_lru_lambda"),
                xnor1BitActive = xnorExplicit,
                idxMode = rawIdxMode,
                residualMeanEnabled = optBool("residual_mean_enabled", "flashadapter_residual_mean"),
                d0PrefetchHits = optLong("d0_prefetch_hits", "flashadapter_d0_prefetch_hits"),
                d0SyncColdMisses = optLong("d0_sync_cold_misses", "flashadapter_d0_sync_misses"),
                pagesSpilled = optLong("pages_spilled", "flashadapter_pages_spilled"),
                oDirectActive = optBool("o_direct_active", "flashadapter_odirect"),
                indexDramMb = optDouble("index_dram_mb", "flashadapter_index_dram_mb"),
            )
        }
    }
}
