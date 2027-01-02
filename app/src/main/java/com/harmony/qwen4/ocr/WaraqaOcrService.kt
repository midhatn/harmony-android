// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ocr

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.models.ModelCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Reusable exact-size RGBA `ByteArray` page scratch for sequential multi-page OCR (`recognizePdf`):
 * avoids allocating and GC'ing a fresh `12–16 MiB` RGBA buffer on every page of a scanned PDF.
 */
internal class ReusableRgbaPageScratch {
    private var buffer: ByteArray? = null
    private var allocationCount: Int = 0

    val backingAllocationCount: Int
        get() = allocationCount

    val retainedBytes: Int
        get() = buffer?.size ?: 0

    fun acquireExact(width: Int, height: Int): ByteArray {
        val pixelCountLong = width.toLong() * height.toLong()
        require(width > 0 && height > 0 && pixelCountLong <= WaraqaOcrSessionManager.MAX_OCR_IMAGE_PIXELS) {
            "Bitmap dimensions out of safe OCR bounds (${width}x$height)"
        }
        val requiredBytes = (pixelCountLong * 4L).toInt()
        val existing = buffer
        if (existing != null && existing.size == requiredBytes) {
            return existing
        }
        val fresh = ByteArray(requiredBytes)
        buffer = fresh
        allocationCount++
        return fresh
    }

    fun clear() {
        buffer = null
    }
}

/**
 * Structured result of `waraqa#26` searchable stacked-diacritic Arabic PDF export (`AND-05`).
 */
data class WaraqaPdfExportResult(
    val ok: Boolean,
    val pdfFile: File? = null,
    val byteSize: Long = 0L,
    val rc: Int = WaraqaNativeBridge.RC_OK,
    val error: String = "",
)

/**
 * Pure JVM-testable session manager backing [WaraqaOcrService] for Harmony v5.0's consolidated
 * single pure-C11 OCR stack: **`waraqa_turath_h96_q8.q4ocr`** (`33.4 MiB` Q8, `0.60%` Base /
 * `4.05%` Strict CER, zero LLM hallucination) with `waraqa#35` deskew + `page_clean` pre-processing
 * and `Nuqta PR #6` Uthmani->Imla'i normalization (fail-closed locked verbatim for Sacred Quran).
 */
class WaraqaOcrSessionManager(
    private val backend: WaraqaOcrBackend = NativeWaraqaOcrBackend,
    private val numThreads: Int = DEFAULT_NUM_THREADS,
    private val isNpuIdleProvider: () -> Boolean = { false },
    private val npuLease: com.harmony.qwen4.engine.NdGuardNpuLease = com.harmony.qwen4.engine.NdGuardNpuLease.shared,
) {
    private val lock = Any()
    private var nativeHandle: Long = 0L
    private var loadedModelPath: String = ""
    private var loadedDspLibDir: String? = null
    private var ocrHmxLeaseToken: com.harmony.qwen4.engine.NpuLeaseToken? = null

    @Volatile
    private var uthmaniNormalizeEnabled: Boolean = false

    @Volatile
    var deskewEnabled: Boolean = true

    @Volatile
    var pageCleanEnabled: Boolean = true

    val isInitialized: Boolean
        get() = synchronized(lock) { nativeHandle != 0L }

    val isUthmaniNormalizeEnabled: Boolean
        get() = uthmaniNormalizeEnabled

    fun setUthmaniNormalize(enable: Boolean): Boolean = synchronized(lock) {
        uthmaniNormalizeEnabled = enable
        if (nativeHandle != 0L) {
            runCatching { backend.setUthmaniNormalize(nativeHandle, enable) }.getOrDefault(false)
        } else {
            true
        }
    }

    val activeDspLibDir: String?
        get() = synchronized(lock) { loadedDspLibDir }

    val isHybridHmxActive: Boolean
        get() = synchronized(lock) { nativeHandle != 0L && !loadedDspLibDir.isNullOrBlank() }

    val isOcrHmxLeaseHeld: Boolean
        get() = synchronized(lock) {
            val tok = ocrHmxLeaseToken
            tok != null && npuLease.isTokenActive(tok)
        }

    fun isReadyForModel(modelPath: String): Boolean = synchronized(lock) {
        nativeHandle != 0L && loadedModelPath == modelPath
    }

    internal fun resolveEffectiveDspLibDir(candidateDspLibDir: String?): String? {
        val cleaned = candidateDspLibDir?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        val alreadyOwns = ocrHmxLeaseToken?.let { npuLease.isTokenActive(it) } == true
        if (!alreadyOwns && !npuLease.canAcquireSecondary()) return null
        return if (runCatching { isNpuIdleProvider() }.getOrDefault(false)) cleaned else null
    }

    private fun releaseOcrHmxLeaseLocked() {
        val prev = ocrHmxLeaseToken
        ocrHmxLeaseToken = null
        if (prev != null) {
            npuLease.release(prev)
        }
        npuLease.releaseIfOwnedBy(com.harmony.qwen4.engine.NpuTenant.OCR_HMX)
    }

    private fun formatUnavailableMessage(rawReason: String): String {
        val cleaned = rawReason.trim()
        return if (cleaned.startsWith("Offline Waraqa OCR", ignoreCase = true)) {
            cleaned
        } else {
            "Waraqa native engine unavailable ($cleaned)"
        }
    }

    private fun ensureHandleLocked(
        modelPath: String,
        candidateDspLibDir: String? = null,
    ): Pair<Long, String> {
        if (!backend.isAvailable) {
            return 0L to formatUnavailableMessage(backend.unavailableReason)
        }
        if (modelPath.isBlank()) {
            return 0L to "Waraqa model file path is blank"
        }
        val desiredDspDir = resolveEffectiveDspLibDir(candidateDspLibDir)
        if (nativeHandle != 0L && loadedModelPath == modelPath && loadedDspLibDir == desiredDspDir) {
            if (desiredDspDir == null || ocrHmxLeaseToken?.let { npuLease.isTokenActive(it) } == true) {
                return nativeHandle to ""
            }
        }
        if (nativeHandle != 0L) {
            runCatching { backend.destroy(nativeHandle) }
            nativeHandle = 0L
            loadedModelPath = ""
            loadedDspLibDir = null
        }
        if (desiredDspDir == null) {
            releaseOcrHmxLeaseLocked()
        }
        val safeThreads = numThreads.coerceIn(1, 8)
        var effectiveDspDir: String? = null
        var created = 0L
        if (desiredDspDir != null) {
            val acq = npuLease.tryAcquire(
                tenant = com.harmony.qwen4.engine.NpuTenant.OCR_HMX,
                allowSameTenantReacquire = true,
                onRevoke = {
                    val onMainThread = runCatching {
                        val main = android.os.Looper.getMainLooper()
                        main != null && android.os.Looper.myLooper() == main
                    }.getOrDefault(false)
                    if (onMainThread) {
                        Thread({ releaseHmxIfActive() }, "harmony-ocr-hmx-revoke").apply {
                            isDaemon = true
                            start()
                        }
                    } else {
                        releaseHmxIfActive()
                    }
                },
            )
            if (acq.granted && acq.token != null && npuLease.isTokenActive(acq.token)) {
                ocrHmxLeaseToken = acq.token
                created = runCatching {
                    backend.initEx(modelPath, safeThreads, desiredDspDir)
                }.getOrDefault(0L)
                if (created != 0L && npuLease.isTokenActive(acq.token)) {
                    effectiveDspDir = desiredDspDir
                } else {
                    if (created != 0L) {
                        runCatching { backend.destroy(created) }
                        created = 0L
                    }
                    releaseOcrHmxLeaseLocked()
                }
            } else {
                releaseOcrHmxLeaseLocked()
            }
        }
        if (created == 0L) {
            releaseOcrHmxLeaseLocked()
            created = try {
                backend.init(modelPath, safeThreads)
            } catch (t: Throwable) {
                return 0L to "Waraqa init failed: ${t.message ?: t.javaClass.simpleName}"
            }
            effectiveDspDir = null
        }
        if (created == 0L) {
            return 0L to "Waraqa nativeInit returned null handle for $modelPath"
        }
        nativeHandle = created
        loadedModelPath = modelPath
        loadedDspLibDir = effectiveDspDir
        runCatching { backend.setUthmaniNormalize(created, uthmaniNormalizeEnabled) }
        return created to ""
    }

    fun recognizePageRgba(
        modelPath: String,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        autoOrient: Boolean = true,
        dspLibDir: String? = null,
        enableDeskew: Boolean = deskewEnabled,
        enablePageClean: Boolean = pageCleanEnabled,
        scriptPolicy: OcrScriptPolicy = if (uthmaniNormalizeEnabled) {
            OcrScriptPolicy.ORDINARY_BOOK_IMLAI
        } else {
            OcrScriptPolicy.AS_WRITTEN
        },
        isVerifiedSacredQuran: Boolean = false,
    ): WaraqaPageResult {
        if (!isValidRgbaBuffer(width, height, rgbaBytes.size)) {
            return WaraqaPageResult(
                text = "",
                available = backend.isAvailable,
                error = "Invalid RGBA image buffer (${width}x$height, bytes=${rgbaBytes.size})",
            )
        }
        val preprocessed = if (enableDeskew || enablePageClean) {
            WaraqaPagePreprocessor.preprocessRgba(
                rgbaBytes = rgbaBytes,
                width = width,
                height = height,
                enableDeskew = enableDeskew,
                enablePageClean = enablePageClean,
            )
        } else {
            WaraqaPreprocessResult(rgbaBytes, width, height)
        }
        return synchronized(lock) {
            val (handle, initErr) = ensureHandleLocked(modelPath, dspLibDir)
            if (handle == 0L) {
                return@synchronized WaraqaPageResult(
                    text = "",
                    available = false,
                    error = initErr,
                )
            }
            // Enforce fail-closed Sacred Quran verbatim isolation in native layer as well
            val allowNativeNorm = scriptPolicy == OcrScriptPolicy.ORDINARY_BOOK_IMLAI && !isVerifiedSacredQuran
            val overrideNativeNorm = allowNativeNorm != uthmaniNormalizeEnabled
            if (overrideNativeNorm) {
                runCatching { backend.setUthmaniNormalize(handle, allowNativeNorm) }
            }
            val rawJson = try {
                backend.recognizePageRgba(
                    handle,
                    preprocessed.rgbaBytes,
                    preprocessed.width,
                    preprocessed.height,
                    autoOrient,
                )
            } catch (t: Throwable) {
                return@synchronized WaraqaPageResult(
                    text = "",
                    available = true,
                    error = "Waraqa page OCR error: ${t.message ?: t.javaClass.simpleName}",
                )
            } finally {
                if (overrideNativeNorm) {
                    runCatching { backend.setUthmaniNormalize(handle, uthmaniNormalizeEnabled) }
                }
            }
            var parsed = WaraqaNativeBridge.parseRecognitionJson(rawJson)
            if (!parsed.isSuccess) return@synchronized parsed
            // Fail-closed Sacred Quran / Mushaf guard (B20): if native Uthmani->Imla'i normalization
            // was enabled and recognized output contains Sacred Quran / Mushaf markers, immediately
            // re-run verbatim with native normalization OFF so Uthmani Quran text is NEVER mutated.
            val detectedSacredQuran = isVerifiedSacredQuran ||
                OrdinaryArabicScriptConverter.isDetectedSacredQuranOrMushafText(parsed.text)
            if (allowNativeNorm && detectedSacredQuran) {
                runCatching { backend.setUthmaniNormalize(handle, false) }
                try {
                    val verbatimRaw = backend.recognizePageRgba(
                        handle,
                        preprocessed.rgbaBytes,
                        preprocessed.width,
                        preprocessed.height,
                        autoOrient,
                    )
                    val verbatimParsed = WaraqaNativeBridge.parseRecognitionJson(verbatimRaw)
                    if (verbatimParsed.isSuccess) {
                        parsed = verbatimParsed
                    }
                } catch (_: Throwable) {
                    // Preserve parsed result if verbatim retry fails unexpectedly
                } finally {
                    runCatching { backend.setUthmaniNormalize(handle, uthmaniNormalizeEnabled) }
                }
            }
            val normalizedText = OrdinaryArabicScriptConverter.convertIfPermitted(
                text = parsed.text,
                policy = scriptPolicy,
                isVerifiedSacredQuran = detectedSacredQuran,
            )
            val scriptAdjusted = if (normalizedText != parsed.text) {
                parsed.copy(text = normalizedText)
            } else {
                parsed
            }
            val warnings = WaraqaOcrOutputValidator.validate(scriptAdjusted.text)
            if (warnings.isNotEmpty()) {
                scriptAdjusted.copy(degenerateWarnings = warnings)
            } else {
                scriptAdjusted
            }
        }
    }

    fun recognizeLineRgba(
        modelPath: String,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        dspLibDir: String? = null,
    ): WaraqaPageResult {
        if (!isValidRgbaBuffer(width, height, rgbaBytes.size)) {
            return WaraqaPageResult(
                text = "",
                available = backend.isAvailable,
                error = "Invalid RGBA line buffer (${width}x$height, bytes=${rgbaBytes.size})",
            )
        }
        return synchronized(lock) {
            val (handle, initErr) = ensureHandleLocked(modelPath, dspLibDir)
            if (handle == 0L) {
                return@synchronized WaraqaPageResult(
                    text = "",
                    available = false,
                    error = initErr,
                )
            }
            val rawJson = try {
                backend.recognizeLineRgba(handle, rgbaBytes, width, height)
            } catch (t: Throwable) {
                return@synchronized WaraqaPageResult(
                    text = "",
                    available = true,
                    error = "Waraqa line OCR error: ${t.message ?: t.javaClass.simpleName}",
                )
            }
            WaraqaNativeBridge.parseRecognitionJson(rawJson)
        }
    }

    /**
     * Pure JVM-testable `waraqa#26` searchable Arabic PDF exporter calling
     * [WaraqaOcrBackend.exportSearchablePdf] (`nativeExportSearchablePdf`) safely with fail-closed
     * handling when the updated native `.so` symbol is not yet staged.
     */
    fun exportSearchablePdf(
        modelPath: String,
        imageBytes: ByteArray,
        outputPdfFile: File,
        dspLibDir: String? = null,
    ): WaraqaPdfExportResult {
        if (imageBytes.isEmpty()) {
            return WaraqaPdfExportResult(
                ok = false,
                rc = WaraqaNativeBridge.RC_INVALID_ARGS,
                error = "Image byte buffer is empty",
            )
        }
        return synchronized(lock) {
            val (handle, initErr) = ensureHandleLocked(modelPath, dspLibDir)
            if (handle == 0L) {
                return@synchronized WaraqaPdfExportResult(
                    ok = false,
                    rc = WaraqaNativeBridge.RC_NOT_LOADED,
                    error = initErr,
                )
            }
            outputPdfFile.parentFile?.mkdirs()
            val rc = try {
                backend.exportSearchablePdf(handle, imageBytes, outputPdfFile.absolutePath)
            } catch (t: Throwable) {
                return@synchronized WaraqaPdfExportResult(
                    ok = false,
                    rc = WaraqaNativeBridge.RC_EXCEPTION,
                    error = "Searchable PDF export error: ${t.message ?: t.javaClass.simpleName}",
                )
            }
            if (rc == WaraqaNativeBridge.RC_OK && outputPdfFile.isFile && outputPdfFile.length() > 0L) {
                WaraqaPdfExportResult(
                    ok = true,
                    pdfFile = outputPdfFile,
                    byteSize = outputPdfFile.length(),
                    rc = WaraqaNativeBridge.RC_OK,
                )
            } else {
                val msg = when (rc) {
                    WaraqaNativeBridge.RC_UNSUPPORTED_SYMBOL ->
                        "Searchable Arabic PDF export requires updated libharmony_ocr_engine.so (waraqa#26)."
                    WaraqaNativeBridge.RC_NOT_LOADED ->
                        "Waraqa OCR native library is not loaded."
                    else ->
                        "Searchable Arabic PDF export failed (rc=$rc)."
                }
                WaraqaPdfExportResult(ok = false, rc = rc, error = msg)
            }
        }
    }

    /**
     * Pure JVM-testable multi-page OCR driver accepting rendered RGBA pages and enforcing
     * [maxPages] capping, progress callbacks, and clean `## ص N — Page N` Markdown formatting.
     */
    fun recognizeRgbaPages(
        modelPath: String,
        totalPages: Int,
        maxPages: Int = DEFAULT_MAX_PDF_PAGES,
        autoOrient: Boolean = true,
        dspLibDir: String? = null,
        onPageProgress: ((WaraqaPageProgress) -> Unit)? = null,
        renderPageRgba: (pageIndexZeroBased: Int) -> Triple<ByteArray, Int, Int>?,
    ): WaraqaDocumentResult {
        if (totalPages <= 0) {
            return WaraqaDocumentResult(
                pages = emptyList(),
                markdown = "",
                totalPdfPages = 0,
                processedPages = 0,
                truncatedByPageCap = false,
                totalElapsedMs = 0.0,
                available = backend.isAvailable,
                error = "PDF has no pages",
            )
        }
        val safeCap = maxPages.coerceAtLeast(1)
        if (!backend.isAvailable) {
            return WaraqaDocumentResult(
                pages = emptyList(),
                markdown = "",
                totalPdfPages = totalPages,
                processedPages = 0,
                truncatedByPageCap = totalPages > safeCap,
                totalElapsedMs = 0.0,
                available = false,
                error = formatUnavailableMessage(backend.unavailableReason),
            )
        }
        val limit = minOf(totalPages, safeCap)
        val outPages = ArrayList<WaraqaDocumentPage>(limit)
        var totalElapsed = 0.0
        var lastBackend = ""

        for (i in 0 until limit) {
            val rendered = renderPageRgba(i) ?: continue
            val (rgba, w, h) = rendered
            val res = recognizePageRgba(
                modelPath = modelPath,
                rgbaBytes = rgba,
                width = w,
                height = h,
                autoOrient = autoOrient,
                dspLibDir = dspLibDir,
            )
            if (!res.available) {
                return WaraqaDocumentResult(
                    pages = outPages,
                    markdown = formatDocumentMarkdown(outPages),
                    totalPdfPages = totalPages,
                    processedPages = i,
                    truncatedByPageCap = totalPages > safeCap,
                    totalElapsedMs = totalElapsed,
                    backend = lastBackend,
                    available = false,
                    error = res.error,
                )
            }
            totalElapsed += res.elapsedMs
            if (res.backend.isNotBlank()) lastBackend = res.backend
            if (res.text.isNotBlank()) {
                outPages += WaraqaDocumentPage(
                    pageNumber = i + 1,
                    text = res.text,
                    lineCount = res.lines.size.coerceAtLeast(1),
                    elapsedMs = res.elapsedMs,
                    backend = res.backend,
                    fromOcr = true,
                )
            }
            onPageProgress?.invoke(
                WaraqaPageProgress(
                    completedPages = i + 1,
                    totalPages = limit,
                    lastPageElapsedMs = res.elapsedMs,
                ),
            )
        }

        return WaraqaDocumentResult(
            pages = outPages,
            markdown = formatDocumentMarkdown(outPages),
            totalPdfPages = totalPages,
            processedPages = limit,
            truncatedByPageCap = totalPages > safeCap,
            totalElapsedMs = totalElapsed,
            backend = lastBackend,
            available = true,
            error = "",
        )
    }

    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            close()
        }
    }

    fun releaseHmxIfActive(): Boolean = synchronized(lock) {
        var releasedAny = false
        if (nativeHandle != 0L && !loadedDspLibDir.isNullOrBlank()) {
            runCatching { backend.destroy(nativeHandle) }
            nativeHandle = 0L
            loadedModelPath = ""
            loadedDspLibDir = null
            releasedAny = true
        }
        if (ocrHmxLeaseToken != null || npuLease.isOwnedBy(com.harmony.qwen4.engine.NpuTenant.OCR_HMX)) {
            releaseOcrHmxLeaseLocked()
            releasedAny = true
        }
        releasedAny
    }

    fun releaseForImageHandoff(): Boolean = releaseHmxIfActive()

    fun release() {
        close()
    }

    fun close() {
        synchronized(lock) {
            if (nativeHandle != 0L) {
                runCatching { backend.destroy(nativeHandle) }
                nativeHandle = 0L
                loadedModelPath = ""
                loadedDspLibDir = null
            }
            releaseOcrHmxLeaseLocked()
        }
    }

    companion object {
        const val DEFAULT_NUM_THREADS: Int = 4
        const val DEFAULT_MAX_PDF_PAGES: Int = 30
        const val PDF_TARGET_DPI: Float = 200f
        const val PDF_MAX_SIDE_PX: Int = 2048
        const val SCANNED_PDF_MIN_CHARS_PER_PAGE: Int = 30
        const val MAX_OCR_IMAGE_PIXELS: Long = 64_000_000L

        fun isValidRgbaBuffer(width: Int, height: Int, byteSize: Int): Boolean {
            if (width <= 0 || height <= 0 || byteSize <= 0) return false
            val pixelCount = width.toLong() * height.toLong()
            if (pixelCount <= 0L || pixelCount > MAX_OCR_IMAGE_PIXELS) return false
            val requiredBytes = pixelCount * 4L
            return byteSize.toLong() >= requiredBytes
        }

        fun shouldTriggerScannedPdfOcr(nonWhitespaceChars: Int, pageCount: Int): Boolean {
            if (pageCount <= 0) return false
            val avgChars = nonWhitespaceChars.coerceAtLeast(0).toDouble() / pageCount.toDouble()
            return avgChars < SCANNED_PDF_MIN_CHARS_PER_PAGE.toDouble()
        }

        fun isPageSparseForOcr(pageText: String): Boolean {
            val nonWs = pageText.count { !it.isWhitespace() }
            return nonWs < SCANNED_PDF_MIN_CHARS_PER_PAGE
        }

        fun computePdfRenderDimensions(
            pageWidthPt: Int,
            pageHeightPt: Int,
            targetDpi: Float = PDF_TARGET_DPI,
            maxSidePx: Int = PDF_MAX_SIDE_PX,
        ): Pair<Int, Int> {
            val safeW = pageWidthPt.coerceAtLeast(1)
            val safeH = pageHeightPt.coerceAtLeast(1)
            val dpiScale = targetDpi / 72f
            val rawW = safeW * dpiScale
            val rawH = safeH * dpiScale
            val maxRaw = maxOf(rawW, rawH)
            val clampScale = if (maxRaw > maxSidePx.toFloat()) maxSidePx.toFloat() / maxRaw else 1f
            val outW = (rawW * clampScale).roundToInt().coerceIn(64, maxSidePx)
            val outH = (rawH * clampScale).roundToInt().coerceIn(64, maxSidePx)
            return outW to outH
        }

        fun compositeRgbaBytesInPlaceOnWhite(
            rgba: ByteArray,
            premultiplied: Boolean = true,
        ): ByteArray {
            val end = rgba.size - (rgba.size % 4)
            var i = 0
            while (i < end) {
                val a = rgba[i + 3].toInt() and 0xFF
                if (a != 255) {
                    if (a == 0) {
                        rgba[i] = 0xFF.toByte()
                        rgba[i + 1] = 0xFF.toByte()
                        rgba[i + 2] = 0xFF.toByte()
                    } else if (premultiplied) {
                        val invA = 255 - a
                        rgba[i] = minOf(255, (rgba[i].toInt() and 0xFF) + invA).toByte()
                        rgba[i + 1] = minOf(255, (rgba[i + 1].toInt() and 0xFF) + invA).toByte()
                        rgba[i + 2] = minOf(255, (rgba[i + 2].toInt() and 0xFF) + invA).toByte()
                    } else {
                        val invA = 255 - a
                        val r = rgba[i].toInt() and 0xFF
                        val g = rgba[i + 1].toInt() and 0xFF
                        val b = rgba[i + 2].toInt() and 0xFF
                        rgba[i] = ((r * a + 255 * invA + 127) / 255).toByte()
                        rgba[i + 1] = ((g * a + 255 * invA + 127) / 255).toByte()
                        rgba[i + 2] = ((b * a + 255 * invA + 127) / 255).toByte()
                    }
                    rgba[i + 3] = 0xFF.toByte()
                }
                i += 4
            }
            return rgba
        }

        fun argbPixelsToRgbaBytes(
            pixels: IntArray,
            width: Int,
            height: Int,
            compositeAlphaOnWhite: Boolean = true,
        ): ByteArray {
            require(width > 0 && height > 0) { "Invalid image dimensions (${width}x$height)" }
            val countLong = width.toLong() * height.toLong()
            require(countLong in 1L..MAX_OCR_IMAGE_PIXELS && countLong * 4L <= Int.MAX_VALUE.toLong()) {
                "Image dimensions exceed safe OCR bounds (${width}x$height)"
            }
            val count = countLong.toInt()
            require(pixels.size.toLong() >= countLong) { "Pixel array too small for ${width}x$height" }
            val out = ByteArray((countLong * 4L).toInt())
            var dst = 0
            for (i in 0 until count) {
                val px = pixels[i]
                val a = (px ushr 24) and 0xFF
                var r = (px ushr 16) and 0xFF
                var g = (px ushr 8) and 0xFF
                var b = px and 0xFF
                if (compositeAlphaOnWhite && a < 255) {
                    val invA = 255 - a
                    r = (r * a + 255 * invA + 127) / 255
                    g = (g * a + 255 * invA + 127) / 255
                    b = (b * a + 255 * invA + 127) / 255
                }
                out[dst++] = r.toByte()
                out[dst++] = g.toByte()
                out[dst++] = b.toByte()
                out[dst++] = (if (compositeAlphaOnWhite) 255 else a).toByte()
            }
            return out
        }

        fun formatPageMarkdownHeading(pageNumberOneBased: Int): String =
            "## ص $pageNumberOneBased — Page $pageNumberOneBased"

        fun formatDocumentMarkdown(pages: List<WaraqaDocumentPage>): String {
            val nonBlank = pages.filter { it.text.isNotBlank() }
            if (nonBlank.isEmpty()) return ""
            return nonBlank.joinToString("\n\n") { page ->
                "${formatPageMarkdownHeading(page.pageNumber)}\n${page.text.trim()}"
            }
        }

        fun formatElapsedSeconds(elapsedMs: Double): String {
            val safeMs = if (elapsedMs.isNaN() || elapsedMs.isInfinite() || elapsedMs < 0.0) 0.0 else elapsedMs
            val sec = safeMs / 1000.0
            return String.format(Locale.US, "%.1f s", sec)
        }

        fun formatScannedPdfOcrBadge(
            pageCount: Int,
            elapsedMs: Double,
            isArabic: Boolean = false,
        ): String {
            val sec = formatElapsedSeconds(elapsedMs)
            return if (isArabic) {
                val secAr = sec.replace(" s", " ث")
                "PDF ممسوح · $pageCount صفحة · Waraqa OCR ($secAr)"
            } else {
                val unit = if (pageCount == 1) "page" else "pages"
                "Scanned PDF · $pageCount $unit · Waraqa OCR ($sec)"
            }
        }

        fun formatImageOcrBadge(
            lineCount: Int,
            elapsedMs: Double,
            isArabic: Boolean = false,
        ): String {
            val sec = formatElapsedSeconds(elapsedMs)
            return if (isArabic) {
                val secAr = sec.replace(" s", " ث")
                "Waraqa OCR · $lineCount سطر ($secAr)"
            } else {
                val unit = if (lineCount == 1) "line" else "lines"
                "Waraqa OCR · $lineCount $unit ($sec)"
            }
        }
    }
}

/**
 * Harmony v5.0 single pure-C11 Arabic OCR pack: `waraqa_turath_h96_q8.q4ocr` (`33.4 MiB` Q8,
 * downloaded into Core AI pack instead of bundling `12.87 MiB` `waraqa_v1_q8.q4ocr` in APK).
 */
enum class WaraqaOcrPackChoice(
    val wire: String,
    val filename: String,
    val labelEn: String,
    val labelAr: String,
) {
    TURATH_H96_PRO(
        wire = "turath_h96_pro",
        filename = ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME,
        labelEn = "Waraqa Turath H=96 (33.4 MiB · Printed & Classical Arabic)",
        labelAr = "ورقة تراث H=96 (33.4 م.ب · العربية المطبوعة والتراثية)",
    );

    companion object {
        fun fromWire(raw: String?): WaraqaOcrPackChoice = TURATH_H96_PRO
    }
}

/**
 * Harmony v5.0 Offline Arabic OCR singleton powered by pure-C11 `libharmony_ocr_engine.so`
 * and `waraqa_turath_h96_q8.q4ocr` (`33.4 MiB`, `< 64 MiB` RAM, zero `Qwen4` NPU unload),
 * with `waraqa#35` deskew + `page_clean` pre-processing and `Nuqta PR #6` Uthmani->Imla'i
 * normalizer, paired with Qwen4 `27L` Vision (`458 MiB`) for camera/wild/table images.
 */
object WaraqaOcrService {

    const val DEFAULT_NUM_THREADS: Int = WaraqaOcrSessionManager.DEFAULT_NUM_THREADS
    const val DEFAULT_MAX_PDF_PAGES: Int = WaraqaOcrSessionManager.DEFAULT_MAX_PDF_PAGES
    const val SCANNED_PDF_MIN_CHARS_PER_PAGE: Int = WaraqaOcrSessionManager.SCANNED_PDF_MIN_CHARS_PER_PAGE

    @Volatile
    private var npuIdleProvider: () -> Boolean = { false }

    @Volatile
    private var selectedPack: WaraqaOcrPackChoice = WaraqaOcrPackChoice.TURATH_H96_PRO

    @Volatile
    private var externalPackResolver: ((WaraqaOcrPackChoice) -> File?)? = null

    private val session = WaraqaOcrSessionManager(
        backend = NativeWaraqaOcrBackend,
        numThreads = DEFAULT_NUM_THREADS,
        isNpuIdleProvider = { npuIdleProvider() },
    )

    val selectedOcrPack: WaraqaOcrPackChoice
        get() = selectedPack

    fun setSelectedOcrPack(choice: WaraqaOcrPackChoice) {
        selectedPack = WaraqaOcrPackChoice.TURATH_H96_PRO
    }

    val isUthmaniNormalizeEnabled: Boolean
        get() = session.isUthmaniNormalizeEnabled

    fun setUthmaniNormalize(enable: Boolean): Boolean = session.setUthmaniNormalize(enable)

    var deskewEnabled: Boolean
        get() = session.deskewEnabled
        set(value) {
            session.deskewEnabled = value
        }

    var pageCleanEnabled: Boolean
        get() = session.pageCleanEnabled
        set(value) {
            session.pageCleanEnabled = value
        }

    fun setExternalOcrPackResolver(resolver: (WaraqaOcrPackChoice) -> File?) {
        externalPackResolver = resolver
    }

    /**
     * Locates an installed pure-C11 `waraqa_turath_h96_q8.q4ocr` (or compatible `.q4ocr` BYOM)
     * pack under `noBackupFilesDir/models/` or `noBackupFilesDir/models/ocr/`.
     */
    fun findInstalledTurathModel(context: Context): File? {
        runCatching { externalPackResolver?.invoke(WaraqaOcrPackChoice.TURATH_H96_PRO) }
            .getOrNull()
            ?.takeIf { isValidExternalQ4OcrFile(it) }
            ?.let { return it }
        return findInstalledTurathModelInDir(File(context.noBackupFilesDir, "models"))
    }

    fun findInstalledTurathModelInDir(modelsRootDir: File): File? {
        val searchDirs = listOf(modelsRootDir, File(modelsRootDir, "ocr"))
        val priorityNames = listOf(
            ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME,
            "waraqa_turath_h96.q4ocr",
            "waraqa_v1_q8.q4ocr",
        )
        for (dir in searchDirs) {
            if (!dir.isDirectory) continue
            for (name in priorityNames) {
                val candidate = File(dir, name)
                if (isValidExternalQ4OcrFile(candidate)) return candidate
            }
            val anyQ4Ocr = dir.listFiles { f ->
                f.isFile && f.name.endsWith(".q4ocr", ignoreCase = true)
            }?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
            for (candidate in anyQ4Ocr) {
                if (isValidExternalQ4OcrFile(candidate)) return candidate
            }
        }
        return null
    }

    fun resolveModelFileForChoice(
        choice: WaraqaOcrPackChoice,
        externalTurathFile: File?,
    ): Pair<File?, WaraqaOcrPackChoice> {
        if (externalTurathFile != null && isValidExternalQ4OcrFile(externalTurathFile)) {
            return externalTurathFile to WaraqaOcrPackChoice.TURATH_H96_PRO
        }
        return null to WaraqaOcrPackChoice.TURATH_H96_PRO
    }

    internal fun isValidExternalQ4OcrFile(file: File): Boolean {
        if (!file.isFile || file.length() < 8L) return false
        return WaraqaNativeBridge.detectContainerFormat(file) == OcrContainerFormat.Q4OCR
    }

    private fun resolveActiveModelFile(context: Context): Pair<File?, String> {
        val modelFile = findInstalledTurathModel(context)
        return if (modelFile != null) {
            modelFile to ""
        } else {
            null to "Waraqa Turath H=96 OCR pack (${ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME}) not downloaded yet"
        }
    }

    fun setNpuIdleProvider(provider: () -> Boolean) {
        npuIdleProvider = provider
    }

    val isHybridHmxActive: Boolean
        get() = session.isHybridHmxActive

    private fun resolveHexagonDspLibDirIfIdle(context: Context): String? {
        if (!runCatching { npuIdleProvider() }.getOrDefault(false)) return null
        val extracted = runCatching { DspSkelExtractor.extractImageSkelIfNeeded(context) }.getOrNull()
        return extracted?.takeIf { it.skelPresent && it.dspDirPath.isNotBlank() }?.dspDirPath
    }

    fun isAvailable(context: Context): Boolean {
        if (!WaraqaNativeBridge.isNativeAvailable) return false
        return resolveActiveModelFile(context).first != null
    }

    suspend fun recognizePageRgba(
        modelPath: String,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        autoOrient: Boolean = true,
        scriptPolicy: OcrScriptPolicy = OcrScriptPolicy.AS_WRITTEN,
        isVerifiedSacredQuran: Boolean = false,
    ): WaraqaPageResult = withContext(Dispatchers.Default) {
        session.recognizePageRgba(
            modelPath = modelPath,
            rgbaBytes = rgbaBytes,
            width = width,
            height = height,
            autoOrient = autoOrient,
            scriptPolicy = scriptPolicy,
            isVerifiedSacredQuran = isVerifiedSacredQuran,
        )
    }

    suspend fun recognizeImageUri(
        context: Context,
        uri: Uri,
        autoOrient: Boolean = true,
        maxDim: Int = 2048,
    ): WaraqaPageResult {
        val bmp = MediaEncoder.decodeAndOrientBitmapFromUri(context, uri, maxDim = maxDim)
            ?: return WaraqaPageResult(
                text = "",
                available = WaraqaNativeBridge.isNativeAvailable,
                error = "Could not decode OCR image from URI",
            )
        return try {
            recognizeBitmap(
                context = context,
                bitmap = bmp,
                autoOrient = autoOrient,
            )
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
            runCatching { session.releaseHmxIfActive() }
        }
    }

    suspend fun recognizeBitmap(
        context: Context,
        bitmap: Bitmap,
        autoOrient: Boolean = true,
        scriptPolicy: OcrScriptPolicy = if (session.isUthmaniNormalizeEnabled) {
            OcrScriptPolicy.ORDINARY_BOOK_IMLAI
        } else {
            OcrScriptPolicy.AS_WRITTEN
        },
    ): WaraqaPageResult = withContext(Dispatchers.Default) {
        if (!WaraqaNativeBridge.isNativeAvailable) {
            return@withContext WaraqaPageResult(
                text = "",
                available = false,
                error = WaraqaNativeBridge.loadError.ifBlank { WaraqaNativeBridge.UNSUPPORTED_ISA_MESSAGE },
            )
        }
        val (modelFile, err) = resolveActiveModelFile(context)
        if (modelFile == null) {
            return@withContext WaraqaPageResult(
                text = "",
                available = false,
                error = err,
            )
        }
        val rgba = try {
            bitmapToRgbaBytes(bitmap)
        } catch (t: Throwable) {
            return@withContext WaraqaPageResult(
                text = "",
                available = true,
                error = "Could not extract RGBA pixels: ${t.message ?: t.javaClass.simpleName}",
            )
        }
        val dspDir = resolveHexagonDspLibDirIfIdle(context)
        session.recognizePageRgba(
            modelPath = modelFile.absolutePath,
            rgbaBytes = rgba,
            width = bitmap.width,
            height = bitmap.height,
            autoOrient = autoOrient,
            dspLibDir = dspDir,
            scriptPolicy = scriptPolicy,
        )
    }

    suspend fun recognizeLineBitmap(
        context: Context,
        bitmap: Bitmap,
    ): WaraqaPageResult = withContext(Dispatchers.Default) {
        if (!WaraqaNativeBridge.isNativeAvailable) {
            return@withContext WaraqaPageResult(
                text = "",
                available = false,
                error = WaraqaNativeBridge.loadError.ifBlank { WaraqaNativeBridge.UNSUPPORTED_ISA_MESSAGE },
            )
        }
        val (modelFile, err) = resolveActiveModelFile(context)
        if (modelFile == null) {
            return@withContext WaraqaPageResult(
                text = "",
                available = false,
                error = err,
            )
        }
        val rgba = try {
            bitmapToRgbaBytes(bitmap)
        } catch (t: Throwable) {
            return@withContext WaraqaPageResult(
                text = "",
                available = true,
                error = "Could not extract line RGBA pixels: ${t.message ?: t.javaClass.simpleName}",
            )
        }
        val dspDir = resolveHexagonDspLibDirIfIdle(context)
        session.recognizeLineRgba(
            modelPath = modelFile.absolutePath,
            rgbaBytes = rgba,
            width = bitmap.width,
            height = bitmap.height,
            dspLibDir = dspDir,
        )
    }

    suspend fun recognizePdf(
        context: Context,
        pfd: ParcelFileDescriptor,
        maxPages: Int = DEFAULT_MAX_PDF_PAGES,
        autoOrient: Boolean = true,
        onPageProgress: ((WaraqaPageProgress) -> Unit)? = null,
    ): WaraqaDocumentResult = withContext(Dispatchers.IO) {
        if (!WaraqaNativeBridge.isNativeAvailable) {
            return@withContext WaraqaDocumentResult(
                pages = emptyList(),
                markdown = "",
                totalPdfPages = 0,
                processedPages = 0,
                truncatedByPageCap = false,
                totalElapsedMs = 0.0,
                available = false,
                error = WaraqaNativeBridge.loadError.ifBlank { WaraqaNativeBridge.UNSUPPORTED_ISA_MESSAGE },
            )
        }
        val (modelFile, err) = resolveActiveModelFile(context)
        if (modelFile == null) {
            return@withContext WaraqaDocumentResult(
                pages = emptyList(),
                markdown = "",
                totalPdfPages = 0,
                processedPages = 0,
                truncatedByPageCap = false,
                totalElapsedMs = 0.0,
                available = false,
                error = err,
            )
        }

        val dspDir = resolveHexagonDspLibDirIfIdle(context)
        val rgbaScratch = ReusableRgbaPageScratch()
        var reusableBitmap: Bitmap? = null
        var reusableCanvas: Canvas? = null
        try {
            PdfRenderer(pfd).use { renderer ->
                session.recognizeRgbaPages(
                    modelPath = modelFile.absolutePath,
                    totalPages = renderer.pageCount,
                    maxPages = maxPages,
                    autoOrient = autoOrient,
                    dspLibDir = dspDir,
                    onPageProgress = onPageProgress,
                ) { pageIdx ->
                    renderer.openPage(pageIdx).use { page ->
                        val (targetW, targetH) = WaraqaOcrSessionManager.computePdfRenderDimensions(
                            pageWidthPt = page.width,
                            pageHeightPt = page.height,
                        )
                        val existingBmp = reusableBitmap
                        val bmp = if (existingBmp != null &&
                            !existingBmp.isRecycled &&
                            existingBmp.width == targetW &&
                            existingBmp.height == targetH
                        ) {
                            existingBmp
                        } else {
                            if (existingBmp != null && !existingBmp.isRecycled) {
                                existingBmp.recycle()
                            }
                            reusableBitmap = null
                            reusableCanvas = null
                            Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888).also { created ->
                                reusableBitmap = created
                                reusableCanvas = Canvas(created)
                            }
                        }
                        val canvas = reusableCanvas ?: Canvas(bmp).also { reusableCanvas = it }
                        canvas.drawColor(Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        val reusedOut = rgbaScratch.acquireExact(targetW, targetH)
                        Triple(bitmapToRgbaBytes(bmp, reusableOut = reusedOut), targetW, targetH)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            WaraqaDocumentResult(
                pages = emptyList(),
                markdown = "",
                totalPdfPages = 0,
                processedPages = 0,
                truncatedByPageCap = false,
                totalElapsedMs = 0.0,
                available = false,
                error = "PDF is password-protected or access was denied (${se.message ?: "SecurityException"})",
            )
        } catch (t: Throwable) {
            WaraqaDocumentResult(
                pages = emptyList(),
                markdown = "",
                totalPdfPages = 0,
                processedPages = 0,
                truncatedByPageCap = false,
                totalElapsedMs = 0.0,
                available = false,
                error = "Could not render PDF for OCR: ${t.message ?: t.javaClass.simpleName}",
            )
        } finally {
            rgbaScratch.clear()
            reusableCanvas = null
            reusableBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            reusableBitmap = null
            runCatching { session.releaseHmxIfActive() }
        }
    }

    suspend fun recognizePdf(
        context: Context,
        pdfFile: File,
        maxPages: Int = DEFAULT_MAX_PDF_PAGES,
        autoOrient: Boolean = true,
        onPageProgress: ((WaraqaPageProgress) -> Unit)? = null,
    ): WaraqaDocumentResult = withContext(Dispatchers.IO) {
        if (!pdfFile.isFile || !pdfFile.canRead()) {
            return@withContext WaraqaDocumentResult(
                pages = emptyList(),
                markdown = "",
                totalPdfPages = 0,
                processedPages = 0,
                truncatedByPageCap = false,
                totalElapsedMs = 0.0,
                available = false,
                error = "PDF file is missing or unreadable",
            )
        }
        try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                recognizePdf(
                    context = context,
                    pfd = pfd,
                    maxPages = maxPages,
                    autoOrient = autoOrient,
                    onPageProgress = onPageProgress,
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            WaraqaDocumentResult(
                pages = emptyList(),
                markdown = "",
                totalPdfPages = 0,
                processedPages = 0,
                truncatedByPageCap = false,
                totalElapsedMs = 0.0,
                available = false,
                error = "Could not open PDF for OCR: ${t.message ?: t.javaClass.simpleName}",
            )
        }
    }

    suspend fun exportSearchablePdf(
        context: Context,
        imageBytes: ByteArray,
        outputPdfFile: File,
    ): WaraqaPdfExportResult = withContext(Dispatchers.IO) {
        if (!WaraqaNativeBridge.isNativeAvailable) {
            return@withContext WaraqaPdfExportResult(
                ok = false,
                rc = WaraqaNativeBridge.RC_NOT_LOADED,
                error = WaraqaNativeBridge.loadError.ifBlank { WaraqaNativeBridge.UNSUPPORTED_ISA_MESSAGE },
            )
        }
        val (modelFile, err) = resolveActiveModelFile(context)
        if (modelFile == null) {
            return@withContext WaraqaPdfExportResult(
                ok = false,
                rc = WaraqaNativeBridge.RC_NOT_LOADED,
                error = err,
            )
        }
        val dspDir = resolveHexagonDspLibDirIfIdle(context)
        try {
            session.exportSearchablePdf(
                modelPath = modelFile.absolutePath,
                imageBytes = imageBytes,
                outputPdfFile = outputPdfFile,
                dspLibDir = dspDir,
            )
        } finally {
            runCatching { session.releaseHmxIfActive() }
        }
    }

    suspend fun exportBitmapToSearchablePdf(
        context: Context,
        bitmap: Bitmap,
        outputPdfFile: File,
        jpegQuality: Int = 90,
    ): WaraqaPdfExportResult = withContext(Dispatchers.IO) {
        if (bitmap.isRecycled) {
            return@withContext WaraqaPdfExportResult(
                ok = false,
                rc = WaraqaNativeBridge.RC_INVALID_ARGS,
                error = "Source bitmap is recycled and cannot be exported to PDF",
            )
        }
        val composited = runCatching {
            AlphaWhiteCompositor.compositeBitmapOnWhiteIfAlpha(bitmap)
        }.getOrElse { err ->
            return@withContext WaraqaPdfExportResult(
                ok = false,
                rc = WaraqaNativeBridge.RC_INVALID_ARGS,
                error = "Could not prepare bitmap for searchable PDF export: ${err.message ?: err.javaClass.simpleName}",
            )
        }
        val baos = ByteArrayOutputStream()
        val encoded = try {
            runCatching {
                composited.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(70, 100), baos)
            }.getOrDefault(false)
        } finally {
            if (composited !== bitmap && !composited.isRecycled) {
                composited.recycle()
            }
        }
        if (!encoded || baos.size() <= 0) {
            return@withContext WaraqaPdfExportResult(
                ok = false,
                rc = WaraqaNativeBridge.RC_INVALID_ARGS,
                error = "Could not encode bitmap to JPEG for searchable PDF export",
            )
        }
        exportSearchablePdf(context, baos.toByteArray(), outputPdfFile)
    }

    fun onTrimMemory(level: Int) {
        session.onTrimMemory(level)
    }

    fun releaseHmxIfActive(): Boolean = session.releaseHmxIfActive()

    fun releaseForImageHandoff(): Boolean = session.releaseForImageHandoff()

    fun release() {
        session.release()
    }

    fun close() {
        session.close()
    }

    private fun bitmapToRgbaBytes(
        bitmap: Bitmap,
        reusableOut: ByteArray? = null,
    ): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixelCountLong = w.toLong() * h.toLong()
        require(w > 0 && h > 0 && pixelCountLong <= WaraqaOcrSessionManager.MAX_OCR_IMAGE_PIXELS) {
            "Bitmap dimensions out of safe OCR bounds (${w}x$h)"
        }
        val requiredBytes = (pixelCountLong * 4L).toInt()
        val out = if (reusableOut != null && reusableOut.size == requiredBytes) {
            reusableOut
        } else {
            ByteArray(requiredBytes)
        }
        if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap.copyPixelsToBuffer(ByteBuffer.wrap(out))
            if (bitmap.hasAlpha()) {
                WaraqaOcrSessionManager.compositeRgbaBytesInPlaceOnWhite(
                    rgba = out,
                    premultiplied = bitmap.isPremultiplied,
                )
            }
        } else {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { fallback ->
                    Canvas(fallback).apply {
                        drawColor(Color.WHITE)
                        drawBitmap(bitmap, 0f, 0f, null)
                    }
                }
            try {
                copy.copyPixelsToBuffer(ByteBuffer.wrap(out))
                if (copy.hasAlpha()) {
                    WaraqaOcrSessionManager.compositeRgbaBytesInPlaceOnWhite(
                        rgba = out,
                        premultiplied = copy.isPremultiplied,
                    )
                }
            } finally {
                copy.recycle()
            }
        }
        return out
    }
}
