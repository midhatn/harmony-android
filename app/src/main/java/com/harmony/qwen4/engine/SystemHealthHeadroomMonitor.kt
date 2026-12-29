// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.Context
import android.os.Build
import android.os.CpuHeadroomParams
import android.os.GpuHeadroomParams
import android.os.health.SystemHealthManager
import androidx.annotation.RequiresApi

/**
 * Immutable snapshot of Android 16 (API 36) `SystemHealthManager` CPU and GPU headroom telemetry.
 *
 * Scale contract (Android 16 `SystemHealthManager`):
 * - Valid values lie strictly in `[0.0f, 100.0f]`: `100.0f` = maximum spare headroom,
 *   `0.0f` = fully saturated / zero remaining compute capacity.
 * - `null` = unavailable (`Float.NaN`, API < 36, rate-limited cold start, or unsupported HAL).
 *   Unavailable readings are **NEVER** collapsed to `0.0f` or `100.0f`.
 */
data class ComputeHeadroomReading(
    val cpuHeadroomPct: Float? = null,
    val gpuHeadroomPct: Float? = null,
    val cpuSampledAtMs: Long = Long.MIN_VALUE,
    val gpuSampledAtMs: Long = Long.MIN_VALUE,
    val cpuMinIntervalMs: Long = SystemHealthHeadroomMonitor.DEFAULT_MIN_INTERVAL_MS,
    val gpuMinIntervalMs: Long = SystemHealthHeadroomMonitor.DEFAULT_MIN_INTERVAL_MS,
    val usedCachedCpu: Boolean = false,
    val usedCachedGpu: Boolean = false,
    val apiSupported: Boolean = false,
) {
    /** Minimum of available CPU and GPU headroom percentages, or `null` if neither is valid. */
    val minAvailableHeadroomPct: Float?
        get() = when {
            cpuHeadroomPct != null && gpuHeadroomPct != null -> minOf(cpuHeadroomPct, gpuHeadroomPct)
            cpuHeadroomPct != null -> cpuHeadroomPct
            gpuHeadroomPct != null -> gpuHeadroomPct
            else -> null
        }

    fun isCpuSaturated(thresholdPct: Float): Boolean =
        cpuHeadroomPct != null && cpuHeadroomPct <= thresholdPct

    fun isGpuSaturated(thresholdPct: Float): Boolean =
        gpuHeadroomPct != null && gpuHeadroomPct <= thresholdPct
}

/**
 * Injectable platform abstraction for Android 16 (API 36) `SystemHealthManager` headroom queries
 * so rate limiting, window clamping, TID capping, `NaN` preservation, and staleness expiry are
 * 100% deterministic in pure JVM unit tests.
 */
interface SystemHealthHeadroomProvider {
    val isSupported: Boolean

    fun cpuMinIntervalMillis(): Long
    fun gpuMinIntervalMillis(): Long
    fun cpuWindowRangeMillis(): Pair<Int, Int>?
    fun gpuWindowRangeMillis(): Pair<Int, Int>?
    fun maxCpuTidsSize(): Int
    fun readCpuHeadroom(windowMillis: Int, tids: IntArray): Float
    fun readGpuHeadroom(windowMillis: Int): Float
}

/**
 * Thread-safe, rate-limit-governed Android 16 (`API 36`) `SystemHealthManager` CPU & GPU headroom
 * monitor (`+0` permissions):
 *
 * - Strictly honors OS `getCpuHeadroomMinIntervalMillis()` and `getGpuHeadroomMinIntervalMillis()`
 *   (with a safe lower bound of `250 ms` against buggy HALs returning `0`).
 * - Clamps calculation window duration into the OS-reported supported range to prevent
 *   `IllegalArgumentException` across OEM HAL variations.
 * - Filters active worker TIDs to positive unique IDs capped at `getMaxCpuHeadroomTidsSize()`
 *   (and allows excluding blocked FastRPC wait threads so CPU headroom reflects active host work).
 * - Preserves `Float.NaN` / out-of-range responses as `null` rather than masking them as `0%` or `100%`,
 *   and expires cached samples after [maxStalenessMs].
 */
class SystemHealthHeadroomMonitor(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val defaultMinIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    val maxStalenessMs: Long = MAX_STALENESS_MS,
    val preferredWindowMs: Int = PREFERRED_WINDOW_MS,
) {
    private val lock = Any()

    private var cachedCpuHeadroom: Float? = null
    private var lastCpuAttemptAtMs: Long = Long.MIN_VALUE
    private var lastCpuValidAtMs: Long = Long.MIN_VALUE
    private var lastCpuMinIntervalMs: Long = defaultMinIntervalMs

    private var cachedGpuHeadroom: Float? = null
    private var lastGpuAttemptAtMs: Long = Long.MIN_VALUE
    private var lastGpuValidAtMs: Long = Long.MIN_VALUE
    private var lastGpuMinIntervalMs: Long = defaultMinIntervalMs

    private var lastReading: ComputeHeadroomReading = ComputeHeadroomReading()

    fun resetForTest() = synchronized(lock) {
        cachedCpuHeadroom = null
        lastCpuAttemptAtMs = Long.MIN_VALUE
        lastCpuValidAtMs = Long.MIN_VALUE
        lastCpuMinIntervalMs = defaultMinIntervalMs

        cachedGpuHeadroom = null
        lastGpuAttemptAtMs = Long.MIN_VALUE
        lastGpuValidAtMs = Long.MIN_VALUE
        lastGpuMinIntervalMs = defaultMinIntervalMs

        lastReading = ComputeHeadroomReading()
    }

    fun currentSnapshot(): ComputeHeadroomReading = synchronized(lock) {
        val nowMs = clockMs()
        expireStaleLocked(nowMs)
        lastReading.copy(
            cpuHeadroomPct = cachedCpuHeadroom,
            gpuHeadroomPct = cachedGpuHeadroom,
            cpuSampledAtMs = lastCpuValidAtMs,
            gpuSampledAtMs = lastGpuValidAtMs,
        )
    }

    fun read(
        provider: SystemHealthHeadroomProvider,
        activeWorkerTids: IntArray = IntArray(0),
        excludedFastRpcWaitTids: Set<Int> = emptySet(),
    ): ComputeHeadroomReading = synchronized(lock) {
        val nowMs = clockMs()
        if (!provider.isSupported) {
            lastReading = ComputeHeadroomReading(
                cpuHeadroomPct = null,
                gpuHeadroomPct = null,
                cpuMinIntervalMs = defaultMinIntervalMs,
                gpuMinIntervalMs = defaultMinIntervalMs,
                apiSupported = false,
            )
            return lastReading
        }

        expireStaleLocked(nowMs)

        val cpuIntervalMs = runCatching { provider.cpuMinIntervalMillis() }
            .getOrDefault(defaultMinIntervalMs)
            .coerceAtLeast(MIN_POLL_INTERVAL_FLOOR_MS)
        val gpuIntervalMs = runCatching { provider.gpuMinIntervalMillis() }
            .getOrDefault(defaultMinIntervalMs)
            .coerceAtLeast(MIN_POLL_INTERVAL_FLOOR_MS)
        lastCpuMinIntervalMs = cpuIntervalMs
        lastGpuMinIntervalMs = gpuIntervalMs

        // CPU headroom (rate-limited independently of GPU headroom)
        val withinCpuInterval = lastCpuAttemptAtMs != Long.MIN_VALUE &&
            nowMs >= lastCpuAttemptAtMs &&
            (nowMs - lastCpuAttemptAtMs) < cpuIntervalMs
        val usedCachedCpu: Boolean
        if (withinCpuInterval) {
            usedCachedCpu = true
        } else {
            usedCachedCpu = false
            lastCpuAttemptAtMs = nowMs
            val clampedWindow = clampWindowMillis(
                preferredWindowMs,
                runCatching { provider.cpuWindowRangeMillis() }.getOrNull(),
            )
            val maxTids = runCatching { provider.maxCpuTidsSize() }.getOrDefault(0).coerceAtLeast(0)
            val filteredTids = filterWorkerTids(
                activeWorkerTids = activeWorkerTids,
                excludedTids = excludedFastRpcWaitTids,
                maxSize = maxTids,
            )
            val rawCpu = runCatching { provider.readCpuHeadroom(clampedWindow, filteredTids) }
                .getOrDefault(Float.NaN)
            if (isValidComputeHeadroom(rawCpu)) {
                cachedCpuHeadroom = rawCpu
                lastCpuValidAtMs = clockMs().coerceAtLeast(nowMs)
            }
        }

        // GPU headroom (rate-limited independently of CPU headroom)
        val withinGpuInterval = lastGpuAttemptAtMs != Long.MIN_VALUE &&
            nowMs >= lastGpuAttemptAtMs &&
            (nowMs - lastGpuAttemptAtMs) < gpuIntervalMs
        val usedCachedGpu: Boolean
        if (withinGpuInterval) {
            usedCachedGpu = true
        } else {
            usedCachedGpu = false
            lastGpuAttemptAtMs = nowMs
            val clampedWindow = clampWindowMillis(
                preferredWindowMs,
                runCatching { provider.gpuWindowRangeMillis() }.getOrNull(),
            )
            val rawGpu = runCatching { provider.readGpuHeadroom(clampedWindow) }
                .getOrDefault(Float.NaN)
            if (isValidComputeHeadroom(rawGpu)) {
                cachedGpuHeadroom = rawGpu
                lastGpuValidAtMs = clockMs().coerceAtLeast(nowMs)
            }
        }

        lastReading = ComputeHeadroomReading(
            cpuHeadroomPct = cachedCpuHeadroom,
            gpuHeadroomPct = cachedGpuHeadroom,
            cpuSampledAtMs = lastCpuValidAtMs,
            gpuSampledAtMs = lastGpuValidAtMs,
            cpuMinIntervalMs = cpuIntervalMs,
            gpuMinIntervalMs = gpuIntervalMs,
            usedCachedCpu = usedCachedCpu,
            usedCachedGpu = usedCachedGpu,
            apiSupported = true,
        )
        return lastReading
    }

    /**
     * Reads Android 16 (API 36) `SystemHealthManager` CPU & GPU headroom with zero additional
     * permissions, gracefully returning `apiSupported = false` on API 31–35.
     */
    fun readFromAndroid(
        context: Context,
        activeWorkerTids: IntArray = IntArray(0),
        excludedFastRpcWaitTids: Set<Int> = emptySet(),
    ): ComputeHeadroomReading {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return read(UnsupportedProvider, activeWorkerTids, excludedFastRpcWaitTids)
        }
        val mgr = runCatching {
            context.applicationContext.getSystemService(Context.SYSTEM_HEALTH_SERVICE) as? SystemHealthManager
        }.getOrNull() ?: return read(UnsupportedProvider, activeWorkerTids, excludedFastRpcWaitTids)
        return read(
            provider = Android16SystemHealthProvider(mgr),
            activeWorkerTids = activeWorkerTids,
            excludedFastRpcWaitTids = excludedFastRpcWaitTids,
        )
    }

    private fun expireStaleLocked(nowMs: Long) {
        if (cachedCpuHeadroom != null &&
            (lastCpuValidAtMs == Long.MIN_VALUE ||
                nowMs < lastCpuValidAtMs ||
                (nowMs - lastCpuValidAtMs) >= maxStalenessMs)
        ) {
            cachedCpuHeadroom = null
            lastCpuValidAtMs = Long.MIN_VALUE
        }
        if (cachedGpuHeadroom != null &&
            (lastGpuValidAtMs == Long.MIN_VALUE ||
                nowMs < lastGpuValidAtMs ||
                (nowMs - lastGpuValidAtMs) >= maxStalenessMs)
        ) {
            cachedGpuHeadroom = null
            lastGpuValidAtMs = Long.MIN_VALUE
        }
    }

    private object UnsupportedProvider : SystemHealthHeadroomProvider {
        override val isSupported: Boolean = false
        override fun cpuMinIntervalMillis(): Long = DEFAULT_MIN_INTERVAL_MS
        override fun gpuMinIntervalMillis(): Long = DEFAULT_MIN_INTERVAL_MS
        override fun cpuWindowRangeMillis(): Pair<Int, Int>? = null
        override fun gpuWindowRangeMillis(): Pair<Int, Int>? = null
        override fun maxCpuTidsSize(): Int = 0
        override fun readCpuHeadroom(windowMillis: Int, tids: IntArray): Float = Float.NaN
        override fun readGpuHeadroom(windowMillis: Int): Float = Float.NaN
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private class Android16SystemHealthProvider(
        private val manager: SystemHealthManager,
    ) : SystemHealthHeadroomProvider {
        override val isSupported: Boolean = true

        override fun cpuMinIntervalMillis(): Long = manager.cpuHeadroomMinIntervalMillis

        override fun gpuMinIntervalMillis(): Long = manager.gpuHeadroomMinIntervalMillis

        override fun cpuWindowRangeMillis(): Pair<Int, Int>? {
            val pair = manager.cpuHeadroomCalculationWindowRange
            val lo = pair.first ?: return null
            val hi = pair.second ?: return null
            return if (lo > 0 && hi >= lo) lo to hi else null
        }

        override fun gpuWindowRangeMillis(): Pair<Int, Int>? {
            val pair = manager.gpuHeadroomCalculationWindowRange
            val lo = pair.first ?: return null
            val hi = pair.second ?: return null
            return if (lo > 0 && hi >= lo) lo to hi else null
        }

        override fun maxCpuTidsSize(): Int = manager.maxCpuHeadroomTidsSize

        override fun readCpuHeadroom(windowMillis: Int, tids: IntArray): Float {
            val builder = CpuHeadroomParams.Builder()
                .setCalculationType(CpuHeadroomParams.CPU_HEADROOM_CALCULATION_TYPE_MIN)
            if (windowMillis > 0) {
                builder.setCalculationWindowMillis(windowMillis)
            }
            if (tids.isNotEmpty()) {
                builder.setTids(*tids)
            }
            return manager.getCpuHeadroom(builder.build())
        }

        override fun readGpuHeadroom(windowMillis: Int): Float {
            val builder = GpuHeadroomParams.Builder()
                .setCalculationType(GpuHeadroomParams.GPU_HEADROOM_CALCULATION_TYPE_MIN)
            if (windowMillis > 0) {
                builder.setCalculationWindowMillis(windowMillis)
            }
            return manager.getGpuHeadroom(builder.build())
        }
    }

    companion object {
        const val MIN_POLL_INTERVAL_FLOOR_MS: Long = 250L
        const val DEFAULT_MIN_INTERVAL_MS: Long = 1_000L
        const val MAX_STALENESS_MS: Long = 30_000L
        const val PREFERRED_WINDOW_MS: Int = 1_000

        /** Process-wide shared monitor used by `ThermalTelemetryCache` and `DiagnosticReportBuilder`. */
        val shared: SystemHealthHeadroomMonitor = SystemHealthHeadroomMonitor()

        fun isValidComputeHeadroom(value: Float): Boolean =
            value.isFinite() && value in 0.0f..100.0f

        internal fun clampWindowMillis(preferredMs: Int, range: Pair<Int, Int>?): Int {
            val safePreferred = preferredMs.coerceAtLeast(1)
            if (range == null) return safePreferred
            val lo = range.first.coerceAtLeast(1)
            val hi = range.second.coerceAtLeast(lo)
            return safePreferred.coerceIn(lo, hi)
        }

        internal fun filterWorkerTids(
            activeWorkerTids: IntArray,
            excludedTids: Set<Int>,
            maxSize: Int,
        ): IntArray {
            if (activeWorkerTids.isEmpty() || maxSize <= 0) return IntArray(0)
            val result = LinkedHashSet<Int>(minOf(activeWorkerTids.size, maxSize))
            for (tid in activeWorkerTids) {
                if (tid > 0 && tid !in excludedTids) {
                    result += tid
                    if (result.size >= maxSize) break
                }
            }
            return result.toIntArray()
        }
    }
}
