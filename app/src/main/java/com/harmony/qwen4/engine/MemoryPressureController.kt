// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.ComponentCallbacks2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Tiered `/proc/meminfo` `MemAvailable` watermarks preventing ZRAM swap storms across
 * 8 GB devices, 12 GB phones, 16 GB+ flagships, and streaming-KV long-context sessions.
 */
data class MemoryWatermarksMb(
    val lowWatermarkMb: Long,
    val highWatermarkMb: Long,
)

enum class ElasticTrimLevel(val priority: Int, val wire: String) {
    NONE(0, "none"),
    LIGHT_UI(1, "light_ui"),
    MODERATE_KV(2, "moderate_kv"),
    CRITICAL_RELEASE(3, "critical_release"),
}

enum class TrimDispatchOutcome {
    EXECUTED,
    SCHEDULED_DEBOUNCED,
    COALESCED_LOWER_PRIORITY,
    IGNORED_STALE_EPOCH,
    NO_OP,
}

data class MemoryPressureSnapshot(
    val epoch: Long,
    val memTotalMb: Long,
    val memAvailMb: Long,
    val watermarks: MemoryWatermarksMb,
    val underWatermarkPressure: Boolean,
    val lastExecutedLevel: ElasticTrimLevel,
    val lastReason: String,
    val pendingUiHiddenTrim: Boolean,
    val swapTotalMb: Long = 0L,
    val swapFreeMb: Long = -1L,
    val swapExhausted: Boolean = false,
    val ramTier: DeviceRamTier = DeviceMemoryTierPolicy.classifyRamTier(memTotalMb),
    val regrowBlocked: Boolean = false,
    val regrowBlockReason: String = "",
)

/**
 * Priority-coalesced `ComponentCallbacks2.onTrimMemory` + `/proc/meminfo` (`MemAvailable` +
 * `SwapFree`) tiered watermark controller with:
 * - **Lifecycle epoch fencing** (`advanceEpoch()`): stale trim callbacks from an earlier model
 *   load / hardware lease handoff are silently ignored (`IGNORED_STALE_EPOCH`).
 * - **5-second debounced `UI_HIDDEN` trim** (`UI_HIDDEN_DEBOUNCE_MS = 5_000L`): proactively trims
 *   reclaimable UI & KV session buffers 5 s after backgrounding, cancelling immediately if the
 *   user returns to foreground before the timer fires.
 * - **Tiered ZRAM-safe hysteresis watermarks:**
 *   - `>= 16 GB` (`memTotalMb >= 14_500`): `1200 / 1800 MiB`
 *   - `12 GB` (`10_000 <= memTotalMb < 14_500`): `950 / 1450 MiB`
 *   - `8 GB` (`0 < memTotalMb < 10_000`): `650 / 1100 MiB`
 *   - Streaming KV active: `>= 1600 / 2400 MiB`
 * - **Proactive `SwapFree` ZRAM exhaustion trigger:** triggers elastic release before Android LMKD
 *   PSI kills `:engine` even if `MemAvailable` sits marginally above the watermark.
 * - **HyperOS / LMKD No-Regrow-Churn Guard ([ElasticRegrowChurnGuard]):** once LMKD pressure forces
 *   an elastic shrink in a session, holds the shrunken ceiling across the cooldown/session window
 *   instead of ping-ponging `regrow -> LMKD OOM`.
 */
class MemoryPressureController(
    private val scope: CoroutineScope? = null,
    private val uiHiddenDebounceMs: Long = UI_HIDDEN_DEBOUNCE_MS,
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val regrowChurnGuard: ElasticRegrowChurnGuard = ElasticRegrowChurnGuard(clockMs = clockMs),
    private val onExecuteElasticTrim: (level: ElasticTrimLevel, reason: String) -> Unit,
) {
    private val epoch = AtomicLong(1L)
    private val pressureActive = AtomicBoolean(false)
    private val currentPressureLevel = AtomicReference(ElasticTrimLevel.NONE)
    private val pendingPriority = AtomicReference(ElasticTrimLevel.NONE)
    private val lastExecuted = AtomicReference(ElasticTrimLevel.NONE)
    private val lastReason = AtomicReference("")
    private val uiHiddenLock = Any()
    private val uiHiddenGeneration = AtomicLong(0L)
    private val uiHiddenJobRef = AtomicReference<Job?>(null)

    val currentEpoch: Long
        get() = epoch.get()

    val isUnderWatermarkPressure: Boolean
        get() = pressureActive.get()

    val hasPendingUiHiddenTrim: Boolean
        get() = uiHiddenJobRef.get()?.isActive == true

    /**
     * Advances the lifecycle fence epoch (call on model switch, reload, or image handoff start),
     * cancels any pending background debounce timer, and resets the session no-regrow-churn latch
     * for the fresh engine epoch.
     */
    fun advanceEpoch(): Long {
        cancelPendingUiHiddenTrim()
        pendingPriority.set(ElasticTrimLevel.NONE)
        pressureActive.set(false)
        currentPressureLevel.set(ElasticTrimLevel.NONE)
        regrowChurnGuard.resetSession()
        return epoch.incrementAndGet()
    }

    /**
     * Cancels any scheduled 5-second `UI_HIDDEN` trim when the user returns to foreground.
     */
    fun onForegroundResumed() {
        cancelPendingUiHiddenTrim()
        pendingPriority.set(ElasticTrimLevel.NONE)
    }

    /**
     * Handles an Android `ComponentCallbacks2.onTrimMemory(level)` signal with priority coalescing,
     * 5-second `UI_HIDDEN` debounce, epoch fencing, and no-regrow-churn engagement on LMKD pressure.
     */
    fun onTrimMemory(
        androidTrimLevel: Int,
        capturedEpoch: Long = currentEpoch,
    ): TrimDispatchOutcome {
        if (capturedEpoch != epoch.get()) {
            return TrimDispatchOutcome.IGNORED_STALE_EPOCH
        }
        val mapped = mapAndroidTrimLevel(androidTrimLevel)
        if (mapped == ElasticTrimLevel.NONE) return TrimDispatchOutcome.NO_OP

        // 5-second debounced UI_HIDDEN trim when moving to background
        if (androidTrimLevel == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN && scope != null) {
            synchronized(uiHiddenLock) {
                if (capturedEpoch != epoch.get()) {
                    return TrimDispatchOutcome.IGNORED_STALE_EPOCH
                }
                val currentPending = pendingPriority.get()
                if (currentPending.priority > mapped.priority) {
                    return TrimDispatchOutcome.COALESCED_LOWER_PRIORITY
                }
                pendingPriority.set(mapped)
                val myGen = uiHiddenGeneration.incrementAndGet()
                val targetEpoch = capturedEpoch
                val job = scope.launch {
                    delay(uiHiddenDebounceMs.coerceAtLeast(0L))
                    val stillValid = synchronized(uiHiddenLock) {
                        if (uiHiddenGeneration.get() != myGen || targetEpoch != epoch.get()) {
                            false
                        } else {
                            true
                        }
                    }
                    if (!stillValid) return@launch
                    executeCoalescedIfEpochMatches(
                        level = ElasticTrimLevel.MODERATE_KV,
                        reason = "ui_hidden_5s_debounce",
                        capturedEpoch = targetEpoch,
                        isLmkdPressure = false,
                    )
                }
                uiHiddenJobRef.getAndSet(job)?.cancel()
            }
            return TrimDispatchOutcome.SCHEDULED_DEBOUNCED
        }

        // Urgent/critical trims preempt any lower-priority pending debounce immediately!
        if (mapped.priority < pendingPriority.get().priority) {
            return TrimDispatchOutcome.COALESCED_LOWER_PRIORITY
        }
        cancelPendingUiHiddenTrim()
        val isPressureTrim = mapped.priority >= ElasticTrimLevel.MODERATE_KV.priority &&
            androidTrimLevel != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
        return executeCoalescedIfEpochMatches(
            level = mapped,
            reason = "android_trim_$androidTrimLevel",
            capturedEpoch = capturedEpoch,
            isLmkdPressure = isPressureTrim,
        )
    }

    /**
     * Evaluates `/proc/meminfo` `MemAvailable` + `SwapFree` against tiered ZRAM-safe watermarks
     * with hysteresis, triggering an elastic trim when `memAvailMb` drops below `lowWatermarkMb`
     * OR when ZRAM swap nears exhaustion (`swapFreeMb <= 256 MiB`), and engaging the no-regrow-churn
     * guard so LMKD pressure never oscillates `shrink -> regrow -> OOM`.
     */
    fun evaluateMemAvailable(
        memTotalMb: Long,
        memAvailMb: Long,
        streamingKvActive: Boolean = false,
        capturedEpoch: Long = currentEpoch,
        swapTotalMb: Long = 0L,
        swapFreeMb: Long = -1L,
        lowMemoryFlag: Boolean = false,
    ): MemoryPressureSnapshot {
        val wm = watermarksForDevice(memTotalMb, streamingKvActive)
        val ramTier = DeviceMemoryTierPolicy.classifyRamTier(memTotalMb)
        val swapExhausted = DeviceMemoryTierPolicy.isSwapExhausted(swapTotalMb = swapTotalMb, swapFreeMb = swapFreeMb)
        val swapConstrained = DeviceMemoryTierPolicy.isSwapConstrained(swapTotalMb = swapTotalMb, swapFreeMb = swapFreeMb)

        if (capturedEpoch == epoch.get() && (memAvailMb > 0L || swapExhausted || lowMemoryFlag)) {
            val belowLow = memAvailMb in 1L until wm.lowWatermarkMb
            val swapTriggers = swapExhausted || (ramTier == DeviceRamTier.TIER_8GB && swapConstrained)
            if (belowLow || swapTriggers || lowMemoryFlag) {
                val desiredLevel = when {
                    lowMemoryFlag || swapExhausted -> ElasticTrimLevel.CRITICAL_RELEASE
                    memAvailMb in 1L until ((wm.lowWatermarkMb * 2L) / 3L) -> ElasticTrimLevel.CRITICAL_RELEASE
                    else -> ElasticTrimLevel.MODERATE_KV
                }
                val reason = when {
                    swapExhausted -> "swap_exhausted_${swapFreeMb}mb_of_${swapTotalMb}mb"
                    lowMemoryFlag -> "android_low_memory_flag"
                    belowLow -> "mem_avail_${memAvailMb}mb_below_${wm.lowWatermarkMb}mb"
                    else -> "swap_constrained_${swapFreeMb}mb_of_${swapTotalMb}mb"
                }
                val prevLevel = currentPressureLevel.get()
                if (!pressureActive.get() || desiredLevel.priority > prevLevel.priority) {
                    pressureActive.set(true)
                    currentPressureLevel.set(desiredLevel)
                    executeCoalescedIfEpochMatches(
                        level = desiredLevel,
                        reason = reason,
                        capturedEpoch = capturedEpoch,
                        isLmkdPressure = true,
                    )
                }
            } else if (pressureActive.get() && memAvailMb >= wm.highWatermarkMb && !swapExhausted) {
                pressureActive.set(false)
                currentPressureLevel.set(ElasticTrimLevel.NONE)
            }
        }

        val regrowDecision = canRegrowElasticCache(
            memTotalMb = memTotalMb,
            memAvailMb = memAvailMb,
            swapTotalMb = swapTotalMb,
            swapFreeMb = swapFreeMb,
        )
        return MemoryPressureSnapshot(
            epoch = epoch.get(),
            memTotalMb = memTotalMb,
            memAvailMb = memAvailMb,
            watermarks = wm,
            underWatermarkPressure = pressureActive.get(),
            lastExecutedLevel = lastExecuted.get(),
            lastReason = lastReason.get(),
            pendingUiHiddenTrim = hasPendingUiHiddenTrim,
            swapTotalMb = swapTotalMb,
            swapFreeMb = swapFreeMb,
            swapExhausted = swapExhausted,
            ramTier = ramTier,
            regrowBlocked = !regrowDecision.allowed,
            regrowBlockReason = if (regrowDecision.allowed) "" else regrowDecision.reason,
        )
    }

    /**
     * Convenience wrapper evaluating a complete [LiveMemorySnapshot] (`totalMem` + `availMem` + `SwapFree`).
     */
    fun evaluateLiveSnapshot(
        snapshot: LiveMemorySnapshot,
        streamingKvActive: Boolean = false,
        capturedEpoch: Long = currentEpoch,
    ): MemoryPressureSnapshot = evaluateMemAvailable(
        memTotalMb = snapshot.memTotalMb,
        memAvailMb = snapshot.effectiveAvailMb,
        streamingKvActive = streamingKvActive,
        capturedEpoch = capturedEpoch,
        swapTotalMb = snapshot.swapTotalMb,
        swapFreeMb = snapshot.swapFreeMb,
        lowMemoryFlag = snapshot.lowMemoryFlag,
    )

    /**
     * Checks whether elastic expert-cache regrow is permitted right now under the HyperOS / LMKD
     * no-regrow-churn guard and live memory rebound headroom.
     */
    fun canRegrowElasticCache(
        memTotalMb: Long,
        memAvailMb: Long,
        swapTotalMb: Long = 0L,
        swapFreeMb: Long = -1L,
    ): RegrowDecision = regrowChurnGuard.canRegrow(
        nowMs = clockMs(),
        memAvailMb = memAvailMb,
        swapTotalMb = swapTotalMb,
        swapFreeMb = swapFreeMb,
        ramTier = DeviceMemoryTierPolicy.classifyRamTier(memTotalMb),
    )

    /**
     * Proactive ~10 ms elastic trim invoked right before an Always-On Agent <-> Ming-Image-0.2-Design
     * or Vision/Voice hardware lease handoff to free UI caches and reclaimable KV/expert buffers cleanly.
     */
    fun triggerImageHandoffElasticTrim(capturedEpoch: Long = currentEpoch): TrimDispatchOutcome {
        cancelPendingUiHiddenTrim()
        return executeCoalescedIfEpochMatches(
            level = ElasticTrimLevel.MODERATE_KV,
            reason = "image_handoff_elastic_trim",
            capturedEpoch = capturedEpoch,
            isLmkdPressure = false,
        )
    }

    private fun executeCoalescedIfEpochMatches(
        level: ElasticTrimLevel,
        reason: String,
        capturedEpoch: Long,
        isLmkdPressure: Boolean,
    ): TrimDispatchOutcome {
        if (capturedEpoch != epoch.get()) {
            return TrimDispatchOutcome.IGNORED_STALE_EPOCH
        }
        pendingPriority.set(ElasticTrimLevel.NONE)
        lastExecuted.set(level)
        lastReason.set(reason)
        if (isLmkdPressure) {
            regrowChurnGuard.recordPressureShrink(reason = reason, nowMs = clockMs())
        } else if (reason.startsWith("image_handoff")) {
            regrowChurnGuard.recordProactiveLeaseShrink(reason = reason, nowMs = clockMs())
        }
        onExecuteElasticTrim(level, reason)
        return TrimDispatchOutcome.EXECUTED
    }

    private fun cancelPendingUiHiddenTrim() {
        synchronized(uiHiddenLock) {
            uiHiddenGeneration.incrementAndGet()
            uiHiddenJobRef.getAndSet(null)?.cancel()
        }
    }

    companion object {
        const val UI_HIDDEN_DEBOUNCE_MS: Long = 5_000L
        const val HIGH_RAM_THRESHOLD_MB: Long = DeviceMemoryTierPolicy.SIXTEEN_GB_MIN_TOTAL_RAM_MB // 14_500L
        const val TWELVE_GB_THRESHOLD_MB: Long = DeviceMemoryTierPolicy.TWELVE_GB_MIN_TOTAL_RAM_MB // 10_000L

        const val WATERMARK_16GB_LOW_MB: Long = 1_200L
        const val WATERMARK_16GB_HIGH_MB: Long = 1_800L
        const val WATERMARK_12GB_LOW_MB: Long = 950L
        const val WATERMARK_12GB_HIGH_MB: Long = 1_450L
        const val WATERMARK_8GB_LOW_MB: Long = 650L
        const val WATERMARK_8GB_HIGH_MB: Long = 1_100L
        const val WATERMARK_STREAMING_KV_LOW_MB: Long = 1_600L
        const val WATERMARK_STREAMING_KV_HIGH_MB: Long = 2_400L

        fun watermarksForDevice(memTotalMb: Long, streamingKvActive: Boolean = false): MemoryWatermarksMb {
            val base = when {
                memTotalMb <= 0L || memTotalMb >= HIGH_RAM_THRESHOLD_MB ->
                    MemoryWatermarksMb(WATERMARK_16GB_LOW_MB, WATERMARK_16GB_HIGH_MB)
                memTotalMb >= TWELVE_GB_THRESHOLD_MB ->
                    MemoryWatermarksMb(WATERMARK_12GB_LOW_MB, WATERMARK_12GB_HIGH_MB)
                else ->
                    MemoryWatermarksMb(WATERMARK_8GB_LOW_MB, WATERMARK_8GB_HIGH_MB)
            }
            return if (streamingKvActive) {
                MemoryWatermarksMb(
                    lowWatermarkMb = maxOf(base.lowWatermarkMb, WATERMARK_STREAMING_KV_LOW_MB),
                    highWatermarkMb = maxOf(base.highWatermarkMb, WATERMARK_STREAMING_KV_HIGH_MB),
                )
            } else {
                base
            }
        }

        @Suppress("DEPRECATION")
        fun mapAndroidTrimLevel(level: Int): ElasticTrimLevel = when {
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> ElasticTrimLevel.CRITICAL_RELEASE
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> ElasticTrimLevel.MODERATE_KV
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> ElasticTrimLevel.MODERATE_KV
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> ElasticTrimLevel.MODERATE_KV
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> ElasticTrimLevel.CRITICAL_RELEASE
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> ElasticTrimLevel.MODERATE_KV
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> ElasticTrimLevel.LIGHT_UI
            else -> ElasticTrimLevel.NONE
        }
    }
}
