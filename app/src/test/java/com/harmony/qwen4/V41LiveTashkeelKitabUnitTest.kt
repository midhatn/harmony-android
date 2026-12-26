// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelCpalPalette
import com.harmony.qwen4.arabic.TashkeelFontFormat
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.arabic.TashkeelPaletteChoice
import com.harmony.qwen4.arabic.TashkeelRenderState
import com.harmony.qwen4.arabic.TashkeelSurfaceTheme
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.quran.TajweedPaletteTheme
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ArtifactExtractor
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.LiveCanvasBlock
import com.harmony.qwen4.ui.LiveCanvasSandboxPolicy
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.ui.WebArtifact
import com.harmony.qwen4.ui.autoTashkeelFontStatusLabel
import com.harmony.qwen4.ui.autoTashkeelModeLabel
import com.harmony.qwen4.ui.autoTashkeelModeShortLabel
import com.harmony.qwen4.ui.autoTashkeelPaletteLabel
import com.harmony.qwen4.ui.autoTashkeelToggleDesc
import com.harmony.qwen4.ui.devAutoTashkeelImportBtn
import com.harmony.qwen4.ui.devAutoTashkeelPaletteTitle
import com.harmony.qwen4.ui.devAutoTashkeelRemoveBtn
import com.harmony.qwen4.ui.devAutoTashkeelSubtitle
import com.harmony.qwen4.ui.devAutoTashkeelTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Comprehensive JVM unit test suite for Harmony v4.1 Live Arabic Auto-Tashkeel
 * (`TashkeelKitab-Harmony`):
 * 1. `AutoTashkeelMode` (`OFF` / `INTERNAL_SS01` / `FULL`), wire parsing, cycling & `fontFeatureSettings`.
 * 2. Automatic Light / Dark / Sepia `COLR/CPAL` palette mapping (`0..4`) & user overrides.
 * 3. Sacred Quran & Tajweed v2 exclusion guardrail (NEVER overrides `hqur_v1.q4qr` or Tajweed).
 * 4. Fail-closed on-demand font SHA-256 + magic-header verification (`noBackupFilesDir/fonts/`).
 * 5. `LiveArtifactPreview` & `LiveCanvasSheet` offline CSP-safe `@font-face` / `@font-palette-values` injection.
 * 6. Ultra-Simple 5-item Consumer Settings preservation, Developer Options wiring, `NOTICE`, and
 *    verbatim `SIL_OFL_1_1.txt` (LF only, zero CRLF).
 */
class V41LiveTashkeelKitabUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun resetCache() {
        TashkeelKitabEngine.clearVerificationCache()
    }

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun syntheticTtfBytes(payloadSize: Int = 64): ByteArray = ByteArray(payloadSize).apply {
        this[0] = 0x00
        this[1] = 0x01
        this[2] = 0x00
        this[3] = 0x00
        for (i in 4 until size) this[i] = ((i * 31) and 0xFF).toByte()
    }

    private fun syntheticWoff2Bytes(payloadSize: Int = 64): ByteArray = ByteArray(payloadSize).apply {
        this[0] = 'w'.code.toByte()
        this[1] = 'O'.code.toByte()
        this[2] = 'F'.code.toByte()
        this[3] = '2'.code.toByte()
        for (i in 4 until size) this[i] = ((i * 17 + 7) and 0xFF).toByte()
    }

    /**
     * Builds a spec-compliant minimal OpenType SFNT `.ttf` binary containing real `CPAL` v0
     * (5 palettes matching `#2563EB`, `#111827`, `#F3F4F6`, `#D97706`, `#059669`) and `head`
     * tables with exact OpenType table checksums & `head.checkSumAdjustment`.
     */
    private fun buildSyntheticOpenTypeCpalTtf(): ByteArray {
        fun otChecksum(bytes: ByteArray): Long {
            var sum = 0L
            var i = 0
            while (i < bytes.size) {
                val b0 = (bytes[i].toInt() and 0xFF).toLong()
                val b1 = if (i + 1 < bytes.size) (bytes[i + 1].toInt() and 0xFF).toLong() else 0L
                val b2 = if (i + 2 < bytes.size) (bytes[i + 2].toInt() and 0xFF).toLong() else 0L
                val b3 = if (i + 3 < bytes.size) (bytes[i + 3].toInt() and 0xFF).toLong() else 0L
                sum = (sum + ((b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3)) and 0xFFFFFFFFL
                i += 4
            }
            return sum
        }

        // CPAL v0: 42 bytes (12B header + 5*2B palette indices + 5*4B BGRA colors)
        val cpal = ByteArray(42)
        val cpalBb = ByteBuffer.wrap(cpal).order(ByteOrder.BIG_ENDIAN)
        cpalBb.putShort(0) // version 0
        cpalBb.putShort(1) // numPaletteEntries
        cpalBb.putShort(5) // numPalettes
        cpalBb.putShort(5) // numColorRecords
        cpalBb.putInt(22) // colorRecordsArrayOffset
        for (p in 0 until 5) cpalBb.putShort(p.toShort())
        val bgraColors = arrayOf(
            byteArrayOf(0xEB.toByte(), 0x63, 0x25, 0xFF.toByte()), // 0: #2563EB Blue
            byteArrayOf(0x27, 0x18, 0x11, 0xFF.toByte()), // 1: #111827 Black
            byteArrayOf(0xF6.toByte(), 0xF4.toByte(), 0xF3.toByte(), 0xFF.toByte()), // 2: #F3F4F6 White
            byteArrayOf(0x06, 0x77, 0xD9.toByte(), 0xFF.toByte()), // 3: #D97706 Amber
            byteArrayOf(0x69, 0x96.toByte(), 0x05, 0xFF.toByte()), // 4: #059669 Emerald
        )
        for (c in bgraColors) cpalBb.put(c)

        // head table: 54 bytes (checkSumAdjustment at offset 8 = 0 initially)
        val head = ByteArray(54)
        val headBb = ByteBuffer.wrap(head).order(ByteOrder.BIG_ENDIAN)
        headBb.putInt(0x00010000) // major/minor version
        headBb.putInt(0x00010000) // fontRevision
        headBb.putInt(0) // checkSumAdjustment placeholder
        headBb.putInt(0x5F0F3CF5) // magicNumber

        val cpalOff = 12 + 2 * 16 // 44 (4-byte aligned)
        val cpalPaddedLen = (cpal.size + 3) and 3.inv() // 44
        val headOff = cpalOff + cpalPaddedLen // 88 (4-byte aligned)
        val headPaddedLen = (head.size + 3) and 3.inv() // 56
        val totalLen = headOff + headPaddedLen // 144

        val font = ByteArray(totalLen)
        val bb = ByteBuffer.wrap(font).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(0x00010000) // sfntVersion
        bb.putShort(2) // numTables
        bb.putShort(32) // searchRange
        bb.putShort(1) // entrySelector
        bb.putShort(0) // rangeShift

        // Table record 0: CPAL
        bb.putInt(0x4350414C)
        bb.putInt(otChecksum(cpal).toInt())
        bb.putInt(cpalOff)
        bb.putInt(cpal.size)

        // Table record 1: head
        bb.putInt(0x68656164)
        bb.putInt(otChecksum(head).toInt())
        bb.putInt(headOff)
        bb.putInt(head.size)

        System.arraycopy(cpal, 0, font, cpalOff, cpal.size)
        System.arraycopy(head, 0, font, headOff, head.size)

        val wholeChecksum = otChecksum(font)
        val headAdj = (0xB1B0AFBAL - wholeChecksum) and 0xFFFFFFFFL
        ByteBuffer.wrap(font, headOff + 8, 4).order(ByteOrder.BIG_ENDIAN).putInt(headAdj.toInt())
        return font
    }

    // =========================================================================
    // 1. Mode Enum, Wire Round-Trip, Cycling & OpenType fontFeatureSettings
    // =========================================================================

    @Test
    fun autoTashkeelModeEnumFeatureSettingsWireParsingAndCycling() {
        assertEquals(3, AutoTashkeelMode.entries.size)

        assertFalse(AutoTashkeelMode.OFF.isEnabled)
        assertNull(AutoTashkeelMode.OFF.fontFeatureSettings)
        assertNull(AutoTashkeelMode.OFF.cssFeatureSettings)

        assertTrue(AutoTashkeelMode.INTERNAL_SS01.isEnabled)
        assertEquals("\"ss01\" 1", AutoTashkeelMode.INTERNAL_SS01.fontFeatureSettings)
        assertEquals("\"ss01\" 1", AutoTashkeelMode.INTERNAL_SS01.cssFeatureSettings)

        assertTrue(AutoTashkeelMode.FULL.isEnabled)
        assertEquals("\"ccmp\" 1", AutoTashkeelMode.FULL.fontFeatureSettings)
        assertEquals("\"ccmp\" 1", AutoTashkeelMode.FULL.cssFeatureSettings)

        // Wire round-trip & aliases
        assertEquals(AutoTashkeelMode.OFF, AutoTashkeelMode.fromWire(null))
        assertEquals(AutoTashkeelMode.OFF, AutoTashkeelMode.fromWire(""))
        assertEquals(AutoTashkeelMode.OFF, AutoTashkeelMode.fromWire("unknown"))
        assertEquals(AutoTashkeelMode.OFF, AutoTashkeelMode.fromWire("off"))
        assertEquals(AutoTashkeelMode.INTERNAL_SS01, AutoTashkeelMode.fromWire("internal_ss01"))
        assertEquals(AutoTashkeelMode.INTERNAL_SS01, AutoTashkeelMode.fromWire("ss01"))
        assertEquals(AutoTashkeelMode.FULL, AutoTashkeelMode.fromWire("full"))
        assertEquals(AutoTashkeelMode.FULL, AutoTashkeelMode.fromWire("ccmp"))

        // 1-tap cycling: OFF -> INTERNAL_SS01 -> FULL -> OFF
        assertEquals(AutoTashkeelMode.INTERNAL_SS01, AutoTashkeelMode.OFF.nextMode())
        assertEquals(AutoTashkeelMode.FULL, AutoTashkeelMode.INTERNAL_SS01.nextMode())
        assertEquals(AutoTashkeelMode.OFF, AutoTashkeelMode.FULL.nextMode())

        // Default preference is safely OFF + AUTO palette
        assertEquals(AutoTashkeelMode.OFF, HarmonyPreferences.DEFAULT_AUTO_TASHKEEL_MODE)
        assertEquals(TashkeelPaletteChoice.AUTO, HarmonyPreferences.DEFAULT_AUTO_TASHKEEL_PALETTE)
    }

    // =========================================================================
    // 2. COLR/CPAL Palette Mapping (0 Blue / 1 Black / 2 White / 3 Amber / 4 Emerald)
    // =========================================================================

    @Test
    fun colrCpalPalettesMatchFontTableAndResolveLightDarkSepiaAutomatically() {
        assertEquals(5, TashkeelCpalPalette.entries.size)
        assertEquals(0, TashkeelCpalPalette.BLUE.index)
        assertEquals("#2563EB", TashkeelCpalPalette.BLUE.hexColor)
        assertEquals(1, TashkeelCpalPalette.BLACK.index)
        assertEquals("#111827", TashkeelCpalPalette.BLACK.hexColor)
        assertEquals(2, TashkeelCpalPalette.WHITE.index)
        assertEquals("#F3F4F6", TashkeelCpalPalette.WHITE.hexColor)
        assertEquals(3, TashkeelCpalPalette.AMBER.index)
        assertEquals("#9A4D00", TashkeelCpalPalette.AMBER.hexColor)
        assertEquals(4, TashkeelCpalPalette.EMERALD.index)
        assertEquals("#047857", TashkeelCpalPalette.EMERALD.hexColor)

        // Automatic Light / Dark / Sepia surface mapping
        assertEquals(
            TashkeelCpalPalette.BLUE,
            TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.LIGHT, TashkeelPaletteChoice.AUTO),
        )
        assertEquals(
            TashkeelCpalPalette.WHITE,
            TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.DARK, TashkeelPaletteChoice.AUTO),
        )
        assertEquals(
            TashkeelCpalPalette.AMBER,
            TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.SEPIA, TashkeelPaletteChoice.AUTO),
        )
        assertEquals(
            TashkeelCpalPalette.BLUE,
            TashkeelKitabEngine.resolveCpalPaletteForDarkTheme(isDarkTheme = false),
        )
        assertEquals(
            TashkeelCpalPalette.WHITE,
            TashkeelKitabEngine.resolveCpalPaletteForDarkTheme(isDarkTheme = true),
        )

        // TajweedPaletteTheme bridge
        assertEquals(TashkeelSurfaceTheme.LIGHT, TashkeelSurfaceTheme.fromTajweedTheme(TajweedPaletteTheme.LIGHT))
        assertEquals(TashkeelSurfaceTheme.DARK, TashkeelSurfaceTheme.fromTajweedTheme(TajweedPaletteTheme.DARK))
        assertEquals(TashkeelSurfaceTheme.SEPIA, TashkeelSurfaceTheme.fromTajweedTheme(TajweedPaletteTheme.SEPIA))

        // Explicit user overrides lock all 5 CPAL palettes cleanly while contrast-guarding
        // invisible pairings (BLACK on DARK -> WHITE, WHITE on LIGHT/SEPIA -> BLACK).
        assertEquals(TashkeelCpalPalette.BLUE, TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.DARK, TashkeelPaletteChoice.BLUE))
        assertEquals(TashkeelCpalPalette.BLACK, TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.LIGHT, TashkeelPaletteChoice.BLACK))
        assertEquals(TashkeelCpalPalette.BLACK, TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.LIGHT, TashkeelPaletteChoice.WHITE))
        assertEquals(TashkeelCpalPalette.WHITE, TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.DARK, TashkeelPaletteChoice.BLACK))
        assertEquals(TashkeelCpalPalette.AMBER, TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.DARK, TashkeelPaletteChoice.AMBER))
        assertEquals(TashkeelCpalPalette.EMERALD, TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.DARK, TashkeelPaletteChoice.EMERALD))
    }

    // =========================================================================
    // 3. Sacred Quran & Tajweed v2 Exclusion Guardrail + TextStyle Resolution
    // =========================================================================

    @Test
    fun sacredQuranGuardStrictlyExcludesVerifiedQuranQuotesWaqfMarksAndTajweed() {
        val msaChat = "الذكاء الاصطناعي المحلي يعمل بكفاءة عالية على الهاتف دون الحاجة إلى الإنترنت."
        val englishChat = "Local on-device inference runs with zero cloud telemetry."
        val ornateQuran = "قال الله تعالى: \uFD3Fبِسْمِ ٱللَّهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ\uFD3E"
        val endOfAyah = "قُلْ هُوَ ٱللَّهُ أَحَدٌ \u06DD١"
        val waqfAyah = "ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ \u06DA"
        val sajdahAyah = "وَٱسْجُدْ وَٱقْتَرِب \u06E9"
        val rubElHizb = "\u06DE وَإِذَا قِيلَ لَهُمْ"
        val verifierTag = "<quran_verification>hqur_v1.q4qr</quran_verification> بسم الله"
        val tajweedTag = "<quran_tajweed_analysis>{\"rule_count\":4}</quran_tajweed_analysis> الرحمن"

        // Eligible non-Quran Arabic prose -> ALLOWED
        assertFalse(TashkeelKitabEngine.isSacredQuranOrTajweedText(msaChat))
        assertTrue(TashkeelKitabEngine.shouldApplyAutoTashkeel(msaChat, AutoTashkeelMode.INTERNAL_SS01))
        assertTrue(TashkeelKitabEngine.shouldApplyAutoTashkeel(msaChat, AutoTashkeelMode.FULL))
        assertFalse(TashkeelKitabEngine.shouldApplyAutoTashkeel(msaChat, AutoTashkeelMode.OFF))
        assertFalse(TashkeelKitabEngine.shouldApplyAutoTashkeel(msaChat, AutoTashkeelMode.FULL, fontReady = false))

        // Non-Arabic English -> NOT applied
        assertFalse(TashkeelKitabEngine.shouldApplyAutoTashkeel(englishChat, AutoTashkeelMode.FULL))

        // ALL sacred Quran & Tajweed forms -> STRICTLY EXCLUDED (fail-closed)
        for (sacred in listOf(ornateQuran, endOfAyah, waqfAyah, sajdahAyah, rubElHizb, verifierTag, tajweedTag)) {
            assertTrue("Must detect sacred Quran/Tajweed text: $sacred", TashkeelKitabEngine.isSacredQuranOrTajweedText(sacred))
            assertFalse(
                "Must NEVER apply Auto-Tashkeel to sacred Quran/Tajweed: $sacred",
                TashkeelKitabEngine.shouldApplyAutoTashkeel(sacred, AutoTashkeelMode.FULL),
            )
            assertFalse(
                "Must NEVER apply ss01 Auto-Tashkeel to sacred Quran/Tajweed: $sacred",
                TashkeelKitabEngine.shouldApplyAutoTashkeel(sacred, AutoTashkeelMode.INTERNAL_SS01),
            )
        }
        // Explicit caller flag overrides even plain Arabic text
        assertFalse(
            TashkeelKitabEngine.shouldApplyAutoTashkeel(msaChat, AutoTashkeelMode.FULL, isSacredQuranOrTajweed = true),
        )

        // Compose TextStyle resolution preserves letterSpacing=Unspecified, sets featureSettings,
        // falls back cleanly when font unavailable, and NEVER touches sacred Quran text
        val baseStyle = TextStyle(fontFamily = FontFamily.SansSerif, letterSpacing = 0.5.sp)
        val activeState = TashkeelRenderState(
            mode = AutoTashkeelMode.INTERNAL_SS01,
            composeFontFamily = FontFamily.Serif,
            ttfInstalled = true,
        )
        val styledMsa = TashkeelKitabEngine.resolveTextStyle(baseStyle, msaChat, activeState)
        assertEquals(FontFamily.Serif, styledMsa.fontFamily)
        assertEquals("\"ss01\" 1", styledMsa.fontFeatureSettings)
        assertEquals(TextUnit.Unspecified, styledMsa.letterSpacing)

        val fullState = activeState.copy(mode = AutoTashkeelMode.FULL)
        val styledFull = TashkeelKitabEngine.resolveTextStyle(baseStyle, msaChat, fullState)
        assertEquals("\"ccmp\" 1", styledFull.fontFeatureSettings)

        val styledQuran = TashkeelKitabEngine.resolveTextStyle(baseStyle, ornateQuran, fullState)
        assertEquals(baseStyle, styledQuran)

        val fallbackState = fullState.copy(composeFontFamily = null, ttfInstalled = false)
        assertEquals(baseStyle, TashkeelKitabEngine.resolveTextStyle(baseStyle, msaChat, fallbackState))
    }

    // =========================================================================
    // 4. Font SHA-256 Pinning, Magic Verification, ELF Rejection & Atomic Import
    // =========================================================================

    @Test
    fun pinnedFontConstantsMatchBuildReceiptsAndAllowlistedHubUrls() {
        assertEquals("TashkeelKitab-Harmony.ttf", TashkeelFontFormat.TTF.filename)
        assertEquals(10_870_504L, TashkeelFontFormat.TTF.expectedSizeBytes)
        assertEquals(
            "ee906ff98eb7c6a86cd3558fad1f78141844a688188850b6941bca8e41e0e4c5",
            TashkeelFontFormat.TTF.expectedSha256,
        )
        assertTrue(ModelCatalog.isAllowedDownloadUrl(TashkeelFontFormat.TTF.downloadUrl))

        assertEquals("TashkeelKitab-Harmony.woff2", TashkeelFontFormat.WOFF2.filename)
        assertEquals(1_854_144L, TashkeelFontFormat.WOFF2.expectedSizeBytes)
        assertEquals(
            "505102fa0715edbb0c5ca4c96c32f600655f7b4434b7b0961fb3778c5c2fcb19",
            TashkeelFontFormat.WOFF2.expectedSha256,
        )
        assertTrue(ModelCatalog.isAllowedDownloadUrl(TashkeelFontFormat.WOFF2.downloadUrl))
    }

    @Test
    fun fontVerificationAndAtomicImportEnforceMagicSizeSha256AndRejectElf() {
        val fontsDir = tempFolder.newFolder("noBackup_fonts")
        val modelsDir = tempFolder.newFolder("noBackup_models")

        val ttfBytes = syntheticTtfBytes(96)
        val ttfSha = sha256Hex(ttfBytes)
        val woff2Bytes = syntheticWoff2Bytes(80)
        val woff2Sha = sha256Hex(woff2Bytes)

        // Header checks reject ELF binaries & swapped headers
        val elfBytes = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0)
        assertFalse(TashkeelKitabEngine.isValidFontHeader(elfBytes, TashkeelFontFormat.TTF))
        assertFalse(TashkeelKitabEngine.isValidFontHeader(elfBytes, TashkeelFontFormat.WOFF2))
        assertNull(TashkeelKitabEngine.detectFontFormatFromHeader(elfBytes))
        assertTrue(TashkeelKitabEngine.isValidFontHeader(ttfBytes, TashkeelFontFormat.TTF))
        assertFalse(TashkeelKitabEngine.isValidFontHeader(ttfBytes, TashkeelFontFormat.WOFF2))
        assertTrue(TashkeelKitabEngine.isValidFontHeader(woff2Bytes, TashkeelFontFormat.WOFF2))
        assertFalse(TashkeelKitabEngine.isValidFontHeader(woff2Bytes, TashkeelFontFormat.TTF))

        // Failed import on SHA-256 mismatch cleans up .tmp and persists nothing
        val badShaRes = TashkeelKitabEngine.importVerifiedFont(
            input = ByteArrayInputStream(ttfBytes),
            fontsDir = fontsDir,
            format = TashkeelFontFormat.TTF,
            expectedSha256 = "0".repeat(64),
            expectedSizeBytes = ttfBytes.size.toLong(),
        )
        assertFalse(badShaRes.valid)
        assertTrue(badShaRes.errorReason.contains("SHA-256 mismatch"))
        assertEquals(0, fontsDir.listFiles()?.size ?: 0)

        // Failed import on ELF binary persists nothing
        val elfRes = TashkeelKitabEngine.importVerifiedFont(
            input = ByteArrayInputStream(elfBytes),
            fontsDir = fontsDir,
            expectedSha256 = sha256Hex(elfBytes),
            expectedSizeBytes = elfBytes.size.toLong(),
        )
        assertFalse(elfRes.valid)
        assertEquals(0, fontsDir.listFiles()?.size ?: 0)

        // Successful atomic import for TTF into noBackupFilesDir/fonts/
        val okTtf = TashkeelKitabEngine.importVerifiedFont(
            input = ByteArrayInputStream(ttfBytes),
            fontsDir = fontsDir,
            expectedSha256 = ttfSha,
            expectedSizeBytes = ttfBytes.size.toLong(),
        )
        assertTrue(okTtf.valid)
        assertEquals(TashkeelFontFormat.TTF, okTtf.format)
        assertEquals(ttfSha, okTtf.actualSha256)
        val okFile = requireNotNull(okTtf.file)
        assertTrue(okFile.isFile)
        assertEquals(TashkeelFontFormat.TTF.filename, okFile.name)

        // Secondary discovery in Option 1 Core modelsDir works for WOFF2
        val coreWoff2 = File(modelsDir, TashkeelFontFormat.WOFF2.filename).apply { writeBytes(woff2Bytes) }
        val resolvedWoff2 = requireNotNull(
            TashkeelKitabEngine.resolveVerifiedFont(
                fontsDir = fontsDir,
                modelsDir = modelsDir,
                format = TashkeelFontFormat.WOFF2,
                expectedSha256 = woff2Sha,
                expectedSizeBytes = woff2Bytes.size.toLong(),
            ),
        )
        assertEquals(coreWoff2.absolutePath, resolvedWoff2.absolutePath)

        // Tampering with the file after installation causes fail-closed rejection
        coreWoff2.writeBytes(woff2Bytes.copyOf().apply { this[10] = (this[10].toInt() xor 0xFF).toByte() })
        TashkeelKitabEngine.clearVerificationCache()
        assertNull(
            TashkeelKitabEngine.resolveVerifiedFont(
                fontsDir = fontsDir,
                modelsDir = modelsDir,
                format = TashkeelFontFormat.WOFF2,
                expectedSha256 = woff2Sha,
                expectedSizeBytes = woff2Bytes.size.toLong(),
            ),
        )
    }

    // =========================================================================
    // 5. LiveArtifactPreview & LiveCanvasSheet Virtual Font Endpoint + Compact CSS
    // =========================================================================

    @Test
    fun liveArtifactPreviewAndLiveCanvasUseVirtualFontEndpointWithStrict403PerimeterAndNoDataUriBloat() {
        val fontsDir = tempFolder.newFolder("sandbox_fonts")
        val woff2Bytes = syntheticWoff2Bytes(80)
        val woff2Sha = sha256Hex(woff2Bytes)
        val woff2File = File(fontsDir, TashkeelFontFormat.WOFF2.filename).apply { writeBytes(woff2Bytes) }

        val arHtml = "<main><h1>مرحبا بكم في هارموني</h1><p>الذكاء الاصطناعي يعمل محليا.</p></main>"
        val art = WebArtifact(
            kind = WebArtifact.Kind.HTML,
            title = "Arabic Card",
            htmlBody = arHtml,
        )

        // Strict CSP permits ONLY same-origin virtual font ('self') + data: while keeping zero external network
        assertTrue(ArtifactExtractor.STRICT_OFFLINE_CSP.contains("font-src 'self' data:;"))
        assertTrue(ArtifactExtractor.STRICT_OFFLINE_CSP.contains("default-src 'none';"))
        assertTrue(ArtifactExtractor.STRICT_OFFLINE_CSP.contains("connect-src 'none';"))

        // Virtual font endpoint resolves ONLY exact pinned URL for verified backing file (0 B heap Base64!)
        val readyState = TashkeelRenderState(
            mode = AutoTashkeelMode.INTERNAL_SS01,
            woff2Installed = true,
            webViewFontFormat = TashkeelFontFormat.WOFF2,
            webViewFontFile = woff2File,
        )
        val okReq = TashkeelKitabEngine.resolveVirtualFontRequest(
            url = TashkeelKitabEngine.VIRTUAL_WOFF2_URL,
            state = readyState,
            expectedSha256Override = woff2Sha,
            expectedSizeOverride = woff2Bytes.size.toLong(),
        )
        assertNotNull(okReq)
        assertEquals(woff2File.absolutePath, okReq!!.first.absolutePath)
        assertEquals(TashkeelFontFormat.WOFF2, okReq.second)

        // Arbitrary subpaths, query params, mismatched format, external origins & tampered files MUST fail closed (403)
        for (blockedUrl in listOf(
            "https://harmony.local/api/steal",
            "${TashkeelKitabEngine.VIRTUAL_WOFF2_URL}?leak=1",
            "${TashkeelKitabEngine.VIRTUAL_WOFF2_URL}#frag",
            TashkeelKitabEngine.VIRTUAL_TTF_URL, // mismatched format (only WOFF2 installed)
            "https://evil.example.com/__harmony_tashkeel.woff2",
            "file:///data/data/com.harmony.qwen4/no_backup/fonts/TashkeelKitab-Harmony.woff2",
        )) {
            assertNull(
                "Virtual font endpoint MUST reject '$blockedUrl'",
                TashkeelKitabEngine.resolveVirtualFontRequest(
                    url = blockedUrl,
                    state = readyState,
                    expectedSha256Override = woff2Sha,
                    expectedSizeOverride = woff2Bytes.size.toLong(),
                ),
            )
            assertFalse(
                "Sandbox URL allowlist MUST keep '$blockedUrl' blocked (403)",
                ArtifactExtractor.isAllowedSandboxRequestUrl(blockedUrl),
            )
            assertFalse(
                "LiveCanvasSandboxPolicy MUST keep '$blockedUrl' blocked (403)",
                LiveCanvasSandboxPolicy.isAllowedUrl(blockedUrl),
            )
        }

        // Tampered file fails closed even on exact virtual font URL
        woff2File.writeBytes(woff2Bytes.copyOf().apply { this[12] = (this[12].toInt() xor 0xFF).toByte() })
        TashkeelKitabEngine.clearVerificationCache()
        assertNull(
            TashkeelKitabEngine.resolveVirtualFontRequest(
                url = TashkeelKitabEngine.VIRTUAL_WOFF2_URL,
                state = readyState,
                expectedSha256Override = woff2Sha,
                expectedSizeOverride = woff2Bytes.size.toLong(),
            ),
        )

        // Light mode + Internal ss01 -> compact CSS (< 1.5 KiB, zero Base64 data: URI exceeding Chromium 2 MiB limit!)
        val lightStyle = TashkeelKitabEngine.buildWebViewStyleBlock(
            format = TashkeelFontFormat.WOFF2,
            mode = AutoTashkeelMode.INTERNAL_SS01,
            palette = TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.LIGHT),
            htmlContent = arHtml,
        )
        assertTrue("Style block must stay compact (< 2 KiB)", lightStyle.length < 2_048)
        assertFalse("Style block must NOT Base64-inline font bytes in data: URI", lightStyle.contains("data:font/"))
        assertTrue(lightStyle.contains("@font-face"))
        assertTrue(lightStyle.contains("font-family: \"Tashkeel Kitab Harmony\";"))
        assertTrue(lightStyle.contains("url(\"https://harmony.local/__harmony_tashkeel.woff2\") format(\"woff2\")"))
        assertTrue(lightStyle.contains("@font-palette-values --harmony-tashkeel-blue"))
        assertTrue(lightStyle.contains("base-palette: 0;"))
        assertTrue(lightStyle.contains("font-feature-settings: \"ss01\" 1;"))
        assertTrue(lightStyle.contains("body:not(.quran-canonical):not([data-harmony-quran=\"true\"])"))
        assertTrue(lightStyle.contains("code, pre, kbd, samp"))

        val sandboxedLight = ArtifactExtractor.buildSandboxedHtml(
            artifact = art,
            isDarkTheme = false,
            tashkeelStyleBlock = lightStyle,
        )
        assertTrue(sandboxedLight.contains(ArtifactExtractor.STRICT_OFFLINE_CSP))
        assertTrue(sandboxedLight.contains("data-harmony-tashkeel=\"v41\""))
        assertTrue(sandboxedLight.contains("base-palette: 0;"))

        // Dark mode + Full -> palette 2 (White) + "ccmp" 1 in LiveCanvasSandboxPolicy
        val darkStyle = TashkeelKitabEngine.buildWebViewStyleBlock(
            format = TashkeelFontFormat.WOFF2,
            mode = AutoTashkeelMode.FULL,
            palette = TashkeelKitabEngine.resolveCpalPalette(TashkeelSurfaceTheme.DARK),
            htmlContent = arHtml,
        )
        assertTrue(darkStyle.contains("@font-palette-values --harmony-tashkeel-white"))
        assertTrue(darkStyle.contains("base-palette: 2;"))
        assertTrue(darkStyle.contains("font-feature-settings: \"ccmp\" 1;"))

        val canvasDoc = LiveCanvasSandboxPolicy.buildSandboxedDocument(
            block = LiveCanvasBlock(kind = LiveCanvasBlock.Kind.HTML, title = "AR", source = arHtml, isRtl = true),
            isDarkTheme = true,
            tashkeelStyleBlock = darkStyle,
        )
        assertTrue(canvasDoc.contains(LiveCanvasSandboxPolicy.STRICT_OFFLINE_CSP))
        assertTrue(canvasDoc.contains("data-harmony-tashkeel=\"v41\""))
        assertTrue(canvasDoc.contains("base-palette: 2;"))

        // Clean export & share MUST NEVER leak @font-face or virtual font URL!
        val exported = ArtifactExtractor.buildExportableHtml(art)
        assertFalse(exported.contains("Tashkeel Kitab Harmony"))
        assertFalse(exported.contains("__harmony_tashkeel"))

        // OFF mode and sacred Quran HTML MUST produce empty injection!
        assertEquals(
            "",
            TashkeelKitabEngine.buildWebViewStyleBlock(TashkeelFontFormat.WOFF2, AutoTashkeelMode.OFF, TashkeelCpalPalette.BLUE, arHtml),
        )
        val quranHtml = "<p>\uFD3Fبِسْمِ ٱللَّهِ ٱلرَّحْمَـٰنِ ٱلرَّحِيمِ\uFD3E</p>"
        assertEquals(
            "",
            TashkeelKitabEngine.buildWebViewStyleBlock(TashkeelFontFormat.WOFF2, AutoTashkeelMode.FULL, TashkeelCpalPalette.BLUE, quranHtml),
        )
        val quranArt = WebArtifact(kind = WebArtifact.Kind.HTML, title = "Quran", htmlBody = quranHtml)
        val quranSandboxed = ArtifactExtractor.buildSandboxedHtml(quranArt, tashkeelStyleBlock = lightStyle)
        assertFalse(
            "ArtifactExtractor must fail closed and strip tashkeelStyleBlock on sacred Quran HTML",
            quranSandboxed.contains("data-harmony-tashkeel"),
        )
        val quranCanvasDoc = LiveCanvasSandboxPolicy.buildSandboxedDocument(
            block = LiveCanvasBlock(kind = LiveCanvasBlock.Kind.HTML, title = "Quran", source = quranHtml, isRtl = true),
            tashkeelStyleBlock = darkStyle,
        )
        assertFalse(
            "LiveCanvasSandboxPolicy must fail closed and strip tashkeelStyleBlock on sacred Quran HTML",
            quranCanvasDoc.contains("data-harmony-tashkeel"),
        )
    }

    // =========================================================================
    // 5b. Compose COLR/CPAL v0 Default-Palette Materializer & OpenType Checksums
    // =========================================================================

    @Test
    fun composeCpalMaterializerSwitchesDefaultPaletteWithExactOpenTypeChecksumsAndZeroCopyForBlue() {
        val srcDir = tempFolder.newFolder("cpal_src")
        val cacheDir = tempFolder.newFolder("cpal_cache")
        val sourceTtf = File(srcDir, TashkeelFontFormat.TTF.filename).apply {
            writeBytes(buildSyntheticOpenTypeCpalTtf())
        }

        assertEquals(0, TashkeelKitabEngine.readCpalDefaultColorRecordIndex(sourceTtf))
        assertTrue("Initial synthetic SFNT checksums must be valid", TashkeelKitabEngine.verifyOpenTypeChecksums(sourceTtf))

        // Palette 0 (BLUE) returns sourceTtf directly with 0 B cache copy
        val p0 = TashkeelKitabEngine.materializePaletteTtf(sourceTtf, TashkeelCpalPalette.BLUE, cacheDir, sourceTag = "testsrc")
        assertEquals(sourceTtf.absolutePath, p0.absolutePath)
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)

        // Palettes 1..4 (BLACK, WHITE, AMBER, EMERALD) patch CPAL colorRecordIndices[0] with exact SFNT & head checksums
        for (palette in listOf(
            TashkeelCpalPalette.BLACK,
            TashkeelCpalPalette.WHITE,
            TashkeelCpalPalette.AMBER,
            TashkeelCpalPalette.EMERALD,
        )) {
            val derived = TashkeelKitabEngine.materializePaletteTtf(sourceTtf, palette, cacheDir, sourceTag = "testsrc")
            assertNotEquals("Palette ${palette.index} must materialize in cacheDir", sourceTtf.absolutePath, derived.absolutePath)
            assertTrue(derived.isFile)
            assertEquals(sourceTtf.length(), derived.length())
            assertEquals(palette.index, TashkeelKitabEngine.readCpalDefaultColorRecordIndex(derived))
            assertTrue(
                "Patched TTF for palette ${palette.index} must pass OpenType CPAL + head.checkSumAdjustment verification",
                TashkeelKitabEngine.verifyOpenTypeChecksums(derived),
            )
            // Second call hits cache without recreating
            val cached = TashkeelKitabEngine.materializePaletteTtf(sourceTtf, palette, cacheDir, sourceTag = "testsrc")
            assertEquals(derived.absolutePath, cached.absolutePath)
        }
        // Source file stays 100% unmodified (still palette 0)
        assertEquals(0, TashkeelKitabEngine.readCpalDefaultColorRecordIndex(sourceTtf))
        assertTrue(TashkeelKitabEngine.verifyOpenTypeChecksums(sourceTtf))

        // clearDerivedPaletteCache cleans all derived cache files
        assertEquals(4, cacheDir.listFiles()?.size ?: 0)
        TashkeelKitabEngine.clearDerivedPaletteCache(cacheDir)
        assertEquals(0, cacheDir.listFiles()?.size ?: 0)
    }

    // =========================================================================
    // 6. UX Mandate, Attribution (NOTICE + Verbatim SIL_OFL_1_1.txt) & Bilingual Copy
    // =========================================================================

    @Test
    fun consumerSettingsRemainsStrictlyFiveItemsWhileDevOptionsChatNotesAndCanvasWireAutoTashkeel() {
        assertEquals(5, SettingsSurfaceSpec.NORMAL_USER_SECTION_COUNT)
        assertEquals(5, NormalSettingsSection.entries.size)

        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val normalStart = settingsSrc.indexOf("fun ApiIntegrationsScreen(")
        val devStart = settingsSrc.indexOf("fun DeveloperOptionsScreen(")
        val normalBody = settingsSrc.substring(normalStart, devStart)
        val devBody = settingsSrc.substring(devStart)

        assertFalse("Normal 5-item Settings MUST NOT include Auto-Tashkeel", normalBody.contains("AutoTashkeel"))
        assertTrue("DeveloperOptionsScreen must expose Auto-Tashkeel mode chips", devBody.contains("AutoTashkeelMode.entries"))
        assertTrue("DeveloperOptionsScreen must expose COLR/CPAL palette chips", devBody.contains("TashkeelPaletteChoice.entries"))
        assertTrue("DeveloperOptionsScreen must expose SAF font importer", devBody.contains("importTashkeelFontFromUri("))

        val mdSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/MarkdownMessage.kt").readText()
        assertTrue(mdSrc.contains("LocalTashkeelRenderState"))
        assertTrue(mdSrc.contains("TashkeelKitabEngine.resolveTextStyle("))

        val notesSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/UserNotesSheet.kt").readText()
        assertTrue(notesSrc.contains("LocalTashkeelRenderState"))
        assertTrue(notesSrc.contains("TashkeelKitabEngine.resolveTextStyle("))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("cycleAutoTashkeelMode()"))
        assertTrue(chatSrc.contains("isSacredQuranOrTajweedText("))

        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("LocalTashkeelRenderState provides tashkeelState"))
        assertTrue(appSrc.contains("vm.setEffectiveDarkThemeForTashkeel(effectiveDarkTheme)"))

        val previewSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveArtifactPreview.kt").readText()
        assertTrue(previewSrc.contains("TashkeelKitabEngine.interceptSandboxedFontRequest("))

        val canvasSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveCanvasSheet.kt").readText()
        assertTrue(canvasSrc.contains("TashkeelKitabEngine.interceptSandboxedFontRequest("))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("TashkeelKitabEngine.materializePaletteTtf("))
        assertTrue(vmSrc.contains("TashkeelKitabEngine.clearDerivedPaletteCache("))
        assertTrue(vmSrc.contains("listOf(TashkeelKitabEngine.fontsDir(appContext), repo.modelsDir)"))
    }

    @Test
    fun noticeAndBundledSilOfl11AssetAreCompleteLfOnlyAndBilingualStringsExist() {
        val notice = resolveRepoFile("NOTICE").readText(Charsets.UTF_8)
        for (req in listOf(
            "iEasyBooks / Tashkeel Kitab",
            "https://github.com/ieasybooks/tashkeel-kitab",
            "MIT License",
            "SIL Open Font License, Version 1.1",
            "Kitab / Scheherazade New",
            "SIL_OFL_1_1.txt",
            "ee906ff98eb7c6a86cd3558fad1f78141844a688188850b6941bca8e41e0e4c5",
            "505102fa0715edbb0c5ca4c96c32f600655f7b4434b7b0961fb3778c5c2fcb19",
        )) {
            assertTrue("NOTICE must include '$req'", notice.contains(req))
        }

        val oflFile = resolveAppFile("src/main/assets/licenses/SIL_OFL_1_1.txt")
        assertTrue("Bundled SIL_OFL_1_1.txt must exist", oflFile.isFile)
        val oflRaw = oflFile.readBytes()
        assertFalse("SIL_OFL_1_1.txt must be LF only (zero CRLF)", oflRaw.contains('\r'.code.toByte()))
        val oflText = oflRaw.toString(Charsets.UTF_8)
        assertTrue(oflText.contains("SIL OPEN FONT LICENSE Version 1.1 - 26 February 2007"))
        assertTrue(oflText.contains("PERMISSION & CONDITIONS"))
        assertTrue(oflText.contains("DISCLAIMER"))
        assertTrue(oflText.contains("iEasyBooks / Tashkeel Kitab"))
        assertTrue(oflText.contains("Kitab / Scheherazade New"))

        val pairs = listOf(
            EnglishStrings.devAutoTashkeelTitle to ArabicStrings.devAutoTashkeelTitle,
            EnglishStrings.devAutoTashkeelSubtitle to ArabicStrings.devAutoTashkeelSubtitle,
            EnglishStrings.devAutoTashkeelPaletteTitle to ArabicStrings.devAutoTashkeelPaletteTitle,
            EnglishStrings.devAutoTashkeelImportBtn to ArabicStrings.devAutoTashkeelImportBtn,
            EnglishStrings.devAutoTashkeelRemoveBtn to ArabicStrings.devAutoTashkeelRemoveBtn,
            EnglishStrings.autoTashkeelToggleDesc to ArabicStrings.autoTashkeelToggleDesc,
            EnglishStrings.autoTashkeelModeLabel(AutoTashkeelMode.OFF) to ArabicStrings.autoTashkeelModeLabel(AutoTashkeelMode.OFF),
            EnglishStrings.autoTashkeelModeLabel(AutoTashkeelMode.INTERNAL_SS01) to ArabicStrings.autoTashkeelModeLabel(AutoTashkeelMode.INTERNAL_SS01),
            EnglishStrings.autoTashkeelModeLabel(AutoTashkeelMode.FULL) to ArabicStrings.autoTashkeelModeLabel(AutoTashkeelMode.FULL),
            EnglishStrings.autoTashkeelModeShortLabel(AutoTashkeelMode.FULL) to ArabicStrings.autoTashkeelModeShortLabel(AutoTashkeelMode.FULL),
            EnglishStrings.autoTashkeelPaletteLabel(TashkeelPaletteChoice.AUTO) to ArabicStrings.autoTashkeelPaletteLabel(TashkeelPaletteChoice.AUTO),
            EnglishStrings.autoTashkeelFontStatusLabel(false, false) to ArabicStrings.autoTashkeelFontStatusLabel(false, false),
            EnglishStrings.autoTashkeelFontStatusLabel(true, true) to ArabicStrings.autoTashkeelFontStatusLabel(true, true),
        )
        for ((en, ar) in pairs) {
            assertTrue("English label must not be blank", en.isNotBlank())
            assertTrue("Arabic label must not be blank", ar.isNotBlank())
            assertNotEquals("Arabic translation must differ from English: $en", en, ar)
            assertTrue("Expected Arabic script in '$ar'", OfflineTtsController.containsArabicScript(ar))
        }
    }
}
