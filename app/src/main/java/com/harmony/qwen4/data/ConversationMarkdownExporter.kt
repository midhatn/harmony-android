// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import java.util.Locale

/**
 * Portable Markdown export input decoupled from Compose UI state for pure JVM testability.
 */
data class ExportableChatTurn(
    val role: String, // "user" or "assistant"
    val content: String,
    val reasoning: String = "",
    val timestampLabel: String = "",
    val redacted: Boolean = false,
    val flagCategory: String = "",
)

enum class MarkdownShareDeliveryMode {
    /** Fits safely within Android's `180 KB` Binder `Intent.EXTRA_TEXT` ceiling. */
    INLINE_INTENT_TEXT,

    /** Exceeds `180 KB` Binder limit — automatically share via `.md` file / clipboard fallback! */
    FILE_OR_CLIPBOARD_FALLBACK,
}

data class ConversationMarkdownExport(
    val title: String,
    val markdown: String,
    val utf8ByteLength: Int,
    val deliveryMode: MarkdownShareDeliveryMode,
    val suggestedFilename: String,
)

/**
 * 1-tap Markdown conversation exporter:
 * - Wraps both structured `reasoning` fields and inline `<think>...</think>` blocks inside
 *   GitHub-Flavored collapsible `<details><summary>Reasoning</summary>...</details>`.
 * - Respects Android's `180 KB` Binder `Intent.EXTRA_TEXT` ceiling by switching automatically to
 *   [MarkdownShareDeliveryMode.FILE_OR_CLIPBOARD_FALLBACK] when the export exceeds `180 KB`.
 */
object ConversationMarkdownExporter {

    const val MAX_BINDER_INTENT_BYTES: Int = 180 * 1024 // 180 KiB safe Binder limit
    private val THINK_BLOCK_RE = Regex("""(?is)<think>(.*?)</think>""")
    private val CODE_FENCE_OR_THINK_RE = Regex("""(?is)(```[\s\S]*?```|<think>(.*?)</think>)""")
    private val CLOSE_DETAILS_RE = Regex("""(?i)</details>""")

    fun exportConversation(
        title: String,
        turns: List<ExportableChatTurn>,
        maxBinderBytes: Int = MAX_BINDER_INTENT_BYTES,
    ): ConversationMarkdownExport {
        val cleanTitle = title.trim().ifEmpty { "Harmony Conversation" }
        val md = buildString {
            append("# ")
            appendLine(cleanTitle)
            appendLine()
            for (turn in turns) {
                val roleHeading = when (turn.role.trim().lowercase(Locale.ROOT)) {
                    "user" -> "User"
                    "assistant" -> "Assistant"
                    "system" -> "System"
                    else -> turn.role.trim().ifEmpty { "Message" }
                }
                append("## ")
                append(roleHeading)
                if (turn.timestampLabel.isNotBlank()) {
                    append(" (")
                    append(turn.timestampLabel.trim())
                    append(')')
                }
                appendLine()
                appendLine()

                // Never leak flagged & locally redacted replies or reasoning into exported Markdown (#135)
                if (turn.redacted) {
                    val cat = turn.flagCategory.trim()
                    if (cat.isNotEmpty()) {
                        appendLine("_[Output flagged & hidden locally: $cat]_")
                    } else {
                        appendLine("_[Redacted locally]_")
                    }
                    appendLine()
                    continue
                }

                val inlineThinks = mutableListOf<String>()
                // Preserve fenced code blocks untouched so code examples containing `<think>` are never stripped (#132)
                val cleanedContent = CODE_FENCE_OR_THINK_RE.replace(turn.content) { m ->
                    val raw = m.value
                    if (raw.startsWith("```")) {
                        raw
                    } else {
                        val thought = m.groupValues[2].trim()
                        if (thought.isNotEmpty()) inlineThinks += thought
                        ""
                    }
                }.trim()

                val allReasoning = buildList {
                    if (turn.reasoning.isNotBlank()) add(turn.reasoning.trim())
                    addAll(inlineThinks)
                }.joinToString("\n\n").let { r ->
                    CLOSE_DETAILS_RE.replace(r, "&lt;/details&gt;")
                }

                if (allReasoning.isNotEmpty()) {
                    appendLine("<details>")
                    appendLine("<summary>Reasoning</summary>")
                    appendLine()
                    appendLine(allReasoning)
                    appendLine()
                    appendLine("</details>")
                    appendLine()
                }

                if (cleanedContent.isNotEmpty()) {
                    appendLine(cleanedContent)
                    appendLine()
                }
            }
        }.trimEnd() + "\n"

        val utf8Len = md.toByteArray(Charsets.UTF_8).size
        val mode = if (utf8Len <= maxBinderBytes) {
            MarkdownShareDeliveryMode.INLINE_INTENT_TEXT
        } else {
            MarkdownShareDeliveryMode.FILE_OR_CLIPBOARD_FALLBACK
        }
        val slug = cleanTitle
            .lowercase(Locale.ROOT)
            .replace(Regex("""[^a-z0-9\u0600-\u06FF]+"""), "-")
            .trim('-')
            .take(40)
            .ifEmpty { "harmony-chat" }

        return ConversationMarkdownExport(
            title = cleanTitle,
            markdown = md,
            utf8ByteLength = utf8Len,
            deliveryMode = mode,
            suggestedFilename = "$slug.md",
        )
    }
}
