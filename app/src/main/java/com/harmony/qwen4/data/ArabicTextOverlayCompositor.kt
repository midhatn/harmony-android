// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import com.harmony.qwen4.R
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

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

    private val ROAD_SIGN_RE = Regex(
        "(?i)(?:\\b(?:road\\s+sign|street\\s+sign|highway\\s+sign|traffic\\s+sign|exit\\s+sign|signpost|signboard)\\b|" +
            "لوحة\\s*(?:طريق|شارع|إرشادية|مرورية)|لافتة\\s*(?:طريق|شارع)?|طريق\\s+الملك|مخرج\\s+\\d+)",
    )
    private val GREETING_CARD_RE = Regex(
        "(?i)(?:\\b(?:greeting\\s+card|eid\\s+card|ramadan\\s+card|invitation\\s+card|eid\\s+mubarak|ramadan\\s+kareem|card)\\b|" +
            "بطاقة\\s*(?:تهنئة|دعوة|معايدة)?|عيد\\s*(?:مبارك|سعيد|الفطر|الأضحى)|رمضان\\s*(?:كريم|مبارك)|تهنئة)",
    )
    private val POSTER_BANNER_RE = Regex(
        "(?i)(?:\\b(?:poster|banner|storefront|shop\\s+sign|cafe\\s+sign|menu\\s+board|billboard|cover|flyer)\\b|" +
            "بوستر|ملصق|إعلان|لافتة\\s*(?:محل|مقهى|متجر)|قائمة\\s*طعام|واجهة\\s*(?:محل|مقهى))",
    )

    private val ARABIC_CHAR_RE = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF]")

    fun containsArabicScript(text: String): Boolean = ARABIC_CHAR_RE.containsMatchIn(text)

    /**
     * Wraps [arabicText] in Unicode Right-to-Left Isolate (`RLI` + text + `PDI`) so Android's
     * BiDi + HarfBuzz shaper keeps Arabic word order intact even when numbers or English appear.
     */
    fun wrapRtlIsolate(arabicText: String): String {
        val cleaned = arabicText.trim().replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return ""
        val stripped = cleaned.trim(RLI, PDI)
        return "$RLI$stripped$PDI"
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
            ArabicOverlayStyle.ROAD_SIGN -> StylePalette(
                textColor = 0xFFFFFFFF.toInt(),
                plateColor = 0xEB006C35.toInt(), // Authentic Saudi highway sign emerald green (high contrast)
                borderColor = 0xFFF8FAFC.toInt(),
                borderWidth = (minDim * 0.0055f).coerceIn(2.5f, 6f),
                cornerRadius = (minDim * 0.020f).coerceIn(10f, 24f),
            )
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

    /**
     * Renders connected cursive RTL Arabic typography onto a mutable copy of [sourceBitmap]
     * using Android's OS HarfBuzz + `StaticLayout` (`TextDirectionHeuristics.RTL`) + bundled `Fasila Sans`.
     */
    fun compositeOnBitmap(
        context: Context,
        sourceBitmap: Bitmap,
        spec: ArabicOverlaySpec,
    ): Bitmap {
        val outBmp = sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(outBmp)

        val fasilaTypeface = runCatching {
            ResourcesCompat.getFont(context, R.font.fasila_sans_variable)
        }.getOrNull() ?: Typeface.DEFAULT_BOLD

        val boldArabicTypeface = runCatching {
            Typeface.create(fasilaTypeface, Typeface.BOLD)
        }.getOrDefault(fasilaTypeface)

        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = spec.textColorArgb
            textSize = spec.textSizePx
            typeface = boldArabicTypeface
            setShadowLayer(4f, 0f, 2f, 0x80000000.toInt())
        }

        val innerWidth = (spec.plateWidth - spec.paddingPx * 2f).toInt().coerceAtLeast(48)
        val layout = StaticLayout.Builder.obtain(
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

        val subtitlePaint = if (spec.subtitleEn.isNotBlank()) {
            TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = spec.textColorArgb
                alpha = 225
                textSize = (spec.textSizePx * 0.56f).coerceAtLeast(14f)
                typeface = boldArabicTypeface
                textAlign = Paint.Align.CENTER
            }
        } else {
            null
        }
        val subtitleExtraH = if (subtitlePaint != null) subtitlePaint.textSize * 1.45f else 0f
        val requiredPlateH = (layout.height + subtitleExtraH + spec.paddingPx * 2f)
            .coerceAtMost(outBmp.height * 0.48f)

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

        // Draw HarfBuzz-shaped RTL Arabic text centered inside plate
        val contentStartY = plateRect.top + (plateRect.height() - (layout.height + subtitleExtraH)) * 0.5f
        canvas.save()
        canvas.translate(plateRect.left + spec.paddingPx, contentStartY)
        layout.draw(canvas)
        canvas.restore()

        if (subtitlePaint != null) {
            val subY = contentStartY + layout.height + subtitlePaint.textSize * 1.15f
            canvas.drawText(spec.subtitleEn, plateRect.centerX(), subY, subtitlePaint)
        }

        return outBmp
    }

    /**
     * Composites RTL Arabic typography onto lossless PNG bytes and ALWAYS re-embeds CRC32-verified
     * IPTC `trainedAlgorithmicMedia` XMP provenance via [PngProvenanceWriter].
     */
    fun compositePngBytes(
        context: Context,
        pngBytes: ByteArray,
        arabicText: String,
        userPrompt: String = "",
        modelLabel: String = "",
        styleOverride: ArabicOverlayStyle? = null,
        subtitleEn: String = "",
    ): ByteArray {
        val cleaned = arabicText.trim()
        if (cleaned.isEmpty() || !PngProvenanceWriter.isPngBytes(pngBytes)) {
            return PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(pngBytes, modelLabel = modelLabel)
        }
        val decoded = runCatching { BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size) }.getOrNull()
            ?: return PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(pngBytes, modelLabel = modelLabel)
        return try {
            val spec = computeLayoutSpec(
                imageWidth = decoded.width,
                imageHeight = decoded.height,
                arabicText = cleaned,
                userPrompt = userPrompt,
                styleOverride = styleOverride,
                subtitleEn = subtitleEn,
            )
            val composited = compositeOnBitmap(context, decoded, spec)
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
            )
            val tmp = File(pngFile.parentFile, "${pngFile.name}.ar.tmp")
            tmp.writeBytes(updated)
            if (!tmp.renameTo(pngFile)) {
                pngFile.writeBytes(updated)
                runCatching { tmp.delete() }
            }
            true
        }.getOrDefault(false)
    }
}
