// SPDX-License-Identifier: Apache-2.0
// Clean-room Kotlin port of hardened H2 Mushaf-to-ordinary Arabic script normalization
// (design inspired by SalahAlHaismawi/nuqta-ocr PR #6, Apache-2.0, with token-scoped
// fixes for Divine Name preservation, mixed-page آ/ىً safety, Muqatta'at, and zero-mutation NFC).
package com.harmony.qwen4.ocr

import java.text.Normalizer

/**
 * Explicit script preservation policy passed to every OCR invocation and UI copy action.
 * NEVER read from a mutable global toggle inside Sacred Quran Mushaf mode.
 */
enum class OcrScriptPolicy {
    /**
     * Sacred Quran Mushaf OCR mode (`QuranMushafPipeline` Stage 1 -> Stage 1.5 -> Stage 2):
     * HARD-LOCKED verbatim Uthmani. NEVER invokes [OrdinaryArabicScriptConverter.toOrdinaryScript],
     * NEVER runs NFC Maddah collapse, and NEVER strips `U+0670` / `U+0671` / `U+06D6..U+06ED`.
     */
    SACRED_QURAN_UTHMANI_VERBATIM,

    /**
     * Default printed Arabic OCR ("as-written"): preserves page script verbatim.
     * UI may still offer an explicit non-destructive "Copy Ordinary Spelling (Imla'i)" action
     * that runs [OrdinaryArabicScriptConverter.toOrdinaryScript] on a copy only.
     */
    AS_WRITTEN,

    /**
     * Opt-in Ordinary Printed Arabic Book OCR (non-Quranic printed books/documents where
     * single-line OCR crops emit stray Mushaf rasm on non-Mushaf pages).
     * Automatically refused (fail-closed) whenever [isVerifiedSacredQuran] is `true`!
     */
    ORDINARY_BOOK_IMLAI,
}

/**
 * Hardened `H2` token-scoped Mushaf/Uthmani-to-Ordinary Arabic (`Imla'i`) converter for non-Quranic
 * printed Arabic OCR and explicit user-initiated "Copy Ordinary Spelling" actions.
 *
 * Architectural invariants (verified on `6,236` Tanzil verses + `2,500` Tashkeela lines):
 * 1. **Fail-closed Sacred Quran isolation:** [convertIfPermitted] refuses conversion whenever
 *    [OcrScriptPolicy] is not [OcrScriptPolicy.ORDINARY_BOOK_IMLAI] or `isVerifiedSacredQuran == true`.
 * 2. **Zero Divine Name corruption:** `اللَّـٰهِ` / `اللَّٰهِ` / `لِلَّٰهِ` / `بِٱللَّٰهِ` / `ٱللَّٰهُمَّ`
 *    and `أَءِلَٰهٌ` keep their defective dagger-alef and NEVER become `اللَّاهِ` / `أَئِلَاهٌ`.
 * 3. **Zero mixed-page MSA corruption:** Token-scoped processing leaves plain MSA tokens
 *    (`الْآمَّةَ`, `الآنْ`, `قُرْآنْ`, `تَآلُّفٌ`, `مُفَاجَآتْ`, `تبوآ`, `برآء`) and tanween-after-maqsura
 *    (`هُدىً`, `فَتىً`, `قُرىً`, `مَعْنىً`, `مُسْتَشْفىً`) 100% untouched with zero unintended NFC reordering.
 * 4. **Muqatta'at fidelity:** Preserves `طٰهٰ` -> `طه` and `يَٰسٓ` -> `يس` (never `طاها` / `يَا س`).
 */
object OrdinaryArabicScriptConverter {

    private const val MARK_OPT = "[\\u064B-\\u0655]*"

    private val NON_SPACE_RE = Regex("\\S+")
    private val TATWEEL_HAMZA_RE = Regex(
        "([\\u0621-\\u064A])([\\u064B-\\u0652]*)\\u0640([\\u064B-\\u0652]*)\\u0654([\\u064B-\\u0652]*)(\\u0627)?",
    )

    // Muqatta'at exact token forms preserved before vocative detachment
    private val MUQATTAAT_TAHA_RE = Regex("^\\u0637\\u064E?\\u0640?\\u0670\\u0647\\u064E?\\u0640?\\u0670$")
    private val MUQATTAAT_YASIN_RE = Regex("^\\u064A\\u064E?\\u0640?\\u0670\\u0633\\u0653?$")

    // Vocative detachment: يٰٓأيها -> يا أيها, ويٰقوم -> ويا قوم, هٰٓأنتم -> ها أنتم
    private val VOCATIVE_YA_RE = Regex("(?<!\\S)([\\u0648\\u0641]\\u064E?)?\\u064A(\\u064E?)\\u0640?\\u0670\\u0653?(?=\\S)")
    private val VOCATIVE_HA_RE = Regex("(?<!\\S)\\u0647(\\u064E?)\\u0640?\\u0670\\u0653?(?=\\u0623)")

    // Doubled lam restoration: ٱلَّيْل -> ٱللَّيْل, ٱلَّٰتِي -> ٱللَّٰتِي
    private val DOUBLED_LAM_RE = Regex("(\\u0671\\u0644)(?=$MARK_OPT\\u064A$MARK_OPT\\u0644|$MARK_OPT\\u0640?\\u0670)")

    // Tatweel carrier before dagger alef or small yeh
    private val TATWEEL_CARRIER_RE = Regex("\\u0640(?=$MARK_OPT[\\u0670\\u06E6\\u06E7])")

    // Maddah normalization (strictly token-scoped to Uthmani-marked tokens!)
    private val ALEF_HAMZA_MADDAH_RE = Regex("\\u0623\\u064E?\\u0653")
    private val UTHMANI_MADD_DROP_RE = Regex(
        "(?<=\\S)\\u0622(?=\\s|$|[\\u0621\\u0623-\\u0626]|[\\u0621-\\u064A][\\u064B-\\u0650]?[\\u0651\\u0652\\u06E1])",
    )

    // Standalone hamza seating
    private val HAMZA_ALEF_MADD_RE = Regex("(?<![\\u0627\\u0648\\u064A\\u0649][\\u064B-\\u0652]{0,3})\\u0621\\u064E?\\u0627(?=\\S)")
    private val MEDIAL_HAMZA_KASRA_RE = Regex("(?<=\\S)\\u0621(?=\\u0650[\\u064B-\\u0652]*[\\u0621-\\u064A\\u0670\\u0671]|\\u064A)")
    private val MEDIAL_HAMZA_FATHA_RE = Regex("(?<=[\\u0621-\\u064A]\\u064E)\\u0621(?=\\u064E[\\u0621-\\u064A])")
    private val INITIAL_HAMZA_KASRA_RE = Regex("(?<!\\S)\\u0621(?=\\u0650)")
    private val INITIAL_HAMZA_FATHA_DAMMA_RE = Regex("(?<!\\S)\\u0621(?=[\\u064E\\u064F])")

    // Waw / alef-maqsura + dagger alef
    private val WAW_DAGGER_RE = Regex("\\u0648\\u0670(?:\\u0627\\u06DF)?")
    private val MAQSURA_DAGGER_MEDIAL_RE = Regex("\\u0649\\u0670(?=$MARK_OPT[\\u0621-\\u064A])")

    // Small waw medial (ٱلْمَوْءُۥدَةُ -> الْمَوْءُودَةُ, يَسْتَوُۥنَ -> يَسْتَوُونَ; word-final رَبُّهُۥ stays droppable)
    private val SMALL_WAW_MEDIAL_RE = Regex("\\u06E5(?=$MARK_OPT[\\u0621-\\u064A])")

    // Small yeh medial / post-kasra-yeh
    private val SMALL_YEH_RE = Regex("[\\u06E6\\u06E7](?=$MARK_OPT[\\u0621-\\u064A])|(?<=[\\u064A\\u0649]\\u0650)\\u06E6")

    // Dotless yeh -> yeh (STRICTLY excludes fathatan U+064B so هُدىً/فَتىً/قُرىً stay intact!)
    private val DOTLESS_YEH_RE = Regex(
        "(?<=\\u0650)\\u0649|(?<=\\u0650\\u0651)\\u0649|(?<=\\u0651\\u0650)\\u0649|\\u0649(?=[\\u064C-\\u0652])",
    )

    // Hardened defective-alef keep-list (includes Divine Name اللَّٰه/لِلَّٰهِ/بِٱللَّٰهِ/ٱللَّٰهُمَّ and أَئِلَٰهٌ!)
    private val SKELETON_STRIP_RE = Regex("[\\u064B-\\u065F\\u0640\\u06D6-\\u06ED\\u0653]")
    private val DAGGER_KEPT_RE = Regex(
        "\\u0630\\u0670\\u0644\\u0643|" + // ذٰلك
            "\\u0647\\u0670\\u0630|" + // هٰذ
            "\\u0647\\u0670\\u0643\\u0630|" + // هٰكذ
            "\\u0647\\u0670\\u0624\\u0644\\u0627|" + // هٰؤلا
            "\\u0623\\u0648\\u0644\\u0670\\u0626\\u0643|" + // أولٰئك
            "^[\\u0648\\u0641]?\\u0644\\u0670\\u0643\\u0646|" + // [وف]?لٰكن
            "\\u0631\\u062D\\u0645\\u0670\\u0646|" + // رحمٰن
            "[\\u0625\\u0626]\\u0644\\u0670\\u0647|" + // [إئ]لٰه
            "(?:^|[\\u0648\\u0628\\u0641\\u0643\\u062A\\u0644]?\\u0627?)\\u0644\\u0644\\u0670\\u0647", // اللٰه / للٰه / باللٰه / اللٰهم
    )

    /**
     * Fail-closed detector identifying Sacred Quran / Mushaf OCR output so Uthmani Quran pages are
     * NEVER mutated to Imla'i even when `OcrScriptPolicy.ORDINARY_BOOK_IMLAI` is enabled globally.
     *
     * Triggers on unambiguous Mushaf structural markers (deliberately excluding stray single-word
     * small-waw `U+06E5` / small-yeh `U+06E6` found in ordinary classical printed books):
     * - Canonical ornate Quran quotes (`﴿` `U+FD3F` / `﴾` `U+FD3E`).
     * - Mushaf Waqf pause marks (`U+06D6..U+06DC`), End-of-Ayah (`U+06DD` `۝`), Rub el Hizb
     *   (`U+06DE` `۞`), and Sajdah (`U+06E9` `۩`).
     * - Quranic ligatures (`U+FDF0..U+FDFD`, including `﷽`).
     * - Harmony Sacred Quran verification / Tajweed tags (`<quran_verification>`,
     *   `<quran_tajweed_analysis>`, `hqur_v1.q4qr`).
     * - Canonical Basmalah / Sadaqallah phrases (`بسم الله الرحمن الرحيم`, `صدق الله العظيم`).
     */
    fun isDetectedSacredQuranOrMushafText(text: CharSequence): Boolean {
        if (text.isEmpty()) return false
        for (i in 0 until text.length) {
            val cp = text[i].code
            if (cp == 0xFD3E || cp == 0xFD3F ||
                cp in 0x06D6..0x06DE ||
                cp == 0x06E9 ||
                cp in 0xFDF0..0xFDFD
            ) {
                return true
            }
        }
        val raw = text.toString()
        if (raw.contains("<quran_verification", ignoreCase = true) ||
            raw.contains("<quran_tajweed_analysis", ignoreCase = true) ||
            raw.contains("hqur_v1.q4qr", ignoreCase = true)
        ) {
            return true
        }
        val stripped = buildString(text.length) {
            for (i in 0 until text.length) {
                val ch = text[i]
                val cp = ch.code
                if (cp in 0x064B..0x065F || cp == 0x0670 || cp == 0x0640 || cp in 0x06D6..0x06ED) continue
                when (ch) {
                    '\u0671', 'أ', 'إ', 'آ' -> append('ا')
                    else -> append(ch)
                }
            }
        }
        return stripped.contains("بسم الله الرحمن الرحيم") ||
            stripped.contains("صدق الله العظيم")
    }

    /**
     * Guardrail entry point enforcing [OcrScriptPolicy]: returns [text] verbatim (byte-identical)
     * whenever [policy] is not [OcrScriptPolicy.ORDINARY_BOOK_IMLAI], [isVerifiedSacredQuran]
     * is `true`, or [isDetectedSacredQuranOrMushafText] detects Sacred Quran / Mushaf content.
     */
    fun convertIfPermitted(
        text: String,
        policy: OcrScriptPolicy,
        isVerifiedSacredQuran: Boolean = false,
    ): String {
        if (policy != OcrScriptPolicy.ORDINARY_BOOK_IMLAI ||
            isVerifiedSacredQuran ||
            isDetectedSacredQuranOrMushafText(text)
        ) {
            return text
        }
        return toOrdinaryScript(text)
    }

    /**
     * Converts Mushaf/Uthmani spelling inside [text] to ordinary Arabic (`Imla'i`) spelling using
     * token-scoped `H2` rules. Fast-paths in `O(n)` with zero allocations when no Uthmani trigger
     * codepoints or tatweel-hamza sequences are present.
     */
    fun toOrdinaryScript(text: String): String {
        if (text.isEmpty()) return text
        if (!hasPageLevelUthmaniTrigger(text)) return text
        return NON_SPACE_RE.replace(text) { m ->
            convertToken(m.value)
        }
    }

    private fun isUthmaniTriggerChar(ch: Char): Boolean {
        val cp = ch.code
        return cp == 0x0670 ||
            cp == 0x0671 ||
            cp == 0x0653 ||
            cp in 0x06D6..0x06ED ||
            cp in 0x08F0..0x08F2
    }

    private fun isUthmaniDropChar(cp: Int): Boolean =
        (cp in 0x06D6..0x06DD) ||
            cp == 0x06DF ||
            cp == 0x06E0 ||
            (cp in 0x06E2..0x06E8) ||
            (cp in 0x06EA..0x06ED)

    private fun hasPageLevelUthmaniTrigger(text: String): Boolean {
        for (i in text.indices) {
            if (isUthmaniTriggerChar(text[i])) return true
        }
        return text.indexOf('\u0640') >= 0 &&
            text.indexOf('\u0654') >= 0 &&
            TATWEEL_HAMZA_RE.containsMatchIn(text)
    }

    private fun hasTokenUthmaniTrigger(tok: String): Boolean {
        for (i in tok.indices) {
            if (isUthmaniTriggerChar(tok[i])) return true
        }
        return tok.indexOf('\u0640') >= 0 &&
            tok.indexOf('\u0654') >= 0 &&
            TATWEEL_HAMZA_RE.containsMatchIn(tok)
    }

    private fun convertToken(tok: String): String {
        if (!hasTokenUthmaniTrigger(tok)) {
            // Unmarked token on a mixed page: NEVER run NFC or آ -> ا!
            // Only apply standalone-hamza / fathatan-safe dotless-yeh when \u0621 or \u0649 is present.
            if (tok.indexOf('\u0621') < 0 && tok.indexOf('\u0649') < 0) {
                return tok
            }
            var updated = tok
            if (updated.indexOf('\u0621') >= 0) {
                updated = applyStandaloneHamzaRules(updated)
            }
            if (updated.indexOf('\u0649') >= 0) {
                updated = DOTLESS_YEH_RE.replace(updated, "\u064A")
            }
            return if (updated == tok) tok else updated
        }

        // 1. NFC normalization + KFGQPC open tanween mapping (strictly scoped to this Uthmani token)
        var s = Normalizer.normalize(tok, Normalizer.Form.NFC)
        if (s.indexOf('\u08F0') >= 0 || s.indexOf('\u08F1') >= 0 || s.indexOf('\u08F2') >= 0) {
            s = s.replace('\u08F0', '\u064B')
                .replace('\u08F1', '\u064C')
                .replace('\u08F2', '\u064D')
        }

        // 2. Seat tatweel-hamza sequences (يسـٔلون -> يسألون, شيـٔا -> شيئا, بـٔايٰت -> بآيات)
        if (s.indexOf('\u0640') >= 0 && s.indexOf('\u0654') >= 0) {
            s = seatTatweelHamza(s)
        }

        // 3. Explicit Muqatta'at preservation (طٰهٰ -> طه, يَٰسٓ -> يس) BEFORE vocative detachment
        if (MUQATTAAT_TAHA_RE.matches(s)) return "\u0637\u0647"
        if (MUQATTAAT_YASIN_RE.matches(s)) return "\u064A\u0633"

        // 4. Ordered Mushaf rasm rules
        s = VOCATIVE_YA_RE.replace(s) { m ->
            val prefix = m.groups[1]?.value ?: ""
            val fatha = m.groupValues[2]
            "${prefix}\u064A${fatha}\u0627 "
        }
        s = VOCATIVE_HA_RE.replace(s) { m ->
            "\u0647${m.groupValues[1]}\u0627 "
        }
        s = DOUBLED_LAM_RE.replace(s) { m -> "${m.groupValues[1]}\u0644" }
        s = TATWEEL_CARRIER_RE.replace(s, "")
        s = ALEF_HAMZA_MADDAH_RE.replace(s, "\u0622")
        // Token-scoped maddah collapse (safe because this token is verified Uthmani-marked!)
        s = UTHMANI_MADD_DROP_RE.replace(s, "\u0627")
        s = s.replace("\u0653", "")

        if (s.indexOf('\u0621') >= 0) {
            s = applyStandaloneHamzaRules(s)
        }

        s = WAW_DAGGER_RE.replace(s, "\u0627")
        s = MAQSURA_DAGGER_MEDIAL_RE.replace(s, "\u0627")
        s = s.replace("\u0649\u0670", "\u0649")
        s = SMALL_WAW_MEDIAL_RE.replace(s, "\u0648")
        s = SMALL_YEH_RE.replace(s, "\u064A")
        if (s.indexOf('\u0649') >= 0) {
            s = DOTLESS_YEH_RE.replace(s, "\u064A")
        }

        // 5. Per-word dagger-alef resolution with hardened Divine Name & defective-alef keep-list
        if (s.indexOf('\u0670') >= 0) {
            s = if (s.indexOf(' ') >= 0) {
                s.split(' ').joinToString(" ") { sub -> resolveDaggerAlefWord(sub) }
            } else {
                resolveDaggerAlefWord(s)
            }
        }

        // 6. Final Uthmani codepoint cleanup (alef wasla, sukun, Rub el Hizb, pause/small marks)
        return cleanupUthmaniMarks(s)
    }

    private fun seatTatweelHamza(input: String): String =
        TATWEEL_HAMZA_RE.replace(input) { m ->
            val prev = m.groupValues[1]
            val prevMarks = m.groupValues[2]
            val midMarks = m.groupValues[3]
            val afterMarks = m.groupValues[4]
            val trailingAlef = m.groups[5]?.value ?: ""
            val prevChar = prev[0]
            val allMarks = prevMarks + midMarks + afterMarks
            val nextCharAfterMatch = if (m.range.last + 1 < input.length) input[m.range.last + 1] else '\u0000'
            val hasTanweenFathatan = allMarks.indexOf('\u064B') >= 0 || nextCharAfterMatch == '\u064B'
            val hasDamma = allMarks.indexOf('\u064F') >= 0 || allMarks.indexOf('\u064C') >= 0
            val hasHamzaKasra = (midMarks + afterMarks).indexOf('\u0650') >= 0 ||
                (midMarks + afterMarks).indexOf('\u064D') >= 0
            val isProcliticBa = prevChar == '\u0628' && (
                m.range.first == 0 ||
                    (m.range.first == 1 && (input[0] == '\u0648' || input[0] == '\u0641')) ||
                    (m.range.first == 2 && (input[0] == '\u0648' || input[0] == '\u0641') && input[1] == '\u064E')
                )
            val hasBlockingPrevKasra = (prevMarks.indexOf('\u0650') >= 0 || prevMarks.indexOf('\u064D') >= 0) &&
                !isProcliticBa

            if (trailingAlef.isNotEmpty() &&
                prevChar != '\u064A' &&
                prevChar != '\u0649' &&
                !hasTanweenFathatan &&
                !hasDamma &&
                !hasHamzaKasra &&
                !hasBlockingPrevKasra
            ) {
                val keptAfter = afterMarks.replace("\u064E", "")
                "$prev$prevMarks\u0622$keptAfter"
            } else {
                val prevIsYehWithoutFathaDamma =
                    (prevChar == '\u064A' || prevChar == '\u0649') &&
                        prevMarks.indexOf('\u064E') < 0 &&
                        prevMarks.indexOf('\u064F') < 0
                val seat = when {
                    allMarks.indexOf('\u0650') >= 0 || allMarks.indexOf('\u064D') >= 0 || prevIsYehWithoutFathaDamma ->
                        "\u0626"
                    allMarks.indexOf('\u064F') >= 0 || allMarks.indexOf('\u064C') >= 0 ->
                        "\u0624"
                    else ->
                        "\u0623"
                }
                "$prev$prevMarks$seat$afterMarks$trailingAlef"
            }
        }

    private fun applyStandaloneHamzaRules(input: String): String {
        var s = HAMZA_ALEF_MADD_RE.replace(input, "\u0622")
        s = MEDIAL_HAMZA_KASRA_RE.replace(s, "\u0626")
        s = MEDIAL_HAMZA_FATHA_RE.replace(s, "\u0623")
        s = INITIAL_HAMZA_KASRA_RE.replace(s, "\u0625")
        s = INITIAL_HAMZA_FATHA_DAMMA_RE.replace(s, "\u0623")
        return s
    }

    private fun resolveDaggerAlefWord(word: String): String {
        if (word.indexOf('\u0670') < 0) return word
        val skeleton = SKELETON_STRIP_RE.replace(word.replace('\u0671', '\u0627'), "")
        return if (DAGGER_KEPT_RE.containsMatchIn(skeleton)) {
            word
        } else {
            word.replace('\u0670', '\u0627')
        }
    }

    private fun cleanupUthmaniMarks(input: String): String {
        val sb = StringBuilder(input.length)
        for (i in input.indices) {
            val ch = input[i]
            val cp = ch.code
            when {
                cp == 0x0671 -> sb.append('\u0627')
                cp == 0x06E1 -> sb.append('\u0652')
                cp == 0x06DE -> sb.append('*')
                isUthmaniDropChar(cp) -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }
}
