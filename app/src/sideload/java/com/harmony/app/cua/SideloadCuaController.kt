// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.provider.Settings
import android.view.MotionEvent
import android.view.Surface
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

data class PearlCursorOverlayState(
    val visible: Boolean = false,
    val phase: PearlCursorPhase = PearlCursorPhase.HIDDEN,
    val normX: Int = 500,
    val normY: Int = 500,
    val statusLabelEn: String = "",
    val statusLabelAr: String = "",
    val activeBackend: SideloadCuaBackend = SideloadCuaBackend.ADB_TLS,
)

data class SideloadCuaAuditEntry(
    val timestampMs: Long,
    val backend: SideloadCuaBackend,
    val actionSummary: String,
    val outcome: String,
)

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
    private val auditLog = CopyOnWriteArrayList<SideloadCuaAuditEntry>()
    private val drivers = mutableMapOf<SideloadCuaBackend, SideloadCuaExecutionDriver>(
        SideloadCuaBackend.ADB_TLS to SideloadAdbShizukuDriver(backend = SideloadCuaBackend.ADB_TLS),
        SideloadCuaBackend.SHIZUKU to SideloadAdbShizukuDriver(backend = SideloadCuaBackend.SHIZUKU),
    )
    val virtualDisplayHost: SideloadVirtualDisplayHost = SideloadVirtualDisplayHost()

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
        val enabled = isDeveloperOptionsEnabled(context)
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
                invokeActiveCancelLocked()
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
        return enabled
    }

    /**
     * Explicit user consent & enablement gate: fails closed unless Developer Options are ON
     * AND explicit user consent has been granted.
     */
    fun setConsentAndEnabled(enabled: Boolean, consentGranted: Boolean): Boolean = synchronized(lock) {
        val cur = _uiState.value
        val canEnable = enabled && consentGranted && cur.developerOptionsEnabled
        if (!canEnable && cur.pearlCursor.phase == PearlCursorPhase.ACTING) {
            invokeActiveCancelLocked()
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

    fun selectBackend(backend: SideloadCuaBackend) {
        synchronized(lock) {
            val cur = _uiState.value
            if (cur.selectedBackend == backend) return
            if (cur.pearlCursor.phase == PearlCursorPhase.ACTING) {
                invokeActiveCancelLocked()
            }
            appendAuditLocked(backend, "select_backend", "selected:${backend.wire}")
            _uiState.value = cur.copy(
                selectedBackend = backend,
                pearlCursor = cur.pearlCursor.copy(
                    activeBackend = backend,
                    phase = if (cur.enabledByUser) PearlCursorPhase.IDLE_READY else PearlCursorPhase.HIDDEN,
                ),
                recentAuditLog = auditLog.toList(),
            )
        }
    }

    /**
     * Begins an autonomous OS-wide CUA step strictly after verifying Developer Options + explicit
     * user consent + user toggle, updating Pearl Cursor overlay state and recording an audit entry.
     */
    fun beginAutonomousStep(
        actionSummary: String,
        normX: Int = 500,
        normY: Int = 500,
        onCancelRequested: (() -> Unit)? = null,
    ): Boolean = synchronized(lock) {
        val cur = _uiState.value
        val safeSummary = actionSummary.trim().take(160).ifBlank { "cua_step" }
        if (!cur.developerOptionsEnabled || !cur.userConsentGranted || !cur.enabledByUser) {
            appendAuditLocked(cur.selectedBackend, safeSummary, "blocked_consent_or_dev_options")
            _uiState.value = cur.copy(recentAuditLog = auditLog.toList())
            return@synchronized false
        }
        val cx = normX.coerceIn(0, NORM1000_MAX)
        val cy = normY.coerceIn(0, NORM1000_MAX)
        activeStepCancelCallback = onCancelRequested
        val driver = drivers[cur.selectedBackend]
        if (driver != null && driver.isBackendReady()) {
            val dispatched = runCatching { driver.dispatchAction(safeSummary, cx, cy) }.getOrDefault(false)
            if (!dispatched) {
                activeStepCancelCallback = null
                appendAuditLocked(cur.selectedBackend, safeSummary, "driver_rejected")
                _uiState.value = cur.copy(recentAuditLog = auditLog.toList())
                return@synchronized false
            }
        }
        appendAuditLocked(cur.selectedBackend, safeSummary, "started")
        val nextCursor = PearlCursorOverlayState(
            visible = true,
            phase = PearlCursorPhase.ACTING,
            normX = cx,
            normY = cy,
            statusLabelEn = safeSummary,
            statusLabelAr = "جاري التنفيذ: $safeSummary",
            activeBackend = cur.selectedBackend,
        )
        _uiState.value = cur.copy(
            lastKillSwitchReason = "",
            pearlCursor = nextCursor,
            recentAuditLog = auditLog.toList(),
        )
        syncPearlOverlayLocked(nextCursor)
        true
    }

    fun completeAutonomousStep(outcome: String = "completed") {
        synchronized(lock) {
            val cur = _uiState.value
            activeStepCancelCallback = null
            if (cur.pearlCursor.phase == PearlCursorPhase.ACTING) {
                appendAuditLocked(cur.selectedBackend, cur.pearlCursor.statusLabelEn.ifBlank { "cua_step" }, outcome)
                _uiState.value = cur.copy(
                    pearlCursor = cur.pearlCursor.copy(
                        phase = if (cur.enabledByUser) PearlCursorPhase.IDLE_READY else PearlCursorPhase.HIDDEN,
                        statusLabelEn = "Step complete",
                        statusLabelAr = "اكتملت الخطوة",
                    ),
                    recentAuditLog = auditLog.toList(),
                )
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
        return synchronized(lock) {
            val cur = _uiState.value
            if (cur.pearlCursor.phase != PearlCursorPhase.ACTING) return@synchronized false
            invokeActiveCancelLocked()
            val reason = "HARDWARE_TOUCH_KILL_SWITCH(deviceId=$deviceId)"
            appendAuditLocked(cur.selectedBackend, "hardware_user_touch", reason)
            _uiState.value = cur.copy(
                lastKillSwitchReason = reason,
                pearlCursor = cur.pearlCursor.copy(
                    visible = cur.enabledByUser,
                    phase = PearlCursorPhase.PAUSED_USER_TAKEOVER,
                    statusLabelEn = "Paused — user touch took control",
                    statusLabelAr = "متوقف — استعاد المستخدم التحكم باللمس",
                ),
                recentAuditLog = auditLog.toList(),
            )
            true
        }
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
        synchronized(lock) {
            val cur = _uiState.value
            invokeActiveCancelLocked()
            virtualDisplayHost.release()
            SideloadScreenCoPilotService.clearLatestFrame()
            pearlCursorOverlay?.hide()
            val safeReason = reason.trim().ifBlank { "user_cancelled" }
            appendAuditLocked(cur.selectedBackend, "abort_session", safeReason)
            _uiState.value = cur.copy(
                pipOverlayActive = false,
                lastKillSwitchReason = safeReason,
                pearlCursor = cur.pearlCursor.copy(
                    visible = cur.enabledByUser,
                    phase = if (cur.enabledByUser) PearlCursorPhase.ABORTED else PearlCursorPhase.HIDDEN,
                    statusLabelEn = "Stopped ($safeReason)",
                    statusLabelAr = "تم الإيقاف ($safeReason)",
                ),
                recentAuditLog = auditLog.toList(),
            )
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
            activeStepCancelCallback = null
            devOptionsProbeOverride = null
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

    private fun invokeActiveCancelLocked() {
        val cb = activeStepCancelCallback
        activeStepCancelCallback = null
        runCatching { cb?.invoke() }
        val activeDriver = drivers[_uiState.value.selectedBackend]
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
