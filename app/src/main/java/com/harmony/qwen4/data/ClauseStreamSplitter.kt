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
    private val firstClauseMinChars: Int = DEFAULT_FIRST_CLAUSE_MIN_CHARS,
    private val firstClauseMaxChars: Int = DEFAULT_FIRST_CLAUSE_MAX_CHARS,
) {
    private val buf = StringBuilder()
    private var insideThinkBlock: Boolean = false
    private var insideCodeFence: Boolean = false
    private var insidePoetryFence: Boolean = false
    private var quranQuoteDepth: Int = 0
    private var quranQuoteOpenChar: Char = '\uFD3F'
    private var quranQuoteCloseChar: Char = '\uFD3E'
    private var sawStandardOrnateOpen: Boolean = false
    private var activeQuranTagClose: String? = null
    private var awaitingQuranOpenTagEnd: Boolean = false
    private var emittedClauseCount: Int = 0

    fun reset() {
        buf.clear()
        insideThinkBlock = false
        insideCodeFence = false
        insidePoetryFence = false
        quranQuoteDepth = 0
        quranQuoteOpenChar = '\uFD3F'
        quranQuoteCloseChar = '\uFD3E'
        sawStandardOrnateOpen = false
        activeQuranTagClose = null
        awaitingQuranOpenTagEnd = false
        emittedClauseCount = 0
    }

    fun pushDelta(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        buf.append(delta)
        val clauses = mutableListOf<String>()
        while (true) {
            stripClosedReasoningAndCodeBlocks(clauses)
            if (insideThinkBlock || insideCodeFence || quranQuoteDepth > 0 || activeQuranTagClose != null || awaitingQuranOpenTagEnd) return clauses

            if (insidePoetryFence) {
                val closeIdx = buf.indexOf("```")
                val nlIdx = buf.indexOf("\n")
                if (nlIdx >= 0 && (closeIdx < 0 || nlIdx < closeIdx)) {
                    val rawLine = buf.substring(0, nlIdx + 1)
                    buf.delete(0, nlIdx + 1)
                    val formatted = OfflineTtsController.formatFencedPoetryLineForSpeech(rawLine)
                    if (formatted.isNotBlank() && hasSpokenText(formatted)) {
                        clauses += formatted
                        emittedClauseCount++
                    }
                    continue
                }
                if (closeIdx >= 0) {
                    val beforeClose = buf.substring(0, closeIdx)
                    buf.delete(0, closeIdx + 3)
                    val formatted = OfflineTtsController.formatFencedPoetryLineForSpeech(beforeClose)
                    if (formatted.isNotBlank() && hasSpokenText(formatted)) {
                        clauses += formatted
                        emittedClauseCount++
                    }
                    insidePoetryFence = false
                    continue
                }
                return clauses
            }

            // If an opening ``` fence sits in buf without a newline yet, wait for header line
            val pendingFence = buf.indexOf("```")
            if (pendingFence >= 0) {
                val prefixSplit = findNextBoundary(buf, maxEnd = pendingFence)
                if (prefixSplit > 0) {
                    val raw = buf.substring(0, prefixSplit)
                    buf.delete(0, prefixSplit)
                    emitCleanedChunks(raw, clauses)
                    continue
                }
                return clauses
            }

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
        // Never leak unclosed <think> reasoning, unclosed fenced code tails, or unclosed Sacred Quran quotes into TTS!
        if (insideThinkBlock || insideCodeFence || quranQuoteDepth > 0 || activeQuranTagClose != null || awaitingQuranOpenTagEnd) {
            buf.clear()
            insideThinkBlock = false
            insideCodeFence = false
            insidePoetryFence = false
            quranQuoteDepth = 0
            quranQuoteOpenChar = '\uFD3F'
            quranQuoteCloseChar = '\uFD3E'
            sawStandardOrnateOpen = false
            activeQuranTagClose = null
            awaitingQuranOpenTagEnd = false
            return clauses
        }
        sawStandardOrnateOpen = false
        if (insidePoetryFence) {
            insidePoetryFence = false
            val remaining = buf.toString()
            buf.clear()
            for (line in remaining.lines()) {
                val formatted = OfflineTtsController.formatFencedPoetryLineForSpeech(line)
                if (formatted.isNotBlank() && hasSpokenText(formatted)) {
                    clauses += formatted
                    emittedClauseCount++
                }
            }
            return clauses
        }
        if (buf.isEmpty()) return clauses
        val openFenceIdx = buf.indexOf("```")
        if (openFenceIdx >= 0) {
            val before = buf.substring(0, openFenceIdx)
            buf.clear()
            if (before.isNotBlank()) {
                emitCleanedChunks(before, clauses)
            }
            return clauses
        }
        val remaining = buf.toString()
        buf.clear()
        emitCleanedChunks(remaining, clauses)
        return clauses
    }

    private fun emitCleanedChunks(raw: String, out: MutableList<String>) {
        // Fast-path skip when no Arabic script, ornate Quran quote, or <quran tag is present so
        // English streaming voice deltas stay < 0.1 ms without triggering OfflineTtsController init.
        val needsQuranFilter = hasArabicScript(raw) ||
            raw.indexOf('\uFD3E') >= 0 ||
            raw.indexOf('\uFD3F') >= 0 ||
            raw.contains("<quran", ignoreCase = true)
        val quranSafe = if (needsQuranFilter) {
            OfflineTtsController.filterSacredQuranForSpeech(raw)
        } else {
            raw
        }
        if (quranSafe.isBlank()) return
        val cleaned = cleanClausePreservingTashkeel(quranSafe)
        if (cleaned.isEmpty()) return
        if (cleaned.length <= hardClauseMaxChars) {
            out += cleaned
            emittedClauseCount++
            return
        }
        var remaining = cleaned
        while (remaining.length > hardClauseMaxChars) {
            val cut = MultilingualSentenceSplitter.findPreferredChunkCut(remaining, hardClauseMaxChars)
                .coerceIn(1, remaining.length)
            val head = sanitizeExpressionTags(remaining.substring(0, cut).trim())
            if (hasSpokenText(head)) {
                out += head
                emittedClauseCount++
            }
            remaining = remaining.substring(cut).trim()
        }
        val tail = sanitizeExpressionTags(remaining)
        if (hasSpokenText(tail)) {
            out += tail
            emittedClauseCount++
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
            if (insidePoetryFence) {
                return
            }
            if (activeQuranTagClose != null) {
                val closeTag = activeQuranTagClose!!
                val closeIdx = cur.indexOf(closeTag, ignoreCase = true)
                if (closeIdx >= 0) {
                    buf.delete(0, closeIdx + closeTag.length)
                    activeQuranTagClose = null
                    continue
                }
                val keepTail = (closeTag.length - 1).coerceAtLeast(1)
                if (buf.length > keepTail) {
                    buf.delete(0, buf.length - keepTail)
                }
                return
            }
            if (quranQuoteDepth > 0) {
                var i = 0
                while (i < buf.length && quranQuoteDepth > 0) {
                    when (buf[i]) {
                        quranQuoteOpenChar -> quranQuoteDepth++
                        quranQuoteCloseChar -> quranQuoteDepth = (quranQuoteDepth - 1).coerceAtLeast(0)
                    }
                    i++
                }
                if (i > 0) {
                    buf.delete(0, i)
                }
                if (quranQuoteDepth > 0) return
                continue
            }
            val firstLt = cur.indexOf('<')
            val openThink = if (firstLt >= 0) cur.indexOf("<think>", startIndex = firstLt, ignoreCase = true) else -1
            val openFence = cur.indexOf("```")
            // Canonical Unicode ornate Quran quotes use U+FD3F (`﴿`) open -> U+FD3E (`﴾`) close,
            // with reversed-pair fallback (`﴾...﴿`, U+FD3E -> U+FD3F) matching QuranQuoteGuard.
            val openStandardOrnate = cur.indexOf('\uFD3F')
            val openReversedOrnate = cur.indexOf('\uFD3E')
            val openOrnate = when {
                openStandardOrnate >= 0 && (openReversedOrnate < 0 || openStandardOrnate <= openReversedOrnate) -> openStandardOrnate
                openReversedOrnate >= 0 -> openReversedOrnate
                else -> -1
            }
            val openQuranVerify = if (firstLt >= 0) cur.indexOf("<quran_verification", startIndex = firstLt, ignoreCase = true) else -1
            val openQuranTajweed = if (firstLt >= 0) cur.indexOf("<quran_tajweed_analysis", startIndex = firstLt, ignoreCase = true) else -1
            var earliestQuran = openOrnate
            if (openQuranVerify >= 0 && (earliestQuran < 0 || openQuranVerify < earliestQuran)) {
                earliestQuran = openQuranVerify
            }
            if (openQuranTajweed >= 0 && (earliestQuran < 0 || openQuranTajweed < earliestQuran)) {
                earliestQuran = openQuranTajweed
            }
            if (earliestQuran >= 0 &&
                (openThink < 0 || earliestQuran < openThink) &&
                (openFence < 0 || earliestQuran < openFence)
            ) {
                val before = cur.substring(0, earliestQuran)
                if (before.isNotBlank()) {
                    emitCleanedChunks(before, outClauses)
                }
                if (earliestQuran == openOrnate) {
                    val isStandard = cur[openOrnate] == '\uFD3F'
                    buf.delete(0, openOrnate + 1)
                    if (isStandard) {
                        sawStandardOrnateOpen = true
                        quranQuoteOpenChar = '\uFD3F'
                        quranQuoteCloseChar = '\uFD3E'
                        quranQuoteDepth = 1
                    } else if (sawStandardOrnateOpen) {
                        // Stray / double-closing ﴾ (U+FD3E) after a canonical ﴿...﴾ quote in the
                        // same turn: drop the stray delimiter instead of muting subsequent commentary.
                        quranQuoteDepth = 0
                    } else {
                        quranQuoteOpenChar = '\uFD3E'
                        quranQuoteCloseChar = '\uFD3F'
                        quranQuoteDepth = 1
                    }
                    continue
                } else {
                    val closeTag = if (earliestQuran == openQuranVerify) "</quran_verification>" else "</quran_tajweed_analysis>"
                    val openEnd = cur.indexOf('>', startIndex = earliestQuran)
                    if (openEnd < 0) {
                        if (earliestQuran > 0) buf.delete(0, earliestQuran)
                        awaitingQuranOpenTagEnd = true
                        return
                    }
                    buf.delete(0, openEnd + 1)
                    awaitingQuranOpenTagEnd = false
                    activeQuranTagClose = closeTag
                    continue
                }
            }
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
                val newlineAfterFence = cur.indexOf('\n', startIndex = openFence + 3)
                if (newlineAfterFence >= 0) {
                    val lang = cur.substring(openFence + 3, newlineAfterFence).trim()
                    if (ArabicProsodyEngine.isPoetryFenceLanguage(lang)) {
                        val before = cur.substring(0, openFence)
                        if (before.isNotBlank()) {
                            emitCleanedChunks(before, outClauses)
                        }
                        buf.delete(0, newlineAfterFence + 1)
                        insidePoetryFence = true
                        return
                    }
                    val closeFence = cur.indexOf("```", startIndex = newlineAfterFence + 1)
                    if (closeFence >= 0) {
                        buf.delete(openFence, closeFence + 3)
                        continue
                    } else {
                        val before = cur.substring(0, openFence)
                        if (before.isNotBlank()) {
                            emitCleanedChunks(before, outClauses)
                        }
                        val afterOpen = cur.substring(newlineAfterFence + 1)
                        buf.clear()
                        buf.append(if (afterOpen.length > 8) afterOpen.takeLast(8) else afterOpen)
                        insideCodeFence = true
                        return
                    }
                } else {
                    val closeFence = cur.indexOf("```", startIndex = openFence + 3)
                    if (closeFence >= 0) {
                        buf.delete(openFence, closeFence + 3)
                        continue
                    }
                    // Wait for newline after opening fence header so ```poetry vs ```kotlin is resolved cleanly
                    return
                }
            }
            return
        }
    }

    private fun findNextBoundary(sb: StringBuilder, maxEnd: Int = sb.length): Int {
        val len = minOf(sb.length, maxEnd)
        // Avoid splitting inside an incomplete "<think" or "``" prefix at tail
        val safeScanEnd = minOf(computeSafeScanEnd(sb), len)
        val isFirstClause = emittedClauseCount == 0
        val effectiveFirstMin = minOf(firstClauseMinChars.coerceAtLeast(1), softClauseMinChars.coerceAtLeast(1))
        val effectiveFirstMax = firstClauseMaxChars.coerceAtLeast(effectiveFirstMin)
        for (i in 0 until safeScanEnd) {
            val ch = sb[i]
            if (ch == '\n') {
                return i + 1
            }
            // Hard Latin, Arabic (`؟`), Urdu (`۔`), Hindi/Bengali (`।`/`॥`), and CJK sentence terminators
            val isSentenceEnd = MultilingualSentenceSplitter.isHardSentenceTerminator(ch)
            val isArabicClauseEnd = ch == '\u060C' || ch == '\u061B'
            if (isSentenceEnd) {
                // Avoid splitting decimal numbers ("3.14"), ellipsis ("..."), or short abbreviations ("डॉ.", "د.", "Dr.")
                if (ch == '.' && MultilingualSentenceSplitter.isLikelyAbbreviationPeriod(sb, i)) continue
                // Avoid splitting between consecutive Devanagari double dandas (`।।`)
                if ((ch == MultilingualSentenceSplitter.DEVANAGARI_DANDA ||
                        ch == MultilingualSentenceSplitter.DEVANAGARI_DOUBLE_DANDA) &&
                    i + 1 < len &&
                    (sb[i + 1] == MultilingualSentenceSplitter.DEVANAGARI_DANDA ||
                        sb[i + 1] == MultilingualSentenceSplitter.DEVANAGARI_DOUBLE_DANDA)
                ) continue
                // Never split mid-bayt before a 3+ space classical hemistich gap (`صدر؟   عجز`)
                if (i + 3 < len && sb[i + 1] == ' ' && sb[i + 2] == ' ' && sb[i + 3] == ' ') continue
                val isNonLatinScriptEnd = ch == MultilingualSentenceSplitter.ARABIC_QUESTION_MARK ||
                    ch == MultilingualSentenceSplitter.URDU_FULL_STOP ||
                    ch == MultilingualSentenceSplitter.DEVANAGARI_DANDA ||
                    ch == MultilingualSentenceSplitter.DEVANAGARI_DOUBLE_DANDA ||
                    ch == MultilingualSentenceSplitter.CJK_FULL_STOP ||
                    ch == MultilingualSentenceSplitter.FULLWIDTH_EXCLAMATION ||
                    ch == MultilingualSentenceSplitter.FULLWIDTH_QUESTION
                if (i + 1 < len && (
                        sb[i + 1].isWhitespace() ||
                            sb[i + 1] == '"' ||
                            sb[i + 1] == '”' ||
                            sb[i + 1] == '»' ||
                            (isNonLatinScriptEnd && sb[i + 1] != '\u061F' && sb[i + 1] != '!' && sb[i + 1] != '?')
                        )
                ) {
                    return i + 1
                }
            }
            // [P1-1] Fast first-clause TTFA (clause #0 only): emit early at comma/semicolon/colon/
            // Arabic `،`/`؛` pause within <= 60 chars to cut perceived voice TTFA in half while
            // keeping all later clauses natural at full softClauseMinChars cadence.
            val isFirstClausePause = ch == ',' || ch == ';' || ch == ':' || isArabicClauseEnd
            if (isFirstClause && isFirstClausePause &&
                i + 1 in effectiveFirstMin..effectiveFirstMax &&
                i + 1 < len && sb[i + 1].isWhitespace()
            ) {
                val isHemistichGap = i + 3 < len && sb[i + 1] == ' ' && sb[i + 2] == ' ' && sb[i + 3] == ' '
                if (!isHemistichGap) {
                    val candidateCleaned = cleanClausePreservingTashkeel(sb.substring(0, i + 1))
                    if (candidateCleaned.isNotEmpty() && candidateCleaned.length <= effectiveFirstMax) {
                        return i + 1
                    }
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
        // Hold back trailing partial `<think>`, `<quran_verification`, `<quran_tajweed_analysis`,
        // ```` ``` ````, or `[expr` tag prefix tokens
        val tail = sb.substring(maxOf(0, len - 26))
        val lt = tail.lastIndexOf('<')
        if (lt >= 0) {
            val suffix = tail.substring(lt).lowercase()
            if ("<think>".startsWith(suffix) ||
                "<quran_verification".startsWith(suffix) ||
                "<quran_tajweed_analysis".startsWith(suffix)
            ) {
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
        const val DEFAULT_FIRST_CLAUSE_MIN_CHARS: Int = 5
        const val DEFAULT_FIRST_CLAUSE_MAX_CHARS: Int = 60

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
         * Pre-initializes regex tables and [MultilingualSentenceSplitter] during session setup so
         * the very first streaming `onAssistantTokenDelta` stays sub-millisecond on Main thread.
         */
        internal fun warmUp() {
            MultilingualSentenceSplitter.isHardSentenceTerminator('.')
            cleanClausePreservingTashkeel("ok.")
        }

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

        private fun hasArabicScript(text: String): Boolean {
            for (i in 0 until text.length) {
                val c = text[i].code
                if (c in 0x0600..0x06FF) return true
            }
            return false
        }

        /**
         * Strips Markdown syntax while **strictly preserving Arabic *Tashkeel* diacritics**
         * (`U+064B..U+065F`, `U+0670`), mixed English/Arabic characters, and at most one valid
         * single-token Audar expression tag per clause.
         */
        fun cleanClausePreservingTashkeel(raw: String): String {
            if (raw.isBlank()) return ""
            // Preserve rhythmic hemistich pause (صدر، عجز.) for classical Arabic poetry lines before collapsing spaces.
            // Fast-path skip when no Arabic script is present so English voice deltas stay < 0.1 ms with zero class-init overhead.
            val poetryMatch = if (hasArabicScript(raw)) ArabicProsodyEngine.parseUnfencedCoupletLine(raw) else null
            if (poetryMatch != null && (
                    poetryMatch.strength == ArabicProsodyEngine.SeparatorStrength.STRONG_SINGLE_LINE ||
                        poetryMatch.strength == ArabicProsodyEngine.SeparatorStrength.STRONG_MULTI_LINE
                    )
            ) {
                val cleanSadr = MULTI_SPACE_RE.replace(MD_INLINE_STYLE_RE.replace(poetryMatch.couplet.sadr, ""), " ")
                    .trim()
                    .trimEnd('\u060C', ',')
                val cleanAjuz = MULTI_SPACE_RE.replace(MD_INLINE_STYLE_RE.replace(poetryMatch.couplet.ajuz, ""), " ").trim()
                if (cleanSadr.isNotEmpty() && cleanAjuz.isNotEmpty()) {
                    val tailEnd = cleanAjuz.lastOrNull()
                    val ended = if (tailEnd != null && MultilingualSentenceSplitter.isHardSentenceTerminator(tailEnd)) cleanAjuz else "$cleanAjuz."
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
