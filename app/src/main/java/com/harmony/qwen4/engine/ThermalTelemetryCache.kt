// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.ThermalAndBatterySnapshot

/**
 * Calibrated thermal headroom thresholds derived from Android 15+ (API 35+)
 * `PowerManager.getThermalHeadroomThresholds()` when available, falling back cleanly
 * to `severe = 1.0f`, `moderate = 0.80f` on API < 35 or unsupported HALs.
 */
data class ThermalHeadroomThresholds(
    val severeThreshold: Float = DEFAULT_SEVERE_THRESHOLD,
    val moderateThreshold: Float = DEFAULT_MODERATE_THRESHOLD,
) {
    companion object {
        const val DEFAULT_SEVERE_THRESHOLD: Float = 1.0f
        const val DEFAULT_MODERATE_THRESHOLD: Float = 0.80f

        fun fromAndroidThresholdMap(rawMap: Map<Int, Float>?): ThermalHeadroomThresholds {
            if (rawMap.isNullOrEmpty()) return ThermalHeadroomThresholds()
            val rawSevere = rawMap[PowerManager.THERMAL_STATUS_SEVERE]
            val severe = if (rawSevere != null && rawSevere.isFinite() && rawSevere > 0.1f) {
                rawSevere
            } else {
                DEFAULT_SEVERE_THRESHOLD
            }
            val rawModerate = rawMap[PowerManager.THERMAL_STATUS_MODERATE]
            val moderate = if (rawModerate != null && rawModerate.isFinite() && rawModerate > 0.05f && rawModerate < severe) {
                rawModerate
            } else {
                minOf(DEFAULT_MODERATE_THRESHOLD, severe * 0.80f)
            }
            return ThermalHeadroomThresholds(
                severeThreshold = severe,
                moderateThreshold = moderate,
            )
        }
    }
}

/**
 * Immutable snapshot of the 30-second monotonic cooling hysteresis latch inside
 * [ThermalTelemetryCache].
 */
data class ThermalHysteresisSnapshot(
    val rawStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val effectiveStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val coolingHoldActive: Boolean = false,
    val coolingHoldRemainingMs: Long = 0L,
    val throttleActive: Boolean = false,
)

/**
 * 30-second monotonic `elapsedRealtime` cooling hysteresis preventing `MODERATE` <-> `LIGHT`
 * thermal throttling oscillation on sustained NPU/CPU inference workloads:
 *
 * - Escalates **immediately** (0 ms delay) whenever OS thermal status rises to `MODERATE` or higher.
 * - Requires [coolingHoldMs] (default `30_000 ms`) of **uninterrupted** cooler monotonic time
 *   before stepping back down from a latched `MODERATE+` state.
 * - Any brief spike back to `>= latchedStatus` resets the cooling hold timer immediately.
 * - Ignores unknown/vendor-private status values outside Android's standard `0..6` range
 *   (`THERMAL_STATUS_NONE..THERMAL_STATUS_SHUTDOWN`) so unexpected HAL values never drop protection.
 */
class ThermalCoolingHysteresis(
    val coolingHoldMs: Long = DEFAULT_COOLING_HYSTERESIS_MS,
) {
    private var lastValidRawStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var latchedStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var coolingStartedAtMs: Long = Long.MIN_VALUE

    fun reset() {
        lastValidRawStatus = PowerManager.THERMAL_STATUS_NONE
        latchedStatus = PowerManager.THERMAL_STATUS_NONE
        coolingStartedAtMs = Long.MIN_VALUE
    }

    fun update(rawStatus: Int, nowMs: Long): ThermalHysteresisSnapshot {
        val sanitizedRaw = if (isKnownAndroidThermalStatus(rawStatus)) {
            lastValidRawStatus = rawStatus
            rawStatus
        } else {
            lastValidRawStatus
        }

        if (sanitizedRaw >= latchedStatus) {
            // Immediate escalation (or staying at/above latched level): cancel any cooling timer.
            latchedStatus = sanitizedRaw
            coolingStartedAtMs = Long.MIN_VALUE
        } else if (latchedStatus < PowerManager.THERMAL_STATUS_MODERATE) {
            // Both levels are cool (LIGHT -> NONE): track immediately with zero hold delay.
            latchedStatus = sanitizedRaw
            coolingStartedAtMs = Long.MIN_VALUE
        } else {
            // Cooling from a throttled state (MODERATE+): enforce uninterrupted 30 s monotonic hold.
            if (coolingStartedAtMs == Long.MIN_VALUE || nowMs < coolingStartedAtMs) {
                coolingStartedAtMs = nowMs
            }
            val elapsedMs = nowMs - coolingStartedAtMs
            if (elapsedMs >= coolingHoldMs) {
                latchedStatus = sanitizedRaw
                coolingStartedAtMs = Long.MIN_VALUE
            }
        }

        val holdActive = coolingStartedAtMs != Long.MIN_VALUE && sanitizedRaw < latchedStatus
        val remainingMs = if (holdActive && nowMs >= coolingStartedAtMs) {
            (coolingHoldMs - (nowMs - coolingStartedAtMs)).coerceAtLeast(0L)
        } else {
            0L
        }

        return ThermalHysteresisSnapshot(
            rawStatus = lastValidRawStatus,
            effectiveStatus = latchedStatus,
            coolingHoldActive = holdActive,
            coolingHoldRemainingMs = remainingMs,
            throttleActive = latchedStatus >= PowerManager.THERMAL_STATUS_MODERATE,
        )
    }

    fun currentSnapshot(nowMs: Long): ThermalHysteresisSnapshot = update(lastValidRawStatus, nowMs)

    companion object {
        const val DEFAULT_COOLING_HYSTERESIS_MS: Long = 30_000L

        fun isKnownAndroidThermalStatus(status: Int): Boolean =
            status in PowerManager.THERMAL_STATUS_NONE..PowerManager.THERMAL_STATUS_SHUTDOWN
    }
}

/**
 * Snapshot returned by [ThermalTelemetryCache.read].
 *
 * Critical invariant: [headroom30s] is nullable `Float?` and NEVER collapses `Float.NaN` or
 * negative values into `0.0f` ("cool").
 */
data class CachedThermalReading(
    val thermalStatus: Int,
    val headroom30s: Float?,
    val thresholds: ThermalHeadroomThresholds,
    val sampledAtMs: Long,
    val headroomSampledAtMs: Long,
    val usedCachedHeadroom: Boolean,
    val usedStatusFallback: Boolean,
    val effectiveThermalStatus: Int = thermalStatus,
    val isCoolingHoldActive: Boolean = false,
    val coolingHoldRemainingMs: Long = 0L,
    val isThrottleActive: Boolean = effectiveThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE,
    val cpuHeadroomPct: Float? = null,
    val gpuHeadroomPct: Float? = null,
    val fastRpcRttMs: Double = 0.0,
    val fastRpcBaselineRttMs: Double = 0.0,
    val npuThermalBlindSpotActive: Boolean = false,
)

/**
 * Thread-safe, single-owner thermal telemetry cache protecting Android's 10-second
 * `PowerManager.getThermalHeadroom(int)` rate limit from back-to-back calls (`NaN` storms):
 *
 * - Caches `getThermalHeadroom(30)` for `11_000 ms` (strictly `> 10 s` Android rate limit).
 * - Keeps `currentThermalStatus` live (`<= 1_500 ms` TTL) independently from the 11 s headroom TTL.
 * - Enforces a `30_000 ms` monotonic (`elapsedRealtime`) cooling hysteresis on [effectiveThermalStatus]
 *   to prevent `MODERATE` <-> `LIGHT` oscillation on sustained NPU loads while escalating immediately.
 * - On Android 15+ (API 35+), caches `PowerManager.getThermalHeadroomThresholds()` once and
 *   derives calibrated `severe` / `moderate` thresholds (`1.0f` / `0.80f` fallback on API < 35).
 * - **NEVER converts `NaN` or negative headroom to `0.0f`:** falls back conservatively to the last
 *   valid cached headroom and/or `currentThermalStatus`-derived floor (`>= 0.85f` for `MODERATE+`,
 *   `>= 1.0f` for `SEVERE+`), or `null` (unknown) when neither is available.
 */
class ThermalTelemetryCache(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val headroomTtlMs: Long = HEADROOM_CACHE_TTL_MS,
    val statusTtlMs: Long = STATUS_CACHE_TTL_MS,
    val maxHeadroomStalenessMs: Long = MAX_HEADROOM_STALENESS_MS,
    val coolingHysteresisMs: Long = COOLING_HYSTERESIS_MS,
) {
    private val lock = Any()
    private val coolingHysteresis = ThermalCoolingHysteresis(coolingHoldMs = coolingHysteresisMs)

    private var thresholdsLoaded: Boolean = false
    private var cachedThresholds: ThermalHeadroomThresholds = ThermalHeadroomThresholds()

    private var cachedStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var lastStatusAtMs: Long = Long.MIN_VALUE

    private var lastHeadroomAttemptAtMs: Long = Long.MIN_VALUE
    private var lastValidHeadroom: Float? = null
    private var lastValidHeadroomAtMs: Long = Long.MIN_VALUE

    fun resetForTest() {
        synchronized(lock) {
            coolingHysteresis.reset()
            thresholdsLoaded = false
            cachedThresholds = ThermalHeadroomThresholds()
            cachedStatus = PowerManager.THERMAL_STATUS_NONE
            lastStatusAtMs = Long.MIN_VALUE
            lastHeadroomAttemptAtMs = Long.MIN_VALUE
            lastValidHeadroom = null
            lastValidHeadroomAtMs = Long.MIN_VALUE
        }
    }

    fun currentHysteresisSnapshot(): ThermalHysteresisSnapshot = synchronized(lock) {
        coolingHysteresis.currentSnapshot(clockMs())
    }

    fun read(
        statusProvider: () -> Int,
        headroomProvider: (forecastSeconds: Int) -> Float,
        thresholdsProvider: () -> Map<Int, Float>? = { null },
        computeHeadroomProvider: () -> ComputeHeadroomReading? = { null },
        fastRpcProvider: () -> FastRpcRttSnapshot? = { null },
        overrideRawThermalStatus: Int? = null,
    ): CachedThermalReading {
        val base = synchronized(lock) {
            val nowMs = clockMs()

            // 1. Load & cache OS-calibrated thresholds once (API 35+ getThermalHeadroomThresholds)
            if (!thresholdsLoaded) {
                val map = runCatching { thresholdsProvider() }.getOrNull()
                cachedThresholds = ThermalHeadroomThresholds.fromAndroidThresholdMap(map)
                thresholdsLoaded = true
            }

            // 2. Keep currentThermalStatus live (<= 1,500 ms freshness), independent of 11 s headroom TTL.
            // Live OnThermalStatusChangedListener overrides bypass the 1,500 ms TTL immediately so
            // escalations (e.g. NONE -> MODERATE) latch 30 s cooling hysteresis without dropping!
            val statusStale = lastStatusAtMs == Long.MIN_VALUE ||
                nowMs < lastStatusAtMs ||
                (nowMs - lastStatusAtMs) >= statusTtlMs
            if (overrideRawThermalStatus != null &&
                ThermalCoolingHysteresis.isKnownAndroidThermalStatus(overrideRawThermalStatus)
            ) {
                cachedStatus = overrideRawThermalStatus
                lastStatusAtMs = nowMs
            } else if (statusStale) {
                val rawStatus = runCatching { statusProvider() }.getOrDefault(cachedStatus)
                if (ThermalCoolingHysteresis.isKnownAndroidThermalStatus(rawStatus)) {
                    cachedStatus = rawStatus
                }
                lastStatusAtMs = clockMs().coerceAtLeast(nowMs)
            }
            val hysteresis = coolingHysteresis.update(cachedStatus, nowMs)

            // Expire stale cached headroom once it exceeds maxHeadroomStalenessMs so an old hot/cool
            // reading can never stay pinned indefinitely while HAL returns NaN.
            if (lastValidHeadroom != null &&
                (lastValidHeadroomAtMs == Long.MIN_VALUE ||
                    nowMs < lastValidHeadroomAtMs ||
                    (nowMs - lastValidHeadroomAtMs) >= maxHeadroomStalenessMs)
            ) {
                lastValidHeadroom = null
                lastValidHeadroomAtMs = Long.MIN_VALUE
            }

            // 3. Enforce >= 11,000 ms spacing on getThermalHeadroom(30) to avoid Android's 10 s NaN rate limit
            val withinHeadroomTtl = lastHeadroomAttemptAtMs != Long.MIN_VALUE &&
                nowMs >= lastHeadroomAttemptAtMs &&
                (nowMs - lastHeadroomAttemptAtMs) < headroomTtlMs

            var usedCached = false
            var usedFallback = false
            val baseHeadroom: Float? = if (withinHeadroomTtl) {
                usedCached = true
                lastValidHeadroom
            } else {
                lastHeadroomAttemptAtMs = nowMs
                val raw = runCatching { headroomProvider(FORECAST_SECONDS) }.getOrDefault(Float.NaN)
                if (isValidHeadroom(raw)) {
                    lastValidHeadroom = raw
                    lastValidHeadroomAtMs = nowMs
                    raw
                } else {
                    // NEVER convert NaN or negative headroom to 0.0f!
                    // Reuse lastValidHeadroom only while still within maxHeadroomStalenessMs.
                    usedFallback = true
                    lastValidHeadroom
                }
            }

            // 4. Escalate conservatively if live currentThermalStatus reports MODERATE/SEVERE+
            val statusFloor = conservativeHeadroomForStatus(cachedStatus, cachedThresholds)
            val effectiveHeadroom: Float? = when {
                baseHeadroom != null && statusFloor != null -> {
                    if (statusFloor > baseHeadroom) usedFallback = true
                    maxOf(baseHeadroom, statusFloor)
                }
                baseHeadroom != null -> baseHeadroom
                statusFloor != null -> {
                    usedFallback = true
                    statusFloor
                }
                else -> null
            }

            CachedThermalReading(
                thermalStatus = cachedStatus,
                headroom30s = effectiveHeadroom,
                thresholds = cachedThresholds,
                sampledAtMs = lastStatusAtMs,
                headroomSampledAtMs = lastValidHeadroomAtMs,
                usedCachedHeadroom = usedCached,
                usedStatusFallback = usedFallback,
                effectiveThermalStatus = hysteresis.effectiveStatus,
                isCoolingHoldActive = hysteresis.coolingHoldActive,
                coolingHoldRemainingMs = hysteresis.coolingHoldRemainingMs,
                isThrottleActive = hysteresis.throttleActive,
            )
        }
        // Sample compute headroom & FastRPC RTT outside ThermalTelemetryCache.lock to avoid
        // lock-order nesting with SystemHealthHeadroomMonitor.lock / FastRpcRttTracker.lock.
        val computeHr = runCatching { computeHeadroomProvider() }.getOrNull()
        val fastRpc = runCatching { fastRpcProvider() }.getOrNull()
        return base.copy(
            cpuHeadroomPct = computeHr?.cpuHeadroomPct,
            gpuHeadroomPct = computeHr?.gpuHeadroomPct,
            fastRpcRttMs = fastRpc?.ewmaRttMs ?: 0.0,
            fastRpcBaselineRttMs = fastRpc?.baselineRttMs ?: 0.0,
            npuThermalBlindSpotActive = fastRpc?.npuThermalBlindSpotDetected ?: false,
        )
    }

    /**
     * Reads cached thermal telemetry + live Android battery status into a [ThermalAndBatterySnapshot].
     * Never collapses unavailable/`NaN` headroom into `0.0f`.
     * Pass [overrideRawThermalStatus] from `OnThermalStatusChangedListener` to bypass the 1,500 ms
     * status TTL and immediately latch cooling hysteresis on live escalations.
     */
    fun readFromAndroid(
        context: Context,
        overrideRawThermalStatus: Int? = null,
    ): ThermalAndBatterySnapshot {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val reading = read(
            statusProvider = {
                pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            },
            headroomProvider = { forecastSec ->
                pm?.getThermalHeadroom(forecastSec) ?: Float.NaN
            },
            thresholdsProvider = {
                if (pm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                    runCatching { pm.thermalHeadroomThresholds }.getOrNull()
                } else {
                    null
                }
            },
            computeHeadroomProvider = {
                val adpfSnap = AdpfWorkDurationController.shared.snapshot()
                SystemHealthHeadroomMonitor.shared.readFromAndroid(
                    context = context,
                    activeWorkerTids = adpfSnap.trackedThreadIds.toIntArray(),
                    excludedFastRpcWaitTids = adpfSnap.excludedFastRpcWaitThreadIds.toSet(),
                )
            },
            fastRpcProvider = {
                FastRpcRttTracker.shared.snapshot()
            },
            overrideRawThermalStatus = overrideRawThermalStatus,
        )

        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else 100
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged != 0

        return ThermalAndBatterySnapshot(
            thermalStatus = reading.effectiveThermalStatus,
            thermalHeadroom30s = reading.headroom30s ?: Float.NaN,
            batteryPercent = pct,
            isCharging = charging,
            headroomAvailable = reading.headroom30s != null,
            severeHeadroomThreshold = reading.thresholds.severeThreshold,
            moderateHeadroomThreshold = maxOf(
                reading.thresholds.moderateThreshold,
                ImageOrchestrator.THERMAL_HEADROOM_NO_RETRY,
            ).coerceAtMost(reading.thresholds.severeThreshold),
            reopenHeadroomThreshold = reading.thresholds.moderateThreshold,
            sampledAtMs = reading.sampledAtMs,
            cpuHeadroomPct = reading.cpuHeadroomPct ?: Float.NaN,
            gpuHeadroomPct = reading.gpuHeadroomPct ?: Float.NaN,
            fastRpcRttMs = reading.fastRpcRttMs,
            fastRpcBaselineRttMs = reading.fastRpcBaselineRttMs,
            npuBlindSpotActive = reading.npuThermalBlindSpotActive,
        )
    }

    companion object {
        const val FORECAST_SECONDS: Int = 30
        const val HEADROOM_CACHE_TTL_MS: Long = 11_000L
        const val MAX_HEADROOM_STALENESS_MS: Long = 45_000L
        // Keep strictly below EarnedRecoveryThermalGate.MAX_SAMPLE_AGE_MS (1,500 ms) so Binder IPC
        // latency during battery/headroom reads cannot push a cached status past 1,500 ms on cold phones.
        const val STATUS_CACHE_TTL_MS: Long = 750L
        const val COOLING_HYSTERESIS_MS: Long = ThermalCoolingHysteresis.DEFAULT_COOLING_HYSTERESIS_MS
        const val MODERATE_FALLBACK_HEADROOM: Float = 0.85f
        const val SEVERE_FALLBACK_HEADROOM: Float = 1.0f

        /** Process-wide single-owner cache shared by `ImageOrchestrator`, `HardwareLeaseScheduler`, and `HarmonyViewModel`. */
        val shared: ThermalTelemetryCache = ThermalTelemetryCache()

        fun isValidHeadroom(value: Float): Boolean =
            !value.isNaN() && !value.isInfinite() && value >= 0.0f

        /**
         * Conservative fallback floor derived from `PowerManager.currentThermalStatus`:
         * - `SEVERE+` -> `>= 1.0f` (or OS-calibrated severe threshold)
         * - `MODERATE` -> `>= 0.85f` (or OS-calibrated moderate threshold)
         * - `NONE` / `LIGHT` -> `null` (unknown — NEVER `0.0f`!)
         */
        fun conservativeHeadroomForStatus(
            thermalStatus: Int,
            thresholds: ThermalHeadroomThresholds = ThermalHeadroomThresholds(),
        ): Float? = when {
            thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ->
                maxOf(thresholds.severeThreshold, SEVERE_FALLBACK_HEADROOM)
            thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE ->
                maxOf(thresholds.moderateThreshold, MODERATE_FALLBACK_HEADROOM)
            else -> null
        }
    }
}
