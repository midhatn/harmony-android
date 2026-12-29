// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.os.PowerManager
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import java.util.Locale
import kotlin.math.ceil

/**
 * Immutable snapshot of Hexagon CDSP FastRPC round-trip wall-time telemetry.
 *
 * Addresses the Qualcomm Hexagon NPU Blind Spot: OS skin-temperature sensors (`PowerManager`)
 * and ADPF CPU `WorkDuration` lag localized DSP junction spikes. Tracking explicit FastRPC
 * round-trip RTT against a warm-cool baseline detects sustained DSP DVFS throttling early.
 */
data class FastRpcRttSnapshot(
    val sampleCount: Long = 0L,
    val lastRttMs: Double = 0.0,
    val baselineRttMs: Double = 0.0,
    val ewmaRttMs: Double = 0.0,
    val p95RttMs: Double = 0.0,
    val spikeRatio: Double = 1.0,
    val consecutiveSpikeCount: Int = 0,
    val npuThermalBlindSpotDetected: Boolean = false,
    val lastSampledAtMs: Long = Long.MIN_VALUE,
) {
    val hasTelemetry: Boolean
        get() = sampleCount > 0L && baselineRttMs > 0.0
}

/**
 * Thread-safe sliding-window FastRPC round-trip wall-time tracker with baseline anchor, EWMA,
 * empirical p95, and streak-confirmed Hexagon NPU thermal blind-spot detection.
 *
 * Invariants:
 * - Rejects `NaN`, infinite, non-positive, or absurdly large (`> 60_000 ms`) RTT samples.
 * - Anchors [baselineRttMs] to healthy cool samples and adapts slowly downward only (NEVER drifts
 *   upward into a sustained DVFS clamp).
 * - Requires both relative spike (`ewma >= 1.65× baseline` or `p95 >= 2.0× baseline`) AND a
 *   meaningful absolute slowdown (`>= 4.0 ms` above baseline) for `>= 3` consecutive samples before
 *   latching [FastRpcRttSnapshot.npuThermalBlindSpotDetected] — immune to single-sample scheduler jitter.
 * - Clears the blind-spot latch only after `>= 3` consecutive cool samples (`ewma <= 1.25× baseline`),
 *   preventing oscillation.
 * - Expires stale telemetry after [maxStalenessMs] (default `60 s`).
 */
class FastRpcRttTracker(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val windowSize: Int = DEFAULT_WINDOW_SIZE,
    val ewmaAlpha: Double = DEFAULT_EWMA_ALPHA,
    val spikeRatioThreshold: Double = DEFAULT_SPIKE_RATIO_THRESHOLD,
    val p95SpikeRatioThreshold: Double = DEFAULT_P95_SPIKE_RATIO_THRESHOLD,
    val minAbsoluteDeltaMs: Double = DEFAULT_MIN_ABSOLUTE_DELTA_MS,
    val clearRatioThreshold: Double = DEFAULT_CLEAR_RATIO_THRESHOLD,
    val requiredSpikeStreak: Int = DEFAULT_REQUIRED_SPIKE_STREAK,
    val requiredClearStreak: Int = DEFAULT_REQUIRED_CLEAR_STREAK,
    val maxStalenessMs: Long = DEFAULT_MAX_STALENESS_MS,
) {
    private val lock = Any()
    private val recentSamples = ArrayDeque<Double>(windowSize.coerceAtLeast(4))
    private val baselineSeedSamples = mutableListOf<Double>()

    private var sampleCount: Long = 0L
    private var lastRttMs: Double = 0.0
    private var baselineRttMs: Double = 0.0
    private var ewmaRttMs: Double = 0.0
    private var consecutiveSpikeCount: Int = 0
    private var consecutiveCoolCount: Int = 0
    private var blindSpotActive: Boolean = false
    private var lastSampledAtMs: Long = Long.MIN_VALUE

    fun resetForTest() = synchronized(lock) {
        recentSamples.clear()
        baselineSeedSamples.clear()
        sampleCount = 0L
        lastRttMs = 0.0
        baselineRttMs = 0.0
        ewmaRttMs = 0.0
        consecutiveSpikeCount = 0
        consecutiveCoolCount = 0
        blindSpotActive = false
        lastSampledAtMs = Long.MIN_VALUE
    }

    /**
     * Records one FastRPC round-trip wall-time observation in milliseconds and returns the updated
     * [FastRpcRttSnapshot]. Ignores invalid (`<= 0`, `NaN`, `Inf`, `> 60_000 ms`) inputs cleanly.
     */
    fun recordSample(rttMs: Double, nowMs: Long = clockMs()): FastRpcRttSnapshot = synchronized(lock) {
        if (!rttMs.isFinite() || rttMs <= 0.0 || rttMs > MAX_VALID_RTT_MS) {
            return snapshotLocked(nowMs)
        }

        // If prior telemetry is stale, start a fresh baseline window so an old run never skews a new session.
        if (lastSampledAtMs != Long.MIN_VALUE &&
            (nowMs < lastSampledAtMs || (nowMs - lastSampledAtMs) > maxStalenessMs)
        ) {
            recentSamples.clear()
            baselineSeedSamples.clear()
            baselineRttMs = 0.0
            ewmaRttMs = 0.0
            consecutiveSpikeCount = 0
            consecutiveCoolCount = 0
            blindSpotActive = false
        }

        sampleCount++
        lastRttMs = rttMs
        lastSampledAtMs = nowMs

        recentSamples.addLast(rttMs)
        val cap = windowSize.coerceAtLeast(4)
        while (recentSamples.size > cap) {
            recentSamples.removeFirst()
        }

        if (baselineSeedSamples.size < BASELINE_SEED_COUNT) {
            baselineSeedSamples += rttMs
            val sortedSeed = baselineSeedSamples.sorted()
            baselineRttMs = sortedSeed[sortedSeed.size / 2]
        } else if (rttMs < baselineRttMs) {
            // Allow baseline to tighten slowly when the chip runs cooler, NEVER drift upward into a clamp!
            baselineRttMs = baselineRttMs * 0.90 + rttMs * 0.10
        }

        ewmaRttMs = if (ewmaRttMs <= 0.0) {
            rttMs
        } else {
            ewmaRttMs * (1.0 - ewmaAlpha) + rttMs * ewmaAlpha
        }

        val p95 = computeP95Locked()
        val safeBase = baselineRttMs.coerceAtLeast(1e-3)
        val curRatio = rttMs / safeBase
        val curAbsDelta = rttMs - safeBase
        val ewmaRatio = ewmaRttMs / safeBase
        val p95Ratio = p95 / safeBase

        val elevated = baselineSeedSamples.size >= BASELINE_SEED_COUNT &&
            curRatio >= spikeRatioThreshold &&
            curAbsDelta >= minAbsoluteDeltaMs &&
            (ewmaRatio >= spikeRatioThreshold || p95Ratio >= p95SpikeRatioThreshold)
        val cooled = ewmaRatio <= clearRatioThreshold && curRatio <= clearRatioThreshold

        if (elevated) {
            consecutiveSpikeCount++
            consecutiveCoolCount = 0
            if (consecutiveSpikeCount >= requiredSpikeStreak) {
                blindSpotActive = true
            }
        } else {
            consecutiveSpikeCount = 0
            if (blindSpotActive && cooled) {
                consecutiveCoolCount++
                if (consecutiveCoolCount >= requiredClearStreak) {
                    blindSpotActive = false
                    consecutiveCoolCount = 0
                }
            } else {
                consecutiveCoolCount = 0
            }
        }

        return snapshotLocked(nowMs)
    }

    fun snapshot(nowMs: Long = clockMs()): FastRpcRttSnapshot = synchronized(lock) {
        snapshotLocked(nowMs)
    }

    private fun snapshotLocked(nowMs: Long): FastRpcRttSnapshot {
        if (lastSampledAtMs == Long.MIN_VALUE ||
            nowMs < lastSampledAtMs ||
            (nowMs - lastSampledAtMs) > maxStalenessMs
        ) {
            return FastRpcRttSnapshot()
        }
        val p95 = computeP95Locked()
        val safeBase = baselineRttMs.coerceAtLeast(1e-3)
        val ratio = if (baselineRttMs > 0.0) ewmaRttMs / safeBase else 1.0
        return FastRpcRttSnapshot(
            sampleCount = sampleCount,
            lastRttMs = lastRttMs,
            baselineRttMs = baselineRttMs,
            ewmaRttMs = ewmaRttMs,
            p95RttMs = p95,
            spikeRatio = ratio,
            consecutiveSpikeCount = consecutiveSpikeCount,
            npuThermalBlindSpotDetected = blindSpotActive,
            lastSampledAtMs = lastSampledAtMs,
        )
    }

    private fun computeP95Locked(): Double {
        if (recentSamples.isEmpty()) return 0.0
        val sorted = recentSamples.sorted()
        val idx = (ceil(0.95 * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        return sorted[idx]
    }

    companion object {
        const val DEFAULT_WINDOW_SIZE: Int = 32
        const val BASELINE_SEED_COUNT: Int = 3
        const val DEFAULT_EWMA_ALPHA: Double = 0.25
        const val DEFAULT_SPIKE_RATIO_THRESHOLD: Double = 1.65
        const val DEFAULT_P95_SPIKE_RATIO_THRESHOLD: Double = 2.00
        const val DEFAULT_MIN_ABSOLUTE_DELTA_MS: Double = 4.0
        const val DEFAULT_CLEAR_RATIO_THRESHOLD: Double = 1.25
        const val DEFAULT_REQUIRED_SPIKE_STREAK: Int = 3
        const val DEFAULT_REQUIRED_CLEAR_STREAK: Int = 3
        const val DEFAULT_MAX_STALENESS_MS: Long = 60_000L
        const val MAX_VALID_RTT_MS: Double = 60_000.0

        /** Process-wide shared FastRPC RTT telemetry tracker. */
        val shared: FastRpcRttTracker = FastRpcRttTracker()
    }
}

/**
 * Clean-room `SERENO` (*OSDI '26*) + `CORE`/`PowerBench` + Android 16 headroom pacing tiers.
 */
enum class SerenoPacingTier(
    val wire: String,
    val preferPowerEfficiency: Boolean,
    val batchScale: Float,
    val speculativeMaxK: Int,
    val cooperativeYieldMs: Long,
    val recommendedMaxImageDim: Int,
    val allowAutoRetry: Boolean,
    val deferHeavyStage: Boolean,
    val minEngineThermalStatus: Int,
) {
    /** Cool device with ample CPU/GPU headroom and normal FastRPC RTT. */
    FULL_PERFORMANCE(
        wire = "full_performance",
        preferPowerEfficiency = false,
        batchScale = 1.00f,
        speculativeMaxK = 8,
        cooperativeYieldMs = 0L,
        recommendedMaxImageDim = 1024,
        allowAutoRetry = true,
        deferHeavyStage = false,
        minEngineThermalStatus = PowerManager.THERMAL_STATUS_NONE,
    ),

    /** Light thermal load, low battery, or tight CPU/GPU headroom (`< 25%`): prefer efficiency + 1 ms yield. */
    BALANCED_EFFICIENT(
        wire = "balanced_efficient",
        preferPowerEfficiency = true,
        batchScale = 0.75f,
        speculativeMaxK = 6,
        cooperativeYieldMs = 1L,
        recommendedMaxImageDim = 768,
        allowAutoRetry = true,
        deferHeavyStage = false,
        minEngineThermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
    ),

    /** Moderate thermal load, saturated CPU/GPU headroom (`<= 12%`/`10%`), or Hexagon NPU FastRPC blind-spot spike. */
    THERMAL_STEP_DOWN(
        wire = "thermal_step_down",
        preferPowerEfficiency = true,
        batchScale = 0.50f,
        speculativeMaxK = 4,
        cooperativeYieldMs = 2L,
        recommendedMaxImageDim = 512,
        allowAutoRetry = false,
        deferHeavyStage = false,
        minEngineThermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
    ),

    /** Severe/critical thermal load, thermal headroom `>= severeThreshold`, or warm chip + NPU blind-spot clamp. */
    CRITICAL_DEFER(
        wire = "critical_defer",
        preferPowerEfficiency = true,
        batchScale = 0.00f,
        speculativeMaxK = 2,
        cooperativeYieldMs = 4L,
        recommendedMaxImageDim = 0,
        allowAutoRetry = false,
        deferHeavyStage = true,
        minEngineThermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
    ),
}

/**
 * Immutable output of [SerenoThermalPacingController.evaluate], consumed by
 * `HardwareLeaseScheduler`, `AdpfWorkDurationController`, and `DiagnosticReportBuilder`.
 */
data class SerenoPacingDecision(
    val tier: SerenoPacingTier = SerenoPacingTier.FULL_PERFORMANCE,
    val preferPowerEfficiency: Boolean = tier.preferPowerEfficiency,
    val recommendedBatchScale: Float = tier.batchScale,
    val recommendedSpeculativeMaxK: Int = tier.speculativeMaxK,
    val yieldGapMs: Long = tier.cooperativeYieldMs,
    val recommendedMaxImageDim: Int = tier.recommendedMaxImageDim,
    val allowAutoRetry: Boolean = tier.allowAutoRetry,
    val deferHeavyStage: Boolean = tier.deferHeavyStage,
    val npuThermalBlindSpotTriggered: Boolean = false,
    val cpuHeadroomPct: Float? = null,
    val gpuHeadroomPct: Float? = null,
    val fastRpcEwmaRttMs: Double = 0.0,
    val fastRpcSpikeRatio: Double = 1.0,
    val reason: String = "nominal",
    val sustainedHeadroomDebounced: Boolean = false,
    val sustainedHeadroomState: SustainedHeadroomState? = null,
) {
    /**
     * Maps this `SERENO` tier to the effective Android thermal status level for
     * `HarmonyNative.safeSetThermalStatus(level)` (`V42_ENGINE_APK_ABI_CONTRACT` M4):
     * - Never downgrades [rawThermalStatus] (e.g., `CRITICAL` stays `CRITICAL`).
     * - Escalates a Hexagon NPU FastRPC blind-spot on a cool skin sensor (`NONE`) to
     *   `THERMAL_STATUS_MODERATE (2)` so `:engine`'s `q4_adpf_hint_set_thermal` + Oryon worker
     *   shedding activate cleanly without adding any new JNI export.
     * - Keeps `BALANCED_EFFICIENT` at `THERMAL_STATUS_LIGHT (1)` so `:engine` never prematurely
     *   sheds Oryon CPU worker threads (`>= 2` threshold).
     */
    fun effectiveEngineThermalStatus(rawThermalStatus: Int): Int =
        maxOf(rawThermalStatus.coerceAtLeast(PowerManager.THERMAL_STATUS_NONE), tier.minEngineThermalStatus)

    fun formatDiagnosticSummary(): String {
        val cpuStr = cpuHeadroomPct?.let { String.format(Locale.US, "%.1f%%", it) } ?: "n/a"
        val gpuStr = gpuHeadroomPct?.let { String.format(Locale.US, "%.1f%%", it) } ?: "n/a"
        val rttStr = if (fastRpcEwmaRttMs > 0.0) {
            String.format(Locale.US, "%.2fms(%.2fx)", fastRpcEwmaRttMs, fastRpcSpikeRatio)
        } else {
            "n/a"
        }
        return "tier=${tier.wire} | eff=$preferPowerEfficiency | maxK=$recommendedSpeculativeMaxK | " +
            "yield=${yieldGapMs}ms | cpu_hr=$cpuStr | gpu_hr=$gpuStr | " +
            "fastrpc_rtt=$rttStr | npu_blindspot=$npuThermalBlindSpotTriggered | reason=$reason"
    }
}

/**
 * Clean-room unified thermal, Android 16 `SystemHealthManager` compute-headroom, ADPF, and
 * Hexagon NPU FastRPC RTT pacing governor (`SERENO` + `CORE`/`PowerBench`):
 *
 * Combines 4 orthogonal signals without adding any Android permission:
 * 1. `PowerManager` thermal status & API 35+ calibrated `getThermalHeadroomThresholds()`.
 * 2. Android 16 (API 36) `SystemHealthManager` CPU (`0..100%`) and GPU (`0..100%`) headroom.
 * 3. Explicit Hexagon CDSP FastRPC round-trip wall-time telemetry ([FastRpcRttTracker]) to catch
 *    localized DSP junction DVFS clamps *before* skin-temperature sensors react.
 * 4. Battery level / charging state.
 */
class SerenoThermalPacingController(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    private val sustainedHeadroomGuard: SustainedHeadroomGuard = SustainedHeadroomGuard(clockMs = clockMs),
) {
    private val lock = Any()
    private var lastDecision: SerenoPacingDecision = SerenoPacingDecision()

    fun currentDecision(): SerenoPacingDecision = synchronized(lock) { lastDecision }

    fun currentSustainedHeadroomState(): SustainedHeadroomState = sustainedHeadroomGuard.snapshot()

    fun resetForTest() = synchronized(lock) {
        lastDecision = SerenoPacingDecision()
        sustainedHeadroomGuard.resetForTest()
    }

    fun evaluate(
        thermalSnapshot: ThermalAndBatterySnapshot,
        fastRpcSnapshot: FastRpcRttSnapshot = FastRpcRttSnapshot(),
        computeHeadroom: ComputeHeadroomReading? = null,
        nowMs: Long = clockMs(),
    ): SerenoPacingDecision {
        val severeThresh = thermalSnapshot.severeHeadroomThreshold
            .takeIf { it.isFinite() && it > 0.1f } ?: ImageOrchestrator.THERMAL_HEADROOM_DEFER
        val moderateThresh = thermalSnapshot.moderateHeadroomThreshold
            .takeIf { it.isFinite() && it > 0.05f && it < severeThresh } ?: ImageOrchestrator.THERMAL_HEADROOM_NO_RETRY

        val thermalHeadroom = thermalSnapshot.headroom30sOrNull
        val cpuHr = computeHeadroom?.cpuHeadroomPct ?: thermalSnapshot.cpuHeadroomOrNull
        val gpuHr = computeHeadroom?.gpuHeadroomPct ?: thermalSnapshot.gpuHeadroomOrNull
        val blindSpot = fastRpcSnapshot.npuThermalBlindSpotDetected || thermalSnapshot.npuBlindSpotActive
        val lowBattery = thermalSnapshot.batteryPercent in 0 until ImageOrchestrator.MIN_BATTERY_FOR_RETRY_PCT &&
            !thermalSnapshot.isCharging

        // HyperOS / Android 16 sustained-headroom debounce: transient single-sample headroom spikes
        // step down smoothly instead of triggering premature CRITICAL_DEFER, while OS SEVERE/CRITICAL
        // and sustained >= 20s (3+ consecutive readings) headroom escalate immediately.
        val headroomState = sustainedHeadroomGuard.recordSample(
            headroom30s = thermalHeadroom,
            thermalStatus = thermalSnapshot.thermalStatus,
            cutoffHeadroom = severeThresh,
            nowMs = nowMs,
        )

        val osSevereThermal = thermalSnapshot.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        val severeThermal = osSevereThermal || headroomState.sustainedCritical
        val moderateThermal = thermalSnapshot.thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE ||
            (thermalHeadroom != null && thermalHeadroom >= moderateThresh)
        val lightThermal = thermalSnapshot.thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT ||
            (thermalHeadroom != null && thermalHeadroom >= LIGHT_THERMAL_HEADROOM_THRESHOLD)

        val cpuCritical = cpuHr != null && cpuHr <= CPU_HEADROOM_STEP_DOWN_PCT
        val gpuCritical = gpuHr != null && gpuHr <= GPU_HEADROOM_STEP_DOWN_PCT
        val cpuTight = cpuHr != null && cpuHr <= CPU_HEADROOM_BALANCED_PCT
        val gpuTight = gpuHr != null && gpuHr <= GPU_HEADROOM_BALANCED_PCT

        val (tier, reason) = when {
            severeThermal ->
                SerenoPacingTier.CRITICAL_DEFER to when {
                    osSevereThermal -> "thermal_severe"
                    else -> "thermal_headroom_sustained"
                }
            blindSpot && moderateThermal ->
                SerenoPacingTier.CRITICAL_DEFER to "npu_fastrpc_blindspot_and_warm"
            blindSpot ->
                SerenoPacingTier.THERMAL_STEP_DOWN to "npu_fastrpc_blindspot"
            headroomState.transientSpikeSuppressed ->
                SerenoPacingTier.THERMAL_STEP_DOWN to "thermal_headroom_transient_spike"
            moderateThermal ->
                SerenoPacingTier.THERMAL_STEP_DOWN to "thermal_moderate"
            cpuCritical || gpuCritical ->
                SerenoPacingTier.THERMAL_STEP_DOWN to buildString {
                    if (cpuCritical) append("cpu_headroom_low")
                    if (cpuCritical && gpuCritical) append("+")
                    if (gpuCritical) append("gpu_headroom_low")
                }
            lightThermal || cpuTight || gpuTight || lowBattery ->
                SerenoPacingTier.BALANCED_EFFICIENT to buildList {
                    if (lightThermal) add("thermal_light")
                    if (cpuTight) add("cpu_headroom_tight")
                    if (gpuTight) add("gpu_headroom_tight")
                    if (lowBattery) add("low_battery")
                }.joinToString("+")
            else ->
                SerenoPacingTier.FULL_PERFORMANCE to "nominal"
        }

        val decision = SerenoPacingDecision(
            tier = tier,
            preferPowerEfficiency = tier.preferPowerEfficiency,
            recommendedBatchScale = tier.batchScale,
            recommendedSpeculativeMaxK = tier.speculativeMaxK,
            yieldGapMs = tier.cooperativeYieldMs.coerceIn(0L, MAX_COOPERATIVE_YIELD_MS),
            recommendedMaxImageDim = tier.recommendedMaxImageDim,
            allowAutoRetry = tier.allowAutoRetry,
            deferHeavyStage = tier.deferHeavyStage,
            npuThermalBlindSpotTriggered = blindSpot,
            cpuHeadroomPct = cpuHr,
            gpuHeadroomPct = gpuHr,
            fastRpcEwmaRttMs = if (fastRpcSnapshot.hasTelemetry) {
                fastRpcSnapshot.ewmaRttMs
            } else {
                thermalSnapshot.fastRpcRttMs
            },
            fastRpcSpikeRatio = if (fastRpcSnapshot.hasTelemetry) {
                fastRpcSnapshot.spikeRatio
            } else if (thermalSnapshot.fastRpcBaselineRttMs > 0.0 && thermalSnapshot.fastRpcRttMs > 0.0) {
                thermalSnapshot.fastRpcRttMs / thermalSnapshot.fastRpcBaselineRttMs
            } else {
                1.0
            },
            reason = reason,
            sustainedHeadroomDebounced = headroomState.transientSpikeSuppressed,
            sustainedHeadroomState = headroomState,
        )
        synchronized(lock) {
            lastDecision = decision
        }
        return decision
    }

    companion object {
        const val LIGHT_THERMAL_HEADROOM_THRESHOLD: Float = 0.65f
        const val CPU_HEADROOM_BALANCED_PCT: Float = 25.0f
        const val GPU_HEADROOM_BALANCED_PCT: Float = 25.0f
        const val CPU_HEADROOM_STEP_DOWN_PCT: Float = 12.0f
        const val GPU_HEADROOM_STEP_DOWN_PCT: Float = 10.0f
        const val MAX_COOPERATIVE_YIELD_MS: Long = 8L

        /** Process-wide shared `SERENO` pacing controller. */
        val shared: SerenoThermalPacingController = SerenoThermalPacingController()
    }
}
