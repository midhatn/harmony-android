// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.runtime.Immutable
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Clean-room user-scroll-lock and 30 Hz (`33 ms`) frame-paced auto-scroll controller for live
 * streaming chat feeds.
 *
 * Solves two high-throughput (`40–100+ tok/s`) mobile UX issues cleanly without Compose
 * recomposition loops:
 *  1. **Zero scroll-fight:** reacts synchronously on the very first pixel of user upward drag
 *     (`NestedScrollConnection.onPreScroll`, `deltaY > 0.5f`) to lock out programmatic
 *     `scrollToItem()` calls immediately before any coroutine tick can yank the viewport back.
 *  2. **Smooth 30 Hz (`33 ms`) scroll pacing:** upgrades choppy ~14 Hz (`72 ms`) viewport jumps
 *     to smooth `33 ms` paced following while keeping zero scroll work when the user is detached
 *     reading earlier messages, and tracks unread streaming output for the `"Jump to latest"` pill.
 */
class StreamingScrollLockController(
    private val pacedIntervalMs: Long = PACED_STREAMING_SCROLL_MS,
) {
    @Volatile
    var stickToBottom: Boolean = true
        private set

    @Volatile
    var userManuallyDetached: Boolean = false
        private set

    @Volatile
    var hasUnreadStreamingOutput: Boolean = false
        private set

    private val programmaticScrollDepth = AtomicInteger(0)

    val programmaticScrollInFlight: Boolean
        get() = programmaticScrollDepth.get() > 0

    private var lastScrollAtMs: Long = Long.MIN_VALUE
    private var lastScrolledLength: Int = -1

    sealed interface ScrollAdvanceDecision {
        data object SkipUnchanged : ScrollAdvanceDecision
        data object SkipDetached : ScrollAdvanceDecision
        data class WaitMs(val remainingMs: Long) : ScrollAdvanceDecision
        data object ScrollNow : ScrollAdvanceDecision
    }

    /**
     * Called synchronously from `NestedScrollConnection.onPreScroll` for `NestedScrollSource.UserInput`.
     *
     * In Jetpack Compose vertical scrolling:
     *  - `deltaY > 0f`: finger moving downward -> scrolling viewport UP toward older messages.
     *  - `deltaY < 0f`: finger moving upward -> scrolling viewport DOWN toward latest messages.
     */
    fun onUserScrollDelta(
        deltaY: Float,
        canScrollForward: Boolean,
        canScrollBackward: Boolean = true,
    ): Boolean {
        if (deltaY > USER_UPWARD_DRAG_THRESHOLD_PX) {
            if (!canScrollBackward) {
                return stickToBottom
            }
            programmaticScrollDepth.set(0)
            stickToBottom = false
            userManuallyDetached = true
            return false
        }
        if (deltaY < -USER_DOWNWARD_DRAG_THRESHOLD_PX && !canScrollForward) {
            programmaticScrollDepth.set(0)
            stickToBottom = true
            userManuallyDetached = false
            hasUnreadStreamingOutput = false
            return true
        }
        return stickToBottom
    }

    /**
     * Called when `LazyListState.isScrollInProgress` or `canScrollForward` settles.
     * Ignores transient `isScrollInProgress && canScrollForward` while any programmatic
     * `scrollToItem` / `animateScrollToItem` call is in flight (tracked via nesting depth).
     */
    fun onScrollStateChanged(isScrollInProgress: Boolean, canScrollForward: Boolean): Boolean {
        if (isScrollInProgress && canScrollForward) {
            if (!programmaticScrollInFlight) {
                stickToBottom = false
                userManuallyDetached = true
            }
        } else if (!canScrollForward && (!isScrollInProgress || !userManuallyDetached)) {
            stickToBottom = true
            userManuallyDetached = false
            hasUnreadStreamingOutput = false
        }
        return stickToBottom
    }

    fun beginProgrammaticScroll(rearmStick: Boolean = true) {
        programmaticScrollDepth.incrementAndGet()
        if (rearmStick) {
            stickToBottom = true
            userManuallyDetached = false
            hasUnreadStreamingOutput = false
        }
    }

    fun endProgrammaticScroll() {
        programmaticScrollDepth.updateAndGet { cur -> (cur - 1).coerceAtLeast(0) }
    }

    /**
     * Evaluates whether a streaming content length advance should trigger a paced `scrollToItem`.
     */
    fun evaluateStreamingAdvance(totalChars: Int, nowMs: Long): ScrollAdvanceDecision {
        if (totalChars <= 0 || totalChars == lastScrolledLength) {
            return ScrollAdvanceDecision.SkipUnchanged
        }
        if (!stickToBottom) {
            hasUnreadStreamingOutput = true
            return ScrollAdvanceDecision.SkipDetached
        }
        val elapsed = if (lastScrollAtMs == Long.MIN_VALUE) {
            Long.MAX_VALUE
        } else {
            (nowMs - lastScrollAtMs).coerceAtLeast(0L)
        }
        if (pacedIntervalMs > 0L && elapsed < pacedIntervalMs) {
            return ScrollAdvanceDecision.WaitMs((pacedIntervalMs - elapsed).coerceAtLeast(1L))
        }
        return ScrollAdvanceDecision.ScrollNow
    }

    fun recordScrollExecuted(totalChars: Int, nowMs: Long) {
        lastScrolledLength = totalChars
        lastScrollAtMs = nowMs
        hasUnreadStreamingOutput = false
    }

    fun snapToBottom() {
        stickToBottom = true
        userManuallyDetached = false
        hasUnreadStreamingOutput = false
    }

    fun detachForAnchorHold() {
        stickToBottom = false
        userManuallyDetached = true
    }

    fun resetStreamCursor() {
        lastScrollAtMs = Long.MIN_VALUE
        lastScrolledLength = -1
        hasUnreadStreamingOutput = false
    }

    companion object {
        const val PACED_STREAMING_SCROLL_MS: Long = 33L
        const val USER_UPWARD_DRAG_THRESHOLD_PX: Float = 0.5f
        const val USER_DOWNWARD_DRAG_THRESHOLD_PX: Float = 0.5f
    }
}

/**
 * Compact per-bubble performance telemetry chip formatted from `ChatHistoryStore` / live stream
 * metrics (`ttftMs`, `tokPerSec`, `completionTokens`), shown strictly when the existing opt-in
 * Developer HUD (`showPerformanceStats`) is enabled.
 */
@Immutable
data class BubbleTelemetryChipData(
    val displayText: String,
    val ttftSegment: String?,
    val tpsSegment: String?,
    val tokensSegment: String?,
) {
    fun accessibilityDescription(isArabic: Boolean): String = if (isArabic) {
        "إحصائيات الأداء: $displayText"
    } else {
        "Performance telemetry: $displayText"
    }
}

object BubbleTelemetryFormatter {

    fun format(
        ttftMs: Long?,
        tokPerSec: Double?,
        completionTokens: Int,
    ): BubbleTelemetryChipData? {
        val ttftPart = ttftMs?.takeIf { it >= 0L }?.let { ms ->
            if (ms < 1_000L) {
                "${ms}ms TTFT"
            } else {
                String.format(Locale.US, "%.2fs TTFT", ms / 1_000.0)
            }
        }
        val tpsPart = tokPerSec?.takeIf { it.isFinite() && it > 0.0 }?.let { tps ->
            String.format(Locale.US, "%.1f tok/s", tps)
        }
        val tokPart = completionTokens.takeIf { it > 0 }?.let { count ->
            "$count tok"
        }
        val parts = listOfNotNull(ttftPart, tpsPart, tokPart)
        if (parts.isEmpty()) return null
        return BubbleTelemetryChipData(
            displayText = parts.joinToString(" · "),
            ttftSegment = ttftPart,
            tpsSegment = tpsPart,
            tokensSegment = tokPart,
        )
    }
}
