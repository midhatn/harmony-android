// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ocr

import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.harmony.qwen4.engine.DspSkelExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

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
 * Pure JVM-testable session manager backing [WaraqaOcrService].
 *
 * Keeps `libharmony_ocr_engine.so` lazily initialized (`numThreads = 4`, `< 40 MB` CPU RAM),
 * routes Arabic OCR through Hybrid Hexagon HMX (`nativeInitEx` with `dspLibDir`) when the
 * Hexagon NPU is idle, fails closed seamlessly to ARM64 `I8MM`/`SDOT` CPU whenever Qwen4
 * holds the NPU or HMX init is unavailable, and NEVER unloads Qwen4.
 */
class WaraqaOcrSessionManager(
    private val backend: WaraqaOcrBackend = NativeWaraqaOcrBackend,
    private val numThreads: Int = DEFAULT_NUM_THREADS,
    private val isNpuIdleProvider: () -> Boolean = { false },
) {
    private val lock = Any()
    private var nativeHandle: Long = 0L
    private var loadedModelPath: String = ""
    private var loadedDspLibDir: String? = null

    @Volatile
    private var uthmaniNormalizeEnabled: Boolean = false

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

    fun isReadyForModel(modelPath: String): Boolean = synchronized(lock) {
        nativeHandle != 0L && loadedModelPath == modelPath
    }

    internal fun resolveEffectiveDspLibDir(candidateDspLibDir: String?): String? {
        val cleaned = candidateDspLibDir?.trim().orEmpty()
        if (cleaned.isEmpty()) return null
        return if (runCatching { isNpuIdleProvider() }.getOrDefault(false)) cleaned else null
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
            return nativeHandle to ""
        }
        if (nativeHandle != 0L) {
            runCatching { backend.destroy(nativeHandle) }
            nativeHandle = 0L
            loadedModelPath = ""
            loadedDspLibDir = null
        }
        val safeThreads = numThreads.coerceIn(1, 8)
        var effectiveDspDir: String? = null
        var created = 0L
        if (desiredDspDir != null) {
            created = runCatching {
                backend.initEx(modelPath, safeThreads, desiredDspDir)
            }.getOrDefault(0L)
            if (created != 0L) {
                effectiveDspDir = desiredDspDir
            }
        }
        if (created == 0L) {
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
    ): WaraqaPageResult {
        if (!isValidRgbaBuffer(width, height, rgbaBytes.size)) {
            return WaraqaPageResult(
                text = "",
                available = backend.isAvailable,
                error = "Invalid RGBA image buffer (${width}x$height, bytes=${rgbaBytes.size})",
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
                backend.recognizePageRgba(handle, rgbaBytes, width, height, autoOrient)
            } catch (t: Throwable) {
                return@synchronized WaraqaPageResult(
                    text = "",
                    available = true,
                    error = "Waraqa page OCR error: ${t.message ?: t.javaClass.simpleName}",
                )
            }
            WaraqaNativeBridge.parseRecognitionJson(rawJson)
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

    fun onTrimMemory(level: Int) {
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            close()
        }
    }

    /**
     * Recognizes a page via V8 `Q4VLOCR` (`Nuqta-Arabic-OCR-0.8B` / `OvisOCR3`) when the file
     * header starts with `Q4VO`, automatically enabling 15-line Mushaf vertical strip-tiling
     * (`height > 1.35 * width` or [forceTile] = `true`) and falling back cleanly to legacy
     * `.q4ocr` when a legacy container is passed.
     */
    fun recognizeAutoFormatRgba(
        modelPath: String,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        autoOrient: Boolean = true,
        dspLibDir: String? = null,
        maxTokens: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_TOKENS,
        maxStrips: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_STRIPS,
        forceTile: Boolean = false,
        verifyCrc32: Boolean = false,
    ): WaraqaPageResult {
        if (!isValidRgbaBuffer(width, height, rgbaBytes.size)) {
            return WaraqaPageResult(
                text = "",
                available = backend.isAvailable,
                error = "Invalid RGBA image buffer (${width}x$height, bytes=${rgbaBytes.size})",
            )
        }
        val format = WaraqaNativeBridge.detectContainerFormat(File(modelPath))
        if (format == OcrContainerFormat.LEGACY_Q4OCR) {
            return recognizePageRgba(
                modelPath = modelPath,
                rgbaBytes = rgbaBytes,
                width = width,
                height = height,
                autoOrient = autoOrient,
                dspLibDir = dspLibDir,
            )
        }
        if (format != OcrContainerFormat.Q4VLOCR) {
            return WaraqaPageResult(
                text = "",
                available = backend.isAvailable,
                error = "Unsupported OCR container magic for $modelPath",
            )
        }
        if (!backend.isAvailable) {
            return WaraqaPageResult(
                text = "",
                available = false,
                error = formatUnavailableMessage(backend.unavailableReason),
            )
        }
        return synchronized(lock) {
            val handle = try {
                backend.vlocrOpen(modelPath, numThreads.coerceIn(1, 8), verifyCrc32)
            } catch (t: Throwable) {
                return@synchronized WaraqaPageResult(
                    text = "",
                    available = false,
                    error = "Q4VLOCR open failed: ${t.message ?: t.javaClass.simpleName}",
                )
            }
            if (handle <= 0L) {
                return@synchronized WaraqaPageResult(
                    text = "",
                    available = false,
                    error = "nativeVlocrOpen returned null handle for $modelPath",
                )
            }
            try {
                val useTiled = forceTile || WaraqaNativeBridge.shouldAutoTileMushaf(width, height)
                val rawJson = if (useTiled) {
                    backend.vlocrRecognizeTiledRgba(handle, rgbaBytes, width, height, maxTokens, maxStrips)
                } else {
                    backend.vlocrRecognizeRgba(handle, rgbaBytes, width, height, maxTokens)
                }
                WaraqaNativeBridge.parseRecognitionJson(rawJson)
            } catch (t: Throwable) {
                WaraqaPageResult(
                    text = "",
                    available = true,
                    error = "Q4VLOCR recognition error: ${t.message ?: t.javaClass.simpleName}",
                )
            } finally {
                runCatching { backend.vlocrClose(handle) }
            }
        }
    }

    /**
     * Releases an active Hybrid Hexagon HMX OCR session so Hexagon VTCM is completely free before
     * launching Qwen4 chat or `:image` batches on single-VTCM Snapdragon devices (SM8750/SM8850),
     * while preserving CPU-only OCR sessions untouched.
     */
    fun releaseHmxIfActive(): Boolean = synchronized(lock) {
        if (nativeHandle != 0L && !loadedDspLibDir.isNullOrBlank()) {
            runCatching { backend.destroy(nativeHandle) }
            nativeHandle = 0L
            loadedModelPath = ""
            loadedDspLibDir = null
            true
        } else {
            false
        }
    }

    fun close() {
        synchronized(lock) {
            if (nativeHandle != 0L) {
                runCatching { backend.destroy(nativeHandle) }
                nativeHandle = 0L
                loadedModelPath = ""
                loadedDspLibDir = null
            }
        }
    }

    companion object {
        const val DEFAULT_NUM_THREADS: Int = 4
        const val DEFAULT_MAX_PDF_PAGES: Int = 30
        const val PDF_TARGET_DPI: Float = 200f
        const val PDF_MAX_SIDE_PX: Int = 2048
        const val SCANNED_PDF_MIN_CHARS_PER_PAGE: Int = 30
        const val MAX_OCR_IMAGE_PIXELS: Long = 64_000_000L

        /**
         * 64-bit overflow-safe RGBA buffer validation guarding JNI calls against 32-bit
         * `width * height * 4` wraparound.
         */
        fun isValidRgbaBuffer(width: Int, height: Int, byteSize: Int): Boolean {
            if (width <= 0 || height <= 0 || byteSize <= 0) return false
            val pixelCount = width.toLong() * height.toLong()
            if (pixelCount <= 0L || pixelCount > MAX_OCR_IMAGE_PIXELS) return false
            val requiredBytes = pixelCount * 4L
            return byteSize.toLong() >= requiredBytes
        }

        /**
         * Returns `true` when PDF text extraction returned empty or sparse text
         * (`< 30` non-whitespace characters per page), triggering automatic offline Waraqa OCR.
         */
        fun shouldTriggerScannedPdfOcr(nonWhitespaceChars: Int, pageCount: Int): Boolean {
            if (pageCount <= 0) return false
            val avgChars = nonWhitespaceChars.coerceAtLeast(0).toDouble() / pageCount.toDouble()
            return avgChars < SCANNED_PDF_MIN_CHARS_PER_PAGE.toDouble()
        }

        fun isPageSparseForOcr(pageText: String): Boolean {
            val nonWs = pageText.count { !it.isWhitespace() }
            return nonWs < SCANNED_PDF_MIN_CHARS_PER_PAGE
        }

        /**
         * Computes ~200 DPI bitmap render dimensions for a PDF page in 1/72" points,
         * strictly capped at [maxSidePx] (`2048 px`) so memory stays bounded.
         */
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

        /**
         * Endian-safe conversion from Android `0xAARRGGBB` pixel ints to tightly packed
         * `[R, G, B, A]` byte stream expected by `nativeRecognizePageRgba`.
         * Transparent pixels composite cleanly onto white paper (`255, 255, 255, 255`).
         */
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
 * Selectable offline Arabic OCR weight pack for [WaraqaOcrService]:
 * - [DAY_ONE_V1]: bundled 13.5 MB Modern Arabic Waraqa v1 pack (always available Day One).
 * - [TURATH_H96_PRO]: optional ~35 MB Classical Arabic & full-tashkeel Turath H=96 Pro pack
 *   (Apache-2.0, downloaded on demand into the local models directory; falls back cleanly to
 *   [DAY_ONE_V1] whenever not yet downloaded).
 */
enum class WaraqaOcrPackChoice(
    val wire: String,
    val filename: String,
    val labelEn: String,
    val labelAr: String,
) {
    DAY_ONE_V1(
        wire = "day_one_v1",
        filename = WaraqaAssetExtractor.MODEL_FILENAME,
        labelEn = "Modern Waraqa v1 (13.5 MB Built-in)",
        labelAr = "ورقة v1 الحديث (13.5 MB مدمج)",
    ),
    TURATH_H96_PRO(
        wire = "turath_h96_pro",
        filename = "waraqa_turath_h96_q8.q4ocr",
        labelEn = "Turath H=96 Classical & Tashkeel (~35 MB)",
        labelAr = "تراث H=96 للكلاسيكي والتشكيل (~35 MB)",
    );

    companion object {
        fun fromWire(raw: String?): WaraqaOcrPackChoice =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: DAY_ONE_V1
    }
}

/**
 * Day-One bundled offline Arabic OCR singleton powered by bare-metal `libharmony_ocr_engine.so`
 * and `assets/waraqa/waraqa_v1_q8.q4ocr` (`< 40 MB` CPU RAM, zero `Qwen4` NPU unload), with
 * seamless opt-in switching to the downloaded Classical/Tashkeel `waraqa_turath_h96_q8.q4ocr` pack.
 */
object WaraqaOcrService {

    const val DEFAULT_NUM_THREADS: Int = WaraqaOcrSessionManager.DEFAULT_NUM_THREADS
    const val DEFAULT_MAX_PDF_PAGES: Int = WaraqaOcrSessionManager.DEFAULT_MAX_PDF_PAGES
    const val SCANNED_PDF_MIN_CHARS_PER_PAGE: Int = WaraqaOcrSessionManager.SCANNED_PDF_MIN_CHARS_PER_PAGE

    @Volatile
    private var npuIdleProvider: () -> Boolean = { false }

    @Volatile
    private var selectedPack: WaraqaOcrPackChoice = WaraqaOcrPackChoice.DAY_ONE_V1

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
        selectedPack = choice
    }

    val isUthmaniNormalizeEnabled: Boolean
        get() = session.isUthmaniNormalizeEnabled

    fun setUthmaniNormalize(enable: Boolean): Boolean = session.setUthmaniNormalize(enable)

    fun setExternalOcrPackResolver(resolver: (WaraqaOcrPackChoice) -> File?) {
        externalPackResolver = resolver
    }

    /**
     * Pure JVM-testable OCR model file resolver: selects the optional downloaded Classical/Tashkeel
     * `Turath H=96` pack when chosen and valid on disk, otherwise falls back seamlessly to the
     * bundled Day-One `Waraqa v1` model file.
     */
    fun resolveModelFileForChoice(
        choice: WaraqaOcrPackChoice,
        bundledModelFile: File?,
        externalTurathFile: File?,
    ): Pair<File?, WaraqaOcrPackChoice> {
        if (choice == WaraqaOcrPackChoice.TURATH_H96_PRO &&
            externalTurathFile != null &&
            externalTurathFile.isFile &&
            externalTurathFile.length() >= 8L &&
            isValidExternalQ4OcrFile(externalTurathFile)
        ) {
            return externalTurathFile to WaraqaOcrPackChoice.TURATH_H96_PRO
        }
        return bundledModelFile to WaraqaOcrPackChoice.DAY_ONE_V1
    }

    internal fun isValidExternalQ4OcrFile(file: File): Boolean {
        return runCatching {
            val head = ByteArray(8)
            val read = file.inputStream().use { it.read(head) }
            if (read < 5) return@runCatching false
            if (WaraqaAssetExtractor.isElfHeader(head, read)) return@runCatching false
            WaraqaAssetExtractor.hasQ4OcrMagic(head, read)
        }.getOrDefault(false)
    }

    private fun resolveActiveModelFile(context: Context): Pair<File?, String> {
        val bundled = WaraqaAssetExtractor.extractIfNeeded(context)
        val extFile = if (selectedPack == WaraqaOcrPackChoice.TURATH_H96_PRO) {
            runCatching { externalPackResolver?.invoke(WaraqaOcrPackChoice.TURATH_H96_PRO) }.getOrNull()
        } else {
            null
        }
        val (resolved, _) = resolveModelFileForChoice(
            choice = selectedPack,
            bundledModelFile = bundled.takeIf { it.available }?.modelFile,
            externalTurathFile = extFile,
        )
        return if (resolved != null) {
            resolved to ""
        } else {
            null to bundled.error.ifBlank { "Waraqa OCR assets not staged" }
        }
    }

    /**
     * Registers an NPU-idle probe (wired from ViewModel/HardwareLeaseScheduler without
     * coupling `com.harmony.qwen4.ocr` to the LLM service). When idle, Waraqa OCR passes
     * the extracted Hexagon `v81`/`v79` image skel directory (`<filesDir>/hexagon-dsp`)
     * to `nativeInitEx` for ~55 ms Hybrid HMX acceleration, failing closed to ARM64 CPU
     * whenever Qwen4 holds the NPU or cDSP is busy.
     */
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

    /**
     * Locates an installed V8 `Q4VO` (`Nuqta-Arabic-OCR-0.8B` / `OvisOCR3`) `.q4vlocr` pack under
     * `noBackupFilesDir/models/` or `noBackupFilesDir/models/ocr/` (strictly verified via `Q4VO`
     * magic header; returns `null` if no valid VLOCR model is installed).
     */
    fun findInstalledVlocrModel(context: Context): File? =
        findInstalledVlocrModelInDir(File(context.noBackupFilesDir, "models"))

    fun findInstalledVlocrModelInDir(modelsRootDir: File): File? {
        val searchDirs = listOf(File(modelsRootDir, "ocr"), modelsRootDir)
        val priorityNames = listOf(
            com.harmony.qwen4.models.ModelCatalog.V8_NUQTA_OCR_FILENAME,
            "nuqta_arabic_ocr_08b_q4.q4vlocr",
            "nuqta_arabic_ocr_08b_q8.q4vlocr",
            "nuqta_08b.q4vlocr",
            "ovis_ocr3_q4.q4vlocr",
            "ovis_ocr3.q4vlocr",
        )
        for (dir in searchDirs) {
            if (!dir.isDirectory) continue
            for (name in priorityNames) {
                val candidate = File(dir, name)
                if (candidate.isFile && WaraqaNativeBridge.detectContainerFormat(candidate) == OcrContainerFormat.Q4VLOCR) {
                    return candidate
                }
            }
            val anyVlocr = dir.listFiles { f ->
                f.isFile && (f.name.endsWith(".q4vlocr", ignoreCase = true) || f.name.endsWith(".q4vo", ignoreCase = true))
            }?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
            for (candidate in anyVlocr) {
                if (WaraqaNativeBridge.detectContainerFormat(candidate) == OcrContainerFormat.Q4VLOCR) {
                    return candidate
                }
            }
        }
        return null
    }

    /**
     * Runs V8 `Q4VLOCR` (`Nuqta-0.8B` / `OvisOCR3`) on a [Bitmap], automatically applying 15-line
     * Mushaf vertical strip-tiling when [forceTile] is true or `height > 1.35 * width`.
     */
    suspend fun recognizeVlocrBitmap(
        context: Context,
        bitmap: Bitmap,
        vlocrModelFile: File? = findInstalledVlocrModel(context),
        forceTile: Boolean = false,
        maxTokens: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_TOKENS,
        maxStrips: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_STRIPS,
    ): WaraqaPageResult = withContext(Dispatchers.Default) {
        if (!WaraqaNativeBridge.isNativeAvailable) {
            return@withContext WaraqaPageResult(
                text = "",
                available = false,
                error = WaraqaNativeBridge.loadError.ifBlank { WaraqaNativeBridge.UNSUPPORTED_ISA_MESSAGE },
            )
        }
        if (vlocrModelFile == null || !vlocrModelFile.isFile) {
            return@withContext WaraqaPageResult(
                text = "",
                available = false,
                error = "Q4VLOCR model not installed",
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
        session.recognizeAutoFormatRgba(
            modelPath = vlocrModelFile.absolutePath,
            rgbaBytes = rgba,
            width = bitmap.width,
            height = bitmap.height,
            maxTokens = maxTokens,
            maxStrips = maxStrips,
            forceTile = forceTile,
        )
    }

    /**
     * Recognizes a full page or document photo via `libharmony_ocr_engine.so` (Hybrid Hexagon
     * HMX ~55 ms when NPU is idle, automatic ARM64 I8MM/SDOT CPU fallback whenever Qwen4 holds
     * the NPU — zero Qwen4 unload).
     */
    suspend fun recognizeBitmap(
        context: Context,
        bitmap: Bitmap,
        autoOrient: Boolean = true,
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
        )
    }

    /**
     * Recognizes a single cropped text line (Hybrid Hexagon HMX when NPU idle, else ARM64 CPU).
     */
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

    /**
     * Runs offline Waraqa OCR across up to [maxPages] (`default = 30`) pages of a PDF using
     * Android's built-in [PdfRenderer] (~200 DPI capped at `2048 px`, recycling every page
     * `Bitmap` immediately in `finally {}` to keep heap bounded).
     */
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
                        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bmp).drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            Triple(bitmapToRgbaBytes(bmp), targetW, targetH)
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
            }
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
        session.exportSearchablePdf(
            modelPath = modelFile.absolutePath,
            imageBytes = imageBytes,
            outputPdfFile = outputPdfFile,
            dspLibDir = dspDir,
        )
    }

    suspend fun exportBitmapToSearchablePdf(
        context: Context,
        bitmap: Bitmap,
        outputPdfFile: File,
        jpegQuality: Int = 90,
    ): WaraqaPdfExportResult = withContext(Dispatchers.IO) {
        val baos = ByteArrayOutputStream()
        val encoded = runCatching {
            bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(70, 100), baos)
        }.getOrDefault(false)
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

    fun close() {
        session.close()
    }

    private fun bitmapToRgbaBytes(bitmap: Bitmap): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixelCountLong = w.toLong() * h.toLong()
        require(w > 0 && h > 0 && pixelCountLong <= WaraqaOcrSessionManager.MAX_OCR_IMAGE_PIXELS) {
            "Bitmap dimensions out of safe OCR bounds (${w}x$h)"
        }
        val pixels = IntArray(pixelCountLong.toInt())
        if (bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        } else {
            val copy = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { fallback ->
                    Canvas(fallback).drawBitmap(bitmap, 0f, 0f, null)
                }
            try {
                copy.getPixels(pixels, 0, w, 0, 0, w, h)
            } finally {
                copy.recycle()
            }
        }
        return WaraqaOcrSessionManager.argbPixelsToRgbaBytes(pixels, w, h, compositeAlphaOnWhite = true)
    }
}
