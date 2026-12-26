// SPDX-License-Identifier: Apache-2.0
package com.harmony.app.cua

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Sideload-only unit tests verifying `[HIGH-4]`: `SideloadCuaController` and
 * `SideloadAdbShizukuDriver` dynamically map `NORM1000` coordinates to live display resolution
 * (QHD+, 1.5K, landscape, tablet) and fail closed when display metrics are unavailable — NEVER
 * silently defaulting to `1080×2400`.
 */
class V41SideloadDisplayResolutionUnitTest {

    @Before
    fun setUp() {
        SideloadCuaController.resetForTesting()
    }

    @After
    fun tearDown() {
        SideloadCuaController.resetForTesting()
    }

    @Test
    fun defaultDriversMapNorm1000UsingLiveDisplayResolutionAndReactToOrientationChange() {
        val commands = mutableListOf<List<String>>()
        val runner = object : SideloadShellRunner {
            override fun run(command: List<String>, timeoutMs: Long): SideloadShellResult {
                commands += command
                return SideloadShellResult(exitCode = 0, stdout = "device")
            }
            override fun cancelActive() = Unit
        }

        // Without live context or display metrics, driver fails closed (never falls back to 1080x2400!)
        val liveDriver = SideloadAdbShizukuDriver(
            backend = SideloadCuaBackend.ADB_TLS,
            shellRunner = runner,
        )
        assertNull("Unattached display must return null instead of 1080x2400", liveDriver.normToScreenPxOrNull(500, 500))
        assertFalse("Tap dispatch must fail closed when display resolution is unavailable", liveDriver.dispatchAction("tap_center", 500, 500))

        // QHD+ portrait display (1440 x 3120)
        SideloadCuaController.displaySizeOverrideForTesting = { 1440 to 3120 }
        assertEquals(1440 to 3120, SideloadCuaController.resolveLiveDisplaySizePx())
        val (qhdX, qhdY) = liveDriver.normToScreenPx(500, 500)
        assertEquals(719, qhdX)
        assertEquals(1559, qhdY)
        assertTrue(liveDriver.dispatchAction("tap_center", 500, 500))
        assertEquals(listOf("adb", "shell", "input", "tap", "719", "1559"), commands.last())

        // Dynamic rotation to landscape (3120 x 1440) immediately updates tap target without rebuilding driver!
        SideloadCuaController.displaySizeOverrideForTesting = { 3120 to 1440 }
        val (landX, landY) = liveDriver.normToScreenPx(500, 500)
        assertEquals(1559, landX)
        assertEquals(719, landY)
        assertTrue(liveDriver.dispatchAction("tap_center", 500, 500))
        assertEquals(listOf("adb", "shell", "input", "tap", "1559", "719"), commands.last())

        // Verify controller's default built-in drivers also pick up live display dimensions!
        SideloadCuaController.restoreDefaultDriversForTesting()
        SideloadCuaController.displaySizeOverrideForTesting = { 1220 to 2712 }
        val defaultAdb = SideloadCuaController.defaultDriverForTesting(SideloadCuaBackend.ADB_TLS) as SideloadAdbShizukuDriver
        val (kX, kY) = defaultAdb.normToScreenPx(1000, 1000)
        assertEquals(1219, kX)
        assertEquals(2711, kY)
    }
}
