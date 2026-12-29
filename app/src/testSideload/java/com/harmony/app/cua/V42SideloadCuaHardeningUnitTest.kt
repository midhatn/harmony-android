// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import android.view.MotionEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sideload-ONLY (`app/src/testSideload/`) regression unit tests for Issue `#205`:
 * - POSIX quoting on `ADB_TLS` (`adb shell`) for `$Inner` activity launches & metacharacters
 * - RFC1918 class-B /12, octet `0..255`, port `1..65535` validation & `-s <ep>` in `isBackendReady()`
 * - Live mid-step hardware touch kill switch & `abortActiveSession()` generation guard
 * - Arabic-Indic (`٠-٩`) & Extended Arabic-Indic (`۰-۹`) OTP redaction
 */
class V42SideloadCuaHardeningUnitTest {

    @Before
    fun setUp() {
        SideloadCuaController.resetForTesting()
    }

    @After
    fun tearDown() {
        SideloadCuaController.resetForTesting()
    }

    @Test
    fun adbTlsQuotesInnerActivityAndStripsExtendedShellMetacharsAndValidatesEndpoints() {
        val recorded = mutableListOf<List<String>>()
        val runner = object : SideloadShellRunner {
            override fun run(command: List<String>, timeoutMs: Long): SideloadShellResult {
                recorded += command
                return SideloadShellResult(exitCode = 0, stdout = "device")
            }
            override fun cancelActive() = Unit
        }

        fun ipv4(a: Int, b: Int, c: Int, d: Int): String = "$a.$b.$c.$d"
        val rfc1918ClassBStart = "${ipv4(172, 16, 0, 1)}:5555"
        val rfc1918ClassBEnd = "${ipv4(172, 31, 255, 254)}:43215"
        val rfc1918TestEp = "${ipv4(172, 16, 10, 2)}:41234"

        // Endpoint validation: accepts RFC1918 class-B /12, rejects bad octets/ports/public IPs
        assertTrue(SideloadAdbShizukuDriver.isValidAdbEndpoint(rfc1918ClassBStart))
        assertTrue(SideloadAdbShizukuDriver.isValidAdbEndpoint(rfc1918ClassBEnd))
        assertTrue(SideloadAdbShizukuDriver.isValidAdbEndpoint("127.0.0.1:5555"))
        assertTrue(SideloadAdbShizukuDriver.isValidAdbEndpoint("localhost:5555"))
        assertFalse(SideloadAdbShizukuDriver.isValidAdbEndpoint("${ipv4(172, 15, 0, 1)}:5555"))
        assertFalse(SideloadAdbShizukuDriver.isValidAdbEndpoint("${ipv4(172, 32, 0, 1)}:5555"))
        assertFalse(SideloadAdbShizukuDriver.isValidAdbEndpoint("10.999.0.1:5555"))
        assertFalse(SideloadAdbShizukuDriver.isValidAdbEndpoint("127.0.0.1:70000"))
        assertFalse(SideloadAdbShizukuDriver.isValidAdbEndpoint("127.0.0.1:0"))
        assertFalse(SideloadAdbShizukuDriver.isValidAdbEndpoint("8.8.8.8:5555"))

        val driver = SideloadAdbShizukuDriver(
            backend = SideloadCuaBackend.ADB_TLS,
            shellRunner = runner,
            screenWidthPxProvider = { 1080 },
            screenHeightPxProvider = { 2400 },
            adbEndpointProvider = { rfc1918TestEp },
        )

        // isBackendReady() MUST pass `-s <ep>` when configured
        assertTrue(driver.isBackendReady())
        assertEquals(listOf("adb", "-s", rfc1918TestEp, "get-state"), recorded.last())

        // $Inner activity launch on ADB_TLS MUST single-quote the component so /system/bin/sh doesn't expand $Inner
        assertTrue(driver.launchActivity("com.example.App/.MainActivity\$Inner").ok)
        assertEquals(
            listOf("adb", "-s", rfc1918TestEp, "shell", "am", "start", "-n", "'com.example.App/.MainActivity\$Inner'"),
            recorded.last(),
        )

        // Extended shell metacharacters ()[]*?#~{} must be stripped by sanitizeInputText
        val sanitized = SideloadAdbShizukuDriver.sanitizeInputText("hello (world) * ? [0] #comment ~ {a}")
        assertFalse(sanitized.any { it in "()[]*?#~{}" })
        assertTrue(sanitized.contains("hello%sworld"))

        // Empty endpoint omits `-s`
        val defaultDriver = SideloadAdbShizukuDriver(
            backend = SideloadCuaBackend.ADB_TLS,
            shellRunner = runner,
            adbEndpointProvider = { "" },
        )
        assertTrue(defaultDriver.isBackendReady())
        assertEquals(listOf("adb", "get-state"), recorded.last())
    }

    @Test
    fun midStepHardwareTouchKillSwitchCancelsBlockingDriverAndNeverGetsOverwritten() {
        val enteredDispatch = CountDownLatch(1)
        val allowDispatchReturn = CountDownLatch(1)
        val driverCancels = AtomicInteger(0)
        val callbackCancels = AtomicInteger(0)

        val blockingDriver = object : SideloadCuaExecutionDriver {
            override val backend: SideloadCuaBackend = SideloadCuaBackend.ADB_TLS
            override fun isBackendReady(): Boolean = true
            override fun dispatchAction(actionSummary: String, normX: Int, normY: Int): Boolean {
                enteredDispatch.countDown()
                allowDispatchReturn.await(3, TimeUnit.SECONDS)
                return true
            }
            override fun cancelImmediate() {
                driverCancels.incrementAndGet()
                allowDispatchReturn.countDown()
            }
        }

        SideloadCuaController.registerDriver(blockingDriver)
        SideloadCuaController.setDeveloperOptionsStateForTesting(true)
        assertTrue(SideloadCuaController.setConsentAndEnabled(enabled = true, consentGranted = true))

        val stepReturned = AtomicBoolean(true)
        val stepThread = Thread {
            stepReturned.set(
                SideloadCuaController.beginAutonomousStep(
                    actionSummary = "Tap Confirm",
                    normX = 500,
                    normY = 500,
                    onCancelRequested = { callbackCancels.incrementAndGet() },
                ),
            )
        }.apply { start() }

        assertTrue("Driver must enter blocking dispatchAction", enteredDispatch.await(2, TimeUnit.SECONDS))
        // Physical touch arrives WHILE dispatchAction is actively blocking!
        assertTrue(
            "Mid-step hardware touch kill switch MUST trip during blocking dispatchAction",
            SideloadCuaController.onHardwareTouchSignal(deviceId = 7, actionMasked = MotionEvent.ACTION_DOWN),
        )
        stepThread.join(2_000L)

        assertFalse("Interrupted step must return false", stepReturned.get())
        assertEquals(1, driverCancels.get())
        assertEquals(1, callbackCancels.get())
        assertEquals(
            "Step return must NOT overwrite PAUSED_USER_TAKEOVER back to ACTING",
            PearlCursorPhase.PAUSED_USER_TAKEOVER,
            SideloadCuaController.uiState.value.pearlCursor.phase,
        )
        assertTrue(SideloadCuaController.uiState.value.lastKillSwitchReason.contains("HARDWARE_TOUCH_KILL_SWITCH"))
    }

    @Test
    fun notificationReplyStoreRedactsArabicIndicAndExtendedArabicIndicOtpDigits() {
        val ar1 = SideloadNotificationReplyStore.redactNotificationText("رمز التحقق الخاص بك هو ٤٨٢٩١٠")
        assertFalse("Arabic-Indic OTP digits must be redacted: $ar1", ar1.contains("٤٨٢٩١٠"))
        assertTrue(ar1.contains("[REDACTED_OTP]"))

        val ar2 = SideloadNotificationReplyStore.redactNotificationText("٤٨٢٩١٠ هو رمز التحقق")
        assertFalse("Prefix Arabic-Indic OTP digits must be redacted: $ar2", ar2.contains("٤٨٢٩١٠"))
        assertTrue(ar2.contains("[REDACTED_OTP]"))

        val fa = SideloadNotificationReplyStore.redactNotificationText("Your verification code is ۴۸۲۹۱۰")
        assertFalse("Extended Arabic-Indic OTP digits must be redacted: $fa", fa.contains("۴۸۲۹۱۰"))
        assertTrue(fa.contains("[REDACTED_OTP]"))
    }

    @Test
    fun issue223_item8_hardwareTouchDuringBackendReadinessProbeBlocksDispatchAction() {
        val dispatchCalls = AtomicInteger(0)
        val callbackCancels = AtomicInteger(0)

        val raceDriver = object : SideloadCuaExecutionDriver {
            override val backend: SideloadCuaBackend = SideloadCuaBackend.ADB_TLS
            override fun isBackendReady(): Boolean {
                // Physical user touch arrives strictly INSIDE the blocking readiness probe,
                // before beginAutonomousStep reaches dispatchAction() (#223 item 8 P1)!
                assertTrue(
                    SideloadCuaController.onHardwareTouchSignal(
                        deviceId = 9,
                        actionMasked = MotionEvent.ACTION_DOWN,
                    ),
                )
                return true
            }

            override fun dispatchAction(actionSummary: String, normX: Int, normY: Int): Boolean {
                dispatchCalls.incrementAndGet()
                return true
            }

            override fun cancelImmediate() = Unit
        }

        SideloadCuaController.registerDriver(raceDriver)
        SideloadCuaController.setDeveloperOptionsStateForTesting(true)
        assertTrue(SideloadCuaController.setConsentAndEnabled(enabled = true, consentGranted = true))

        val ok = SideloadCuaController.beginAutonomousStep(
            actionSummary = "Tap Send",
            normX = 500,
            normY = 500,
            onCancelRequested = { callbackCancels.incrementAndGet() },
        )

        assertFalse("Step MUST abort when hardware touch trips during isBackendReady()", ok)
        assertEquals("driver.dispatchAction() MUST NEVER be invoked after user takeover", 0, dispatchCalls.get())
        assertEquals(1, callbackCancels.get())
        assertEquals(
            PearlCursorPhase.PAUSED_USER_TAKEOVER,
            SideloadCuaController.uiState.value.pearlCursor.phase,
        )
    }
}
