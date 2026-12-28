// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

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
 * Trigger that initiated graceful Hexagon CDSP / HTP DMA-BUF teardown (`MobiInfer#766`).
 */
enum class HtpTeardownTrigger(val wire: String) {
    /** User swiped Harmony away from Recents (`Service.onTaskRemoved()` before kernel `SIGKILL`). */
    TASK_REMOVED("task_removed"),

    /** App stayed backgrounded & idle for >= 60 s without active inference or keep-loaded pin. */
    BACKGROUND_IDLE_60S("background_idle_60s"),

    /** Android API 29+ `PowerManager.THERMAL_STATUS_CRITICAL` (or EMERGENCY/SHUTDOWN). */
    THERMAL_CRITICAL("thermal_critical"),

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
     * Always executes ordered CDSP teardown before Android sends `SIGKILL` unless explicit
     * headless Local API persistence was opted into by the user.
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
        return executeOrderedTeardown(HtpTeardownTrigger.TASK_REMOVED, forceEvenIfIdle = true)
    }

    /**
     * Handles API 29+ `PowerManager.OnThermalStatusChangedListener` callbacks.
     * Pre-emptively unloads Hexagon CDSP at `THERMAL_STATUS_CRITICAL` (`>= 4`).
     */
    fun onThermalStatusChanged(status: Int): HtpTeardownReceipt {
        val snap = npuLease.onThermalStatusChanged(status, nowMs = clockMs())
        if (!shouldPreemptUnloadForThermalStatus(status) && !snap.shouldPreemptUnload) {
            return HtpTeardownReceipt(
                executed = false,
                trigger = HtpTeardownTrigger.THERMAL_CRITICAL,
                steps = emptyList(),
                skippedReason = "thermal_below_critical_$status",
            )
        }
        return executeOrderedTeardown(HtpTeardownTrigger.THERMAL_CRITICAL, forceEvenIfIdle = true)
    }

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

        return HtpTeardownReceipt(
            executed = true,
            trigger = trigger,
            steps = steps,
        )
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
                    runCatching {
                        startService(HarmonyEngineService.buildCancelImageGenerationIntent(applicationContext))
                    }
                    runCatching {
                        startService(HarmonyEngineService.buildStopIntent(applicationContext))
                    }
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
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        registerThermalCriticalListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_UI_FOREGROUND -> {
                controller.onUiForeground()
                if (intent.getBooleanExtra(EXTRA_SESSION_ACTIVE, false)) {
                    controller.markSessionActive(
                        keepLoaded = intent.getBooleanExtra(EXTRA_KEEP_LOADED, false),
                        headlessApiPersistence = intent.getBooleanExtra(EXTRA_HEADLESS_API_PERSISTENCE, false),
                    )
                }
            }
            ACTION_UI_BACKGROUND -> {
                val keepLoaded = intent.getBooleanExtra(EXTRA_KEEP_LOADED, false)
                val busy = intent.getBooleanExtra(EXTRA_INFERENCE_BUSY, false)
                val headless = intent.getBooleanExtra(EXTRA_HEADLESS_API_PERSISTENCE, false)
                val active = intent.getBooleanExtra(EXTRA_SESSION_ACTIVE, false)
                if (active) {
                    controller.markSessionActive(keepLoaded = keepLoaded, headlessApiPersistence = headless)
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
            ACTION_FORCE_TEARDOWN -> {
                controller.onExplicitStop()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val receipt = controller.onTaskRemoved()
        if (receipt.executed) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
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
        const val ACTION_FORCE_TEARDOWN = "com.harmony.qwen4.action.HTP_GUARD_FORCE_TEARDOWN"

        const val EXTRA_KEEP_LOADED = "extra_htp_keep_loaded"
        const val EXTRA_INFERENCE_BUSY = "extra_htp_inference_busy"
        const val EXTRA_HEADLESS_API_PERSISTENCE = "extra_htp_headless_api_persistence"
        const val EXTRA_SESSION_ACTIVE = "extra_htp_session_active"

        fun notifyUiForeground(context: Context, sessionActive: Boolean = false) {
            runCatching {
                val intent = Intent(context, HtpLifecycleGuardService::class.java).apply {
                    action = ACTION_UI_FOREGROUND
                    putExtra(EXTRA_SESSION_ACTIVE, sessionActive)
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
            runCatching {
                val intent = Intent(context, HtpLifecycleGuardService::class.java).apply {
                    action = ACTION_UI_BACKGROUND
                    putExtra(EXTRA_SESSION_ACTIVE, sessionActive)
                    putExtra(EXTRA_INFERENCE_BUSY, inferenceBusy)
                    putExtra(EXTRA_KEEP_LOADED, keepLoaded)
                    putExtra(EXTRA_HEADLESS_API_PERSISTENCE, headlessApiPersistence)
                }
                context.startService(intent)
            }
        }
    }
}
