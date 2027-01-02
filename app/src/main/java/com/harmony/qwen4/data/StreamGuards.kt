// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import com.harmony.qwen4.ocr.QuranLookupVerse
import com.harmony.qwen4.ocr.QuranVerifyEndpointClient
import com.harmony.qwen4.ocr.QuranVerifyResult
import com.harmony.qwen4.ocr.QuranVerifyStatus
import com.harmony.qwen4.ocr.QuranWordDiff
import com.harmony.qwen4.quran.QuranMetadataCatalog
import com.harmony.qwen4.quran.QuranWordSpanMapper
import com.harmony.qwen4.quran.TilawaPassage
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * 1-tap composer Reasoning budget presets wired to Harmony / OpenAI payloads.
 */
enum class ThinkingMode(
    val label: String,
    val wireEffort: String,
    val budgetTokens: Int,
) {
    FAST("Fast", "off", 0),
    // v4.2.2 SM8850 Hexagon v81 2x4 Pareto winner (192/192 paired runs):
    // low / 1536 delivers 2.11x faster median TTFA (8.85s vs 18.70s) and higher
    // strict pass@1 (21/24 vs 20/24) than medium(high)/1536, while preserving
    // full 1536-token headroom for complex coding prompts; fromWire("medium")
    // maps seamlessly to THINK on upgrade.
    THINK("Think", "low", 1536),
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

    /**
     * O(|delta|) incremental token estimator producing results bit-for-bit identical to
     * [estimateTokens] on the full concatenated string without rescanning `0..N` on every
     * streaming UI flush (`[P0-7]`).
     */
    class IncrementalEstimator {
        private var weightedUnits: Long = 0L
        private var hasNonBlank: Boolean = false

        fun append(delta: CharSequence, startIndex: Int = 0, endIndex: Int = delta.length) {
            val lo = startIndex.coerceIn(0, delta.length)
            val hi = endIndex.coerceIn(lo, delta.length)
            for (i in lo until hi) {
                val ch = delta[i]
                if (!hasNonBlank && !ch.isWhitespace()) {
                    hasNonBlank = true
                }
                weightedUnits += if (ch.code >= 0x0600) 60L else 25L
            }
        }

        fun reset(initial: CharSequence = "") {
            weightedUnits = 0L
            hasNonBlank = false
            if (initial.isNotEmpty()) {
                append(initial)
            }
        }

        fun currentTokens(): Int {
            if (!hasNonBlank) return 0
            return ((weightedUnits + 99L) / 100L).toInt().coerceAtLeast(1)
        }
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

/**
 * Extracted ornate Quran quote span `﴿...﴾` (`U+FD3F..U+FD3E`) inside an assistant response.
 */
data class ExtractedQuranQuote(
    val startIndex: Int,
    val endIndexExclusive: Int,
    val openChar: Char,
    val closeChar: Char,
    val innerText: String,
    val fullMatch: String,
)

enum class QuranQuoteVerdict(val wire: String) {
    VERIFIED_EXACT("verified_exact"),
    REPAIRED_TO_CANONICAL("repaired_to_canonical"),
    UNVERIFIED_NOT_QURAN("unverified_not_quran"),
    UNVERIFIED_AMBIGUOUS("unverified_ambiguous"),
    UNVERIFIED_VERIFIER_UNAVAILABLE("unverified_verifier_unavailable"),
}

data class QuranGuardedQuote(
    val originalInnerText: String,
    val finalInnerText: String,
    val verdict: QuranQuoteVerdict,
    val verseKey: String = "",
    val madaniPage: Int = 0,
    val wordDiffs: List<QuranWordDiff> = emptyList(),
    val note: String = "",
)

data class QuranQuoteGuardResult(
    val outputText: String,
    val quoteCount: Int,
    val verifiedExactCount: Int = 0,
    val repairedCount: Int = 0,
    val unverifiedCount: Int = 0,
    val verifierUnavailable: Boolean = false,
    val modified: Boolean = false,
    val quotes: List<QuranGuardedQuote> = emptyList(),
)

/**
 * Deterministic post-generation Quran Quote Verification Guard for assistant replies:
 * extracts every ornate `﴿...﴾` quote (outside fenced code blocks), verifies it against Harmony's
 * local loopback `/v1/harmony/quran/verify` Canonical Hafs Uthmani verifier, snaps any corrupted
 * verse to **100.000% verbatim canonical Hafs Uthmani** with a transparent word-diff audit note,
 * and fails closed with an explicit unverified notice on non-Quran, ambiguous, or offline states
 * so corrupted verses are NEVER silently displayed.
 */
object QuranQuoteGuard {

    const val ORNATE_OPEN: Char = '\uFD3F'  // ﴿
    const val ORNATE_CLOSE: Char = '\uFD3E' // ﴾
    const val AYAH_END_MARK: Char = '\u06DD' // ۝
    private const val CODE_FENCE: String = "```"

    /**
     * O(N) zero-allocation fast check so non-Quran assistant replies incur 0 overhead.
     */
    fun containsOrnateQuranQuotes(text: CharSequence): Boolean {
        var hasOpen = false
        var hasClose = false
        for (i in 0 until text.length) {
            when (text[i]) {
                ORNATE_OPEN -> hasOpen = true
                ORNATE_CLOSE -> hasClose = true
            }
            if (hasOpen && hasClose) return true
        }
        return false
    }

    /**
     * O(N) check for any bare `۝` (`U+06DD`) NOT immediately followed by an Arabic-Indic (`٠-٩`)
     * or ASCII (`0-9`) digit outside fenced code blocks (`B12a`).
     */
    fun containsBareAyahEndMarker(text: CharSequence): Boolean {
        val n = text.length
        var inFence = false
        var i = 0
        while (i < n) {
            if (i + 2 < n && text[i] == '`' && text[i + 1] == '`' && text[i + 2] == '`') {
                inFence = !inFence
                i += 3
                continue
            }
            if (!inFence && text[i] == AYAH_END_MARK) {
                val next = if (i + 1 < n) text[i + 1] else '\u0000'
                val hasDigit = next in '\u0660'..'\u0669' || next in '0'..'9'
                if (!hasDigit) return true
            }
            i++
        }
        return false
    }

    /**
     * Unified O(N) trigger for [verifyAndGuardAssistantOutput]: runs whenever assistant output
     * contains ornate `﴿...﴾` quotes OR bare unnumbered `۝` end-of-ayah circles.
     */
    fun needsGuard(text: CharSequence): Boolean =
        containsOrnateQuranQuotes(text) || containsBareAyahEndMarker(text)

    /**
     * Extracts all `﴿...﴾` Quran quote spans outside triple-backtick fenced code blocks.
     *
     * Priority rule (fail-safe against stray unmatched `﴾`):
     * 1. First pass finds ALL standard `U+FD3F ... U+FD3E` (`﴿...﴾`) spans outside code fences.
     * 2. Second pass finds reversed RTL-typed `U+FD3E ... U+FD3F` (`﴾...﴿`) spans ONLY in regions
     *    strictly outside code fences AND outside all Pass-1 spans — guaranteeing a stray `﴾`
     *    NEVER swallows the opening `﴿` of a real `﴿...﴾` Quran quote.
     */
    fun extractOrnateQuotes(text: String): List<ExtractedQuranQuote> {
        if (!containsOrnateQuranQuotes(text)) return emptyList()
        val n = text.length

        // Record fenced code-block character mask so neither pass matches inside ```...```
        val inFence = BooleanArray(n)
        run {
            var inside = false
            var i = 0
            while (i < n) {
                if (text.startsWith(CODE_FENCE, startIndex = i)) {
                    for (k in i until (i + CODE_FENCE.length).coerceAtMost(n)) inFence[k] = true
                    inside = !inside
                    i += CODE_FENCE.length
                } else {
                    if (inside) inFence[i] = true
                    i++
                }
            }
        }

        val quotes = mutableListOf<ExtractedQuranQuote>()
        val claimedByStandard = BooleanArray(n)

        // Pass 1: strict priority for standard `﴿...﴾` (U+FD3F -> U+FD3E)
        run {
            var i = 0
            while (i < n) {
                if (inFence[i] || text[i] != ORNATE_OPEN) {
                    i++
                    continue
                }
                var j = i + 1
                var foundClose = -1
                while (j < n && !inFence[j]) {
                    val c = text[j]
                    if (c == ORNATE_CLOSE) {
                        foundClose = j
                        break
                    }
                    if (c == ORNATE_OPEN) break // Unclosed outer opener; let inner opener match
                    j++
                }
                if (foundClose > i + 1) {
                    val inner = text.substring(i + 1, foundClose).trim()
                    if (inner.isNotEmpty()) {
                        quotes += ExtractedQuranQuote(
                            startIndex = i,
                            endIndexExclusive = foundClose + 1,
                            openChar = ORNATE_OPEN,
                            closeChar = ORNATE_CLOSE,
                            innerText = inner,
                            fullMatch = text.substring(i, foundClose + 1),
                        )
                        for (k in i..foundClose) claimedByStandard[k] = true
                    }
                    i = foundClose + 1
                } else {
                    i++
                }
            }
        }

        // Pass 2: reversed `﴾...﴿` ONLY when neither boundary overlaps any code fence or Pass-1 span
        run {
            var i = 0
            while (i < n) {
                if (inFence[i] || claimedByStandard[i] || text[i] != ORNATE_CLOSE) {
                    i++
                    continue
                }
                var j = i + 1
                var foundClose = -1
                while (j < n && !inFence[j] && !claimedByStandard[j]) {
                    val c = text[j]
                    if (c == ORNATE_OPEN) {
                        foundClose = j
                        break
                    }
                    if (c == ORNATE_CLOSE) break
                    j++
                }
                if (foundClose > i + 1) {
                    val inner = text.substring(i + 1, foundClose).trim()
                    if (inner.isNotEmpty()) {
                        quotes += ExtractedQuranQuote(
                            startIndex = i,
                            endIndexExclusive = foundClose + 1,
                            openChar = ORNATE_CLOSE,
                            closeChar = ORNATE_OPEN,
                            innerText = inner,
                            fullMatch = text.substring(i, foundClose + 1),
                        )
                    }
                    i = foundClose + 1
                } else {
                    i++
                }
            }
        }

        quotes.sortBy { it.startIndex }
        return quotes
    }

    /**
     * Convenience overload verifying all `﴿...﴾` quotes via local loopback [verifyClient]
     * strictly using `effectiveLocalServiceApiKey` (or [QuranVerifyEndpointClient.Unavailable]
     * when `:engine` is stopped).
     */
    suspend fun verifyAndGuardAssistantOutput(
        assistantOutput: String,
        verifyClient: QuranVerifyEndpointClient,
        enginePort: Int,
        engineApiKey: String = "",
        annotateExactMatches: Boolean = true,
    ): QuranQuoteGuardResult = verifyAndGuardAssistantOutput(
        assistantOutput = assistantOutput,
        annotateExactMatches = annotateExactMatches,
    ) { rawQuote ->
        verifyClient.verifyText(
            text = rawQuote,
            port = enginePort,
            apiKey = engineApiKey,
        )
    }

    /**
     * Pure suspend entry point allowing JVM tests and production callers to verify & guard
     * every `﴿...﴾` quote deterministically:
     * - `EXACT_MATCH` -> keeps verbatim text and emits `[✓ S:V · p.P]` (replacing any stale or
     *   mismatched adjacent guard badge).
     * - `VERIFIED_WITH_CORRECTIONS` -> replaces inner text with 100.000% verbatim canonical Hafs
     *   Uthmani and emits `[✓ S:V · corrected: observed -> canonical]` (replacing any hallucinated
     *   or stale adjacent `[✓ ...]` / `[⚠ ...]` tag).
     * - `NOT_QURAN` / `AMBIGUOUS` / `UNAVAILABLE` -> fail-closed `[⚠ Unverified ...]` annotation,
     *   ALWAYS stripping/replacing any LLM-hallucinated `[✓ ...]` badge so bogus green checkmarks
     *   can NEVER suppress unverified warnings!
     */
    suspend fun verifyAndGuardAssistantOutput(
        assistantOutput: String,
        annotateExactMatches: Boolean = true,
        verifyQuote: suspend (String) -> QuranVerifyResult,
    ): QuranQuoteGuardResult {
        val extracted = extractOrnateQuotes(assistantOutput)
        if (extracted.isEmpty() && !containsBareAyahEndMarker(assistantOutput)) {
            return QuranQuoteGuardResult(outputText = assistantOutput, quoteCount = 0)
        }

        val sb = StringBuilder(assistantOutput.length + extracted.size * 64)
        var cursor = 0
        var verifiedExact = 0
        var repaired = 0
        var unverified = 0
        var verifierUnavailable = false
        var modified = false
        val guardedQuotes = ArrayList<QuranGuardedQuote>(extracted.size)

        for (q in extracted) {
            if (q.startIndex > cursor) {
                sb.append(assistantOutput, cursor, q.startIndex)
            }
            val verifyRes = try {
                verifyQuote(q.innerText)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                QuranVerifyResult(
                    status = QuranVerifyStatus.UNAVAILABLE,
                    endpointAvailable = false,
                    dbLoaded = false,
                    error = t.message ?: t.javaClass.simpleName,
                )
            }
            val vk = verifyRes.effectiveVerseKey()
            val page = verifyRes.effectiveMadaniPage()
            val refLabel = when {
                vk.isNotBlank() && page > 0 -> "$vk · p.$page"
                vk.isNotBlank() -> vk
                else -> "Hafs Uthmani"
            }
            val adjacentTag = parseAdjacentGuardTag(assistantOutput, q.endIndexExclusive)
            var nextCursor = q.endIndexExclusive

            when {
                verifyRes.status == QuranVerifyStatus.EXACT_MATCH && verifyRes.canonicalUthmani.isNotBlank() -> {
                    verifiedExact++
                    val canonical = verifyRes.canonicalUthmani.trim()
                    val renderedQuote = "${ORNATE_OPEN}$canonical${ORNATE_CLOSE}"
                    val desiredTag = "[✓ $refLabel]"
                    if (renderedQuote != q.fullMatch) modified = true
                    sb.append(renderedQuote)
                    if (annotateExactMatches) {
                        if (adjacentTag != null) {
                            if (adjacentTag.rawTag == desiredTag && adjacentTag.leadingSpaces == " ") {
                                sb.append(' ').append(desiredTag)
                            } else {
                                sb.append(' ').append(desiredTag)
                                modified = true
                            }
                            nextCursor = adjacentTag.endExclusive
                        } else {
                            sb.append(' ').append(desiredTag)
                            modified = true
                        }
                    } else if (adjacentTag != null && !adjacentTag.isCheckTag) {
                        // Strip stale warning tag now that quote is verified exact
                        nextCursor = adjacentTag.endExclusive
                        modified = true
                    }
                    guardedQuotes += QuranGuardedQuote(
                        originalInnerText = q.innerText,
                        finalInnerText = canonical,
                        verdict = QuranQuoteVerdict.VERIFIED_EXACT,
                        verseKey = vk,
                        madaniPage = page,
                    )
                }

                verifyRes.status == QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS && verifyRes.canonicalUthmani.isNotBlank() -> {
                    repaired++
                    val canonical = verifyRes.canonicalUthmani.trim()
                    val diffSummary = if (verifyRes.wordDiffs.isNotEmpty()) {
                        verifyRes.wordDiffs.take(4).joinToString("; ") { it.formatArrow() } +
                            if (verifyRes.wordDiffs.size > 4) "; +${verifyRes.wordDiffs.size - 4} more" else ""
                    } else {
                        "diacritic/orthography normalized to canonical Hafs Uthmani"
                    }
                    val desiredTag = "[✓ $refLabel · corrected: $diffSummary]"
                    sb.append(ORNATE_OPEN).append(canonical).append(ORNATE_CLOSE)
                    sb.append(' ').append(desiredTag)
                    if (adjacentTag != null) {
                        nextCursor = adjacentTag.endExclusive
                    }
                    modified = true
                    guardedQuotes += QuranGuardedQuote(
                        originalInnerText = q.innerText,
                        finalInnerText = canonical,
                        verdict = QuranQuoteVerdict.REPAIRED_TO_CANONICAL,
                        verseKey = vk,
                        madaniPage = page,
                        wordDiffs = verifyRes.wordDiffs,
                        note = diffSummary,
                    )
                }

                verifyRes.status == QuranVerifyStatus.NOT_QURAN || verifyRes.status == QuranVerifyStatus.AMBIGUOUS -> {
                    unverified++
                    val verdict = if (verifyRes.status == QuranVerifyStatus.AMBIGUOUS) {
                        QuranQuoteVerdict.UNVERIFIED_AMBIGUOUS
                    } else {
                        QuranQuoteVerdict.UNVERIFIED_NOT_QURAN
                    }
                    val reason = if (verifyRes.status == QuranVerifyStatus.AMBIGUOUS) {
                        "ambiguous match — verify verse reference"
                    } else {
                        "does not match canonical Hafs Uthmani"
                    }
                    val desiredTag = "[⚠ Unverified Quran quote: $reason]"
                    sb.append(q.fullMatch)
                    if (adjacentTag != null) {
                        // NEVER allow an LLM-hallucinated `[✓ ...]` badge to suppress `[⚠ Unverified ...]`!
                        nextCursor = adjacentTag.endExclusive
                        sb.append(' ').append(desiredTag)
                        if (adjacentTag.isCheckTag || adjacentTag.rawTag != desiredTag) {
                            modified = true
                        }
                    } else {
                        sb.append(' ').append(desiredTag)
                        modified = true
                    }
                    guardedQuotes += QuranGuardedQuote(
                        originalInnerText = q.innerText,
                        finalInnerText = q.innerText,
                        verdict = verdict,
                        note = reason,
                    )
                }

                else -> {
                    unverified++
                    verifierUnavailable = true
                    val reason = "offline Quran verifier unavailable"
                    val desiredTag = "[⚠ Unverified — $reason]"
                    sb.append(q.fullMatch)
                    if (adjacentTag != null) {
                        // NEVER allow an LLM-hallucinated `[✓ ...]` badge to survive when verifier is unavailable!
                        nextCursor = adjacentTag.endExclusive
                        sb.append(' ').append(desiredTag)
                        if (adjacentTag.isCheckTag || adjacentTag.rawTag != desiredTag) {
                            modified = true
                        }
                    } else {
                        sb.append(' ').append(desiredTag)
                        modified = true
                    }
                    guardedQuotes += QuranGuardedQuote(
                        originalInnerText = q.innerText,
                        finalInnerText = q.innerText,
                        verdict = QuranQuoteVerdict.UNVERIFIED_VERIFIER_UNAVAILABLE,
                        note = verifyRes.error.ifBlank { reason },
                    )
                }
            }
            cursor = nextCursor
        }
        if (cursor < assistantOutput.length) {
            sb.append(assistantOutput, cursor, assistantOutput.length)
        }
        val afterOrnate = sb.toString()

        // B12a: Catch any remaining bare hollow `۝` (U+06DD with zero digits after it) outside
        // fenced code blocks and ornate `﴿...﴾` spans, verify the preceding verse segment against
        // `/v1/harmony/quran/verify`, snap to canonical Hafs Uthmani + `۝١..۝٢٥٥`, or strip empty `۝`!
        if (!containsBareAyahEndMarker(afterOrnate)) {
            return QuranQuoteGuardResult(
                outputText = afterOrnate,
                quoteCount = extracted.size,
                verifiedExactCount = verifiedExact,
                repairedCount = repaired,
                unverifiedCount = unverified,
                verifierUnavailable = verifierUnavailable,
                modified = modified,
                quotes = guardedQuotes,
            )
        }

        val bareRes = guardBareAyahEndMarkers(
            text = afterOrnate,
            annotateExactMatches = annotateExactMatches,
            verifyQuote = verifyQuote,
        )
        return QuranQuoteGuardResult(
            outputText = bareRes.outputText,
            quoteCount = extracted.size + bareRes.quoteCount,
            verifiedExactCount = verifiedExact + bareRes.verifiedExactCount,
            repairedCount = repaired + bareRes.repairedCount,
            unverifiedCount = unverified + bareRes.unverifiedCount,
            verifierUnavailable = verifierUnavailable || bareRes.verifierUnavailable,
            modified = modified || bareRes.modified,
            quotes = guardedQuotes + bareRes.quotes,
        )
    }

    private suspend fun guardBareAyahEndMarkers(
        text: String,
        annotateExactMatches: Boolean,
        verifyQuote: suspend (String) -> QuranVerifyResult,
    ): QuranQuoteGuardResult {
        val n = text.length
        val skipMask = BooleanArray(n)
        // Mark triple-backtick code fences
        run {
            var inside = false
            var i = 0
            while (i < n) {
                if (text.startsWith(CODE_FENCE, startIndex = i)) {
                    for (k in i until (i + CODE_FENCE.length).coerceAtMost(n)) skipMask[k] = true
                    inside = !inside
                    i += CODE_FENCE.length
                } else {
                    if (inside) skipMask[i] = true
                    i++
                }
            }
        }
        // Mark already-verified ornate `﴿...﴾` spans
        for (q in extractOrnateQuotes(text)) {
            for (k in q.startIndex until q.endIndexExclusive.coerceAtMost(n)) skipMask[k] = true
        }

        val barePositions = mutableListOf<Int>()
        for (i in 0 until n) {
            if (!skipMask[i] && text[i] == AYAH_END_MARK) {
                val next = if (i + 1 < n) text[i + 1] else '\u0000'
                val hasDigit = next in '\u0660'..'\u0669' || next in '0'..'9'
                if (!hasDigit) barePositions += i
            }
        }
        if (barePositions.isEmpty()) {
            return QuranQuoteGuardResult(outputText = text, quoteCount = 0)
        }

        val out = StringBuilder(n + barePositions.size * 32)
        var cursor = 0
        var verifiedExact = 0
        var repaired = 0
        var unverified = 0
        var verifierUnavailable = false
        val guardedQuotes = ArrayList<QuranGuardedQuote>(barePositions.size)

        var runSurah = 0
        var runStartAyah = 0
        var runEndAyah = 0
        var runPage = 0
        var runHadRepair = false

        fun flushVerifiedRunBadge() {
            if (runSurah > 0 && runStartAyah > 0 && (annotateExactMatches || runHadRepair)) {
                val refStr = if (runEndAyah > runStartAyah) {
                    "$runSurah:$runStartAyah-$runEndAyah"
                } else {
                    "$runSurah:$runStartAyah"
                }
                val label = if (runPage > 0) "$refStr · p.$runPage" else refStr
                out.append(" [✓ ").append(label).append(']')
            }
            runSurah = 0
            runStartAyah = 0
            runEndAyah = 0
            runPage = 0
            runHadRepair = false
        }

        for (idx in barePositions.indices) {
            val markIdx = barePositions[idx]
            if (markIdx < cursor) continue

            // Find the start of the candidate verse segment strictly between [cursor, markIdx)
            var segStart = markIdx
            while (segStart > cursor) {
                val ch = text[segStart - 1]
                if (ch == '\n' || ch == '\r' || ch == ORNATE_CLOSE || ch == ']' || ch == ':') break
                if (ch == AYAH_END_MARK) {
                    // Stop right after any earlier numbered `۝[٠-٩0-9]+` on the same line so prior
                    // already-numbered ayahs are never dragged into the next bare `۝` candidate.
                    var afterNum = segStart
                    while (afterNum < markIdx && (text[afterNum] in '\u0660'..'\u0669' || text[afterNum] in '0'..'9')) {
                        afterNum++
                    }
                    segStart = afterNum
                    break
                }
                segStart--
            }
            // Skip leading whitespace and lightweight markdown list/quote/bold prefixes
            var contentStart = segStart
            while (contentStart < markIdx) {
                val ch = text[contentStart]
                if (ch == ' ' || ch == '\t' || ch == '>' || ch == '-' || ch == '*' || ch == '•') {
                    contentStart++
                } else {
                    break
                }
            }
            var contentEnd = markIdx
            while (contentEnd > contentStart && (text[contentEnd - 1].isWhitespace() || text[contentEnd - 1] == '*')) {
                contentEnd--
            }

            val prefixBeforeSeg = text.substring(cursor, contentStart)
            // If there is substantive prose/newline separating from an earlier verified run, flush its badge first
            val hasSubstantiveSeparator = prefixBeforeSeg.any { !it.isWhitespace() && it != '*' } ||
                prefixBeforeSeg.count { it == '\n' } >= 2
            if (hasSubstantiveSeparator) {
                flushVerifiedRunBadge()
            }
            out.append(prefixBeforeSeg)

            val candidate = text.substring(contentStart, contentEnd).trim()
            if (candidate.length < 3) {
                // Stray bare `۝` with no verse preceding it -> strip hollow circle cleanly
                cursor = markIdx + 1
                continue
            }

            val verifyRes = try {
                verifyQuote(candidate)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                QuranVerifyResult(
                    status = QuranVerifyStatus.UNAVAILABLE,
                    endpointAvailable = false,
                    dbLoaded = false,
                    error = t.message ?: t.javaClass.simpleName,
                )
            }

            val vk = verifyRes.effectiveVerseKey()
            val parsedSurah = verifyRes.surah.takeIf { it > 0 }
                ?: vk.substringBefore(':', "").toIntOrNull()
                ?: 0
            val parsedAyah = verifyRes.ayahStart.takeIf { it > 0 }
                ?: vk.substringAfter(':', "").substringBefore('-').toIntOrNull()
                ?: 0
            val parsedAyahEnd = verifyRes.ayahEnd.takeIf { it >= parsedAyah && it > 0 }
                ?: vk.substringAfter(':', "").substringAfter('-', "").toIntOrNull()?.takeIf { it >= parsedAyah }
                ?: parsedAyah
            val page = verifyRes.effectiveMadaniPage()

            if (
                (verifyRes.status == QuranVerifyStatus.EXACT_MATCH || verifyRes.status == QuranVerifyStatus.VERIFIED_WITH_CORRECTIONS) &&
                verifyRes.canonicalUthmani.isNotBlank()
            ) {
                val canonical = verifyRes.canonicalUthmani.trim()
                val marker = if (parsedAyahEnd > 0) QuranWordSpanMapper.formatAyahEndMarker(parsedAyahEnd) else ""
                if (runSurah > 0 && (parsedSurah != runSurah || parsedAyah < runEndAyah)) {
                    flushVerifiedRunBadge()
                }
                out.append(canonical).append(marker)
                if (verifyRes.status == QuranVerifyStatus.EXACT_MATCH) {
                    verifiedExact++
                } else {
                    repaired++
                    runHadRepair = true
                }
                if (parsedSurah > 0 && parsedAyah > 0) {
                    if (runSurah == 0) {
                        runSurah = parsedSurah
                        runStartAyah = parsedAyah
                        runEndAyah = parsedAyahEnd
                        runPage = page
                    } else {
                        runEndAyah = maxOf(runEndAyah, parsedAyahEnd)
                        if (runPage <= 0 && page > 0) runPage = page
                    }
                }
                guardedQuotes += QuranGuardedQuote(
                    originalInnerText = candidate,
                    finalInnerText = canonical,
                    verdict = if (verifyRes.status == QuranVerifyStatus.EXACT_MATCH) {
                        QuranQuoteVerdict.VERIFIED_EXACT
                    } else {
                        QuranQuoteVerdict.REPAIRED_TO_CANONICAL
                    },
                    verseKey = vk,
                    madaniPage = page,
                    wordDiffs = verifyRes.wordDiffs,
                )
            } else {
                flushVerifiedRunBadge()
                unverified++
                if (verifyRes.status == QuranVerifyStatus.UNAVAILABLE) {
                    verifierUnavailable = true
                }
                // Keep candidate text but NEVER leave an empty hollow `۝` circle on screen!
                out.append(candidate)
                val verdict = when (verifyRes.status) {
                    QuranVerifyStatus.AMBIGUOUS -> QuranQuoteVerdict.UNVERIFIED_AMBIGUOUS
                    QuranVerifyStatus.NOT_QURAN -> QuranQuoteVerdict.UNVERIFIED_NOT_QURAN
                    else -> QuranQuoteVerdict.UNVERIFIED_VERIFIER_UNAVAILABLE
                }
                val tag = when (verifyRes.status) {
                    QuranVerifyStatus.AMBIGUOUS -> " [⚠ Unverified Quran quote: ambiguous match — verify verse reference]"
                    QuranVerifyStatus.NOT_QURAN -> " [⚠ Unverified Quran quote: does not match canonical Hafs Uthmani]"
                    else -> " [⚠ Unverified — offline Quran verifier unavailable]"
                }
                out.append(tag)
                guardedQuotes += QuranGuardedQuote(
                    originalInnerText = candidate,
                    finalInnerText = candidate,
                    verdict = verdict,
                    note = verifyRes.error,
                )
            }

            // Advance cursor past the bare `۝` (and any trailing bold asterisks right after it)
            cursor = markIdx + 1
        }
        flushVerifiedRunBadge()
        if (cursor < n) {
            out.append(text, cursor, n)
        }
        return QuranQuoteGuardResult(
            outputText = out.toString(),
            quoteCount = guardedQuotes.size,
            verifiedExactCount = verifiedExact,
            repairedCount = repaired,
            unverifiedCount = unverified,
            verifierUnavailable = verifierUnavailable,
            modified = true,
            quotes = guardedQuotes,
        )
    }

    private data class AdjacentGuardTag(
        val isCheckTag: Boolean,
        val rawTag: String,
        val leadingSpaces: String,
        val endExclusive: Int,
    )

    private fun parseAdjacentGuardTag(text: String, afterQuoteIdx: Int): AdjacentGuardTag? {
        var idx = afterQuoteIdx
        while (idx < text.length && (text[idx] == ' ' || text[idx] == '\t')) idx++
        val isCheck = text.startsWith("[✓", idx)
        val isWarn = !isCheck && text.startsWith("[⚠", idx)
        if (!isCheck && !isWarn) return null
        val maxEnd = (idx + 256).coerceAtMost(text.length)
        var closeIdx = -1
        for (k in idx + 2 until maxEnd) {
            val ch = text[k]
            if (ch == '\n' || ch == '\r') break
            if (ch == ']') {
                closeIdx = k
                break
            }
        }
        if (closeIdx < 0) return null
        return AdjacentGuardTag(
            isCheckTag = isCheck,
            rawTag = text.substring(idx, closeIdx + 1),
            leadingSpaces = text.substring(afterQuoteIdx, idx),
            endExclusive = closeIdx + 1,
        )
    }
}

/**
 * Deterministic `hqur_v1` chat grounding helper (`B12a`): detects explicit Surah/Ayah requests
 * (e.g., `سورة الإخلاص`, `آية الكرسي`, `Surah Al-Fatihah`, `2:255`) and looks up canonical Hafs
 * Uthmani text + exact Arabic-Indic `۝١..۝٢٥٥` markers from local `/v1/harmony/quran/lookup`
 * before generation so Qwen4 receives 100% verbatim reference verses on turn 1.
 */
object QuranChatGrounder {

    private const val MAX_PASSAGES_PER_PROMPT = 4
    private const val MAX_TOTAL_AYAHS_PER_PROMPT = 25
    private const val MAX_FULL_SURAH_AYAHS = 15
    private const val LONG_SURAH_PREVIEW_AYAHS = 5

    private val AYAT_AL_KURSI_RE = Regex(
        """(?i)(?:آي(?:ة|ه)\s+الكرسي|اي(?:ة|ه)\s+الكرسي|\bayat(?:ul|\s+al)?[-\s]?kursi\b|\bverse\s+of\s+the\s+throne\b)""",
    )
    private val NUMERIC_REF_RE = Regex("""\b(\d{1,3})\s*:\s*(\d{1,3})(?:\s*[-–—]\s*(\d{1,3}))?\b""")
    private val AR_SURAH_RE = Regex("""(?:سورة|سوره)\s+([\u0600-\u06FF\u0670]+(?:\s+[\u0600-\u06FF\u0670]+)?)""")
    private val EN_SURAH_RE = Regex("""(?i)\bsurah?\s+([A-Za-z][A-Za-z'\-’]*(?:\s+[A-Za-z][A-Za-z'\-’]*)?)""")

    fun extractRequestedPassages(userPrompt: String): List<TilawaPassage> {
        val raw = userPrompt.trim()
        if (raw.isEmpty()) return emptyList()
        val norm = QuranWordSpanMapper.normalizeArabicDigits(raw)
        val found = LinkedHashSet<TilawaPassage>()

        // 1. Famous named verse: Ayat al-Kursi (2:255)
        if (AYAT_AL_KURSI_RE.containsMatchIn(norm)) {
            found += TilawaPassage(2, 255, 255)
        }

        // 2. Explicit numeric refs (e.g. 2:255, 112:1-4, 36:1-5)
        for (m in NUMERIC_REF_RE.findAll(norm)) {
            val s = m.groupValues[1].toIntOrNull() ?: continue
            val a1 = m.groupValues[2].toIntOrNull() ?: continue
            val a2 = m.groupValues[3].toIntOrNull() ?: a1
            val meta = QuranMetadataCatalog.surahOrNull(s) ?: continue
            if (a1 in 1..meta.ayahCount && a2 >= a1) {
                val cappedEnd = minOf(a2, meta.ayahCount, a1 + MAX_FULL_SURAH_AYAHS - 1)
                found += TilawaPassage(s, a1, cappedEnd)
            }
            if (found.size >= MAX_PASSAGES_PER_PROMPT) break
        }

        // 3. Arabic `سورة <name>` mentions
        if (found.size < MAX_PASSAGES_PER_PROMPT) {
            for (m in AR_SURAH_RE.findAll(norm)) {
                val rawCand = m.groupValues[1].trim()
                val words = rawCand.split(Regex("\\s+"))
                val meta = (if (words.size >= 2) QuranWordSpanMapper.findSurahByName("${words[0]} ${words[1]}") else null)
                    ?: QuranWordSpanMapper.findSurahByName(words[0])
                if (meta != null) {
                    val end = if (meta.ayahCount <= MAX_FULL_SURAH_AYAHS) meta.ayahCount else minOf(LONG_SURAH_PREVIEW_AYAHS, meta.ayahCount)
                    found += TilawaPassage(meta.number, 1, end)
                    if (found.size >= MAX_PASSAGES_PER_PROMPT) break
                }
            }
        }

        // 4. English `Surah <name>` mentions
        if (found.size < MAX_PASSAGES_PER_PROMPT) {
            for (m in EN_SURAH_RE.findAll(norm)) {
                val rawCand = m.groupValues[1].trim().trimEnd('.', ',', '?', '!', ':', ';')
                val words = rawCand.split(Regex("\\s+"))
                val meta = (if (words.size >= 2) QuranWordSpanMapper.findSurahByName("${words[0]} ${words[1]}") else null)
                    ?: QuranWordSpanMapper.findSurahByName(words[0])
                if (meta != null) {
                    val end = if (meta.ayahCount <= MAX_FULL_SURAH_AYAHS) meta.ayahCount else minOf(LONG_SURAH_PREVIEW_AYAHS, meta.ayahCount)
                    found += TilawaPassage(meta.number, 1, end)
                    if (found.size >= MAX_PASSAGES_PER_PROMPT) break
                }
            }
        }

        // Enforce total ayah budget cleanly
        val out = mutableListOf<TilawaPassage>()
        var totalAyahs = 0
        for (p in found) {
            val count = (p.toAyah - p.fromAyah + 1).coerceAtLeast(1)
            if (totalAyahs + count > MAX_TOTAL_AYAHS_PER_PROMPT) continue
            out += p
            totalAyahs += count
        }
        return out
    }

    suspend fun buildDeterministicGroundingBlock(
        userPrompt: String,
        client: QuranVerifyEndpointClient,
        port: Int,
        apiKey: String = "",
    ): String {
        val passages = extractRequestedPassages(userPrompt)
        if (passages.isEmpty()) return ""
        val blocks = mutableListOf<String>()
        for (p in passages) {
            val res = try {
                client.lookupAyah(
                    surah = p.surah,
                    ayah = p.fromAyah,
                    ayahEnd = p.toAyah,
                    port = port,
                    apiKey = apiKey,
                )
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (_: Throwable) {
                continue
            }
            if (!res.ok || res.verses.isEmpty()) continue
            val meta = QuranMetadataCatalog.surahOrNull(p.surah)
            val header = if (meta != null) {
                "Surah ${meta.number} (${meta.nameArabic} / ${meta.nameEnglish}, ${p.displayRef}):"
            } else {
                "Passage ${p.displayRef}:"
            }
            val joined = formatCanonicalVersesWithMarkers(res.verses)
            blocks += "$header\n$joined"
        }
        if (blocks.isEmpty()) return ""
        return buildString {
            appendLine("<verified_quran_reference source=\"hqur_v1\">")
            appendLine("Canonical Hafs Uthmani text from local offline hqur_v1 database. Copy verses 100% verbatim inside ﴿...﴾ with exact Arabic-Indic ayah numbers inside ۝ (e.g. ۝١, ۝٢, ۝٢٥٥). NEVER alter any letter/diacritic and NEVER emit an empty bare ۝ without its ayah number:")
            for (b in blocks) {
                appendLine(b)
            }
            append("</verified_quran_reference>")
        }
    }

    internal fun formatCanonicalVersesWithMarkers(verses: List<QuranLookupVerse>): String =
        verses.joinToString(" ") { v ->
            val marker = if (v.ayah > 0) QuranWordSpanMapper.formatAyahEndMarker(v.ayah) else ""
            "${v.textUthmani.trim()}$marker"
        }
}
