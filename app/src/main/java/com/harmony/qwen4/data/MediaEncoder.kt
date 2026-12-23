// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File

/**
 * Adaptive temporal sampling plan for Qwen4-35B-A3B `Q4V1` 3D M-RoPE video QA.
 */
data class VideoSamplingPlan(
    val frameCount: Int,
    val durationMs: Long,
    val timestampsUs: List<Long>,
    val effectiveFps: Double,
    val temporalGridT: Int,
)

/**
 * Encodes user-picked photos, full-resolution camera captures (with EXIF auto-rotation),
 * and adaptive multi-frame videos (`4..16` even frames via `OPTION_CLOSEST` for real temporal
 * motion QA) into bounded base64 JPEG data URIs matching Harmony's native C `http_server.c`
 * multimodal parser.
 */
object MediaEncoder {

    private const val CAMERA_CAPTURE_DIR = "camera_captures"
    private const val STALE_CAPTURE_AGE_MS = 10L * 60L * 1000L

    const val MIN_VIDEO_FRAMES: Int = 4
    const val MAX_VIDEO_FRAMES: Int = 16
    const val VIDEO_FRAMES_FAST: Int = 8
    const val VIDEO_FRAMES_BALANCED: Int = 12
    const val VIDEO_FRAMES_DETAILED: Int = 16

    const val FRAME_EXTRACT_PRIMARY_OPTION: Int = MediaMetadataRetriever.OPTION_CLOSEST
    const val FRAME_EXTRACT_FALLBACK_OPTION: Int = MediaMetadataRetriever.OPTION_CLOSEST_SYNC

    /**
     * Creates a scoped cache file inside `<cacheDir>/camera_captures/` for
     * `ActivityResultContracts.TakePicture()` via `FileProvider` (zero CAMERA permission)
     * and opportunistically prunes any stale temp captures older than 10 minutes.
     */
    fun createTempCameraFile(context: Context, nowMs: Long = System.currentTimeMillis()): File {
        val dir = File(context.cacheDir, CAMERA_CAPTURE_DIR).apply { mkdirs() }
        pruneStaleCameraFiles(dir, nowMs)
        return File(dir, "snap_$nowMs.jpg")
    }

    fun pruneStaleCameraFiles(dir: File, nowMs: Long = System.currentTimeMillis()): Int {
        if (!dir.isDirectory) return 0
        var removed = 0
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (nowMs - f.lastModified()) > STALE_CAPTURE_AGE_MS) {
                if (f.delete()) removed++
            }
        }
        return removed
    }

    suspend fun encodeImageUri(context: Context, uri: Uri, maxDim: Int = 1024): Result<MediaAttachment> =
        withContext(Dispatchers.IO) {
            try {
                val cr = context.contentResolver
                val orientation = runCatching {
                    cr.openInputStream(uri)?.use { stream ->
                        ExifInterface(stream).getAttributeInt(
                            ExifInterface.TAG_ORIENTATION,
                            ExifInterface.ORIENTATION_NORMAL,
                        )
                    }
                }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL

                val decoded = decodeTwoPassFromStream(
                    openStream = { cr.openInputStream(uri) },
                    readBounds = { stream ->
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeStream(stream, null, bounds)
                        bounds.outWidth to bounds.outHeight
                    },
                    maxDim = maxDim,
                    decodeWithSampleSize = { stream, sampleSize ->
                        val decodeOpts = BitmapFactory.Options().apply {
                            inSampleSize = sampleSize
                        }
                        BitmapFactory.decodeStream(stream, null, decodeOpts)
                    },
                ).getOrElse { return@withContext Result.failure(it) }

                encodeDecodedBitmap(decoded, orientation = orientation, label = "Photo", maxDim = maxDim, quality = 86)
            } catch (t: Throwable) {
                Result.failure(t)
            }
        }

    /**
     * Encodes a full-resolution camera capture written by `TakePicture()`, streaming directly
     * from disk via `BitmapFactory.decodeFile` with `inSampleSize` (zero full-file `readBytes()`
     * peak), applying EXIF auto-rotation and crisp scaling up to `maxDim`, then deleting the
     * temporary file from cache (`0 B` storage leak).
     */
    suspend fun encodeCameraFile(
        context: Context,
        file: File,
        maxDim: Int = 1024,
    ): Result<MediaAttachment> = withContext(Dispatchers.IO) {
        try {
            if (!file.isFile || file.length() <= 0L) {
                return@withContext Result.failure(IllegalStateException("Camera photo was empty"))
            }
            val orientation = runCatching {
                ExifInterface(file.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return@withContext Result.failure(IllegalStateException("Unsupported camera image format"))
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = computeSubsampleFactor(bounds.outWidth, bounds.outHeight, maxDim)
            }
            val decoded = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
                ?: return@withContext Result.failure(IllegalStateException("Unsupported camera image format"))

            encodeDecodedBitmap(decoded, orientation = orientation, label = "Photo", maxDim = maxDim, quality = 88)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            runCatching { if (file.exists()) file.delete() }
            runCatching { pruneStaleCameraFiles(File(context.cacheDir, CAMERA_CAPTURE_DIR)) }
        }
    }

    /**
     * Computes an adaptive even-count temporal sampling plan (`4..16` frames -> `grid_t = 2..8`)
     * tailored to clip duration and [VisionPreset] (`FAST=8`, `BALANCED=12`, `DETAILED=16`, with
     * short clips `< 2s` cleanly clamped to `4..8` even frames) and exact midpoint timestamps so
     * effective `fps = frameCount / durationSec` aligns `Q4V1` `<t seconds>` tokens with wall-clock time.
     */
    fun computeAdaptiveVideoSamplingPlan(
        durationMs: Long,
        preset: VisionPreset = VisionPreset.BALANCED,
    ): VideoSamplingPlan {
        val safeDurMs = durationMs.coerceAtLeast(500L)
        val presetTarget = when (preset) {
            VisionPreset.FAST -> VIDEO_FRAMES_FAST
            VisionPreset.BALANCED -> VIDEO_FRAMES_BALANCED
            VisionPreset.DETAILED -> VIDEO_FRAMES_DETAILED
        }
        val rawFrames = when {
            safeDurMs < 1_000L -> MIN_VIDEO_FRAMES
            safeDurMs < 1_500L -> minOf(presetTarget, 6)
            safeDurMs < 2_000L -> minOf(presetTarget, 8)
            else -> presetTarget
        }
        val evenFrames = ((rawFrames / 2) * 2).coerceIn(MIN_VIDEO_FRAMES, MAX_VIDEO_FRAMES)
        val durUs = safeDurMs * 1_000L
        val timestampsUs = List(evenFrames) { idx ->
            val frac = (idx + 0.5) / evenFrames.toDouble()
            (durUs.toDouble() * frac).toLong().coerceIn(0L, durUs)
        }
        val effectiveFps = computeEffectiveVideoFps(evenFrames, safeDurMs)
        return VideoSamplingPlan(
            frameCount = evenFrames,
            durationMs = safeDurMs,
            timestampsUs = timestampsUs,
            effectiveFps = effectiveFps,
            temporalGridT = evenFrames / 2,
        )
    }

    /**
     * Computes true effective `fps = extractedFrameCount / durationSec` (bounded safely to
     * `0.001..30.0` so both short 16-frame clips up to 8+ fps and long 10+ minute videos keep
     * accurate wall-clock midpoint timestamps `<t seconds>` without desync).
     */
    fun computeEffectiveVideoFps(extractedFrameCount: Int, durationMs: Long): Double {
        val count = extractedFrameCount.coerceAtLeast(1).toDouble()
        val durationSec = durationMs.coerceAtLeast(500L).toDouble() / 1_000.0
        return (count / durationSec).coerceIn(0.001, 30.0)
    }

    /**
     * Guarantees an even frame count (`>= 2`) matching `Q4V1`'s `TEMPORAL_PATCH_SIZE = 2` contract
     * even when individual timestamps fail to decode (`#135`).
     */
    internal fun normalizeEvenVideoFrames(frames: List<String>): List<String> = when {
        frames.isEmpty() -> emptyList()
        frames.size == 1 -> listOf(frames[0], frames[0])
        frames.size % 2 == 1 -> frames.dropLast(1)
        else -> frames
    }

    /**
     * Extracts a frame at [timeUs] using [MediaMetadataRetriever.OPTION_CLOSEST] FIRST so real
     * inter-frame motion across 2–5s GOP phone MP4s is preserved (never returning duplicate
     * I-frames!), falling back to [MediaMetadataRetriever.OPTION_CLOSEST_SYNC] ONLY when
     * `OPTION_CLOSEST` returns null on a malformed clip.
     */
    internal fun <T> extractFrameWithClosestFallback(
        timeUs: Long,
        decodeAt: (timeUs: Long, option: Int?) -> T?,
    ): T? {
        return decodeAt(timeUs, FRAME_EXTRACT_PRIMARY_OPTION)
            ?: decodeAt(timeUs, FRAME_EXTRACT_FALLBACK_OPTION)
            ?: decodeAt(timeUs, null)
    }

    suspend fun encodeVideoFrames(
        context: Context,
        uri: Uri,
        preset: VisionPreset = VisionPreset.BALANCED,
        maxDim: Int = preset.maxDim,
    ): Result<MediaAttachment> =
        withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, uri)
                val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                if (hasVideo != null && !hasVideo.equals("yes", ignoreCase = true)) {
                    return@withContext Result.failure(IllegalStateException("Selected file has no video track"))
                }
                val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.coerceAtLeast(500L)
                    ?: 4000L
                val safeMaxDim = maxDim.coerceIn(64, 2048)
                val plan = computeAdaptiveVideoSamplingPlan(durMs, preset)
                val jpegQuality = if (plan.frameCount >= 12) 78 else 80
                val uris = ArrayList<String>(plan.frameCount)
                var consecutiveMisses = 0
                for (timeUs in plan.timestampsUs) {
                    val bmp = extractFrameWithClosestFallback(timeUs) { ts, opt ->
                        if (opt != null) {
                            runCatching { retriever.getScaledFrameAtTime(ts, opt, safeMaxDim, safeMaxDim) }.getOrNull()
                        } else {
                            runCatching {
                                retriever.getScaledFrameAtTime(
                                    ts,
                                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                    safeMaxDim,
                                    safeMaxDim,
                                )
                            }.getOrNull()
                        }
                    }
                    if (bmp != null) {
                        consecutiveMisses = 0
                        val scaled = scaleBitmap(bmp, safeMaxDim)
                        uris += bitmapToJpegDataUri(scaled, quality = jpegQuality)
                        if (scaled !== bmp) scaled.recycle()
                        bmp.recycle()
                    } else {
                        consecutiveMisses++
                        if (uris.isEmpty() && consecutiveMisses >= 3) {
                            break
                        }
                    }
                }
                val evenUris = normalizeEvenVideoFrames(uris)
                if (evenUris.isEmpty()) {
                    return@withContext Result.failure(IllegalStateException("Could not extract video frames"))
                }
                val fps = computeEffectiveVideoFps(evenUris.size, plan.durationMs)
                Result.success(
                    MediaAttachment(
                        kind = MediaAttachment.Kind.VIDEO,
                        label = "Video (${evenUris.size}f)",
                        dataUris = evenUris,
                        fps = fps,
                    ),
                )
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                runCatching { retriever.release() }
            }
        }

    suspend fun encodeVideo4Frames(
        context: Context,
        uri: Uri,
        maxDim: Int = 768,
        preset: VisionPreset = VisionPreset.BALANCED,
    ): Result<MediaAttachment> = encodeVideoFrames(context, uri, preset = preset, maxDim = maxDim)

    suspend fun encodeBitmap(bitmap: Bitmap, label: String = "Photo", maxDim: Int = 1024): Result<MediaAttachment> =
        withContext(Dispatchers.IO) {
            try {
                val scaled = scaleBitmap(bitmap, maxDim)
                val uriStr = bitmapToJpegDataUri(scaled, quality = 86)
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

    fun decodeDataUriThumbnail(dataUri: String, maxThumbDim: Int = 256): Bitmap? {
        return try {
            val comma = dataUri.indexOf(',')
            if (comma <= 0) return null
            val bytes = Base64.decode(dataUri.substring(comma + 1), Base64.DEFAULT)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
            val safeMaxThumb = maxThumbDim.coerceAtLeast(1)
            var sample = 1
            while (longest / (sample * 2) >= safeMaxThumb) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Pure JVM-testable two-pass stream image decoder:
     * 1. Opens the stream, inspects bounds (`inJustDecodeBounds = true` returns `null` by Android
     *    contract while populating `outWidth`/`outHeight`), closes the bounds stream, and validates
     *    positive dimensions.
     * 2. Re-opens a fresh stream with computed `inSampleSize`, decodes, and closes it cleanly.
     */
    internal fun <S : Closeable, B> decodeTwoPassFromStream(
        openStream: () -> S?,
        readBounds: (S) -> Pair<Int, Int>,
        maxDim: Int,
        decodeWithSampleSize: (S, Int) -> B?,
    ): Result<B> {
        val boundsStream = openStream()
            ?: return Result.failure(IllegalStateException("Unable to read image"))
        val (outWidth, outHeight) = boundsStream.use { readBounds(it) }
        if (outWidth <= 0 || outHeight <= 0) {
            return Result.failure(IllegalStateException("Unsupported image format"))
        }
        val sampleSize = computeSubsampleFactor(outWidth, outHeight, maxDim)
        val decodeStream = openStream()
            ?: return Result.failure(IllegalStateException("Unable to read image"))
        val decoded = decodeStream.use { decodeWithSampleSize(it, sampleSize) }
            ?: return Result.failure(IllegalStateException("Unsupported image format"))
        return Result.success(decoded)
    }

    internal fun computeSubsampleFactor(outWidth: Int, outHeight: Int, maxDim: Int): Int {
        val safeMaxDim = maxDim.coerceAtLeast(1)
        val longest = maxOf(outWidth, outHeight).coerceAtLeast(1)
        var sample = 1
        while (longest / (sample * 2) >= safeMaxDim * 2) sample *= 2
        return sample
    }

    private fun encodeDecodedBitmap(
        decoded: Bitmap,
        orientation: Int,
        label: String,
        maxDim: Int,
        quality: Int,
    ): Result<MediaAttachment> {
        val oriented = applyExifOrientation(decoded, orientation)
        val scaled = scaleBitmap(oriented, maxDim)
        val uriStr = bitmapToJpegDataUri(scaled, quality = quality)
        if (scaled !== oriented) scaled.recycle()
        if (oriented !== decoded) oriented.recycle()
        decoded.recycle()
        return Result.success(
            MediaAttachment(
                kind = MediaAttachment.Kind.IMAGE,
                label = label,
                dataUris = listOf(uriStr),
            ),
        )
    }

    private fun applyExifOrientation(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                m.postRotate(90f)
                m.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                m.postRotate(270f)
                m.postScale(-1f, 1f)
            }
            else -> return src
        }
        return runCatching {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        }.getOrDefault(src)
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
