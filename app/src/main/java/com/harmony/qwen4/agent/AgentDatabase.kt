// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.agent

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Deterministic 4-table NOCA FSM persistence contract (`tasks`, `steps`, `requests`, `events`).
 *
 * CRITICAL INVARIANT: ZERO LLM, network, MCP, or WebView I/O is EVER executed inside a database
 * transaction. Every method performs short, atomic row mutations and releases the WAL lock
 * immediately.
 */
interface AgentStateStore {
    val isTransactionActiveOnCurrentThread: Boolean

    fun upsertTask(task: AgentTaskRecord)
    fun getTask(taskId: String): AgentTaskRecord?
    fun listTasks(limit: Int = 50): List<AgentTaskRecord>
    fun updateTaskStatus(
        taskId: String,
        status: AgentTaskStatus,
        brief: String? = null,
        evidence: String? = null,
        errorMessage: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    )

    fun saveTaskCheckpoint(
        taskId: String,
        checkpoint: AgentRecoveryCheckpoint,
        statusOverride: AgentTaskStatus? = null,
        nowMs: Long = System.currentTimeMillis(),
    )

    fun upsertStep(step: AgentStepRecord)
    fun listSteps(taskId: String): List<AgentStepRecord>

    /**
     * Atomically records a side-effecting call as `IN_FLIGHT` in `requests` and binds
     * `tasks.uncertain_call_id = callId` BEFORE any network/MCP/WebView call leaves the device.
     * Returns `false` (fail-closed!) if `callId` already exists in `UNCERTAIN_RECONCILE` or `IN_FLIGHT`
     * to prevent blind double-execution / double-submit!
     */
    fun beginSideEffectingCall(
        taskId: String,
        stepId: String,
        callId: String,
        target: String,
        actionKind: String,
        redactedPayloadJson: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean

    fun completeSideEffectingCall(
        taskId: String,
        callId: String,
        succeeded: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    )

    /**
     * Marks an interrupted/timed-out in-flight side-effecting call as `UNCERTAIN_RECONCILE` and
     * transitions the owning task to `RECONCILE_REQUIRED` so it is NEVER blindly replayed.
     */
    fun markUncertainCallForReconcile(
        taskId: String,
        callId: String,
        reason: String,
        nowMs: Long = System.currentTimeMillis(),
    )

    fun canReplayCall(taskId: String, callId: String): Boolean

    fun resolveUncertainCall(
        taskId: String,
        callId: String,
        confirmedExecuted: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    )

    fun listRequests(taskId: String): List<AgentRequestRecord>

    fun appendEvent(
        taskId: String,
        eventType: String,
        lane: AgentLane,
        detail: String,
        nowMs: Long = System.currentTimeMillis(),
    ): AgentEventRecord

    fun listEvents(taskId: String? = null, limit: Int = 100): List<AgentEventRecord>

    /**
     * Crash/restart recovery on app startup:
     * - Any previously `RUNNING` task with a non-null `uncertain_call_id` ALWAYS fails closed to
     *   `RECONCILE_REQUIRED` (zero blind double-execution!).
     * - Non-side-effecting interrupted `RUNNING` / `QUEUED` / `WAITING_DEPENDENCY` / `WAITING_APPROVAL`
     *   tasks transition cleanly to `PAUSED_RESUMABLE` when [recoveryEnabled] is `true` (preserving
     *   every completed step, partial output, and checkpoint!), or `CANCELLED` when `false`.
     */
    fun recoverInterruptedTasksOnStartup(
        recoveryEnabled: Boolean = AgentRecoverySettings.DEFAULT_AGENT_RESTART_RECOVERY,
        nowMs: Long = System.currentTimeMillis(),
    ): Int

    /**
     * Immediately purges ALL persisted agent rows (`tasks`, `steps`, `requests`, `events`) when
     * the user disables restart recovery for privacy.
     */
    fun purgeAllPersistedState()

    fun closeStore() {}
}

/**
 * Production Android `SQLiteOpenHelper` implementing the exact 4-table NOCA SQLite WAL schema:
 * `tasks`, `steps`, `requests`, `events`.
 */
class SqliteAgentDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION),
    AgentStateStore {

    private val txActiveThreadLocal = ThreadLocal.withInitial { false }

    override val isTransactionActiveOnCurrentThread: Boolean
        get() = txActiveThreadLocal.get() == true

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.enableWriteAheadLogging() }
        runCatching { db.rawQuery("PRAGMA synchronous=NORMAL", null).use { it.moveToFirst() } }
        runCatching { db.rawQuery("PRAGMA temp_store=MEMORY", null).use { it.moveToFirst() } }
        runCatching { db.rawQuery("PRAGMA mmap_size=8388608", null).use { it.moveToFirst() } }
        runCatching { db.rawQuery("PRAGMA busy_timeout=5000", null).use { it.moveToFirst() } }
        runCatching { db.rawQuery("PRAGMA journal_size_limit=8388608", null).use { it.moveToFirst() } }
        runCatching { db.execSQL("PRAGMA foreign_keys=ON") }
    }

    override fun onCreate(db: SQLiteDatabase) {
        for (ddl in CREATE_TABLE_STATEMENTS) {
            db.execSQL(ddl)
        }
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        onCreate(db)
        if (oldVersion < 2) {
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN resume_reason TEXT NOT NULL DEFAULT ''") }
            runCatching { db.execSQL("ALTER TABLE tasks ADD COLUMN checkpoint_json TEXT NOT NULL DEFAULT ''") }
        }
    }

    private inline fun <T> inWriteTx(block: (SQLiteDatabase) -> T): T {
        val db = writableDatabase
        txActiveThreadLocal.set(true)
        db.beginTransactionNonExclusive()
        return try {
            val result = block(db)
            db.setTransactionSuccessful()
            result
        } finally {
            db.endTransaction()
            txActiveThreadLocal.set(false)
        }
    }

    override fun upsertTask(task: AgentTaskRecord) {
        inWriteTx { db ->
            val cv = ContentValues().apply {
                put("id", task.id)
                put("title", task.title)
                put("lane", task.lane.wire)
                put("priority", task.priority.level)
                put("status", task.status.wire)
                put("envelope_json", task.envelope.toJson().toString())
                put("brief", AgentBoundedLedger.compactBrief(task.brief))
                put("evidence", AgentBoundedLedger.compactEvidence(task.evidence))
                if (task.uncertainCallId != null) put("uncertain_call_id", task.uncertainCallId) else putNull("uncertain_call_id")
                put("is_foreground", if (task.isForegroundUserTask) 1 else 0)
                put("started_at_ms", task.startedAtMs)
                put("updated_at_ms", task.updatedAtMs)
                put("finished_at_ms", task.finishedAtMs)
                put("error_message", task.errorMessage)
                put("resume_reason", task.resumeReason)
                put("checkpoint_json", task.checkpointJson)
            }
            // Update-first prevents SQLite CONFLICT_REPLACE from executing DELETE+INSERT,
            // which would fire ON DELETE CASCADE and wipe child steps & side-effect requests!
            val updated = db.update(TABLE_TASKS, cv, "id = ?", arrayOf(task.id))
            if (updated == 0) {
                db.insertOrThrow(TABLE_TASKS, null, cv)
            }
        }
    }

    override fun getTask(taskId: String): AgentTaskRecord? {
        val db = readableDatabase
        db.query(TABLE_TASKS, null, "id = ?", arrayOf(taskId), null, null, null, "1").use { c ->
            if (!c.moveToFirst()) return null
            return readTaskCursor(c)
        }
    }

    override fun listTasks(limit: Int): List<AgentTaskRecord> {
        val db = readableDatabase
        val out = mutableListOf<AgentTaskRecord>()
        db.query(TABLE_TASKS, null, null, null, null, null, "updated_at_ms DESC", limit.coerceAtLeast(1).toString()).use { c ->
            while (c.moveToNext()) out += readTaskCursor(c)
        }
        return out
    }

    override fun updateTaskStatus(
        taskId: String,
        status: AgentTaskStatus,
        brief: String?,
        evidence: String?,
        errorMessage: String?,
        nowMs: Long,
    ) {
        inWriteTx { db ->
            val cv = ContentValues().apply {
                put("status", status.wire)
                put("updated_at_ms", nowMs)
                if (status.isTerminal) put("finished_at_ms", nowMs)
                if (brief != null) put("brief", AgentBoundedLedger.compactBrief(brief))
                if (evidence != null) put("evidence", AgentBoundedLedger.compactEvidence(evidence))
                if (errorMessage != null) put("error_message", errorMessage)
            }
            db.update(TABLE_TASKS, cv, "id = ?", arrayOf(taskId))
        }
    }

    override fun saveTaskCheckpoint(
        taskId: String,
        checkpoint: AgentRecoveryCheckpoint,
        statusOverride: AgentTaskStatus?,
        nowMs: Long,
    ) {
        inWriteTx { db ->
            val cv = ContentValues().apply {
                put("checkpoint_json", checkpoint.toJsonString())
                put("resume_reason", checkpoint.pauseReason.wire)
                put("updated_at_ms", nowMs)
                if (checkpoint.partialOutput.isNotBlank()) {
                    put("evidence", AgentBoundedLedger.compactEvidence(checkpoint.partialOutput))
                }
                if (statusOverride != null) {
                    put("status", statusOverride.wire)
                    if (statusOverride.isTerminal) put("finished_at_ms", nowMs)
                }
            }
            db.update(TABLE_TASKS, cv, "id = ?", arrayOf(taskId))
        }
    }

    override fun upsertStep(step: AgentStepRecord) {
        inWriteTx { db ->
            val cv = ContentValues().apply {
                put("id", step.id)
                put("task_id", step.taskId)
                put("seq", step.seq)
                put("label", step.label)
                put("lane", step.lane.wire)
                put("status", step.status.wire)
                put("detail", AgentBoundedLedger.compactBrief(step.detail))
                put("started_at_ms", step.startedAtMs)
                put("finished_at_ms", step.finishedAtMs)
            }
            db.insertWithOnConflict(TABLE_STEPS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun listSteps(taskId: String): List<AgentStepRecord> {
        val db = readableDatabase
        val out = mutableListOf<AgentStepRecord>()
        db.query(TABLE_STEPS, null, "task_id = ?", arrayOf(taskId), null, null, "seq ASC").use { c ->
            while (c.moveToNext()) {
                out += AgentStepRecord(
                    id = c.getString(c.getColumnIndexOrThrow("id")),
                    taskId = c.getString(c.getColumnIndexOrThrow("task_id")),
                    seq = c.getInt(c.getColumnIndexOrThrow("seq")),
                    label = c.getString(c.getColumnIndexOrThrow("label")),
                    lane = AgentLane.fromWire(c.getString(c.getColumnIndexOrThrow("lane"))),
                    status = AgentStepStatus.fromWire(c.getString(c.getColumnIndexOrThrow("status"))),
                    detail = c.getString(c.getColumnIndexOrThrow("detail")),
                    startedAtMs = c.getLong(c.getColumnIndexOrThrow("started_at_ms")),
                    finishedAtMs = c.getLong(c.getColumnIndexOrThrow("finished_at_ms")),
                )
            }
        }
        return out
    }

    override fun beginSideEffectingCall(
        taskId: String,
        stepId: String,
        callId: String,
        target: String,
        actionKind: String,
        redactedPayloadJson: String,
        nowMs: Long,
    ): Boolean = inWriteTx { db ->
        // Fail closed if task is missing, terminal, paused, in RECONCILE_REQUIRED, or already has
        // an unresolved uncertain_call_id (#241.2).
        db.query(TABLE_TASKS, arrayOf("status", "uncertain_call_id"), "id = ?", arrayOf(taskId), null, null, null, "1").use { c ->
            if (!c.moveToFirst()) return@inWriteTx false
            val st = AgentTaskStatus.fromWire(c.getString(0))
            val existingUncertain = if (c.isNull(1)) null else c.getString(1)
            if (st.isTerminal ||
                st == AgentTaskStatus.RECONCILE_REQUIRED ||
                st == AgentTaskStatus.PAUSED_RESUMABLE ||
                st == AgentTaskStatus.PAUSED_SCREEN_LOCK ||
                !existingUncertain.isNullOrBlank()
            ) {
                return@inWriteTx false
            }
        }
        db.query(TABLE_REQUESTS, arrayOf("status"), "call_id = ?", arrayOf(callId), null, null, null, "1").use { c ->
            if (c.moveToFirst()) {
                val st = AgentRequestStatus.fromWire(c.getString(0))
                if (st == AgentRequestStatus.IN_FLIGHT || st == AgentRequestStatus.UNCERTAIN_RECONCILE || st == AgentRequestStatus.COMPLETED) {
                    return@inWriteTx false
                }
            }
        }

        val reqCv = ContentValues().apply {
            put("id", UUID.randomUUID().toString())
            put("task_id", taskId)
            put("step_id", stepId)
            put("call_id", callId)
            put("target", target)
            put("action_kind", actionKind)
            put("side_effecting", 1)
            put("status", AgentRequestStatus.IN_FLIGHT.wire)
            put("redacted_payload_json", AgentBoundedLedger.compactEvidence(redactedPayloadJson))
            put("created_at_ms", nowMs)
            put("resolved_at_ms", 0L)
        }
        db.insertWithOnConflict(TABLE_REQUESTS, null, reqCv, SQLiteDatabase.CONFLICT_REPLACE)

        val taskCv = ContentValues().apply {
            put("uncertain_call_id", callId)
            put("updated_at_ms", nowMs)
        }
        db.update(TABLE_TASKS, taskCv, "id = ?", arrayOf(taskId))
        true
    }

    override fun completeSideEffectingCall(taskId: String, callId: String, succeeded: Boolean, nowMs: Long) {
        inWriteTx { db ->
            val reqCv = ContentValues().apply {
                put("status", if (succeeded) AgentRequestStatus.COMPLETED.wire else AgentRequestStatus.FAILED.wire)
                put("resolved_at_ms", nowMs)
            }
            db.update(TABLE_REQUESTS, reqCv, "task_id = ? AND call_id = ?", arrayOf(taskId, callId))

            val taskCv = ContentValues().apply {
                putNull("uncertain_call_id")
                put("updated_at_ms", nowMs)
            }
            db.update(TABLE_TASKS, taskCv, "id = ? AND uncertain_call_id = ?", arrayOf(taskId, callId))
        }
    }

    override fun markUncertainCallForReconcile(taskId: String, callId: String, reason: String, nowMs: Long) {
        inWriteTx { db ->
            val reqCv = ContentValues().apply {
                put("status", AgentRequestStatus.UNCERTAIN_RECONCILE.wire)
            }
            db.update(TABLE_REQUESTS, reqCv, "task_id = ? AND call_id = ?", arrayOf(taskId, callId))

            val taskCv = ContentValues().apply {
                put("status", AgentTaskStatus.RECONCILE_REQUIRED.wire)
                put("uncertain_call_id", callId)
                put("error_message", AgentBoundedLedger.compactBrief(reason))
                put("updated_at_ms", nowMs)
            }
            db.update(TABLE_TASKS, taskCv, "id = ?", arrayOf(taskId))

            val evCv = ContentValues().apply {
                put("task_id", taskId)
                put("event_type", "UNCERTAIN_CALL_RECONCILE")
                put("lane", AgentLane.TIER0_REFLEX.wire)
                put("detail", AgentBoundedLedger.compactBrief("call_id=$callId: $reason"))
                put("created_at_ms", nowMs)
            }
            db.insert(TABLE_EVENTS, null, evCv)
        }
    }

    override fun canReplayCall(taskId: String, callId: String): Boolean {
        val db = readableDatabase
        db.query(TABLE_TASKS, arrayOf("status", "uncertain_call_id"), "id = ?", arrayOf(taskId), null, null, null, "1").use { c ->
            if (c.moveToFirst()) {
                val st = AgentTaskStatus.fromWire(c.getString(0))
                val uc = if (c.isNull(1)) null else c.getString(1)
                if (st == AgentTaskStatus.RECONCILE_REQUIRED || !uc.isNullOrBlank()) return false
            }
        }
        db.query(TABLE_REQUESTS, arrayOf("status"), "call_id = ?", arrayOf(callId), null, null, null, "1").use { c ->
            if (c.moveToFirst()) {
                val st = AgentRequestStatus.fromWire(c.getString(0))
                return st != AgentRequestStatus.IN_FLIGHT &&
                    st != AgentRequestStatus.UNCERTAIN_RECONCILE &&
                    st != AgentRequestStatus.COMPLETED
            }
        }
        return true
    }

    override fun resolveUncertainCall(taskId: String, callId: String, confirmedExecuted: Boolean, nowMs: Long) {
        inWriteTx { db ->
            val reqCv = ContentValues().apply {
                put("status", if (confirmedExecuted) AgentRequestStatus.COMPLETED.wire else AgentRequestStatus.CANCELLED.wire)
                put("resolved_at_ms", nowMs)
            }
            db.update(TABLE_REQUESTS, reqCv, "task_id = ? AND call_id = ?", arrayOf(taskId, callId))

            val taskCv = ContentValues().apply {
                putNull("uncertain_call_id")
                put("status", if (confirmedExecuted) AgentTaskStatus.COMPLETED.wire else AgentTaskStatus.CANCELLED.wire)
                put("updated_at_ms", nowMs)
                put("finished_at_ms", nowMs)
            }
            db.update(TABLE_TASKS, taskCv, "id = ?", arrayOf(taskId))

            val evCv = ContentValues().apply {
                put("task_id", taskId)
                put("event_type", "RECONCILE_RESOLVED")
                put("lane", AgentLane.TIER0_REFLEX.wire)
                put("detail", "call_id=$callId confirmed_executed=$confirmedExecuted")
                put("created_at_ms", nowMs)
            }
            db.insert(TABLE_EVENTS, null, evCv)
        }
    }

    override fun listRequests(taskId: String): List<AgentRequestRecord> {
        val db = readableDatabase
        val out = mutableListOf<AgentRequestRecord>()
        db.query(TABLE_REQUESTS, null, "task_id = ?", arrayOf(taskId), null, null, "created_at_ms ASC").use { c ->
            while (c.moveToNext()) {
                out += AgentRequestRecord(
                    id = c.getString(c.getColumnIndexOrThrow("id")),
                    taskId = c.getString(c.getColumnIndexOrThrow("task_id")),
                    stepId = c.getString(c.getColumnIndexOrThrow("step_id")),
                    callId = c.getString(c.getColumnIndexOrThrow("call_id")),
                    target = c.getString(c.getColumnIndexOrThrow("target")),
                    actionKind = c.getString(c.getColumnIndexOrThrow("action_kind")),
                    sideEffecting = c.getInt(c.getColumnIndexOrThrow("side_effecting")) != 0,
                    status = AgentRequestStatus.fromWire(c.getString(c.getColumnIndexOrThrow("status"))),
                    redactedPayloadJson = c.getString(c.getColumnIndexOrThrow("redacted_payload_json")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                    resolvedAtMs = c.getLong(c.getColumnIndexOrThrow("resolved_at_ms")),
                )
            }
        }
        return out
    }

    override fun appendEvent(
        taskId: String,
        eventType: String,
        lane: AgentLane,
        detail: String,
        nowMs: Long,
    ): AgentEventRecord {
        val compact = AgentBoundedLedger.compactBrief(detail)
        val rowId = inWriteTx { db ->
            val cv = ContentValues().apply {
                put("task_id", taskId)
                put("event_type", eventType)
                put("lane", lane.wire)
                put("detail", compact)
                put("created_at_ms", nowMs)
            }
            db.insert(TABLE_EVENTS, null, cv)
        }
        return AgentEventRecord(rowId, taskId, eventType, lane, compact, nowMs)
    }

    override fun listEvents(taskId: String?, limit: Int): List<AgentEventRecord> {
        val db = readableDatabase
        val out = mutableListOf<AgentEventRecord>()
        val sel = if (taskId != null) "task_id = ?" else null
        val args = if (taskId != null) arrayOf(taskId) else null
        db.query(TABLE_EVENTS, null, sel, args, null, null, "id DESC", limit.coerceAtLeast(1).toString()).use { c ->
            while (c.moveToNext()) {
                out += AgentEventRecord(
                    id = c.getLong(c.getColumnIndexOrThrow("id")),
                    taskId = c.getString(c.getColumnIndexOrThrow("task_id")),
                    eventType = c.getString(c.getColumnIndexOrThrow("event_type")),
                    lane = AgentLane.fromWire(c.getString(c.getColumnIndexOrThrow("lane"))),
                    detail = c.getString(c.getColumnIndexOrThrow("detail")),
                    createdAtMs = c.getLong(c.getColumnIndexOrThrow("created_at_ms")),
                )
            }
        }
        return out.reversed()
    }

    override fun recoverInterruptedTasksOnStartup(recoveryEnabled: Boolean, nowMs: Long): Int = inWriteTx { db ->
        var recovered = 0
        db.query(
            TABLE_TASKS,
            arrayOf("id", "uncertain_call_id", "evidence", "checkpoint_json"),
            "status IN (?, ?, ?, ?)",
            arrayOf(
                AgentTaskStatus.RUNNING.wire,
                AgentTaskStatus.QUEUED.wire,
                AgentTaskStatus.WAITING_DEPENDENCY.wire,
                AgentTaskStatus.WAITING_APPROVAL.wire,
            ),
            null,
            null,
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val tid = c.getString(0)
                val ucid = if (c.isNull(1)) null else c.getString(1)
                val existingEvidence = if (c.isNull(2)) "" else c.getString(2)
                val existingCpRaw = if (c.isNull(3)) "" else c.getString(3)
                if (!ucid.isNullOrBlank()) {
                    val reqCv = ContentValues().apply { put("status", AgentRequestStatus.UNCERTAIN_RECONCILE.wire) }
                    db.update(TABLE_REQUESTS, reqCv, "task_id = ? AND call_id = ?", arrayOf(tid, ucid))
                    val tCv = ContentValues().apply {
                        put("status", AgentTaskStatus.RECONCILE_REQUIRED.wire)
                        put("error_message", "Interrupted while side-effecting call $ucid was in flight — inspect before retrying")
                        put("updated_at_ms", nowMs)
                    }
                    db.update(TABLE_TASKS, tCv, "id = ?", arrayOf(tid))
                } else if (recoveryEnabled) {
                    var maxDoneSeq = 0
                    db.query(
                        TABLE_STEPS,
                        arrayOf("MAX(seq)"),
                        "task_id = ? AND status = ?",
                        arrayOf(tid, AgentStepStatus.COMPLETED.wire),
                        null,
                        null,
                        null,
                    ).use { sc ->
                        if (sc.moveToFirst() && !sc.isNull(0)) {
                            maxDoneSeq = sc.getInt(0).coerceAtLeast(0)
                        }
                    }
                    val prevCp = AgentRecoveryCheckpoint.fromJsonString(existingCpRaw)
                    val cp = AgentRecoveryCheckpoint(
                        lastCompletedStepSeq = maxOf(maxDoneSeq, prevCp?.lastCompletedStepSeq ?: 0),
                        partialOutput = prevCp?.partialOutput?.ifBlank { existingEvidence } ?: existingEvidence,
                        webCuaUrl = prevCp?.webCuaUrl.orEmpty(),
                        dependencyTaskIds = prevCp?.dependencyTaskIds.orEmpty(),
                        pauseReason = AgentPauseReason.APP_RESTART,
                        savedAtMs = nowMs,
                    )
                    val tCv = ContentValues().apply {
                        put("status", AgentTaskStatus.PAUSED_RESUMABLE.wire)
                        put("resume_reason", AgentPauseReason.APP_RESTART.wire)
                        put("checkpoint_json", cp.toJsonString())
                        put("updated_at_ms", nowMs)
                    }
                    db.update(TABLE_TASKS, tCv, "id = ?", arrayOf(tid))
                } else {
                    val tCv = ContentValues().apply {
                        put("status", AgentTaskStatus.CANCELLED.wire)
                        put("updated_at_ms", nowMs)
                        put("finished_at_ms", nowMs)
                    }
                    db.update(TABLE_TASKS, tCv, "id = ?", arrayOf(tid))
                }
                recovered++
            }
        }
        recovered
    }

    override fun purgeAllPersistedState() {
        inWriteTx { db ->
            db.delete(TABLE_EVENTS, null, null)
            db.delete(TABLE_REQUESTS, null, null)
            db.delete(TABLE_STEPS, null, null)
            db.delete(TABLE_TASKS, null, null)
        }
        runCatching { writableDatabase.execSQL("PRAGMA wal_checkpoint(TRUNCATE)") }
    }

    override fun closeStore() {
        runCatching { close() }
    }

    private fun readTaskCursor(c: android.database.Cursor): AgentTaskRecord {
        val envJson = runCatching { JSONObject(c.getString(c.getColumnIndexOrThrow("envelope_json"))) }.getOrNull()
        val uIdx = c.getColumnIndexOrThrow("uncertain_call_id")
        val rrIdx = c.getColumnIndex("resume_reason")
        val cpIdx = c.getColumnIndex("checkpoint_json")
        return AgentTaskRecord(
            id = c.getString(c.getColumnIndexOrThrow("id")),
            title = c.getString(c.getColumnIndexOrThrow("title")),
            lane = AgentLane.fromWire(c.getString(c.getColumnIndexOrThrow("lane"))),
            priority = AgentPriority.fromLevel(c.getInt(c.getColumnIndexOrThrow("priority"))),
            status = AgentTaskStatus.fromWire(c.getString(c.getColumnIndexOrThrow("status"))),
            envelope = TaskCapabilityEnvelope.fromJson(envJson),
            brief = c.getString(c.getColumnIndexOrThrow("brief")),
            evidence = c.getString(c.getColumnIndexOrThrow("evidence")),
            uncertainCallId = if (c.isNull(uIdx)) null else c.getString(uIdx),
            isForegroundUserTask = c.getInt(c.getColumnIndexOrThrow("is_foreground")) != 0,
            startedAtMs = c.getLong(c.getColumnIndexOrThrow("started_at_ms")),
            updatedAtMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms")),
            finishedAtMs = c.getLong(c.getColumnIndexOrThrow("finished_at_ms")),
            errorMessage = c.getString(c.getColumnIndexOrThrow("error_message")),
            resumeReason = if (rrIdx >= 0 && !c.isNull(rrIdx)) c.getString(rrIdx) else "",
            checkpointJson = if (cpIdx >= 0 && !c.isNull(cpIdx)) c.getString(cpIdx) else "",
        )
    }

    companion object {
        const val DB_NAME = "harmony_noca_agents.db"
        const val DB_VERSION = 2

        const val TABLE_TASKS = "tasks"
        const val TABLE_STEPS = "steps"
        const val TABLE_REQUESTS = "requests"
        const val TABLE_EVENTS = "events"

        val EXACT_FOUR_TABLES: Set<String> = setOf(TABLE_TASKS, TABLE_STEPS, TABLE_REQUESTS, TABLE_EVENTS)

        val CREATE_TABLE_STATEMENTS: List<String> = listOf(
            """
            CREATE TABLE IF NOT EXISTS tasks (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                lane TEXT NOT NULL,
                priority INTEGER NOT NULL DEFAULT 2,
                status TEXT NOT NULL,
                envelope_json TEXT NOT NULL,
                brief TEXT NOT NULL DEFAULT '',
                evidence TEXT NOT NULL DEFAULT '',
                uncertain_call_id TEXT,
                is_foreground INTEGER NOT NULL DEFAULT 0,
                started_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                finished_at_ms INTEGER NOT NULL DEFAULT 0,
                error_message TEXT NOT NULL DEFAULT '',
                resume_reason TEXT NOT NULL DEFAULT '',
                checkpoint_json TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS steps (
                id TEXT PRIMARY KEY,
                task_id TEXT NOT NULL,
                seq INTEGER NOT NULL,
                label TEXT NOT NULL,
                lane TEXT NOT NULL,
                status TEXT NOT NULL,
                detail TEXT NOT NULL DEFAULT '',
                started_at_ms INTEGER NOT NULL,
                finished_at_ms INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(task_id) REFERENCES tasks(id) ON DELETE CASCADE
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_steps_task_seq ON steps(task_id, seq)",
            """
            CREATE TABLE IF NOT EXISTS requests (
                id TEXT PRIMARY KEY,
                task_id TEXT NOT NULL,
                step_id TEXT NOT NULL,
                call_id TEXT NOT NULL UNIQUE,
                target TEXT NOT NULL,
                action_kind TEXT NOT NULL,
                side_effecting INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL,
                redacted_payload_json TEXT NOT NULL DEFAULT '{}',
                created_at_ms INTEGER NOT NULL,
                resolved_at_ms INTEGER NOT NULL DEFAULT 0,
                FOREIGN KEY(task_id) REFERENCES tasks(id) ON DELETE CASCADE
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_requests_task ON requests(task_id, created_at_ms)",
            """
            CREATE TABLE IF NOT EXISTS events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                task_id TEXT NOT NULL,
                event_type TEXT NOT NULL,
                lane TEXT NOT NULL,
                detail TEXT NOT NULL DEFAULT '',
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS idx_events_task_ts ON events(task_id, created_at_ms)",
        )
    }
}

/**
 * Thread-safe pure-JVM implementation of the exact 4-table [AgentStateStore] contract for unit tests
 * and zero-disk incognito mode. Enforces identical bounded-ledger and `uncertain_call_id` invariants.
 */
class InMemoryAgentStateStore : AgentStateStore {
    private val tasks = ConcurrentHashMap<String, AgentTaskRecord>()
    private val steps = ConcurrentHashMap<String, ConcurrentHashMap<String, AgentStepRecord>>()
    private val requestsByCallId = ConcurrentHashMap<String, AgentRequestRecord>()
    private val events = CopyOnWriteArrayList<AgentEventRecord>()
    private val eventSeq = AtomicLong(1L)
    private val lock = Any()

    private val txDepthThreadLocal = ThreadLocal.withInitial { 0 }

    override val isTransactionActiveOnCurrentThread: Boolean
        get() = (txDepthThreadLocal.get() ?: 0) > 0

    private inline fun <T> withAtomic(block: () -> T): T = synchronized(lock) {
        val prev = txDepthThreadLocal.get() ?: 0
        txDepthThreadLocal.set(prev + 1)
        try {
            block()
        } finally {
            txDepthThreadLocal.set(prev)
        }
    }

    override fun upsertTask(task: AgentTaskRecord) = withAtomic {
        tasks[task.id] = task.copy(
            brief = AgentBoundedLedger.compactBrief(task.brief),
            evidence = AgentBoundedLedger.compactEvidence(task.evidence),
        )
    }

    override fun getTask(taskId: String): AgentTaskRecord? = tasks[taskId]

    override fun listTasks(limit: Int): List<AgentTaskRecord> =
        tasks.values.sortedByDescending { it.updatedAtMs }.take(limit.coerceAtLeast(1))

    override fun updateTaskStatus(
        taskId: String,
        status: AgentTaskStatus,
        brief: String?,
        evidence: String?,
        errorMessage: String?,
        nowMs: Long,
    ) = withAtomic {
        val old = tasks[taskId] ?: return@withAtomic
        tasks[taskId] = old.copy(
            status = status,
            brief = brief?.let { AgentBoundedLedger.compactBrief(it) } ?: old.brief,
            evidence = evidence?.let { AgentBoundedLedger.compactEvidence(it) } ?: old.evidence,
            errorMessage = errorMessage ?: old.errorMessage,
            updatedAtMs = nowMs,
            finishedAtMs = if (status.isTerminal) nowMs else old.finishedAtMs,
        )
    }

    override fun saveTaskCheckpoint(
        taskId: String,
        checkpoint: AgentRecoveryCheckpoint,
        statusOverride: AgentTaskStatus?,
        nowMs: Long,
    ) = withAtomic {
        val old = tasks[taskId] ?: return@withAtomic
        val nextStatus = statusOverride ?: old.status
        tasks[taskId] = old.copy(
            status = nextStatus,
            evidence = if (checkpoint.partialOutput.isNotBlank()) {
                AgentBoundedLedger.compactEvidence(checkpoint.partialOutput)
            } else {
                old.evidence
            },
            resumeReason = checkpoint.pauseReason.wire,
            checkpointJson = checkpoint.toJsonString(),
            updatedAtMs = nowMs,
            finishedAtMs = if (nextStatus.isTerminal) nowMs else old.finishedAtMs,
        )
    }

    override fun upsertStep(step: AgentStepRecord) = withAtomic {
        val map = steps.computeIfAbsent(step.taskId) { ConcurrentHashMap() }
        map[step.id] = step.copy(detail = AgentBoundedLedger.compactBrief(step.detail))
    }

    override fun listSteps(taskId: String): List<AgentStepRecord> =
        steps[taskId]?.values?.sortedBy { it.seq }.orEmpty()

    override fun beginSideEffectingCall(
        taskId: String,
        stepId: String,
        callId: String,
        target: String,
        actionKind: String,
        redactedPayloadJson: String,
        nowMs: Long,
    ): Boolean = withAtomic {
        val t = tasks[taskId] ?: return@withAtomic false
        if (!t.uncertainCallId.isNullOrBlank() ||
            t.status.isTerminal ||
            t.status == AgentTaskStatus.RECONCILE_REQUIRED ||
            t.status == AgentTaskStatus.PAUSED_RESUMABLE ||
            t.status == AgentTaskStatus.PAUSED_SCREEN_LOCK
        ) {
            return@withAtomic false
        }
        val prevReq = requestsByCallId[callId]
        if (prevReq != null && (
                prevReq.status == AgentRequestStatus.IN_FLIGHT ||
                    prevReq.status == AgentRequestStatus.UNCERTAIN_RECONCILE ||
                    prevReq.status == AgentRequestStatus.COMPLETED
                )
        ) {
            return@withAtomic false
        }
        requestsByCallId[callId] = AgentRequestRecord(
            id = UUID.randomUUID().toString(),
            taskId = taskId,
            stepId = stepId,
            callId = callId,
            target = target,
            actionKind = actionKind,
            sideEffecting = true,
            status = AgentRequestStatus.IN_FLIGHT,
            redactedPayloadJson = AgentBoundedLedger.compactEvidence(redactedPayloadJson),
            createdAtMs = nowMs,
        )
        tasks[taskId] = t.copy(uncertainCallId = callId, updatedAtMs = nowMs)
        true
    }

    override fun completeSideEffectingCall(taskId: String, callId: String, succeeded: Boolean, nowMs: Long): Unit = withAtomic {
        requestsByCallId[callId]?.let { r ->
            if (r.taskId == taskId) {
                requestsByCallId[callId] = r.copy(
                    status = if (succeeded) AgentRequestStatus.COMPLETED else AgentRequestStatus.FAILED,
                    resolvedAtMs = nowMs,
                )
            }
        }
        tasks[taskId]?.let { t ->
            if (t.uncertainCallId == callId) {
                tasks[taskId] = t.copy(uncertainCallId = null, updatedAtMs = nowMs)
            }
        }
        Unit
    }

    override fun markUncertainCallForReconcile(taskId: String, callId: String, reason: String, nowMs: Long) = withAtomic {
        requestsByCallId[callId]?.let { r ->
            if (r.taskId == taskId) {
                requestsByCallId[callId] = r.copy(status = AgentRequestStatus.UNCERTAIN_RECONCILE)
            }
        }
        tasks[taskId]?.let { t ->
            tasks[taskId] = t.copy(
                status = AgentTaskStatus.RECONCILE_REQUIRED,
                uncertainCallId = callId,
                errorMessage = AgentBoundedLedger.compactBrief(reason),
                updatedAtMs = nowMs,
            )
        }
        events += AgentEventRecord(
            id = eventSeq.getAndIncrement(),
            taskId = taskId,
            eventType = "UNCERTAIN_CALL_RECONCILE",
            lane = AgentLane.TIER0_REFLEX,
            detail = AgentBoundedLedger.compactBrief("call_id=$callId: $reason"),
            createdAtMs = nowMs,
        )
    }

    override fun canReplayCall(taskId: String, callId: String): Boolean = withAtomic {
        val t = tasks[taskId]
        if (t != null && (t.status == AgentTaskStatus.RECONCILE_REQUIRED || !t.uncertainCallId.isNullOrBlank())) {
            return@withAtomic false
        }
        val req = requestsByCallId[callId] ?: return@withAtomic true
        req.status != AgentRequestStatus.IN_FLIGHT &&
            req.status != AgentRequestStatus.UNCERTAIN_RECONCILE &&
            req.status != AgentRequestStatus.COMPLETED
    }

    override fun resolveUncertainCall(taskId: String, callId: String, confirmedExecuted: Boolean, nowMs: Long) = withAtomic {
        requestsByCallId[callId]?.let { r ->
            if (r.taskId == taskId) {
                requestsByCallId[callId] = r.copy(
                    status = if (confirmedExecuted) AgentRequestStatus.COMPLETED else AgentRequestStatus.CANCELLED,
                    resolvedAtMs = nowMs,
                )
            }
        }
        tasks[taskId]?.let { t ->
            tasks[taskId] = t.copy(
                uncertainCallId = null,
                status = if (confirmedExecuted) AgentTaskStatus.COMPLETED else AgentTaskStatus.CANCELLED,
                updatedAtMs = nowMs,
                finishedAtMs = nowMs,
            )
        }
        events += AgentEventRecord(
            id = eventSeq.getAndIncrement(),
            taskId = taskId,
            eventType = "RECONCILE_RESOLVED",
            lane = AgentLane.TIER0_REFLEX,
            detail = "call_id=$callId confirmed_executed=$confirmedExecuted",
            createdAtMs = nowMs,
        )
    }

    override fun listRequests(taskId: String): List<AgentRequestRecord> =
        requestsByCallId.values.filter { it.taskId == taskId }.sortedBy { it.createdAtMs }

    override fun appendEvent(
        taskId: String,
        eventType: String,
        lane: AgentLane,
        detail: String,
        nowMs: Long,
    ): AgentEventRecord = withAtomic {
        val rec = AgentEventRecord(
            id = eventSeq.getAndIncrement(),
            taskId = taskId,
            eventType = eventType,
            lane = lane,
            detail = AgentBoundedLedger.compactBrief(detail),
            createdAtMs = nowMs,
        )
        events += rec
        rec
    }

    override fun listEvents(taskId: String?, limit: Int): List<AgentEventRecord> {
        val filtered = if (taskId != null) events.filter { it.taskId == taskId } else events.toList()
        return filtered.takeLast(limit.coerceAtLeast(1))
    }

    override fun recoverInterruptedTasksOnStartup(recoveryEnabled: Boolean, nowMs: Long): Int = withAtomic {
        var count = 0
        for ((id, t) in tasks.entries) {
            if (t.status == AgentTaskStatus.RUNNING ||
                t.status == AgentTaskStatus.QUEUED ||
                t.status == AgentTaskStatus.WAITING_DEPENDENCY ||
                t.status == AgentTaskStatus.WAITING_APPROVAL
            ) {
                if (!t.uncertainCallId.isNullOrBlank()) {
                    requestsByCallId[t.uncertainCallId]?.let { r ->
                        requestsByCallId[t.uncertainCallId] = r.copy(status = AgentRequestStatus.UNCERTAIN_RECONCILE)
                    }
                    tasks[id] = t.copy(
                        status = AgentTaskStatus.RECONCILE_REQUIRED,
                        errorMessage = "Interrupted while side-effecting call ${t.uncertainCallId} was in flight — inspect before retrying",
                        updatedAtMs = nowMs,
                    )
                } else if (recoveryEnabled) {
                    val maxDoneSeq = steps[id]?.values
                        ?.filter { it.status == AgentStepStatus.COMPLETED }
                        ?.maxOfOrNull { it.seq } ?: 0
                    val prevCp = AgentRecoveryCheckpoint.fromJsonString(t.checkpointJson)
                    val cp = AgentRecoveryCheckpoint(
                        lastCompletedStepSeq = maxOf(maxDoneSeq, prevCp?.lastCompletedStepSeq ?: 0),
                        partialOutput = prevCp?.partialOutput?.ifBlank { t.evidence } ?: t.evidence,
                        webCuaUrl = prevCp?.webCuaUrl.orEmpty(),
                        dependencyTaskIds = prevCp?.dependencyTaskIds.orEmpty(),
                        pauseReason = AgentPauseReason.APP_RESTART,
                        savedAtMs = nowMs,
                    )
                    tasks[id] = t.copy(
                        status = AgentTaskStatus.PAUSED_RESUMABLE,
                        resumeReason = AgentPauseReason.APP_RESTART.wire,
                        checkpointJson = cp.toJsonString(),
                        updatedAtMs = nowMs,
                    )
                } else {
                    tasks[id] = t.copy(
                        status = AgentTaskStatus.CANCELLED,
                        updatedAtMs = nowMs,
                        finishedAtMs = nowMs,
                    )
                }
                count++
            }
        }
        count
    }

    override fun purgeAllPersistedState() = withAtomic {
        tasks.clear()
        steps.clear()
        requestsByCallId.clear()
        events.clear()
    }
}
