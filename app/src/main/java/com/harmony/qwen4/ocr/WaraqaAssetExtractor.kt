// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ocr

import android.content.Context
import com.harmony.qwen4.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Day-One asset extractor for bundled `assets/waraqa/waraqa_v1_q8.q4ocr` (`~13.1 MB`).
 *
 * Extracts atomically once into `context.filesDir/waraqa/waraqa_v1_q8.q4ocr` with a
 * version+size stamp (`waraqa_v1_q8.q4ocr.stamp`) so:
 *  - First run extracts uncompressed `.q4ocr` in `< 100 ms`,
 *  - Subsequent runs verify stamp & size in `< 1 ms`,
 *  - App updates automatically refresh weights when `versionCode` or asset byte length changes,
 *  - Unstaged dev/JVM builds fail gracefully (`available = false`) with zero crashes.
 */
object WaraqaAssetExtractor {

    const val ASSET_SUBDIR = "waraqa"
    const val MODEL_FILENAME = "waraqa_v1_q8.q4ocr"
    const val ASSET_PATH = "$ASSET_SUBDIR/$MODEL_FILENAME"
    const val STAMP_FILENAME = "$MODEL_FILENAME.stamp"
    const val Q4OCR_MAGIC_PREFIX = "Q4OCR"
    private const val COPY_BUF_BYTES = 64 * 1024

    data class ExtractResult(
        val available: Boolean,
        val modelFile: File? = null,
        val extractedFresh: Boolean = false,
        val sizeBytes: Long = 0L,
        val versionStamp: String = "",
        val error: String = "",
    )

    fun buildVersionKey(
        versionCode: Int = BuildConfig.VERSION_CODE,
        versionName: String = BuildConfig.VERSION_NAME,
    ): String = "v$versionCode-$versionName"

    fun expectedStamp(versionKey: String, sizeBytes: Long): String = "$versionKey:$sizeBytes"

    /**
     * Extracts bundled `assets/waraqa/waraqa_v1_q8.q4ocr` into `filesDir/waraqa/waraqa_v1_q8.q4ocr`
     * if missing or stale. Gracefully returns `available = false` if the asset is not staged yet.
     */
    fun extractIfNeeded(
        context: Context,
        versionKey: String = buildVersionKey(),
        requireQ4OcrMagic: Boolean = true,
    ): ExtractResult {
        val destDir = File(context.filesDir, ASSET_SUBDIR)
        val knownSize = runCatching {
            context.assets.openFd(ASSET_PATH).use { it.length }
        }.getOrElse { -1L }

        return extractFromStream(
            destDir = destDir,
            versionKey = versionKey,
            knownAssetSizeBytes = knownSize,
            requireQ4OcrMagic = requireQ4OcrMagic,
            openAssetStream = {
                runCatching { context.assets.open(ASSET_PATH) }.getOrNull()
            },
        )
    }

    /**
     * Pure JVM-testable atomic extractor accepting a stream provider and destination directory.
     */
    fun extractFromStream(
        destDir: File,
        versionKey: String,
        knownAssetSizeBytes: Long = -1L,
        requireQ4OcrMagic: Boolean = true,
        openAssetStream: () -> InputStream?,
    ): ExtractResult {
        if (!destDir.exists() && !destDir.mkdirs()) {
            return ExtractResult(
                available = false,
                error = "Failed to create Waraqa directory: ${destDir.absolutePath}",
            )
        }
        val outFile = File(destDir, MODEL_FILENAME)
        val stampFile = File(destDir, STAMP_FILENAME)
        val tmpFile = File(destDir, "$MODEL_FILENAME.tmp")

        // Fast < 1 ms cache hit path when asset size is known (uncompressed via noCompress = "q4ocr")
        if (knownAssetSizeBytes > 0L && outFile.isFile && outFile.length() == knownAssetSizeBytes) {
            val expected = expectedStamp(versionKey, knownAssetSizeBytes)
            val cached = if (stampFile.isFile) runCatching { stampFile.readText().trim() }.getOrDefault("") else ""
            if (cached == expected) {
                return ExtractResult(
                    available = true,
                    modelFile = outFile,
                    extractedFresh = false,
                    sizeBytes = knownAssetSizeBytes,
                    versionStamp = expected,
                )
            }
        }

        // Fast cache hit when size is unknown but stamp prefix matches current versionKey and file is valid
        if (knownAssetSizeBytes <= 0L && outFile.isFile && outFile.length() >= 8L && stampFile.isFile) {
            val cached = runCatching { stampFile.readText().trim() }.getOrDefault("")
            val expected = expectedStamp(versionKey, outFile.length())
            if (cached == expected) {
                // Verify asset still exists before trusting cached file
                val probe = openAssetStream()
                if (probe != null) {
                    runCatching { probe.close() }
                    return ExtractResult(
                        available = true,
                        modelFile = outFile,
                        extractedFresh = false,
                        sizeBytes = outFile.length(),
                        versionStamp = expected,
                    )
                }
            }
        }

        val stream = openAssetStream()
            ?: return ExtractResult(
                available = false,
                error = "Bundled Waraqa weights not staged at assets/$ASSET_PATH",
            )

        return try {
            var totalBytes = 0L
            val magicHead = ByteArray(8)
            var magicCaptured = 0

            stream.use { input ->
                FileOutputStream(tmpFile).use { fos ->
                    val buf = ByteArray(COPY_BUF_BYTES)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        if (magicCaptured < magicHead.size) {
                            val toCopy = minOf(read, magicHead.size - magicCaptured)
                            System.arraycopy(buf, 0, magicHead, magicCaptured, toCopy)
                            magicCaptured += toCopy
                        }
                        fos.write(buf, 0, read)
                        totalBytes += read.toLong()
                    }
                    fos.fd.sync()
                }
            }

            if (totalBytes < 8L) {
                runCatching { tmpFile.delete() }
                return ExtractResult(
                    available = false,
                    error = "Waraqa asset truncated ($totalBytes B)",
                )
            }
            if (isElfHeader(magicHead, magicCaptured)) {
                runCatching { tmpFile.delete() }
                return ExtractResult(
                    available = false,
                    error = "Refused ELF executable payload in Waraqa model slot",
                )
            }
            if (requireQ4OcrMagic && !hasQ4OcrMagic(magicHead, magicCaptured)) {
                runCatching { tmpFile.delete() }
                return ExtractResult(
                    available = false,
                    error = "Invalid Waraqa container magic (expected $Q4OCR_MAGIC_PREFIX)",
                )
            }

            if (outFile.exists()) {
                outFile.delete()
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                runCatching { tmpFile.delete() }
            }
            val finalStamp = expectedStamp(versionKey, totalBytes)
            stampFile.writeText(finalStamp)
            ExtractResult(
                available = true,
                modelFile = outFile,
                extractedFresh = true,
                sizeBytes = totalBytes,
                versionStamp = finalStamp,
            )
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            ExtractResult(
                available = false,
                error = "Failed to extract Waraqa model: ${t.message ?: t.javaClass.simpleName}",
            )
        }
    }

    internal fun isElfHeader(bytes: ByteArray, length: Int): Boolean =
        length >= 4 &&
            bytes[0] == 0x7F.toByte() &&
            bytes[1] == 'E'.code.toByte() &&
            bytes[2] == 'L'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()

    internal fun hasQ4OcrMagic(bytes: ByteArray, length: Int): Boolean {
        if (length < Q4OCR_MAGIC_PREFIX.length) return false
        for (i in Q4OCR_MAGIC_PREFIX.indices) {
            if (bytes[i] != Q4OCR_MAGIC_PREFIX[i].code.toByte()) return false
        }
        return true
    }
}
