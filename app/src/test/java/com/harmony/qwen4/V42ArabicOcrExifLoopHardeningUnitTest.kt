// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.media.ExifInterface
import com.harmony.qwen4.data.ArabicTextNormalizer
import com.harmony.qwen4.data.HtmlToMarkdown
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.ocr.OcrScriptPolicy
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrOutputValidator
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.ui.MarkdownParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/**
 * Pure-JVM regression suite for the v4.2 clean-room Arabic OCR/NLP/EXIF/Markdown hardening PR:
 * 1. `camel_tools#188`: Arabic Extended-A vowel signs (`U+08E3..U+08F2`) in `ArabicTextNormalizer`
 *    (strictly stopping before `U+08F3` and preserving letters `U+08A0..U+08B4`).
 * 2. `nuqta-ocr#4`: Non-mutating `WaraqaOcrOutputValidator` (counting sequences in ASCII/Arabic-Indic/
 *    Persian digits, `> 50%` single-char dominance, repetition loops) wired into `Q4VLOCR` outputs
 *    while preserving Sacred Quran Uthmani text 100% verbatim.
 * 3. `surya#596`: EXIF orientation transpose helpers & wiring across `MediaEncoder`, `MediaCache`,
 *    `WaraqaOcrService`, and `HarmonyViewModel` OCR decode paths.
 * 4. `olmocr#488/#494`: Spaced `<br  / >` / `<hr ...>` HTML breaks & escaped `\|` preservation in
 *    `HtmlToMarkdown` tables.
 */
class V42ArabicOcrExifLoopHardeningUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relPath: String): File {
        val candidates = listOf(File(relPath), File("app", relPath))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate app file '$relPath' from ${File(".").absolutePath}")
    }

    // =========================================================================
    // 1. camel_tools#188: Arabic Extended-A vowel signs U+08E3..U+08F2
    // =========================================================================

    @Test
    fun arabicTextNormalizerStripsExtendedAVowelSignsAndPreservesLettersAndBoundary() {
        // Every Arabic Extended-A vowel sign U+08E3..U+08F2 is recognized and stripped
        for (cp in 0x08E3..0x08F2) {
            val mark = cp.toChar()
            assertTrue(
                "U+%04X must be recognized as an Arabic Extended-A vowel sign".format(cp),
                ArabicTextNormalizer.isArabicDiacriticOrTatweel(mark),
            )
            assertEquals("ب", ArabicTextNormalizer.normalize("ب$mark"))
        }

        // KFGQPC / Uthmani open tanween (U+08F0) and curly fathatan (U+08E7) normalize cleanly for FTS5
        assertEquals("كتاب", ArabicTextNormalizer.normalize("كِتَابً\u08F0"))
        assertEquals("نوحيه", ArabicTextNormalizer.normalize("نُوحِيهَ\u08E7"))

        // Strict upper boundary: U+08F3 (Quranic annotation mark) is NOT in U+08E3..U+08F2
        assertFalse(
            "U+08F3 must NOT be treated as a vowel sign in U+08E3..U+08F2",
            ArabicTextNormalizer.isArabicDiacriticOrTatweel('\u08F3'),
        )

        // Strict letter preservation: Arabic Extended-A letters U+08A0..U+08B4 MUST survive intact!
        for (cp in 0x08A0..0x08B4) {
            val letter = cp.toChar()
            assertFalse(
                "Arabic Extended-A letter U+%04X MUST NOT be stripped".format(cp),
                ArabicTextNormalizer.isArabicDiacriticOrTatweel(letter),
            )
            assertEquals("ب$letter", ArabicTextNormalizer.normalize("ب$letter"))
        }
    }

    // =========================================================================
    // 2. nuqta-ocr#4: Non-Mutating Degenerate VLM Output Validator
    // =========================================================================

    @Test
    fun ocrValidatorDetectsCountingSequencesDominanceAndLoopsWithoutFalsePositives() {
        // 1. Counting sequences: ASCII, Arabic-Indic (٠-٩), Extended Arabic-Indic (۰-۹)
        assertTrue(WaraqaOcrOutputValidator.hasCountingSequence((1..15).joinToString(" ")))
        assertTrue(WaraqaOcrOutputValidator.hasCountingSequence("١ ٢ ٣ ٤ ٥ ٦ ٧ ٨ ٩ ١٠ ١١"))
        assertTrue(WaraqaOcrOutputValidator.hasCountingSequence("۱ ۲ ۳ ۴ ۵ ۶ ۷ ۸ ۹ ۱۰"))

        // Legitimate numbered lists & short runs MUST NOT false-fire
        assertFalse(WaraqaOcrOutputValidator.hasCountingSequence("١ ٢ ٣ ثم كلام"))
        assertFalse(WaraqaOcrOutputValidator.hasCountingSequence("القلم 1 والكتاب 2 والورق 3"))
        assertFalse(WaraqaOcrOutputValidator.hasCountingSequence((1..20).joinToString(" ") { "$it. item" }))

        // 2. Single-character dominance & repetition
        val domWarnings = WaraqaOcrOutputValidator.validate("نص " + "أ".repeat(120))
        assertTrue(WaraqaOcrOutputValidator.WARN_REPEATED_OUTPUT in domWarnings)
        assertTrue(WaraqaOcrOutputValidator.WARN_SINGLE_CHAR_DOMINANCE in domWarnings)

        val phraseLoop = WaraqaOcrOutputValidator.validate("مرحبا بك ".repeat(20))
        assertTrue(WaraqaOcrOutputValidator.WARN_REPEATED_OUTPUT in phraseLoop)

        // Form dot leaders & normal Arabic prose MUST NOT false-fire
        assertTrue(WaraqaOcrOutputValidator.validate("الاسم: " + ".".repeat(120)).isEmpty())
        assertTrue(WaraqaOcrOutputValidator.validate("نص عربي سليم يقرأ بوضوح تام من الصفحة الممسوحة.").isEmpty())

        // Sacred Quran Ayat Al-Kursi (Uthmani) MUST pass clean with zero warnings
        val ayatAlKursi =
            "ٱللَّهُ لَآ إِلَـٰهَ إِلَّا هُوَ ٱلْحَىُّ ٱلْقَيُّومُ ۚ لَا تَأْخُذُهُۥ سِنَةٌ وَلَا نَوْمٌ ۖ يَـُٔودُهُۥ"
        assertTrue(
            "Sacred Quran Ayat Al-Kursi must produce 0 degenerate warnings",
            WaraqaOcrOutputValidator.validate(ayatAlKursi).isEmpty(),
        )
    }

    @Test
    fun q4VlocrSessionAttachesDegenerateWarningsNonMutatingAndKeepsSacredQuranVerbatim() {
        val dir = tempFolder.newFolder("vlocr_validator_test")
        val modelFile = File(dir, "nuqta_val.q4vlocr").apply {
            writeBytes("Q4VO\u0001\u0000\u0000\u0000validator_pack".toByteArray(Charsets.US_ASCII))
        }
        val sha = MessageDigest.getInstance("SHA-256")
            .digest(modelFile.readBytes())
            .joinToString("") { "%02x".format(it) }

        var nextOutput = "١ ٢ ٣ ٤ ٥ ٦ ٧ ٨ ٩ ١٠ ١١ ١٢"
        val backend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 0L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String = "{}"
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun destroy(handle: Long) {}
            override fun vlocrOpen(q4vlocrPath: String, numThreads: Int, verifyCrc32: Boolean): Long = 555L
            override fun vlocrRecognizeRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, maxTokens: Int): String =
                JSONObject().put("text", nextOutput).put("elapsed_ms", 25.0).toString()
            override fun vlocrClose(handle: Long) {}
        }

        val session = WaraqaOcrSessionManager(backend = backend, vlocrIdleTtlMs = 0L)
        val rgba = ByteArray(16 * 16 * 4)

        // Degenerate counting loop is flagged WITHOUT mutating returned text
        val loopRes = session.recognizeAutoFormatRgba(
            modelPath = modelFile.absolutePath,
            rgbaBytes = rgba,
            width = 16,
            height = 16,
            expectedSha256 = sha,
            scriptPolicy = OcrScriptPolicy.AS_WRITTEN,
        )
        assertTrue(loopRes.isSuccess)
        assertTrue(loopRes.hasDegenerateOutput)
        assertTrue(WaraqaOcrOutputValidator.WARN_COUNTING_SEQUENCE in loopRes.degenerateWarnings)
        assertEquals("Validator MUST be non-mutating", nextOutput, loopRes.text)

        // Clean Sacred Quran output has 0 warnings and stays 100% verbatim
        val quran = "بِسْمِ ٱللَّهِ ٱلرَّحْمَٰنِ ٱلرَّحِيمِ ٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَٰلَمِينَ"
        nextOutput = quran
        val quranRes = session.recognizeAutoFormatRgba(
            modelPath = modelFile.absolutePath,
            rgbaBytes = rgba,
            width = 16,
            height = 16,
            expectedSha256 = sha,
            scriptPolicy = OcrScriptPolicy.SACRED_QURAN_UTHMANI_VERBATIM,
        )
        assertTrue(quranRes.isSuccess)
        assertFalse(quranRes.hasDegenerateOutput)
        assertEquals(quran, quranRes.text)
        session.close()
    }

    // =========================================================================
    // 3. surya#596: EXIF Orientation Transpose across OCR & MediaCache Paths
    // =========================================================================

    @Test
    fun exifOrientationDimensionsAndOcrPipelineWiring() {
        // 90 / 270 / transpose / transverse swap width <-> height
        for (orient in listOf(
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_ROTATE_270,
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_TRANSVERSE,
        )) {
            assertEquals(2400 to 1080, MediaEncoder.computeOrientedDimensions(1080, 2400, orient))
        }
        // Normal / 180 / flips preserve dimensions
        for (orient in listOf(
            ExifInterface.ORIENTATION_NORMAL,
            ExifInterface.ORIENTATION_ROTATE_180,
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
            ExifInterface.ORIENTATION_FLIP_VERTICAL,
        )) {
            assertEquals(1080 to 2400, MediaEncoder.computeOrientedDimensions(1080, 2400, orient))
        }

        // Tiny / invalid byte arrays fail safe to ORIENTATION_NORMAL
        assertEquals(ExifInterface.ORIENTATION_NORMAL, MediaEncoder.readExifOrientationFromBytes(ByteArray(0)))
        assertEquals(ExifInterface.ORIENTATION_NORMAL, MediaEncoder.readExifOrientationFromBytes(byteArrayOf(1, 2, 3)))

        // Verify EXIF transpose is wired across MediaCache, WaraqaOcrService URI helpers, and HarmonyViewModel OCR decoders
        val cacheSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaCache.kt").readText()
        assertTrue(cacheSrc.contains("MediaEncoder.readExifOrientationFromBytes(bytes)"))
        assertTrue(cacheSrc.contains("MediaEncoder.readExifOrientationFromFile(file)"))
        assertTrue(cacheSrc.contains("MediaEncoder.applyExifOrientation(decoded, orientation)"))

        val ocrSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ocr/WaraqaOcrService.kt").readText()
        assertTrue(ocrSrc.contains("fun recognizeVlocrUri("))
        assertTrue(ocrSrc.contains("fun recognizeImageUri("))
        assertTrue(ocrSrc.contains("MediaEncoder.decodeAndOrientBitmapFromUri("))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("MediaEncoder.readExifOrientationFromFile(imgFile)"))
        assertTrue(vmSrc.contains("MediaEncoder.readExifOrientationFromBytes(bytes)"))
    }

    // =========================================================================
    // 4. olmocr#488/#494: Spaced HTML <br /> & Escaped Pipe Preservation in Tables
    // =========================================================================

    @Test
    fun htmlToMarkdownNormalizesSpacedBreaksAndPreservesEscapedTablePipes() {
        // Spaced & attributed <br> tags normalize cleanly to newlines (olmocr#488)
        val brHtml = "<p>Line 1<br>Line 2<br />Line 3<br  / >Line 4<br clear=\"all\" />Line 5</p>"
        assertEquals("Line 1\nLine 2\nLine 3\nLine 4\nLine 5", HtmlToMarkdown.convert(brHtml))

        // Table cells escape raw `|` while preserving already-escaped `\|` (olmocr#494)
        assertEquals("a \\| b", HtmlToMarkdown.escapeMarkdownTablePipes("a | b"))
        assertEquals("a \\| b", HtmlToMarkdown.escapeMarkdownTablePipes("a \\| b"))
        assertEquals("a \\\\\\| b", HtmlToMarkdown.escapeMarkdownTablePipes("a \\\\| b"))

        val tableHtml = """
            <table>
              <tr><th>Expr</th><th>Pre-Escaped</th></tr>
              <tr><td>a | b</td><td>x \| y</td></tr>
            </table>
        """.trimIndent()
        val md = HtmlToMarkdown.convert(tableHtml)
        assertTrue("Raw pipe must be escaped once: $md", md.contains("| a \\| b | x \\| y |"))
        assertFalse("Pre-escaped pipe must NOT be double-escaped into \\\\|: $md", md.contains("x \\\\| y"))

        // Round-trip through MarkdownParser.splitTableRow preserves exact 2 cells!
        val dataRow = md.lines().last()
        assertEquals(listOf("a | b", "x | y"), MarkdownParser.splitTableRow(dataRow))
    }
}
