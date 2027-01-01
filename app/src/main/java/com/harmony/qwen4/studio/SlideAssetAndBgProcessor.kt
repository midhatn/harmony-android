// SPDX-License-Identifier: Apache-2.0
// Upstream attribution: Faithfully ported from inclusionAI/ling-cookbook (MIT License,
// https://github.com/inclusionAI/ling-cookbook — image-to-editable-ppt/scripts/crop_alpha_assets.py).
package com.harmony.qwen4.studio

import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class PixelRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(1)
    val height: Int get() = (bottom - top).coerceAtLeast(1)

    fun toSlideBboxPx(): SlideBboxPx = SlideBboxPx(
        x = left.toDouble(),
        y = top.toDouble(),
        width = width.toDouble(),
        height = height.toDouble(),
    )
}

data class CroppedRasterAsset(
    val name: String,
    val relPath: String,
    val rect: PixelRect,
    val width: Int,
    val height: Int,
    val pngBytes: ByteArray,
)

/**
 * Optional RGBA layer-decomposition hook allowing `Ming-Image-0.2-Design` /
 * `Ming-Image-0.1-Design-Layer` RGBA layers to plug in cleanly when present on device.
 */
interface SlideLayerDecomposer {
    suspend fun decomposeLayers(sourcePngBytes: ByteArray, roughPrompt: String): List<ByteArray>
}

/**
 * Pure-JVM & Android pixel processor enforcing the `ling-cookbook` Non-Negotiable Contract:
 * 1. **NEVER puts the untouched source slide behind editable text!** Reconstructs a clean
 *    text-free background via perimeter-ring trimmed-median bilinear surface interpolation across
 *    every detected text box and foreground artwork box.
 * 2. Physically crops foreground artwork tightly (`+4 px` default margin) at exact manifest boxes
 *    (plus alpha-bounded `detectAlphaBox` & horizontal `detectColumnGroups` matching `crop_alpha_assets.py`).
 * 3. Includes a zero-dependency pure-Kotlin RGBA PNG encoder so both JVM unit tests and Android
 *    runtime produce valid lossless PNGs with zero external Gradle dependencies.
 */
object SlideAssetAndBgProcessor {

    const val DEFAULT_CROP_MARGIN_PX: Int = 4
    const val DEFAULT_ALPHA_THRESHOLD: Int = 8
    const val MAX_RASTER_PNG_RAW_BYTES: Long = 64L * 1024L * 1024L

    /**
     * Overflow-safe 64-bit pixel count validation preventing 32-bit `width * height` wraparound.
     */
    internal fun computeCheckedPixelCount(width: Int, height: Int): Long? {
        if (width <= 0 || height <= 0) return null
        val w = width.toLong()
        val h = height.toLong()
        if (w > Long.MAX_VALUE / h) return null
        val pixels = w * h
        if (pixels <= 0L || pixels > Int.MAX_VALUE.toLong()) return null
        return pixels
    }

    /**
     * Overflow-safe 64-bit raw RGBA PNG scanline byte count capped strictly at [maxBytes] (`<= 64 MiB`).
     */
    internal fun computeCheckedRawPngBytes(
        width: Int,
        height: Int,
        maxBytes: Long = MAX_RASTER_PNG_RAW_BYTES,
    ): Long? {
        if (computeCheckedPixelCount(width, height) == null) return null
        val safeMax = maxBytes.coerceIn(1L, Int.MAX_VALUE.toLong())
        val rowBytes = 1L + width.toLong() * 4L
        if (height.toLong() > safeMax / rowBytes) return null
        val total = height.toLong() * rowBytes
        if (total <= 0L || total > safeMax) return null
        return total
    }

    /**
     * Reconstructs a clean text-free background pixel buffer by erasing every box in [eraseBoxes]
     * using trimmed-median perimeter border samples (top/bottom/left/right 2–6 px outer ring)
     * interpolated bilinearly across the box — guaranteeing zero baked source text remains!
     */
    fun reconstructCleanTextFreeBackground(
        sourcePixels: IntArray,
        width: Int,
        height: Int,
        eraseBoxes: List<PixelRect>,
    ): IntArray {
        val out = sourcePixels.copyOf()
        val expectedPixels = computeCheckedPixelCount(width, height) ?: return out
        if (out.size.toLong() < expectedPixels) return out

        for (rawBox in eraseBoxes) {
            val l = rawBox.left.coerceIn(0, width - 1)
            val t = rawBox.top.coerceIn(0, height - 1)
            val r = rawBox.right.coerceIn(l + 1, width)
            val b = rawBox.bottom.coerceIn(t + 1, height)

            val topBorder = if (t > 0) {
                sampleHorizontalStrip(out, width, height, l, r, max(0, t - 5), t)
            } else {
                IntArray(0)
            }
            val botBorder = if (b < height) {
                sampleHorizontalStrip(out, width, height, l, r, b, min(height, b + 5))
            } else {
                IntArray(0)
            }
            val leftBorder = if (l > 0) {
                sampleVerticalStrip(out, width, height, t, b, max(0, l - 5), l)
            } else {
                IntArray(0)
            }
            val rightBorder = if (r < width) {
                sampleVerticalStrip(out, width, height, t, b, r, min(width, r + 5))
            } else {
                IntArray(0)
            }

            val allRing = topBorder + botBorder + leftBorder + rightBorder
            val fallback = ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(allRing)
            val topCol = if (topBorder.isNotEmpty()) ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(topBorder) else fallback
            val botCol = if (botBorder.isNotEmpty()) ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(botBorder) else fallback
            val leftCol = if (leftBorder.isNotEmpty()) ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(leftBorder) else fallback
            val rightCol = if (rightBorder.isNotEmpty()) ArabicTextOverlayCompositor.sampleTrimmedMedianRgb(rightBorder) else fallback

            val spanX = max(1, r - l - 1).toFloat()
            val spanY = max(1, b - t - 1).toFloat()
            for (y in t until b) {
                val vy = (y - t) / spanY
                val vCol = ArabicTextOverlayCompositor.lerpArgb(topCol, botCol, vy)
                val rowOff = y * width
                for (x in l until r) {
                    val ux = (x - l) / spanX
                    val hCol = ArabicTextOverlayCompositor.lerpArgb(leftCol, rightCol, ux)
                    out[rowOff + x] = ArabicTextOverlayCompositor.lerpArgb(vCol, hCol, 0.5f)
                }
            }
        }
        return out
    }

    /**
     * Physically crops a foreground artwork region with [marginPx] (`+4 px` default) clamped
     * strictly inside `[0..width] x [0..height]` and encodes it as a standalone lossless RGBA PNG.
     */
    fun cropTightForegroundAsset(
        sourcePixels: IntArray,
        width: Int,
        height: Int,
        box: PixelRect,
        assetName: String,
        relDir: String = "assets/foreground",
        marginPx: Int = DEFAULT_CROP_MARGIN_PX,
    ): CroppedRasterAsset {
        val expectedPixels = computeCheckedPixelCount(width, height)
            ?: throw IllegalArgumentException("Invalid source dimensions (${width}x$height)")
        require(sourcePixels.size.toLong() >= expectedPixels) {
            "Source pixel buffer (${sourcePixels.size}) smaller than ${width}x$height"
        }
        val m = marginPx.coerceAtLeast(0)
        val left = (box.left - m).coerceIn(0, (width - 1).coerceAtLeast(0))
        val top = (box.top - m).coerceIn(0, (height - 1).coerceAtLeast(0))
        val right = (box.right + m).coerceIn(left + 1, width)
        val bottom = (box.bottom + m).coerceIn(top + 1, height)
        val cw = right - left
        val ch = bottom - top
        val cropPixelCount = computeCheckedPixelCount(cw, ch)
            ?: throw IllegalArgumentException("Invalid crop dimensions (${cw}x$ch)")
        require(computeCheckedRawPngBytes(cw, ch) != null) {
            "Cropped RGBA PNG exceeds ${MAX_RASTER_PNG_RAW_BYTES / (1024L * 1024L)} MiB safety cap (${cw}x$ch)"
        }
        val cropPixels = IntArray(cropPixelCount.toInt())
        for (y in 0 until ch) {
            System.arraycopy(sourcePixels, (top + y) * width + left, cropPixels, y * cw, cw)
        }
        val cleanName = assetName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "asset" }
        val cleanDir = relDir.trim('/').ifBlank { "assets" }
        return CroppedRasterAsset(
            name = cleanName,
            relPath = "$cleanDir/$cleanName.png",
            rect = PixelRect(left, top, right, bottom),
            width = cw,
            height = ch,
            pngBytes = encodeRgbaPng(cropPixels, cw, ch),
        )
    }

    /**
     * Detects the tight alpha-bounded box of a transparent RGBA layer (`alpha > threshold`) with
     * [marginPx] padding — faithful Kotlin port of `crop_alpha_assets.py::padded_box`.
     */
    fun detectAlphaBox(
        rgbaPixels: IntArray,
        width: Int,
        height: Int,
        threshold: Int = DEFAULT_ALPHA_THRESHOLD,
        marginPx: Int = DEFAULT_CROP_MARGIN_PX,
        xBounds: Pair<Int, Int>? = null,
    ): PixelRect? {
        val expectedPixels = computeCheckedPixelCount(width, height) ?: return null
        if (rgbaPixels.size.toLong() < expectedPixels) return null
        val x0 = (xBounds?.first ?: 0).coerceIn(0, width)
        val x1 = (xBounds?.second ?: width).coerceIn(x0, width)
        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            val rowOff = y * width
            for (x in x0 until x1) {
                val a = (rgbaPixels[rowOff + x] ushr 24) and 0xFF
                if (a > threshold) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        if (maxX < 0 || maxY < 0) return null
        val m = marginPx.coerceAtLeast(0)
        return PixelRect(
            left = max(0, minX - m),
            top = max(0, minY - m),
            right = min(width, maxX + 1 + m),
            bottom = min(height, maxY + 1 + m),
        )
    }

    /**
     * Splits a horizontal row of spatially separated RGBA assets into `(left, right)` column groups
     * — faithful Kotlin port of `crop_alpha_assets.py::column_groups`.
     */
    fun detectColumnGroups(
        rgbaPixels: IntArray,
        width: Int,
        height: Int,
        threshold: Int = DEFAULT_ALPHA_THRESHOLD,
        maxGap: Int = 8,
        minAlphaPixels: Int = 20,
    ): List<Pair<Int, Int>> {
        val expectedPixels = computeCheckedPixelCount(width, height) ?: return emptyList()
        if (rgbaPixels.size.toLong() < expectedPixels) return emptyList()
        val colCounts = IntArray(width)
        for (y in 0 until height) {
            val rowOff = y * width
            for (x in 0 until width) {
                if (((rgbaPixels[rowOff + x] ushr 24) and 0xFF) > threshold) {
                    colCounts[x]++
                }
            }
        }
        val activeCols = (0 until width).filter { colCounts[it] > 0 }
        if (activeCols.isEmpty()) return emptyList()

        val groups = mutableListOf<Pair<Int, Int>>()
        var start = activeCols.first()
        var prev = start
        for (i in 1 until activeCols.size) {
            val x = activeCols[i]
            if (x - prev - 1 > maxGap) {
                groups += start to (prev + 1)
                start = x
            }
            prev = x
        }
        groups += start to (prev + 1)
        return groups.filter { (l, r) ->
            var sum = 0
            for (x in l until r) sum += colCounts[x]
            sum >= minAlphaPixels
        }
    }

    /**
     * Zero-dependency pure-Kotlin lossless 32-bit RGBA PNG encoder (standard PNG signature + IHDR +
     * zlib-compressed IDAT + IEND with valid IEEE CRC32). Works identically on JVM tests & Android!
     */
    fun encodeRgbaPng(argbPixels: IntArray, width: Int, height: Int): ByteArray {
        val expectedPixels = computeCheckedPixelCount(width, height)
            ?: throw IllegalArgumentException("Invalid PNG dimensions (${width}x$height)")
        require(argbPixels.size.toLong() >= expectedPixels) {
            "ARGB pixel buffer (${argbPixels.size}) smaller than ${width}x$height"
        }
        val rawBytesLong = computeCheckedRawPngBytes(width, height)
            ?: throw IllegalArgumentException("RGBA PNG exceeds ${MAX_RASTER_PNG_RAW_BYTES / (1024L * 1024L)} MiB safety cap (${width}x$height)")
        val raw = ByteArray(rawBytesLong.toInt())
        var dst = 0
        for (y in 0 until height) {
            raw[dst++] = 0 // Filter type 0 (None)
            val rowOff = y * width
            for (x in 0 until width) {
                val p = argbPixels[rowOff + x]
                raw[dst++] = ((p ushr 16) and 0xFF).toByte() // R
                raw[dst++] = ((p ushr 8) and 0xFF).toByte() // G
                raw[dst++] = (p and 0xFF).toByte() // B
                raw[dst++] = ((p ushr 24) and 0xFF).toByte() // A
            }
        }
        val compressed = deflateZlib(raw)
        val out = ByteArrayOutputStream(compressed.size + 64)
        // PNG Signature
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        // IHDR
        val ihdr = ByteArrayOutputStream(13).apply {
            writeIntBE(width)
            writeIntBE(height)
            write(8) // bit depth
            write(6) // color type RGBA
            write(0) // compression
            write(0) // filter
            write(0) // interlace
        }.toByteArray()
        writePngChunk(out, "IHDR", ihdr)
        writePngChunk(out, "IDAT", compressed)
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun sampleHorizontalStrip(
        pixels: IntArray,
        width: Int,
        height: Int,
        xStart: Int,
        xEnd: Int,
        yStart: Int,
        yEnd: Int,
    ): IntArray {
        val xs = xStart.coerceIn(0, width)
        val xe = xEnd.coerceIn(xs, width)
        val ys = yStart.coerceIn(0, height)
        val ye = yEnd.coerceIn(ys, height)
        if (xe <= xs || ye <= ys) return IntArray(0)
        val stepX = max(1, (xe - xs) / 16)
        val out = ArrayList<Int>(32)
        for (y in ys until ye) {
            val rowOff = y * width
            var x = xs
            while (x < xe) {
                out += pixels[rowOff + x]
                x += stepX
            }
        }
        return out.toIntArray()
    }

    private fun sampleVerticalStrip(
        pixels: IntArray,
        width: Int,
        height: Int,
        yStart: Int,
        yEnd: Int,
        xStart: Int,
        xEnd: Int,
    ): IntArray {
        val xs = xStart.coerceIn(0, width)
        val xe = xEnd.coerceIn(xs, width)
        val ys = yStart.coerceIn(0, height)
        val ye = yEnd.coerceIn(ys, height)
        if (xe <= xs || ye <= ys) return IntArray(0)
        val stepY = max(1, (ye - ys) / 16)
        val out = ArrayList<Int>(32)
        var y = ys
        while (y < ye) {
            val rowOff = y * width
            for (x in xs until xe) {
                out += pixels[rowOff + x]
            }
            y += stepY
        }
        return out.toIntArray()
    }

    private fun deflateZlib(raw: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION)
        deflater.setInput(raw)
        deflater.finish()
        val baos = ByteArrayOutputStream(raw.size / 2 + 32)
        val buf = ByteArray(4096)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            if (n > 0) baos.write(buf, 0, n)
        }
        deflater.end()
        return baos.toByteArray()
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.writeIntBE(data.size)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value
        out.writeIntBE(crc.toInt())
    }

    private fun ByteArrayOutputStream.writeIntBE(v: Int) {
        write((v ushr 24) and 0xFF)
        write((v ushr 16) and 0xFF)
        write((v ushr 8) and 0xFF)
        write(v and 0xFF)
    }
}
