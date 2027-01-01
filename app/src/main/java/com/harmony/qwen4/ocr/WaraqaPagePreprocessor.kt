// SPDX-License-Identifier: Apache-2.0
// Clean-room pure-Kotlin RGBA page pre-processor implementing waraqa#35 line-deskewing
// and local illumination/background page_clean for printed & classical Arabic OCR
// (`waraqa_turath_h96_q8.q4ocr`).
package com.harmony.qwen4.ocr

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Structured output of [WaraqaPagePreprocessor.preprocessRgba].
 */
data class WaraqaPreprocessResult(
    val rgbaBytes: ByteArray,
    val width: Int,
    val height: Int,
    val appliedSkewDegrees: Float = 0f,
    val pageCleaned: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WaraqaPreprocessResult) return false
        return width == other.width &&
            height == other.height &&
            appliedSkewDegrees == other.appliedSkewDegrees &&
            pageCleaned == other.pageCleaned &&
            rgbaBytes.contentEquals(other.rgbaBytes)
    }

    override fun hashCode(): Int {
        var r = rgbaBytes.contentHashCode()
        r = 31 * r + width
        r = 31 * r + height
        r = 31 * r + appliedSkewDegrees.toBits()
        r = 31 * r + pageCleaned.hashCode()
        return r
    }
}

/**
 * Zero-dependency pure-Kotlin RGBA preprocessor for `waraqa_turath_h96_q8.q4ocr`:
 * 1. **`waraqa#35` Deskew (`--deskew-lines`):** Estimates small page tilt in `[-12°, +12°]`
 *    via horizontal projection-profile variance on a downsampled binary ink map (coarse `1.0°`
 *    sweep + fine `0.25°` refinement), rotating the RGBA page with bilinear interpolation and
 *    pure-white border fill whenever `|angle| >= MIN_APPLY_SKEW_DEG` (`0.75°`). Prevents the
 *    `4°` skew CER collapse (`4.6% -> 59.9%`).
 * 2. **`page_clean` Illumination & Background Normalization:** Estimates local page background
 *    using an integral-image box filter (`window = max(31, min(w, h) / 16)`) and normalizes uneven
 *    camera shadows / yellowed paper toward crisp black-on-white contrast without destroying fine
 *    Arabic *nuqat* (dots) or *tashkeel* (diacritics).
 */
object WaraqaPagePreprocessor {

    const val MAX_SKEW_SEARCH_DEG: Float = 12.0f
    const val COARSE_STEP_DEG: Float = 1.0f
    const val FINE_STEP_DEG: Float = 0.25f
    const val MIN_APPLY_SKEW_DEG: Float = 0.75f
    private const val DOWNSAMPLE_MAX_DIM: Int = 360

    /**
     * Runs `page_clean` (optional) followed by `waraqa#35` deskew (optional) on an RGBA page buffer.
     * Never throws on degenerate/tiny inputs — returns the original buffer unchanged when dimensions
     * are too small or no significant skew is detected.
     */
    fun preprocessRgba(
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        enableDeskew: Boolean = true,
        enablePageClean: Boolean = true,
    ): WaraqaPreprocessResult {
        if (width < 16 || height < 16 || rgbaBytes.size.toLong() != width.toLong() * height.toLong() * 4L) {
            return WaraqaPreprocessResult(rgbaBytes, width, height)
        }
        var working = rgbaBytes
        var cleaned = false
        if (enablePageClean) {
            working = applyPageClean(working, width, height)
            cleaned = true
        }
        var appliedAngle = 0f
        if (enableDeskew) {
            val detected = estimateSkewDegrees(working, width, height)
            if (abs(detected) >= MIN_APPLY_SKEW_DEG && abs(detected) <= MAX_SKEW_SEARCH_DEG) {
                working = rotateRgbaWhiteFill(working, width, height, -detected)
                appliedAngle = detected
            }
        }
        return WaraqaPreprocessResult(
            rgbaBytes = working,
            width = width,
            height = height,
            appliedSkewDegrees = appliedAngle,
            pageCleaned = cleaned,
        )
    }

    /**
     * Estimates dominant text-line skew angle in degrees (`[-12°, +12°]`).
     * Positive angle means text lines slope downward from left to right (clockwise tilt),
     * so rotating by `-angle` levels the lines horizontally.
     */
    fun estimateSkewDegrees(rgbaBytes: ByteArray, width: Int, height: Int): Float {
        if (width < 32 || height < 32 || rgbaBytes.size.toLong() != width.toLong() * height.toLong() * 4L) {
            return 0f
        }
        val longest = maxOf(width, height)
        val step = maxOf(1, (longest + DOWNSAMPLE_MAX_DIM - 1) / DOWNSAMPLE_MAX_DIM)
        val dsW = width / step
        val dsH = height / step
        if (dsW < 24 || dsH < 24) return 0f

        val luma = IntArray(dsW * dsH)
        var sumLuma = 0L
        for (y in 0 until dsH) {
            val srcY = y * step
            val rowOff = srcY * width
            for (x in 0 until dsW) {
                val idx = (rowOff + x * step) * 4
                val r = rgbaBytes[idx].toInt() and 0xFF
                val g = rgbaBytes[idx + 1].toInt() and 0xFF
                val b = rgbaBytes[idx + 2].toInt() and 0xFF
                val yVal = (77 * r + 150 * g + 29 * b) ushr 8
                luma[y * dsW + x] = yVal
                sumLuma += yVal
            }
        }
        val meanLuma = (sumLuma / luma.size).toInt()
        val threshold = (meanLuma - 24).coerceIn(48, 215)

        // Collect foreground ink coordinates (skip outer 5% border margin to ignore scan frames).
        val marginX = (dsW / 20).coerceAtLeast(1)
        val marginY = (dsH / 20).coerceAtLeast(1)
        val inkX = IntArray(dsW * dsH)
        val inkY = IntArray(dsW * dsH)
        var inkCount = 0
        for (y in marginY until (dsH - marginY)) {
            val rowBase = y * dsW
            for (x in marginX until (dsW - marginX)) {
                if (luma[rowBase + x] < threshold) {
                    inkX[inkCount] = x
                    inkY[inkCount] = y
                    inkCount++
                }
            }
        }
        if (inkCount < 48) return 0f

        val cx = dsW * 0.5
        val cy = dsH * 0.5
        val maxDiag = kotlin.math.hypot(dsW.toDouble(), dsH.toDouble()).toInt() + 4
        val proj = IntArray(maxDiag)

        fun scoreAngle(angleDeg: Double): Double {
            val rad = Math.toRadians(-angleDeg)
            val s = sin(rad)
            val c = cos(rad)
            proj.fill(0)
            val offset = maxDiag / 2
            for (i in 0 until inkCount) {
                val dx = inkX[i] - cx
                val dy = inkY[i] - cy
                val ry = (dx * s + dy * c).roundToInt() + offset
                if (ry in 0 until maxDiag) {
                    proj[ry]++
                }
            }
            var sumSq = 0.0
            for (v in proj) {
                if (v > 0) {
                    val d = v.toDouble()
                    sumSq += d * d
                }
            }
            return sumSq
        }

        val zeroScore = scoreAngle(0.0)
        var bestAngle = 0.0
        var bestScore = zeroScore

        var a = -MAX_SKEW_SEARCH_DEG.toDouble()
        while (a <= MAX_SKEW_SEARCH_DEG.toDouble() + 1e-6) {
            val sc = scoreAngle(a)
            if (sc > bestScore) {
                bestScore = sc
                bestAngle = a
            }
            a += COARSE_STEP_DEG.toDouble()
        }

        val fineLo = maxOf(-MAX_SKEW_SEARCH_DEG.toDouble(), bestAngle - COARSE_STEP_DEG.toDouble())
        val fineHi = minOf(MAX_SKEW_SEARCH_DEG.toDouble(), bestAngle + COARSE_STEP_DEG.toDouble())
        var fa = fineLo
        while (fa <= fineHi + 1e-6) {
            val sc = scoreAngle(fa)
            if (sc > bestScore) {
                bestScore = sc
                bestAngle = fa
            }
            fa += FINE_STEP_DEG.toDouble()
        }

        // Require a meaningful projection-profile energy gain (>= +2.5%) over 0° so flat/clean
        // pages never jitter from quantization noise.
        if (bestScore < zeroScore * 1.025) return 0f
        return bestAngle.toFloat()
    }

    /**
     * Local background illumination normalization (`page_clean`):
     * computes per-pixel local background luminance via an O(W*H) integral image and divides out
     * camera shading / yellowish parchment tint while preserving thin Arabic dots & harakat.
     */
    fun applyPageClean(rgbaBytes: ByteArray, width: Int, height: Int): ByteArray {
        val pixelCount = width * height
        val luma = IntArray(pixelCount)
        for (i in 0 until pixelCount) {
            val off = i * 4
            val r = rgbaBytes[off].toInt() and 0xFF
            val g = rgbaBytes[off + 1].toInt() and 0xFF
            val b = rgbaBytes[off + 2].toInt() and 0xFF
            luma[i] = (77 * r + 150 * g + 29 * b) ushr 8
        }

        val stride = width + 1
        val integral = LongArray((height + 1) * stride)
        for (y in 0 until height) {
            var rowSum = 0L
            val srcRow = y * width
            val curRow = (y + 1) * stride
            val prevRow = y * stride
            for (x in 0 until width) {
                rowSum += luma[srcRow + x]
                integral[curRow + x + 1] = integral[prevRow + x + 1] + rowSum
            }
        }

        val radius = (minOf(width, height) / 32).coerceIn(12, 48)
        val out = ByteArray(rgbaBytes.size)
        for (y in 0 until height) {
            val y0 = (y - radius).coerceAtLeast(0)
            val y1 = (y + radius).coerceAtMost(height - 1)
            val r0 = y0 * stride
            val r1 = (y1 + 1) * stride
            val rowPixelBase = y * width
            for (x in 0 until width) {
                val x0 = (x - radius).coerceAtLeast(0)
                val x1 = (x + radius).coerceAtMost(width - 1)
                val area = ((x1 - x0 + 1) * (y1 - y0 + 1)).coerceAtLeast(1)
                val localSum = integral[r1 + x1 + 1] - integral[r0 + x1 + 1] -
                    integral[r1 + x0] + integral[r0 + x0]
                val localBg = (localSum / area).toInt().coerceAtLeast(64)
                val idx = rowPixelBase + x
                val px = luma[idx]
                // Normalize luminance relative to local background; lift near-white paper cleanly to 255
                // while sharpening ink contrast without hard binary thresholding.
                val ratio = (px * 255) / localBg
                val cleaned = when {
                    ratio >= 240 -> 255
                    ratio <= 85 -> ((ratio * 3) / 4).coerceIn(0, 255)
                    else -> (((ratio - 85) * 255) / (240 - 85)).coerceIn(0, 255)
                }
                val dst = idx * 4
                val cByte = cleaned.toByte()
                out[dst] = cByte
                out[dst + 1] = cByte
                out[dst + 2] = cByte
                out[dst + 3] = 0xFF.toByte()
            }
        }
        return out
    }

    /**
     * Rotates an RGBA image in-place dimensions around its center by [angleDegrees] using
     * bilinear interpolation and opaque pure-white (`#FFFFFFFF`) border fill.
     */
    fun rotateRgbaWhiteFill(
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        angleDegrees: Float,
    ): ByteArray {
        val rad = Math.toRadians(angleDegrees.toDouble())
        val cosA = cos(rad)
        val sinA = sin(rad)
        val cx = (width - 1) * 0.5
        val cy = (height - 1) * 0.5
        val out = ByteArray(rgbaBytes.size)
        for (y in 0 until height) {
            val dy = y - cy
            val dstRow = y * width
            for (x in 0 until width) {
                val dx = x - cx
                val sx = dx * cosA + dy * sinA + cx
                val sy = -dx * sinA + dy * cosA + cy
                val dstOff = (dstRow + x) * 4
                val x0 = floor(sx).toInt()
                val y0 = floor(sy).toInt()
                if (x0 < 0 || y0 < 0 || x0 + 1 >= width || y0 + 1 >= height) {
                    out[dstOff] = 0xFF.toByte()
                    out[dstOff + 1] = 0xFF.toByte()
                    out[dstOff + 2] = 0xFF.toByte()
                    out[dstOff + 3] = 0xFF.toByte()
                    continue
                }
                val fx = sx - x0
                val fy = sy - y0
                val w00 = (1.0 - fx) * (1.0 - fy)
                val w10 = fx * (1.0 - fy)
                val w01 = (1.0 - fx) * fy
                val w11 = fx * fy
                val p00 = (y0 * width + x0) * 4
                val p10 = p00 + 4
                val p01 = p00 + width * 4
                val p11 = p01 + 4
                for (c in 0 until 3) {
                    val v = (rgbaBytes[p00 + c].toInt() and 0xFF) * w00 +
                        (rgbaBytes[p10 + c].toInt() and 0xFF) * w10 +
                        (rgbaBytes[p01 + c].toInt() and 0xFF) * w01 +
                        (rgbaBytes[p11 + c].toInt() and 0xFF) * w11
                    out[dstOff + c] = v.roundToInt().coerceIn(0, 255).toByte()
                }
                out[dstOff + 3] = 0xFF.toByte()
            }
        }
        return out
    }
}
