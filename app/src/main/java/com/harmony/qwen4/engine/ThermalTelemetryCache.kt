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
)

/**
 * Thread-safe, single-owner thermal telemetry cache protecting Android's 10-second
 * `PowerManager.getThermalHeadroom(int)` rate limit from back-to-back calls (`NaN` storms):
 *
 * - Caches `getThermalHeadroom(30)` for `11_000 ms` (strictly `> 10 s` Android rate limit).
 * - Keeps `currentThermalStatus` live (`<= 1_500 ms` TTL) independently from the 11 s headroom TTL.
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
) {
    private val lock = Any()

    private var thresholdsLoaded: Boolean = false
    private var cachedThresholds: ThermalHeadroomThresholds = ThermalHeadroomThresholds()

    private var cachedStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var lastStatusAtMs: Long = Long.MIN_VALUE

    private var lastHeadroomAttemptAtMs: Long = Long.MIN_VALUE
    private var lastValidHeadroom: Float? = null
    private var lastValidHeadroomAtMs: Long = Long.MIN_VALUE

    fun resetForTest() {
        synchronized(lock) {
            thresholdsLoaded = false
            cachedThresholds = ThermalHeadroomThresholds()
            cachedStatus = PowerManager.THERMAL_STATUS_NONE
            lastStatusAtMs = Long.MIN_VALUE
            lastHeadroomAttemptAtMs = Long.MIN_VALUE
            lastValidHeadroom = null
            lastValidHeadroomAtMs = Long.MIN_VALUE
        }
    }

    fun read(
        statusProvider: () -> Int,
        headroomProvider: (forecastSeconds: Int) -> Float,
        thresholdsProvider: () -> Map<Int, Float>? = { null },
    ): CachedThermalReading = synchronized(lock) {
        val nowMs = clockMs()

        // 1. Load & cache OS-calibrated thresholds once (API 35+ getThermalHeadroomThresholds)
        if (!thresholdsLoaded) {
            val map = runCatching { thresholdsProvider() }.getOrNull()
            cachedThresholds = ThermalHeadroomThresholds.fromAndroidThresholdMap(map)
            thresholdsLoaded = true
        }

        // 2. Keep currentThermalStatus live (<= 1,500 ms freshness), independent of 11 s headroom TTL
        val statusStale = lastStatusAtMs == Long.MIN_VALUE ||
            nowMs < lastStatusAtMs ||
            (nowMs - lastStatusAtMs) >= statusTtlMs
        if (statusStale) {
            cachedStatus = runCatching { statusProvider() }.getOrDefault(cachedStatus)
            lastStatusAtMs = nowMs
        }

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
        )
    }

    /**
     * Reads cached thermal telemetry + live Android battery status into a [ThermalAndBatterySnapshot].
     * Never collapses unavailable/`NaN` headroom into `0.0f`.
     */
    fun readFromAndroid(context: Context): ThermalAndBatterySnapshot {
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
            thermalStatus = reading.thermalStatus,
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
        )
    }

    companion object {
        const val FORECAST_SECONDS: Int = 30
        const val HEADROOM_CACHE_TTL_MS: Long = 11_000L
        const val MAX_HEADROOM_STALENESS_MS: Long = 45_000L
        const val STATUS_CACHE_TTL_MS: Long = 1_500L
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
