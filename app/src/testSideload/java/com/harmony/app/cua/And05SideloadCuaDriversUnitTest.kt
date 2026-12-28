// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import android.view.MotionEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sideload-ONLY (`app/src/testSideload/`) unit tests verifying all 4 real OS-wide CUA drivers
 * from `#1720` (`AND-05` Part B) — NEVER compiled into Google Play AAB!
 */
class And05SideloadCuaDriversUnitTest {

    @Before
    fun setUp() {
        SideloadCuaController.resetForTesting()
    }

    @After
    fun tearDown() {
        SideloadCuaController.resetForTesting()
    }

    @Test
    fun adbAndShizukuDriverSanitizesBuildsCommandsProbesAndCancelsOnKillSwitch() {
        val recordedCommands = mutableListOf<List<String>>()
        val cancelCalls = AtomicInteger(0)
        var nextStdout = "device"
        var nextExit = 0
        var nextTimedOut = false

        val fakeRunner = object : SideloadShellRunner {
            override fun run(command: List<String>, timeoutMs: Long): SideloadShellResult {
                recordedCommands += command
                return SideloadShellResult(exitCode = nextExit, stdout = nextStdout, timedOut = nextTimedOut)
            }
            override fun cancelActive() {
                cancelCalls.incrementAndGet()
            }
        }

        val adbDriver = SideloadAdbShizukuDriver(
            backend = SideloadCuaBackend.ADB_TLS,
            shellRunner = fakeRunner,
            screenWidthPxProvider = { 1080 },
            screenHeightPxProvider = { 2400 },
            adbEndpointProvider = { "127.0.0.1:43215" },
        )
        assertTrue(adbDriver.isBackendReady())
        assertEquals(listOf("adb", "-s", "127.0.0.1:43215", "get-state"), recordedCommands.last())

        assertTrue(adbDriver.tap(540, 1200).ok)
        assertEquals(listOf("adb", "-s", "127.0.0.1:43215", "shell", "input", "tap", "540", "1200"), recordedCommands.last())

        assertTrue(adbDriver.swipe(100, 1800, 100, 400, 300).ok)
        assertEquals(listOf("adb", "-s", "127.0.0.1:43215", "shell", "input", "swipe", "100", "1800", "100", "400", "300"), recordedCommands.last())

        // Metacharacters (; | & $ ` quotes) are stripped cleanly before `input text`
        assertTrue(adbDriver.inputText("hello world; rm -rf /").ok)
        assertEquals("hello%sworld%srm%s-rf%s/", recordedCommands.last().last())

        assertTrue(adbDriver.keyEvent(4).ok)
        assertFalse("Out-of-range keyevent rejected", adbDriver.keyEvent(9999).ok)

        assertTrue(adbDriver.dumpUiHierarchy().ok)
        assertEquals(listOf("adb", "-s", "127.0.0.1:43215", "shell", "uiautomator", "dump", "/dev/tty"), recordedCommands.last())

        assertTrue(adbDriver.launchActivity("com.example.notes/.MainActivity").ok)
        assertFalse("Shell injection in package name rejected", adbDriver.launchActivity("com.bad;reboot").ok)

        // Shizuku driver probe & rish wrapping
        nextStdout = "uid=2000(shell)"
        val shizukuDriver = SideloadAdbShizukuDriver(
            backend = SideloadCuaBackend.SHIZUKU,
            shellRunner = fakeRunner,
        )
        assertTrue(shizukuDriver.isBackendReady())
        assertEquals(listOf("rish", "-c", "id"), recordedCommands.last())

        // Wire into SideloadCuaController and prove hardware touch kill switch calls driver.cancelImmediate()!
        nextStdout = "device"
        SideloadCuaController.registerDriver(adbDriver)
        SideloadCuaController.setDeveloperOptionsStateForTesting(true)
        assertTrue(SideloadCuaController.setConsentAndEnabled(enabled = true, consentGranted = true))
        assertTrue(SideloadCuaController.beginAutonomousStep("tap_search_bar", normX = 500, normY = 200))
        assertEquals(PearlCursorPhase.ACTING, SideloadCuaController.uiState.value.pearlCursor.phase)

        // Synthetic event (deviceId=0) must NOT trip kill switch
        assertFalse(SideloadPearlCursorOverlay.handleOverlayTouchSignal(deviceId = 0, actionMasked = MotionEvent.ACTION_DOWN))
        assertEquals(PearlCursorPhase.ACTING, SideloadCuaController.uiState.value.pearlCursor.phase)

        // Real physical touch (deviceId=5 > 0) trips instant kill switch AND cancels active shell process!
        assertTrue(SideloadPearlCursorOverlay.handleOverlayTouchSignal(deviceId = 5, actionMasked = MotionEvent.ACTION_DOWN))
        assertEquals(PearlCursorPhase.PAUSED_USER_TAKEOVER, SideloadCuaController.uiState.value.pearlCursor.phase)
        assertEquals(1, cancelCalls.get())
    }

    @Test
    fun screenCoPilotPolicyAndPearlOverlayHelpersEnforceBoundsAndThrottle() {
        val (bw, bh) = CoPilotFramePolicy.computeBoundedDimensions(1440, 3120)
        assertTrue(maxOf(bw, bh) <= CoPilotFramePolicy.MAX_CAPTURE_SIDE_PX)
        assertEquals(0, bw % 2)
        assertEquals(0, bh % 2)

        assertTrue(CoPilotFramePolicy.shouldAcceptFrame(0L, 1000L))
        assertFalse(CoPilotFramePolicy.shouldAcceptFrame(1000L, 1200L))
        assertTrue(CoPilotFramePolicy.shouldAcceptFrame(1000L, 1500L))

        val frame = CoPilotCapturedFrame(1L, 1500L, bw, bh, byteArrayOf(1, 2, 3))
        SideloadScreenCoPilotService.publishFrame(frame)
        assertNotNull(SideloadScreenCoPilotService.latestFrame.value)

        SideloadCuaController.abortActiveSession("test_stop")
        assertNull(SideloadScreenCoPilotService.latestFrame.value)

        val (ox, oy) = SideloadPearlCursorOverlay.computeOverlayPixelPosition(500, 250, 1080, 2400)
        assertTrue(ox in 480..540)
        assertTrue(oy in 550..610)
        val pill = SideloadPearlCursorOverlay.formatOverlayPillText(
            PearlCursorOverlayState(visible = true, phase = PearlCursorPhase.ACTING, normX = 500, normY = 250, statusLabelEn = "Tap Send"),
        )
        assertTrue(pill.contains("500") && pill.contains("250") && pill.contains("Tap Send") && pill.contains("Tap to Stop"))
    }

    @Test
    fun notificationReplyStoreRedactsSecretsAndRequiresExplicitUserConfirmation() {
        val sentReplies = mutableListOf<String>()
        SideloadNotificationReplyStore.upsert(
            CapturedReplyableNotification(
                key = "0|com.whatsapp|42|null|1000",
                packageName = "com.whatsapp",
                senderTitle = "Ahmed",
                previewText = "Your code is otp=884920 and token=hrm_1234567890abcdef12345678",
                postedAtMs = 1000L,
                remoteInputResultKey = "key_text_reply",
            ),
        ) { reply ->
            sentReplies += reply
            true
        }

        val captured = SideloadNotificationReplyStore.notifications.value.single()
        assertFalse("Secrets must be redacted from notification preview", captured.previewText.contains("884920"))
        assertFalse(captured.previewText.contains("hrm_1234567890abcdef12345678"))

        // Unconfirmed reply MUST fail closed!
        assertFalse(
            SideloadNotificationReplyStore.sendConfirmedReply(
                key = captured.key,
                replyText = "On my way!",
                userConfirmed = false,
            ),
        )
        assertTrue(sentReplies.isEmpty())

        // Confirmed blank reply MUST fail closed!
        assertFalse(
            SideloadNotificationReplyStore.sendConfirmedReply(
                key = captured.key,
                replyText = "   ",
                userConfirmed = true,
            ),
        )

        // Explicitly confirmed non-blank reply dispatches cleanly!
        assertTrue(
            SideloadNotificationReplyStore.sendConfirmedReply(
                key = captured.key,
                replyText = "On my way!",
                userConfirmed = true,
            ),
        )
        assertEquals(listOf("On my way!"), sentReplies)
    }
}
