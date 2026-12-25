// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import com.harmony.qwen4.arabic.ArabicProsodyEngine

/**
 * Pure JVM-testable incremental clause splitter for sub-1.5s Full-Duplex Speech-to-Speech streaming.
 *
 * Extracts complete spoken clauses from streaming `Qwen4` token deltas on English and Arabic
 * punctuation boundaries (`.`, `!`, `?`, `،`, `؛`, `؟`, `\n`, plus `,` / `;` once buffered text
 * exceeds [softClauseMinChars]):
 * - Strips `<think>...</think>` reasoning blocks completely so internal thought tokens are never spoken.
 * - Strips fenced code blocks and Markdown formatting (`**`, `__`, `#`, links, inline ticks).
 * - **Strictly preserves Arabic *Tashkeel* diacritics (`U+064B..U+065F`, `U+0670`)** and bilingual
 *   EN/AR code-switching so `Audar-TTS-V1-Flash` & `SILMA TTS v1` pronounce vocalized Arabic cleanly.
 * - **Audar-TTS-V1-Flash Co-Optimization:** Enforces a soft clause length cap (`<= 220` chars) and
 *   sanitizes inline expression tags — preserving the 8 valid single-token tags (`[laughs]`,
 *   `[curious]`, `[excited]`, `[sighs]`, `[exhales]`, `[mischievously]`, `[whispers]`, `[sarcastic]`),
 *   collapsing stacked/multiple tags to at most 1 per clause, and stripping unknown/multi-word `[...]`
 *   brackets so fragile stacked tags never corrupt prosody.
 */
class ClauseStreamSplitter(
    private val softClauseMinChars: Int = 28,
    private val hardClauseMaxChars: Int = DEFAULT_MAX_CLAUSE_CHARS,
) {
    private val buf = StringBuilder()
    private var insideThinkBlock: Boolean = false
    private var insideCodeFence: Boolean = false

    fun reset() {
        buf.clear()
        insideThinkBlock = false
        insideCodeFence = false
    }

    fun pushDelta(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buf.append(delta)
        val clauses = mutableListOf<String>()
        stripClosedReasoningAndCodeBlocks(clauses)
        if (insideThinkBlock || insideCodeFence) return clauses

        while (true) {
            val splitAt = findNextBoundary(buf)
            if (splitAt <= 0) break
            val raw = buf.substring(0, splitAt)
            buf.delete(0, splitAt)
            emitCleanedChunks(raw, clauses)
        }
        return clauses
    }

    fun flush(): List<String> {
        val clauses = mutableListOf<String>()
        stripClosedReasoningAndCodeBlocks(clauses)
        // Never leak unclosed <think> reasoning or unclosed fenced code tails into TTS!
        if (insideThinkBlock || insideCodeFence) {
            buf.clear()
            insideThinkBlock = false
            insideCodeFence = false
            return clauses
        }
        if (buf.isEmpty()) return clauses
        val remaining = buf.toString()
        buf.clear()
        emitCleanedChunks(remaining, clauses)
        return clauses
    }

    private fun emitCleanedChunks(raw: String, out: MutableList<String>) {
        val cleaned = cleanClausePreservingTashkeel(raw)
        if (cleaned.isEmpty()) return
        if (cleaned.length <= hardClauseMaxChars) {
            out += cleaned
            return
        }
        var remaining = cleaned
        while (remaining.length > hardClauseMaxChars) {
            var cut = remaining.lastIndexOf(' ', startIndex = hardClauseMaxChars)
            if (cut < hardClauseMaxChars / 2) {
                cut = hardClauseMaxChars
            }
            val head = sanitizeExpressionTags(remaining.substring(0, cut).trim())
            if (hasSpokenText(head)) {
                out += head
            }
            remaining = remaining.substring(cut).trim()
        }
        val tail = sanitizeExpressionTags(remaining)
        if (hasSpokenText(tail)) {
            out += tail
        }
    }

    private fun stripClosedReasoningAndCodeBlocks(outClauses: MutableList<String>) {
        while (true) {
            val cur = buf.toString()
            if (insideThinkBlock) {
                val closeIdx = cur.indexOf("</think>", ignoreCase = true)
                if (closeIdx >= 0) {
                    buf.delete(0, closeIdx + "</think>".length)
                    insideThinkBlock = false
                    continue
                }
                // Wait for closing </think> tag without leaking reasoning text into TTS
                if (buf.length > 16) {
                    buf.delete(0, buf.length - 16)
                }
                return
            }
            if (insideCodeFence) {
                val closeFence = cur.indexOf("```")
                if (closeFence >= 0) {
                    buf.delete(0, closeFence + 3)
                    insideCodeFence = false
                    continue
                }
                if (buf.length > 8) {
                    buf.delete(0, buf.length - 8)
                }
                return
            }
            val openThink = cur.indexOf("<think>", ignoreCase = true)
            val openFence = cur.indexOf("```")
            if (openThink >= 0 && (openFence < 0 || openThink < openFence)) {
                val closeThink = cur.indexOf("</think>", startIndex = openThink + 7, ignoreCase = true)
                if (closeThink >= 0) {
                    buf.delete(openThink, closeThink + "</think>".length)
                    continue
                } else {
                    // Emit any spoken prefix strictly before <think>, then retain only the tail
                    // after <think> so split "</think>" tags still match on the next delta.
                    val before = cur.substring(0, openThink)
                    if (before.isNotBlank()) {
                        emitCleanedChunks(before, outClauses)
                    }
                    val afterOpen = cur.substring(openThink + "<think>".length)
                    buf.clear()
                    buf.append(if (afterOpen.length > 16) afterOpen.takeLast(16) else afterOpen)
                    insideThinkBlock = true
                    return
                }
            }
            if (openFence >= 0) {
                val closeFence = cur.indexOf("```", startIndex = openFence + 3)
                if (closeFence >= 0) {
                    buf.delete(openFence, closeFence + 3)
                    continue
                } else {
                    // Emit any spoken prefix strictly before ```, then retain only the post-fence tail.
                    val before = cur.substring(0, openFence)
                    if (before.isNotBlank()) {
                        emitCleanedChunks(before, outClauses)
                    }
                    val afterOpen = cur.substring(openFence + 3)
                    buf.clear()
                    buf.append(if (afterOpen.length > 8) afterOpen.takeLast(8) else afterOpen)
                    insideCodeFence = true
                    return
                }
            }
            return
        }
    }

    private fun findNextBoundary(sb: StringBuilder): Int {
        val len = sb.length
        // Avoid splitting inside an incomplete "<think" or "``" prefix at tail
        val safeScanEnd = computeSafeScanEnd(sb)
        for (i in 0 until safeScanEnd) {
            val ch = sb[i]
            if (ch == '\n') {
                return i + 1
            }
            // Hard English & Arabic clause terminators: '.', '!', '?', '؟', '؛', '،'
            val isSentenceEnd = ch == '.' || ch == '!' || ch == '?' || ch == '\u061F'
            val isArabicClauseEnd = ch == '\u060C' || ch == '\u061B'
            if (isSentenceEnd) {
                // Avoid splitting decimal numbers like "3.14" or "v3.0"
                val prevIsDigit = i > 0 && sb[i - 1].isDigit()
                val nextIsDigit = i + 1 < len && sb[i + 1].isDigit()
                if (ch == '.' && prevIsDigit && nextIsDigit) continue
                if (i + 1 < len && (sb[i + 1].isWhitespace() || sb[i + 1] == '"' || sb[i + 1] == '”' || sb[i + 1] == '»')) {
                    return i + 1
                }
            }
            if (isArabicClauseEnd && i + 1 >= softClauseMinChars / 2) {
                if (i + 1 < len && sb[i + 1].isWhitespace()) {
                    return i + 1
                }
            }
            if ((ch == ',' || ch == ';') && i + 1 >= softClauseMinChars && i + 1 < len && sb[i + 1].isWhitespace()) {
                return i + 1
            }
        }
        if (safeScanEnd >= hardClauseMaxChars) {
            for (i in (safeScanEnd - 1) downTo (hardClauseMaxChars / 2)) {
                if (sb[i].isWhitespace()) return i + 1
            }
            return safeScanEnd
        }
        return -1
    }

    private fun computeSafeScanEnd(sb: StringBuilder): Int {
        val len = sb.length
        if (len == 0) return 0
        // Hold back trailing partial `<think>`, ```` ``` ````, or `[expr` tag prefix tokens
        val tail = sb.substring(maxOf(0, len - 18))
        val lt = tail.lastIndexOf('<')
        if (lt >= 0) {
            val suffix = tail.substring(lt).lowercase()
            if ("<think>".startsWith(suffix)) {
                return maxOf(0, len - (tail.length - lt))
            }
        }
        val bt = tail.lastIndexOf('`')
        if (bt >= 0 && tail.substring(bt).all { it == '`' } && tail.length - bt < 3) {
            return maxOf(0, len - (tail.length - bt))
        }
        val lb = tail.lastIndexOf('[')
        if (lb >= 0) {
            val suffix = tail.substring(lb)
            if (!suffix.contains(']') && suffix.length <= 16 && suffix.drop(1).all { it.isLetter() }) {
                return maxOf(0, len - suffix.length)
            }
        }
        return len
    }

    companion object {
        const val DEFAULT_MAX_CLAUSE_CHARS: Int = 220

        /** Exact 8 single-token expression tags supported by `Audar-TTS-V1-Flash` (`217660..217667`). */
        val VALID_AUDAR_EXPRESSION_TAGS: Set<String> = setOf(
            "[laughs]",
            "[curious]",
            "[excited]",
            "[sighs]",
            "[exhales]",
            "[mischievously]",
            "[whispers]",
            "[sarcastic]",
        )

        private val MD_LINK_RE = Regex("""\[([^\]]+)]\([^)]+\)""")
        private val MD_HEADING_BULLET_RE = Regex("""(?m)^\s*(?:#{1,6}\s+|[-*•+]\s+|\d+\.\s+)""")
        private val MD_INLINE_STYLE_RE = Regex("""(\*\*|__|~~|`)""")
        private val BRACKET_TAG_RE = Regex("""\[[^\[\]]+]""")
        private val MULTI_SPACE_RE = Regex("""\s+""")

        /**
         * Keeps at most ONE valid single-token `Audar-TTS-V1-Flash` expression tag per clause
         * (normalized lowercase) and strips stacked/duplicate or malformed/unknown `[...]` tags
         * so fragile multi-word or stacked tags never corrupt prosody.
         */
        fun sanitizeExpressionTags(text: String): String {
            if (!text.contains('[')) return text.trim()
            var keptOne = false
            val replaced = BRACKET_TAG_RE.replace(text) { m ->
                val norm = m.value.trim().lowercase()
                if (norm in VALID_AUDAR_EXPRESSION_TAGS && !keptOne) {
                    keptOne = true
                    norm
                } else {
                    " "
                }
            }
            return MULTI_SPACE_RE.replace(replaced, " ").trim()
        }

        private fun hasSpokenText(text: String): Boolean {
            if (text.isBlank()) return false
            val withoutTags = BRACKET_TAG_RE.replace(text, " ")
            return withoutTags.any { it.isLetterOrDigit() || it in '\u0600'..'\u06FF' }
        }

        /**
         * Strips Markdown syntax while **strictly preserving Arabic *Tashkeel* diacritics**
         * (`U+064B..U+065F`, `U+0670`), mixed English/Arabic characters, and at most one valid
         * single-token Audar expression tag per clause.
         */
        fun cleanClausePreservingTashkeel(raw: String): String {
            if (raw.isBlank()) return ""
            // Preserve rhythmic hemistich pause (صدر، عجز.) for classical Arabic poetry lines before collapsing spaces
            val poetryMatch = ArabicProsodyEngine.parseUnfencedCoupletLine(raw)
            if (poetryMatch != null && poetryMatch.strength == ArabicProsodyEngine.SeparatorStrength.STRONG_SINGLE_LINE) {
                val cleanSadr = MULTI_SPACE_RE.replace(MD_INLINE_STYLE_RE.replace(poetryMatch.couplet.sadr, ""), " ")
                    .trim()
                    .trimEnd('\u060C', ',')
                val cleanAjuz = MULTI_SPACE_RE.replace(MD_INLINE_STYLE_RE.replace(poetryMatch.couplet.ajuz, ""), " ").trim()
                if (cleanSadr.isNotEmpty() && cleanAjuz.isNotEmpty()) {
                    val tailEnd = cleanAjuz.lastOrNull()
                    val ended = if (tailEnd == '.' || tailEnd == '!' || tailEnd == '?' || tailEnd == '\u061F') cleanAjuz else "$cleanAjuz."
                    return "$cleanSadr\u060C $ended"
                }
            }
            var out = MD_LINK_RE.replace(raw, "$1")
            out = MD_HEADING_BULLET_RE.replace(out, "")
            out = MD_INLINE_STYLE_RE.replace(out, "")
            // Remove stray single asterisks used for italics without touching Tashkeel or punctuation
            out = out.replace('*', ' ')
            out = sanitizeExpressionTags(out)
            out = MULTI_SPACE_RE.replace(out, " ").trim()
            return if (hasSpokenText(out)) out else ""
        }
    }
}
