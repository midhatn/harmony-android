// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.agent

import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpAuditLogger
import com.harmony.qwen4.mcp.McpToolApprovalRequest
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.mcp.McpToolExecutionOutcome
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import com.harmony.qwen4.reflex.ReflexBusPacingPolicy
import com.harmony.qwen4.reflex.ReflexNativeEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.PriorityQueue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lane 1 (`Qwen4`) priority arbiter ensuring `P0_FOREGROUND` user chat strictly preempts queued
 * `P1_INTERACTIVE_CUA` and `P2_BACKGROUND` requests, with `<= 20 ms` cooperative yield hooks
 * and `X-Harmony-Priority` header generation.
 */
class Qwen4PriorityArbiter {
    private data class Waiter(
        val priority: AgentPriority,
        val seq: Long,
        val gate: CompletableDeferred<Unit>,
    ) : Comparable<Waiter> {
        override fun compareTo(other: Waiter): Int {
            val p = priority.level.compareTo(other.priority.level)
            return if (p != 0) p else seq.compareTo(other.seq)
        }
    }

    private val mutex = Mutex()
    private val seqGen = AtomicLong(0L)
    private val foregroundWaiters = AtomicInteger(0)
    private val queue = PriorityQueue<Waiter>()
    private var busy = false

    val isForegroundPreempting: Boolean
        get() = foregroundWaiters.get() > 0

    fun priorityHeaderFor(priority: AgentPriority): String = priority.headerValue

    /**
     * Cooperative yield hook called by `P1`/`P2` background loops between steps/chunks:
     * returns immediately (`0 ms`) when no `P0` foreground user chat is waiting, or yields within
     * `<= 20 ms` until `P0` foreground completes!
     */
    suspend fun cooperativeYieldPoint(priority: AgentPriority, pollMs: Long = 5L) {
        if (priority == AgentPriority.P0_FOREGROUND) return
        while (foregroundWaiters.get() > 0) {
            delay(pollMs.coerceIn(1L, 15L))
        }
    }

    suspend fun <T> withSlot(
        priority: AgentPriority,
        block: suspend (priorityHeader: String) -> T,
    ): T {
        val isForeground = priority == AgentPriority.P0_FOREGROUND
        if (isForeground) foregroundWaiters.incrementAndGet()
        var acquired = false
        try {
            val waiter: Waiter? = mutex.withLock {
                if (!busy) {
                    busy = true
                    acquired = true
                    null
                } else {
                    Waiter(priority, seqGen.getAndIncrement(), CompletableDeferred()).also { queue.add(it) }
                }
            }
            if (waiter != null) {
                try {
                    waiter.gate.await()
                    acquired = true
                } catch (c: CancellationException) {
                    withContext(NonCancellable) {
                        mutex.withLock {
                            val removedFromQueue = queue.remove(waiter)
                            if (!removedFromQueue) {
                                // Holder concurrently dequeued & handed off the slot to this waiter:
                                // mark acquired so finally transfers/releases the slot cleanly.
                                acquired = true
                            }
                        }
                    }
                    throw c
                }
            }
            return block(priorityHeaderFor(priority))
        } finally {
            if (isForeground) foregroundWaiters.decrementAndGet()
            if (acquired) {
                withContext(NonCancellable) {
                    mutex.withLock {
                        val next = queue.poll()
                        if (next != null) {
                            next.gate.complete(Unit)
                        } else {
                            busy = false
                        }
                    }
                }
            }
        }
    }
}

/**
 * Play-compliant Zero-Developer-Options 5-Lane Parallel Multi-Agent Control Plane.
 *
 * Non-negotiable guarantees:
 * - ZERO Android permissions added, ZERO Accessibility/VirtualDisplay/Shizuku, ZERO wake locks.
 * - All 5 lanes execute concurrently without cross-lane serialization:
 *   - Lane 0 (`TIER0_REFLEX`): instant UI / control actions.
 *   - Lane 1 (`TIER1_QWEN4`): priority-queued Qwen4 inference (`P0` preempts `P1`/`P2`).
 *   - Lane 2 (`TIER2_MEDIA_OCR`): local FLUX.2/Ming/Waraqa jobs with step-boundary yield/resume hooks.
 *   - Lane 3 (`REMOTE_MCP`): parallel `@pc`, `@mac`, `@server`, `@<any>` MCP tasks honoring Policy Firewall & rug-pull quarantine.
 *   - Lane 4 (`WEBVIEW_CUA`): up to 3 parallel sandboxed in-app WebView CUA tabs.
 * - March 2026 Play Wake-Lock compliance: [onScreenLockChanged] pauses all background agents cleanly
 *   into `PAUSED_SCREEN_LOCK` when the screen locks (foreground user tasks unaffected).
 * - Instant Kill Switch (`< 10 ms`): [cancelTask] & [cancelAllBackground] cancel coroutines, WebView
 *   loads, and pending approvals immediately and persist audit events to SQLite `events`.
 */
class ParallelAgentOrchestrator(
    val store: AgentStateStore,
    private val mcpToolBridge: McpToolBridge? = null,
    private val webViewWorker: WebViewCuaWorker? = null,
    private val reflexEngine: ReflexNativeEngine? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    initialRecoveryEnabled: Boolean = AgentRecoverySettings.DEFAULT_AGENT_RESTART_RECOVERY,
    private val isIncognitoProvider: () -> Boolean = { false },
    private val recoveryCheckpointFile: File? = null,
) {
    val qwenPriorityArbiter = Qwen4PriorityArbiter()

    val isReflexEngineReady: Boolean
        get() = reflexEngine?.isReady == true

    fun applyReflexLeasePacing(leaseState: HardwareLeaseState, isVaePhase: Boolean = false): Float {
        val engine = reflexEngine ?: return ReflexBusPacingPolicy.tpsCapForLeaseState(leaseState, isVaePhase)
        return engine.applyLeasePacing(leaseState, isVaePhase)
    }

    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val taskMetaForeground = ConcurrentHashMap<String, Boolean>()
    private val resumableStepRunners = ConcurrentHashMap<String, ResumableTaskRunner>()
    private val intentionallyPausedTaskIds = ConcurrentHashMap.newKeySet<String>()
    private val screenLockedFlow = MutableStateFlow(false)
    private val recoveryEnabledFlag = AtomicBoolean(initialRecoveryEnabled)
    private val batteryBannerRef = AtomicReference(BatteryGuardStatus())

    private data class ResumableTaskRunner(
        val stepLabels: List<String>,
        val stepExecutor: suspend (taskId: String, stepSeq: Int, stepLabel: String, priorOutput: String) -> String,
    )

    private data class PendingApprovalWaiter(
        val request: PendingWebActionApproval,
        val deferred: CompletableDeferred<Boolean>,
    )

    private val webApprovalLock = Any()
    private val pendingWebApprovals = ArrayDeque<PendingApprovalWaiter>()

    @Volatile
    private var pendingWebApprovalState: PendingWebActionApproval? = null

    private val cuaExecutionModeFlow = MutableStateFlow(CuaExecutionMode.AUTONOMOUS_APPROVED)

    @Volatile
    private var activeTeachGuideStepState: CuaTeachGuideStep? = null

    private val _uiSnapshot = MutableStateFlow(MultiAgentUiSnapshot())
    val uiSnapshot: StateFlow<MultiAgentUiSnapshot> = _uiSnapshot.asStateFlow()

    val cuaExecutionMode: CuaExecutionMode
        get() = cuaExecutionModeFlow.value

    fun setCuaExecutionMode(mode: CuaExecutionMode) {
        cuaExecutionModeFlow.value = mode
        if (mode != CuaExecutionMode.TEACH_GUIDE_ONLY) {
            activeTeachGuideStepState = null
        }
        publishSnapshot()
    }

    fun dismissTeachGuideStep() {
        activeTeachGuideStepState = null
        publishSnapshot()
    }

    init {
        store.recoverInterruptedTasksOnStartup(recoveryEnabled = initialRecoveryEnabled, nowMs = clockMs())
        publishSnapshot()
    }

    val isRecoveryEnabled: Boolean
        get() = recoveryEnabledFlag.get()

    fun setRecoveryEnabled(enabled: Boolean) {
        recoveryEnabledFlag.set(enabled)
        if (store is PrivacyControlledAgentStateStore) {
            store.setRecoveryEnabled(enabled)
        } else if (!enabled) {
            store.purgeAllPersistedState()
            AgentRecoverySettings.deleteRecoverySnapshot(recoveryCheckpointFile)
        }
        publishSnapshot()
    }

    fun updateBatteryGuardStatus(status: BatteryGuardStatus) {
        batteryBannerRef.set(status)
        publishSnapshot()
    }

    /**
     * Launches a multi-step resumable agent task that checkpoints `lastCompletedStepSeq` +
     * `partialOutput` after every completed step so restart or battery-critical resume continues
     * cleanly from `lastCompletedStepSeq + 1` without re-executing completed steps!
     */
    fun launchResumableStepsTask(
        title: String,
        lane: AgentLane = AgentLane.TIER1_QWEN4,
        stepLabels: List<String>,
        priority: AgentPriority = AgentPriority.P2_BACKGROUND,
        envelope: TaskCapabilityEnvelope = TaskCapabilityEnvelope.sealFromUserPrompt(title, nowMs = clockMs()),
        isForegroundUserTask: Boolean = false,
        webCuaUrl: String = "",
        dependencyTaskIds: List<String> = emptyList(),
        stepExecutor: suspend (taskId: String, stepSeq: Int, stepLabel: String, priorOutput: String) -> String,
    ): String {
        val taskId = "${lane.wire.take(4)}_${UUID.randomUUID().toString().take(8)}"
        val now = clockMs()
        val initialCp = AgentRecoveryCheckpoint(
            lastCompletedStepSeq = 0,
            partialOutput = "",
            webCuaUrl = webCuaUrl,
            dependencyTaskIds = dependencyTaskIds,
            pauseReason = AgentPauseReason.NONE,
            savedAtMs = now,
        )
        store.upsertTask(
            AgentTaskRecord(
                id = taskId,
                title = title,
                lane = lane,
                priority = priority,
                status = AgentTaskStatus.QUEUED,
                envelope = envelope,
                brief = AgentBoundedLedger.compactBrief(title),
                isForegroundUserTask = isForegroundUserTask,
                startedAtMs = now,
                updatedAtMs = now,
                checkpointJson = initialCp.toJsonString(),
            ),
        )
        store.appendEvent(taskId, "TASK_QUEUED", lane, title, now)
        resumableStepRunners[taskId] = ResumableTaskRunner(stepLabels, stepExecutor)
        startOrContinueResumableTask(taskId, isForegroundUserTask)
        return taskId
    }

    /**
     * Low-battery (`<= 10%`) non-destructive checkpoint flush: saves atomic checkpoints for all
     * active lanes + optional partial assistant output WITHOUT cancelling running tasks.
     */
    fun flushActiveCheckpoints(
        reason: AgentPauseReason = AgentPauseReason.BATTERY_LOW,
        partialAssistantOutput: String = "",
    ): Int {
        val canPersist = AgentRecoverySettings.shouldPersistToDisk(recoveryEnabledFlag.get(), isIncognitoProvider())
        if (!canPersist) return 0
        val now = clockMs()
        val savedIds = mutableListOf<String>()
        for (task in store.listTasks(50)) {
            if (task.status == AgentTaskStatus.RUNNING ||
                task.status == AgentTaskStatus.QUEUED ||
                task.status == AgentTaskStatus.WAITING_DEPENDENCY ||
                task.status == AgentTaskStatus.WAITING_APPROVAL
            ) {
                val maxDone = store.listSteps(task.id)
                    .filter { it.status == AgentStepStatus.COMPLETED }
                    .maxOfOrNull { it.seq } ?: 0
                val prevCp = AgentRecoveryCheckpoint.fromJsonString(task.checkpointJson)
                val cp = AgentRecoveryCheckpoint(
                    lastCompletedStepSeq = maxOf(maxDone, prevCp?.lastCompletedStepSeq ?: 0),
                    partialOutput = prevCp?.partialOutput?.ifBlank { task.evidence } ?: task.evidence,
                    webCuaUrl = prevCp?.webCuaUrl.orEmpty(),
                    dependencyTaskIds = prevCp?.dependencyTaskIds.orEmpty(),
                    pauseReason = reason,
                    savedAtMs = now,
                )
                store.saveTaskCheckpoint(task.id, cp, statusOverride = null, nowMs = now)
                store.appendEvent(task.id, "CHECKPOINT_FLUSHED", task.lane, "reason=${reason.wire} step=$maxDone", now)
                savedIds += task.id
            }
        }
        AgentRecoverySettings.writeAtomicRecoverySnapshot(
            checkpointFile = recoveryCheckpointFile,
            recoveryEnabled = recoveryEnabledFlag.get(),
            isIncognito = isIncognitoProvider(),
            reason = reason,
            partialAssistantOutput = partialAssistantOutput,
            savedTaskIds = savedIds,
            nowMs = now,
        )
        publishSnapshot()
        return savedIds.size
    }

    /**
     * Critical battery (`<= 5%`) or `ACTION_SHUTDOWN` graceful pause:
     * - Atomically checkpoints every active non-side-effecting task into `PAUSED_RESUMABLE`
     *   (or `CANCELLED` if recovery is disabled / Incognito).
     * - Fail-closes any in-flight side-effecting call (`uncertainCallId != null`) to `RECONCILE_REQUIRED`.
     * - Cancels active coroutines cleanly without clobbering `PAUSED_RESUMABLE`.
     */
    fun pauseActiveAgentsForBatteryOrShutdown(
        reason: AgentPauseReason,
        partialAssistantOutput: String = "",
    ): Int {
        val now = clockMs()
        val canPersist = AgentRecoverySettings.shouldPersistToDisk(recoveryEnabledFlag.get(), isIncognitoProvider())
        val pausedIds = mutableListOf<String>()
        for (task in store.listTasks(50)) {
            if (task.status == AgentTaskStatus.RUNNING ||
                task.status == AgentTaskStatus.QUEUED ||
                task.status == AgentTaskStatus.WAITING_DEPENDENCY ||
                task.status == AgentTaskStatus.WAITING_APPROVAL ||
                task.status == AgentTaskStatus.PAUSED_SCREEN_LOCK
            ) {
                if (!task.uncertainCallId.isNullOrBlank()) {
                    store.markUncertainCallForReconcile(
                        task.id,
                        task.uncertainCallId,
                        "Interrupted during ${reason.wire} while side-effecting call was in flight",
                        now,
                    )
                } else if (canPersist) {
                    val maxDone = store.listSteps(task.id)
                        .filter { it.status == AgentStepStatus.COMPLETED }
                        .maxOfOrNull { it.seq } ?: 0
                    val prevCp = AgentRecoveryCheckpoint.fromJsonString(task.checkpointJson)
                    val cp = AgentRecoveryCheckpoint(
                        lastCompletedStepSeq = maxOf(maxDone, prevCp?.lastCompletedStepSeq ?: 0),
                        partialOutput = prevCp?.partialOutput?.ifBlank { task.evidence } ?: task.evidence,
                        webCuaUrl = prevCp?.webCuaUrl.orEmpty(),
                        dependencyTaskIds = prevCp?.dependencyTaskIds.orEmpty(),
                        pauseReason = reason,
                        savedAtMs = now,
                    )
                    intentionallyPausedTaskIds += task.id
                    store.saveTaskCheckpoint(task.id, cp, statusOverride = AgentTaskStatus.PAUSED_RESUMABLE, nowMs = now)
                    store.appendEvent(task.id, "PAUSED_RESUMABLE", task.lane, "reason=${reason.wire} step=${cp.lastCompletedStepSeq}", now)
                    pausedIds += task.id
                } else {
                    store.updateTaskStatus(task.id, AgentTaskStatus.CANCELLED, nowMs = now)
                }
                val cancelCause = if (canPersist && task.uncertainCallId.isNullOrBlank()) {
                    CancellationException("HARMONY_INTENTIONAL_PAUSE")
                } else {
                    null
                }
                activeJobs.remove(task.id)?.cancel(cancelCause)
                taskMetaForeground.remove(task.id)
            }
        }
        AgentRecoverySettings.writeAtomicRecoverySnapshot(
            checkpointFile = recoveryCheckpointFile,
            recoveryEnabled = recoveryEnabledFlag.get(),
            isIncognito = isIncognitoProvider(),
            reason = reason,
            partialAssistantOutput = partialAssistantOutput,
            savedTaskIds = pausedIds,
            nowMs = now,
        )
        publishSnapshot()
        return pausedIds.size
    }

    /**
     * Resumes all `PAUSED_RESUMABLE` agents seamlessly from `lastCompletedStepSeq + 1` (skipping
     * already-completed steps!). If a task was restored across a cold process restart without an
     * in-memory runner, delegates cleanly to [onResumeRestoredTask] (or marks ready/re-queued).
     */
    fun resumePausedAgents(
        onResumeRestoredTask: (suspend (task: AgentTaskRecord, checkpoint: AgentRecoveryCheckpoint) -> String)? = null,
    ): Int {
        val now = clockMs()
        val resumable = store.listTasks(50).filter { it.status == AgentTaskStatus.PAUSED_RESUMABLE }
        var resumedCount = 0
        for (task in resumable) {
            // Never auto-resume tasks with unresolved uncertain side-effecting calls!
            if (!task.uncertainCallId.isNullOrBlank()) continue
            intentionallyPausedTaskIds.remove(task.id)
            if (resumableStepRunners.containsKey(task.id)) {
                store.appendEvent(task.id, "AGENT_RESUMED", task.lane, "Continuing from saved step checkpoint", now)
                startOrContinueResumableTask(task.id, task.isForegroundUserTask)
                resumedCount++
            } else if (onResumeRestoredTask != null) {
                val cp = AgentRecoveryCheckpoint.fromJsonString(task.checkpointJson) ?: AgentRecoveryCheckpoint()
                store.appendEvent(task.id, "AGENT_RESUMED", task.lane, "Continuing restored task from step ${cp.lastCompletedStepSeq}", now)
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    val myJob = coroutineContext[Job]
                    val resumeStepSeq = cp.lastCompletedStepSeq + 1
                    val stepId = "${task.id}_s$resumeStepSeq"
                    try {
                        store.updateTaskStatus(task.id, AgentTaskStatus.RUNNING, nowMs = clockMs())
                        store.upsertStep(
                            AgentStepRecord(stepId, task.id, resumeStepSeq, "Resumed Step $resumeStepSeq", task.lane, AgentStepStatus.RUNNING, "", clockMs()),
                        )
                        publishSnapshot()
                        val out = onResumeRestoredTask(task, cp)
                        store.upsertStep(
                            AgentStepRecord(stepId, task.id, resumeStepSeq, "Resumed Step $resumeStepSeq", task.lane, AgentStepStatus.COMPLETED, out, now, clockMs()),
                        )
                        val doneCp = cp.copy(
                            lastCompletedStepSeq = resumeStepSeq,
                            partialOutput = out,
                            pauseReason = AgentPauseReason.NONE,
                            savedAtMs = clockMs(),
                        )
                        store.saveTaskCheckpoint(task.id, doneCp, statusOverride = AgentTaskStatus.COMPLETED, nowMs = clockMs())
                        store.appendEvent(task.id, "TASK_COMPLETED", task.lane, out, clockMs())
                    } catch (c: CancellationException) {
                        val intentionalPause = c.message == "HARMONY_INTENTIONAL_PAUSE" || intentionallyPausedTaskIds.contains(task.id)
                        val superseded = myJob != null && activeJobs[task.id]?.let { it !== myJob } == true
                        if (!intentionalPause && !superseded) {
                            store.updateTaskStatus(task.id, AgentTaskStatus.CANCELLED, nowMs = clockMs())
                        }
                    } catch (t: Throwable) {
                        val msg = t.message ?: t.javaClass.simpleName
                        store.updateTaskStatus(task.id, AgentTaskStatus.FAILED, errorMessage = msg, nowMs = clockMs())
                    } finally {
                        if (myJob != null) {
                            activeJobs.remove(task.id, myJob)
                        } else {
                            activeJobs.remove(task.id)
                        }
                        publishSnapshot()
                    }
                }
                activeJobs[task.id] = job
                job.start()
                resumedCount++
            } else {
                // Re-mark QUEUED with resume event so UI / caller can pick up immediately
                store.updateTaskStatus(task.id, AgentTaskStatus.QUEUED, nowMs = now)
                store.appendEvent(task.id, "AGENT_REQUEUED_FOR_RESUME", task.lane, "Queued for continuation", now)
                resumedCount++
            }
        }
        publishSnapshot()
        return resumedCount
    }

    private fun startOrContinueResumableTask(taskId: String, isForegroundUserTask: Boolean) {
        val runner = resumableStepRunners[taskId] ?: return
        taskMetaForeground[taskId] = isForegroundUserTask
        intentionallyPausedTaskIds.remove(taskId)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val myJob = coroutineContext[Job]
            val task = store.getTask(taskId) ?: return@launch
            val savedCp = AgentRecoveryCheckpoint.fromJsonString(task.checkpointJson) ?: AgentRecoveryCheckpoint()
            val startSeq = (savedCp.lastCompletedStepSeq + 1).coerceAtLeast(1)
            var runningOutput = savedCp.partialOutput
            try {
                store.updateTaskStatus(taskId, AgentTaskStatus.RUNNING, nowMs = clockMs())
                publishSnapshot()
                for (seq in startSeq..runner.stepLabels.size) {
                    assertZeroDbTxBeforeIo()
                    awaitIfPausedForScreenLock(taskId, isForegroundUserTask)
                    val label = runner.stepLabels[seq - 1]
                    val stepId = "${taskId}_s$seq"
                    val stStart = clockMs()
                    store.upsertStep(AgentStepRecord(stepId, taskId, seq, label, task.lane, AgentStepStatus.RUNNING, "", stStart))
                    publishSnapshot()

                    val out = runner.stepExecutor(taskId, seq, label, runningOutput)
                    runningOutput = out
                    val stEnd = clockMs()
                    store.upsertStep(AgentStepRecord(stepId, taskId, seq, label, task.lane, AgentStepStatus.COMPLETED, out, stStart, stEnd))
                    val nextCp = savedCp.copy(
                        lastCompletedStepSeq = seq,
                        partialOutput = out,
                        pauseReason = AgentPauseReason.NONE,
                        savedAtMs = stEnd,
                    )
                    store.saveTaskCheckpoint(taskId, nextCp, statusOverride = null, nowMs = stEnd)
                    publishSnapshot()
                }
                store.updateTaskStatus(taskId, AgentTaskStatus.COMPLETED, evidence = runningOutput, nowMs = clockMs())
                store.appendEvent(taskId, "TASK_COMPLETED", task.lane, runningOutput, clockMs())
                resumableStepRunners.remove(taskId)
            } catch (c: CancellationException) {
                val cur = store.getTask(taskId)
                val intentionalPause = c.message == "HARMONY_INTENTIONAL_PAUSE" || intentionallyPausedTaskIds.contains(taskId)
                val superseded = myJob != null && activeJobs[taskId]?.let { it !== myJob } == true
                if (cur?.status != AgentTaskStatus.RECONCILE_REQUIRED && !intentionalPause && !superseded) {
                    store.updateTaskStatus(taskId, AgentTaskStatus.CANCELLED, nowMs = clockMs())
                    resumableStepRunners.remove(taskId)
                }
            } catch (t: Throwable) {
                val cur = store.getTask(taskId)
                if (cur?.status != AgentTaskStatus.RECONCILE_REQUIRED) {
                    val msg = t.message ?: t.javaClass.simpleName
                    store.updateTaskStatus(taskId, AgentTaskStatus.FAILED, errorMessage = msg, nowMs = clockMs())
                    store.appendEvent(taskId, "TASK_FAILED", task.lane, msg, clockMs())
                }
                resumableStepRunners.remove(taskId)
            } finally {
                if (myJob != null) {
                    if (activeJobs.remove(taskId, myJob)) {
                        taskMetaForeground.remove(taskId)
                    }
                } else {
                    activeJobs.remove(taskId)
                    taskMetaForeground.remove(taskId)
                }
                publishSnapshot()
            }
        }
        activeJobs[taskId] = job
        job.start()
    }

    /**
     * March 2026 Play Wake-Lock compliance hook: when screen locks, background parallel agents
     * pause cleanly at their next cooperative boundary (zero screen-off wake locks!).
     */
    fun onScreenLockChanged(locked: Boolean) {
        screenLockedFlow.value = locked
        val now = clockMs()
        for (task in store.listTasks(50)) {
            if (!task.isForegroundUserTask && activeJobs.containsKey(task.id)) {
                if (locked && task.status == AgentTaskStatus.RUNNING) {
                    store.updateTaskStatus(task.id, AgentTaskStatus.PAUSED_SCREEN_LOCK, nowMs = now)
                    store.appendEvent(task.id, "PAUSED_SCREEN_LOCK", task.lane, "Background agent paused on screen lock", now)
                } else if (!locked && task.status == AgentTaskStatus.PAUSED_SCREEN_LOCK) {
                    store.updateTaskStatus(task.id, AgentTaskStatus.RUNNING, nowMs = now)
                    store.appendEvent(task.id, "RESUMED_SCREEN_UNLOCK", task.lane, "Background agent resumed on screen unlock", now)
                }
            }
        }
        publishSnapshot()
    }

    /**
     * Suspends background tasks cleanly while screen is locked (returns immediately for foreground
     * user tasks or when screen is unlocked).
     */
    suspend fun awaitIfPausedForScreenLock(taskId: String, isForegroundUserTask: Boolean) {
        if (isForegroundUserTask || !screenLockedFlow.value) return
        val t = store.getTask(taskId)
        if (t != null && t.status == AgentTaskStatus.RUNNING) {
            store.updateTaskStatus(taskId, AgentTaskStatus.PAUSED_SCREEN_LOCK, nowMs = clockMs())
            publishSnapshot()
        }
        screenLockedFlow.first { !it }
        val after = store.getTask(taskId)
        if (after != null && after.status == AgentTaskStatus.PAUSED_SCREEN_LOCK) {
            store.updateTaskStatus(taskId, AgentTaskStatus.RUNNING, nowMs = clockMs())
            publishSnapshot()
        }
    }

    /**
     * Lane 0 (Tier-0 Reflex): instant, zero-blocking UI/reflex task execution.
     */
    fun launchReflexTask(
        title: String,
        action: suspend (taskId: String) -> String,
    ): String = launchGenericLaneTask(
        title = title,
        lane = AgentLane.TIER0_REFLEX,
        priority = AgentPriority.P0_FOREGROUND,
        envelope = TaskCapabilityEnvelope.sealFromUserPrompt(title, maxRiskTier = TaskRiskTier.READ_ONLY, nowMs = clockMs()),
        isForegroundUserTask = true,
        stepLabel = "Tier-0 Reflex",
        block = action,
    )

    /**
     * Lane 1 (Tier-1 Deep Brain `Qwen4`): scheduled through [qwenPriorityArbiter] so `P0` foreground
     * user chat always preempts `P1`/`P2` background tasks.
     */
    fun launchQwen4Task(
        title: String,
        priority: AgentPriority,
        envelope: TaskCapabilityEnvelope,
        isForegroundUserTask: Boolean = priority == AgentPriority.P0_FOREGROUND,
        block: suspend (taskId: String, priorityHeader: String) -> String,
    ): String = launchGenericLaneTask(
        title = title,
        lane = AgentLane.TIER1_QWEN4,
        priority = priority,
        envelope = envelope,
        isForegroundUserTask = isForegroundUserTask,
        stepLabel = "Qwen4 (${priority.headerValue})",
        block = { tid ->
            assertZeroDbTxBeforeIo()
            qwenPriorityArbiter.withSlot(priority) { header ->
                awaitIfPausedForScreenLock(tid, isForegroundUserTask)
                qwenPriorityArbiter.cooperativeYieldPoint(priority)
                block(tid, header)
            }
        },
    )

    /**
     * Lane 2 (Tier-2 Media & OCR): runs local `FLUX.2`/`Ming`/`Waraqa` jobs independently of Lanes 0, 3, and 4,
     * checking screen-lock pause and cancellation cleanly at step boundaries.
     */
    fun launchMediaOcrTask(
        title: String,
        isForegroundUserTask: Boolean = false,
        stepLabel: String = "Media / Waraqa OCR",
        block: suspend (taskId: String) -> String,
    ): String = launchGenericLaneTask(
        title = title,
        lane = AgentLane.TIER2_MEDIA_OCR,
        priority = if (isForegroundUserTask) AgentPriority.P1_INTERACTIVE_CUA else AgentPriority.P2_BACKGROUND,
        envelope = TaskCapabilityEnvelope.sealFromUserPrompt(title, maxRiskTier = TaskRiskTier.READ_ONLY, nowMs = clockMs()),
        isForegroundUserTask = isForegroundUserTask,
        stepLabel = stepLabel,
        block = { tid ->
            assertZeroDbTxBeforeIo()
            awaitIfPausedForScreenLock(tid, isForegroundUserTask)
            block(tid)
        },
    )

    /**
     * Lane 3 (Parallel Remote MCP Agents): runs `@pc`, `@mac`, `@server`, `@<any>` tasks concurrently
     * in independent coroutines while strictly enforcing:
     * 1. [TaskCapabilityEnvelope.isMcpHandleAllowed]
     * 2. Existing [McpToolBridge] Policy Firewall & rug-pull quarantine
     * 3. `uncertain_call_id` no-blind-replay safety for side-effecting calls!
     */
    fun launchRemoteMcpTask(
        title: String,
        serverHandle: String,
        toolName: String,
        arguments: JSONObject,
        envelope: TaskCapabilityEnvelope,
        sideEffecting: Boolean = false,
        callId: String = UUID.randomUUID().toString(),
        isForegroundUserTask: Boolean = false,
        convId: String = McpToolBridge.DEFAULT_SPILL_CONV_ID,
        onRequestApproval: suspend (McpToolApprovalRequest) -> McpApprovalChoice = { McpApprovalChoice.DENY },
        customExecutor: (suspend () -> McpToolExecutionOutcome)? = null,
    ): String {
        val taskId = "mcp_${UUID.randomUUID().toString().take(8)}"
        val now = clockMs()
        val task = AgentTaskRecord(
            id = taskId,
            title = title,
            lane = AgentLane.REMOTE_MCP,
            priority = if (isForegroundUserTask) AgentPriority.P1_INTERACTIVE_CUA else AgentPriority.P2_BACKGROUND,
            status = AgentTaskStatus.QUEUED,
            envelope = envelope,
            brief = AgentBoundedLedger.compactBrief("$serverHandle · $toolName"),
            isForegroundUserTask = isForegroundUserTask,
            startedAtMs = now,
            updatedAtMs = now,
        )
        store.upsertTask(task)
        store.appendEvent(taskId, "TASK_QUEUED", AgentLane.REMOTE_MCP, "target=$serverHandle tool=$toolName", now)
        taskMetaForeground[taskId] = isForegroundUserTask
        publishSnapshot()

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val myJob = coroutineContext[Job]
            val stepId = "${taskId}_s1"
            try {
                store.updateTaskStatus(taskId, AgentTaskStatus.RUNNING, nowMs = clockMs())
                store.upsertStep(
                    AgentStepRecord(
                        id = stepId,
                        taskId = taskId,
                        seq = 1,
                        label = "$serverHandle · $toolName",
                        lane = AgentLane.REMOTE_MCP,
                        status = AgentStepStatus.RUNNING,
                        startedAtMs = clockMs(),
                    ),
                )
                publishSnapshot()

                awaitIfPausedForScreenLock(taskId, isForegroundUserTask)

                // 1. Strict Task Capability Envelope check (cannot be expanded by untrusted content!)
                if (!envelope.isMcpHandleAllowed(serverHandle)) {
                    val msg = "Blocked by Task Capability Envelope: handle '$serverHandle' is not authorized."
                    store.upsertStep(
                        AgentStepRecord(stepId, taskId, 1, "$serverHandle · $toolName", AgentLane.REMOTE_MCP, AgentStepStatus.FAILED, msg, now, clockMs()),
                    )
                    store.updateTaskStatus(taskId, AgentTaskStatus.FAILED, errorMessage = msg, nowMs = clockMs())
                    store.appendEvent(taskId, "ENVELOPE_BLOCKED", AgentLane.REMOTE_MCP, msg, clockMs())
                    return@launch
                }
                if (sideEffecting && !envelope.isRiskPermitted(TaskRiskTier.DRAFT)) {
                    val msg = "Blocked by Task Capability Envelope: side-effecting tool '$toolName' disallowed in ${envelope.maxRiskTier.wire} mode."
                    store.upsertStep(
                        AgentStepRecord(stepId, taskId, 1, "$serverHandle · $toolName", AgentLane.REMOTE_MCP, AgentStepStatus.FAILED, msg, now, clockMs()),
                    )
                    store.updateTaskStatus(taskId, AgentTaskStatus.FAILED, errorMessage = msg, nowMs = clockMs())
                    store.appendEvent(taskId, "ENVELOPE_RISK_BLOCKED", AgentLane.REMOTE_MCP, msg, clockMs())
                    return@launch
                }

                // 2. Side-effecting call registration BEFORE I/O (zero blind replay!)
                if (sideEffecting) {
                    val redacted = McpAuditLogger.redactJsonObject(arguments).toString()
                    val started = store.beginSideEffectingCall(
                        taskId = taskId,
                        stepId = stepId,
                        callId = callId,
                        target = serverHandle,
                        actionKind = toolName,
                        redactedPayloadJson = redacted,
                        nowMs = clockMs(),
                    )
                    if (!started) {
                        val msg = "Refused blind replay of uncertain/in-flight call_id=$callId"
                        store.updateTaskStatus(taskId, AgentTaskStatus.RECONCILE_REQUIRED, errorMessage = msg, nowMs = clockMs())
                        store.appendEvent(taskId, "REPLAY_BLOCKED", AgentLane.REMOTE_MCP, msg, clockMs())
                        return@launch
                    }
                }

                // 3. Execute remote MCP call strictly OUTSIDE any SQLite transaction!
                assertZeroDbTxBeforeIo()
                val outcome = try {
                    if (customExecutor != null) {
                        customExecutor()
                    } else {
                        val bridge = mcpToolBridge
                            ?: throw IllegalStateException("MCP tool bridge not configured")
                        val slug = serverHandle.removePrefix("@")
                        val qualified = if (toolName.startsWith("mcp__")) toolName else "mcp__${slug}__$toolName"
                        bridge.executeToolCall(
                            call = ParsedMcpToolCall(id = callId, rawName = qualified, arguments = arguments),
                            convId = convId,
                            onRequestApproval = { req ->
                                store.updateTaskStatus(taskId, AgentTaskStatus.WAITING_APPROVAL, nowMs = clockMs())
                                publishSnapshot()
                                val choice = onRequestApproval(req)
                                store.updateTaskStatus(taskId, AgentTaskStatus.RUNNING, nowMs = clockMs())
                                publishSnapshot()
                                choice
                            },
                        )
                    }
                } catch (c: CancellationException) {
                    if (sideEffecting) {
                        store.markUncertainCallForReconcile(taskId, callId, "Cancelled while side-effecting MCP call was in flight", clockMs())
                    }
                    throw c
                } catch (t: Throwable) {
                    if (sideEffecting) {
                        store.markUncertainCallForReconcile(
                            taskId = taskId,
                            callId = callId,
                            reason = "Timeout/IO error while side-effecting call in flight: ${t.message ?: t.javaClass.simpleName}",
                            nowMs = clockMs(),
                        )
                        store.upsertStep(
                            AgentStepRecord(stepId, taskId, 1, "$serverHandle · $toolName", AgentLane.REMOTE_MCP, AgentStepStatus.RECONCILE_REQUIRED, t.message.orEmpty(), now, clockMs()),
                        )
                        return@launch
                    }
                    throw t
                }

                // Preserve no-blind-replay RECONCILE_REQUIRED invariant whenever McpToolBridge
                // reports an ambiguous transport/timeout failure on a side-effecting call (#202 item 1).
                if (sideEffecting && outcome.transportUncertain) {
                    val reason = "Uncertain transport failure while side-effecting MCP call was in flight: ${outcome.textSummary}"
                    store.markUncertainCallForReconcile(
                        taskId = taskId,
                        callId = callId,
                        reason = reason,
                        nowMs = clockMs(),
                    )
                    store.upsertStep(
                        AgentStepRecord(stepId, taskId, 1, "$serverHandle · $toolName", AgentLane.REMOTE_MCP, AgentStepStatus.RECONCILE_REQUIRED, outcome.textSummary, now, clockMs()),
                    )
                    return@launch
                }

                if (sideEffecting) {
                    store.completeSideEffectingCall(taskId, callId, succeeded = outcome.allowed && !outcome.isError, nowMs = clockMs())
                }

                val finalStatus = if (outcome.allowed && !outcome.isError) AgentTaskStatus.COMPLETED else AgentTaskStatus.FAILED
                val stepStatus = if (finalStatus == AgentTaskStatus.COMPLETED) AgentStepStatus.COMPLETED else AgentStepStatus.FAILED
                store.upsertStep(
                    AgentStepRecord(
                        id = stepId,
                        taskId = taskId,
                        seq = 1,
                        label = "$serverHandle · $toolName",
                        lane = AgentLane.REMOTE_MCP,
                        status = stepStatus,
                        detail = AgentBoundedLedger.compactBrief(outcome.textSummary),
                        startedAtMs = now,
                        finishedAtMs = clockMs(),
                    ),
                )
                store.updateTaskStatus(
                    taskId = taskId,
                    status = finalStatus,
                    evidence = outcome.toQwenToolResponseBlock(),
                    errorMessage = if (finalStatus == AgentTaskStatus.FAILED) outcome.textSummary else "",
                    nowMs = clockMs(),
                )
                store.appendEvent(taskId, "MCP_DONE_${outcome.decisionLabel}", AgentLane.REMOTE_MCP, "$serverHandle/$toolName", clockMs())
            } catch (c: CancellationException) {
                val cur = store.getTask(taskId)
                if (cur != null && cur.status != AgentTaskStatus.RECONCILE_REQUIRED) {
                    store.upsertStep(
                        AgentStepRecord(stepId, taskId, 1, "$serverHandle · $toolName", AgentLane.REMOTE_MCP, AgentStepStatus.CANCELLED, "Cancelled", now, clockMs()),
                    )
                    store.updateTaskStatus(taskId, AgentTaskStatus.CANCELLED, nowMs = clockMs())
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                store.upsertStep(
                    AgentStepRecord(stepId, taskId, 1, "$serverHandle · $toolName", AgentLane.REMOTE_MCP, AgentStepStatus.FAILED, msg, now, clockMs()),
                )
                store.updateTaskStatus(taskId, AgentTaskStatus.FAILED, errorMessage = msg, nowMs = clockMs())
                store.appendEvent(taskId, "TASK_FAILED", AgentLane.REMOTE_MCP, msg, clockMs())
            } finally {
                if (myJob != null) {
                    activeJobs.remove(taskId, myJob)
                } else {
                    activeJobs.remove(taskId)
                }
                taskMetaForeground.remove(taskId)
                publishSnapshot()
            }
        }
        activeJobs[taskId] = job
        job.start()
        return taskId
    }

    /**
     * Lane 4 (Parallel Multi-Tab WebView CUA): runs up to 3 sandboxed in-app WebView tabs
     * concurrently with strict Task Capability Envelope domain allowlist, password/payment
     * hard-denylist, `<untrusted_web_output>` fencing, and mandatory approval before form submits/clicks.
     */
    fun launchWebViewCuaTask(
        title: String,
        url: String,
        envelope: TaskCapabilityEnvelope,
        actionKind: WebCuaActionKind = WebCuaActionKind.NAVIGATE_READ,
        targetElement: WebCuaElement? = null,
        textValue: String = "",
        isForegroundUserTask: Boolean = false,
        executionMode: CuaExecutionMode = cuaExecutionModeFlow.value,
        cuaSessionId: String? = null,
        onApprovalOverride: (suspend (PendingWebActionApproval) -> Boolean)? = null,
    ): String {
        val taskId = "web_${UUID.randomUUID().toString().take(8)}"
        val breakerSessionId = cuaSessionId?.trim()?.takeIf { it.isNotEmpty() } ?: taskId
        val tabId = "tab_${taskId.takeLast(6)}"
        val now = clockMs()
        val task = AgentTaskRecord(
            id = taskId,
            title = title,
            lane = AgentLane.WEBVIEW_CUA,
            priority = if (isForegroundUserTask) AgentPriority.P1_INTERACTIVE_CUA else AgentPriority.P2_BACKGROUND,
            status = AgentTaskStatus.QUEUED,
            envelope = envelope,
            brief = AgentBoundedLedger.compactBrief("$tabId · $url"),
            isForegroundUserTask = isForegroundUserTask,
            startedAtMs = now,
            updatedAtMs = now,
        )
        store.upsertTask(task)
        store.appendEvent(taskId, "WEB_CUA_QUEUED", AgentLane.WEBVIEW_CUA, url, now)
        taskMetaForeground[taskId] = isForegroundUserTask
        publishSnapshot()

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val myJob = coroutineContext[Job]
            val stepId = "${taskId}_s1"
            try {
                store.updateTaskStatus(taskId, AgentTaskStatus.RUNNING, nowMs = clockMs())
                store.upsertStep(
                    AgentStepRecord(stepId, taskId, 1, "Web CUA ($tabId)", AgentLane.WEBVIEW_CUA, AgentStepStatus.RUNNING, url, now),
                )
                publishSnapshot()

                awaitIfPausedForScreenLock(taskId, isForegroundUserTask)
                assertZeroDbTxBeforeIo()

                val worker = webViewWorker ?: throw IllegalStateException("WebViewCuaWorker not configured")
                val res = when {
                    !actionKind.isStateChanging || targetElement == null -> {
                        worker.browseAndExtractSetOfMark(tabId = tabId, url = url, envelope = envelope)
                    }
                    executionMode == CuaExecutionMode.TEACH_GUIDE_ONLY -> {
                        worker.buildTeachGuideStep(
                            taskId = breakerSessionId,
                            tabId = tabId,
                            url = url,
                            actionKind = actionKind,
                            element = targetElement,
                            envelope = envelope,
                            stepNumber = 1,
                            textHint = textValue,
                        )
                    }
                    else -> {
                        worker.executeInteractiveAction(
                            taskId = breakerSessionId,
                            tabId = tabId,
                            url = url,
                            actionKind = actionKind,
                            element = targetElement,
                            textValue = textValue,
                            envelope = envelope,
                            onRequestUserApproval = { req ->
                                store.updateTaskStatus(taskId, AgentTaskStatus.WAITING_APPROVAL, nowMs = clockMs())
                                publishSnapshot()
                                val ok = if (onApprovalOverride != null) {
                                    onApprovalOverride(req)
                                } else {
                                    requestWebActionApproval(req)
                                }
                                store.updateTaskStatus(taskId, AgentTaskStatus.RUNNING, nowMs = clockMs())
                                publishSnapshot()
                                ok
                            },
                        )
                    }
                }

                if (res.allowed && res.teachGuideStep != null) {
                    activeTeachGuideStepState = res.teachGuideStep
                    store.upsertStep(
                        AgentStepRecord(
                            id = stepId,
                            taskId = taskId,
                            seq = 1,
                            label = "Guide Mode ($tabId)",
                            lane = AgentLane.WEBVIEW_CUA,
                            status = AgentStepStatus.COMPLETED,
                            detail = res.teachGuideStep.instructionEn,
                            startedAtMs = now,
                            finishedAtMs = clockMs(),
                        ),
                    )
                    store.updateTaskStatus(
                        taskId = taskId,
                        status = AgentTaskStatus.COMPLETED,
                        evidence = res.teachGuideStep.instructionEn,
                        nowMs = clockMs(),
                    )
                    store.appendEvent(taskId, "WEB_CUA_TEACH_GUIDE_STEP", AgentLane.WEBVIEW_CUA, res.teachGuideStep.targetLabel, clockMs())
                } else if (res.allowed && res.snapshot != null) {
                    store.upsertStep(
                        AgentStepRecord(
                            id = stepId,
                            taskId = taskId,
                            seq = 1,
                            label = "Web CUA ($tabId)",
                            lane = AgentLane.WEBVIEW_CUA,
                            status = AgentStepStatus.COMPLETED,
                            detail = "${res.snapshot.elements.size} interactive elements extracted",
                            startedAtMs = now,
                            finishedAtMs = clockMs(),
                        ),
                    )
                    store.updateTaskStatus(
                        taskId = taskId,
                        status = AgentTaskStatus.COMPLETED,
                        evidence = res.snapshot.fencedDomOutput,
                        nowMs = clockMs(),
                    )
                    store.appendEvent(taskId, "WEB_CUA_DONE", AgentLane.WEBVIEW_CUA, "${res.snapshot.elements.size} SoM elements", clockMs())
                } else {
                    val errDetail = if (res.loopBreakerTripped && res.userExplanationEn.isNotBlank()) {
                        "${res.blockedReason}: ${res.userExplanationEn}"
                    } else {
                        res.blockedReason
                    }
                    val eventType = if (res.loopBreakerTripped) "WEB_CUA_LOOP_BREAKER_TRIPPED" else "WEB_CUA_BLOCKED"
                    store.upsertStep(
                        AgentStepRecord(stepId, taskId, 1, "Web CUA ($tabId)", AgentLane.WEBVIEW_CUA, AgentStepStatus.FAILED, errDetail, now, clockMs()),
                    )
                    store.updateTaskStatus(taskId, AgentTaskStatus.FAILED, errorMessage = errDetail, nowMs = clockMs())
                    store.appendEvent(taskId, eventType, AgentLane.WEBVIEW_CUA, errDetail, clockMs())
                }
            } catch (c: CancellationException) {
                webViewWorker?.cancelTab(tabId)
                store.upsertStep(
                    AgentStepRecord(stepId, taskId, 1, "Web CUA ($tabId)", AgentLane.WEBVIEW_CUA, AgentStepStatus.CANCELLED, "Cancelled", now, clockMs()),
                )
                store.updateTaskStatus(taskId, AgentTaskStatus.CANCELLED, nowMs = clockMs())
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                store.upsertStep(
                    AgentStepRecord(stepId, taskId, 1, "Web CUA ($tabId)", AgentLane.WEBVIEW_CUA, AgentStepStatus.FAILED, msg, now, clockMs()),
                )
                store.updateTaskStatus(taskId, AgentTaskStatus.FAILED, errorMessage = msg, nowMs = clockMs())
                store.appendEvent(taskId, "WEB_CUA_ERROR", AgentLane.WEBVIEW_CUA, msg, clockMs())
            } finally {
                if (myJob != null) {
                    activeJobs.remove(taskId, myJob)
                } else {
                    activeJobs.remove(taskId)
                }
                taskMetaForeground.remove(taskId)
                publishSnapshot()
            }
        }
        activeJobs[taskId] = job
        job.start()
        return taskId
    }

    /**
     * Instant Kill Switch for a single agent task (`< 10 ms`): cancels coroutine, WebView tab,
     * any pending approval, and writes an audit event to SQLite `events`.
     */
    fun cancelTask(taskId: String) {
        val now = clockMs()
        val job = activeJobs.remove(taskId)
        taskMetaForeground.remove(taskId)
        job?.cancel()
        cancelPendingWebApprovalsForTask(taskId)
        val t = store.getTask(taskId)
        if (t != null) {
            if (t.lane == AgentLane.WEBVIEW_CUA) {
                webViewWorker?.cancelTab("tab_${taskId.takeLast(6)}")
            }
            if (t.status == AgentTaskStatus.RECONCILE_REQUIRED && !t.uncertainCallId.isNullOrBlank()) {
                store.resolveUncertainCall(taskId, t.uncertainCallId, confirmedExecuted = false, nowMs = now)
            } else if (!t.uncertainCallId.isNullOrBlank()) {
                store.markUncertainCallForReconcile(taskId, t.uncertainCallId, "User kill switch pressed while call in flight", now)
            } else if (!t.status.isTerminal) {
                store.updateTaskStatus(taskId, AgentTaskStatus.CANCELLED, nowMs = now)
            }
            store.appendEvent(taskId, "KILL_SWITCH_TASK", t.lane, "Cancelled task $taskId", now)
        }
        publishSnapshot()
    }

    /**
     * Instant Global Kill Switch (`< 10 ms`): cancels ALL running/queued/paused/reconcile background
     * agents, their WebView tabs, and their pending approvals without clobbering foreground user tasks.
     */
    fun cancelAllBackground(): Int {
        val now = clockMs()
        val cancelledIds = LinkedHashSet<String>()
        val ids = activeJobs.keys.toList()
        for (id in ids) {
            val isFg = taskMetaForeground[id] == true
            if (!isFg) {
                cancelTask(id)
                cancelledIds += id
            }
        }
        for (task in store.listTasks(50)) {
            if (task.isForegroundUserTask || task.id in cancelledIds || !task.status.isActiveOrPaused) continue
            cancelPendingWebApprovalsForTask(task.id)
            if (task.lane == AgentLane.WEBVIEW_CUA) {
                webViewWorker?.cancelTab("tab_${task.id.takeLast(6)}")
            }
            if (!task.uncertainCallId.isNullOrBlank()) {
                store.resolveUncertainCall(task.id, task.uncertainCallId, confirmedExecuted = false, nowMs = now)
            } else {
                store.updateTaskStatus(task.id, AgentTaskStatus.CANCELLED, nowMs = now)
            }
            store.appendEvent(task.id, "KILL_SWITCH_TASK", task.lane, "Dismissed background task ${task.id}", now)
            cancelledIds += task.id
        }
        val hasForegroundWebCua = activeJobs.keys.any { fgId ->
            taskMetaForeground[fgId] == true && store.getTask(fgId)?.lane == AgentLane.WEBVIEW_CUA
        }
        if (!hasForegroundWebCua) {
            webViewWorker?.cancelAll()
        }
        reflexEngine?.cancel()
        store.appendEvent("global", "KILL_SWITCH_ALL_BACKGROUND", AgentLane.TIER0_REFLEX, "Cancelled ${cancelledIds.size} background agent(s)", now)
        publishSnapshot()
        return cancelledIds.size
    }

    fun cancelAll(): Int {
        val now = clockMs()
        val cancelledIds = LinkedHashSet<String>()
        val ids = activeJobs.keys.toList()
        for (id in ids) {
            cancelTask(id)
            cancelledIds += id
        }
        for (task in store.listTasks(50)) {
            if (task.id in cancelledIds || !task.status.isActiveOrPaused) continue
            cancelPendingWebApprovalsForTask(task.id)
            if (!task.uncertainCallId.isNullOrBlank()) {
                store.resolveUncertainCall(task.id, task.uncertainCallId, confirmedExecuted = false, nowMs = now)
            } else {
                store.updateTaskStatus(task.id, AgentTaskStatus.CANCELLED, nowMs = now)
            }
            cancelledIds += task.id
        }
        webViewWorker?.cancelAll()
        val hasForegroundWebCua = activeJobs.keys.any { fgId ->
            taskMetaForeground[fgId] == true && store.getTask(fgId)?.lane == AgentLane.WEBVIEW_CUA
        }
        if (!hasForegroundWebCua) {
            webViewWorker?.cancelAll()
        }
        reflexEngine?.cancel()
        cancelAllPendingWebApprovals()
        store.appendEvent("global", "KILL_SWITCH_ALL", AgentLane.TIER0_REFLEX, "Cancelled ${cancelledIds.size} agent(s)", now)
        publishSnapshot()
        return cancelledIds.size
    }

    /**
     * Cancels all active agent runs and permanently purges persisted/ephemeral agent history
     * and recovery checkpoints (wired to user "Clear all local chats & data" privacy wipe).
     */
    fun clearAllPersistedRuns() {
        val ids = activeJobs.keys.toList()
        for (id in ids) {
            activeJobs.remove(id)?.cancel()
            taskMetaForeground.remove(id)
        }
        resumableStepRunners.clear()
        intentionallyPausedTaskIds.clear()
        webViewWorker?.cancelAll()
        val hasForegroundWebCua = activeJobs.keys.any { fgId ->
            taskMetaForeground[fgId] == true && store.getTask(fgId)?.lane == AgentLane.WEBVIEW_CUA
        }
        if (!hasForegroundWebCua) {
            webViewWorker?.cancelAll()
        }
        reflexEngine?.cancel()
        cancelAllPendingWebApprovals()
        store.purgeAllPersistedState()
        AgentRecoverySettings.deleteRecoverySnapshot(recoveryCheckpointFile)
        publishSnapshot()
    }

    fun resolvePendingWebApproval(approved: Boolean) {
        val head = synchronized(webApprovalLock) {
            val popped = pendingWebApprovals.removeFirstOrNull()
            pendingWebApprovalState = pendingWebApprovals.firstOrNull()?.request
            popped
        }
        head?.deferred?.complete(approved)
        publishSnapshot()
    }

    private fun cancelPendingWebApprovalsForTask(taskId: String) {
        val toDeny = mutableListOf<PendingApprovalWaiter>()
        synchronized(webApprovalLock) {
            val it = pendingWebApprovals.iterator()
            while (it.hasNext()) {
                val w = it.next()
                if (w.request.taskId == taskId) {
                    it.remove()
                    toDeny += w
                }
            }
            pendingWebApprovalState = pendingWebApprovals.firstOrNull()?.request
        }
        for (w in toDeny) {
            w.deferred.complete(false)
        }
    }

    private fun cancelAllPendingWebApprovals() {
        val toDeny = synchronized(webApprovalLock) {
            val list = pendingWebApprovals.toList()
            pendingWebApprovals.clear()
            pendingWebApprovalState = null
            list
        }
        for (w in toDeny) {
            w.deferred.complete(false)
        }
    }

    fun resolveUncertainTask(taskId: String, confirmedExecuted: Boolean) {
        val t = store.getTask(taskId) ?: return
        val ucid = t.uncertainCallId ?: return
        store.resolveUncertainCall(taskId, ucid, confirmedExecuted, clockMs())
        publishSnapshot()
    }

    suspend fun awaitTaskCompletion(taskId: String) {
        activeJobs[taskId]?.join()
    }

    fun shutdown() {
        cancelAll()
        scope.cancel()
        store.closeStore()
    }

    private suspend fun requestWebActionApproval(req: PendingWebActionApproval): Boolean {
        val waiter = PendingApprovalWaiter(req, CompletableDeferred())
        synchronized(webApprovalLock) {
            pendingWebApprovals.addLast(waiter)
            pendingWebApprovalState = pendingWebApprovals.firstOrNull()?.request
        }
        publishSnapshot()
        return try {
            waiter.deferred.await()
        } catch (ce: CancellationException) {
            // Never swallow Kill Switch / task cancellation into a false user refusal (#202 item 8).
            throw ce
        } catch (_: Throwable) {
            false
        } finally {
            synchronized(webApprovalLock) {
                pendingWebApprovals.remove(waiter)
                pendingWebApprovalState = pendingWebApprovals.firstOrNull()?.request
            }
            publishSnapshot()
        }
    }

    private fun launchGenericLaneTask(
        title: String,
        lane: AgentLane,
        priority: AgentPriority,
        envelope: TaskCapabilityEnvelope,
        isForegroundUserTask: Boolean,
        stepLabel: String,
        block: suspend (taskId: String) -> String,
    ): String {
        val taskId = "${lane.wire.take(4)}_${UUID.randomUUID().toString().take(8)}"
        val now = clockMs()
        store.upsertTask(
            AgentTaskRecord(
                id = taskId,
                title = title,
                lane = lane,
                priority = priority,
                status = AgentTaskStatus.QUEUED,
                envelope = envelope,
                brief = AgentBoundedLedger.compactBrief(title),
                isForegroundUserTask = isForegroundUserTask,
                startedAtMs = now,
                updatedAtMs = now,
            ),
        )
        store.appendEvent(taskId, "TASK_QUEUED", lane, title, now)
        taskMetaForeground[taskId] = isForegroundUserTask
        publishSnapshot()

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val myJob = coroutineContext[Job]
            val stepId = "${taskId}_s1"
            try {
                store.updateTaskStatus(taskId, AgentTaskStatus.RUNNING, nowMs = clockMs())
                store.upsertStep(AgentStepRecord(stepId, taskId, 1, stepLabel, lane, AgentStepStatus.RUNNING, "", now))
                publishSnapshot()
                val out = block(taskId)
                store.upsertStep(AgentStepRecord(stepId, taskId, 1, stepLabel, lane, AgentStepStatus.COMPLETED, out, now, clockMs()))
                store.updateTaskStatus(taskId, AgentTaskStatus.COMPLETED, evidence = out, nowMs = clockMs())
                store.appendEvent(taskId, "TASK_COMPLETED", lane, out, clockMs())
            } catch (c: CancellationException) {
                if (!intentionallyPausedTaskIds.contains(taskId)) {
                    store.upsertStep(AgentStepRecord(stepId, taskId, 1, stepLabel, lane, AgentStepStatus.CANCELLED, "Cancelled", now, clockMs()))
                    store.updateTaskStatus(taskId, AgentTaskStatus.CANCELLED, nowMs = clockMs())
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                store.upsertStep(AgentStepRecord(stepId, taskId, 1, stepLabel, lane, AgentStepStatus.FAILED, msg, now, clockMs()))
                store.updateTaskStatus(taskId, AgentTaskStatus.FAILED, errorMessage = msg, nowMs = clockMs())
                store.appendEvent(taskId, "TASK_FAILED", lane, msg, clockMs())
            } finally {
                if (myJob != null) {
                    activeJobs.remove(taskId, myJob)
                } else {
                    activeJobs.remove(taskId)
                }
                taskMetaForeground.remove(taskId)
                publishSnapshot()
            }
        }
        activeJobs[taskId] = job
        job.start()
        return taskId
    }

    private fun assertZeroDbTxBeforeIo() {
        check(!store.isTransactionActiveOnCurrentThread) {
            "NOCA invariant violated: attempted network/LLM/WebView I/O inside an active SQLite transaction!"
        }
    }

    private fun publishSnapshot() {
        val now = clockMs()
        val tasks = store.listTasks(24)
        val cards = tasks.map { t ->
            val steps = store.listSteps(t.id)
            val curStep = steps.lastOrNull()?.label ?: t.title
            val elapsed = if (t.finishedAtMs > 0L) (t.finishedAtMs - t.startedAtMs).coerceAtLeast(0L) else (now - t.startedAtMs).coerceAtLeast(0L)
            AgentTaskUiCard(
                task = t,
                currentStepLabel = curStep,
                steps = steps,
                elapsedMs = elapsed,
            )
        }
        val battery = batteryBannerRef.get()
        _uiSnapshot.value = MultiAgentUiSnapshot(
            cards = cards,
            screenLockedPaused = screenLockedFlow.value,
            pendingWebApproval = pendingWebApprovalState,
            lowBatteryBannerEn = if (battery.shouldShowBanner) battery.bannerMessageEn else "",
            lowBatteryBannerAr = if (battery.shouldShowBanner) battery.bannerMessageAr else "",
            batteryCriticalPaused = battery.phase == BatteryGuardPhase.CRITICAL_PAUSED ||
                battery.phase == BatteryGuardPhase.SHUTDOWN_SAVED,
            cuaExecutionMode = cuaExecutionModeFlow.value,
            activeTeachGuideStep = activeTeachGuideStepState,
        )
    }
}
