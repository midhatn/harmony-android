// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import java.security.MessageDigest

/**
 * Ultra-fast (`< 0.1 ms`), zero-dependency bilingual English + Arabic text normalizer
 * powering Harmony's offline SQLite FTS5 memory retrieval & Jaccard deduplication.
 *
 * Handles standard Arabic orthographic variations that stock SQLite `unicode61` misses:
 *  - Strips Tashkeel (`\u0610..\u061A`, `\u064B..\u065F`, `\u0670`, `\u06D6..\u06ED`,
 *    and Arabic Extended-A vowel signs `\u08E3..\u08F2`) and Tatweel (`ـ`)
 *  - Unifies Alef (`أ`, `إ`, `آ`, `ٱ` -> `ا`), `ى` -> `ي`, `ة` -> `ه`, `ؤ` -> `و`, `ئ` -> `ي`
 *  - Normalizes Eastern/Persian Arabic-Indic digits (`٠..٩`, `۰..۹`) -> ASCII `0..9`
 *  - Emits full normalized tokens + light proclitic-stripped stems (`وال`/`بال`/`كال`/`فال`/`لل`/`ال`
 *    on `len >= 5`) + compact overlapping character trigrams for dialect/morphological recall.
 */
object ArabicTextNormalizer {

    const val TRIGRAM_PREFIX = "grx"
    const val LEGACY_TRIGRAM_PREFIX = "g_"

    private val FTS_RESERVED_LOWER = setOf("and", "or", "not", "near")
    private val ARABIC_PROCLITICS = listOf("وال", "بال", "كال", "فال", "لل", "ال")
    private const val MAX_INDEX_TRIGRAMS = 96
    private const val MAX_QUERY_TERMS = 16

    fun isArabicDiacriticOrTatweel(ch: Char): Boolean {
        val c = ch.code
        return ch == '\u0640' ||
            (c in 0x0610..0x061A) ||
            (c in 0x064B..0x065F) ||
            c == 0x0670 ||
            (c in 0x06D6..0x06ED) ||
            // Arabic Extended-A vowel signs U+08E3..U+08F2 (KFGQPC / Uthmani open tanween & curly marks).
            // Stops strictly before U+08F3 (Quranic annotation mark) and excludes letters U+08A0..U+08B4.
            (c in 0x08E3..0x08F2)
    }

    /**
     * Canonicalizes Arabic + English text into a clean lowercase normalized string in a single
     * allocation-free pass (collapses runs of whitespace inline without regex overhead).
     */
    fun normalize(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        var prevSpace = true
        for (i in 0 until raw.length) {
            val ch = raw[i]
            if (isArabicDiacriticOrTatweel(ch)) continue
            if (ch.isWhitespace()) {
                if (!prevSpace) {
                    sb.append(' ')
                    prevSpace = true
                }
                continue
            }
            val mapped = when (ch) {
                'أ', 'إ', 'آ', 'ٱ' -> 'ا'
                'ى' -> 'ي'
                'ة' -> 'ه'
                'ؤ' -> 'و'
                'ئ' -> 'ي'
                in '٠'..'٩' -> ('0'.code + (ch.code - '٠'.code)).toChar()
                in '۰'..'۹' -> ('0'.code + (ch.code - '۰'.code)).toChar()
                '٫' -> '.'
                '٬' -> ','
                else -> ch.lowercaseChar()
            }
            sb.append(mapped)
            prevSpace = false
        }
        val len = sb.length
        if (len > 0 && sb[len - 1] == ' ') {
            sb.setLength(len - 1)
        }
        return sb.toString()
    }

    /**
     * Strips common Arabic proclitics (`وال`/`بال`/`كال`/`فال`/`لل`/`ال`) on tokens of length `>= 5`
     * when the remaining stem is at least 3 characters long.
     */
    fun stripArabicProclitic(normalizedToken: String): String {
        if (normalizedToken.length < 5) return normalizedToken
        for (prefix in ARABIC_PROCLITICS) {
            if (normalizedToken.startsWith(prefix)) {
                val stem = normalizedToken.substring(prefix.length)
                if (stem.length >= 3) return stem
            }
        }
        return normalizedToken
    }

    /**
     * Scans a normalized string and invokes [onWord] for every strictly alphanumeric token
     * (never emitting underscores `_` so Android SQLite FTS4 `unicode61` never splits a token
     * into an implicit-AND multi-token phrase). For underscore-joined identifiers like `rec_450`,
     * emits BOTH the joined alphanumeric identifier (`rec450`) and its split segments (`rec`, `450`).
     */
    internal fun forEachNormalizedWord(norm: String, onWord: (String) -> Unit) {
        val len = norm.length
        var i = 0
        while (i < len) {
            while (i < len && !norm[i].isLetterOrDigit() && norm[i] != '_') i++
            if (i >= len) break
            val runStart = i
            var hasUnderscore = false
            var alnumCount = 0
            while (i < len && (norm[i].isLetterOrDigit() || norm[i] == '_')) {
                if (norm[i] == '_') hasUnderscore = true else alnumCount++
                i++
            }
            if (alnumCount < 2) continue
            if (!hasUnderscore) {
                val tok = norm.substring(runStart, i)
                onWord(tok)
                val stem = stripArabicProclitic(tok)
                if (stem != tok) onWord(stem)
            } else {
                // Emit underscore-free joined identifier (e.g. "rec_450" -> "rec450") for high-IDF exact match
                val joined = StringBuilder(alnumCount)
                var segStart = -1
                var segCount = 0
                for (j in runStart until i) {
                    val c = norm[j]
                    if (c == '_') {
                        if (segStart >= 0 && j - segStart >= 2) {
                            segCount++
                        }
                        segStart = -1
                    } else {
                        joined.append(c)
                        if (segStart < 0) segStart = j
                    }
                }
                if (segStart >= 0 && i - segStart >= 2) segCount++

                val joinedStr = joined.toString()
                if (joinedStr.length >= 2) {
                    onWord(joinedStr)
                    val joinedStem = stripArabicProclitic(joinedStr)
                    if (joinedStem != joinedStr) onWord(joinedStem)
                }
                // Also emit each individual alphanumeric segment of length >= 2
                var s = -1
                for (j in runStart..i) {
                    val isAlnum = j < i && norm[j] != '_'
                    if (isAlnum) {
                        if (s < 0) s = j
                    } else if (s >= 0) {
                        if (j - s >= 2) {
                            val seg = norm.substring(s, j)
                            if (seg != joinedStr) {
                                onWord(seg)
                                val segStem = stripArabicProclitic(seg)
                                if (segStem != seg) onWord(segStem)
                            }
                        }
                        s = -1
                    }
                }
            }
        }
    }

    /**
     * Emits deduplicated strictly alphanumeric normalized tokens (zero `_` characters!)
     * including BOTH full tokens, underscore-free joined identifiers, AND proclitic-stripped stems.
     */
    fun tokenize(raw: String): List<String> {
        val norm = normalize(raw)
        if (norm.isEmpty()) return emptyList()
        return tokenizeNormalized(norm)
    }

    internal fun tokenizeNormalized(norm: String): List<String> {
        if (norm.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        forEachNormalizedWord(norm) { tok -> seen += tok }
        return seen.toList()
    }

    /**
     * Extracts overlapping 3-character strictly alphanumeric grams from normalized word tokens (`len >= 3`).
     */
    fun charTrigrams(raw: String, maxGrams: Int = MAX_INDEX_TRIGRAMS): Set<String> {
        val norm = normalize(raw)
        if (norm.isEmpty() || maxGrams <= 0) return emptySet()
        return charTrigramsFromTokens(tokenizeNormalized(norm), maxGrams)
    }

    private fun charTrigramsFromTokens(tokens: List<String>, maxGrams: Int): Set<String> {
        if (tokens.isEmpty() || maxGrams <= 0) return emptySet()
        val grams = LinkedHashSet<String>()
        for (word in tokens) {
            if (word.length < 3) continue
            for (i in 0..(word.length - 3)) {
                grams += word.substring(i, i + 3)
                if (grams.size >= maxGrams) return grams
            }
        }
        return grams
    }

    /**
     * Builds the space-separated `normalized_text` payload indexed by SQLite FTS4/FTS5
     * (full normalized alphanumeric tokens + proclitic-stripped stems + compact `grx<trigram>` markers
     * with ZERO underscores so Android SQLite `unicode61` never splits trigram terms).
     */
    fun buildIndexDocument(raw: String): String {
        val norm = normalize(raw)
        if (norm.isEmpty()) return ""
        val tokens = tokenizeNormalized(norm)
        val grams = charTrigramsFromTokens(tokens, maxGrams = MAX_INDEX_TRIGRAMS)
        if (tokens.isEmpty() && grams.isEmpty()) return norm
        val estChars = tokens.sumOf { it.length + 1 } + grams.size * (TRIGRAM_PREFIX.length + 4)
        val sb = StringBuilder(estChars)
        for (t in tokens) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(t)
        }
        for (g in grams) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(TRIGRAM_PREFIX).append(g)
        }
        return sb.toString()
    }

    /**
     * Sanitizes user input into a safe `OR`-joined SQLite FTS5/FTS4 match expression.
     * Every emitted term is strictly alphanumeric (+ optional `*` prefix) with ZERO underscores,
     * eliminating Android SQLite FTS4 `unicode61` implicit-AND query failures.
     */
    fun buildFtsOrQuery(raw: String, includeTrigrams: Boolean = true): String {
        val norm = normalize(raw)
        if (norm.isEmpty()) return ""
        val tokens = tokenizeNormalized(norm)
        val terms = LinkedHashSet<String>()
        for (tok in tokens) {
            if (tok in FTS_RESERVED_LOWER) continue
            terms += "$tok*"
            if (terms.size >= MAX_QUERY_TERMS) break
        }
        if (includeTrigrams && terms.size < MAX_QUERY_TERMS) {
            for (g in charTrigramsFromTokens(tokens, maxGrams = 12)) {
                terms += "$TRIGRAM_PREFIX$g"
                if (terms.size >= MAX_QUERY_TERMS) break
            }
        }
        return terms.joinToString(" OR ")
    }

    /**
     * Computes bilingual token+trigram Jaccard similarity in `[0.0, 1.0]` for deduplication
     * and secondary FTS re-ranking.
     */
    fun jaccardSimilarity(a: String, b: String): Double {
        val normA = normalize(a)
        val normB = normalize(b)
        val tokListA = tokenizeNormalized(normA)
        val tokListB = tokenizeNormalized(normB)
        val tokA = tokListA.toSet()
        val tokB = tokListB.toSet()
        if (tokA.isEmpty() && tokB.isEmpty()) {
            return if (normA == normB) 1.0 else 0.0
        }
        if (tokA.isEmpty() || tokB.isEmpty()) return 0.0

        val tokInter = tokA.count { it in tokB }.toDouble()
        val tokUnion = (tokA.size + tokB.size - tokInter).coerceAtLeast(1.0)
        val tokJ = tokInter / tokUnion

        val gA = charTrigramsFromTokens(tokListA, maxGrams = 64)
        val gB = charTrigramsFromTokens(tokListB, maxGrams = 64)
        if (gA.isEmpty() || gB.isEmpty()) return tokJ
        val gInter = gA.count { it in gB }.toDouble()
        val gUnion = (gA.size + gB.size - gInter).coerceAtLeast(1.0)
        val gJ = gInter / gUnion

        return (0.65 * tokJ + 0.35 * gJ).coerceIn(0.0, 1.0)
    }

    /**
     * Deterministic SHA-256 content hash over `(category, normalized_text)` for exact dedup.
     */
    fun contentHash(category: MemoryCategory, rawContent: String): String {
        val key = "${category.wire}|${normalize(rawContent)}"
        val bytes = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}
