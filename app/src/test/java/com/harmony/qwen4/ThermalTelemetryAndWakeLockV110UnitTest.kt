// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.EarnedRecoveryThermalGate
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.ThermalGateSample
import com.harmony.qwen4.engine.ThermalHeadroomThresholds
import com.harmony.qwen4.engine.ThermalTelemetryCache
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ThermalTelemetryAndWakeLockV110UnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun tenRapidThermalReadsInvokeHeadroomProviderOnlyOnceAndPreventRateLimitNanStorm() {
        var nowMs = 10_000L
        var headroomCalls = 0
        var lastHeadroomCallMs = Long.MIN_VALUE
        val cache = ThermalTelemetryCache(clockMs = { nowMs })

        // Simulate Android's strict 10-second rate limit: returning NaN if called again < 10_000 ms later!
        val simulatedAndroidHeadroom: (Int) -> Float = { forecastSec ->
            assertEquals(30, forecastSec)
            headroomCalls++
            val delta = if (lastHeadroomCallMs == Long.MIN_VALUE) Long.MAX_VALUE else nowMs - lastHeadroomCallMs
            lastHeadroomCallMs = nowMs
            if (delta < 10_000L) Float.NaN else 0.42f
        }

        // 10 rapid reads (0 ms .. 900 ms apart) must hit the OS headroom provider EXACTLY ONCE!
        for (i in 0 until 10) {
            nowMs = 10_000L + i * 100L
            val reading = cache.read(
                statusProvider = { PowerManager.THERMAL_STATUS_NONE },
                headroomProvider = simulatedAndroidHeadroom,
            )
            assertEquals(0.42f, reading.headroom30s!!, 1e-4f)
            assertEquals(i > 0, reading.usedCachedHeadroom)
            assertFalse(reading.usedStatusFallback)
        }
        assertEquals("10 rapid reads must call getThermalHeadroom(30) only ONCE", 1, headroomCalls)

        // Still cached at +10_999 ms (strictly > 10 s Android rate limit window!)
        nowMs = 20_999L
        val stillCached = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = simulatedAndroidHeadroom,
        )
        assertEquals(1, headroomCalls)
        assertEquals(0.42f, stillCached.headroom30s!!, 1e-4f)
        assertTrue(stillCached.usedCachedHeadroom)

        // At +11_000 ms TTL expiry, invokes provider safely (>= 10 s elapsed -> no NaN!)
        nowMs = 21_000L
        val refreshed = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = simulatedAndroidHeadroom,
        )
        assertEquals(2, headroomCalls)
        assertEquals(0.42f, refreshed.headroom30s!!, 1e-4f)
        assertFalse(refreshed.usedCachedHeadroom)
    }

    @Test
    fun thermalStatusRefreshesIndependentlyWithin1500MsAndEscalatesOverCachedHeadroom() {
        var nowMs = 1_000L
        var status = PowerManager.THERMAL_STATUS_NONE
        var statusCalls = 0
        var headroomCalls = 0
        val cache = ThermalTelemetryCache(clockMs = { nowMs })

        // t=1_000: cool reading cached for 11 s
        val r0 = cache.read(
            statusProvider = { statusCalls++; status },
            headroomProvider = { headroomCalls++; 0.35f },
        )
        assertEquals(PowerManager.THERMAL_STATUS_NONE, r0.thermalStatus)
        assertEquals(0.35f, r0.headroom30s!!, 1e-4f)
        assertEquals(1, statusCalls)
        assertEquals(1, headroomCalls)

        // t=2_500 (+1,500 ms): status escalates to MODERATE while headroom stays cached -> escalates >= 0.85f!
        nowMs = 2_500L
        status = PowerManager.THERMAL_STATUS_MODERATE
        val r1 = cache.read(
            statusProvider = { statusCalls++; status },
            headroomProvider = { headroomCalls++; 0.35f },
        )
        assertEquals(2, statusCalls)
        assertEquals("Headroom must remain cached inside 11 s TTL", 1, headroomCalls)
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, r1.thermalStatus)
        assertTrue("MODERATE status must escalate effective headroom >= 0.85f", r1.headroom30s!! >= 0.85f)
        assertTrue(r1.usedStatusFallback)

        // t=4_000 (+1,500 ms): status escalates to SEVERE -> immediately escalates >= 1.0f!
        nowMs = 4_000L
        status = PowerManager.THERMAL_STATUS_SEVERE
        val r2 = cache.read(
            statusProvider = { statusCalls++; status },
            headroomProvider = { headroomCalls++; 0.35f },
        )
        assertEquals(3, statusCalls)
        assertEquals(1, headroomCalls)
        assertEquals(PowerManager.THERMAL_STATUS_SEVERE, r2.thermalStatus)
        assertTrue("SEVERE status must escalate effective headroom >= 1.0f", r2.headroom30s!! >= 1.0f)
    }

    @Test
    fun nanAndNegativeHeadroomNeverCollapseToZeroAndFallBackConservatively() {
        var nowMs = 5_000L
        val cache = ThermalTelemetryCache(clockMs = { nowMs })

        // 1. Initial NaN with THERMAL_STATUS_NONE -> null (NEVER 0.0f!)
        val nanNone = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = { Float.NaN },
        )
        assertNull("Unknown/NaN headroom on NONE must stay null, never 0.0f", nanNone.headroom30s)
        assertTrue(nanNone.usedStatusFallback)

        // 2. Negative headroom (-1.0f) on MODERATE -> conservative >= 0.85f (never 0.0f!)
        nowMs = 20_000L
        val negModerate = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_MODERATE },
            headroomProvider = { -1.0f },
        )
        assertNotNull(negModerate.headroom30s)
        assertTrue(negModerate.headroom30s!! >= 0.85f)

        // 3. NaN on SEVERE -> conservative >= 1.0f (never 0.0f!)
        nowMs = 35_000L
        val nanSevere = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_SEVERE },
            headroomProvider = { Float.NaN },
        )
        assertNotNull(nanSevere.headroom30s)
        assertTrue(nanSevere.headroom30s!! >= 1.0f)

        // 4. Valid headroom (0.72f) followed by NaN after 11 s TTL -> falls back to last valid 0.72f (never 0.0f!)
        nowMs = 50_000L
        val valid = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = { 0.72f },
        )
        assertEquals(0.72f, valid.headroom30s!!, 1e-4f)

        nowMs = 65_000L
        val afterNan = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = { Float.NaN },
        )
        assertEquals(0.72f, afterNan.headroom30s!!, 1e-4f)
        assertTrue(afterNan.usedStatusFallback)
    }

    @Test
    fun imageOrchestratorPolicyNeverTreatsNanOrNegativeHeadroomAsCoolZero() {
        // NaN with THERMAL_STATUS_NONE must NOT return ALLOW_RENDER_WITH_ONE_RETRY (must be conservative NO_RETRY)
        val nanSnap = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = Float.NaN,
            batteryPercent = 90,
            isCharging = true,
        )
        assertNull(nanSnap.headroom30sOrNull)
        assertFalse(nanSnap.headroomAvailable)
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(nanSnap, retriesUsed = 0),
        )

        // Negative headroom is also rejected conservatively (never treated as 0.0f cool)
        val negSnap = nanSnap.copy(thermalHeadroom30s = -0.5f, headroomAvailable = false)
        assertNull(negSnap.headroom30sOrNull)
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(negSnap, retriesUsed = 0),
        )

        // NaN on SEVERE still defers immediately
        val nanSevere = nanSnap.copy(thermalStatus = PowerManager.THERMAL_STATUS_SEVERE)
        assertEquals(
            ThermalRetryPolicy.DEFER_OVERHEATED,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(nanSevere, retriesUsed = 0),
        )
    }

    @Test
    fun api35CalibratedHeadroomThresholdsAreCachedOnceAndRespectedByPolicyAndGate() {
        var nowMs = 1_000L
        var thresholdsCalls = 0
        val cache = ThermalTelemetryCache(clockMs = { nowMs })
        val api35Map = mapOf(
            PowerManager.THERMAL_STATUS_MODERATE to 0.74f,
            PowerManager.THERMAL_STATUS_SEVERE to 0.92f,
        )

        val r1 = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = { 0.93f },
            thresholdsProvider = { thresholdsCalls++; api35Map },
        )
        nowMs = 20_000L
        val r2 = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = { 0.75f },
            thresholdsProvider = { thresholdsCalls++; api35Map },
        )
        assertEquals("API 35+ thresholds must be queried and cached ONCE", 1, thresholdsCalls)
        assertEquals(0.92f, r1.thresholds.severeThreshold, 1e-4f)
        assertEquals(0.74f, r1.thresholds.moderateThreshold, 1e-4f)
        assertEquals(0.92f, r2.thresholds.severeThreshold, 1e-4f)

        // Policy honors calibrated severeThreshold=0.92f (0.93f defers even though < 1.0f!)
        val calibratedSevereSnap = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = 0.93f,
            batteryPercent = 85,
            isCharging = false,
            severeHeadroomThreshold = r1.thresholds.severeThreshold,
            moderateHeadroomThreshold = r1.thresholds.moderateThreshold,
            reopenHeadroomThreshold = r1.thresholds.moderateThreshold,
        )
        assertEquals(
            ThermalRetryPolicy.DEFER_OVERHEATED,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(calibratedSevereSnap, retriesUsed = 0),
        )

        // EarnedRecoveryThermalGate respects calibrated severe=0.92f and reopen=0.74f
        var gateClock = 10_000L
        val gate = EarnedRecoveryThermalGate(clockMs = { gateClock })
        val blocked = gate.evaluate(
            ThermalGateSample(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                headroom30s = 0.93f,
                sampledAtMs = gateClock,
                severeThreshold = 0.92f,
                reopenThreshold = 0.74f,
            ),
            nowMs = gateClock,
        )
        assertFalse("0.93f must block under calibrated severeThreshold=0.92f", blocked.allowHeavyStage)
        assertEquals("thermal_pressure", blocked.blockedReason)

        // 0.78f is above calibrated reopenThreshold=0.74f -> stays in hysteresis_deadband!
        gateClock += 1_000L
        val deadband = gate.evaluate(
            ThermalGateSample(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                headroom30s = 0.78f,
                sampledAtMs = gateClock,
                severeThreshold = 0.92f,
                reopenThreshold = 0.74f,
            ),
            nowMs = gateClock,
        )
        assertFalse(deadband.allowHeavyStage)
        assertEquals("hysteresis_deadband", deadband.blockedReason)

        // Sustained <= 0.74f for 5,000 ms reopens cleanly!
        repeat(6) { step ->
            gateClock += 1_000L
            val dec = gate.evaluate(
                ThermalGateSample(
                    thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                    headroom30s = 0.73f,
                    sampledAtMs = gateClock,
                    severeThreshold = 0.92f,
                    reopenThreshold = 0.74f,
                ),
                nowMs = gateClock,
            )
            if (step < 5) {
                assertFalse(dec.allowHeavyStage)
            } else {
                assertTrue("Sustained <= 0.74f for 5 s must reopen gate", dec.allowHeavyStage)
            }
        }

        // Pre-API 35 / null / malformed threshold map falls back cleanly to (1.0f, 0.80f)
        val fallback = ThermalHeadroomThresholds.fromAndroidThresholdMap(null)
        assertEquals(1.0f, fallback.severeThreshold, 1e-4f)
        assertEquals(0.80f, fallback.moderateThreshold, 1e-4f)
        val malformed = ThermalHeadroomThresholds.fromAndroidThresholdMap(
            mapOf(
                PowerManager.THERMAL_STATUS_SEVERE to Float.NaN,
                PowerManager.THERMAL_STATUS_MODERATE to -2.0f,
            ),
        )
        assertEquals(1.0f, malformed.severeThreshold, 1e-4f)
        assertEquals(0.80f, malformed.moderateThreshold, 1e-4f)
    }

    @Test
    fun hardwareLeaseSchedulerReusesSingleThermalSnapshotPerStageWithZeroBackToBackDoubleCalls() = runTest {
        var thermalReadCalls = 0
        var clockNs = 10_000_000_000L
        val executor = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery(): ThermalAndBatterySnapshot {
                thermalReadCalls++
                return ThermalAndBatterySnapshot(
                    thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                    thermalHeadroom30s = 0.45f,
                    batteryPercent = 85,
                    isCharging = false,
                )
            }

            override fun readMemAvailableMb(): Long = 6_000L
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun runLlmStage(
                stage: AgentStage.LlmStage,
                messages: List<WireChatMessage>,
                blackboard: PipelineBlackboard,
            ): String = ""

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = jobs.map { j ->
                ImageRenderSlotResult(slotId = j.slotId, success = true, savedMediaRef = "out.png")
            }
        }

        val scheduler = HardwareLeaseScheduler(executor = executor, clockNs = { clockNs })
        val stage = AgentStage.ImageT2iStage(
            stageId = "render_once",
            stepTitleEn = "Render",
            stepTitleAr = "رسم",
            slotsProvider = {
                listOf(
                    ImageRenderJob(
                        slotId = "slot1",
                        prompt = "calm desert sunset",
                        aspectRatio = "1:1",
                        width = 512,
                        height = 512,
                        steps = 4,
                        seed = 1L,
                    ),
                )
            },
        )
        val result = scheduler.run(
            stages = listOf(stage),
            blackboard = PipelineBlackboard(
                runId = 77L,
                userPrompt = "test",
                isIncognito = false,
                isArabicUi = false,
            ),
        )
        assertTrue("Stage run should succeed: ${result.errorMessage}", result.success)
        assertEquals(
            "HardwareLeaseScheduler must read thermal telemetry ONCE per stage (never back-to-back <1 ms!)",
            1,
            thermalReadCalls,
        )
    }

    @Test
    fun play2026WakeLockPolicyReleasesWhenIdleOnBatteryAndHoldsOnlyWhenBusyOrCharging() {
        assertFalse("apiHubKeepAwake MUST default false", HarmonyPreferences.DEFAULT_API_HUB_KEEP_AWAKE)

        // Stopped engine: NEVER holds PARTIAL_WAKE_LOCK under any combination
        for (keepAwake in listOf(false, true)) {
            for (busy in listOf(false, true)) {
                for (charging in listOf(false, true)) {
                    assertFalse(
                        ApiHubConfig.shouldHoldPartialWakeLock(
                            engineRunning = false,
                            apiHubKeepAwakeEnabled = keepAwake,
                            isBusy = busy,
                            isCharging = charging,
                        ),
                    )
                }
            }
        }

        // Running + idle + ON BATTERY: NEVER holds PARTIAL_WAKE_LOCK (even if apiHubKeepAwake=true!)
        assertFalse(
            ApiHubConfig.shouldHoldPartialWakeLock(
                engineRunning = true,
                apiHubKeepAwakeEnabled = false,
                isBusy = false,
                isCharging = false,
            ),
        )
        assertFalse(
            "Idle on battery MUST release partial wake lock (Play March 1, 2026 policy)",
            ApiHubConfig.shouldHoldPartialWakeLock(
                engineRunning = true,
                apiHubKeepAwakeEnabled = true,
                isBusy = false,
                isCharging = false,
            ),
        )

        // Running + actively busy (inference / handoff): ALWAYS held (battery or charging)
        assertTrue(
            ApiHubConfig.shouldHoldPartialWakeLock(
                engineRunning = true,
                apiHubKeepAwakeEnabled = false,
                isBusy = true,
                isCharging = false,
            ),
        )
        assertTrue(
            ApiHubConfig.shouldHoldPartialWakeLock(
                engineRunning = true,
                apiHubKeepAwakeEnabled = false,
                isBusy = true,
                isCharging = true,
            ),
        )

        // Running + idle + charging: held ONLY when user explicitly enabled apiHubKeepAwake
        assertFalse(
            ApiHubConfig.shouldHoldPartialWakeLock(
                engineRunning = true,
                apiHubKeepAwakeEnabled = false,
                isBusy = false,
                isCharging = true,
            ),
        )
        assertTrue(
            ApiHubConfig.shouldHoldPartialWakeLock(
                engineRunning = true,
                apiHubKeepAwakeEnabled = true,
                isBusy = false,
                isCharging = true,
            ),
        )

        // Source verification: HarmonyEngineService checks charging state & cleans up on idle/stop/destroy
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(svcSrc.contains("private fun isDeviceCharging(): Boolean"))
        assertTrue(svcSrc.contains("isCharging = charging"))
        assertTrue(svcSrc.contains("releaseWakeLock()"))
        assertTrue(svcSrc.contains("apiHubKeepAwake = false"))
    }
}
