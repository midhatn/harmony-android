// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import java.security.MessageDigest

/**
 * Ultra-fast (`< 0.1 ms`), zero-dependency bilingual English + Arabic text normalizer
 * powering Harmony's offline SQLite FTS5 memory retrieval & Jaccard deduplication.
 *
 * Handles standard Arabic orthographic variations that stock SQLite `unicode61` misses:
 *  - Strips Tashkeel (`\u0610..\u061A`, `\u064B..\u065F`, `\u0670`, `\u06D6..\u06ED`) and Tatweel (`ـ`)
 *  - Unifies Alef (`أ`, `إ`, `آ`, `ٱ` -> `ا`), `ى` -> `ي`, `ة` -> `ه`, `ؤ` -> `و`, `ئ` -> `ي`
 *  - Normalizes Eastern/Persian Arabic-Indic digits (`٠..٩`, `۰..۹`) -> ASCII `0..9`
 *  - Emits full normalized tokens + light proclitic-stripped stems (`وال`/`بال`/`كال`/`فال`/`لل`/`ال`
 *    on `len >= 5`) + compact overlapping character trigrams for dialect/morphological recall.
 */
object ArabicTextNormalizer {

    private val WORD_RE = Regex("[\\p{L}\\p{N}_]+")
    private val MULTI_SPACE_RE = Regex("\\s+")
    private val FTS_RESERVED = setOf("AND", "OR", "NOT", "NEAR")
    private val ARABIC_PROCLITICS = listOf("وال", "بال", "كال", "فال", "لل", "ال")
    private const val MAX_INDEX_TRIGRAMS = 96
    private const val MAX_QUERY_TERMS = 16

    fun isArabicDiacriticOrTatweel(ch: Char): Boolean {
        val c = ch.code
        return ch == '\u0640' ||
            (c in 0x0610..0x061A) ||
            (c in 0x064B..0x065F) ||
            c == 0x0670 ||
            (c in 0x06D6..0x06ED)
    }

    /**
     * Canonicalizes Arabic + English text into a clean lowercase normalized string.
     */
    fun normalize(raw: String): String {
        if (raw.isEmpty()) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (isArabicDiacriticOrTatweel(ch)) continue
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
        }
        return MULTI_SPACE_RE.replace(sb.toString(), " ").trim()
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
     * Emits deduplicated normalized tokens including BOTH full token AND proclitic-stripped stem.
     */
    fun tokenize(raw: String): List<String> {
        val norm = normalize(raw)
        if (norm.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>()
        for (m in WORD_RE.findAll(norm)) {
            val tok = m.value
            if (tok.length < 2) continue
            seen += tok
            val stem = stripArabicProclitic(tok)
            if (stem != tok) {
                seen += stem
            }
        }
        return seen.toList()
    }

    /**
     * Extracts overlapping 3-character grams from normalized word tokens (`len >= 3`).
     */
    fun charTrigrams(raw: String, maxGrams: Int = MAX_INDEX_TRIGRAMS): Set<String> {
        val norm = normalize(raw)
        if (norm.isEmpty()) return emptySet()
        val grams = LinkedHashSet<String>()
        for (m in WORD_RE.findAll(norm)) {
            val tok = m.value
            val stem = stripArabicProclitic(tok)
            val targets = if (stem != tok) listOf(tok, stem) else listOf(tok)
            for (word in targets) {
                if (word.length < 3) continue
                for (i in 0..(word.length - 3)) {
                    grams += word.substring(i, i + 3)
                    if (grams.size >= maxGrams) return grams
                }
            }
        }
        return grams
    }

    /**
     * Builds the space-separated `normalized_text` payload indexed by SQLite `memories_fts`
     * (full normalized tokens + proclitic-stripped stems + compact `g_<trigram>` markers).
     */
    fun buildIndexDocument(raw: String): String {
        val tokens = tokenize(raw)
        val grams = charTrigrams(raw, maxGrams = MAX_INDEX_TRIGRAMS)
        if (tokens.isEmpty() && grams.isEmpty()) return normalize(raw)
        val parts = ArrayList<String>(tokens.size + grams.size)
        parts.addAll(tokens)
        for (g in grams) {
            parts += "g_$g"
        }
        return parts.joinToString(" ")
    }

    /**
     * Sanitizes user input into a safe `OR`-joined SQLite FTS5/FTS4 match expression.
     * Immune to punctuation, quotes, boolean operator injection, and empty queries.
     */
    fun buildFtsOrQuery(raw: String, includeTrigrams: Boolean = true): String {
        val terms = LinkedHashSet<String>()
        for (tok in tokenize(raw)) {
            if (tok.uppercase() in FTS_RESERVED) continue
            terms += "$tok*"
            if (terms.size >= MAX_QUERY_TERMS) break
        }
        if (includeTrigrams && terms.size < MAX_QUERY_TERMS) {
            for (g in charTrigrams(raw, maxGrams = 12)) {
                terms += "g_$g"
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
        val tokA = tokenize(a).toSet()
        val tokB = tokenize(b).toSet()
        if (tokA.isEmpty() && tokB.isEmpty()) {
            val normA = normalize(a)
            val normB = normalize(b)
            return if (normA == normB) 1.0 else 0.0
        }
        if (tokA.isEmpty() || tokB.isEmpty()) return 0.0

        val tokInter = tokA.count { it in tokB }.toDouble()
        val tokUnion = (tokA.size + tokB.size - tokInter).coerceAtLeast(1.0)
        val tokJ = tokInter / tokUnion

        val gA = charTrigrams(a, maxGrams = 64)
        val gB = charTrigrams(b, maxGrams = 64)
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
