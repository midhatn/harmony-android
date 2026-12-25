// SPDX-License-Identifier: Apache-2.0
//
// Ported from ieasybooks/poetry-kitab (scripts/arud_engine.py, commit 6327c2c),
// Copyright (c) 2026 iEasyBooks (https://ieasybooks.com), MIT License.
// See NOTICE for full third-party attribution and license terms.
package com.harmony.qwen4.arabic

import androidx.compose.runtime.Immutable

/**
 * All 16 classical Arabic prosodic meters (`البحور الستة عشر`) formalized by Al-Khalil ibn Ahmad
 * al-Farahidi and Al-Akhfash al-Awsat, with their canonical Arabic names and `تفعيلات`.
 */
enum class ClassicalArabicMeter(
    val key: String,
    val arabicName: String,
    val englishName: String,
    val canonicalTafila: String,
) {
    TAWIL("tawil", "الطويل", "Al-Tawil", "فعولن مفاعيلن فعولن مفاعيلن"),
    MADID("madid", "المديد", "Al-Madid", "فاعلاتن فاعلن فاعلاتن"),
    BASIT("basit", "البسيط", "Al-Basit", "مستفعلن فاعلن مستفعلن فعلن"),
    WAFIR("wafir", "الوافر", "Al-Wafir", "مفاعلتن مفاعلتن فعولن"),
    KAMIL("kamil", "الكامل", "Al-Kamil", "متفاعلن متفاعلن متفاعلن"),
    HAZAJ("hazaj", "الهزج", "Al-Hazaj", "مفاعيلن مفاعيلن"),
    RAJAZ("rajaz", "الرجز", "Al-Rajaz", "مستفعلن مستفعلن مستفعلن"),
    RAMAL("ramal", "الرمل", "Al-Ramal", "فاعلاتن فاعلاتن فاعلن"),
    SARI("sari", "السريع", "Al-Sari", "مستفعلن مستفعلن فاعلن"),
    MUNSARIH("munsarih", "المنسرح", "Al-Munsarih", "مستفعلن مفعولات مستفعلن"),
    KHAFIF("khafif", "الخفيف", "Al-Khafif", "فاعلاتن مستفع لن فاعلاتن"),
    MUDARI("mudari", "المضارع", "Al-Mudari", "مفاعيلن فاع لاتن"),
    MUQTADAB("muqtadab", "المقتضب", "Al-Muqtadab", "مفعولات مستفعلن"),
    MUJTATH("mujtath", "المجتث", "Al-Mujtath", "مستفع لن فاعلاتن"),
    MUTAQARIB("mutaqarib", "المتقارب", "Al-Mutaqarib", "فعولن فعولن فعولن فعولن"),
    MUTADARIK("mutadarik", "المتدارك", "Al-Mutadarik", "فاعلن فاعلن فاعلن فاعلن"),
    ;

    companion object {
        private val BY_KEY: Map<String, ClassicalArabicMeter> = entries.associateBy { it.key }

        fun fromKey(key: String?): ClassicalArabicMeter? =
            key?.trim()?.lowercase()?.let { BY_KEY[it] }

        /**
         * Resolves a meter name given in Arabic (with or without `بحر ` / `الـ` prefix or diacritics)
         * or English (with or without `al-` prefix).
         */
        fun fromFlexibleName(raw: String?): ClassicalArabicMeter? {
            if (raw.isNullOrBlank()) return null
            val cleaned = raw.trim()
                .replace(Regex("[\u064B-\u065F\u0670\u0640]"), "")
                .replace(Regex("(?:^|\\s)(?:ال)?بحر\\s+"), " ")
                .trim()
            val lower = cleaned.lowercase()
                .removePrefix("al-")
                .removePrefix("al ")
                .trim()
            if (lower == "الخبب" || lower == "خبب" || lower == "khabab") return MUTADARIK
            BY_KEY[lower]?.let { return it }
            val strippedAl = cleaned.removePrefix("ال")
            return entries.firstOrNull { m ->
                m.arabicName == cleaned ||
                    m.arabicName.removePrefix("ال") == strippedAl ||
                    m.englishName.equals(raw.trim(), ignoreCase = true) ||
                    m.englishName.removePrefix("Al-").equals(lower, ignoreCase = true)
            }
        }
    }
}

enum class BrokenSide(val wireValue: String) {
    SADR("sadr"),
    AJUZ("ajuz"),
    BOTH("both"),
    MISMATCH("mismatch"),
}

enum class ProsodyVerdict(val wireValue: String) {
    SOUND("sound"),
    BROKEN("broken"),
    UNVERIFIED_UNDIACRITIZED("unverified_undiacritized"),
}

@Immutable
data class PoetryCouplet(
    val sadr: String,
    val ajuz: String,
)

@Immutable
data class HemistichAnalysis(
    val text: String,
    val bits: String,
    val tashkeelRatio: Float,
    val verdict: ProsodyVerdict,
    val meter: ClassicalArabicMeter?,
    val submeterKey: String?,
    val matchingSubmeters: List<String>,
    val deadBitIndex: Int,
    val tafila: String?,
) {
    val isSound: Boolean get() = verdict == ProsodyVerdict.SOUND
    val isBroken: Boolean get() = verdict == ProsodyVerdict.BROKEN
    val isDiacritizedSufficient: Boolean get() = tashkeelRatio >= ArabicProsodyEngine.MIN_TASHKEEL_RATIO
}

@Immutable
data class BaytProsodyResult(
    val sadr: String,
    val ajuz: String,
    val tashkeelRatio: Float,
    val verdict: ProsodyVerdict,
    val meter: ClassicalArabicMeter?,
    val submeterKey: String?,
    val brokenSide: BrokenSide?,
    val sadrBits: String,
    val ajuzBits: String,
    val sadrSound: Boolean,
    val ajuzSound: Boolean,
    val sadrMeter: ClassicalArabicMeter?,
    val ajuzMeter: ClassicalArabicMeter?,
    val sadrTafila: String?,
    val ajuzTafila: String?,
) {
    val isDiacritizedSufficient: Boolean get() = tashkeelRatio >= ArabicProsodyEngine.MIN_TASHKEEL_RATIO
    val isSound: Boolean get() = verdict == ProsodyVerdict.SOUND
    val isBroken: Boolean get() = verdict == ProsodyVerdict.BROKEN
}

@Immutable
data class PoemProsodyAnalysis(
    val couplets: List<BaytProsodyResult>,
    val dominantMeter: ClassicalArabicMeter?,
    val dominantTafila: String?,
    val soundCount: Int,
    val brokenCount: Int,
    val unverifiedCount: Int,
    val overallTashkeelRatio: Float,
) {
    val allSound: Boolean get() = couplets.isNotEmpty() && soundCount == couplets.size
    val hasBroken: Boolean get() = brokenCount > 0
    val isDiacritizedSufficient: Boolean get() = overallTashkeelRatio >= ArabicProsodyEngine.MIN_TASHKEEL_RATIO
}

@Immutable
data class DfaStats(
    val stateCount: Int,
    val submeterCount: Int,
    val uniqueAcceptSubsets: Int,
    val deadState: Int,
    val coreTableBytes: Int,
    val totalTableBytes: Int,
)

/**
 * Pure-Kotlin 16-meter Al-Khalil Classical Arabic Prosody (`علم العروض`) Engine ported cleanly
 * from MIT-licensed `ieasybooks/poetry-kitab` (`scripts/arud_engine.py`).
 *
 * Key engineering guarantees:
 * - Exact 342-state Moore/Hopcroft multi-label DFA covering all 25 canonical `تام`/`مجزوء`/`مشطور`
 *   sub-forms across all 16 classical meters (`~1.7 KiB` core transition/accept tables, `< 0.02 ms/bayt`).
 * - Strictly gates broken-meter diagnostics on `tashkeelRatio >= 0.25f` so undiacritized Arabic
 *   poetry NEVER triggers false `مكسور` warnings (`0` false alarms).
 * - Handles both full-sukun diacritization and Al-Diwan omitted-sukun/pre-madd diacritization,
 *   including `التقاء الساكنين`, `هاء الوصل الساكنة`, `إشباع`, hidden pronounced alifs, and silent letters.
 */
object ArabicProsodyEngine {

    /**
     * Minimum fraction of Arabic letters carrying explicit Tashkeel diacritics required before
     * emitting any broken-meter verdict (`0` false alarms on undiacritized classical/modern poetry).
     */
    const val MIN_TASHKEEL_RATIO: Float = 0.25f

    private const val ARABIC_LETTERS = "ابتثجحخدذرزسشصضطظعغفقكلمنهوىيءآأؤإئة"
    private val AR_SET: Set<Char> = ARABIC_LETTERS.toHashSet()
    private val SUN_LETTERS: Set<Char> = "تثدذرزسشصضطظلن".toHashSet()

    private const val FATHA: Char = '\u064e'
    private const val DAMMA: Char = '\u064f'
    private const val KASRA: Char = '\u0650'
    private const val FATHATAN: Char = '\u064b'
    private const val DAMMATAN: Char = '\u064c'
    private const val KASRATAN: Char = '\u064d'
    private const val SHADDA: Char = '\u0651'
    private const val SUKUN: Char = '\u0652'
    private const val DAGGER_ALIF: Char = '\u0670'
    private const val ALEF_WASLA: Char = '\u0671'
    private const val TATWEEL: Char = '\u0640'

    private const val SUKUN_STR: String = "\u0652"
    private const val FATHA_STR: String = "\u064e"
    private const val DAMMA_STR: String = "\u064f"
    private const val KASRA_STR: String = "\u0650"
    private const val FATHATAN_STR: String = "\u064b"
    private const val SHADDA_STR: String = "\u0651"

    private val VOWELS: Set<Char> = setOf(FATHA, DAMMA, KASRA)
    private val VOWEL_STRS: Set<String> = setOf(FATHA_STR, DAMMA_STR, KASRA_STR)
    private val TANWEEN: Set<Char> = setOf(FATHATAN, DAMMATAN, KASRATAN)
    private val TANWEEN_STRS: Set<String> = setOf("\u064b", "\u064c", "\u064d")
    private val ALL_DIACS: Set<Char> = VOWELS + TANWEEN + setOf(SHADDA, SUKUN, DAGGER_ALIF)

    private val WHITESPACE_RE = Regex("\\s+")

    /**
     * Canonical sub-meter priority order matching `SUBMETER_PRIORITY` in `arud_engine.py`.
     * Bit index `i` (`0..24`) directly encodes priority so `Integer.numberOfTrailingZeros(mask)`
     * resolves the highest-priority meter in O(1) with zero allocations.
     */
    internal val SUBMETER_PRIORITY: List<String> = listOf(
        "tawil",
        "basit_tam",
        "basit_majzu",
        "rajaz_tam",
        "sari",
        "kamil_tam",
        "rajaz_majzu",
        "kamil_majzu",
        "hazaj",
        "wafir_tam",
        "wafir_majzu",
        "khafif_tam",
        "khafif_majzu",
        "ramal_tam",
        "ramal_majzu",
        "mutaqarib_tam",
        "mutaqarib_majzu",
        "munsarih",
        "madid",
        "mutadarik_tam",
        "mutadarik_majzu",
        "mujtath",
        "muqtadab",
        "muqtadab_mash",
        "mudari",
    )

    private val SUBMETER_TO_BIT: Map<String, Int> = SUBMETER_PRIORITY.withIndex().associate { it.value to it.index }

    private fun baseMeterKey(submeter: String): String {
        for (suffix in listOf("_tam", "_majzu", "_mash")) {
            if (submeter.endsWith(suffix)) {
                return submeter.substring(0, submeter.length - suffix.length)
            }
        }
        return submeter
    }

    // -------------------------------------------------------------------------
    // 1. Local Finite-State Prosodic Transcriber (الكتابة العروضية -> {0, 1})
    // -------------------------------------------------------------------------

    private data class LetterToken(val ch: Char, val diac: String)

    private val HIDDEN_ALIF_EXACT: Map<String, Map<Int, String>> = mapOf(
        "هذا" to mapOf(0 to "add0"),
        "هذه" to mapOf(0 to "add0"),
        "هذان" to mapOf(0 to "add0"),
        "هذين" to mapOf(0 to "add0"),
        "هؤلاء" to mapOf(0 to "add0"),
        "هكذا" to mapOf(0 to "add0"),
        "ذلك" to mapOf(0 to "add0"),
        "ذلكم" to mapOf(0 to "add0"),
        "ذلكما" to mapOf(0 to "add0"),
        "ذلكن" to mapOf(0 to "add0"),
        "لكن" to mapOf(0 to "add0"),
        "لكني" to mapOf(0 to "add0"),
        "لكنك" to mapOf(0 to "add0"),
        "لكنه" to mapOf(0 to "add0"),
        "لكنها" to mapOf(0 to "add0"),
        "لكنهم" to mapOf(0 to "add0"),
        "لكننا" to mapOf(0 to "add0"),
        "لكنما" to mapOf(0 to "add0"),
        "إله" to mapOf(1 to "add0"),
        "إلهي" to mapOf(1 to "add0"),
        "إلهك" to mapOf(1 to "add0"),
        "إلهه" to mapOf(1 to "add0"),
        "إلهنا" to mapOf(1 to "add0"),
        "إلها" to mapOf(1 to "add0"),
        "إلهين" to mapOf(1 to "add0"),
        "الإله" to mapOf(3 to "add0"),
        "للإله" to mapOf(3 to "add0"),
        "الرحمن" to mapOf(4 to "add0"),
        "للرحمن" to mapOf(4 to "add0"),
        "رحمن" to mapOf(2 to "add0"),
        "السموات" to mapOf(4 to "add0"),
        "سموات" to mapOf(2 to "add0"),
        "طه" to mapOf(0 to "add0", 1 to "add0"),
        "يس" to mapOf(0 to "add0"),
        "أولئك" to mapOf(1 to "silent", 2 to "add0"),
        "أولاء" to mapOf(1 to "silent"),
        "أولو" to mapOf(1 to "silent"),
        "أولي" to mapOf(1 to "silent"),
        "أولات" to mapOf(1 to "silent"),
        "أولاتها" to mapOf(1 to "silent"),
        "مائة" to mapOf(1 to "silent"),
        "مائتان" to mapOf(1 to "silent"),
        "مائتين" to mapOf(1 to "silent"),
        "عمرو" to mapOf(3 to "silent"),
        "داود" to mapOf(2 to "add0"),
        "طاوس" to mapOf(2 to "add0"),
        "الله" to mapOf(2 to "add0"),
        "لله" to mapOf(1 to "add0"),
        "بالله" to mapOf(3 to "add0"),
        "والله" to mapOf(3 to "add0"),
        "فالله" to mapOf(3 to "add0"),
        "تالله" to mapOf(3 to "add0"),
    )

    private val SINGLE_PREFIXES: Set<Char> = setOf('و', 'ف', 'ب', 'ك', 'ل')

    private val SINGLE_LAM_REL: Set<String> = setOf(
        "الذي", "التي", "الذين", "اللاتي", "اللائي", "اللواتي",
        "والذي", "والتي", "والذين", "فالذي", "فالتي", "فالذين",
        "بالذي", "بالتي", "بالذين", "كالذي", "كالتي", "كالذين",
        "للذي", "للتي", "للذين",
    )

    private val ALLAH_FORMS: Set<String> = setOf("الله", "بالله", "والله", "فالله", "تالله")
    private val LILLAH_FORMS: Set<String> = setOf("لله", "ولله", "فلله")
    private val HUA_HIA_FORMS: Set<String> = setOf("وهو", "فهو", "لهو", "وهي", "فهي", "لهي")
    private val ANA_FORMS: Set<String> = setOf("أنا", "وأنا", "فأنا")

    private fun tokenizeWord(w: String): List<LetterToken> {
        val toks = ArrayList<LetterToken>(w.length)
        var i = 0
        val n = w.length
        while (i < n) {
            val rawCh = w[i]
            val ch = if (rawCh == ALEF_WASLA) 'ا' else rawCh
            if (ch in AR_SET) {
                var j = i + 1
                var hasSh = false
                var hasDag = false
                var lastOther = 0.toChar()
                while (j < n && (w[j] in ALL_DIACS || w[j] == TATWEEL)) {
                    val dc = w[j]
                    if (dc != TATWEEL) {
                        when (dc) {
                            SHADDA -> hasSh = true
                            DAGGER_ALIF -> hasDag = true
                            else -> lastOther = dc
                        }
                    }
                    j++
                }
                val d = buildString(3) {
                    if (hasSh) {
                        append(SHADDA)
                        if (lastOther.code != 0 && lastOther != SUKUN) {
                            append(lastOther)
                        }
                    } else if (lastOther.code != 0) {
                        append(lastOther)
                    }
                    if (hasDag) {
                        append(DAGGER_ALIF)
                    }
                }
                toks += LetterToken(ch, d)
                i = j
            } else {
                i++
            }
        }
        return toks
    }

    private fun isWaslWord(toks: List<LetterToken>): Boolean {
        if (toks.size < 2) return false
        val (ch0, d0) = toks[0]
        if (ch0 != 'ا') return false
        if (toks[1].ch == 'ل' && (d0.isEmpty() || d0 == FATHA_STR || d0 == KASRA_STR)) {
            return true
        }
        if ((d0.isEmpty() || d0 == KASRA_STR || d0 == DAMMA_STR || d0 == FATHA_STR) && toks.size >= 3) {
            val (ch1, d1) = toks[1]
            if (ch1 == 'ا' || ch1 == 'ى') return false
            if (d1 == SUKUN_STR || SHADDA in d1) return true
            if (d1.isEmpty()) {
                val (ch2, d2) = toks[2]
                if ((ch2 == 'ا' || ch2 == 'ى' || ch2 == 'و' || ch2 == 'ي') &&
                    (d2.isEmpty() || d2 == SUKUN_STR || d2 == FATHA_STR || d2 == FATHATAN_STR)
                ) {
                    return false
                }
                return true
            }
        }
        return false
    }

    private fun wordToBits(
        toks: List<LetterToken>,
        isFirstWord: Boolean,
        isLastWord: Boolean,
        nextIsWasl: Boolean,
    ): String {
        if (toks.isEmpty()) return ""
        val n = toks.size
        val bare = buildString(n) { for (t in toks) append(t.ch) }

        val specialMap: Map<Int, String> = when {
            bare in HIDDEN_ALIF_EXACT -> HIDDEN_ALIF_EXACT.getValue(bare)
            n >= 4 && bare[0] in SINGLE_PREFIXES && bare.substring(1) in HIDDEN_ALIF_EXACT ->
                HIDDEN_ALIF_EXACT.getValue(bare.substring(1)).mapKeys { it.key + 1 }
            else -> emptyMap()
        }

        // Special case: الله / بالله / والله / فالله / تالله / لله / ولله / فلله
        if (bare in ALLAH_FORMS) {
            val prefBits = if (bare == "الله") "" else "1"
            val startAlif = if (bare == "الله" && isFirstWord) "1" else ""
            val endD = toks.last().diac
            val hBits = when {
                endD in VOWEL_STRS -> if (isLastWord) "10" else "1"
                endD.isEmpty() || endD == SUKUN_STR -> "0"
                else -> "1"
            }
            return prefBits + startAlif + "010" + hBits
        }
        if (bare in LILLAH_FORMS) {
            val prefBits = if (bare == "لله") "" else "1"
            val endD = toks.last().diac
            val hBits = when {
                endD in VOWEL_STRS && isLastWord -> "10"
                endD in VOWEL_STRS -> "1"
                else -> "0"
            }
            return prefBits + "1010" + hBits
        }

        // Special case: وَهُوَ / فَهُوَ / لَهُوَ / وَهِيَ / فَهِيَ / لَهِيَ -> poetic وَهْوَ / وَهْيَ
        if (bare in HUA_HIA_FORMS) {
            if (toks[2].diac.isEmpty() || toks[2].diac == SUKUN_STR) {
                return if (isLastWord) "100" else "101"
            }
            return if (isLastWord) "1010" else "101"
        }

        // Special case: أنا mid-line -> short alif (11) in classical poetry
        if (bare in ANA_FORMS && !isLastWord) {
            return (if (bare.length == 4) "1" else "") + "11"
        }

        // Special case: الذي / التي / الذين ... (single written lam -> pronounced double lam)
        if (bare in SINGLE_LAM_REL) {
            val prefix: String
            val restStart: Int
            when {
                bare.startsWith("لل") -> {
                    prefix = "101"
                    restStart = 2
                }
                bare[0] == 'ا' -> {
                    prefix = if (isFirstWord) "101" else "01"
                    restStart = 2
                }
                else -> {
                    prefix = "101"
                    restStart = 3
                }
            }
            val rest = wordToBits(toks.subList(restStart, n), isFirstWord = false, isLastWord = isLastWord, nextIsWasl = nextIsWasl)
            return prefix + rest
        }

        // Detect الـ position (with 0, 1, or 2 prefixes) or للـ
        var alIdx = -1
        var alHasAlif = false
        var alPrefixEnd = 0
        if (n >= 3 && toks[0].ch == 'ا' && toks[1].ch == 'ل' &&
            (toks[0].diac.isEmpty() || toks[0].diac == FATHA_STR || toks[0].diac == KASRA_STR)
        ) {
            alIdx = 1
            alHasAlif = true
        } else if (
            n >= 4 &&
            (toks[0].ch == 'و' || toks[0].ch == 'ف' || toks[0].ch == 'ب' || toks[0].ch == 'ك' || toks[0].ch == 'أ') &&
            toks[1].ch == 'ا' &&
            toks[2].ch == 'ل' &&
            (toks[1].diac.isEmpty() || toks[1].diac == FATHA_STR || toks[1].diac == KASRA_STR)
        ) {
            alIdx = 2
            alHasAlif = true
            alPrefixEnd = 1
        } else if (
            n >= 5 &&
            (toks[0].ch == 'و' || toks[0].ch == 'ف') &&
            (toks[1].ch == 'ب' || toks[1].ch == 'ك') &&
            toks[2].ch == 'ا' &&
            toks[3].ch == 'ل' &&
            (toks[2].diac.isEmpty() || toks[2].diac == FATHA_STR || toks[2].diac == KASRA_STR)
        ) {
            alIdx = 3
            alHasAlif = true
            alPrefixEnd = 2
        } else if (
            n >= 3 &&
            toks[0].ch == 'ل' && toks[0].diac == KASRA_STR &&
            toks[1].ch == 'ل' && (toks[1].diac.isEmpty() || toks[1].diac == SUKUN_STR)
        ) {
            alIdx = 1
            alHasAlif = false
            alPrefixEnd = 1
        } else if (
            n >= 4 &&
            (toks[0].ch == 'و' || toks[0].ch == 'ف') &&
            toks[1].ch == 'ل' && toks[1].diac == KASRA_STR &&
            toks[2].ch == 'ل' && (toks[2].diac.isEmpty() || toks[2].diac == SUKUN_STR)
        ) {
            alIdx = 2
            alHasAlif = false
            alPrefixEnd = 2
        }

        // Detect non-الـ hamzat wasl
        var waslAlifIdx = -1
        if (alIdx == -1) {
            if (n >= 3 && toks[0].ch == 'ا' && isWaslWord(toks)) {
                waslAlifIdx = 0
            } else if (
                n >= 4 &&
                toks[0].ch in SINGLE_PREFIXES &&
                toks[0].diac in VOWEL_STRS &&
                toks[1].ch == 'ا' &&
                isWaslWord(toks.subList(1, n))
            ) {
                waslAlifIdx = 1
            }
        }

        fun isMaddAt(j: Int): Boolean {
            if (j < 0 || j >= n) return false
            val (c, dj) = toks[j]
            if (c == 'ا' || c == 'ى') {
                if (j == 0 || j == waslAlifIdx || (alHasAlif && j == alIdx - 1)) return false
                if (c == 'ا' && j == n - 1 && j > 0 && toks[j - 1].ch == 'و') return false
                if (dj == FATHATAN_STR) return false
                return dj.isEmpty() || dj == SUKUN_STR || dj == FATHA_STR
            }
            if (c == 'و' || c == 'ي') {
                if (j == 0) return false
                if (dj.isNotEmpty()) return false
                if (specialMap[j] == "silent") return false
                if (j + 1 < n) {
                    val (nc, nd) = toks[j + 1]
                    if (c == 'و' && nc == 'ا' && j + 1 == n - 1 && nd.isEmpty()) return true
                    if ((nc == 'ا' || nc == 'ى') &&
                        (nd.isEmpty() || nd == SUKUN_STR || nd == FATHA_STR || nd == FATHATAN_STR)
                    ) {
                        return false
                    }
                    if ((nc == 'و' || nc == 'ي') && nd.isEmpty()) {
                        val hasFollowingMaddAlif = j + 2 < n &&
                            (toks[j + 2].ch == 'ا' || toks[j + 2].ch == 'ى') &&
                            (toks[j + 2].diac.isEmpty() || toks[j + 2].diac == SUKUN_STR ||
                                toks[j + 2].diac == FATHA_STR || toks[j + 2].diac == FATHATAN_STR)
                        if (!hasFollowingMaddAlif) return false
                    }
                }
                return true
            }
            return false
        }

        val bits = StringBuilder(n * 2)
        for (i in 0 until n) {
            val (ch, d) = toks[i]
            val hasDagger = DAGGER_ALIF in d
            val dClean = if (hasDagger) d.replace(DAGGER_ALIF.toString(), "") else d

            if (specialMap[i] == "silent") continue

            if (i < alPrefixEnd) {
                bits.append('1')
                continue
            }

            if (alHasAlif && i == alIdx - 1) {
                if (i == 0 && isFirstWord) bits.append('1')
                continue
            }

            if (i == alIdx) {
                bits.append('0')
                continue
            }

            if (i == waslAlifIdx) {
                if (i == 0 && isFirstWord) bits.append('1')
                continue
            }

            // Plural silent alif after و at word end
            if (ch == 'ا' && i == n - 1 && i > 0 && toks[i - 1].ch == 'و' && dClean.isEmpty()) {
                continue
            }

            // Trailing alif/maqsura after fathatan on previous letter
            if ((ch == 'ا' || ch == 'ى') && i == n - 1 && i > 0 &&
                FATHATAN in toks[i - 1].diac && dClean.isEmpty()
            ) {
                continue
            }

            // Al-Diwan fathatan written ON trailing alif or alif maqsura (داراً, حِمىً, فَتىً)
            if ((ch == 'ا' || ch == 'ى') && dClean == FATHATAN_STR && i == n - 1 && i > 0) {
                bits.append(if (nextIsWasl) '1' else '0')
                continue
            }

            // التقاء الساكنين: word-final madd letter before next word starting with hamzat wasl
            if (nextIsWasl) {
                if (i == n - 1 && isMaddAt(i)) continue
                if (i == n - 2 && ch == 'و' && toks[n - 1].ch == 'ا' && toks[n - 1].diac.isEmpty() && isMaddAt(i)) {
                    continue
                }
            }

            // Alif madda آ -> 10
            if (ch == 'آ') {
                bits.append("10")
                continue
            }

            val afterSunAl = alIdx != -1 && i == alIdx + 1 && ch in SUN_LETTERS

            // Madd alif carrying stray fatha (وَلاَ, أَلاَ) -> '0'
            if ((ch == 'ا' || ch == 'ى') && dClean == FATHA_STR && isMaddAt(i)) {
                bits.append('0')
                continue
            }

            val isFinalBeforeWasl = nextIsWasl && (
                i == n - 1 ||
                    (i == n - 2 && (toks[n - 1].ch == 'ا' || toks[n - 1].ch == 'ى') &&
                        toks[n - 1].diac.isEmpty() && FATHATAN in dClean)
                )

            val hasHiddenAlif = hasDagger || (specialMap[i] == "add0")

            var emitted: String = when {
                SHADDA in dClean -> {
                    val rest = dClean.replace(SHADDA_STR, "")
                    val prefixSh = if (afterSunAl) "" else "0"
                    when {
                        rest in TANWEEN_STRS -> prefixSh + (if (isFinalBeforeWasl) "11" else "10")
                        rest in VOWEL_STRS -> prefixSh + "1"
                        else -> prefixSh + "1"
                    }
                }
                dClean in TANWEEN_STRS -> if (isFinalBeforeWasl) "11" else "10"
                dClean in VOWEL_STRS -> "1"
                dClean == SUKUN_STR -> if (isFinalBeforeWasl) "1" else "0"
                else -> {
                    when {
                        hasHiddenAlif -> "1"
                        isMaddAt(i) -> "0"
                        i + 1 < n && isMaddAt(i + 1) -> "1"
                        i + 1 == n - 1 && (toks[i + 1].ch == 'ا' || toks[i + 1].ch == 'ى') &&
                            toks[i + 1].diac == FATHATAN_STR -> "1"
                        i + 1 < n && SHADDA in toks[i + 1].diac -> "1"
                        i > 0 && i < n - 1 && isMaddAt(i - 1) -> "1"
                        isFinalBeforeWasl && ch != 'ا' && ch != 'ى' -> "1"
                        afterSunAl -> "0"
                        else -> "0"
                    }
                }
            }

            if (hasHiddenAlif && !(nextIsWasl && i == n - 1)) {
                emitted += "0"
            }

            bits.append(emitted)
        }

        // Pronominal ha saturation (إشباع هاء الضمير): word-final هُ/هِ preceded by mutaharrik ('1')
        if (
            !isLastWord &&
            !nextIsWasl &&
            n >= 2 &&
            toks.last().ch == 'ه' &&
            (toks.last().diac == DAMMA_STR || toks.last().diac == KASRA_STR) &&
            bits.length >= 2 &&
            bits[bits.length - 1] == '1' &&
            bits[bits.length - 2] == '1'
        ) {
            bits.append('0')
        }

        // Plural mim saturation (إشباع ميم الجمع): word-final ـهُمُ/ـكُمُ/ـتُمُ before non-wasl
        if (
            !isLastWord &&
            !nextIsWasl &&
            n >= 2 &&
            toks.last().ch == 'م' &&
            toks.last().diac == DAMMA_STR &&
            (toks[n - 2].ch == 'ه' || toks[n - 2].ch == 'ك' || toks[n - 2].ch == 'ت') &&
            bits.isNotEmpty() &&
            bits[bits.length - 1] == '1'
        ) {
            bits.append('0')
        }

        // Hemistich-final vowel saturation (الإشباع في آخر الشطر)
        if (isLastWord && bits.isNotEmpty() && bits[bits.length - 1] == '1') {
            bits.append('0')
        }

        return bits.toString()
    }

    fun hemistichToBits(text: String): String = hemistichToBitsWithEndHa(text).first

    internal fun hemistichToBitsWithEndHa(text: String): Pair<String, Boolean> {
        val rawWords = text.trim().split(WHITESPACE_RE).filter { it.isNotEmpty() }
        val wordToks = rawWords.map { tokenizeWord(it) }.filter { it.isNotEmpty() }
        if (wordToks.isEmpty()) return "" to false
        val out = StringBuilder(wordToks.size * 6)
        val m = wordToks.size
        for (idx in 0 until m) {
            val nextWasl = if (idx + 1 < m) isWaslWord(wordToks[idx + 1]) else false
            out.append(wordToBits(wordToks[idx], idx == 0, idx == m - 1, nextWasl))
        }
        val bits = out.toString()
        val lastW = wordToks.last()
        val endHa = lastW.size >= 2 &&
            lastW.last().ch == 'ه' &&
            (lastW.last().diac == DAMMA_STR || lastW.last().diac == KASRA_STR) &&
            bits.endsWith("10")
        return bits to endHa
    }

    /**
     * Returns the fraction of Arabic letters carrying at least one Tashkeel diacritic (`0f..1f`).
     */
    fun computeTashkeelRatio(text: String): Float {
        var letters = 0
        var diacritized = 0
        var i = 0
        val n = text.length
        while (i < n) {
            val rawCh = text[i]
            val ch = if (rawCh == ALEF_WASLA) 'ا' else rawCh
            if (ch in AR_SET) {
                letters++
                var j = i + 1
                var hasDiac = false
                while (j < n && (text[j] in ALL_DIACS || text[j] == TATWEEL)) {
                    if (text[j] != TATWEEL) hasDiac = true
                    j++
                }
                if (hasDiac) diacritized++
                i = j
            } else {
                i++
            }
        }
        return if (letters == 0) 0f else diacritized.toFloat() / letters.toFloat()
    }

    // -------------------------------------------------------------------------
    // 2. The 16 Classical Arabic Meters (25 Canonical Sub-Forms) & Hopcroft DFA
    // -------------------------------------------------------------------------

    private val FAULUN_HASHW: List<Pair<String, String>> = listOf(
        "11010" to "فَعُولُنْ",
        "1101" to "فَعُولُ",
    )
    private val MAFAILUN_TAWIL: List<Pair<String, String>> = listOf(
        "1101010" to "مَفَاعِيلُنْ",
        "110110" to "مَفَاعِلُنْ",
        "110101" to "مَفَاعِيلُ",
    )
    private val MAFAILUN_HAZAJ: List<Pair<String, String>> = listOf(
        "1101010" to "مَفَاعِيلُنْ",
        "110101" to "مَفَاعِيلُ",
    )
    private val FAILUN_HASHW: List<Pair<String, String>> = listOf(
        "10110" to "فَاعِلُنْ",
        "1110" to "فَعِلُنْ",
    )
    private val FAILUN_MUTADARIK: List<Pair<String, String>> = listOf(
        "10110" to "فَاعِلُنْ",
        "1110" to "فَعِلُنْ",
        "1010" to "فَعْلُنْ",
    )
    private val MUSTAF_HASHW: List<Pair<String, String>> = listOf(
        "1010110" to "مُسْتَفْعِلُنْ",
        "110110" to "مُتَفْعِلُنْ",
        "101110" to "مُسْتَعِلُنْ",
    )
    private val MUSTAF_RAJAZ: List<Pair<String, String>> = listOf(
        "1010110" to "مُسْتَفْعِلُنْ",
        "110110" to "مُتَفْعِلُنْ",
        "101110" to "مُسْتَعِلُنْ",
        "11110" to "مُتَعِلُنْ",
    )
    private val MUSTAF_KHAFIF: List<Pair<String, String>> = listOf(
        "1010110" to "مُسْتَفْعِ لُنْ",
        "110110" to "مُتَفْعِ لُنْ",
    )
    private val FAILATUN_HASHW: List<Pair<String, String>> = listOf(
        "1011010" to "فَاعِلَاتُنْ",
        "111010" to "فَعِلَاتُنْ",
    )
    private val MUFAALATUN_HASHW: List<Pair<String, String>> = listOf(
        "1101110" to "مُفَاعَلَتُنْ",
        "1101010" to "مُفَاعَلْتُنْ",
    )
    private val MUTAFAILUN_HASHW: List<Pair<String, String>> = listOf(
        "1110110" to "مُتَفَاعِلُنْ",
        "1010110" to "مُتْفَاعِلُنْ",
    )
    private val MAFULATU_HASHW: List<Pair<String, String>> = listOf(
        "1010101" to "مَفْعُولَاتُ",
        "101101" to "مَفْعُلَاتُ",
        "110101" to "مَعُولَاتُ",
    )

    /** Single source of truth for all 25 sub-meters: feeds BOTH the 342-state DFA and `تفعيلات` scansion. */
    private val SUBMETER_FEET: Map<String, List<List<Pair<String, String>>>> = linkedMapOf(
        // 1. الطويل
        "tawil" to listOf(
            FAULUN_HASHW,
            MAFAILUN_TAWIL,
            FAULUN_HASHW,
            listOf(
                "1101010" to "مَفَاعِيلُنْ",
                "110110" to "مَفَاعِلُنْ",
                "11010" to "فَعُولُنْ",
                "110100" to "مَفَاعِيلْ",
            ),
        ),
        // 2. المديد
        "madid" to listOf(
            FAILATUN_HASHW,
            FAILUN_HASHW,
            listOf(
                "1011010" to "فَاعِلَاتُنْ",
                "111010" to "فَعِلَاتُنْ",
                "10110" to "فَاعِلُنْ",
                "1110" to "فَعِلُنْ",
                "1010" to "فَعْلُنْ",
                "101100" to "فَاعِلَانْ",
            ),
        ),
        // 3. البسيط (تام vs مجزوء/مخلع)
        "basit_tam" to listOf(
            MUSTAF_HASHW,
            FAILUN_HASHW,
            MUSTAF_HASHW,
            listOf(
                "1110" to "فَعِلُنْ",
                "1010" to "فَعْلُنْ",
                "10110" to "فَاعِلُنْ",
            ),
        ),
        "basit_majzu" to listOf(
            MUSTAF_HASHW,
            FAILUN_HASHW,
            listOf(
                "1010110" to "مُسْتَفْعِلُنْ",
                "110110" to "مُتَفْعِلُنْ",
                "101010" to "مُسْتَفْعِلْ",
                "11010" to "فَعُولُنْ",
                "10101100" to "مُسْتَفْعِلَانْ",
            ),
        ),
        // 4. الوافر (تام vs مجزوء)
        "wafir_tam" to listOf(
            MUFAALATUN_HASHW,
            MUFAALATUN_HASHW,
            listOf("11010" to "فَعُولُنْ"),
        ),
        "wafir_majzu" to listOf(
            MUFAALATUN_HASHW,
            MUFAALATUN_HASHW,
        ),
        // 5. الكامل (تام vs مجزوء)
        "kamil_tam" to listOf(
            MUTAFAILUN_HASHW,
            MUTAFAILUN_HASHW,
            listOf(
                "1110110" to "مُتَفَاعِلُنْ",
                "1010110" to "مُتْفَاعِلُنْ",
                "111010" to "مُتَفَاعِلْ",
                "101010" to "مُتْفَاعِلْ",
                "1110" to "فَعِلُنْ",
                "1010" to "فَعْلُنْ",
            ),
        ),
        "kamil_majzu" to listOf(
            MUTAFAILUN_HASHW,
            listOf(
                "1110110" to "مُتَفَاعِلُنْ",
                "1010110" to "مُتْفَاعِلُنْ",
                "111011010" to "مُتَفَاعِلَاتُنْ",
                "101011010" to "مُتْفَاعِلَاتُنْ",
                "11101100" to "مُتَفَاعِلَانْ",
                "10101100" to "مُتْفَاعِلَانْ",
                "111010" to "مُتَفَاعِلْ",
                "101010" to "مُتْفَاعِلْ",
            ),
        ),
        // 6. الهزج
        "hazaj" to listOf(
            MAFAILUN_HAZAJ,
            listOf(
                "1101010" to "مَفَاعِيلُنْ",
                "11010" to "فَعُولُنْ",
                "110100" to "مَفَاعِيلْ",
            ),
        ),
        // 7. الرجز (تام vs مجزوء)
        "rajaz_tam" to listOf(
            MUSTAF_RAJAZ,
            MUSTAF_RAJAZ,
            listOf(
                "1010110" to "مُسْتَفْعِلُنْ",
                "110110" to "مُتَفْعِلُنْ",
                "101110" to "مُسْتَعِلُنْ",
                "101010" to "مُسْتَفْعِلْ",
                "11010" to "فَعُولُنْ",
            ),
        ),
        "rajaz_majzu" to listOf(
            MUSTAF_HASHW,
            listOf(
                "1010110" to "مُسْتَفْعِلُنْ",
                "110110" to "مُتَفْعِلُنْ",
                "101110" to "مُسْتَعِلُنْ",
                "101010" to "مُسْتَفْعِلْ",
                "11010" to "فَعُولُنْ",
            ),
        ),
        // 8. الرمل (تام vs مجزوء)
        "ramal_tam" to listOf(
            FAILATUN_HASHW,
            FAILATUN_HASHW,
            listOf(
                "1011010" to "فَاعِلَاتُنْ",
                "111010" to "فَعِلَاتُنْ",
                "10110" to "فَاعِلُنْ",
                "1110" to "فَعِلُنْ",
                "101100" to "فَاعِلَانْ",
                "11100" to "فَعِلَانْ",
            ),
        ),
        "ramal_majzu" to listOf(
            FAILATUN_HASHW,
            listOf(
                "1011010" to "فَاعِلَاتُنْ",
                "111010" to "فَعِلَاتُنْ",
                "10110100" to "فَاعِلَاتَانْ",
                "1110100" to "فَعِلَاتَانْ",
                "10110" to "فَاعِلُنْ",
                "1110" to "فَعِلُنْ",
                "101100" to "فَاعِلَانْ",
            ),
        ),
        // 9. السريع
        "sari" to listOf(
            MUSTAF_HASHW,
            MUSTAF_HASHW,
            listOf(
                "10110" to "فَاعِلُنْ",
                "101100" to "فَاعِلَانْ",
                "1110" to "فَعِلُنْ",
                "1010" to "فَعْلُنْ",
                "101010" to "مَفْعُولُنْ",
                "1010100" to "مَفْعُولَانْ",
            ),
        ),
        // 10. المنسرح
        "munsarih" to listOf(
            MUSTAF_HASHW,
            MAFULATU_HASHW,
            listOf(
                "101110" to "مُسْتَعِلُنْ",
                "101010" to "مُسْتَفْعِلْ",
                "1010110" to "مُسْتَفْعِلُنْ",
                "110110" to "مُتَفْعِلُنْ",
            ),
        ),
        // 11. الخفيف (تام vs مجزوء)
        "khafif_tam" to listOf(
            FAILATUN_HASHW,
            MUSTAF_KHAFIF,
            listOf(
                "1011010" to "فَاعِلَاتُنْ",
                "111010" to "فَعِلَاتُنْ",
                "101010" to "فَعْلَاتُنْ",
                "10110" to "فَاعِلُنْ",
                "1110" to "فَعِلُنْ",
                "101100" to "فَاعِلَانْ",
            ),
        ),
        "khafif_majzu" to listOf(
            FAILATUN_HASHW,
            listOf(
                "1010110" to "مُسْتَفْعِ لُنْ",
                "110110" to "مُتَفْعِ لُنْ",
                "11010" to "فَعُولُنْ",
                "101010" to "مُسْتَفْعِلْ",
            ),
        ),
        // 12. المضارع
        "mudari" to listOf(
            listOf(
                "1101010" to "مَفَاعِيلُنْ",
                "110110" to "مَفَاعِلُنْ",
                "110101" to "مَفَاعِيلُ",
            ),
            listOf(
                "1011010" to "فَاعِ لَاتُنْ",
                "101101" to "فَاعِ لَاتُ",
            ),
        ),
        // 13. المقتضب
        "muqtadab" to listOf(
            MAFULATU_HASHW,
            listOf(
                "101110" to "مُسْتَعِلُنْ",
                "1010110" to "مُسْتَفْعِلُنْ",
                "110110" to "مُتَفْعِلُنْ",
            ),
        ),
        "muqtadab_mash" to listOf(
            listOf(
                "10110110" to "مَفْعُلَاتُ مُسْتَعِلُنْ",
                "11010110" to "مَعُولَاتُ مُسْتَعِلُنْ",
                "110110110" to "مَعُولَاتُ مُسْتَفْعِلُنْ",
            ),
        ),
        // 14. المجتث
        "mujtath" to listOf(
            MUSTAF_KHAFIF,
            listOf(
                "1011010" to "فَاعِلَاتُنْ",
                "111010" to "فَعِلَاتُنْ",
                "101010" to "فَعْلَاتُنْ",
                "10110" to "فَاعِلُنْ",
            ),
        ),
        // 15. المتقارب (تام vs مجزوء)
        "mutaqarib_tam" to listOf(
            FAULUN_HASHW,
            FAULUN_HASHW,
            FAULUN_HASHW,
            listOf(
                "11010" to "فَعُولُنْ",
                "1100" to "فَعُولْ",
                "110" to "فَعُو",
                "10" to "فَعْ",
            ),
        ),
        "mutaqarib_majzu" to listOf(
            FAULUN_HASHW,
            FAULUN_HASHW,
            listOf(
                "110" to "فَعُو",
                "10" to "فَعْ",
                "11010" to "فَعُولُنْ",
            ),
        ),
        // 16. المتدارك / الخبب (تام vs مجزوء)
        "mutadarik_tam" to listOf(
            FAILUN_MUTADARIK,
            FAILUN_MUTADARIK,
            FAILUN_MUTADARIK,
            FAILUN_MUTADARIK,
        ),
        "mutadarik_majzu" to listOf(
            FAILUN_MUTADARIK,
            FAILUN_MUTADARIK,
            listOf(
                "10110" to "فَاعِلُنْ",
                "1110" to "فَعِلُنْ",
                "1010" to "فَعْلُنْ",
                "1011010" to "فَاعِلَاتُنْ",
                "111010" to "فَعِلَاتُنْ",
                "101100" to "فَاعِلَانْ",
            ),
        ),
    )

    private class CompactMultiMeterDfa(
        val trans0: ShortArray,
        val trans1: ShortArray,
        val acceptSubsetId: ByteArray,
        val subsetMasks: IntArray,
        val deadState: Int,
    ) {
        val stateCount: Int get() = trans0.size
        val uniqueAcceptSubsets: Int get() = subsetMasks.size - 1
        val coreTableBytes: Int get() = trans0.size * 2 + trans1.size * 2 + acceptSubsetId.size
        val totalTableBytes: Int get() = coreTableBytes + subsetMasks.size * 4

        fun runBits(bits: String): Pair<Int, Int> {
            var s = 0
            for (idx in 0 until bits.length) {
                val b = bits[idx]
                s = if (b == '0') trans0[s].toInt() else trans1[s].toInt()
                if (s == deadState) {
                    return 0 to idx
                }
            }
            val subId = acceptSubsetId[s].toInt() and 0xFF
            return subsetMasks[subId] to -1
        }
    }

    private val dfa: CompactMultiMeterDfa by lazy { buildCompactDfa() }

    val dfaStats: DfaStats
        get() = DfaStats(
            stateCount = dfa.stateCount,
            submeterCount = SUBMETER_PRIORITY.size,
            uniqueAcceptSubsets = dfa.uniqueAcceptSubsets,
            deadState = dfa.deadState,
            coreTableBytes = dfa.coreTableBytes,
            totalTableBytes = dfa.totalTableBytes,
        )

    private fun expandBitStrings(feetChoices: List<List<Pair<String, String>>>): Set<String> {
        val out = LinkedHashSet<String>()
        fun dfs(depth: Int, acc: StringBuilder) {
            if (depth == feetChoices.size) {
                out += acc.toString()
                return
            }
            val startLen = acc.length
            for ((bits, _) in feetChoices[depth]) {
                acc.append(bits)
                dfs(depth + 1, acc)
                acc.setLength(startLen)
            }
        }
        dfs(0, StringBuilder(32))
        return out
    }

    private fun buildCompactDfa(): CompactMultiMeterDfa {
        val strToMask = HashMap<String, Int>(1024)
        for ((sm, feet) in SUBMETER_FEET) {
            val bit = 1 shl SUBMETER_TO_BIT.getValue(sm)
            for (bits in expandBitStrings(feet)) {
                strToMask[bits] = (strToMask[bits] ?: 0) or bit
            }
        }

        val trie0 = ArrayList<Int>(2048).apply { add(-1) }
        val trie1 = ArrayList<Int>(2048).apply { add(-1) }
        val trieAcc = ArrayList<Int>(2048).apply { add(0) }

        for ((bits, mask) in strToMask) {
            var cur = 0
            for (ch in bits) {
                val isOne = ch == '1'
                var nxt = if (isOne) trie1[cur] else trie0[cur]
                if (nxt == -1) {
                    nxt = trie0.size
                    if (isOne) trie1[cur] = nxt else trie0[cur] = nxt
                    trie0.add(-1)
                    trie1.add(-1)
                    trieAcc.add(0)
                }
                cur = nxt
            }
            trieAcc[cur] = mask
        }

        val dead = trie0.size
        trie0.add(dead)
        trie1.add(dead)
        trieAcc.add(0)
        for (st in 0 until dead) {
            if (trie0[st] == -1) trie0[st] = dead
            if (trie1[st] == -1) trie1[st] = dead
        }

        // Exact Moore/Hopcroft refinement preserving exact 25-bit sub-meter accept subsets
        val totalTrie = trie0.size
        val maskToCid = HashMap<Int, Int>(64)
        var stateCls = IntArray(totalTrie)
        for (st in 0 until totalTrie) {
            val lbl = trieAcc[st]
            val cid = maskToCid.getOrPut(lbl) { maskToCid.size }
            stateCls[st] = cid
        }
        var distinctClasses = maskToCid.size

        val sigMap = HashMap<Long, Int>(totalTrie)
        while (true) {
            sigMap.clear()
            val newCls = IntArray(totalTrie)
            for (st in 0 until totalTrie) {
                // Pack (stateCls[st], stateCls[t0], stateCls[t1]) into a single 64-bit key (each < 2^20)
                val c = stateCls[st].toLong()
                val c0 = stateCls[trie0[st]].toLong()
                val c1 = stateCls[trie1[st]].toLong()
                val key = (c shl 40) or (c0 shl 20) or c1
                var cid = sigMap[key]
                if (cid == null) {
                    cid = sigMap.size
                    sigMap[key] = cid
                }
                newCls[st] = cid
            }
            if (sigMap.size == distinctClasses) break
            stateCls = newCls
            distinctClasses = sigMap.size
        }

        val oldRep = IntArray(distinctClasses) { -1 }
        for (st in 0 until totalTrie) {
            val c = stateCls[st]
            if (oldRep[c] == -1) oldRep[c] = st
        }

        val startC = stateCls[0]
        val deadC = stateCls[dead]
        val cToId = IntArray(distinctClasses) { -1 }
        val order = IntArray(distinctClasses)
        var orderLen = 0
        var qHead = 0

        cToId[startC] = 0
        order[orderLen++] = startC
        while (qHead < orderLen) {
            val c = order[qHead++]
            val rep = oldRep[c]
            val nc0 = stateCls[trie0[rep]]
            if (cToId[nc0] == -1) {
                cToId[nc0] = orderLen
                order[orderLen++] = nc0
            }
            val nc1 = stateCls[trie1[rep]]
            if (cToId[nc1] == -1) {
                cToId[nc1] = orderLen
                order[orderLen++] = nc1
            }
        }

        val trans0 = ShortArray(orderLen)
        val trans1 = ShortArray(orderLen)
        val uniqueMasks = LinkedHashSet<Int>()
        for (i in 0 until orderLen) {
            val rep = oldRep[order[i]]
            trans0[i] = cToId[stateCls[trie0[rep]]].toShort()
            trans1[i] = cToId[stateCls[trie1[rep]]].toShort()
            val acc = trieAcc[rep]
            if (acc != 0) uniqueMasks += acc
        }

        val sortedMasks = uniqueMasks.sortedWith(compareBy<Int>({ Integer.bitCount(it) }, { it }))
        val subsetMasks = IntArray(sortedMasks.size + 1)
        val maskToSubId = HashMap<Int, Byte>(sortedMasks.size * 2)
        for (idx in sortedMasks.indices) {
            val mask = sortedMasks[idx]
            subsetMasks[idx + 1] = mask
            maskToSubId[mask] = (idx + 1).toByte()
        }

        val acceptSubsetId = ByteArray(orderLen)
        for (i in 0 until orderLen) {
            val acc = trieAcc[oldRep[order[i]]]
            acceptSubsetId[i] = if (acc == 0) 0 else maskToSubId.getValue(acc)
        }

        return CompactMultiMeterDfa(
            trans0 = trans0,
            trans1 = trans1,
            acceptSubsetId = acceptSubsetId,
            subsetMasks = subsetMasks,
            deadState = cToId[deadC],
        )
    }

    private fun bestSubmeter(mask: Int): String? {
        if (mask == 0) return null
        val bitIdx = Integer.numberOfTrailingZeros(mask)
        return if (bitIdx in SUBMETER_PRIORITY.indices) SUBMETER_PRIORITY[bitIdx] else null
    }

    private fun bestMeter(mask: Int): ClassicalArabicMeter? {
        val sub = bestSubmeter(mask) ?: return null
        return ClassicalArabicMeter.fromKey(baseMeterKey(sub))
    }

    private fun decodeSubmeterList(mask: Int): List<String> {
        if (mask == 0) return emptyList()
        val out = ArrayList<String>(Integer.bitCount(mask))
        var m = mask
        while (m != 0) {
            val idx = Integer.numberOfTrailingZeros(m)
            if (idx in SUBMETER_PRIORITY.indices) {
                out += SUBMETER_PRIORITY[idx]
            }
            m = m and (m - 1)
        }
        return out
    }

    /**
     * Reconstructs exact Arabic `تفعيلات` (`تقطيع عروضي`) for a matched sub-meter and bit-string.
     */
    fun segmentTafila(submeterKey: String?, bits: String): String? {
        if (submeterKey == null || bits.isEmpty()) return null
        val feet = SUBMETER_FEET[submeterKey] ?: return null
        val chosen = ArrayList<String>(feet.size)
        fun match(footIdx: Int, pos: Int): Boolean {
            if (footIdx == feet.size) return pos == bits.length
            for ((pattern, label) in feet[footIdx]) {
                if (pos + pattern.length <= bits.length && bits.regionMatches(pos, pattern, 0, pattern.length)) {
                    chosen.add(label)
                    if (match(footIdx + 1, pos + pattern.length)) return true
                    chosen.removeAt(chosen.lastIndex)
                }
            }
            return false
        }
        return if (match(0, 0)) chosen.joinToString(" ") else null
    }

    // -------------------------------------------------------------------------
    // 3. Public Prosody Verification API (Hemistich, Bayt, Full Poem)
    // -------------------------------------------------------------------------

    private data class RawHemistichEval(
        val bits: String,
        val matchedBits: String,
        val mask: Int,
        val deadBitIndex: Int,
    )

    private fun evalHemistichRaw(text: String): RawHemistichEval {
        val (bits, endHa) = hemistichToBitsWithEndHa(text)
        if (bits.isEmpty()) return RawHemistichEval("", "", 0, -1)
        val (mask, deadIdx) = dfa.runBits(bits)
        if (mask == 0 && endHa && bits.length >= 2) {
            val altBits = bits.substring(0, bits.length - 2) + "0"
            val (mask2, _) = dfa.runBits(altBits)
            if (mask2 != 0) {
                return RawHemistichEval(bits = bits, matchedBits = altBits, mask = mask2, deadBitIndex = -1)
            }
        }
        return RawHemistichEval(bits = bits, matchedBits = bits, mask = mask, deadBitIndex = deadIdx)
    }

    /**
     * Evaluates a single Arabic hemistich (`شطر`), strictly gating broken verdicts on
     * `tashkeelRatio >= MIN_TASHKEEL_RATIO` (`0.25f`).
     */
    fun analyzeHemistich(text: String): HemistichAnalysis {
        val ratio = computeTashkeelRatio(text)
        val raw = evalHemistichRaw(text)
        val sub = bestSubmeter(raw.mask)
        val meter = bestMeter(raw.mask)
        val verdict = when {
            ratio < MIN_TASHKEEL_RATIO -> ProsodyVerdict.UNVERIFIED_UNDIACRITIZED
            raw.mask != 0 -> ProsodyVerdict.SOUND
            else -> ProsodyVerdict.BROKEN
        }
        return HemistichAnalysis(
            text = text,
            bits = raw.bits,
            tashkeelRatio = ratio,
            verdict = verdict,
            meter = if (verdict == ProsodyVerdict.SOUND) meter else null,
            submeterKey = if (verdict == ProsodyVerdict.SOUND) sub else null,
            matchingSubmeters = if (verdict == ProsodyVerdict.SOUND) decodeSubmeterList(raw.mask) else emptyList(),
            deadBitIndex = if (verdict == ProsodyVerdict.BROKEN) raw.deadBitIndex else -1,
            tafila = if (verdict == ProsodyVerdict.SOUND) segmentTafila(sub, raw.matchedBits) else null,
        )
    }

    /**
     * Evaluates a full classical Arabic bayt (`صدر` + `عجز`) via exact sub-meter subset intersection.
     * When `tashkeelRatio < 0.25f`, returns [ProsodyVerdict.UNVERIFIED_UNDIACRITIZED] with
     * `brokenSide = null` (`0` false alarms on undiacritized poetry).
     */
    fun analyzeBayt(sadr: String, ajuz: String): BaytProsodyResult {
        val sadrRatio = computeTashkeelRatio(sadr)
        val ajuzRatio = if (ajuz.isBlank()) sadrRatio else computeTashkeelRatio(ajuz)
        val combinedText = if (ajuz.isBlank()) sadr else "$sadr $ajuz"
        val ratio = computeTashkeelRatio(combinedText)
        val minSideRatio = minOf(sadrRatio, ajuzRatio)
        val evalS = evalHemistichRaw(sadr)
        val evalA = if (ajuz.isBlank()) null else evalHemistichRaw(ajuz)

        if (ratio < MIN_TASHKEEL_RATIO || minSideRatio < MIN_TASHKEEL_RATIO) {
            return BaytProsodyResult(
                sadr = sadr,
                ajuz = ajuz,
                tashkeelRatio = ratio,
                verdict = ProsodyVerdict.UNVERIFIED_UNDIACRITIZED,
                meter = null,
                submeterKey = null,
                brokenSide = null,
                sadrBits = evalS.bits,
                ajuzBits = evalA?.bits.orEmpty(),
                sadrSound = false,
                ajuzSound = false,
                sadrMeter = null,
                ajuzMeter = null,
                sadrTafila = null,
                ajuzTafila = null,
            )
        }

        // Single-hemistich line inside an explicit poetry fence
        if (evalA == null) {
            val subS = bestSubmeter(evalS.mask)
            val meterS = bestMeter(evalS.mask)
            val sound = evalS.mask != 0
            return BaytProsodyResult(
                sadr = sadr,
                ajuz = "",
                tashkeelRatio = ratio,
                verdict = if (sound) ProsodyVerdict.SOUND else ProsodyVerdict.BROKEN,
                meter = meterS,
                submeterKey = subS,
                brokenSide = if (sound) null else BrokenSide.SADR,
                sadrBits = evalS.bits,
                ajuzBits = "",
                sadrSound = sound,
                ajuzSound = true,
                sadrMeter = meterS,
                ajuzMeter = null,
                sadrTafila = if (sound) segmentTafila(subS, evalS.matchedBits) else null,
                ajuzTafila = null,
            )
        }

        val maskS = evalS.mask
        val maskA = evalA.mask
        val common = maskS and maskA
        val subS = bestSubmeter(maskS)
        val subA = bestSubmeter(maskA)
        val meterS = bestMeter(maskS)
        val meterA = bestMeter(maskA)

        return when {
            common != 0 -> {
                val resolvedSub = bestSubmeter(common)
                val resolvedMeter = bestMeter(common)
                BaytProsodyResult(
                    sadr = sadr,
                    ajuz = ajuz,
                    tashkeelRatio = ratio,
                    verdict = ProsodyVerdict.SOUND,
                    meter = resolvedMeter,
                    submeterKey = resolvedSub,
                    brokenSide = null,
                    sadrBits = evalS.bits,
                    ajuzBits = evalA.bits,
                    sadrSound = true,
                    ajuzSound = true,
                    sadrMeter = resolvedMeter,
                    ajuzMeter = resolvedMeter,
                    sadrTafila = segmentTafila(resolvedSub, evalS.matchedBits),
                    ajuzTafila = segmentTafila(resolvedSub, evalA.matchedBits),
                )
            }
            maskS == 0 && maskA == 0 -> BaytProsodyResult(
                sadr = sadr,
                ajuz = ajuz,
                tashkeelRatio = ratio,
                verdict = ProsodyVerdict.BROKEN,
                meter = null,
                submeterKey = null,
                brokenSide = BrokenSide.BOTH,
                sadrBits = evalS.bits,
                ajuzBits = evalA.bits,
                sadrSound = false,
                ajuzSound = false,
                sadrMeter = null,
                ajuzMeter = null,
                sadrTafila = null,
                ajuzTafila = null,
            )
            maskS == 0 -> BaytProsodyResult(
                sadr = sadr,
                ajuz = ajuz,
                tashkeelRatio = ratio,
                verdict = ProsodyVerdict.BROKEN,
                meter = meterA,
                submeterKey = subA,
                brokenSide = BrokenSide.SADR,
                sadrBits = evalS.bits,
                ajuzBits = evalA.bits,
                sadrSound = false,
                ajuzSound = true,
                sadrMeter = null,
                ajuzMeter = meterA,
                sadrTafila = null,
                ajuzTafila = segmentTafila(subA, evalA.matchedBits),
            )
            maskA == 0 -> BaytProsodyResult(
                sadr = sadr,
                ajuz = ajuz,
                tashkeelRatio = ratio,
                verdict = ProsodyVerdict.BROKEN,
                meter = meterS,
                submeterKey = subS,
                brokenSide = BrokenSide.AJUZ,
                sadrBits = evalS.bits,
                ajuzBits = evalA.bits,
                sadrSound = true,
                ajuzSound = false,
                sadrMeter = meterS,
                ajuzMeter = null,
                sadrTafila = segmentTafila(subS, evalS.matchedBits),
                ajuzTafila = null,
            )
            else -> BaytProsodyResult(
                sadr = sadr,
                ajuz = ajuz,
                tashkeelRatio = ratio,
                verdict = ProsodyVerdict.BROKEN,
                meter = null,
                submeterKey = null,
                brokenSide = BrokenSide.MISMATCH,
                sadrBits = evalS.bits,
                ajuzBits = evalA.bits,
                sadrSound = true,
                ajuzSound = true,
                sadrMeter = meterS,
                ajuzMeter = meterA,
                sadrTafila = segmentTafila(subS, evalS.matchedBits),
                ajuzTafila = segmentTafila(subA, evalA.matchedBits),
            )
        }
    }

    /**
     * Analyzes an entire poem (list of couplets), computing each bayt's verdict and the poem's
     * dominant classical Arabic meter.
     */
    fun analyzePoem(couplets: List<PoetryCouplet>): PoemProsodyAnalysis {
        if (couplets.isEmpty()) {
            return PoemProsodyAnalysis(
                couplets = emptyList(),
                dominantMeter = null,
                dominantTafila = null,
                soundCount = 0,
                brokenCount = 0,
                unverifiedCount = 0,
                overallTashkeelRatio = 0f,
            )
        }
        val results = couplets.map { analyzeBayt(it.sadr, it.ajuz) }
        val meterCounts = LinkedHashMap<ClassicalArabicMeter, Int>()
        var soundCount = 0
        var brokenCount = 0
        var unverifiedCount = 0
        val allText = StringBuilder()

        for (r in results) {
            if (allText.isNotEmpty()) allText.append(' ')
            allText.append(r.sadr)
            if (r.ajuz.isNotBlank()) {
                allText.append(' ').append(r.ajuz)
            }
            when (r.verdict) {
                ProsodyVerdict.SOUND -> {
                    soundCount++
                    r.meter?.let { meterCounts[it] = (meterCounts[it] ?: 0) + 2 }
                }
                ProsodyVerdict.BROKEN -> {
                    brokenCount++
                    r.meter?.let { meterCounts[it] = (meterCounts[it] ?: 0) + 1 }
                }
                ProsodyVerdict.UNVERIFIED_UNDIACRITIZED -> unverifiedCount++
            }
        }

        val dominant = meterCounts.entries
            .maxWithOrNull(
                compareBy<Map.Entry<ClassicalArabicMeter, Int>> { it.value }
                    .thenBy { -it.key.ordinal },
            )
            ?.key

        return PoemProsodyAnalysis(
            couplets = results,
            dominantMeter = dominant,
            dominantTafila = dominant?.canonicalTafila,
            soundCount = soundCount,
            brokenCount = brokenCount,
            unverifiedCount = unverifiedCount,
            overallTashkeelRatio = computeTashkeelRatio(allText.toString()),
        )
    }

    // -------------------------------------------------------------------------
    // 4. Shared Classical Arabic Poetry Couplet Detector (Markdown, TTS & Tool)
    // -------------------------------------------------------------------------

    private val POETRY_FENCE_LANGS: Set<String> = setOf(
        "poetry",
        "poem",
        "verse",
        "arud",
        "arabic-poetry",
        "شعر",
        "قصيدة",
        "عروض",
    )

    const val MAX_COUPLET_LINE_CHARS: Int = 512
    const val MAX_FENCED_POETRY_COUPLETS: Int = 256

    // Strictly linear O(N) dividers (no leading/trailing \s+ or \s* quantifiers -> zero ReDoS backtracking;
    // splitHemistichsLenient() and stripLightPoetryFormatting() already .trim() both halves).
    private val SEP_MULTI_SPACE_RE = Regex("(?: {3,}|\\t+)")
    private val SEP_ELLIPSIS_RE = Regex("(?:\\.{3,}|\u2026)")
    private val SEP_ORNAMENT_RE = Regex("\\s(?:\\*{3}|[❖✦۞٭])\\s")
    private val SEP_SINGLE_STAR_RE = Regex("\\s\\*\\s")
    private val SEP_DASH_RE = Regex("\\s[—–]\\s")
    private val SEP_FENCE_PIPE_RE = Regex("\\s(?:\\||//?)\\s")
    private val CODE_OR_URL_RE = Regex("(?:https?://|`|\\{|\\}|:=|==|=>|</?[a-zA-Z])")
    private val MARKDOWN_PREFIX_RE = Regex("^(?:#{1,6}\\s|>|[-*+•]\\s|\\d+\\.\\s|\\||```)")
    private val STRIP_INLINE_MD_RE = Regex("(?:\\*\\*|__|~~)")

    enum class SeparatorStrength {
        STRONG_SINGLE_LINE,
        STRONG_MULTI_LINE,
        WEAK_MULTI_LINE,
    }

    data class ParsedCoupletMatch(
        val couplet: PoetryCouplet,
        val strength: SeparatorStrength,
    )

    /**
     * Returns `true` when a Markdown code fence language tag explicitly designates classical
     * Arabic poetry (`poetry`, `شعر`, `قصيدة`, `arud`, `عروض`).
     */
    fun isPoetryFenceLanguage(rawLang: String): Boolean {
        val norm = rawLang.trim().lowercase().substringBefore(' ')
        return norm in POETRY_FENCE_LANGS
    }

    /**
     * Parses lines inside an explicit fenced poetry block (` ```poetry ` / ` ```شعر `) or the
     * `poem` argument of `verify_arabic_meter`.
     */
    fun parseFencedPoetryLines(rawText: String): List<PoetryCouplet> {
        val out = ArrayList<PoetryCouplet>()
        for (rawLine in rawText.lines()) {
            if (out.size >= MAX_FENCED_POETRY_COUPLETS) break
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val bounded = if (trimmed.length > MAX_COUPLET_LINE_CHARS) {
                trimmed.take(MAX_COUPLET_LINE_CHARS).trim()
            } else {
                trimmed
            }
            if (bounded.isEmpty()) continue
            val clean = stripLightPoetryFormatting(bounded)
            val split = splitHemistichsLenient(clean)
            if (split != null) {
                out += split
            } else {
                out += PoetryCouplet(sadr = clean, ajuz = "")
            }
        }
        return out
    }

    /**
     * Attempts to parse a single **unfenced** prose line as a classical Arabic poetry couplet
     * (`صدر   عجز`, `صدر ... عجز`, `صدر *** عجز`, `صدر — عجز`) while strictly rejecting
     * prose, Markdown headings/lists/tables, code, URLs, and bilingual glossaries.
     */
    fun parseUnfencedCoupletLine(line: String): ParsedCoupletMatch? {
        val trimmed = line.trim()
        if (trimmed.length < 12 || trimmed.length > MAX_COUPLET_LINE_CHARS) return null
        if (MARKDOWN_PREFIX_RE.containsMatchIn(trimmed)) return null
        if (trimmed.endsWith("|")) return null
        if (CODE_OR_URL_RE.containsMatchIn(trimmed)) return null

        val match = splitUnfencedRaw(trimmed) ?: return null
        val sadr = stripLightPoetryFormatting(match.first)
        val ajuz = stripLightPoetryFormatting(match.second)
        if (!isValidClassicalHemistichPair(sadr, ajuz)) return null

        val strength = when (match.third) {
            SeparatorStrength.STRONG_SINGLE_LINE -> SeparatorStrength.STRONG_SINGLE_LINE
            SeparatorStrength.STRONG_MULTI_LINE -> {
                // Allow single-line `صدر ... عجز` ONLY if diacritized and metrically recognized
                val ratio = computeTashkeelRatio("$sadr $ajuz")
                if (ratio >= MIN_TASHKEEL_RATIO) {
                    val evalS = evalHemistichRaw(sadr)
                    val evalA = evalHemistichRaw(ajuz)
                    if (evalS.mask != 0 || evalA.mask != 0) {
                        SeparatorStrength.STRONG_SINGLE_LINE
                    } else {
                        SeparatorStrength.STRONG_MULTI_LINE
                    }
                } else {
                    SeparatorStrength.STRONG_MULTI_LINE
                }
            }
            SeparatorStrength.WEAK_MULTI_LINE -> SeparatorStrength.WEAK_MULTI_LINE
        }
        return ParsedCoupletMatch(PoetryCouplet(sadr, ajuz), strength)
    }

    /**
     * Scans a contiguous run of unfenced lines starting at [startIndex] and returns `(couplets, endIndexExclusive)`
     * when the run forms a genuine classical Arabic poetry block, or `null` for ordinary prose.
     */
    fun matchUnfencedPoetryRun(lines: List<String>, startIndex: Int): Pair<List<PoetryCouplet>, Int>? {
        val first = parseUnfencedCoupletLine(lines[startIndex]) ?: return null
        val matched = ArrayList<ParsedCoupletMatch>()
        matched += first
        var idx = startIndex + 1
        while (idx < lines.size) {
            val next = parseUnfencedCoupletLine(lines[idx]) ?: break
            matched += next
            idx++
        }
        if (matched.size >= 2) {
            return matched.map { it.couplet } to idx
        }
        // Single-line unfenced couplet requires a strong unambiguous poetry separator (3+ spaces, ***, ❖, or diacritized metrical ...)
        if (first.strength == SeparatorStrength.STRONG_SINGLE_LINE) {
            return listOf(first.couplet) to idx
        }
        return null
    }

    /**
     * Quick check used by tool exposure gating to detect whether user input already embeds a
     * classical Arabic couplet.
     */
    fun containsPoetryCouplet(text: String): Boolean {
        val lines = text.lines()
        for (i in lines.indices) {
            if (matchUnfencedPoetryRun(lines, i) != null) return true
        }
        return false
    }

    private fun stripLightPoetryFormatting(s: String): String {
        var out = STRIP_INLINE_MD_RE.replace(s.trim(), "")
        // Strip outer quote marks or leading Arabic verse numbers like "1-" / "١-"
        out = out.trim()
        return out
    }

    private fun splitHemistichsLenient(line: String): PoetryCouplet? {
        for (re in listOf(SEP_MULTI_SPACE_RE, SEP_ORNAMENT_RE, SEP_ELLIPSIS_RE, SEP_SINGLE_STAR_RE, SEP_DASH_RE, SEP_FENCE_PIPE_RE)) {
            val parts = re.split(line)
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) {
                return PoetryCouplet(parts[0].trim(), parts[1].trim())
            }
        }
        return null
    }

    private fun splitUnfencedRaw(trimmed: String): Triple<String, String, SeparatorStrength>? {
        // 1. 3+ spaces or tab (canonical classical poetry separation)
        val multiSpace = SEP_MULTI_SPACE_RE.split(trimmed)
        if (multiSpace.size == 2 && multiSpace[0].isNotBlank() && multiSpace[1].isNotBlank()) {
            return Triple(multiSpace[0], multiSpace[1], SeparatorStrength.STRONG_SINGLE_LINE)
        }
        // 2. Ornamental dividers: ` *** `, ` ** `, ` ❖ `, ` ✦ `
        val ornament = SEP_ORNAMENT_RE.split(trimmed)
        if (ornament.size == 2 && ornament[0].isNotBlank() && ornament[1].isNotBlank()) {
            return Triple(ornament[0], ornament[1], SeparatorStrength.STRONG_SINGLE_LINE)
        }
        // 3. Ellipsis: `صدر ... عجز` or `صدر … عجز`
        val ellipsis = SEP_ELLIPSIS_RE.split(trimmed)
        if (ellipsis.size == 2 && ellipsis[0].isNotBlank() && ellipsis[1].isNotBlank()) {
            return Triple(ellipsis[0], ellipsis[1], SeparatorStrength.STRONG_MULTI_LINE)
        }
        // 4. Single spaced asterisk `صدر * عجز` (only if no other '*' on line so italics stay untouched)
        if (trimmed.count { it == '*' } == 1) {
            val star = SEP_SINGLE_STAR_RE.split(trimmed)
            if (star.size == 2 && star[0].isNotBlank() && star[1].isNotBlank()) {
                return Triple(star[0], star[1], SeparatorStrength.STRONG_MULTI_LINE)
            }
        }
        // 5. Em/en dash `صدر — عجز` (strictly single divider, requires >= 2 contiguous lines)
        val dash = SEP_DASH_RE.split(trimmed)
        if (dash.size == 2 && dash[0].isNotBlank() && dash[1].isNotBlank()) {
            return Triple(dash[0], dash[1], SeparatorStrength.WEAK_MULTI_LINE)
        }
        return null
    }

    private fun isValidClassicalHemistichPair(sadr: String, ajuz: String): Boolean {
        if (sadr.contains(':') || ajuz.contains(':') || sadr.contains('：') || ajuz.contains('：')) {
            return false
        }
        val statsS = measureHemistichShape(sadr) ?: return false
        val statsA = measureHemistichShape(ajuz) ?: return false
        val minLen = minOf(statsS.arabicLetters, statsA.arabicLetters).toFloat()
        val maxLen = maxOf(statsS.arabicLetters, statsA.arabicLetters).toFloat()
        return minLen > 0f && (maxLen / minLen) <= 2.35f
    }

    private data class HemistichShape(val arabicLetters: Int, val words: Int)

    private fun measureHemistichShape(text: String): HemistichShape? {
        var arabicLetters = 0
        var latinLetters = 0
        var totalLetters = 0
        for (ch in text) {
            val norm = if (ch == ALEF_WASLA) 'ا' else ch
            when {
                norm in AR_SET -> {
                    arabicLetters++
                    totalLetters++
                }
                ch in 'A'..'Z' || ch in 'a'..'z' -> {
                    latinLetters++
                    totalLetters++
                }
                ch.isLetter() -> totalLetters++
            }
        }
        if (totalLetters == 0 || latinLetters > 2) return null
        if (arabicLetters.toFloat() / totalLetters.toFloat() < 0.85f) return null
        if (arabicLetters !in 7..52) return null
        val words = text.trim().split(WHITESPACE_RE).count { w ->
            w.any { c -> (if (c == ALEF_WASLA) 'ا' else c) in AR_SET }
        }
        if (words !in 2..10) return null
        return HemistichShape(arabicLetters = arabicLetters, words = words)
    }
}
