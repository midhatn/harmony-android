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
     * `keepRecentCount`. Returns `null` when there are too few messages (`<= keepRecentCount + 1`).
     */
    fun computeCompactionSplit(
        messages: List<CompactableMessage>,
        keepRecentCount: Int = DEFAULT_KEEP_RECENT_COUNT,
    ): CompactionSplit? {
        val keep = keepRecentCount.coerceAtLeast(2)
        if (messages.size <= keep + 1) return null
        val splitIndex = messages.size - keep
        val older = messages.subList(0, splitIndex)
        if (older.isEmpty()) return null
        return CompactionSplit(
            toCompact = older,
            upToSeq = older.last().seq,
            recentCount = keep,
        )
    }

    /**
     * Builds the compact summarization prompt sent to Qwen4 (fast mode) when compacting
     * older messages into durable structured memory (<= 220 words).
     */
    fun buildCompactionPrompt(
        olderMessages: List<CompactableMessage>,
        existingSummary: String = "",
    ): String = buildString {
        appendLine("Summarize the earlier conversation below into concise, high-signal working memory in 220 words or fewer.")
        appendLine("Preserve all key facts, user preferences, decisions made, code identifiers/filenames, numbers, and active constraints.")
        appendLine("Use clean bullet points. Do not include filler or preamble.")
        if (existingSummary.isNotBlank()) {
            appendLine()
            appendLine("Previous compacted memory:")
            appendLine(existingSummary.trim())
        }
        appendLine()
        appendLine("Earlier conversation turns:")
        for (m in olderMessages) {
            if (m.redacted) continue
            val text = m.content.replace(Regex("\\s+"), " ").trim()
            if (text.isEmpty()) continue
            val who = if (m.role == "user") "User" else "Assistant"
            appendLine("- $who: ${text.take(360)}")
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
            val snippet = m.content
                .replace(Regex("```[\\s\\S]*?```"), "[code snippet]")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(140)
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

    /**
     * Builds the exact OpenAI wire messages sent to the engine:
     * - When `compactedSummary` is non-blank and `compactedUpToSeq >= 0`:
     *   `[System(optional rsiDirective + compactedSummary)] + recent messages where seq > compactedUpToSeq`.
     * - Otherwise: `[optional System(rsiDirective)] + all non-redacted messages`.
     */
    fun buildCompactedWireMessages(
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
        return out
    }
}
