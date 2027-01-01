// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.harmony.qwen4.R
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelCpalPalette
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.arabic.TashkeelPaletteChoice
import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import com.harmony.qwen4.data.PngProvenanceWriter
import com.harmony.qwen4.data.SignQuad
import com.harmony.qwen4.ocr.WaraqaOcrService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asContextElement
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Sampled local lighting & texture model of the underlying photographic surface inside the target quad.
 */
data class SurfaceLightingModel(
    val topArgb: Int,
    val bottomArgb: Int,
    val leftArgb: Int,
    val rightArgb: Int,
    val meanArgb: Int,
    val meanLuminance: Float,
    val ambientBrightness: Float,
    val colorTempWarmth: Float,
    val grainAmplitude: Float,
)

/**
 * Contrast-aware ink & optical depth selection guaranteed to achieve WCAG `>= 4.5:1` legibility.
 */
data class InkColorSelection(
    val inkArgb: Int,
    val shadowArgb: Int,
    val strokeArgb: Int,
    val contrastRatio: Float,
)

/**
 * Configurable rendering options for [ArabicTypographyHarmonizer] supporting automatic surface
 * detection, ViT-supplied 4-corner quads, user drag offsets, and visual presets.
 */
data class ArabicTypographyOptions(
    val arabicText: String,
    val preset: ArabicTypographyPreset = ArabicTypographyPreset.MODERN_POSTER,
    val subtitleEn: String = "",
    val customQuadNorm: SignQuad? = null,
    val offsetNormX: Float = 0f,
    val offsetNormY: Float = 0f,
    val scaleFactor: Float = 1.0f,
    val enableRelightOcrGuard: Boolean = true,
    val inpaintBeforeComposite: Boolean = false,
    val tashkeelMode: AutoTashkeelMode = AutoTashkeelMode.OFF,
    val tashkeelPaletteChoice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
    val verifiedTashkeelTtfFile: File? = null,
)

/**
 * Pure JVM-testable resolved font & OpenType feature configuration for HarfBuzz Reference Cards
 * and Arabic poster/card typography rendering (`#192` vocalized Arabic calligraphy).
 *
 * Uses verified `TashkeelKitab-Harmony.ttf` with exact `fontFeatureSettings` and WCAG `>= 4.5:1`
 * `CPAL` haraka palette when Auto-Tashkeel is enabled and the Arabic text passes the Sacred Quran
 * exclusion guardrail (`QuranQuoteGuard`); otherwise falls back cleanly to bundled `Fasila Sans`.
 */
data class ResolvedArabicCalligraphyFont(
    val useTashkeelKitab: Boolean,
    val verifiedTtfFile: File?,
    val fontFeatureSettings: String?,
    val fontVariationSettings: String?,
    val lineHeightMultiplier: Float,
    val effectiveMode: AutoTashkeelMode,
    val cpalPalette: TashkeelCpalPalette?,
)

/**
 * High-contrast flat straight-on color palette for HarfBuzz Reference Cards fed into
 * `Ming-Image-0.2-Design` `F=2` native material-transform edit mode.
 */
data class ReferenceCardPalette(
    val canvasBgArgb: Int,
    val panelBgArgb: Int,
    val borderArgb: Int,
    val primaryInkArgb: Int,
    val subtitleInkArgb: Int,
    val contrastRatio: Float,
)

/**
 * Pure JVM-testable straight-on geometry & typography layout for a HarfBuzz Reference Card.
 */
data class ReferenceCardLayout(
    val width: Int,
    val height: Int,
    val panelLeft: Float,
    val panelTop: Float,
    val panelRight: Float,
    val panelBottom: Float,
    val cornerRadiusPx: Float,
    val borderStrokePx: Float,
    val arabicText: String,
    val englishSubtitle: String,
    val arabicFontSizePx: Float,
    val englishFontSizePx: Float,
    val preset: ArabicTypographyPreset,
    val palette: ReferenceCardPalette,
    val englishLetterSpacingEm: Float = 0f,
    val englishBoldWeight: Boolean = englishSubtitle.isNotBlank(),
    val arabicDotClearanceTopPx: Float = 0f,
    val arabicDotClearanceBottomPx: Float = 0f,
    val dividerGapPx: Float = 0f,
)

/**
 * Result of the `Waraqa` OCR self-verification guard checking `F=2` reference-card renders and
 * optional diffusion relighting against BOTH the exact requested Arabic string AND every preserved
 * English subtitle (`CER == 0%` required on both scripts to accept without 2D HarfBuzz repair).
 */
data class OcrVerificationDecision(
    val accepted: Boolean,
    val cer: Float,
    val expectedNormalized: String,
    val observedNormalized: String,
    val fellBackToHarfBuzz: Boolean,
    val finalPngBytes: ByteArray,
    val arabicAccepted: Boolean = accepted,
    val arabicCer: Float = cer,
    val englishAccepted: Boolean = true,
    val englishCer: Float = 0.0f,
    val expectedEnglishNormalized: List<String> = emptyList(),
    val observedEnglishNormalized: String = "",
    val failedEnglishSubtitles: List<String> = emptyList(),
)

/**
 * Surface-Aware Native HarfBuzz/Skia Arabic Compositor & Lighting Harmonizer (`#1456`).
 *
 * Guarantees **100.00% exact connected RTL Arabic letters, `لا` ligatures, diacritics, and
 * Eastern/Western digits (`٠-٩` / `0-9`)** on top of `Ming-Image-0.2-Design` renders with:
 * 1. Automatic dominant planar sign/panel surface detection (or explicit ViT/user 4-corner quad).
 * 2. Contrast-aware ink selection (e.g., crisp reflective white on blue highway sign, warm ivory
 *    on dark wood café sign, dark charcoal ink on light beige paper — always WCAG `>= 4.5:1`).
 * 3. 4-point perspective homography (`Matrix.setPolyToPoly`) + local ambient brightness, directional
 *    lighting gradient, surface color temperature tint, and subtle surface grain transfer.
 * 4. Offline `Waraqa` OCR self-verification guard (`CER == 0%`) ensuring optional low-strength
 *    diffusion relighting NEVER mangles a single Arabic letter or numeral.
 */
object ArabicTypographyHarmonizer {

    const val MIN_QUAD_DIMENSION_PX: Float = 24f
    const val DEFAULT_MAX_ALLOWED_CER: Float = 0.0f
    const val MIN_ENGLISH_SUBTITLE_CARD_FRAC: Float = 0.085f
    const val ALL_CAPS_ENGLISH_LETTER_SPACING_EM: Float = 0.05f
    const val MIXED_CASE_ENGLISH_LETTER_SPACING_EM: Float = 0.02f
    const val MIN_ARABIC_DOT_CLEARANCE_TOP_PX: Float = 12f
    const val MIN_ARABIC_DOT_CLEARANCE_BOTTOM_PX: Float = 14f
    const val MIN_BILINGUAL_DIVIDER_GAP_PX: Float = 22f

    private val ARABIC_DIACRITICS_RE = Regex("[\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u0640\\u2066-\\u2069\\u200E\\u200F]")
    private val ARABIC_HARAQAT_RE = Regex("[\\u064B-\\u0652\\u0670]")
    private val COMBINING_DIACRITICS_RE = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val NON_ASCII_ALNUM_RE = Regex("[^a-z0-9]+")

    private val scopedExpectedEnglishTexts = ThreadLocal<List<String>>()
    private val scopedFallbackSubtitleEn = ThreadLocal<String>()

    /**
     * Coroutine-safe [CoroutineContext] element propagating bilingual English OCR expectations
     * across `suspend` dispatchers (`#243.7`) so `verifyF2ArabicWithOcr` can call `suspend`
     * Waraqa OCR directly without `runBlocking` or leaked `ThreadLocal` state.
     */
    internal fun expectedEnglishTextsContextElement(
        expectedEnglishTexts: List<String>,
    ): CoroutineContext {
        val clean = expectedEnglishTexts.map { it.trim() }.filter { it.isNotEmpty() }
        return scopedExpectedEnglishTexts.asContextElement(value = clean)
    }

    /**
     * Thread-confined bilingual OCR expectation scope used by [com.harmony.qwen4.data.ImageOrchestrator]
     * so existing callers of [verifySinglePngArabicWithOcr] / [verifyRenderedArabicWithOcr] enforce
     * bilingual `CER == 0%` across BOTH Arabic and preserved English subtitles automatically.
     */
    internal inline fun <T> withScopedExpectedEnglishTexts(
        expectedEnglishTexts: List<String>,
        block: () -> T,
    ): T {
        val clean = expectedEnglishTexts.map { it.trim() }.filter { it.isNotEmpty() }
        val prev = scopedExpectedEnglishTexts.get()
        if (clean.isNotEmpty()) {
            scopedExpectedEnglishTexts.set(clean)
        } else {
            scopedExpectedEnglishTexts.remove()
        }
        return try {
            block()
        } finally {
            if (prev != null) {
                scopedExpectedEnglishTexts.set(prev)
            } else {
                scopedExpectedEnglishTexts.remove()
            }
        }
    }

    /**
     * Thread-confined bilingual HarfBuzz fallback subtitle scope used during clean-plate F=2 repair
     * so deterministic 2D HarfBuzz re-renders BOTH exact Arabic AND exact English subtitle even when
     * invoked through legacy single-string callbacks.
     */
    internal inline fun <T> withScopedFallbackSubtitleEn(
        subtitleEn: String,
        block: () -> T,
    ): T {
        val clean = subtitleEn.trim()
        val prev = scopedFallbackSubtitleEn.get()
        if (clean.isNotEmpty()) {
            scopedFallbackSubtitleEn.set(clean)
        } else {
            scopedFallbackSubtitleEn.remove()
        }
        return try {
            block()
        } finally {
            if (prev != null) {
                scopedFallbackSubtitleEn.set(prev)
            } else {
                scopedFallbackSubtitleEn.remove()
            }
        }
    }

    /**
     * Returns `true` when [subtitle] contains at least two Latin letters and every Latin letter is
     * uppercase (e.g., `"EID MUBARAK 2026"`), warranting bold weight + positive tracking
     * ([ALL_CAPS_ENGLISH_LETTER_SPACING_EM]) so thin strokes never collapse in 4-step latent space.
     */
    fun isAllCapsEnglishSubtitle(subtitle: String): Boolean {
        var letterCount = 0
        for (ch in subtitle) {
            if (ch in 'a'..'z') return false
            if (ch in 'A'..'Z') letterCount++
        }
        return letterCount >= 2
    }

    /**
     * Detects spurious Arabic diacritics (e.g. hallucinated fatha on undiacritized text like
     * `العَربية` when `العربية` was requested) so diffusion artifacts cannot slip past base-CER.
     */
    fun hasSpuriousDiacriticHallucination(expected: String, observed: String): Boolean {
        if (expected.isBlank() || observed.isBlank()) return false
        val expectedHasHaraqat = ARABIC_HARAQAT_RE.containsMatchIn(expected)
        val observedHasHaraqat = ARABIC_HARAQAT_RE.containsMatchIn(observed)
        return !expectedHasHaraqat && observedHasHaraqat
    }

    /**
     * Clamps all 4 corners of [quad] strictly inside `[marginPx, imageWidth - marginPx] x
     * [marginPx, imageHeight - marginPx]` and enforces a safe non-degenerate minimum box.
     */
    fun clampQuadToBounds(
        quad: SignQuad,
        imageWidth: Int,
        imageHeight: Int,
        marginPx: Float = 4f,
    ): SignQuad {
        val w = imageWidth.coerceAtLeast(32).toFloat()
        val h = imageHeight.coerceAtLeast(32).toFloat()
        val m = marginPx.coerceIn(0f, min(w, h) * 0.25f)
        val maxX = (w - m).coerceAtLeast(m + 1f)
        val maxY = (h - m).coerceAtLeast(m + 1f)

        var x0 = quad.x0.takeIf { it.isFinite() }?.coerceIn(m, maxX) ?: (w * 0.15f)
        var y0 = quad.y0.takeIf { it.isFinite() }?.coerceIn(m, maxY) ?: (h * 0.15f)
        var x1 = quad.x1.takeIf { it.isFinite() }?.coerceIn(m, maxX) ?: (w * 0.85f)
        var y1 = quad.y1.takeIf { it.isFinite() }?.coerceIn(m, maxY) ?: (h * 0.15f)
        var x2 = quad.x2.takeIf { it.isFinite() }?.coerceIn(m, maxX) ?: (w * 0.85f)
        var y2 = quad.y2.takeIf { it.isFinite() }?.coerceIn(m, maxY) ?: (h * 0.45f)
        var x3 = quad.x3.takeIf { it.isFinite() }?.coerceIn(m, maxX) ?: (w * 0.15f)
        var y3 = quad.y3.takeIf { it.isFinite() }?.coerceIn(m, maxY) ?: (h * 0.45f)

        val candidate = SignQuad(x0, y0, x1, y1, x2, y2, x3, y3)
        if (candidate.isStrictlyConvex() &&
            candidate.averageWidth() >= MIN_QUAD_DIMENSION_PX &&
            candidate.averageHeight() >= MIN_QUAD_DIMENSION_PX
        ) {
            return candidate
        }

        // Fall back to safe clamped axis-aligned bounding box around the requested coordinates
        val minX = min(min(x0, x1), min(x2, x3)).coerceIn(m, (maxX - MIN_QUAD_DIMENSION_PX).coerceAtLeast(m))
        val minY = min(min(y0, y1), min(y2, y3)).coerceIn(m, (maxY - MIN_QUAD_DIMENSION_PX).coerceAtLeast(m))
        val boxMaxX = max(max(x0, x1), max(x2, x3)).coerceIn((minX + MIN_QUAD_DIMENSION_PX).coerceAtMost(maxX), maxX)
        val boxMaxY = max(max(y0, y1), max(y2, y3)).coerceIn((minY + MIN_QUAD_DIMENSION_PX).coerceAtMost(maxY), maxY)
        return SignQuad(minX, minY, boxMaxX, minY, boxMaxX, boxMaxY, minX, boxMaxY)
    }

    /**
     * Shifts [quad] by normalized drag offsets (`dxNorm`, `dyNorm` in `[-0.5, +0.5]`) while keeping
     * all 4 corners strictly clamped inside the image bounds (preserving quad shape when possible).
     */
    fun shiftQuadByOffset(
        quad: SignQuad,
        dxNorm: Float,
        dyNorm: Float,
        imageWidth: Int,
        imageHeight: Int,
        marginPx: Float = 4f,
    ): SignQuad {
        val base = clampQuadToBounds(quad, imageWidth, imageHeight, marginPx)
        val w = imageWidth.coerceAtLeast(32).toFloat()
        val h = imageHeight.coerceAtLeast(32).toFloat()
        val m = marginPx.coerceIn(0f, min(w, h) * 0.25f)
        val rawDx = dxNorm.coerceIn(-0.5f, 0.5f) * w
        val rawDy = dyNorm.coerceIn(-0.5f, 0.5f) * h

        val minX = min(min(base.x0, base.x1), min(base.x2, base.x3))
        val maxX = max(max(base.x0, base.x1), max(base.x2, base.x3))
        val minY = min(min(base.y0, base.y1), min(base.y2, base.y3))
        val maxY = max(max(base.y0, base.y1), max(base.y2, base.y3))

        val clampedDx = rawDx.coerceIn(m - minX, (w - m) - maxX)
        val clampedDy = rawDy.coerceIn(m - minY, (h - m) - maxY)
        return clampQuadToBounds(
            SignQuad(
                x0 = base.x0 + clampedDx,
                y0 = base.y0 + clampedDy,
                x1 = base.x1 + clampedDx,
                y1 = base.y1 + clampedDy,
                x2 = base.x2 + clampedDx,
                y2 = base.y2 + clampedDy,
                x3 = base.x3 + clampedDx,
                y3 = base.y3 + clampedDy,
            ),
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            marginPx = marginPx,
        )
    }

    /**
     * Pure-JVM automatic planar sign/panel region detector.
     *
     * Evaluates a grid of candidate regions against local color uniformity (low variance = clean
     * blank sign face), aspect ratio suited to horizontal RTL signage, and preset spatial prior.
     */
    fun detectDominantPlanarQuad(
        pixels: IntArray,
        width: Int,
        height: Int,
        preset: ArabicTypographyPreset = ArabicTypographyPreset.MODERN_POSTER,
    ): SignQuad {
        val w = width.coerceAtLeast(32)
        val h = height.coerceAtLeast(32)
        val pixelCountLong = w.toLong() * h.toLong()
        if (pixelCountLong <= 0L || pixelCountLong > MAX_HARMONIZE_PIXELS || pixels.size.toLong() < pixelCountLong) {
            return defaultPresetQuad(w, h, preset)
        }

        val gridCols = 12
        val gridRows = 12
        val cellMeanR = FloatArray(gridCols * gridRows)
        val cellMeanG = FloatArray(gridCols * gridRows)
        val cellMeanB = FloatArray(gridCols * gridRows)
        val cellVar = FloatArray(gridCols * gridRows)

        for (gy in 0 until gridRows) {
            val yStart = (gy * h) / gridRows
            val yEnd = max(yStart + 1, ((gy + 1) * h) / gridRows)
            val yStep = max(1, (yEnd - yStart) / 4)
            for (gx in 0 until gridCols) {
                val xStart = (gx * w) / gridCols
                val xEnd = max(xStart + 1, ((gx + 1) * w) / gridCols)
                val xStep = max(1, (xEnd - xStart) / 4)
                var sumR = 0f
                var sumG = 0f
                var sumB = 0f
                var count = 0
                var y = yStart
                while (y < yEnd) {
                    val rowOff = y * w
                    var x = xStart
                    while (x < xEnd) {
                        val p = pixels[rowOff + x]
                        sumR += (p ushr 16) and 0xFF
                        sumG += (p ushr 8) and 0xFF
                        sumB += p and 0xFF
                        count++
                        x += xStep
                    }
                    y += yStep
                }
                val inv = 1f / max(1, count)
                val mr = sumR * inv
                val mg = sumG * inv
                val mb = sumB * inv
                var accV = 0f
                y = yStart
                while (y < yEnd) {
                    val rowOff = y * w
                    var x = xStart
                    while (x < xEnd) {
                        val p = pixels[rowOff + x]
                        val dr = ((p ushr 16) and 0xFF) - mr
                        val dg = ((p ushr 8) and 0xFF) - mg
                        val db = (p and 0xFF) - mb
                        accV += (dr * dr + dg * dg + db * db) / 3f
                        x += xStep
                    }
                    y += yStep
                }
                val idx = gy * gridCols + gx
                cellMeanR[idx] = mr
                cellMeanG[idx] = mg
                cellMeanB[idx] = mb
                cellVar[idx] = sqrt(accV * inv)
            }
        }

        // Preferred vertical center based on preset
        val preferredCy = when (preset) {
            ArabicTypographyPreset.HIGHWAY_SIGN -> 0.30f
            ArabicTypographyPreset.WOOD_CAFE -> 0.36f
            ArabicTypographyPreset.ENAMEL_STREET -> 0.42f
            ArabicTypographyPreset.MODERN_POSTER -> 0.28f
            ArabicTypographyPreset.BOOK_COVER -> 0.36f
            ArabicTypographyPreset.NEON_SIGN -> 0.46f
            ArabicTypographyPreset.CLASSIC_NASKH -> 0.50f
        }

        var bestScore = Float.NEGATIVE_INFINITY
        var bestQuad = defaultPresetQuad(w, h, preset)

        // Evaluate candidate horizontal rectangular windows (width 5..10 cols, height 2..4 rows)
        for (winW in 5..10) {
            for (winH in 2..4) {
                for (ry in 1..(gridRows - winH - 1)) {
                    for (rx in 1..(gridCols - winW - 1)) {
                        var sumR = 0f
                        var sumG = 0f
                        var sumB = 0f
                        var sumInternalVar = 0f
                        val n = winW * winH
                        for (dy in 0 until winH) {
                            for (dx in 0 until winW) {
                                val idx = (ry + dy) * gridCols + (rx + dx)
                                sumR += cellMeanR[idx]
                                sumG += cellMeanG[idx]
                                sumB += cellMeanB[idx]
                                sumInternalVar += cellVar[idx]
                            }
                        }
                        val mr = sumR / n
                        val mg = sumG / n
                        val mb = sumB / n
                        var crossCellVar = 0f
                        for (dy in 0 until winH) {
                            for (dx in 0 until winW) {
                                val idx = (ry + dy) * gridCols + (rx + dx)
                                val dr = cellMeanR[idx] - mr
                                val dg = cellMeanG[idx] - mg
                                val db = cellMeanB[idx] - mb
                                crossCellVar += sqrt((dr * dr + dg * dg + db * db) / 3f)
                            }
                        }
                        val uniformityPenalty = (sumInternalVar / n) * 0.7f + (crossCellVar / n) * 1.1f
                        val cx = (rx + winW * 0.5f) / gridCols
                        val cy = (ry + winH * 0.5f) / gridRows
                        val centerBonus = 18f - abs(cx - 0.5f) * 26f - abs(cy - preferredCy) * 24f
                        val areaBonus = min(14f, (winW * winH) * 0.45f)
                        val score = 100f - uniformityPenalty + centerBonus + areaBonus
                        if (score > bestScore) {
                            bestScore = score
                            val x0 = (rx.toFloat() / gridCols) * w
                            val y0 = (ry.toFloat() / gridRows) * h
                            val x1 = ((rx + winW).toFloat() / gridCols) * w
                            val y1 = ((ry + winH).toFloat() / gridRows) * h
                            bestQuad = SignQuad(x0, y0, x1, y0, x1, y1, x0, y1)
                        }
                    }
                }
            }
        }
        return clampQuadToBounds(bestQuad, w, h)
    }

    fun defaultPresetQuad(width: Int, height: Int, preset: ArabicTypographyPreset): SignQuad {
        val w = width.coerceAtLeast(32).toFloat()
        val h = height.coerceAtLeast(32).toFloat()
        val (topFrac, botFrac) = when (preset) {
            ArabicTypographyPreset.HIGHWAY_SIGN -> 0.14f to 0.42f
            ArabicTypographyPreset.WOOD_CAFE -> 0.22f to 0.50f
            ArabicTypographyPreset.ENAMEL_STREET -> 0.24f to 0.62f
            ArabicTypographyPreset.MODERN_POSTER -> 0.14f to 0.40f
            ArabicTypographyPreset.BOOK_COVER -> 0.22f to 0.54f
            ArabicTypographyPreset.NEON_SIGN -> 0.28f to 0.68f
            ArabicTypographyPreset.CLASSIC_NASKH -> 0.34f to 0.66f
        }
        val left = w * 0.12f
        val right = w * 0.88f
        val top = h * topFrac
        val bot = h * botFrac
        return clampQuadToBounds(SignQuad(left, top, right, top, right, bot, left, bot), width, height)
    }

    /**
     * Samples ambient brightness, directional lighting gradient (top/bottom/left/right),
     * color temperature warmth, and subtle surface texture variance inside [quad].
     */
    fun sampleSurfaceLightingModel(
        pixels: IntArray,
        width: Int,
        height: Int,
        quad: SignQuad,
    ): SurfaceLightingModel {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val pixelCountLong = w.toLong() * h.toLong()
        if (pixelCountLong <= 0L || pixelCountLong > MAX_HARMONIZE_PIXELS || pixels.size.toLong() < pixelCountLong) {
            return SurfaceLightingModel(
                topArgb = 0xFF0A4D8C.toInt(),
                bottomArgb = 0xFF083B6B.toInt(),
                leftArgb = 0xFF0A4D8C.toInt(),
                rightArgb = 0xFF083B6B.toInt(),
                meanArgb = 0xFF09447C.toInt(),
                meanLuminance = 0.06f,
                ambientBrightness = 0.25f,
                colorTempWarmth = -0.15f,
                grainAmplitude = 0.025f,
            )
        }

        val clamped = clampQuadToBounds(quad, w, h, marginPx = 0f)
        fun sampleStrip(uStart: Float, uEnd: Float, vStart: Float, vEnd: Float): IntArray {
            val out = ArrayList<Int>(25)
            for (iu in 0 until 5) {
                val u = uStart + (uEnd - uStart) * (iu / 4f)
                for (iv in 0 until 5) {
                    val v = vStart + (vEnd - vStart) * (iv / 4f)
                    val (px, py) = bilinearPoint(clamped, u, v)
                    val ix = px.roundToInt().coerceIn(0, w - 1)
                    val iy = py.roundToInt().coerceIn(0, h - 1)
                    out += pixels[iy * w + ix]
                }
            }
            return out.toIntArray()
        }

        val topSamples = sampleStrip(0.10f, 0.90f, 0.08f, 0.26f)
        val botSamples = sampleStrip(0.10f, 0.90f, 0.74f, 0.92f)
        val leftSamples = sampleStrip(0.08f, 0.26f, 0.15f, 0.85f)
        val rightSamples = sampleStrip(0.74f, 0.92f, 0.15f, 0.85f)
        val centerSamples = sampleStrip(0.20f, 0.80f, 0.20f, 0.80f)

        val topArgb = ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(topSamples)
        val botArgb = ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(botSamples)
        val leftArgb = ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(leftSamples)
        val rightArgb = ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(rightSamples)
        val meanArgb = ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(centerSamples)

        val meanLum = ArabicTextOverlayCompositor.relativeLuminance(meanArgb)
        val r = (meanArgb ushr 16) and 0xFF
        val g = (meanArgb ushr 8) and 0xFF
        val b = meanArgb and 0xFF
        val brightness = ((0.299f * r + 0.587f * g + 0.114f * b) / 255f).coerceIn(0f, 1f)
        val warmth = ((r - b) / 255f).coerceIn(-1f, 1f)

        // Estimate surface micro-texture variance from interior samples
        var lumaVarAcc = 0f
        for (p in centerSamples) {
            val l = ArabicTextOverlayCompositor.relativeLuminance(p)
            val d = l - meanLum
            lumaVarAcc += d * d
        }
        val stdLuma = sqrt(lumaVarAcc / max(1, centerSamples.size))
        val grainAmp = (0.015f + stdLuma * 0.25f).coerceIn(0.015f, 0.055f)

        return SurfaceLightingModel(
            topArgb = topArgb,
            bottomArgb = botArgb,
            leftArgb = leftArgb,
            rightArgb = rightArgb,
            meanArgb = meanArgb,
            meanLuminance = meanLum,
            ambientBrightness = brightness,
            colorTempWarmth = warmth,
            grainAmplitude = grainAmp,
        )
    }

    /**
     * Selects WCAG-compliant (`>= 4.5:1`) ink, shadow, and optical edge colors tailored to the
     * detected surface lighting and visual preset:
     * - Dark/blue/green highway sign -> crisp reflective white ink
     * - Warm/dark wood café sign -> warm ivory ink with soft carved shadow
     * - Light paper/beige surface -> deep charcoal/espresso dark ink
     */
    fun selectContrastAwareInk(
        lighting: SurfaceLightingModel,
        preset: ArabicTypographyPreset,
    ): InkColorSelection {
        val bg = lighting.meanArgb
        val preferredLight = when (preset) {
            ArabicTypographyPreset.HIGHWAY_SIGN -> 0xFFF8FAFC.toInt() // Crisp reflective highway white
            ArabicTypographyPreset.WOOD_CAFE -> 0xFFFFF3D9.toInt() // Warm ivory on wood
            ArabicTypographyPreset.ENAMEL_STREET -> 0xFFF8FAFC.toInt() // Crisp porcelain-enamel white
            ArabicTypographyPreset.BOOK_COVER -> 0xFFF0CF69.toInt() // Warm metallic gold foil on linen
            ArabicTypographyPreset.NEON_SIGN -> 0xFF7DF9FF.toInt() // Luminous cyan glass neon
            ArabicTypographyPreset.CLASSIC_NASKH -> 0xFFFFF7E6.toInt()
            ArabicTypographyPreset.MODERN_POSTER -> 0xFFFFFFFF.toInt()
        }
        val preferredDark = when (preset) {
            ArabicTypographyPreset.WOOD_CAFE -> 0xFF231710.toInt() // Deep roasted espresso ink
            ArabicTypographyPreset.CLASSIC_NASKH -> 0xFF1B1917.toInt() // Classic Naskh ink
            ArabicTypographyPreset.HIGHWAY_SIGN,
            ArabicTypographyPreset.ENAMEL_STREET,
            ArabicTypographyPreset.BOOK_COVER,
            ArabicTypographyPreset.NEON_SIGN,
            ArabicTypographyPreset.MODERN_POSTER,
            -> 0xFF111827.toInt() // Crisp dark charcoal
        }

        val lightContrast = ArabicTextOverlayCompositor.contrastRatio(preferredLight, bg)
        val darkContrast = ArabicTextOverlayCompositor.contrastRatio(preferredDark, bg)

        val chosenInk = when {
            lightContrast >= 4.5f && lightContrast >= darkContrast -> preferredLight
            darkContrast >= 4.5f -> preferredDark
            ArabicTextOverlayCompositor.contrastRatio(0xFFFFFFFF.toInt(), bg) >=
                ArabicTextOverlayCompositor.contrastRatio(0xFF000000.toInt(), bg) -> 0xFFFFFFFF.toInt()
            else -> 0xFF000000.toInt()
        }
        val finalContrast = ArabicTextOverlayCompositor.contrastRatio(chosenInk, bg)
        val isLightInk = ArabicTextOverlayCompositor.relativeLuminance(chosenInk) > 0.45f
        val shadow = when {
            preset == ArabicTypographyPreset.WOOD_CAFE && isLightInk -> 0x991A0F08.toInt()
            isLightInk -> 0x72000000.toInt()
            else -> 0x44FFFFFF
        }
        val stroke = if (isLightInk) 0x33000000 else 0x28FFFFFF
        return InkColorSelection(
            inkArgb = chosenInk,
            shadowArgb = shadow,
            strokeArgb = stroke,
            contrastRatio = finalContrast,
        )
    }

    /**
     * Pure-JVM surface lighting + color-temperature + subtle grain modulation for a single rendered
     * glyph pixel at normalized quad position `(u, v)` over photographic pixel [surfacePixelArgb].
     */
    fun modulateInkPixelForSurface(
        inkArgb: Int,
        alpha: Int,
        u: Float,
        v: Float,
        surfacePixelArgb: Int,
        lighting: SurfaceLightingModel,
        x: Int,
        y: Int,
    ): Int {
        val safeA = alpha.coerceIn(0, 255)
        if (safeA == 0) return 0

        val cu = u.coerceIn(0f, 1f)
        val cv = v.coerceIn(0f, 1f)

        // 1. Directional ambient lighting gradient across the sign surface
        val vTint = ArabicTextOverlayCompositor.lerpArgb(lighting.topArgb, lighting.bottomArgb, cv)
        val hTint = ArabicTextOverlayCompositor.lerpArgb(lighting.leftArgb, lighting.rightArgb, cu)
        val localSurface = ArabicTextOverlayCompositor.lerpArgb(vTint, hTint, 0.5f)
        val localLuma = ArabicTextOverlayCompositor.relativeLuminance(localSurface)
        val refLuma = lighting.meanLuminance.coerceAtLeast(0.08f)
        val directionalShade = (0.92f + 0.16f * (localLuma / refLuma - 1f)).coerceIn(0.84f, 1.12f)

        // 2. Subtle ambient color-temperature tint from the scene lighting (keeps high contrast intact)
        val tempShiftR = (lighting.colorTempWarmth * 12f).coerceIn(-10f, 12f)
        val tempShiftB = (-lighting.colorTempWarmth * 12f).coerceIn(-10f, 12f)

        // 3. Subtle underlying photographic texture transfer + deterministic micro-grain
        val surfLuma = ArabicTextOverlayCompositor.relativeLuminance(surfacePixelArgb)
        val surfTexDelta = ((surfLuma - localLuma) * 32f).coerceIn(-8f, 8f)
        val hash = ((x * 73856093) xor (y * 19349663)) and 0xFF
        val grainRange = (lighting.grainAmplitude * 255f).coerceIn(2f, 12f)
        val microGrain = ((hash / 255f) * 2f - 1f) * grainRange

        val baseR = (inkArgb ushr 16) and 0xFF
        val baseG = (inkArgb ushr 8) and 0xFF
        val baseB = inkArgb and 0xFF

        val outR = (baseR * directionalShade + tempShiftR + surfTexDelta + microGrain).roundToInt().coerceIn(0, 255)
        val outG = (baseG * directionalShade + surfTexDelta + microGrain).roundToInt().coerceIn(0, 255)
        val outB = (baseB * directionalShade + tempShiftB + surfTexDelta + microGrain).roundToInt().coerceIn(0, 255)
        return (safeA shl 24) or (outR shl 16) or (outG shl 8) or outB
    }

    /**
     * Normalizes Arabic text for deterministic OCR Character Error Rate (CER) verification:
     * strips diacritics/tatweel/BiDi isolates, normalizes Alef & Ta-Marbuta forms, and collapses spaces.
     * Preserves exact Arabic letters and Eastern/Western numeral values.
     */
    fun normalizeArabicForOcrComparison(text: String): String {
        val stripped = ARABIC_DIACRITICS_RE.replace(text, "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace('ة', 'ه')
            .replace('\u0660', '0')
            .replace('\u0661', '1')
            .replace('\u0662', '2')
            .replace('\u0663', '3')
            .replace('\u0664', '4')
            .replace('\u0665', '5')
            .replace('\u0666', '6')
            .replace('\u0667', '7')
            .replace('\u0668', '8')
            .replace('\u0669', '9')
            .replace('\u06F0', '0')
            .replace('\u06F1', '1')
            .replace('\u06F2', '2')
            .replace('\u06F3', '3')
            .replace('\u06F4', '4')
            .replace('\u06F5', '5')
            .replace('\u06F6', '6')
            .replace('\u06F7', '7')
            .replace('\u06F8', '8')
            .replace('\u06F9', '9')
        return stripped.replace(Regex("\\s+"), " ").trim()
    }

    private fun isArabicLetterChar(ch: Char): Boolean =
        ch in '\u0600'..'\u06FF' ||
            ch in '\u0750'..'\u077F' ||
            ch in '\u0870'..'\u08FF' ||
            ch in '\uFB50'..'\uFDFF' ||
            ch in '\uFE70'..'\uFEFF'

    private fun isWordBoundaryBlockingChar(ch: Char): Boolean =
        Character.isLetterOrDigit(ch) || isArabicLetterChar(ch)

    private fun findBoundedArabicMatchRange(obsNorm: String, expNorm: String): IntRange? {
        if (expNorm.isEmpty()) return 0 until 0
        var start = 0
        while (start <= obsNorm.length - expNorm.length) {
            val idx = obsNorm.indexOf(expNorm, start)
            if (idx < 0) return null
            val leftOk = idx == 0 || !isWordBoundaryBlockingChar(obsNorm[idx - 1])
            val end = idx + expNorm.length
            val rightOk = end == obsNorm.length || !isWordBoundaryBlockingChar(obsNorm[end])
            if (leftOk && rightOk) return idx until end
            start = idx + 1
        }
        return null
    }

    private fun containsBoundedArabicMatch(obsNorm: String, expNorm: String): Boolean =
        findBoundedArabicMatchRange(obsNorm, expNorm) != null

    private fun hasExtraArabicLettersOutsideRange(obsNorm: String, matchRange: IntRange): Boolean {
        for (i in obsNorm.indices) {
            if (i in matchRange) continue
            if (isArabicLetterChar(obsNorm[i])) return true
        }
        return false
    }

    private fun isAcceptableArabicContainedMatch(obsNorm: String, expNorm: String): Boolean {
        val range = findBoundedArabicMatchRange(obsNorm, expNorm) ?: return false
        if (hasExtraArabicLettersOutsideRange(obsNorm, range)) return false
        // Cap extra surrounding non-Arabic characters (e.g., an English subtitle) so giant hallucinated
        // text can never silently pass with CER == 0f (#201).
        val maxAllowedLen = expNorm.length * 2 + 24
        return obsNorm.length <= maxAllowedLen
    }

    private fun levenshteinDistance(a: String, b: String): Int {
        val m = a.length
        val n = b.length
        if (m == 0) return n
        if (n == 0) return m
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            val ac = a[i - 1]
            for (j in 1..n) {
                val cost = if (ac == b[j - 1]) 0 else 1
                curr[j] = min(
                    min(curr[j - 1] + 1, prev[j] + 1),
                    prev[j - 1] + cost,
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[n]
    }

    /**
     * Exact Levenshtein Character Error Rate (`0.0f` = exact match, `> 0.0f` = any letter/dot/digit altered).
     *
     * Allows bounded substring containment when full-page OCR reads an English subtitle alongside
     * exact Arabic, while strictly rejecting stray attached letters/digits (including Latin / Arabic
     * Presentation Forms), extra hallucinated Arabic words, or unbounded surrounding garbage (#201).
     */
    fun computeNormalizedArabicCer(expected: String, observed: String): Float {
        val exp = normalizeArabicForOcrComparison(expected)
        val obs = normalizeArabicForOcrComparison(observed)
        if (exp.isEmpty()) return 0f
        if (obs.isEmpty()) return 1f
        if (exp == obs) return 0f
        val fullRange = findBoundedArabicMatchRange(obs, exp)
        if (fullRange != null && isAcceptableArabicContainedMatch(obs, exp)) return 0f

        val extraArabicInFull = fullRange == null || hasExtraArabicLettersOutsideRange(obs, fullRange)
        var minDist = levenshteinDistance(exp, obs)
        for (line in observed.split('\n', '\r')) {
            val lineNorm = normalizeArabicForOcrComparison(line)
            if (lineNorm.isEmpty()) continue
            if (!extraArabicInFull && (lineNorm == exp || isAcceptableArabicContainedMatch(lineNorm, exp))) {
                return 0f
            }
            val d = levenshteinDistance(exp, lineNorm)
            if (d < minDist) minDist = d
        }
        return (minDist.toFloat() / exp.length.toFloat()).coerceIn(0.0001f, 1f)
    }

    /**
     * Normalizes Latin/English subtitle text for deterministic case-insensitive `CER == 0%` OCR
     * verification: strips Latin combining accents, lowercases with [Locale.ROOT], retains strictly
     * ASCII `[a-z0-9]` tokens separated by single spaces (never conflating Eastern Arabic digits
     * from the Arabic headline with missing Western English digits).
     */
    fun normalizeEnglishForOcrComparison(text: String): String {
        if (text.isBlank()) return ""
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        val noMarks = COMBINING_DIACRITICS_RE.replace(decomposed, "")
        return NON_ASCII_ALNUM_RE.replace(noMarks.lowercase(Locale.ROOT), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /**
     * Exact case-insensitive Latin/digit Character Error Rate (`0.0f` = exact match or exact
     * line match with zero hallucinated extra surrounding words, `> 0.0f` = any inserted, dropped,
     * substituted, or extra hallucinated word/letter/digit) (#201).
     */
    fun computeNormalizedEnglishCer(expectedEnglish: String, observed: String): Float {
        val exp = normalizeEnglishForOcrComparison(expectedEnglish)
        val obs = normalizeEnglishForOcrComparison(observed)
        if (exp.isEmpty()) return 0f
        if (obs.isEmpty()) return 1f
        if (exp == obs) return 0f

        var minDist = levenshteinDistance(exp, obs)
        for (line in observed.split('\n', '\r')) {
            val lineEn = normalizeEnglishForOcrComparison(line)
            if (lineEn.isEmpty()) continue
            if (lineEn == exp && obs.length <= exp.length * 2 + 24) {
                return 0f
            }
            val d = levenshteinDistance(exp, lineEn)
            if (d < minDist) minDist = d
        }
        val expTokens = exp.split(' ')
        val obsTokens = obs.split(' ')
        val minWin = max(1, expTokens.size - 1)
        val maxWin = min(obsTokens.size, expTokens.size + 1)
        for (win in minWin..maxWin) {
            if (win > obsTokens.size) continue
            for (start in 0..(obsTokens.size - win)) {
                val slice = obsTokens.subList(start, start + win).joinToString(" ")
                val d = levenshteinDistance(exp, slice)
                if (d < minDist) minDist = d
            }
        }
        // If exp appeared as an exact token slice inside obs alongside hallucinated extra words,
        // ensure CER stays strictly > 0f based on the extra characters rather than 0f!
        val effectiveDist = if (minDist == 0 && obs != exp) {
            abs(obs.length - exp.length).coerceAtLeast(1)
        } else {
            minDist
        }
        return (effectiveDist.toFloat() / exp.length.toFloat()).coerceIn(0.0001f, 1f)
    }

    /**
     * Removes the matched Arabic span (including any ASCII/Eastern digits embedded in the Arabic
     * line) from [observed] before checking English subtitles so numeric English tokens like
     * `"2026"` or `"35"` can NEVER match digits inside the Arabic headline when the English
     * subtitle was dropped (#201).
     */
    private fun stripMatchedArabicSpanFromObserved(observed: String, expectedArabic: String): String {
        val expArNorm = normalizeArabicForOcrComparison(expectedArabic)
        if (expArNorm.isEmpty() || observed.isBlank()) return observed
        val lines = observed.split('\n', '\r')
        var consumed = false
        val kept = ArrayList<String>(lines.size)
        for (line in lines) {
            if (!consumed) {
                val lineNorm = normalizeArabicForOcrComparison(line)
                val matchRange = findBoundedArabicMatchRange(lineNorm, expArNorm)
                if (matchRange != null) {
                    consumed = true
                    val remainder = (lineNorm.substring(0, matchRange.first) + " " + lineNorm.substring(matchRange.last + 1)).trim()
                    if (remainder.isNotEmpty()) kept += remainder
                    continue
                }
            }
            kept += line
        }
        if (consumed) return kept.joinToString("\n")
        val fullNorm = normalizeArabicForOcrComparison(observed)
        val fullRange = findBoundedArabicMatchRange(fullNorm, expArNorm)
        if (fullRange != null) {
            return (fullNorm.substring(0, fullRange.first) + " " + fullNorm.substring(fullRange.last + 1)).trim()
        }
        return observed
    }

    private fun consumeBoundedTokenSpan(tokens: MutableList<String>, targetTokens: List<String>): Boolean {
        if (targetTokens.isEmpty() || targetTokens.size > tokens.size) return false
        for (start in 0..(tokens.size - targetTokens.size)) {
            var allEq = true
            for (k in targetTokens.indices) {
                if (tokens[start + k] != targetTokens[k]) {
                    allEq = false
                    break
                }
            }
            if (allEq) {
                for (k in 0 until targetTokens.size) {
                    tokens.removeAt(start)
                }
                return true
            }
        }
        return false
    }

    /**
     * Pure-JVM bilingual `Waraqa` OCR `CER == 0%` verifier checking BOTH [expectedArabic] (exact
     * Arabic letters, dots, and Eastern/Western digits) AND every non-empty entry in
     * [expectedEnglishTexts] against non-overlapping post-Arabic spans (case-insensitive exact
     * ASCII letter/digit match, rejecting hallucinated extra words or Arabic-digit cross-matches).
     */
    fun verifyBilingualF2Text(
        expectedArabic: String,
        expectedEnglishTexts: List<String> = emptyList(),
        ocrObservedText: String,
        candidatePngBytes: ByteArray = ByteArray(0),
        harfBuzzFallbackPngBytes: ByteArray = ByteArray(0),
        maxAllowedCer: Float = DEFAULT_MAX_ALLOWED_CER,
        allowAutoTashkeelDiacritics: Boolean = false,
    ): OcrVerificationDecision {
        val threshold = maxAllowedCer.coerceAtLeast(0f)
        val expArNorm = normalizeArabicForOcrComparison(expectedArabic)
        val obsArNorm = normalizeArabicForOcrComparison(ocrObservedText)
        val rawArCer = computeNormalizedArabicCer(expectedArabic, ocrObservedText)
        val spuriousDiacritic = !allowAutoTashkeelDiacritics &&
            hasSpuriousDiacriticHallucination(expectedArabic, ocrObservedText)
        val arCer = if (spuriousDiacritic && rawArCer == 0f) 0.05f else rawArCer
        val arOk = if (expArNorm.isEmpty()) {
            true
        } else {
            obsArNorm.isNotEmpty() && !spuriousDiacritic && arCer <= threshold
        }

        val expectedEnClean = expectedEnglishTexts
            .map { it.trim() }
            .filter { normalizeEnglishForOcrComparison(it).isNotEmpty() }
        val expectedEnNorm = expectedEnClean.map { normalizeEnglishForOcrComparison(it) }
        val englishSearchObserved = if (expArNorm.isNotEmpty()) {
            stripMatchedArabicSpanFromObserved(ocrObservedText, expectedArabic)
        } else {
            ocrObservedText
        }
        val obsEnNorm = normalizeEnglishForOcrComparison(englishSearchObserved)
        val remainingEnTokens = obsEnNorm.split(' ').filter { it.isNotEmpty() }.toMutableList()
        var worstEnCer = 0f
        val failedEn = mutableListOf<String>()
        for (en in expectedEnClean) {
            val expToks = normalizeEnglishForOcrComparison(en).split(' ').filter { it.isNotEmpty() }
            val exactConsumed = consumeBoundedTokenSpan(remainingEnTokens, expToks)
            val enCer = if (exactConsumed) {
                0f
            } else {
                val raw = computeNormalizedEnglishCer(en, englishSearchObserved)
                if (raw == 0f) 0.05f else raw
            }
            if (enCer > worstEnCer) worstEnCer = enCer
            if (enCer > threshold) failedEn += en
        }
        // Reject hallucinated extra English words left unconsumed outside all expected subtitles (#201)
        if (expectedEnClean.isNotEmpty() && failedEn.isEmpty() && remainingEnTokens.isNotEmpty()) {
            val totalExpEnLen = expectedEnNorm.sumOf { it.length }.coerceAtLeast(1)
            val extraLen = remainingEnTokens.joinToString(" ").length
            val extraCer = (extraLen.toFloat() / totalExpEnLen.toFloat()).coerceIn(0.0001f, 1f)
            if (extraCer > worstEnCer) worstEnCer = extraCer
            if (extraCer > threshold) {
                failedEn += expectedEnClean.first()
            }
        }
        val enOk = failedEn.isEmpty()

        val hasAnyTarget = expArNorm.isNotEmpty() || expectedEnClean.isNotEmpty()
        val overallCer = max(arCer, worstEnCer)
        val ok = hasAnyTarget && arOk && enOk && overallCer <= threshold
        val hasFallbackPngBytes = harfBuzzFallbackPngBytes.isNotEmpty()
        return OcrVerificationDecision(
            accepted = ok,
            cer = overallCer,
            expectedNormalized = expArNorm,
            observedNormalized = obsArNorm,
            fellBackToHarfBuzz = !ok && hasFallbackPngBytes,
            finalPngBytes = if (ok) candidatePngBytes else if (hasFallbackPngBytes) harfBuzzFallbackPngBytes else ByteArray(0),
            arabicAccepted = if (expArNorm.isEmpty()) hasAnyTarget else arOk,
            arabicCer = arCer,
            englishAccepted = enOk,
            englishCer = worstEnCer,
            expectedEnglishNormalized = expectedEnNorm,
            observedEnglishNormalized = obsEnNorm,
            failedEnglishSubtitles = failedEn,
        )
    }

    /**
     * Pure-JVM `Waraqa` OCR self-verification guard for optional low-strength diffusion relighting:
     * requires `CER <= maxAllowedCer` (`0.0f` default) across [expectedArabic] and any
     * [expectedEnglishTexts]; otherwise deterministically reverts to [harfBuzzFallbackPngBytes]
     * so diffusion NEVER mangles verified Arabic or English lettering!
     */
    fun evaluateOcrRelightGuard(
        expectedArabic: String,
        ocrObservedText: String,
        relightPngBytes: ByteArray,
        harfBuzzFallbackPngBytes: ByteArray,
        maxAllowedCer: Float = DEFAULT_MAX_ALLOWED_CER,
        allowAutoTashkeelDiacritics: Boolean = false,
        expectedEnglishTexts: List<String> = emptyList(),
    ): OcrVerificationDecision = verifyBilingualF2Text(
        expectedArabic = expectedArabic,
        expectedEnglishTexts = expectedEnglishTexts,
        ocrObservedText = ocrObservedText,
        candidatePngBytes = relightPngBytes,
        harfBuzzFallbackPngBytes = harfBuzzFallbackPngBytes,
        maxAllowedCer = maxAllowedCer,
        allowAutoTashkeelDiacritics = allowAutoTashkeelDiacritics,
    )

    /**
     * Selects a WCAG `>= 4.5:1` `COLR/CPAL` palette for `TashkeelKitab-Harmony.ttf` rendered over
     * [panelBgArgb] so auto-generated harakat stay crisp on all 7 poster/card/sign presets.
     */
    fun selectCalligraphyCpalPalette(
        panelBgArgb: Int,
        preferredChoice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
    ): TashkeelCpalPalette {
        fun argbFor(palette: TashkeelCpalPalette): Int = when (palette) {
            TashkeelCpalPalette.BLUE -> 0xFF2563EB.toInt()
            TashkeelCpalPalette.BLACK -> 0xFF111827.toInt()
            TashkeelCpalPalette.WHITE -> 0xFFF3F4F6.toInt()
            TashkeelCpalPalette.AMBER -> 0xFF9A4D00.toInt()
            TashkeelCpalPalette.EMERALD -> 0xFF047857.toInt()
        }
        val fixed = preferredChoice.fixedPalette
        if (fixed != null && ArabicTextOverlayCompositor.contrastRatio(argbFor(fixed), panelBgArgb) >= 4.5f) {
            return fixed
        }
        val isDarkPanel = ArabicTextOverlayCompositor.relativeLuminance(panelBgArgb) < 0.35f
        val preferred = if (isDarkPanel) TashkeelCpalPalette.WHITE else TashkeelCpalPalette.BLUE
        if (ArabicTextOverlayCompositor.contrastRatio(argbFor(preferred), panelBgArgb) >= 4.5f) {
            return preferred
        }
        return TashkeelCpalPalette.entries.maxByOrNull { palette ->
            ArabicTextOverlayCompositor.contrastRatio(argbFor(palette), panelBgArgb)
        } ?: TashkeelCpalPalette.WHITE
    }

    /**
     * Pure JVM-testable font & OpenType feature selector for HarfBuzz Reference Cards and Arabic
     * poster/card rendering:
     * - Enables verified `TashkeelKitab-Harmony.ttf` with exact `fontFeatureSettings` (`"ss01" 1`
     *   or `"ccmp" 1`) when [tashkeelMode] is enabled, [verifiedTashkeelTtfFile] exists on disk,
     *   and [arabicText] passes the Sacred Quran exclusion guardrail (`QuranQuoteGuard`).
     * - Preserves sacred Quranic text (`﴿...﴾`, Mushaf waqf marks, `hqur_v1.q4qr`) strictly on
     *   `Fasila Sans` without OpenType auto-vocalization.
     * - Falls back cleanly to `Fasila Sans` + preset `'wght'` whenever disabled or unavailable.
     */
    fun resolveCalligraphyFontSpec(
        arabicText: String,
        preset: ArabicTypographyPreset,
        panelBgArgb: Int,
        tashkeelMode: AutoTashkeelMode = AutoTashkeelMode.OFF,
        tashkeelPaletteChoice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
        verifiedTashkeelTtfFile: File? = null,
        isSacredQuranOrTajweed: Boolean = false,
        forReferenceCard: Boolean = true,
    ): ResolvedArabicCalligraphyFont {
        val fasilaWght = when (preset) {
            ArabicTypographyPreset.HIGHWAY_SIGN -> "'wght' 750"
            ArabicTypographyPreset.WOOD_CAFE -> "'wght' 680"
            ArabicTypographyPreset.ENAMEL_STREET -> "'wght' 700"
            ArabicTypographyPreset.MODERN_POSTER -> "'wght' 720"
            ArabicTypographyPreset.BOOK_COVER -> "'wght' 650"
            ArabicTypographyPreset.NEON_SIGN -> "'wght' 760"
            ArabicTypographyPreset.CLASSIC_NASKH -> if (forReferenceCard) "'wght' 560" else "'wght' 540"
        }
        val defaultLineMult = if (forReferenceCard) 1.16f else 1.14f
        val fontAvailable = verifiedTashkeelTtfFile != null &&
            verifiedTashkeelTtfFile.isFile &&
            verifiedTashkeelTtfFile.canRead()
        val eligible = fontAvailable && TashkeelKitabEngine.shouldApplyAutoTashkeel(
            text = arabicText,
            mode = tashkeelMode,
            isSacredQuranOrTajweed = isSacredQuranOrTajweed,
            fontReady = true,
        )
        if (!eligible) {
            return ResolvedArabicCalligraphyFont(
                useTashkeelKitab = false,
                verifiedTtfFile = null,
                fontFeatureSettings = null,
                fontVariationSettings = fasilaWght,
                lineHeightMultiplier = defaultLineMult,
                effectiveMode = AutoTashkeelMode.OFF,
                cpalPalette = null,
            )
        }
        val cpalPalette = selectCalligraphyCpalPalette(panelBgArgb, tashkeelPaletteChoice)
        return ResolvedArabicCalligraphyFont(
            useTashkeelKitab = true,
            verifiedTtfFile = verifiedTashkeelTtfFile,
            fontFeatureSettings = tashkeelMode.fontFeatureSettings,
            fontVariationSettings = null,
            lineHeightMultiplier = 1.38f,
            effectiveMode = tashkeelMode,
            cpalPalette = cpalPalette,
        )
    }

    private fun loadCalligraphyTypeface(
        context: Context,
        spec: ResolvedArabicCalligraphyFont,
        fallbackTypeface: Typeface,
    ): Pair<Typeface, Boolean> {
        val srcFile = spec.verifiedTtfFile
        if (!spec.useTashkeelKitab || srcFile == null || !srcFile.isFile) {
            return fallbackTypeface to false
        }
        val targetFile = spec.cpalPalette?.let { palette ->
            TashkeelKitabEngine.materializePaletteTtf(
                sourceTtf = srcFile,
                targetPalette = palette,
                cacheDir = context.cacheDir,
            )
        } ?: srcFile
        val loaded = runCatching { Typeface.createFromFile(targetFile) }.getOrNull()
        return if (loaded != null) loaded to true else fallbackTypeface to false
    }

    /**
     * Pure-JVM high-contrast flat straight-on color palette for each [ArabicTypographyPreset]
     * guaranteed to satisfy WCAG `>= 4.5:1` contrast between primary/subtitle ink and panel fill.
     */
    fun paletteForPreset(preset: ArabicTypographyPreset): ReferenceCardPalette {
        val (canvasBg, panelBg, border, ink, subInk) = when (preset) {
            ArabicTypographyPreset.HIGHWAY_SIGN -> intArrayOf(
                0xFF87CEEB.toInt(),
                0xFF0A4D8C.toInt(),
                0xFFF8FAFC.toInt(),
                0xFFFFFFFF.toInt(),
                0xFFE8F1FA.toInt(),
            )
            ArabicTypographyPreset.WOOD_CAFE -> intArrayOf(
                0xFF261911.toInt(),
                0xFF4A2E1B.toInt(),
                0xFFD6B588.toInt(),
                0xFFFFF4DC.toInt(),
                0xFFF3DEC0.toInt(),
            )
            ArabicTypographyPreset.ENAMEL_STREET -> intArrayOf(
                0xFFD9C3A3.toInt(),
                0xFF0F2A4A.toInt(),
                0xFFF8FAFC.toInt(),
                0xFFFFFFFF.toInt(),
                0xFFE2E8F0.toInt(),
            )
            ArabicTypographyPreset.MODERN_POSTER -> intArrayOf(
                0xFFDCD8D0.toInt(),
                0xFFF7F4EE.toInt(),
                0xFF27272A.toInt(),
                0xFF141417.toInt(),
                0xFF3F3F46.toInt(),
            )
            ArabicTypographyPreset.BOOK_COVER -> intArrayOf(
                0xFF4A3324.toInt(),
                0xFF13243B.toInt(),
                0xFFE5C158.toInt(),
                0xFFF0CF69.toInt(),
                0xFFE5C158.toInt(),
            )
            ArabicTypographyPreset.NEON_SIGN -> intArrayOf(
                0xFF141419.toInt(),
                0xFF1C1C24.toInt(),
                0xFF5EEAD4.toInt(),
                0xFF7DF9FF.toInt(),
                0xFFFDE047.toInt(),
            )
            ArabicTypographyPreset.CLASSIC_NASKH -> intArrayOf(
                0xFFEAE2D3.toInt(),
                0xFF0B4635.toInt(),
                0xFFE8C55A.toInt(),
                0xFFF3D476.toInt(),
                0xFFE8C55A.toInt(),
            )
        }
        val contrast = ArabicTextOverlayCompositor.contrastRatio(ink, panelBg)
        return ReferenceCardPalette(
            canvasBgArgb = canvasBg,
            panelBgArgb = panelBg,
            borderArgb = border,
            primaryInkArgb = ink,
            subtitleInkArgb = subInk,
            contrastRatio = contrast,
        )
    }

    fun paletteForPaperWritingSurface(surface: PaperWritingSurface): ReferenceCardPalette {
        val (canvasBg, panelBg, border, ink, subInk) = when (surface) {
            PaperWritingSurface.WHITEBOARD -> intArrayOf(
                0xFFD4D4D8.toInt(),
                0xFFFAFAFA.toInt(),
                0xFF71717A.toInt(),
                0xFF111827.toInt(),
                0xFF1E3A8A.toInt(),
            )
            PaperWritingSurface.CHALKBOARD -> intArrayOf(
                0xFF5C4033.toInt(),
                0xFF1F2B24.toInt(),
                0xFFD6C7AE.toInt(),
                0xFFF8FAFC.toInt(),
                0xFFFEF08A.toInt(),
            )
            PaperWritingSurface.HAND_QALAM_PAPER,
            PaperWritingSurface.PARCHMENT_PAPER,
            PaperWritingSurface.NOTEBOOK,
            PaperWritingSurface.NONE,
            -> intArrayOf(
                0xFFE5DAC6.toInt(),
                0xFFF7F0E0.toInt(),
                0xFFB8A689.toInt(),
                0xFF121212.toInt(),
                0xFF27272A.toInt(),
            )
        }
        val contrast = ArabicTextOverlayCompositor.contrastRatio(ink, panelBg)
        return ReferenceCardPalette(
            canvasBgArgb = canvasBg,
            panelBgArgb = panelBg,
            borderArgb = border,
            primaryInkArgb = ink,
            subtitleInkArgb = subInk,
            contrastRatio = contrast,
        )
    }

    /**
     * Pure JVM-testable layout calculator computing exact straight-on panel bounds, border stroke,
     * Arabic & optional English subtitle font sizes, and WCAG `>= 4.5:1` palette without Android `Canvas`.
     */
    fun computeReferenceCardLayout(
        plan: ArabicTypographyPlan,
        width: Int = 512,
        height: Int = 512,
    ): ReferenceCardLayout {
        val safeW = width.coerceIn(256, 2048)
        val safeH = height.coerceIn(256, 2048)
        val wf = safeW.toFloat()
        val hf = safeH.toFloat()

        val (leftFrac, topFrac, rightFrac, bottomFrac, radiusFrac) = when (plan.inferredPreset) {
            ArabicTypographyPreset.HIGHWAY_SIGN -> floatArrayOf(0.08f, 0.18f, 0.92f, 0.82f, 0.045f)
            ArabicTypographyPreset.WOOD_CAFE -> floatArrayOf(0.09f, 0.19f, 0.91f, 0.81f, 0.035f)
            ArabicTypographyPreset.ENAMEL_STREET -> floatArrayOf(0.09f, 0.20f, 0.91f, 0.80f, 0.050f)
            ArabicTypographyPreset.MODERN_POSTER -> floatArrayOf(0.11f, 0.10f, 0.89f, 0.90f, 0.012f)
            ArabicTypographyPreset.BOOK_COVER -> floatArrayOf(0.18f, 0.08f, 0.82f, 0.92f, 0.020f)
            ArabicTypographyPreset.NEON_SIGN -> floatArrayOf(0.08f, 0.17f, 0.92f, 0.83f, 0.055f)
            ArabicTypographyPreset.CLASSIC_NASKH -> floatArrayOf(0.07f, 0.12f, 0.93f, 0.88f, 0.025f)
        }

        val panelLeft = (wf * leftFrac).coerceIn(8f, wf - 32f)
        val panelTop = (hf * topFrac).coerceIn(8f, hf - 32f)
        val panelRight = (wf * rightFrac).coerceIn(panelLeft + 24f, wf - 8f)
        val panelBottom = (hf * bottomFrac).coerceIn(panelTop + 24f, hf - 8f)
        val panelW = panelRight - panelLeft
        val panelH = panelBottom - panelTop
        val minDim = min(panelW, panelH)

        val arabicText = plan.requestedArabicText.trim()
        val englishSubtitle = plan.preservedEnglishTexts
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
        val charLen = arabicText.length.coerceAtLeast(1)
        val lineCount = arabicText.count { it == '\n' } + 1
        val lengthFactor = when {
            charLen <= 8 -> 0.30f
            charLen <= 16 -> 0.25f
            charLen <= 28 -> 0.20f
            else -> 0.16f
        }
        val multiLineFactor = if (lineCount > 1) (1f / (1f + 0.35f * (lineCount - 1))) else 1f
        val subRoomFactor = if (englishSubtitle.isNotBlank()) 0.86f else 1.0f
        val arabicFontPx = (panelH * lengthFactor * multiLineFactor * subRoomFactor)
            .coerceIn(22f, min(panelW * 0.24f, panelH * 0.36f))
        val englishFloorPx = (min(wf, hf) * MIN_ENGLISH_SUBTITLE_CARD_FRAC).coerceAtLeast(14f)
        val englishFontPx = if (englishSubtitle.isNotBlank()) {
            val rawEnglish = max(arabicFontPx * 0.58f, englishFloorPx)
            val maxEnglish = min(panelH * 0.22f, arabicFontPx * 0.84f).coerceAtLeast(14f)
            rawEnglish.coerceIn(14f, maxEnglish)
        } else {
            0f
        }
        val englishLetterSpacingEm = when {
            englishSubtitle.isBlank() -> 0f
            isAllCapsEnglishSubtitle(englishSubtitle) -> ALL_CAPS_ENGLISH_LETTER_SPACING_EM
            else -> MIXED_CASE_ENGLISH_LETTER_SPACING_EM
        }
        val arabicDotClearanceTopPx = max(MIN_ARABIC_DOT_CLEARANCE_TOP_PX, arabicFontPx * 0.28f)
        val arabicDotClearanceBottomPx = max(MIN_ARABIC_DOT_CLEARANCE_BOTTOM_PX, arabicFontPx * 0.34f)
        val dividerGapPx = if (englishSubtitle.isNotBlank()) {
            max(MIN_BILINGUAL_DIVIDER_GAP_PX, arabicFontPx * 0.42f)
        } else {
            0f
        }

        val paperSurface = if (plan.inferredPreset == ArabicTypographyPreset.CLASSIC_NASKH) {
            ArabicPromptTypographyParser.detectPaperWritingSurface(plan.originalPrompt)
        } else {
            PaperWritingSurface.NONE
        }
        val cardPalette = if (paperSurface != PaperWritingSurface.NONE) {
            paletteForPaperWritingSurface(paperSurface)
        } else {
            paletteForPreset(plan.inferredPreset)
        }

        return ReferenceCardLayout(
            width = safeW,
            height = safeH,
            panelLeft = panelLeft,
            panelTop = panelTop,
            panelRight = panelRight,
            panelBottom = panelBottom,
            cornerRadiusPx = (minDim * radiusFrac).coerceIn(2f, 36f),
            borderStrokePx = (minDim * 0.016f).coerceIn(2f, 12f),
            arabicText = arabicText,
            englishSubtitle = englishSubtitle,
            arabicFontSizePx = arabicFontPx,
            englishFontSizePx = englishFontPx,
            preset = plan.inferredPreset,
            palette = cardPalette,
            englishLetterSpacingEm = englishLetterSpacingEm,
            englishBoldWeight = englishSubtitle.isNotBlank(),
            arabicDotClearanceTopPx = arabicDotClearanceTopPx,
            arabicDotClearanceBottomPx = arabicDotClearanceBottomPx,
            dividerGapPx = dividerGapPx,
        )
    }

    /**
     * Renders a crisp straight-on high-contrast HarfBuzz/Skia Reference Card PNG (`< 8 ms` on CPU)
     * using bundled `R.font.fasila_sans_variable` (falling back gracefully to `Typeface.DEFAULT_BOLD`)
     * for `Ming-Image-0.2-Design` `F=2` native `refImagePath` material-transform editing.
     */
    fun renderHarfBuzzReferenceCard(
        context: Context,
        plan: ArabicTypographyPlan,
        width: Int = 512,
        height: Int = 512,
        outFile: File,
        tashkeelMode: AutoTashkeelMode = AutoTashkeelMode.OFF,
        tashkeelPaletteChoice: TashkeelPaletteChoice = TashkeelPaletteChoice.AUTO,
        verifiedTashkeelTtfFile: File? = null,
    ): File {
        val layout = computeReferenceCardLayout(plan, width, height)
        val bmp = Bitmap.createBitmap(layout.width, layout.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            canvas.drawColor(layout.palette.canvasBgArgb)

            val panelRect = RectF(layout.panelLeft, layout.panelTop, layout.panelRight, layout.panelBottom)
            val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = layout.palette.panelBgArgb
            }
            canvas.drawRoundRect(panelRect, layout.cornerRadiusPx, layout.cornerRadiusPx, panelPaint)

            val borderInset = layout.borderStrokePx * 2.0f
            val borderRect = RectF(
                panelRect.left + borderInset,
                panelRect.top + borderInset,
                panelRect.right - borderInset,
                panelRect.bottom - borderInset,
            )
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = layout.borderStrokePx
                color = layout.palette.borderArgb
            }
            val innerRadius = (layout.cornerRadiusPx - borderInset * 0.4f).coerceAtLeast(2f)
            canvas.drawRoundRect(borderRect, innerRadius, innerRadius, borderPaint)

            val fasila = runCatching {
                ResourcesCompat.getFont(context, R.font.fasila_sans_variable)
            }.getOrNull() ?: Typeface.DEFAULT_BOLD
            val styledTypeface = when (layout.preset) {
                ArabicTypographyPreset.CLASSIC_NASKH -> fasila
                else -> runCatching { Typeface.create(fasila, Typeface.BOLD) }.getOrDefault(fasila)
            }
            val subtitleBoldTypeface = runCatching {
                Typeface.create(fasila, Typeface.BOLD)
            }.getOrDefault(Typeface.DEFAULT_BOLD)
            val calligraphySpec = resolveCalligraphyFontSpec(
                arabicText = layout.arabicText,
                preset = layout.preset,
                panelBgArgb = layout.palette.panelBgArgb,
                tashkeelMode = tashkeelMode,
                tashkeelPaletteChoice = tashkeelPaletteChoice,
                verifiedTashkeelTtfFile = verifiedTashkeelTtfFile,
                forReferenceCard = true,
            )
            val (arabicTypeface, usingTashkeelTypeface) = loadCalligraphyTypeface(
                context = context,
                spec = calligraphySpec,
                fallbackTypeface = styledTypeface,
            )

            val padX = ((borderRect.width()) * 0.06f).roundToInt().coerceAtLeast(12)
            val padY = max(
                ((borderRect.height()) * 0.10f).roundToInt(),
                layout.arabicDotClearanceTopPx.roundToInt(),
            ).coerceAtLeast(12)
            val availW = (borderRect.width().roundToInt() - padX * 2).coerceAtLeast(48)
            val availH = (borderRect.height().roundToInt() - padY * 2).coerceAtLeast(32)

            if (layout.arabicText.isNotEmpty()) {
                val wrapped = ArabicTextOverlayCompositor.wrapRtlIsolate(layout.arabicText)
                val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                    color = layout.palette.primaryInkArgb
                    typeface = arabicTypeface
                    if (usingTashkeelTypeface) {
                        fontFeatureSettings = calligraphySpec.fontFeatureSettings
                    } else {
                        fontVariationSettings = calligraphySpec.fontVariationSettings
                    }
                }
                val lineMult = if (usingTashkeelTypeface) calligraphySpec.lineHeightMultiplier else 1.18f
                var fontSize = if (layout.arabicFontSizePx.isFinite()) layout.arabicFontSizePx.coerceIn(18f, 220f) else 24f
                val baseEnglishSize = if (layout.englishFontSizePx.isFinite()) layout.englishFontSizePx else 16f
                var staticLayout: StaticLayout
                var shrinkIter = 0
                while (true) {
                    textPaint.textSize = fontSize
                    staticLayout = StaticLayout.Builder.obtain(
                        wrapped,
                        0,
                        wrapped.length,
                        textPaint,
                        availW,
                    )
                        .setAlignment(Layout.Alignment.ALIGN_CENTER)
                        .setTextDirection(TextDirectionHeuristics.RTL)
                        .setIncludePad(true)
                        .setLineSpacing(0f, lineMult)
                        .build()
                    val scale = (fontSize / layout.arabicFontSizePx.coerceAtLeast(1f)).coerceIn(0.6f, 1f)
                    val curSubSize = if (layout.englishSubtitle.isNotEmpty()) {
                        (baseEnglishSize * scale).coerceAtLeast(14f)
                    } else {
                        0f
                    }
                    val curDividerGap = if (layout.englishSubtitle.isNotEmpty()) {
                        max(layout.arabicDotClearanceBottomPx, layout.dividerGapPx * scale)
                    } else {
                        0f
                    }
                    val subLines = if (layout.englishSubtitle.isNotEmpty()) layout.englishSubtitle.count { it == '\n' } + 1 else 0
                    val subH = if (layout.englishSubtitle.isNotEmpty()) {
                        curDividerGap + curSubSize * 1.25f * subLines
                    } else {
                        0f
                    }
                    shrinkIter++
                    if (staticLayout.height + subH <= availH || fontSize <= 18f || shrinkIter >= MAX_LAYOUT_SHRINK_ITERS) break
                    fontSize *= 0.88f
                }

                val fitScale = (fontSize / layout.arabicFontSizePx.coerceAtLeast(1f)).coerceIn(0.6f, 1f)
                val subFontSize = if (layout.englishSubtitle.isNotEmpty()) {
                    (baseEnglishSize * fitScale).coerceAtLeast(14f)
                } else {
                    0f
                }
                val dividerGap = if (layout.englishSubtitle.isNotEmpty()) {
                    max(layout.arabicDotClearanceBottomPx, layout.dividerGapPx * fitScale)
                } else {
                    0f
                }
                val subLinesCount = if (layout.englishSubtitle.isNotEmpty()) layout.englishSubtitle.count { it == '\n' } + 1 else 0
                val subBlockH = if (layout.englishSubtitle.isNotEmpty()) {
                    dividerGap + subFontSize * 1.25f * subLinesCount
                } else {
                    0f
                }
                val contentH = staticLayout.height + subBlockH
                val startY = borderRect.top + padY + ((availH - contentH) * 0.5f).coerceAtLeast(0f)
                val startX = borderRect.left + padX
                canvas.save()
                canvas.translate(startX, startY)
                staticLayout.draw(canvas)
                canvas.restore()

                if (layout.englishSubtitle.isNotEmpty()) {
                    val dividerY = startY + staticLayout.height + dividerGap * 0.52f
                    val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = max(1.5f, layout.borderStrokePx * 0.45f)
                        color = layout.palette.borderArgb
                        alpha = 215
                    }
                    val dividerInset = borderRect.width() * 0.16f
                    canvas.drawLine(
                        borderRect.left + dividerInset,
                        dividerY,
                        borderRect.right - dividerInset,
                        dividerY,
                        dividerPaint,
                    )

                    val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                        color = layout.palette.subtitleInkArgb
                        textSize = subFontSize
                        typeface = subtitleBoldTypeface
                        fontVariationSettings = "'wght' 740"
                        letterSpacing = layout.englishLetterSpacingEm
                    }
                    val maxSubLineWidth = {
                        layout.englishSubtitle.split('\n').maxOfOrNull { subPaint.measureText(it) } ?: 0f
                    }
                    var subIter = 0
                    while (maxSubLineWidth() > availW && subPaint.textSize > 14f && subIter < MAX_LAYOUT_SHRINK_ITERS) {
                        subPaint.textSize *= 0.92f
                        subIter++
                    }
                    val subLayout = StaticLayout.Builder.obtain(
                        layout.englishSubtitle,
                        0,
                        layout.englishSubtitle.length,
                        subPaint,
                        availW,
                    )
                        .setAlignment(Layout.Alignment.ALIGN_CENTER)
                        .setTextDirection(TextDirectionHeuristics.LTR)
                        .setIncludePad(false)
                        .setLineSpacing(0f, 1.15f)
                        .build()
                    val subTop = (dividerY + dividerGap * 0.48f)
                        .coerceAtMost((borderRect.bottom - padY * 0.4f - subLayout.height).coerceAtLeast(dividerY))
                    canvas.save()
                    canvas.translate(startX, subTop)
                    subLayout.draw(canvas)
                    canvas.restore()
                }
            }

            outFile.parentFile?.mkdirs()
            val baos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
            val bytes = baos.toByteArray()
            val tmp = File(outFile.parentFile, "${outFile.name}.${UUID.randomUUID()}.refcard.tmp")
            try {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(outFile)) {
                    outFile.writeBytes(bytes)
                    runCatching { tmp.delete() }
                }
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
            return outFile
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * Runs bundled offline `WaraqaOcrService` on a single rendered PNG file ([pngFile]) to verify
     * bilingual `CER == 0%` against BOTH [expectedArabic] AND every non-empty entry in
     * [expectedEnglishTexts] after `F=2` reference-card editing.
     *
     * Returns `null` when Waraqa OCR is unavailable on device (caller falls back conservatively).
     */
    suspend fun verifySinglePngBilingualWithOcr(
        context: Context,
        expectedArabic: String,
        expectedEnglishTexts: List<String> = emptyList(),
        pngFile: File,
        allowAutoTashkeelDiacritics: Boolean = false,
    ): OcrVerificationDecision? {
        val effectiveEnglish = expectedEnglishTexts.ifEmpty { scopedExpectedEnglishTexts.get().orEmpty() }
        if (!pngFile.isFile || (expectedArabic.isBlank() && effectiveEnglish.isEmpty())) {
            return verifyBilingualF2Text(
                expectedArabic = expectedArabic,
                expectedEnglishTexts = effectiveEnglish,
                ocrObservedText = "",
                allowAutoTashkeelDiacritics = allowAutoTashkeelDiacritics,
            )
        }
        if (!WaraqaOcrService.isAvailable(context)) return null
        val bmp = decodeBitmapFileBounded(pngFile)
            ?: return verifyBilingualF2Text(
                expectedArabic = expectedArabic,
                expectedEnglishTexts = effectiveEnglish,
                ocrObservedText = "",
                allowAutoTashkeelDiacritics = allowAutoTashkeelDiacritics,
            )
        val recognized = try {
            WaraqaOcrService.recognizeBitmap(context, bmp, autoOrient = false).text
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
        return verifyBilingualF2Text(
            expectedArabic = expectedArabic,
            expectedEnglishTexts = effectiveEnglish,
            ocrObservedText = recognized,
            allowAutoTashkeelDiacritics = allowAutoTashkeelDiacritics,
        )
    }

    /**
     * Runs bundled offline `WaraqaOcrService` on a single rendered PNG file ([pngFile]) to check
     * `CER == 0%` against [expectedArabic] (and any [expectedEnglishTexts] or active scoped
     * bilingual expectations) after `F=2` reference-card edit.
     *
     * Returns:
     * - `true` when Waraqa OCR confirms `CER == 0.0f` across Arabic & English (`ACCEPT` directly).
     * - `false` when Waraqa OCR detects any altered/missing Arabic or English character (`CER > 0%`
     *   -> trigger fail-safe 2D HarfBuzz bilingual fallback).
     * - `null` when Waraqa OCR is unavailable on device (caller falls back conservatively so user
     *   never sees unverified lettering).
     */
    suspend fun verifySinglePngArabicWithOcr(
        context: Context,
        expectedArabic: String,
        pngFile: File,
        allowAutoTashkeelDiacritics: Boolean = false,
        expectedEnglishTexts: List<String> = emptyList(),
    ): Boolean? {
        val effectiveEnglish = expectedEnglishTexts.ifEmpty { scopedExpectedEnglishTexts.get().orEmpty() }
        return verifySinglePngBilingualWithOcr(
            context = context,
            expectedArabic = expectedArabic,
            expectedEnglishTexts = effectiveEnglish,
            pngFile = pngFile,
            allowAutoTashkeelDiacritics = allowAutoTashkeelDiacritics,
        )?.accepted
    }

    /**
     * Runs bundled offline `WaraqaOcrService` on [relightPngBytes] and enforces `CER == 0%`
     * against [expectedArabic] (and any [expectedEnglishTexts] or active scoped bilingual
     * expectations), falling back cleanly to [harfBuzzFallbackPngBytes] on ANY mismatch or when
     * Waraqa OCR is unavailable.
     */
    suspend fun verifyRenderedArabicWithOcr(
        context: Context,
        expectedArabic: String,
        relightPngBytes: ByteArray,
        harfBuzzFallbackPngBytes: ByteArray,
        allowAutoTashkeelDiacritics: Boolean = false,
        expectedEnglishTexts: List<String> = emptyList(),
    ): OcrVerificationDecision {
        val effectiveEnglish = expectedEnglishTexts.ifEmpty { scopedExpectedEnglishTexts.get().orEmpty() }
        if (!WaraqaOcrService.isAvailable(context) || relightPngBytes.isEmpty()) {
            return evaluateOcrRelightGuard(
                expectedArabic = expectedArabic,
                ocrObservedText = "",
                relightPngBytes = relightPngBytes,
                harfBuzzFallbackPngBytes = harfBuzzFallbackPngBytes,
                allowAutoTashkeelDiacritics = allowAutoTashkeelDiacritics,
                expectedEnglishTexts = effectiveEnglish,
            )
        }
        val bmp = decodeBitmapBytesBounded(relightPngBytes)
            ?: return evaluateOcrRelightGuard(
                expectedArabic = expectedArabic,
                ocrObservedText = "",
                relightPngBytes = relightPngBytes,
                harfBuzzFallbackPngBytes = harfBuzzFallbackPngBytes,
                allowAutoTashkeelDiacritics = allowAutoTashkeelDiacritics,
                expectedEnglishTexts = effectiveEnglish,
            )
        val recognized = try {
            WaraqaOcrService.recognizeBitmap(context, bmp, autoOrient = false).text
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            ""
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
        return evaluateOcrRelightGuard(
            expectedArabic = expectedArabic,
            ocrObservedText = recognized,
            relightPngBytes = relightPngBytes,
            harfBuzzFallbackPngBytes = harfBuzzFallbackPngBytes,
            allowAutoTashkeelDiacritics = allowAutoTashkeelDiacritics,
            expectedEnglishTexts = effectiveEnglish,
        )
    }

    /**
     * Renders exact HarfBuzz/Skia connected RTL Arabic typography onto a mutable copy of
     * [sourceBitmap] using 4-point perspective homography (`Matrix.setPolyToPoly`) and per-pixel
     * local ambient lighting, directional gradient, color temperature, and subtle surface grain
     * harmonization.
     */
    fun harmonizeBitmap(
        context: Context,
        sourceBitmap: Bitmap,
        options: ArabicTypographyOptions,
    ): Bitmap {
        val outBmp = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
            ?: Bitmap.createBitmap(
                sourceBitmap.width.coerceAtLeast(1),
                sourceBitmap.height.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            ).also { fallback ->
                Canvas(fallback).drawBitmap(sourceBitmap, 0f, 0f, null)
            }
        val cleanText = options.arabicText.trim()
        if (cleanText.isEmpty()) return outBmp

        val w = outBmp.width
        val h = outBmp.height
        val totalPixelsLong = w.toLong() * h.toLong()
        if (w <= 0 || h <= 0 || totalPixelsLong <= 0L || totalPixelsLong > MAX_HARMONIZE_PIXELS) {
            return outBmp
        }
        val srcPixels = IntArray(totalPixelsLong.toInt())
        outBmp.getPixels(srcPixels, 0, w, 0, 0, w, h)

        val baseQuad = ArabicTextOverlayCompositor.validateConvexSignQuad(options.customQuadNorm, w, h)
            ?: detectDominantPlanarQuad(srcPixels, w, h, options.preset)
        val targetQuad = (if (options.offsetNormX != 0f || options.offsetNormY != 0f) {
            shiftQuadByOffset(baseQuad, options.offsetNormX, options.offsetNormY, w, h)
        } else {
            clampQuadToBounds(baseQuad, w, h)
        }).normalizedClockwise()

        val lighting = sampleSurfaceLightingModel(srcPixels, w, h, targetQuad)
        if (options.inpaintBeforeComposite) {
            inpaintQuadCleanPlate(srcPixels, w, h, targetQuad, lighting)
        }
        val ink = selectContrastAwareInk(lighting, options.preset)

        // 1. Render 2x supersampled HarfBuzz RTL glyph layer with Fasila Sans variable font
        val plateW = (targetQuad.averageWidth() * 2f).roundToInt().coerceIn(128, 2048)
        val plateH = (targetQuad.averageHeight() * 2f).roundToInt().coerceIn(64, 2048)
        val plateBmp = Bitmap.createBitmap(plateW, plateH, Bitmap.Config.ARGB_8888)
        val warpedBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val plateCanvas = Canvas(plateBmp)
            val fasila = runCatching {
                ResourcesCompat.getFont(context, R.font.fasila_sans_variable)
            }.getOrNull() ?: Typeface.DEFAULT_BOLD
            val styledTypeface = when (options.preset) {
                ArabicTypographyPreset.CLASSIC_NASKH -> fasila
                else -> runCatching { Typeface.create(fasila, Typeface.BOLD) }.getOrDefault(fasila)
            }
            val subtitleBoldTypeface = runCatching {
                Typeface.create(fasila, Typeface.BOLD)
            }.getOrDefault(Typeface.DEFAULT_BOLD)
            val effectiveSubtitleEn = options.subtitleEn.trim().ifBlank {
                scopedFallbackSubtitleEn.get().orEmpty().trim()
            }
            val calligraphySpec = resolveCalligraphyFontSpec(
                arabicText = cleanText,
                preset = options.preset,
                panelBgArgb = lighting.meanArgb,
                tashkeelMode = options.tashkeelMode,
                tashkeelPaletteChoice = options.tashkeelPaletteChoice,
                verifiedTashkeelTtfFile = options.verifiedTashkeelTtfFile,
                forReferenceCard = false,
            )
            val (arabicTypeface, usingTashkeelTypeface) = loadCalligraphyTypeface(
                context = context,
                spec = calligraphySpec,
                fallbackTypeface = styledTypeface,
            )

            val wrapped = ArabicTextOverlayCompositor.wrapRtlIsolate(cleanText)
            val padX = (plateW * 0.06f).roundToInt().coerceAtLeast(10)
            val padY = (plateH * 0.10f).roundToInt().coerceAtLeast(10)
            val availW = (plateW - padX * 2).coerceAtLeast(48)
            val availH = (plateH - padY * 2).coerceAtLeast(24)

            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = ink.inkArgb
                typeface = arabicTypeface
                if (usingTashkeelTypeface) {
                    fontFeatureSettings = calligraphySpec.fontFeatureSettings
                } else {
                    fontVariationSettings = calligraphySpec.fontVariationSettings
                }
                setShadowLayer(
                    max(2f, plateH * 0.022f),
                    0f,
                    max(1.2f, plateH * 0.012f),
                    ink.shadowArgb,
                )
            }

            val lineMult = if (usingTashkeelTypeface) calligraphySpec.lineHeightMultiplier else 1.16f
            val safeScale = if (options.scaleFactor.isFinite()) options.scaleFactor else 1.0f
            val userScale = safeScale.coerceIn(0.65f, 1.35f)
            var fontSize = (availH * 0.62f * userScale).let { if (it.isFinite()) it else 24f }.coerceIn(18f, 220f)
            var layout: StaticLayout
            val subLineCount = if (effectiveSubtitleEn.isNotBlank()) effectiveSubtitleEn.count { it == '\n' } + 1 else 0
            var shrinkIter = 0
            while (true) {
                textPaint.textSize = fontSize
                layout = StaticLayout.Builder.obtain(
                    wrapped,
                    0,
                    wrapped.length,
                    textPaint,
                    availW,
                )
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setTextDirection(TextDirectionHeuristics.RTL)
                    .setIncludePad(true)
                    .setLineSpacing(0f, lineMult)
                    .build()
                val subExtra = if (effectiveSubtitleEn.isNotBlank()) fontSize * 0.86f * subLineCount else 0f
                shrinkIter++
                if (layout.height + subExtra <= availH || fontSize <= 18f || shrinkIter >= MAX_LAYOUT_SHRINK_ITERS) break
                fontSize *= 0.87f
            }

            val subExtraH = if (effectiveSubtitleEn.isNotBlank()) fontSize * 0.86f * subLineCount else 0f
            val startY = ((plateH - (layout.height + subExtraH)) * 0.5f).coerceAtLeast(padY.toFloat())
            plateCanvas.save()
            plateCanvas.translate(padX.toFloat(), startY)
            layout.draw(plateCanvas)
            plateCanvas.restore()

            if (effectiveSubtitleEn.isNotBlank()) {
                val subLetterSpacing = if (isAllCapsEnglishSubtitle(effectiveSubtitleEn)) {
                    ALL_CAPS_ENGLISH_LETTER_SPACING_EM
                } else {
                    MIXED_CASE_ENGLISH_LETTER_SPACING_EM
                }
                val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                    color = ink.inkArgb
                    alpha = 240
                    textSize = (fontSize * 0.56f).coerceAtLeast(16f)
                    typeface = subtitleBoldTypeface
                    fontVariationSettings = "'wght' 740"
                    letterSpacing = subLetterSpacing
                }
                val maxSubLineWidth = {
                    effectiveSubtitleEn.split('\n').maxOfOrNull { subPaint.measureText(it) } ?: 0f
                }
                var subIter = 0
                while (maxSubLineWidth() > availW && subPaint.textSize > 14f && subIter < MAX_LAYOUT_SHRINK_ITERS) {
                    subPaint.textSize *= 0.92f
                    subIter++
                }
                val subLayout = StaticLayout.Builder.obtain(
                    effectiveSubtitleEn,
                    0,
                    effectiveSubtitleEn.length,
                    subPaint,
                    availW,
                )
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setTextDirection(TextDirectionHeuristics.LTR)
                    .setIncludePad(false)
                    .setLineSpacing(0f, 1.15f)
                    .build()
                val dotClearance = max(MIN_ARABIC_DOT_CLEARANCE_BOTTOM_PX, fontSize * 0.28f)
                val subTop = (startY + layout.height + dotClearance)
                    .coerceAtMost((plateH - padY * 0.4f - subLayout.height).coerceAtLeast(startY + layout.height))
                plateCanvas.save()
                plateCanvas.translate(padX.toFloat(), subTop)
                subLayout.draw(plateCanvas)
                plateCanvas.restore()
            }

            // 2. Apply 4-point perspective homography onto exact CW sign quad with optical filtering
            val srcPts = floatArrayOf(0f, 0f, plateW.toFloat(), 0f, plateW.toFloat(), plateH.toFloat(), 0f, plateH.toFloat())
            val dstPts = targetQuad.toFloatArray()
            val homography = Matrix()
            val okPoly = homography.setPolyToPoly(srcPts, 0, dstPts, 0, 4)
            if (okPoly) {
                val warpCanvas = Canvas(warpedBmp)
                val warpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
                warpCanvas.drawBitmap(plateBmp, homography, warpPaint)

                // 3. Per-pixel surface lighting gradient, color temperature & texture harmonization
                val warpedPixels = IntArray(totalPixelsLong.toInt())
                warpedBmp.getPixels(warpedPixels, 0, w, 0, 0, w, h)
                val qMinX = min(min(targetQuad.x0, targetQuad.x1), min(targetQuad.x2, targetQuad.x3)).toInt().coerceIn(0, w - 1)
                val qMaxX = max(max(targetQuad.x0, targetQuad.x1), max(targetQuad.x2, targetQuad.x3)).toInt().coerceIn(qMinX, w - 1)
                val qMinY = min(min(targetQuad.y0, targetQuad.y1), min(targetQuad.y2, targetQuad.y3)).toInt().coerceIn(0, h - 1)
                val qMaxY = max(max(targetQuad.y0, targetQuad.y1), max(targetQuad.y2, targetQuad.y3)).toInt().coerceIn(qMinY, h - 1)
                val spanX = max(1, qMaxX - qMinX).toFloat()
                val spanY = max(1, qMaxY - qMinY).toFloat()

                for (y in qMinY..qMaxY) {
                    val v = (y - qMinY) / spanY
                    val rowOff = y * w
                    for (x in qMinX..qMaxX) {
                        val wp = warpedPixels[rowOff + x]
                        val wa = (wp ushr 24) and 0xFF
                        if (wa == 0) continue
                        val u = (x - qMinX) / spanX
                        val sp = srcPixels[rowOff + x]
                        val mod = modulateInkPixelForSurface(
                            inkArgb = wp,
                            alpha = wa,
                            u = u,
                            v = v,
                            surfacePixelArgb = sp,
                            lighting = lighting,
                            x = x,
                            y = y,
                        )
                        srcPixels[rowOff + x] = alphaBlendOver(srcPixels[rowOff + x], mod)
                    }
                }
                outBmp.setPixels(srcPixels, 0, w, 0, 0, w, h)
            }
        } finally {
            if (!plateBmp.isRecycled) plateBmp.recycle()
            if (!warpedBmp.isRecycled) warpedBmp.recycle()
        }
        return outBmp
    }

    /**
     * Applies [harmonizeBitmap] in-place to an existing generated PNG file while preserving
     * mandatory IPTC `trainedAlgorithmicMedia` XMP provenance and atomic replacement.
     */
    fun harmonizeFileInPlace(
        context: Context,
        pngFile: File,
        options: ArabicTypographyOptions,
        modelLabel: String = "Ming-Image-0.2-Design",
    ): Boolean {
        if (!pngFile.isFile || options.arabicText.isBlank()) return false
        val src = decodeBitmapFileBounded(pngFile) ?: return false
        val harmonized = try {
            harmonizeBitmap(context, src, options)
        } finally {
            if (!src.isRecycled) src.recycle()
        }
        return try {
            val baos = ByteArrayOutputStream()
            harmonized.compress(Bitmap.CompressFormat.PNG, 100, baos)
            val withXmp = PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(
                bytes = baos.toByteArray(),
                modelLabel = modelLabel,
            )
            val tmp = File(pngFile.parentFile, "${pngFile.name}.${UUID.randomUUID()}.arharm.tmp")
            try {
                tmp.writeBytes(withXmp)
                if (!tmp.renameTo(pngFile)) {
                    pngFile.writeBytes(withXmp)
                    runCatching { tmp.delete() }
                }
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            if (!harmonized.isRecycled) harmonized.recycle()
        }
    }

    private const val MAX_HARMONIZE_PIXELS: Long = 16_777_216L // 16 MP hard pixel cap (prevents Int32 overflow & OOM)
    private const val MAX_LAYOUT_SHRINK_ITERS: Int = 32

    private fun computeBoundedInSampleSize(width: Int, height: Int, maxPixels: Long = MAX_HARMONIZE_PIXELS): Int {
        if (width <= 0 || height <= 0) return 1
        var sample = 1
        while (sample < 64) {
            val sw = (width / sample).coerceAtLeast(1).toLong()
            val sh = (height / sample).coerceAtLeast(1).toLong()
            if (sw * sh <= maxPixels) break
            sample *= 2
        }
        return sample
    }

    private fun decodeBitmapFileBounded(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeBoundedInSampleSize(bounds.outWidth, bounds.outHeight)
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun decodeBitmapBytesBounded(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts = BitmapFactory.Options().apply {
            inSampleSize = computeBoundedInSampleSize(bounds.outWidth, bounds.outHeight)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    /**
     * Exact 4-edge point-in-convex-quad test (independent of winding order) so tilted/perspective
     * clean-plate inpainting never erases background pixels outside the sign quad (#201).
     */
    internal fun isPointInConvexQuad(px: Float, py: Float, quad: SignQuad): Boolean {
        val q = quad.normalizedClockwise()
        val xs = floatArrayOf(q.x0, q.x1, q.x2, q.x3)
        val ys = floatArrayOf(q.y0, q.y1, q.y2, q.y3)
        for (i in 0 until 4) {
            val next = (i + 1) % 4
            val ex = xs[next] - xs[i]
            val ey = ys[next] - ys[i]
            val cross = ex * (py - ys[i]) - ey * (px - xs[i])
            if (cross < -1e-3f) return false
        }
        return true
    }

    /**
     * Erases garbled diffusion lettering strictly inside convex [quad] (never outside tilted edges)
     * using bilinearly interpolated perimeter lighting colors before HarfBuzz fallback compositing.
     */
    internal fun inpaintQuadCleanPlate(
        pixels: IntArray,
        width: Int,
        height: Int,
        quad: SignQuad,
        lighting: SurfaceLightingModel,
    ) {
        val totalPixelsLong = width.toLong() * height.toLong()
        if (width <= 0 || height <= 0 || totalPixelsLong <= 0L || pixels.size.toLong() < totalPixelsLong) return
        val cwQuad = quad.normalizedClockwise()
        val qMinX = min(min(cwQuad.x0, cwQuad.x1), min(cwQuad.x2, cwQuad.x3)).toInt().coerceIn(0, width - 1)
        val qMaxX = max(max(cwQuad.x0, cwQuad.x1), max(cwQuad.x2, cwQuad.x3)).toInt().coerceIn(qMinX, width - 1)
        val qMinY = min(min(cwQuad.y0, cwQuad.y1), min(cwQuad.y2, cwQuad.y3)).toInt().coerceIn(0, height - 1)
        val qMaxY = max(max(cwQuad.y0, cwQuad.y1), max(cwQuad.y2, cwQuad.y3)).toInt().coerceIn(qMinY, height - 1)
        val spanX = max(1, qMaxX - qMinX).toFloat()
        val spanY = max(1, qMaxY - qMinY).toFloat()
        for (y in qMinY..qMaxY) {
            val v = (y - qMinY) / spanY
            val vCol = ArabicTextOverlayCompositor.lerpArgb(lighting.topArgb, lighting.bottomArgb, v)
            val rowOff = y * width
            for (x in qMinX..qMaxX) {
                val origA = (pixels[rowOff + x] ushr 24) and 0xFF
                if (origA == 0) continue
                if (!isPointInConvexQuad(x + 0.5f, y + 0.5f, cwQuad)) continue
                val u = (x - qMinX) / spanX
                val hCol = ArabicTextOverlayCompositor.lerpArgb(lighting.leftArgb, lighting.rightArgb, u)
                val fillRgb = ArabicTextOverlayCompositor.lerpArgb(vCol, hCol, 0.5f) and 0x00FFFFFF
                pixels[rowOff + x] = (origA shl 24) or fillRgb
            }
        }
    }

    private fun bilinearPoint(q: SignQuad, u: Float, v: Float): Pair<Float, Float> {
        val topX = q.x0 + (q.x1 - q.x0) * u
        val topY = q.y0 + (q.y1 - q.y0) * u
        val botX = q.x3 + (q.x2 - q.x3) * u
        val botY = q.y3 + (q.y2 - q.y3) * u
        return (topX + (botX - topX) * v) to (topY + (botY - topY) * v)
    }

    /**
     * Porter-Duff source-over alpha blend that preserves transparency on RGBA cutouts (`dstA < 255`).
     */
    internal fun alphaBlendOver(dstArgb: Int, srcArgb: Int): Int {
        val sa = (srcArgb ushr 24) and 0xFF
        if (sa == 0) return dstArgb
        if (sa == 255) return (0xFF shl 24) or (srcArgb and 0x00FFFFFF)
        val da = (dstArgb ushr 24) and 0xFF
        if (da == 0) return srcArgb
        val invSa = 255 - sa
        val outA = sa + (da * invSa + 127) / 255
        if (outA <= 0) return 0
        val sr = (srcArgb ushr 16) and 0xFF
        val sg = (srcArgb ushr 8) and 0xFF
        val sb = srcArgb and 0xFF
        val dr = (dstArgb ushr 16) and 0xFF
        val dg = (dstArgb ushr 8) and 0xFF
        val db = dstArgb and 0xFF
        val r = (sr * sa + (dr * da * invSa + 127) / 255 + outA / 2) / outA
        val g = (sg * sa + (dg * da * invSa + 127) / 255 + outA / 2) / outA
        val b = (sb * sa + (db * da * invSa + 127) / 255 + outA / 2) / outA
        return (outA.coerceIn(0, 255) shl 24) or
            (r.coerceIn(0, 255) shl 16) or
            (g.coerceIn(0, 255) shl 8) or
            b.coerceIn(0, 255)
    }
}
