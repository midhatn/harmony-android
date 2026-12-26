// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.arabic

import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import com.harmony.qwen4.data.QuranQuoteGuard
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.quran.TajweedPaletteTheme
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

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
 * Indices `0..4` correspond verbatim to the font's `CPAL` table entries.
 */
enum class TashkeelCpalPalette(
    val index: Int,
    val wire: String,
    val cssIdentifier: String,
    val hexColor: String,
) {
    BLUE(
        index = 0,
        wire = "blue",
        cssIdentifier = "--harmony-tashkeel-blue",
        hexColor = "#2563EB",
    ),
    BLACK(
        index = 1,
        wire = "black",
        cssIdentifier = "--harmony-tashkeel-black",
        hexColor = "#111827",
    ),
    WHITE(
        index = 2,
        wire = "white",
        cssIdentifier = "--harmony-tashkeel-white",
        hexColor = "#F3F4F6",
    ),
    AMBER(
        index = 3,
        wire = "amber",
        cssIdentifier = "--harmony-tashkeel-amber",
        hexColor = "#D97706",
    ),
    EMERALD(
        index = 4,
        wire = "emerald",
        cssIdentifier = "--harmony-tashkeel-emerald",
        hexColor = "#059669",
    ),
    ;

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
) {
    TTF(
        filename = "TashkeelKitab-Harmony.ttf",
        expectedSizeBytes = 10_870_504L,
        expectedSha256 = "ee906ff98eb7c6a86cd3558fad1f78141844a688188850b6941bca8e41e0e4c5",
        remoteRelativePath = "core/TashkeelKitab-Harmony.ttf",
        mimeType = "font/ttf",
        cssFormat = "truetype",
    ),
    WOFF2(
        filename = "TashkeelKitab-Harmony.woff2",
        expectedSizeBytes = 1_854_144L,
        expectedSha256 = "505102fa0715edbb0c5ca4c96c32f600655f7b4434b7b0961fb3778c5c2fcb19",
        remoteRelativePath = "core/TashkeelKitab-Harmony.woff2",
        mimeType = "font/woff2",
        cssFormat = "woff2",
    ),
    ;

    val downloadUrl: String
        get() = "${ModelCatalog.HF_BASE_URL}$remoteRelativePath"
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
 * Immutable render state provided via [LocalTashkeelRenderState] to non-Quran Arabic Chat
 * messages, Personal Notes (`UserNotesSheet`), and Sandboxed Live Canvas (`LiveArtifactPreview` /
 * `LiveCanvasSheet`).
 */
@Immutable
data class TashkeelRenderState(
    val mode: AutoTashkeelMode = AutoTashkeelMode.OFF,
    val paletteChoice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
    val composeFontFamily: FontFamily? = null,
    val ttfInstalled: Boolean = false,
    val woff2Installed: Boolean = false,
    val webViewFontFormat: TashkeelFontFormat? = null,
    val webViewFontBase64: String? = null,
) {
    val canApplyInCompose: Boolean
        get() = mode.isEnabled && composeFontFamily != null

    val hasWebViewFont: Boolean
        get() = webViewFontFormat != null && !webViewFontBase64.isNullOrEmpty()

    companion object {
        val Disabled = TashkeelRenderState()
    }
}

val LocalTashkeelRenderState = staticCompositionLocalOf { TashkeelRenderState.Disabled }

/**
 * Pure JVM-testable controller for `TashkeelKitab-Harmony` live Arabic auto-diacritization:
 * - Resolves Light/Dark/Sepia `COLR/CPAL` palettes (`0` Blue / `1` Black / `2` White / `3` Amber / `4` Emerald)
 * - Enforces the Sacred Quran & Tajweed v2 exclusion guardrail (NEVER overrides `hqur_v1.q4qr`
 *   canonical Quranic quotes or Tajweed colored spans!)
 * - Performs fail-closed magic-header + size + SHA-256 verification for on-demand fonts in
 *   `noBackupFilesDir/fonts/` (and Option 1 Core `noBackupFilesDir/models/`)
 * - Generates strict offline-CSP-compatible (`font-src data:;`) `@font-face` + `@font-palette-values`
 *   CSS blocks for Sandboxed Live Canvas (`LiveArtifactPreview` & `LiveCanvasSheet`).
 */
object TashkeelKitabEngine {

    const val FONT_SUBDIR: String = "fonts"
    const val CSS_FONT_FAMILY: String = "Tashkeel Kitab Harmony"
    const val MAX_IMPORT_BYTES: Long = 16L * 1024L * 1024L

    // Exact 4-byte font magic headers & blocked ELF signature
    private val MAGIC_TTF_SFNT = byteArrayOf(0x00, 0x01, 0x00, 0x00)
    private val MAGIC_OTF_OTTO = byteArrayOf('O'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte(), 'O'.code.toByte())
    private val MAGIC_WOFF2 = byteArrayOf('w'.code.toByte(), 'O'.code.toByte(), 'F'.code.toByte(), '2'.code.toByte())
    private val MAGIC_ELF = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())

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
     * Resolves the effective `COLR/CPAL` palette (`0..4`) for [surface] and [choice]:
     * - [TashkeelPaletteChoice.AUTO] maps:
     *   - [TashkeelSurfaceTheme.LIGHT] -> [TashkeelCpalPalette.BLUE] (`0`, `#2563EB`)
     *   - [TashkeelSurfaceTheme.DARK] -> [TashkeelCpalPalette.WHITE] (`2`, `#F3F4F6`)
     *   - [TashkeelSurfaceTheme.SEPIA] -> [TashkeelCpalPalette.AMBER] (`3`, `#D97706`)
     * - Explicit choices (`BLUE`, `BLACK`, `WHITE`, `AMBER`, `EMERALD`) override cleanly.
     */
    fun resolveCpalPalette(
        surface: TashkeelSurfaceTheme,
        choice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
    ): TashkeelCpalPalette {
        choice.fixedPalette?.let { return it }
        return when (surface) {
            TashkeelSurfaceTheme.LIGHT -> TashkeelCpalPalette.BLUE
            TashkeelSurfaceTheme.DARK -> TashkeelCpalPalette.WHITE
            TashkeelSurfaceTheme.SEPIA -> TashkeelCpalPalette.AMBER
        }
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
            // Canonical Quranic waqf signs, End-of-Ayah (U+06DD), Rub el Hizb (U+06DE),
            // Sajdah (U+06E9), and small Quranic annotations (U+06D6..U+06ED).
            if (cp in 0x06D6..0x06ED) return true
        }
        val raw = text.toString()
        for (marker in SACRED_QURAN_MARKERS) {
            if (raw.contains(marker, ignoreCase = true)) return true
        }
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
        if (normalizedExpected.isNotEmpty() && actualHex != normalizedExpected) {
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
            if (!cand.isFile || !cand.canRead()) continue
            val stamp = VerifiedFileStamp(
                path = cand.absolutePath,
                lastModified = cand.lastModified(),
                length = cand.length(),
                expectedSha256 = expectedSha256.lowercase(Locale.ROOT),
            )
            verifiedCache[stamp]?.let { cached ->
                if (cached) return cand else continue
            }
            val res = verifyFontFile(
                file = cand,
                format = format,
                expectedSha256 = expectedSha256,
                expectedSizeBytes = expectedSizeBytes,
            )
            verifiedCache[stamp] = res.valid
            if (res.valid) return cand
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
            val targetSha = expectedSha256 ?: resolvedFormat.expectedSha256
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
            if (dest.exists()) dest.delete()
            if (!tempFile.renameTo(dest)) {
                tempFile.copyTo(dest, overwrite = true)
                tempFile.delete()
            }
            clearVerificationCache()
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

    /**
     * Loads a verified local `TashkeelKitab-Harmony.ttf` into a Compose [FontFamily] via Android's
     * native `Typeface.createFromFile`, returning `null` gracefully on error (or JVM tests).
     */
    fun loadComposeFontFamily(verifiedTtfFile: File?): FontFamily? {
        if (verifiedTtfFile == null || !verifiedTtfFile.isFile) return null
        return runCatching {
            val tf = Typeface.createFromFile(verifiedTtfFile) ?: return null
            FontFamily(tf)
        }.getOrNull()
    }

    /**
     * Encodes a verified local font file (preferring compact `1.77 MiB` `.woff2` over `.ttf`)
     * into Base64 for zero-network `data:` URI injection inside `LiveArtifactPreview` /
     * `LiveCanvasSheet` (`font-src data:;`).
     */
    fun encodeVerifiedFontBase64(file: File, format: TashkeelFontFormat): String? {
        val raw = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (!isValidFontHeader(raw, format)) return null
        return Base64.getEncoder().encodeToString(raw)
    }

    /**
     * Builds a strict offline-CSP-compatible (`font-src data:;`) `<style>` block declaring
     * `@font-face`, `@font-palette-values`, and scoped non-Quran Arabic typography rules for
     * Sandboxed Live Canvas WebViews (`LiveArtifactPreview` & `LiveCanvasSheet`).
     *
     * Returns `""` (zero injection) whenever:
     * - [mode] is [AutoTashkeelMode.OFF]
     * - [fontBase64] is blank
     * - [isSacredQuranOrTajweed] is `true` or [htmlContent] triggers [isSacredQuranOrTajweedText]
     */
    fun buildWebViewStyleBlockFromBase64(
        fontBase64: String?,
        format: TashkeelFontFormat,
        mode: AutoTashkeelMode,
        palette: TashkeelCpalPalette,
        htmlContent: String = "",
        isSacredQuranOrTajweed: Boolean = false,
    ): String {
        if (!mode.isEnabled || fontBase64.isNullOrBlank()) return ""
        if (isSacredQuranOrTajweed || isSacredQuranOrTajweedText(htmlContent)) return ""
        val cleanB64 = fontBase64.trim()
        // Reject characters outside standard Base64 alphabet so CSS string breakout is impossible.
        for (ch in cleanB64) {
            val ok = (ch in 'A'..'Z') || (ch in 'a'..'z') || (ch in '0'..'9') || ch == '+' || ch == '/' || ch == '='
            if (!ok) return ""
        }
        val featureRule = mode.cssFeatureSettings?.let { "font-feature-settings: $it;" }.orEmpty()
        return """
            <style data-harmony-tashkeel="v41" data-tashkeel-mode="${mode.wire}" data-tashkeel-palette="${palette.index}">
            @font-face {
              font-family: "$CSS_FONT_FAMILY";
              src: url("data:${format.mimeType};base64,$cleanB64") format("${format.cssFormat}");
              font-display: swap;
            }
            @font-palette-values ${palette.cssIdentifier} {
              font-family: "$CSS_FONT_FAMILY";
              base-palette: ${palette.index};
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
            </style>
        """.trimIndent()
    }

    /**
     * Convenience overload verifying magic bytes of [fontBytes] before encoding to `data:` URI.
     */
    fun buildWebViewStyleBlock(
        fontBytes: ByteArray?,
        format: TashkeelFontFormat,
        mode: AutoTashkeelMode,
        palette: TashkeelCpalPalette,
        htmlContent: String = "",
        isSacredQuranOrTajweed: Boolean = false,
    ): String {
        if (fontBytes == null || !isValidFontHeader(fontBytes, format)) return ""
        val b64 = Base64.getEncoder().encodeToString(fontBytes)
        return buildWebViewStyleBlockFromBase64(
            fontBase64 = b64,
            format = format,
            mode = mode,
            palette = palette,
            htmlContent = htmlContent,
            isSacredQuranOrTajweed = isSacredQuranOrTajweed,
        )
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
        val b64 = state.webViewFontBase64 ?: return ""
        if (!shouldApplyAutoTashkeel(htmlContent, effectiveMode, isSacredQuranOrTajweed, fontReady = true)) {
            return ""
        }
        val surface = surfaceOverride ?: TashkeelSurfaceTheme.fromDarkFlag(isDarkTheme)
        val palette = resolveCpalPalette(surface, state.paletteChoice)
        return buildWebViewStyleBlockFromBase64(
            fontBase64 = b64,
            format = fmt,
            mode = effectiveMode,
            palette = palette,
            htmlContent = htmlContent,
            isSacredQuranOrTajweed = isSacredQuranOrTajweed,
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
