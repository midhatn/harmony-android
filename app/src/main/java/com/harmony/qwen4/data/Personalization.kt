// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * Pure, unit-testable personalization, slash-command, and zero-cost follow-up helpers
 * powering Claude-style Response Styles, ChatGPT Custom Instructions, Harmony Live Voice,
 * and Antigravity-inspired composer `/` actions.
 */
enum class ResponseStyle(
    val label: String,
    val subtitle: String,
    val systemDirective: String,
) {
    NATURAL(
        label = "Natural",
        subtitle = "Balanced, everyday tone",
        systemDirective = "",
    ),
    CONCISE(
        label = "Concise",
        subtitle = "Short, direct answers",
        systemDirective = "Keep answers concise, direct, and easy to scan.",
    ),
    DETAILED(
        label = "Detailed",
        subtitle = "Thorough explanations",
        systemDirective = "Provide thorough, well-structured explanations with helpful examples.",
    ),
    TEACHER(
        label = "Teacher",
        subtitle = "Step-by-step plain language",
        systemDirective = "Explain step by step in clear, encouraging plain language.",
    ),
    CODER(
        label = "Coder",
        subtitle = "Clean production code",
        systemDirective = "Prioritize clean, idiomatic, production-ready code with concise technical notes.",
    );

    companion object {
        fun fromName(raw: String): ResponseStyle =
            entries.firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: NATURAL
    }
}

enum class SlashCommand(
    val command: String,
    val title: String,
    val subtitle: String,
) {
    LIVE("/live", "Live Voice", "Start hands-free offline voice chat"),
    HIFZ("/hifz", "Quran Hifz", "Live offline Quran recitation & memorization verifier"),
    SNAP("/snap", "Snap & Ask", "Take a full-res photo and ask Qwen4"),
    SEARCH("/search", "Web Search", "Search the live web with citations"),
    RESEARCH("/research", "Deep Research", "Multi-step research report with sources"),
    TEAM("/team", "Agent Team", "Offline Planner → Builder → Critic review"),
    COMPACT("/compact", "Compact Memory", "Summarize earlier turns in place"),
    WEBSITE("/website", "Build a Webpage", "Create & live-preview an interactive HTML page"),
    TRANSLATE("/translate", "Translate", "Translate text or a photo clearly"),
    NEW("/new", "New Chat", "Start a fresh conversation");

    companion object {
        fun matching(rawInput: String): List<SlashCommand> {
            val trimmed = rawInput.trimStart()
            if (!trimmed.startsWith("/") || trimmed.contains(' ') || trimmed.contains('\n')) {
                return emptyList()
            }
            val needle = trimmed.lowercase()
            return entries.filter { it.command.startsWith(needle) }
        }
    }
}

object Personalization {

    const val VOICE_MODE_DIRECTIVE =
        "Respond in 1 to 3 concise, natural spoken sentences with no markdown tables, bullet lists, URLs, or code fences. " +
            "Spell out dates, numbers, and acronyms naturally for speech, and optionally use at most one expression tag " +
            "([laughs], [curious], [excited], [whispers], or [sighs]) sparingly when fitting."

    /**
     * Composes all active system directives in deterministic order.
     * Returns `""` when every setting is default (zero prompt token overhead!).
     */
    fun composeSystemDirective(
        style: ResponseStyle = ResponseStyle.NATURAL,
        customInstructions: String = "",
        memorySnapshot: String = "",
        rsiDirective: String = "",
        compactedSummary: String = "",
        voiceMode: Boolean = false,
    ): String {
        val parts = ArrayList<String>(6)
        if (voiceMode) {
            parts += VOICE_MODE_DIRECTIVE
        }
        if (style.systemDirective.isNotBlank()) {
            parts += style.systemDirective.trim()
        }
        val cleanCustom = customInstructions.trim()
        if (cleanCustom.isNotEmpty()) {
            parts += "User instructions:\n$cleanCustom"
        }
        val cleanMemory = memorySnapshot.trim()
        if (cleanMemory.isNotEmpty()) {
            parts += cleanMemory
        }
        val cleanRsi = rsiDirective.trim()
        if (cleanRsi.isNotEmpty()) {
            parts += cleanRsi
        }
        val cleanCompacted = compactedSummary.trim()
        if (cleanCompacted.isNotEmpty()) {
            parts += "Compacted conversation memory (earlier turns summarized):\n$cleanCompacted"
        }
        return parts.joinToString("\n\n")
    }
}

object FollowUpSuggester {

    /**
     * Zero-LLM-cost deterministic follow-up pills shown strictly beneath the latest completed
     * assistant turn (max 2–3 concise pills).
     */
    fun suggest(
        assistantContent: String,
        previousUserHadMedia: Boolean = false,
        hasWebArtifact: Boolean = false,
    ): List<String> {
        val trimmed = assistantContent.trim()
        if (trimmed.isEmpty()) return emptyList()
        return when {
            previousUserHadMedia -> listOf("Translate any text", "Tell me more")
            hasWebArtifact -> listOf("Improve the design", "Add dark mode")
            trimmed.contains("```") -> listOf("Explain this code", "Add error handling")
            trimmed.length >= 600 -> listOf("Make it shorter", "Explain simpler")
            else -> emptyList()
        }
    }
}
