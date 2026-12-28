// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Privacy-first persistence policy for agent restart & low-battery recovery:
 * - Default = `true` (ON) so active agents and partial outputs survive app restarts and battery loss.
 * - Toggling OFF immediately switches to RAM-only ephemeral execution (`0` disk writes) AND wipes
 *   all existing persisted SQLite WAL rows + recovery checkpoint files on disk.
 * - Incognito sessions NEVER write recovery checkpoints or agent rows to disk even when enabled.
 */
object AgentRecoverySettings {
    const val PREF_KEY_AGENT_RESTART_RECOVERY: String = "agent_restart_recovery_enabled"
    const val DEFAULT_AGENT_RESTART_RECOVERY: Boolean = true
    const val RECOVERY_CHECKPOINT_FILENAME: String = "agent_recovery_checkpoint.json"

    fun shouldPersistToDisk(recoveryEnabled: Boolean, isIncognito: Boolean): Boolean =
        recoveryEnabled && !isIncognito

    /**
     * Atomically writes a recovery snapshot JSON (`tmp + rename`) strictly when
     * [shouldPersistToDisk] is `true`. Returns `false` with zero disk I/O otherwise.
     */
    fun writeAtomicRecoverySnapshot(
        checkpointFile: File?,
        recoveryEnabled: Boolean,
        isIncognito: Boolean,
        reason: AgentPauseReason,
        partialAssistantOutput: String,
        savedTaskIds: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (checkpointFile == null || !shouldPersistToDisk(recoveryEnabled, isIncognito)) return false
        return runCatching {
            checkpointFile.parentFile?.mkdirs()
            val payload = JSONObject().apply {
                put("version", 1)
                put("reason", reason.wire)
                put("saved_at_ms", nowMs)
                put("partial_assistant_output", partialAssistantOutput.take(8_192))
                put("saved_task_ids", JSONArray(savedTaskIds))
            }
            val tmp = File(checkpointFile.parentFile, "${checkpointFile.name}.tmp")
            tmp.writeText(payload.toString(), Charsets.UTF_8)
            if (checkpointFile.exists()) checkpointFile.delete()
            if (!tmp.renameTo(checkpointFile)) {
                tmp.copyTo(checkpointFile, overwrite = true)
                tmp.delete()
            }
            true
        }.getOrDefault(false)
    }

    fun deleteRecoverySnapshot(checkpointFile: File?) {
        if (checkpointFile == null) return
        runCatching { if (checkpointFile.exists()) checkpointFile.delete() }
        runCatching {
            val tmp = File(checkpointFile.parentFile, "${checkpointFile.name}.tmp")
            if (tmp.exists()) tmp.delete()
        }
    }
}

/**
 * Delegating [AgentStateStore] enforcing the user's `agent_restart_recovery_enabled` privacy
 * setting and Incognito no-write invariant:
 * - When `recoveryEnabled == true && !isIncognito`: delegates to [persistentStore] (SQLite WAL).
 * - When `recoveryEnabled == false` OR `isIncognito == true`: routes ALL reads/writes strictly to
 *   RAM-only [ephemeralStore] with ZERO disk writes to [persistentStore].
 * - Calling [setRecoveryEnabled]`(false)` immediately purges ALL persisted rows from
 *   [persistentStore] AND deletes any recovery checkpoint file on disk!
 */
class PrivacyControlledAgentStateStore(
    private val persistentStore: AgentStateStore,
    private val ephemeralStore: InMemoryAgentStateStore = InMemoryAgentStateStore(),
    initialRecoveryEnabled: Boolean = AgentRecoverySettings.DEFAULT_AGENT_RESTART_RECOVERY,
    private val isIncognitoProvider: () -> Boolean = { false },
    private val recoveryCheckpointFile: File? = null,
) : AgentStateStore {

    private val recoveryEnabledFlag = AtomicBoolean(initialRecoveryEnabled)
    // Pins every task created in Incognito/RAM-only mode to ephemeralStore for its entire lifetime
    // so flipping isIncognito -> false while a task is shutting down NEVER leaks rows/events into
    // persistent SQLite or triggers a FOREIGN KEY crash (#202 item 7).
    private val ephemeralTaskIds: MutableSet<String> = ConcurrentHashMap.newKeySet()

    val isRecoveryEnabled: Boolean
        get() = recoveryEnabledFlag.get()

    val isPersistingToDiskNow: Boolean
        get() = AgentRecoverySettings.shouldPersistToDisk(recoveryEnabledFlag.get(), isIncognitoProvider())

    private fun activeStore(): AgentStateStore =
        if (isPersistingToDiskNow) persistentStore else ephemeralStore

    private fun storeForTask(taskId: String): AgentStateStore =
        if (taskId in ephemeralTaskIds || !isPersistingToDiskNow) ephemeralStore else persistentStore

    fun purgeEphemeralState() {
        ephemeralTaskIds.clear()
        ephemeralStore.purgeAllPersistedState()
    }

    fun setRecoveryEnabled(enabled: Boolean) {
        recoveryEnabledFlag.set(enabled)
        if (!enabled) {
            persistentStore.purgeAllPersistedState()
            AgentRecoverySettings.deleteRecoverySnapshot(recoveryCheckpointFile)
        }
    }

    override val isTransactionActiveOnCurrentThread: Boolean
        get() = activeStore().isTransactionActiveOnCurrentThread

    override fun upsertTask(task: AgentTaskRecord) {
        if (!isPersistingToDiskNow || task.id in ephemeralTaskIds) {
            ephemeralTaskIds.add(task.id)
            ephemeralStore.upsertTask(task)
        } else {
            persistentStore.upsertTask(task)
        }
    }

    override fun getTask(taskId: String): AgentTaskRecord? = storeForTask(taskId).getTask(taskId)

    override fun listTasks(limit: Int): List<AgentTaskRecord> = activeStore().listTasks(limit)

    override fun updateTaskStatus(
        taskId: String,
        status: AgentTaskStatus,
        brief: String?,
        evidence: String?,
        errorMessage: String?,
        nowMs: Long,
    ) = storeForTask(taskId).updateTaskStatus(taskId, status, brief, evidence, errorMessage, nowMs)

    override fun saveTaskCheckpoint(
        taskId: String,
        checkpoint: AgentRecoveryCheckpoint,
        statusOverride: AgentTaskStatus?,
        nowMs: Long,
    ) = storeForTask(taskId).saveTaskCheckpoint(taskId, checkpoint, statusOverride, nowMs)

    override fun upsertStep(step: AgentStepRecord) = storeForTask(step.taskId).upsertStep(step)

    override fun listSteps(taskId: String): List<AgentStepRecord> = storeForTask(taskId).listSteps(taskId)

    override fun beginSideEffectingCall(
        taskId: String,
        stepId: String,
        callId: String,
        target: String,
        actionKind: String,
        redactedPayloadJson: String,
        nowMs: Long,
    ): Boolean = storeForTask(taskId).beginSideEffectingCall(
        taskId,
        stepId,
        callId,
        target,
        actionKind,
        redactedPayloadJson,
        nowMs,
    )

    override fun completeSideEffectingCall(taskId: String, callId: String, succeeded: Boolean, nowMs: Long) =
        storeForTask(taskId).completeSideEffectingCall(taskId, callId, succeeded, nowMs)

    override fun markUncertainCallForReconcile(taskId: String, callId: String, reason: String, nowMs: Long) =
        storeForTask(taskId).markUncertainCallForReconcile(taskId, callId, reason, nowMs)

    override fun canReplayCall(taskId: String, callId: String): Boolean =
        storeForTask(taskId).canReplayCall(taskId, callId)

    override fun resolveUncertainCall(taskId: String, callId: String, confirmedExecuted: Boolean, nowMs: Long) =
        storeForTask(taskId).resolveUncertainCall(taskId, callId, confirmedExecuted, nowMs)

    override fun listRequests(taskId: String): List<AgentRequestRecord> =
        storeForTask(taskId).listRequests(taskId)

    override fun appendEvent(
        taskId: String,
        eventType: String,
        lane: AgentLane,
        detail: String,
        nowMs: Long,
    ): AgentEventRecord = storeForTask(taskId).appendEvent(taskId, eventType, lane, detail, nowMs)

    override fun listEvents(taskId: String?, limit: Int): List<AgentEventRecord> =
        if (taskId != null) storeForTask(taskId).listEvents(taskId, limit) else activeStore().listEvents(null, limit)

    override fun recoverInterruptedTasksOnStartup(recoveryEnabled: Boolean, nowMs: Long): Int {
        recoveryEnabledFlag.set(recoveryEnabled)
        if (!recoveryEnabled) {
            val count = persistentStore.recoverInterruptedTasksOnStartup(recoveryEnabled = false, nowMs = nowMs)
            persistentStore.purgeAllPersistedState()
            AgentRecoverySettings.deleteRecoverySnapshot(recoveryCheckpointFile)
            return count
        }
        return persistentStore.recoverInterruptedTasksOnStartup(recoveryEnabled = true, nowMs = nowMs)
    }

    override fun purgeAllPersistedState() {
        ephemeralTaskIds.clear()
        persistentStore.purgeAllPersistedState()
        ephemeralStore.purgeAllPersistedState()
        AgentRecoverySettings.deleteRecoverySnapshot(recoveryCheckpointFile)
    }

    override fun closeStore() {
        persistentStore.closeStore()
    }
}
