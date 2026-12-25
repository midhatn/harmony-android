// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import android.content.Context
import android.view.MotionEvent
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Play Store flavor compile-time no-op contract matching the sideload OS-Wide CUA types.
 *
 * Strictly Play-Safe: `isSupported == false`, zero restricted permissions, zero Developer Options
 * probing, zero VirtualDisplay/Shizuku/ADB-TLS execution classes compiled into the Play AAB.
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
    val supported: Boolean = false,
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
 * Minimal Play Store flavor stub — compiles to pure no-ops (`isSupported = false`).
 */
object SideloadCuaController {

    const val isSupported: Boolean = false

    private val _uiState = MutableStateFlow(SideloadCuaUiState(supported = false))
    val uiState: StateFlow<SideloadCuaUiState> = _uiState.asStateFlow()

    fun isDeveloperOptionsEnabled(context: Context): Boolean = false

    fun refreshDeveloperOptionsState(context: Context): Boolean = false

    fun setConsentAndEnabled(enabled: Boolean, consentGranted: Boolean): Boolean = false

    fun selectBackend(backend: SideloadCuaBackend) = Unit

    fun beginAutonomousStep(
        actionSummary: String,
        normX: Int = 500,
        normY: Int = 500,
        onCancelRequested: (() -> Unit)? = null,
    ): Boolean = false

    fun completeAutonomousStep(outcome: String = "completed") = Unit

    fun onDispatchTouchEvent(event: MotionEvent?): Boolean = false

    fun onHardwareTouchSignal(deviceId: Int, actionMasked: Int): Boolean = false

    fun updatePearlCursor(
        normX: Int,
        normY: Int,
        statusEn: String = "",
        statusAr: String = "",
    ) = Unit

    fun setPipOverlayActive(active: Boolean) = Unit

    fun abortActiveSession(reason: String = "user_cancelled") = Unit

    fun resetForTesting() = Unit
}
