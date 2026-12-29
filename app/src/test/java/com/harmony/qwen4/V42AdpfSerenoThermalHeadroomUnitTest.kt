// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.DiagnosticReportBuilder
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.OsPolicyDiagnosticsSnapshot
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AdpfPlatformBackend
import com.harmony.qwen4.engine.AdpfSessionHandle
import com.harmony.qwen4.engine.AdpfWorkDurationController
import com.harmony.qwen4.engine.AdpfWorkDurationSample
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FastRpcProbeResult
import com.harmony.qwen4.engine.FastRpcRttTracker
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.LiveMemorySnapshot
import com.harmony.qwen4.engine.LlmRole
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.SerenoPacingDecision
import com.harmony.qwen4.engine.SerenoPacingTier
import com.harmony.qwen4.engine.SerenoThermalPacingController
import com.harmony.qwen4.engine.StageDirective
import com.harmony.qwen4.engine.SystemHealthHeadroomMonitor
import com.harmony.qwen4.engine.SystemHealthHeadroomProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pure-JVM unit & integration tests for v4.2 clean-room:
 * - Android 16 (API 36) `SystemHealthManager` CPU/GPU headroom monitor ([SystemHealthHeadroomMonitor])
 * - Android 12–16 ADPF `PerformanceHintManager` + `WorkDuration` + FastRPC wait-thread exclusion
 *   ([AdpfWorkDurationController])
 * - Hexagon CDSP FastRPC RTT telemetry & NPU thermal blind-spot detector ([FastRpcRttTracker])
 * - `SERENO` (*OSDI '26*) + `CORE`/`PowerBench` unified pacing governor ([SerenoThermalPacingController])
 * - Live wiring through [ImageOrchestrator], [EngineTelemetry], [FastRpcProbeResult],
 *   [HardwareLeaseScheduler], and [DiagnosticReportBuilder].
 */
class V42AdpfSerenoThermalHeadroomUnitTest {

    @Before
    fun resetSingletonsBefore() {
        SystemHealthHeadroomMonitor.shared.resetForTest()
        AdpfWorkDurationController.shared.resetForTest()
        FastRpcRttTracker.shared.resetForTest()
        SerenoThermalPacingController.shared.resetForTest()
    }

    @After
    fun resetSingletonsAfter() {
        SystemHealthHeadroomMonitor.shared.resetForTest()
        AdpfWorkDurationController.shared.resetForTest()
        FastRpcRttTracker.shared.resetForTest()
        SerenoThermalPacingController.shared.resetForTest()
    }

    // -------------------------------------------------------------------------
    // 1. Android 16 SystemHealthManager CPU & GPU Headroom Monitor
    // -------------------------------------------------------------------------

    private class FakeHeadroomProvider(
        override var isSupported: Boolean = true,
        var cpuInterval: Long = 1_000L,
        var gpuInterval: Long = 1_000L,
        var cpuRange: Pair<Int, Int>? = 500 to 10_000,
        var gpuRange: Pair<Int, Int>? = 500 to 10_000,
        var maxTids: Int = 5,
        var nextCpu: Float = 72.5f,
        var nextGpu: Float = 64.0f,
    ) : SystemHealthHeadroomProvider {
        var cpuReadCalls: Int = 0
        var gpuReadCalls: Int = 0
        var lastCpuWindowMs: Int = -1
        var lastGpuWindowMs: Int = -1
        var lastCpuTids: List<Int> = emptyList()

        override fun cpuMinIntervalMillis(): Long = cpuInterval
        override fun gpuMinIntervalMillis(): Long = gpuInterval
        override fun cpuWindowRangeMillis(): Pair<Int, Int>? = cpuRange
        override fun gpuWindowRangeMillis(): Pair<Int, Int>? = gpuRange
        override fun maxCpuTidsSize(): Int = maxTids

        override fun readCpuHeadroom(windowMillis: Int, tids: IntArray): Float {
            cpuReadCalls++
            lastCpuWindowMs = windowMillis
            lastCpuTids = tids.toList()
            return nextCpu
        }

        override fun readGpuHeadroom(windowMillis: Int): Float {
            gpuReadCalls++
            lastGpuWindowMs = windowMillis
            return nextGpu
        }
    }

    @Test
    fun systemHealthHeadroomReturnsUnsupportedNullOnPreApi36WithoutCollapsing() {
        var nowMs = 1_000L
        val monitor = SystemHealthHeadroomMonitor(clockMs = { nowMs })
        val provider = FakeHeadroomProvider(isSupported = false, nextCpu = 80f, nextGpu = 90f)

        val reading = monitor.read(provider)
        assertFalse(reading.apiSupported)
        assertNull(reading.cpuHeadroomPct)
        assertNull(reading.gpuHeadroomPct)
        assertNull(reading.minAvailableHeadroomPct)
        assertFalse(reading.isCpuSaturated(50f))
        assertFalse(reading.isGpuSaturated(50f))
        assertEquals(0, provider.cpuReadCalls)
        assertEquals(0, provider.gpuReadCalls)
    }

    @Test
    fun systemHealthHeadroomHonorsOsMinIntervalsAnd250msFloorIndependently() {
        var nowMs = 10_000L
        val monitor = SystemHealthHeadroomMonitor(clockMs = { nowMs })
        val provider = FakeHeadroomProvider(
            cpuInterval = 1_000L,
            gpuInterval = 0L, // broken HAL returning 0 must be floored to 250 ms
            nextCpu = 82.0f,
            nextGpu = 55.0f,
        )

        val r0 = monitor.read(provider)
        assertTrue(r0.apiSupported)
        assertEquals(82.0f, r0.cpuHeadroomPct!!, 0.001f)
        assertEquals(55.0f, r0.gpuHeadroomPct!!, 0.001f)
        assertEquals(55.0f, r0.minAvailableHeadroomPct!!, 0.001f)
        assertEquals(1_000L, r0.cpuMinIntervalMs)
        assertEquals(SystemHealthHeadroomMonitor.MIN_POLL_INTERVAL_FLOOR_MS, r0.gpuMinIntervalMs)
        assertFalse(r0.usedCachedCpu)
        assertFalse(r0.usedCachedGpu)
        assertEquals(1, provider.cpuReadCalls)
        assertEquals(1, provider.gpuReadCalls)

        // +150 ms: BOTH CPU (<1000 ms) and GPU (<250 ms floor) must stay cached
        nowMs += 150L
        provider.nextCpu = 20.0f
        provider.nextGpu = 30.0f
        val r1 = monitor.read(provider)
        assertTrue(r1.usedCachedCpu)
        assertTrue(r1.usedCachedGpu)
        assertEquals(1, provider.cpuReadCalls)
        assertEquals(1, provider.gpuReadCalls)
        assertEquals(82.0f, r1.cpuHeadroomPct!!, 0.001f)
        assertEquals(55.0f, r1.gpuHeadroomPct!!, 0.001f)

        // +200 ms (total +350 ms): GPU refreshes (>=250 ms), CPU still cached (<1000 ms)
        nowMs += 200L
        val r2 = monitor.read(provider)
        assertTrue(r2.usedCachedCpu)
        assertFalse(r2.usedCachedGpu)
        assertEquals(1, provider.cpuReadCalls)
        assertEquals(2, provider.gpuReadCalls)
        assertEquals(82.0f, r2.cpuHeadroomPct!!, 0.001f)
        assertEquals(30.0f, r2.gpuHeadroomPct!!, 0.001f)

        // +700 ms (total +1050 ms): CPU refreshes too
        nowMs += 700L
        val r3 = monitor.read(provider)
        assertFalse(r3.usedCachedCpu)
        assertFalse(r3.usedCachedGpu)
        assertEquals(2, provider.cpuReadCalls)
        assertEquals(3, provider.gpuReadCalls)
        assertEquals(20.0f, r3.cpuHeadroomPct!!, 0.001f)
    }

    @Test
    fun systemHealthHeadroomClampsWindowRangeAndFiltersAndCapsTids() {
        var nowMs = 5_000L
        val monitor = SystemHealthHeadroomMonitor(clockMs = { nowMs }, preferredWindowMs = 1_000)
        val provider = FakeHeadroomProvider(
            cpuRange = 200 to 750,
            gpuRange = 1_500 to 4_000,
            maxTids = 3,
        )

        monitor.read(
            provider = provider,
            activeWorkerTids = intArrayOf(10, -5, 0, 20, 30, 10, 40, 50),
            excludedFastRpcWaitTids = setOf(20),
        )

        assertEquals(750, provider.lastCpuWindowMs)
        assertEquals(1_500, provider.lastGpuWindowMs)
        assertEquals(listOf(10, 30, 40), provider.lastCpuTids)
    }

    @Test
    fun systemHealthHeadroomPreservesNanAndOutOfRangeAsNullAndExpiresStale() {
        var nowMs = 1_000L
        val monitor = SystemHealthHeadroomMonitor(
            clockMs = { nowMs },
            maxStalenessMs = 30_000L,
        )
        val provider = FakeHeadroomProvider(
            cpuInterval = 500L,
            gpuInterval = 500L,
            nextCpu = Float.NaN,
            nextGpu = -1.0f,
        )

        val r0 = monitor.read(provider)
        assertNull("NaN CPU headroom must stay null, never 0f or 100f", r0.cpuHeadroomPct)
        assertNull("Negative GPU headroom must stay null", r0.gpuHeadroomPct)

        nowMs += 1_000L
        provider.nextCpu = 105.0f
        provider.nextGpu = Float.POSITIVE_INFINITY
        val r1 = monitor.read(provider)
        assertNull(">100% CPU headroom must be rejected as null", r1.cpuHeadroomPct)
        assertNull("Inf GPU headroom must be rejected as null", r1.gpuHeadroomPct)

        // Valid boundary values 0.0f and 100.0f are accepted
        nowMs += 1_000L
        provider.nextCpu = 0.0f
        provider.nextGpu = 100.0f
        val r2 = monitor.read(provider)
        assertEquals(0.0f, r2.cpuHeadroomPct!!, 0.001f)
        assertEquals(100.0f, r2.gpuHeadroomPct!!, 0.001f)
        assertTrue(r2.isCpuSaturated(12.0f))
        assertFalse(r2.isGpuSaturated(10.0f))

        // Advance past 30 s staleness with provider returning NaN -> expired to null!
        nowMs += 30_000L
        provider.nextCpu = Float.NaN
        provider.nextGpu = Float.NaN
        val r3 = monitor.read(provider)
        assertNull("Expired CPU headroom must become null when fresh read is NaN", r3.cpuHeadroomPct)
        assertNull("Expired GPU headroom must become null when fresh read is NaN", r3.gpuHeadroomPct)
    }

    // -------------------------------------------------------------------------
    // 2. ADPF PerformanceHintManager + WorkDuration + FastRPC Wait Exclusion
    // -------------------------------------------------------------------------

    private class FakeAdpfSession : AdpfSessionHandle {
        val reportedSamples = mutableListOf<AdpfWorkDurationSample>()
        val targetUpdates = mutableListOf<Long>()
        val efficiencyUpdates = mutableListOf<Boolean>()
        val threadUpdates = mutableListOf<List<Int>>()
        var closed: Boolean = false

        override fun reportActualWorkDuration(sample: AdpfWorkDurationSample) {
            reportedSamples += sample
        }

        override fun updateTargetWorkDuration(targetDurationNs: Long) {
            targetUpdates += targetDurationNs
        }

        override fun setPreferPowerEfficiency(enabled: Boolean): Boolean {
            efficiencyUpdates += enabled
            return true
        }

        override fun setThreads(tids: IntArray): Boolean {
            threadUpdates += tids.toList()
            return true
        }

        override fun close() {
            closed = true
        }
    }

    private class FakeAdpfBackend(
        override val apiLevel: Int = 36,
        var preferredRateNs: Long = 16_000_000L,
        var sessionToReturn: FakeAdpfSession? = FakeAdpfSession(),
    ) : AdpfPlatformBackend {
        var createdTids: List<Int> = emptyList()
        var createdTargetNs: Long = 0L

        override fun getPreferredUpdateRateNanos(): Long = preferredRateNs

        override fun createHintSession(
            tids: IntArray,
            initialTargetWorkDurationNs: Long,
        ): AdpfSessionHandle? {
            createdTids = tids.toList()
            createdTargetNs = initialTargetWorkDurationNs
            return sessionToReturn
        }
    }

    @Test
    fun adpfControllerReportsWorkDurationThrottlesAndDiffGatesCleanly() {
        var nowNs = 100_000_000L
        val session = FakeAdpfSession()
        val backend = FakeAdpfBackend(preferredRateNs = 20_000_000L, sessionToReturn = session)
        val controller = AdpfWorkDurationController(clockNs = { nowNs })

        // Pre-start pending efficiency preference is applied immediately once session starts
        assertFalse(controller.setPreferPowerEfficiency(true))
        assertTrue(controller.start(backend, intArrayOf(11, 22), targetDurationNs = 33_333_333L))
        assertEquals(listOf(11, 22), backend.createdTids)
        assertEquals(listOf(true), session.efficiencyUpdates)

        // Repeated identical efficiency state is diff-gated (no extra Binder call)
        assertTrue(controller.setPreferPowerEfficiency(true))
        assertEquals(1, session.efficiencyUpdates.size)
        assertTrue(controller.setPreferPowerEfficiency(false))
        assertEquals(listOf(true, false), session.efficiencyUpdates)

        // Target work duration clamping [1 ms, 5 s] & diff-gating
        assertTrue(controller.updateTargetWorkDurationNs(500L)) // clamped to 1 ms
        assertEquals(listOf(AdpfWorkDurationController.MIN_TARGET_WORK_DURATION_NS), session.targetUpdates)
        assertTrue(controller.updateTargetWorkDurationNs(1_000_000L)) // identical clamped value -> diff-gated
        assertEquals(1, session.targetUpdates.size)
        assertTrue(controller.updateTargetWorkDurationNs(99_000_000_000L)) // clamped to 5 s
        assertEquals(AdpfWorkDurationController.MAX_TARGET_WORK_DURATION_NS, session.targetUpdates.last())

        // WorkDuration reporting with CPU/GPU clamping to total + rate throttling
        assertTrue(
            controller.reportWorkDuration(
                AdpfWorkDurationSample(
                    actualTotalDurationNs = 12_000_000L,
                    actualCpuDurationNs = 25_000_000L, // clamped to total
                    actualGpuDurationNs = 8_000_000L,
                    workPeriodStartTimestampNs = nowNs,
                ),
            ),
        )
        assertEquals(1, session.reportedSamples.size)
        assertEquals(12_000_000L, session.reportedSamples.first().actualCpuDurationNs)
        assertEquals(8_000_000L, session.reportedSamples.first().actualGpuDurationNs)

        // +5 ms (< 20 ms preferred update rate) -> throttled
        nowNs += 5_000_000L
        assertFalse(controller.reportWorkDuration(AdpfWorkDurationSample(actualTotalDurationNs = 10_000_000L)))
        assertEquals(1L, controller.snapshot().throttledSamplesCount)

        // forceImmediate bypasses rate limit
        assertTrue(
            controller.reportWorkDuration(
                AdpfWorkDurationSample(actualTotalDurationNs = 11_000_000L),
                forceImmediate = true,
            ),
        )
        assertEquals(2, session.reportedSamples.size)

        // +25 ms (>= 20 ms) -> accepted normally
        nowNs += 25_000_000L
        assertTrue(controller.reportStageDurationNs(nowNs - 9_000_000L, nowNs, cpuDurationNs = 4_000_000L, gpuDurationNs = 5_000_000L))
        assertEquals(3, session.reportedSamples.size)

        val snap = controller.snapshot()
        assertTrue(snap.active)
        assertEquals(36, snap.supportedApiLevel)
        assertEquals(3L, snap.reportedSamplesCount)
        assertEquals(1L, snap.throttledSamplesCount)
        assertEquals(5_000_000L, snap.lastReportedGpuNs)

        controller.close()
        assertTrue(session.closed)
        assertFalse(controller.snapshot().active)
    }

    @Test
    fun adpfControllerExcludesFastRpcWaitThreadsAndNeverSendsEmptyThreadArray() {
        val session = FakeAdpfSession()
        val backend = FakeAdpfBackend(sessionToReturn = session)
        val controller = AdpfWorkDurationController()

        assertTrue(controller.start(backend, intArrayOf(101, 102, 103)))
        assertEquals(listOf(101, 102, 103), controller.snapshot().trackedThreadIds)

        // Marking 102 as blocked inside FastRPC ioctl removes it from ADPF setThreads()
        assertTrue(controller.markFastRpcWaitThread(102, waiting = true))
        assertEquals(listOf(listOf(101, 103)), session.threadUpdates)
        assertEquals(listOf(101, 103), controller.snapshot().trackedThreadIds)
        assertEquals(listOf(102), controller.snapshot().excludedFastRpcWaitThreadIds)

        // Marking 101 as waiting leaves [103]
        assertTrue(controller.markFastRpcWaitThread(101, waiting = true))
        assertEquals(listOf(103), session.threadUpdates.last())

        // Marking the final thread 103 as waiting must NOT send an empty IntArray to Android OS
        assertTrue(controller.markFastRpcWaitThread(103, waiting = true))
        assertEquals(2, session.threadUpdates.size)
        assertEquals(listOf(101, 102, 103), controller.snapshot().excludedFastRpcWaitThreadIds)

        // When 102 wakes up from FastRPC, setThreads([102]) is immediately applied
        assertTrue(controller.markFastRpcWaitThread(102, waiting = false))
        assertEquals(listOf(102), session.threadUpdates.last())
        assertEquals(listOf(102), controller.snapshot().trackedThreadIds)
    }

    @Test
    fun adpfControllerHandlesNullOsSessionGracefully() {
        val backend = FakeAdpfBackend(sessionToReturn = null)
        val controller = AdpfWorkDurationController()

        assertFalse(controller.start(backend, intArrayOf(42)))
        assertFalse(controller.snapshot().active)
        assertFalse(controller.reportWorkDuration(AdpfWorkDurationSample(actualTotalDurationNs = 5_000_000L)))
        assertFalse(controller.updateTargetWorkDurationNs(20_000_000L))
        controller.close()
    }

    // -------------------------------------------------------------------------
    // 3. Hexagon CDSP FastRPC RTT Telemetry & Blind-Spot Detection
    // -------------------------------------------------------------------------

    @Test
    fun fastRpcRttTrackerAnchorsBaselineAndIgnoresSingleSampleJitter() {
        var nowMs = 1_000L
        val tracker = FastRpcRttTracker(clockMs = { nowMs })

        // Seed 3 healthy cool samples -> median baseline 8.0 ms
        tracker.recordSample(8.0, nowMs)
        nowMs += 100L
        tracker.recordSample(8.4, nowMs)
        nowMs += 100L
        val seeded = tracker.recordSample(7.6, nowMs)
        assertTrue(seeded.hasTelemetry)
        assertEquals(8.0, seeded.baselineRttMs, 0.01)
        assertFalse(seeded.npuThermalBlindSpotDetected)

        // Single scheduler-jitter spike must NOT latch NPU blind spot OR push baseline upward
        nowMs += 100L
        val jitter = tracker.recordSample(30.0, nowMs)
        assertFalse("Single spike must not latch blind spot", jitter.npuThermalBlindSpotDetected)
        assertEquals(8.0, jitter.baselineRttMs, 0.01)

        // Cooler sample tightens baseline slightly downward
        nowMs += 100L
        val cooler = tracker.recordSample(6.0, nowMs)
        assertTrue("Baseline may tighten downward on cooler run", cooler.baselineRttMs < 8.0)
        assertFalse(cooler.npuThermalBlindSpotDetected)
    }

    @Test
    fun fastRpcRttTrackerDetectsHexagonBlindSpotOnStreakAndRequiresHysteresisToClear() {
        var nowMs = 10_000L
        val tracker = FastRpcRttTracker(clockMs = { nowMs })

        repeat(3) {
            tracker.recordSample(8.0, nowMs)
            nowMs += 100L
        }

        // 3 consecutive elevated DSP FastRPC RTT samples (>= 1.65x & >= 4 ms delta) latch blind spot
        var snap = tracker.recordSample(24.0, nowMs)
        assertFalse("1st elevated sample should not latch yet", snap.npuThermalBlindSpotDetected)
        nowMs += 100L
        snap = tracker.recordSample(25.0, nowMs)
        assertFalse("2nd elevated sample should not latch yet", snap.npuThermalBlindSpotDetected)
        nowMs += 100L
        snap = tracker.recordSample(26.0, nowMs)
        assertTrue("3rd consecutive elevated sample must latch NPU blind spot", snap.npuThermalBlindSpotDetected)
        assertTrue(snap.p95RttMs >= 25.0)
        assertTrue(snap.spikeRatio >= 1.65)

        // Cool-down hysteresis: EWMA must drop <= 1.25x baseline for 3 consecutive cool samples
        repeat(8) {
            nowMs += 100L
            snap = tracker.recordSample(8.0, nowMs)
        }
        assertFalse("Sustained cool samples must clear NPU blind-spot latch", snap.npuThermalBlindSpotDetected)
    }

    @Test
    fun fastRpcRttTrackerRejectsInvalidSamplesAndExpiresStaleWindow() {
        var nowMs = 1_000L
        val tracker = FastRpcRttTracker(clockMs = { nowMs }, maxStalenessMs = 60_000L)

        assertFalse(tracker.recordSample(Double.NaN, nowMs).hasTelemetry)
        assertFalse(tracker.recordSample(Double.POSITIVE_INFINITY, nowMs).hasTelemetry)
        assertFalse(tracker.recordSample(0.0, nowMs).hasTelemetry)
        assertFalse(tracker.recordSample(-4.5, nowMs).hasTelemetry)
        assertFalse(tracker.recordSample(65_000.0, nowMs).hasTelemetry)

        tracker.recordSample(9.5, nowMs)
        assertTrue(tracker.snapshot(nowMs + 10_000L).hasTelemetry)

        // After 60_001 ms telemetry expires cleanly
        val expired = tracker.snapshot(nowMs + 60_001L)
        assertFalse(expired.hasTelemetry)
        assertFalse(expired.npuThermalBlindSpotDetected)
    }

    @Test
    fun engineTelemetryAndFastRpcProbeJsonFeedSharedFastRpcTracker() {
        val probe = FastRpcProbeResult.fromJson(
            """{"ok":true,"stage":"done","ping_ok":true,"ping_rtt_ms":7.5,"vtcm_mb":8.0,"dma40_ok":true}""",
        )
        assertEquals(7.5, probe.pingRttMs, 0.001)

        val t1 = EngineTelemetry.fromJson(
            """{"status":"ok","running":true,"backend":"hexagon-v81","fastrpc_rtt_ms":7.8,"fastrpc_p95_ms":8.9,"adpf_active":true}""",
        )
        assertEquals(7.8, t1.fastRpcRttMs, 0.001)
        assertEquals(8.9, t1.fastRpcP95Ms, 0.001)
        assertTrue(t1.adpfActive)

        val t2 = EngineTelemetry.fromJson(
            """{"status":"ok","running":true,"backend":"hexagon-v81","dsp_roundtrip_ms":7.4}""",
        )
        assertEquals(7.4, t2.fastRpcRttMs, 0.001)

        val sharedSnap = FastRpcRttTracker.shared.snapshot()
        assertTrue(sharedSnap.hasTelemetry)
        assertEquals(3L, sharedSnap.sampleCount)
        assertEquals(7.5, sharedSnap.baselineRttMs, 0.01)
    }

    // -------------------------------------------------------------------------
    // 4. SERENO Unified Thermal + Compute Headroom + FastRPC Pacing Governor
    // -------------------------------------------------------------------------

    @Test
    fun serenoEvaluatesAllFourTiersAndRespectsNpuBlindSpotAndComputeHeadroom() {
        val pacer = SerenoThermalPacingController()
        val nominal = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = 0.25f,
            batteryPercent = 85,
            isCharging = false,
            cpuHeadroomPct = 78.0f,
            gpuHeadroomPct = 82.0f,
        )

        // 1. Nominal -> FULL_PERFORMANCE
        val dFull = pacer.evaluate(nominal)
        assertEquals(SerenoPacingTier.FULL_PERFORMANCE, dFull.tier)
        assertFalse(dFull.preferPowerEfficiency)
        assertEquals(0L, dFull.yieldGapMs)
        assertEquals(8, dFull.recommendedSpeculativeMaxK)
        assertTrue(dFull.allowAutoRetry)
        assertFalse(dFull.deferHeavyStage)

        // 2. Tight CPU headroom (20% <= 25%) -> BALANCED_EFFICIENT
        val dTightCpu = pacer.evaluate(nominal.copy(cpuHeadroomPct = 20.0f))
        assertEquals(SerenoPacingTier.BALANCED_EFFICIENT, dTightCpu.tier)
        assertTrue(dTightCpu.preferPowerEfficiency)
        assertEquals(1L, dTightCpu.yieldGapMs)
        assertEquals(6, dTightCpu.recommendedSpeculativeMaxK)
        assertTrue(dTightCpu.allowAutoRetry)

        // 3. Low battery (< MIN_BATTERY_FOR_RETRY_PCT=15% discharging) -> BALANCED_EFFICIENT; charging stays full
        val dLowBat = pacer.evaluate(nominal.copy(batteryPercent = 14, isCharging = false))
        assertEquals(SerenoPacingTier.BALANCED_EFFICIENT, dLowBat.tier)
        assertTrue(dLowBat.preferPowerEfficiency)
        assertEquals(
            SerenoPacingTier.FULL_PERFORMANCE,
            pacer.evaluate(nominal.copy(batteryPercent = 10, isCharging = true)).tier,
        )

        // 4. Critically saturated GPU headroom (8% <= 10%) -> THERMAL_STEP_DOWN + no auto-retry
        val gpuSatSnap = nominal.copy(gpuHeadroomPct = 8.0f)
        val dGpuSat = pacer.evaluate(gpuSatSnap)
        assertEquals(SerenoPacingTier.THERMAL_STEP_DOWN, dGpuSat.tier)
        assertEquals(512, dGpuSat.recommendedMaxImageDim)
        assertEquals(2L, dGpuSat.yieldGapMs)
        assertFalse(dGpuSat.allowAutoRetry)
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(gpuSatSnap, retriesUsed = 0),
        )

        // 5. Hexagon NPU FastRPC blind spot on COOL skin sensor -> THERMAL_STEP_DOWN!
        val blindSpotCool = nominal.copy(npuBlindSpotActive = true)
        val dBlindCool = pacer.evaluate(blindSpotCool)
        assertEquals(SerenoPacingTier.THERMAL_STEP_DOWN, dBlindCool.tier)
        assertTrue(dBlindCool.npuThermalBlindSpotTriggered)
        assertEquals(512, dBlindCool.recommendedMaxImageDim)
        assertFalse(dBlindCool.allowAutoRetry)
        assertFalse(dBlindCool.deferHeavyStage)
        assertEquals(
            PowerManager.THERMAL_STATUS_MODERATE,
            dBlindCool.effectiveEngineThermalStatus(PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            PowerManager.THERMAL_STATUS_LIGHT,
            dTightCpu.effectiveEngineThermalStatus(PowerManager.THERMAL_STATUS_NONE),
        )
        assertEquals(
            PowerManager.THERMAL_STATUS_CRITICAL,
            dBlindCool.effectiveEngineThermalStatus(PowerManager.THERMAL_STATUS_CRITICAL),
        )
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(blindSpotCool, retriesUsed = 0),
        )

        // 6. Hexagon NPU FastRPC blind spot + MODERATE thermal -> CRITICAL_DEFER / DEFER_OVERHEATED!
        val blindSpotWarm = nominal.copy(
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            thermalHeadroom30s = 0.85f,
            npuBlindSpotActive = true,
        )
        val dBlindWarm = pacer.evaluate(blindSpotWarm)
        assertEquals(SerenoPacingTier.CRITICAL_DEFER, dBlindWarm.tier)
        assertTrue(dBlindWarm.deferHeavyStage)
        assertEquals(
            ThermalRetryPolicy.DEFER_OVERHEATED,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(blindSpotWarm, retriesUsed = 0),
        )

        // 7. Unavailable NaN compute headroom on cool phone does NOT falsely restrict retries
        val nanCompute = nominal.copy(cpuHeadroomPct = Float.NaN, gpuHeadroomPct = Float.NaN)
        assertEquals(
            ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY,
            ImageOrchestrator.evaluateThermalAndBatteryPolicy(nanCompute, retriesUsed = 0),
        )
    }

    // -------------------------------------------------------------------------
    // 5. HardwareLeaseScheduler End-to-End Integration (ADPF + SERENO + FastRPC)
    // -------------------------------------------------------------------------

    private class SerenoFakeLeaseExecutor(
        var thermalSnapshot: ThermalAndBatterySnapshot = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = 0.25f,
            batteryPercent = 85,
            isCharging = false,
            cpuHeadroomPct = 80.0f,
            gpuHeadroomPct = 80.0f,
        ),
        private val onWorkTickNs: (Long) -> Unit = {},
    ) : HardwareLeaseExecutor {
        val capturedImageJobs = mutableListOf<ImageRenderJob>()
        var llmCalls: Int = 0

        override fun readThermalAndBattery(): ThermalAndBatterySnapshot = thermalSnapshot

        override fun readLiveMemorySnapshot(): LiveMemorySnapshot =
            LiveMemorySnapshot.fromMb(memTotalMb = 12_288L, memAvailMb = 7_500L)

        override fun readMemAvailableMb(): Long = 7_500L

        override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true

        override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true

        override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true

        override suspend fun runLlmStage(
            stage: AgentStage.LlmStage,
            messages: List<WireChatMessage>,
            blackboard: PipelineBlackboard,
        ): String {
            llmCalls++
            onWorkTickNs(25_000_000L)
            return "ok"
        }

        override suspend fun runEphemeralImageBatch(
            jobs: List<ImageRenderJob>,
            blackboard: PipelineBlackboard,
            onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
        ): List<ImageRenderSlotResult> {
            capturedImageJobs += jobs
            onWorkTickNs(40_000_000L)
            return jobs.map { j ->
                ImageRenderSlotResult(slotId = j.slotId, success = true)
            }
        }
    }

    @Test
    fun schedulerReportsAdpfWorkDurationSetsPowerEfficiencyAndYieldsBetweenStages() = runBlocking {
        var nowNs = 1_000_000_000L
        val adpfSession = FakeAdpfSession()
        val adpfBackend = FakeAdpfBackend(preferredRateNs = 10_000_000L, sessionToReturn = adpfSession)
        val adpfCtrl = AdpfWorkDurationController(clockNs = { nowNs })
        assertTrue(adpfCtrl.start(adpfBackend, intArrayOf(501, 502)))

        val yields = mutableListOf<Long>()
        val exec = SerenoFakeLeaseExecutor(
            thermalSnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
                thermalHeadroom30s = 0.70f,
                batteryPercent = 70,
                isCharging = false,
                cpuHeadroomPct = 22.0f,
                gpuHeadroomPct = 40.0f,
            ),
            onWorkTickNs = { deltaNs -> nowNs += deltaNs },
        )
        val scheduler = HardwareLeaseScheduler(
            executor = exec,
            clockNs = { nowNs },
            serenoPacer = SerenoThermalPacingController(),
            adpfController = adpfCtrl,
            fastRpcRttTracker = FastRpcRttTracker(clockMs = { nowNs / 1_000_000L }),
            cooperativeYield = { ms -> yields += ms },
        )

        val stages = listOf(
            AgentStage.LlmStage(
                stageId = "draft_prompt",
                stepTitleEn = "Drafting",
                stepTitleAr = "صياغة",
                role = LlmRole.PROMPT_ARCHITECT,
                buildMessages = { emptyList() },
                onComplete = { _, _ -> StageDirective.Continue },
            ),
            AgentStage.ImageT2iStage(
                stageId = "render_1",
                stepTitleEn = "Rendering",
                stepTitleAr = "رسم",
                slotsProvider = { listOf(ImageRenderJob(prompt = "Desert oasis", width = 1024, height = 1024)) },
            ),
        )
        val bb = PipelineBlackboard(scheduler.nextRunId(), "Desert oasis", isIncognito = false, isArabicUi = false)
        val res = scheduler.run(stages, bb)

        assertTrue(res.success)
        assertEquals(listOf(true), adpfSession.efficiencyUpdates)
        assertEquals("Expected 2 ADPF WorkDuration samples (LLM + Image)", 2, adpfSession.reportedSamples.size)
        assertEquals(0L, adpfSession.reportedSamples[0].actualGpuDurationNs)
        assertTrue("Image stage must report GPU duration", adpfSession.reportedSamples[1].actualGpuDurationNs >= 40_000_000L)
        assertEquals("Expected 1 inter-stage cooperative yield of 1 ms", listOf(1L), yields)
        val recordedDecision = bb.extras[HardwareLeaseScheduler.EXTRA_SERENO_PACING_DECISION] as? SerenoPacingDecision
        assertNotNull(recordedDecision)
        assertEquals(SerenoPacingTier.BALANCED_EFFICIENT, recordedDecision?.tier)
        assertEquals(true, bb.extras[HardwareLeaseScheduler.EXTRA_SERENO_PREFER_EFFICIENCY])
        // BALANCED_EFFICIENT keeps requested 1024x1024 untouched (only THERMAL_STEP_DOWN clamps)
        assertEquals(1024, exec.capturedImageJobs.single().width)
        assertEquals(1024, exec.capturedImageJobs.single().height)
    }

    @Test
    fun schedulerStepsDownImageResolutionAndSkipsOptionalStageOnNpuFastRpcBlindSpot() = runBlocking {
        var nowNs = 5_000_000_000L
        val tracker = FastRpcRttTracker(clockMs = { nowNs / 1_000_000L })
        // Seed healthy baseline (8 ms) then trigger 3-sample NPU blind spot (26 ms) while skin sensor stays NONE!
        repeat(3) {
            tracker.recordSample(8.0, nowNs / 1_000_000L)
            nowNs += 100_000_000L
        }
        repeat(3) {
            tracker.recordSample(26.0, nowNs / 1_000_000L)
            nowNs += 100_000_000L
        }
        assertTrue(tracker.snapshot(nowNs / 1_000_000L).npuThermalBlindSpotDetected)

        val yields = mutableListOf<Long>()
        val exec = SerenoFakeLeaseExecutor(
            thermalSnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                thermalHeadroom30s = 0.25f,
                batteryPercent = 90,
                isCharging = false,
            ),
            onWorkTickNs = { deltaNs -> nowNs += deltaNs },
        )
        val scheduler = HardwareLeaseScheduler(
            executor = exec,
            clockNs = { nowNs },
            serenoPacer = SerenoThermalPacingController(),
            adpfController = AdpfWorkDurationController(clockNs = { nowNs }),
            fastRpcRttTracker = tracker,
            cooperativeYield = { ms -> yields += ms },
        )

        val stages = listOf(
            AgentStage.ImageT2iStage(
                stageId = "render_hd",
                stepTitleEn = "Rendering",
                stepTitleAr = "رسم",
                slotsProvider = {
                    listOf(
                        ImageRenderJob(slotId = "sq", prompt = "Square", aspectRatio = "1:1", width = 1024, height = 1024),
                        ImageRenderJob(slotId = "wide", prompt = "Wide", aspectRatio = "16:9", width = 1280, height = 720),
                    )
                },
            ),
            AgentStage.LlmStage(
                stageId = "optional_refine",
                stepTitleEn = "Refining",
                stepTitleAr = "تحسين",
                role = LlmRole.CRITIC_TEXT,
                optionalSkippable = true,
                buildMessages = { emptyList() },
                onComplete = { _, _ -> StageDirective.Continue },
            ),
        )
        val bb = PipelineBlackboard(scheduler.nextRunId(), "Test", isIncognito = false, isArabicUi = false)
        val res = scheduler.run(stages, bb)

        assertTrue(res.success)
        assertEquals(2, exec.capturedImageJobs.size)
        // 1024x1024 -> 512x512; 1280x720 (16:9) -> 672x384 (trained 512-tier bucket)
        assertEquals(512, exec.capturedImageJobs[0].width)
        assertEquals(512, exec.capturedImageJobs[0].height)
        assertEquals(672, exec.capturedImageJobs[1].width)
        assertEquals(384, exec.capturedImageJobs[1].height)
        assertTrue("Optional stage must be skipped under NPU blind spot step-down", "optional_refine" in res.skippedStageIds)
        assertEquals(listOf(2L), yields)
        assertEquals(512, bb.extras[HardwareLeaseScheduler.EXTRA_SERENO_MAX_IMAGE_DIM])
    }

    @Test
    fun schedulerDefersEphemeralImageOnNpuBlindSpotCombinedWithModerateThermal() = runBlocking {
        var nowNs = 2_000_000_000L
        val tracker = FastRpcRttTracker(clockMs = { nowNs / 1_000_000L })
        repeat(3) { tracker.recordSample(8.0, nowNs / 1_000_000L); nowNs += 50_000_000L }
        repeat(3) { tracker.recordSample(28.0, nowNs / 1_000_000L); nowNs += 50_000_000L }

        val exec = SerenoFakeLeaseExecutor(
            thermalSnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
                thermalHeadroom30s = 0.85f,
                batteryPercent = 80,
                isCharging = false,
            ),
        )
        val scheduler = HardwareLeaseScheduler(
            executor = exec,
            clockNs = { nowNs },
            serenoPacer = SerenoThermalPacingController(),
            adpfController = AdpfWorkDurationController(clockNs = { nowNs }),
            fastRpcRttTracker = tracker,
        )
        val stage = AgentStage.ImageT2iStage(
            stageId = "render_blocked",
            stepTitleEn = "Rendering",
            stepTitleAr = "رسم",
            slotsProvider = { listOf(ImageRenderJob(prompt = "Mountain", width = 1024, height = 1024)) },
        )
        val res = scheduler.run(listOf(stage), PipelineBlackboard(scheduler.nextRunId(), "Mountain", false, false))

        assertFalse(res.success)
        assertTrue(res.deferredThermal)
        assertEquals(ImageGenPhase.DEFERRED_THERMAL, res.abortedPhase)
        assertTrue(exec.capturedImageJobs.isEmpty())
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)
    }

    // -------------------------------------------------------------------------
    // 6. DiagnosticReportBuilder Zero-PII ADPF / Headroom / SERENO Rendering
    // -------------------------------------------------------------------------

    @Test
    fun diagnosticReportFormatsAdpfHeadroomAndSerenoFastRpcWithoutPii() {
        val policy = OsPolicyDiagnosticsSnapshot(
            ignoringBatteryOptimizations = true,
            dataSaverStatus = "DISABLED",
            notificationsEnabled = true,
            cpuHeadroomPct = 68.5f,
            gpuHeadroomPct = 54.0f,
            adpfActive = true,
            adpfPreferPowerEfficiency = true,
            adpfTrackedThreads = 4,
            adpfExcludedFastRpcWaitThreads = 1,
            fastRpcEwmaRttMs = 14.25,
            fastRpcBaselineRttMs = 8.10,
            fastRpcP95RttMs = 19.40,
            npuThermalBlindSpotActive = true,
            serenoPacingTier = SerenoPacingTier.THERMAL_STEP_DOWN.wire,
        )

        val section = DiagnosticReportBuilder.formatOsPolicySection(policy)
        assertTrue(section.contains("ADPF / Headroom: cpu=68.5% | gpu=54.0% | adpf_active=true | power_eff=true | tids=4 (excluded_fastrpc=1)"))
        assertTrue(section.contains("SERENO / FastRPC: tier=thermal_step_down | fastrpc_rtt=ewma=14.25ms base=8.10ms p95=19.40ms | npu_blindspot=true"))

        val report = DiagnosticReportBuilder.buildRedactedReport(
            appVersion = "4.2.0",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(hasCdsprpc = true, hasI8mm = true, pageSize = 16384L),
            telemetry = EngineTelemetry(running = true, backend = "hexagon-v81", adpfActive = true),
            memAvailMb = 6_400L,
            installedCount = 3,
            modelsUsedMb = 4_200L,
            storageFreeMb = 32_000L,
            osPolicy = policy,
        )
        assertTrue(report.contains("ADPF / Headroom:"))
        assertTrue(report.contains("SERENO / FastRPC:"))
        assertFalse(report.contains("REDACTED_IP"))
        assertFalse(report.contains("REDACTED_TOKEN"))
    }
}
