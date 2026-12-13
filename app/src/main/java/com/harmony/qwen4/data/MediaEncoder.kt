// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Encodes user-picked images and 4-frame videos into bounded base64 JPEG data URIs
 * matching Harmony's native C `http_server.c` multimodal parser.
 */
object MediaEncoder {

    suspend fun encodeImageUri(context: Context, uri: Uri, maxDim: Int = 1024): Result<MediaAttachment> =
        withContext(Dispatchers.IO) {
            try {
                val cr = context.contentResolver
                val rawBytes = cr.openInputStream(uri)?.use { it.readBytes() }
                    ?: return@withContext Result.failure(IllegalStateException("Unable to read image"))
                val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size)
                    ?: return@withContext Result.failure(IllegalStateException("Unsupported image format"))
                val scaled = scaleBitmap(decoded, maxDim)
                val uriStr = bitmapToJpegDataUri(scaled, quality = 85)
                if (scaled !== decoded) scaled.recycle()
                decoded.recycle()
                Result.success(
                    MediaAttachment(
                        kind = MediaAttachment.Kind.IMAGE,
                        label = "Image",
                        dataUris = listOf(uriStr),
                    ),
                )
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    suspend fun encodeVideo4Frames(context: Context, uri: Uri, maxDim: Int = 768): Result<MediaAttachment> =
        withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.coerceAtLeast(1000L)
                    ?: 4000L
                val frameCount = 4
                val uris = mutableListOf<String>()
                for (i in 0 until frameCount) {
                    val frac = (i + 0.5) / frameCount.toDouble()
                    val timeUs = (durMs * 1000.0 * frac).toLong()
                    val bmp = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: retriever.getFrameAtTime(timeUs)
                    if (bmp != null) {
                        val scaled = scaleBitmap(bmp, maxDim)
                        uris += bitmapToJpegDataUri(scaled, quality = 80)
                        if (scaled !== bmp) scaled.recycle()
                        bmp.recycle()
                    }
                }
                if (uris.isEmpty()) {
                    return@withContext Result.failure(IllegalStateException("Could not extract video frames"))
                }
                val fps = (uris.size.toDouble() / (durMs / 1000.0)).coerceIn(0.25, 4.0)
                Result.success(
                    MediaAttachment(
                        kind = MediaAttachment.Kind.VIDEO,
                        label = "Video (${uris.size}f)",
                        dataUris = uris,
                        fps = fps,
                    ),
                )
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                runCatching { retriever.release() }
            }
        }

    suspend fun encodeBitmap(bitmap: Bitmap, label: String = "Camera", maxDim: Int = 768): Result<MediaAttachment> =
        withContext(Dispatchers.IO) {
            try {
                val scaled = scaleBitmap(bitmap, maxDim)
                val uriStr = bitmapToJpegDataUri(scaled, quality = 85)
                if (scaled !== bitmap) scaled.recycle()
                Result.success(
                    MediaAttachment(
                        kind = MediaAttachment.Kind.IMAGE,
                        label = label,
                        dataUris = listOf(uriStr),
                    ),
                )
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    fun decodeDataUriThumbnail(dataUri: String, maxThumbDim: Int = 144): Bitmap? {
        return try {
            val comma = dataUri.indexOf(',')
            if (comma <= 0) return null
            val bytes = Base64.decode(dataUri.substring(comma + 1), Base64.DEFAULT)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
            var sample = 1
            while (longest / (sample * 2) >= maxThumbDim) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }

    private fun scaleBitmap(src: Bitmap, maxDim: Int): Bitmap {
        val w = src.width
        val h = src.height
        val longest = maxOf(w, h)
        if (longest <= maxDim || w <= 0 || h <= 0) return src
        val ratio = maxDim.toFloat() / longest.toFloat()
        val nw = (w * ratio).toInt().coerceAtLeast(1)
        val nh = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, nw, nh, true)
    }

    private fun bitmapToJpegDataUri(bmp: Bitmap, quality: Int): String {
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        return "data:image/jpeg;base64,$b64"
    }
}
