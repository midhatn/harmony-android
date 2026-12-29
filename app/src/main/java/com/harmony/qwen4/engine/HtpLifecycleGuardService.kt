// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.ActivityManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.harmony.qwen4.ocr.WaraqaOcrService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * How [HtpLifecycleGuardService.stopEngineBackgroundSafe] dispatched `:engine` teardown.
 */
enum class EngineStopDispatchMode {
    /** `:engine` process was not running; skipped all IPC so idle swipe-away NEVER cold-spawns `:engine`. */
    SKIPPED_NOT_RUNNING,

    /** Dispatched graceful `ACTION_CANCEL_IMAGE_GENERATION` + `ACTION_STOP` via `startService()`. */
    START_SERVICE_STOP,

    /** Directly called background-safe `Context.stopService()` (e.g. `BACKGROUND_IDLE_60S` on API 31–36). */
    STOP_SERVICE_DIRECT,

    /** `startService()` was rejected in background (API 31–36); fell back to background-safe `Context.stopService()`. */
    STOP_SERVICE_FALLBACK,
}

/**
 * Trigger that initiated graceful Hexagon CDSP / HTP DMA-BUF teardown (`MobiInfer#766`).
 */
enum class HtpTeardownTrigger(val wire: String) {
    /** User swiped Harmony away from Recents (`Service.onTaskRemoved()` before kernel `SIGKILL`). */
    TASK_REMOVED("task_removed"),

    /** App stayed backgrounded & idle for >= 60 s without active inference or keep-loaded pin. */
    BACKGROUND_IDLE_60S("background_idle_60s"),

    /** Android API 29+ `PowerManager.THERMAL_STATUS_CRITICAL` (or EMERGENCY/SHUTDOWN). */
    THERMAL_CRITICAL("thermal_critical"),

    /** Sustained Android 15/16 / HyperOS `getThermalHeadroom(30) >= 1.0` held >= 20 s across >= 3 readings. */
    THERMAL_SUSTAINED_HEADROOM("thermal_sustained_headroom"),

    /** Explicit manual unload or service shutdown. */
    EXPLICIT_STOP("explicit_stop"),
}

/**
 * Ordered graceful CDSP teardown stages mirroring `htp_iface_stop -> fastrpc_munmap -> rpcmem_free`
 * so multi-GB kernel DMA-BUF / ION mappings are NEVER leaked on swipe-away or thermal cliff.
 */
enum class HtpTeardownStep(val wire: String) {
    LEASE_REVOKED("lease_revoked"),
    HTP_IFACE_STOP("htp_iface_stop"),
    FASTRPC_MUNMAP("fastrpc_munmap"),
    RPCMEM_FREE("rpcmem_free"),
}

/**
 * Immutable receipt returned by [HtpLifecycleGuardController] when a teardown executes.
 */
data class HtpTeardownReceipt(
    val executed: Boolean,
    val trigger: HtpTeardownTrigger,
    val steps: List<HtpTeardownStep>,
    val skippedReason: String = "",
)

/**
 * Plug-in hooks executed by [HtpLifecycleGuardController] in strict CDSP cleanup order:
 * `revoke lease -> htp_iface_stop -> fastrpc_munmap -> rpcmem_free`.
 */
interface HtpTeardownHooks {
    /** Cancels in-flight NPU work and signals `htp_iface_stop` (e.g., cancel image handoff + stop `:engine`). */
    fun onHtpIfaceStop(trigger: HtpTeardownTrigger)

    /** Releases local FastRPC/HMX/VLOCR mappings (`fastrpc_munmap`). */
    fun onFastRpcMunmap(trigger: HtpTeardownTrigger)

    /** Releases shared DMA-BUF / `rpcmem` buffers & scratch files (`rpcmem_free`). */
    fun onRpcMemFree(trigger: HtpTeardownTrigger)
}

/**
 * Pure JVM-testable lifecycle guard state machine backing [HtpLifecycleGuardService].
 *
 * Enforces all three `MobiInfer#766` + `NDGuard` (`arXiv:2612.40881`) teardown invariants:
 * 1. **`onTaskRemoved()`:** Immediately runs ordered `htp_iface_stop -> fastrpc_munmap -> rpcmem_free`
 *    unless [allowHeadlessApiPersistence] is explicitly enabled by user opt-in.
 * 2. **60 s background idle unload:** When the UI moves to background while `!inferenceBusy` and
 *    `!keepEngineLoaded`, arms a single-flight 60 s timer; returning to foreground cancels it with
 *    zero spurious teardown.
 * 3. **API 29+ `THERMAL_STATUS_CRITICAL` pre-emptive unload:** Immediately revokes [npuLease] and
 *    runs ordered teardown even while foregrounded when `status >= THERMAL_STATUS_CRITICAL`.
 */
class HtpLifecycleGuardController(
    private val hooks: HtpTeardownHooks,
    private val npuLease: NdGuardNpuLease = NdGuardNpuLease.shared,
    val backgroundIdleUnloadMs: Long = DEFAULT_BACKGROUND_IDLE_UNLOAD_MS,
    private val scheduleDelay: (delayMs: Long, action: () -> Unit) -> () -> Unit = { _, _ -> {} },
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    private val onTeardownExecuted: ((HtpTeardownReceipt) -> Unit)? = null,
    private val sustainedHeadroomGuard: SustainedHeadroomGuard = SustainedHeadroomGuard(clockMs = clockMs),
) {
    private val lock = Any()

    private var uiInForeground: Boolean = true
    private var inferenceBusy: Boolean = false
    private var keepEngineLoaded: Boolean = false
    private var allowHeadlessApiPersistence: Boolean = false
    private var sessionActive: Boolean = false
    private var teardownCompletedForSession: Boolean = false
    private var idleTimerGeneration: Long = 0L
    private var cancelIdleTimer: (() -> Unit)? = null
    private var lastTrigger: HtpTeardownTrigger? = null

    val isBackgroundIdleTimerArmed: Boolean
        get() = synchronized(lock) { cancelIdleTimer != null }

    val isSessionActive: Boolean
        get() = synchronized(lock) { sessionActive }

    val lastTeardownTrigger: HtpTeardownTrigger?
        get() = synchronized(lock) { lastTrigger }

    fun markSessionActive(
        keepLoaded: Boolean = keepEngineLoaded,
        headlessApiPersistence: Boolean = allowHeadlessApiPersistence,
    ) = synchronized(lock) {
        sessionActive = true
        teardownCompletedForSession = false
        keepEngineLoaded = keepLoaded
        allowHeadlessApiPersistence = headlessApiPersistence
        if (!uiInForeground) {
            reconcileBackgroundTimerLocked()
        }
    }

    fun markSessionStopped() = synchronized(lock) {
        sessionActive = false
        teardownCompletedForSession = false
        cancelBackgroundTimerLocked()
    }

    fun onUiForeground() = synchronized(lock) {
        uiInForeground = true
        cancelBackgroundTimerLocked()
    }

    fun onUiBackground(
        inferenceBusy: Boolean = this.inferenceBusy,
        keepLoaded: Boolean = this.keepEngineLoaded,
        headlessApiPersistence: Boolean = this.allowHeadlessApiPersistence,
    ): Boolean = synchronized(lock) {
        uiInForeground = false
        this.inferenceBusy = inferenceBusy
        this.keepEngineLoaded = keepLoaded
        this.allowHeadlessApiPersistence = headlessApiPersistence
        reconcileBackgroundTimerLocked()
    }

    fun updateRuntimeState(
        inferenceBusy: Boolean,
        keepLoaded: Boolean = this.keepEngineLoaded,
        headlessApiPersistence: Boolean = this.allowHeadlessApiPersistence,
    ): Boolean = synchronized(lock) {
        this.inferenceBusy = inferenceBusy
        this.keepEngineLoaded = keepLoaded
        this.allowHeadlessApiPersistence = headlessApiPersistence
        if (inferenceBusy) {
            sessionActive = true
            teardownCompletedForSession = false
        }
        if (uiInForeground) {
            cancelBackgroundTimerLocked()
            false
        } else {
            reconcileBackgroundTimerLocked()
        }
    }

    /**
     * Handles Android `Service.onTaskRemoved()` (user swipe-away from Recents).
     * Executes ordered CDSP teardown ONLY when a session or NPU lease is actually active
     * (never cold-spawns `:engine` on idle Preview Mode swipe-away), unless explicit headless
     * Local API persistence was opted into by the user.
     */
    fun onTaskRemoved(): HtpTeardownReceipt {
        synchronized(lock) {
            cancelBackgroundTimerLocked()
            if (allowHeadlessApiPersistence) {
                return HtpTeardownReceipt(
                    executed = false,
                    trigger = HtpTeardownTrigger.TASK_REMOVED,
                    steps = emptyList(),
                    skippedReason = "headless_api_persistence_enabled",
                )
            }
        }
        return executeOrderedTeardown(HtpTeardownTrigger.TASK_REMOVED, forceEvenIfIdle = false)
    }

    /**
     * Handles API 29+ `PowerManager.OnThermalStatusChangedListener` callbacks.
     * Always records the thermal status into [npuLease] (blocking future startup if CRITICAL)
     * and pre-emptively unloads active Hexagon CDSP allocations at `THERMAL_STATUS_CRITICAL` (`>= 4`)
     * without cold-spawning `:engine` when idle.
     */
    fun onThermalStatusChanged(status: Int): HtpTeardownReceipt {
        val now = clockMs()
        val snap = npuLease.onThermalStatusChanged(status, nowMs = now)
        // Status-only update preserves any in-progress sustained-headroom streak and never bypasses
        // a sustained-headroom re-arm latch when OS status transitions between NONE/LIGHT/MODERATE.
        sustainedHeadroomGuard.recordThermalStatusOnly(thermalStatus = status, nowMs = now)
        if (!shouldPreemptUnloadForThermalStatus(status) && !snap.shouldPreemptUnload) {
            return HtpTeardownReceipt(
                executed = false,
                trigger = HtpTeardownTrigger.THERMAL_CRITICAL,
                steps = emptyList(),
                skippedReason = "thermal_below_critical_$status",
            )
        }
        return executeOrderedTeardown(HtpTeardownTrigger.THERMAL_CRITICAL, forceEvenIfIdle = false)
    }

    /**
     * Evaluates a sampled `PowerManager.getThermalHeadroom(30)` value alongside current OS thermal
     * status through [SustainedHeadroomGuard] (`>= 1.0f` sustained `>= 20 s` across `>= 3` readings).
     * Single transient HyperOS/OEM launch spikes are debounced without tearing down CDSP; sustained
     * critical headroom executes ordered CDSP teardown (`htp_iface_stop -> fastrpc_munmap -> rpcmem_free`).
     */
    fun onHeadroomSampled(
        headroom30s: Float?,
        thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
        cutoffHeadroom: Float = SustainedHeadroomGuard.DEFAULT_CUTOFF_HEADROOM,
    ): HtpTeardownReceipt {
        val now = clockMs()
        val snap = if (ThermalCoolingHysteresis.isKnownAndroidThermalStatus(thermalStatus)) {
            npuLease.onThermalStatusChanged(thermalStatus, nowMs = now)
        } else {
            npuLease.snapshot(nowMs = now)
        }
        val state = sustainedHeadroomGuard.recordSample(
            headroom30s = headroom30s,
            thermalStatus = thermalStatus,
            cutoffHeadroom = cutoffHeadroom,
            nowMs = now,
        )
        if (state.latchedByOsCritical || snap.shouldPreemptUnload) {
            return executeOrderedTeardown(HtpTeardownTrigger.THERMAL_CRITICAL, forceEvenIfIdle = false)
        }
        if (state.sustainedCritical) {
            return executeOrderedTeardown(HtpTeardownTrigger.THERMAL_SUSTAINED_HEADROOM, forceEvenIfIdle = false)
        }
        val skipReason = if (state.transientSpikeSuppressed) {
            "transient_headroom_spike_debounced"
        } else {
            "headroom_below_sustained_cutoff"
        }
        return HtpTeardownReceipt(
            executed = false,
            trigger = HtpTeardownTrigger.THERMAL_SUSTAINED_HEADROOM,
            steps = emptyList(),
            skippedReason = skipReason,
        )
    }

    /**
     * Thermal start-or-refuse preflight combining [SustainedHeadroomGuard] hysteresis with [npuLease].
     */
    fun canStartEngineForThermal(
        headroom30s: Float?,
        thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
        cutoffHeadroom: Float = SustainedHeadroomGuard.DEFAULT_CUTOFF_HEADROOM,
    ): ThermalStartGateDecision {
        val now = clockMs()
        val decision = sustainedHeadroomGuard.evaluateStartOrRefuse(
            headroom30s = headroom30s,
            thermalStatus = thermalStatus,
            cutoffHeadroom = cutoffHeadroom,
            nowMs = now,
        )
        if (!decision.allowed) return decision
        if (npuLease.snapshot(nowMs = now).shouldPreemptUnload) {
            return decision.copy(allowed = false, reason = "ndguard_thermal_critical_active")
        }
        return decision
    }

    fun sustainedHeadroomState(): SustainedHeadroomState = sustainedHeadroomGuard.snapshot()

    fun onExplicitStop(): HtpTeardownReceipt =
        executeOrderedTeardown(HtpTeardownTrigger.EXPLICIT_STOP, forceEvenIfIdle = true)

    fun destroy() = synchronized(lock) {
        cancelBackgroundTimerLocked()
    }

    private fun reconcileBackgroundTimerLocked(): Boolean {
        if (uiInForeground || inferenceBusy || keepEngineLoaded || allowHeadlessApiPersistence || !sessionActive || teardownCompletedForSession) {
            cancelBackgroundTimerLocked()
            return false
        }
        if (cancelIdleTimer != null) return true
        val gen = ++idleTimerGeneration
        val delayMs = backgroundIdleUnloadMs.coerceAtLeast(1L)
        cancelIdleTimer = scheduleDelay(delayMs) {
            onBackgroundIdleTimerFired(gen)
        }
        return true
    }

    private fun cancelBackgroundTimerLocked() {
        idleTimerGeneration++
        cancelIdleTimer?.invoke()
        cancelIdleTimer = null
    }

    private fun onBackgroundIdleTimerFired(expectedGen: Long) {
        val shouldFire = synchronized(lock) {
            if (expectedGen != idleTimerGeneration) return@synchronized false
            cancelIdleTimer = null
            !uiInForeground &&
                !inferenceBusy &&
                !keepEngineLoaded &&
                !allowHeadlessApiPersistence &&
                sessionActive &&
                !teardownCompletedForSession
        }
        if (shouldFire) {
            executeOrderedTeardown(HtpTeardownTrigger.BACKGROUND_IDLE_60S, forceEvenIfIdle = false)
        }
    }

    private fun executeOrderedTeardown(
        trigger: HtpTeardownTrigger,
        forceEvenIfIdle: Boolean,
    ): HtpTeardownReceipt {
        synchronized(lock) {
            cancelBackgroundTimerLocked()
            if (teardownCompletedForSession && !forceEvenIfIdle) {
                return HtpTeardownReceipt(
                    executed = false,
                    trigger = trigger,
                    steps = emptyList(),
                    skippedReason = "already_torn_down",
                )
            }
            if (!sessionActive && npuLease.isIdle() && !forceEvenIfIdle) {
                return HtpTeardownReceipt(
                    executed = false,
                    trigger = trigger,
                    steps = emptyList(),
                    skippedReason = "no_active_session",
                )
            }
            teardownCompletedForSession = true
            sessionActive = false
            lastTrigger = trigger
        }

        val steps = ArrayList<HtpTeardownStep>(4)
        npuLease.preemptAndRevoke(reason = "htp_guard_${trigger.wire}")
        steps += HtpTeardownStep.LEASE_REVOKED

        runCatching { hooks.onHtpIfaceStop(trigger) }
        steps += HtpTeardownStep.HTP_IFACE_STOP

        runCatching { hooks.onFastRpcMunmap(trigger) }
        steps += HtpTeardownStep.FASTRPC_MUNMAP

        runCatching { hooks.onRpcMemFree(trigger) }
        steps += HtpTeardownStep.RPCMEM_FREE

        val receipt = HtpTeardownReceipt(
            executed = true,
            trigger = trigger,
            steps = steps,
        )
        runCatching { onTeardownExecuted?.invoke(receipt) }
        return receipt
    }

    companion object {
        /** Default 60-second background idle CDSP unload timeout (`MobiInfer#766`). */
        const val DEFAULT_BACKGROUND_IDLE_UNLOAD_MS: Long = 60_000L

        /**
         * Returns `true` when Android OS thermal status reaches `THERMAL_STATUS_CRITICAL` (`4`),
         * `THERMAL_STATUS_EMERGENCY` (`5`), or `THERMAL_STATUS_SHUTDOWN` (`6`) on API 29+.
         */
        fun shouldPreemptUnloadForThermalStatus(thermalStatus: Int): Boolean =
            ThermalCoolingHysteresis.isKnownAndroidThermalStatus(thermalStatus) &&
                thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL
    }
}

/**
 * Zero-extra-permission Android background lifecycle guard service (`android:stopWithTask="false"`,
 * `android:exported="false"`) implementing clean-room `MobiInfer#766` CDSP resource hygiene:
 *
 * - **`onTaskRemoved()`:** Runs graceful `htp_iface_stop -> fastrpc_munmap -> rpcmem_free`
 *   before Android sends `SIGKILL` on swipe-away from Recents, preventing multi-GB kernel
 *   DMA-BUF leaks across Snapdragon Hexagon CDSP sessions.
 * - **60 s background idle unload:** Unloads idle CDSP allocations 60 seconds after the UI enters
 *   the background unless active generation or user-pinned persistence is running.
 * - **API 29+ `THERMAL_STATUS_CRITICAL` pre-emptive unload:** Immediately tears down CDSP/HTP
 *   allocations via `PowerManager.OnThermalStatusChangedListener` when critical thermal status fires.
 */
class HtpLifecycleGuardService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null

    private val controller by lazy {
        HtpLifecycleGuardController(
            hooks = object : HtpTeardownHooks {
                override fun onHtpIfaceStop(trigger: HtpTeardownTrigger) {
                    stopEngineBackgroundSafe(
                        context = applicationContext,
                        trigger = trigger,
                    )
                }

                override fun onFastRpcMunmap(trigger: HtpTeardownTrigger) {
                    runCatching { WaraqaOcrService.releaseHmxIfActive() }
                }

                override fun onRpcMemFree(trigger: HtpTeardownTrigger) {
                    runCatching { HarmonyEngineService.clearOrphanedSuspendState(applicationContext.cacheDir) }
                }
            },
            npuLease = NdGuardNpuLease.shared,
            scheduleDelay = { delayMs, action ->
                val job: Job = scope.launch {
                    delay(delayMs)
                    action()
                }
                val cancelFn: () -> Unit = { job.cancel() }
                cancelFn
            },
            onTeardownExecuted = { receipt ->
                if (receipt.trigger == HtpTeardownTrigger.BACKGROUND_IDLE_60S) {
                    stopSelf()
                }
            },
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isGuardServiceRunning = true
        activeController = controller
        registerThermalCriticalListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_UI_FOREGROUND -> {
                controller.onUiForeground()
                val sessionActive = intent.getBooleanExtra(EXTRA_SESSION_ACTIVE, false)
                if (sessionActive) {
                    controller.markSessionActive(
                        keepLoaded = intent.getBooleanExtra(EXTRA_KEEP_LOADED, false),
                        headlessApiPersistence = intent.getBooleanExtra(EXTRA_HEADLESS_API_PERSISTENCE, false),
                    )
                } else if (!controller.isSessionActive && NdGuardNpuLease.shared.isIdle()) {
                    stopSelf()
                }
            }
            ACTION_UI_BACKGROUND -> {
                val keepLoaded = intent.getBooleanExtra(EXTRA_KEEP_LOADED, false)
                val busy = intent.getBooleanExtra(EXTRA_INFERENCE_BUSY, false)
                val headless = intent.getBooleanExtra(EXTRA_HEADLESS_API_PERSISTENCE, false)
                val active = intent.getBooleanExtra(EXTRA_SESSION_ACTIVE, false)
                if (active) {
                    controller.markSessionActive(keepLoaded = keepLoaded, headlessApiPersistence = headless)
                } else if (!controller.isSessionActive && NdGuardNpuLease.shared.isIdle()) {
                    // Never stay startRequested=true in background while idle (eliminates API 31-36 idle leak & API 34 respawn).
                    stopSelf()
                    return START_NOT_STICKY
                }
                controller.onUiBackground(
                    inferenceBusy = busy,
                    keepLoaded = keepLoaded,
                    headlessApiPersistence = headless,
                )
            }
            ACTION_SESSION_ACTIVE -> {
                controller.markSessionActive(
                    keepLoaded = intent.getBooleanExtra(EXTRA_KEEP_LOADED, false),
                    headlessApiPersistence = intent.getBooleanExtra(EXTRA_HEADLESS_API_PERSISTENCE, false),
                )
            }
            ACTION_SESSION_STOPPED -> {
                controller.markSessionStopped()
                stopSelf()
            }
            ACTION_FORCE_TEARDOWN -> {
                controller.onExplicitStop()
                stopSelf()
            }
            else -> {
                if (!controller.isSessionActive && NdGuardNpuLease.shared.isIdle()) {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val receipt = controller.onTaskRemoved()
        if (receipt.skippedReason != "headless_api_persistence_enabled") {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isGuardServiceRunning = false
        if (activeController === controller) {
            activeController = null
        }
        unregisterThermalCriticalListener()
        controller.destroy()
        scope.cancel()
        super.onDestroy()
    }

    private fun registerThermalCriticalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            val receipt = controller.onThermalStatusChanged(status)
            if (receipt.executed) {
                stopSelf()
            }
        }
        thermalListener = listener
        runCatching {
            pm.addThermalStatusListener(listener)
            val initial = pm.currentThermalStatus
            if (HtpLifecycleGuardController.shouldPreemptUnloadForThermalStatus(initial)) {
                val receipt = controller.onThermalStatusChanged(initial)
                if (receipt.executed) stopSelf()
            }
        }
    }

    private fun unregisterThermalCriticalListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val listener = thermalListener ?: return
        runCatching { pm.removeThermalStatusListener(listener) }
        thermalListener = null
    }

    companion object {
        const val ACTION_UI_FOREGROUND = "com.harmony.qwen4.action.HTP_GUARD_UI_FOREGROUND"
        const val ACTION_UI_BACKGROUND = "com.harmony.qwen4.action.HTP_GUARD_UI_BACKGROUND"
        const val ACTION_SESSION_ACTIVE = "com.harmony.qwen4.action.HTP_GUARD_SESSION_ACTIVE"
        const val ACTION_SESSION_STOPPED = "com.harmony.qwen4.action.HTP_GUARD_SESSION_STOPPED"
        const val ACTION_FORCE_TEARDOWN = "com.harmony.qwen4.action.HTP_GUARD_FORCE_TEARDOWN"

        const val EXTRA_KEEP_LOADED = "extra_htp_keep_loaded"
        const val EXTRA_INFERENCE_BUSY = "extra_htp_inference_busy"
        const val EXTRA_HEADLESS_API_PERSISTENCE = "extra_htp_headless_api_persistence"
        const val EXTRA_SESSION_ACTIVE = "extra_htp_session_active"

        @Volatile
        internal var isGuardServiceRunning: Boolean = false

        @Volatile
        private var activeController: HtpLifecycleGuardController? = null

        @Volatile
        private var engineUnbindCallback: (() -> Unit)? = null

        fun registerEngineUnbindCallback(callback: (() -> Unit)?) {
            engineUnbindCallback = callback
        }

        internal fun isEngineProcessRunning(context: Context): Boolean = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            val targetProc = "${context.packageName}:engine"
            am.runningAppProcesses?.any { it.processName == targetProc } == true
        }.getOrDefault(false)

        /**
         * Pure-JVM testable `:engine` teardown dispatch strategy:
         * 1. Never cold-spawns `:engine` if the `:engine` process is not running.
         * 2. Uses background-safe `Context.stopService()` directly for `BACKGROUND_IDLE_60S`
         *    (immune to Android 12–16 `BackgroundServiceStartNotAllowedException`), invoking
         *    `HarmonyEngineService.onDestroy()` -> `cancelActiveImageHandoff()` + `safeStopServer()`.
         * 3. For `TASK_REMOVED` / `THERMAL_CRITICAL` / `EXPLICIT_STOP`, attempts graceful
         *    `startService()` intents and falls back immediately to `Context.stopService()` if the
         *    OS rejects background `startService()`.
         */
        internal fun dispatchEngineStop(
            trigger: HtpTeardownTrigger,
            isEngineRunningCheck: () -> Boolean,
            startServiceStopFn: () -> Unit,
            stopServiceFn: () -> Boolean,
            onBeforeStopService: () -> Unit = {},
        ): EngineStopDispatchMode {
            if (!isEngineRunningCheck()) {
                return EngineStopDispatchMode.SKIPPED_NOT_RUNNING
            }
            if (trigger == HtpTeardownTrigger.BACKGROUND_IDLE_60S) {
                runCatching { onBeforeStopService() }
                runCatching { stopServiceFn() }
                return EngineStopDispatchMode.STOP_SERVICE_DIRECT
            }
            val startOk = runCatching { startServiceStopFn() }.isSuccess
            if (startOk) {
                return EngineStopDispatchMode.START_SERVICE_STOP
            }
            runCatching { onBeforeStopService() }
            runCatching { stopServiceFn() }
            return EngineStopDispatchMode.STOP_SERVICE_FALLBACK
        }

        internal fun stopEngineBackgroundSafe(
            context: Context,
            trigger: HtpTeardownTrigger,
        ): EngineStopDispatchMode = dispatchEngineStop(
            trigger = trigger,
            isEngineRunningCheck = { isEngineProcessRunning(context) },
            startServiceStopFn = {
                context.startService(HarmonyEngineService.buildCancelImageGenerationIntent(context))
                context.startService(HarmonyEngineService.buildStopIntent(context))
            },
            stopServiceFn = {
                context.stopService(Intent(context, HarmonyEngineService::class.java))
            },
            onBeforeStopService = {
                engineUnbindCallback?.invoke()
            },
        )

        fun notifySessionState(
            context: Context,
            sessionActive: Boolean,
            keepLoaded: Boolean = false,
            headlessApiPersistence: Boolean = false,
        ) {
            if (!sessionActive) {
                activeController?.markSessionStopped()
                if (isGuardServiceRunning) {
                    runCatching { context.stopService(Intent(context, HtpLifecycleGuardService::class.java)) }
                }
                return
            }
            val live = activeController
            if (isGuardServiceRunning && live != null) {
                live.markSessionActive(keepLoaded = keepLoaded, headlessApiPersistence = headlessApiPersistence)
                return
            }
            runCatching {
                val intent = Intent(context, HtpLifecycleGuardService::class.java).apply {
                    action = ACTION_SESSION_ACTIVE
                    putExtra(EXTRA_SESSION_ACTIVE, true)
                    putExtra(EXTRA_KEEP_LOADED, keepLoaded)
                    putExtra(EXTRA_HEADLESS_API_PERSISTENCE, headlessApiPersistence)
                }
                context.startService(intent)
            }
        }

        fun notifyUiForeground(context: Context, sessionActive: Boolean = false) {
            if (!sessionActive) {
                if (isGuardServiceRunning && NdGuardNpuLease.shared.isIdle()) {
                    runCatching { context.stopService(Intent(context, HtpLifecycleGuardService::class.java)) }
                }
                return
            }
            val live = activeController
            if (isGuardServiceRunning && live != null) {
                live.onUiForeground()
                live.markSessionActive()
                return
            }
            runCatching {
                val intent = Intent(context, HtpLifecycleGuardService::class.java).apply {
                    action = ACTION_UI_FOREGROUND
                    putExtra(EXTRA_SESSION_ACTIVE, true)
                }
                context.startService(intent)
            }
        }

        fun notifyUiBackground(
            context: Context,
            sessionActive: Boolean,
            inferenceBusy: Boolean,
            keepLoaded: Boolean,
            headlessApiPersistence: Boolean,
        ) {
            if (!sessionActive) {
                if (isGuardServiceRunning && NdGuardNpuLease.shared.isIdle()) {
                    runCatching { context.stopService(Intent(context, HtpLifecycleGuardService::class.java)) }
                }
                return
            }
            // Dispatch directly to the in-process guard controller when already running so onStop()
            // during Recents navigation never queues a new startService() on API 31–36.
            val live = activeController
            if (isGuardServiceRunning && live != null) {
                live.markSessionActive(keepLoaded = keepLoaded, headlessApiPersistence = headlessApiPersistence)
                live.onUiBackground(
                    inferenceBusy = inferenceBusy,
                    keepLoaded = keepLoaded,
                    headlessApiPersistence = headlessApiPersistence,
                )
                return
            }
            runCatching {
                val intent = Intent(context, HtpLifecycleGuardService::class.java).apply {
                    action = ACTION_UI_BACKGROUND
                    putExtra(EXTRA_SESSION_ACTIVE, true)
                    putExtra(EXTRA_INFERENCE_BUSY, inferenceBusy)
                    putExtra(EXTRA_KEEP_LOADED, keepLoaded)
                    putExtra(EXTRA_HEADLESS_API_PERSISTENCE, headlessApiPersistence)
                }
                context.startService(intent)
            }
        }

        /**
         * Background-safe in-process runtime state update (`#223 item 4`): updates
         * [HtpLifecycleGuardController.updateRuntimeState] directly when the guard service is live
         * (zero background `startService()` calls) so finishing generation or image handoff while
         * backgrounded immediately arms the 60 s idle HTP unload timer.
         */
        fun notifyRuntimeState(
            @Suppress("UNUSED_PARAMETER") context: Context,
            inferenceBusy: Boolean,
            keepLoaded: Boolean,
            headlessApiPersistence: Boolean,
        ): Boolean {
            val live = activeController ?: return false
            if (!isGuardServiceRunning) return false
            return live.updateRuntimeState(
                inferenceBusy = inferenceBusy,
                keepLoaded = keepLoaded,
                headlessApiPersistence = headlessApiPersistence,
            )
        }
    }
}
