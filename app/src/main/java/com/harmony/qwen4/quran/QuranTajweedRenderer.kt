// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.quran

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.pow

/**
 * Supported visual themes for Harmony's 8-color algorithmic Tajweed renderer.
 */
enum class TajweedPaletteTheme(val wire: String) {
    LIGHT("light"),
    DARK("dark"),
    SEPIA("sepia"),
    ;

    companion object {
        fun fromWire(raw: String?): TajweedPaletteTheme = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "dark" -> DARK
            "sepia" -> SEPIA
            else -> LIGHT
        }
    }
}

/**
 * Clean-room 8-color Light / Dark / Sepia Tajweed bucket palette covering all 18+ classical
 * Hafs 'an 'Asim Tajweed rules emitted by `q4_quran_tajweed` (including `tafkhim`).
 */
enum class TajweedColorBucket(
    val key: String,
    val labelEn: String,
    val labelAr: String,
    val lightColor: Color,
    val darkColor: Color,
    val sepiaColor: Color,
) {
    EDGHAM(
        key = "edgham",
        labelEn = "Silent letter",
        labelAr = "الحرف الساكن",
        lightColor = Color(0xFF59606D),
        darkColor = Color(0xFF9CA3AF),
        sepiaColor = Color(0xFF57534E),
    ),
    MAD_2(
        key = "mad-2",
        labelEn = "Normal madd (2)",
        labelAr = "مدّ حركتان",
        lightColor = Color(0xFF7D5A00),
        darkColor = Color(0xFFFFC1E0),
        sepiaColor = Color(0xFF735100),
    ),
    MAD_2_4_6(
        key = "mad-2-4-6",
        labelEn = "Separated madd (2/4/6)",
        labelAr = "المد المنفصل (2 / 4 / 6 حركات)",
        lightColor = Color(0xFFAD4300),
        darkColor = Color(0xFFFF8E3B),
        sepiaColor = Color(0xFFA33E00),
    ),
    MAD_4_5(
        key = "mad-4-5",
        labelEn = "Connected madd (4/5)",
        labelAr = "المد المتصل (4 أو 5 حركات)",
        lightColor = Color(0xFFC40000),
        darkColor = Color(0xFFFF6B9D),
        sepiaColor = Color(0xFFB80014),
    ),
    MAD_6(
        key = "mad-6",
        labelEn = "Necessary madd (6)",
        labelAr = "المد اللازم (6 حركات)",
        lightColor = Color(0xFF990000),
        darkColor = Color(0xFFFF5C6C),
        sepiaColor = Color(0xFF930016),
    ),
    EKHFA(
        key = "ekhfa",
        labelEn = "Ghunna/ikhfa'",
        labelAr = "غنة / إخفاء",
        lightColor = Color(0xFF007A00),
        darkColor = Color(0xFF26B55D),
        sepiaColor = Color(0xFF006E00),
    ),
    QALQALA(
        key = "qalqala",
        labelEn = "Qalqala (echo)",
        labelAr = "قلقلة",
        lightColor = Color(0xFF006699),
        darkColor = Color(0xFF00DEFF),
        sepiaColor = Color(0xFF005F8F),
    ),
    TAFKHIM(
        key = "tafkhim",
        labelEn = "Tafkhim (heavy)",
        labelAr = "تفخيم الصوت",
        lightColor = Color(0xFF3F48E6),
        darkColor = Color(0xFF5BA4FF),
        sepiaColor = Color(0xFF134FE1),
    ),
    ;

    fun colorFor(theme: TajweedPaletteTheme): Color = when (theme) {
        TajweedPaletteTheme.LIGHT -> lightColor
        TajweedPaletteTheme.DARK -> darkColor
        TajweedPaletteTheme.SEPIA -> sepiaColor
    }

    companion object {
        private val BY_KEY: Map<String, TajweedColorBucket> = entries.associateBy { it.key }

        fun fromKey(rawKey: String?): TajweedColorBucket? {
            if (rawKey.isNullOrBlank()) return null
            val norm = rawKey.trim().lowercase(Locale.ROOT).replace('_', '-')
            return BY_KEY[norm]
        }

        /**
         * Maps any fine-grained `q4_quran_tajweed` rule code (or legacy QUL/QF HTML class such as
         * `qalaqah` / `ikhafa`) into its 8-color Mushaf Tajweed bucket.
         * Returns `null` for neutral uncolored rulings (e.g., `izhar_*`, `lam_qamariyyah`, `ra_tarqeeq`).
         */
        fun fromRuleCode(ruleCode: String?, colorBucketHint: String? = null): TajweedColorBucket? {
            fromKey(colorBucketHint)?.let { return it }
            if (ruleCode.isNullOrBlank()) return null
            val norm = ruleCode.trim().lowercase(Locale.ROOT).replace('-', '_')
            fromKey(norm)?.let { return it }
            return when (norm) {
                // Silent / non-ghunnah assimilation -> edgham
                "edgham",
                "ham_wasl",
                "hamzat_wasl",
                "alif_wasla",
                "slnt",
                "silent",
                "silent_letter",
                "silent_alif",
                "silent_waw",
                "laam_shamsiyah",
                "lam_shamsiyyah",
                "lam_shamsiyah",
                "idgham_no_ghunnah",
                "idgham_wo_ghunnah",
                "idgham_bila_ghunnah",
                "idgham_mutajanisayn",
                "idgham_mutaqaribayn",
                "idgham_mutamathilayn",
                -> EDGHAM

                // Normal 2-harakah Madd -> mad-2
                "mad_2",
                "madda_normal",
                "mad_tabii",
                "madd_tabii",
                "mad_tamkeen",
                "madd_tamkeen",
                "dagger_alif",
                "mad_silah_sughra",
                "madd_silah_sughra",
                "mad_badal",
                "madd_badal",
                "mad_iwad",
                "madd_iwad",
                "mad_harfi_2",
                "small_waw_mad",
                "small_ya_mad",
                -> MAD_2

                // Separated / permissible 2/4/6 Madd -> mad-2-4-6
                "mad_2_4_6",
                "madda_permissible",
                "mad_munfasil",
                "madd_munfasil",
                "madda_obligatory_monfasel",
                "mad_silah_kubra",
                "madd_silah_kubra",
                "mad_arid",
                "madd_arid",
                "mad_arid_lil_sukun",
                "mad_arid_lissukun",
                "mad_leen",
                "madd_leen",
                "mad_lin",
                "madd_lin",
                -> MAD_2_4_6

                // Connected obligatory 4-5 Madd -> mad-4-5
                "mad_4_5",
                "mad_muttasil",
                "madd_muttasil",
                "madda_obligatory",
                "madda_obligatory_mottasel",
                -> MAD_4_5

                // Necessary 6-harakah Madd -> mad-6
                "mad_6",
                "mad_lazim",
                "madd_lazim",
                "mad_lazim_kalimi",
                "mad_lazim_harfi",
                "mad_farq",
                "madd_farq",
                "madda_necessary",
                -> MAD_6

                // Ghunnah / Ikhfa' / Iqlab / Idgham bi-Ghunnah -> ekhfa
                "ekhfa",
                "ghunnah",
                "ghunnah_mushaddadah",
                "ghunnah_mushaddad",
                "ikhfa",
                "ikhafa",
                "ikhfa_haqiqi",
                "ikhfa_shafawi",
                "ikhafa_shafawi",
                "iqlab",
                "idgham_ghunnah",
                "idgham_bi_ghunnah",
                "idgham_shafawi",
                -> EKHFA

                // Qalqalah (echo) -> qalqala
                "qalqala",
                "qalqalah",
                "qalaqah",
                "qalqalah_sughra",
                "qalqalah_kubra",
                "qalqalah_akbar",
                -> QALQALA

                // Tafkhim (heavy articulation) -> tafkhim
                "tafkhim",
                "tafkheem",
                "ra_tafkheem",
                "ra_tafkhim",
                "ra_tafkheem_waqf",
                "ra_tafkhim_waqf",
                "lam_jalalah_tafkheem",
                "lam_jalalah_tafkhim",
                "istila",
                "isti_la",
                -> TAFKHIM

                else -> null
            }
        }
    }
}

/**
 * Single deterministic Tajweed span emitted by C11 `q4_quran_tajweed` using UTF-8 byte offsets
 * `[byteStart, byteEnd)` into the analyzed Uthmani UTF-8 string.
 */
@Immutable
data class QuranTajweedByteSpan(
    val ruleCode: String,
    val byteStart: Int,
    val byteEnd: Int,
    val colorBucket: String = "",
    val nameAr: String = "",
    val nameEn: String = "",
    val wordIndex: Int = 0,
    val harakatMin: Int = 0,
    val harakatMax: Int = 0,
) {
    fun resolveBucket(): TajweedColorBucket? = TajweedColorBucket.fromRuleCode(ruleCode, colorBucket)
}

/**
 * Pure-Kotlin algorithmic 8-color Tajweed Compose `AnnotatedString` renderer converting C11
 * `q4_quran_tajweed` UTF-8 byte spans cleanly into exact UTF-16 `Char` spans (verified with
 * multi-byte Arabic UTF-8, 3-byte open Tanween/ornate parens, and 4-byte UTF-16 surrogate pairs).
 */
object QuranTajweedRenderer {

    /**
     * Builds an O(N) lookup table mapping every UTF-8 byte offset `0..utf8ByteLength` to its
     * exact UTF-16 `Char` index in [text].
     *
     * Any byte offset landing on a UTF-8 continuation byte snaps cleanly to the start of its
     * enclosing Unicode scalar value so surrogate pairs are NEVER split.
     */
    fun buildUtf8ByteToUtf16StartMap(text: String): IntArray {
        var totalUtf8Bytes = 0
        var idx = 0
        val len = text.length
        while (idx < len) {
            val cp = text.codePointAt(idx)
            totalUtf8Bytes += utf8LengthOfCodePoint(cp)
            idx += Character.charCount(cp)
        }
        val map = IntArray(totalUtf8Bytes + 1)
        var byteOffset = 0
        idx = 0
        while (idx < len) {
            val cp = text.codePointAt(idx)
            val charCount = Character.charCount(cp)
            val u8Len = utf8LengthOfCodePoint(cp)
            for (k in 0 until u8Len) {
                map[byteOffset + k] = idx
            }
            byteOffset += u8Len
            idx += charCount
        }
        map[totalUtf8Bytes] = len
        return map
    }

    /**
     * Builds an O(N) lookup table mapping every UTF-8 byte offset `0..utf8ByteLength` to the
     * exclusive UTF-16 `Char` end index for a span ending at that byte offset.
     *
     * Exact codepoint boundaries map to the boundary itself; any mid-codepoint continuation byte
     * rounds up to the end of that full codepoint (preventing split surrogate pairs).
     */
    fun buildUtf8ByteToUtf16EndMap(text: String): IntArray {
        var totalUtf8Bytes = 0
        var idx = 0
        val len = text.length
        while (idx < len) {
            val cp = text.codePointAt(idx)
            totalUtf8Bytes += utf8LengthOfCodePoint(cp)
            idx += Character.charCount(cp)
        }
        val map = IntArray(totalUtf8Bytes + 1)
        var byteOffset = 0
        idx = 0
        while (idx < len) {
            val cp = text.codePointAt(idx)
            val charCount = Character.charCount(cp)
            val u8Len = utf8LengthOfCodePoint(cp)
            map[byteOffset] = idx
            val nextCharIdx = idx + charCount
            for (k in 1 until u8Len) {
                map[byteOffset + k] = nextCharIdx
            }
            byteOffset += u8Len
            idx = nextCharIdx
        }
        map[totalUtf8Bytes] = len
        return map
    }

    /**
     * Maps a single UTF-8 byte span `[byteStart, byteEnd)` to an exact UTF-16 `[start, endExclusive)`
     * `IntRange` (inclusive end = `endExclusive - 1`) inside [text], or `null` if invalid/empty.
     */
    fun mapUtf8SpanToUtf16Range(
        text: String,
        byteStart: Int,
        byteEnd: Int,
    ): IntRange? {
        if (text.isEmpty() || byteEnd <= byteStart || byteEnd <= 0) return null
        val startMap = buildUtf8ByteToUtf16StartMap(text)
        val endMap = buildUtf8ByteToUtf16EndMap(text)
        return mapWithPrecomputedTables(startMap, endMap, byteStart, byteEnd)
    }

    /**
     * Renders [uthmaniText] into a Compose [AnnotatedString] with 8-color Light/Dark/Sepia
     * Tajweed spans mapped verbatim from [spans] (UTF-8 byte offsets -> UTF-16 char indices).
     */
    fun renderAnnotatedString(
        uthmaniText: String,
        spans: List<QuranTajweedByteSpan>,
        theme: TajweedPaletteTheme = TajweedPaletteTheme.LIGHT,
        baseColor: Color = Color.Unspecified,
        accentFontWeight: FontWeight? = null,
    ): AnnotatedString {
        if (uthmaniText.isEmpty()) return AnnotatedString("")
        if (spans.isEmpty()) {
            return buildAnnotatedString {
                append(uthmaniText)
                if (baseColor != Color.Unspecified) {
                    addStyle(SpanStyle(color = baseColor), 0, uthmaniText.length)
                }
            }
        }

        val startMap = buildUtf8ByteToUtf16StartMap(uthmaniText)
        val endMap = buildUtf8ByteToUtf16EndMap(uthmaniText)

        data class ResolvedSpan(
            val start: Int,
            val endExclusive: Int,
            val bucket: TajweedColorBucket,
        )

        val resolved = ArrayList<ResolvedSpan>(spans.size)
        for (sp in spans) {
            val bucket = sp.resolveBucket() ?: continue
            val range = mapWithPrecomputedTables(startMap, endMap, sp.byteStart, sp.byteEnd) ?: continue
            resolved += ResolvedSpan(
                start = range.first,
                endExclusive = range.last + 1,
                bucket = bucket,
            )
        }

        // Apply outer/longer nested spans first, then inner/shorter spans so nested rules
        // (e.g., Madd wrapping Dagger Alif) paint cleanly without crashing or inverting precedence.
        resolved.sortWith(
            compareBy<ResolvedSpan> { it.start }
                .thenByDescending { it.endExclusive - it.start },
        )

        return buildAnnotatedString {
            append(uthmaniText)
            if (baseColor != Color.Unspecified) {
                addStyle(SpanStyle(color = baseColor), 0, uthmaniText.length)
            }
            for (r in resolved) {
                addStyle(
                    style = SpanStyle(
                        color = r.bucket.colorFor(theme),
                        fontWeight = accentFontWeight,
                    ),
                    start = r.start,
                    end = r.endExclusive,
                )
            }
        }
    }

    /**
     * Parses `rules[]` (and optional `spans[]`) from `POST /v1/harmony/quran/tajweed` JSON into
     * [QuranTajweedByteSpan] items suitable for [renderAnnotatedString].
     */
    fun parseByteSpansFromTajweedJson(rawJson: String): List<QuranTajweedByteSpan> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()
        val root = runCatching { JSONObject(trimmed) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("rules") ?: root.optJSONArray("spans") ?: return emptyList()
        return parseByteSpansFromJsonArray(arr)
    }

    fun parseByteSpansFromJsonArray(arr: JSONArray?): List<QuranTajweedByteSpan> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<QuranTajweedByteSpan>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val byteStart = when {
                item.has("byte_start") -> item.optInt("byte_start", -1)
                item.has("start_byte") -> item.optInt("start_byte", -1)
                else -> -1
            }
            val byteEnd = when {
                item.has("byte_end") -> item.optInt("byte_end", -1)
                item.has("end_byte") -> item.optInt("end_byte", -1)
                else -> -1
            }
            if (byteStart < 0 || byteEnd <= byteStart) continue
            val code = item.optFirstNonNullString("code", "rule").trim()
            if (code.isEmpty()) continue
            val bucket = item.optFirstNonNullString(
                "color_bucket",
                "mushaf_color",
                "palette_key",
                "color_class",
                "color",
            ).trim()
            out += QuranTajweedByteSpan(
                ruleCode = code,
                byteStart = byteStart,
                byteEnd = byteEnd,
                colorBucket = bucket,
                nameAr = item.optNonNullString("name_ar").trim(),
                nameEn = item.optNonNullString("name_en").trim(),
                wordIndex = item.optInt("word_index", item.optInt("word_idx", 0)).coerceAtLeast(0),
                harakatMin = item.optInt("harakat_min", 0).coerceAtLeast(0),
                harakatMax = item.optInt("harakat_max", 0).coerceAtLeast(0),
            )
        }
        return out
    }

    private fun mapWithPrecomputedTables(
        startMap: IntArray,
        endMap: IntArray,
        byteStart: Int,
        byteEnd: Int,
    ): IntRange? {
        val maxByte = startMap.size - 1
        if (byteEnd <= byteStart || byteStart >= maxByte || byteEnd <= 0) return null
        val clampedStartByte = byteStart.coerceIn(0, maxByte)
        val clampedEndByte = byteEnd.coerceIn(0, maxByte)
        val u16Start = startMap[clampedStartByte]
        val u16End = endMap[clampedEndByte]
        if (u16End <= u16Start) return null
        return u16Start until u16End
    }

    private fun utf8LengthOfCodePoint(cp: Int): Int = when {
        cp <= 0x7F -> 1
        cp <= 0x7FF -> 2
        cp <= 0xFFFF -> 3
        else -> 4
    }

    private fun JSONObject.optNonNullString(key: String, fallback: String = ""): String =
        if (!has(key) || isNull(key)) fallback else optString(key, fallback)

    private fun JSONObject.optFirstNonNullString(vararg keys: String): String {
        for (k in keys) {
            val v = optNonNullString(k)
            if (v.isNotBlank()) return v
        }
        return ""
    }

    /**
     * Exact W3C WCAG 2.1 relative luminance contrast ratio between two Compose [Color] values.
     */
    fun wcagContrastRatio(fg: Color, bg: Color): Double {
        fun linearize(channel: Float): Double {
            val c = channel.toDouble()
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        fun relLum(c: Color): Double =
            0.2126 * linearize(c.red) + 0.7152 * linearize(c.green) + 0.0722 * linearize(c.blue)
        val l1 = relLum(fg)
        val l2 = relLum(bg)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }
}

/**
 * PUA-Safe Canonical Unicode Clipboard Helper for Quranic verses.
 *
 * QCF V1/V2/V4 glyph fonts encode Mushaf words in Private Use Area (`U+E000..U+F8FF`,
 * `U+F0000..U+FFFFD`, `U+100000..U+10FFFD`) and hijacked Arabic Presentation Forms-A slots
 * (`U+FB50..U+FD3D`, `U+FD40..U+FDFF`, e.g. `U+FC41`), which paste as mojibake outside the font.
 * This helper guarantees copied Quran text ALWAYS uses canonical Unicode Uthmani (preserving
 * `U+0670` Dagger Alif, `U+0671` Alif Wasla, `U+06D6..U+06DC` Waqf signs, `U+06DD` `۝` End of
 * Ayah, `U+06E9` `۩` Sajdah, and `U+FD3E`/`U+FD3F` ornate Quran parentheses 100% verbatim).
 */
object QuranClipboardSanitizer {

    fun isPrivateUseOrQcfGlyphCodePoint(codePoint: Int): Boolean {
        if (codePoint in 0xE000..0xF8FF) return true // BMP Private Use Area
        if (codePoint in 0xF0000..0xFFFFD) return true // Supplementary PUA-A
        if (codePoint in 0x100000..0x10FFFD) return true // Supplementary PUA-B
        // QCF V1/V2/V4 hijacked Arabic Presentation Forms-A slots (strictly keeping U+FD3E ﴾ & U+FD3F ﴿!)
        if (codePoint in 0xFB50..0xFD3D || codePoint in 0xFD40..0xFDFF) return true
        return false
    }

    fun containsPrivateUseOrQcfGlyphs(text: String): Boolean {
        var idx = 0
        val len = text.length
        while (idx < len) {
            val cp = text.codePointAt(idx)
            if (isPrivateUseOrQcfGlyphCodePoint(cp)) return true
            idx += Character.charCount(cp)
        }
        return false
    }

    fun stripPrivateUseAndQcfGlyphs(text: String): String {
        if (!containsPrivateUseOrQcfGlyphs(text)) return text
        val sb = StringBuilder(text.length)
        var idx = 0
        val len = text.length
        while (idx < len) {
            val cp = text.codePointAt(idx)
            if (!isPrivateUseOrQcfGlyphCodePoint(cp)) {
                sb.appendCodePoint(cp)
            }
            idx += Character.charCount(cp)
        }
        return sb.toString()
    }

    /**
     * Prepares clipboard-safe canonical Unicode Quran text:
     * - Whenever [canonicalUthmani] is non-blank, ALWAYS prefers [canonicalUthmani] over any
     *   glyph-encoded [displayedText].
     * - Strips any stray PUA/QCF codepoints defensively (or fails closed returning `""` when
     *   [failClosedOnPuaWithoutCanonical] is `true` and only PUA glyphs were supplied).
     * - Preserves all Uthmani diacritics, Waqf marks (`U+06D6..U+06DC`), End-of-Ayah `۝` (`U+06DD`),
     *   and Sajdah `۩` (`U+06E9`) 100% verbatim.
     */
    fun prepareSafeCopyText(
        displayedText: String,
        canonicalUthmani: String? = null,
        verseRef: String? = null,
        includeOrnateFrame: Boolean = false,
        failClosedOnPuaWithoutCanonical: Boolean = true,
    ): String {
        val canonicalClean = canonicalUthmani?.trim()?.takeIf { it.isNotEmpty() }?.let {
            stripPrivateUseAndQcfGlyphs(it).trim()
        }
        val base = when {
            !canonicalClean.isNullOrEmpty() -> canonicalClean
            containsPrivateUseOrQcfGlyphs(displayedText) -> {
                if (failClosedOnPuaWithoutCanonical) {
                    return ""
                }
                stripPrivateUseAndQcfGlyphs(displayedText).trim()
            }
            else -> displayedText.trim()
        }
        if (base.isEmpty()) return ""
        val framed = if (includeOrnateFrame && !base.startsWith('\uFD3F') && !base.endsWith('\uFD3E')) {
            "\uFD3F$base\uFD3E"
        } else {
            base
        }
        val cleanRef = verseRef?.trim().orEmpty()
        return if (cleanRef.isNotEmpty()) "$framed [$cleanRef]" else framed
    }
}
