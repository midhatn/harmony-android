// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.ActivityManager
import android.content.Context
import androidx.compose.runtime.Immutable
import kotlin.math.ceil

/**
 * Pre-download hardware compatibility tier used on Screen #1 to guide users cleanly across
 * 8 GB / 12 GB / 16 GB+ devices and protect `< 8 GB` (`< 6.0 GiB` kernel `totalMem`) phones
 * from wasting storage only to hit `lmkd` OOM.
 */
enum class HardwareCompatibilityTier(val wire: String) {
    /** `>= 8 GB` physical RAM (`>= 6,144 MiB` kernel `totalMem`) + Tier-1 Hexagon NPU. Zero friction (8 GB runs automatic elastic low-RAM profile). */
    TIER1_READY("TIER1_READY"),

    /** `>= 8 GB` physical RAM + non-Tier-1 SoC (runs on ARM64 CPU; requires confirmation before download). */
    CPU_ONLY_SLOW("CPU_ONLY_SLOW"),

    /** `< 8 GB` physical RAM (`totalMem < 6,144 MiB`, e.g. 4 GB / 6 GB phones). Blocks accidental 35B download and routes to Demo / BYOM. */
    INSUFFICIENT_RAM("INSUFFICIENT_RAM"),
}

@Immutable
data class HardwareCompatibilityReport(
    val tier: HardwareCompatibilityTier,
    val totalRamBytes: Long,
    val socProfile: DspSkelExtractor.SocProfile,
    val detectedRamGbLabel: String,
    val ramUnknownFallback: Boolean = false,
    val ramTier: DeviceRamTier = DeviceMemoryTierPolicy.classifyRamTierFromBytes(totalRamBytes),
) {
    val allowsDirectDownload: Boolean
        get() = tier == HardwareCompatibilityTier.TIER1_READY

    val requiresSlowCpuConfirmation: Boolean
        get() = tier == HardwareCompatibilityTier.CPU_ONLY_SLOW

    val blocksOfficial35bDownload: Boolean
        get() = tier == HardwareCompatibilityTier.INSUFFICIENT_RAM

    /** `true` when running on an 8 GB phone (`6.0 GiB .. < 10,000 MiB` physical DRAM) under automatic elastic mode. */
    val usesAutomatic8GbElasticProfile: Boolean
        get() = !ramUnknownFallback && ramTier == DeviceRamTier.TIER_8GB

    /** Local Image Generation unlocks automatically on `>= 8 GB` (`>= 6,144 MiB`) physical RAM (`8 GB..10 GB` runs Path-A-strict automatically). */
    val supportsImageGeneration: Boolean
        get() = ramUnknownFallback || totalRamBytes >= HardwareCompatibility.IMAGE_GEN_MIN_RAM_BYTES

    /** `true` when `8 GB..10 GB` physical DRAM automatically enforces Path-A-strict (`--dit-cache-mb -1`) + OpenCL `WanVAE`. */
    val usesImagePathAStrict: Boolean
        get() = !ramUnknownFallback && ramTier == DeviceRamTier.TIER_8GB
}

/**
 * Pure JVM-testable pre-download hardware compatibility classifier plus Android
 * `ActivityManager.MemoryInfo.totalMem` reader.
 *
 * Kernel RAM carveouts (modem, TrustZone, display/GPU pools) mean real Android phones typically report:
 * - 6 GB phones: `~5.2–5.8 GiB` -> blocked as [HardwareCompatibilityTier.INSUFFICIENT_RAM] (`< 6,144 MiB`)
 * - 8 GB phones: `~7.0–7.9 GiB` -> first-class Core AI + automatic Path-A-strict Image Generation (`supportsImageGeneration = true`)
 * - 12 GB phones: `~10.5–12.0 GiB` -> full Core AI + auto-cache Image Generation (`>= 10,000 MiB`)
 * - 16 GB+ phones: `>= 14.5 GiB` -> flagship full-resident mode
 */
object HardwareCompatibility {
    /** 8 GB physical RAM kernel floor (`6,144 MiB` = `6.0 GiB` catches 100% of real 8 GB phones while blocking `<= 6 GB`). */
    const val MIN_REQUIRED_RAM_MIB: Long = DeviceMemoryTierPolicy.EIGHT_GB_MIN_TOTAL_RAM_MB
    const val MIN_REQUIRED_RAM_BYTES: Long = MIN_REQUIRED_RAM_MIB * 1024L * 1024L // 6_442_450_944L B

    /** Local Image Generation physical RAM floor (`6,144 MiB` = `6_442_450_944L B`; `8 GB..10 GB` runs Path-A-strict automatically). */
    const val IMAGE_GEN_MIN_RAM_MIB: Long = DeviceMemoryTierPolicy.IMAGE_GEN_MIN_TOTAL_RAM_MB
    const val IMAGE_GEN_MIN_RAM_BYTES: Long = IMAGE_GEN_MIN_RAM_MIB * 1024L * 1024L // 6_442_450_944L B

    const val ADVERTISED_MIN_RAM_GB: Int = 8
    const val ADVERTISED_IMAGE_GEN_MIN_RAM_GB: Int = 8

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

    /**
     * Classifies physical RAM into 8 GB / 12 GB / 16 GB+ / Sub-8 GB tiers for automatic P0-3
     * mutual-exclusion leasing (Vision, Voice, Image Generation) without altering legacy 35B
     * compatibility report contracts.
     */
    fun classifyRamTier(totalRamBytes: Long): DeviceRamTier =
        DeviceMemoryTierPolicy.classifyRamTierFromBytes(totalRamBytes)

    /**
     * Typed capability check for local Image Generation (`:image`):
     * unlocks `>= 8 GB` (`>= 6,144 MiB`) automatically (`8 GB..10 GB` enforces Path-A-strict
     * `ditCacheMb = -1` + Adreno OpenCL `WanVAE`) while keeping `< 8 GB` (`SUB_8GB`) safely guarded.
     */
    fun evaluateImageGenerationCapability(
        totalRamBytes: Long,
        availMemBytes: Long = 0L,
    ): ImageCapabilityDecision = DeviceMemoryTierPolicy.evaluateImageGenerationCapability(
        LiveMemorySnapshot(
            totalMemBytes = totalRamBytes.coerceAtLeast(0L),
            availMemBytes = availMemBytes.coerceAtLeast(0L),
        ),
    )

    /**
     * Returns `true` when the device meets the automatic 8 GB elastic floor (`>= 6.0 GiB` kernel
     * `totalMem`, catching 100% of real 8 GB / 12 GB / 16 GB+ devices while blocking `<= 6 GB` trims).
     */
    fun supports8GbElasticCoreProfile(totalRamBytes: Long): Boolean {
        val tier = classifyRamTier(totalRamBytes)
        return tier != DeviceRamTier.SUB_8GB
    }
}
