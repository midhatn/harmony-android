// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure policy & debounce controller for Wave-15B RAM-only typing pre-warm (`POST /api/prewarm`).
 *
 * Guarantees:
 * - Zero disk wear (`0 B` flash writes — engine L1 RAM LRU only).
 * - Fires only after `debounceMs` (`350 ms`) of typing pause once draft length >= `minChars` (`24`).
 * - Immediately cancels any pending timer OR in-flight HTTP call when the user types again,
 *   switches chats, disables the toggle, stops the engine, backgrounds the app, or taps Send.
 * - Never surfaces HTTP `202` (`busy` / `thermal` / `low_memory` / `cancelled`) or transport
 *   cancellations as user errors.
 */
data class TypingPrewarmSnapshot(
    val port: Int,
    val apiKey: String,
    val messages: List<WireChatMessage>,
    val draftText: String,
    val reasoningEffort: String,
)

object TypingPrewarmPolicy {
    fun shouldTrigger(
        enabled: Boolean,
        endpointMode: EndpointMode,
        engineRunning: Boolean,
        modelLoaded: Boolean,
        isGenerating: Boolean,
        hasPendingMedia: Boolean,
        draftText: String,
        minChars: Int = HarmonyPreferences.TYPING_PREWARM_MIN_CHARS,
    ): Boolean {
        if (!enabled) return false
        if (endpointMode != EndpointMode.LOCAL_NPU) return false
        if (!engineRunning || !modelLoaded) return false
        if (isGenerating || hasPendingMedia) return false
        return draftText.trim().length >= minChars
    }
}

/**
 * Pure policy for Speculative Typing-Start Engine & System-Prefix Pre-Warm (`Zero-Cold-Start TTFT`).
 *
 * Unlike the full-draft 24-char prewarm, this fires on the user's **first few characters** (`>= 3`)
 * so Hexagon CDSP wakes out of idle sleep and the active session system-prompt / history prefix is
 * warm in L1 RAM KV cache BEFORE the user finishes typing and presses Send.
 *
 * Strict safety & battery invariants:
 * - NEVER wakes in background (`isUiForeground == false`) or screen-off (`isScreenInteractive == false`).
 * - Battery-aware: blocked when `isPowerSaveMode == true` or battery `< 15%` while unplugged.
 * - Thermal-aware: blocked when `thermalStatus >= THERMAL_STATUS_MODERATE`.
 * - Rate-limited strictly once per `30 s` via [TypingStartPrefixPrewarmer].
 */
object TypingStartPrefixPrewarmPolicy {
    const val DEFAULT_DEBOUNCE_MS: Long = 400L
    const val DEFAULT_RATE_LIMIT_MS: Long = 30_000L
    const val DEFAULT_MIN_CHARS: Int = 3
    const val MIN_UNPLUGGED_BATTERY_PCT: Int = 15

    /**
     * Pure device/foreground/battery/thermal gate shared by both typing-start prefix pre-warm
     * (warm engine) and cold `:engine` typing-start auto-wake (`[P0-1]`, stopped engine).
     */
    fun isDeviceReadyForTypingWake(
        isUiForeground: Boolean,
        isScreenInteractive: Boolean,
        batteryPercent: Int = 100,
        isCharging: Boolean = false,
        isPowerSaveMode: Boolean = false,
        thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    ): Boolean {
        if (!isUiForeground || !isScreenInteractive) return false
        if (isPowerSaveMode) return false
        if (!isCharging && batteryPercent in 0 until MIN_UNPLUGGED_BATTERY_PCT) return false
        if (thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) return false
        return true
    }

    fun shouldTrigger(
        enabled: Boolean,
        endpointMode: EndpointMode,
        engineRunning: Boolean,
        modelLoaded: Boolean,
        isGenerating: Boolean,
        isUiForeground: Boolean,
        isScreenInteractive: Boolean,
        batteryPercent: Int = 100,
        isCharging: Boolean = false,
        isPowerSaveMode: Boolean = false,
        thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
        draftText: String,
        minChars: Int = DEFAULT_MIN_CHARS,
    ): Boolean {
        if (!enabled) return false
        if (endpointMode != EndpointMode.LOCAL_NPU) return false
        if (!engineRunning || !modelLoaded) return false
        if (isGenerating) return false
        if (!isDeviceReadyForTypingWake(
                isUiForeground = isUiForeground,
                isScreenInteractive = isScreenInteractive,
                batteryPercent = batteryPercent,
                isCharging = isCharging,
                isPowerSaveMode = isPowerSaveMode,
                thermalStatus = thermalStatus,
            )
        ) {
            return false
        }
        return draftText.trim().length >= minChars.coerceAtLeast(1)
    }

    /**
     * Retains strictly the contiguous leading text-only prefix of [snapshot] before any
     * media-bearing turn so the lightweight typing-start prefix ping warms an exact KV prefix
     * without deleting middle multimodal turns (`0` visual token work, `0` corrupted prefixes).
     */
    fun toLightweightPrefixPingSnapshot(snapshot: TypingPrewarmSnapshot): TypingPrewarmSnapshot {
        val contiguousTextPrefix = snapshot.messages
            .takeWhile { it.attachments.isEmpty() }
            .filter { it.content.isNotBlank() }
        // Keep short wake text ONLY when no text-only system/history prefix exists so /api/prewarm always has >=1 token.
        val wakeDraft = if (contiguousTextPrefix.isEmpty()) snapshot.draftText.trim().take(64) else ""
        return snapshot.copy(
            messages = contiguousTextPrefix,
            draftText = wakeDraft,
        )
    }
}

/**
 * Debounced (`400 ms`) and monotonic-clock rate-limited (`30 s`) speculative typing-start engine &
 * prefix pre-warmer. Never fires in background/screen-off, never self-cancels an already-dispatched
 * wake ping on continued eligible typing, and cancels immediately on Send/background/ineligibility.
 */
class TypingStartPrefixPrewarmer(
    private val scope: CoroutineScope,
    val debounceMs: Long = TypingStartPrefixPrewarmPolicy.DEFAULT_DEBOUNCE_MS,
    val minIntervalMs: Long = TypingStartPrefixPrewarmPolicy.DEFAULT_RATE_LIMIT_MS,
    private val clockMs: () -> Long = { monotonicClockMs() },
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val dispatch: suspend (TypingPrewarmSnapshot) -> PrewarmResult,
    private val onResult: (PrewarmResult) -> Unit = {},
) {
    private val lock = Any()
    private var activeJob: Job? = null
    private var dispatchedInFlight: Boolean = false
    private var lastFiredAtMs: Long = Long.MIN_VALUE

    val isActiveOrPending: Boolean
        get() = synchronized(lock) { activeJob?.isActive == true }

    val isDispatchInFlight: Boolean
        get() = synchronized(lock) { dispatchedInFlight && activeJob?.isActive == true }

    fun remainingCooldownMs(nowMs: Long = clockMs()): Long = synchronized(lock) {
        remainingCooldownMsLocked(nowMs)
    }

    private fun remainingCooldownMsLocked(nowMs: Long): Long {
        if (lastFiredAtMs == Long.MIN_VALUE) return 0L
        val elapsed = (nowMs - lastFiredAtMs).coerceAtLeast(0L)
        return (minIntervalMs - elapsed).coerceAtLeast(0L)
    }

    /**
     * Updates the rate-limit clock when another prewarm path (e.g., full-draft 24-char prewarm)
     * already warmed CDSP + prefix, avoiding redundant back-to-back pings within `30 s`.
     */
    fun markPrewarmedNow(nowMs: Long = clockMs()) {
        synchronized(lock) {
            lastFiredAtMs = nowMs
        }
    }

    fun onTypingChanged(
        eligible: Boolean,
        snapshot: TypingPrewarmSnapshot?,
    ) {
        var prevJob: Job? = null
        var newJob: Job? = null
        synchronized(lock) {
            if (eligible && dispatchedInFlight && activeJob?.isActive == true) {
                return
            }
            prevJob = activeJob
            activeJob = null
            dispatchedInFlight = false
            if (eligible && snapshot != null && remainingCooldownMsLocked(clockMs()) <= 0L) {
                val pingSnap = TypingStartPrefixPrewarmPolicy.toLightweightPrefixPingSnapshot(snapshot)
                if (pingSnap.messages.isNotEmpty() || pingSnap.draftText.isNotBlank()) {
                    lateinit var selfJob: Job
                    selfJob = scope.launch(start = CoroutineStart.LAZY) {
                        try {
                            delay(debounceMs.coerceAtLeast(0L))
                            val allowed = synchronized(lock) {
                                val nowAtFire = clockMs()
                                if (activeJob !== selfJob || remainingCooldownMsLocked(nowAtFire) > 0L) {
                                    false
                                } else {
                                    lastFiredAtMs = nowAtFire
                                    dispatchedInFlight = true
                                    true
                                }
                            }
                            if (!allowed) return@launch
                            val res = dispatch(pingSnap)
                            onResult(res)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            // Strictly silent best-effort CDSP/prefix wake ping
                        } finally {
                            synchronized(lock) {
                                if (activeJob === selfJob) {
                                    activeJob = null
                                    dispatchedInFlight = false
                                }
                            }
                        }
                    }
                    activeJob = selfJob
                    newJob = selfJob
                }
            }
        }
        prevJob?.cancel()
        newJob?.start()
    }

    /**
     * Zero-Main-Thread-work variant: runs ONLY O(1) eligibility + cancellation on the caller
     * thread, and defers [buildSnapshot] (conversation compaction & lightweight prefix slicing)
     * strictly onto [dispatcher] AFTER [debounceMs] expires.
     */
    fun onTypingChangedDeferred(
        eligible: Boolean,
        dispatcher: CoroutineDispatcher = computeDispatcher,
        buildSnapshot: (suspend () -> TypingPrewarmSnapshot?)?,
    ) {
        var prevJob: Job? = null
        var newJob: Job? = null
        synchronized(lock) {
            // Once the debounce has fired and the lightweight prefix wake ping is in flight,
            // continued eligible typing MUST NOT cancel it and burn the 30 s rate-limit window.
            if (eligible && dispatchedInFlight && activeJob?.isActive == true) {
                return
            }
            prevJob = activeJob
            activeJob = null
            dispatchedInFlight = false
            if (eligible && buildSnapshot != null && remainingCooldownMsLocked(clockMs()) <= 0L) {
                lateinit var selfJob: Job
                selfJob = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        delay(debounceMs.coerceAtLeast(0L))
                        val prevFiredAt = synchronized(lock) {
                            val nowAtFire = clockMs()
                            if (activeJob !== selfJob || remainingCooldownMsLocked(nowAtFire) > 0L) {
                                null
                            } else {
                                val prior = lastFiredAtMs
                                lastFiredAtMs = nowAtFire
                                dispatchedInFlight = true
                                prior
                            }
                        } ?: return@launch
                        val rawSnap = withContext(dispatcher) { buildSnapshot() }
                        val pingSnap = rawSnap?.let {
                            TypingStartPrefixPrewarmPolicy.toLightweightPrefixPingSnapshot(it)
                        }
                        if (pingSnap == null || (pingSnap.messages.isEmpty() && pingSnap.draftText.isBlank())) {
                            synchronized(lock) {
                                if (activeJob === selfJob) {
                                    lastFiredAtMs = prevFiredAt
                                    dispatchedInFlight = false
                                }
                            }
                            return@launch
                        }
                        val res = dispatch(pingSnap)
                        onResult(res)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Strictly silent best-effort CDSP/prefix wake ping
                    } finally {
                        synchronized(lock) {
                            if (activeJob === selfJob) {
                                activeJob = null
                                dispatchedInFlight = false
                            }
                        }
                    }
                }
                activeJob = selfJob
                newJob = selfJob
            }
        }
        prevJob?.cancel()
        newJob?.start()
    }

    fun cancelActive(resetRateLimit: Boolean = false) {
        val toCancel = synchronized(lock) {
            val prev = activeJob
            activeJob = null
            dispatchedInFlight = false
            if (resetRateLimit) {
                lastFiredAtMs = Long.MIN_VALUE
            }
            prev
        }
        toCancel?.cancel()
    }

    companion object {
        internal fun monotonicClockMs(): Long {
            val rt = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
            return if (rt > 0L) rt else System.nanoTime() / 1_000_000L
        }
    }
}

class TypingPrewarmController(
    private val scope: CoroutineScope,
    private val debounceMs: Long = HarmonyPreferences.TYPING_PREWARM_DEBOUNCE_MS,
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val dispatch: suspend (TypingPrewarmSnapshot) -> PrewarmResult,
    private val onResult: (PrewarmResult) -> Unit = {},
) {
    private var activeJob: Job? = null
    @Volatile
    private var lastCompletedFingerprint: String? = null

    val isActiveOrPending: Boolean
        get() = activeJob?.isActive == true

    fun onDraftChanged(
        eligible: Boolean,
        snapshot: TypingPrewarmSnapshot?,
    ) {
        activeJob?.cancel()
        activeJob = null
        if (!eligible || snapshot == null) return

        val fp = computeFingerprint(snapshot)
        if (fp == lastCompletedFingerprint) return

        activeJob = scope.launch {
            delay(debounceMs)
            try {
                val res = dispatch(snapshot)
                if (res.isSuccess) {
                    lastCompletedFingerprint = fp
                }
                onResult(res)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Strictly silent: typing pre-warm is best-effort and must never toast errors
            }
        }
    }

    /**
     * Zero-Main-Thread-work variant (`[P0-2]`): cancels any prior timer in O(1) on Main, waits
     * strictly until [debounceMs] expires, and executes BOTH [buildSnapshot] (history compaction
     * & memory retrieval) AND SHA-256 [computeFingerprint] off-Main on [dispatcher].
     */
    fun onDraftChangedDeferred(
        eligible: Boolean,
        dispatcher: CoroutineDispatcher = computeDispatcher,
        buildSnapshot: (suspend () -> TypingPrewarmSnapshot?)?,
    ) {
        activeJob?.cancel()
        activeJob = null
        if (!eligible || buildSnapshot == null) return

        activeJob = scope.launch {
            delay(debounceMs)
            try {
                val computed = withContext(dispatcher) {
                    val snap = buildSnapshot() ?: return@withContext null
                    val fp = computeFingerprint(snap)
                    snap to fp
                } ?: return@launch
                val (snapshot, fp) = computed
                if (fp == lastCompletedFingerprint) return@launch
                val res = dispatch(snapshot)
                if (res.isSuccess) {
                    lastCompletedFingerprint = fp
                }
                onResult(res)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                // Strictly silent: typing pre-warm is best-effort and must never toast errors
            }
        }
    }

    fun cancelActive(resetFingerprint: Boolean = false) {
        activeJob?.cancel()
        activeJob = null
        if (resetFingerprint) {
            lastCompletedFingerprint = null
        }
    }

    private fun computeFingerprint(s: TypingPrewarmSnapshot): String {
        val md = MessageDigest.getInstance("SHA-256")
        fun feed(field: String) {
            val bytes = field.toByteArray(Charsets.UTF_8)
            md.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
            md.update(':'.code.toByte())
            md.update(bytes)
            md.update('\u0000'.code.toByte())
        }
        feed(s.port.toString())
        feed(s.apiKey)
        feed(s.draftText.trim())
        feed(s.reasoningEffort.trim().lowercase(Locale.ROOT))
        feed(s.messages.size.toString())
        for (m in s.messages) {
            feed(m.role)
            feed(m.content)
            feed(m.attachments.size.toString())
            for (att in m.attachments) {
                feed(att.kind.name)
                feed(att.label)
                feed(att.dataUris.size.toString())
                for (u in att.dataUris) {
                    feed("${u.length}:${u.take(64)}:${u.takeLast(64)}")
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(Locale.US, it) }
    }
}
