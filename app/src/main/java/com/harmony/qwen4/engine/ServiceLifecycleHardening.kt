// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.ApplicationExitInfo
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure JVM-testable monotonic generation fence for Android service `ACTION_STOP` intents.
 *
 * Prevents a stale queued/notification/idle `ACTION_STOP` intent from an earlier service run
 * from tearing down a newly launched active session:
 * - Unscoped manual stop (`expectedGeneration <= 0L`) is ALWAYS honored.
 * - Scoped stop (`expectedGeneration > 0L`) is honored ONLY when `expectedGeneration == currentGeneration()`.
 */
class ServiceGenerationFence(initialGeneration: Long = 0L) {
    private val generation = AtomicLong(initialGeneration.coerceAtLeast(0L))

    fun nextGeneration(): Long = generation.incrementAndGet()

    fun currentGeneration(): Long = generation.get()

    fun shouldHonorStop(expectedGeneration: Long): Boolean {
        if (expectedGeneration <= UNFENCED_GENERATION) return true
        return expectedGeneration == generation.get()
    }

    companion object {
        const val UNFENCED_GENERATION: Long = 0L
    }
}

/**
 * Result of evaluating [BoundedWakeLockGracePolicy] for a power-lock sync tick.
 */
data class WakeLockGraceDecision(
    val shouldHold: Boolean,
    val acquireTimeoutMs: Long,
    val inGraceWindow: Boolean,
)

/**
 * Bounded `6 s` idle-grace wake-lock hysteresis for [HarmonyEngineService] (`Sys #5`).
 *
 * Strictly Play Store March 2026 compliant:
 * - NEVER holds an unbounded wake lock (`acquireTimeoutMs` is always finite and positive when held).
 * - Grants at most [graceWindowMs] (`<= 6_000L` ms) ONLY on an `active -> idle` transition while
 *   the engine remains running so rapid multi-round tool calls / checkpoint flushes avoid kernel
 *   wake-lock thrashing before deep sleep.
 * - Immediately cancels any grace window on explicit stop (`explicitStop = true`) or `!engineRunning`.
 */
class BoundedWakeLockGracePolicy(
    graceWindowMs: Long = TEARDOWN_GRACE_MS,
    private val activeTimeoutMs: Long = DEFAULT_ACTIVE_TIMEOUT_MS,
) {
    val graceWindowMs: Long = graceWindowMs.coerceIn(1L, MAX_GRACE_MS)

    private val lock = Any()
    private var wasBaseHeld: Boolean = false
    private var graceDeadlineElapsedMs: Long = Long.MIN_VALUE

    fun evaluate(
        engineRunning: Boolean,
        baseShouldHold: Boolean,
        explicitStop: Boolean,
        nowElapsedMs: Long,
    ): WakeLockGraceDecision = synchronized(lock) {
        if (!engineRunning || explicitStop) {
            wasBaseHeld = false
            graceDeadlineElapsedMs = Long.MIN_VALUE
            return@synchronized WakeLockGraceDecision(
                shouldHold = false,
                acquireTimeoutMs = 0L,
                inGraceWindow = false,
            )
        }
        if (baseShouldHold) {
            wasBaseHeld = true
            graceDeadlineElapsedMs = Long.MIN_VALUE
            return@synchronized WakeLockGraceDecision(
                shouldHold = true,
                acquireTimeoutMs = activeTimeoutMs.coerceAtLeast(1L),
                inGraceWindow = false,
            )
        }
        // Transitioning active -> idle while engine is still running: start bounded <= 6 s grace once.
        if (wasBaseHeld) {
            wasBaseHeld = false
            graceDeadlineElapsedMs = nowElapsedMs + graceWindowMs
        }
        val deadline = graceDeadlineElapsedMs
        if (deadline != Long.MIN_VALUE && nowElapsedMs < deadline) {
            val remaining = (deadline - nowElapsedMs).coerceIn(1L, graceWindowMs)
            return@synchronized WakeLockGraceDecision(
                shouldHold = true,
                acquireTimeoutMs = remaining,
                inGraceWindow = true,
            )
        }
        graceDeadlineElapsedMs = Long.MIN_VALUE
        WakeLockGraceDecision(
            shouldHold = false,
            acquireTimeoutMs = 0L,
            inGraceWindow = false,
        )
    }

    fun reset() = synchronized(lock) {
        wasBaseHeld = false
        graceDeadlineElapsedMs = Long.MIN_VALUE
    }

    companion object {
        const val TEARDOWN_GRACE_MS: Long = 6_000L
        const val MAX_GRACE_MS: Long = 6_000L
        const val DEFAULT_ACTIVE_TIMEOUT_MS: Long = 10L * 60L * 1000L

        /**
         * Pure JVM-testable WakeLock renewal predicate (`#200 P1-1`): re-acquires with the new
         * timeout on BOTH `busy -> grace` entry (shortening to `<= 6 s`) AND `grace -> busy`
         * re-entry (extending back to `10 min` so a new inference turn within 6 s never loses
         * CPU WakeLock mid-inference!).
         */
        fun shouldRenewWakeLock(
            isHeld: Boolean,
            inGraceWindow: Boolean,
            wasInGraceWindow: Boolean,
            nowElapsedMs: Long,
            lastAcquireElapsedMs: Long,
            renewIntervalMs: Long,
        ): Boolean {
            val enteredGrace = inGraceWindow && !wasInGraceWindow
            val exitedGrace = !inGraceWindow && wasInGraceWindow
            return !isHeld ||
                enteredGrace ||
                exitedGrace ||
                (nowElapsedMs - lastAcquireElapsedMs) >= renewIntervalMs
        }
    }
}

/**
 * Pure JVM-testable bounded `6 s` teardown/checkpoint WakeLock guard (`Sys #5`).
 *
 * Guarantees:
 * - Always acquires with an explicit finite timeout strictly clamped to `1..6_000 ms` (NEVER unbounded).
 * - Always releases unconditionally in `finally` — even if the SQLite flush block throws.
 * - Safe, idempotent [releaseIfHeld] for `Service.onDestroy()` cleanup.
 */
class TeardownWakeLockGraceGuard(
    graceTimeoutMs: Long = BoundedWakeLockGracePolicy.TEARDOWN_GRACE_MS,
) {
    val boundedTimeoutMs: Long = graceTimeoutMs.coerceIn(1L, BoundedWakeLockGracePolicy.MAX_GRACE_MS)

    inline fun <T> runWithBoundedGrace(
        acquireBounded: (timeoutMs: Long) -> Unit,
        release: () -> Unit,
        block: () -> T,
    ): T {
        var acquired = false
        try {
            runCatching {
                acquireBounded(boundedTimeoutMs)
                acquired = true
            }
            return block()
        } finally {
            if (acquired) {
                runCatching { release() }
            }
        }
    }

    suspend inline fun <T> runWithBoundedGraceSuspend(
        crossinline acquireBounded: (timeoutMs: Long) -> Unit,
        crossinline release: () -> Unit,
        block: suspend () -> T,
    ): T {
        var acquired = false
        try {
            runCatching {
                acquireBounded(boundedTimeoutMs)
                acquired = true
            }
            return block()
        } finally {
            if (acquired) {
                runCatching { release() }
            }
        }
    }
}

/**
 * Minimal JVM-testable representation of an `ActivityManager.getHistoricalProcessExitReasons` record
 * for `:engine` crash reconciliation into [EngineLkgConfigStore].
 */
data class HistoricalEngineExit(
    val processName: String,
    val reason: Int,
    val timestampMs: Long,
)

/**
 * Live session hook wiring [EngineLkgConfigStore] into [HarmonyEngineService]:
 *
 * 1. Reconciles any unhandled native process crashes (`REASON_CRASH_NATIVE` / `REASON_CRASH`)
 *    from `ApplicationExitInfo` while ensuring `REASON_LOW_MEMORY` (LMKD) NEVER falsely poisons
 *    config strike counts.
 * 2. Guarantees `recordEngineExit(...)` fires AT MOST ONCE per launched session so a `failAndStop`
 *    followed by `onDestroy` never double-counts a single crash as 2 strikes.
 * 3. Pins the exact booted config and clears probation after 2 minutes of healthy monitor ticks.
 */
class EngineLkgSessionHook(
    private val store: EngineLkgConfigStore,
) {
    private val activeBootOpen = AtomicBoolean(false)

    /**
     * Reconciles historical `:engine` process exits newer than [lastHandledTimestampMs].
     * Returns the updated watermark timestamp (unchanged if no newer `:engine` exits existed).
     */
    fun reconcileHistoricalExits(
        exits: List<HistoricalEngineExit>,
        engineProcessName: String,
        lastHandledTimestampMs: Long,
    ): Long {
        val relevant = exits
            .asSequence()
            .filter { it.processName == engineProcessName && it.timestampMs > lastHandledTimestampMs }
            .sortedBy { it.timestampMs }
            .toList()
        if (relevant.isEmpty()) return lastHandledTimestampMs

        var newestTs = lastHandledTimestampMs
        for (ev in relevant) {
            if (ev.timestampMs > newestTs) {
                newestTs = ev.timestampMs
            }
            val kind = classifyExitReason(ev.reason)
            if (kind == EngineExitKind.STARTUP_CRASH) {
                store.recordEngineExit(
                    kind = EngineExitKind.STARTUP_CRASH,
                    historicalExitWallTimestampMs = ev.timestampMs,
                )
            }
        }
        return newestTs
    }

    fun beginLaunch(requested: HarmonyEngineService.StartConfig): LkgLaunchResolution {
        activeBootOpen.set(true)
        return store.prepareLaunch(requested)
    }

    fun onHealthyHeartbeat(isHealthy: Boolean = true): Boolean {
        if (!activeBootOpen.get()) return false
        return store.onEngineHealthyHeartbeat(isHealthy = isHealthy)
    }

    fun finishActiveBoot(kind: EngineExitKind): LkgStoreState? {
        if (!activeBootOpen.compareAndSet(true, false)) return null
        return store.recordEngineExit(kind)
    }

    fun readState(): LkgStoreState = store.readState()

    companion object {
        fun classifyExitReason(exitReason: Int): EngineExitKind = when (exitReason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_CRASH,
            -> EngineExitKind.STARTUP_CRASH
            ApplicationExitInfo.REASON_EXIT_SELF,
            ApplicationExitInfo.REASON_USER_REQUESTED,
            -> EngineExitKind.HEALTHY_STOP
            else -> EngineExitKind.LMKD_OR_EXTERNAL_KILL
        }

        /**
         * Evaluates strictly main-UI-process crashes (ignoring `:engine` / `:image_worker` exits
         * and OS LMKD/user stops) so secondary process restarts never falsely surface a main-app
         * crash banner.
         */
        fun evaluateMainProcessCrashes(
            exits: List<HistoricalEngineExit>,
            mainPackageName: String,
            lastHandledCrashTsMs: Long,
        ): MainProcessCrashSentinel.MainProcessCrashReport =
            MainProcessCrashSentinel.evaluateUnhandledMainCrashes(
                exits = exits,
                mainPackageName = mainPackageName,
                lastHandledCrashTsMs = lastHandledCrashTsMs,
            )
    }
}
