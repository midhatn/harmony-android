// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.quran

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import com.harmony.qwen4.models.AudioModelCatalog
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Pure JVM-testable lexical word-index mapper aligning Tilawa v6's 1-based [TilawaWordRef]
 * coordinates onto Harmony's 100%-verbatim canonical Tanzil Uthmani text (`hqur_v1.q4qr`) and
 * 8-color [QuranTajweedRenderer] spans.
 *
 * Key Sacred-Text Invariant:
 * - Tanzil Uthmani strings include standalone space-delimited Waqf marks (`U+06D6..U+06ED`,
 *   `U+06E9` Sajdah, `U+06DD` End-of-Ayah), whereas Tilawa `ref-v6-45` indexes strictly the
 *   77,433 lexical Quranic words (`0` standalone Waqf entries).
 * - Skipping standalone Waqf/ornament tokens during indexing guarantees 100% 1-to-1 word alignment
 *   without ever modifying a single byte of canonical Uthmani text.
 */
object QuranWordSpanMapper {

    /**
     * Returns `true` when [token] consists solely of standalone Quranic Waqf / Sajdah / End-of-Ayah /
     * ornate parenthesis characters (never a lexical Arabic word).
     */
    fun isStandaloneWaqfOrOrnamentToken(token: String): Boolean {
        if (token.isEmpty()) return true
        var i = 0
        while (i < token.length) {
            val cp = token.codePointAt(i)
            val isNonLexical =
                cp in 0x06D6..0x06ED || // Waqf signs (ۖ..ۜ), Rub El Hizb (۞), Sajdah (۩), End of Ayah (۝)
                    cp == 0xFD3E ||
                    cp == 0xFD3F ||
                    cp in 0x0660..0x0669 || // Eastern Arabic digits
                    Character.isWhitespace(cp)
            if (!isNonLexical) return false
            i += Character.charCount(cp)
        }
        return true
    }

    /**
     * Computes exact UTF-16 `[start, endExclusive)` ranges for every 1-based lexical Quranic word
     * in canonical [uthmaniText]. Index `0` in the returned list corresponds to `word = 1`.
     */
    fun lexicalWordRanges(uthmaniText: String): List<IntRange> {
        if (uthmaniText.isEmpty()) return emptyList()
        val out = ArrayList<IntRange>(16)
        var i = 0
        val n = uthmaniText.length
        while (i < n) {
            while (i < n && uthmaniText[i].isWhitespace()) i++
            if (i >= n) break
            var end = i
            while (end < n && !uthmaniText[end].isWhitespace()) end++
            val token = uthmaniText.substring(i, end)
            if (!isStandaloneWaqfOrOrnamentToken(token)) {
                out += (i until end)
            }
            i = end
        }
        return out
    }

    /**
     * Maps a 1-based [wordIndex1Based] from [TilawaWordRef] to its exact UTF-16 `IntRange` inside
     * verbatim [uthmaniText], or `null` if out of range.
     */
    fun mapWordRefToUtf16Range(uthmaniText: String, wordIndex1Based: Int): IntRange? {
        if (wordIndex1Based <= 0 || uthmaniText.isEmpty()) return null
        val ranges = lexicalWordRanges(uthmaniText)
        return ranges.getOrNull(wordIndex1Based - 1)
    }

    /**
     * Extracts the exact verbatim Uthmani word at 1-based [wordIndex1Based], or `null` if absent.
     */
    fun extractCanonicalWord(uthmaniText: String, wordIndex1Based: Int): String? {
        val range = mapWordRefToUtf16Range(uthmaniText, wordIndex1Based) ?: return null
        return uthmaniText.substring(range.first, range.last + 1)
    }

    /**
     * Converts a positive integer to Eastern Arabic-Indic digits (`٠–٩`, `U+0660..U+0669`) for
     * Mushaf end-of-ayah markers (`۝١`, `۝٢`, …).
     */
    fun toArabicIndicDigits(n: Int): String {
        if (n <= 0) return n.toString()
        val ascii = n.toString()
        val sb = StringBuilder(ascii.length)
        for (ch in ascii) {
            if (ch in '0'..'9') {
                sb.append((0x0660 + (ch.code - '0'.code)).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Formats a canonical Mushaf end-of-ayah marker (`" ۝١"`, `" ۝٢"`, …) rendered strictly after
     * verbatim `uthmaniText` so 1-based lexical word UTF-16 ranges are never perturbed.
     */
    fun formatAyahEndMarker(ayahNumber: Int): String {
        if (ayahNumber <= 0) return ""
        return " \u06DD${toArabicIndicDigits(ayahNumber)}"
    }

    /**
     * Layers live Tilawa recitation word highlights (current spoken word + active confirmed/due
     * mistake markers) cleanly over Harmony's 8-color [QuranTajweedRenderer] [AnnotatedString]
     * without disturbing a single Uthmani character or foreground Tajweed color.
     *
     * When [ayahNumber] is positive, appends [formatAyahEndMarker] (`۝١`, `۝٢`, …) styled in
     * [ayahMarkerColor] strictly AFTER `uthmaniText` and all word highlight ranges so 1-based
     * lexical word UTF-16 offsets remain 100% invariant.
     */
    fun renderLiveRecitationAyah(
        uthmaniText: String,
        tajweedSpans: List<QuranTajweedByteSpan>,
        theme: TajweedPaletteTheme,
        baseColor: Color,
        activeWordIndex1Based: Int?,
        completedUpToWord1Based: Int = 0,
        mistakeWordIndices1Based: Set<Int> = emptySet(),
        activeHighlightBg: Color = Color(0x4010B981),
        completedHighlightBg: Color = Color(0x1810B981),
        mistakeHighlightBg: Color = Color(0x45EF4444),
        ayahNumber: Int? = null,
        ayahMarkerColor: Color = Color(0xFFD4AF37),
    ): AnnotatedString {
        val baseAnnotated = QuranTajweedRenderer.renderAnnotatedString(
            uthmaniText = uthmaniText,
            spans = tajweedSpans,
            theme = theme,
            baseColor = baseColor,
        )
        if (uthmaniText.isEmpty()) return baseAnnotated
        val ranges = lexicalWordRanges(uthmaniText)
        val markerAyah = ayahNumber?.takeIf { it > 0 }
        if (ranges.isEmpty() && markerAyah == null) return baseAnnotated

        return buildAnnotatedString {
            append(baseAnnotated)
            for (idx in ranges.indices) {
                val wordNum = idx + 1
                val r = ranges[idx]
                val start = r.first
                val endExcl = r.last + 1
                when {
                    wordNum in mistakeWordIndices1Based -> {
                        addStyle(
                            SpanStyle(
                                background = mistakeHighlightBg,
                                textDecoration = TextDecoration.Underline,
                            ),
                            start,
                            endExcl,
                        )
                    }
                    activeWordIndex1Based != null && wordNum == activeWordIndex1Based -> {
                        addStyle(SpanStyle(background = activeHighlightBg), start, endExcl)
                    }
                    completedUpToWord1Based > 0 && wordNum <= completedUpToWord1Based -> {
                        addStyle(SpanStyle(background = completedHighlightBg), start, endExcl)
                    }
                }
            }
            if (markerAyah != null) {
                val markerStart = length
                append(formatAyahEndMarker(markerAyah))
                addStyle(SpanStyle(color = ayahMarkerColor), markerStart, length)
            }
        }
    }

    /**
     * Normalizes Eastern Arabic (`٠–٩`) and Extended Arabic-Indic (`۰–۹`) digits to ASCII `0–9`
     * so Arabic `/hifz ٣٦:١-٥` and `يس ١-٥` parse cleanly alongside Western numerals.
     */
    fun normalizeArabicDigits(raw: String): String {
        if (raw.isEmpty()) return raw
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - 0x0660)).toChar())
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - 0x06F0)).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Parses a user-supplied `/hifz` argument (e.g., `"36:1-5"`, `"٣٦:١-٥"`, `"112"`, `"2:255"`, `"يس 1-5"`)
     * into a validated [TilawaPassage], or `null` when blank or invalid.
     */
    fun parseHifzPassageArg(rawArg: String?): TilawaPassage? {
        val clean = normalizeArabicDigits(rawArg?.trim().orEmpty())
        if (clean.isEmpty()) return null

        // 1. Standard numeric verse/range via QuranMetadataCatalog ("36:1-5" or "2:255")
        QuranMetadataCatalog.parseVerseRef(clean)?.let { parsed ->
            val p = TilawaPassage(parsed.surah, parsed.ayahStart, parsed.ayahEnd)
            if (p.isValid()) return p
        }

        // 2. Surah number only (e.g., "36" or "112") -> first min(5, ayahCount) ayahs (or full short surah <= 10)
        val surahOnly = clean.toIntOrNull()
        if (surahOnly != null) {
            val meta = QuranMetadataCatalog.surahOrNull(surahOnly) ?: return null
            val defaultEnd = if (meta.ayahCount <= 10) meta.ayahCount else minOf(5, meta.ayahCount)
            return TilawaPassage(meta.number, 1, defaultEnd)
        }

        // 3. Surah name + optional ayah range (e.g., "Ya-Sin 1-5" or "الإخلاص")
        val parts = clean.split(Regex("\\s+"))
        val rangeTail = parts.lastOrNull()?.let { Regex("""^(\d+)(?:\s*[-–—]\s*(\d+))?$""").matchEntire(it) }
        val namePart = if (rangeTail != null && parts.size >= 2) {
            parts.dropLast(1).joinToString(" ")
        } else {
            clean
        }
        val meta = findSurahByName(namePart) ?: return null
        return if (rangeTail != null) {
            val from = rangeTail.groupValues[1].toIntOrNull() ?: return null
            val to = rangeTail.groupValues[2].toIntOrNull() ?: from
            TilawaPassage(meta.number, from, to).takeIf { it.isValid() }
        } else {
            val defaultEnd = if (meta.ayahCount <= 10) meta.ayahCount else minOf(5, meta.ayahCount)
            TilawaPassage(meta.number, 1, defaultEnd)
        }
    }

    /**
     * Resolves a Surah by Arabic or English name (tolerant of `"سورة "`, `"Al-"`, hyphens,
     * apostrophes, diacritics, and alef/taa-marbutah forms) against [QuranMetadataCatalog.SURAHS].
     */
    fun findSurahByName(rawName: String): SurahMetadata? {
        val norm = normalizeSurahQuery(rawName)
        if (norm.isEmpty()) return null
        val exact = QuranMetadataCatalog.SURAHS.firstOrNull { meta ->
            normalizeSurahQuery(meta.nameArabic) == norm ||
                normalizeSurahQuery(meta.nameEnglish) == norm
        }
        if (exact != null) return exact
        return QuranMetadataCatalog.SURAHS.firstOrNull { meta ->
            val ar = normalizeSurahQuery(meta.nameArabic)
            val en = normalizeSurahQuery(meta.nameEnglish)
            ar.removePrefix("ال") == norm.removePrefix("ال") ||
                en.removePrefix("al") == norm.removePrefix("al")
        }
    }

    private fun normalizeSurahQuery(raw: String): String {
        val lowered = raw.trim().lowercase(Locale.ROOT)
        val stripped = lowered
            .removePrefix("سورة ")
            .removePrefix("سوره ")
            .removePrefix("surah ")
            .removePrefix("sura ")
        val sb = StringBuilder(stripped.length)
        for (ch in stripped) {
            when (ch) {
                'أ', 'إ', 'آ', 'ٱ' -> sb.append('ا')
                'ى' -> sb.append('ي')
                'ة' -> sb.append('ه')
                '-', '\'', '’', ' ', '_', '.' -> Unit
                in '\u064B'..'\u065F', '\u0670', '\u0640' -> Unit
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private data class CachedTilawaRef(
        val canonicalPath: String,
        val fileLength: Long,
        val lastModifiedMs: Long,
        val ayahsByPackedKey: Map<Long, String>,
    )

    private val refCacheLock = Any()
    private var cachedTilawaRef: CachedTilawaRef? = null

    private fun packAyahKey(surah: Int, ayah: Int): Long =
        (surah.toLong() shl 16) or (ayah.toLong() and 0xFFFFL)

    internal fun clearTilawaRefCacheForTest() {
        synchronized(refCacheLock) {
            cachedTilawaRef = null
        }
    }

    /**
     * Lightweight offline fallback reading verbatim Tanzil Uthmani ayahs directly from SHA-256
     * verified `tilawa_ref_v6_45.json` (`dict` + `packedAyahs`) when Harmony's `:engine`
     * (`hqur_v1.q4qr`) is currently stopped, guaranteeing Hifz works 100% standalone without booting
     * the 35B LLM. Verifies fail-closed SHA-256 and caches parsed ayahs keyed by `(path, len, mtime)`
     * so advancing across ayahs never re-parses the 2.27 MiB JSON file.
     */
    fun loadVerbatimAyahsFromTilawaRef(
        refJsonFile: File,
        surah: Int,
        fromAyah: Int,
        toAyah: Int,
        skipSha256VerificationForTest: Boolean = false,
    ): Map<Int, String> {
        if (!refJsonFile.isFile || surah !in 1..QuranMetadataCatalog.TOTAL_SURAHS) return emptyMap()
        if (fromAyah > toAyah) return emptyMap()
        val canonPath = runCatching { refJsonFile.canonicalPath }.getOrElse { refJsonFile.absolutePath }
        val fileLen = refJsonFile.length()
        val fileMtime = refJsonFile.lastModified()

        val allAyahs: Map<Long, String> = synchronized(refCacheLock) {
            val hit = cachedTilawaRef
            if (hit != null &&
                hit.canonicalPath == canonPath &&
                hit.fileLength == fileLen &&
                hit.lastModifiedMs == fileMtime
            ) {
                hit.ayahsByPackedKey
            } else {
                if (!skipSha256VerificationForTest) {
                    val check = AudioModelCatalog.validateTilawaReferenceFile(refJsonFile)
                    if (!check.valid) return emptyMap()
                }
                val parsed = runCatching {
                    val root = JSONObject(refJsonFile.readText(Charsets.UTF_8))
                    val dict = root.getJSONArray("dict")
                    val packed = root.getJSONArray("packedAyahs")
                    val dictWords = Array(dict.length()) { idx ->
                        dict.getJSONArray(idx).getString(0)
                    }
                    val map = HashMap<Long, String>(packed.length() * 2)
                    val sb = StringBuilder(256)
                    for (i in 0 until packed.length()) {
                        val entry = packed.getJSONArray(i)
                        val s = entry.getInt(0)
                        val a = entry.getInt(1)
                        val wordIds = entry.getJSONArray(2)
                        sb.setLength(0)
                        for (w in 0 until wordIds.length()) {
                            if (w > 0) sb.append(' ')
                            val wid = wordIds.getInt(w)
                            if (wid in dictWords.indices) sb.append(dictWords[wid])
                        }
                        map[packAyahKey(s, a)] = sb.toString()
                    }
                    map
                }.getOrNull() ?: return emptyMap()
                cachedTilawaRef = CachedTilawaRef(
                    canonicalPath = canonPath,
                    fileLength = fileLen,
                    lastModifiedMs = fileMtime,
                    ayahsByPackedKey = parsed,
                )
                parsed
            }
        }

        val out = LinkedHashMap<Int, String>((toAyah - fromAyah + 1).coerceAtLeast(1))
        for (a in fromAyah..toAyah) {
            allAyahs[packAyahKey(surah, a)]?.let { out[a] = it }
        }
        return out
    }
}
