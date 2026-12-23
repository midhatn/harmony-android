// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ocr

import android.os.Build
import android.system.Os
import androidx.compose.runtime.Immutable
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

@Immutable
data class WaraqaLineBox(
    val x0: Float,
    val y0: Float,
    val x1: Float,
    val y1: Float,
) {
    val width: Float get() = (x1 - x0).coerceAtLeast(0f)
    val height: Float get() = (y1 - y0).coerceAtLeast(0f)
}

@Immutable
data class WaraqaLineResult(
    val text: String,
    val confidence: Float,
    val box: WaraqaLineBox? = null,
)

@Immutable
data class WaraqaPageResult(
    val text: String,
    val lines: List<WaraqaLineResult> = emptyList(),
    val elapsedMs: Double = 0.0,
    val backend: String = "",
    val rotationDegrees: Int = 0,
    val available: Boolean = true,
    val error: String = "",
) {
    val isSuccess: Boolean
        get() = available && error.isBlank()

    val meanConfidence: Float
        get() = if (lines.isEmpty()) 0f else lines.map { it.confidence }.average().toFloat()
}

@Immutable
data class WaraqaDocumentPage(
    val pageNumber: Int,
    val text: String,
    val lineCount: Int,
    val elapsedMs: Double,
    val backend: String = "",
    val fromOcr: Boolean = true,
)

@Immutable
data class WaraqaDocumentResult(
    val pages: List<WaraqaDocumentPage>,
    val markdown: String,
    val totalPdfPages: Int,
    val processedPages: Int,
    val truncatedByPageCap: Boolean,
    val totalElapsedMs: Double,
    val backend: String = "",
    val available: Boolean = true,
    val error: String = "",
) {
    val isSuccess: Boolean
        get() = available && error.isBlank()
}

@Immutable
data class WaraqaPageProgress(
    val completedPages: Int,
    val totalPages: Int,
    val lastPageElapsedMs: Double = 0.0,
)

/**
 * Abstraction over [WaraqaNativeBridge] so pure JVM unit tests can exercise the complete
 * OCR session lifecycle, JSON parsing, scanned-PDF fallback, and error recovery without
 * loading Android's ARM64 `libharmony_ocr_engine.so`.
 */
interface WaraqaOcrBackend {
    val isAvailable: Boolean
    val unavailableReason: String

    fun init(q4ocrPath: String, numThreads: Int): Long

    /**
     * Hybrid Hexagon HMX + ARM64 CPU initializer matching `nativeInitEx(q4ocrPath, numThreads, dspLibDir)`.
     * Passing a non-blank `dspLibDir` enables `Q4_OCR_DSP_AUTO` (~55 ms Hexagon HMX when cDSP is free,
     * failing closed to ARM64 I8MM/SDOT CPU on `-14` preemption or missing skel). Passing `null`/blank
     * forces pure ARM64 CPU (`Q4_OCR_DSP_OFF`).
     */
    fun initEx(q4ocrPath: String, numThreads: Int, dspLibDir: String?): Long =
        init(q4ocrPath, numThreads)
    fun recognizePageRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        autoOrient: Boolean,
    ): String

    fun recognizeLineRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
    ): String

    /**
     * Additive `GAP-A09` (`nuqta-ocr#6`) toggle normalizing Quranic / classical Uthmani orthography
     * (dagger Alef, Wasla, small high marks) into standard modern Arabic Imla'i script on-device.
     */
    fun setUthmaniNormalize(handle: Long, enable: Boolean): Boolean = false

    /**
     * Additive `waraqa#26` searchable stacked-diacritic Arabic PDF export (`9th` export in
     * `libharmony_ocr_engine.so`): returns `0` on success, negative error code on failure.
     */
    fun exportSearchablePdf(
        handle: Long,
        imageBytes: ByteArray,
        outputPdfPath: String,
    ): Int = WaraqaNativeBridge.RC_UNSUPPORTED_SYMBOL

    fun destroy(handle: Long)
}

/**
 * Frozen JNI contract matching bare-metal `libharmony_ocr_engine.so`
 * (`src_ocr/harmony_ocr_jni.c`) 1:1 (preserving all 4 frozen CPU methods + opt-in
 * Hybrid Hexagon HMX `nativeInitEx`).
 *
 * Accelerates Arabic OCR on Hexagon HMX (~55 ms) when the NPU is idle and fails closed
 * seamlessly to ARM64 CPU (`I8MM` / `SDOT` / NEON, `< 40 MB` RAM) whenever Qwen4 holds
 * the Hexagon NPU or cDSP is preempted.
 */
object WaraqaNativeBridge {

    const val NATIVE_LIB_NAME = "harmony_ocr_engine"
    const val RC_OK: Int = 0
    const val RC_NOT_LOADED: Int = -1001
    const val RC_UNSUPPORTED_SYMBOL: Int = -1002
    const val RC_EXCEPTION: Int = -1003
    const val RC_INVALID_ARGS: Int = -1004
    const val UNSUPPORTED_ISA_MESSAGE: String =
        "Offline Waraqa OCR requires an ARM64 CPU with dotprod/i8mm support on this device"

    private val hostSimdSupported: Boolean by lazy {
        hasRequiredSimdExtensions(readProcCpuInfo(), detectHostPrimaryAbi())
    }

    @Volatile
    private var loadAttempted: Boolean = false

    @Volatile
    private var loadedOk: Boolean = false

    @Volatile
    private var loadErrorMsg: String = ""

    private fun isArm64Abi(abi: String): Boolean = when (abi.trim().lowercase(Locale.US)) {
        "arm64-v8a", "aarch64", "arm64" -> true
        else -> false
    }

    internal fun resolveEffectiveHostAbi(
        buildPrimaryAbi: String?,
        unameMachine: String?,
        jvmOsArch: String?,
    ): String {
        val build = buildPrimaryAbi?.trim().orEmpty()
        val uname = unameMachine?.trim().orEmpty()
        if (build.isNotEmpty() && !isArm64Abi(build)) return build
        if (uname.isNotEmpty() && !isArm64Abi(uname)) return uname
        if (build.isNotEmpty()) return build
        if (uname.isNotEmpty()) return uname
        return jvmOsArch?.trim().orEmpty()
    }

    /**
     * Pure JVM-testable ARM64 CPU ISA gate for `libharmony_ocr_engine.so`, which requires both
     * ARMv8.2-A DotProd (`asimddp` / `SDOT`) and ARMv8.6-A Int8 Matrix Multiply (`i8mm`).
     *
     * Fails closed (`false`) on non-ARM64 ABIs, x86/Berberis translated environments lacking ARM
     * `Features` lines, empty/unreadable `/proc/cpuinfo`, or any CPU core missing `asimddp` or
     * `i8mm` — preventing in-process `SIGILL` crashes.
     */
    fun hasRequiredSimdExtensions(cpuInfoText: String, abi: String): Boolean {
        if (!isArm64Abi(abi)) return false
        if (cpuInfoText.isBlank()) return false
        var foundFeaturesLine = false
        for (rawLine in cpuInfoText.lineSequence()) {
            val colonIdx = rawLine.indexOf(':')
            if (colonIdx <= 0) continue
            val key = rawLine.substring(0, colonIdx).trim()
            if (!key.equals("Features", ignoreCase = true)) continue
            foundFeaturesLine = true
            val tokens = rawLine.substring(colonIdx + 1)
                .trim()
                .split(Regex("\\s+"))
                .mapTo(HashSet()) { it.lowercase(Locale.US) }
            if ("asimddp" !in tokens || "i8mm" !in tokens) {
                return false
            }
        }
        return foundFeaturesLine
    }

    private fun readProcCpuInfo(): String = runCatching {
        File("/proc/cpuinfo").takeIf { it.isFile && it.canRead() }?.readText(Charsets.UTF_8).orEmpty()
    }.getOrDefault("")

    internal fun detectHostPrimaryAbi(): String {
        val buildPrimary = runCatching { Build.SUPPORTED_ABIS?.firstOrNull() }.getOrNull()
        val unameMachine = runCatching { Os.uname()?.machine }.getOrNull()
        val jvmOsArch = runCatching { System.getProperty("os.arch") }.getOrNull()
        return resolveEffectiveHostAbi(buildPrimary, unameMachine, jvmOsArch)
    }

    fun isHostCpuSimdSupported(): Boolean = hostSimdSupported

    val isNativeAvailable: Boolean
        get() {
            ensureLoaded()
            return loadedOk
        }

    val loadError: String
        get() {
            ensureLoaded()
            return loadErrorMsg
        }

    @Synchronized
    private fun ensureLoaded() {
        if (loadAttempted) return
        if (!isHostCpuSimdSupported()) {
            loadedOk = false
            loadErrorMsg = UNSUPPORTED_ISA_MESSAGE
            loadAttempted = true
            return
        }
        try {
            System.loadLibrary(NATIVE_LIB_NAME)
            loadedOk = true
            loadErrorMsg = ""
        } catch (t: Throwable) {
            loadedOk = false
            loadErrorMsg = t.message ?: t.javaClass.simpleName
        } finally {
            loadAttempted = true
        }
    }

    @JvmStatic
    external fun nativeInit(q4ocrPath: String, numThreads: Int): Long

    @JvmStatic
    external fun nativeInitEx(q4ocrPath: String, numThreads: Int, dspLibDir: String?): Long

    @JvmStatic
    external fun nativeRecognizePageRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        autoOrient: Boolean,
    ): String

    @JvmStatic
    external fun nativeRecognizeLineRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
    ): String

    /**
     * Additive `GAP-A09` (`nuqta-ocr#6`) JNI export matching `src_ocr/harmony_ocr_jni.c`:
     * toggles Uthmani -> modern Imla'i normalization on an initialized OCR handle (`-> void`).
     */
    @JvmStatic
    external fun nativeSetUthmaniNormalize(handle: Long, enable: Boolean)

    /**
     * Additive `waraqa#26` (`AND-05`) 9th JNI export matching `src_ocr/harmony_ocr_jni.c`:
     * runs offline Arabic OCR and writes a PDF 1.4 file containing the page image + invisible
     * searchable UTF-16BE `/ToUnicode` stacked-diacritic Arabic text layer. Returns `0` on success.
     */
    @JvmStatic
    external fun nativeExportSearchablePdf(
        handle: Long,
        imageBytes: ByteArray,
        outputPdfPath: String,
    ): Int

    @JvmStatic
    external fun nativeDestroy(handle: Long)

    /**
     * `UnsatisfiedLinkError`-safe wrapper for [nativeExportSearchablePdf] (`waraqa#26`) so builds
     * running prior to final `.so` staging fail closed with [RC_UNSUPPORTED_SYMBOL] and zero crashes.
     */
    fun safeExportSearchablePdf(
        handle: Long,
        imageBytes: ByteArray,
        outputPdfPath: String,
    ): Int {
        if (!isNativeAvailable) return RC_NOT_LOADED
        if (handle == 0L || imageBytes.isEmpty() || outputPdfPath.isBlank()) return RC_INVALID_ARGS
        return try {
            nativeExportSearchablePdf(handle, imageBytes, outputPdfPath)
        } catch (_: UnsatisfiedLinkError) {
            RC_UNSUPPORTED_SYMBOL
        } catch (_: Throwable) {
            RC_EXCEPTION
        }
    }

    /**
     * `UnsatisfiedLinkError`-safe wrapper for [nativeSetUthmaniNormalize] so older `.so` binaries
     * and host JVM tests degrade cleanly without crashing.
     */
    fun safeSetUthmaniNormalize(handle: Long, enable: Boolean): Boolean {
        if (!isNativeAvailable || handle == 0L) return false
        return try {
            nativeSetUthmaniNormalize(handle, enable)
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Parses the UTF-8 JSON returned by `nativeRecognizePageRgba` / `nativeRecognizeLineRgba`:
     * `{"text":"...","lines":[{"text":"...","conf":0.99,"box":[x0,y0,x1,y1]}],"elapsed_ms":123.4,"backend":"arm64_i8mm"}`
     */
    fun parseRecognitionJson(rawJson: String): WaraqaPageResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return WaraqaPageResult(
                text = "",
                available = true,
                error = "Empty OCR response",
            )
        }
        return try {
            val root = JSONObject(trimmed)
            val errMsg = root.optString("error", "").trim()
            if (errMsg.isNotEmpty()) {
                return WaraqaPageResult(
                    text = "",
                    elapsedMs = sanitizeNonNegativeDouble(root.optDouble("elapsed_ms", 0.0)),
                    backend = root.optString("backend", "").trim(),
                    available = true,
                    error = errMsg,
                )
            }
            val linesArr: JSONArray? = root.optJSONArray("lines")
            val parsedLines = ArrayList<WaraqaLineResult>(linesArr?.length() ?: 0)
            if (linesArr != null) {
                for (i in 0 until linesArr.length()) {
                    val item = linesArr.optJSONObject(i) ?: continue
                    val lineText = item.optString("text", "")
                    val conf = sanitizeConfidence(item.optDouble("conf", item.optDouble("confidence", 0.0)))
                    val boxArr = item.optJSONArray("box")
                    val box = if (boxArr != null && boxArr.length() >= 4) {
                        WaraqaLineBox(
                            x0 = sanitizeFiniteFloat(boxArr.optDouble(0, 0.0)),
                            y0 = sanitizeFiniteFloat(boxArr.optDouble(1, 0.0)),
                            x1 = sanitizeFiniteFloat(boxArr.optDouble(2, 0.0)),
                            y1 = sanitizeFiniteFloat(boxArr.optDouble(3, 0.0)),
                        )
                    } else {
                        null
                    }
                    parsedLines += WaraqaLineResult(
                        text = lineText,
                        confidence = conf,
                        box = box,
                    )
                }
            }
            val rawText = if (root.has("text") && !root.isNull("text")) {
                root.optString("text", "")
            } else {
                parsedLines.map { it.text }.filter { it.isNotBlank() }.joinToString("\n")
            }
            val elapsed = sanitizeNonNegativeDouble(root.optDouble("elapsed_ms", 0.0))
            val backend = root.optString("backend", "").trim()
            val rotation = root.optInt("rotation", 0)
            WaraqaPageResult(
                text = rawText.trim(),
                lines = parsedLines,
                elapsedMs = elapsed,
                backend = backend,
                rotationDegrees = rotation,
                available = true,
                error = "",
            )
        } catch (t: Throwable) {
            WaraqaPageResult(
                text = "",
                available = true,
                error = "Invalid OCR JSON: ${t.message ?: t.javaClass.simpleName}",
            )
        }
    }

    private fun sanitizeNonNegativeDouble(value: Double): Double =
        if (value.isNaN() || value.isInfinite() || value < 0.0) 0.0 else value

    private fun sanitizeFiniteFloat(value: Double): Float =
        if (value.isNaN() || value.isInfinite()) 0f else value.toFloat()

    private fun sanitizeConfidence(value: Double): Float =
        if (value.isNaN() || value.isInfinite()) 0f else value.toFloat().coerceIn(0f, 1f)
}

/**
 * Production [WaraqaOcrBackend] backed by `libharmony_ocr_engine.so` via [WaraqaNativeBridge].
 */
object NativeWaraqaOcrBackend : WaraqaOcrBackend {
    override val isAvailable: Boolean
        get() = WaraqaNativeBridge.isNativeAvailable

    override val unavailableReason: String
        get() = WaraqaNativeBridge.loadError.ifBlank { "libharmony_ocr_engine.so not bundled" }

    override fun init(q4ocrPath: String, numThreads: Int): Long {
        if (!isAvailable) return 0L
        return WaraqaNativeBridge.nativeInit(q4ocrPath, numThreads)
    }

    override fun initEx(q4ocrPath: String, numThreads: Int, dspLibDir: String?): Long {
        if (!isAvailable) return 0L
        if (dspLibDir.isNullOrBlank()) {
            return WaraqaNativeBridge.nativeInit(q4ocrPath, numThreads)
        }
        return try {
            WaraqaNativeBridge.nativeInitEx(q4ocrPath, numThreads, dspLibDir)
        } catch (_: UnsatisfiedLinkError) {
            WaraqaNativeBridge.nativeInit(q4ocrPath, numThreads)
        }
    }

    override fun recognizePageRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        autoOrient: Boolean,
    ): String {
        if (!isAvailable || handle == 0L) return ""
        return WaraqaNativeBridge.nativeRecognizePageRgba(handle, rgbaBytes, width, height, autoOrient)
    }

    override fun recognizeLineRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
    ): String {
        if (!isAvailable || handle == 0L) return ""
        return WaraqaNativeBridge.nativeRecognizeLineRgba(handle, rgbaBytes, width, height)
    }

    override fun setUthmaniNormalize(handle: Long, enable: Boolean): Boolean =
        WaraqaNativeBridge.safeSetUthmaniNormalize(handle, enable)

    override fun exportSearchablePdf(
        handle: Long,
        imageBytes: ByteArray,
        outputPdfPath: String,
    ): Int = WaraqaNativeBridge.safeExportSearchablePdf(handle, imageBytes, outputPdfPath)

    override fun destroy(handle: Long) {
        if (!isAvailable || handle == 0L) return
        WaraqaNativeBridge.nativeDestroy(handle)
    }
}
