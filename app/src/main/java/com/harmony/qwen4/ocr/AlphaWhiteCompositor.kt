// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

/**
 * Clean-room alpha-to-white page compositor (`cactus#233`) preventing transparent PNGs/WebPs
 * containing dark ink (e.g., black Arabic/English text, equations, receipts, or logos on alpha=0)
 * from collapsing into solid black rectangles when packed into RGB/JPEG for OCR or Vision QA.
 *
 * Design invariants:
 * - Opaque bitmaps (`!bitmap.hasAlpha()`) take a zero-copy, zero-allocation fast path.
 * - Transparent or semi-transparent pixels composite via exact Porter-Duff `SRC_OVER` onto opaque
 *   white (`0xFFFFFFFF`), preserving antialiased text edge gradients (e.g. 228 shades instead of 1).
 * - Pure-JVM pixel helpers allow deterministic unit testing without Android framework stubs.
 */
object AlphaWhiteCompositor {

    const val OPAQUE_WHITE_ARGB: Int = 0xFFFFFFFF.toInt()

    /**
     * Composites non-premultiplied `0xAARRGGBB` [pixels] onto opaque white (`0xFFFFFFFF`).
     * Returns a newly allocated opaque `IntArray` without mutating [pixels].
     */
    fun compositeArgbPixelsOnWhite(
        pixels: IntArray,
        width: Int,
        height: Int,
    ): IntArray {
        require(width > 0 && height > 0) { "Invalid dimensions (${width}x$height)" }
        val countLong = width.toLong() * height.toLong()
        require(countLong in 1L..Int.MAX_VALUE.toLong() && pixels.size.toLong() >= countLong) {
            "Pixel buffer too small for ${width}x$height"
        }
        val count = countLong.toInt()
        val out = IntArray(count)
        for (i in 0 until count) {
            val px = pixels[i]
            val a = (px ushr 24) and 0xFF
            if (a == 255) {
                out[i] = px
            } else if (a == 0) {
                out[i] = OPAQUE_WHITE_ARGB
            } else {
                val invA = 255 - a
                val r = (((px ushr 16) and 0xFF) * a + 255 * invA + 127) / 255
                val g = (((px ushr 8) and 0xFF) * a + 255 * invA + 127) / 255
                val b = ((px and 0xFF) * a + 255 * invA + 127) / 255
                out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /**
     * Returns `true` if any pixel in [pixels] has alpha `< 255`.
     */
    fun hasAnyTransparentPixel(pixels: IntArray): Boolean {
        for (px in pixels) {
            if (((px ushr 24) and 0xFF) < 255) return true
        }
        return false
    }

    /**
     * Counts distinct packed RGB values in an `0xAARRGGBB` pixel buffer (ignoring alpha),
     * useful for verifying antialiased contrast preservation vs black-on-black collapse.
     */
    fun countDistinctRgbShades(pixels: IntArray): Int {
        val seen = HashSet<Int>(minOf(pixels.size, 256))
        for (px in pixels) {
            seen += (px and 0x00FFFFFF)
        }
        return seen.size
    }

    /**
     * Composites a tightly packed `[R, G, B, A]` byte buffer onto opaque white in-place.
     * Supports both Android premultiplied `Bitmap.copyPixelsToBuffer` layouts and straight alpha.
     */
    fun compositeRgbaBytesOnWhiteInPlace(
        rgba: ByteArray,
        premultiplied: Boolean = true,
    ): ByteArray = WaraqaOcrSessionManager.compositeRgbaBytesInPlaceOnWhite(
        rgba = rgba,
        premultiplied = premultiplied,
    )

    /**
     * Android [Bitmap] white-compositor invoked before RGB/JPEG packing for OCR & Vision inputs:
     * - Returns [src] directly (zero copy) when `!src.hasAlpha()`.
     * - When `src.hasAlpha()` is true, allocates an opaque `ARGB_8888` surface filled with
     *   [Color.WHITE] and draws [src] onto it (`SRC_OVER`). Callers must recycle the returned
     *   bitmap in `finally {}` if `result !== src`.
     */
    fun compositeBitmapOnWhiteIfAlpha(src: Bitmap): Bitmap {
        if (!src.hasAlpha() || src.width <= 0 || src.height <= 0) {
            return src
        }
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(src, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        out.setHasAlpha(false)
        return out
    }
}
