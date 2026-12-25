// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.os.Build
import kotlin.math.ceil

/**
 * Physical RAM device tier derived from `ActivityManager.MemoryInfo.totalMem` and `/proc/meminfo`
 * `MemTotal` (strictly physical DRAM — immune to OEM RAM Plus / Memory Extension virtual swap).
 *
 * Kernel carveouts (modem, TrustZone, display/GPU pools) cause real marketed devices to report:
 * - 8 GB devices:  ~7.0–7.9 GiB (`~7,168–8,090 MiB`) -> [TIER_8GB]
 * - 12 GB devices: ~10.5–12.0 GiB (`~10,752–12,288 MiB`) -> [TIER_12GB]
 * - 16 GB+ devices: >= 14.5 GiB (`>= 14,500 MiB`) -> [TIER_16GB_PLUS]
 */
enum class DeviceRamTier(val wire: String) {
    /** `< 6.0 GiB` physical DRAM (`< 6,144 MiB`, e.g. 4 GB / 6 GB devices). */
    SUB_8GB("sub_8gb"),

    /** `6.0 GiB .. < 10,000 MiB` physical DRAM (all real 8 GB phones/tablets). */
    TIER_8GB("tier_8gb"),

    /** `10,000 MiB .. < 14,500 MiB` physical DRAM (all real 12 GB phones/tablets). */
    TIER_12GB("tier_12gb"),

    /** `>= 14,500 MiB` physical DRAM (16 GB / 18 GB / 24 GB+ flagships) or unknown telemetry fallback. */
    TIER_16GB_PLUS("tier_16gb_plus"),
}

/**
 * Live RAM + ZRAM snapshot combining Android `ActivityManager.MemoryInfo` (`totalMem`, `availMem`,
 * `lowMemory`) and Linux `/proc/meminfo` (`MemTotal`, `MemAvailable`, `SwapTotal`, `SwapFree`).
 */
data class LiveMemorySnapshot(
    val totalMemBytes: Long = 0L,
    val availMemBytes: Long = 0L,
    val procMemAvailMb: Long = 0L,
    val swapTotalMb: Long = 0L,
    val swapFreeMb: Long = -1L,
    val lowMemoryFlag: Boolean = false,
) {
    val memTotalMb: Long
        get() = if (totalMemBytes > 0L) totalMemBytes / (1024L * 1024L) else 0L

    val amAvailMb: Long
        get() = if (availMemBytes > 0L) availMemBytes / (1024L * 1024L) else 0L

    /**
     * Conservative available RAM in MiB: uses `min(ActivityManager.availMem, /proc/meminfo MemAvailable)`
     * when both are positive, or whichever reading is available.
     */
    val effectiveAvailMb: Long
        get() = when {
            amAvailMb > 0L && procMemAvailMb > 0L -> minOf(amAvailMb, procMemAvailMb)
            procMemAvailMb > 0L -> procMemAvailMb
            amAvailMb > 0L -> amAvailMb
            else -> 0L
        }

    val ramTier: DeviceRamTier
        get() = DeviceMemoryTierPolicy.classifyRamTier(memTotalMb)

    /**
     * `true` when ZRAM/swap is nearly exhausted (`swapTotalMb >= 512` and `swapFreeMb <= 256`),
     * signaling imminent Android LMKD PSI kills even if `MemAvailable` still sits slightly above floor.
     */
    val isSwapExhausted: Boolean
        get() = DeviceMemoryTierPolicy.isSwapExhausted(swapTotalMb = swapTotalMb, swapFreeMb = swapFreeMb)

    /**
     * `true` when ZRAM/swap free headroom is tightly constrained (`swapTotalMb >= 1024` and `swapFreeMb <= 512`).
     */
    val isSwapConstrained: Boolean
        get() = DeviceMemoryTierPolicy.isSwapConstrained(swapTotalMb = swapTotalMb, swapFreeMb = swapFreeMb)

    companion object {
        fun fromMb(
            memTotalMb: Long,
            memAvailMb: Long,
            swapTotalMb: Long = 0L,
            swapFreeMb: Long = -1L,
            lowMemoryFlag: Boolean = false,
        ): LiveMemorySnapshot = LiveMemorySnapshot(
            totalMemBytes = if (memTotalMb > 0L) memTotalMb * 1024L * 1024L else 0L,
            availMemBytes = if (memAvailMb > 0L) memAvailMb * 1024L * 1024L else 0L,
            procMemAvailMb = memAvailMb.coerceAtLeast(0L),
            swapTotalMb = swapTotalMb.coerceAtLeast(0L),
            swapFreeMb = swapFreeMb,
            lowMemoryFlag = lowMemoryFlag,
        )
    }
}

/**
 * Vision (`27L ViT`, `~458 MiB` + scratch) RAM-tier leasing mode.
 */
enum class VisionLeasePolicy(val wire: String) {
    /** 16 GB+ with healthy memory headroom: ViT runs co-resident alongside resident LLM. */
    CO_RESIDENT("co_resident"),

    /** `<= 12 GB` devices (or pressured 16 GB+): shrink LLM elastic pool BEFORE ViT maps memory. */
    SHRINK_LLM_BEFORE_LOAD("shrink_llm_before_load"),
}

/**
 * Voice (`Cohere ASR ~281 MiB + Audar TTS ~752 MiB = ~1,033 MiB`) RAM-tier leasing mode.
 */
enum class VoiceLeasePolicy(val wire: String) {
    /** 16 GB+ healthy headroom: non-evicting CPU voice (`LeaseRequirement.NONE`, `GAP-A02`). */
    CO_RESIDENT_NONE("co_resident_none"),

    /** 12 GB devices (or pressured 16 GB+): shrink LLM growth chunks before Voice opens; release on idle. */
    ELASTIC_SHRINK_COEXIST("elastic_shrink_coexist"),

    /**
     * 8 GB devices (`< 10 GB` physical DRAM): strict turn-taking sequential lease.
     * Never co-reside ASR + TTS + full LLM simultaneously: shrink LLM -> load ONLY ASR -> transcribe ->
     * unload ASR -> LLM reply -> shrink LLM -> load ONLY TTS -> speak -> unload TTS.
     */
    TURN_TAKING_SEQUENTIAL("turn_taking_sequential"),
}

/**
 * Turn phase inside a Voice session used to enforce strict 8 GB sequential turn-taking.
 */
enum class VoiceTurnPhase(val wire: String) {
    IDLE("idle"),
    ASR_LISTENING("asr_listening"),
    LLM_THINKING("llm_thinking"),
    TTS_SPEAKING("tts_speaking"),
}

/**
 * Concrete leasing action computed for a Voice turn phase on the current device memory snapshot.
 */
data class VoiceLeaseDecision(
    val policy: VoiceLeasePolicy,
    val phase: VoiceTurnPhase,
    val leaseRequirement: LeaseRequirement,
    val ramTier: DeviceRamTier,
    val shrinkLlmBeforeLoad: Boolean,
    val unloadVoiceBeforeLlm: Boolean,
    val singleComponentOnly: Boolean,
    val releaseVoiceAfterPhase: Boolean,
    val targetReclaimMb: Long,
    val reason: String,
)

/**
 * Result of executing a Vision (`ViT`) pre-load lease check/handoff.
 */
data class VisionLeaseResult(
    val policy: VisionLeasePolicy,
    val leaseRequirement: LeaseRequirement,
    val ramTier: DeviceRamTier,
    val shrunkEngineBeforeLoad: Boolean,
    val snapshot: LiveMemorySnapshot,
    val reason: String,
)

/**
 * Typed capability guard reason for local Image Generation (`~5.2 GiB` peak stage in `:image`).
 */
enum class ImageCapabilityBlockReason(val wire: String) {
    NONE("none"),
    RAM_BELOW_10GB("ram_below_10gb"),
    LIVE_MEM_AVAILABLE_TOO_LOW("live_mem_available_too_low"),
}

/**
 * Pure typed capability check result for local Image Generation (`~5.2 GiB` peak stage).
 * Requires zero extra UI buttons or settings toggles.
 */
data class ImageCapabilityDecision(
    val supported: Boolean,
    val reasonCode: ImageCapabilityBlockReason,
    val ramTier: DeviceRamTier,
    val detectedRamMb: Long,
    val minRequiredRamMb: Long = DeviceMemoryTierPolicy.IMAGE_GEN_MIN_TOTAL_RAM_MB,
    val messageEn: String = "",
    val messageAr: String = "",
) {
    fun localizedMessage(isArabic: Boolean): String = if (isArabic) messageAr else messageEn
}

/**
 * Decision emitted by [ElasticRegrowChurnGuard.canRegrow] to prevent `shrink -> regrow -> LMKD OOM`
 * ping-pong churn (especially on aggressive OEM LMKDs like Xiaomi / Redmi / POCO HyperOS).
 */
data class RegrowDecision(
    val allowed: Boolean,
    val reason: String,
    val remainingCooldownMs: Long = 0L,
    val sessionCeilingLocked: Boolean = false,
)

/**
 * Pure JVM-testable RAM-tier and mutual-exclusion policy engine (P0-3).
 * Everything runs 100% automatically behind the scenes with zero user-facing knobs or extra buttons.
 */
object DeviceMemoryTierPolicy {
    /** Real 8 GB phones report `~7.0–7.9 GiB`; 6 GB phones report `~5.2–5.8 GiB`. */
    const val EIGHT_GB_MIN_TOTAL_RAM_MB: Long = 6_144L

    /** Real 12 GB phones report `~10.5–12.0 GiB`; matches `HardwareCompatibility.MIN_REQUIRED_RAM_MIB`. */
    const val TWELVE_GB_MIN_TOTAL_RAM_MB: Long = 10_000L

    /** Real 16 GB+ flagships report `>= 14.5 GiB` (`14,500 MiB`). */
    const val SIXTEEN_GB_MIN_TOTAL_RAM_MB: Long = 14_500L

    /** Hard capability floor for `~5.2 GiB` Ming-Image-0.2-Design `:image` stage (`< 10 GB` blocked cleanly). */
    const val IMAGE_GEN_MIN_TOTAL_RAM_MB: Long = 10_000L

    /** Verified component peak memory footprints (`MOBIINFER_8GB_12GB_V7_ARCHITECTURE.md` §4). */
    const val VISION_VIT_ESTIMATED_RAM_MB: Long = 520L
    const val VOICE_ASR_ESTIMATED_RAM_MB: Long = 320L
    const val VOICE_TTS_ESTIMATED_RAM_MB: Long = 800L
    const val VOICE_COMBINED_ESTIMATED_RAM_MB: Long = 1_120L
    const val IMAGE_GEN_ESTIMATED_RAM_MB: Long = 5_200L

    /** Live pressure thresholds for escalating 16 GB+ co-resident policies automatically. */
    const val VISION_16GB_PRESSURE_FLOOR_MB: Long = 1_800L
    const val VOICE_16GB_PRESSURE_FLOOR_MB: Long = 1_800L

    /** `/proc/meminfo` ZRAM `SwapFree` exhaustion thresholds. */
    const val SWAP_EXHAUSTION_MIN_TOTAL_MB: Long = 512L
    const val SWAP_EXHAUSTION_CRITICAL_FREE_MB: Long = 256L
    const val SWAP_CONSTRAINED_MIN_TOTAL_MB: Long = 1_024L
    const val SWAP_CONSTRAINED_FREE_MB: Long = 512L

    /** Automatic 8 GB & 12 GB engine runtime caps (100% automatic behind the scenes). */
    const val EIGHT_GB_DMA40_CAP_MB: Long = 3_072L
    const val EIGHT_GB_DEFAULT_MAX_CONTEXT: Int = 8_192
    const val TWELVE_GB_DMA40_CAP_MB: Long = 6_656L

    /** Regrow rebound floors preventing premature regrow right near LMKD kill threshold. */
    const val REGROW_REBOUND_FLOOR_16GB_MB: Long = 2_048L
    const val REGROW_REBOUND_FLOOR_12GB_MB: Long = 1_600L
    const val REGROW_REBOUND_FLOOR_8GB_MB: Long = 1_150L

    fun classifyRamTier(memTotalMb: Long): DeviceRamTier = when {
        memTotalMb <= 0L -> DeviceRamTier.TIER_16GB_PLUS
        memTotalMb < EIGHT_GB_MIN_TOTAL_RAM_MB -> DeviceRamTier.SUB_8GB
        memTotalMb < TWELVE_GB_MIN_TOTAL_RAM_MB -> DeviceRamTier.TIER_8GB
        memTotalMb < SIXTEEN_GB_MIN_TOTAL_RAM_MB -> DeviceRamTier.TIER_12GB
        else -> DeviceRamTier.TIER_16GB_PLUS
    }

    fun classifyRamTierFromBytes(totalRamBytes: Long): DeviceRamTier =
        if (totalRamBytes <= 0L) DeviceRamTier.TIER_16GB_PLUS
        else classifyRamTier(totalRamBytes / (1024L * 1024L))

    fun isSwapExhausted(swapTotalMb: Long, swapFreeMb: Long): Boolean =
        swapTotalMb >= SWAP_EXHAUSTION_MIN_TOTAL_MB &&
            swapFreeMb in 0L..SWAP_EXHAUSTION_CRITICAL_FREE_MB

    fun isSwapConstrained(swapTotalMb: Long, swapFreeMb: Long): Boolean =
        swapTotalMb >= SWAP_CONSTRAINED_MIN_TOTAL_MB &&
            swapFreeMb in 0L..SWAP_CONSTRAINED_FREE_MB

    /**
     * Detects aggressive OEM LMKD / NPU mmap churn platforms (Xiaomi / Redmi / POCO / BlackShark
     * HyperOS / MIUI), matching MobiInfer-Android's verified `ModelPrefsStore.kt` guard.
     */
    fun isXiaomiHyperOsFamily(
        manufacturer: String = defaultOemManufacturer(),
        brand: String = defaultOemBrand(),
    ): Boolean {
        val combined = "${manufacturer.trim()} ${brand.trim()}".lowercase()
        return combined.contains("xiaomi") ||
            combined.contains("redmi") ||
            combined.contains("poco") ||
            combined.contains("blackshark")
    }

    fun defaultOemManufacturer(): String = runCatching { Build.MANUFACTURER.orEmpty() }.getOrDefault("")
    fun defaultOemBrand(): String = runCatching { Build.BRAND.orEmpty() }.getOrDefault("")

    fun reboundFloorMbForTier(tier: DeviceRamTier): Long = when (tier) {
        DeviceRamTier.TIER_16GB_PLUS -> REGROW_REBOUND_FLOOR_16GB_MB
        DeviceRamTier.TIER_12GB -> REGROW_REBOUND_FLOOR_12GB_MB
        DeviceRamTier.TIER_8GB, DeviceRamTier.SUB_8GB -> REGROW_REBOUND_FLOOR_8GB_MB
    }

    /**
     * Resolves Vision (`27L ViT`) leasing policy:
     * - `<= 12 GB` devices (`TIER_12GB`, `TIER_8GB`, `SUB_8GB`): ALWAYS [VisionLeasePolicy.SHRINK_LLM_BEFORE_LOAD].
     * - `16 GB+` devices: [VisionLeasePolicy.CO_RESIDENT] when headroom is healthy, escalating to
     *   [VisionLeasePolicy.SHRINK_LLM_BEFORE_LOAD] if `lowMemory`, ZRAM exhausted, or `availMem < 1,800 MiB`.
     */
    fun resolveVisionLeasePolicy(snapshot: LiveMemorySnapshot): VisionLeasePolicy {
        val tier = snapshot.ramTier
        if (tier != DeviceRamTier.TIER_16GB_PLUS) {
            return VisionLeasePolicy.SHRINK_LLM_BEFORE_LOAD
        }
        val underPressure = snapshot.lowMemoryFlag ||
            snapshot.isSwapExhausted ||
            (snapshot.effectiveAvailMb in 1L until VISION_16GB_PRESSURE_FLOOR_MB)
        return if (underPressure) {
            VisionLeasePolicy.SHRINK_LLM_BEFORE_LOAD
        } else {
            VisionLeasePolicy.CO_RESIDENT
        }
    }

    /**
     * Resolves Voice (`ASR + TTS`) leasing policy:
     * - `8 GB` / `SUB_8GB`: ALWAYS [VoiceLeasePolicy.TURN_TAKING_SEQUENTIAL].
     * - `12 GB`: [VoiceLeasePolicy.ELASTIC_SHRINK_COEXIST].
     * - `16 GB+`: [VoiceLeasePolicy.CO_RESIDENT_NONE] when healthy (`GAP-A02`), escalating to
     *   [VoiceLeasePolicy.ELASTIC_SHRINK_COEXIST] if live memory/swap is under pressure.
     */
    fun resolveVoiceLeasePolicy(snapshot: LiveMemorySnapshot): VoiceLeasePolicy {
        return when (snapshot.ramTier) {
            DeviceRamTier.SUB_8GB, DeviceRamTier.TIER_8GB -> VoiceLeasePolicy.TURN_TAKING_SEQUENTIAL
            DeviceRamTier.TIER_12GB -> VoiceLeasePolicy.ELASTIC_SHRINK_COEXIST
            DeviceRamTier.TIER_16GB_PLUS -> {
                val underPressure = snapshot.lowMemoryFlag ||
                    snapshot.isSwapExhausted ||
                    (snapshot.effectiveAvailMb in 1L until VOICE_16GB_PRESSURE_FLOOR_MB)
                if (underPressure) {
                    VoiceLeasePolicy.ELASTIC_SHRINK_COEXIST
                } else {
                    VoiceLeasePolicy.CO_RESIDENT_NONE
                }
            }
        }
    }

    /**
     * Computes exact turn-level Voice lease action for [phase] under [snapshot].
     */
    fun resolveVoiceLeaseDecision(
        snapshot: LiveMemorySnapshot,
        phase: VoiceTurnPhase,
    ): VoiceLeaseDecision {
        val tier = snapshot.ramTier
        val policy = resolveVoiceLeasePolicy(snapshot)
        return when (policy) {
            VoiceLeasePolicy.CO_RESIDENT_NONE -> VoiceLeaseDecision(
                policy = policy,
                phase = phase,
                leaseRequirement = LeaseRequirement.NONE,
                ramTier = tier,
                shrinkLlmBeforeLoad = false,
                unloadVoiceBeforeLlm = false,
                singleComponentOnly = false,
                releaseVoiceAfterPhase = false,
                targetReclaimMb = 0L,
                reason = "16gb_co_resident_none",
            )

            VoiceLeasePolicy.ELASTIC_SHRINK_COEXIST -> {
                val needsShrink = phase == VoiceTurnPhase.ASR_LISTENING || phase == VoiceTurnPhase.TTS_SPEAKING
                val reclaimMb = when (phase) {
                    VoiceTurnPhase.ASR_LISTENING -> VOICE_ASR_ESTIMATED_RAM_MB
                    VoiceTurnPhase.TTS_SPEAKING -> VOICE_COMBINED_ESTIMATED_RAM_MB
                    else -> 0L
                }
                VoiceLeaseDecision(
                    policy = policy,
                    phase = phase,
                    leaseRequirement = if (needsShrink) LeaseRequirement.SHRINK_LLM_BEFORE_LOAD else LeaseRequirement.NONE,
                    ramTier = tier,
                    shrinkLlmBeforeLoad = needsShrink,
                    unloadVoiceBeforeLlm = false,
                    singleComponentOnly = false,
                    releaseVoiceAfterPhase = false,
                    targetReclaimMb = reclaimMb,
                    reason = if (needsShrink) "12gb_elastic_shrink_for_voice_${phase.wire}" else "12gb_voice_${phase.wire}",
                )
            }

            VoiceLeasePolicy.TURN_TAKING_SEQUENTIAL -> when (phase) {
                VoiceTurnPhase.ASR_LISTENING -> VoiceLeaseDecision(
                    policy = policy,
                    phase = phase,
                    leaseRequirement = LeaseRequirement.TURN_TAKING_EXCLUSIVE,
                    ramTier = tier,
                    shrinkLlmBeforeLoad = true,
                    unloadVoiceBeforeLlm = false,
                    singleComponentOnly = true,
                    releaseVoiceAfterPhase = true,
                    targetReclaimMb = VOICE_ASR_ESTIMATED_RAM_MB + 512L,
                    reason = "8gb_turn_taking_asr_only",
                )

                VoiceTurnPhase.LLM_THINKING -> VoiceLeaseDecision(
                    policy = policy,
                    phase = phase,
                    leaseRequirement = LeaseRequirement.ENGINE_RESIDENT,
                    ramTier = tier,
                    shrinkLlmBeforeLoad = false,
                    unloadVoiceBeforeLlm = true,
                    singleComponentOnly = true,
                    releaseVoiceAfterPhase = true,
                    targetReclaimMb = 0L,
                    reason = "8gb_turn_taking_release_voice_for_llm",
                )

                VoiceTurnPhase.TTS_SPEAKING -> VoiceLeaseDecision(
                    policy = policy,
                    phase = phase,
                    leaseRequirement = LeaseRequirement.TURN_TAKING_EXCLUSIVE,
                    ramTier = tier,
                    shrinkLlmBeforeLoad = true,
                    unloadVoiceBeforeLlm = false,
                    singleComponentOnly = true,
                    releaseVoiceAfterPhase = true,
                    targetReclaimMb = VOICE_TTS_ESTIMATED_RAM_MB + 400L,
                    reason = "8gb_turn_taking_tts_only",
                )

                VoiceTurnPhase.IDLE -> VoiceLeaseDecision(
                    policy = policy,
                    phase = phase,
                    leaseRequirement = LeaseRequirement.NONE,
                    ramTier = tier,
                    shrinkLlmBeforeLoad = false,
                    unloadVoiceBeforeLlm = true,
                    singleComponentOnly = true,
                    releaseVoiceAfterPhase = true,
                    targetReclaimMb = 0L,
                    reason = "8gb_turn_taking_idle",
                )
            }
        }
    }

    /**
     * Evaluates whether local Image Generation (`~5.2 GiB` peak stage in `:image`) is supported on
     * this device. Cleanly blocks `< 10 GB` (`< 10,000 MiB` physical DRAM) with a typed reason and
     * bilingual EN/AR user message — zero extra UI buttons or settings toggles.
     */
    fun evaluateImageGenerationCapability(snapshot: LiveMemorySnapshot): ImageCapabilityDecision {
        val totalMb = snapshot.memTotalMb
        val tier = snapshot.ramTier
        if (totalMb in 1L until IMAGE_GEN_MIN_TOTAL_RAM_MB) {
            val approxGb = formatApproxGb(totalMb)
            return ImageCapabilityDecision(
                supported = false,
                reasonCode = ImageCapabilityBlockReason.RAM_BELOW_10GB,
                ramTier = tier,
                detectedRamMb = totalMb,
                minRequiredRamMb = IMAGE_GEN_MIN_TOTAL_RAM_MB,
                messageEn = "Local image generation requires at least 10 GB of device RAM ($approxGb detected). " +
                    "Core AI chat, vision, and voice work automatically on this device.",
                messageAr = "يتطلب إنشاء الصور محلياً ذاكرة لا تقل عن 10 جيجابايت (تم اكتشاف $approxGb). " +
                    "تعمل المحادثة والرؤية والصوت تلقائياً على هذا الجهاز.",
            )
        }
        return ImageCapabilityDecision(
            supported = true,
            reasonCode = ImageCapabilityBlockReason.NONE,
            ramTier = tier,
            detectedRamMb = totalMb,
            minRequiredRamMb = IMAGE_GEN_MIN_TOTAL_RAM_MB,
        )
    }

    private fun formatApproxGb(memTotalMb: Long): String {
        if (memTotalMb <= 0L) return "< 10 GB"
        val gib = memTotalMb.toDouble() / 1024.0
        val bucket = when {
            gib <= 2.2 -> 2
            gib <= 3.2 -> 3
            gib <= 4.3 -> 4
            gib <= 6.3 -> 6
            gib <= 8.4 -> 8
            gib <= 10.2 -> 10
            else -> ceil(gib).toInt()
        }
        return "~$bucket GB"
    }
}

/**
 * No-Regrow-Churn Guard preventing `LMKD shrink -> regrow -> LMKD SIGKILL` oscillation.
 *
 * Inspired by MobiInfer-Android's verified Xiaomi HyperOS finding (`ModelPrefsStore.kt`):
 * - On **Xiaomi / Redmi / POCO / BlackShark HyperOS** (`aggressiveOem = true`), once ANY elastic
 *   shrink occurs in a session (LMKD pressure OR proactive lease shrink), the shrunken ceiling is
 *   held for the rest of the session (`sessionCeilingLocked = true` / `hyperOsProactiveShrinkLocked = true`)
 *   to avoid repeated NPU/DMA-BUF `unmap/remap` churn and aggressive HyperOS kills.
 * - On **all other Android OEMs**, an LMKD/pressure-forced shrink enforces a monotonic cooldown
 *   (`60 s` on `>= 12 GB`, `120 s` on `8 GB`) plus rebound headroom hysteresis (`MemAvailable` rebound
 *   and healthy `SwapFree`), and automatically latches the shrunken ceiling for the session if
 *   `>= 2` pressure shrinks occur in the same engine epoch.
 */
class ElasticRegrowChurnGuard(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val standardCooldownMs: Long = DEFAULT_REGROW_COOLDOWN_MS,
    val eightGbCooldownMs: Long = EIGHT_GB_REGROW_COOLDOWN_MS,
    val sessionLockPressureThreshold: Int = DEFAULT_SESSION_LOCK_PRESSURE_THRESHOLD,
    val oemManufacturer: String = DeviceMemoryTierPolicy.defaultOemManufacturer(),
    val oemBrand: String = DeviceMemoryTierPolicy.defaultOemBrand(),
) {
    val isAggressiveOem: Boolean =
        DeviceMemoryTierPolicy.isXiaomiHyperOsFamily(oemManufacturer, oemBrand)

    private var lastPressureShrinkAtMs: Long = Long.MIN_VALUE
    private var pressureShrinkCount: Int = 0
    private var sessionCeilingLocked: Boolean = false
    private var sessionLockReason: String = ""
    private var hyperOsProactiveShrinkLocked: Boolean = false

    @Synchronized
    fun isSessionCeilingLocked(): Boolean = sessionCeilingLocked || hyperOsProactiveShrinkLocked

    @Synchronized
    fun observedPressureShrinkCount(): Int = pressureShrinkCount

    /**
     * Records an LMKD / `onTrimMemory` / `MemAvailable` / `SwapFree` pressure-forced elastic shrink.
     */
    @Synchronized
    fun recordPressureShrink(
        reason: String,
        nowMs: Long = clockMs(),
    ) {
        lastPressureShrinkAtMs = nowMs
        pressureShrinkCount++
        if (isAggressiveOem) {
            sessionCeilingLocked = true
            sessionLockReason = "session_ceiling_locked_hyperos"
        } else if (pressureShrinkCount >= sessionLockPressureThreshold.coerceAtLeast(1)) {
            sessionCeilingLocked = true
            sessionLockReason = "session_ceiling_locked_repeated_pressure"
        }
    }

    /**
     * Records a proactive lease shrink (e.g. temporary Vision/Voice handoff).
     * On Xiaomi/HyperOS, avoids repeated `munmap/remap` churn by holding the shrunken ceiling for the
     * session; on standard OEMs, permits regrow once the handoff completes if no LMKD pressure occurred.
     */
    @Synchronized
    fun recordProactiveLeaseShrink(
        reason: String,
        nowMs: Long = clockMs(),
    ) {
        if (isAggressiveOem) {
            hyperOsProactiveShrinkLocked = true
        }
    }

    /**
     * Evaluates whether elastic expert-cache regrow (`POST /v1/harmony/reclaim`) is currently safe.
     */
    @Synchronized
    fun canRegrow(
        nowMs: Long = clockMs(),
        memAvailMb: Long = 0L,
        swapTotalMb: Long = 0L,
        swapFreeMb: Long = -1L,
        ramTier: DeviceRamTier = DeviceRamTier.TIER_12GB,
    ): RegrowDecision {
        if (sessionCeilingLocked) {
            return RegrowDecision(
                allowed = false,
                reason = sessionLockReason.ifBlank { "session_ceiling_locked" },
                remainingCooldownMs = Long.MAX_VALUE,
                sessionCeilingLocked = true,
            )
        }
        if (hyperOsProactiveShrinkLocked) {
            return RegrowDecision(
                allowed = false,
                reason = "hyperos_no_regrow_churn",
                remainingCooldownMs = Long.MAX_VALUE,
                sessionCeilingLocked = true,
            )
        }
        if (lastPressureShrinkAtMs != Long.MIN_VALUE) {
            val requiredCooldown = when (ramTier) {
                DeviceRamTier.TIER_8GB, DeviceRamTier.SUB_8GB -> eightGbCooldownMs.coerceAtLeast(0L)
                else -> standardCooldownMs.coerceAtLeast(0L)
            }
            val elapsed = (nowMs - lastPressureShrinkAtMs).coerceAtLeast(0L)
            if (elapsed < requiredCooldown) {
                return RegrowDecision(
                    allowed = false,
                    reason = "cooldown_active",
                    remainingCooldownMs = requiredCooldown - elapsed,
                    sessionCeilingLocked = false,
                )
            }
        }
        if (DeviceMemoryTierPolicy.isSwapExhausted(swapTotalMb = swapTotalMb, swapFreeMb = swapFreeMb)) {
            return RegrowDecision(
                allowed = false,
                reason = "swap_exhausted",
                remainingCooldownMs = 0L,
                sessionCeilingLocked = false,
            )
        }
        val minReboundMb = DeviceMemoryTierPolicy.reboundFloorMbForTier(ramTier)
        if (memAvailMb in 1L until minReboundMb) {
            return RegrowDecision(
                allowed = false,
                reason = "mem_rebound_insufficient",
                remainingCooldownMs = 0L,
                sessionCeilingLocked = false,
            )
        }
        return RegrowDecision(
            allowed = true,
            reason = "ok",
            remainingCooldownMs = 0L,
            sessionCeilingLocked = false,
        )
    }

    /**
     * Resets session-level churn latches ONLY when a fresh engine epoch / new model session begins.
     */
    @Synchronized
    fun resetSession() {
        lastPressureShrinkAtMs = Long.MIN_VALUE
        pressureShrinkCount = 0
        sessionCeilingLocked = false
        sessionLockReason = ""
        hyperOsProactiveShrinkLocked = false
    }

    companion object {
        const val DEFAULT_REGROW_COOLDOWN_MS: Long = 60_000L
        const val EIGHT_GB_REGROW_COOLDOWN_MS: Long = 120_000L
        const val DEFAULT_SESSION_LOCK_PRESSURE_THRESHOLD: Int = 2
    }
}
