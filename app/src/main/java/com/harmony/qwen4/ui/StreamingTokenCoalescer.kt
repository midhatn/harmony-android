// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import com.harmony.qwen4.data.ContextMeter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Frame-paced streaming UI coalescer engineered for 50–150+ tok/s DFlash2 bursts on 120 Hz
 * displays without adding TTFT latency:
 *
 * - **0 ms First-Token TTFT:** the very first non-empty token (or any explicit `forceImmediate`
 *   event such as `<think>` -> answer transition, tool call, error, or completion) emits
 *   immediately on the caller path without waiting for a coalescing window.
 * - **Bounded UI Mutation Cadence:** subsequent tokens arriving within [intervalMs] (`24 ms`
 *   default = `~41.6 Hz`, cleanly aligned to 3 vsyncs on 120 Hz displays) are accumulated into
 *   internal buffers with zero intermediate `StateFlow` mutations or full-text `String` copies.
 * - **Guaranteed Trailing Flush:** if tokens arrive inside a coalescing window and the stream then
 *   pauses, a single trailing coroutine timer flushes the buffered text once the window expires so
 *   no partial output is ever stranded.
 * - **Exact Final Text:** [finish] cancels any pending timer and immediately flushes any buffered
 *   tail so final emitted text is 100% character-identical to uncoalesced concatenation.
 */
class StreamingTokenCoalescer(
    private val scope: CoroutineScope,
    private val intervalMs: Long = DEFAULT_COALESCE_INTERVAL_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onFlush: (snapshot: Snapshot) -> Unit,
) {
    data class Snapshot(
        val reasoning: String,
        val content: String,
        val isFinal: Boolean,
        val timestampMs: Long,
        val contentEstimatedTokens: Int = -1,
        val reasoningEstimatedTokens: Int = -1,
    )

    private val lock = Any()
    private val emitLock = Any()
    private val reasoningBuf = StringBuilder()
    private val contentBuf = StringBuilder()
    private val reasoningEstimator = ContextMeter.IncrementalEstimator()
    private val contentEstimator = ContextMeter.IncrementalEstimator()
    private var cachedReasoningStr: String = ""
    private var cachedContentStr: String = ""
    private var reasoningStringDirty: Boolean = false
    private var contentStringDirty: Boolean = false
    private val finished = AtomicBoolean(false)

    @Volatile
    private var cancelled: Boolean = false
    private var nextEmitSeq: Long = 0L
    private var lastDeliveredSeq: Long = 0L

    private var hasEmittedFirst: Boolean = false
    private var lastFlushMs: Long = Long.MIN_VALUE
    private var dirty: Boolean = false
    private var pendingTimerJob: Job? = null

    private val _emitCount = AtomicInteger(0)
    val emitCount: Int
        get() = _emitCount.get()

    fun <R> withReasoningChars(block: (CharSequence) -> R): R = synchronized(lock) { block(reasoningBuf) }

    fun <R> withContentChars(block: (CharSequence) -> R): R = synchronized(lock) { block(contentBuf) }

    fun reasoningLength(): Int = synchronized(lock) { reasoningBuf.length }

    fun contentLength(): Int = synchronized(lock) { contentBuf.length }

    fun currentReasoningString(): String = synchronized(lock) { snapshotReasoningLocked() }

    fun currentContentString(): String = synchronized(lock) { snapshotContentLocked() }

    fun replaceReasoning(replacement: String, forceFlush: Boolean = false) {
        val pending = synchronized(lock) {
            if (finished.get() || cancelled) return
            reasoningBuf.setLength(0)
            reasoningBuf.append(replacement)
            reasoningEstimator.reset(replacement)
            cachedReasoningStr = replacement
            reasoningStringDirty = false
            dirty = true
            maybeBuildFlushSnapshotLocked(forceImmediate = forceFlush, isFinal = false)
        }
        if (pending != null) {
            emitSerialized(pending.first, pending.second)
        }
    }

    fun replaceContent(replacement: String, forceFlush: Boolean = false) {
        val pending = synchronized(lock) {
            if (finished.get() || cancelled) return
            contentBuf.setLength(0)
            contentBuf.append(replacement)
            contentEstimator.reset(replacement)
            cachedContentStr = replacement
            contentStringDirty = false
            dirty = true
            maybeBuildFlushSnapshotLocked(forceImmediate = forceFlush, isFinal = false)
        }
        if (pending != null) {
            emitSerialized(pending.first, pending.second)
        }
    }

    fun clearContent(forceFlush: Boolean = false) {
        val pending = synchronized(lock) {
            if (finished.get() || cancelled) return
            contentBuf.setLength(0)
            contentEstimator.reset()
            cachedContentStr = ""
            contentStringDirty = false
            dirty = true
            maybeBuildFlushSnapshotLocked(forceImmediate = forceFlush, isFinal = false)
        }
        if (pending != null) {
            emitSerialized(pending.first, pending.second)
        }
    }

    fun append(
        reasoningDelta: String = "",
        contentDelta: String = "",
        forceImmediate: Boolean = false,
    ) {
        if (reasoningDelta.isEmpty() && contentDelta.isEmpty() && !forceImmediate) return
        val pending = synchronized(lock) {
            if (finished.get() || cancelled) return
            if (reasoningDelta.isNotEmpty()) {
                reasoningBuf.append(reasoningDelta)
                reasoningEstimator.append(reasoningDelta)
                reasoningStringDirty = true
                dirty = true
            }
            if (contentDelta.isNotEmpty()) {
                contentBuf.append(contentDelta)
                contentEstimator.append(contentDelta)
                contentStringDirty = true
                dirty = true
            }
            maybeBuildFlushSnapshotLocked(forceImmediate = forceImmediate, isFinal = false)
        }
        if (pending != null) {
            emitSerialized(pending.first, pending.second)
        }
    }

    /**
     * Immediately flushes any buffered delta (or emits an explicit forced refresh even when text
     * buffers are unchanged, e.g., when tool calls or loop-break metadata updated).
     */
    fun flushNow(emitIfClean: Boolean = false) {
        val pending = synchronized(lock) {
            if (finished.get() || cancelled) return
            if (!dirty && !emitIfClean) return
            pendingTimerJob?.cancel()
            pendingTimerJob = null
            buildSequencedSnapshotLocked(nowMs = clockMs(), isFinal = false)
        }
        emitSerialized(pending.first, pending.second)
    }

    /**
     * Finalizes the stream: cancels any pending trailing timer and synchronously flushes exact
     * accumulated text once so no characters are ever lost.
     */
    fun finish(emitIfClean: Boolean = true) {
        val pending = synchronized(lock) {
            if (cancelled || !finished.compareAndSet(false, true)) return
            pendingTimerJob?.cancel()
            pendingTimerJob = null
            if (!dirty && !emitIfClean) return
            buildSequencedSnapshotLocked(nowMs = clockMs(), isFinal = true)
        }
        emitSerialized(pending.first, pending.second)
    }

    /**
     * Cancels any pending trailing flush without emitting further UI updates (e.g., turn superseded).
     */
    fun cancel() {
        val timerToCancel = synchronized(lock) {
            cancelled = true
            finished.set(true)
            val prev = pendingTimerJob
            pendingTimerJob = null
            prev
        }
        timerToCancel?.cancel()
        synchronized(emitLock) {
            cancelled = true
        }
    }

    private fun emitSerialized(seq: Long, snap: Snapshot) {
        synchronized(emitLock) {
            if (cancelled || seq <= lastDeliveredSeq) return
            lastDeliveredSeq = seq
            _emitCount.incrementAndGet()
            onFlush(snap)
        }
    }

    private fun maybeBuildFlushSnapshotLocked(
        forceImmediate: Boolean,
        isFinal: Boolean,
    ): Pair<Long, Snapshot>? {
        if (!dirty && !forceImmediate) return null
        val now = clockMs()
        val isFirstToken = !hasEmittedFirst && (reasoningBuf.isNotEmpty() || contentBuf.isNotEmpty())
        val elapsed = if (lastFlushMs == Long.MIN_VALUE) Long.MAX_VALUE else (now - lastFlushMs).coerceAtLeast(0L)
        if (forceImmediate || isFirstToken || intervalMs <= 0L || elapsed >= intervalMs) {
            pendingTimerJob?.cancel()
            pendingTimerJob = null
            return buildSequencedSnapshotLocked(nowMs = now, isFinal = isFinal)
        }
        // Inside coalescing window: schedule ONE trailing timer so buffered tokens are never stranded
        if (pendingTimerJob == null || pendingTimerJob?.isActive != true) {
            val waitMs = (intervalMs - elapsed).coerceAtLeast(1L)
            pendingTimerJob = scope.launch {
                val thisJob = coroutineContext[Job]
                delay(waitMs)
                val trailing = synchronized(lock) {
                    if (pendingTimerJob === thisJob) {
                        pendingTimerJob = null
                    }
                    if (finished.get() || cancelled || !dirty) {
                        null
                    } else {
                        buildSequencedSnapshotLocked(nowMs = clockMs(), isFinal = false)
                    }
                }
                if (trailing != null) {
                    emitSerialized(trailing.first, trailing.second)
                }
            }
        }
        return null
    }

    private fun snapshotReasoningLocked(): String {
        if (reasoningStringDirty) {
            cachedReasoningStr = reasoningBuf.toString()
            reasoningStringDirty = false
        }
        return cachedReasoningStr
    }

    private fun snapshotContentLocked(): String {
        if (contentStringDirty) {
            cachedContentStr = contentBuf.toString()
            contentStringDirty = false
        }
        return cachedContentStr
    }

    private fun buildSequencedSnapshotLocked(nowMs: Long, isFinal: Boolean): Pair<Long, Snapshot> {
        dirty = false
        hasEmittedFirst = true
        lastFlushMs = nowMs
        val seq = ++nextEmitSeq
        return seq to Snapshot(
            reasoning = snapshotReasoningLocked(),
            content = snapshotContentLocked(),
            isFinal = isFinal,
            timestampMs = nowMs,
            contentEstimatedTokens = contentEstimator.currentTokens(),
            reasoningEstimatedTokens = reasoningEstimator.currentTokens(),
        )
    }

    companion object {
        const val DEFAULT_COALESCE_INTERVAL_MS: Long = 24L
    }
}

/**
 * O(1)-prior context token tracker for live streaming turns: precomputes the immutable prefix
 * token sum for all prior messages ONCE at turn start, avoiding O(N_messages × chars) re-scans
 * on every 40 Hz streaming UI flush.
 */
class StreamingContextTokenTracker(
    private val basePriorTokens: Int,
    private val includePerMessageOverhead: Boolean,
) {
    @Volatile
    private var reportedUsageTotal: Int = -1
    private val estimatorLock = Any()
    private val contentEstimator = ContextMeter.IncrementalEstimator()
    private val reasoningEstimator = ContextMeter.IncrementalEstimator()
    private var lastTrackedContent: String = ""
    private var lastTrackedReasoning: String = ""

    /**
     * Records authoritative server-reported `usage` (`prompt_tokens + completion_tokens`) so live
     * context metering and the 85% compaction warning reflect attached documents, vision/video
     * tokens, and tool schemas instead of being overwritten by character-based estimates.
     */
    fun recordServerUsage(promptTokens: Int, completionTokens: Int): Int {
        val total = (promptTokens.coerceAtLeast(0) + completionTokens.coerceAtLeast(0))
        if (total > 0) {
            reportedUsageTotal = total
        }
        return total
    }

    /**
     * O(1) total lookup when token counts were maintained incrementally by [StreamingTokenCoalescer].
     */
    fun estimateTotalFromCounts(
        contentTokens: Int,
        reasoningTokens: Int,
    ): Int {
        val reported = reportedUsageTotal
        if (reported > 0) return reported
        val activeTokens = contentTokens.coerceAtLeast(0) +
            reasoningTokens.coerceAtLeast(0) +
            if (includePerMessageOverhead) 4 else 0
        return (basePriorTokens + activeTokens).coerceAtLeast(0)
    }

    fun estimateTotal(
        streamingContent: CharSequence,
        streamingReasoning: CharSequence,
    ): Int {
        val reported = reportedUsageTotal
        if (reported > 0) return reported
        val activeTokens = synchronized(estimatorLock) {
            val contentTok = updateIncrementalEstimateLocked(
                estimator = contentEstimator,
                previous = lastTrackedContent,
                current = streamingContent,
                setPrevious = { lastTrackedContent = it },
            )
            val reasoningTok = updateIncrementalEstimateLocked(
                estimator = reasoningEstimator,
                previous = lastTrackedReasoning,
                current = streamingReasoning,
                setPrevious = { lastTrackedReasoning = it },
            )
            contentTok + reasoningTok + if (includePerMessageOverhead) 4 else 0
        }
        return (basePriorTokens + activeTokens).coerceAtLeast(0)
    }

    private fun updateIncrementalEstimateLocked(
        estimator: ContextMeter.IncrementalEstimator,
        previous: String,
        current: CharSequence,
        setPrevious: (String) -> Unit,
    ): Int {
        if (current is String && current === previous) {
            return estimator.currentTokens()
        }
        val prevLen = previous.length
        if (current is String && prevLen > 0 && current.length >= prevLen && matchesPrefixAnchors(current, previous)) {
            if (current.length > prevLen) {
                estimator.append(current, startIndex = prevLen, endIndex = current.length)
                setPrevious(current)
            }
            return estimator.currentTokens()
        }
        estimator.reset(current)
        setPrevious(if (current is String) current else "")
        return estimator.currentTokens()
    }

    private fun matchesPrefixAnchors(current: CharSequence, previous: String): Boolean {
        val len = previous.length
        if (current[0] != previous[0] || current[len - 1] != previous[len - 1]) return false
        if (len > 2 && current[len ushr 1] != previous[len ushr 1]) return false
        return true
    }

    companion object {
        fun fromConversation(
            messages: List<ChatMessage>,
            streamingMessageId: String,
            compactedSummary: String,
            compactedUpToSeq: Int,
            priorTokensOverride: Int? = null,
        ): StreamingContextTokenTracker {
            if (priorTokensOverride != null && priorTokensOverride > 0) {
                return StreamingContextTokenTracker(
                    basePriorTokens = priorTokensOverride,
                    includePerMessageOverhead = true,
                )
            }
            val hasCompaction = compactedSummary.isNotBlank() && compactedUpToSeq >= 0
            val activeWindow = if (hasCompaction) {
                messages.filter { it.seq > compactedUpToSeq && it.id != streamingMessageId }
            } else {
                messages.filter { it.id != streamingMessageId }
            }
            val summaryTokens = if (hasCompaction) ContextMeter.estimateTokens(compactedSummary) + 16 else 0
            val lastUsage = activeWindow.lastOrNull { it.promptTokens > 0 || it.completionTokens > 0 }
            if (lastUsage != null && !hasCompaction) {
                val tailIdx = activeWindow.indexOfLast { it.id == lastUsage.id }
                val extra = activeWindow.drop(tailIdx + 1).sumOf {
                    ContextMeter.estimateTokens(it.content) + ContextMeter.estimateTokens(it.reasoning)
                }
                return StreamingContextTokenTracker(
                    basePriorTokens = (lastUsage.promptTokens + lastUsage.completionTokens + extra).coerceAtLeast(0),
                    includePerMessageOverhead = false,
                )
            }
            val priorSum = summaryTokens + activeWindow.sumOf {
                ContextMeter.estimateTokens(it.content) + ContextMeter.estimateTokens(it.reasoning) + 4
            }
            return StreamingContextTokenTracker(
                basePriorTokens = priorSum.coerceAtLeast(0),
                includePerMessageOverhead = true,
            )
        }
    }
}

/**
 * Serializes periodic mid-stream SQLite checkpoints against the authoritative final turn write
 * (`[P1-3]` / Round-2 `[P1-A]`).
 *
 * Guarantees that an asynchronous mid-stream checkpoint (`interrupted = true`, partial content)
 * can NEVER overwrite a finalized assistant turn (`interrupted = false`, complete content):
 * 1. [markFinalized] atomically blocks any new checkpoints and cancels any pending checkpoint job.
 * 2. Both checkpoint writes and final persistence writes execute strictly serialized under [writeMutex],
 *    with checkpoints re-checking `turnFinalized` AFTER acquiring the lock.
 * 3. [runFinalWrite] cancels and joins any already-executing checkpoint BEFORE acquiring [writeMutex],
 *    ensuring the final row ALWAYS commits strictly last.
 */
class StreamTurnCheckpointCoordinator {
    private val turnFinalized = AtomicBoolean(false)
    private val checkpointInFlight = AtomicBoolean(false)
    private val activeCheckpointJob = AtomicReference<Job?>(null)
    private val writeMutex = Mutex()

    val isFinalized: Boolean
        get() = turnFinalized.get()

    /**
     * Atomically prevents any subsequent checkpoints from launching and cancels any pending
     * checkpoint coroutine. Safe to invoke synchronously from `finally`.
     */
    fun markFinalized() {
        turnFinalized.set(true)
        activeCheckpointJob.get()?.cancel()
    }

    /**
     * Launches at most one concurrent mid-stream checkpoint on [dispatcher]. Returns `false` if
     * the turn is already finalized or a checkpoint is already in flight.
     */
    fun launchCheckpoint(
        scope: CoroutineScope,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        writeBlock: suspend () -> Unit,
    ): Boolean {
        if (turnFinalized.get()) return false
        if (!checkpointInFlight.compareAndSet(false, true)) return false
        if (turnFinalized.get()) {
            checkpointInFlight.set(false)
            return false
        }
        lateinit var currentJob: Job
        val job = scope.launch(context = dispatcher, start = CoroutineStart.LAZY) {
            try {
                if (turnFinalized.get()) return@launch
                writeMutex.withLock {
                    if (turnFinalized.get()) return@withLock
                    writeBlock()
                }
            } finally {
                activeCheckpointJob.compareAndSet(currentJob, null)
                checkpointInFlight.set(false)
            }
        }
        currentJob = job
        activeCheckpointJob.set(job)
        if (turnFinalized.get()) {
            activeCheckpointJob.compareAndSet(job, null)
            job.cancel()
            checkpointInFlight.set(false)
            return false
        }
        job.start()
        return true
    }

    /**
     * Marks the turn finalized, awaits completion of any in-flight checkpoint, and executes
     * [finalWriteBlock] strictly AFTER any prior checkpoint under [writeMutex].
     */
    suspend fun runFinalWrite(finalWriteBlock: suspend () -> Unit) {
        turnFinalized.set(true)
        activeCheckpointJob.getAndSet(null)?.let { ckJob ->
            ckJob.cancel()
            ckJob.join()
        }
        writeMutex.withLock {
            finalWriteBlock()
        }
    }
}
