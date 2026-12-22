// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.ActivityManager
import android.content.Context
import androidx.compose.runtime.Immutable
import kotlin.math.ceil

/**
 * Pre-download hardware compatibility tier used on Screen #1 to protect users on
 * `< 12 GB` RAM phones or non-Tier-1 SoCs from wasting `~21 GB` of data/storage
 * downloading the full 35B model only to hit `lmkd` OOM or slow CPU-only generation.
 */
enum class HardwareCompatibilityTier(val wire: String) {
    /** `>= 12 GB` physical RAM + Tier-1 Hexagon NPU (`SM8975` / `SM8950` / `SM8850` / `SM8845` / `SM8835` / `SM8750` / future `SM89xx`/`SM9xxx`). Zero friction. */
    TIER1_READY("TIER1_READY"),

    /** `>= 12 GB` physical RAM + non-Tier-1 SoC (runs on ARM64 CPU; requires confirmation before 21 GB download). */
    CPU_ONLY_SLOW("CPU_ONLY_SLOW"),

    /** `< 12 GB` physical RAM (`totalMem < 10_000 MiB`). Blocks accidental 35B download and routes to Demo / BYOM. */
    INSUFFICIENT_RAM("INSUFFICIENT_RAM"),
}

@Immutable
data class HardwareCompatibilityReport(
    val tier: HardwareCompatibilityTier,
    val totalRamBytes: Long,
    val socProfile: DspSkelExtractor.SocProfile,
    val detectedRamGbLabel: String,
    val ramUnknownFallback: Boolean = false,
) {
    val allowsDirectDownload: Boolean
        get() = tier == HardwareCompatibilityTier.TIER1_READY

    val requiresSlowCpuConfirmation: Boolean
        get() = tier == HardwareCompatibilityTier.CPU_ONLY_SLOW

    val blocksOfficial35bDownload: Boolean
        get() = tier == HardwareCompatibilityTier.INSUFFICIENT_RAM
}

/**
 * Pure JVM-testable pre-download hardware compatibility classifier plus Android
 * `ActivityManager.MemoryInfo.totalMem` reader.
 *
 * Kernel RAM carveouts (modem, TrustZone, display/GPU pools) mean real 12 GB Android phones
 * typically report `~10.5–11.8 GiB` in `MemoryInfo.totalMem`, while 8 GB phones report
 * `~7.0–7.7 GiB`. Using a `10_000 MiB` (`10_485_760_000L` bytes) floor guarantees ZERO real
 * 12 GB devices ever false-flag while 100% of `<= 8 GB` devices are caught cleanly.
 */
object HardwareCompatibility {
    const val MIN_REQUIRED_RAM_MIB: Long = 10_000L
    const val MIN_REQUIRED_RAM_BYTES: Long = MIN_REQUIRED_RAM_MIB * 1024L * 1024L // 10_485_760_000L B
    const val ADVERTISED_MIN_RAM_GB: Int = 12

    fun isTier1Npu(tier: DspSkelExtractor.SupportTier): Boolean = when (tier) {
        DspSkelExtractor.SupportTier.BETA_SM8975,
        DspSkelExtractor.SupportTier.BETA_SM8950,
        DspSkelExtractor.SupportTier.VERIFIED_SM8850,
        DspSkelExtractor.SupportTier.BETA_SM8845,
        DspSkelExtractor.SupportTier.BETA_SM8835,
        DspSkelExtractor.SupportTier.BETA_FUTURE_FLAGSHIP,
        DspSkelExtractor.SupportTier.BETA_SM8750,
        -> true
        DspSkelExtractor.SupportTier.UNSUPPORTED -> false
    }

    /**
     * Maps raw kernel-reported `totalMem` bytes to a consumer-friendly advertised RAM label
     * (e.g., `7.4 GiB` -> `"~8 GB"`, `11.1 GiB` -> `"~12 GB"`, `15.2 GiB` -> `"~16 GB"`).
     * Returns an empty string when `totalRamBytes <= 0L`.
     */
    fun formatDetectedRamGb(totalRamBytes: Long): String {
        if (totalRamBytes <= 0L) return ""
        val gib = totalRamBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        val bucketGb = when {
            gib <= 2.2 -> 2
            gib <= 3.2 -> 3
            gib <= 4.3 -> 4
            gib <= 6.3 -> 6
            gib <= 8.4 -> 8
            gib <= 10.2 -> 10
            gib <= 12.6 -> 12
            gib <= 16.6 -> 16
            gib <= 18.6 -> 18
            gib <= 24.6 -> 24
            else -> ceil(gib).toInt()
        }
        return "~$bucketGb GB"
    }

    /**
     * Pure deterministic compatibility classifier (JVM unit-tested with zero Android dependencies).
     *
     * Defensive `totalRamBytes <= 0L` rule: if RAM telemetry is unavailable, NEVER falsely trigger
     * [HardwareCompatibilityTier.INSUFFICIENT_RAM]; classify by NPU support so a Tier-1 phone is
     * never locked out while an unsupported SoC still sees the safe CPU-only confirmation gate.
     */
    fun classify(
        totalRamBytes: Long,
        socProfile: DspSkelExtractor.SocProfile,
    ): HardwareCompatibilityReport {
        val tier1Npu = isTier1Npu(socProfile.tier)
        if (totalRamBytes <= 0L) {
            val fallbackTier = if (tier1Npu) {
                HardwareCompatibilityTier.TIER1_READY
            } else {
                HardwareCompatibilityTier.CPU_ONLY_SLOW
            }
            return HardwareCompatibilityReport(
                tier = fallbackTier,
                totalRamBytes = totalRamBytes,
                socProfile = socProfile,
                detectedRamGbLabel = "",
                ramUnknownFallback = true,
            )
        }

        val detectedLabel = formatDetectedRamGb(totalRamBytes)
        val tier = when {
            totalRamBytes < MIN_REQUIRED_RAM_BYTES -> HardwareCompatibilityTier.INSUFFICIENT_RAM
            tier1Npu -> HardwareCompatibilityTier.TIER1_READY
            else -> HardwareCompatibilityTier.CPU_ONLY_SLOW
        }
        return HardwareCompatibilityReport(
            tier = tier,
            totalRamBytes = totalRamBytes,
            socProfile = socProfile,
            detectedRamGbLabel = detectedLabel,
            ramUnknownFallback = false,
        )
    }

    fun classify(
        totalRamBytes: Long,
        socTier: DspSkelExtractor.SupportTier,
        detectedSoc: String = "",
    ): HardwareCompatibilityReport {
        val syntheticProfile = DspSkelExtractor.SocProfile(
            tier = socTier,
            targetArch = when (socTier) {
                DspSkelExtractor.SupportTier.BETA_SM8975,
                DspSkelExtractor.SupportTier.BETA_SM8950,
                DspSkelExtractor.SupportTier.VERIFIED_SM8850,
                DspSkelExtractor.SupportTier.BETA_SM8845,
                DspSkelExtractor.SupportTier.BETA_SM8835,
                DspSkelExtractor.SupportTier.BETA_FUTURE_FLAGSHIP,
                -> "v81"
                DspSkelExtractor.SupportTier.BETA_SM8750 -> "v79"
                DspSkelExtractor.SupportTier.UNSUPPORTED -> null
            },
            detectedSoc = detectedSoc.ifBlank { socTier.wire },
            badgeLabel = socTier.wire,
        )
        return classify(totalRamBytes = totalRamBytes, socProfile = syntheticProfile)
    }

    /**
     * Reads physical total RAM bytes via `ActivityManager.MemoryInfo.totalMem`, falling back to
     * `/proc/meminfo` via [MemoryGuard.readPhysicalMemInfo] only if `totalMem <= 0L`.
     */
    fun readTotalPhysicalRamBytes(context: Context): Long {
        val amTotal = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            mi.totalMem
        }.getOrDefault(0L)
        if (amTotal > 0L) return amTotal

        val procMb = runCatching {
            MemoryGuard.readPhysicalMemInfo(context).memTotalMb
        }.getOrDefault(0L)
        return if (procMb > 0L) procMb * 1024L * 1024L else 0L
    }

    fun inspect(
        context: Context,
        socOverride: DspSkelExtractor.SocProfile? = null,
    ): HardwareCompatibilityReport {
        val totalRamBytes = readTotalPhysicalRamBytes(context)
        val soc = socOverride ?: DspSkelExtractor.probeDeviceSupport()
        return classify(totalRamBytes = totalRamBytes, socProfile = soc)
    }
}
