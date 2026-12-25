// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.os.PowerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
        if (!isUiForeground || !isScreenInteractive) return false
        if (isPowerSaveMode) return false
        if (!isCharging && batteryPercent in 0 until MIN_UNPLUGGED_BATTERY_PCT) return false
        if (thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) return false
        return draftText.trim().length >= minChars.coerceAtLeast(1)
    }

    /**
     * Strips any raw media attachments from [snapshot] so the lightweight typing-start prefix ping
     * strictly warms CDSP + text-only system prompt / prior history (`0` visual token work).
     */
    fun toLightweightPrefixPingSnapshot(snapshot: TypingPrewarmSnapshot): TypingPrewarmSnapshot {
        val textOnlyMsgs = snapshot.messages.filter { it.attachments.isEmpty() && it.content.isNotBlank() }
        // Keep short wake text ONLY when no system/history messages exist so /api/prewarm always has >=1 token.
        val wakeDraft = if (textOnlyMsgs.isEmpty()) snapshot.draftText.trim().take(64) else ""
        return snapshot.copy(
            messages = textOnlyMsgs,
            draftText = wakeDraft,
        )
    }
}

/**
 * Debounced (`400 ms`) and monotonic-clock rate-limited (`30 s`) speculative typing-start engine &
 * prefix pre-warmer. Never fires in background/screen-off and cancels immediately on Send.
 */
class TypingStartPrefixPrewarmer(
    private val scope: CoroutineScope,
    val debounceMs: Long = TypingStartPrefixPrewarmPolicy.DEFAULT_DEBOUNCE_MS,
    val minIntervalMs: Long = TypingStartPrefixPrewarmPolicy.DEFAULT_RATE_LIMIT_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val dispatch: suspend (TypingPrewarmSnapshot) -> PrewarmResult,
    private val onResult: (PrewarmResult) -> Unit = {},
) {
    private val lock = Any()
    private var activeJob: Job? = null
    private var lastFiredAtMs: Long = Long.MIN_VALUE

    val isActiveOrPending: Boolean
        get() = synchronized(lock) { activeJob?.isActive == true }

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
        val prevJob: Job? = synchronized(lock) {
            val prev = activeJob
            activeJob = null
            if (eligible && snapshot != null && remainingCooldownMsLocked(clockMs()) <= 0L) {
                val pingSnap = TypingStartPrefixPrewarmPolicy.toLightweightPrefixPingSnapshot(snapshot)
                if (pingSnap.messages.isNotEmpty() || pingSnap.draftText.isNotBlank()) {
                    activeJob = scope.launch {
                        delay(debounceMs.coerceAtLeast(0L))
                        val allowed = synchronized(lock) {
                            val nowAtFire = clockMs()
                            if (remainingCooldownMsLocked(nowAtFire) > 0L) {
                                false
                            } else {
                                lastFiredAtMs = nowAtFire
                                true
                            }
                        }
                        if (!allowed) return@launch
                        try {
                            val res = dispatch(pingSnap)
                            onResult(res)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            // Strictly silent best-effort CDSP/prefix wake ping
                        }
                    }
                }
            }
            prev
        }
        prevJob?.cancel()
    }

    fun cancelActive(resetRateLimit: Boolean = false) {
        val toCancel = synchronized(lock) {
            val prev = activeJob
            activeJob = null
            if (resetRateLimit) {
                lastFiredAtMs = Long.MIN_VALUE
            }
            prev
        }
        toCancel?.cancel()
    }
}

class TypingPrewarmController(
    private val scope: CoroutineScope,
    private val debounceMs: Long = HarmonyPreferences.TYPING_PREWARM_DEBOUNCE_MS,
    private val dispatch: suspend (TypingPrewarmSnapshot) -> PrewarmResult,
    private val onResult: (PrewarmResult) -> Unit = {},
) {
    private var activeJob: Job? = null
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
