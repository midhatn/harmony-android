// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.view.MotionEvent
import com.harmony.app.cua.PearlCursorPhase
import com.harmony.app.cua.SideloadCuaBackend
import com.harmony.app.cua.SideloadCuaController
import com.harmony.app.cua.SideloadCuaExecutionDriver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sideload-flavor-only JVM unit tests verifying the full Dev-Options OS-Wide CUA state machine,
 * explicit user consent gate, backend routing, Pearl Cursor / PiP state, and hardware user-touch
 * (`MotionEvent.deviceId > 0`) instant kill switch.
 */
class SideloadCuaControllerUnitTest {

    @Before
    fun setUp() {
        SideloadCuaController.resetForTesting()
    }

    @After
    fun tearDown() {
        SideloadCuaController.resetForTesting()
    }

    @Test
    fun devOptionsGateAndConsentGateFailClosedUntilBothGranted() {
        assertTrue(SideloadCuaController.isSupported)

        // 1. Developer Options OFF -> enabling fails closed even with consent=true
        SideloadCuaController.setDeveloperOptionsStateForTesting(false)
        assertFalse(SideloadCuaController.setConsentAndEnabled(enabled = true, consentGranted = true))
        assertFalse(SideloadCuaController.uiState.value.enabledByUser)
        assertFalse(SideloadCuaController.beginAutonomousStep("Open Settings", 400, 600))

        // 2. Developer Options ON, consent=false -> fails closed
        SideloadCuaController.setDeveloperOptionsStateForTesting(true)
        assertFalse(SideloadCuaController.setConsentAndEnabled(enabled = true, consentGranted = false))
        assertFalse(SideloadCuaController.uiState.value.enabledByUser)

        // 3. Developer Options ON + explicit user consent=true -> enabled cleanly
        assertTrue(SideloadCuaController.setConsentAndEnabled(enabled = true, consentGranted = true))
        val st = SideloadCuaController.uiState.value
        assertTrue(st.enabledByUser)
        assertTrue(st.userConsentGranted)
        assertEquals(PearlCursorPhase.IDLE_READY, st.pearlCursor.phase)
        assertTrue(st.recentAuditLog.any { it.outcome == "enabled" })
    }

    @Test
    fun hardwareTouchDeviceIdGtZeroImmediatelyAbortsActiveStepWhileSyntheticInjectedTouchDoesNot() {
        SideloadCuaController.setDeveloperOptionsStateForTesting(true)
        assertTrue(SideloadCuaController.setConsentAndEnabled(enabled = true, consentGranted = true))

        val driverCancels = AtomicInteger(0)
        val callbackCancels = AtomicInteger(0)
        val dispatched = AtomicInteger(0)
        SideloadCuaController.registerDriver(
            object : SideloadCuaExecutionDriver {
                override val backend: SideloadCuaBackend = SideloadCuaBackend.SHIZUKU
                override fun isBackendReady(): Boolean = true
                override fun dispatchAction(actionSummary: String, normX: Int, normY: Int): Boolean {
                    dispatched.incrementAndGet()
                    return true
                }

                override fun cancelImmediate() {
                    driverCancels.incrementAndGet()
                }
            },
        )
        SideloadCuaController.selectBackend(SideloadCuaBackend.SHIZUKU)
        assertEquals(SideloadCuaBackend.SHIZUKU, SideloadCuaController.uiState.value.selectedBackend)

        assertTrue(
            SideloadCuaController.beginAutonomousStep(
                actionSummary = "Tap Wi-Fi toggle",
                normX = 820,
                normY = 240,
                onCancelRequested = { callbackCancels.incrementAndGet() },
            ),
        )
        assertEquals(1, dispatched.get())
        assertEquals(PearlCursorPhase.ACTING, SideloadCuaController.uiState.value.pearlCursor.phase)

        // Synthetic / injected touch events (deviceId <= 0) must NOT self-abort the autonomous step!
        assertFalse(SideloadCuaController.onHardwareTouchSignal(deviceId = 0, actionMasked = MotionEvent.ACTION_DOWN))
        assertFalse(SideloadCuaController.onHardwareTouchSignal(deviceId = -1, actionMasked = MotionEvent.ACTION_DOWN))
        assertEquals(PearlCursorPhase.ACTING, SideloadCuaController.uiState.value.pearlCursor.phase)
        assertEquals(0, callbackCancels.get())
        assertEquals(0, driverCancels.get())

        // Physical hardware user touch (deviceId > 0) MUST immediately abort and hand control back to user!
        assertTrue(SideloadCuaController.onHardwareTouchSignal(deviceId = 4, actionMasked = MotionEvent.ACTION_DOWN))
        val afterTouch = SideloadCuaController.uiState.value
        assertEquals(1, callbackCancels.get())
        assertEquals(1, driverCancels.get())
        assertEquals(PearlCursorPhase.PAUSED_USER_TAKEOVER, afterTouch.pearlCursor.phase)
        assertTrue(afterTouch.lastKillSwitchReason.contains("HARDWARE_TOUCH_KILL_SWITCH"))
        assertTrue(afterTouch.recentAuditLog.any { it.outcome.contains("HARDWARE_TOUCH_KILL_SWITCH") })
    }

    @Test
    fun pipPearlCursorClampsNorm1000AndAbortResetsCleanly() {
        SideloadCuaController.setDeveloperOptionsStateForTesting(true)
        assertTrue(SideloadCuaController.setConsentAndEnabled(enabled = true, consentGranted = true))
        SideloadCuaController.selectBackend(SideloadCuaBackend.VIRTUAL_DISPLAY_MIRROR)
        SideloadCuaController.setPipOverlayActive(true)
        assertTrue(SideloadCuaController.uiState.value.pipOverlayActive)

        SideloadCuaController.updatePearlCursor(normX = 1450, normY = -20, statusEn = "Locating button")
        val cursor = SideloadCuaController.uiState.value.pearlCursor
        assertEquals(1000, cursor.normX)
        assertEquals(0, cursor.normY)
        assertEquals("Locating button", cursor.statusLabelEn)

        SideloadCuaController.abortActiveSession("emergency_stop")
        val aborted = SideloadCuaController.uiState.value
        assertFalse(aborted.pipOverlayActive)
        assertEquals(PearlCursorPhase.ABORTED, aborted.pearlCursor.phase)
        assertEquals("emergency_stop", aborted.lastKillSwitchReason)
    }
}
