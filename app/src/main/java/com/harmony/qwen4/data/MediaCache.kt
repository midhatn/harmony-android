// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * Zero-jank 144 Hz image pipeline + content-addressed persistent disk cache.
 *
 * - Disk layout:
 *     `<filesDir>/media/<sha256_16>.jpg`        (full compressed image, survives app restarts)
 *     `<filesDir>/media/thumbs/<sha256_16>.jpg` (<= 256px pre-scaled JPEG thumbnail)
 * - RAM cache: bounded `LruCache<String, Bitmap>` capped at `min(maxMemory / 8, 24 MiB)`
 *   decoding opaque thumbnails in `Bitmap.Config.RGB_565` (2x smaller RAM footprint).
 * - All decoding and disk I/O run strictly on `Dispatchers.IO` (zero main-thread jank).
 */
object MediaCache {

    private const val MEDIA_DIR = "media"
    private const val THUMBS_SUBDIR = "thumbs"
    private const val SHARED_MEDIA_DIR = "shared_media"
    private const val EXPORTS_DIR = "exports"
    private const val STALE_SHARE_AGE_MS = 30L * 60L * 1000L
    private const val MAX_CACHE_BYTES = 24 * 1024 * 1024
    const val INLINE_SHARE_CHAR_LIMIT = 96_000

    private val thumbCache: LruCache<String, Bitmap> by lazy {
        val budget = ((Runtime.getRuntime().maxMemory() / 8L)
            .coerceIn(4L * 1024L * 1024L, MAX_CACHE_BYTES.toLong())).toInt()
        object : LruCache<String, Bitmap>(budget) {
            override fun sizeOf(key: String, value: Bitmap): Int =
                value.allocationByteCount.coerceAtLeast(1024)
        }
    }

    /**
     * Deterministic content-addressed filename `<first16HexOfSha256>.jpg` (pure, JVM unit-testable).
     */
    fun hashFilenameForBytes(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX_CHARS[b ushr 4])
            sb.append(HEX_CHARS[b and 0x0F])
        }
        return "$sb.jpg"
    }

    /**
     * Validates that a disk media ref is a safe flat filename (no path traversal).
     */
    fun isSafeMediaRef(ref: String): Boolean {
        if (ref.isBlank() || ref.startsWith("data:")) return false
        if (ref.contains('/') || ref.contains('\\') || ref.contains("..")) return false
        return ref.endsWith(".jpg", ignoreCase = true) && ref.length in 5..64
    }

    fun mediaDir(context: Context): File = File(context.filesDir, MEDIA_DIR).apply { mkdirs() }

    fun thumbsDir(context: Context): File = File(mediaDir(context), THUMBS_SUBDIR).apply { mkdirs() }

    fun resolveFullFile(context: Context, ref: String): File? {
        if (!isSafeMediaRef(ref)) return null
        return File(mediaDir(context), ref)
    }

    fun resolveThumbFile(context: Context, ref: String): File? {
        if (!isSafeMediaRef(ref)) return null
        return File(thumbsDir(context), ref)
    }

    /**
     * Persists a `data:image/...;base64,...` URI into content-addressed disk storage plus a
     * pre-scaled `<= 256px` JPEG thumbnail so photos survive app restarts without bloating SQLite.
     */
    suspend fun saveDataUriToDisk(context: Context, dataUri: String, thumbMaxDim: Int = 256): String? =
        withContext(Dispatchers.IO) {
            try {
                val rawBytes = decodeDataUriBytes(dataUri) ?: return@withContext null
                if (rawBytes.isEmpty()) return@withContext null
                val filename = hashFilenameForBytes(rawBytes)
                val fullFile = File(mediaDir(context), filename)
                if (!fullFile.exists() || fullFile.length() == 0L) {
                    val tmp = File(fullFile.parentFile, "$filename.tmp")
                    tmp.writeBytes(rawBytes)
                    if (!tmp.renameTo(fullFile)) {
                        fullFile.writeBytes(rawBytes)
                        runCatching { tmp.delete() }
                    }
                }
                val thumbFile = File(thumbsDir(context), filename)
                if (!thumbFile.exists() || thumbFile.length() == 0L) {
                    val thumbBmp = decodeSampledBytes(rawBytes, thumbMaxDim, useRgb565 = true)
                    if (thumbBmp != null) {
                        val baos = ByteArrayOutputStream()
                        thumbBmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        thumbFile.writeBytes(baos.toByteArray())
                        thumbCache.put(cacheKey(filename, thumbMaxDim), thumbBmp)
                    }
                }
                filename
            } catch (_: Throwable) {
                null
            }
        }

    /**
     * Reconstructs a `data:image/jpeg;base64,...` URI from a persisted disk ref on demand
     * (e.g., when re-sending/regenerating a turn after app restart).
     */
    suspend fun loadDataUriFromRef(context: Context, ref: String): String? = withContext(Dispatchers.IO) {
        try {
            if (ref.startsWith("data:")) return@withContext ref
            val file = resolveFullFile(context, ref) ?: return@withContext null
            if (!file.isFile || file.length() <= 0L) return@withContext null
            val bytes = file.readBytes()
            "data:image/jpeg;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Loads a bounded `RGB_565` thumbnail strictly on `Dispatchers.IO`, checking the in-memory
     * `LruCache` first, then the pre-scaled disk thumbnail, then full file / base64 data URI.
     */
    suspend fun loadThumbnailAsync(
        context: Context,
        refOrDataUri: String,
        maxDim: Int = 256,
    ): Bitmap? {
        if (refOrDataUri.isBlank()) return null
        val key = cacheKey(refOrDataUri, maxDim)
        thumbCache.get(key)?.takeIf { !it.isRecycled }?.let { return it }

        return withContext(Dispatchers.IO) {
            thumbCache.get(key)?.takeIf { !it.isRecycled }?.let { return@withContext it }
            val decoded: Bitmap? = try {
                if (refOrDataUri.startsWith("data:")) {
                    val bytes = decodeDataUriBytes(refOrDataUri) ?: return@withContext null
                    decodeSampledBytes(bytes, maxDim, useRgb565 = true)
                } else if (isSafeMediaRef(refOrDataUri)) {
                    val thumbFile = resolveThumbFile(context, refOrDataUri)
                    if (thumbFile != null && thumbFile.isFile && thumbFile.length() > 0L) {
                        decodeSampledFile(thumbFile, maxDim, useRgb565 = true)
                    } else {
                        val fullFile = resolveFullFile(context, refOrDataUri)
                        if (fullFile != null && fullFile.isFile && fullFile.length() > 0L) {
                            decodeSampledFile(fullFile, maxDim, useRgb565 = true)
                        } else {
                            null
                        }
                    }
                } else {
                    null
                }
            } catch (_: Throwable) {
                null
            }
            if (decoded != null) {
                thumbCache.put(key, decoded)
            }
            decoded
        }
    }

    /**
     * Loads a full-resolution bitmap (bounded to `maxDim = 2048` to guard GPU texture limits)
     * strictly on `Dispatchers.IO` for the pinch-to-zoom photo lightbox.
     */
    suspend fun loadFullBitmapAsync(
        context: Context,
        refOrDataUri: String,
        maxDim: Int = 2048,
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (refOrDataUri.isBlank()) return@withContext null
        try {
            if (refOrDataUri.startsWith("data:")) {
                val bytes = decodeDataUriBytes(refOrDataUri) ?: return@withContext null
                decodeSampledBytes(bytes, maxDim, useRgb565 = false)
            } else if (isSafeMediaRef(refOrDataUri)) {
                val fullFile = resolveFullFile(context, refOrDataUri)
                if (fullFile != null && fullFile.isFile && fullFile.length() > 0L) {
                    decodeSampledFile(fullFile, maxDim, useRgb565 = false)
                } else {
                    null
                }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Deletes any cached media/thumbnail files on disk that are no longer referenced by any
     * saved conversation message.
     */
    fun pruneUnusedMedia(context: Context, referencedFilenames: Set<String>): Int {
        var removed = 0
        val mDir = File(context.filesDir, MEDIA_DIR)
        if (mDir.isDirectory) {
            mDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name !in referencedFilenames && f.delete()) {
                    removed++
                }
            }
        }
        val tDir = File(mDir, THUMBS_SUBDIR)
        if (tDir.isDirectory) {
            tDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name !in referencedFilenames && f.delete()) {
                    removed++
                }
            }
        }
        return removed
    }

    /**
     * Materializes a shareable temporary JPEG file inside `<cacheDir>/shared_media/` with a
     * collision-free UUID filename (isolated from camera temp capture pruning).
     */
    suspend fun copyToShareableTempFile(context: Context, refOrDataUri: String): File? =
        withContext(Dispatchers.IO) {
            try {
                val bytes: ByteArray = if (refOrDataUri.startsWith("data:")) {
                    decodeDataUriBytes(refOrDataUri) ?: return@withContext null
                } else if (isSafeMediaRef(refOrDataUri)) {
                    val f = resolveFullFile(context, refOrDataUri) ?: return@withContext null
                    if (!f.isFile) return@withContext null
                    f.readBytes()
                } else {
                    return@withContext null
                }
                val dir = File(context.cacheDir, SHARED_MEDIA_DIR).apply { mkdirs() }
                pruneOlderThan(dir, STALE_SHARE_AGE_MS)
                val out = File(dir, "share_${UUID.randomUUID()}.jpg")
                out.writeBytes(bytes)
                out
            } catch (_: Throwable) {
                null
            }
        }

    /**
     * Writes a large HTML or Markdown export into `<cacheDir>/exports/` so Android's 1 MiB
     * Binder transaction limit (`TransactionTooLargeException`) is never exceeded on Share.
     */
    fun writeShareableExportFile(
        context: Context,
        prefix: String,
        extension: String,
        content: String,
    ): File {
        val dir = File(context.cacheDir, EXPORTS_DIR).apply { mkdirs() }
        pruneOlderThan(dir, STALE_SHARE_AGE_MS)
        val safePrefix = prefix.replace(Regex("[^a-zA-Z0-9_-]"), "_").ifBlank { "harmony_export" }
        val safeExt = extension.replace(Regex("[^a-zA-Z0-9]"), "").ifBlank { "txt" }
        val out = File(dir, "${safePrefix}_${UUID.randomUUID()}.$safeExt")
        out.writeText(content, Charsets.UTF_8)
        return out
    }

    /**
     * Writes a clean human-readable document export (e.g., `solar-calculator.html`, `report.md`,
     * `table.csv`) into `<cacheDir>/exports/` for `FileProvider` sharing to WhatsApp / Gmail.
     */
    fun writeNamedExportFile(
        context: Context,
        fileName: String,
        content: String,
    ): File {
        val dir = File(context.cacheDir, EXPORTS_DIR).apply { mkdirs() }
        pruneOlderThan(dir, STALE_SHARE_AGE_MS)
        val cleanName = fileName
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace("..", "")
            .replace(Regex("[^a-zA-Z0-9._-]"), "-")
            .trim('-', '.')
            .ifBlank { "harmony-artifact.html" }
        val out = File(dir, cleanName)
        out.writeText(content, Charsets.UTF_8)
        return out
    }

    /**
     * Removes all temporary export files from `<cacheDir>/exports/` (called on Incognito exit
     * and 1-Tap Clear All Local Data).
     */
    fun clearExportCache(context: Context) {
        val dir = File(context.cacheDir, EXPORTS_DIR)
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { f ->
            if (f.isFile) runCatching { f.delete() }
        }
    }

    private fun pruneOlderThan(dir: File, maxAgeMs: Long) {
        val now = System.currentTimeMillis()
        dir.listFiles()?.forEach { f ->
            if (f.isFile && (now - f.lastModified()) > maxAgeMs) {
                runCatching { f.delete() }
            }
        }
    }

    fun clearMemoryCache() {
        thumbCache.evictAll()
    }

    private fun cacheKey(refOrDataUri: String, maxDim: Int): String {
        val idPart = if (refOrDataUri.startsWith("data:")) {
            "d:${refOrDataUri.length}:${refOrDataUri.hashCode()}"
        } else {
            "r:$refOrDataUri"
        }
        return "$idPart@$maxDim"
    }

    private fun decodeDataUriBytes(dataUri: String): ByteArray? {
        val comma = dataUri.indexOf(',')
        if (comma <= 0 || comma >= dataUri.lastIndex) return null
        return runCatching { Base64.decode(dataUri.substring(comma + 1), Base64.DEFAULT) }.getOrNull()
    }

    private fun decodeSampledBytes(bytes: ByteArray, maxDim: Int, useRgb565: Boolean): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        var sample = 1
        while (longest / (sample * 2) >= maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (useRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun decodeSampledFile(file: File, maxDim: Int, useRgb565: Boolean): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        var sample = 1
        while (longest / (sample * 2) >= maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (useRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
