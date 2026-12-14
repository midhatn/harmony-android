// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Pure policy & debounce controller for Wave-15B RAM-only typing pre-warm (`POST /api/prewarm`).
 *
 * Guarantees:
 * - Zero disk wear (`0 B` flash writes — engine L1 RAM LRU only).
 * - Fires only after `debounceMs` (`350 ms`) of typing pause once draft length >= `minChars` (`24`).
 * - Immediately cancels any pending timer OR in-flight HTTP call when the user types again,
 *   switches chats, disables the toggle, stops the engine, or taps Send.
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

class TypingPrewarmController(
    private val scope: CoroutineScope,
    private val debounceMs: Long = HarmonyPreferences.TYPING_PREWARM_DEBOUNCE_MS,
    private val dispatch: suspend (TypingPrewarmSnapshot) -> PrewarmResult,
    private val onResult: (PrewarmResult) -> Unit = {},
) {
    private var activeJob: Job? = null
    private var lastCompletedFingerprint: Int? = null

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

    private fun computeFingerprint(s: TypingPrewarmSnapshot): Int {
        var h = s.draftText.trim().hashCode()
        h = 31 * h + s.reasoningEffort.lowercase().hashCode()
        h = 31 * h + s.messages.size
        for (m in s.messages) {
            h = 31 * h + m.role.hashCode()
            h = 31 * h + m.content.hashCode()
        }
        return h
    }
}
