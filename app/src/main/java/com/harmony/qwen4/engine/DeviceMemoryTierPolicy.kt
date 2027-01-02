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
     * `true` when ZRAM/swap is nearly exhausted (`swapTotalMb >= 1,024` and
     * `swapFreeMb <= max(512 MiB, 15% of swapTotalMb)` — strictly above Android 16 `lmkd`'s `10%`
     * kill floor), signaling imminent Android LMKD PSI kills even if `MemAvailable` still sits
     * slightly above floor.
     */
    val isSwapExhausted: Boolean
        get() = DeviceMemoryTierPolicy.isSwapExhausted(swapTotalMb = swapTotalMb, swapFreeMb = swapFreeMb)

    /**
     * `true` when ZRAM/swap free headroom is tightly constrained (`swapTotalMb >= 1,024` and
     * `swapFreeMb <= max(768 MiB, 22% of swapTotalMb)`).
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
 * Heavy Vision-Language OCR (`Nuqta-0.8B` `Q4VLOCR`, `~1.01 GiB` peak RSS) RAM-tier leasing mode.
 */
enum class OcrLeasePolicy(val wire: String) {
    /** 16 GB+ with healthy memory headroom: `Nuqta-0.8B` runs co-resident alongside resident LLM. */
    CO_RESIDENT("co_resident"),

    /** `<= 12 GB` devices (or pressured 16 GB+): shrink LLM elastic pool BEFORE `Nuqta-0.8B` maps memory. */
    SHRINK_LLM_BEFORE_LOAD("shrink_llm_before_load"),
}

/**
 * Result of executing an OCR (`Nuqta-0.8B` `Q4VLOCR`) pre-load lease check/handoff.
 */
data class OcrLeaseResult(
    val policy: OcrLeasePolicy,
    val leaseRequirement: LeaseRequirement,
    val ramTier: DeviceRamTier,
    val shrunkEngineBeforeLoad: Boolean,
    val targetReclaimMb: Long,
    val snapshot: LiveMemorySnapshot,
    val reason: String,
)

/**
 * DiT weight caching mode for local Image Generation (`Ming-Image-0.2-Design` / `FLUX.2`).
 * Backed by live SM8850 Gate 2 silicon verification (`#2019`):
 * - `>= 10 GB` (`AUTO_CACHE`, `--dit-cache-mb 0`): auto lmkd-safe RAM cache (`52.02 s`).
 * - `8 GB..10 GB` (`PATH_A_STRICT`, `--dit-cache-mb -1`): strict 2-slab UFS ping-pong streaming +
 *   Adreno OpenCL `WanVAE` (`52.15 s`, `+0.24%` overhead, `1.37 GiB` total system drop / `-4.50 GiB` saved,
 *   `100%` bit-exact SHA-256).
 */
enum class ImageDitCacheMode(val wire: String, val ditCacheMb: Int) {
    AUTO_CACHE("auto_cache", 0),
    PATH_A_STRICT("path_a_strict", -1),
}

/**
 * Automatic zero-button runtime execution profile for local Image Generation resolved from
 * physical device DRAM (`< 8 GB` blocked, `8 GB..10 GB` Path-A-strict + OpenCL VAE + `:engine`
 * shrink/unload, `>= 10 GB` auto-cache + OpenCL VAE).
 */
data class ImageGenExecutionProfile(
    val supported: Boolean,
    val ramTier: DeviceRamTier,
    val ditCacheMode: ImageDitCacheMode,
    val ditCacheMb: Int,
    val enableGpuVae: Boolean,
    val requiredMemMb: Long,
    val shrinkAndUnloadEngineBeforeImage: Boolean,
    val recommendedBaseResolution: Int,
    val reason: String,
)

/**
 * Typed capability guard reason for local Image Generation (`:image`).
 */
enum class ImageCapabilityBlockReason(val wire: String) {
    NONE("none"),
    RAM_BELOW_8GB("ram_below_8gb"),
    @Deprecated("Superseded by RAM_BELOW_8GB after Gate 2 Path-A-strict 8 GB unlock")
    RAM_BELOW_10GB("ram_below_10gb"),
    LIVE_MEM_AVAILABLE_TOO_LOW("live_mem_available_too_low"),
}

/**
 * Pure typed capability check result for local Image Generation.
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
    val ditCacheMb: Int = 0,
    val pathAStrict: Boolean = false,
    val enableGpuVae: Boolean = true,
    val recommendedBaseResolution: Int = DeviceMemoryTierPolicy.IMAGE_GEN_DEFAULT_BASE_RESOLUTION,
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

    /**
     * Hard capability floor for local Image Generation (`>= 8 GB` unlocked via Path-A-strict
     * `--dit-cache-mb -1` + Adreno OpenCL `WanVAE` at `1.37 GiB` system drop; `< 8 GB` safely guarded).
     */
    const val IMAGE_GEN_MIN_TOTAL_RAM_MB: Long = EIGHT_GB_MIN_TOTAL_RAM_MB // 6_144L

    /** Devices in `8 GB..10 GB` (`6,144 .. < 10,000 MiB`) automatically enforce Path-A-strict (`ditCacheMb = -1`). */
    const val IMAGE_GEN_PATH_A_STRICT_MAX_RAM_MB: Long = TWELVE_GB_MIN_TOTAL_RAM_MB // 10_000L

    /**
     * Verified post-suspend RAM requirement for 8 GB Path-A-strict (`--dit-cache-mb -1` + OpenCL WanVAE):
     * live SM8850 Gate 2B measured `1,401 MiB` (`1.37 GiB`) peak system drop (`136 MiB` VmHWM).
     * With `ImageHandoffLeasePolicy.HEADROOM_MARGIN_MB` (`768 MiB`), requires `>= 2,304 MiB` free after `:engine` unload.
     */
    const val IMAGE_GEN_8GB_PATH_A_REQUIRED_MB: Long = 1_536L

    /** Default base resolution for 8 GB Path-A-strict (Gate 2B verified `512×512` in `52.15 s`). */
    const val IMAGE_GEN_8GB_BASE_RESOLUTION: Int = 512

    /**
     * Default base resolution for `>= 10 GB` devices (`12 GB / 16 GB+`): `512×512` finishes
     * 4-step `FLUX.2-klein-4B` in `~22–26 s` with live `TAEF2` step previews and 1-tap
     * `QuickSRNetLarge 4×` upscale to `2048×2048` in `~6.5 s`.
     */
    const val IMAGE_GEN_DEFAULT_BASE_RESOLUTION: Int = 512

    /**
     * Verified Harmony v5.0 component peak memory footprints:
     * - Vision `27L ViT`: `~520 MiB`
     * - Pure-C11 `waraqa_turath_h96_q8.q4ocr` (`33.4 MiB` weights): `~64 MiB` RSS (replaces dropped `1,060 MiB` Nuqta-0.8B)
     * - Default Voice ASR `Cohere 2.0 Nano` (`280.6 MiB` weights): `~350 MiB` RSS (BYOM `Cohere 2B` `1.19 GiB` = `~1,480 MiB` RSS)
     * - Android native offline `TextToSpeech` (replaces removed OpenRAIL-M `Supertonic-3` / legacy Audar): `~48 MiB`
     */
    const val VISION_VIT_ESTIMATED_RAM_MB: Long = 520L
    const val WARAQA_TURATH_OCR_ESTIMATED_RAM_MB: Long = 64L
    const val OCR_VLOCR_ESTIMATED_RAM_MB: Long = WARAQA_TURATH_OCR_ESTIMATED_RAM_MB
    const val COHERE_NANO_ASR_ESTIMATED_RAM_MB: Long = 350L
    const val COHERE_2B_ASR_ESTIMATED_RAM_MB: Long = 1_480L
    const val ANDROID_NATIVE_TTS_ESTIMATED_RAM_MB: Long = 48L
    const val VOICE_ASR_ESTIMATED_RAM_MB: Long = COHERE_NANO_ASR_ESTIMATED_RAM_MB
    const val VOICE_TTS_ESTIMATED_RAM_MB: Long = ANDROID_NATIVE_TTS_ESTIMATED_RAM_MB
    const val VOICE_COMBINED_ESTIMATED_RAM_MB: Long = VOICE_ASR_ESTIMATED_RAM_MB + VOICE_TTS_ESTIMATED_RAM_MB
    const val IMAGE_GEN_ESTIMATED_RAM_MB: Long = 5_200L

    /** Returns accurate ASR peak RSS estimate for default `Cohere 2.0 Nano` vs BYOM `Cohere 2B`. */
    fun estimatedVoiceAsrRamMb(isPro2BByom: Boolean): Long =
        if (isPro2BByom) COHERE_2B_ASR_ESTIMATED_RAM_MB else COHERE_NANO_ASR_ESTIMATED_RAM_MB

    /** Live pressure thresholds for escalating 16 GB+ co-resident policies automatically. */
    const val VISION_16GB_PRESSURE_FLOOR_MB: Long = 1_800L
    const val OCR_16GB_PRESSURE_FLOOR_MB: Long = 2_200L
    const val VOICE_16GB_PRESSURE_FLOOR_MB: Long = 1_800L

    /**
     * `/proc/meminfo` proportional ZRAM `SwapFree` exhaustion thresholds (`[P0-6]`):
     * Android 16 `lmkd` kills at `SwapFree < 10% of SwapTotal` (`596 MiB` on 6 GB ZRAM, `897 MiB`
     * on 9 GB ZRAM). Using `max(512 MiB, 15% of SwapTotal)` critical (`893-894 MiB` on 6 GB ZRAM /
     * `1,346 MiB` on 9 GB ZRAM) and `max(768 MiB, 22% of SwapTotal)` constrained ensures Harmony
     * trims proactively strictly ABOVE Android 16 `lmkd`'s kill floor.
     */
    const val SWAP_EXHAUSTION_MIN_TOTAL_MB: Long = 1_024L
    const val SWAP_EXHAUSTION_CRITICAL_FREE_FLOOR_MB: Long = 512L
    const val SWAP_EXHAUSTION_CRITICAL_PCT: Long = 15L
    const val SWAP_CONSTRAINED_MIN_TOTAL_MB: Long = 1_024L
    const val SWAP_CONSTRAINED_FREE_FLOOR_MB: Long = 768L
    const val SWAP_CONSTRAINED_PCT: Long = 22L

    /** Floor aliases kept for source compatibility with callers reading baseline swap floors. */
    const val SWAP_EXHAUSTION_CRITICAL_FREE_MB: Long = SWAP_EXHAUSTION_CRITICAL_FREE_FLOOR_MB
    const val SWAP_CONSTRAINED_FREE_MB: Long = SWAP_CONSTRAINED_FREE_FLOOR_MB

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

    /**
     * Proportional critical `SwapFree` watermark in MiB: `max(512, (swapTotalMb * 15) / 100)`,
     * strictly above Android 16 `lmkd`'s `10%` ZRAM kill floor. Returns `0` when ZRAM is absent
     * or below [SWAP_EXHAUSTION_MIN_TOTAL_MB].
     */
    fun criticalSwapFreeWatermarkMb(swapTotalMb: Long): Long {
        if (swapTotalMb < SWAP_EXHAUSTION_MIN_TOTAL_MB) return 0L
        return maxOf(
            SWAP_EXHAUSTION_CRITICAL_FREE_FLOOR_MB,
            (swapTotalMb * SWAP_EXHAUSTION_CRITICAL_PCT) / 100L,
        )
    }

    /**
     * Proportional constrained `SwapFree` watermark in MiB: `max(768, (swapTotalMb * 22) / 100)`.
     * Returns `0` when ZRAM is absent or below [SWAP_CONSTRAINED_MIN_TOTAL_MB].
     */
    fun constrainedSwapFreeWatermarkMb(swapTotalMb: Long): Long {
        if (swapTotalMb < SWAP_CONSTRAINED_MIN_TOTAL_MB) return 0L
        return maxOf(
            SWAP_CONSTRAINED_FREE_FLOOR_MB,
            (swapTotalMb * SWAP_CONSTRAINED_PCT) / 100L,
        )
    }

    fun isSwapExhausted(swapTotalMb: Long, swapFreeMb: Long): Boolean {
        val criticalFreeMb = criticalSwapFreeWatermarkMb(swapTotalMb)
        return criticalFreeMb > 0L && swapFreeMb in 0L..criticalFreeMb
    }

    fun isSwapConstrained(swapTotalMb: Long, swapFreeMb: Long): Boolean {
        val constrainedFreeMb = constrainedSwapFreeWatermarkMb(swapTotalMb)
        return constrainedFreeMb > 0L && swapFreeMb in 0L..constrainedFreeMb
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
     * Resolves OCR (`Nuqta-0.8B` `Q4VLOCR`, `~1.01 GiB` peak RSS) leasing policy:
     * - Heavy `Q4VLOCR` pack on `<= 12 GB` devices (`SUB_8GB`, `TIER_8GB`, `TIER_12GB`): ALWAYS
     *   [OcrLeasePolicy.SHRINK_LLM_BEFORE_LOAD] so `:engine` releases elastic DMA-BUF headroom
     *   before `Nuqta-0.8B` maps `1.01 GiB` in `:app`.
     * - Heavy `Q4VLOCR` pack on `16 GB+` devices: [OcrLeasePolicy.CO_RESIDENT] when healthy,
     *   escalating to [OcrLeasePolicy.SHRINK_LLM_BEFORE_LOAD] under `lowMemory`, ZRAM exhaustion,
     *   or `effectiveAvailMb < 2,200 MiB`.
     * - Lightweight legacy `.q4ocr` (`< 40 MiB`): [OcrLeasePolicy.CO_RESIDENT] unless under
     *   explicit `lowMemory` / swap exhaustion.
     */
    fun resolveOcrLeasePolicy(
        snapshot: LiveMemorySnapshot,
        isVlocrHeavyPack: Boolean = true,
    ): OcrLeasePolicy {
        if (!isVlocrHeavyPack) {
            return if (snapshot.lowMemoryFlag || snapshot.isSwapExhausted) {
                OcrLeasePolicy.SHRINK_LLM_BEFORE_LOAD
            } else {
                OcrLeasePolicy.CO_RESIDENT
            }
        }
        if (snapshot.ramTier != DeviceRamTier.TIER_16GB_PLUS) {
            return OcrLeasePolicy.SHRINK_LLM_BEFORE_LOAD
        }
        val underPressure = snapshot.lowMemoryFlag ||
            snapshot.isSwapExhausted ||
            (snapshot.effectiveAvailMb in 1L until OCR_16GB_PRESSURE_FLOOR_MB)
        return if (underPressure) {
            OcrLeasePolicy.SHRINK_LLM_BEFORE_LOAD
        } else {
            OcrLeasePolicy.CO_RESIDENT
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
     * Resolves the automatic zero-knob execution profile for local Image Generation (`:image`):
     * - `< 8 GB` (`SUB_8GB`, `< 6,144 MiB`): safely blocked (`supported = false`).
     * - `8 GB..10 GB` (`TIER_8GB`, `6,144 .. < 10,000 MiB`): unlocked automatically with
     *   **Path-A-strict (`--dit-cache-mb -1`, `ditCacheMb = -1`)**, Adreno OpenCL `WanVAE` kept
     *   **enabled** (`enableGpuVae = true`), proactive `:engine` shrink + unload before `:image`,
     *   `1,536 MiB` stage budget (Gate 2B measured `1,401 MiB` total system drop), and `512` base res.
     * - `>= 10 GB` (`TIER_12GB` / `TIER_16GB_PLUS` / unknown `<= 0L`): full auto-cache (`ditCacheMb = 0`)
     *   + OpenCL `WanVAE` enabled (`1024` default base res).
     */
    fun resolveImageGenExecutionProfile(snapshot: LiveMemorySnapshot): ImageGenExecutionProfile {
        val totalMb = snapshot.memTotalMb
        val tier = snapshot.ramTier
        return when {
            totalMb in 1L until IMAGE_GEN_MIN_TOTAL_RAM_MB -> ImageGenExecutionProfile(
                supported = false,
                ramTier = tier,
                ditCacheMode = ImageDitCacheMode.PATH_A_STRICT,
                ditCacheMb = ImageDitCacheMode.PATH_A_STRICT.ditCacheMb,
                enableGpuVae = true,
                requiredMemMb = IMAGE_GEN_8GB_PATH_A_REQUIRED_MB,
                shrinkAndUnloadEngineBeforeImage = true,
                recommendedBaseResolution = IMAGE_GEN_8GB_BASE_RESOLUTION,
                reason = "ram_below_8gb_blocked",
            )

            totalMb in IMAGE_GEN_MIN_TOTAL_RAM_MB until IMAGE_GEN_PATH_A_STRICT_MAX_RAM_MB -> ImageGenExecutionProfile(
                supported = true,
                ramTier = DeviceRamTier.TIER_8GB,
                ditCacheMode = ImageDitCacheMode.PATH_A_STRICT,
                ditCacheMb = ImageDitCacheMode.PATH_A_STRICT.ditCacheMb,
                enableGpuVae = true,
                requiredMemMb = IMAGE_GEN_8GB_PATH_A_REQUIRED_MB,
                shrinkAndUnloadEngineBeforeImage = true,
                recommendedBaseResolution = IMAGE_GEN_8GB_BASE_RESOLUTION,
                reason = "8gb_auto_path_a_strict_opencl_vae",
            )

            else -> ImageGenExecutionProfile(
                supported = true,
                ramTier = tier,
                ditCacheMode = ImageDitCacheMode.AUTO_CACHE,
                ditCacheMb = ImageDitCacheMode.AUTO_CACHE.ditCacheMb,
                enableGpuVae = true,
                requiredMemMb = ImageHandoffLeasePolicy.DEFAULT_FLUX2_REQUIRED_MB,
                shrinkAndUnloadEngineBeforeImage = false,
                recommendedBaseResolution = IMAGE_GEN_DEFAULT_BASE_RESOLUTION,
                reason = "10gb_plus_auto_cache_opencl_vae",
            )
        }
    }

    /**
     * Evaluates whether local Image Generation is supported on this device.
     * - `>= 8 GB` (`>= 6,144 MiB` physical DRAM): unlocked automatically (`8 GB..10 GB` enforces
     *   Path-A-strict `ditCacheMb = -1` + Adreno OpenCL `WanVAE` with ZERO extra UI buttons!).
     * - `< 8 GB` (`< 6,144 MiB` physical DRAM): cleanly guarded with typed reason & bilingual message.
     */
    fun evaluateImageGenerationCapability(snapshot: LiveMemorySnapshot): ImageCapabilityDecision {
        val totalMb = snapshot.memTotalMb
        val profile = resolveImageGenExecutionProfile(snapshot)
        if (!profile.supported) {
            val approxGb = formatApproxGb(totalMb)
            return ImageCapabilityDecision(
                supported = false,
                reasonCode = ImageCapabilityBlockReason.RAM_BELOW_8GB,
                ramTier = profile.ramTier,
                detectedRamMb = totalMb,
                minRequiredRamMb = IMAGE_GEN_MIN_TOTAL_RAM_MB,
                messageEn = "Local image generation requires at least 8 GB of device RAM ($approxGb detected).",
                messageAr = "يتطلب إنشاء الصور محلياً ذاكرة لا تقل عن 8 جيجابايت (تم اكتشاف $approxGb).",
                ditCacheMb = profile.ditCacheMb,
                pathAStrict = true,
                enableGpuVae = profile.enableGpuVae,
                recommendedBaseResolution = profile.recommendedBaseResolution,
            )
        }
        return ImageCapabilityDecision(
            supported = true,
            reasonCode = ImageCapabilityBlockReason.NONE,
            ramTier = profile.ramTier,
            detectedRamMb = totalMb,
            minRequiredRamMb = IMAGE_GEN_MIN_TOTAL_RAM_MB,
            ditCacheMb = profile.ditCacheMb,
            pathAStrict = profile.ditCacheMode == ImageDitCacheMode.PATH_A_STRICT,
            enableGpuVae = profile.enableGpuVae,
            recommendedBaseResolution = profile.recommendedBaseResolution,
        )
    }

    private fun formatApproxGb(memTotalMb: Long): String {
        if (memTotalMb <= 0L) return "< 8 GB"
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
 * Telemetry-driven No-Regrow-Churn Guard preventing `LMKD shrink -> regrow -> LMKD SIGKILL`
 * oscillation across all Android devices without OEM brand-name lockouts.
 *
 * - An observed LMKD/pressure-forced shrink enforces a monotonic cooldown (`60 s` on `>= 12 GB`,
 *   `120 s` on `8 GB`) plus live rebound headroom hysteresis (`MemAvailable` rebound and healthy
 *   `SwapFree`), and automatically latches the shrunken ceiling for the session if `>= 2`
 *   pressure shrinks occur in the same engine epoch.
 * - Proactive handoff shrinks (Vision/Voice/OCR) allow safe regrow once the handoff completes and
 *   live memory headroom is healthy, applying bounded cooldown only when active `SwapFree` or
 *   `lowMemory` pressure was observed.
 */
class ElasticRegrowChurnGuard(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val standardCooldownMs: Long = DEFAULT_REGROW_COOLDOWN_MS,
    val eightGbCooldownMs: Long = EIGHT_GB_REGROW_COOLDOWN_MS,
    val sessionLockPressureThreshold: Int = DEFAULT_SESSION_LOCK_PRESSURE_THRESHOLD,
    val oemManufacturer: String = DeviceMemoryTierPolicy.defaultOemManufacturer(),
    val oemBrand: String = DeviceMemoryTierPolicy.defaultOemBrand(),
) {
    private var lastPressureShrinkAtMs: Long = Long.MIN_VALUE
    private var lastProactivePressureAtMs: Long = Long.MIN_VALUE
    private var pressureShrinkCount: Int = 0
    private var sessionCeilingLocked: Boolean = false
    private var sessionLockReason: String = ""

    @Synchronized
    fun isSessionCeilingLocked(): Boolean = sessionCeilingLocked

    @Synchronized
    fun observedPressureShrinkCount(): Int = pressureShrinkCount

    /**
     * Records an observed LMKD / `onTrimMemory` / `MemAvailable` / `SwapFree` pressure-forced
     * elastic shrink. Strictly telemetry-driven across all devices (zero OEM brand lockouts).
     */
    @Synchronized
    fun recordPressureShrink(
        reason: String,
        nowMs: Long = clockMs(),
    ) {
        lastPressureShrinkAtMs = nowMs
        pressureShrinkCount++
        if (pressureShrinkCount >= sessionLockPressureThreshold.coerceAtLeast(1)) {
            sessionCeilingLocked = true
            sessionLockReason = "session_ceiling_locked_repeated_pressure"
        }
    }

    /**
     * Records a proactive lease shrink (e.g. temporary Vision/Voice handoff).
     * Never permanently locks out regrow by OEM brand name; applies bounded telemetry cooldown
     * only when live memory signals show active pressure (`lowMemory` or exhausted `SwapFree`),
     * permitting safe regrow on every device once headroom genuinely recovers.
     */
    @Synchronized
    fun recordProactiveLeaseShrink(
        reason: String,
        nowMs: Long = clockMs(),
        memAvailMb: Long = 0L,
        swapTotalMb: Long = 0L,
        swapFreeMb: Long = -1L,
        lowMemory: Boolean = false,
    ) {
        val observedSwapPressure = DeviceMemoryTierPolicy.isSwapExhausted(
            swapTotalMb = swapTotalMb,
            swapFreeMb = swapFreeMb,
        )
        if (lowMemory || observedSwapPressure) {
            lastProactivePressureAtMs = nowMs
        }
    }

    /**
     * Evaluates whether elastic expert-cache regrow (`POST /v1/harmony/reclaim`) is currently safe
     * based strictly on observed memory pressure, cooldown elapsed, `SwapFree`, and `MemAvailable`.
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
        val latestPressureAtMs = maxOf(lastPressureShrinkAtMs, lastProactivePressureAtMs)
        if (latestPressureAtMs != Long.MIN_VALUE) {
            val requiredCooldown = when (ramTier) {
                DeviceRamTier.TIER_8GB, DeviceRamTier.SUB_8GB -> eightGbCooldownMs.coerceAtLeast(0L)
                else -> standardCooldownMs.coerceAtLeast(0L)
            }
            val elapsed = (nowMs - latestPressureAtMs).coerceAtLeast(0L)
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
        lastProactivePressureAtMs = Long.MIN_VALUE
        pressureShrinkCount = 0
        sessionCeilingLocked = false
        sessionLockReason = ""
    }

    companion object {
        const val DEFAULT_REGROW_COOLDOWN_MS: Long = 60_000L
        const val EIGHT_GB_REGROW_COOLDOWN_MS: Long = 120_000L
        const val DEFAULT_SESSION_LOCK_PRESSURE_THRESHOLD: Int = 2
    }
}
