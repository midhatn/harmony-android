// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.arabic

import android.content.Context
import android.graphics.Typeface
import android.webkit.WebResourceResponse
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import com.harmony.qwen4.data.QuranQuoteGuard
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.quran.TajweedPaletteTheme
import com.harmony.qwen4.ui.ArtifactExtractor
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.pow

/**
 * Live zero-mutation OpenType auto-diacritization modes powered by `TashkeelKitab-Harmony`
 * (MIT OpenType rules + SIL OFL 1.1 font outlines derived from Kitab / Scheherazade New).
 *
 * - [OFF]: Disabled (standard `Fasila Sans` / system font).
 * - [INTERNAL_SS01]: Internal vowels only (`font-feature-settings: "ss01" 1`, 96.9% MSA accuracy,
 *   keeps shadda and dagger alif while suppressing word-final syntactic case endings).
 * - [FULL]: Full auto-diacritization (`ccmp` default, 93.7% MSA / 100.00% 6,236-ayah Quran).
 */
enum class AutoTashkeelMode(
    val wire: String,
    val fontFeatureSettings: String?,
    val cssFeatureSettings: String?,
) {
    OFF(
        wire = "off",
        fontFeatureSettings = null,
        cssFeatureSettings = null,
    ),
    INTERNAL_SS01(
        wire = "internal_ss01",
        fontFeatureSettings = "\"ss01\" 1",
        cssFeatureSettings = "\"ss01\" 1",
    ),
    FULL(
        wire = "full",
        fontFeatureSettings = "\"ccmp\" 1",
        cssFeatureSettings = "\"ccmp\" 1",
    ),
    ;

    val isEnabled: Boolean
        get() = this != OFF

    fun nextMode(): AutoTashkeelMode = when (this) {
        OFF -> INTERNAL_SS01
        INTERNAL_SS01 -> FULL
        FULL -> OFF
    }

    companion object {
        fun fromWire(raw: String?): AutoTashkeelMode = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "internal_ss01", "internal", "ss01" -> INTERNAL_SS01
            "full", "ccmp" -> FULL
            else -> OFF
        }
    }
}

/**
 * Verified 5-entry `COLR/CPAL` palette table embedded inside `TashkeelKitab-Harmony.{ttf,woff2}`.
 * Indices `0..4` correspond verbatim to the font's `CPAL` table entries, with WCAG 2.1 AA
 * (`>= 4.5:1`) Light/Sepia and Dark surface hex overrides applied cleanly in Compose & WebView.
 */
enum class TashkeelCpalPalette(
    val index: Int,
    val wire: String,
    val cssIdentifier: String,
    val hexColor: String,
    val darkSurfaceHexColor: String = hexColor,
    val rawFontHexColor: String = hexColor,
) {
    BLUE(
        index = 0,
        wire = "blue",
        cssIdentifier = "--harmony-tashkeel-blue",
        hexColor = "#2563EB",
        darkSurfaceHexColor = "#60A5FA",
        rawFontHexColor = "#2563EB",
    ),
    BLACK(
        index = 1,
        wire = "black",
        cssIdentifier = "--harmony-tashkeel-black",
        hexColor = "#111827",
        darkSurfaceHexColor = "#F3F4F6",
        rawFontHexColor = "#111827",
    ),
    WHITE(
        index = 2,
        wire = "white",
        cssIdentifier = "--harmony-tashkeel-white",
        hexColor = "#F3F4F6",
        darkSurfaceHexColor = "#F3F4F6",
        rawFontHexColor = "#F3F4F6",
    ),
    AMBER(
        index = 3,
        wire = "amber",
        cssIdentifier = "--harmony-tashkeel-amber",
        hexColor = "#9A4D00",
        darkSurfaceHexColor = "#F59E0B",
        rawFontHexColor = "#D97706",
    ),
    EMERALD(
        index = 4,
        wire = "emerald",
        cssIdentifier = "--harmony-tashkeel-emerald",
        hexColor = "#047857",
        darkSurfaceHexColor = "#34D399",
        rawFontHexColor = "#059669",
    ),
    ;

    /**
     * Returns the WCAG 2.1 AA (`>= 4.5:1`) hex color tuned for [surface] (`LIGHT` / `SEPIA` vs `DARK`).
     */
    fun hexColorFor(surface: TashkeelSurfaceTheme): String = when (surface) {
        TashkeelSurfaceTheme.DARK -> darkSurfaceHexColor
        TashkeelSurfaceTheme.LIGHT,
        TashkeelSurfaceTheme.SEPIA,
        -> if (this == WHITE) BLACK.hexColor else hexColor
    }

    /**
     * Returns `true` when rendering this raw palette directly on [surface] would violate WCAG
     * legibility (e.g., `BLACK` `#111827` on Dark `#0E1015` = `1.07:1`, or `WHITE` `#F3F4F6` on
     * Light `#FFFFFF` = `1.10:1` / Sepia `#FBF4E4` = `1.00:1`).
     */
    fun isLowContrastOnSurface(surface: TashkeelSurfaceTheme): Boolean = when (surface) {
        TashkeelSurfaceTheme.DARK -> this == BLACK
        TashkeelSurfaceTheme.LIGHT,
        TashkeelSurfaceTheme.SEPIA,
        -> this == WHITE
    }

    companion object {
        fun fromIndex(index: Int): TashkeelCpalPalette =
            entries.firstOrNull { it.index == index } ?: BLUE

        fun fromWire(raw: String?): TashkeelCpalPalette? =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) }
    }
}

/**
 * User preference for `COLR/CPAL` palette selection: [AUTO] adapts automatically to Light / Dark /
 * Sepia reading surfaces, while explicit entries lock any of the 5 built-in `CPAL` palettes (`0..4`).
 */
enum class TashkeelPaletteChoice(
    val wire: String,
    val fixedPalette: TashkeelCpalPalette?,
) {
    AUTO("auto", null),
    BLUE("blue", TashkeelCpalPalette.BLUE),
    BLACK("black", TashkeelCpalPalette.BLACK),
    WHITE("white", TashkeelCpalPalette.WHITE),
    AMBER("amber", TashkeelCpalPalette.AMBER),
    EMERALD("emerald", TashkeelCpalPalette.EMERALD),
    ;

    companion object {
        fun fromWire(raw: String?): TashkeelPaletteChoice =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

/**
 * Surface brightness / reading theme used for automatic `COLR/CPAL` palette mapping.
 */
enum class TashkeelSurfaceTheme {
    LIGHT,
    DARK,
    SEPIA,
    ;

    companion object {
        fun fromDarkFlag(isDark: Boolean): TashkeelSurfaceTheme =
            if (isDark) DARK else LIGHT

        fun fromTajweedTheme(theme: TajweedPaletteTheme): TashkeelSurfaceTheme = when (theme) {
            TajweedPaletteTheme.LIGHT -> LIGHT
            TajweedPaletteTheme.DARK -> DARK
            TajweedPaletteTheme.SEPIA -> SEPIA
        }
    }
}

/**
 * On-demand / Option 1 Core font artifacts for `TashkeelKitab-Harmony` stored under
 * `context.noBackupFilesDir/fonts/` (with automatic secondary discovery in `noBackupFilesDir/models/`)
 * so the APK stays lean with zero binary font bloat in git.
 */
enum class TashkeelFontFormat(
    val filename: String,
    val expectedSizeBytes: Long,
    val expectedSha256: String,
    val remoteRelativePath: String,
    val mimeType: String,
    val cssFormat: String,
    val virtualSandboxPath: String,
) {
    TTF(
        filename = "TashkeelKitab-Harmony.ttf",
        expectedSizeBytes = 10_870_504L,
        expectedSha256 = "ee906ff98eb7c6a86cd3558fad1f78141844a688188850b6941bca8e41e0e4c5",
        remoteRelativePath = "core/TashkeelKitab-Harmony.ttf",
        mimeType = "font/ttf",
        cssFormat = "truetype",
        virtualSandboxPath = "__harmony_tashkeel.ttf",
    ),
    WOFF2(
        filename = "TashkeelKitab-Harmony.woff2",
        expectedSizeBytes = 1_854_144L,
        expectedSha256 = "505102fa0715edbb0c5ca4c96c32f600655f7b4434b7b0961fb3778c5c2fcb19",
        remoteRelativePath = "core/TashkeelKitab-Harmony.woff2",
        mimeType = "font/woff2",
        cssFormat = "woff2",
        virtualSandboxPath = "__harmony_tashkeel.woff2",
    ),
    ;

    val downloadUrl: String
        get() = "${ModelCatalog.HF_BASE_URL}$remoteRelativePath"

    val virtualSandboxUrl: String
        get() = "${ArtifactExtractor.HARMONY_BASE_URL}$virtualSandboxPath"
}

@Immutable
data class TashkeelFontVerificationResult(
    val valid: Boolean,
    val format: TashkeelFontFormat,
    val file: File? = null,
    val sizeBytes: Long = 0L,
    val actualSha256: String = "",
    val errorReason: String = "",
)

/**
 * Lightweight immutable render state (0 B Base64 heap!) provided via [LocalTashkeelRenderState]
 * to non-Quran Arabic Chat messages, Personal Notes (`UserNotesSheet`), and Sandboxed Live Canvas
 * (`LiveArtifactPreview` / `LiveCanvasSheet`).
 */
@Immutable
data class TashkeelRenderState(
    val mode: AutoTashkeelMode = AutoTashkeelMode.OFF,
    val paletteChoice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
    val effectivePalette: TashkeelCpalPalette = TashkeelCpalPalette.BLUE,
    val composeFontFamily: FontFamily? = null,
    val ttfInstalled: Boolean = false,
    val woff2Installed: Boolean = false,
    val verifiedTtfFile: File? = null,
    val webViewFontFormat: TashkeelFontFormat? = null,
    val webViewFontFile: File? = null,
) {
    val canApplyInCompose: Boolean
        get() = mode.isEnabled && composeFontFamily != null

    val hasWebViewFont: Boolean
        get() = webViewFontFormat != null && webViewFontFile != null

    companion object {
        val Disabled = TashkeelRenderState()
    }
}

val LocalTashkeelRenderState = staticCompositionLocalOf { TashkeelRenderState.Disabled }

/**
 * Pure JVM-testable controller for `TashkeelKitab-Harmony` live Arabic auto-diacritization:
 * - Resolves Light/Dark/Sepia `COLR/CPAL` palettes (`0` Blue / `1` Black / `2` White / `3` Amber / `4` Emerald)
 * - Lazily materializes `CPAL` v0 default-palette TTF derivatives in `cacheDir` for full Compose
 *   `COLR/CPAL` palette parity in Chat & Personal Notes (with exact SFNT & `head.checkSumAdjustment`)
 * - Enforces the Sacred Quran & Tajweed v2 exclusion guardrail (NEVER overrides `hqur_v1.q4qr`
 *   canonical Quranic quotes or Tajweed colored spans!)
 * - Performs fail-closed magic-header + size + SHA-256 verification for on-demand fonts in
 *   `noBackupFilesDir/fonts/` (and Option 1 Core `noBackupFilesDir/models/`)
 * - Serves verified fonts to Sandboxed Live Canvas WebViews via exact same-origin virtual URLs
 *   (`https://harmony.local/__harmony_tashkeel.{woff2,ttf}`) intercepted in `shouldInterceptRequest`
 *   (avoiding Chromium's 2 MiB `url::kMaxURLChars` `data:` URI limit and keeping 0 B heap bloat!).
 */
object TashkeelKitabEngine {

    const val FONT_SUBDIR: String = "fonts"
    const val CSS_FONT_FAMILY: String = "Tashkeel Kitab Harmony"
    const val MAX_IMPORT_BYTES: Long = 16L * 1024L * 1024L
    const val DERIVED_CPAL_PREFIX: String = "tashkeel_harmony_cpal_"

    val VIRTUAL_WOFF2_URL: String = TashkeelFontFormat.WOFF2.virtualSandboxUrl
    val VIRTUAL_TTF_URL: String = TashkeelFontFormat.TTF.virtualSandboxUrl

    // Exact 4-byte font magic headers & blocked ELF signature
    private val MAGIC_TTF_SFNT = byteArrayOf(0x00, 0x01, 0x00, 0x00)
    private val MAGIC_OTF_OTTO = byteArrayOf('O'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte(), 'O'.code.toByte())
    private val MAGIC_WOFF2 = byteArrayOf('w'.code.toByte(), 'O'.code.toByte(), 'F'.code.toByte(), '2'.code.toByte())
    private val MAGIC_ELF = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())

    private const val TAG_CPAL: Int = 0x4350414C // "CPAL"
    private const val TAG_HEAD: Int = 0x68656164 // "head"
    private const val OPENTYPE_HEAD_CHECKSUM_MAGIC: Long = 0xB1B0AFBAL

    private val SHA256_HEX_RE = Regex("^[0-9a-f]{64}$")
    private val CLASS_QURAN_CANONICAL_RE = Regex("(?i)\\bclass\\s*=\\s*[\"'][^\"']*\\bquran-canonical\\b[^\"']*[\"']")

    private val SACRED_QURAN_MARKERS = listOf(
        "<quran_verification>",
        "<quran_tajweed_analysis>",
        "hqur_v1.q4qr",
        "data-harmony-quran=\"true\"",
        "data-harmony-quran='true'",
        "class=\"quran-canonical\"",
        "class='quran-canonical'",
    )

    private data class VerifiedFileStamp(
        val path: String,
        val lastModified: Long,
        val length: Long,
        val expectedSha256: String,
    )

    private val verifiedCache = ConcurrentHashMap<VerifiedFileStamp, Boolean>()

    /**
     * Resolves the effective `COLR/CPAL` palette (`0..4`) for [surface] and [choice] with a
     * surface-aware WCAG 2.1 AA contrast guard:
     * - [TashkeelPaletteChoice.AUTO] maps:
     *   - [TashkeelSurfaceTheme.LIGHT] -> [TashkeelCpalPalette.BLUE] (`0`, `#2563EB`)
     *   - [TashkeelSurfaceTheme.DARK] -> [TashkeelCpalPalette.WHITE] (`2`, `#F3F4F6`)
     *   - [TashkeelSurfaceTheme.SEPIA] -> [TashkeelCpalPalette.AMBER] (`3`, `#9A4D00`)
     * - Explicit choices (`BLUE`, `BLACK`, `WHITE`, `AMBER`, `EMERALD`) override cleanly EXCEPT
     *   invisible combinations (`BLACK` on `DARK` = `1.07:1` -> guarded to `WHITE`; `WHITE` on
     *   `LIGHT`/`SEPIA` = `1.10:1`/`1.00:1` -> guarded to `BLACK`).
     */
    fun resolveCpalPalette(
        surface: TashkeelSurfaceTheme,
        choice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
    ): TashkeelCpalPalette {
        val fixed = choice.fixedPalette
        if (fixed != null) {
            return when {
                surface == TashkeelSurfaceTheme.DARK && fixed == TashkeelCpalPalette.BLACK -> TashkeelCpalPalette.WHITE
                (surface == TashkeelSurfaceTheme.LIGHT || surface == TashkeelSurfaceTheme.SEPIA) && fixed == TashkeelCpalPalette.WHITE ->
                    TashkeelCpalPalette.BLACK
                else -> fixed
            }
        }
        return when (surface) {
            TashkeelSurfaceTheme.LIGHT -> TashkeelCpalPalette.BLUE
            TashkeelSurfaceTheme.DARK -> TashkeelCpalPalette.WHITE
            TashkeelSurfaceTheme.SEPIA -> TashkeelCpalPalette.AMBER
        }
    }

    /**
     * Returns `true` when [choice] would produce an invisible contrast pair on [surface] and was
     * automatically guarded by [resolveCpalPalette].
     */
    fun isChoiceContrastGuarded(
        surface: TashkeelSurfaceTheme,
        choice: TashkeelPaletteChoice,
    ): Boolean {
        val fixed = choice.fixedPalette ?: return false
        return fixed.isLowContrastOnSurface(surface)
    }

    /**
     * Resolves the exact WCAG 2.1 AA (`>= 4.5:1`) hex color for [surface] and [choice].
     */
    fun resolveEffectiveHexColor(
        surface: TashkeelSurfaceTheme,
        choice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
    ): String = resolveCpalPalette(surface, choice).hexColorFor(surface)

    /**
     * Exact W3C WCAG 2.1 relative luminance contrast ratio between two `#RRGGBB` hex colors.
     */
    fun wcagContrastRatio(fgHex: String, bgHex: String): Double {
        fun linearize(channel: Int): Double {
            val c = (channel and 0xFF) / 255.0
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        fun relLum(hex: String): Double {
            val clean = hex.trim().removePrefix("#")
            val rgb = clean.toLong(16).toInt()
            val r = (rgb ushr 16) and 0xFF
            val g = (rgb ushr 8) and 0xFF
            val b = rgb and 0xFF
            return 0.2126 * linearize(r) + 0.7152 * linearize(g) + 0.0722 * linearize(b)
        }
        val l1 = relLum(fgHex)
        val l2 = relLum(bgHex)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    fun resolveCpalPaletteForDarkTheme(
        isDarkTheme: Boolean,
        choice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
    ): TashkeelCpalPalette = resolveCpalPalette(
        surface = TashkeelSurfaceTheme.fromDarkFlag(isDarkTheme),
        choice = choice,
    )

    /**
     * Fast O(N) Arabic script detector (ignoring ornate Quran parentheses `U+FD3E`/`U+FD3F`).
     */
    fun containsArabicScript(text: CharSequence): Boolean {
        for (i in 0 until text.length) {
            val cp = text[i].code
            if (cp == 0xFD3E || cp == 0xFD3F) continue
            if (cp in 0x0600..0x06FF ||
                cp in 0x0750..0x077F ||
                cp in 0x0870..0x08FF ||
                cp in 0xFB50..0xFDFF ||
                cp in 0xFE70..0xFEFF
            ) {
                return true
            }
        }
        return false
    }

    /**
     * Sacred Quran & Tajweed v2 Exclusion Guardrail:
     * returns `true` whenever [text] contains canonical Quranic quote delimiters (`﴿...﴾`),
     * Mushaf structural/waqf codepoints (`U+06D6..U+06ED` incl. `۝` End-of-Ayah `U+06DD`,
     * `۞` Rub el Hizb `U+06DE`, `۩` Sajdah `U+06E9`), or Harmony Quran verifier / Tajweed
     * annotations (`hqur_v1.q4qr`, `<quran_verification>`, `<quran_tajweed_analysis>`).
     *
     * Such text MUST remain strictly governed by canonical `hqur_v1.q4qr` Uthmani text and
     * `QuranTajweedRenderer` — NEVER overridden by `TashkeelKitab-Harmony`!
     */
    fun isSacredQuranOrTajweedText(text: CharSequence): Boolean {
        if (text.isEmpty()) return false
        if (QuranQuoteGuard.containsOrnateQuranQuotes(text)) return true
        for (i in 0 until text.length) {
            val cp = text[i].code
            // Exclude mid-stream ornate Quran delimiters (﴿ / ﴾) immediately before the closing
            // delimiter arrives, plus Mushaf structural/waqf codepoints (U+06D6..U+06ED).
            if (cp == 0xFD3E || cp == 0xFD3F || cp in 0x06D6..0x06ED) return true
        }
        val raw = text.toString()
        for (marker in SACRED_QURAN_MARKERS) {
            if (raw.contains(marker, ignoreCase = true)) return true
        }
        if (CLASS_QURAN_CANONICAL_RE.containsMatchIn(raw)) return true
        return false
    }

    /**
     * Master eligibility gate deciding whether `TashkeelKitab-Harmony` may style [text].
     * Fail-closed: returns `false` when [mode] is [AutoTashkeelMode.OFF], when [fontReady] is
     * `false`, when [isSacredQuranOrTajweed] is `true`, when [isSacredQuranOrTajweedText] matches,
     * or when [text] contains no Arabic script.
     */
    fun shouldApplyAutoTashkeel(
        text: CharSequence,
        mode: AutoTashkeelMode,
        isSacredQuranOrTajweed: Boolean = false,
        fontReady: Boolean = true,
    ): Boolean {
        if (!mode.isEnabled || !fontReady) return false
        if (isSacredQuranOrTajweed || isSacredQuranOrTajweedText(text)) return false
        return containsArabicScript(text)
    }

    /**
     * Applies `TashkeelKitab-Harmony` font + OpenType `fontFeatureSettings` (`"ss01" 1` or
     * `"ccmp" 1`) to [baseStyle] strictly for eligible non-Quran Arabic text.
     *
     * Preserves `letterSpacing = TextUnit.Unspecified` so connected Arabic glyphs NEVER disconnect,
     * guarantees `lineHeight >= 1.6.em` when unspecified so stacked harakat never clip, and falls
     * back cleanly to [baseStyle] whenever the font is not installed or the Sacred Quran guardrail fires.
     */
    fun resolveTextStyle(
        baseStyle: TextStyle,
        text: CharSequence,
        state: TashkeelRenderState,
        isSacredQuranOrTajweed: Boolean = false,
    ): TextStyle {
        val fontFamily = state.composeFontFamily ?: return baseStyle
        if (!shouldApplyAutoTashkeel(text, state.mode, isSacredQuranOrTajweed, fontReady = true)) {
            return baseStyle
        }
        return baseStyle.copy(
            fontFamily = fontFamily,
            fontFeatureSettings = state.mode.fontFeatureSettings,
            letterSpacing = TextUnit.Unspecified,
            lineHeight = if (baseStyle.lineHeight == TextUnit.Unspecified) 1.6.em else baseStyle.lineHeight,
        )
    }

    fun isValidFontHeader(headerBytes: ByteArray, format: TashkeelFontFormat): Boolean {
        if (headerBytes.size < 4) return false
        if (matchesMagic(headerBytes, MAGIC_ELF)) return false
        return when (format) {
            TashkeelFontFormat.TTF ->
                matchesMagic(headerBytes, MAGIC_TTF_SFNT) || matchesMagic(headerBytes, MAGIC_OTF_OTTO)
            TashkeelFontFormat.WOFF2 ->
                matchesMagic(headerBytes, MAGIC_WOFF2)
        }
    }

    fun detectFontFormatFromHeader(headerBytes: ByteArray): TashkeelFontFormat? {
        if (headerBytes.size < 4) return null
        if (matchesMagic(headerBytes, MAGIC_ELF)) return null
        return when {
            matchesMagic(headerBytes, MAGIC_WOFF2) -> TashkeelFontFormat.WOFF2
            matchesMagic(headerBytes, MAGIC_TTF_SFNT) || matchesMagic(headerBytes, MAGIC_OTF_OTTO) -> TashkeelFontFormat.TTF
            else -> null
        }
    }

    fun fontsDir(context: Context): File =
        File(context.noBackupFilesDir, FONT_SUBDIR).apply { mkdirs() }

    /**
     * Fail-closed SHA-256 + magic-header + byte-size verification for an installed or staged
     * `TashkeelKitab-Harmony` font file.
     */
    fun verifyFontFile(
        file: File,
        format: TashkeelFontFormat,
        expectedSha256: String = format.expectedSha256,
        expectedSizeBytes: Long = format.expectedSizeBytes,
    ): TashkeelFontVerificationResult {
        if (!file.isFile || !file.canRead()) {
            return TashkeelFontVerificationResult(
                valid = false,
                format = format,
                file = file,
                errorReason = "Font file not found or unreadable: ${file.name}",
            )
        }
        val actualSize = file.length()
        if (actualSize <= 4L) {
            return TashkeelFontVerificationResult(
                valid = false,
                format = format,
                file = file,
                sizeBytes = actualSize,
                errorReason = "Font file is empty or truncated (${file.name})",
            )
        }
        if (expectedSizeBytes > 0L && actualSize != expectedSizeBytes) {
            return TashkeelFontVerificationResult(
                valid = false,
                format = format,
                file = file,
                sizeBytes = actualSize,
                errorReason = "Size mismatch for ${file.name}: expected $expectedSizeBytes B, got $actualSize B",
            )
        }
        val digest = MessageDigest.getInstance("SHA-256")
        val header = ByteArray(4)
        var headerRead = 0
        val buf = ByteArray(64 * 1024)
        runCatching {
            FileInputStream(file).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    if (headerRead < 4) {
                        val take = minOf(4 - headerRead, n)
                        System.arraycopy(buf, 0, header, headerRead, take)
                        headerRead += take
                    }
                    digest.update(buf, 0, n)
                }
            }
        }.onFailure { err ->
            return TashkeelFontVerificationResult(
                valid = false,
                format = format,
                file = file,
                sizeBytes = actualSize,
                errorReason = "Failed reading font file: ${err.message ?: "I/O error"}",
            )
        }
        if (headerRead < 4 || !isValidFontHeader(header, format)) {
            return TashkeelFontVerificationResult(
                valid = false,
                format = format,
                file = file,
                sizeBytes = actualSize,
                errorReason = "Invalid ${format.name} magic header in ${file.name}",
            )
        }
        val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
        val normalizedExpected = expectedSha256.trim().lowercase(Locale.ROOT)
        if (!SHA256_HEX_RE.matches(normalizedExpected)) {
            return TashkeelFontVerificationResult(
                valid = false,
                format = format,
                file = file,
                sizeBytes = actualSize,
                actualSha256 = actualHex,
                errorReason = "Expected SHA-256 digest is missing or malformed for ${file.name}",
            )
        }
        if (actualHex != normalizedExpected) {
            return TashkeelFontVerificationResult(
                valid = false,
                format = format,
                file = file,
                sizeBytes = actualSize,
                actualSha256 = actualHex,
                errorReason = "SHA-256 mismatch for ${file.name}: expected ${normalizedExpected.take(12)}…, got ${actualHex.take(12)}…",
            )
        }
        return TashkeelFontVerificationResult(
            valid = true,
            format = format,
            file = file,
            sizeBytes = actualSize,
            actualSha256 = actualHex,
        )
    }

    private fun isVerifiedFontFileCached(
        file: File,
        format: TashkeelFontFormat,
        expectedSha256: String = format.expectedSha256,
        expectedSizeBytes: Long = format.expectedSizeBytes,
    ): Boolean {
        if (!file.isFile || !file.canRead()) return false
        val stamp = VerifiedFileStamp(
            path = file.absolutePath,
            lastModified = file.lastModified(),
            length = file.length(),
            expectedSha256 = expectedSha256.trim().lowercase(Locale.ROOT),
        )
        verifiedCache[stamp]?.let { return it }
        val ok = verifyFontFile(
            file = file,
            format = format,
            expectedSha256 = expectedSha256,
            expectedSizeBytes = expectedSizeBytes,
        ).valid
        verifiedCache[stamp] = ok
        return ok
    }

    /**
     * Resolves a verified font file checking `noBackupFilesDir/fonts/` first and then Option 1
     * Core `noBackupFilesDir/models/`, caching verified `(path, mtime, size)` stamps to avoid
     * repeated disk hashing.
     */
    fun resolveVerifiedFont(
        fontsDir: File,
        modelsDir: File? = null,
        format: TashkeelFontFormat,
        expectedSha256: String = format.expectedSha256,
        expectedSizeBytes: Long = format.expectedSizeBytes,
    ): File? {
        val candidates = buildList {
            add(File(fontsDir, format.filename))
            if (modelsDir != null) {
                add(File(modelsDir, format.filename))
            }
        }
        for (cand in candidates) {
            if (isVerifiedFontFileCached(cand, format, expectedSha256, expectedSizeBytes)) {
                return cand
            }
        }
        return null
    }

    fun clearVerificationCache() {
        verifiedCache.clear()
    }

    /**
     * Atomically imports and verifies a `TashkeelKitab-Harmony` `.ttf` or `.woff2` stream into
     * [fontsDir] (`noBackupFilesDir/fonts/`). Fail-closed: deletes temporary staged bytes on any
     * header, size, or SHA-256 mismatch so untrusted or corrupt fonts can never persist on disk.
     */
    fun importVerifiedFont(
        input: InputStream,
        fontsDir: File,
        format: TashkeelFontFormat? = null,
        expectedSha256: String? = null,
        expectedSizeBytes: Long? = null,
    ): TashkeelFontVerificationResult {
        fontsDir.mkdirs()
        val tempFile = File(fontsDir, ".tashkeel_import_${System.nanoTime()}.tmp")
        var totalWritten = 0L
        val header = ByteArray(4)
        var headerRead = 0
        try {
            FileOutputStream(tempFile).use { fos ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    totalWritten += n
                    if (totalWritten > MAX_IMPORT_BYTES) {
                        return TashkeelFontVerificationResult(
                            valid = false,
                            format = format ?: TashkeelFontFormat.TTF,
                            sizeBytes = totalWritten,
                            errorReason = "Font exceeds ${MAX_IMPORT_BYTES / (1024L * 1024L)} MiB safety limit",
                        )
                    }
                    if (headerRead < 4) {
                        val take = minOf(4 - headerRead, n)
                        System.arraycopy(buf, 0, header, headerRead, take)
                        headerRead += take
                    }
                    fos.write(buf, 0, n)
                }
                fos.flush()
            }

            val resolvedFormat = format ?: detectFontFormatFromHeader(header) ?: return TashkeelFontVerificationResult(
                valid = false,
                format = TashkeelFontFormat.TTF,
                sizeBytes = totalWritten,
                errorReason = "Unsupported or non-font header (expected TrueType .ttf or WOFF2 .woff2)",
            )
            val targetSha = expectedSha256?.takeIf { it.isNotBlank() } ?: resolvedFormat.expectedSha256
            val targetSize = expectedSizeBytes ?: resolvedFormat.expectedSizeBytes

            val verification = verifyFontFile(
                file = tempFile,
                format = resolvedFormat,
                expectedSha256 = targetSha,
                expectedSizeBytes = targetSize,
            )
            if (!verification.valid) {
                return verification.copy(file = null)
            }

            val dest = File(fontsDir, resolvedFormat.filename)
            atomicReplaceFile(tempFile, dest)
            clearVerificationCache()
            TashkeelKitabPreDiacritizer.clearCaches()
            return verification.copy(file = dest)
        } catch (t: Throwable) {
            return TashkeelFontVerificationResult(
                valid = false,
                format = format ?: TashkeelFontFormat.TTF,
                sizeBytes = totalWritten,
                errorReason = "Import failed: ${t.message ?: "I/O error"}",
            )
        } finally {
            if (tempFile.exists()) {
                runCatching { tempFile.delete() }
            }
        }
    }

    // =========================================================================
    // Compose COLR/CPAL v0 Default-Palette Materializer (Chat & Personal Notes)
    // =========================================================================

    private data class SfntTableRecord(
        val recordOffset: Long,
        val checkSum: Long,
        val offset: Long,
        val length: Long,
    )

    private fun readSfntTableRecords(raf: RandomAccessFile): Map<Int, SfntTableRecord>? {
        val fileLen = raf.length()
        if (fileLen < 12L) return null
        raf.seek(0L)
        val hdr = ByteArray(12)
        raf.readFully(hdr)
        if (!isValidFontHeader(hdr, TashkeelFontFormat.TTF)) return null
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        bb.int // sfntVersion
        val numTables = bb.short.toInt() and 0xFFFF
        if (numTables <= 0 || numTables > 256) return null
        val dirSize = numTables * 16
        if (12L + dirSize > fileLen) return null
        val dirBytes = ByteArray(dirSize)
        raf.readFully(dirBytes)
        val dirBb = ByteBuffer.wrap(dirBytes).order(ByteOrder.BIG_ENDIAN)
        val map = HashMap<Int, SfntTableRecord>(numTables)
        for (i in 0 until numTables) {
            val tag = dirBb.int
            val checkSum = dirBb.int.toLong() and 0xFFFFFFFFL
            val offset = dirBb.int.toLong() and 0xFFFFFFFFL
            val length = dirBb.int.toLong() and 0xFFFFFFFFL
            if (offset + length > fileLen) return null
            map[tag] = SfntTableRecord(
                recordOffset = 12L + i * 16L,
                checkSum = checkSum,
                offset = offset,
                length = length,
            )
        }
        return map
    }

    private fun computeOpenTypeChecksum(bytes: ByteArray): Long {
        var sum = 0L
        var i = 0
        val n = bytes.size
        while (i < n) {
            val b0 = (bytes[i].toInt() and 0xFF).toLong()
            val b1 = if (i + 1 < n) (bytes[i + 1].toInt() and 0xFF).toLong() else 0L
            val b2 = if (i + 2 < n) (bytes[i + 2].toInt() and 0xFF).toLong() else 0L
            val b3 = if (i + 3 < n) (bytes[i + 3].toInt() and 0xFF).toLong() else 0L
            val word = (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
            sum = (sum + word) and 0xFFFFFFFFL
            i += 4
        }
        return sum
    }

    /**
     * Reads `CPAL` v0 `colorRecordIndices[paletteIndex]` from [ttfFile].
     * Returns `-1` if [ttfFile] lacks a valid `CPAL` v0 table or [paletteIndex] is out of range.
     */
    fun readCpalColorRecordIndex(ttfFile: File, paletteIndex: Int = 0): Int {
        if (paletteIndex < 0 || !ttfFile.isFile || !ttfFile.canRead()) return -1
        return runCatching {
            RandomAccessFile(ttfFile, "r").use { raf ->
                val tables = readSfntTableRecords(raf) ?: return -1
                val cpal = tables[TAG_CPAL] ?: return -1
                val needed = 12L + (paletteIndex + 1L) * 2L
                if (cpal.length < needed) return -1
                raf.seek(cpal.offset)
                val hdr = ByteArray(needed.toInt())
                raf.readFully(hdr)
                val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
                val version = bb.short.toInt() and 0xFFFF
                if (version != 0) return -1
                bb.short // numPaletteEntries
                val numPalettes = bb.short.toInt() and 0xFFFF
                if (paletteIndex >= numPalettes) return -1
                bb.getShort(12 + paletteIndex * 2).toInt() and 0xFFFF
            }
        }.getOrDefault(-1)
    }

    fun readCpalDefaultColorRecordIndex(ttfFile: File): Int = readCpalColorRecordIndex(ttfFile, 0)

    private fun parseHexToBgra(hex: String?): ByteArray? {
        val clean = hex?.trim()?.removePrefix("#") ?: return null
        if (clean.length != 6) return null
        val rgb = clean.toIntOrNull(16) ?: return null
        val r = ((rgb ushr 16) and 0xFF).toByte()
        val g = ((rgb ushr 8) and 0xFF).toByte()
        val b = (rgb and 0xFF).toByte()
        return byteArrayOf(b, g, r, 0xFF.toByte())
    }

    /**
     * Patches `CPAL` v0 `colorRecordIndices[0] = colorRecordIndices[targetPaletteIndex]` (and
     * optionally overrides the target BGRA color record with [overrideHexColor] for WCAG 2.1 AA
     * contrast) in place on [ttfFile], updating BOTH the `CPAL` SFNT table checksum AND
     * `head.checkSumAdjustment` with O(1) seek/write and 0 B full-font heap allocation so Android
     * Skia's `Typeface.createFromFile` natively renders the selected `COLR/CPAL` palette (`0..4`)
     * in Compose Chat & Personal Notes!
     */
    fun patchCpalDefaultPaletteInPlace(
        ttfFile: File,
        targetPaletteIndex: Int,
        overrideHexColor: String? = null,
    ): Boolean {
        if (targetPaletteIndex < 0 || !ttfFile.isFile || !ttfFile.canWrite()) return false
        return runCatching {
            RandomAccessFile(ttfFile, "rw").use { raf ->
                val tables = readSfntTableRecords(raf) ?: return false
                val cpal = tables[TAG_CPAL] ?: return false
                val head = tables[TAG_HEAD] ?: return false
                if (head.length < 12L || cpal.length < 14L || cpal.length > 65_536L) return false

                val cpalBytes = ByteArray(cpal.length.toInt())
                raf.seek(cpal.offset)
                raf.readFully(cpalBytes)
                val cpalBb = ByteBuffer.wrap(cpalBytes).order(ByteOrder.BIG_ENDIAN)
                val version = cpalBb.short.toInt() and 0xFFFF
                if (version != 0) return false
                cpalBb.short // numPaletteEntries
                val numPalettes = cpalBb.short.toInt() and 0xFFFF
                val numColorRecords = cpalBb.short.toInt() and 0xFFFF
                val colorRecordsArrayOffset = cpalBb.int
                if (targetPaletteIndex >= numPalettes) return false
                val targetIndexOffset = 12 + targetPaletteIndex * 2
                if (targetIndexOffset + 2 > cpalBytes.size) return false

                val targetColorIndex = cpalBb.getShort(targetIndexOffset).toInt() and 0xFFFF
                val currentDefaultIndex = cpalBb.getShort(12).toInt() and 0xFFFF
                val bgraOverride = parseHexToBgra(overrideHexColor)
                var changed = false

                if (currentDefaultIndex != targetColorIndex) {
                    cpalBb.putShort(12, targetColorIndex.toShort())
                    changed = true
                }
                if (bgraOverride != null && targetColorIndex < numColorRecords) {
                    val recOff = colorRecordsArrayOffset + targetColorIndex * 4
                    if (recOff >= 12 && recOff + 4 <= cpalBytes.size) {
                        for (k in 0 until 4) {
                            if (cpalBytes[recOff + k] != bgraOverride[k]) {
                                cpalBytes[recOff + k] = bgraOverride[k]
                                changed = true
                            }
                        }
                    }
                }
                if (!changed) return true

                val newCpalChecksum = computeOpenTypeChecksum(cpalBytes)
                val delta = (newCpalChecksum - cpal.checkSum) and 0xFFFFFFFFL

                raf.seek(head.offset + 8L)
                val headAdjBytes = ByteArray(4)
                raf.readFully(headAdjBytes)
                val oldHeadAdj = ByteBuffer.wrap(headAdjBytes).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                // Whole-font checksum changes once inside CPAL table and once inside CPAL directory record.
                val newHeadAdj = (oldHeadAdj - ((2L * delta) and 0xFFFFFFFFL)) and 0xFFFFFFFFL

                // 1. Write patched CPAL table bytes
                raf.seek(cpal.offset)
                raf.write(cpalBytes)

                // 2. Write updated CPAL table checksum in SFNT Table Directory
                val csumBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(newCpalChecksum.toInt()).array()
                raf.seek(cpal.recordOffset + 4L)
                raf.write(csumBuf)

                // 3. Write updated head.checkSumAdjustment
                val adjBuf = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(newHeadAdj.toInt()).array()
                raf.seek(head.offset + 8L)
                raf.write(adjBuf)
                true
            }
        }.getOrDefault(false)
    }

    /**
     * Verifies `CPAL` SFNT table checksum and whole-font `head.checkSumAdjustment` per the
     * OpenType specification (used by JVM unit tests to guarantee bit-exact patched font output).
     */
    fun verifyOpenTypeChecksums(ttfFile: File): Boolean {
        if (!ttfFile.isFile || !ttfFile.canRead()) return false
        return runCatching {
            val all = ttfFile.readBytes()
            val (cpalRec, headRec) = RandomAccessFile(ttfFile, "r").use { raf ->
                val tables = readSfntTableRecords(raf) ?: return false
                (tables[TAG_CPAL] ?: return false) to (tables[TAG_HEAD] ?: return false)
            }
            val cpalSlice = all.copyOfRange(cpalRec.offset.toInt(), (cpalRec.offset + cpalRec.length).toInt())
            if (computeOpenTypeChecksum(cpalSlice) != cpalRec.checkSum) return false

            val adjOff = (headRec.offset + 8L).toInt()
            val storedAdj = ByteBuffer.wrap(all, adjOff, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
            all[adjOff] = 0
            all[adjOff + 1] = 0
            all[adjOff + 2] = 0
            all[adjOff + 3] = 0
            val wholeChecksum = computeOpenTypeChecksum(all)
            val expectedAdj = (OPENTYPE_HEAD_CHECKSUM_MAGIC - wholeChecksum) and 0xFFFFFFFFL
            storedAdj == expectedAdj
        }.getOrDefault(false)
    }

    /**
     * Lazily materializes a `CPAL`-switched copy of [sourceTtf] inside [cacheDir] ONLY when
     * `targetPalette.index != 0`. Palette `0` (`BLUE`) returns [sourceTtf] directly (`0 B` copy).
     * Reuses cached derived files across restarts; falls back to [sourceTtf] on any I/O failure.
     */
    fun materializePaletteTtf(
        sourceTtf: File,
        targetPalette: TashkeelCpalPalette,
        cacheDir: File,
        sourceTag: String = TashkeelFontFormat.TTF.expectedSha256.take(12),
        overrideHexColor: String? = null,
    ): File {
        val normalizedOverride = overrideHexColor?.trim()?.uppercase(Locale.ROOT)
            ?.takeIf { !it.equals(targetPalette.rawFontHexColor, ignoreCase = true) && parseHexToBgra(it) != null }
        if (targetPalette.index == 0 && normalizedOverride == null) return sourceTtf
        if (!sourceTtf.isFile) return sourceTtf
        val expectedColorIdx = readCpalColorRecordIndex(sourceTtf, targetPalette.index)
        if (expectedColorIdx < 0) return sourceTtf
        val cleanTag = sourceTag.replace(Regex("[^A-Za-z0-9_-]"), "").take(16).ifEmpty { "v41" }
        val colorSuffix = normalizedOverride?.removePrefix("#")?.lowercase(Locale.ROOT)?.let { "_$it" }.orEmpty()
        val targetFile = File(cacheDir, "${DERIVED_CPAL_PREFIX}${cleanTag}_p${targetPalette.index}$colorSuffix.ttf")
        if (
            targetFile.isFile &&
            targetFile.length() == sourceTtf.length() &&
            targetFile.lastModified() >= sourceTtf.lastModified() &&
            readCpalDefaultColorRecordIndex(targetFile) == expectedColorIdx
        ) {
            return targetFile
        }
        cacheDir.mkdirs()
        val tmpFile = File(cacheDir, ".${DERIVED_CPAL_PREFIX}${System.nanoTime()}.tmp")
        return try {
            FileInputStream(sourceTtf).use { fis ->
                FileOutputStream(tmpFile).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = fis.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                    }
                    fos.flush()
                }
            }
            if (!patchCpalDefaultPaletteInPlace(tmpFile, targetPalette.index, overrideHexColor = normalizedOverride)) {
                sourceTtf
            } else {
                if (runCatching { atomicReplaceFile(tmpFile, targetFile) }.isSuccess) targetFile else sourceTtf
            }
        } catch (_: Throwable) {
            sourceTtf
        } finally {
            if (tmpFile.exists()) {
                runCatching { tmpFile.delete() }
            }
        }
    }

    private fun atomicReplaceFile(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    fun clearDerivedPaletteCache(cacheDir: File) {
        runCatching {
            cacheDir.listFiles()?.forEach { child ->
                if (child.isFile && child.name.startsWith(DERIVED_CPAL_PREFIX)) {
                    child.delete()
                }
            }
        }
    }

    /**
     * Loads a verified local `TashkeelKitab-Harmony.ttf` (or derived CPAL palette file) into a
     * Compose [FontFamily] via Android's native `Typeface.createFromFile`, returning `null`
     * gracefully on error (or JVM unit tests).
     */
    fun loadComposeFontFamily(verifiedTtfFile: File?): FontFamily? {
        if (verifiedTtfFile == null || !verifiedTtfFile.isFile) return null
        return runCatching {
            val tf = Typeface.createFromFile(verifiedTtfFile) ?: return null
            FontFamily(tf)
        }.getOrNull()
    }

    // =========================================================================
    // Sandboxed Live Canvas WebView Virtual Font Interceptor & Compact CSS
    // =========================================================================

    /**
     * Strictly resolves ONLY the exact pinned virtual font URLs:
     * - `https://harmony.local/__harmony_tashkeel.woff2`
     * - `https://harmony.local/__harmony_tashkeel.ttf`
     *
     * Fail-closed: returns `null` for ANY other URL (including query strings, fragments,
     * `https://harmony.local/api/steal`, external origins), when [state] has no matching font, or
     * when the backing file fails cached SHA-256 + magic-header verification.
     */
    fun resolveVirtualFontRequest(
        url: String?,
        state: TashkeelRenderState,
        expectedSha256Override: String? = null,
        expectedSizeOverride: Long? = null,
    ): Pair<File, TashkeelFontFormat>? {
        val requestedFormat = when (url) {
            VIRTUAL_WOFF2_URL -> TashkeelFontFormat.WOFF2
            VIRTUAL_TTF_URL -> TashkeelFontFormat.TTF
            else -> return null
        }
        val file = state.webViewFontFile ?: return null
        if (state.webViewFontFormat != requestedFormat) return null
        val ok = isVerifiedFontFileCached(
            file = file,
            format = requestedFormat,
            expectedSha256 = expectedSha256Override ?: requestedFormat.expectedSha256,
            expectedSizeBytes = expectedSizeOverride ?: requestedFormat.expectedSizeBytes,
        )
        return if (ok) file to requestedFormat else null
    }

    /**
     * Streams the verified local `TashkeelKitab-Harmony` font to a sandboxed WebView via
     * `shouldInterceptRequest` on `https://harmony.local/__harmony_tashkeel.{woff2,ttf}` with
     * `Cache-Control: no-store` and `0 B` heap bloat (avoiding Chromium's `2 MiB` `data:` URI cap).
     * Returns `null` for every non-matching or unverified URL so the caller falls through to the
     * strict allowlist and returns HTTP `403 Forbidden`.
     */
    fun interceptSandboxedFontRequest(
        url: String?,
        state: TashkeelRenderState,
    ): WebResourceResponse? {
        val (file, format) = resolveVirtualFontRequest(url, state) ?: return null
        val stream = runCatching { FileInputStream(file) }.getOrNull() ?: return null
        return WebResourceResponse(
            format.mimeType,
            null,
            200,
            "OK",
            mapOf("Cache-Control" to "no-store"),
            stream,
        )
    }

    /**
     * Builds a compact (~650-byte), strict-offline-CSP-compatible (`font-src 'self' data:;`)
     * `<style>` block declaring `@font-face` against the pinned virtual same-origin URL
     * (`https://harmony.local/__harmony_tashkeel.{woff2,ttf}`), `@font-palette-values`, and
     * scoped non-Quran Arabic rules for Sandboxed Live Canvas WebViews.
     *
     * Returns `""` (zero injection) whenever:
     * - [mode] is [AutoTashkeelMode.OFF]
     * - [isSacredQuranOrTajweed] is `true` or [htmlContent] triggers [isSacredQuranOrTajweedText]
     */
    fun buildWebViewStyleBlock(
        format: TashkeelFontFormat,
        mode: AutoTashkeelMode,
        palette: TashkeelCpalPalette,
        htmlContent: String = "",
        isSacredQuranOrTajweed: Boolean = false,
        overrideHexColor: String? = null,
    ): String {
        if (!mode.isEnabled) return ""
        if (isSacredQuranOrTajweed || isSacredQuranOrTajweedText(htmlContent)) return ""
        val featureRule = mode.cssFeatureSettings?.let { "font-feature-settings: $it;" }.orEmpty()
        val overrideRule = overrideHexColor?.trim()
            ?.takeIf { !it.equals(palette.rawFontHexColor, ignoreCase = true) && parseHexToBgra(it) != null }
            ?.let { "\n              override-colors: 0 $it;" }
            .orEmpty()
        return """
            <style data-harmony-tashkeel="v41" data-tashkeel-mode="${mode.wire}" data-tashkeel-palette="${palette.index}">
            @font-face {
              font-family: "$CSS_FONT_FAMILY";
              src: url("${format.virtualSandboxUrl}") format("${format.cssFormat}");
              font-display: swap;
            }
            @font-palette-values ${palette.cssIdentifier} {
              font-family: "$CSS_FONT_FAMILY";
              base-palette: ${palette.index};$overrideRule
            }
            body:not(.quran-canonical):not([data-harmony-quran="true"]),
            p:not(.quran-canonical):not([data-harmony-quran="true"]),
            h1:not(.quran-canonical):not([data-harmony-quran="true"]),
            h2:not(.quran-canonical):not([data-harmony-quran="true"]),
            h3:not(.quran-canonical):not([data-harmony-quran="true"]),
            h4:not(.quran-canonical):not([data-harmony-quran="true"]),
            h5:not(.quran-canonical):not([data-harmony-quran="true"]),
            h6:not(.quran-canonical):not([data-harmony-quran="true"]),
            li:not(.quran-canonical):not([data-harmony-quran="true"]),
            td:not(.quran-canonical):not([data-harmony-quran="true"]),
            th:not(.quran-canonical):not([data-harmony-quran="true"]),
            blockquote:not(.quran-canonical):not([data-harmony-quran="true"]),
            [dir="rtl"]:not(code):not(pre):not(.quran-canonical):not([data-harmony-quran="true"]),
            :lang(ar):not(code):not(pre):not(.quran-canonical):not([data-harmony-quran="true"]) {
              font-family: "$CSS_FONT_FAMILY", system-ui, -apple-system, sans-serif;
              font-palette: ${palette.cssIdentifier};
              $featureRule
              letter-spacing: normal;
            }
            code, pre, kbd, samp {
              font-family: ui-monospace, monospace;
            }
            .quran-canonical, .quran-canonical *,
            [data-harmony-quran="true"], [data-harmony-quran="true"] * {
              font-family: system-ui, -apple-system, sans-serif;
              font-palette: normal;
              font-feature-settings: normal;
            }
            </style>
        """.trimIndent()
    }

    /**
     * Resolves the Sandboxed Live Canvas `<style>` block from [state] for [htmlContent] under
     * [isDarkTheme] / [surfaceOverride] and optional per-canvas [modeOverride].
     */
    fun buildWebViewStyleBlockForState(
        state: TashkeelRenderState,
        htmlContent: String,
        isDarkTheme: Boolean,
        surfaceOverride: TashkeelSurfaceTheme? = null,
        modeOverride: AutoTashkeelMode? = null,
        isSacredQuranOrTajweed: Boolean = false,
    ): String {
        val effectiveMode = modeOverride ?: state.mode
        val fmt = state.webViewFontFormat ?: return ""
        if (state.webViewFontFile == null) return ""
        if (!shouldApplyAutoTashkeel(htmlContent, effectiveMode, isSacredQuranOrTajweed, fontReady = true)) {
            return ""
        }
        val surface = surfaceOverride ?: TashkeelSurfaceTheme.fromDarkFlag(isDarkTheme)
        val palette = resolveCpalPalette(surface, state.paletteChoice)
        return buildWebViewStyleBlock(
            format = fmt,
            mode = effectiveMode,
            palette = palette,
            htmlContent = htmlContent,
            isSacredQuranOrTajweed = isSacredQuranOrTajweed,
            overrideHexColor = palette.hexColorFor(surface),
        )
    }

    private fun matchesMagic(bytes: ByteArray, magic: ByteArray): Boolean {
        if (bytes.size < magic.size) return false
        for (i in magic.indices) {
            if (bytes[i] != magic[i]) return false
        }
        return true
    }
}
