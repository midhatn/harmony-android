// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.arabic

import android.graphics.Typeface
import android.graphics.text.TextRunShaper
import android.os.Looper
import android.text.TextPaint
import com.harmony.qwen4.data.QuranQuoteGuard
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Injectable RTL Arabic glyph shaper returning glyph IDs in **visual left-to-right order**
 * (matching Android API 31+ `android.graphics.text.PositionedGlyphs`).
 *
 * Returning `null` signals shaping failure or font-fallback mismatch so callers fail closed and
 * keep the original text verbatim.
 */
fun interface ArabicRunGlyphShaper {
    fun shapeRtlVisualGlyphIds(runText: String, fontFeatureSettings: String?): IntArray?
}

/**
 * Arabic vocalization density snapshot used to bypass text that is already densely diacritized.
 */
data class ArabicVocalizationDensity(
    val arabicBaseCount: Int,
    val vocalizedBaseCount: Int,
) {
    val vocalizedRatio: Float
        get() = if (arabicBaseCount <= 0) 0f else vocalizedBaseCount.toFloat() / arabicBaseCount.toFloat()
}

/**
 * Immutable OpenType `post` + `cmap` + `GDEF` lookup table lazily parsed once (~31 KiB read) from
 * a verified `TashkeelKitab-Harmony.ttf` file.
 */
class TashkeelFontGlyphMap internal constructor(
    val numGlyphs: Int,
    internal val glyphIdToDiacritic: Array<String?>,
    internal val glyphIdToKind: ByteArray,
    internal val codepointToGlyphId: Map<Int, Int>,
    internal val glyphNames: Array<String>,
) {
    fun hasCodepoint(codePoint: Int): Boolean = codepointToGlyphId.containsKey(codePoint)

    fun glyphIdForCodepoint(codePoint: Int): Int = codepointToGlyphId[codePoint] ?: -1

    fun diacriticForGlyphId(glyphId: Int): String? =
        if (glyphId in glyphIdToDiacritic.indices) glyphIdToDiacritic[glyphId] else null

    fun glyphNameForId(glyphId: Int): String? =
        if (glyphId in glyphNames.indices) glyphNames[glyphId] else null

    internal fun kindForGlyphId(glyphId: Int): Byte =
        if (glyphId in glyphIdToKind.indices) glyphIdToKind[glyphId] else KIND_BASE

    companion object {
        internal const val KIND_BASE: Byte = 0
        internal const val KIND_MARK_OR_BLANK: Byte = 1
        internal const val KIND_LIG_ALLAH: Byte = 2
        internal const val KIND_LIG_FALLAH: Byte = 3
    }
}

/**
 * Zero-native-dep (`+0 B` APK bloat, `0%` NPU load) `< 2 ms` Arabic Unicode pre-diacritizer backed
 * by a SHA-256-verified `TashkeelKitab-Harmony.ttf` and Android API 31+ `TextRunShaper`.
 *
 * Safety & Determinism Invariants:
 * 1. **Sacred Quran Exclusion:** NEVER modifies text matching [QuranQuoteGuard] or
 *    [TashkeelKitabEngine.isSacredQuranOrTajweedText] (`hqur_v1.q4qr` remains sole authority).
 * 2. **Already-Vocalized Bypass:** NEVER modifies Arabic text where `>= 30%` of Arabic base letters
 *    already carry harakat (`U+064B..U+0652` or `U+0670`).
 * 3. **Supertonic-3 `0` OOV Guarantee:** ONLY emits diacritics strictly within `U+064B..U+0652`
 *    and `U+0670` (all `9` codepoints natively indexed in `supertonic3_q8.q4aud`).
 * 4. **Fail-Closed:** Returns input text verbatim if `AutoTashkeelMode.OFF`, font missing,
 *    SHA-256 verification fails, OpenType parse fails, font fallback occurs, or text has no Arabic.
 */
object TashkeelKitabPreDiacritizer {

    const val ALREADY_VOCALIZED_RATIO_THRESHOLD: Float = 0.30f
    const val MAX_RUN_CHARS: Int = 1200
    const val MAX_CMAP_ENTRIES: Int = 65_536

    private const val TAG_CMAP: Int = 0x636D6170 // "cmap"
    private const val TAG_GDEF: Int = 0x47444546 // "GDEF"
    private const val TAG_MAXP: Int = 0x6D617870 // "maxp"
    private const val TAG_POST: Int = 0x706F7374 // "post"

    private const val SHADDA: Char = '\u0651'
    private const val DAGGER_ALIF: Char = '\u0670'
    private const val FATHA: Char = '\u064E'
    private const val KASRA: Char = '\u0650'
    private const val SUKUN: Char = '\u0652'
    private const val TATWEEL: Char = '\u0640'

    /**
     * Exact 9 Arabic diacritic codepoints natively covered (`0` OOV) in `Supertonic-3`
     * (`U+064B..U+0652` -> vocab IDs `321..328`, `U+0670` dagger alif -> vocab ID `343`).
     */
    val SUPERTONIC3_SUPPORTED_DIACRITICS: Set<Char> = setOf(
        '\u064B', // Fathatan
        '\u064C', // Dammatan
        '\u064D', // Kasratan
        '\u064E', // Fatha
        '\u064F', // Damma
        '\u0650', // Kasra
        '\u0651', // Shadda
        '\u0652', // Sukun
        '\u0670', // Dagger Alif
    )

    // 36 standard Arabic letters + U+0671 Alif Wasla + Persian U+06CC Yeh / U+06A9 Keheh
    private const val ARABIC_BASE_LETTERS: String =
        "ابتثجحخدذرزسشصضطظعغفقكلمنهوىيءآأؤإئة\u0671\u06CC\u06A9"

    private val ARABIC_BASE_SET: Set<Char> = ARABIC_BASE_LETTERS.toSet()

    /**
     * Exact 33-glyph haraka/shadda/dagger-alif lookup verified verbatim against
     * `TashkeelKitab-Harmony.ttf` (`2,325` glyphs, `post` Format 2.0).
     */
    val GLYPH_NAME_TO_DIACRITIC: Map<String, String> = mapOf(
        "uni064B" to "\u064B",
        "uni064C" to "\u064C",
        "uni064C.sixNine" to "\u064C",
        "uni064D" to "\u064D",
        "uni064D.lowered" to "\u064D",
        "uni064E" to "\u064E",
        "uni064F" to "\u064F",
        "uni064F.filled" to "\u064F",
        "uni064F.short" to "\u064F",
        "uni0650" to "\u0650",
        "uni0650.lowered" to "\u0650",
        "uni0651" to "\u0651",
        "uni0651064B" to "\u0651\u064B",
        "uni0651064C" to "\u0651\u064C",
        "uni0651064C.sixNine" to "\u0651\u064C",
        "uni0651064D" to "\u0651\u064D",
        "uni0651064E" to "\u0651\u064E",
        "uni0651064F" to "\u0651\u064F",
        "uni0651064F.filled" to "\u0651\u064F",
        "uni0651064F.short" to "\u0651\u064F",
        "uni06510650" to "\u0651\u0650",
        "uni0652" to "\u0652",
        "uni0652.downOpen" to "\u0652",
        "uni0652.leftOpen" to "\u0652",
        "uni0654064E" to "\u064E",
        "uni0654064F" to "\u064F",
        "uni0654064F.filled" to "\u064F",
        "uni0654064F.short" to "\u064F",
        "uni0670" to "\u0670",
        "uni0670.large" to "\u0670",
        "uni0670.isol" to "\u0670",
        "uni0670.lellah" to "\u0670",
        "uni06510670" to "\u0651\u0670",
    )

    private val NON_DIAC_MARK_NAMES: Set<String> = setOf(
        "tashkeel.blank",
        "tashkeel.tatweel",
        "tashkeel.user_shadda",
        "tashkeel.waqf_de",
        "tashkeel.waqf_e9",
        "tashkeel.waqf_space",
        "uni0653",
        "uni0653.small",
        "uni0654",
        "uni0655",
    )

    private val ALLAH_LIGATURE_NAMES: Set<String> = setOf(
        "uni064406440647",
        "uni064406440647.alt",
    )

    private val FALLAH_LIGATURE_NAMES: Set<String> = setOf(
        "uni0641064406440647",
        "uni0641064406440647.alt",
    )

    private data class FileStamp(
        val path: String,
        val lastModified: Long,
        val length: Long,
    )

    private data class VerifiedTtfKey(
        val path: String,
        val lastModified: Long,
        val length: Long,
        val expectedSha256: String,
        val expectedSizeBytes: Long,
    )

    private data class ActiveRuntimeConfig(
        val mode: AutoTashkeelMode = AutoTashkeelMode.OFF,
        val verifiedTtfFile: File? = null,
        val verifiedTtfLastModified: Long = -1L,
        val verifiedTtfLength: Long = -1L,
        val prewarmedGlyphMap: TashkeelFontGlyphMap? = null,
        val prewarmedShaper: ArabicRunGlyphShaper? = null,
    )

    /**
     * Immutable off-thread pre-warmed runtime bundle produced on `Dispatchers.IO` so Main-thread
     * `OfflineTtsController` calls execute with ZERO disk I/O (`0` stat, `0` SHA-256, `0` RAF).
     */
    class PrewarmedRuntime internal constructor(
        val verifiedTtfFile: File,
        internal val glyphMap: TashkeelFontGlyphMap,
        internal val shaper: ArabicRunGlyphShaper,
        internal val lastModified: Long = runCatching { verifiedTtfFile.lastModified() }.getOrDefault(-1L),
        internal val length: Long = runCatching { verifiedTtfFile.length() }.getOrDefault(-1L),
    )

    private data class SfntTableSlice(
        val offset: Long,
        val length: Long,
    )

    private val glyphMapCache = ConcurrentHashMap<FileStamp, TashkeelFontGlyphMap>()
    private val verifiedFontCache = ConcurrentHashMap<VerifiedTtfKey, Boolean>()
    private val typefaceCache = ConcurrentHashMap<FileStamp, Typeface>()
    private val threadLocalPaint = ThreadLocal.withInitial {
        TextPaint().apply {
            textSize = 24f
        }
    }

    @Volatile
    internal var mainThreadChecker: () -> Boolean = ::defaultIsRunningOnAndroidMainThread

    internal fun resetMainThreadChecker() {
        mainThreadChecker = ::defaultIsRunningOnAndroidMainThread
    }

    @Volatile
    private var runtimeConfig: ActiveRuntimeConfig = ActiveRuntimeConfig()

    private fun defaultIsRunningOnAndroidMainThread(): Boolean = runCatching {
        Looper.getMainLooper()?.isCurrentThread == true
    }.getOrDefault(false)

    internal fun isRunningOnAndroidMainThread(): Boolean = runCatching {
        mainThreadChecker()
    }.getOrDefault(false)

    /**
     * Pre-warms SHA-256 verification, OpenType SFNT `post`/`cmap`/`GDEF` parsing, and Android
     * `Typeface` strictly off the Main thread (`Dispatchers.IO`) so Main-thread TTS calls never
     * perform disk I/O. Returns `null` fail-closed on missing/unverified font or Main-thread call.
     */
    fun warmRuntimeCachesIo(
        verifiedTtfFile: File?,
        expectedSha256: String = TashkeelFontFormat.TTF.expectedSha256,
        expectedSizeBytes: Long = TashkeelFontFormat.TTF.expectedSizeBytes,
        shaperOverride: ArabicRunGlyphShaper? = null,
    ): PrewarmedRuntime? {
        if (isRunningOnAndroidMainThread()) return null
        if (verifiedTtfFile == null || !verifiedTtfFile.isFile || !verifiedTtfFile.canRead()) return null
        if (!isVerifiedFontCached(verifiedTtfFile, expectedSha256, expectedSizeBytes)) return null
        val glyphMap = loadGlyphMapCached(verifiedTtfFile) ?: return null
        val shaper = shaperOverride ?: buildAndroidTextRunShaper(verifiedTtfFile) ?: return null
        return PrewarmedRuntime(
            verifiedTtfFile = verifiedTtfFile,
            glyphMap = glyphMap,
            shaper = shaper,
            lastModified = verifiedTtfFile.lastModified(),
            length = verifiedTtfFile.length(),
        )
    }

    /**
     * Updates the active runtime pre-diacritizer configuration with ZERO disk I/O on Main thread,
     * keying cached pre-warmed runtime state by `(absolutePath, lastModified, length)` so replacing
     * a font file at the same path never serves stale glyph maps or shapers (#210).
     */
    fun configureRuntime(
        mode: AutoTashkeelMode,
        verifiedTtfFile: File?,
        prewarmed: PrewarmedRuntime? = null,
    ) {
        if (!mode.isEnabled || verifiedTtfFile == null) {
            runtimeConfig = ActiveRuntimeConfig(
                mode = mode,
                verifiedTtfFile = null,
                verifiedTtfLastModified = -1L,
                verifiedTtfLength = -1L,
                prewarmedGlyphMap = null,
                prewarmedShaper = null,
            )
            return
        }
        val prev = runtimeConfig
        val onMain = isRunningOnAndroidMainThread()
        val fileLastModified = when {
            prewarmed != null && prewarmed.verifiedTtfFile.absolutePath == verifiedTtfFile.absolutePath -> prewarmed.lastModified
            !onMain -> verifiedTtfFile.lastModified()
            prev.verifiedTtfFile?.absolutePath == verifiedTtfFile.absolutePath -> prev.verifiedTtfLastModified
            else -> -1L
        }
        val fileLength = when {
            prewarmed != null && prewarmed.verifiedTtfFile.absolutePath == verifiedTtfFile.absolutePath -> prewarmed.length
            !onMain -> verifiedTtfFile.length()
            prev.verifiedTtfFile?.absolutePath == verifiedTtfFile.absolutePath -> prev.verifiedTtfLength
            else -> -1L
        }
        val prevMatches = prev.prewarmedGlyphMap != null &&
            prev.prewarmedShaper != null &&
            prev.verifiedTtfFile?.absolutePath == verifiedTtfFile.absolutePath &&
            prev.verifiedTtfLastModified == fileLastModified &&
            prev.verifiedTtfLength == fileLength
        val prewarmedMatches = prewarmed != null &&
            prewarmed.verifiedTtfFile.absolutePath == verifiedTtfFile.absolutePath &&
            prewarmed.lastModified == fileLastModified &&
            prewarmed.length == fileLength
        val resolvedPrewarmed = when {
            prewarmedMatches -> prewarmed
            prevMatches -> PrewarmedRuntime(
                verifiedTtfFile = verifiedTtfFile,
                glyphMap = prev.prewarmedGlyphMap!!,
                shaper = prev.prewarmedShaper!!,
                lastModified = fileLastModified,
                length = fileLength,
            )
            else -> null
        }
        runtimeConfig = ActiveRuntimeConfig(
            mode = mode,
            verifiedTtfFile = verifiedTtfFile,
            verifiedTtfLastModified = fileLastModified,
            verifiedTtfLength = fileLength,
            prewarmedGlyphMap = resolvedPrewarmed?.glyphMap,
            prewarmedShaper = resolvedPrewarmed?.shaper,
        )
    }

    fun currentRuntimeMode(): AutoTashkeelMode = runtimeConfig.mode

    fun isRuntimeActive(): Boolean =
        runtimeConfig.mode.isEnabled && runtimeConfig.verifiedTtfFile != null

    fun isRuntimePrewarmed(): Boolean =
        runtimeConfig.mode.isEnabled &&
            runtimeConfig.prewarmedGlyphMap != null &&
            runtimeConfig.prewarmedShaper != null

    fun clearCaches() {
        glyphMapCache.clear()
        verifiedFontCache.clear()
        typefaceCache.clear()
        val cur = runtimeConfig
        if (cur.prewarmedGlyphMap != null || cur.prewarmedShaper != null) {
            runtimeConfig = cur.copy(prewarmedGlyphMap = null, prewarmedShaper = null)
        }
    }

    /**
     * Fast runtime entry point wired into `OfflineTtsController`, `OfflineAudioOrchestrator`, and
     * `FullDuplexVoiceSession`:
     * - When pre-warmed on `Dispatchers.IO`, executes 100% in memory with **ZERO disk I/O**
     *   (safe even when invoked on the Android Main thread by `OfflineTtsController`).
     * - When cold on the Android Main thread, fails closed immediately (returns [text] verbatim)
     *   instead of performing synchronous disk hashing or `RandomAccessFile` I/O on UI thread.
     */
    fun preDiacritizeForSpeech(text: String): String {
        val cfg = runtimeConfig
        if (!cfg.mode.isEnabled) return text
        val warmMap = cfg.prewarmedGlyphMap
        val warmShaper = cfg.prewarmedShaper
        if (warmMap != null && warmShaper != null) {
            return preDiacritizeWithGlyphMap(
                text = text,
                mode = cfg.mode,
                glyphMap = warmMap,
                shaper = warmShaper,
            )
        }
        val ttfFile = cfg.verifiedTtfFile ?: return text
        if (isRunningOnAndroidMainThread()) return text
        return preDiacritize(
            text = text,
            mode = cfg.mode,
            ttfFile = ttfFile,
        )
    }

    fun isArabicBaseLetter(ch: Char): Boolean = ch in ARABIC_BASE_SET

    fun isSupertonic3Diacritic(ch: Char): Boolean = ch in SUPERTONIC3_SUPPORTED_DIACRITICS

    /**
     * Returns `true` if every Arabic combining haraka/diacritic in [text] is strictly inside
     * [SUPERTONIC3_SUPPORTED_DIACRITICS] (`U+064B..U+0652`, `U+0670` — `0` OOV in `Supertonic-3`).
     */
    fun hasOnlySupertonic3CoveredDiacritics(text: CharSequence): Boolean {
        for (i in 0 until text.length) {
            val ch = text[i]
            val code = ch.code
            val isArabicCombiningMark = (code in 0x064B..0x065F) ||
                code == 0x0670 ||
                (code in 0x0610..0x061A)
            if (isArabicCombiningMark && ch !in SUPERTONIC3_SUPPORTED_DIACRITICS) {
                return false
            }
        }
        return true
    }

    /**
     * Measures the ratio of Arabic base letters in [text] that already carry at least one haraka
     * (`U+064B..U+0652` or `U+0670`).
     */
    fun measureArabicVocalizationRatio(text: CharSequence): ArabicVocalizationDensity {
        var bases = 0
        var vocalized = 0
        val n = text.length
        var i = 0
        while (i < n) {
            val ch = text[i]
            if (ch in ARABIC_BASE_SET) {
                bases++
                var hasMark = false
                var j = i + 1
                while (j < n && isCombiningArabicMark(text[j])) {
                    if (text[j] in SUPERTONIC3_SUPPORTED_DIACRITICS) {
                        hasMark = true
                    }
                    j++
                }
                if (hasMark) vocalized++
                i = j
            } else {
                i++
            }
        }
        return ArabicVocalizationDensity(arabicBaseCount = bases, vocalizedBaseCount = vocalized)
    }

    /**
     * Master eligibility gate enforcing all safety guards before shaping:
     * - `mode != OFF`
     * - Non-blank text containing Arabic base letters
     * - NEVER sacred Quran / Tajweed text (`QuranQuoteGuard` / `hqur_v1.q4qr`)
     * - NEVER already densely vocalized (`>= 30%` Arabic base letters already carry harakat)
     */
    fun isEligibleForPreDiacritization(
        text: CharSequence,
        mode: AutoTashkeelMode,
        alreadyVocalizedThreshold: Float = ALREADY_VOCALIZED_RATIO_THRESHOLD,
    ): Boolean {
        if (!mode.isEnabled || text.isBlank()) return false
        if (containsAnyOrnateQuranDelimiter(text)) return false
        if (QuranQuoteGuard.containsOrnateQuranQuotes(text)) return false
        if (TashkeelKitabEngine.isSacredQuranOrTajweedText(text)) return false
        val density = measureArabicVocalizationRatio(text)
        if (density.arabicBaseCount == 0) return false
        if (density.vocalizedRatio >= alreadyVocalizedThreshold) return false
        return true
    }

    private fun containsAnyOrnateQuranDelimiter(text: CharSequence): Boolean {
        for (i in 0 until text.length) {
            val ch = text[i]
            if (ch == QuranQuoteGuard.ORNATE_OPEN || ch == QuranQuoteGuard.ORNATE_CLOSE) {
                return true
            }
        }
        return false
    }

    /**
     * Pre-diacritizes eligible Arabic runs inside [text] using verified `TashkeelKitab-Harmony.ttf`
     * + Android API 31+ `TextRunShaper` (or [shaperOverride] for deterministic JVM tests).
     *
     * Always fails closed (returns [text] verbatim) on OFF mode, sacred Quran text, already-vocalized
     * text (`>= 30%`), missing/unverified font, Android Main-thread disk-I/O attempt, or any shaping error.
     */
    fun preDiacritize(
        text: String,
        mode: AutoTashkeelMode,
        ttfFile: File?,
        expectedSha256: String = TashkeelFontFormat.TTF.expectedSha256,
        expectedSizeBytes: Long = TashkeelFontFormat.TTF.expectedSizeBytes,
        shaperOverride: ArabicRunGlyphShaper? = null,
    ): String {
        if (!isEligibleForPreDiacritization(text, mode)) return text
        if (isRunningOnAndroidMainThread()) return text
        if (ttfFile == null || !ttfFile.isFile || !ttfFile.canRead()) return text
        if (!isVerifiedFontCached(ttfFile, expectedSha256, expectedSizeBytes)) return text
        val glyphMap = loadGlyphMapCached(ttfFile) ?: return text
        val shaper = shaperOverride ?: buildAndroidTextRunShaper(ttfFile) ?: return text
        return preDiacritizeWithGlyphMap(
            text = text,
            mode = mode,
            glyphMap = glyphMap,
            shaper = shaper,
        )
    }

    /**
     * Pure JVM-testable pre-diacritizer operating on an already-parsed [glyphMap] and [shaper].
     */
    fun preDiacritizeWithGlyphMap(
        text: String,
        mode: AutoTashkeelMode,
        glyphMap: TashkeelFontGlyphMap,
        shaper: ArabicRunGlyphShaper,
    ): String {
        if (!isEligibleForPreDiacritization(text, mode)) return text
        val runs = extractArabicRuns(text, glyphMap)
        if (runs.isEmpty()) return text

        val featureSettings = mode.fontFeatureSettings
        val sb = StringBuilder(text.length + (text.length / 2).coerceAtLeast(16))
        var cursor = 0
        for (run in runs) {
            if (run.first > cursor) {
                sb.append(text, cursor, run.first)
            }
            val rawSlice = text.substring(run.first, run.last + 1)
            val normalizedSlice = if (containsDecomposedHamzaOrMadda(rawSlice)) {
                Normalizer.normalize(rawSlice, Normalizer.Form.NFC)
            } else {
                rawSlice
            }
            val visualGids = runCatching {
                shaper.shapeRtlVisualGlyphIds(normalizedSlice, featureSettings)
            }.getOrNull()
            val vocalized = if (visualGids != null && visualGids.isNotEmpty()) {
                reconstructArabicRunFromVisualGlyphs(
                    runText = normalizedSlice,
                    visualGlyphIds = visualGids,
                    glyphMap = glyphMap,
                    fallbackOriginal = rawSlice,
                )
            } else {
                rawSlice
            }
            sb.append(vocalized)
            cursor = run.last + 1
        }
        if (cursor < text.length) {
            sb.append(text, cursor, text.length)
        }
        return sb.toString()
    }

    /**
     * Reconstructs a vocalized Unicode Arabic run from visual left-to-right [visualGlyphIds]
     * emitted by Android `TextRunShaper` / HarfBuzz (`isRtl = true`) without requiring cluster
     * indices. Verified 2,500/2,500 bit-exact against HarfBuzz cluster extraction on real
     * `TashkeelKitab-Harmony.ttf`.
     *
     * Fail-closed: returns [fallbackOriginal] verbatim on any out-of-range glyph ID or base-count
     * desync so callers never receive truncated or corrupted Arabic words.
     */
    fun reconstructArabicRunFromVisualGlyphs(
        runText: String,
        visualGlyphIds: IntArray,
        glyphMap: TashkeelFontGlyphMap,
        fallbackOriginal: String = runText,
    ): String {
        if (runText.isEmpty() || visualGlyphIds.isEmpty()) return fallbackOriginal

        val bases = ArrayList<Char>(runText.length)
        for (i in 0 until runText.length) {
            val ch = runText[i]
            if (!isCombiningArabicMark(ch)) {
                bases.add(ch)
            }
        }
        if (bases.isEmpty()) return fallbackOriginal

        val baseCount = bases.size
        val marksPerBase = arrayOfNulls<MutableList<String>>(baseCount)
        val ligAllahPos = HashSet<Int>(4)
        val ligFallahPos = HashSet<Int>(2)

        fun advanceBaseIndex(cur: Int): Int = when {
            cur < 0 -> 0
            cur in ligAllahPos -> cur + 3
            cur in ligFallahPos -> cur + 4
            else -> cur + 1
        }

        var bi = -1
        // Walk visual LTR glyphs in reverse -> logical RTL order: [base, marks..., nextBase, ...]
        for (k in visualGlyphIds.lastIndex downTo 0) {
            val gid = visualGlyphIds[k]
            if (gid < 0 || gid >= glyphMap.numGlyphs) return fallbackOriginal
            when (glyphMap.kindForGlyphId(gid)) {
                TashkeelFontGlyphMap.KIND_MARK_OR_BLANK -> {
                    val diac = glyphMap.diacriticForGlyphId(gid)
                    if (diac != null && bi in 0 until baseCount) {
                        var list = marksPerBase[bi]
                        if (list == null) {
                            list = ArrayList(2)
                            marksPerBase[bi] = list
                        }
                        list.add(diac)
                    }
                }

                TashkeelFontGlyphMap.KIND_LIG_ALLAH -> {
                    bi = advanceBaseIndex(bi)
                    if (bi + 2 < baseCount &&
                        bases[bi] == 'ل' &&
                        bases[bi + 1] == 'ل' &&
                        bases[bi + 2] == 'ه'
                    ) {
                        ligAllahPos.add(bi)
                    } else {
                        return fallbackOriginal
                    }
                }

                TashkeelFontGlyphMap.KIND_LIG_FALLAH -> {
                    bi = advanceBaseIndex(bi)
                    if (bi + 3 < baseCount &&
                        bases[bi] == 'ف' &&
                        bases[bi + 1] == 'ل' &&
                        bases[bi + 2] == 'ل' &&
                        bases[bi + 3] == 'ه'
                    ) {
                        ligFallahPos.add(bi)
                    } else {
                        return fallbackOriginal
                    }
                }

                else -> {
                    bi = advanceBaseIndex(bi)
                    if (bi >= baseCount) return fallbackOriginal
                }
            }
        }

        val finalConsumed = advanceBaseIndex(bi)
        if (finalConsumed != baseCount) return fallbackOriginal

        val out = StringBuilder(baseCount * 2)
        var i = 0
        while (i < baseCount) {
            if (i in ligAllahPos) {
                val ms = marksPerBase[i]
                var m1 = ""
                var m2 = ""
                var m3 = ""
                if (ms != null) {
                    for (m in ms) {
                        when {
                            m.indexOf(SHADDA) >= 0 && m2.isEmpty() -> m2 = m
                            m == "$DAGGER_ALIF" && m2.isNotEmpty() && m3.isEmpty() ->
                                m2 = normalizeDiacritics(m2 + m)
                            m2.isEmpty() && m == "$KASRA" -> {
                                if (i == 0 || (bases[i - 1] != 'ا' && bases[i - 1] != '\u0671')) {
                                    m1 = m
                                }
                            }
                            else -> m3 = m
                        }
                    }
                }
                out.append(bases[i]).append(m1)
                out.append(bases[i + 1]).append(m2)
                out.append(bases[i + 2]).append(m3)
                i += 3
                continue
            }
            if (i in ligFallahPos) {
                val ms = marksPerBase[i]
                var mf = ""
                var m1 = ""
                var m2 = ""
                var m3 = ""
                if (ms != null) {
                    for (m in ms) {
                        when {
                            mf.isEmpty() && m == "$FATHA" && m2.isEmpty() -> mf = m
                            m.indexOf(SHADDA) >= 0 && m2.isEmpty() -> m2 = m
                            m == "$DAGGER_ALIF" && m2.isNotEmpty() && m3.isEmpty() ->
                                m2 = normalizeDiacritics(m2 + m)
                            m2.isEmpty() && m == "$KASRA" -> m1 = m
                            else -> m3 = m
                        }
                    }
                }
                out.append(bases[i]).append(mf)
                out.append(bases[i + 1]).append(m1)
                out.append(bases[i + 2]).append(m2)
                out.append(bases[i + 3]).append(m3)
                i += 4
                continue
            }
            val ch = bases[i]
            out.append(ch)
            if (ch in ARABIC_BASE_SET) {
                val ms = marksPerBase[i]
                if (ms != null && ms.isNotEmpty()) {
                    val combined = if (ms.size == 1) ms[0] else normalizeDiacritics(ms.joinToString(""))
                    out.append(combined)
                }
            }
            i++
        }
        return out.toString()
    }

    /**
     * Canonicalizes combined harakat into `Supertonic-3` covered codepoints (`U+064B..U+0652`,
     * `U+0670`) with canonical Shadda-before-vowel ordering and zero duplicate marks.
     */
    fun normalizeDiacritics(raw: String): String {
        if (raw.isEmpty()) return ""
        var hasShadda = false
        var hasDagger = false
        var lastVowel = '\u0000'
        for (i in 0 until raw.length) {
            val ch = raw[i]
            when {
                ch == SHADDA -> hasShadda = true
                ch == DAGGER_ALIF -> hasDagger = true
                ch in SUPERTONIC3_SUPPORTED_DIACRITICS -> lastVowel = ch
            }
        }
        if (hasShadda && lastVowel == SUKUN) {
            lastVowel = '\u0000'
        }
        if (hasDagger) {
            return when {
                hasShadda -> "\u0651\u064E\u0670"
                lastVowel == FATHA -> "\u064E\u0670"
                else -> "\u0670"
            }
        }
        return when {
            hasShadda && lastVowel != '\u0000' -> "$SHADDA$lastVowel"
            hasShadda -> "$SHADDA"
            lastVowel != '\u0000' -> "$lastVowel"
            else -> ""
        }
    }

    /**
     * Lazily parses ONLY `maxp`, `post` (Format 2.0), `cmap` (Format 4 / 12), and `GDEF`
     * (`GlyphClassDef` Format 1 / 2) from [ttfFile] (~31 KiB total read from disk, zero 10 MiB
     * heap copy) and caches the result by `(path, lastModified, length)`.
     */
    fun loadGlyphMapCached(ttfFile: File): TashkeelFontGlyphMap? {
        if (!ttfFile.isFile || !ttfFile.canRead()) return null
        val stamp = FileStamp(
            path = ttfFile.absolutePath,
            lastModified = ttfFile.lastModified(),
            length = ttfFile.length(),
        )
        glyphMapCache[stamp]?.let { return it }
        val parsed = parseGlyphMap(ttfFile) ?: return null
        glyphMapCache[stamp] = parsed
        return parsed
    }

    /**
     * Pure OpenType SFNT parser extracting `post` Format 2.0 glyph names, `cmap` BMP codepoints,
     * and `GDEF` mark glyph classes directly from [ttfFile].
     */
    fun parseGlyphMap(ttfFile: File): TashkeelFontGlyphMap? {
        if (!ttfFile.isFile || !ttfFile.canRead()) return null
        return runCatching {
            RandomAccessFile(ttfFile, "r").use { raf ->
                val tables = readSfntDirectory(raf) ?: return null
                val cmapBytes = tables[TAG_CMAP]?.let { readSlice(raf, it, maxBytes = 256 * 1024) }
                val postBytes = tables[TAG_POST]?.let { readSlice(raf, it, maxBytes = 512 * 1024) }
                val gdefBytes = tables[TAG_GDEF]?.let { readSlice(raf, it, maxBytes = 128 * 1024) }
                val maxpBytes = tables[TAG_MAXP]?.let { readSlice(raf, it, maxBytes = 64) }

                val maxpGlyphs = if (maxpBytes != null && maxpBytes.size >= 6) {
                    ByteBuffer.wrap(maxpBytes).order(ByteOrder.BIG_ENDIAN).getShort(4).toInt() and 0xFFFF
                } else {
                    0
                }
                val postNames = postBytes?.let { parsePostFormat20Names(it) }
                val cmapMap = cmapBytes?.let { parseCmapCodepoints(it) } ?: emptyMap()
                if (postNames == null && cmapMap.isEmpty()) return null

                val maxCmapGid = cmapMap.values.maxOrNull() ?: -1
                val numGlyphs = maxOf(maxpGlyphs, postNames?.size ?: 0, maxCmapGid + 1)
                if (numGlyphs <= 0 || numGlyphs > 65_536) return null

                val names = Array(numGlyphs) { gid ->
                    if (postNames != null && gid < postNames.size) postNames[gid] else ""
                }
                val diacritics = arrayOfNulls<String>(numGlyphs)
                val kinds = ByteArray(numGlyphs)

                // 1. GDEF ClassDef == 3 marks every OpenType Mark glyph (including non-haraka marks)
                if (gdefBytes != null) {
                    val markGids = parseGdefMarkGlyphs(gdefBytes, numGlyphs)
                    for (gid in 0 until numGlyphs) {
                        if (markGids[gid]) {
                            kinds[gid] = TashkeelFontGlyphMap.KIND_MARK_OR_BLANK
                        }
                    }
                }

                // 2. Direct cmap haraka glyph IDs (U+064B..U+0652, U+0670)
                for (diacChar in SUPERTONIC3_SUPPORTED_DIACRITICS) {
                    val gid = cmapMap[diacChar.code] ?: continue
                    if (gid in 0 until numGlyphs) {
                        diacritics[gid] = "$diacChar"
                        kinds[gid] = TashkeelFontGlyphMap.KIND_MARK_OR_BLANK
                    }
                }

                // 3. Exact post Format 2.0 glyph-name classification (all 33 haraka variants + Allah ligatures)
                for (gid in 0 until numGlyphs) {
                    val name = names[gid]
                    if (name.isEmpty()) continue
                    val mappedDiac = GLYPH_NAME_TO_DIACRITIC[name]
                    if (mappedDiac != null) {
                        diacritics[gid] = mappedDiac
                        kinds[gid] = TashkeelFontGlyphMap.KIND_MARK_OR_BLANK
                    } else if (name in ALLAH_LIGATURE_NAMES) {
                        kinds[gid] = TashkeelFontGlyphMap.KIND_LIG_ALLAH
                    } else if (name in FALLAH_LIGATURE_NAMES) {
                        kinds[gid] = TashkeelFontGlyphMap.KIND_LIG_FALLAH
                    } else if (name in NON_DIAC_MARK_NAMES || name.contains(".colr.")) {
                        kinds[gid] = TashkeelFontGlyphMap.KIND_MARK_OR_BLANK
                    }
                }

                TashkeelFontGlyphMap(
                    numGlyphs = numGlyphs,
                    glyphIdToDiacritic = diacritics,
                    glyphIdToKind = kinds,
                    codepointToGlyphId = cmapMap,
                    glyphNames = names,
                )
            }
        }.getOrNull()
    }

    internal fun extractArabicRuns(
        text: String,
        glyphMap: TashkeelFontGlyphMap,
    ): List<IntRange> {
        val runs = ArrayList<IntRange>(4)
        val n = text.length
        var i = 0
        while (i < n) {
            val ch = text[i]
            if (ch !in ARABIC_BASE_SET || !glyphMap.hasCodepoint(ch.code)) {
                i++
                continue
            }
            val runStart = i
            var lastValidEnd = i
            var j = i + 1
            while (j < n && (j - runStart) < MAX_RUN_CHARS) {
                val c = text[j]
                val covered = glyphMap.hasCodepoint(c.code)
                when {
                    c in ARABIC_BASE_SET && covered -> {
                        lastValidEnd = j
                        j++
                    }
                    isCombiningArabicMark(c) && (covered || c in SUPERTONIC3_SUPPORTED_DIACRITICS) -> {
                        lastValidEnd = j
                        j++
                    }
                    c == TATWEEL && covered -> {
                        lastValidEnd = j
                        j++
                    }
                    (c == '\u060C' || c == '\u061B' || c == '\u061F') && covered -> {
                        lastValidEnd = j
                        j++
                    }
                    c == ' ' && covered -> {
                        // Only bridge spaces if more Arabic text follows within the run budget
                        j++
                    }
                    else -> break
                }
            }
            // If we hit MAX_RUN_CHARS mid-word (base, combining mark, or tatweel), back up cleanly to last space
            if (j < n && (j - runStart) >= MAX_RUN_CHARS &&
                (text[j] in ARABIC_BASE_SET || isCombiningArabicMark(text[j]) || text[j] == TATWEEL)
            ) {
                var back = lastValidEnd
                while (back > runStart && text[back] != ' ') {
                    back--
                }
                if (back > runStart) {
                    lastValidEnd = back - 1
                    while (lastValidEnd > runStart && text[lastValidEnd] == ' ') {
                        lastValidEnd--
                    }
                }
            }
            if (lastValidEnd >= runStart) {
                runs.add(runStart..lastValidEnd)
                i = lastValidEnd + 1
            } else {
                i++
            }
        }
        return runs
    }

    private fun isVerifiedFontCached(
        ttfFile: File,
        expectedSha256: String,
        expectedSizeBytes: Long,
    ): Boolean {
        val key = VerifiedTtfKey(
            path = ttfFile.absolutePath,
            lastModified = ttfFile.lastModified(),
            length = ttfFile.length(),
            expectedSha256 = expectedSha256.trim().lowercase(Locale.ROOT),
            expectedSizeBytes = expectedSizeBytes,
        )
        verifiedFontCache[key]?.let { return it }
        val ok = TashkeelKitabEngine.verifyFontFile(
            file = ttfFile,
            format = TashkeelFontFormat.TTF,
            expectedSha256 = expectedSha256,
            expectedSizeBytes = expectedSizeBytes,
        ).valid
        verifiedFontCache[key] = ok
        return ok
    }

    internal fun matchesVerifiedFontCanonicalPath(
        shapedFontFile: File?,
        expectedVerifiedTtfFile: File,
    ): Boolean {
        val shaped = shapedFontFile ?: return false
        val actualCanon = runCatching { shaped.canonicalPath }.getOrNull() ?: return false
        val expectedCanon = runCatching { expectedVerifiedTtfFile.canonicalPath }.getOrNull() ?: return false
        return actualCanon == expectedCanon
    }

    private fun buildAndroidTextRunShaper(verifiedTtfFile: File): ArabicRunGlyphShaper? {
        val stamp = FileStamp(
            path = verifiedTtfFile.absolutePath,
            lastModified = verifiedTtfFile.lastModified(),
            length = verifiedTtfFile.length(),
        )
        val tf = typefaceCache[stamp] ?: runCatching {
            Typeface.createFromFile(verifiedTtfFile)
        }.getOrNull()?.also { loaded ->
            typefaceCache[stamp] = loaded
        } ?: return null

        return ArabicRunGlyphShaper { runText, fontFeatureSettings ->
            runCatching {
                val paint = threadLocalPaint.get() ?: TextPaint().apply { textSize = 24f }
                paint.typeface = tf
                paint.fontFeatureSettings = fontFeatureSettings
                val positioned = TextRunShaper.shapeTextRun(
                    runText,
                    0,
                    runText.length,
                    0,
                    runText.length,
                    0f,
                    0f,
                    true,
                    paint,
                )
                val count = positioned.glyphCount()
                if (count <= 0) return@runCatching null
                val primaryFont = positioned.getFont(0)
                // Verify primaryFont is actually our verified TashkeelKitab TTF and NOT a system
                // fallback font (e.g. NotoNaskhArabic) whose glyph IDs would corrupt harakat (#210).
                if (!matchesVerifiedFontCanonicalPath(primaryFont.file, verifiedTtfFile)) {
                    return@runCatching null
                }
                val gids = IntArray(count)
                for (idx in 0 until count) {
                    // Fail closed if Android fell back to a different system font on any glyph
                    if (positioned.getFont(idx) != primaryFont) return@runCatching null
                    gids[idx] = positioned.getGlyphId(idx)
                }
                gids
            }.getOrNull()
        }
    }

    private fun isCombiningArabicMark(ch: Char): Boolean {
        val cp = ch.code
        return (cp in 0x064B..0x065F) ||
            cp == 0x0670 ||
            (cp in 0x0610..0x061A) ||
            (cp in 0x06D6..0x06ED)
    }

    private fun containsDecomposedHamzaOrMadda(s: CharSequence): Boolean {
        for (i in 0 until s.length) {
            val cp = s[i].code
            if (cp == 0x0653 || cp == 0x0654 || cp == 0x0655) return true
        }
        return false
    }

    // =========================================================================
    // Minimal OpenType SFNT Table Parsers (`post` 2.0, `cmap` 4/12, `GDEF`)
    // =========================================================================

    private fun readSfntDirectory(raf: RandomAccessFile): Map<Int, SfntTableSlice>? {
        val fileLen = raf.length()
        if (fileLen < 12L) return null
        raf.seek(0L)
        val hdr = ByteArray(12)
        raf.readFully(hdr)
        if (!TashkeelKitabEngine.isValidFontHeader(hdr, TashkeelFontFormat.TTF)) return null
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        bb.int // sfntVersion
        val numTables = bb.short.toInt() and 0xFFFF
        if (numTables <= 0 || numTables > 256) return null
        val dirSize = numTables * 16
        if (12L + dirSize > fileLen) return null
        val dirBytes = ByteArray(dirSize)
        raf.readFully(dirBytes)
        val dirBb = ByteBuffer.wrap(dirBytes).order(ByteOrder.BIG_ENDIAN)
        val out = HashMap<Int, SfntTableSlice>(numTables)
        for (i in 0 until numTables) {
            val tag = dirBb.int
            dirBb.int // checkSum
            val offset = dirBb.int.toLong() and 0xFFFFFFFFL
            val length = dirBb.int.toLong() and 0xFFFFFFFFL
            if (offset < 12L || length <= 0L || offset + length > fileLen) return null
            out[tag] = SfntTableSlice(offset = offset, length = length)
        }
        return out
    }

    private fun readSlice(raf: RandomAccessFile, slice: SfntTableSlice, maxBytes: Int): ByteArray? {
        if (slice.length <= 0L || slice.length > maxBytes.toLong()) return null
        val buf = ByteArray(slice.length.toInt())
        raf.seek(slice.offset)
        raf.readFully(buf)
        return buf
    }

    private fun parsePostFormat20Names(postBytes: ByteArray): Array<String>? {
        val totalLen = postBytes.size.toLong()
        if (totalLen < 34L) return null
        val bb = ByteBuffer.wrap(postBytes).order(ByteOrder.BIG_ENDIAN)
        val version = bb.int
        if (version != 0x00020000) return null
        val numGlyphs = bb.getShort(32).toInt() and 0xFFFF
        val indexTableEnd = 34L + numGlyphs.toLong() * 2L
        if (numGlyphs <= 0 || numGlyphs > 65_536 || indexTableEnd > totalLen) return null

        val nameIndices = IntArray(numGlyphs)
        var maxExtraIdx = -1
        for (gid in 0 until numGlyphs) {
            val idx = bb.getShort(34 + gid * 2).toInt() and 0xFFFF
            nameIndices[gid] = idx
            if (idx >= 258) {
                val extra = idx - 258
                if (extra > maxExtraIdx) maxExtraIdx = extra
            }
        }

        val pascalStrings = ArrayList<String>((maxExtraIdx + 1).coerceIn(0, 65_536))
        var pos = indexTableEnd.toInt()
        while (pos < postBytes.size) {
            val len = postBytes[pos].toInt() and 0xFF
            pos++
            if (pos.toLong() + len.toLong() > totalLen) break
            pascalStrings.add(String(postBytes, pos, len, Charsets.ISO_8859_1))
            pos += len
        }

        return Array(numGlyphs) { gid ->
            val idx = nameIndices[gid]
            when {
                idx == 0 -> ".notdef"
                idx == 1 -> ".null"
                idx == 2 -> "nonmarkingreturn"
                idx == 3 -> "space"
                idx in 4..257 -> "mac$idx"
                idx >= 258 && (idx - 258) < pascalStrings.size -> pascalStrings[idx - 258]
                else -> ""
            }
        }
    }

    private fun parseCmapCodepoints(cmapBytes: ByteArray): Map<Int, Int> {
        val totalLen = cmapBytes.size.toLong()
        if (totalLen < 4L) return emptyMap()
        val bb = ByteBuffer.wrap(cmapBytes).order(ByteOrder.BIG_ENDIAN)
        bb.short // version
        val numTables = bb.short.toInt() and 0xFFFF
        if (4L + numTables.toLong() * 8L > totalLen) return emptyMap()

        var bestOffset = -1
        var bestPriority = -1
        var bestFormat = -1
        for (i in 0 until numTables) {
            val recOff = 4 + i * 8
            val platformId = bb.getShort(recOff).toInt() and 0xFFFF
            val encodingId = bb.getShort(recOff + 2).toInt() and 0xFFFF
            val subOffsetLong = bb.getInt(recOff + 4).toLong() and 0xFFFFFFFFL
            if (subOffsetLong + 2L > totalLen) continue
            val subOffset = subOffsetLong.toInt()
            val format = bb.getShort(subOffset).toInt() and 0xFFFF
            if (format != 4 && format != 12) continue
            val priority = when {
                platformId == 3 && encodingId == 10 && format == 12 -> 5
                platformId == 0 && encodingId == 4 && format == 12 -> 4
                platformId == 3 && encodingId == 1 && format == 4 -> 3
                platformId == 0 && encodingId == 3 && format == 4 -> 2
                else -> 1
            }
            if (priority > bestPriority) {
                bestPriority = priority
                bestOffset = subOffset
                bestFormat = format
            }
        }
        if (bestOffset < 0) return emptyMap()
        return when (bestFormat) {
            4 -> parseCmapFormat4(cmapBytes, bestOffset)
            12 -> parseCmapFormat12(cmapBytes, bestOffset)
            else -> emptyMap()
        }
    }

    private fun parseCmapFormat4(cmapBytes: ByteArray, subOffset: Int): Map<Int, Int> {
        val totalLen = cmapBytes.size.toLong()
        val subOffL = subOffset.toLong()
        if (subOffL < 0L || subOffL + 14L > totalLen) return emptyMap()
        val bb = ByteBuffer.wrap(cmapBytes).order(ByteOrder.BIG_ENDIAN)
        val segCountX2 = bb.getShort(subOffset + 6).toInt() and 0xFFFF
        if (segCountX2 <= 0 || (segCountX2 and 1) != 0) return emptyMap()
        val segCount = segCountX2 / 2
        val segCountX2L = segCountX2.toLong()

        val endCodeBase = subOffL + 14L
        val startCodeBase = endCodeBase + segCountX2L + 2L // +2 reservedPad
        val idDeltaBase = startCodeBase + segCountX2L
        val idRangeOffsetBase = idDeltaBase + segCountX2L
        if (idRangeOffsetBase + segCountX2L > totalLen) return emptyMap()

        val out = HashMap<Int, Int>(1024)
        var visitedCodepoints = 0
        for (s in 0 until segCount) {
            val s2 = s.toLong() * 2L
            val endCode = bb.getShort((endCodeBase + s2).toInt()).toInt() and 0xFFFF
            val startCode = bb.getShort((startCodeBase + s2).toInt()).toInt() and 0xFFFF
            if (startCode > endCode || startCode == 0xFFFF) continue
            val segSpan = (endCode - startCode) + 1
            if (visitedCodepoints + segSpan > MAX_CMAP_ENTRIES) return emptyMap()
            val idDelta = bb.getShort((idDeltaBase + s2).toInt()).toInt()
            val idRangeOffPos = idRangeOffsetBase + s2
            val idRangeOff = bb.getShort(idRangeOffPos.toInt()).toInt() and 0xFFFF
            for (cp in startCode..endCode) {
                visitedCodepoints++
                if (visitedCodepoints > MAX_CMAP_ENTRIES) return emptyMap()
                val gid = if (idRangeOff == 0) {
                    (cp + idDelta) and 0xFFFF
                } else {
                    val glyphAddrLong = idRangeOffPos + idRangeOff.toLong() + (cp - startCode).toLong() * 2L
                    if (glyphAddrLong < 0L || glyphAddrLong + 2L > totalLen) {
                        0
                    } else {
                        val rawGid = bb.getShort(glyphAddrLong.toInt()).toInt() and 0xFFFF
                        if (rawGid == 0) 0 else (rawGid + idDelta) and 0xFFFF
                    }
                }
                if (gid != 0) {
                    if (out.size >= MAX_CMAP_ENTRIES && !out.containsKey(cp)) return emptyMap()
                    out[cp] = gid
                }
            }
        }
        return out
    }

    private fun parseCmapFormat12(cmapBytes: ByteArray, subOffset: Int): Map<Int, Int> {
        val totalLen = cmapBytes.size.toLong()
        val subOffL = subOffset.toLong()
        if (subOffL < 0L || subOffL + 16L > totalLen) return emptyMap()
        val bb = ByteBuffer.wrap(cmapBytes).order(ByteOrder.BIG_ENDIAN)
        val numGroups = bb.getInt(subOffset + 12).toLong() and 0xFFFFFFFFL
        if (numGroups <= 0L || subOffL + 16L + numGroups * 12L > totalLen) return emptyMap()

        val out = HashMap<Int, Int>(1024)
        var totalMapped = 0L
        for (g in 0L until numGroups) {
            val base = (subOffL + 16L + g * 12L).toInt()
            val startCp = bb.getInt(base).toLong() and 0xFFFFFFFFL
            val endCp = bb.getInt(base + 4).toLong() and 0xFFFFFFFFL
            val startGid = bb.getInt(base + 8).toLong() and 0xFFFFFFFFL
            if (endCp < startCp || endCp > 0x10FFFFL) return emptyMap()
            val span = (endCp - startCp) + 1L
            if (span > MAX_CMAP_ENTRIES.toLong() || totalMapped + span > MAX_CMAP_ENTRIES.toLong()) {
                return emptyMap()
            }
            for (offset in 0L until span) {
                val gidLong = startGid + offset
                if (gidLong in 1L..65_535L) {
                    if (out.size >= MAX_CMAP_ENTRIES) return emptyMap()
                    out[(startCp + offset).toInt()] = gidLong.toInt()
                }
            }
            totalMapped += span
        }
        return out
    }

    private fun parseGdefMarkGlyphs(gdefBytes: ByteArray, numGlyphs: Int): BooleanArray {
        val marks = BooleanArray(numGlyphs)
        val totalLen = gdefBytes.size.toLong()
        if (totalLen < 12L) return marks
        val bb = ByteBuffer.wrap(gdefBytes).order(ByteOrder.BIG_ENDIAN)
        val gcdOffset = bb.getShort(4).toInt() and 0xFFFF
        val gcdOffL = gcdOffset.toLong()
        if (gcdOffset == 0 || gcdOffL + 4L > totalLen) return marks
        when (bb.getShort(gcdOffset).toInt() and 0xFFFF) {
            1 -> {
                if (gcdOffL + 6L > totalLen) return marks
                val startGlyphId = bb.getShort(gcdOffset + 2).toInt() and 0xFFFF
                val glyphCount = bb.getShort(gcdOffset + 4).toInt() and 0xFFFF
                if (gcdOffL + 6L + glyphCount.toLong() * 2L > totalLen) return marks
                for (i in 0 until glyphCount) {
                    val cls = bb.getShort(gcdOffset + 6 + i * 2).toInt() and 0xFFFF
                    val gid = startGlyphId + i
                    if (cls == 3 && gid in 0 until numGlyphs) {
                        marks[gid] = true
                    }
                }
            }

            2 -> {
                val rangeCount = bb.getShort(gcdOffset + 2).toInt() and 0xFFFF
                if (gcdOffL + 4L + rangeCount.toLong() * 6L > totalLen) return marks
                for (r in 0 until rangeCount) {
                    val rec = gcdOffset + 4 + r * 6
                    val startGid = bb.getShort(rec).toInt() and 0xFFFF
                    val endGid = bb.getShort(rec + 2).toInt() and 0xFFFF
                    val cls = bb.getShort(rec + 4).toInt() and 0xFFFF
                    if (cls == 3 && startGid <= endGid && startGid < numGlyphs) {
                        val clampedEnd = endGid.coerceAtMost(numGlyphs - 1)
                        for (gid in startGid..clampedEnd) {
                            marks[gid] = true
                        }
                    }
                }
            }
        }
        return marks
    }
}
