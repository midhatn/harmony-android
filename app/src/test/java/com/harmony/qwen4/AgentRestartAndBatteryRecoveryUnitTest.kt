// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.agent.AgentLane
import com.harmony.qwen4.agent.AgentPauseReason
import com.harmony.qwen4.agent.AgentRecoveryCheckpoint
import com.harmony.qwen4.agent.AgentRecoverySettings
import com.harmony.qwen4.agent.AgentStepRecord
import com.harmony.qwen4.agent.AgentStepStatus
import com.harmony.qwen4.agent.AgentTaskRecord
import com.harmony.qwen4.agent.AgentTaskStatus
import com.harmony.qwen4.agent.BatteryAndShutdownCheckpointGuard
import com.harmony.qwen4.agent.BatteryGuardPhase
import com.harmony.qwen4.agent.InMemoryAgentStateStore
import com.harmony.qwen4.agent.ParallelAgentOrchestrator
import com.harmony.qwen4.agent.PrivacyControlledAgentStateStore
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.ui.stringsForLanguage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class AgentRestartAndBatteryRecoveryUnitTest {

    private fun resolveAppRoot(): File = when {
        File("src/main").isDirectory -> File(".")
        File("app/src/main").isDirectory -> File("app")
        else -> File(".")
    }

    @Test
    fun defaultOnSettingAndPrivacyModeImmediateWipePlusZeroFutureDiskWrites() {
        assertEquals("agent_restart_recovery_enabled", AgentRecoverySettings.PREF_KEY_AGENT_RESTART_RECOVERY)
        assertTrue("Restart recovery must default to ON", AgentRecoverySettings.DEFAULT_AGENT_RESTART_RECOVERY)

        val tmpDir = Files.createTempDirectory("harmony_recovery_privacy").toFile()
        try {
            val cpFile = File(tmpDir, AgentRecoverySettings.RECOVERY_CHECKPOINT_FILENAME)
            val persistentStore = InMemoryAgentStateStore()
            val store = PrivacyControlledAgentStateStore(
                persistentStore = persistentStore,
                initialRecoveryEnabled = true,
                isIncognitoProvider = { false },
                recoveryCheckpointFile = cpFile,
            )

            // 1) Recovery ON: writes persist to disk store & atomic checkpoint file
            store.upsertTask(
                AgentTaskRecord(
                    id = "t_persist_1",
                    title = "Research Riyadh hotels",
                    lane = AgentLane.WEBVIEW_CUA,
                    status = AgentTaskStatus.RUNNING,
                    evidence = "Found 3 candidates",
                ),
            )
            store.upsertStep(
                AgentStepRecord("s1", "t_persist_1", 1, "Search", AgentLane.WEBVIEW_CUA, AgentStepStatus.COMPLETED, "ok"),
            )
            store.appendEvent("t_persist_1", "STEP_DONE", AgentLane.WEBVIEW_CUA, "done")
            val wroteSnap = AgentRecoverySettings.writeAtomicRecoverySnapshot(
                checkpointFile = cpFile,
                recoveryEnabled = true,
                isIncognito = false,
                reason = AgentPauseReason.BATTERY_LOW,
                partialAssistantOutput = "Partial summary...",
                savedTaskIds = listOf("t_persist_1"),
            )
            assertTrue(wroteSnap)
            assertTrue(cpFile.isFile)
            assertEquals(1, persistentStore.listTasks().size)
            assertEquals(1, persistentStore.listSteps("t_persist_1").size)
            assertEquals(1, persistentStore.listEvents("t_persist_1").size)

            // 2) Toggle OFF (Privacy Mode): IMMEDIATELY wipes persisted WAL rows & checkpoint file!
            store.setRecoveryEnabled(false)
            assertFalse(store.isRecoveryEnabled)
            assertFalse(store.isPersistingToDiskNow)
            assertTrue("Persistent tasks MUST be purged immediately", persistentStore.listTasks().isEmpty())
            assertTrue("Persistent steps MUST be purged immediately", persistentStore.listSteps("t_persist_1").isEmpty())
            assertTrue("Persistent events MUST be purged immediately", persistentStore.listEvents().isEmpty())
            assertFalse("Recovery checkpoint file MUST be deleted immediately", cpFile.exists())

            // 3) Future agent writes go strictly to RAM-only ephemeral store (ZERO disk writes!)
            store.upsertTask(
                AgentTaskRecord(
                    id = "t_ephemeral_2",
                    title = "Private task",
                    lane = AgentLane.TIER1_QWEN4,
                    status = AgentTaskStatus.RUNNING,
                ),
            )
            assertNotNull("Active RAM-only store sees ephemeral task", store.getTask("t_ephemeral_2"))
            assertTrue("Persistent store MUST receive ZERO writes while OFF", persistentStore.listTasks().isEmpty())
            assertFalse(
                AgentRecoverySettings.writeAtomicRecoverySnapshot(
                    checkpointFile = cpFile,
                    recoveryEnabled = false,
                    isIncognito = false,
                    reason = AgentPauseReason.BATTERY_LOW,
                    partialAssistantOutput = "Should not write",
                    savedTaskIds = listOf("t_ephemeral_2"),
                ),
            )
            assertFalse(cpFile.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun incognitoNeverWritesAgentStateOrRecoveryCheckpointsEvenWhenRecoveryIsOn() {
        val tmpDir = Files.createTempDirectory("harmony_incognito_recovery").toFile()
        try {
            val cpFile = File(tmpDir, AgentRecoverySettings.RECOVERY_CHECKPOINT_FILENAME)
            val persistentStore = InMemoryAgentStateStore()
            val incognito = AtomicBoolean(true)
            val store = PrivacyControlledAgentStateStore(
                persistentStore = persistentStore,
                initialRecoveryEnabled = true,
                isIncognitoProvider = { incognito.get() },
                recoveryCheckpointFile = cpFile,
            )

            assertTrue(store.isRecoveryEnabled)
            assertFalse("Incognito MUST NEVER persist to disk even when recovery is ON", store.isPersistingToDiskNow)

            store.upsertTask(
                AgentTaskRecord(
                    id = "t_incognito",
                    title = "Secret Incognito Task",
                    lane = AgentLane.TIER1_QWEN4,
                    status = AgentTaskStatus.RUNNING,
                ),
            )
            assertNotNull(store.getTask("t_incognito"))
            assertTrue("Persistent store MUST remain 100% empty during Incognito", persistentStore.listTasks().isEmpty())

            assertFalse(
                AgentRecoverySettings.writeAtomicRecoverySnapshot(
                    checkpointFile = cpFile,
                    recoveryEnabled = true,
                    isIncognito = true,
                    reason = AgentPauseReason.DEVICE_SHUTDOWN,
                    partialAssistantOutput = "Secret answer",
                    savedTaskIds = listOf("t_incognito"),
                ),
            )
            assertFalse("No checkpoint file may be created in Incognito", cpFile.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun startupRecoveryTransitionsNonSideEffectingTasksToPausedResumableAndFailClosesUncertainCalls() {
        val store = InMemoryAgentStateStore()
        val initialCp = AgentRecoveryCheckpoint(
            lastCompletedStepSeq = 2,
            partialOutput = "Extracted table from page 2",
            webCuaUrl = "https://example.org/pricing",
            dependencyTaskIds = listOf("dep_0"),
        )
        store.upsertTask(
            AgentTaskRecord(
                id = "t_running_safe",
                title = "Web research agent",
                lane = AgentLane.WEBVIEW_CUA,
                status = AgentTaskStatus.RUNNING,
                evidence = "Extracted table from page 2",
                checkpointJson = initialCp.toJsonString(),
            ),
        )
        store.upsertStep(AgentStepRecord("s1", "t_running_safe", 1, "Open page", AgentLane.WEBVIEW_CUA, AgentStepStatus.COMPLETED, "ok"))
        store.upsertStep(AgentStepRecord("s2", "t_running_safe", 2, "Read table", AgentLane.WEBVIEW_CUA, AgentStepStatus.COMPLETED, "ok"))

        store.upsertTask(
            AgentTaskRecord(
                id = "t_waiting_dep",
                title = "Summary synthesizer",
                lane = AgentLane.TIER1_QWEN4,
                status = AgentTaskStatus.WAITING_DEPENDENCY,
            ),
        )

        store.upsertTask(
            AgentTaskRecord(
                id = "t_side_effect_inflight",
                title = "Send email via MCP",
                lane = AgentLane.REMOTE_MCP,
                status = AgentTaskStatus.RUNNING,
                uncertainCallId = "call_send_42",
            ),
        )

        val recovered = store.recoverInterruptedTasksOnStartup(recoveryEnabled = true)
        assertEquals(3, recovered)

        // Safe interrupted tasks -> PAUSED_RESUMABLE preserving step checkpoint & WebView URL!
        val safeTask = store.getTask("t_running_safe")!!
        assertEquals(AgentTaskStatus.PAUSED_RESUMABLE, safeTask.status)
        assertEquals(AgentPauseReason.APP_RESTART.wire, safeTask.resumeReason)
        val parsedCp = AgentRecoveryCheckpoint.fromJsonString(safeTask.checkpointJson)!!
        assertEquals(2, parsedCp.lastCompletedStepSeq)
        assertEquals("https://example.org/pricing", parsedCp.webCuaUrl)
        assertEquals(listOf("dep_0"), parsedCp.dependencyTaskIds)
        assertEquals("Extracted table from page 2", parsedCp.partialOutput)

        assertEquals(AgentTaskStatus.PAUSED_RESUMABLE, store.getTask("t_waiting_dep")?.status)

        // Side-effecting in-flight call STILL fails closed to RECONCILE_REQUIRED!
        val sideEffectTask = store.getTask("t_side_effect_inflight")!!
        assertEquals(AgentTaskStatus.RECONCILE_REQUIRED, sideEffectTask.status)
        assertEquals("call_send_42", sideEffectTask.uncertainCallId)
        assertFalse(store.canReplayCall("t_side_effect_inflight", "call_send_42"))
    }

    @Test
    fun stepLevelResumeSkipsAlreadyCompletedStepsWithoutRedoingWork() = runBlocking {
        val store = InMemoryAgentStateStore()
        val orch = ParallelAgentOrchestrator(store = store, initialRecoveryEnabled = true)
        val executedSeqs = CopyOnWriteArrayList<Int>()
        val step2Entered = CompletableDeferred<Unit>()
        val allowStep2ToFinish = CompletableDeferred<Unit>()

        try {
            val tid = orch.launchResumableStepsTask(
                title = "3-step report builder",
                lane = AgentLane.TIER1_QWEN4,
                stepLabels = listOf("Gather notes", "Draft outline", "Polish final"),
            ) { _, seq, _, prior ->
                executedSeqs += seq
                if (seq == 1) {
                    "step1_output"
                } else if (seq == 2) {
                    if (!step2Entered.isCompleted) {
                        step2Entered.complete(Unit)
                        allowStep2ToFinish.await()
                    }
                    "$prior -> step2_output"
                } else {
                    "$prior -> step3_done"
                }
            }

            // Wait until Step 1 has completed & checkpointed, and Step 2 has begun
            step2Entered.await()
            val pausedCount = orch.pauseActiveAgentsForBatteryOrShutdown(
                reason = AgentPauseReason.BATTERY_CRITICAL,
                partialAssistantOutput = "step1_output",
            )
            assertEquals(1, pausedCount)
            val pausedTask = store.getTask(tid)!!
            assertEquals(AgentTaskStatus.PAUSED_RESUMABLE, pausedTask.status)
            assertEquals(AgentPauseReason.BATTERY_CRITICAL.wire, pausedTask.resumeReason)
            assertEquals(1, AgentRecoveryCheckpoint.fromJsonString(pausedTask.checkpointJson)?.lastCompletedStepSeq)

            // Now resume! Step 1 MUST NOT re-run; only Step 2 and Step 3 execute!
            allowStep2ToFinish.complete(Unit)
            val resumedCount = orch.resumePausedAgents()
            assertEquals(1, resumedCount)
            orch.awaitTaskCompletion(tid)

            val doneTask = store.getTask(tid)!!
            assertEquals(AgentTaskStatus.COMPLETED, doneTask.status)
            assertEquals("step1_output -> step2_output -> step3_done", doneTask.evidence)
            assertEquals("Step 1 MUST execute strictly once (never re-run on resume!)", 1, executedSeqs.count { it == 1 })
            assertTrue(executedSeqs.contains(2))
            assertTrue(executedSeqs.contains(3))
        } finally {
            orch.shutdown()
        }
    }

    @Test
    fun batteryGuardLow10FlushCritical5PauseChargingBypassAndShutdownEmergencyFlush() {
        val recoveryOn = AtomicBoolean(true)
        val incognito = AtomicBoolean(false)
        val flushCount = AtomicInteger(0)
        val pauseCount = AtomicInteger(0)
        val kvFlushCount = AtomicInteger(0)
        val suspendCount = AtomicInteger(0)
        val lastPauseReason = CopyOnWriteArrayList<AgentPauseReason>()

        val guard = BatteryAndShutdownCheckpointGuard(
            isRecoveryEnabled = { recoveryOn.get() },
            isIncognito = { incognito.get() },
            onFlushCheckpoints = { reason ->
                lastPauseReason += reason
                flushCount.incrementAndGet()
            },
            onPauseActiveLanes = { reason ->
                lastPauseReason += reason
                pauseCount.incrementAndGet()
            },
            onFlushKvSessionCheckpoint = { kvFlushCount.incrementAndGet() },
            onSuspendHeavyInference = { suspendCount.incrementAndGet() },
        )

        // 1) Healthy 50% unplugged -> no flush, no pause
        val st50 = guard.onBatteryStatusChanged(50, isCharging = false)
        assertEquals(BatteryGuardPhase.HEALTHY, st50.phase)
        assertFalse(st50.shouldShowBanner)
        assertEquals(0, flushCount.get())
        assertEquals(0, pauseCount.get())

        // 2) Low battery 10% unplugged -> flushes checkpoints + KV WITHOUT pausing active lanes!
        val st10 = guard.onBatteryStatusChanged(10, isCharging = false)
        assertEquals(BatteryGuardPhase.LOW_BATTERY_SAVED, st10.phase)
        assertTrue(st10.shouldShowBanner)
        assertTrue(st10.bannerMessageEn.contains("safely saved"))
        assertTrue(OfflineTtsController.containsArabicScript(st10.bannerMessageAr))
        assertEquals(1, flushCount.get())
        assertEquals(1, kvFlushCount.get())
        assertEquals(0, pauseCount.get())
        assertEquals(0, suspendCount.get())

        // 3) Critical battery 5% unplugged -> final flush + pauses active lanes + suspends heavy inference!
        val st5 = guard.onBatteryStatusChanged(5, isCharging = false)
        assertEquals(BatteryGuardPhase.CRITICAL_PAUSED, st5.phase)
        assertTrue(st5.shouldShowBanner)
        assertEquals(1, pauseCount.get())
        assertEquals(1, suspendCount.get())
        assertEquals(AgentPauseReason.BATTERY_CRITICAL, lastPauseReason.last())

        // 4) Charging bypass at 4% plugged in -> NEVER pauses again, clears banner immediately!
        val stCharging = guard.onBatteryStatusChanged(4, isCharging = true)
        assertEquals(BatteryGuardPhase.HEALTHY, stCharging.phase)
        assertFalse("Charging MUST clear low-battery pause banner automatically", stCharging.shouldShowBanner)
        assertEquals(1, pauseCount.get())

        // 5) ACTION_SHUTDOWN -> emergency flush + pause with DEVICE_SHUTDOWN + suspend inference!
        val stShutdown = guard.onDeviceShutdown()
        assertEquals(BatteryGuardPhase.SHUTDOWN_SAVED, stShutdown.phase)
        assertEquals(2, pauseCount.get())
        assertEquals(2, suspendCount.get())
        assertEquals(AgentPauseReason.DEVICE_SHUTDOWN, lastPauseReason.last())
    }

    @Test
    fun bilingualStringsSettingsWiringAndZeroNewPermissions() {
        val en = stringsForLanguage(isArabic = false).multiAgent
        val ar = stringsForLanguage(isArabic = true).multiAgent
        val pairs = listOf(
            en.statusWaitingDependency to ar.statusWaitingDependency,
            en.statusPausedResumable to ar.statusPausedResumable,
            en.resumeBannerPrefix to ar.resumeBannerPrefix,
            en.resumeSavedAgentsSuffix to ar.resumeSavedAgentsSuffix,
            en.resumeContinueBtn to ar.resumeContinueBtn,
            en.recoverySettingTitle to ar.recoverySettingTitle,
            en.recoverySettingSubtitle to ar.recoverySettingSubtitle,
            en.recoveryDisabledPurgedToast to ar.recoveryDisabledPurgedToast,
        )
        for ((e, a) in pairs) {
            assertTrue(e.isNotBlank())
            assertTrue(a.isNotBlank())
            assertNotEquals(e, a)
            assertTrue("Arabic string must contain Arabic script: $a", OfflineTtsController.containsArabicScript(a))
        }

        val root = resolveAppRoot()
        val settingsSrc = File(root, "src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("state.agentRestartRecoveryEnabled"))
        assertTrue(settingsSrc.contains("vm.setAgentRestartRecoveryEnabled"))

        val panelSrc = File(root, "src/main/java/com/harmony/qwen4/ui/MultiAgentPanel.kt").readText()
        assertTrue(panelSrc.contains("pausedResumableCount"))
        assertTrue(panelSrc.contains("onResumePausedAgents"))

        val vmSrc = File(root, "src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("Intent.ACTION_BATTERY_CHANGED"))
        assertTrue(vmSrc.contains("Intent.ACTION_BATTERY_LOW"))
        assertTrue(vmSrc.contains("Intent.ACTION_SHUTDOWN"))
        assertTrue(vmSrc.contains("PrivacyControlledAgentStateStore"))
    }
}
