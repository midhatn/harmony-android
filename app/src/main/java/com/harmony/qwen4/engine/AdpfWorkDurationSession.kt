// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PerformanceHintManager
import android.os.Process
import android.os.SystemClock
import android.os.WorkDuration
import androidx.annotation.RequiresApi
import java.io.Closeable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * `CLOCK_MONOTONIC` nanosecond clock required by Android 15/16 `android.os.WorkDuration`
 * (`SystemClock.uptimeNanos()` on API 35+, `System.nanoTime()` on API 31–34 / pure JVM).
 * Never uses `CLOCK_BOOTTIME` (`elapsedRealtimeNanos`).
 */
internal fun defaultAdpfMonotonicUptimeClockNs(): Long =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        runCatching { readUptimeNanosApi35() }.getOrElse { System.nanoTime() }
    } else {
        System.nanoTime()
    }

@RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
private fun readUptimeNanosApi35(): Long = SystemClock.uptimeNanos()

/**
 * Structured actual work duration reported to Android ADPF (`PerformanceHintManager.Session`).
 *
 * On Android 15+ (API 35+), `actualTotalDurationNs`, `actualCpuDurationNs`, `actualGpuDurationNs`,
 * and `workPeriodStartTimestampNs` are forwarded via `android.os.WorkDuration`. Android 15/16
 * requires `actualTotalDurationNs > 0`, `(actualCpuDurationNs > 0 || actualGpuDurationNs > 0)`,
 * and `workPeriodStartTimestampNs > 0` (`CLOCK_MONOTONIC`).
 */
data class AdpfWorkDurationSample(
    val actualTotalDurationNs: Long,
    val actualCpuDurationNs: Long = actualTotalDurationNs,
    val actualGpuDurationNs: Long = 0L,
    val workPeriodStartTimestampNs: Long = 0L,
) {
    val isValid: Boolean
        get() = actualTotalDurationNs > 0L &&
            actualCpuDurationNs >= 0L &&
            actualGpuDurationNs >= 0L &&
            (actualCpuDurationNs > 0L || actualGpuDurationNs > 0L)
}

/**
 * Immutable, strictly PII-free snapshot of the active ADPF `PerformanceHintManager.Session` state.
 */
data class AdpfSessionSnapshot(
    val active: Boolean = false,
    val supportedApiLevel: Int = 0,
    val targetWorkDurationNs: Long = AdpfWorkDurationController.DEFAULT_TARGET_WORK_DURATION_NS,
    val preferredUpdateRateNs: Long = AdpfWorkDurationController.DEFAULT_PREFERRED_UPDATE_RATE_NS,
    val preferPowerEfficiency: Boolean = false,
    val trackedThreadIds: List<Int> = emptyList(),
    val excludedFastRpcWaitThreadIds: List<Int> = emptyList(),
    val reportedSamplesCount: Long = 0L,
    val throttledSamplesCount: Long = 0L,
    val lastReportedTotalNs: Long = 0L,
    val lastReportedCpuNs: Long = 0L,
    val lastReportedGpuNs: Long = 0L,
)

/**
 * Injectable handle abstraction wrapping `android.os.PerformanceHintManager.Session` so all ADPF
 * session lifecycle, `WorkDuration` reporting, `setPreferPowerEfficiency`, and FastRPC wait-thread
 * exclusion logic is 100% deterministic in pure JVM unit tests.
 */
interface AdpfSessionHandle : Closeable {
    fun reportActualWorkDuration(sample: AdpfWorkDurationSample)
    fun updateTargetWorkDuration(targetDurationNs: Long)
    fun setPreferPowerEfficiency(enabled: Boolean): Boolean
    fun setThreads(tids: IntArray): Boolean
}

interface AdpfPlatformBackend {
    val apiLevel: Int
    fun getPreferredUpdateRateNanos(): Long
    fun createHintSession(tids: IntArray, initialTargetWorkDurationNs: Long): AdpfSessionHandle?
}

/**
 * Thread-safe Android 12–16 (`API 31–36`) ADPF `PerformanceHintManager` + `WorkDuration` controller
 * (`+0` permissions):
 *
 * - **API 35+ `WorkDuration` breakdown:** reports total, CPU, and GPU work durations + period start
 *   timestamp via `android.os.WorkDuration` and toggles `setPreferPowerEfficiency(Boolean)` in
 *   response to `SERENO` / `SystemHealthManager` / `PowerManager` thermal pacing.
 * - **FastRPC wait-thread exclusion (`API 34+` `setThreads`):** threads explicitly marked as blocked
 *   inside Hexagon CDSP FastRPC `ioctl` waits (`markFastRpcWaitThread(tid, waiting = true)`) are
 *   excluded from the ADPF hint session's thread set so Android EAS does NOT mis-schedule or waste
 *   power boosting Oryon prime cores for a sleeping RPC waiter.
 * - **Update-rate throttling:** enforces `PerformanceHintManager.getPreferredUpdateRateNanos()`
 *   spacing between `reportActualWorkDuration()` calls so tight loops never spam Binder IPC.
 * - **Fail-safe teardown:** handles `null` sessions on unsupported OEM HALs/emulators cleanly and
 *   unconditionally closes the OS session on [close].
 */
class AdpfWorkDurationController(
    private val clockNs: () -> Long = ::defaultAdpfMonotonicUptimeClockNs,
    private val initialTargetWorkDurationNs: Long = DEFAULT_TARGET_WORK_DURATION_NS,
) : Closeable {

    internal fun readClockNs(): Long = clockNs()

    private val lock = Any()

    private var backend: AdpfPlatformBackend? = null
    private var session: AdpfSessionHandle? = null
    private var targetWorkDurationNs: Long = clampTargetWorkDurationNs(initialTargetWorkDurationNs)
    private var preferredUpdateRateNs: Long = DEFAULT_PREFERRED_UPDATE_RATE_NS
    private var preferPowerEfficiency: Boolean = false

    private val registeredWorkerTids = LinkedHashSet<Int>()
    private val fastRpcWaitTids = LinkedHashSet<Int>()
    private var activeSessionTids: List<Int> = emptyList()

    private var lastReportAtNs: Long = Long.MIN_VALUE
    private var reportedSamplesCount: Long = 0L
    private var throttledSamplesCount: Long = 0L
    private var lastReportedTotalNs: Long = 0L
    private var lastReportedCpuNs: Long = 0L
    private var lastReportedGpuNs: Long = 0L

    fun snapshot(): AdpfSessionSnapshot = synchronized(lock) {
        AdpfSessionSnapshot(
            active = session != null,
            supportedApiLevel = backend?.apiLevel ?: 0,
            targetWorkDurationNs = targetWorkDurationNs,
            preferredUpdateRateNs = preferredUpdateRateNs,
            preferPowerEfficiency = preferPowerEfficiency,
            trackedThreadIds = activeSessionTids,
            excludedFastRpcWaitThreadIds = fastRpcWaitTids.toList().sorted(),
            reportedSamplesCount = reportedSamplesCount,
            throttledSamplesCount = throttledSamplesCount,
            lastReportedTotalNs = lastReportedTotalNs,
            lastReportedCpuNs = lastReportedCpuNs,
            lastReportedGpuNs = lastReportedGpuNs,
        )
    }

    /**
     * Starts (or reuses) an ADPF hint session using [platformBackend] and initial worker [tids].
     * Returns `true` if a live OS hint session is active.
     */
    fun start(
        platformBackend: AdpfPlatformBackend,
        tids: IntArray,
        targetDurationNs: Long = targetWorkDurationNs,
    ): Boolean = synchronized(lock) {
        if (session != null) return true
        backend = platformBackend
        targetWorkDurationNs = clampTargetWorkDurationNs(targetDurationNs)
        preferredUpdateRateNs = runCatching { platformBackend.getPreferredUpdateRateNanos() }
            .getOrDefault(DEFAULT_PREFERRED_UPDATE_RATE_NS)
            .coerceAtLeast(MIN_UPDATE_RATE_NS)

        registeredWorkerTids.clear()
        for (tid in tids) {
            if (tid > 0) registeredWorkerTids += tid
        }
        val effective = computeEffectiveTidsLocked()
        if (effective.isEmpty()) return false

        val created = runCatching {
            platformBackend.createHintSession(effective, targetWorkDurationNs)
        }.getOrNull() ?: return false

        session = created
        activeSessionTids = effective.toList()
        if (preferPowerEfficiency) {
            runCatching { created.setPreferPowerEfficiency(true) }
        }
        true
    }

    /**
     * Convenience Android entry point creating a `PerformanceHintManager.Session` on the current
     * thread (`Process.myTid()`) or supplied [workerTids] with zero extra permissions.
     */
    fun startFromAndroid(
        context: Context,
        workerTids: IntArray = intArrayOf(safeMyTid()),
        targetDurationNs: Long = targetWorkDurationNs,
    ): Boolean {
        val mgr = runCatching {
            context.applicationContext.getSystemService(Context.PERFORMANCE_HINT_SERVICE) as? PerformanceHintManager
        }.getOrNull() ?: return false
        return start(
            platformBackend = AndroidAdpfPlatformBackend(mgr),
            tids = workerTids,
            targetDurationNs = targetDurationNs,
        )
    }

    /**
     * Off-main-thread serialized Android lifecycle entry point: captures [workerTids] immediately
     * on the calling thread (e.g., UI `Process.myTid()` in `MainActivity.onStart()`) and dispatches
     * `PerformanceHintManager.createHintSession()` Binder IPC strictly on a background daemon
     * executor so the UI Main Thread never blocks on PowerHAL Binder IPC.
     */
    fun startFromAndroidAsync(
        context: Context,
        workerTids: IntArray = intArrayOf(safeMyTid()),
        targetDurationNs: Long = targetWorkDurationNs,
    ) {
        val appCtx = context.applicationContext
        val capturedTids = workerTids.copyOf()
        adpfBinderExecutor.execute {
            runCatching {
                startFromAndroid(
                    context = appCtx,
                    workerTids = capturedTids,
                    targetDurationNs = targetDurationNs,
                )
            }
        }
    }

    /**
     * Off-main-thread serialized teardown paired with [startFromAndroidAsync] so FIFO ordering
     * (`start -> close`) is preserved without executing Binder IPC on the UI Main Thread.
     */
    fun closeAsync() {
        adpfBinderExecutor.execute {
            runCatching { close() }
        }
    }

    /**
     * Registers a compute worker thread TID and updates the active ADPF session thread set.
     */
    fun registerWorkerThread(tid: Int): Boolean = synchronized(lock) {
        if (tid <= 0) return false
        val added = registeredWorkerTids.add(tid)
        if (added) {
            syncThreadsLocked()
        }
        added
    }

    /**
     * Removes a finished worker thread TID from the active ADPF session thread set.
     */
    fun unregisterWorkerThread(tid: Int): Boolean = synchronized(lock) {
        val removedWorker = registeredWorkerTids.remove(tid)
        val removedWait = fastRpcWaitTids.remove(tid)
        if (removedWorker || removedWait) {
            syncThreadsLocked()
        }
        removedWorker
    }

    /**
     * Marks [tid] as blocked in a Hexagon CDSP FastRPC wait (`waiting = true`) or back in active
     * host compute (`waiting = false`).
     *
     * Excluded wait threads are removed from `Session.setThreads()` (whenever at least one active
     * non-waiting thread remains) so Android EAS does not waste power boosting Oryon prime cores
     * while the thread sleeps inside FastRPC `ioctl`.
     */
    fun markFastRpcWaitThread(tid: Int, waiting: Boolean): Boolean = synchronized(lock) {
        if (tid <= 0) return false
        val changed = if (waiting) fastRpcWaitTids.add(tid) else fastRpcWaitTids.remove(tid)
        if (changed) {
            syncThreadsLocked()
        }
        changed
    }

    /**
     * Updates ADPF power-efficiency preference (API 35+ `setPreferPowerEfficiency`) diff-gated so
     * repeated identical states incur zero Binder IPC.
     */
    fun setPreferPowerEfficiency(enabled: Boolean): Boolean = synchronized(lock) {
        val changed = preferPowerEfficiency != enabled
        preferPowerEfficiency = enabled
        val active = session ?: return false
        if (!changed) return true
        runCatching { active.setPreferPowerEfficiency(enabled) }.getOrDefault(false)
    }

    /**
     * Updates target work duration in nanoseconds (clamped to `[1 ms, 5 s]`, diff-gated).
     */
    fun updateTargetWorkDurationNs(targetDurationNs: Long): Boolean = synchronized(lock) {
        val clamped = clampTargetWorkDurationNs(targetDurationNs)
        if (clamped == targetWorkDurationNs && session != null) return true
        targetWorkDurationNs = clamped
        val active = session ?: return false
        runCatching {
            active.updateTargetWorkDuration(clamped)
            true
        }.getOrDefault(false)
    }

    /**
     * Reports an actual stage/turn [AdpfWorkDurationSample], enforcing OS
     * `preferredUpdateRateNanos` rate limiting so high-frequency callers never flood Binder IPC.
     */
    fun reportWorkDuration(
        sample: AdpfWorkDurationSample,
        forceImmediate: Boolean = false,
    ): Boolean = synchronized(lock) {
        if (!sample.isValid) return false
        val active = session ?: return false
        val nowNs = clockNs()
        if (!forceImmediate &&
            lastReportAtNs != Long.MIN_VALUE &&
            nowNs >= lastReportAtNs &&
            (nowNs - lastReportAtNs) < preferredUpdateRateNs
        ) {
            throttledSamplesCount++
            return false
        }
        val resolvedStartNs = if (sample.workPeriodStartTimestampNs > 0L) {
            sample.workPeriodStartTimestampNs
        } else {
            (nowNs - sample.actualTotalDurationNs).coerceAtLeast(1L)
        }
        val normalizedCpu = sample.actualCpuDurationNs.coerceIn(0L, sample.actualTotalDurationNs)
        val normalizedGpu = sample.actualGpuDurationNs.coerceIn(0L, sample.actualTotalDurationNs)
        if (normalizedCpu <= 0L && normalizedGpu <= 0L) return false
        val normalized = sample.copy(
            actualCpuDurationNs = normalizedCpu,
            actualGpuDurationNs = normalizedGpu,
            workPeriodStartTimestampNs = resolvedStartNs,
        )
        val ok = runCatching {
            active.reportActualWorkDuration(normalized)
            true
        }.getOrDefault(false)
        if (ok) {
            lastReportAtNs = nowNs
            reportedSamplesCount++
            lastReportedTotalNs = normalized.actualTotalDurationNs
            lastReportedCpuNs = normalized.actualCpuDurationNs
            lastReportedGpuNs = normalized.actualGpuDurationNs
        }
        ok
    }

    /**
     * Convenience helper recording a stage's monotonic wall-clock interval as an ADPF `WorkDuration`.
     */
    fun reportStageDurationNs(
        stageStartNs: Long,
        stageEndNs: Long,
        cpuDurationNs: Long = (stageEndNs - stageStartNs).coerceAtLeast(1L),
        gpuDurationNs: Long = 0L,
        forceImmediate: Boolean = false,
    ): Boolean {
        val totalNs = (stageEndNs - stageStartNs).coerceAtLeast(1L)
        return reportWorkDuration(
            sample = AdpfWorkDurationSample(
                actualTotalDurationNs = totalNs,
                actualCpuDurationNs = cpuDurationNs.coerceIn(0L, totalNs),
                actualGpuDurationNs = gpuDurationNs.coerceIn(0L, totalNs),
                workPeriodStartTimestampNs = stageStartNs.coerceAtLeast(0L),
            ),
            forceImmediate = forceImmediate,
        )
    }

    @Volatile
    private var lastUiMetricsEnqueueNs: Long = Long.MIN_VALUE

    /**
     * Non-blocking real `FrameMetrics` ADPF reporter (`[D2-8]`): consumes actual rendered frame
     * `TOTAL_DURATION` and `GPU_DURATION` from `Window.OnFrameMetricsAvailableListener` (ZERO
     * idle Choreographer wakeups, real CPU/GPU work split instead of VSYNC period), rate-limits
     * enqueueing to `<= 10 Hz` ([STREAMING_UI_ADPF_REPORT_INTERVAL_NS]), and dispatches PowerHAL
     * Binder IPC strictly on [adpfBinderExecutor].
     */
    fun reportUiFrameMetricsAsync(
        totalDurationNs: Long,
        gpuDurationNs: Long = 0L,
        workPeriodStartNs: Long = 0L,
    ): Boolean {
        val hasActiveSession = synchronized(lock) { session != null }
        if (!hasActiveSession) return false
        val nowNs = clockNs()
        val prevNs = lastUiMetricsEnqueueNs
        if (prevNs != Long.MIN_VALUE && nowNs >= prevNs && (nowNs - prevNs) < STREAMING_UI_ADPF_REPORT_INTERVAL_NS) {
            return false
        }
        val sample = buildUiFrameMetricsWorkDurationSample(
            totalDurationNs = totalDurationNs,
            gpuDurationNs = gpuDurationNs,
            workPeriodStartNs = workPeriodStartNs,
        ) ?: return false
        lastUiMetricsEnqueueNs = nowNs
        adpfBinderExecutor.execute {
            runCatching { reportWorkDuration(sample = sample, forceImmediate = false) }
        }
        return true
    }

    override fun close() = synchronized(lock) {
        val active = session
        session = null
        activeSessionTids = emptyList()
        if (active != null) {
            runCatching { active.close() }
        }
    }

    fun resetForTest() = synchronized(lock) {
        close()
        backend = null
        targetWorkDurationNs = clampTargetWorkDurationNs(initialTargetWorkDurationNs)
        preferredUpdateRateNs = DEFAULT_PREFERRED_UPDATE_RATE_NS
        preferPowerEfficiency = false
        registeredWorkerTids.clear()
        fastRpcWaitTids.clear()
        lastReportAtNs = Long.MIN_VALUE
        reportedSamplesCount = 0L
        throttledSamplesCount = 0L
        lastReportedTotalNs = 0L
        lastReportedCpuNs = 0L
        lastReportedGpuNs = 0L
        lastUiMetricsEnqueueNs = Long.MIN_VALUE
    }

    private fun computeEffectiveTidsLocked(): IntArray {
        val activeNonWaiting = registeredWorkerTids.filter { it !in fastRpcWaitTids }
        return activeNonWaiting.toIntArray()
    }

    private fun syncThreadsLocked() {
        val active = session ?: return
        val effective = computeEffectiveTidsLocked()
        // Android's PerformanceHintManager.Session.setThreads() throws IllegalArgumentException on
        // an empty IntArray; keep the previous OS set until at least one non-waiting worker exists.
        if (effective.isEmpty()) return
        val nextList = effective.toList()
        if (nextList == activeSessionTids) return
        val updated = runCatching { active.setThreads(effective) }.getOrDefault(false)
        if (updated) {
            activeSessionTids = nextList
        }
    }

    private class AndroidAdpfPlatformBackend(
        private val manager: PerformanceHintManager,
    ) : AdpfPlatformBackend {
        override val apiLevel: Int = Build.VERSION.SDK_INT

        override fun getPreferredUpdateRateNanos(): Long =
            manager.preferredUpdateRateNanos

        override fun createHintSession(
            tids: IntArray,
            initialTargetWorkDurationNs: Long,
        ): AdpfSessionHandle? {
            val nativeSession = manager.createHintSession(tids, initialTargetWorkDurationNs) ?: return null
            return AndroidAdpfSessionHandle(nativeSession)
        }
    }

    private class AndroidAdpfSessionHandle(
        private val session: PerformanceHintManager.Session,
    ) : AdpfSessionHandle {
        override fun reportActualWorkDuration(sample: AdpfWorkDurationSample) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                reportWorkDurationApi35(sample)
            } else {
                session.reportActualWorkDuration(sample.actualTotalDurationNs)
            }
        }

        @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
        private fun reportWorkDurationApi35(sample: AdpfWorkDurationSample) {
            val wd = WorkDuration().apply {
                actualTotalDurationNanos = sample.actualTotalDurationNs
                actualCpuDurationNanos = sample.actualCpuDurationNs
                actualGpuDurationNanos = sample.actualGpuDurationNs
                workPeriodStartTimestampNanos = sample.workPeriodStartTimestampNs.coerceAtLeast(1L)
            }
            session.reportActualWorkDuration(wd)
        }

        override fun updateTargetWorkDuration(targetDurationNs: Long) {
            session.updateTargetWorkDuration(targetDurationNs)
        }

        override fun setPreferPowerEfficiency(enabled: Boolean): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                setPreferPowerEfficiencyApi35(enabled)
            } else {
                false
            }
        }

        @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
        private fun setPreferPowerEfficiencyApi35(enabled: Boolean): Boolean {
            session.setPreferPowerEfficiency(enabled)
            return true
        }

        override fun setThreads(tids: IntArray): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setThreadsApi34(tids)
            } else {
                false
            }
        }

        @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
        private fun setThreadsApi34(tids: IntArray): Boolean {
            session.setThreads(tids)
            return true
        }

        override fun close() {
            session.close()
        }
    }

    companion object {
        const val MIN_TARGET_WORK_DURATION_NS: Long = 1_000_000L // 1 ms
        const val DEFAULT_TARGET_WORK_DURATION_NS: Long = 33_333_333L // ~30 Hz UI frame pacing target
        const val DEFAULT_PIPELINE_STAGE_TARGET_NS: Long = 1_000_000_000L // 1 s background stage target
        const val MAX_TARGET_WORK_DURATION_NS: Long = 5_000_000_000L // 5 s
        const val MIN_UPDATE_RATE_NS: Long = 1_000_000L // 1 ms floor against broken HAL 0
        const val DEFAULT_PREFERRED_UPDATE_RATE_NS: Long = 16_666_667L // ~60 Hz

        private val adpfBinderExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "harmony-adpf-ipc").apply { isDaemon = true }
        }

        /** Dedicated off-Main Handler for `Window.OnFrameMetricsAvailableListener` callbacks. */
        val frameMetricsHandler: Handler by lazy {
            val thread = HandlerThread("harmony-frame-metrics", Process.THREAD_PRIORITY_BACKGROUND).apply {
                isDaemon = true
                start()
            }
            Handler(thread.looper)
        }

        /** Process-wide `:app` UI-frame ADPF controller (`33.3 ms` target, owned by `MainActivity`). */
        val shared: AdpfWorkDurationController = AdpfWorkDurationController()

        /**
         * Dedicated background pipeline ADPF controller (`1 s` target) isolated from the `33.3 ms`
         * UI-frame session so multi-second LLM/Image stages never trigger 300× UI deadline misses.
         */
        val pipelineShared: AdpfWorkDurationController = AdpfWorkDurationController(
            initialTargetWorkDurationNs = DEFAULT_PIPELINE_STAGE_TARGET_NS,
        )

        const val MAX_UI_FRAME_SAMPLE_DURATION_NS: Long = 250_000_000L // Ignore >250 ms outlier pauses
        const val STREAMING_UI_ADPF_REPORT_INTERVAL_NS: Long = 100_000_000L // <=10 Hz UI frame reports

        /**
         * Pure JVM-testable `FrameMetrics` work duration sample builder for `:app` ADPF reporting:
         * uses actual measured frame `totalDurationNs` and `gpuDurationNs` (deriving CPU duration
         * as `(total - gpu).coerceAtLeast(1L)` when GPU < total, or pure GPU when GPU == total),
         * rejecting non-positive durations and >250 ms pause outliers.
         */
        fun buildUiFrameMetricsWorkDurationSample(
            totalDurationNs: Long,
            gpuDurationNs: Long = 0L,
            workPeriodStartNs: Long = 0L,
            maxSampleDurationNs: Long = MAX_UI_FRAME_SAMPLE_DURATION_NS,
        ): AdpfWorkDurationSample? {
            if (totalDurationNs <= 0L) return null
            if (totalDurationNs > maxSampleDurationNs.coerceAtLeast(MIN_TARGET_WORK_DURATION_NS)) return null
            val clampedGpu = gpuDurationNs.coerceIn(0L, totalDurationNs)
            val derivedCpu = (totalDurationNs - clampedGpu).coerceIn(0L, totalDurationNs)
            if (derivedCpu <= 0L && clampedGpu <= 0L) return null
            return AdpfWorkDurationSample(
                actualTotalDurationNs = totalDurationNs,
                actualCpuDurationNs = derivedCpu,
                actualGpuDurationNs = clampedGpu,
                workPeriodStartTimestampNs = workPeriodStartNs.coerceAtLeast(0L),
            )
        }

        fun clampTargetWorkDurationNs(rawNs: Long): Long =
            rawNs.coerceIn(MIN_TARGET_WORK_DURATION_NS, MAX_TARGET_WORK_DURATION_NS)

        private fun safeMyTid(): Int = runCatching { Process.myTid() }.getOrDefault(0)
    }
}
