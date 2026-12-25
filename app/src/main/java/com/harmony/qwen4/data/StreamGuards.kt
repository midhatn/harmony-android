// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 1-tap composer Reasoning budget presets wired to Harmony / OpenAI payloads.
 */
enum class ThinkingMode(
    val label: String,
    val wireEffort: String,
    val budgetTokens: Int,
) {
    FAST("Fast", "off", 0),
    THINK("Think", "medium", 1536),
    DEEP("Deep", "high", 4096);

    fun next(): ThinkingMode = when (this) {
        FAST -> THINK
        THINK -> DEEP
        DEEP -> FAST
    }

    companion object {
        fun fromWire(raw: String): ThinkingMode = when (raw.lowercase().trim()) {
            "off", "none", "fast" -> FAST
            "high", "deep" -> DEEP
            else -> THINK
        }
    }
}

/**
 * Vision token/resolution presets controlling image/video encoding cost and RAM footprint.
 */
enum class VisionPreset(
    val label: String,
    val shortLabel: String,
    val maxTokens: Int,
    val maxDim: Int,
) {
    FAST("Fast (64t)", "64t", 64, 512),
    BALANCED("Balanced (128t)", "128t", 128, 768),
    DETAILED("Detailed (256t)", "256t", 256, 1024);

    fun next(): VisionPreset = when (this) {
        FAST -> BALANCED
        BALANCED -> DETAILED
        DETAILED -> FAST
    }

    companion object {
        fun fromName(raw: String): VisionPreset =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: BALANCED
    }
}

/**
 * O(1) bounded streaming repetition loop breaker operating strictly on the trailing
 * `TAIL_WINDOW` (512) characters so it adds zero latency during 25-50 tok/s decode:
 *  - Detects >= 24 consecutive identical non-whitespace characters at the stream tail.
 *  - Detects >= 4 consecutive identical phrase repeats of length 12..64 at the stream tail.
 */
object RepetitionLoopBreaker {
    const val TAIL_WINDOW = 512
    const val CHAR_RUN_THRESHOLD = 24
    const val DECORATIVE_DIVIDER_THRESHOLD = 160
    const val PHRASE_MIN_LEN = 12
    const val PHRASE_MAX_LEN = 64
    const val PHRASE_REPEAT_THRESHOLD = 4

    /**
     * Decorative / comment divider characters commonly emitted in 40–100 char runs inside CSS,
     * Markdown horizontal rules, ASCII tables, and code section banners (`#67`).
     */
    fun isDecorativeDividerChar(ch: Char): Boolean = when (ch) {
        '─', '━', '═', '—', '–', '-', '=', '*', '_', '#', '~', '.', '·', '/', '|', '+', ':' -> true
        else -> false
    }

    sealed interface LoopTrigger {
        val trimChars: Int
        val summary: String

        data class CharRun(val ch: Char, val count: Int) : LoopTrigger {
            override val trimChars: Int get() = count
            override val summary: String get() = "${count}x repeated '${ch}'"
        }

        data class PhraseRepeat(val phraseLen: Int, val repeats: Int) : LoopTrigger {
            override val trimChars: Int get() = phraseLen * (repeats - 1)
            override val summary: String get() = "${repeats}x repeated ${phraseLen}-char phrase"
        }
    }

    fun detect(text: String): LoopTrigger? = detect(text as CharSequence)

    /**
     * Zero-allocation CharSequence overload (operates directly on `StringBuilder` via index
     * offsets in `[length - TAIL_WINDOW, length)` without copying the entire streaming response!).
     */
    fun detect(text: CharSequence): LoopTrigger? {
        val totalLen = text.length
        if (totalLen < CHAR_RUN_THRESHOLD) return null
        val start = (totalLen - TAIL_WINDOW).coerceAtLeast(0)
        val n = totalLen - start

        // 1. Check trailing repeated single non-whitespace character run
        //    (>= 24x for normal characters; >= 160x for decorative divider/rule glyphs)
        val lastChar = text[totalLen - 1]
        if (!lastChar.isWhitespace()) {
            var run = 1
            var i = totalLen - 2
            while (i >= start && text[i] == lastChar) {
                run++
                i--
            }
            val threshold = if (isDecorativeDividerChar(lastChar)) {
                DECORATIVE_DIVIDER_THRESHOLD
            } else {
                CHAR_RUN_THRESHOLD
            }
            if (run >= threshold) {
                return LoopTrigger.CharRun(lastChar, run)
            }
        }

        // 2. Check 4x consecutive repeated phrase of length 12..64 at the stream tail
        val maxLen = minOf(PHRASE_MAX_LEN, n / PHRASE_REPEAT_THRESHOLD)
        if (maxLen >= PHRASE_MIN_LEN) {
            for (len in PHRASE_MIN_LEN..maxLen) {
                val p0 = totalLen - len
                val p1 = totalLen - 2 * len
                val p2 = totalLen - 3 * len
                val p3 = totalLen - 4 * len
                if (
                    charSeqRegionEquals(text, p0, p1, len) &&
                    charSeqRegionEquals(text, p0, p2, len) &&
                    charSeqRegionEquals(text, p0, p3, len)
                ) {
                    var hasNonWs = false
                    var allDecorative = true
                    for (k in p0 until totalLen) {
                        val c = text[k]
                        if (!c.isWhitespace()) {
                            hasNonWs = true
                            if (!isDecorativeDividerChar(c)) {
                                allDecorative = false
                                break
                            }
                        }
                    }
                    // Ignore purely decorative divider lines unless genuinely runaway (>= DECORATIVE_DIVIDER_THRESHOLD)
                    if (hasNonWs && (!allDecorative || len * PHRASE_REPEAT_THRESHOLD >= DECORATIVE_DIVIDER_THRESHOLD)) {
                        return LoopTrigger.PhraseRepeat(len, PHRASE_REPEAT_THRESHOLD)
                    }
                }
            }
        }
        return null
    }

    private fun charSeqRegionEquals(seq: CharSequence, a: Int, b: Int, len: Int): Boolean {
        for (i in 0 until len) {
            if (seq[a + i] != seq[b + i]) return false
        }
        return true
    }

    fun stripTrailingLoop(text: String, trigger: LoopTrigger): String {
        val keep = (text.length - trigger.trimChars).coerceAtLeast(0)
        return text.substring(0, keep).trimEnd()
    }
}

/**
 * Stateful streaming splitter that extracts inline `<think>...</think>` blocks if a backend
 * emits reasoning tags inside `delta.content` rather than dedicated `delta.reasoning_content`,
 * while also tracking exact thinking duration and the auto-collapse boundary on the first
 * final-answer token.
 */
class StreamingThinkTracker {
    private val pendingTagBuf = StringBuilder()
    private var insideInlineThink = false
    private var insideCodeFence = false

    var thinkingStartedMs: Long? = null
        private set
    var thinkingFinishedMs: Long? = null
        private set
    var hasReasoning: Boolean = false
        private set
    var hasFirstAnswerToken: Boolean = false
        private set

    data class SplitResult(
        val reasoningDelta: String,
        val contentDelta: String,
    )

    fun onExplicitReasoning(text: String, nowMs: Long): String {
        if (text.isEmpty()) return ""
        if (thinkingStartedMs == null) thinkingStartedMs = nowMs
        hasReasoning = true
        return text
    }

    fun onContentDelta(delta: String, nowMs: Long): SplitResult {
        if (delta.isEmpty()) return SplitResult("", "")
        val rOut = StringBuilder()
        val cOut = StringBuilder()
        pendingTagBuf.append(delta)

        while (pendingTagBuf.isNotEmpty()) {
            val s = pendingTagBuf.toString()
            if (!insideInlineThink) {
                val fenceIdx = s.indexOf(CODE_FENCE)
                val openIdx = if (insideCodeFence) -1 else s.indexOf(OPEN_TAG, ignoreCase = true)
                when {
                    fenceIdx >= 0 && (openIdx < 0 || fenceIdx < openIdx) -> {
                        val endFence = fenceIdx + CODE_FENCE.length
                        cOut.append(s, 0, endFence)
                        pendingTagBuf.delete(0, endFence)
                        insideCodeFence = !insideCodeFence
                    }
                    openIdx >= 0 -> {
                        val before = s.substring(0, openIdx)
                        if (before.isNotEmpty()) cOut.append(before)
                        pendingTagBuf.delete(0, openIdx + OPEN_TAG.length)
                        insideInlineThink = true
                        if (thinkingStartedMs == null) thinkingStartedMs = nowMs
                        hasReasoning = true
                    }
                    else -> {
                        val holdFence = partialPrefixLength(s, CODE_FENCE, ignoreCase = false)
                        val holdOpen = if (insideCodeFence) 0 else partialPrefixLength(s, OPEN_TAG, ignoreCase = true)
                        val hold = maxOf(holdFence, holdOpen)
                        val emitLen = s.length - hold
                        if (emitLen > 0) {
                            cOut.append(s, 0, emitLen)
                            pendingTagBuf.delete(0, emitLen)
                        } else {
                            break
                        }
                    }
                }
            } else {
                val closeIdx = s.indexOf(CLOSE_TAG, ignoreCase = true)
                if (closeIdx >= 0) {
                    val inside = s.substring(0, closeIdx)
                    if (inside.isNotEmpty()) rOut.append(inside)
                    pendingTagBuf.delete(0, closeIdx + CLOSE_TAG.length)
                    insideInlineThink = false
                    if (thinkingFinishedMs == null) thinkingFinishedMs = nowMs
                } else {
                    val hold = partialPrefixLength(s, CLOSE_TAG, ignoreCase = true)
                    val emitLen = s.length - hold
                    if (emitLen > 0) {
                        rOut.append(s, 0, emitLen)
                        pendingTagBuf.delete(0, emitLen)
                    } else {
                        break
                    }
                }
            }
        }

        val rStr = rOut.toString()
        val cStr = cOut.toString()
        if (rStr.isNotEmpty()) {
            if (thinkingStartedMs == null) thinkingStartedMs = nowMs
            hasReasoning = true
        }
        if (cStr.isNotBlank()) {
            if (!hasFirstAnswerToken) {
                hasFirstAnswerToken = true
                if (thinkingStartedMs != null && thinkingFinishedMs == null) {
                    thinkingFinishedMs = nowMs
                }
            }
        }
        return SplitResult(rStr, cStr)
    }

    fun flushTail(nowMs: Long): SplitResult {
        if (pendingTagBuf.isEmpty()) return SplitResult("", "")
        val rem = pendingTagBuf.toString()
        pendingTagBuf.clear()
        return if (insideInlineThink) {
            if (thinkingFinishedMs == null) thinkingFinishedMs = nowMs
            SplitResult(rem, "")
        } else {
            if (rem.isNotBlank() && !hasFirstAnswerToken) {
                hasFirstAnswerToken = true
                if (thinkingStartedMs != null && thinkingFinishedMs == null) {
                    thinkingFinishedMs = nowMs
                }
            }
            SplitResult("", rem)
        }
    }

    fun elapsedThinkingMs(nowMs: Long): Long {
        val start = thinkingStartedMs ?: return 0L
        val end = thinkingFinishedMs ?: nowMs
        return (end - start).coerceAtLeast(0L)
    }

    val shouldAutoCollapse: Boolean
        get() = hasReasoning && hasFirstAnswerToken

    companion object {
        private const val OPEN_TAG = "<think>"
        private const val CLOSE_TAG = "</think>"
        private const val CODE_FENCE = "```"

        private fun partialPrefixLength(text: String, tag: String, ignoreCase: Boolean): Int {
            val max = minOf(text.length, tag.length - 1)
            for (k in max downTo 1) {
                if (text.regionMatches(text.length - k, tag, 0, k, ignoreCase = ignoreCase)) return k
            }
            return 0
        }
    }
}

/**
 * Safe formatter for streamed or model-emitted `tool_calls` JSON arguments that never throws
 * on partial/malformed JSON.
 */
object ToolCallFormatter {
    data class FormattedArgs(
        val text: String,
        val isValidJson: Boolean,
    )

    fun formatSafe(rawArgs: String): FormattedArgs {
        val trimmed = rawArgs.trim()
        if (trimmed.isEmpty()) return FormattedArgs("{}", true)
        return try {
            val pretty = when {
                trimmed.startsWith("{") -> JSONObject(trimmed).toString(2)
                trimmed.startsWith("[") -> JSONArray(trimmed).toString(2)
                else -> return FormattedArgs(trimmed, false)
            }
            FormattedArgs(pretty, true)
        } catch (_: Throwable) {
            FormattedArgs(trimmed, false)
        }
    }
}

/**
 * Verifiable Recursive Self-Improvement (RSI) prompt & telemetry presets.
 * Zero latency overhead when `OFF`; enables explicit verification passes and optional
 * OpenAI `logprobs` (`top_logprobs=3`) for DeepConf / local RSI workflows when enabled.
 */
enum class RsiPreset(
    val shortLabel: String,
    val menuTitle: String,
    val menuSubtitle: String,
    val enableLogprobs: Boolean,
    val systemDirective: String,
) {
    OFF(
        shortLabel = "Off",
        menuTitle = "Standard (Single-Pass)",
        menuSubtitle = "0% overhead · Direct model output",
        enableLogprobs = false,
        systemDirective = "",
    ),
    VERIFY(
        shortLabel = "RSI Check",
        menuTitle = "Verifiable RSI · Check",
        menuSubtitle = "Self-verify arithmetic, code & JSON before final answer",
        enableLogprobs = false,
        systemDirective = "Before giving your final answer, explicitly verify all arithmetic, code edge cases, and structured JSON/schema constraints step-by-step and fix any discrepancy.",
    ),
    DEEP(
        shortLabel = "RSI Deep",
        menuTitle = "Verifiable RSI · Deep + Logprobs",
        menuSubtitle = "Multi-step verification + logprobs=true for DeepConf/RSI",
        enableLogprobs = true,
        systemDirective = "Use rigorous verifiable reasoning: derive the solution, independently cross-check every calculation, unit assertion, or logical step, and emit the verified final answer concisely.",
    );

    companion object {
        fun fromName(raw: String): RsiPreset =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: OFF
    }
}

/**
 * Native Harmony context window presets (16K hot RAM ~138 MiB + lazy 4K UFS KV spill above 16K).
 */
enum class ContextPreset(
    val tokens: Int,
    val shortLabel: String,
    val menuLabel: String,
) {
    K8(8_192, "8K", "8K"),
    K32(32_768, "32K", "32K (Default)"),
    K128(131_072, "128K", "128K"),
    K256(262_144, "256K", "256K"),
    M1(1_048_576, "1M", "1M (Native)");
}

/**
 * Lightweight context-window estimator used for the top-bar `2.4K / 32K` meter & 85% soft warning.
 */
object ContextMeter {
    const val SOFT_WARNING_THRESHOLD = 0.85f

    /**
     * Script-aware token estimator (`#132`): ASCII/Latin averages ~4 chars/token, whereas
     * Arabic, CJK, and other non-Latin scripts average ~1.5–2 chars/token under BPE tokenizers.
     */
    fun estimateTokens(text: String): Int = estimateTokens(text as CharSequence)

    fun estimateTokens(text: CharSequence): Int {
        if (text.isBlank()) return 0
        var asciiChars = 0L
        var denseScriptChars = 0L
        for (i in 0 until text.length) {
            val code = text[i].code
            if (code >= 0x0600) {
                denseScriptChars++
            } else {
                asciiChars++
            }
        }
        // ~0.25 tok/char for ASCII + ~0.60 tok/char for Arabic/CJK/non-Latin scripts
        val weightedUnits = asciiChars * 25L + denseScriptChars * 60L
        return ((weightedUnits + 99L) / 100L).toInt().coerceAtLeast(1)
    }

    fun formatCompact(tokens: Int): String = when {
        tokens >= 1_048_576 && tokens % 1_048_576 == 0 -> "${tokens / 1_048_576}M"
        tokens >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", tokens / 1_048_576.0)
        tokens >= 1_024 && tokens % 1_024 == 0 -> "${tokens / 1_024}K"
        tokens >= 10_000 -> String.format(java.util.Locale.US, "%.0fK", tokens / 1000.0)
        tokens >= 1_000 -> String.format(java.util.Locale.US, "%.1fK", tokens / 1000.0)
        else -> tokens.toString()
    }
}
