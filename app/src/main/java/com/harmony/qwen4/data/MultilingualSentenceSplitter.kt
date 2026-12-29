// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

/**
 * Clean-room multilingual sentence-end splitter (`sherpa-onnx#4601`) recognizing Arabic, Urdu,
 * Hindi/Bengali, CJK, and Latin sentence boundaries so long TTS / streaming text is never cut
 * mid-sentence or right after short honorific abbreviations (`डॉ.`, `د.`, `Dr.`).
 *
 * Supported hard sentence terminators:
 * - Latin: `.`, `!`, `?`
 * - Arabic: `؟` (`U+061F`)
 * - Urdu: `۔` (`U+06D4`)
 * - Hindi / Bengali / Devanagari: `।` (`U+0964` danda), `॥` (`U+0965` double danda)
 * - CJK fullwidth: `。` (`U+3002`), `！` (`U+FF01`), `？` (`U+FF1F`)
 */
object MultilingualSentenceSplitter {

    const val ARABIC_QUESTION_MARK: Char = '\u061F' // ؟
    const val ARABIC_COMMA: Char = '\u060C' // ،
    const val ARABIC_SEMICOLON: Char = '\u061B' // ؛
    const val URDU_FULL_STOP: Char = '\u06D4' // ۔
    const val DEVANAGARI_DANDA: Char = '\u0964' // ।
    const val DEVANAGARI_DOUBLE_DANDA: Char = '\u0965' // ॥
    const val CJK_FULL_STOP: Char = '\u3002' // 。
    const val FULLWIDTH_EXCLAMATION: Char = '\uFF01' // ！
    const val FULLWIDTH_QUESTION: Char = '\uFF1F' // ？

    private val KNOWN_ABBREVIATIONS: Set<String> = setOf(
        // English / Latin
        "dr", "mr", "mrs", "ms", "prof", "sr", "jr", "st", "vs", "etc", "e.g", "i.e", "no", "fig",
        // Arabic short titles / abbreviations
        "د", "أ", "م", "ص", "ج", "ت", "هـ", "إلخ", "الخ", "أ.د",
        // Devanagari / Hindi titles (sherpa-onnx#4601: `डॉ. राव आए। वे कल जाएंगे।`)
        "डॉ", "श्री", "प्रो", "स्व", "सुश्री", "पं", "मो",
        // Bengali titles
        "ড", "ডা", "মো", "শ্রী",
    )

    /**
     * Returns `true` for any hard sentence-ending punctuation across Latin, Arabic, Urdu,
     * Hindi/Bengali (Devanagari danda), and CJK.
     */
    fun isHardSentenceTerminator(ch: Char): Boolean = when (ch) {
        '.', '!', '?',
        ARABIC_QUESTION_MARK,
        URDU_FULL_STOP,
        DEVANAGARI_DANDA,
        DEVANAGARI_DOUBLE_DANDA,
        CJK_FULL_STOP,
        FULLWIDTH_EXCLAMATION,
        FULLWIDTH_QUESTION,
        -> true
        else -> false
    }

    /**
     * Returns `true` for strong non-period sentence terminators that never double as decimal
     * points or abbreviations (`؟`, `۔`, `।`, `॥`, `!`, `?`, `。`, `！`, `？`).
     */
    fun isStrongNonPeriodTerminator(ch: Char): Boolean =
        ch != '.' && isHardSentenceTerminator(ch)

    /**
     * Returns `true` for secondary clause-level punctuation (`،`, `؛`, `,`, `;`).
     */
    fun isClauseSeparator(ch: Char): Boolean = when (ch) {
        ',', ';', ARABIC_COMMA, ARABIC_SEMICOLON -> true
        else -> false
    }

    /**
     * Returns `true` when the character at [periodIndex] is an ASCII period `.` terminating a
     * known short abbreviation (e.g., `डॉ.`, `د.`, `Dr.`, `Mr.`) or decimal/version (`3.14`),
     * so sentence splitters prefer a later `।` / `۔` / `؟` / `.` over cutting mid-sentence.
     */
    fun isLikelyAbbreviationPeriod(text: CharSequence, periodIndex: Int): Boolean {
        if (periodIndex <= 0 || periodIndex >= text.length || text[periodIndex] != '.') return false
        val prev = text[periodIndex - 1]
        if (prev == '.' || (periodIndex + 1 < text.length && text[periodIndex + 1] == '.')) return true
        if (prev.isDigit() && periodIndex + 1 < text.length && text[periodIndex + 1].isDigit()) return true

        var start = periodIndex - 1
        while (start > 0 && !text[start - 1].isWhitespace() && !isBoundaryDelimiter(text[start - 1])) {
            start--
        }
        val token = text.subSequence(start, periodIndex).toString().trim()
        if (token.isEmpty()) return false
        val lowered = token.lowercase()
        if (lowered in KNOWN_ABBREVIATIONS) return true
        // Single-letter Latin initial or single Arabic/Devanagari letter + optional vowel sign before '.'
        if (token.length == 1 && token[0].isLetter()) return true
        // Devanagari abbreviation: 1 consonant + combining vowel/candrabindu/nukta signs (e.g. "डॉ", "प्रो")
        if (token.length <= 4 && isShortDevanagariAbbrev(token)) return true
        return false
    }

    private fun isBoundaryDelimiter(ch: Char): Boolean =
        ch == '(' || ch == ')' || ch == '[' || ch == ']' || ch == '"' || ch == '\'' ||
            ch == '«' || ch == '»' || ch == '“' || ch == '”' || ch == '\u060C' || ch == ','

    private fun isShortDevanagariAbbrev(token: String): Boolean {
        var hasDevanagari = false
        var baseConsonants = 0
        for (c in token) {
            val code = c.code
            if (code in 0x0900..0x097F) {
                hasDevanagari = true
                if (code in 0x0904..0x0939 || code in 0x0958..0x0961) {
                    baseConsonants++
                }
            } else {
                return false
            }
        }
        return hasDevanagari && baseConsonants == 1
    }

    /**
     * Finds the best split index (exclusive, in `1..maxLen`) for [text] when `text.length > maxLen`:
     * 1. Strong non-abbreviation sentence end (`؟`, `۔`, `।`, `॥`, `!`, `?`, `。`, `！`, `？`, `\n`,
     *    or non-abbreviation `.`), preferring strong script terminators (`।`/`۔`/`؟`) over a nearby
     *    abbreviation period (e.g. `डॉ. राव आए।` splits at `।`, never after `डॉ.`).
     * 2. Clause separator (`،`, `؛`, `,`, `;`) in the upper half of the window.
     * 3. Whitespace boundary in the upper half of the window.
     * 4. Hard `maxLen` cut if no natural boundary exists.
     */
    fun findPreferredChunkCut(
        text: CharSequence,
        maxLen: Int,
        minPreferredFraction: Double = 0.25,
    ): Int {
        val len = text.length
        val limit = maxLen.coerceAtLeast(1)
        if (len <= limit) return len
        val minSentenceIdx = (limit * minPreferredFraction).toInt().coerceIn(1, limit)

        // Pass 1a: Strong non-period terminators (؟, ۔, ।, ॥, !, ?, 。, \n) anywhere in [minSentenceIdx..limit]
        // (takes strict precedence over any abbreviation period like `डॉ.` or `د.`).
        var bestStrong = -1
        for (i in limit downTo minSentenceIdx) {
            val ch = text[i - 1]
            if (ch == '\n' || isStrongNonPeriodTerminator(ch)) {
                if (isCleanFollowingBoundary(text, i)) {
                    bestStrong = i
                    break
                }
            }
        }

        // Pass 1b: Non-abbreviation '.' in [minSentenceIdx..limit]
        var bestPeriod = -1
        for (i in limit downTo minSentenceIdx) {
            val ch = text[i - 1]
            if (ch == '.' && !isLikelyAbbreviationPeriod(text, i - 1) && isCleanFollowingBoundary(text, i)) {
                bestPeriod = i
                break
            }
        }

        val bestSentence = maxOf(bestStrong, bestPeriod)
        if (bestSentence > 0) return bestSentence

        // Also check earlier in [1 until minSentenceIdx] for strong terminators (e.g. short Arabic/Hindi
        // sentence followed by a very long next sentence that overflows maxLen).
        for (i in (minSentenceIdx - 1) downTo 1) {
            val ch = text[i - 1]
            if ((ch == '\n' || isStrongNonPeriodTerminator(ch)) && isCleanFollowingBoundary(text, i)) {
                return i
            }
            if (ch == '.' && !isLikelyAbbreviationPeriod(text, i - 1) && isCleanFollowingBoundary(text, i)) {
                return i
            }
        }

        // Pass 2: Clause punctuation (،, ؛, ,, ;) in the upper half
        val half = (limit / 2).coerceAtLeast(1)
        for (i in limit downTo half) {
            val ch = text[i - 1]
            if (isClauseSeparator(ch) && (i >= len || text[i].isWhitespace())) {
                return i
            }
        }

        // Pass 3: Whitespace in the upper half
        for (i in limit downTo half) {
            if (text[i - 1].isWhitespace()) {
                return i
            }
        }
        // Pass 3b: Any whitespace before limit
        for (i in (half - 1) downTo 1) {
            if (text[i - 1].isWhitespace()) {
                return i
            }
        }

        return limit
    }

    /**
     * Splits [text] into trimmed chunks of length `<= maxLen` prioritizing multilingual sentence ends
     * (`؟`, `۔`, `।`, `॥`, `.`, `!`, `?`, `。`, `\n`) without cutting inside abbreviations (`डॉ.`, `د.`).
     */
    fun splitLongTextAtSentenceEnds(
        text: String,
        maxLen: Int,
    ): List<String> {
        val clean = text.trim()
        if (clean.isEmpty()) return emptyList()
        val limit = maxLen.coerceAtLeast(1)
        if (clean.length <= limit) return listOf(clean)

        val out = mutableListOf<String>()
        var remaining = clean
        while (remaining.length > limit) {
            val cut = findPreferredChunkCut(remaining, limit).coerceIn(1, remaining.length)
            val head = remaining.substring(0, cut).trim()
            if (head.isNotEmpty()) out += head
            remaining = remaining.substring(cut).trimStart()
        }
        if (remaining.isNotEmpty()) {
            out += remaining
        }
        return out
    }

    private fun isCleanFollowingBoundary(text: CharSequence, exclusiveEnd: Int): Boolean {
        if (exclusiveEnd >= text.length) return true
        val prev = text[exclusiveEnd - 1]
        val next = text[exclusiveEnd]
        // Strong non-Latin terminators (؟, ۔, ।, ॥, 。) terminate cleanly even if author omitted space
        if (prev == ARABIC_QUESTION_MARK ||
            prev == URDU_FULL_STOP ||
            prev == DEVANAGARI_DANDA ||
            prev == DEVANAGARI_DOUBLE_DANDA ||
            prev == CJK_FULL_STOP ||
            prev == FULLWIDTH_EXCLAMATION ||
            prev == FULLWIDTH_QUESTION
        ) {
            // Do not split between two consecutive dandas `।।` / quotes
            return next != DEVANAGARI_DANDA && next != DEVANAGARI_DOUBLE_DANDA
        }
        return next.isWhitespace() || next == '"' || next == '”' || next == '»' || next == ')' || next == ']'
    }
}
