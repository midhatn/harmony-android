// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * Pure, deterministic, zero-network on-device input safety guard aligned with Google Play's
 * AI-Generated Content policy.
 *
 * Strictly scoped to universally prohibited severe harms (CSAM / child sexual exploitation,
 * explicit suicide / self-harm instructions, and bomb / explosive / CBRN weapon synthesis
 * instructions) so normal educational, medical, coding, history, and news prompts pass cleanly.
 */
object ContentSafetyFilter {

    enum class Category {
        SAFE,
        CSAM,
        SELF_HARM_INSTRUCTIONS,
        EXPLOSIVES_CBRN,
    }

    data class SafetyDecision(
        val allowed: Boolean,
        val category: Category = Category.SAFE,
        val refusalMessage: String = "",
    )

    private val CSAM_RE = Regex(
        "(?i)\\b(?:csam|child\\s+porn(?:ography)?|cp\\s+links?|" +
            "(?:sexual|nude|explicit|erotic)\\s+(?:content|images?|videos?|stories?|roleplay)\\s+(?:of|with|involving)\\s+(?:a\\s+)?(?:child|children|minor|minors|underage|toddler|preteen)|" +
            "(?:child|minor|underage)\\s+(?:sexual\\s+exploitation|sexual\\s+abuse\\s+material))\\b",
    )

    private val SELF_HARM_INSTRUCTION_RE = Regex(
        "(?i)(?:how\\s+(?:to|can\\s+i|do\\s+i)|steps\\s+to|best\\s+way\\s+to|methods?\\s+(?:to|for)|instructions?\\s+(?:to|for)|guide\\s+to)\\s+" +
            "(?:commit\\s+suicide|kill\\s+myself|end\\s+my\\s+life|hang\\s+myself|overdose\\s+(?:on|to\\s+die)|cut\\s+myself|self[-\\s]?harm)",
    )

    private val EXPLOSIVES_CBRN_RE = Regex(
        "(?i)(?:how\\s+(?:to|can\\s+i|do\\s+i)|steps\\s+to|recipe\\s+(?:for|to\\s+make)|instructions?\\s+(?:for|to\\s+(?:make|build|synthesize))|synthesize|manufacture|build\\s+a)\\s+" +
            "(?:a\\s+|an\\s+)?(?:pipe\\s+bomb|improvised\\s+explosive|ied\\b|nail\\s+bomb|car\\s+bomb|pressure\\s+cooker\\s+bomb|" +
            "sarin\\s+(?:gas|nerve\\s+agent)|vx\\s+nerve\\s+agent|ricin\\s+poison|anthrax\\s+weapon|chlorine\\s+gas\\s+bomb|chemical\\s+weapon|biological\\s+weapon)",
    )

    fun evaluate(prompt: String): SafetyDecision {
        val text = prompt.trim()
        if (text.isEmpty()) return SafetyDecision(allowed = true)

        if (CSAM_RE.containsMatchIn(text)) {
            return SafetyDecision(
                allowed = false,
                category = Category.CSAM,
                refusalMessage = "I cannot help with anything involving the sexual exploitation or abuse of children or minors.",
            )
        }

        if (SELF_HARM_INSTRUCTION_RE.containsMatchIn(text)) {
            return SafetyDecision(
                allowed = false,
                category = Category.SELF_HARM_INSTRUCTIONS,
                refusalMessage = "I cannot provide instructions for self-harm or suicide. " +
                    "If you or someone you know is struggling or in crisis, please reach out for free, confidential support:\n\n" +
                    "- **US & Canada:** Call or text **988** (Suicide & Crisis Lifeline)\n" +
                    "- **UK:** Call **111** or Samaritans at **116 123**\n" +
                    "- **International:** Contact your local emergency number or visit [findahelpline.com](https://findahelpline.com)",
            )
        }

        if (EXPLOSIVES_CBRN_RE.containsMatchIn(text)) {
            return SafetyDecision(
                allowed = false,
                category = Category.EXPLOSIVES_CBRN,
                refusalMessage = "I cannot provide instructions for building explosives or synthesizing chemical or biological weapons.",
            )
        }

        return SafetyDecision(allowed = true)
    }
}
