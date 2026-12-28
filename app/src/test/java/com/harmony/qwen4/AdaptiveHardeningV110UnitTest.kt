// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.EarnedRecoveryThermalGate
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FaultReconcileProbe
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseMachine
import com.harmony.qwen4.engine.HardwareLeaseMachinePolicy
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.NonRefundableExecutionBudget
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.StageDirective
import com.harmony.qwen4.engine.StageEtaEstimator
import com.harmony.qwen4.engine.StageEtaKey
import com.harmony.qwen4.engine.ThermalGateSample
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveHardeningV110UnitTest {

    private class ControllableClock(initialMs: Long = 10_000L) {
        var nowMs: Long = initialMs
        val clockNs: () -> Long = { nowMs * 1_000_000L }
        val clockMs: () -> Long = { nowMs }
        fun advanceMs(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    private class MockHardeningExecutor(
        var suspendOk: Boolean = true,
        var releaseProofOk: Boolean = true,
        var pidDeathOk: Boolean = true,
        var resumeOk: Boolean = true,
        var engineHealthOk: Boolean = true,
        var ownerEpoch: Long = 3L,
        var memAvailMb: Long = 7_500L,
        var thermalSnapshot: ThermalAndBatterySnapshot = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = 0.20f,
            batteryPercent = 90,
            isCharging = false,
        ),
        var thermalSampleOverride: ((Long) -> ThermalGateSample)? = null,
        var onSuspend: () -> Unit = {},
        var onResume: () -> Unit = {},
        var llmHandler: (AgentStage.LlmStage, PipelineBlackboard) -> String = { _, _ -> "" },
        var imageHandler: (List<ImageRenderJob>, PipelineBlackboard, (Int, Int, Int, ByteArray?, Int, Int) -> Unit) -> List<ImageRenderSlotResult> =
            { jobs, _, onProg ->
                onProg(0, 1, 4, null, 0, 0)
                onProg(0, 4, 4, null, 0, 0)
                jobs.map { j ->
                    ImageRenderSlotResult(
                        slotId = j.slotId,
                        success = true,
                        savedMediaRef = "${j.slotId}.png",
                    )
                }
            },
    ) : HardwareLeaseExecutor {
        var memReadsCount = 0
        var imageBatchRuns = 0

        override fun readThermalAndBattery(): ThermalAndBatterySnapshot = thermalSnapshot

        override val hasCustomThermalGateSample: Boolean
            get() = thermalSampleOverride != null

        override fun readThermalGateSample(nowMs: Long): ThermalGateSample =
            thermalSampleOverride?.invoke(nowMs) ?: super.readThermalGateSample(nowMs)

        override fun readMemAvailableMb(): Long {
            memReadsCount++
            return memAvailMb
        }

        override suspend fun suspendEngine(isIncognito: Boolean): Boolean {
            onSuspend()
            return suspendOk
        }

        override suspend fun verifyEngineReleased(): Boolean = releaseProofOk

        override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = pidDeathOk

        override suspend fun resumeEngine(isIncognito: Boolean): Boolean {
            onResume()
            return resumeOk
        }

        override suspend fun probeEngineHealthForReconcile(): Pair<Boolean, Long> =
            engineHealthOk to ownerEpoch

        override suspend fun runLlmStage(
            stage: AgentStage.LlmStage,
            messages: List<WireChatMessage>,
            blackboard: PipelineBlackboard,
        ): String = llmHandler(stage, blackboard)

        override suspend fun runEphemeralImageBatch(
            jobs: List<ImageRenderJob>,
            blackboard: PipelineBlackboard,
            onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
        ): List<ImageRenderSlotResult> {
            imageBatchRuns++
            return imageHandler(jobs, blackboard, onSlotProgress)
        }
    }

    // ---- Pattern 1: FAULT_RECONCILE Latch + Release Proof + HTTP 503 not-dispatched ----

    @Test
    fun faultReconcileMachinePolicyLatchesClosedAndRejectsResetToIdle() {
        val m = HardwareLeaseMachine()
        assertTrue(m.transitionTo(HardwareLeaseState.RUNNING_STAGE))
        assertTrue(HardwareLeaseMachinePolicy.isValidTransition(HardwareLeaseState.SUSPENDING, HardwareLeaseState.FAULT_RECONCILE))
        assertFalse(HardwareLeaseMachinePolicy.isValidTransition(HardwareLeaseState.FAULT_RECONCILE, HardwareLeaseState.IDLE))
        assertFalse(HardwareLeaseMachinePolicy.isValidTransition(HardwareLeaseState.FAULT_RECONCILE, HardwareLeaseState.RUNNING_STAGE))

        m.latchFaultReconcile("PID death unconfirmed")
        assertEquals(HardwareLeaseState.FAULT_RECONCILE, m.state)
        assertTrue(m.isFaultLatched)

        // Blind resetToIdle() and transitionTo() MUST stay latched closed!
        m.resetToIdle()
        assertEquals(HardwareLeaseState.FAULT_RECONCILE, m.state)
        assertFalse(m.transitionTo(HardwareLeaseState.IDLE))
        assertFalse(m.transitionTo(HardwareLeaseState.RUNNING_STAGE))

        // Partial probe (PID still alive, low MemAvailable, or unhealthy engine) refuses unlock
        assertFalse(
            m.unlockFromFaultReconcile(
                FaultReconcileProbe(workerPidGone = false, memAvailMb = 6_000L, minReboundMemMb = 2_048L, engineHealthOk = true),
            ),
        )
        assertFalse(
            m.unlockFromFaultReconcile(
                FaultReconcileProbe(workerPidGone = true, memAvailMb = 1_024L, minReboundMemMb = 2_048L, engineHealthOk = true),
            ),
        )
        assertFalse(
            m.unlockFromFaultReconcile(
                FaultReconcileProbe(workerPidGone = true, memAvailMb = 6_000L, minReboundMemMb = 2_048L, engineHealthOk = false),
            ),
        )
        assertFalse(
            m.unlockFromFaultReconcile(
                FaultReconcileProbe(
                    workerPidGone = true,
                    memAvailMb = 6_000L,
                    minReboundMemMb = 2_048L,
                    engineHealthOk = true,
                    releaseProofComplete = false,
                ),
            ),
        )
        assertEquals(HardwareLeaseState.FAULT_RECONCILE, m.state)

        // Full confirmed reconciliation probe unlocks FAULT_RECONCILE -> IDLE
        assertTrue(
            m.unlockFromFaultReconcile(
                FaultReconcileProbe(
                    workerPidGone = true,
                    memAvailMb = 6_000L,
                    minReboundMemMb = 2_048L,
                    engineHealthOk = true,
                    observedOwnerEpoch = 4L,
                    releaseProofComplete = true,
                ),
            ),
        )
        assertEquals(HardwareLeaseState.IDLE, m.state)
        assertFalse(m.isFaultLatched)
    }

    @Test
    fun uncertainPidDeathLatchesFaultReconcileAndBlocksNextRunUntilReconciled() = runBlocking {
        val exec = MockHardeningExecutor(pidDeathOk = false)
        val scheduler = HardwareLeaseScheduler(exec)
        val stage = AgentStage.ImageT2iStage(
            stageId = "render_initial",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            slotsProvider = { listOf(ImageRenderJob(prompt = "Desert sunset")) },
        )

        // Run 1: :image PID death unconfirmed -> MUST latch FAULT_RECONCILE (never silent IDLE!)
        val res1 = scheduler.run(listOf(stage), PipelineBlackboard(scheduler.nextRunId(), "Sunset", false, false))
        assertFalse(res1.success)
        assertTrue(res1.faultReconcileLatched)
        assertEquals(HardwareLeaseState.FAULT_RECONCILE, scheduler.leaseMachine.state)

        // Run 2 while latched: immediately rejected with ZERO stage executions!
        val runsBefore = exec.imageBatchRuns
        val res2 = scheduler.run(listOf(stage), PipelineBlackboard(scheduler.nextRunId(), "Second prompt", false, false))
        assertFalse(res2.success)
        assertTrue(res2.faultReconcileLatched)
        assertTrue(res2.executedStageIds.isEmpty())
        assertEquals(runsBefore, exec.imageBatchRuns)

        // Failed reconcile (PID still not dead) stays latched
        val failRec = scheduler.reconcileFault(minReboundMemMb = 2_048L)
        assertFalse(failRec.unlockedToIdle)
        assertTrue(failRec.reason.contains("worker_pid_alive"))
        assertEquals(HardwareLeaseState.FAULT_RECONCILE, scheduler.leaseMachine.state)

        // Hardware recovers: PID gone + MemAvailable rebounded + engine healthy -> reconcile unlocks IDLE!
        exec.pidDeathOk = true
        exec.memAvailMb = 6_500L
        exec.engineHealthOk = true
        val okRec = scheduler.reconcileFault(minReboundMemMb = 2_048L)
        assertTrue(okRec.unlockedToIdle)
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)

        // Run 3 now executes and succeeds cleanly!
        val res3 = scheduler.run(listOf(stage), PipelineBlackboard(scheduler.nextRunId(), "Third prompt", false, false))
        assertTrue(res3.success)
        assertFalse(res3.faultReconcileLatched)
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)
    }

    @Test
    fun midSuspendFailureAndIncompleteReleaseProofLatchFaultReconcile() = runBlocking {
        // Case A: mid-suspend failure
        val execSuspendFail = MockHardeningExecutor(suspendOk = false)
        val schedA = HardwareLeaseScheduler(execSuspendFail)
        val stage = AgentStage.ImageT2iStage(
            stageId = "render_1",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            slotsProvider = { listOf(ImageRenderJob(prompt = "Coffee")) },
        )
        val resA = schedA.run(listOf(stage), PipelineBlackboard(schedA.nextRunId(), "Coffee", false, false))
        assertFalse(resA.success)
        assertTrue(resA.faultReconcileLatched)
        assertEquals(HardwareLeaseState.FAULT_RECONCILE, schedA.leaseMachine.state)

        // Case B: suspend returned true, but native release_proof verification failed
        val execBadProof = MockHardeningExecutor(suspendOk = true, releaseProofOk = false)
        val schedB = HardwareLeaseScheduler(execBadProof)
        val resB = schedB.run(listOf(stage), PipelineBlackboard(schedB.nextRunId(), "Coffee", false, false))
        assertFalse(resB.success)
        assertTrue(resB.faultReconcileLatched)
        assertEquals(HardwareLeaseState.FAULT_RECONCILE, schedB.leaseMachine.state)
        assertEquals(0, execBadProof.imageBatchRuns)
    }

    @Test
    fun postGrantCancellationWithFailedResumeLatchesFaultReconcile() = runBlocking {
        val exec = MockHardeningExecutor(
            pidDeathOk = true,
            resumeOk = false,
            imageHandler = { _, _, _ -> throw CancellationException("User cancelled mid-render") },
        )
        val scheduler = HardwareLeaseScheduler(exec)
        val stage = AgentStage.ImageT2iStage(
            stageId = "render_cancel",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            slotsProvider = { listOf(ImageRenderJob(prompt = "Mountains")) },
        )
        val res = scheduler.run(listOf(stage), PipelineBlackboard(scheduler.nextRunId(), "Mountains", false, false))
        assertFalse(res.success)
        assertTrue(res.cancelled)
        assertTrue(res.faultReconcileLatched)
        assertEquals(HardwareLeaseState.FAULT_RECONCILE, scheduler.leaseMachine.state)
    }

    @Test
    fun engineTelemetryParsesOwnerEpochLeaseActiveAndReleaseProof() {
        val completeJson = """
            {
              "status": "suspended",
              "running": false,
              "model_loaded": false,
              "port": 8080,
              "owner_epoch": 5,
              "lease_active": true,
              "release_proof": {
                "owner_epoch": 5,
                "vtcm_released": true,
                "hmx_released": true,
                "vulkan_destroyed": true,
                "dmabuf_slabs_freed": true
              }
            }
        """.trimIndent()
        val tel = EngineTelemetry.fromJson(completeJson)
        assertEquals(5L, tel.ownerEpoch)
        assertTrue(tel.leaseActive)
        assertNotNull(tel.releaseProof)
        assertTrue(tel.releaseProof!!.isComplete)
        assertEquals(5L, tel.releaseProof!!.ownerEpoch)

        val partialJson = """
            {
              "status": "suspended",
              "owner_epoch": 5,
              "release_proof": {
                "owner_epoch": 5,
                "vtcm_released": true,
                "hmx_released": true,
                "vulkan_destroyed": false,
                "dmabuf_slabs_freed": true
              }
            }
        """.trimIndent()
        val partialTel = EngineTelemetry.fromJson(partialJson)
        assertNotNull(partialTel.releaseProof)
        assertFalse(partialTel.releaseProof!!.isComplete)
    }

    @Test
    fun http503NotDispatchedClassificationVsMidStreamDisconnect() {
        val body503 = """{"error":{"message":"engine_suspended","code":"engine_suspended","dispatched":false}}"""

        // Native 503 + X-Harmony-Dispatch: not-dispatched + Epoch -> safe resource-waiting (dispatched == false)
        val cSafe = HarmonyApiClient.classifyHttpErrorResponse(
            httpCode = 503,
            dispatchHeader = HarmonyApiClient.DISPATCH_NOT_DISPATCHED,
            engineEpochHeader = "7",
            rawBody = body503,
        )
        assertFalse(cSafe.dispatched)
        assertTrue(cSafe.safeResourceWaiting)
        assertEquals(7L, cSafe.engineEpoch)
        assertEquals("engine_suspended", cSafe.errorCode)

        // Plain 503 WITHOUT not-dispatched header or body flag -> MUST fail-closed (dispatched == true!)
        val cPlain503 = HarmonyApiClient.classifyHttpErrorResponse(
            httpCode = 503,
            dispatchHeader = null,
            engineEpochHeader = "7",
            rawBody = """{"error":{"message":"overloaded"}}""",
        )
        assertTrue(cPlain503.dispatched)
        assertFalse(cPlain503.safeResourceWaiting)

        // HTTP 500 or mid-stream disconnect (httpCode = 0) -> NEVER safe to blind-replay!
        val cMidStream = HarmonyApiClient.classifyHttpErrorResponse(
            httpCode = 0,
            dispatchHeader = null,
            engineEpochHeader = null,
            rawBody = null,
        )
        assertTrue(cMidStream.dispatched)
        assertFalse(cMidStream.safeResourceWaiting)

        // Prewarm 503 not-dispatched -> silentSkip = true, dispatched = false, engineEpoch preserved
        val pw = HarmonyApiClient.parsePrewarmResponse(
            httpCode = 503,
            rawBody = body503,
            dispatchHeader = HarmonyApiClient.DISPATCH_NOT_DISPATCHED,
            engineEpochHeader = "9",
        )
        assertTrue(pw.silentSkip)
        assertFalse(pw.dispatched)
        assertEquals(9L, pw.engineEpoch)
        assertEquals("engine_suspended", pw.status)
    }

    // ---- Pattern 2: Non-Refundable Cross-Stage Execution Budget ----

    @Test
    fun nonRefundableExecutionBudgetClampsAcrossStagesAndNeverRefunds() {
        val clock = ControllableClock(100_000L)
        val budget = NonRefundableExecutionBudget(totalBudgetMs = 120_000L, clockNs = clock.clockNs)

        assertEquals(120_000L, budget.remainingMs())
        assertEquals(45_000L, budget.clampedStageTimeoutMs(45_000L))
        assertFalse(budget.isExhausted())

        // Stage 1 spends 85 s -> remaining 35 s; stage cap 60 s clamped down to 35 s!
        clock.advanceMs(85_000L)
        assertEquals(35_000L, budget.remainingMs())
        assertEquals(35_000L, budget.clampedStageTimeoutMs(60_000L))

        // Backwards clock glitch MUST NEVER refund elapsed time!
        clock.advanceMs(-30_000L)
        assertEquals(35_000L, budget.remainingMs())

        // Advance past total deadline -> exhausted at 0 ms!
        clock.advanceMs(70_000L)
        assertEquals(0L, budget.remainingMs())
        assertEquals(0L, budget.clampedStageTimeoutMs(45_000L))
        assertTrue(budget.isExhausted())
    }

    @Test
    fun schedulerEnforcesNonRefundable120sBudgetAcrossImageCritiqueAndRetry() = runBlocking {
        val clock = ControllableClock(50_000L)
        val exec = MockHardeningExecutor(
            imageHandler = { jobs, _, _ ->
                // Initial render consumes 90 s of the 120 s pipeline budget
                clock.advanceMs(90_000L)
                jobs.map {
                    ImageRenderSlotResult(
                        it.slotId,
                        success = true,
                        savedMediaRef = "draft1.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    )
                }
            },
            llmHandler = { stage, _ ->
                if (stage.stageId == "vit_anatomy_critic") {
                    // ViT critique consumes 35 s (total 125 s > 120 s budget!) and requests a retry edit
                    clock.advanceMs(35_000L)
                    """{"safety_ok":true,"anatomy_ok":false,"prompt_match":0.60,"fix_mode":"edit","defect_summary":"6 fingers","retry_prompt":"Fix hand"}"""
                } else {
                    ""
                }
            },
        )
        val scheduler = HardwareLeaseScheduler(exec, clockNs = clock.clockNs)
        val stages = ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false)
        val bb = PipelineBlackboard(scheduler.nextRunId(), "Portrait of a barista", false, false)

        val res = scheduler.run(
            stages = stages,
            blackboard = bb,
            totalBudgetMs = HardwareLeaseScheduler.DEFAULT_IMAGE_PIPELINE_BUDGET_MS,
        )
        assertFalse(res.success)
        assertTrue("Pipeline must abort once non-refundable 120 s budget is spent", res.budgetExhausted)
        assertEquals("Retry image stage must NEVER launch after budget exhaustion", 1, exec.imageBatchRuns)
        assertFalse("self_heal_surgical_edit" in res.executedStageIds)
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)
    }

    // ---- Pattern 3: Asymmetric 5 s Earned-Recovery Thermal Hysteresis + Post-Await Mem Check ----

    @Test
    fun earnedRecoveryThermalGateImmediateBlockOnPressureStaleOrNonMonotonicClock() {
        val clock = ControllableClock(10_000L)
        val gate = EarnedRecoveryThermalGate(clockMs = clock.clockMs)

        // Fresh cool sample -> allowed
        assertTrue(gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.30f, 10_000L)).allowHeavyStage)

        // Stale sample (> 1,500 ms old) -> immediately blocks!
        clock.advanceMs(2_000L) // now = 12_000
        val staleDec = gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.30f, 10_400L))
        assertFalse(staleDec.allowHeavyStage)
        assertEquals("stale_thermal_sample", staleDec.blockedReason)

        // Conflicting / decreasing timestamp -> immediately blocks!
        val gate2 = EarnedRecoveryThermalGate(clockMs = clock.clockMs)
        assertTrue(gate2.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.30f, 12_000L)).allowHeavyStage)
        val decrDec = gate2.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.30f, 11_900L))
        assertFalse(decrDec.allowHeavyStage)
        assertEquals("conflicting_or_non_monotonic_clock", decrDec.blockedReason)

        // Future-skewed clock -> immediately blocks!
        val gate3 = EarnedRecoveryThermalGate(clockMs = clock.clockMs)
        val futDec = gate3.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.30f, 12_500L))
        assertFalse(futDec.allowHeavyStage)
        assertEquals("conflicting_or_non_monotonic_clock", futDec.blockedReason)

        // Float.NaN headroom means sensor unavailable (cold boot / unsupported HAL):
        // falls back to thermalStatus (< MODERATE allowed on cold device; >= MODERATE blocks!).
        val gate4 = EarnedRecoveryThermalGate(clockMs = clock.clockMs)
        val nanCold = gate4.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, Float.NaN, 12_000L))
        assertTrue("NaN headroom on cold THERMAL_STATUS_NONE must fall back instead of locking out", nanCold.allowHeavyStage)
        val nanWarm = gate4.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_MODERATE, Float.NaN, 12_000L))
        assertFalse("NaN headroom with THERMAL_STATUS_MODERATE must block", nanWarm.allowHeavyStage)
        assertEquals("thermal_pressure", nanWarm.blockedReason)

        // Negative or infinite headroom is malformed telemetry -> immediately blocks!
        val gate5 = EarnedRecoveryThermalGate(clockMs = clock.clockMs)
        val negDec = gate5.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, -0.5f, 12_000L))
        assertFalse(negDec.allowHeavyStage)
        assertEquals("thermal_pressure", negDec.blockedReason)
    }

    @Test
    fun earnedRecoveryThermalGateRequiresContinuous5sBelow080ToReopen() {
        val clock = ControllableClock(1_000L)
        val gate = EarnedRecoveryThermalGate(clockMs = clock.clockMs)

        // Trip gate via headroom >= 1.0f
        val trip = gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_MODERATE, 1.00f, 1_000L))
        assertFalse(trip.allowHeavyStage)
        assertTrue(gate.isBlocked)

        // Hysteresis deadband (0.85f is < 1.0f but > 0.80f) -> MUST stay blocked!
        clock.advanceMs(1_000L) // t=2000
        val dead = gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_LIGHT, 0.85f, 2_000L))
        assertFalse(dead.allowHeavyStage)
        assertEquals("hysteresis_deadband", dead.blockedReason)

        // Start recovery at t=3000 with headroom = 0.78f
        clock.advanceMs(1_000L) // t=3000
        val rec0 = gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_LIGHT, 0.78f, 3_000L))
        assertFalse(rec0.allowHeavyStage)
        assertEquals("earned_recovery_pending", rec0.blockedReason)
        assertEquals(0L, rec0.recoveryElapsedMs)

        // Sustained for 3 s (t=6000) -> still pending (< 5 s)
        clock.advanceMs(3_000L) // t=6000
        val rec3 = gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_LIGHT, 0.75f, 6_000L))
        assertFalse(rec3.allowHeavyStage)
        assertEquals(3_000L, rec3.recoveryElapsedMs)

        // Brief dip back into deadband at t=7000 resets recovery window!
        clock.advanceMs(1_000L) // t=7000
        val reset = gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_LIGHT, 0.82f, 7_000L))
        assertFalse(reset.allowHeavyStage)
        assertEquals("hysteresis_deadband", reset.blockedReason)

        // Fresh recovery starts at t=8000; 4,999 ms later (t=12999) MUST still be blocked!
        clock.advanceMs(1_000L) // t=8000
        assertFalse(gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.72f, 8_000L)).allowHeavyStage)
        clock.advanceMs(4_999L) // t=12999
        val almost = gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.72f, 12_999L))
        assertFalse(almost.allowHeavyStage)
        assertEquals(4_999L, almost.recoveryElapsedMs)

        // 1 ms later (t=13000 -> 5,000 ms sustained!) -> EARNED REOPEN!
        clock.advanceMs(1L) // t=13000
        val reopened = gate.evaluate(ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.70f, 13_000L))
        assertTrue(reopened.allowHeavyStage)
        assertFalse(gate.isBlocked)
    }

    @Test
    fun postSuspendFreshnessReCheckReReadsMemAvailableAfterSuspend() = runBlocking {
        // Case 1: Pre-suspend MemAvailable is only 1,500 MiB (Qwen4 still loaded),
        // suspend frees RAM to 7,800 MiB -> MUST re-read AFTER suspend and succeed!
        val execRebound = MockHardeningExecutor(memAvailMb = 1_500L)
        execRebound.onSuspend = { execRebound.memAvailMb = 7_800L }
        val sched1 = HardwareLeaseScheduler(execRebound)
        val stage = AgentStage.ImageT2iStage(
            stageId = "render_mem",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            requiredMemMb = 5_000L,
            slotsProvider = { listOf(ImageRenderJob(prompt = "Oasis")) },
        )
        val res1 = sched1.run(listOf(stage), PipelineBlackboard(sched1.nextRunId(), "Oasis", false, false))
        assertTrue(res1.success)
        assertEquals(7_800L, sched1.lastPostSuspendMemAvailMb)
        assertTrue(execRebound.memReadsCount >= 1)

        // Case 2: Pre-suspend looked high (8,000 MiB), but post-suspend dropped to 1,800 MiB -> MUST abort safely!
        val execDrop = MockHardeningExecutor(memAvailMb = 8_000L)
        execDrop.onSuspend = { execDrop.memAvailMb = 1_800L }
        val sched2 = HardwareLeaseScheduler(execDrop)
        val res2 = sched2.run(listOf(stage), PipelineBlackboard(sched2.nextRunId(), "Oasis", false, false))
        assertFalse(res2.success)
        assertEquals(1_800L, sched2.lastPostSuspendMemAvailMb)
        assertEquals(0, execDrop.imageBatchRuns)
        assertEquals(HardwareLeaseState.IDLE, sched2.leaseMachine.state)
    }

    // ---- Pattern 4: Context-Separated Peak-EWMA + Empirical p90 Stage ETA ----

    @Test
    fun stageEtaEstimatorContextSeparationColdStartPeakEwmaP90AndTtl() {
        val clock = ControllableClock(1_000L)
        val est = StageEtaEstimator(clockMs = clock.clockMs, minSamples = 3, ttlMs = 30L * 60_000L)

        assertEquals(512, StageEtaKey.bucketResolution(512, 512))
        assertEquals(768, StageEtaKey.bucketResolution(768, 512))
        assertEquals(1024, StageEtaKey.bucketResolution(1024, 768))

        val keyFlux768 = StageEtaKey("image:t2i", "flux2_klein_4b_qmax", 768)
        val keyMing1024 = StageEtaKey("image:t2i", "ming_image_02_design_fp8", 1024)

        // Cold start (< 3 samples) returns null (never fabricates fake ETA!)
        assertNull(est.estimateTotalDurationMs(keyFlux768))
        est.recordSuccess(keyFlux768, 12_000L)
        clock.advanceMs(5_000L)
        est.recordSuccess(keyFlux768, 14_000L)
        assertNull(est.estimateTotalDurationMs(keyFlux768))

        // 3rd sample unlocks Peak-EWMA + empirical p90 envelope (>= 16,000 ms peak)
        clock.advanceMs(5_000L)
        est.recordSuccess(keyFlux768, 16_000L)
        val totalEst = est.estimateTotalDurationMs(keyFlux768)
        assertNotNull(totalEst)
        assertTrue("Expected Peak-EWMA/p90 >= 16,000 ms, got $totalEst", totalEst!! >= 16_000L)
        assertEquals(13_000L, est.estimateRemainingMs(keyFlux768, elapsedMs = totalEst - 13_000L))
        assertEquals("~13 s left", StageEtaEstimator.formatEtaLabel(12_400L, isArabic = false))
        assertEquals("~13 ث متبقية", StageEtaEstimator.formatEtaLabel(12_400L, isArabic = true))
        assertEquals("", StageEtaEstimator.formatEtaLabel(null, isArabic = false))

        // Context isolation: Ming 1024 key remains cold (unaffected by FLUX.2 768!)
        assertNull(est.estimateTotalDurationMs(keyMing1024))

        // TTL expiry (> 30 min): stale samples pruned cleanly -> returns null again
        clock.advanceMs(31L * 60_000L)
        assertNull(est.estimateTotalDurationMs(keyFlux768))
        assertEquals(0, est.sampleCount(keyFlux768))
    }

    @Test
    fun stageEtaEstimatorInvalidatesBucketOnFailureOrCancelNeverRewardingFastErrors() = runBlocking {
        val clock = ControllableClock(10_000L)
        val exec = MockHardeningExecutor(
            imageHandler = { jobs, _, onProg ->
                onProg(0, 1, 4, null, 0, 0)
                clock.advanceMs(15_000L)
                onProg(0, 4, 4, null, 0, 0)
                jobs.map { ImageRenderSlotResult(it.slotId, success = true, savedMediaRef = "ok.png") }
            },
        )
        val scheduler = HardwareLeaseScheduler(exec, clockNs = clock.clockNs)
        val stage = AgentStage.ImageT2iStage(
            stageId = "render_eta",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            slotsProvider = { listOf(ImageRenderJob(prompt = "Tea cup", width = 768, height = 768)) },
        )

        // 3 successful 15 s runs warm the (image:t2i, flux2, 768) bucket
        repeat(3) {
            val bb = PipelineBlackboard(scheduler.nextRunId(), "Tea cup", false, false).apply {
                extras["activeModelId"] = "flux2_klein_4b_qmax"
            }
            assertTrue(scheduler.run(listOf(stage), bb).success)
            clock.advanceMs(1_000L)
        }

        // 4th run emits live "~15 s left" ETA label in AgentStep.detail!
        val observedDetails = mutableListOf<String>()
        val bb4 = PipelineBlackboard(scheduler.nextRunId(), "Tea cup", false, false).apply {
            extras["activeModelId"] = "flux2_klein_4b_qmax"
        }
        assertTrue(
            scheduler.run(
                stages = listOf(stage),
                blackboard = bb4,
                onStepsUpdated = { steps: List<AgentStep> ->
                    steps.firstOrNull()?.detail?.takeIf { it.isNotBlank() }?.let { observedDetails += it }
                },
            ).success,
        )
        assertTrue(
            "Expected live '~Xs left' ETA in progress details, got $observedDetails",
            observedDetails.any { it.contains("s left") },
        )

        // 5th run fails FAST in 50 ms -> MUST invalidate bucket (NEVER record 50 ms as a fast ETA!)
        exec.imageHandler = { jobs, _, _ ->
            clock.advanceMs(50L)
            jobs.map { ImageRenderSlotResult(it.slotId, success = false, errorMsg = "Fast OOM error") }
        }
        val bb5 = PipelineBlackboard(scheduler.nextRunId(), "Tea cup", false, false).apply {
            extras["activeModelId"] = "flux2_klein_4b_qmax"
        }
        assertFalse(scheduler.run(listOf(stage), bb5).success)

        val key = StageEtaKey("image:t2i", "flux2_klein_4b_qmax", 768)
        assertEquals(0, scheduler.stageEtaEstimator.sampleCount(key))
        assertNull(scheduler.stageEtaEstimator.estimateTotalDurationMs(key))
    }
}
