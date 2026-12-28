// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.harmony.qwen4.R
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure-Kotlin, zero-dependency Native Android RTL Arabic Typography Compositor (`#1105`).
 *
 * Uses Android's OS HarfBuzz shaping engine + `StaticLayout` (`TextDirectionHeuristics.RTL`,
 * `Layout.Alignment.ALIGN_CENTER`) with Harmony's bundled `Fasila Sans` variable Arabic font
 * (`R.font.fasila_sans_variable`) so signs, greeting cards, posters, and captions render with
 * 100% connected cursive RTL ligatures and exact Arabic spelling — eliminating diffusion Arabic
 * lettering garble while preserving IPTC `trainedAlgorithmicMedia` XMP provenance and strict
 * Incognito isolation (`<cacheDir>/incognito_gen/`).
 */
enum class ArabicOverlayStyle {
    ROAD_SIGN,
    GREETING_CARD,
    POSTER_BANNER,
    SUBTLE_CAPTION,
}

enum class OverlayPlacement {
    TOP_BAND,
    CENTER_CARD,
    BOTTOM_BAND,
}

enum class SignSurface(val wire: String) {
    FLAT_SIGN("flat_sign"),
    ANGLED_SIGN("angled_sign"),
    CURVED_FABRIC("curved_fabric"),
    NEON_3D("neon_3d");

    companion object {
        fun fromWire(raw: String?): SignSurface {
            val clean = raw?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wire == clean } ?: FLAT_SIGN
        }
    }
}

/**
 * Four-corner polygon (`TL, TR, BR, BL`) either in normalized `[0..1000]` ViT coordinates or pixel space.
 */
data class SignQuad(
    val x0: Float,
    val y0: Float,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val x3: Float,
    val y3: Float,
) {
    fun toFloatArray(): FloatArray = floatArrayOf(x0, y0, x1, y1, x2, y2, x3, y3)

    /**
     * Signed shoelace area in screen coordinates (`+y` down): positive for clockwise (`TL->TR->BR->BL`),
     * negative for counter-clockwise winding.
     */
    fun signedArea(): Float {
        val s1 = x0 * y1 + x1 * y2 + x2 * y3 + x3 * y0
        val s2 = y0 * x1 + y1 * x2 + y2 * x3 + y3 * x0
        return (s1 - s2) * 0.5f
    }

    fun area(): Float = abs(signedArea())

    /**
     * Ensures clockwise (`TL -> TR -> BR -> BL`) winding in screen coordinates (`+y` down) so
     * `Matrix.setPolyToPoly` never horizontally mirrors Arabic typography on CCW quads (#201).
     */
    fun normalizedClockwise(): SignQuad {
        if (signedArea() >= 0f) return this
        // Reverse winding to clockwise, then rotate so the top-left vertex (min x + y) is index 0
        val xs = floatArrayOf(x0, x3, x2, x1)
        val ys = floatArrayOf(y0, y3, y2, y1)
        var tlIdx = 0
        var bestSum = xs[0] + ys[0]
        for (i in 1 until 4) {
            val sum = xs[i] + ys[i]
            if (sum < bestSum) {
                bestSum = sum
                tlIdx = i
            }
        }
        return SignQuad(
            x0 = xs[tlIdx],
            y0 = ys[tlIdx],
            x1 = xs[(tlIdx + 1) % 4],
            y1 = ys[(tlIdx + 1) % 4],
            x2 = xs[(tlIdx + 2) % 4],
            y2 = ys[(tlIdx + 2) % 4],
            x3 = xs[(tlIdx + 3) % 4],
            y3 = ys[(tlIdx + 3) % 4],
        )
    }

    fun minEdgeLength(): Float {
        val e0 = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
        val e1 = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
        val e2 = hypot((x3 - x2).toDouble(), (y3 - y2).toDouble()).toFloat()
        val e3 = hypot((x0 - x3).toDouble(), (y0 - y3).toDouble()).toFloat()
        return min(min(e0, e1), min(e2, e3))
    }

    fun averageWidth(): Float {
        val top = hypot((x1 - x0).toDouble(), (y1 - y0).toDouble()).toFloat()
        val bot = hypot((x2 - x3).toDouble(), (y2 - y3).toDouble()).toFloat()
        return (top + bot) * 0.5f
    }

    fun averageHeight(): Float {
        val left = hypot((x3 - x0).toDouble(), (y3 - y0).toDouble()).toFloat()
        val right = hypot((x2 - x1).toDouble(), (y2 - y1).toDouble()).toFloat()
        return (left + right) * 0.5f
    }

    fun isStrictlyConvex(): Boolean {
        val xs = floatArrayOf(x0, x1, x2, x3)
        val ys = floatArrayOf(y0, y1, y2, y3)
        var sign = 0
        for (i in 0 until 4) {
            val dx1 = xs[(i + 1) % 4] - xs[i]
            val dy1 = ys[(i + 1) % 4] - ys[i]
            val dx2 = xs[(i + 2) % 4] - xs[(i + 1) % 4]
            val dy2 = ys[(i + 2) % 4] - ys[(i + 1) % 4]
            val cross = dx1 * dy2 - dy1 * dx2
            if (abs(cross) < 1e-3f) return false
            val curSign = if (cross > 0f) 1 else -1
            if (sign == 0) {
                sign = curSign
            } else if (sign != curSign) {
                return false
            }
        }
        return sign != 0
    }

    companion object {
        fun fromNormBbox(x1: Float, y1: Float, x2: Float, y2: Float): SignQuad? {
            if (!x1.isFinite() || !y1.isFinite() || !x2.isFinite() || !y2.isFinite()) return null
            if (x2 <= x1 || y2 <= y1) return null
            return SignQuad(
                x0 = x1,
                y0 = y1,
                x1 = x2,
                y1 = y1,
                x2 = x2,
                y2 = y2,
                x3 = x1,
                y3 = y2,
            )
        }

        fun fromNormPoints(points: List<Pair<Float, Float>>): SignQuad? {
            if (points.size != 4) return null
            for ((x, y) in points) {
                if (!x.isFinite() || !y.isFinite()) return null
            }
            return SignQuad(
                x0 = points[0].first,
                y0 = points[0].second,
                x1 = points[1].first,
                y1 = points[1].second,
                x2 = points[2].first,
                y2 = points[2].second,
                x3 = points[3].first,
                y3 = points[3].second,
            )
        }
    }
}

data class ArabicOverlaySpec(
    val arabicText: String,
    val subtitleEn: String = "",
    val style: ArabicOverlayStyle,
    val placement: OverlayPlacement,
    val rtlBidiWrapped: String,
    val textSizePx: Float,
    val plateLeft: Float,
    val plateTop: Float,
    val plateRight: Float,
    val plateBottom: Float,
    val cornerRadiusPx: Float,
    val paddingPx: Float,
    val textColorArgb: Int,
    val plateColorArgb: Int,
    val borderColorArgb: Int,
    val borderWidthPx: Float,
) {
    val plateWidth: Float get() = (plateRight - plateLeft).coerceAtLeast(1f)
    val plateHeight: Float get() = (plateBottom - plateTop).coerceAtLeast(1f)
}

object ArabicTextOverlayCompositor {

    // Unicode BiDi Right-to-Left Isolate (RLI ... PDI) prevents LTR digits/Latin from reordering Arabic words
    const val RLI: Char = '\u2067'
    const val PDI: Char = '\u2069'

    const val MIN_SIGN_QUAD_AREA_FRACTION: Float = 0.02f
    const val MAX_SIGN_QUAD_AREA_FRACTION: Float = 0.65f
    const val MIN_SIGN_EDGE_PX: Float = 16f
    const val AMBIENT_WARM_HIGHLIGHT_ARGB: Int = 0xFFFFF6E5.toInt()
    const val AMBIENT_DARK_INK_ARGB: Int = 0xFF12161C.toInt()

    /**
     * Validates a normalized `[0..1000]` ViT sign quad against image dimensions, enforcing
     * strict convexity, non-degenerate edges, and `2%..65%` image area bounds.
     * Returns a pixel-space [SignQuad], or `null` when callers should fall back cleanly to
     * [computeLayoutSpec] band placement.
     */
    fun validateConvexSignQuad(
        normQuad: SignQuad?,
        imageWidth: Int,
        imageHeight: Int,
    ): SignQuad? {
        if (normQuad == null || imageWidth <= 0 || imageHeight <= 0) return null
        val coords = normQuad.toFloatArray()
        for (c in coords) {
            if (!c.isFinite() || c < -5f || c > 1005f) return null
        }
        val sx = imageWidth / 1000f
        val sy = imageHeight / 1000f
        val px = SignQuad(
            x0 = normQuad.x0.coerceIn(0f, 1000f) * sx,
            y0 = normQuad.y0.coerceIn(0f, 1000f) * sy,
            x1 = normQuad.x1.coerceIn(0f, 1000f) * sx,
            y1 = normQuad.y1.coerceIn(0f, 1000f) * sy,
            x2 = normQuad.x2.coerceIn(0f, 1000f) * sx,
            y2 = normQuad.y2.coerceIn(0f, 1000f) * sy,
            x3 = normQuad.x3.coerceIn(0f, 1000f) * sx,
            y3 = normQuad.y3.coerceIn(0f, 1000f) * sy,
        )
        if (!px.isStrictlyConvex()) return null
        if (px.minEdgeLength() < MIN_SIGN_EDGE_PX) return null
        val imgArea = imageWidth.toFloat() * imageHeight.toFloat()
        val areaFrac = px.area() / imgArea
        if (areaFrac < MIN_SIGN_QUAD_AREA_FRACTION || areaFrac > MAX_SIGN_QUAD_AREA_FRACTION) return null
        return px.normalizedClockwise()
    }

    private fun linearizeSrgbChannel(channelByte: Int): Float {
        val s = (channelByte and 0xFF) / 255.0
        return if (s <= 0.04045) {
            (s / 12.92).toFloat()
        } else {
            Math.pow((s + 0.055) / 1.055, 2.4).toFloat()
        }
    }

    /** Pure-JVM WCAG 2.1 sRGB gamma-linearized relative luminance (`0.0..1.0`). */
    fun relativeLuminance(argb: Int): Float {
        val r = linearizeSrgbChannel(argb ushr 16)
        val g = linearizeSrgbChannel(argb ushr 8)
        val b = linearizeSrgbChannel(argb)
        return 0.2126f * r + 0.7152f * g + 0.0722f * b
    }

    /** Pure-JVM WCAG contrast ratio (`1.0..21.0`). */
    fun contrastRatio(argbA: Int, argbB: Int): Float {
        val l1 = relativeLuminance(argbA)
        val l2 = relativeLuminance(argbB)
        val hi = max(l1, l2)
        val lo = min(l1, l2)
        return (hi + 0.05f) / (lo + 0.05f)
    }

    /**
     * Pure-JVM trimmed-median RGB estimator: sorts perimeter ring samples by luminance,
     * discards the darkest & brightest [trimFraction] (default `20%`) outliers (rejecting
     * garbled strokes & specular highlights), and returns the exact channel-wise median ARGB.
     */
    fun sampleTrimmedMedianRgb(argbSamples: IntArray, trimFraction: Float = 0.20f): Int {
        if (argbSamples.isEmpty()) return 0xFF0A4D3C.toInt()
        val sorted = argbSamples.sortedBy { relativeLuminance(it) }
        val trimCount = (sorted.size * trimFraction.coerceIn(0f, 0.45f)).toInt()
        val start = trimCount.coerceAtMost(sorted.lastIndex)
        val endExclusive = (sorted.size - trimCount).coerceAtLeast(start + 1)
        val trimmed = sorted.subList(start, endExclusive)
        val rs = trimmed.map { (it ushr 16) and 0xFF }.sorted()
        val gs = trimmed.map { (it ushr 8) and 0xFF }.sorted()
        val bs = trimmed.map { it and 0xFF }.sorted()
        val mid = trimmed.size / 2
        return (0xFF shl 24) or (rs[mid] shl 16) or (gs[mid] shl 8) or bs[mid]
    }

    /** Pure-JVM linear RGB interpolation for clean-plate lighting gradients. */
    fun lerpArgb(topArgb: Int, bottomArgb: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val r0 = (topArgb ushr 16) and 0xFF
        val g0 = (topArgb ushr 8) and 0xFF
        val b0 = topArgb and 0xFF
        val r1 = (bottomArgb ushr 16) and 0xFF
        val g1 = (bottomArgb ushr 8) and 0xFF
        val b1 = bottomArgb and 0xFF
        val r = (r0 + (r1 - r0) * f).roundToInt().coerceIn(0, 255)
        val g = (g0 + (g1 - g0) * f).roundToInt().coerceIn(0, 255)
        val b = (b0 + (b1 - b0) * f).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * Picks a WCAG-compliant (`>= 4.5:1`) ink color tinted subtly toward the ambient scene
     * highlight (e.g. warm `#FFF6E5` on dark/colored signage, or deep charcoal on bright signs).
     */
    fun pickAmbientTintedInkColor(
        bgArgb: Int,
        sceneHighlightArgb: Int = AMBIENT_WARM_HIGHLIGHT_ARGB,
    ): Int {
        val warmLight = lerpArgb(0xFFFFFFFF.toInt(), sceneHighlightArgb, 0.65f)
        val darkInk = AMBIENT_DARK_INK_ARGB
        val lightContrast = contrastRatio(warmLight, bgArgb)
        val darkContrast = contrastRatio(darkInk, bgArgb)
        if (lightContrast >= 4.5f && lightContrast >= darkContrast) return warmLight
        if (darkContrast >= 4.5f) return darkInk
        return if (contrastRatio(0xFFFFFFFF.toInt(), bgArgb) >= contrastRatio(0xFF000000.toInt(), bgArgb)) {
            0xFFFFFFFF.toInt()
        } else {
            0xFF000000.toInt()
        }
    }

    /**
     * Determines whether the optional Path-2 FLUX.2 multi-ref harmonizer should run after Path 1:
     * strictly limited to `curved_fabric` / `neon_3d` surfaces or explicit `"arabic_flux_blend"` requests.
     */
    fun shouldUseFlux2Blend(
        surface: SignSurface,
        fixMode: String = "",
        explicitUserBlend: Boolean = false,
    ): Boolean = explicitUserBlend ||
        surface == SignSurface.CURVED_FABRIC ||
        surface == SignSurface.NEON_3D ||
        fixMode.equals(ImageOrchestrator.FIX_MODE_ARABIC_BLEND, ignoreCase = true)

    private val ROAD_SIGN_RE = Regex(
        "(?i)(?:\\b(?:road\\s+sign|street\\s+sign|highway\\s+sign|traffic\\s+sign|exit\\s+sign|signpost|signboard)\\b|" +
            "لوحة\\s*(?:طريق|شارع|إرشادية|مرورية)|لافتة\\s*(?:طريق|شارع)?|طريق\\s+سريع|مخرج\\s+[0-9\\u0660-\\u0669]+)",
    )
    private val GREETING_CARD_RE = Regex(
        "(?i)(?:\\b(?:greeting\\s+card|invitation\\s+card|card)\\b|" +
            "بطاقة\\s*(?:تهنئة|دعوة|معايدة)?|تهنئة)",
    )
    private val POSTER_BANNER_RE = Regex(
        "(?i)(?:\\b(?:poster|banner|storefront|shop\\s+sign|cafe\\s+sign|menu\\s+board|billboard|cover|flyer)\\b|" +
            "بوستر|ملصق|إعلان|لافتة\\s*(?:محل|مقهى|متجر)|قائمة\\s*طعام|واجهة\\s*(?:محل|مقهى))",
    )

    private val PROMPT_BLUE_RE = Regex("(?i)(?:\\b(?:blue|navy|cobalt|azure)\\b|أزرق|زرقاء)")
    private val PROMPT_GREEN_RE = Regex("(?i)(?:\\b(?:green|emerald)\\b|أخضر|خضراء)")
    private val PROMPT_BROWN_RE = Regex("(?i)(?:\\b(?:brown|walnut|wooden|wood)\\b|بني|بنية|خشب)")
    private val PROMPT_RED_RE = Regex("(?i)(?:\\b(?:red|crimson|maroon)\\b|أحمر|حمراء)")
    private val PROMPT_YELLOW_RE = Regex("(?i)(?:\\b(?:yellow|amber)\\b|أصفر|صفراء)")
    private val PROMPT_WHITE_RE = Regex("(?i)(?:\\b(?:white|ivory|cream)\\b|أبيض|بيضاء)")
    private val PROMPT_BLACK_RE = Regex("(?i)(?:\\b(?:black|charcoal|dark)\\b|أسود|سوداء)")

    /**
     * Derives the road-sign plate background color dynamically from sampled image pixels when
     * available, or from explicit color cues in [userPrompt], falling back to a neutral
     * high-contrast highway slate (`0xEB1E293B`) rather than hardcoding one country's color.
     */
    fun resolveRoadSignPlateColorArgb(
        userPrompt: String,
        sampledSurfaceArgb: Int? = null,
    ): Int {
        if (sampledSurfaceArgb != null) {
            return (0xEB shl 24) or (sampledSurfaceArgb and 0x00FFFFFF)
        }
        return when {
            PROMPT_BLUE_RE.containsMatchIn(userPrompt) -> 0xEB0A4D8C.toInt()
            PROMPT_GREEN_RE.containsMatchIn(userPrompt) -> 0xEB006C35.toInt()
            PROMPT_BROWN_RE.containsMatchIn(userPrompt) -> 0xEB5C3A21.toInt()
            PROMPT_RED_RE.containsMatchIn(userPrompt) -> 0xEB991B1B.toInt()
            PROMPT_YELLOW_RE.containsMatchIn(userPrompt) -> 0xEBFACC15.toInt()
            PROMPT_WHITE_RE.containsMatchIn(userPrompt) -> 0xEBF8FAFC.toInt()
            PROMPT_BLACK_RE.containsMatchIn(userPrompt) -> 0xEB111827.toInt()
            else -> 0xEB1E293B.toInt()
        }
    }

    private val ARABIC_CHAR_RE = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")

    fun containsArabicScript(text: String): Boolean = ARABIC_CHAR_RE.containsMatchIn(text)

    /**
     * Wraps each line of [arabicText] in Unicode Right-to-Left Isolate (`RLI` + line + `PDI`) so
     * Android's BiDi + HarfBuzz shaper keeps Arabic word order intact while preserving explicit
     * multi-line `\n` breaks (#201).
     */
    fun wrapRtlIsolate(arabicText: String): String {
        val normalizedNewlines = arabicText.replace("\r\n", "\n").replace('\r', '\n')
        val lines = normalizedNewlines.split('\n')
            .map { line -> line.trim().replace(Regex("[ \\t]+"), " ").trim(RLI, PDI) }
            .filter { it.isNotEmpty() }
        if (lines.isEmpty()) return ""
        return lines.joinToString("\n") { line -> "$RLI$line$PDI" }
    }

    /**
     * Infers the cleanest visual plate & typography style from the user's request context.
     */
    fun inferOverlayStyle(userPrompt: String): ArabicOverlayStyle = when {
        ROAD_SIGN_RE.containsMatchIn(userPrompt) -> ArabicOverlayStyle.ROAD_SIGN
        GREETING_CARD_RE.containsMatchIn(userPrompt) -> ArabicOverlayStyle.GREETING_CARD
        POSTER_BANNER_RE.containsMatchIn(userPrompt) -> ArabicOverlayStyle.POSTER_BANNER
        else -> ArabicOverlayStyle.SUBTLE_CAPTION
    }

    /**
     * Pure JVM-testable layout geometry and accessible color planner for RTL Arabic compositing.
     * Guarantees the rendered plate stays strictly within `[0, imageWidth] × [0, imageHeight]`.
     */
    fun computeLayoutSpec(
        imageWidth: Int,
        imageHeight: Int,
        arabicText: String,
        userPrompt: String = "",
        styleOverride: ArabicOverlayStyle? = null,
        subtitleEn: String = "",
        sampledSurfaceArgb: Int? = null,
    ): ArabicOverlaySpec {
        val w = imageWidth.coerceAtLeast(128).toFloat()
        val h = imageHeight.coerceAtLeast(128).toFloat()
        val minDim = min(w, h)
        val style = styleOverride ?: inferOverlayStyle(userPrompt)
        val cleaned = arabicText.trim().replace(Regex("\\s+"), " ")
        val wrapped = wrapRtlIsolate(cleaned)

        val placement = when (style) {
            ArabicOverlayStyle.ROAD_SIGN -> OverlayPlacement.TOP_BAND
            ArabicOverlayStyle.GREETING_CARD -> OverlayPlacement.CENTER_CARD
            ArabicOverlayStyle.POSTER_BANNER -> OverlayPlacement.TOP_BAND
            ArabicOverlayStyle.SUBTLE_CAPTION -> OverlayPlacement.BOTTOM_BAND
        }

        // Responsive font scaling tuned for 512px–1024px+ outputs with crisp legibility
        val baseSize = when (style) {
            ArabicOverlayStyle.ROAD_SIGN -> minDim * 0.064f
            ArabicOverlayStyle.GREETING_CARD -> minDim * 0.072f
            ArabicOverlayStyle.POSTER_BANNER -> minDim * 0.068f
            ArabicOverlayStyle.SUBTLE_CAPTION -> minDim * 0.052f
        }
        val lengthScale = when {
            cleaned.length <= 16 -> 1.0f
            cleaned.length <= 32 -> 0.86f
            cleaned.length <= 56 -> 0.74f
            else -> 0.64f
        }
        val textSizePx = (baseSize * lengthScale).coerceIn(20f, 88f)
        val paddingPx = (textSizePx * 0.55f).coerceIn(14f, 44f)
        val marginX = w * 0.075f
        val plateLeft = marginX
        val plateRight = (w - marginX).coerceAtLeast(plateLeft + 64f)
        val innerWidth = (plateRight - plateLeft - paddingPx * 2f).coerceAtLeast(48f)

        val avgCharWidth = textSizePx * 0.56f
        val charsPerLine = max(6, (innerWidth / avgCharWidth).toInt())
        val estimatedLines = ceil(cleaned.length.coerceAtLeast(1).toDouble() / charsPerLine.toDouble())
            .toInt()
            .coerceIn(1, 4)
        val subtitleHeight = if (subtitleEn.isNotBlank()) textSizePx * 0.85f else 0f
        val contentHeight = estimatedLines * (textSizePx * 1.42f) + subtitleHeight
        val plateHeight = (contentHeight + paddingPx * 2f).coerceIn(textSizePx * 2.0f, h * 0.42f)

        val edgeMarginY = h * 0.06f
        val plateTop = when (placement) {
            OverlayPlacement.TOP_BAND -> edgeMarginY
            OverlayPlacement.CENTER_CARD -> ((h - plateHeight) * 0.5f).coerceAtLeast(edgeMarginY)
            OverlayPlacement.BOTTOM_BAND -> (h - edgeMarginY - plateHeight).coerceAtLeast(edgeMarginY)
        }
        val plateBottom = (plateTop + plateHeight).coerceAtMost(h - 4f)

        val (textColor, plateColor, borderColor, borderWidth, cornerRadius) = when (style) {
            ArabicOverlayStyle.ROAD_SIGN -> {
                val resolvedPlate = resolveRoadSignPlateColorArgb(userPrompt, sampledSurfaceArgb)
                val opaquePlate = (0xFF shl 24) or (resolvedPlate and 0x00FFFFFF)
                val darkInk = 0xFF111827.toInt()
                val whiteInk = 0xFFFFFFFF.toInt()
                val darkContrast = contrastRatio(darkInk, opaquePlate)
                val whiteContrast = contrastRatio(whiteInk, opaquePlate)
                val useDarkInk = darkContrast >= whiteContrast
                val resolvedInk = if (useDarkInk) {
                    if (darkContrast >= 4.5f) darkInk else 0xFF000000.toInt()
                } else {
                    whiteInk
                }
                val resolvedBorder = if (useDarkInk) 0xFF1E293B.toInt() else 0xFFF8FAFC.toInt()
                StylePalette(
                    textColor = resolvedInk,
                    plateColor = resolvedPlate,
                    borderColor = resolvedBorder,
                    borderWidth = (minDim * 0.0055f).coerceIn(2.5f, 6f),
                    cornerRadius = (minDim * 0.020f).coerceIn(10f, 24f),
                )
            }
            ArabicOverlayStyle.GREETING_CARD -> StylePalette(
                textColor = 0xFFFFFBF0.toInt(),
                plateColor = 0xD91A1625.toInt(),
                borderColor = 0xFFE5C158.toInt(), // Warm gold accent border
                borderWidth = (minDim * 0.0045f).coerceIn(2f, 5f),
                cornerRadius = (minDim * 0.028f).coerceIn(14f, 32f),
            )
            ArabicOverlayStyle.POSTER_BANNER -> StylePalette(
                textColor = 0xFFFFFFFF.toInt(),
                plateColor = 0xD90F172A.toInt(),
                borderColor = 0x99E2E8F0.toInt(),
                borderWidth = (minDim * 0.003f).coerceIn(1.5f, 4f),
                cornerRadius = (minDim * 0.022f).coerceIn(10f, 24f),
            )
            ArabicOverlayStyle.SUBTLE_CAPTION -> StylePalette(
                textColor = 0xFFFFFFFF.toInt(),
                plateColor = 0xBF0B0F19.toInt(),
                borderColor = 0x4DFFFFFF,
                borderWidth = (minDim * 0.002f).coerceIn(1f, 2.5f),
                cornerRadius = (minDim * 0.020f).coerceIn(10f, 22f),
            )
        }

        return ArabicOverlaySpec(
            arabicText = cleaned,
            subtitleEn = subtitleEn.trim(),
            style = style,
            placement = placement,
            rtlBidiWrapped = wrapped,
            textSizePx = textSizePx,
            plateLeft = plateLeft,
            plateTop = plateTop,
            plateRight = plateRight,
            plateBottom = plateBottom,
            cornerRadiusPx = cornerRadius,
            paddingPx = paddingPx,
            textColorArgb = textColor,
            plateColorArgb = plateColor,
            borderColorArgb = borderColor,
            borderWidthPx = borderWidth,
        )
    }

    private data class StylePalette(
        val textColor: Int,
        val plateColor: Int,
        val borderColor: Int,
        val borderWidth: Float,
        val cornerRadius: Float,
    )

    private fun safeMutableArgbCopy(sourceBitmap: Bitmap): Bitmap =
        sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
            ?: Bitmap.createBitmap(
                sourceBitmap.width.coerceAtLeast(1),
                sourceBitmap.height.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            ).also { fallback ->
                Canvas(fallback).drawBitmap(sourceBitmap, 0f, 0f, null)
            }

    /**
     * Renders connected cursive RTL Arabic typography onto a mutable copy of [sourceBitmap]
     * using Android's OS HarfBuzz + `StaticLayout` (`TextDirectionHeuristics.RTL`) + bundled `Fasila Sans`.
     */
    fun compositeOnBitmap(
        context: Context,
        sourceBitmap: Bitmap,
        spec: ArabicOverlaySpec,
    ): Bitmap {
        val outBmp = safeMutableArgbCopy(sourceBitmap)
        val canvas = Canvas(outBmp)

        val fasilaTypeface = runCatching {
            ResourcesCompat.getFont(context, R.font.fasila_sans_variable)
        }.getOrNull() ?: Typeface.DEFAULT_BOLD

        val boldArabicTypeface = runCatching {
            Typeface.create(fasilaTypeface, Typeface.BOLD)
        }.getOrDefault(fasilaTypeface)

        val innerWidth = (spec.plateWidth - spec.paddingPx * 2f).toInt().coerceAtLeast(48)
        val maxPlateHeight = (outBmp.height * 0.48f).coerceAtLeast(spec.paddingPx * 2f + 24f)
        val maxContentHeight = (maxPlateHeight - spec.paddingPx * 2f).coerceAtLeast(24f)

        var activeTextSize = spec.textSizePx
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = spec.textColorArgb
            textSize = activeTextSize
            typeface = boldArabicTypeface
            setShadowLayer(4f, 0f, 2f, 0x80000000.toInt())
        }

        var layout: StaticLayout
        var subtitleExtraH: Float
        while (true) {
            textPaint.textSize = activeTextSize
            layout = StaticLayout.Builder.obtain(
                spec.rtlBidiWrapped,
                0,
                spec.rtlBidiWrapped.length,
                textPaint,
                innerWidth,
            )
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setTextDirection(TextDirectionHeuristics.RTL)
                .setIncludePad(false)
                .setLineSpacing(0f, 1.18f)
                .build()
            subtitleExtraH = if (spec.subtitleEn.isNotBlank()) {
                (activeTextSize * 0.56f).coerceAtLeast(14f) * 1.45f
            } else {
                0f
            }
            if (layout.height + subtitleExtraH <= maxContentHeight || activeTextSize <= 14f) break
            activeTextSize *= 0.88f
        }

        val subtitlePaint = if (spec.subtitleEn.isNotBlank()) {
            TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = spec.textColorArgb
                alpha = 225
                textSize = (activeTextSize * 0.56f).coerceAtLeast(14f)
                typeface = boldArabicTypeface
                textAlign = Paint.Align.CENTER
            }
        } else {
            null
        }
        val requiredPlateH = (layout.height + subtitleExtraH + spec.paddingPx * 2f)
            .coerceAtMost(maxPlateHeight)

        val plateTop = when (spec.placement) {
            OverlayPlacement.TOP_BAND -> spec.plateTop
            OverlayPlacement.CENTER_CARD -> ((outBmp.height - requiredPlateH) * 0.5f).coerceAtLeast(outBmp.height * 0.04f)
            OverlayPlacement.BOTTOM_BAND -> (outBmp.height - outBmp.height * 0.06f - requiredPlateH).coerceAtLeast(outBmp.height * 0.04f)
        }
        val plateRect = RectF(
            spec.plateLeft,
            plateTop,
            spec.plateRight,
            (plateTop + requiredPlateH).coerceAtMost(outBmp.height - 4f),
        )

        // Draw subtle drop shadow behind plate + high-contrast rounded plate + crisp border
        val platePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = spec.plateColorArgb
            setShadowLayer(12f, 0f, 4f, Color.argb(110, 0, 0, 0))
        }
        canvas.drawRoundRect(plateRect, spec.cornerRadiusPx, spec.cornerRadiusPx, platePaint)

        if (spec.borderWidthPx > 0f) {
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = spec.borderWidthPx
                color = spec.borderColorArgb
            }
            val inset = spec.borderWidthPx * 1.2f
            val borderRect = RectF(
                plateRect.left + inset,
                plateRect.top + inset,
                plateRect.right - inset,
                plateRect.bottom - inset,
            )
            canvas.drawRoundRect(
                borderRect,
                (spec.cornerRadiusPx - inset).coerceAtLeast(4f),
                (spec.cornerRadiusPx - inset).coerceAtLeast(4f),
                borderPaint,
            )
        }

        // Draw HarfBuzz-shaped RTL Arabic text strictly clipped inside plate bounds
        val contentStartY = (plateRect.top + (plateRect.height() - (layout.height + subtitleExtraH)) * 0.5f)
            .coerceAtLeast(plateRect.top + spec.paddingPx * 0.5f)
        canvas.save()
        canvas.clipRect(plateRect)
        canvas.translate(plateRect.left + spec.paddingPx, contentStartY)
        layout.draw(canvas)
        canvas.restore()

        if (subtitlePaint != null) {
            canvas.save()
            canvas.clipRect(plateRect)
            val subY = contentStartY + layout.height + subtitlePaint.textSize * 1.15f
            canvas.drawText(spec.subtitleEn, plateRect.centerX(), subY, subtitlePaint)
            canvas.restore()
        }

        return outBmp
    }

    private fun bilinearPoint(q: SignQuad, u: Float, v: Float): Pair<Float, Float> {
        val topX = q.x0 + (q.x1 - q.x0) * u
        val topY = q.y0 + (q.y1 - q.y0) * u
        val botX = q.x3 + (q.x2 - q.x3) * u
        val botY = q.y3 + (q.y2 - q.y3) * u
        return (topX + (botX - topX) * v) to (topY + (botY - topY) * v)
    }

    private fun sampleEdgeInnerRing(
        bmp: Bitmap,
        pxQuad: SignQuad,
        isTopEdge: Boolean,
    ): IntArray {
        val w = bmp.width
        val h = bmp.height
        val quadH = pxQuad.averageHeight().coerceAtLeast(16f)
        val vMin = (2f / quadH).coerceIn(0.01f, 0.08f)
        val vMax = (6f / quadH).coerceIn(vMin + 0.01f, 0.14f)
        val samples = ArrayList<Int>(64)
        for (i in 0 until 20) {
            val u = 0.06f + (0.88f * i / 19f)
            for (ring in 0 until 3) {
                val dv = vMin + (vMax - vMin) * (ring / 2f)
                val v = if (isTopEdge) dv else (1f - dv)
                val (px, py) = bilinearPoint(pxQuad, u, v)
                val ix = px.roundToInt().coerceIn(0, w - 1)
                val iy = py.roundToInt().coerceIn(0, h - 1)
                samples += bmp.getPixel(ix, iy)
            }
        }
        return samples.toIntArray()
    }

    /**
     * Path 1 (Default for `flat_sign` / `angled_sign`, `0` NPU cost, `< 40 ms` CPU):
     * 1. Perimeter clean-plate garble removal (`2–6 px` inner ring trimmed-median RGB gradient + `2 px` feathered edge).
     * 2. `2×` supersampled HarfBuzz RTL plate (`Fasila Sans` variable font `'wght' 700`, `StaticLayout(RTL)` + `RLI/PDI`).
     * 3. `Matrix.setPolyToPoly` perspective warp onto [pxQuad] + ambient luminance shading + `~2%` luma micro-grain.
     */
    fun compositeInPlacePerspectiveOnBitmap(
        context: Context,
        sourceBitmap: Bitmap,
        arabicText: String,
        pxQuad: SignQuad,
        subtitleEn: String = "",
    ): Bitmap {
        val outBmp = safeMutableArgbCopy(sourceBitmap)
        val canvas = Canvas(outBmp)

        // 1. Sample 2–6 px perimeter inner rings for clean-plate top/bottom lighting gradient
        val topSamples = sampleEdgeInnerRing(sourceBitmap, pxQuad, isTopEdge = true)
        val botSamples = sampleEdgeInnerRing(sourceBitmap, pxQuad, isTopEdge = false)
        val topBg = sampleTrimmedMedianRgb(topSamples, trimFraction = 0.20f)
        val botBg = sampleTrimmedMedianRgb(botSamples, trimFraction = 0.20f)
        val midBg = lerpArgb(topBg, botBg, 0.5f)
        val inkColor = pickAmbientTintedInkColor(midBg, AMBIENT_WARM_HIGHLIGHT_ARGB)

        // Inset clean-plate quad slightly (5%) so original sign frames, edges, and mounting poles stay intact
        val (c0x, c0y) = bilinearPoint(pxQuad, 0.04f, 0.05f)
        val (c1x, c1y) = bilinearPoint(pxQuad, 0.96f, 0.05f)
        val (c2x, c2y) = bilinearPoint(pxQuad, 0.96f, 0.95f)
        val (c3x, c3y) = bilinearPoint(pxQuad, 0.04f, 0.95f)
        val cleanPath = Path().apply {
            moveTo(c0x, c0y)
            lineTo(c1x, c1y)
            lineTo(c2x, c2y)
            lineTo(c3x, c3y)
            close()
        }
        val topMidX = (c0x + c1x) * 0.5f
        val topMidY = (c0y + c1y) * 0.5f
        val botMidX = (c3x + c2x) * 0.5f
        val botMidY = (c3y + c2y) * 0.5f
        val cleanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            shader = LinearGradient(
                topMidX,
                topMidY,
                botMidX,
                botMidY,
                topBg,
                botBg,
                Shader.TileMode.CLAMP,
            )
            maskFilter = BlurMaskFilter(2f, BlurMaskFilter.Blur.NORMAL)
        }
        canvas.drawPath(cleanPath, cleanPaint)

        // 2. Render 2x supersampled HarfBuzz RTL plate with Fasila Sans variable font ('wght' 700)
        val plateW = (pxQuad.averageWidth() * 2f).roundToInt().coerceIn(128, 2048)
        val plateH = (pxQuad.averageHeight() * 2f).roundToInt().coerceIn(64, 2048)
        val plateBmp = Bitmap.createBitmap(plateW, plateH, Bitmap.Config.ARGB_8888)
        try {
            val plateCanvas = Canvas(plateBmp)
            val fasilaTypeface = runCatching {
                ResourcesCompat.getFont(context, R.font.fasila_sans_variable)
            }.getOrNull() ?: Typeface.DEFAULT_BOLD
            val boldTypeface = runCatching {
                Typeface.create(fasilaTypeface, Typeface.BOLD)
            }.getOrDefault(fasilaTypeface)

            val wrapped = wrapRtlIsolate(arabicText)
            val padX = (plateW * 0.09f).roundToInt().coerceAtLeast(12)
            val padY = (plateH * 0.12f).roundToInt().coerceAtLeast(8)
            val availW = (plateW - padX * 2).coerceAtLeast(48)
            val availH = (plateH - padY * 2).coerceAtLeast(24)

            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = inkColor
                typeface = boldTypeface
                fontVariationSettings = "'wght' 700"
                setShadowLayer(
                    max(2f, plateH * 0.018f),
                    0f,
                    max(1f, plateH * 0.01f),
                    if (relativeLuminance(inkColor) > 0.5f) 0x55000000 else 0x33FFFFFF,
                )
            }

            var fontSize = (availH * 0.62f).coerceIn(18f, 220f)
            var layout: StaticLayout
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
                    .setIncludePad(false)
                    .setLineSpacing(0f, 1.12f)
                    .build()
                val subExtra = if (subtitleEn.isNotBlank()) fontSize * 0.72f else 0f
                if (layout.height + subExtra <= availH || fontSize <= 18f) break
                fontSize *= 0.86f
            }

            val subExtraH = if (subtitleEn.isNotBlank()) fontSize * 0.72f else 0f
            val startY = ((plateH - (layout.height + subExtraH)) * 0.5f).coerceAtLeast(padY.toFloat())
            plateCanvas.save()
            plateCanvas.translate(padX.toFloat(), startY)
            layout.draw(plateCanvas)
            plateCanvas.restore()

            if (subtitleEn.isNotBlank()) {
                val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                    color = inkColor
                    alpha = 220
                    textSize = (fontSize * 0.48f).coerceAtLeast(14f)
                    typeface = boldTypeface
                    textAlign = Paint.Align.CENTER
                }
                plateCanvas.drawText(
                    subtitleEn,
                    plateW * 0.5f,
                    startY + layout.height + subPaint.textSize * 1.15f,
                    subPaint,
                )
            }

            // Apply original luminance shading + deterministic ~2% luma grain to non-transparent glyphs
            val topLuma = relativeLuminance(topBg)
            val botLuma = relativeLuminance(botBg)
            val avgLuma = ((topLuma + botLuma) * 0.5f).coerceAtLeast(0.15f)
            val pixels = IntArray(plateW * plateH)
            plateBmp.getPixels(pixels, 0, plateW, 0, 0, plateW, plateH)
            for (y in 0 until plateH) {
                val rowT = y.toFloat() / max(1, plateH - 1).toFloat()
                val rowShade = ((topLuma + (botLuma - topLuma) * rowT) / avgLuma).coerceIn(0.86f, 1.12f)
                val rowOff = y * plateW
                for (x in 0 until plateW) {
                    val p = pixels[rowOff + x]
                    val a = (p ushr 24) and 0xFF
                    if (a == 0) continue
                    // Fast deterministic spatial hash -> ~2% sensor grain (-5..+5)
                    val h = ((x * 73856093) xor (y * 19349663)) and 0xFF
                    val grain = ((h % 11) - 5)
                    val r = (((p ushr 16) and 0xFF) * rowShade + grain).roundToInt().coerceIn(0, 255)
                    val g = (((p ushr 8) and 0xFF) * rowShade + grain).roundToInt().coerceIn(0, 255)
                    val b = ((p and 0xFF) * rowShade + grain).roundToInt().coerceIn(0, 255)
                    pixels[rowOff + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
            plateBmp.setPixels(pixels, 0, plateW, 0, 0, plateW, plateH)

            // 3. Perspective warp onto exact sign quad using Matrix.setPolyToPoly
            val srcPts = floatArrayOf(
                0f,
                0f,
                plateW.toFloat(),
                0f,
                plateW.toFloat(),
                plateH.toFloat(),
                0f,
                plateH.toFloat(),
            )
            val dstPts = floatArrayOf(c0x, c0y, c1x, c1y, c2x, c2y, c3x, c3y)
            val warpMatrix = Matrix()
            val warpOk = warpMatrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)
            if (warpOk) {
                val warpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(plateBmp, warpMatrix, warpPaint)
            }
        } finally {
            plateBmp.recycle()
        }
        return outBmp
    }

    private fun sampleBandSurfaceArgb(
        bmp: Bitmap,
        placement: OverlayPlacement,
    ): Int {
        val w = bmp.width.coerceAtLeast(1)
        val h = bmp.height.coerceAtLeast(1)
        val (yStartFrac, yEndFrac) = when (placement) {
            OverlayPlacement.TOP_BAND -> 0.08f to 0.30f
            OverlayPlacement.CENTER_CARD -> 0.36f to 0.64f
            OverlayPlacement.BOTTOM_BAND -> 0.70f to 0.92f
        }
        val samples = ArrayList<Int>(49)
        for (iy in 0 until 7) {
            val fy = yStartFrac + (yEndFrac - yStartFrac) * (iy / 6f)
            val py = (fy * (h - 1)).roundToInt().coerceIn(0, h - 1)
            for (ix in 0 until 7) {
                val fx = 0.14f + 0.72f * (ix / 6f)
                val px = (fx * (w - 1)).roundToInt().coerceIn(0, w - 1)
                samples += bmp.getPixel(px, py)
            }
        }
        return sampleTrimmedMedianRgb(samples.toIntArray(), trimFraction = 0.20f)
    }

    /**
     * Composites RTL Arabic typography onto lossless PNG bytes — using Path-1 in-place perspective
     * warping when [signQuadNorm] validates as a convex quad (`2%..65%` area), or falling back
     * cleanly to [computeLayoutSpec] band placement — and ALWAYS re-embeds CRC32-verified IPTC
     * `trainedAlgorithmicMedia` XMP provenance via [PngProvenanceWriter].
     */
    fun compositePngBytes(
        context: Context,
        pngBytes: ByteArray,
        arabicText: String,
        userPrompt: String = "",
        modelLabel: String = "",
        styleOverride: ArabicOverlayStyle? = null,
        subtitleEn: String = "",
        signQuadNorm: SignQuad? = null,
    ): ByteArray {
        val cleaned = arabicText.trim()
        if (cleaned.isEmpty() || !PngProvenanceWriter.isPngBytes(pngBytes)) {
            return PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(pngBytes, modelLabel = modelLabel)
        }
        val decoded = runCatching { BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size) }.getOrNull()
            ?: return PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(pngBytes, modelLabel = modelLabel)
        return try {
            val validPxQuad = validateConvexSignQuad(signQuadNorm, decoded.width, decoded.height)
            val composited = if (validPxQuad != null) {
                compositeInPlacePerspectiveOnBitmap(
                    context = context,
                    sourceBitmap = decoded,
                    arabicText = cleaned,
                    pxQuad = validPxQuad,
                    subtitleEn = subtitleEn,
                )
            } else {
                val effectiveStyle = styleOverride ?: inferOverlayStyle(userPrompt)
                val sampledSurface = if (effectiveStyle == ArabicOverlayStyle.ROAD_SIGN) {
                    sampleBandSurfaceArgb(decoded, OverlayPlacement.TOP_BAND)
                } else {
                    null
                }
                val spec = computeLayoutSpec(
                    imageWidth = decoded.width,
                    imageHeight = decoded.height,
                    arabicText = cleaned,
                    userPrompt = userPrompt,
                    styleOverride = styleOverride,
                    subtitleEn = subtitleEn,
                    sampledSurfaceArgb = sampledSurface,
                )
                compositeOnBitmap(context, decoded, spec)
            }
            try {
                val baos = ByteArrayOutputStream(pngBytes.size + 4096)
                composited.compress(Bitmap.CompressFormat.PNG, 100, baos)
                val reencoded = baos.toByteArray()
                if (PngProvenanceWriter.isPngBytes(reencoded)) {
                    PngProvenanceWriter.injectTrainedAlgorithmicMedia(
                        pngBytes = reencoded,
                        modelLabel = modelLabel,
                    )
                } else {
                    PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(pngBytes, modelLabel = modelLabel)
                }
            } finally {
                if (composited !== decoded) composited.recycle()
            }
        } finally {
            decoded.recycle()
        }
    }

    /**
     * Atomically composites RTL Arabic text onto [pngFile] in place using a sibling temp file
     * inside `pngFile.parentFile` (strictly preserving Incognito `<cacheDir>/incognito_gen/` isolation
     * and IPTC `trainedAlgorithmicMedia` XMP provenance).
     */
    fun compositeFileInPlace(
        context: Context,
        pngFile: File,
        arabicText: String,
        userPrompt: String = "",
        modelLabel: String = "",
        styleOverride: ArabicOverlayStyle? = null,
        signQuadNorm: SignQuad? = null,
    ): Boolean {
        if (!pngFile.isFile || pngFile.length() <= 8L || arabicText.isBlank()) return false
        return runCatching {
            val updated = compositePngBytes(
                context = context,
                pngBytes = pngFile.readBytes(),
                arabicText = arabicText,
                userPrompt = userPrompt,
                modelLabel = modelLabel,
                styleOverride = styleOverride,
                signQuadNorm = signQuadNorm,
            )
            val tmp = File(pngFile.parentFile, "${pngFile.name}.${UUID.randomUUID()}.ar.tmp")
            try {
                tmp.writeBytes(updated)
                if (!tmp.renameTo(pngFile)) {
                    pngFile.writeBytes(updated)
                    runCatching { tmp.delete() }
                }
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
            true
        }.getOrDefault(false)
    }
}
