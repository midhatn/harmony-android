// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.harmony.qwen4.MainActivity
import com.harmony.qwen4.R
import com.harmony.qwen4.engine.BackgroundFreezeAssessment
import com.harmony.qwen4.engine.BackgroundFreezeDetector
import com.harmony.qwen4.engine.BoundedWakeLockGracePolicy
import com.harmony.qwen4.engine.ServiceGenerationFence
import com.harmony.qwen4.engine.TeardownWakeLockGraceGuard
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure JVM-testable lifecycle coordinator for [HarmonyStreamKeepAliveService] (`[P1-5]` / Round-2 `[P1-1]`).
 *
 * Guarantees the Android 12–16 `ActiveServices` `fgRequired` contract under every race:
 * 1. Never invokes `stopService()` while `startForegroundService()` is queued (`startDispatched && !foregroundPromoted`)
 *    — preventing fatal `RemoteServiceException$ForegroundServiceDidNotStartInTimeException` on fast-fail / fast-abort / `onCleared()`.
 * 2. Rolls back `startDispatched` when `startForegroundService()` throws (e.g. `ForegroundServiceStartNotAllowedException`
 *    while backgrounded), allowing an overlapping stream after returning to foreground to start keep-alive cleanly.
 * 3. Inside `onStartCommand()`, always promotes foreground FIRST, then immediately tears down if `activeRefCount == 0`.
 * 4. Inside `onDestroy()`, resets state and re-dispatches start if a new stream acquired keep-alive mid-teardown.
 */
class KeepAliveLifecycleCoordinator {
    private val lock = Any()
    private val generationFence = ServiceGenerationFence()
    private var activeRefCount: Int = 0
    private var startDispatched: Boolean = false
    private var foregroundPromoted: Boolean = false

    val currentRefCount: Int
        get() = synchronized(lock) { activeRefCount }

    val isStartDispatched: Boolean
        get() = synchronized(lock) { startDispatched }

    val isForegroundPromoted: Boolean
        get() = synchronized(lock) { foregroundPromoted }

    val currentGenerationId: Long
        get() = generationFence.currentGeneration()

    /**
     * Increments the active-stream reference count and dispatches `startForegroundService()`
     * when neither already dispatched nor already promoted. Rolls back `startDispatched` if
     * [dispatchStart] throws or returns `false`.
     */
    fun acquire(dispatchStart: () -> Boolean): Boolean {
        val shouldDispatch = synchronized(lock) {
            val wasIdle = activeRefCount == 0
            activeRefCount++
            if (wasIdle) {
                generationFence.nextGeneration()
            }
            if (!startDispatched && !foregroundPromoted) {
                startDispatched = true
                true
            } else {
                false
            }
        }
        if (!shouldDispatch) return true
        val ok = runCatching { dispatchStart() }.getOrDefault(false)
        if (!ok) {
            synchronized(lock) {
                if (!foregroundPromoted) {
                    startDispatched = false
                }
            }
        }
        return ok
    }

    /**
     * Decrements the active-stream reference count. Invokes [dispatchStop] ONLY when refcount
     * reaches `0`, the service has ALREADY called `startForeground()` (`foregroundPromoted == true`),
     * and no newer `startForegroundService()` is unpromoted (`!startDispatched`).
     * Otherwise teardown is safely deferred to [onServiceStartCommand].
     */
    fun release(dispatchStop: () -> Unit) {
        val shouldStopNow = synchronized(lock) {
            if (activeRefCount > 0) activeRefCount--
            if (activeRefCount == 0 && foregroundPromoted && !startDispatched) {
                foregroundPromoted = false
                true
            } else {
                false
            }
        }
        if (shouldStopNow) {
            runCatching { dispatchStop() }
        }
    }

    /**
     * Clears all outstanding stream references (e.g. from `ViewModel.onCleared()`). Still obeys
     * Android 12–16's `fgRequired` invariant: never invokes [dispatchStop] before `startForeground()` runs.
     */
    fun releaseAll(dispatchStop: () -> Unit) {
        val shouldStopNow = synchronized(lock) {
            activeRefCount = 0
            if (foregroundPromoted && !startDispatched) {
                foregroundPromoted = false
                true
            } else {
                false
            }
        }
        if (shouldStopNow) {
            runCatching { dispatchStop() }
        }
    }

    /**
     * Generation-fenced variant of [release] (`#200`): atomically captures the active generation
     * under [lock] and dispatches a generation-tagged `ACTION_STOP` instead of unfenced
     * `stopService()`, preventing a concurrent `acquire()` + `startForegroundService()` from
     * being killed before `startForeground()` runs.
     */
    fun releaseFenced(dispatchStopForGeneration: (expectedGeneration: Long) -> Unit) {
        val stopGen: Long? = synchronized(lock) {
            if (activeRefCount > 0) activeRefCount--
            if (activeRefCount == 0 && foregroundPromoted && !startDispatched) {
                generationFence.currentGeneration()
            } else {
                null
            }
        }
        if (stopGen != null) {
            runCatching { dispatchStopForGeneration(stopGen) }
        }
    }

    /**
     * Generation-fenced variant of [releaseAll] (`#200`).
     */
    fun releaseAllFenced(dispatchStopForGeneration: (expectedGeneration: Long) -> Unit) {
        val stopGen: Long? = synchronized(lock) {
            activeRefCount = 0
            if (foregroundPromoted && !startDispatched) {
                generationFence.currentGeneration()
            } else {
                null
            }
        }
        if (stopGen != null) {
            runCatching { dispatchStopForGeneration(stopGen) }
        }
    }

    /**
     * Handles `Service.onStartCommand()`: promotes foreground FIRST when needed to satisfy AMS
     * `fgRequired`, then atomically evaluates generation-fence + `activeRefCount` under [lock]
     * before invoking [stopAndRemoveSelf]. A stale `ACTION_STOP` whose [expectedGeneration]
     * belongs to an older generation is ignored so it NEVER kills a newly started active stream.
     * Returns `true` iff the service stays active.
     */
    fun onServiceStartCommand(
        forceStopAction: Boolean,
        expectedGeneration: Long = ServiceGenerationFence.UNFENCED_GENERATION,
        promoteForeground: () -> Boolean,
        stopAndRemoveSelf: () -> Unit,
    ): Boolean {
        val needsPromote = synchronized(lock) {
            startDispatched || !foregroundPromoted
        }
        val promotedOk = if (needsPromote) {
            runCatching { promoteForeground() }.getOrDefault(false)
        } else {
            true
        }
        val shouldTearDown = synchronized(lock) {
            val effectiveForceStop = forceStopAction && generationFence.shouldHonorStop(expectedGeneration)
            if (promotedOk && !effectiveForceStop && activeRefCount > 0) {
                foregroundPromoted = true
                startDispatched = false
                false
            } else {
                if (effectiveForceStop || !promotedOk) {
                    activeRefCount = 0
                }
                startDispatched = false
                foregroundPromoted = false
                true
            }
        }
        if (shouldTearDown) {
            runCatching { stopAndRemoveSelf() }
            return false
        }
        return true
    }

    /**
     * Handles `Service.onDestroy()`: resets promoted state and re-dispatches start if an active
     * stream still requires keep-alive and no newer `startForegroundService()` is already queued.
     */
    fun onServiceDestroyed(dispatchStartIfDesired: () -> Boolean) {
        val shouldRestart = synchronized(lock) {
            foregroundPromoted = false
            if (activeRefCount > 0 && !startDispatched) {
                startDispatched = true
                true
            } else {
                false
            }
        }
        if (shouldRestart) {
            val ok = runCatching { dispatchStartIfDesired() }.getOrDefault(false)
            if (!ok) {
                synchronized(lock) {
                    if (!foregroundPromoted) {
                        startDispatched = false
                    }
                }
            }
        }
    }

    internal fun resetForTest() {
        synchronized(lock) {
            activeRefCount = 0
            startDispatched = false
            foregroundPromoted = false
        }
    }
}

/**
 * Lightweight `:app`-process `specialUse` Foreground Service active ONLY during an in-flight
 * SSE generation stream (`[P1-5]`).
 *
 * Keeps the `:app` UI process at `PERCEPTIBLE_APP_ADJ` (`oom_score_adj = 200`) instead of
 * dropping immediately to `PREVIOUS_APP_ADJ` (`700`) when the user switches apps or locks the
 * screen mid-stream (both Local NPU and Custom HTTPS modes). Uses `FOREGROUND_SERVICE_DEFERRED`
 * on API 31+ so fast `< 10 s` foreground replies cause zero notification flicker, holds a
 * bounded `5 min` partial wake lock only while streaming, and tears down cleanly the instant
 * generation finishes or aborts. Zero additional Play permissions (`PLAY_PERMS = 12`).
 */
/**
 * Pure JVM-testable bounded wake-lock renewal controller for [HarmonyStreamKeepAliveService] (#330).
 *
 * Ensures streams exceeding the bounded 5-minute `WAKELOCK_TIMEOUT_MS` window (e.g. deep research
 * or multi-step agent loops) periodically renew the partial wake lock with a bounded timeout both
 * on emitted stream pieces and on periodic timer ticks, without ever calling unbounded `acquire()`
 * or hammering PowerManager on every token.
 */
internal class StreamWakeLockRenewer(
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    val timeoutMs: Long = HarmonyStreamKeepAliveService.WAKELOCK_TIMEOUT_MS,
    val renewIntervalMs: Long = HarmonyStreamKeepAliveService.WAKELOCK_RENEW_INTERVAL_MS,
) {
    private val lock = Any()
    private var lastAcquireElapsedMs: Long = Long.MIN_VALUE

    fun renewIfNeeded(
        activeRefCount: Int,
        isHeld: Boolean,
        force: Boolean = false,
        acquireBounded: (timeoutMs: Long) -> Unit,
    ): Boolean = synchronized(lock) {
        if (activeRefCount <= 0) return@synchronized false
        val nowMs = clockMs()
        if (!shouldRenew(
                isHeld = isHeld,
                activeRefCount = activeRefCount,
                nowElapsedMs = nowMs,
                lastAcquireElapsedMs = lastAcquireElapsedMs,
                force = force,
                renewIntervalMs = renewIntervalMs,
            )
        ) {
            return@synchronized false
        }
        acquireBounded(timeoutMs.coerceAtLeast(1L))
        lastAcquireElapsedMs = nowMs
        true
    }

    fun reset() = synchronized(lock) {
        lastAcquireElapsedMs = Long.MIN_VALUE
    }

    companion object {
        fun shouldRenew(
            isHeld: Boolean,
            activeRefCount: Int,
            nowElapsedMs: Long,
            lastAcquireElapsedMs: Long,
            force: Boolean = false,
            renewIntervalMs: Long = HarmonyStreamKeepAliveService.WAKELOCK_RENEW_INTERVAL_MS,
        ): Boolean {
            if (activeRefCount <= 0) return false
            if (force || !isHeld || lastAcquireElapsedMs == Long.MIN_VALUE) return true
            if (nowElapsedMs < lastAcquireElapsedMs) return true
            return (nowElapsedMs - lastAcquireElapsedMs) >= renewIntervalMs.coerceAtLeast(1L)
        }
    }
}

class HarmonyStreamKeepAliveService : Service() {

    private val wakeLockLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var teardownGraceWakeLock: PowerManager.WakeLock? = null
    private val wakeLockRenewer = StreamWakeLockRenewer()
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private var wakeLockRenewScheduled: Boolean = false

    private val wakeLockRenewRunnable = object : Runnable {
        override fun run() {
            val keepScheduling = synchronized(wakeLockLock) {
                wakeLockRenewScheduled = false
                activeServiceRef.get() === this@HarmonyStreamKeepAliveService &&
                    lifecycleCoordinator.currentRefCount > 0
            }
            if (!keepScheduling) return
            renewBoundedWakeLockIfDue(force = false)
            scheduleNextWakeLockRenewal()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val isStopAction = intent?.action == ACTION_STOP
        val expectedGen = intent?.getLongExtra(
            EXTRA_EXPECTED_GENERATION,
            ServiceGenerationFence.UNFENCED_GENERATION,
        ) ?: ServiceGenerationFence.UNFENCED_GENERATION
        val title = intent?.getStringExtra(EXTRA_CONVERSATION_TITLE) ?: lastConversationTitle
        val isArabic = intent?.getBooleanExtra(EXTRA_IS_ARABIC, lastIsArabic) ?: lastIsArabic
        ensureChannel(isArabic)
        val stayedActive = lifecycleCoordinator.onServiceStartCommand(
            forceStopAction = isStopAction,
            expectedGeneration = expectedGen,
            promoteForeground = {
                val notif = buildStreamingNotification(this, title, isArabic)
                val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                } else {
                    0
                }
                ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
                true
            },
            stopAndRemoveSelf = {
                teardownGraceGuard.runWithBoundedGrace(
                    acquireBounded = { timeoutMs -> acquireTeardownGraceWakeLock(timeoutMs) },
                    release = { releaseTeardownGraceWakeLock() },
                ) {
                    unregisterActiveWakeLockHooks()
                    releaseWakeLock()
                    runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                    stopSelfResult(startId)
                }
            },
        )
        if (stayedActive) {
            activeServiceRef.set(this)
            activeWakeLockRenewHook.set { force -> renewBoundedWakeLockIfDue(force = force) }
            acquireBoundedWakeLock()
            scheduleNextWakeLockRenewal()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        unregisterActiveWakeLockHooks()
        releaseWakeLock()
        releaseTeardownGraceWakeLock()
        val appCtx = applicationContext
        lifecycleCoordinator.onServiceDestroyed {
            ContextCompat.startForegroundService(
                appCtx,
                buildStartIntent(
                    appCtx,
                    lastConversationTitle,
                    lastIsArabic,
                    lifecycleCoordinator.currentGenerationId,
                ),
            )
            true
        }
        super.onDestroy()
    }

    private fun unregisterActiveWakeLockHooks() {
        if (activeServiceRef.compareAndSet(this, null)) {
            activeWakeLockRenewHook.set(null)
        }
        cancelScheduledWakeLockRenewal()
    }

    private fun scheduleNextWakeLockRenewal() {
        synchronized(wakeLockLock) {
            if (activeServiceRef.get() !== this || lifecycleCoordinator.currentRefCount <= 0) return
            if (wakeLockRenewScheduled) {
                runCatching { mainHandler.removeCallbacks(wakeLockRenewRunnable) }
            }
            wakeLockRenewScheduled = runCatching {
                mainHandler.postDelayed(wakeLockRenewRunnable, WAKELOCK_RENEW_INTERVAL_MS)
            }.getOrDefault(false)
        }
    }

    private fun cancelScheduledWakeLockRenewal() {
        synchronized(wakeLockLock) {
            if (wakeLockRenewScheduled) {
                wakeLockRenewScheduled = false
                runCatching { mainHandler.removeCallbacks(wakeLockRenewRunnable) }
            }
        }
    }

    private fun acquireBoundedWakeLock() {
        renewBoundedWakeLockIfDue(force = true)
    }

    private fun renewBoundedWakeLockIfDue(force: Boolean) {
        synchronized(wakeLockLock) {
            if (activeServiceRef.get() !== this || lifecycleCoordinator.currentRefCount <= 0) return
            runCatching {
                val wl = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HarmonyQwen4::ActiveStreamKeepAlive")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { wakeLock = it }
                if (wl != null) {
                    wakeLockRenewer.renewIfNeeded(
                        activeRefCount = lifecycleCoordinator.currentRefCount,
                        isHeld = wl.isHeld,
                        force = force,
                    ) { boundedMs ->
                        wl.acquire(boundedMs)
                    }
                }
            }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockLock) {
            wakeLockRenewer.reset()
            runCatching {
                if (wakeLock?.isHeld == true) {
                    wakeLock?.release()
                }
            }
        }
    }

    private fun acquireTeardownGraceWakeLock(timeoutMs: Long) {
        val boundedMs = timeoutMs.coerceIn(1L, TEARDOWN_WAKELOCK_GRACE_MS)
        runCatching {
            val wl = teardownGraceWakeLock ?: (getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HarmonyQwen4::StreamTeardownGrace")
                ?.apply { setReferenceCounted(false) }
                ?.also { teardownGraceWakeLock = it }
            wl?.acquire(boundedMs)
        }
    }

    private fun releaseTeardownGraceWakeLock() {
        runCatching {
            if (teardownGraceWakeLock?.isHeld == true) {
                teardownGraceWakeLock?.release()
            }
        }
    }

    private fun ensureChannel(isArabic: Boolean = java.util.Locale.getDefault().language.equals("ar", ignoreCase = true)) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val (name, desc) = channelCopyForLocale(isArabic)
        val ch = NotificationChannel(
            CHANNEL_ID,
            name,
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = desc
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        nm.createNotificationChannel(ch)
    }

    companion object {
        internal fun channelCopyForLocale(isArabic: Boolean): Pair<String, String> = if (isArabic) {
            "بث الذكاء الاصطناعي النشط" to
                "يحافظ على استمرار بث رد الذكاء الاصطناعي المحلي بموثوقية عند تبديل التطبيقات أو قفل الشاشة."
        } else {
            "Active AI Streaming" to
                "Keeps an in-flight AI reply streaming reliably if you switch apps or lock the screen."
        }
        const val CHANNEL_ID = "harmony_active_stream_fgs"
        const val NOTIF_ID = 4109
        const val WAKELOCK_TIMEOUT_MS = 5L * 60L * 1000L
        const val WAKELOCK_RENEW_INTERVAL_MS = 2L * 60L * 1000L
        const val TEARDOWN_WAKELOCK_GRACE_MS = BoundedWakeLockGracePolicy.TEARDOWN_GRACE_MS

        const val ACTION_START = "com.harmony.qwen4.action.START_STREAM_KEEPALIVE"
        const val ACTION_STOP = "com.harmony.qwen4.action.STOP_STREAM_KEEPALIVE"
        const val EXTRA_CONVERSATION_TITLE = "extra_conv_title"
        const val EXTRA_IS_ARABIC = "extra_is_arabic"
        const val EXTRA_SERVICE_GENERATION = "extra_service_generation"
        const val EXTRA_EXPECTED_GENERATION = "extra_expected_generation"

        internal val lifecycleCoordinator = KeepAliveLifecycleCoordinator()
        internal val teardownGraceGuard = TeardownWakeLockGraceGuard(TEARDOWN_WAKELOCK_GRACE_MS)
        internal val backgroundFreezeDetector = BackgroundFreezeDetector()
        private val activeServiceRef = AtomicReference<HarmonyStreamKeepAliveService?>(null)
        internal val activeWakeLockRenewHook = AtomicReference<((force: Boolean) -> Unit)?>(null)

        @Volatile
        private var lastConversationTitle: String = ""

        @Volatile
        private var lastIsArabic: Boolean = false

        /**
         * Records an emitted stream token/chunk so [backgroundFreezeDetector] distinguishes healthy
         * background progress from silent OEM pauses, and renews the bounded partial wake lock when
         * active streams exceed [WAKELOCK_RENEW_INTERVAL_MS] (#330).
         */
        fun recordStreamPiece(pieceCount: Long = 1L) {
            backgroundFreezeDetector.onStreamPiece(pieceCount)
            if (lifecycleCoordinator.currentRefCount > 0) {
                activeWakeLockRenewHook.get()?.invoke(false)
            }
        }

        /** Marks the UI as backgrounded for silent OEM background-freeze tracking (`[B4]`). */
        fun onUiBackgrounded() {
            backgroundFreezeDetector.onUiBackgrounded()
        }

        /**
         * Evaluates whether an active generation stream appears silently frozen by OEM battery
         * management (`awayMs >= 20 s && piecesWhileAway <= 2 && streamStillRunning`) on foreground resume.
         */
        fun onUiForegrounded(isArabic: Boolean = lastIsArabic): BackgroundFreezeAssessment =
            backgroundFreezeDetector.onUiForegrounded(isArabic = isArabic)

        /**
         * Play-compliant zero-extra-permission Intent opening Android's standard App Info settings
         * screen (`Settings.ACTION_APPLICATION_DETAILS_SETTINGS`) with zero battery-exemption permissions.
         */
        fun buildAppBatterySettingsIntent(context: Context): Intent =
            BackgroundFreezeDetector.buildAppBatterySettingsIntent(context)

        /**
         * Executes a suspending stream teardown / SQLite checkpoint flush under a strictly bounded
         * `6 s` (`acquire(6_000L)`) partial wake lock that is ALWAYS released in `finally` — never
         * unbounded — so partial/final responses commit cleanly to SQLite before deep sleep.
         */
        suspend fun <T> withTeardownWakeLockGrace(
            context: Context,
            block: suspend () -> T,
        ): T {
            val wl = runCatching {
                (context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HarmonyQwen4::CheckpointFlushGrace")
                    ?.apply { setReferenceCounted(false) }
            }.getOrNull()
            return teardownGraceGuard.runWithBoundedGraceSuspend(
                acquireBounded = { timeoutMs -> wl?.acquire(timeoutMs) },
                release = {
                    if (wl?.isHeld == true) {
                        wl.release()
                    }
                },
                block = block,
            )
        }

        fun acquire(context: Context, conversationTitle: String, isArabic: Boolean): Boolean {
            lastConversationTitle = conversationTitle
            lastIsArabic = isArabic
            backgroundFreezeDetector.onStreamStarted()
            val appCtx = context.applicationContext
            val ok = lifecycleCoordinator.acquire {
                ContextCompat.startForegroundService(
                    appCtx,
                    buildStartIntent(
                        appCtx,
                        conversationTitle,
                        isArabic,
                        lifecycleCoordinator.currentGenerationId,
                    ),
                )
                true
            }
            // Refresh the bounded 5-min window when an overlapping stream joins an already-promoted FGS (#330).
            if (ok && lifecycleCoordinator.isForegroundPromoted) {
                activeWakeLockRenewHook.get()?.invoke(true)
            }
            return ok
        }

        fun release(context: Context) {
            val appCtx = context.applicationContext
            lifecycleCoordinator.releaseFenced { stopGen ->
                backgroundFreezeDetector.onStreamEnded()
                appCtx.startService(buildStopIntent(appCtx, expectedGeneration = stopGen))
            }
            if (lifecycleCoordinator.currentRefCount == 0) {
                backgroundFreezeDetector.onStreamEnded()
            }
        }

        fun releaseAll(context: Context) {
            backgroundFreezeDetector.onStreamEnded()
            val appCtx = context.applicationContext
            lifecycleCoordinator.releaseAllFenced { stopGen ->
                appCtx.startService(buildStopIntent(appCtx, expectedGeneration = stopGen))
            }
        }

        fun buildStartIntent(
            context: Context,
            conversationTitle: String,
            isArabic: Boolean,
            serviceGenerationId: Long = lifecycleCoordinator.currentGenerationId,
        ): Intent = Intent(context, HarmonyStreamKeepAliveService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_CONVERSATION_TITLE, conversationTitle)
            putExtra(EXTRA_IS_ARABIC, isArabic)
            if (serviceGenerationId > ServiceGenerationFence.UNFENCED_GENERATION) {
                putExtra(EXTRA_SERVICE_GENERATION, serviceGenerationId)
            }
        }

        fun buildStopIntent(
            context: Context,
            expectedGeneration: Long = ServiceGenerationFence.UNFENCED_GENERATION,
        ): Intent = Intent(context, HarmonyStreamKeepAliveService::class.java).apply {
            action = ACTION_STOP
            if (expectedGeneration > ServiceGenerationFence.UNFENCED_GENERATION) {
                putExtra(EXTRA_EXPECTED_GENERATION, expectedGeneration)
            }
        }

        fun buildStreamingNotification(
            context: Context,
            conversationTitle: String,
            isArabic: Boolean,
        ): Notification {
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context,
                NOTIF_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val locked = HarmonyNotificationPrivacy.isKeyguardLocked(context)
            val copy = HarmonyNotificationPrivacy.redactStreamKeepAliveForLockScreen(
                conversationTitle = conversationTitle,
                isKeyguardLocked = locked,
                isArabic = isArabic,
            )
            val publicVersion = HarmonyNotificationPrivacy.buildRedactedCompatPublicVersion(
                context = context,
                channelId = CHANNEL_ID,
                smallIconRes = R.drawable.ic_tile_harmony,
                title = if (isArabic) HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_AR else HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_EN,
                text = if (isArabic) HarmonyNotificationPrivacy.PUBLIC_STREAM_TEXT_AR else HarmonyNotificationPrivacy.PUBLIC_STREAM_TEXT_EN,
                ongoing = true,
                category = NotificationCompat.CATEGORY_PROGRESS,
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_harmony)
                .setContentTitle(copy.title)
                .setContentText(copy.body)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
                .setContentIntent(openPi)
                .build()
        }
    }
}
