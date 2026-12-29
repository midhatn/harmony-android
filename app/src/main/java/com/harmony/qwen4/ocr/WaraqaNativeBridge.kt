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
    val tileCount: Int = 0,
    val family: String = "",
    val isVlocr: Boolean = false,
    val degenerateWarnings: List<String> = emptyList(),
) {
    val isSuccess: Boolean
        get() = available && error.isBlank()

    val hasDegenerateOutput: Boolean
        get() = degenerateWarnings.isNotEmpty()

    val meanConfidence: Float
        get() = if (lines.isEmpty()) 0f else lines.map { it.confidence }.average().toFloat()
}

/**
 * Clean-room non-mutating degenerate VLM OCR output validator (inspired by `nuqta-ocr#4`):
 * detects runaway counting sequences (`1 2 3 ...` / `١ ٢ ٣ ...`), single-character letter
 * dominance (`> 50%` over `>= 40` letters), and verbatim repetition loops WITHOUT ever mutating
 * valid text or Sacred Quran Uthmani output (`SACRED_QURAN_UTHMANI_VERBATIM` safe).
 */
object WaraqaOcrOutputValidator {
    const val WARN_COUNTING_SEQUENCE: String = "counting_sequence"
    const val WARN_SINGLE_CHAR_DOMINANCE: String = "single_char_dominance"
    const val WARN_REPEATED_OUTPUT: String = "repeated_output"

    const val DEFAULT_MIN_COUNTING_RUN: Int = 10
    const val MIN_DOMINANCE_LETTERS: Int = 40
    const val MIN_REPEAT_CHARS: Int = 80
    private const val PUNCT_TRIM: String = ".,;:،؛!?()[]{}<>«»\"'"

    /**
     * Returns `true` when [text] contains at least [minRun] strictly consecutive incrementing
     * numeric tokens with no intervening words (supports ASCII `0-9`, Arabic-Indic `٠-٩`, and
     * Extended Arabic-Indic `۰-۹`). Numbered lists (`1. item 2. item`) return `false`.
     */
    fun hasCountingSequence(text: String, minRun: Int = DEFAULT_MIN_COUNTING_RUN): Boolean {
        if (text.isEmpty() || minRun <= 1) return false
        var run = 0
        var prev: Long? = null
        var i = 0
        val n = text.length
        while (i < n) {
            while (i < n && text[i].isWhitespace()) i++
            if (i >= n) break
            val start = i
            while (i < n && !text[i].isWhitespace()) i++
            val parsed = parseUnsignedToken(text, start, i)
            if (parsed != null) {
                run = if (prev != null && parsed == prev + 1L) run + 1 else 1
                prev = parsed
                if (run >= minRun) return true
            } else {
                // Only reset when the token actually contained non-punctuation characters
                if (hasNonTrimChar(text, start, i)) {
                    run = 0
                    prev = null
                }
            }
        }
        return false
    }

    /**
     * Returns `true` when [text] has at least [MIN_DOMINANCE_LETTERS] alphabetic characters and a
     * single letter accounts for strictly more than 50% of all letters (ignoring punctuation runs
     * like form underlines or dot leaders).
     */
    fun hasSingleCharDominance(text: String): Boolean {
        if (text.length < MIN_DOMINANCE_LETTERS) return false
        val counts = HashMap<Char, Int>()
        var totalLetters = 0
        var maxCount = 0
        for (idx in 0 until text.length) {
            val ch = text[idx]
            if (ch.isLetter()) {
                totalLetters++
                val next = (counts[ch] ?: 0) + 1
                counts[ch] = next
                if (next > maxCount) maxCount = next
            }
        }
        return totalLetters >= MIN_DOMINANCE_LETTERS && (maxCount * 2) > totalLetters
    }

    /**
     * Returns `true` when [text] contains a consecutive verbatim character or short-ngram loop
     * spanning at least [MIN_REPEAT_CHARS] characters (common autoregressive VLM degeneration).
     */
    fun hasRepetitiveLoop(text: String): Boolean {
        val n = text.length
        if (n < MIN_REPEAT_CHARS) return false
        // 1. Single non-punctuation character run >= MIN_REPEAT_CHARS (ignores dot/dash form leaders)
        var runChar = '\u0000'
        var runLen = 0
        for (i in 0 until n) {
            val c = text[i]
            if (c.isLetterOrDigit()) {
                if (c == runChar) {
                    runLen++
                    if (runLen >= MIN_REPEAT_CHARS) return true
                } else {
                    runChar = c
                    runLen = 1
                }
            } else {
                runLen = 0
                runChar = '\u0000'
            }
        }
        // 2. Short period (2..24 chars) repeating consecutively across >= MIN_REPEAT_CHARS chars
        val maxPeriod = minOf(24, n / 4)
        for (period in 2..maxPeriod) {
            var matchRun = 0
            for (i in period until n) {
                if (text[i] == text[i - period]) {
                    matchRun++
                    if (matchRun >= MIN_REPEAT_CHARS) {
                        // Ensure the repeating unit contains at least one letter or digit (skip pure "... ...")
                        val unitStart = i - period + 1
                        var hasAlnum = false
                        for (k in unitStart..i) {
                            if (text[k].isLetterOrDigit()) {
                                hasAlnum = true
                                break
                            }
                        }
                        if (hasAlnum) return true
                    }
                } else {
                    matchRun = 0
                }
            }
        }
        return false
    }

    /**
     * Non-mutating validation returning warning codes (empty when OCR output looks healthy).
     */
    fun validate(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val warnings = ArrayList<String>(3)
        if (hasRepetitiveLoop(text)) warnings += WARN_REPEATED_OUTPUT
        if (hasCountingSequence(text)) warnings += WARN_COUNTING_SEQUENCE
        if (hasSingleCharDominance(text)) warnings += WARN_SINGLE_CHAR_DOMINANCE
        return warnings
    }

    private fun hasNonTrimChar(s: String, start: Int, end: Int): Boolean {
        for (k in start until end) {
            if (s[k] !in PUNCT_TRIM) return true
        }
        return false
    }

    private fun parseUnsignedToken(s: String, start: Int, end: Int): Long? {
        var lo = start
        var hi = end
        while (lo < hi && s[lo] in PUNCT_TRIM) lo++
        while (hi > lo && s[hi - 1] in PUNCT_TRIM) hi--
        val len = hi - lo
        if (len <= 0 || len > 18) return null
        var acc = 0L
        for (k in lo until hi) {
            val ch = s[k]
            val d = when (ch) {
                in '0'..'9' -> ch.code - '0'.code
                in '\u0660'..'\u0669' -> ch.code - 0x0660
                in '\u06F0'..'\u06F9' -> ch.code - 0x06F0
                else -> return null
            }
            acc = acc * 10L + d
        }
        return acc
    }
}

/**
 * Detected on-device OCR weight container format (`Q4VO` = V8 `Q4VLOCR` such as
 * `Nuqta-Arabic-OCR-0.8B` / `OvisOCR3`, `Q4OCR` = legacy `Waraqa v1` / `Turath H=96`).
 */
enum class OcrContainerFormat(val magic: String) {
    Q4VLOCR("Q4VO"),
    LEGACY_Q4OCR("Q4OCR"),
    UNKNOWN(""),
}

/**
 * Structured capabilities parsed from `WaraqaNativeBridge.nativeVlocrCapabilities(handle)`.
 */
@Immutable
data class VlocrCapabilities(
    val engine: String = "q4vlocr",
    val version: Int = 1,
    val containerMagic: String = "Q4VO",
    val legacyMagic: String = "Q4OCR001",
    val autoDispatch: Boolean = false,
    val mushafStripTiling: Boolean = false,
    val autoTileAspectRatio: Float = WaraqaNativeBridge.MUSHAF_AUTO_TILE_ASPECT_RATIO,
    val uthmaniNfcPreserve: Boolean = false,
    val loaded: Boolean = false,
    val family: String = "",
    val arch: String = "",
    val cpuBackend: String = "",
    val error: String = "",
)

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

    // Additive V8 Q4VLOCR (Nuqta-Arabic-OCR-0.8B / OvisOCR3 / 15-line Mushaf strip-tiling) hooks
    fun vlocrOpen(q4vlocrPath: String, numThreads: Int, verifyCrc32: Boolean = false): Long = 0L

    fun vlocrRecognizeRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_TOKENS,
    ): String = """{"text":"","lines":[],"blocks":[],"elapsed_ms":0.0,"backend":"q4vlocr","error":"vlocr unavailable"}"""

    fun vlocrRecognizeTiledRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_TOKENS,
        maxStrips: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_STRIPS,
    ): String = vlocrRecognizeRgba(handle, rgbaBytes, width, height, maxTokens)

    fun vlocrClose(handle: Long) {}

    fun vlocrCapabilities(handle: Long = 0L): String =
        """{"engine":"q4vlocr","loaded":false,"mushaf_strip_tiling":false}"""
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
    const val LEGACY_OCR_JNI_EXPORT_COUNT: Int = 7
    const val ADDITIVE_VLOCR_JNI_EXPORT_COUNT: Int = 5
    const val TOTAL_OCR_JNI_EXPORT_COUNT: Int =
        LEGACY_OCR_JNI_EXPORT_COUNT + ADDITIVE_VLOCR_JNI_EXPORT_COUNT
    const val Q4VLOCR_MAGIC: String = "Q4VO"
    const val Q4OCR_LEGACY_MAGIC_PREFIX: String = "Q4OCR"
    const val MUSHAF_AUTO_TILE_ASPECT_RATIO: Float = 1.35f
    const val DEFAULT_VLOCR_MAX_TOKENS: Int = 2048
    const val DEFAULT_VLOCR_MAX_STRIPS: Int = 8
    const val MAX_VLOCR_TOKENS: Int = 32_768
    const val MAX_VLOCR_STRIPS: Int = 32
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
     * Additive V8 `Q4VLOCR` JNI export #1 (`src_ocr/harmony_ocr_jni.c`): opens a `Q4VO` container
     * (`Nuqta-Arabic-OCR-0.8B` / `OvisOCR3`) with optional per-tensor CRC32 verification.
     */
    @JvmStatic
    external fun nativeVlocrOpen(
        q4vlocrPath: String,
        numThreads: Int,
        verifyCrc32: Boolean,
    ): Long

    /**
     * Additive V8 `Q4VLOCR` JNI export #2 (`src_ocr/harmony_ocr_jni.c`): single-pass RGBA
     * vision-language OCR preserving full Uthmani Harakat, Dagger Alif, Alif Wasla, and Waqf marks.
     */
    @JvmStatic
    external fun nativeVlocrRecognizeRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int,
    ): String

    /**
     * Additive V8 `Q4VLOCR` JNI export #3 (`src_ocr/harmony_ocr_jni.c`): 15-line Mushaf vertical
     * strip-tiled RGBA recognition preserving tiny stacked diacritics & Waqf marks at full DPI.
     */
    @JvmStatic
    external fun nativeVlocrRecognizeTiledRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int,
        maxStrips: Int,
    ): String

    /**
     * Additive V8 `Q4VLOCR` JNI export #4 (`src_ocr/harmony_ocr_jni.c`): releases a `Q4VLOCR` handle.
     */
    @JvmStatic
    external fun nativeVlocrClose(handle: Long)

    /**
     * Additive V8 `Q4VLOCR` JNI export #5 (`src_ocr/harmony_ocr_jni.c`): returns UTF-8 JSON
     * describing `Q4VLOCR` engine/model capabilities (accepts `handle = 0L` for static probe).
     */
    @JvmStatic
    external fun nativeVlocrCapabilities(handle: Long): String

    /**
     * Exact integer-arithmetic parity with `src_ocr/q4_vlocr.c:q4_vlocr_should_auto_tile`:
     * returns `true` for tall 15-line Mushaf / portrait manuscript pages (`height > 1.35 * width`).
     */
    fun shouldAutoTileMushaf(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        return height.toLong() * 100L > width.toLong() * 135L
    }

    /**
     * Detects `Q4VO` (`Nuqta-Arabic-OCR-0.8B` / `OvisOCR3`) vs legacy `Q4OCR001` (`.q4ocr`)
     * container magic directly from leading file bytes, rejecting ELF executables fail-closed.
     */
    fun detectContainerFormat(headBytes: ByteArray, length: Int = headBytes.size): OcrContainerFormat {
        val len = minOf(length, headBytes.size)
        if (len < 4) return OcrContainerFormat.UNKNOWN
        if (WaraqaAssetExtractor.isElfHeader(headBytes, len)) return OcrContainerFormat.UNKNOWN
        if (headBytes[0] == 'Q'.code.toByte() &&
            headBytes[1] == '4'.code.toByte() &&
            headBytes[2] == 'V'.code.toByte() &&
            headBytes[3] == 'O'.code.toByte()
        ) {
            return OcrContainerFormat.Q4VLOCR
        }
        if (WaraqaAssetExtractor.hasQ4OcrMagic(headBytes, len)) {
            return OcrContainerFormat.LEGACY_Q4OCR
        }
        return OcrContainerFormat.UNKNOWN
    }

    fun detectContainerFormat(file: File): OcrContainerFormat {
        if (!file.isFile || file.length() < 4L) return OcrContainerFormat.UNKNOWN
        return runCatching {
            val head = ByteArray(8)
            val read = file.inputStream().use { it.read(head) }
            detectContainerFormat(head, read)
        }.getOrDefault(OcrContainerFormat.UNKNOWN)
    }

    fun safeVlocrOpen(
        q4vlocrPath: String,
        numThreads: Int = 4,
        verifyCrc32: Boolean = false,
    ): Long {
        if (!isNativeAvailable || q4vlocrPath.isBlank()) return 0L
        return try {
            nativeVlocrOpen(q4vlocrPath, numThreads.coerceIn(1, 8), verifyCrc32)
        } catch (_: UnsatisfiedLinkError) {
            0L
        } catch (_: Throwable) {
            0L
        }
    }

    fun safeVlocrRecognizeRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int = DEFAULT_VLOCR_MAX_TOKENS,
    ): String {
        if (!isNativeAvailable) {
            return """{"text":"","lines":[],"blocks":[],"elapsed_ms":0.0,"backend":"q4vlocr","error":"native ocr library unavailable"}"""
        }
        if (handle <= 0L || !WaraqaOcrSessionManager.isValidRgbaBuffer(width, height, rgbaBytes.size)) {
            return """{"text":"","lines":[],"blocks":[],"elapsed_ms":0.0,"backend":"q4vlocr","error":"invalid vlocr arguments"}"""
        }
        val clampedTokens = maxTokens.coerceIn(0, MAX_VLOCR_TOKENS)
        return try {
            nativeVlocrRecognizeRgba(handle, rgbaBytes, width, height, clampedTokens)
        } catch (_: UnsatisfiedLinkError) {
            """{"text":"","lines":[],"blocks":[],"elapsed_ms":0.0,"backend":"q4vlocr","error":"nativeVlocrRecognizeRgba unsupported"}"""
        } catch (t: Throwable) {
            JSONObject().apply {
                put("text", "")
                put("lines", JSONArray())
                put("blocks", JSONArray())
                put("elapsed_ms", 0.0)
                put("backend", "q4vlocr")
                put("error", t.message ?: t.javaClass.simpleName)
            }.toString()
        }
    }

    fun safeVlocrRecognizeTiledRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int = DEFAULT_VLOCR_MAX_TOKENS,
        maxStrips: Int = DEFAULT_VLOCR_MAX_STRIPS,
    ): String {
        if (!isNativeAvailable) {
            return """{"text":"","lines":[],"blocks":[],"elapsed_ms":0.0,"backend":"q4vlocr","error":"native ocr library unavailable"}"""
        }
        if (handle <= 0L || !WaraqaOcrSessionManager.isValidRgbaBuffer(width, height, rgbaBytes.size)) {
            return """{"text":"","lines":[],"blocks":[],"elapsed_ms":0.0,"backend":"q4vlocr","error":"invalid vlocr tiled arguments"}"""
        }
        val clampedTokens = maxTokens.coerceIn(0, MAX_VLOCR_TOKENS)
        val clampedStrips = maxStrips.coerceIn(0, MAX_VLOCR_STRIPS)
        return try {
            nativeVlocrRecognizeTiledRgba(handle, rgbaBytes, width, height, clampedTokens, clampedStrips)
        } catch (_: UnsatisfiedLinkError) {
            safeVlocrRecognizeRgba(handle, rgbaBytes, width, height, clampedTokens)
        } catch (t: Throwable) {
            JSONObject().apply {
                put("text", "")
                put("lines", JSONArray())
                put("blocks", JSONArray())
                put("elapsed_ms", 0.0)
                put("backend", "q4vlocr")
                put("error", t.message ?: t.javaClass.simpleName)
            }.toString()
        }
    }

    /**
     * Automatically selects tiled 15-line Mushaf strip recognition when [forceTile] is `true`
     * or `height > 1.35 * width`, otherwise runs single-pass `nativeVlocrRecognizeRgba`.
     */
    fun safeVlocrRecognizeAutoRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int = DEFAULT_VLOCR_MAX_TOKENS,
        maxStrips: Int = DEFAULT_VLOCR_MAX_STRIPS,
        forceTile: Boolean = false,
    ): String = if (forceTile || shouldAutoTileMushaf(width, height)) {
        safeVlocrRecognizeTiledRgba(handle, rgbaBytes, width, height, maxTokens, maxStrips)
    } else {
        safeVlocrRecognizeRgba(handle, rgbaBytes, width, height, maxTokens)
    }

    fun safeVlocrClose(handle: Long) {
        if (!isNativeAvailable || handle <= 0L) return
        try {
            nativeVlocrClose(handle)
        } catch (_: Throwable) {
            // Safe teardown
        }
    }

    fun safeVlocrCapabilities(handle: Long = 0L): String {
        if (!isNativeAvailable) {
            return """{"engine":"q4vlocr","loaded":false,"mushaf_strip_tiling":false,"error":"native ocr library unavailable"}"""
        }
        return try {
            nativeVlocrCapabilities(handle)
        } catch (_: UnsatisfiedLinkError) {
            """{"engine":"q4vlocr","loaded":false,"mushaf_strip_tiling":false,"error":"nativeVlocrCapabilities unsupported"}"""
        } catch (t: Throwable) {
            JSONObject().apply {
                put("engine", "q4vlocr")
                put("loaded", false)
                put("error", t.message ?: t.javaClass.simpleName)
            }.toString()
        }
    }

    fun parseVlocrCapabilitiesJson(rawJson: String): VlocrCapabilities {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return VlocrCapabilities(error = "Empty VLOCR capabilities JSON")
        return try {
            val obj = JSONObject(trimmed)
            val ratio = obj.optDouble("auto_tile_aspect_ratio", MUSHAF_AUTO_TILE_ASPECT_RATIO.toDouble())
            VlocrCapabilities(
                engine = obj.optString("engine", "q4vlocr"),
                version = obj.optInt("version", 1),
                containerMagic = obj.optString("container_magic", Q4VLOCR_MAGIC),
                legacyMagic = obj.optString("legacy_magic", "Q4OCR001"),
                autoDispatch = obj.optBoolean("auto_dispatch", false),
                mushafStripTiling = obj.optBoolean("mushaf_strip_tiling", false),
                autoTileAspectRatio = if (ratio.isFinite() && ratio > 0.0) ratio.toFloat() else MUSHAF_AUTO_TILE_ASPECT_RATIO,
                uthmaniNfcPreserve = obj.optBoolean("uthmani_nfc_preserve", false),
                loaded = obj.optBoolean("loaded", false),
                family = obj.optString("family", "").trim(),
                arch = obj.optString("arch", "").trim(),
                cpuBackend = obj.optString("cpu_backend", "").trim(),
                error = obj.optString("error", "").trim(),
            )
        } catch (t: Throwable) {
            VlocrCapabilities(error = "Invalid VLOCR capabilities JSON: ${t.message ?: t.javaClass.simpleName}")
        }
    }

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
            val tileCount = root.optInt("tile_count", root.optInt("n_strips", 0)).coerceAtLeast(0)
            val family = root.optString("family", "").trim()
            val isVlocr = backend.contains("vlocr", ignoreCase = true) ||
                family.isNotBlank() ||
                root.optString("container", "").equals(Q4VLOCR_MAGIC, ignoreCase = true)
            WaraqaPageResult(
                text = rawText.trim(),
                lines = parsedLines,
                elapsedMs = elapsed,
                backend = backend,
                rotationDegrees = rotation,
                available = true,
                error = "",
                tileCount = tileCount,
                family = family,
                isVlocr = isVlocr,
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

    override fun vlocrOpen(q4vlocrPath: String, numThreads: Int, verifyCrc32: Boolean): Long =
        WaraqaNativeBridge.safeVlocrOpen(q4vlocrPath, numThreads, verifyCrc32)

    override fun vlocrRecognizeRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int,
    ): String = WaraqaNativeBridge.safeVlocrRecognizeRgba(handle, rgbaBytes, width, height, maxTokens)

    override fun vlocrRecognizeTiledRgba(
        handle: Long,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        maxTokens: Int,
        maxStrips: Int,
    ): String = WaraqaNativeBridge.safeVlocrRecognizeTiledRgba(
        handle = handle,
        rgbaBytes = rgbaBytes,
        width = width,
        height = height,
        maxTokens = maxTokens,
        maxStrips = maxStrips,
    )

    override fun vlocrClose(handle: Long) = WaraqaNativeBridge.safeVlocrClose(handle)

    override fun vlocrCapabilities(handle: Long): String = WaraqaNativeBridge.safeVlocrCapabilities(handle)
}
