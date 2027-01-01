// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * Pure, unit-testable in-place conversation memory compaction engine.
 *
 * Keeps 100% of older messages visible in the user's chat history while compacting everything
 * up to `compactedUpToSeq` into a concise structured system memory block on the wire.
 */
object ConversationCompactor {

    const val DEFAULT_KEEP_RECENT_COUNT = 6
    const val DEFAULT_RESERVE_OUTPUT_TOKENS = 2_048
    const val MIN_PROMPT_BUDGET_TOKENS = 512
    const val ATTACHMENT_ESTIMATED_TOKENS = 256
    const val MESSAGE_OVERHEAD_TOKENS = 6
    const val MAX_COMPACTION_PROMPT_CHARS = 12_000
    const val MAX_COMPACTION_EXISTING_SUMMARY_CHARS = 2_400
    const val MAX_COMPACTION_PROMPT_TURNS = 40
    private const val MIN_RECAP_BUDGET_TOKENS = 48

    data class WireWindowResult(
        val messages: List<WireChatMessage>,
        val droppedTurns: Int,
        val estimatedPromptTokens: Int,
        val maxPromptTokens: Int,
        val wasTrimmed: Boolean,
        val recapIncluded: Boolean = false,
    )

    data class CompactableMessage(
        val seq: Int,
        val role: String,
        val content: String,
        val redacted: Boolean = false,
        val attachments: List<MediaAttachment> = emptyList(),
        val recalledContext: String = "",
    )

    data class CompactionSplit(
        val toCompact: List<CompactableMessage>,
        val upToSeq: Int,
        val recentCount: Int,
    )

    /**
     * Splits `messages` into older messages to compact and a recent live tail of size
     * `keepRecentCount` (or adjusted so the live tail never starts on an orphaned `assistant` turn).
     * Returns a defensive copy of older messages, or `null` when there are too few messages
     * (`<= keepRecentCount + 1`).
     */
    fun computeCompactionSplit(
        messages: List<CompactableMessage>,
        keepRecentCount: Int = DEFAULT_KEEP_RECENT_COUNT,
    ): CompactionSplit? {
        val keep = keepRecentCount.coerceAtLeast(2)
        if (messages.size <= keep + 1) return null
        var splitIndex = messages.size - keep
        // Avoid leaving an orphaned leading assistant turn in the live recent tail (#241.6).
        while (splitIndex < messages.size - 1 && messages[splitIndex].role == "assistant") {
            splitIndex++
        }
        val older = messages.subList(0, splitIndex).toList()
        if (older.isEmpty()) return null
        return CompactionSplit(
            toCompact = older,
            upToSeq = older.last().seq,
            recentCount = messages.size - splitIndex,
        )
    }

    /**
     * Builds the compact summarization prompt sent to Qwen4 (fast mode) when compacting
     * older messages into durable structured memory (<= 220 words), bounded to
     * [MAX_COMPACTION_PROMPT_CHARS] and [MAX_COMPACTION_PROMPT_TURNS] (#241.6).
     */
    fun buildCompactionPrompt(
        olderMessages: List<CompactableMessage>,
        existingSummary: String = "",
    ): String {
        val valid = olderMessages.filter { !it.redacted && it.content.isNotBlank() }
        val selected = if (valid.size <= MAX_COMPACTION_PROMPT_TURNS) {
            valid
        } else {
            val headCount = MAX_COMPACTION_PROMPT_TURNS / 3
            val tailCount = MAX_COMPACTION_PROMPT_TURNS - headCount
            valid.take(headCount) + valid.takeLast(tailCount)
        }
        val sb = StringBuilder(minOf(MAX_COMPACTION_PROMPT_CHARS, 4096))
        sb.appendLine("Summarize the earlier conversation below into concise, high-signal working memory in 220 words or fewer.")
        sb.appendLine("Preserve all key facts, user preferences, decisions made, code identifiers/filenames, numbers, and active constraints.")
        sb.appendLine("Use clean bullet points. Do not include filler or preamble.")
        val cleanSummary = existingSummary.trim()
        if (cleanSummary.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("Previous compacted memory:")
            sb.appendLine(safeTakePrefixChars(cleanSummary, MAX_COMPACTION_EXISTING_SUMMARY_CHARS))
        }
        sb.appendLine()
        sb.appendLine("Earlier conversation turns:")
        for (m in selected) {
            val text = m.content.replace(Regex("\\s+"), " ").trim()
            if (text.isEmpty()) continue
            val who = if (m.role == "user") "User" else "Assistant"
            val line = "- $who: ${safeTakePrefixChars(text, 360)}"
            if (sb.length + line.length + 1 > MAX_COMPACTION_PROMPT_CHARS) break
            sb.appendLine(line)
        }
        return if (sb.length <= MAX_COMPACTION_PROMPT_CHARS) {
            sb.toString()
        } else {
            safeTakePrefixChars(sb.toString(), MAX_COMPACTION_PROMPT_CHARS)
        }
    }

    /**
     * Deterministic zero-network offline fallback summary used when the local engine is
     * stopped/unavailable or when running in Preview mode.
     */
    fun buildExtractiveFallbackSummary(
        olderMessages: List<CompactableMessage>,
        existingSummary: String = "",
        maxWords: Int = 200,
    ): String {
        val lines = mutableListOf<String>()
        if (existingSummary.isNotBlank()) {
            existingSummary.lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .take(4)
                .forEach { lines += it }
        }
        val valid = olderMessages.filter { !it.redacted && it.content.isNotBlank() }
        val selected = if (valid.size <= 8) {
            valid
        } else {
            valid.take(3) + valid.takeLast(5)
        }
        for (m in selected) {
            val who = if (m.role == "user") "User" else "Qwen4"
            val snippet = safeTakePrefixChars(
                m.content
                    .replace(Regex("```[\\s\\S]*?```"), "[code snippet]")
                    .replace(Regex("\\s+"), " ")
                    .trim(),
                140,
            )
            if (snippet.isNotEmpty()) {
                lines += "- $who: $snippet"
            }
        }
        if (lines.isEmpty()) return "Earlier conversation context compacted."

        val words = mutableListOf<String>()
        val out = StringBuilder()
        for (line in lines) {
            val lineWords = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.size + lineWords.size > maxWords && out.isNotEmpty()) break
            if (out.isNotEmpty()) out.append('\n')
            out.append(line)
            words += lineWords
        }
        return out.toString()
    }

    fun estimateWireMessageTokens(m: WireChatMessage): Int {
        val textTok = ContextMeter.estimateTokens(m.content)
        val mediaUnits = m.attachments.sumOf { att ->
            att.dataUris.size.coerceAtLeast(1)
        }
        return textTok + mediaUnits * ATTACHMENT_ESTIMATED_TOKENS + MESSAGE_OVERHEAD_TOKENS
    }

    fun estimateWireMessagesTokens(messages: List<WireChatMessage>): Int =
        messages.sumOf { estimateWireMessageTokens(it) }

    fun computeMaxPromptTokens(
        maxContextTokens: Int,
        reserveOutputTokens: Int = DEFAULT_RESERVE_OUTPUT_TOKENS,
    ): Int {
        if (maxContextTokens <= 0) return Int.MAX_VALUE
        if (maxContextTokens <= 1024) {
            return (maxContextTokens * 3 / 4).coerceAtLeast(256)
        }
        val safeReserve = reserveOutputTokens.coerceIn(256, maxContextTokens / 2)
        return (maxContextTokens - safeReserve).coerceAtLeast(MIN_PROMPT_BUDGET_TOKENS)
    }

    private fun truncateTextToTokenBudget(text: String, maxTokens: Int): String {
        if (maxTokens <= 0 || text.isBlank()) return ""
        if (ContextMeter.estimateTokens(text) <= maxTokens) return text
        val marker = "\n…[truncated to fit context window]…\n"
        val markerTok = ContextMeter.estimateTokens(marker)
        val availTok = (maxTokens - markerTok).coerceAtLeast(16)
        // Binary search exact max char budget so mixed EN/Arabic/CJK strictly stays <= maxTokens.
        val headTarget = (availTok * 2) / 3
        val tailTarget = (availTok - headTarget).coerceAtLeast(4)
        val head = takePrefixWithinTokens(text, headTarget)
        val tail = takeSuffixWithinTokens(text, tailTarget)
        val candidate = if (head.isNotEmpty() && tail.isNotEmpty() && head.length + tail.length < text.length) {
            "$head$marker$tail"
        } else {
            takePrefixWithinTokens(text, maxTokens)
        }
        return if (ContextMeter.estimateTokens(candidate) <= maxTokens) {
            candidate
        } else {
            takePrefixWithinTokens(text, maxTokens)
        }
    }

    private fun isCombiningOrJoiner(ch: Char): Boolean {
        val type = Character.getType(ch)
        if (type == Character.NON_SPACING_MARK.toInt() ||
            type == Character.ENCLOSING_MARK.toInt() ||
            type == Character.COMBINING_SPACING_MARK.toInt()
        ) {
            return true
        }
        val code = ch.code
        return code == 0x200D || (code in 0xFE00..0xFE0F)
    }

    private fun isInsideSurrogateOrGrapheme(text: String, idx: Int): Boolean {
        if (idx <= 0 || idx >= text.length) return false
        val prev = text[idx - 1]
        val next = text[idx]
        if (Character.isHighSurrogate(prev) && Character.isLowSurrogate(next)) return true
        if (isCombiningOrJoiner(next) || prev == '\u200D') return true
        return false
    }

    internal fun safeTakePrefixChars(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.isEmpty()) return ""
        if (text.length <= maxChars) return text
        var end = maxChars
        while (end > 0 && isInsideSurrogateOrGrapheme(text, end)) {
            end--
        }
        while (end > 0 && Character.isHighSurrogate(text[end - 1])) {
            end--
        }
        return text.substring(0, end)
    }

    internal fun takePrefixWithinTokens(text: String, maxTokens: Int): String {
        if (maxTokens <= 0 || text.isEmpty()) return ""
        if (ContextMeter.estimateTokens(text) <= maxTokens) return text
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (ContextMeter.estimateTokens(text.subSequence(0, mid)) <= maxTokens) {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        var end = lo
        // Snap cut backward to a valid UTF-16 codepoint & combining-mark/ZWJ boundary (#241.6, #300).
        while (end > 0 && isInsideSurrogateOrGrapheme(text, end)) {
            end--
        }
        while (end > 0 && Character.isHighSurrogate(text[end - 1])) {
            end--
        }
        return text.substring(0, end).trimEnd()
    }

    internal fun takeSuffixWithinTokens(text: String, maxTokens: Int): String {
        if (maxTokens <= 0 || text.isEmpty()) return ""
        if (ContextMeter.estimateTokens(text) <= maxTokens) return text
        var lo = 0
        var hi = text.length
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (ContextMeter.estimateTokens(text.subSequence(text.length - mid, text.length)) <= maxTokens) {
                lo = mid
            } else {
                hi = mid - 1
            }
        }
        var start = text.length - lo
        // Snap cut forward to a valid UTF-16 codepoint & combining-mark/ZWJ boundary (#241.6, #300).
        while (start < text.length && isInsideSurrogateOrGrapheme(text, start)) {
            start++
        }
        while (start < text.length && Character.isLowSurrogate(text[start])) {
            start++
        }
        return text.substring(start).trimStart()
    }

    private fun stripLeadingOrphanAssistantMessages(wireMessages: List<WireChatMessage>): Pair<List<WireChatMessage>, Int> {
        val sys = wireMessages.filter { it.role == "system" }
        val nonSys = wireMessages.filter { it.role != "system" }
        if (nonSys.size <= 1 || nonSys.first().role != "assistant") {
            return wireMessages to 0
        }
        var drop = 0
        while (nonSys.size - drop > 1 && nonSys[drop].role == "assistant") {
            drop++
        }
        if (drop == 0) return wireMessages to 0
        val rebuilt = ArrayList<WireChatMessage>(sys.size + nonSys.size - drop)
        rebuilt.addAll(sys)
        for (i in drop until nonSys.size) {
            rebuilt.add(nonSys[i])
        }
        return rebuilt to drop
    }

    /**
     * Strictly bounds an already-assembled list of OpenAI [WireChatMessage]s so total estimated
     * prompt tokens NEVER exceed `maxContextTokens - reserveOutputTokens` (`[P0-1]`).
     * Preserves leading system prompt(s) + newest turns cleanly, synthesizes a compact extractive
     * recap of dropped older turns when budget permits, and truncates an individually oversized
     * latest turn only as a last resort so the wire payload is always guaranteed within budget.
     */
    fun enforcePromptWindowOnWireMessages(
        wireMessages: List<WireChatMessage>,
        maxContextTokens: Int,
        reserveOutputTokens: Int = DEFAULT_RESERVE_OUTPUT_TOKENS,
    ): WireWindowResult {
        val maxPromptTokens = computeMaxPromptTokens(maxContextTokens, reserveOutputTokens)
        if (wireMessages.isEmpty() || maxPromptTokens == Int.MAX_VALUE) {
            return WireWindowResult(
                messages = wireMessages,
                droppedTurns = 0,
                estimatedPromptTokens = estimateWireMessagesTokens(wireMessages),
                maxPromptTokens = maxPromptTokens,
                wasTrimmed = false,
            )
        }

        val (sanitizedWire, leadingOrphansDropped) = stripLeadingOrphanAssistantMessages(wireMessages)
        val initialTokens = estimateWireMessagesTokens(sanitizedWire)
        if (initialTokens <= maxPromptTokens) {
            return WireWindowResult(
                messages = sanitizedWire,
                droppedTurns = leadingOrphansDropped,
                estimatedPromptTokens = initialTokens,
                maxPromptTokens = maxPromptTokens,
                wasTrimmed = leadingOrphansDropped > 0,
                recapIncluded = false,
            )
        }

        val systemMsgs = sanitizedWire.filter { it.role == "system" }
        val turns = sanitizedWire.filter { it.role != "system" }

        // Keep system prompt bounded to <= 40% of prompt budget (at least preserving >= 512 tok for recent turns)
        val systemReserveForTurns = minOf(512, maxPromptTokens / 2)
        val maxSystemTokens = (maxPromptTokens - systemReserveForTurns).coerceAtLeast(128)
        var mergedSystem = if (systemMsgs.isNotEmpty()) {
            val combined = systemMsgs.joinToString("\n\n") { it.content.trim() }.trim()
            val bounded = if (ContextMeter.estimateTokens(combined) + MESSAGE_OVERHEAD_TOKENS > maxSystemTokens) {
                truncateTextToTokenBudget(combined, (maxSystemTokens - MESSAGE_OVERHEAD_TOKENS).coerceAtLeast(64))
            } else {
                combined
            }
            WireChatMessage(role = "system", content = bounded)
        } else {
            null
        }

        if (turns.isEmpty()) {
            val out = listOfNotNull(mergedSystem)
            return WireWindowResult(
                messages = out,
                droppedTurns = 0,
                estimatedPromptTokens = estimateWireMessagesTokens(out),
                maxPromptTokens = maxPromptTokens,
                wasTrimmed = true,
            )
        }

        var usedTokens = mergedSystem?.let { estimateWireMessageTokens(it) } ?: 0
        val keptRev = ArrayList<WireChatMessage>(turns.size)
        var firstKeptIdx = turns.size

        for (i in turns.lastIndex downTo 0) {
            val turn = turns[i]
            val turnTok = estimateWireMessageTokens(turn)
            if (usedTokens + turnTok <= maxPromptTokens) {
                keptRev.add(turn)
                usedTokens += turnTok
                firstKeptIdx = i
            } else if (keptRev.isEmpty()) {
                // Newest turn alone exceeds remaining budget: preserve attachments & trim text to fit strictly!
                val mediaTok = turn.attachments.sumOf { it.dataUris.size.coerceAtLeast(1) } * ATTACHMENT_ESTIMATED_TOKENS
                val availForText = (maxPromptTokens - usedTokens - mediaTok - MESSAGE_OVERHEAD_TOKENS).coerceAtLeast(32)
                val trimmedTurn = turn.copy(content = truncateTextToTokenBudget(turn.content, availForText))
                keptRev.add(trimmedTurn)
                usedTokens += estimateWireMessageTokens(trimmedTurn)
                firstKeptIdx = i
                break
            } else {
                break
            }
        }

        val keptTurns = keptRev.asReversed().toMutableList()
        // Drop leading orphaned assistant message after sliding so prompt begins cleanly on a user turn.
        var droppedCount = firstKeptIdx
        while (keptTurns.size > 1 && keptTurns.first().role == "assistant") {
            val removed = keptTurns.removeAt(0)
            usedTokens -= estimateWireMessageTokens(removed)
            droppedCount++
        }

        // If older turns were dropped, guarantee budget for an extractive recap even under tight
        // windows by shedding oldest extra kept turns (preserving the newest turn) and retrying
        // with tightened token caps on rounding overshoot (#301).
        var recapIncluded = false
        if (droppedCount > 0) {
            while (keptTurns.size > 1 && (maxPromptTokens - usedTokens - 12) < MIN_RECAP_BUDGET_TOKENS) {
                val shed = keptTurns.removeAt(0)
                usedTokens -= estimateWireMessageTokens(shed)
                droppedCount++
                while (keptTurns.size > 1 && keptTurns.first().role == "assistant") {
                    val orphan = keptTurns.removeAt(0)
                    usedTokens -= estimateWireMessageTokens(orphan)
                    droppedCount++
                }
            }
            val droppedSlice = turns.take(droppedCount).mapIndexed { idx, wm ->
                CompactableMessage(seq = idx, role = wm.role, content = wm.content)
            }
            var summaryBudget = (maxPromptTokens - usedTokens - 12).coerceAtMost(240)
            if (summaryBudget >= 24 && droppedSlice.isNotEmpty()) {
                val recap = buildExtractiveFallbackSummary(droppedSlice, maxWords = 120)
                val recapBlock = "Earlier trimmed turns summary:\n$recap"
                val prevSysTok = mergedSystem?.let { estimateWireMessageTokens(it) } ?: 0
                repeat(4) {
                    if (recapIncluded || summaryBudget < 16) return@repeat
                    val targetTok = (summaryBudget - MESSAGE_OVERHEAD_TOKENS).coerceAtLeast(12)
                    val boundedRecap = truncateTextToTokenBudget(recapBlock, targetTok)
                    if (boundedRecap.isBlank()) return@repeat
                    val curSys = mergedSystem
                    val candidateSys = if (curSys != null) {
                        curSys.copy(content = "${curSys.content}\n\n$boundedRecap")
                    } else {
                        WireChatMessage(role = "system", content = boundedRecap)
                    }
                    val newSysTok = estimateWireMessageTokens(candidateSys)
                    val nextTotal = usedTokens - prevSysTok + newSysTok
                    if (nextTotal <= maxPromptTokens) {
                        mergedSystem = candidateSys
                        usedTokens = nextTotal
                        recapIncluded = true
                    } else {
                        val overshoot = (nextTotal - maxPromptTokens).coerceAtLeast(4)
                        summaryBudget -= (overshoot + 4)
                    }
                }
            }
        }

        val finalMessages = ArrayList<WireChatMessage>(keptTurns.size + 1)
        if (mergedSystem != null) finalMessages.add(mergedSystem)
        finalMessages.addAll(keptTurns)

        val totalDropped = droppedCount + leadingOrphansDropped
        return WireWindowResult(
            messages = finalMessages,
            droppedTurns = totalDropped,
            estimatedPromptTokens = estimateWireMessagesTokens(finalMessages),
            maxPromptTokens = maxPromptTokens,
            wasTrimmed = totalDropped > 0 || estimateWireMessagesTokens(finalMessages) < initialTokens,
            recapIncluded = recapIncluded,
        )
    }

    /**
     * Builds the bounded OpenAI wire messages sent to the engine (`[P0-1]`), returning full window
     * metadata so the UI can surface a non-blocking pill when older turns were trimmed to fit.
     */
    fun buildBoundedWireMessages(
        allMessages: List<CompactableMessage>,
        compactedSummary: String,
        compactedUpToSeq: Int,
        rsiDirective: String = "",
        maxContextTokens: Int,
        reserveOutputTokens: Int = DEFAULT_RESERVE_OUTPUT_TOKENS,
    ): WireWindowResult {
        val rawWire = buildUnboundedCompactedWireMessages(
            allMessages = allMessages,
            compactedSummary = compactedSummary,
            compactedUpToSeq = compactedUpToSeq,
            rsiDirective = rsiDirective,
        )
        return enforcePromptWindowOnWireMessages(
            wireMessages = rawWire,
            maxContextTokens = maxContextTokens,
            reserveOutputTokens = reserveOutputTokens,
        )
    }

    /**
     * Builds the exact OpenAI wire messages sent to the engine:
     * - When `compactedSummary` is non-blank and `compactedUpToSeq >= 0`:
     *   `[System(optional rsiDirective + compactedSummary)] + recent messages where seq > compactedUpToSeq`.
     * - Otherwise: `[optional System(rsiDirective)] + all non-redacted messages`.
     * - When `maxContextTokens > 0`: strictly slides/compacts older turns so total prompt tokens
     *   NEVER exceed `maxContextTokens - reserveOutputTokens` (`[P0-1]`).
     */
    fun buildCompactedWireMessages(
        allMessages: List<CompactableMessage>,
        compactedSummary: String,
        compactedUpToSeq: Int,
        rsiDirective: String = "",
        maxContextTokens: Int = 0,
        reserveOutputTokens: Int = DEFAULT_RESERVE_OUTPUT_TOKENS,
    ): List<WireChatMessage> {
        val raw = buildUnboundedCompactedWireMessages(
            allMessages = allMessages,
            compactedSummary = compactedSummary,
            compactedUpToSeq = compactedUpToSeq,
            rsiDirective = rsiDirective,
        )
        if (maxContextTokens <= 0) return raw
        return enforcePromptWindowOnWireMessages(
            wireMessages = raw,
            maxContextTokens = maxContextTokens,
            reserveOutputTokens = reserveOutputTokens,
        ).messages
    }

    private fun buildUnboundedCompactedWireMessages(
        allMessages: List<CompactableMessage>,
        compactedSummary: String,
        compactedUpToSeq: Int,
        rsiDirective: String = "",
    ): List<WireChatMessage> {
        val hasCompaction = compactedSummary.isNotBlank() && compactedUpToSeq >= 0
        val out = mutableListOf<WireChatMessage>()

        if (hasCompaction) {
            val sysText = buildString {
                if (rsiDirective.isNotBlank()) {
                    appendLine(rsiDirective.trim())
                    appendLine()
                }
                appendLine("Compacted conversation memory (earlier turns summarized):")
                append(compactedSummary.trim())
            }
            out += WireChatMessage(role = "system", content = sysText)
        } else if (rsiDirective.isNotBlank()) {
            out += WireChatMessage(role = "system", content = rsiDirective.trim())
        }

        val activeMessages = if (hasCompaction) {
            allMessages.filter { !it.redacted && it.seq > compactedUpToSeq }
        } else {
            allMessages.filter { !it.redacted }
        }
        var idx = 0
        while (idx < activeMessages.size) {
            val m = activeMessages[idx]
            if (m.role == "assistant" && m.content.isBlank() && m.attachments.isEmpty()) {
                // Never emit empty/cancelled mid-<think> assistant placeholders onto the wire
                idx++
                continue
            }
            if (m.role == "user" && idx + 1 < activeMessages.size) {
                val next = activeMessages[idx + 1]
                val nextIsBlankAssistant = next.role == "assistant" &&
                    next.content.isBlank() &&
                    next.attachments.isEmpty()
                if (nextIsBlankAssistant && idx + 2 < activeMessages.size) {
                    // Drop superseded aborted [user, blank-assistant] pair whenever a newer turn follows
                    // so Qwen4 answers the latest user prompt instead of the cancelled earlier prompt!
                    idx += 2
                    continue
                }
            }
            val wireContent = if (m.role == "user" && m.recalledContext.isNotBlank()) {
                "${m.recalledContext.trim()}\n\n${m.content}"
            } else {
                m.content
            }
            out += WireChatMessage(
                role = m.role,
                content = wireContent,
                attachments = m.attachments,
            )
            idx++
        }
        val (cleanOut, _) = stripLeadingOrphanAssistantMessages(out)
        return cleanOut
    }
}
