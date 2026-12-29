// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.image

import android.graphics.Bitmap

/**
 * Thread-safe reusable RGB-24 -> ARGB-8888 progressive preview pixel decoder for Image Studio.
 *
 * Eliminates repeated `IntArray(width * height)` allocations across progressive diffusion preview
 * frames and runs strictly off the Main Thread (`Dispatchers.Default`). Call [clear] when an
 * image job completes or cancels so zero scratch memory lingers while idle.
 */
class RgbPreviewPixelDecoder(
    private val maxPixels: Int = DEFAULT_MAX_PREVIEW_PIXELS,
) {
    private val lock = Any()
    private var scratchPixels: IntArray? = null
    private var allocationCount: Int = 0

    val backingAllocationCount: Int
        get() = synchronized(lock) { allocationCount }

    val retainedCapacity: Int
        get() = synchronized(lock) { scratchPixels?.size ?: 0 }

    /**
     * Converts packed 24-bit `[R, G, B]` [rgb] bytes into an ARGB `IntArray` backed by a reusable
     * scratch buffer (returning `null` fail-closed if dimensions or length are invalid).
     * Callers requiring an independent array copy must copy before releasing the decoder;
     * [decodeRgbToBitmap] holds the lock across `Bitmap.createBitmap(...)` which copies immediately
     * into native Skia memory.
     */
    fun decodeRgbToArgbPixels(
        rgb: ByteArray,
        width: Int,
        height: Int,
    ): IntArray? {
        if (width <= 0 || height <= 0) return null
        val countLong = width.toLong() * height.toLong()
        if (countLong <= 0L || countLong > maxPixels.toLong()) return null
        val requiredRgbBytes = countLong * 3L
        if (rgb.size.toLong() < requiredRgbBytes) return null
        val pixelCount = countLong.toInt()
        return synchronized(lock) {
            val pixels = obtainScratchLocked(pixelCount)
            packRgbIntoArgb(rgb, pixels, pixelCount)
            pixels
        }
    }

    /**
     * Decodes packed RGB-24 preview bytes into an immutable ARGB_8888 [Bitmap] while reusing the
     * internal `IntArray` scratch under [lock].
     */
    fun decodeRgbToBitmap(
        rgb: ByteArray,
        width: Int,
        height: Int,
    ): Bitmap? {
        if (width <= 0 || height <= 0) return null
        val countLong = width.toLong() * height.toLong()
        if (countLong <= 0L || countLong > maxPixels.toLong()) return null
        val requiredRgbBytes = countLong * 3L
        if (rgb.size.toLong() < requiredRgbBytes) return null
        val pixelCount = countLong.toInt()
        return synchronized(lock) {
            val pixels = obtainScratchLocked(pixelCount)
            packRgbIntoArgb(rgb, pixels, pixelCount)
            Bitmap.createBitmap(pixels, 0, width, width, height, Bitmap.Config.ARGB_8888)
        }
    }

    fun clear() {
        synchronized(lock) {
            scratchPixels = null
        }
    }

    private fun obtainScratchLocked(pixelCount: Int): IntArray {
        val existing = scratchPixels
        if (existing != null && existing.size >= pixelCount) {
            return existing
        }
        val fresh = IntArray(pixelCount)
        scratchPixels = fresh
        allocationCount++
        return fresh
    }

    private fun packRgbIntoArgb(rgb: ByteArray, dst: IntArray, pixelCount: Int) {
        var j = 0
        for (i in 0 until pixelCount) {
            val r = rgb[j].toInt() and 0xFF
            val g = rgb[j + 1].toInt() and 0xFF
            val b = rgb[j + 2].toInt() and 0xFF
            dst[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            j += 3
        }
    }

    companion object {
        // Matches HarmonyImageService.MAX_PREVIEW_IPC_BYTES (196,608 B / 3 = 65,536 pixels = 256x256)
        const val DEFAULT_MAX_PREVIEW_PIXELS: Int = 256 * 256
    }
}
