// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.CancellationException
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
    const val AV_TMP_DIR = "av_tmp"
    const val DOC_TMP_DIR = "doc_tmp"
    const val OFFLINE_AUDIO_DIR = "offline_audio"
    const val CAMERA_CAPTURES_DIR = "camera_captures"
    const val IMAGE_STAGING_DIR = "image_staging"
    const val INCOGNITO_OFFICE_SUBDIR = "incognito_office"
    const val OFFICE_EXPORTS_SUBDIR = "office"
    const val INCOGNITO_GEN_DIR = "incognito_gen"
    const val INCOGNITO_REF_PREFIX = "incognito:"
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
     * Deterministic content-addressed filename `<first16HexOfSha256>.<ext>` (pure, JVM unit-testable).
     */
    fun hashFilenameForBytes(bytes: ByteArray, extension: String = "jpg"): String {
        val safeExt = if (extension.equals("png", ignoreCase = true)) "png" else "jpg"
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX_CHARS[b ushr 4])
            sb.append(HEX_CHARS[b and 0x0F])
        }
        return "$sb.$safeExt"
    }

    fun isIncognitoMediaRef(ref: String): Boolean =
        ref.startsWith(INCOGNITO_REF_PREFIX) && isFlatImageFilename(ref.removePrefix(INCOGNITO_REF_PREFIX))

    private fun isFlatImageFilename(name: String): Boolean {
        if (name.isBlank() || name.startsWith("data:")) return false
        if (name.contains('/') || name.contains('\\') || name.contains("..")) return false
        val extOk = name.endsWith(".jpg", ignoreCase = true) || name.endsWith(".png", ignoreCase = true)
        return extOk && name.length in 5..64
    }

    /**
     * Validates that a disk media ref is either a safe flat `.jpg`/`.png` filename or a safe
     * `incognito:<flat>.png` cache-only reference (strictly rejecting path traversal).
     */
    fun isSafeMediaRef(ref: String): Boolean {
        if (ref.startsWith(INCOGNITO_REF_PREFIX)) {
            return isFlatImageFilename(ref.removePrefix(INCOGNITO_REF_PREFIX))
        }
        return isFlatImageFilename(ref)
    }

    fun mediaDir(context: Context): File = File(context.filesDir, MEDIA_DIR).apply { mkdirs() }

    fun thumbsDir(context: Context): File = File(mediaDir(context), THUMBS_SUBDIR).apply { mkdirs() }

    fun incognitoGenDir(context: Context): File = File(context.cacheDir, INCOGNITO_GEN_DIR).apply { mkdirs() }

    fun resolveFullFile(context: Context, ref: String): File? {
        if (!isSafeMediaRef(ref)) return null
        if (ref.startsWith(INCOGNITO_REF_PREFIX)) {
            return File(incognitoGenDir(context), ref.removePrefix(INCOGNITO_REF_PREFIX))
        }
        return File(mediaDir(context), ref)
    }

    fun resolveThumbFile(context: Context, ref: String): File? {
        if (!isSafeMediaRef(ref)) return null
        // Incognito images never write persistent thumbnails under <filesDir>/media/thumbs
        if (ref.startsWith(INCOGNITO_REF_PREFIX)) return null
        return File(thumbsDir(context), ref)
    }

    fun isPngRef(refOrPath: String): Boolean =
        refOrPath.endsWith(".png", ignoreCase = true) || refOrPath.startsWith("data:image/png", ignoreCase = true)

    fun mimeTypeForFile(file: File): String =
        if (file.name.endsWith(".png", ignoreCase = true)) "image/png" else "image/jpeg"

    /**
     * Saves a locally generated PNG with verified IPTC `trainedAlgorithmicMedia` XMP provenance.
     *
     * - Normal chat: writes lossless PNG to `<filesDir>/media/<sha16>.png` (+ thumbnail).
     * - Temporary / Incognito chat: writes ONLY to `<cacheDir>/incognito_gen/<sha16>.png` and
     *   returns `incognito:<sha16>.png` — NEVER touches `<filesDir>/media/` or SQLite!
     */
    suspend fun saveGeneratedPng(
        context: Context,
        rawPngBytes: ByteArray,
        isIncognito: Boolean,
        modelLabel: String = "FLUX.2-klein-4B",
        thumbMaxDim: Int = 512,
    ): String? = withContext(Dispatchers.IO) {
        try {
            if (rawPngBytes.isEmpty()) return@withContext null
            val pngBytes = PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(
                bytes = rawPngBytes,
                modelLabel = modelLabel,
            )
            val filename = hashFilenameForBytes(pngBytes, extension = "png")
            if (isIncognito) {
                val target = File(incognitoGenDir(context), filename)
                val tmp = File(target.parentFile, "$filename.${UUID.randomUUID()}.tmp")
                try {
                    tmp.writeBytes(pngBytes)
                    if (!tmp.renameTo(target)) {
                        target.writeBytes(pngBytes)
                        runCatching { tmp.delete() }
                    }
                } catch (t: Throwable) {
                    runCatching { tmp.delete() }
                    throw t
                }
                return@withContext "$INCOGNITO_REF_PREFIX$filename"
            }

            val fullFile = File(mediaDir(context), filename)
            if (!fullFile.exists() || fullFile.length() == 0L) {
                val tmp = File(fullFile.parentFile, "$filename.${UUID.randomUUID()}.tmp")
                try {
                    tmp.writeBytes(pngBytes)
                    if (!tmp.renameTo(fullFile)) {
                        fullFile.writeBytes(pngBytes)
                        runCatching { tmp.delete() }
                    }
                } catch (t: Throwable) {
                    runCatching { tmp.delete() }
                    throw t
                }
            }
            val thumbFile = File(thumbsDir(context), filename)
            if (!thumbFile.exists() || thumbFile.length() == 0L) {
                // Preserve alpha channel on PNG thumbnails so transparent RGBA stickers don't turn black (#132)
                val thumbBmp = decodeSampledBytes(pngBytes, thumbMaxDim, useRgb565 = false)
                if (thumbBmp != null) {
                    val baos = ByteArrayOutputStream()
                    thumbBmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                    val tmpThumb = File(thumbFile.parentFile, "$filename.${UUID.randomUUID()}.thumb.tmp")
                    try {
                        tmpThumb.writeBytes(baos.toByteArray())
                        if (!tmpThumb.renameTo(thumbFile)) {
                            thumbFile.writeBytes(baos.toByteArray())
                            runCatching { tmpThumb.delete() }
                        }
                    } catch (t: Throwable) {
                        runCatching { tmpThumb.delete() }
                        throw t
                    }
                    thumbCache.put(cacheKey(filename, thumbMaxDim), thumbBmp)
                }
            }
            filename
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Zero-permission Gallery Save on Android 10–16 via `MediaStore.Images.Media`
     * (`Pictures/Harmony`, `IS_PENDING = 1 -> 0`, atomic `resolver.delete` cleanup on failure).
     */
    suspend fun saveImageToGallery(
        context: Context,
        refOrDataUri: String,
        displayNamePrefix: String = "Harmony_AI",
        isAiGenerated: Boolean = true,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val rawBytes: ByteArray = if (refOrDataUri.startsWith("data:")) {
                decodeDataUriBytes(refOrDataUri) ?: return@withContext false
            } else if (isSafeMediaRef(refOrDataUri)) {
                val f = resolveFullFile(context, refOrDataUri) ?: return@withContext false
                if (!f.isFile || f.length() <= 0L) return@withContext false
                f.readBytes()
            } else {
                return@withContext false
            }
            val isPng = PngProvenanceWriter.isPngBytes(rawBytes) || isPngRef(refOrDataUri)
            val finalBytes = if (isPng && isAiGenerated) {
                PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(rawBytes)
            } else {
                rawBytes
            }
            val ext = if (isPng) "png" else "jpg"
            val mime = if (isPng) "image/png" else "image/jpeg"
            val cleanPrefix = displayNamePrefix.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "Harmony_AI" }
            val displayName = "${cleanPrefix}_${System.currentTimeMillis()}.$ext"

            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, mime)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/Harmony")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uri = resolver.insert(collection, values) ?: return@withContext false
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(finalBytes)
                    out.flush()
                } ?: error("Null MediaStore OutputStream")
                val commit = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                resolver.update(uri, commit, null, null)
                true
            } catch (ce: CancellationException) {
                runCatching { resolver.delete(uri, null, null) }
                throw ce
            } catch (_: Throwable) {
                // Prevent 0-byte ghost Gallery tiles on failure!
                runCatching { resolver.delete(uri, null, null) }
                false
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Pure directory-level helper for wiping Incognito generated PNGs, shared temp media,
     * temporary AV WAVs (`av_tmp/` and stray `harmony_av_*.wav`), `doc_tmp/`, `offline_audio/`,
     * `camera_captures/`, `image_staging/`, and `ar_clean_*` temp files (`#200` / `#206`).
     * Never deletes normal saved chats' `exports/office/` artifacts!
     */
    fun clearIncognitoImageCacheInDir(cacheDir: File): Int {
        var removed = 0
        for (dirName in listOf(
            INCOGNITO_GEN_DIR,
            SHARED_MEDIA_DIR,
            AV_TMP_DIR,
            DOC_TMP_DIR,
            OFFLINE_AUDIO_DIR,
            CAMERA_CAPTURES_DIR,
            IMAGE_STAGING_DIR,
        )) {
            val dir = File(cacheDir, dirName)
            if (dir.isDirectory) {
                dir.walkBottomUp().forEach { f ->
                    if (f != dir && runCatching { f.delete() }.getOrDefault(false)) {
                        if (f.isFile || !f.exists()) removed++
                    }
                }
            }
        }
        cacheDir.listFiles()?.forEach { f ->
            if (f.isFile && (
                    (f.name.startsWith("harmony_av_") && f.name.endsWith(".wav", ignoreCase = true)) ||
                        f.name.startsWith("ar_clean_")
                    )
            ) {
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
        }
        return removed
    }

    /**
     * Wipes Incognito-only exports (`exports/incognito_office/`, `exports/studio/`, and flat
     * temporary share files in `exports/`) WITHOUT touching `exports/office/` where normal saved
     * chats store `.docx/.xlsx/.pptx` artifacts referenced by SQLite (`#206`).
     */
    fun clearIncognitoExportsInDir(cacheDir: File): Int {
        val exportsRoot = File(cacheDir, EXPORTS_DIR)
        if (!exportsRoot.isDirectory) return 0
        var removed = 0
        exportsRoot.listFiles()?.forEach { child ->
            if (child.isDirectory && child.name.equals(OFFICE_EXPORTS_SUBDIR, ignoreCase = true)) {
                return@forEach
            }
            child.walkBottomUp().forEach { f ->
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
        }
        return removed
    }

    fun clearIncognitoExportsOnly(context: Context): Int =
        clearIncognitoExportsInDir(context.cacheDir)

    /**
     * Pure directory-level helper for saving a generated PNG with verified IPTC XMP provenance.
     * In Incognito mode writes STRICTLY under `<cacheDir>/incognito_gen/` and NEVER touches `<filesDir>/media/`.
     */
    fun saveGeneratedPngToDirs(
        filesDir: File,
        cacheDir: File,
        rawPngBytes: ByteArray,
        isIncognito: Boolean,
        modelLabel: String = "FLUX.2-klein-4B",
    ): String? {
        if (rawPngBytes.isEmpty()) return null
        val pngBytes = PngProvenanceWriter.ensureTrainedAlgorithmicMediaIfPng(
            bytes = rawPngBytes,
            modelLabel = modelLabel,
        )
        val filename = hashFilenameForBytes(pngBytes, extension = "png")
        val targetDir = if (isIncognito) {
            File(cacheDir, INCOGNITO_GEN_DIR).apply { mkdirs() }
        } else {
            File(filesDir, MEDIA_DIR).apply { mkdirs() }
        }
        val target = File(targetDir, filename)
        val tmp = File(targetDir, "$filename.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeBytes(pngBytes)
            if (!tmp.renameTo(target)) {
                target.writeBytes(pngBytes)
                runCatching { tmp.delete() }
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
        return if (isIncognito) "$INCOGNITO_REF_PREFIX$filename" else filename
    }

    /**
     * Wipes all Incognito generated images (`<cacheDir>/incognito_gen/`), shared image temp files
     * (`<cacheDir>/shared_media/`), temporary AV/doc/audio/camera caches, and evicts ALL cached
     * thumbnails from RAM (including `"d:..."` data-URI thumbnails from user-attached Incognito photos).
     * Invoked on Incognito exit, Clear All Data, AND cold app startup.
     */
    fun clearIncognitoImageCache(context: Context): Int {
        clearMemoryCache()
        return clearIncognitoImageCacheInDir(context.cacheDir)
    }

    /**
     * Invalidates in-memory thumbnails AND any persisted disk thumbnail for [ref] so in-place
     * edits (e.g., Arabic typography harmonization) immediately show the updated image.
     */
    fun invalidateMediaRef(context: Context, ref: String) {
        if (ref.isBlank()) return
        evictMemoryCachePrefix("${cacheIdPart(ref)}@")
        if (!ref.startsWith("data:")) {
            resolveThumbFile(context, ref)?.let { f ->
                if (f.isFile) runCatching { f.delete() }
            }
        }
    }

    private fun evictMemoryCachePrefix(prefix: String) {
        val snap = runCatching { thumbCache.snapshot() }.getOrNull() ?: return
        for (k in snap.keys) {
            if (k.startsWith(prefix)) {
                thumbCache.remove(k)
            }
        }
    }

    /**
     * Streams SHA-256 directly from [sourceFile] (zero full-file `readBytes()` or Base64 heap churn)
     * and copies raw unedited user photo bytes into `<filesDir>/media/<sha16>.<ext>` WITHOUT
     * injecting `trainedAlgorithmicMedia` AI provenance XMP (`#225` #6).
     */
    fun saveRawUserImageFileToDirs(
        filesDir: File,
        sourceFile: File,
        extension: String = "png",
    ): String? {
        if (!sourceFile.isFile || sourceFile.length() <= 0L) return null
        return runCatching {
            val safeExt = if (extension.equals("png", ignoreCase = true)) "png" else "jpg"
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            sourceFile.inputStream().use { inp ->
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            val digest = md.digest()
            val sb = StringBuilder(16)
            for (i in 0 until 8) {
                val b = digest[i].toInt() and 0xFF
                sb.append(HEX_CHARS[b ushr 4])
                sb.append(HEX_CHARS[b and 0x0F])
            }
            val filename = "$sb.$safeExt"
            val mDir = File(filesDir, MEDIA_DIR).apply { mkdirs() }
            val fullFile = File(mDir, filename)
            if (!fullFile.exists() || fullFile.length() == 0L) {
                val tmp = File(mDir, "$filename.${UUID.randomUUID()}.tmp")
                try {
                    sourceFile.inputStream().use { inp ->
                        tmp.outputStream().use { out ->
                            inp.copyTo(out, bufferSize = 64 * 1024)
                            out.flush()
                        }
                    }
                    if (!tmp.renameTo(fullFile)) {
                        tmp.copyTo(fullFile, overwrite = true)
                        runCatching { tmp.delete() }
                    }
                } catch (t: Throwable) {
                    runCatching { tmp.delete() }
                    throw t
                }
            }
            filename
        }.getOrNull()
    }

    /**
     * Direct streaming user-photo persistence to `<filesDir>/media/` + thumbnail (zero Base64
     * encoding/decoding heap churn, zero AI provenance XMP stamp, `#225` #6).
     */
    suspend fun saveRawUserImageFileToDisk(
        context: Context,
        sourceFile: File,
        extension: String = "png",
        thumbMaxDim: Int = 256,
    ): String? = withContext(Dispatchers.IO) {
        try {
            val filename = saveRawUserImageFileToDirs(context.filesDir, sourceFile, extension)
                ?: return@withContext null
            val fullFile = File(mediaDir(context), filename)
            val thumbFile = File(thumbsDir(context), filename)
            if ((!thumbFile.exists() || thumbFile.length() == 0L) && fullFile.isFile) {
                val isPng = filename.endsWith(".png", ignoreCase = true)
                val thumbBmp = decodeSampledFile(fullFile, thumbMaxDim, useRgb565 = !isPng)
                if (thumbBmp != null) {
                    val baos = ByteArrayOutputStream()
                    thumbBmp.compress(
                        if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG,
                        if (isPng) 100 else 84,
                        baos,
                    )
                    val tmpThumb = File(thumbFile.parentFile, "$filename.${UUID.randomUUID()}.thumb.tmp")
                    try {
                        tmpThumb.writeBytes(baos.toByteArray())
                        if (!tmpThumb.renameTo(thumbFile)) {
                            thumbFile.writeBytes(baos.toByteArray())
                            runCatching { tmpThumb.delete() }
                        }
                    } catch (t: Throwable) {
                        runCatching { tmpThumb.delete() }
                        throw t
                    }
                    thumbCache.put(cacheKey(filename, thumbMaxDim), thumbBmp)
                }
            }
            filename
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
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
                val isPng = isPngRef(dataUri) || PngProvenanceWriter.isPngBytes(rawBytes)
                val filename = hashFilenameForBytes(rawBytes, extension = if (isPng) "png" else "jpg")
                val fullFile = File(mediaDir(context), filename)
                if (!fullFile.exists() || fullFile.length() == 0L) {
                    val tmp = File(fullFile.parentFile, "$filename.${UUID.randomUUID()}.tmp")
                    try {
                        tmp.writeBytes(rawBytes)
                        if (!tmp.renameTo(fullFile)) {
                            fullFile.writeBytes(rawBytes)
                            runCatching { tmp.delete() }
                        }
                    } catch (t: Throwable) {
                        runCatching { tmp.delete() }
                        throw t
                    }
                }
                val thumbFile = File(thumbsDir(context), filename)
                if (!thumbFile.exists() || thumbFile.length() == 0L) {
                    val thumbBmp = decodeSampledBytes(rawBytes, thumbMaxDim, useRgb565 = !isPng)
                    if (thumbBmp != null) {
                        val baos = ByteArrayOutputStream()
                        if (isPng) {
                            thumbBmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
                        } else {
                            thumbBmp.compress(Bitmap.CompressFormat.JPEG, 82, baos)
                        }
                        val tmpThumb = File(thumbFile.parentFile, "$filename.${UUID.randomUUID()}.thumb.tmp")
                        try {
                            tmpThumb.writeBytes(baos.toByteArray())
                            if (!tmpThumb.renameTo(thumbFile)) {
                                thumbFile.writeBytes(baos.toByteArray())
                                runCatching { tmpThumb.delete() }
                            }
                        } catch (t: Throwable) {
                            runCatching { tmpThumb.delete() }
                            throw t
                        }
                        thumbCache.put(cacheKey(filename, thumbMaxDim), thumbBmp)
                    }
                }
                filename
            } catch (ce: CancellationException) {
                throw ce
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
            val mime = if (PngProvenanceWriter.isPngBytes(bytes) || isPngRef(ref)) "image/png" else "image/jpeg"
            "data:$mime;base64,${Base64.encodeToString(bytes, Base64.NO_WRAP)}"
        } catch (ce: CancellationException) {
            throw ce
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
                        decodeSampledFile(thumbFile, maxDim, useRgb565 = !isPngRef(refOrDataUri))
                    } else {
                        val fullFile = resolveFullFile(context, refOrDataUri)
                        if (fullFile != null && fullFile.isFile && fullFile.length() > 0L) {
                            decodeSampledFile(fullFile, maxDim, useRgb565 = !isPngRef(refOrDataUri))
                        } else {
                            null
                        }
                    }
                } else {
                    null
                }
            } catch (ce: CancellationException) {
                throw ce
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
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    const val DEFAULT_PRUNE_GRACE_MS: Long = 10L * 60_000L

    /**
     * Deletes any cached media/thumbnail files on disk that are no longer referenced by any
     * saved conversation message, protecting files written within [minAgeMs] (default 10 min)
     * so concurrent in-flight image generation, user staging, or async DB persistence can never
     * have newly written files pruned out from under them (#346).
     */
    fun pruneUnusedMedia(
        context: Context,
        referencedFilenames: Set<String>,
        minAgeMs: Long = DEFAULT_PRUNE_GRACE_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): Int = pruneUnusedMediaInDir(
        mediaDir = File(context.filesDir, MEDIA_DIR),
        referencedFilenames = referencedFilenames,
        minAgeMs = minAgeMs,
        nowMs = nowMs,
    )

    /**
     * Pure JVM-testable directory-scoped media pruner enforcing [referencedFilenames] and
     * [minAgeMs] recency grace protection (#346).
     */
    internal fun pruneUnusedMediaInDir(
        mediaDir: File,
        referencedFilenames: Set<String>,
        minAgeMs: Long = DEFAULT_PRUNE_GRACE_MS,
        nowMs: Long = System.currentTimeMillis(),
    ): Int {
        val safeGraceMs = minAgeMs.coerceAtLeast(0L)
        fun isOldEnoughToPrune(f: File): Boolean {
            if (safeGraceMs == 0L) return true
            val ageMs = nowMs - f.lastModified()
            return ageMs >= safeGraceMs
        }
        var removed = 0
        if (mediaDir.isDirectory) {
            mediaDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name !in referencedFilenames && isOldEnoughToPrune(f) && f.delete()) {
                    removed++
                }
            }
        }
        val tDir = File(mediaDir, THUMBS_SUBDIR)
        if (tDir.isDirectory) {
            tDir.listFiles()?.forEach { f ->
                if (f.isFile && f.name !in referencedFilenames && isOldEnoughToPrune(f) && f.delete()) {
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
                val isPng = PngProvenanceWriter.isPngBytes(bytes) || isPngRef(refOrDataUri)
                val ext = if (isPng) "png" else "jpg"
                val out = File(dir, "share_${UUID.randomUUID()}.$ext")
                out.writeBytes(bytes)
                out
            } catch (ce: CancellationException) {
                throw ce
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
     * Pure directory-level recursive wipe for `<cacheDir>/exports/` (including nested
     * `exports/studio/` PPTX and ZIP artifacts, `#132`).
     */
    fun clearExportCacheInDir(cacheDir: File): Int {
        val dir = File(cacheDir, EXPORTS_DIR)
        if (!dir.isDirectory) return 0
        var removed = 0
        dir.walkBottomUp().forEach { f ->
            if (f != dir && runCatching { f.delete() }.getOrDefault(false)) {
                removed++
            }
        }
        return removed
    }

    /**
     * Removes all temporary export files and subdirectories (including `exports/studio/`) from
     * `<cacheDir>/exports/` (called on Incognito exit and 1-Tap Clear All Local Data).
     */
    fun clearExportCache(context: Context) {
        clearExportCacheInDir(context.cacheDir)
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

    internal fun cacheIdPart(refOrDataUri: String): String {
        return if (refOrDataUri.startsWith("data:")) {
            // Cryptographic SHA-256 identity eliminates length+hashCode collisions (#351)
            // and allows invalidateMediaRef() to evict cached data-URI bitmaps cleanly.
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(refOrDataUri.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2 + 2)
            sb.append("d:")
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            sb.toString()
        } else {
            "r:$refOrDataUri"
        }
    }

    internal fun cacheKey(refOrDataUri: String, maxDim: Int): String {
        return "${cacheIdPart(refOrDataUri)}@$maxDim"
    }

    private fun decodeDataUriBytes(dataUri: String): ByteArray? {
        val comma = dataUri.indexOf(',')
        if (comma <= 0 || comma >= dataUri.lastIndex) return null
        return runCatching { Base64.decode(dataUri.substring(comma + 1), Base64.DEFAULT) }.getOrNull()
    }

    internal fun computeBoundedSampleSize(longestEdgePx: Int, maxDim: Int): Int {
        val safeLongest = longestEdgePx.coerceAtLeast(1)
        val safeMax = maxDim.coerceAtLeast(1)
        var sample = 1
        // Guarantee decoded longest edge <= maxDim so thumbnails never overshoot by 2x (~4x LRU RAM, #350).
        while (safeLongest / sample > safeMax && sample < 64) {
            sample *= 2
        }
        return sample
    }

    private fun decodeSampledBytes(bytes: ByteArray, maxDim: Int, useRgb565: Boolean): Bitmap? {
        val orientation = MediaEncoder.readExifOrientationFromBytes(bytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        val sample = computeBoundedSampleSize(longest, maxDim)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (useRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        val oriented = MediaEncoder.applyExifOrientation(decoded, orientation)
        if (oriented !== decoded && !decoded.isRecycled) {
            decoded.recycle()
        }
        return oriented
    }

    private fun decodeSampledFile(file: File, maxDim: Int, useRgb565: Boolean): Bitmap? {
        val orientation = MediaEncoder.readExifOrientationFromFile(file)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        val sample = computeBoundedSampleSize(longest, maxDim)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (useRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val oriented = MediaEncoder.applyExifOrientation(decoded, orientation)
        if (oriented !== decoded && !decoded.isRecycled) {
            decoded.recycle()
        }
        return oriented
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
