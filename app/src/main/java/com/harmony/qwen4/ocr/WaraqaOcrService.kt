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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Reusable exact-size RGBA `ByteArray` page scratch for sequential multi-page OCR (`recognizePdf`):
 * avoids allocating and GC'ing a fresh `12–16 MiB` RGBA buffer on every page of a scanned PDF
 * (cutting a 30-page PDF from ~480 MiB of RGBA byte churn down to a single 16 MiB allocation).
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
 * Fail-closed verified-pack stamp persisted for V8 `Q4VLOCR` (`Nuqta-0.8B` `.q4vo`/`.q4vlocr`)
 * packs, matching Cohere's `.q4aud_verify_cache` design (`canonicalPath + fileLength +
 * lastModifiedMs + sha256`).
 */
data class VlocrPackStamp(
    val canonicalPath: String,
    val fileLength: Long,
    val lastModifiedMs: Long,
    val sha256: String,
)

/**
 * Result of verifying a `Q4VLOCR` pack through [VlocrPackVerifyCache].
 */
data class VlocrPackVerificationResult(
    val ok: Boolean,
    val sha256: String = "",
    val fromStampCache: Boolean = false,
    val error: String = "",
)

/**
 * Fail-closed verified-pack stamp cache for `Nuqta-0.8B` (`952.8 MiB` `.q4vo`/`.q4vlocr`) packs
 * (`[P0-4]`):
 * - First-ever scan computes full streaming SHA-256 (`64 KiB` buffer, TOCTOU post-stat verified),
 *   enforces any pinned digest (e.g. `ModelCatalog.V8_NUQTA_OCR_SHA256`), and writes an atomic
 *   owner-only sidecar stamp (`<name>.q4vo_verify_cache`).
 * - Subsequent scans validate `(canonicalPath, fileLength, lastModifiedMs, sha256)` against the
 *   in-memory/on-disk stamp in `< 1 ms`, skipping redundant `6,508 ms` SHA-256 re-hashing.
 * - Any file size change, `lastModified` change, canonical path mismatch, corrupt stamp, or
 *   pinned SHA-256 mismatch fails closed and re-verifies full SHA-256.
 */
class VlocrPackVerifyCache(
    private val stampDirOverride: File? = null,
) {
    private val cacheLock = Any()
    private val memoryCache = HashMap<String, VlocrPackStamp>()
    private val sha256ComputeCount = AtomicInteger(0)

    fun totalSha256Computations(): Int = sha256ComputeCount.get()

    fun stampFileFor(modelFile: File): File {
        val dir = stampDirOverride ?: modelFile.parentFile ?: File(".")
        return File(dir, ".${modelFile.name}$STAMP_FILE_SUFFIX")
    }

    fun resolveExpectedSha256(
        modelFile: File,
        expectedSha256Override: String = "",
    ): String {
        val explicit = expectedSha256Override.trim().lowercase(Locale.ROOT)
        if (explicit.isNotEmpty()) return explicit
        if (modelFile.name.equals(com.harmony.qwen4.models.ModelCatalog.V8_NUQTA_OCR_FILENAME, ignoreCase = true)) {
            return com.harmony.qwen4.models.ModelCatalog.V8_NUQTA_OCR_SHA256.lowercase(Locale.ROOT)
        }
        return ""
    }

    fun invalidate(modelFile: File? = null) {
        synchronized(cacheLock) {
            if (modelFile == null) {
                memoryCache.clear()
            } else {
                val canonical = runCatching { modelFile.canonicalPath }.getOrDefault(modelFile.absolutePath)
                memoryCache.remove(canonical)
                runCatching { stampFileFor(modelFile).delete() }
            }
        }
    }

    fun verifyPackFailClosed(
        modelFile: File,
        expectedSha256Override: String = "",
        forceReverify: Boolean = false,
    ): VlocrPackVerificationResult {
        if (!modelFile.isFile || modelFile.length() < 4L) {
            return VlocrPackVerificationResult(
                ok = false,
                error = "Q4VLOCR model file missing or truncated (${modelFile.name})",
            )
        }
        if (WaraqaNativeBridge.detectContainerFormat(modelFile) != OcrContainerFormat.Q4VLOCR) {
            return VlocrPackVerificationResult(
                ok = false,
                error = "Unsupported Q4VLOCR container magic for ${modelFile.name}",
            )
        }
        val canonicalPath = runCatching { modelFile.canonicalPath }.getOrDefault(modelFile.absolutePath)
        val sizeBefore = modelFile.length()
        val mtimeBefore = modelFile.lastModified()
        if (sizeBefore <= 0L) {
            return VlocrPackVerificationResult(
                ok = false,
                error = "Q4VLOCR model file has invalid length ($sizeBefore)",
            )
        }
        val expectedSha = resolveExpectedSha256(modelFile, expectedSha256Override)

        if (!forceReverify) {
            val cachedStamp = synchronized(cacheLock) { memoryCache[canonicalPath] }
                ?: readStampFromDisk(stampFileFor(modelFile))
            if (cachedStamp != null &&
                isValidStampMatch(
                    stamp = cachedStamp,
                    canonicalPath = canonicalPath,
                    fileLength = sizeBefore,
                    lastModifiedMs = mtimeBefore,
                    expectedSha256 = expectedSha,
                )
            ) {
                synchronized(cacheLock) { memoryCache[canonicalPath] = cachedStamp }
                return VlocrPackVerificationResult(
                    ok = true,
                    sha256 = cachedStamp.sha256,
                    fromStampCache = true,
                )
            }
        }

        val computed = try {
            computeFileSha256(modelFile)
        } catch (t: Throwable) {
            return VlocrPackVerificationResult(
                ok = false,
                error = "Q4VLOCR SHA-256 verification read failed: ${t.message ?: t.javaClass.simpleName}",
            )
        }
        sha256ComputeCount.incrementAndGet()

        // Fail-closed TOCTOU re-stat: reject if file changed while streaming SHA-256.
        if (!modelFile.isFile || modelFile.length() != sizeBefore || modelFile.lastModified() != mtimeBefore) {
            invalidate(modelFile)
            return VlocrPackVerificationResult(
                ok = false,
                error = "Q4VLOCR model file mutated during SHA-256 verification",
            )
        }

        if (expectedSha.isNotEmpty() && !computed.equals(expectedSha, ignoreCase = true)) {
            invalidate(modelFile)
            return VlocrPackVerificationResult(
                ok = false,
                sha256 = computed,
                error = "Q4VLOCR SHA-256 mismatch for ${modelFile.name} (expected ${expectedSha.take(12)}…, got ${computed.take(12)}…)",
            )
        }

        val freshStamp = VlocrPackStamp(
            canonicalPath = canonicalPath,
            fileLength = sizeBefore,
            lastModifiedMs = mtimeBefore,
            sha256 = computed,
        )
        writeStampAtomically(stampFileFor(modelFile), freshStamp)
        synchronized(cacheLock) { memoryCache[canonicalPath] = freshStamp }
        return VlocrPackVerificationResult(
            ok = true,
            sha256 = computed,
            fromStampCache = false,
        )
    }

    private fun isValidStampMatch(
        stamp: VlocrPackStamp,
        canonicalPath: String,
        fileLength: Long,
        lastModifiedMs: Long,
        expectedSha256: String,
    ): Boolean {
        if (stamp.canonicalPath != canonicalPath) return false
        if (stamp.fileLength != fileLength || fileLength <= 0L) return false
        if (stamp.lastModifiedMs != lastModifiedMs || lastModifiedMs <= 0L) return false
        if (!isValidSha256Hex(stamp.sha256)) return false
        if (expectedSha256.isNotEmpty() && !stamp.sha256.equals(expectedSha256, ignoreCase = true)) {
            return false
        }
        return true
    }

    private fun readStampFromDisk(stampFile: File): VlocrPackStamp? {
        if (!stampFile.isFile || stampFile.length() !in 16L..MAX_STAMP_FILE_BYTES) return null
        return runCatching {
            var version = -1
            var path = ""
            var size = -1L
            var mtime = -1L
            var sha = ""
            stampFile.readLines(Charsets.UTF_8).forEach { line ->
                val eq = line.indexOf('=')
                if (eq > 0) {
                    val k = line.substring(0, eq).trim()
                    val v = line.substring(eq + 1).trim()
                    when (k) {
                        "v" -> version = v.toIntOrNull() ?: -1
                        "path" -> path = v
                        "size" -> size = v.toLongOrNull() ?: -1L
                        "mtime" -> mtime = v.toLongOrNull() ?: -1L
                        "sha256" -> sha = v.lowercase(Locale.ROOT)
                    }
                }
            }
            if (version != STAMP_FORMAT_VERSION || path.isEmpty() || size <= 0L || mtime <= 0L || !isValidSha256Hex(sha)) {
                null
            } else {
                VlocrPackStamp(
                    canonicalPath = path,
                    fileLength = size,
                    lastModifiedMs = mtime,
                    sha256 = sha,
                )
            }
        }.getOrNull()
    }

    private fun writeStampAtomically(stampFile: File, stamp: VlocrPackStamp) {
        val parent = stampFile.parentFile ?: return
        if (!parent.isDirectory && !parent.mkdirs()) return
        val tmp = File(parent, "${stampFile.name}.tmp.${System.nanoTime()}")
        val payload = buildString {
            append("v=").append(STAMP_FORMAT_VERSION).append('\n')
            append("path=").append(stamp.canonicalPath).append('\n')
            append("size=").append(stamp.fileLength).append('\n')
            append("mtime=").append(stamp.lastModifiedMs).append('\n')
            append("sha256=").append(stamp.sha256).append('\n')
        }.toByteArray(Charsets.UTF_8)
        runCatching {
            FileOutputStream(tmp).use { fos ->
                fos.write(payload)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            runCatching {
                tmp.setReadable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(false, false)
                tmp.setWritable(true, true)
            }
            try {
                Files.move(
                    tmp.toPath(),
                    stampFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                Files.move(
                    tmp.toPath(),
                    stampFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }.onFailure {
            runCatching { tmp.delete() }
        }
    }

    companion object {
        const val STAMP_FILE_SUFFIX: String = ".q4vo_verify_cache"
        const val STAMP_FORMAT_VERSION: Int = 1
        private const val MAX_STAMP_FILE_BYTES: Long = 8_192L

        fun isValidSha256Hex(raw: String): Boolean {
            if (raw.length != 64) return false
            for (ch in raw) {
                val ok = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
                if (!ok) return false
            }
            return true
        }

        fun computeFileSha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            FileInputStream(file).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
        }
    }
}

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
    private val vlocrIdleTtlMs: Long = DEFAULT_VLOCR_IDLE_TTL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    val vlocrVerifyCache: VlocrPackVerifyCache = VlocrPackVerifyCache(),
    private val idleTimerScheduler: ((delayMs: Long, action: () -> Unit) -> () -> Unit)? = null,
    private val npuLease: com.harmony.qwen4.engine.NdGuardNpuLease = com.harmony.qwen4.engine.NdGuardNpuLease.shared,
) {
    private val lock = Any()
    private var nativeHandle: Long = 0L
    private var loadedModelPath: String = ""
    private var loadedDspLibDir: String? = null
    private var ocrHmxLeaseToken: com.harmony.qwen4.engine.NpuLeaseToken? = null

    // [P0-4] Warm V8 Q4VLOCR (Nuqta-0.8B) handle with idle-TTL auto-release timer
    private var vlocrHandle: Long = 0L
    private var vlocrLoadedCanonicalPath: String = ""
    private var vlocrLoadedSize: Long = -1L
    private var vlocrLoadedMtime: Long = -1L
    private var vlocrLastUsedAtMs: Long = 0L
    private var vlocrTimerGeneration: Long = 0L
    private var cancelVlocrIdleTimer: (() -> Unit)? = null

    @Volatile
    private var uthmaniNormalizeEnabled: Boolean = false

    val isInitialized: Boolean
        get() = synchronized(lock) { nativeHandle != 0L }

    val isVlocrInitialized: Boolean
        get() = synchronized(lock) { vlocrHandle != 0L }

    fun isVlocrWarmFor(modelPath: String): Boolean {
        val file = File(modelPath)
        val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
        return synchronized(lock) {
            vlocrHandle != 0L &&
                vlocrLoadedCanonicalPath == canonical &&
                vlocrLoadedSize == file.length() &&
                vlocrLoadedMtime == file.lastModified()
        }
    }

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
            // Acquire single-owner NDGuard NpuTenant.OCR_HMX lease strictly BEFORE initEx so
            // VOICE_NPU cannot co-reside, :engine LLM_ENGINE/IMAGE_DIT revokes OCR HMX cleanly,
            // and HtpLifecycleGuardService sees active NPU ownership on swipe-away/THERMAL_CRITICAL (#223 item 2).
            val acq = npuLease.tryAcquire(
                tenant = com.harmony.qwen4.engine.NpuTenant.OCR_HMX,
                allowSameTenantReacquire = true,
                onRevoke = { releaseHmxIfActive() },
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

    @Suppress("DEPRECATION")
    fun onTrimMemory(level: Int) {
        // Heavy Q4VLOCR (Nuqta-0.8B ~1.01 GiB) releases immediately on ANY memory-pressure signal
        // (`>= TRIM_MEMORY_RUNNING_MODERATE`) or UI hidden; lightweight <40 MB legacy handle stays
        // warm until `>= TRIM_MEMORY_UI_HIDDEN`.
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE) {
            releaseVlocr()
        }
        if (level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            close()
        }
    }

    /**
     * Recognizes a page via V8 `Q4VLOCR` (`Nuqta-Arabic-OCR-0.8B` / `OvisOCR3`) when the file
     * header starts with `Q4VO`, automatically enabling 15-line Mushaf vertical strip-tiling
     * (`height > 1.35 * width` or [forceTile] = `true`) and falling back cleanly to legacy
     * `.q4ocr` when a legacy container is passed.
     *
     * `[P0-4]`:
     * - Verifies the pack fail-closed through [vlocrVerifyCache] (first-ever scan hashes full
     *   SHA-256 and writes an atomic `.q4vo_verify_cache` stamp; subsequent scans skip re-hashing).
     * - Keeps a warm `Q4VLOCR` handle across scans with a clean [vlocrIdleTtlMs] (`30 s`) idle-TTL
     *   auto-release timer, released immediately on [release], [close], [onTrimMemory], or image handoff.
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
        expectedSha256: String = "",
        scriptPolicy: OcrScriptPolicy = OcrScriptPolicy.AS_WRITTEN,
        isVerifiedSacredQuran: Boolean = false,
    ): WaraqaPageResult {
        if (!isValidRgbaBuffer(width, height, rgbaBytes.size)) {
            return WaraqaPageResult(
                text = "",
                available = backend.isAvailable,
                error = "Invalid RGBA image buffer (${width}x$height, bytes=${rgbaBytes.size})",
            )
        }
        val modelFile = File(modelPath)
        val format = WaraqaNativeBridge.detectContainerFormat(modelFile)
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

        // Fail-closed verified-pack stamp cache check (canonicalPath + length + lastModified + SHA-256)
        val verification = vlocrVerifyCache.verifyPackFailClosed(
            modelFile = modelFile,
            expectedSha256Override = expectedSha256,
        )
        if (!verification.ok) {
            releaseVlocr()
            return WaraqaPageResult(
                text = "",
                available = true,
                error = verification.error.ifBlank { "Q4VLOCR pack verification failed for $modelPath" },
            )
        }

        val canonicalPath = runCatching { modelFile.canonicalPath }.getOrDefault(modelFile.absolutePath)
        val fileSize = modelFile.length()
        val fileMtime = modelFile.lastModified()

        return synchronized(lock) {
            cancelVlocrIdleTimerLocked()
            val handle = ensureWarmVlocrHandleLocked(
                modelPath = modelPath,
                canonicalPath = canonicalPath,
                fileSize = fileSize,
                fileMtime = fileMtime,
                verifyCrc32 = verifyCrc32,
            )
            if (handle <= 0L) {
                return@synchronized WaraqaPageResult(
                    text = "",
                    available = false,
                    error = "nativeVlocrOpen returned null handle for $modelPath",
                )
            }
            val result = try {
                val useTiled = forceTile || WaraqaNativeBridge.shouldAutoTileMushaf(width, height)
                val rawJson = if (useTiled) {
                    backend.vlocrRecognizeTiledRgba(handle, rgbaBytes, width, height, maxTokens, maxStrips)
                } else {
                    backend.vlocrRecognizeRgba(handle, rgbaBytes, width, height, maxTokens)
                }
                val parsed = WaraqaNativeBridge.parseRecognitionJson(rawJson)
                val scriptAdjusted = if (parsed.isSuccess && scriptPolicy == OcrScriptPolicy.ORDINARY_BOOK_IMLAI) {
                    // Fail-closed Sacred Quran isolation: SACRED_QURAN_UTHMANI_VERBATIM & AS_WRITTEN
                    // NEVER invoke OrdinaryArabicScriptConverter.toOrdinaryScript; ORDINARY_BOOK_IMLAI
                    // converts stray Uthmani marks on ordinary printed books unless canonically
                    // verified as Sacred Quran (`isVerifiedSacredQuran == true`) (#223 item 5).
                    val converted = OrdinaryArabicScriptConverter.convertIfPermitted(
                        text = parsed.text,
                        policy = scriptPolicy,
                        isVerifiedSacredQuran = isVerifiedSacredQuran,
                    )
                    if (converted != parsed.text) parsed.copy(text = converted) else parsed
                } else {
                    parsed
                }
                if (scriptAdjusted.isSuccess) {
                    // Non-mutating degenerate-loop diagnostics (counting sequence / single-char
                    // dominance / repetition) — never alters valid Sacred Quran or ordinary text.
                    val warnings = WaraqaOcrOutputValidator.validate(scriptAdjusted.text)
                    if (warnings.isNotEmpty()) scriptAdjusted.copy(degenerateWarnings = warnings) else scriptAdjusted
                } else {
                    scriptAdjusted
                }
            } catch (t: Throwable) {
                WaraqaPageResult(
                    text = "",
                    available = true,
                    error = "Q4VLOCR recognition error: ${t.message ?: t.javaClass.simpleName}",
                )
            }
            vlocrLastUsedAtMs = clockMs()
            scheduleVlocrIdleReleaseLocked()
            result
        }
    }

    private fun ensureWarmVlocrHandleLocked(
        modelPath: String,
        canonicalPath: String,
        fileSize: Long,
        fileMtime: Long,
        verifyCrc32: Boolean,
    ): Long {
        if (vlocrHandle != 0L &&
            vlocrLoadedCanonicalPath == canonicalPath &&
            vlocrLoadedSize == fileSize &&
            vlocrLoadedMtime == fileMtime
        ) {
            return vlocrHandle
        }
        if (vlocrHandle != 0L) {
            closeVlocrLocked()
        }
        val opened = try {
            backend.vlocrOpen(modelPath, numThreads.coerceIn(1, 8), verifyCrc32)
        } catch (_: Throwable) {
            0L
        }
        if (opened <= 0L) return 0L
        vlocrHandle = opened
        vlocrLoadedCanonicalPath = canonicalPath
        vlocrLoadedSize = fileSize
        vlocrLoadedMtime = fileMtime
        vlocrLastUsedAtMs = clockMs()
        return opened
    }

    private fun cancelVlocrIdleTimerLocked() {
        vlocrTimerGeneration++
        cancelVlocrIdleTimer?.invoke()
        cancelVlocrIdleTimer = null
    }

    private fun scheduleVlocrIdleReleaseLocked() {
        cancelVlocrIdleTimerLocked()
        val ttl = vlocrIdleTtlMs
        if (vlocrHandle == 0L || ttl <= 0L) return
        val expectedGen = vlocrTimerGeneration
        val scheduler = idleTimerScheduler
        cancelVlocrIdleTimer = if (scheduler != null) {
            scheduler(ttl) { releaseVlocrIfIdleExpired(expectedGen) }
        } else {
            val future = sharedIdleTimerExecutor.schedule(
                { releaseVlocrIfIdleExpired(expectedGen) },
                ttl,
                TimeUnit.MILLISECONDS,
            )
            val cancelFn: () -> Unit = { future.cancel(false) }
            cancelFn
        }
    }

    /**
     * Releases the warm `Q4VLOCR` handle if it has remained idle for at least [vlocrIdleTtlMs].
     * Exposed for deterministic pure-JVM TTL tests and invoked automatically by the 30 s idle timer.
     */
    fun releaseVlocrIfIdleExpired(expectedGeneration: Long? = null): Boolean = synchronized(lock) {
        if (vlocrHandle == 0L) return@synchronized false
        if (expectedGeneration != null && expectedGeneration != vlocrTimerGeneration) {
            return@synchronized false
        }
        val elapsed = (clockMs() - vlocrLastUsedAtMs).coerceAtLeast(0L)
        if (vlocrIdleTtlMs > 0L && elapsed < vlocrIdleTtlMs) return@synchronized false
        closeVlocrLocked()
    }

    private fun closeVlocrLocked(): Boolean {
        cancelVlocrIdleTimerLocked()
        val handle = vlocrHandle
        vlocrHandle = 0L
        vlocrLoadedCanonicalPath = ""
        vlocrLoadedSize = -1L
        vlocrLoadedMtime = -1L
        vlocrLastUsedAtMs = 0L
        if (handle != 0L) {
            runCatching { backend.vlocrClose(handle) }
            return true
        }
        return false
    }

    fun releaseVlocr(): Boolean = synchronized(lock) {
        closeVlocrLocked()
    }

    /**
     * Releases an active Hybrid Hexagon HMX OCR session AND any warm `Q4VLOCR` (`Nuqta-0.8B`
     * `~1.01 GiB`) handle so Hexagon VTCM and host DRAM are completely free before launching
     * Qwen4 chat or `:image` batches on single-VTCM / 8 GB Snapdragon devices, while preserving
     * lightweight `< 40 MB` CPU-only legacy `.q4ocr` sessions untouched.
     */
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
        if (closeVlocrLocked()) {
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
            closeVlocrLocked()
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
        const val DEFAULT_VLOCR_IDLE_TTL_MS: Long = 30_000L
        const val PDF_TARGET_DPI: Float = 200f
        const val PDF_MAX_SIDE_PX: Int = 2048
        const val SCANNED_PDF_MIN_CHARS_PER_PAGE: Int = 30
        const val MAX_OCR_IMAGE_PIXELS: Long = 64_000_000L

        private val sharedIdleTimerExecutor: ScheduledExecutorService by lazy {
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "harmony-ocr-vlocr-ttl").apply { isDaemon = true }
            }
        }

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
         * In-place white-paper alpha compositing over a tightly packed `[R, G, B, A]` buffer
         * filled directly via `Bitmap.copyPixelsToBuffer` (`[P0-4]` / `[P2-4]`), eliminating the
         * redundant `16 MiB` intermediate `IntArray` copy on `2048×2048` OCR scans (`32 MiB -> 16 MiB`).
         */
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

    @Volatile
    private var ocrLeasePrepareHook: (suspend (reason: String) -> Any?)? = null

    @Volatile
    private var ocrLeaseCompleteHook: (suspend (leaseToken: Any?) -> Unit)? = null

    private val session = WaraqaOcrSessionManager(
        backend = NativeWaraqaOcrBackend,
        numThreads = DEFAULT_NUM_THREADS,
        isNpuIdleProvider = { npuIdleProvider() },
    )

    /**
     * Registers optional lease coordination hooks (wired to `HardwareLeaseScheduler.prepareForOcrTurn`
     * / `completeOcrTurn`) without coupling `com.harmony.qwen4.ocr` directly to the LLM service.
     */
    fun setOcrLeaseHooks(
        prepare: (suspend (reason: String) -> Any?)?,
        complete: (suspend (leaseToken: Any?) -> Unit)? = null,
    ) {
        ocrLeasePrepareHook = prepare
        ocrLeaseCompleteHook = complete
    }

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
        val leaseToken = if (!session.isVlocrWarmFor(vlocrModelFile.absolutePath)) {
            try {
                ocrLeasePrepareHook?.invoke("vlocr_nuqta_bitmap")
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        try {
            session.recognizeAutoFormatRgba(
                modelPath = vlocrModelFile.absolutePath,
                rgbaBytes = rgba,
                width = bitmap.width,
                height = bitmap.height,
                maxTokens = maxTokens,
                maxStrips = maxStrips,
                forceTile = forceTile,
                scriptPolicy = OcrScriptPolicy.AS_WRITTEN,
            )
        } finally {
            if (leaseToken != null) {
                withContext(NonCancellable) {
                    runCatching { ocrLeaseCompleteHook?.invoke(leaseToken) }
                }
            }
        }
    }

    /**
     * Runs V8 `Q4VLOCR` (`Nuqta-0.8B` / `OvisOCR3`) on a raw RGBA buffer through the shared warm
     * [session], preserving pinned SHA-256 pack verification (`VlocrPackVerifyCache`), single warm
     * `~1.01 GiB` native handle reuse, non-cancellable hardware lease cleanup, and explicit
     * [OcrScriptPolicy] enforcement (`SACRED_QURAN_UTHMANI_VERBATIM` for Mushaf scans) (#204).
     */
    suspend fun recognizeVlocrRgba(
        vlocrModelPath: String,
        rgbaBytes: ByteArray,
        width: Int,
        height: Int,
        forceTile: Boolean = false,
        maxTokens: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_TOKENS,
        maxStrips: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_STRIPS,
        expectedSha256: String = "",
        scriptPolicy: OcrScriptPolicy = OcrScriptPolicy.AS_WRITTEN,
        leaseReason: String = "vlocr_nuqta_rgba",
    ): WaraqaPageResult = withContext(Dispatchers.Default) {
        val leaseToken = if (!session.isVlocrWarmFor(vlocrModelPath)) {
            try {
                ocrLeasePrepareHook?.invoke(leaseReason)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        try {
            session.recognizeAutoFormatRgba(
                modelPath = vlocrModelPath,
                rgbaBytes = rgbaBytes,
                width = width,
                height = height,
                maxTokens = maxTokens,
                maxStrips = maxStrips,
                forceTile = forceTile,
                expectedSha256 = expectedSha256,
                scriptPolicy = scriptPolicy,
            )
        } finally {
            if (leaseToken != null) {
                withContext(NonCancellable) {
                    runCatching { ocrLeaseCompleteHook?.invoke(leaseToken) }
                }
            }
        }
    }

    /**
     * Decodes a camera/gallery image [uri] with full `ExifInterface` orientation transpose
     * (reusing [MediaEncoder.decodeAndOrientBitmapFromUri]) before running `Q4VLOCR`
     * (`Nuqta-0.8B`) so rotated portrait smartphone photos are always upright before strip-tiling.
     */
    suspend fun recognizeVlocrUri(
        context: Context,
        uri: Uri,
        vlocrModelFile: File? = findInstalledVlocrModel(context),
        forceTile: Boolean = false,
        maxDim: Int = 2048,
        maxTokens: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_TOKENS,
        maxStrips: Int = WaraqaNativeBridge.DEFAULT_VLOCR_MAX_STRIPS,
    ): WaraqaPageResult {
        val bmp = MediaEncoder.decodeAndOrientBitmapFromUri(context, uri, maxDim = maxDim)
            ?: return WaraqaPageResult(
                text = "",
                available = WaraqaNativeBridge.isNativeAvailable,
                error = "Could not decode OCR image from URI",
            )
        return try {
            recognizeVlocrBitmap(
                context = context,
                bitmap = bmp,
                vlocrModelFile = vlocrModelFile,
                forceTile = forceTile,
                maxTokens = maxTokens,
                maxStrips = maxStrips,
            )
        } finally {
            if (!bmp.isRecycled) bmp.recycle()
        }
    }

    /**
     * Decodes a camera/gallery image [uri] with full `ExifInterface` orientation transpose
     * (reusing [MediaEncoder.decodeAndOrientBitmapFromUri]) before invoking [recognizeBitmap].
     */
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
        }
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

    fun releaseVlocr(): Boolean = session.releaseVlocr()

    fun releaseForImageHandoff(): Boolean = session.releaseForImageHandoff()

    fun release() {
        session.release()
    }

    fun close() {
        session.close()
    }

    /**
     * Direct single-buffer RGBA extraction via `Bitmap.copyPixelsToBuffer` (`[P0-4]` / `[P2-4]`):
     * allocates ONE packed `[R, G, B, A]` `ByteArray` (`16 MiB` at `2048×2048`, eliminating the
     * previous `16 MiB` `IntArray` + `16 MiB` `ByteArray` double-copy) and composites transparent
     * pixels onto opaque white in-place when `hasAlpha()` is true.
     */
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
