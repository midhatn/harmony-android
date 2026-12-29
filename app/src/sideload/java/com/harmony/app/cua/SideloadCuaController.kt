// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.provider.Settings
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Sideload-only OS-Wide CUA execution backends (NEVER compiled into the Google Play flavor).
 */
enum class SideloadCuaBackend(
    val wire: String,
    val labelEn: String,
    val labelAr: String,
) {
    ADB_TLS("adb_tls", "Wireless Debugging (ADB-TLS)", "التصحيح اللاسلكي (ADB-TLS)"),
    SHIZUKU("shizuku", "Shizuku Bridge", "جسر Shizuku"),
    VIRTUAL_DISPLAY_MIRROR("virtual_display_mirror", "Virtual Display Mirror", "شاشة افتراضية معزولة"),
}

enum class PearlCursorPhase(val wire: String) {
    HIDDEN("hidden"),
    IDLE_READY("idle_ready"),
    ACTING("acting"),
    PAUSED_USER_TAKEOVER("paused_user_takeover"),
    ABORTED("aborted"),
}

@Immutable
data class PearlCursorOverlayState(
    val visible: Boolean = false,
    val phase: PearlCursorPhase = PearlCursorPhase.HIDDEN,
    val normX: Int = 500,
    val normY: Int = 500,
    val statusLabelEn: String = "",
    val statusLabelAr: String = "",
    val activeBackend: SideloadCuaBackend = SideloadCuaBackend.ADB_TLS,
)

@Immutable
data class SideloadCuaAuditEntry(
    val timestampMs: Long,
    val backend: SideloadCuaBackend,
    val actionSummary: String,
    val outcome: String,
)

@Immutable
data class SideloadCuaUiState(
    val supported: Boolean = true,
    val developerOptionsEnabled: Boolean = false,
    val enabledByUser: Boolean = false,
    val userConsentGranted: Boolean = false,
    val selectedBackend: SideloadCuaBackend = SideloadCuaBackend.ADB_TLS,
    val pipOverlayActive: Boolean = false,
    val pearlCursor: PearlCursorOverlayState = PearlCursorOverlayState(),
    val lastKillSwitchReason: String = "",
    val recentAuditLog: List<SideloadCuaAuditEntry> = emptyList(),
)

/**
 * Pluggable sideload backend execution driver (`ADB_TLS` / `SHIZUKU` / `VIRTUAL_DISPLAY_MIRROR`).
 */
interface SideloadCuaExecutionDriver {
    val backend: SideloadCuaBackend
    fun isBackendReady(): Boolean
    fun dispatchAction(actionSummary: String, normX: Int, normY: Int): Boolean
    fun cancelImmediate()
}

/**
 * Isolated `VirtualDisplay` mirror lifecycle helper for sideload OS-Wide CUA (strictly
 * `VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY`, zero `MediaProjection`, zero `AccessibilityService`).
 */
class SideloadVirtualDisplayHost {
    @Volatile
    private var virtualDisplay: VirtualDisplay? = null

    val isActive: Boolean
        get() = virtualDisplay != null

    fun createMirrorDisplay(
        context: Context,
        name: String = "harmony_cua_mirror",
        widthPx: Int = 720,
        heightPx: Int = 1280,
        densityDpi: Int = 320,
        surface: Surface? = null,
    ): Boolean {
        release()
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return false
        val safeW = widthPx.coerceIn(320, 2160)
        val safeH = heightPx.coerceIn(480, 3840)
        val safeDpi = densityDpi.coerceIn(120, 640)
        virtualDisplay = runCatching {
            dm.createVirtualDisplay(
                name,
                safeW,
                safeH,
                safeDpi,
                surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            )
        }.getOrNull()
        return virtualDisplay != null
    }

    fun release() {
        val vd = virtualDisplay
        virtualDisplay = null
        runCatching { vd?.release() }
    }
}

/**
 * Sideload-Only Dev-Options OS-Wide CUA Controller (`app/src/sideload/` ONLY — NEVER in Play AAB):
 * - Auto-reveals ONLY when Android Developer Options are enabled
 *   (`Settings.Global.getInt(cr, DEVELOPMENT_SETTINGS_ENABLED, 0) == 1`).
 * - Enforces explicit user consent + session audit log before executing any step.
 * - Hardware user-touch instant kill switch (`MotionEvent.deviceId > 0`) immediately aborts any
 *   active autonomous step and hands control back to the user (`PAUSED_USER_TAKEOVER`).
 * - Manages PiP & floating Pearl Cursor overlay state model (`NORM1000` `[0..1000]` clamped).
 */
object SideloadCuaController {

    const val isSupported: Boolean = true
    private const val MAX_AUDIT_ENTRIES: Int = 64
    private const val NORM1000_MAX: Int = 1000

    private val lock = Any()
    private var stepGeneration: Long = 0L
    private val auditLog = CopyOnWriteArrayList<SideloadCuaAuditEntry>()
    private val drivers = createDefaultDrivers()
    val virtualDisplayHost: SideloadVirtualDisplayHost = SideloadVirtualDisplayHost()

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    internal var displaySizeOverrideForTesting: (() -> Pair<Int, Int>)? = null

    private fun createDefaultDrivers(): MutableMap<SideloadCuaBackend, SideloadCuaExecutionDriver> {
        val widthProvider: () -> Int = { resolveLiveDisplaySizePx().first }
        val heightProvider: () -> Int = { resolveLiveDisplaySizePx().second }
        return mutableMapOf(
            SideloadCuaBackend.ADB_TLS to SideloadAdbShizukuDriver(
                backend = SideloadCuaBackend.ADB_TLS,
                screenWidthPxProvider = widthProvider,
                screenHeightPxProvider = heightProvider,
            ),
            SideloadCuaBackend.SHIZUKU to SideloadAdbShizukuDriver(
                backend = SideloadCuaBackend.SHIZUKU,
                screenWidthPxProvider = widthProvider,
                screenHeightPxProvider = heightProvider,
            ),
            SideloadCuaBackend.VIRTUAL_DISPLAY_MIRROR to SideloadAdbShizukuDriver(
                backend = SideloadCuaBackend.VIRTUAL_DISPLAY_MIRROR,
                screenWidthPxProvider = widthProvider,
                screenHeightPxProvider = heightProvider,
            ),
        )
    }

    /**
     * Resolves live physical display resolution (`widthPx to heightPx`) from Android `WindowMetrics`
     * (API 30+) or `DisplayMetrics` on the active [context] (zero hardcoded `1080×2400` assumptions).
     */
    fun resolveLiveDisplaySizePx(context: Context? = appContextRef): Pair<Int, Int> {
        displaySizeOverrideForTesting?.let { override ->
            val dims = runCatching { override() }.getOrNull()
            if (dims != null && dims.first > 0 && dims.second > 0) return dims
        }
        val ctx = context ?: return 0 to 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = runCatching {
                (ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.currentWindowMetrics?.bounds
            }.getOrNull()
            if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                return bounds.width() to bounds.height()
            }
        }
        val dm = runCatching { ctx.resources?.displayMetrics }.getOrNull()
        if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
            return dm.widthPixels to dm.heightPixels
        }
        return 0 to 0
    }

    internal fun defaultDriverForTesting(backend: SideloadCuaBackend): SideloadCuaExecutionDriver? =
        synchronized(lock) { drivers[backend] }

    internal fun restoreDefaultDriversForTesting() {
        synchronized(lock) {
            drivers.clear()
            drivers.putAll(createDefaultDrivers())
        }
    }

    @Volatile
    private var pearlCursorOverlay: SideloadPearlCursorOverlay? = null

    fun attachPearlCursorOverlay(overlay: SideloadPearlCursorOverlay?) {
        synchronized(lock) {
            pearlCursorOverlay?.hide()
            pearlCursorOverlay = overlay
        }
    }

    @Volatile
    private var activeStepCancelCallback: (() -> Unit)? = null

    @Volatile
    internal var clockMsProvider: () -> Long = { System.currentTimeMillis() }

    @Volatile
    internal var devOptionsProbeOverride: (() -> Boolean)? = null

    private val _uiState = MutableStateFlow(SideloadCuaUiState(supported = true))
    val uiState: StateFlow<SideloadCuaUiState> = _uiState.asStateFlow()

    fun registerDriver(driver: SideloadCuaExecutionDriver) {
        synchronized(lock) {
            drivers[driver.backend] = driver
        }
    }

    fun isDeveloperOptionsEnabled(context: Context): Boolean {
        devOptionsProbeOverride?.let { return runCatching { it() }.getOrDefault(false) }
        return runCatching {
            Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
                0,
            ) == 1
        }.getOrDefault(false)
    }

    fun refreshDeveloperOptionsState(context: Context): Boolean {
        appContextRef = context.applicationContext ?: context
        val enabled = isDeveloperOptionsEnabled(context)
        var pendingCancel: Pair<(() -> Unit)?, SideloadCuaExecutionDriver?>? = null
        synchronized(lock) {
            if (pearlCursorOverlay == null) {
                runCatching { pearlCursorOverlay = SideloadPearlCursorOverlay(context) }
            }
            val cur = _uiState.value
            val nextEnabledByUser = if (enabled) cur.enabledByUser else false
            val nextCursor = if (enabled) {
                cur.pearlCursor
            } else {
                cur.pearlCursor.copy(visible = false, phase = PearlCursorPhase.HIDDEN)
            }
            if (!enabled && cur.pearlCursor.phase == PearlCursorPhase.ACTING) {
                stepGeneration++
                pendingCancel = takeActiveCancelTargetsLocked()
            }
            _uiState.value = cur.copy(
                supported = true,
                developerOptionsEnabled = enabled,
                enabledByUser = nextEnabledByUser,
                pipOverlayActive = if (enabled) cur.pipOverlayActive else false,
                pearlCursor = nextCursor,
            )
            syncPearlOverlayLocked(nextCursor)
        }
        pendingCancel?.let { invokeCancelTargetsOutsideLock(it.first, it.second) }
        return enabled
    }

    /**
     * Explicit user consent & enablement gate: fails closed unless Developer Options are ON
     * AND explicit user consent has been granted.
     */
    fun setConsentAndEnabled(enabled: Boolean, consentGranted: Boolean): Boolean {
        var pendingCancel: Pair<(() -> Unit)?, SideloadCuaExecutionDriver?>? = null
        val result = synchronized(lock) {
            val cur = _uiState.value
            val canEnable = enabled && consentGranted && cur.developerOptionsEnabled
            if (!canEnable && cur.pearlCursor.phase == PearlCursorPhase.ACTING) {
                stepGeneration++
                pendingCancel = takeActiveCancelTargetsLocked()
            }
            val nextPhase = when {
                canEnable -> PearlCursorPhase.IDLE_READY
                else -> PearlCursorPhase.HIDDEN
            }
            appendAuditLocked(
                backend = cur.selectedBackend,
                actionSummary = if (canEnable) "enable_os_cua_with_consent" else "disable_os_cua",
                outcome = if (canEnable) "enabled" else if (enabled && !cur.developerOptionsEnabled) "blocked_dev_options_off" else if (enabled) "blocked_no_consent" else "disabled",
            )
            val nextCursor = cur.pearlCursor.copy(
                visible = canEnable,
                phase = nextPhase,
                activeBackend = cur.selectedBackend,
                statusLabelEn = if (canEnable) "Pearl Cursor ready" else "",
                statusLabelAr = if (canEnable) "المؤشر جاهز" else "",
            )
            _uiState.value = cur.copy(
                enabledByUser = canEnable,
                userConsentGranted = consentGranted,
                pipOverlayActive = if (canEnable) cur.pipOverlayActive else false,
                pearlCursor = nextCursor,
                recentAuditLog = auditLog.toList(),
            )
            syncPearlOverlayLocked(nextCursor)
            canEnable
        }
        pendingCancel?.let { invokeCancelTargetsOutsideLock(it.first, it.second) }
        return result
    }

    fun selectBackend(backend: SideloadCuaBackend) {
        var pendingCancel: Pair<(() -> Unit)?, SideloadCuaExecutionDriver?>? = null
        synchronized(lock) {
            val cur = _uiState.value
            if (cur.selectedBackend == backend) return
            if (cur.pearlCursor.phase == PearlCursorPhase.ACTING) {
                stepGeneration++
                pendingCancel = takeActiveCancelTargetsLocked()
            }
            appendAuditLocked(backend, "select_backend", "selected:${backend.wire}")
            val nextCursor = cur.pearlCursor.copy(
                activeBackend = backend,
                phase = if (cur.enabledByUser) PearlCursorPhase.IDLE_READY else PearlCursorPhase.HIDDEN,
            )
            _uiState.value = cur.copy(
                selectedBackend = backend,
                pearlCursor = nextCursor,
                recentAuditLog = auditLog.toList(),
            )
            syncPearlOverlayLocked(nextCursor)
        }
        pendingCancel?.let { invokeCancelTargetsOutsideLock(it.first, it.second) }
    }

    /**
     * Begins an autonomous OS-wide CUA step strictly after verifying Developer Options + explicit
     * user consent + user toggle, updating Pearl Cursor overlay state and recording an audit entry.
     *
     * Blocking driver probes/dispatch run strictly OUTSIDE [lock] so hardware touch kill-switch
     * signals on the Main UI thread NEVER block behind shell I/O (zero Main-thread ANR!).
     */
    fun beginAutonomousStep(
        actionSummary: String,
        normX: Int = 500,
        normY: Int = 500,
        onCancelRequested: (() -> Unit)? = null,
    ): Boolean {
        val safeSummary = actionSummary.trim().take(160).ifBlank { "cua_step" }
        val cx = normX.coerceIn(0, NORM1000_MAX)
        val cy = normY.coerceIn(0, NORM1000_MAX)
        val selectedBackend: SideloadCuaBackend
        val driver: SideloadCuaExecutionDriver?
        val myStepGen: Long
        synchronized(lock) {
            val cur = _uiState.value
            if (!cur.developerOptionsEnabled || !cur.userConsentGranted || !cur.enabledByUser) {
                appendAuditLocked(cur.selectedBackend, safeSummary, "blocked_consent_or_dev_options")
                _uiState.value = cur.copy(recentAuditLog = auditLog.toList())
                return false
            }
            selectedBackend = cur.selectedBackend
            driver = drivers[selectedBackend]
            myStepGen = ++stepGeneration
            activeStepCancelCallback = onCancelRequested
            // Transition immediately to ACTING before releasing lock so a physical user touch
            // arriving during blocking driver.isBackendReady() / dispatchAction() immediately
            // trips onHardwareTouchSignal() and invokes cancelImmediate() + onCancelRequested.
            val activeCursor = PearlCursorOverlayState(
                visible = true,
                phase = PearlCursorPhase.ACTING,
                normX = cx,
                normY = cy,
                statusLabelEn = safeSummary,
                statusLabelAr = "جاري التنفيذ: $safeSummary",
                activeBackend = selectedBackend,
            )
            _uiState.value = cur.copy(
                lastKillSwitchReason = "",
                pearlCursor = activeCursor,
                recentAuditLog = auditLog.toList(),
            )
            syncPearlOverlayLocked(activeCursor)
        }

        // Execute potentially blocking driver probe & dispatch OUTSIDE lock so Main-thread kill switch is instant.
        if (driver != null) {
            val ready = runCatching { driver.isBackendReady() }.getOrDefault(false)
            if (!ready) {
                synchronized(lock) {
                    if (stepGeneration != myStepGen) return false
                    activeStepCancelCallback = null
                    val cur = _uiState.value
                    val revertedCursor = cur.pearlCursor.copy(
                        visible = cur.enabledByUser,
                        phase = if (cur.enabledByUser) PearlCursorPhase.IDLE_READY else PearlCursorPhase.HIDDEN,
                    )
                    appendAuditLocked(selectedBackend, safeSummary, "driver_not_ready")
                    _uiState.value = cur.copy(
                        pearlCursor = revertedCursor,
                        recentAuditLog = auditLog.toList(),
                    )
                    syncPearlOverlayLocked(revertedCursor)
                }
                return false
            }
            // Re-verify kill-switch generation & ACTING phase strictly BEFORE dispatching any
            // UI click/key onto the screen so a physical touch during blocking isBackendReady()
            // aborts the step before driver.dispatchAction() executes (#223 item 8).
            synchronized(lock) {
                val cur = _uiState.value
                if (stepGeneration != myStepGen ||
                    !cur.developerOptionsEnabled ||
                    !cur.userConsentGranted ||
                    !cur.enabledByUser ||
                    cur.pearlCursor.phase != PearlCursorPhase.ACTING
                ) {
                    return false
                }
            }
            val dispatched = runCatching { driver.dispatchAction(safeSummary, cx, cy) }.getOrDefault(false)
            if (!dispatched) {
                synchronized(lock) {
                    if (stepGeneration != myStepGen) return false
                    activeStepCancelCallback = null
                    val cur = _uiState.value
                    val revertedCursor = cur.pearlCursor.copy(
                        visible = cur.enabledByUser,
                        phase = if (cur.enabledByUser) PearlCursorPhase.IDLE_READY else PearlCursorPhase.HIDDEN,
                    )
                    appendAuditLocked(selectedBackend, safeSummary, "driver_rejected")
                    _uiState.value = cur.copy(
                        pearlCursor = revertedCursor,
                        recentAuditLog = auditLog.toList(),
                    )
                    syncPearlOverlayLocked(revertedCursor)
                }
                return false
            }
        }

        synchronized(lock) {
            val cur = _uiState.value
            // Never overwrite PAUSED_USER_TAKEOVER / ABORTED if kill switch or abort fired mid-step!
            if (stepGeneration != myStepGen ||
                !cur.developerOptionsEnabled ||
                !cur.userConsentGranted ||
                !cur.enabledByUser ||
                cur.pearlCursor.phase != PearlCursorPhase.ACTING
            ) {
                return false
            }
            appendAuditLocked(selectedBackend, safeSummary, "started")
            _uiState.value = cur.copy(
                recentAuditLog = auditLog.toList(),
            )
            return true
        }
    }

    fun completeAutonomousStep(outcome: String = "completed") {
        synchronized(lock) {
            val cur = _uiState.value
            stepGeneration++
            activeStepCancelCallback = null
            if (cur.pearlCursor.phase == PearlCursorPhase.ACTING) {
                appendAuditLocked(cur.selectedBackend, cur.pearlCursor.statusLabelEn.ifBlank { "cua_step" }, outcome)
                val nextCursor = cur.pearlCursor.copy(
                    phase = if (cur.enabledByUser) PearlCursorPhase.IDLE_READY else PearlCursorPhase.HIDDEN,
                    statusLabelEn = "Step complete",
                    statusLabelAr = "اكتملت الخطوة",
                )
                _uiState.value = cur.copy(
                    pearlCursor = nextCursor,
                    recentAuditLog = auditLog.toList(),
                )
                syncPearlOverlayLocked(nextCursor)
            }
        }
    }

    /**
     * Activity-level hardware touch hook (`MainActivity.dispatchTouchEvent`).
     * Any physical user touch (`MotionEvent.deviceId > 0`) immediately trips the instant kill switch
     * and returns control to the user; synthetic injected events (`deviceId <= 0`) do NOT self-cancel.
     */
    fun onDispatchTouchEvent(event: MotionEvent?): Boolean {
        if (event == null) return false
        return onHardwareTouchSignal(deviceId = event.deviceId, actionMasked = event.actionMasked)
    }

    /**
     * Pure JVM-testable hardware user-touch instant kill switch (`deviceId > 0`).
     * Returns `true` when an active autonomous step was interrupted and handed back to the user.
     */
    fun onHardwareTouchSignal(deviceId: Int, actionMasked: Int): Boolean {
        if (deviceId <= 0) return false
        if (actionMasked != MotionEvent.ACTION_DOWN &&
            actionMasked != MotionEvent.ACTION_POINTER_DOWN &&
            actionMasked != MotionEvent.ACTION_MOVE
        ) {
            return false
        }
        val cancelTargets: Pair<(() -> Unit)?, SideloadCuaExecutionDriver?>
        synchronized(lock) {
            val cur = _uiState.value
            if (cur.pearlCursor.phase != PearlCursorPhase.ACTING) return false
            stepGeneration++
            cancelTargets = takeActiveCancelTargetsLocked()
            val reason = "HARDWARE_TOUCH_KILL_SWITCH(deviceId=$deviceId)"
            appendAuditLocked(cur.selectedBackend, "hardware_user_touch", reason)
            val nextCursor = cur.pearlCursor.copy(
                visible = cur.enabledByUser,
                phase = PearlCursorPhase.PAUSED_USER_TAKEOVER,
                statusLabelEn = "Paused — user touch took control",
                statusLabelAr = "متوقف — استعاد المستخدم التحكم باللمس",
            )
            _uiState.value = cur.copy(
                lastKillSwitchReason = reason,
                pearlCursor = nextCursor,
                recentAuditLog = auditLog.toList(),
            )
            syncPearlOverlayLocked(nextCursor)
        }
        invokeCancelTargetsOutsideLock(cancelTargets.first, cancelTargets.second)
        return true
    }

    fun updatePearlCursor(
        normX: Int,
        normY: Int,
        statusEn: String = "",
        statusAr: String = "",
    ) {
        synchronized(lock) {
            val cur = _uiState.value
            if (!cur.enabledByUser) return
            val nextCursor = cur.pearlCursor.copy(
                visible = true,
                normX = normX.coerceIn(0, NORM1000_MAX),
                normY = normY.coerceIn(0, NORM1000_MAX),
                statusLabelEn = statusEn.ifBlank { cur.pearlCursor.statusLabelEn },
                statusLabelAr = statusAr.ifBlank { cur.pearlCursor.statusLabelAr },
            )
            _uiState.value = cur.copy(
                pearlCursor = nextCursor,
            )
            syncPearlOverlayLocked(nextCursor)
        }
    }

    fun setPipOverlayActive(active: Boolean) {
        synchronized(lock) {
            val cur = _uiState.value
            val effective = active && cur.enabledByUser && cur.developerOptionsEnabled
            val nextCursor = cur.pearlCursor.copy(visible = effective || cur.enabledByUser)
            _uiState.value = cur.copy(
                pipOverlayActive = effective,
                pearlCursor = nextCursor,
            )
            syncPearlOverlayLocked(nextCursor)
        }
    }

    fun abortActiveSession(reason: String = "user_cancelled") {
        val cancelTargets: Pair<(() -> Unit)?, SideloadCuaExecutionDriver?>
        val ctxForStop: Context?
        synchronized(lock) {
            val cur = _uiState.value
            stepGeneration++
            cancelTargets = takeActiveCancelTargetsLocked()
            ctxForStop = appContextRef
            virtualDisplayHost.release()
            SideloadScreenCoPilotService.clearLatestFrame()
            pearlCursorOverlay?.hide()
            val safeReason = reason.trim().ifBlank { "user_cancelled" }
            appendAuditLocked(cur.selectedBackend, "abort_session", safeReason)
            val nextCursor = cur.pearlCursor.copy(
                visible = false,
                phase = if (cur.enabledByUser) PearlCursorPhase.ABORTED else PearlCursorPhase.HIDDEN,
                statusLabelEn = "Stopped ($safeReason)",
                statusLabelAr = "تم الإيقاف ($safeReason)",
            )
            _uiState.value = cur.copy(
                pipOverlayActive = false,
                lastKillSwitchReason = safeReason,
                pearlCursor = nextCursor,
                recentAuditLog = auditLog.toList(),
            )
            syncPearlOverlayLocked(nextCursor)
        }
        invokeCancelTargetsOutsideLock(cancelTargets.first, cancelTargets.second)
        // Actually stop the MediaProjection foreground capture service when aborting!
        if (ctxForStop != null && SideloadScreenCoPilotService.isCapturing) {
            runCatching { ctxForStop.startService(SideloadScreenCoPilotService.buildStopIntent(ctxForStop)) }
        }
    }

    internal fun setDeveloperOptionsStateForTesting(enabled: Boolean) {
        synchronized(lock) {
            devOptionsProbeOverride = { enabled }
            val cur = _uiState.value
            _uiState.value = cur.copy(
                supported = true,
                developerOptionsEnabled = enabled,
                enabledByUser = if (enabled) cur.enabledByUser else false,
            )
        }
    }

    fun resetForTesting() {
        synchronized(lock) {
            stepGeneration++
            activeStepCancelCallback = null
            devOptionsProbeOverride = null
            displaySizeOverrideForTesting = null
            appContextRef = null
            drivers.clear()
            auditLog.clear()
            virtualDisplayHost.release()
            SideloadScreenCoPilotService.clearLatestFrame()
            SideloadNotificationReplyStore.clearAll()
            pearlCursorOverlay?.hide()
            pearlCursorOverlay = null
            _uiState.value = SideloadCuaUiState(supported = true)
        }
    }

    private fun syncPearlOverlayLocked(cursor: PearlCursorOverlayState) {
        val overlay = pearlCursorOverlay ?: return
        runCatching {
            if (cursor.visible && cursor.phase != PearlCursorPhase.HIDDEN) {
                overlay.showOrUpdate(cursor)
            } else {
                overlay.hide()
            }
        }
    }

    private fun takeActiveCancelTargetsLocked(): Pair<(() -> Unit)?, SideloadCuaExecutionDriver?> {
        val cb = activeStepCancelCallback
        activeStepCancelCallback = null
        val activeDriver = drivers[_uiState.value.selectedBackend]
        return cb to activeDriver
    }

    private fun invokeCancelTargetsOutsideLock(
        cb: (() -> Unit)?,
        activeDriver: SideloadCuaExecutionDriver?,
    ) {
        runCatching { cb?.invoke() }
        runCatching { activeDriver?.cancelImmediate() }
        runCatching { pearlCursorOverlay?.hide() }
    }

    private fun appendAuditLocked(
        backend: SideloadCuaBackend,
        actionSummary: String,
        outcome: String,
    ) {
        auditLog.add(
            SideloadCuaAuditEntry(
                timestampMs = clockMsProvider(),
                backend = backend,
                actionSummary = actionSummary,
                outcome = outcome,
            ),
        )
        while (auditLog.size > MAX_AUDIT_ENTRIES) {
            auditLog.removeAt(0)
        }
    }
}
