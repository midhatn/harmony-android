// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PersistableBundle
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.harmony.qwen4.R
import com.harmony.qwen4.service.HarmonyNotificationPrivacy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32

/**
 * WorkManager CoroutineWorker for API 31–33 (and fallback when UIDT is unavailable).
 * Uses `setForeground(ForegroundInfo(...))` on API 31–33 so multi-GB downloads are never
 * killed at WorkManager's 10-minute background quota while avoiding Android 15/16's 6h
 * `dataSync` cliff (API 34+ uses `ModelTransferJobService` UIDT as primary!).
 */
class ModelDownloadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val url = inputData.getString(KEY_URL) ?: return@withContext Result.failure()
        val mirrors = inputData.getNullableStringArray(KEY_MIRRORS)?.filterNotNull().orEmpty()
        val filename = ModelCatalog.sanitizeFilename(inputData.getString(KEY_FILENAME) ?: "")
        val expectedSize = inputData.getLong(KEY_SIZE_BYTES, 0L)
        val expectedSha = inputData.getString(KEY_SHA256) ?: ""
        val customDestRel = inputData.getString(KEY_DEST_SUBDIR).orEmpty()
        val expectedRoleWire = inputData.getString(KEY_EXPECTED_ROLE).orEmpty()

        val destDir = resolveConfinedDestDir(applicationContext, customDestRel)
        val destFile = File(destDir, filename)
        val isOfficialDownload = isOfficialDestSubdir(customDestRel)
        val byomProfileId = if (isOfficialDownload) "" else CustomModelProfile.sanitizeProfileId(customDestRel)
        val expectedRole = if (expectedRoleWire.isNotBlank()) {
            ModelRole.fromWire(expectedRoleWire, filename)
        } else {
            ModelRole.fromWire("", filename)
        }
        val notifId = notifIdFor(filename, byomProfileId)
        ensureDownloadChannel(applicationContext)

        // Promote to ForegroundInfo on API 31-33 (zero 10-min kill, zero Android 14+ FGS-type clash)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                setForeground(
                    ForegroundInfo(
                        notifId,
                        buildDownloadNotification(applicationContext, filename, 0, 0L, 1, 8, done = false),
                    ),
                )
            }
        }

        DownloadProgressBus.update(
            DownloadTransferStatus(
                filename = filename,
                state = "RUNNING",
                bytesTotal = expectedSize,
                maxStreams = if (expectedSize >= 64L * 1024L * 1024L) 8 else 1,
                backend = "workmanager",
                profileId = byomProfileId,
            ),
        )

        val wifiLock = acquireDownloadWifiLock(applicationContext)
        val result = try {
            ResumableHttpDownloader.download(
                url = url,
                destFile = destFile,
                expectedSizeBytes = expectedSize,
                expectedSha256 = expectedSha,
                mirrors = mirrors,
                allowCustomValidatedUrl = !isOfficialDownload,
                customExpectedRole = if (isOfficialDownload) null else expectedRole,
                requireExpectedSha256 = isOfficialDownload,
                isCancelled = { isStopped },
                onProgress = { prog ->
                    val pct = if (prog.totalBytes > 0L) {
                        ((prog.bytesDownloaded * 100L) / prog.totalBytes).toInt().coerceIn(0, 100)
                    } else {
                        0
                    }
                    DownloadProgressBus.update(
                        DownloadTransferStatus(
                            filename = filename,
                            state = "RUNNING",
                            percent = pct,
                            bytesDone = prog.bytesDownloaded,
                            bytesTotal = prog.totalBytes,
                            speedBps = prog.bytesPerSec,
                            activeStreams = prog.activeStreams,
                            maxStreams = prog.maxStreams,
                            etaSeconds = prog.etaSeconds,
                            backend = "workmanager",
                            profileId = byomProfileId,
                        ),
                    )
                    setProgressAsync(
                        workDataOf(
                            KEY_FILENAME to filename,
                            KEY_BYTES_DONE to prog.bytesDownloaded,
                            KEY_BYTES_TOTAL to prog.totalBytes,
                            KEY_PERCENT to pct,
                            KEY_SPEED_BPS to prog.bytesPerSec,
                            KEY_ACTIVE_STREAMS to prog.activeStreams,
                            KEY_MAX_STREAMS to prog.maxStreams,
                            KEY_ETA_SECONDS to prog.etaSeconds,
                        ),
                    )
                    if (notificationRateLimiter.tryAcquire(notifId)) {
                        postDownloadNotification(
                            context = applicationContext,
                            notifId = notifId,
                            filename = filename,
                            percent = pct,
                            bytesPerSec = prog.bytesPerSec,
                            activeStreams = prog.activeStreams,
                            maxStreams = prog.maxStreams,
                            done = false,
                        )
                    }
                },
            )
        } finally {
            releaseWifiLock(wifiLock)
            notificationRateLimiter.clearJob(notifId)
        }

        if (result.success) {
            // Strict supplemental SHA-256 gate for all official binary artifacts (#198 P1-3)
            if (isOfficialDownload && !filename.endsWith(".json", ignoreCase = true)) {
                val shaGate = StoragePreflight.verifySupplementalArtifactStrict(
                    filename = filename,
                    role = expectedRole,
                    expectedSha256 = expectedSha,
                    actualSha256 = result.sha256,
                    requirePinnedHash = true,
                )
                if (!shaGate.ok) {
                    if (shaGate.mustDeleteCorruptFile) runCatching { destFile.delete() }
                    cancelDownloadNotification(applicationContext, notifId)
                    DownloadProgressBus.update(
                        DownloadTransferStatus(
                            filename = filename,
                            state = "FAILED",
                            error = shaGate.errorMessage,
                            backend = "workmanager",
                            profileId = byomProfileId,
                        ),
                    )
                    return@withContext Result.failure(workDataOf(KEY_FILENAME to filename, KEY_ERROR to shaGate.errorMessage))
                }
            }
            val check = validateDownloadedArtifact(
                destFile = destFile,
                expectedRole = expectedRole,
                requireCommercialImageLicense = isOfficialDownload,
            )
            if (!check.valid) {
                runCatching { destFile.delete() }
                cancelDownloadNotification(applicationContext, notifId)
                DownloadProgressBus.update(
                    DownloadTransferStatus(
                        filename = filename,
                        state = "FAILED",
                        error = check.errorMessage,
                        backend = "workmanager",
                        profileId = byomProfileId,
                    ),
                )
                return@withContext Result.failure(workDataOf(KEY_FILENAME to filename, KEY_ERROR to check.errorMessage))
            }
            DownloadProgressBus.update(
                DownloadTransferStatus(
                    filename = filename,
                    state = "SUCCEEDED",
                    percent = 100,
                    bytesDone = destFile.length().coerceAtLeast(expectedSize),
                    bytesTotal = destFile.length().coerceAtLeast(expectedSize),
                    backend = "workmanager",
                    profileId = byomProfileId,
                ),
            )
            if (isAutoRemoveSidecarNotification(filename, destFile.length())) {
                cancelDownloadNotification(applicationContext, notifId)
            } else {
                postDownloadNotification(applicationContext, notifId, filename, 100, 0L, 0, 0, done = true)
            }
            Result.success(
                workDataOf(
                    KEY_FILENAME to filename,
                    KEY_SHA256 to result.sha256,
                    KEY_DEST_PATH to destFile.absolutePath,
                    KEY_PERCENT to 100,
                ),
            )
        } else {
            cancelDownloadNotification(applicationContext, notifId)
            val errData = workDataOf(KEY_FILENAME to filename, KEY_ERROR to result.error)
            if (isStopped) {
                val stopCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) stopReason else 0
                if (shouldRetryStoppedWork(filename, byomProfileId, stopCode)) {
                    DownloadProgressBus.update(
                        DownloadTransferStatus(
                            filename = filename,
                            state = "CANCELLED",
                            backend = "workmanager",
                            profileId = byomProfileId,
                        ),
                    )
                    Result.retry()
                } else {
                    DownloadProgressBus.removeForProfile(filename, byomProfileId, exactMatchWhenBlank = true)
                    Result.failure(errData)
                }
            } else if (isRetryableDownloadError(result.error) && runAttemptCount < MAX_TRANSIENT_WORK_RETRIES) {
                DownloadProgressBus.update(
                    DownloadTransferStatus(
                        filename = filename,
                        state = "ENQUEUED",
                        error = result.error,
                        backend = "workmanager",
                        profileId = byomProfileId,
                    ),
                )
                Result.retry()
            } else {
                DownloadProgressBus.update(
                    DownloadTransferStatus(
                        filename = filename,
                        state = "FAILED",
                        error = result.error,
                        backend = "workmanager",
                        profileId = byomProfileId,
                    ),
                )
                Result.failure(errData)
            }
        }
    }

    companion object {
        const val KEY_URL = "url"
        const val KEY_MIRRORS = "mirrors"
        const val KEY_FILENAME = "filename"
        const val KEY_SIZE_BYTES = "size_bytes"
        const val KEY_SHA256 = "sha256"
        const val KEY_DEST_SUBDIR = "dest_subdir"
        const val KEY_DEST_PATH = "dest_path"
        const val KEY_EXPECTED_ROLE = "expected_role"
        const val KEY_BYTES_DONE = "bytes_done"
        const val KEY_BYTES_TOTAL = "bytes_total"
        const val KEY_PERCENT = "percent"
        const val KEY_SPEED_BPS = "speed_bps"
        const val KEY_ACTIVE_STREAMS = "active_streams"
        const val KEY_MAX_STREAMS = "max_streams"
        const val KEY_ETA_SECONDS = "eta_seconds"
        const val KEY_ERROR = "error"
        const val CHANNEL_ID = "harmony_model_downloads"
        const val DOWNLOAD_DONE_CONTENT_TEXT = "Verified and ready offline"
        const val SMALL_COMPANION_MAX_BYTES: Long = 1L * 1024L * 1024L // 1 MiB
        const val MAX_TRANSIENT_WORK_RETRIES: Int = 3
        val notificationRateLimiter = DownloadNotificationRateLimiter()
        internal val userCancelledWorkKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

        internal fun cancelKey(filename: String, profileId: String = ""): String {
            val safeFile = ModelCatalog.sanitizeFilename(filename)
            val safeProfile = CustomModelProfile.sanitizeProfileId(profileId)
            return if (safeProfile.isNotBlank()) "${safeProfile}_$safeFile" else safeFile
        }

        fun markUserCancelled(filename: String, profileId: String = "") {
            userCancelledWorkKeys.add(cancelKey(filename, profileId))
        }

        fun clearUserCancelled(filename: String, profileId: String = "") {
            userCancelledWorkKeys.remove(cancelKey(filename, profileId))
        }

        internal fun consumeUserCancelledFlag(filename: String, profileId: String = ""): Boolean {
            return userCancelledWorkKeys.remove(cancelKey(filename, profileId))
        }

        internal fun shouldRetryStoppedWork(
            filename: String,
            profileId: String = "",
            stopReason: Int = 0,
        ): Boolean {
            val explicit = consumeUserCancelledFlag(filename, profileId)
            val cancelledByApp = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP
            return !explicit && !cancelledByApp
        }

        /**
         * Pure transient-error classifier (`[P1-6]`): distinguishes recoverable socket / TCP RST /
         * timeout / 5xx network drops from permanent failures (SHA-256 mismatch, HTTP 401/403/404,
         * storage EACCES / ENOSPC, or binary-lock violations) so WorkManager & UIDT auto-retry
         * transient network drops instead of terminating permanently in `FAILED`.
         */
        fun isRetryableDownloadError(error: String): Boolean {
            val clean = error.trim()
            if (clean.isEmpty()) return false
            val lower = clean.lowercase()
            val permanentMarkers = listOf(
                "sha-256",
                "sha256",
                "checksum",
                "malformed expected",
                "corrupt",
                "storage permission",
                "storage i/o",
                "insufficient free",
                "disk space",
                "permission denied",
                "eacces",
                "enospc",
                "erofs",
                "invalid target path",
                "content-range",
                "http 400",
                "http 401",
                "http 403",
                "http 404",
                "http 410",
                "http 416",
                "http 451",
                "blocked",
                "untrusted",
                "disallowed",
                "unsupported",
                "license",
            )
            if (permanentMarkers.any { lower.contains(it) }) return false

            val transientMarkers = listOf(
                "network error",
                "truncated download",
                "incomplete download",
                "incomplete parallel",
                "unexpected end of stream",
                "connection reset",
                "connection closed",
                "broken pipe",
                "timed out",
                "timeout",
                "failed to connect",
                "unable to resolve host",
                "unknownhost",
                "empty response body",
                "chunk ",
                "eof",
                "http 408",
                "http 429",
                "http 500",
                "http 502",
                "http 503",
                "http 504",
                "short read",
            )
            return transientMarkers.any { lower.contains(it) }
        }

        private val notifIdSeq = java.util.concurrent.atomic.AtomicInteger(5200)
        private val notifIdsByKey = java.util.concurrent.ConcurrentHashMap<String, Int>()

        fun notifIdFor(filename: String, profileId: String = ""): Int {
            val key = if (profileId.isNotBlank()) "${profileId}_$filename" else filename
            return notifIdsByKey.computeIfAbsent(key) {
                // Monotonic per-key allocation prevents 15-bit hash collisions cancelling another download's notification (#366).
                val next = notifIdSeq.getAndIncrement()
                if (next >= 38_000) {
                    notifIdSeq.compareAndSet(next + 1, 5200)
                }
                next
            }
        }

        fun isOfficialDestSubdir(customDestRel: String): Boolean =
            customDestRel.isBlank() ||
                customDestRel == ImageModelCatalog.IMAGE_MODELS_SUBDIR ||
                customDestRel == AudioModelCatalog.AUDIO_MODELS_SUBDIR

        /**
         * Returns `true` for companion `.json` sidecar files whose completion notifications should
         * be auto-removed instead of left detached in the shade during multi-file All-In-One setup.
         */
        fun isAutoRemoveSidecarNotification(filename: String, sizeBytes: Long = 0L): Boolean {
            val lower = filename.trim().lowercase()
            return lower.endsWith(".json") && (sizeBytes <= 0L || sizeBytes <= SMALL_COMPANION_MAX_BYTES)
        }

        fun uidtEndNotificationPolicyFor(filename: String, sizeBytes: Long = 0L): Int =
            if (isAutoRemoveSidecarNotification(filename, sizeBytes)) {
                JobService.JOB_END_NOTIFICATION_POLICY_REMOVE
            } else {
                JobService.JOB_END_NOTIFICATION_POLICY_DETACH
            }

        fun buildInputData(artifact: ModelArtifact): Data {
            val destSubdir = when (artifact.role) {
                ModelRole.IMAGE_PACK -> ImageModelCatalog.IMAGE_MODELS_SUBDIR
                ModelRole.AUDIO_PACK -> AudioModelCatalog.AUDIO_MODELS_SUBDIR
                else -> ""
            }
            return workDataOf(
                KEY_URL to artifact.downloadUrl,
                KEY_MIRRORS to artifact.mirrors.toTypedArray(),
                KEY_FILENAME to artifact.filename,
                KEY_SIZE_BYTES to artifact.sizeBytes,
                KEY_SHA256 to artifact.sha256,
                KEY_DEST_SUBDIR to destSubdir,
                KEY_EXPECTED_ROLE to artifact.role.wire,
            )
        }

        /**
         * Fail-closed post-download binary validator invoked by BOTH [ModelDownloadWorker] and
         * [ModelTransferJobService] for official catalog downloads and BYOM downloads alike.
         * Always enforces [HarmonyBinaryValidator] engine-binary lock (`\x7fELF`, `.so`, `.dex`, `.apk`)
         * and container magic-byte checks across every [ModelRole] plus companion `.json` manifests.
         */
        fun validateDownloadedArtifact(
            destFile: File,
            expectedRole: ModelRole,
            requireCommercialImageLicense: Boolean = false,
        ): HarmonyBinaryValidator.ValidationResult {
            val fileName = destFile.name
            if (HarmonyBinaryValidator.isBlockedEngineFilename(fileName)) {
                return HarmonyBinaryValidator.validateBytes(ByteArray(0), fileName, expectedRole)
            }
            if (!destFile.isFile || !destFile.canRead() || destFile.length() <= 0L) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Downloaded artifact is missing, unreadable, or empty: $fileName",
                )
            }
            // Companion manifest JSONs (e.g. .q4sc.json, .q4img.json, .q4aud.json, mllm_tokenizer.json)
            if (fileName.endsWith(".json", ignoreCase = true)) {
                return HarmonyBinaryValidator.validateJsonManifestFile(destFile, expectedRole)
            }
            val prefix = runCatching {
                val buf = ByteArray(128)
                FileInputStream(destFile).use { fis ->
                    var off = 0
                    while (off < buf.size) {
                        val n = fis.read(buf, off, buf.size - off)
                        if (n <= 0) break
                        off += n
                    }
                    if (off == buf.size) buf else buf.copyOf(off)
                }
            }.getOrElse {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Failed reading header from $fileName: ${it.message}",
                )
            }
            if (prefix.size < 4) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Downloaded artifact too small (< 4 bytes): $fileName",
                )
            }
            val magic = ByteBuffer.wrap(prefix, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (magic == HarmonyBinaryValidator.MAGIC_ELF) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    magicTag = "ELF",
                    errorMessage = HarmonyBinaryValidator.ENGINE_LOCK_ERROR,
                    isBlockedEngineBinary = true,
                )
            }
            return when (expectedRole) {
                ModelRole.TRUNK,
                ModelRole.ENGRAM,
                ModelRole.TOKENIZER,
                ModelRole.DFLASH2,
                ModelRole.VISION,
                -> HarmonyBinaryValidator.validateFile(destFile, expectedRole)

                ModelRole.IMAGE_PACK -> {
                    if (requireCommercialImageLicense) {
                        HarmonyBinaryValidator.validateQ4ImgFile(destFile, requireCommercialLicense = true)
                    } else {
                        HarmonyBinaryValidator.validateFile(destFile, ModelRole.IMAGE_PACK)
                    }
                }

                ModelRole.OVERLAY -> {
                    val check = HarmonyBinaryValidator.validateFile(destFile, ModelRole.OVERLAY)
                    if (!check.valid &&
                        !check.isBlockedEngineBinary &&
                        !check.isRawGguf &&
                        check.badgeLabel.contains("missing .q4sc.json")
                    ) {
                        check.copy(valid = true)
                    } else {
                        check
                    }
                }

                ModelRole.AUDIO_PACK -> {
                    if (fileName.endsWith(".q4st", ignoreCase = true)) {
                        if (magic == HarmonyBinaryValidator.MAGIC_Q4ST) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.AUDIO_PACK,
                                magicTag = AudioModelCatalog.Q4ST_MAGIC,
                                badgeLabel = "Q4ST Smart Turn v3 Detector",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4ST Smart Turn container header in $fileName",
                            )
                        }
                    } else if (fileName.endsWith(".tflite", ignoreCase = true)) {
                        val tflMagic = if (prefix.size >= 8) {
                            ByteBuffer.wrap(prefix, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                        } else {
                            0
                        }
                        if (prefix.size >= 8 && tflMagic == HarmonyBinaryValidator.MAGIC_TFL3) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.AUDIO_PACK,
                                magicTag = "TFL3",
                                badgeLabel = "LiteRT TFLite FlatBuffer (Tilawa Quran Hifz)",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid TFLite FlatBuffer magic (expected TFL3 at bytes 4..7) in $fileName",
                            )
                        }
                    } else if (!fileName.endsWith(".q4aud", ignoreCase = true)) {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = false,
                            errorMessage = "Audio pack must use .q4aud, .q4st, or .tflite container extension: $fileName",
                        )
                    } else {
                        val hdr = AudioModelCatalog.parseQ4auHeader(prefix)
                        val sampleRateOk = hdr != null && hdr.modelKind != null &&
                            hdr.sampleRate >= 0 &&
                            (hdr.sampleRate > 0 || !hdr.modelKind.requiresPositiveSampleRate)
                        if (hdr != null &&
                            hdr.version == AudioModelCatalog.Q4AU_VERSION_1 &&
                            hdr.modelKind != null &&
                            sampleRateOk &&
                            hdr.nTensors > 0
                        ) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.AUDIO_PACK,
                                magicTag = AudioModelCatalog.Q4AU_MAGIC,
                                badgeLabel = "Q4AU Audio Pack (${hdr.modelKind.wire})",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4AU audio container header in $fileName",
                            )
                        }
                    }
                }

                ModelRole.OCR_PACK -> {
                    if (!fileName.endsWith(".q4ocr", ignoreCase = true)) {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = false,
                            errorMessage = "OCR pack must use pure-C11 .q4ocr container extension: $fileName",
                        )
                    } else {
                        val ok = com.harmony.qwen4.ocr.WaraqaNativeBridge.hasQ4OcrMagic(prefix, prefix.size)
                        if (ok) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.OCR_PACK,
                                magicTag = com.harmony.qwen4.ocr.WaraqaNativeBridge.Q4OCR_MAGIC_PREFIX,
                                badgeLabel = "Waraqa Q4OCR Pack",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4OCR container header in $fileName",
                            )
                        }
                    }
                }

                ModelRole.QURAN_DB -> {
                    if (!fileName.endsWith(".q4qr", ignoreCase = true) || magic != HarmonyBinaryValidator.MAGIC_HQUR) {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = false,
                            errorMessage = "Invalid HQUR canonical Quran DB (.q4qr) artifact: $fileName",
                        )
                    } else {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.QURAN_DB,
                            magicTag = "HQUR",
                            badgeLabel = "HQUR Canonical Quran DB (.q4qr)",
                        )
                    }
                }

                ModelRole.WARMSEED -> {
                    if ((!fileName.endsWith(".bin", ignoreCase = true) && !fileName.endsWith(".q4ws", ignoreCase = true)) ||
                        magic != HarmonyBinaryValidator.MAGIC_Q4WS
                    ) {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = false,
                            errorMessage = "Invalid Q4WS Engram PLE warm-seed artifact: $fileName",
                        )
                    } else {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.WARMSEED,
                            magicTag = "Q4WS",
                            badgeLabel = "Q4WS Engram Warm-Seed",
                        )
                    }
                }

                ModelRole.REFLEX -> {
                    if (!fileName.endsWith(".q4rf", ignoreCase = true) || magic != HarmonyBinaryValidator.MAGIC_Q4RF) {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = false,
                            errorMessage = "Invalid Q4RF Reflex (.q4rf) artifact header or extension: $fileName",
                        )
                    } else {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = true,
                            detectedRole = ModelRole.REFLEX,
                            magicTag = "Q4RF",
                            badgeLabel = "Tier-0 Reflex (.q4rf)",
                        )
                    }
                }

                ModelRole.PROFILE -> {
                    if (fileName.endsWith(".q4vp", ignoreCase = true)) {
                        if (magic == HarmonyBinaryValidator.MAGIC_Q4VP) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.PROFILE,
                                magicTag = "Q4VP",
                                badgeLabel = "Q4VP FR-Spec Vocab Permutation (.q4vp)",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4VP FR-Spec vocab permutation header in $fileName",
                            )
                        }
                    } else if (fileName.endsWith(".q4ep", ignoreCase = true)) {
                        if (magic != HarmonyBinaryValidator.MAGIC_Q4EP) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4EP expert permutation header in $fileName",
                            )
                        } else if (destFile.length() < HarmonyBinaryValidator.MIN_Q4EP_HEADER_BYTES) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Truncated Q4EP expert permutation header (< ${HarmonyBinaryValidator.MIN_Q4EP_HEADER_BYTES} bytes) in $fileName",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.PROFILE,
                                magicTag = "Q4EP",
                                badgeLabel = "Q4EP Expert Permutation (.q4ep)",
                            )
                        }
                    } else if (fileName.endsWith(".q4p", ignoreCase = true)) {
                        if (magic != HarmonyBinaryValidator.MAGIC_Q4PR) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4PR expert routing profile header in $fileName",
                            )
                        } else if (destFile.length() < HarmonyBinaryValidator.MIN_Q4PR_HEADER_BYTES) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Truncated Q4PR expert routing profile header (< ${HarmonyBinaryValidator.MIN_Q4PR_HEADER_BYTES} bytes) in $fileName",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.PROFILE,
                                magicTag = "Q4PR",
                                badgeLabel = "Q4PR Routing Profile (.q4p)",
                            )
                        }
                    } else if (fileName.endsWith(".bin", ignoreCase = true) &&
                        (fileName.contains("q4ac", ignoreCase = true) || fileName.contains("gsp", ignoreCase = true))
                    ) {
                        if (magic == HarmonyBinaryValidator.MAGIC_Q4AC) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.PROFILE,
                                magicTag = "Q4AC",
                                badgeLabel = "Q4AC ACE GSP Prior Table (.bin)",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4AC ACE GSP prior table header in $fileName",
                            )
                        }
                    } else {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = false,
                            errorMessage = "Invalid Profile (.q4vp/.q4ep/.q4p/Q4AC .bin) artifact: $fileName",
                        )
                    }
                }

                ModelRole.OTHER -> HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Unsupported artifact role for binary file: $fileName",
                )
            }
        }

        fun buildCustomInputData(
            url: String,
            filename: String,
            profileId: String,
            expectedRole: ModelRole,
        ): Data = workDataOf(
            KEY_URL to url,
            KEY_MIRRORS to emptyArray<String>(),
            KEY_FILENAME to ModelCatalog.sanitizeFilename(filename),
            KEY_SIZE_BYTES to 0L,
            KEY_SHA256 to "",
            KEY_DEST_SUBDIR to CustomModelProfile.sanitizeProfileId(profileId),
            KEY_EXPECTED_ROLE to expectedRole.wire,
        )

        /**
         * Strictly confines download destinations inside app-private storage:
         *  - Official catalog: `noBackupFilesDir/models/`
         *  - Official Image Studio packs (`IMAGE_PACK`): `noBackupFilesDir/models/image/`
         *  - Official Full-Duplex Voice packs (`AUDIO_PACK`): `noBackupFilesDir/models/audio/`
         *  - BYOM custom profile: `filesDir/custom_models/<sanitizedProfileId>/`
         */
        fun resolveConfinedDestDir(context: Context, customProfileSubdir: String): File {
            if (customProfileSubdir == ImageModelCatalog.IMAGE_MODELS_SUBDIR) {
                return ImageModelCatalog.imageModelsDir(context)
            }
            if (customProfileSubdir == AudioModelCatalog.AUDIO_MODELS_SUBDIR) {
                return AudioModelCatalog.audioModelsDir(context)
            }
            val safeId = CustomModelProfile.sanitizeProfileId(customProfileSubdir)
            return if (safeId.isNotBlank()) {
                File(File(context.noBackupFilesDir, "custom_models"), safeId).apply { mkdirs() }
            } else {
                File(context.noBackupFilesDir, "models").apply { mkdirs() }
            }
        }

        fun acquireDownloadWifiLock(context: Context): WifiManager.WifiLock? {
            return runCatching {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val mode = WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                wm?.createWifiLock(mode, "HarmonyQwen4::ModelDownload")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
        }

        fun releaseWifiLock(lock: WifiManager.WifiLock?) {
            runCatching {
                if (lock?.isHeld == true) lock.release()
            }
        }

        fun ensureDownloadChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notif_channel_download_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.notif_channel_download_desc)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            }
            nm.createNotificationChannel(ch)
        }

        fun buildDownloadNotification(
            context: Context,
            filename: String,
            percent: Int,
            bytesPerSec: Long,
            activeStreams: Int = 1,
            maxStreams: Int = 1,
            done: Boolean,
            queued: Boolean = false,
        ): Notification {
            val speedMb = bytesPerSec / (1024.0 * 1024.0)
            val streamTag = if (maxStreams > 1 && !queued) " • $activeStreams/$maxStreams streams" else ""
            val contentText = when {
                done -> DOWNLOAD_DONE_CONTENT_TEXT
                queued -> "Queued"
                speedMb > 0.05 -> String.format("%d%% • %.1f MB/s%s", percent, speedMb, streamTag)
                else -> "$percent%$streamTag"
            }
            val title = when {
                done -> "Downloaded $filename"
                queued -> "Queued $filename"
                else -> "Downloading $filename"
            }
            val publicVersion = HarmonyNotificationPrivacy.buildRedactedCompatPublicVersion(
                context = context,
                channelId = CHANNEL_ID,
                smallIconRes = R.drawable.ic_tile_harmony,
                title = HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_EN,
                text = if (done) {
                    HarmonyNotificationPrivacy.PUBLIC_DOWNLOAD_DONE_TEXT_EN
                } else {
                    HarmonyNotificationPrivacy.PUBLIC_DOWNLOAD_ACTIVE_TEXT_EN
                },
                ongoing = !done,
                category = NotificationCompat.CATEGORY_PROGRESS,
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_harmony)
                .setContentTitle(title)
                .setContentText(contentText)
                .setOnlyAlertOnce(true)
                .setOngoing(!done)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setProgress(100, if (queued) 0 else percent, !done && (queued || percent == 0))
                .build()
        }

        fun postDownloadNotification(
            context: Context,
            notifId: Int,
            filename: String,
            percent: Int,
            bytesPerSec: Long,
            activeStreams: Int = 1,
            maxStreams: Int = 1,
            done: Boolean,
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(
                notifId,
                buildDownloadNotification(context, filename, percent, bytesPerSec, activeStreams, maxStreams, done),
            )
        }

        fun cancelDownloadNotification(context: Context, notifId: Int) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(notifId)
        }
    }
}

/**
 * Thread-safe two-level notification rate limiter keeping Harmony strictly below Android's
 * `5.0/sec` per-package `NotificationService` shedding ceiling during concurrent multi-file downloads:
 * - Per-job throttle: at least [minPerJobIntervalMs] (`2000 ms`) between updates for the same job
 * - Global throttle: at least [minGlobalIntervalMs] (`600 ms`) across all jobs (`<= 1.67/sec` ceiling)
 */
class DownloadNotificationRateLimiter(
    val minPerJobIntervalMs: Long = MIN_NOTIF_INTERVAL_MS,
    val minGlobalIntervalMs: Long = GLOBAL_MIN_NOTIF_INTERVAL_MS,
) {
    private val lock = Any()
    private var lastGlobalEmitMs: Long = Long.MIN_VALUE
    private val lastJobEmitMs = HashMap<Int, Long>()

    fun tryAcquire(notifId: Int, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        if (lastGlobalEmitMs != Long.MIN_VALUE && (nowMs - lastGlobalEmitMs) < minGlobalIntervalMs) {
            return@synchronized false
        }
        val prevJob = lastJobEmitMs[notifId]
        if (prevJob != null && (nowMs - prevJob) < minPerJobIntervalMs) {
            return@synchronized false
        }
        lastGlobalEmitMs = nowMs
        lastJobEmitMs[notifId] = nowMs
        true
    }

    fun clearJob(notifId: Int) = synchronized(lock) {
        lastJobEmitMs.remove(notifId)
    }

    companion object {
        const val MIN_NOTIF_INTERVAL_MS: Long = 2_000L
        const val GLOBAL_MIN_NOTIF_INTERVAL_MS: Long = 600L
    }
}

/**
 * PRIMARY Android 14–16 User-Initiated Data Transfer Job (`RUN_USER_INITIATED_JOBS`).
 *
 * Bounds concurrent multi-stream transfers via a `Semaphore(MAX_CONCURRENT_TRANSFERS)` (`2`) so
 * All-In-One setup never spawns a 64-socket storm, throttles `JobService.setNotification(...)`
 * through [ModelDownloadWorker.notificationRateLimiter] (`2000 ms` per-job / `600 ms` global),
 * auto-removes `.json` sidecar completion notifications via `JOB_END_NOTIFICATION_POLICY_REMOVE`,
 * relays live `% / MB/s / streams / ETA` to `DownloadProgressBus`, and enforces strict `DFLASH2`
 * SHA-256 + `HarmonyBinaryValidator` checks before marking success.
 */
class ModelTransferJobService : JobService() {
    private val exceptionHandler = CoroutineExceptionHandler { _, _ ->
        // Per-job try/catch records errors cleanly in DownloadProgressBus without crashing the app process.
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val jobs = ConcurrentHashMap<Int, Job>()
    private val stoppedByOsFlags = ConcurrentHashMap<Int, AtomicBoolean>()

    override fun onStartJob(params: JobParameters): Boolean {
        val extras = params.extras
        val url = extras.getString(ModelDownloadWorker.KEY_URL) ?: return false
        val mirrors = extras.getStringArray(ModelDownloadWorker.KEY_MIRRORS)?.toList().orEmpty()
        val filename = ModelCatalog.sanitizeFilename(extras.getString(ModelDownloadWorker.KEY_FILENAME) ?: "")
        val expectedSize = extras.getLong(ModelDownloadWorker.KEY_SIZE_BYTES, 0L)
        val expectedSha = extras.getString(ModelDownloadWorker.KEY_SHA256) ?: ""
        val customDestRel = extras.getString(ModelDownloadWorker.KEY_DEST_SUBDIR).orEmpty()
        val expectedRoleWire = extras.getString(ModelDownloadWorker.KEY_EXPECTED_ROLE).orEmpty()
        val isOfficialDownload = ModelDownloadWorker.isOfficialDestSubdir(customDestRel)
        val byomProfileId = if (isOfficialDownload) "" else CustomModelProfile.sanitizeProfileId(customDestRel)
        val expectedRole = if (expectedRoleWire.isNotBlank()) {
            ModelRole.fromWire(expectedRoleWire, filename)
        } else {
            ModelRole.fromWire("", filename)
        }
        val notifId = ModelDownloadWorker.notifIdFor(filename, byomProfileId)
        val endNotifPolicy = ModelDownloadWorker.uidtEndNotificationPolicyFor(filename, expectedSize)
        runCatching { params.network }.getOrNull()?.let { activeJobNetworks[params.jobId] = it }

        ModelDownloadWorker.ensureDownloadChannel(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val initNotif = ModelDownloadWorker.buildDownloadNotification(
                context = this,
                filename = filename,
                percent = 0,
                bytesPerSec = 0L,
                activeStreams = 0,
                maxStreams = if (expectedSize >= 64L * 1024L * 1024L) 8 else 1,
                done = false,
                queued = true,
            )
            runCatching { setNotification(params, notifId, initNotif, endNotifPolicy) }
        }

        DownloadProgressBus.update(
            DownloadTransferStatus(
                filename = filename,
                state = "ENQUEUED",
                bytesTotal = expectedSize,
                maxStreams = if (expectedSize >= 64L * 1024L * 1024L) 8 else 1,
                backend = "uidt",
                profileId = byomProfileId,
            ),
        )

        val destDir = ModelDownloadWorker.resolveConfinedDestDir(this, customDestRel)
        val destFile = File(destDir, filename)
        val stoppedFlag = AtomicBoolean(false)
        lateinit var currentJob: Job

        val job = scope.launch(start = CoroutineStart.LAZY) {
            var wantsReschedule = false
            fun removeUidtNotificationOnError() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val clearNotif = ModelDownloadWorker.buildDownloadNotification(
                        context = this@ModelTransferJobService,
                        filename = filename,
                        percent = 0,
                        bytesPerSec = 0L,
                        activeStreams = 0,
                        maxStreams = 0,
                        done = false,
                    )
                    runCatching {
                        setNotification(params, notifId, clearNotif, JobService.JOB_END_NOTIFICATION_POLICY_REMOVE)
                    }
                }
                ModelDownloadWorker.cancelDownloadNotification(this@ModelTransferJobService, notifId)
            }

            try {
                transferSemaphore.withPermit {
                    if (stoppedFlag.get() || !coroutineContext.isActive) {
                        return@withPermit
                    }
                    DownloadProgressBus.update(
                        DownloadTransferStatus(
                            filename = filename,
                            state = "RUNNING",
                            bytesTotal = expectedSize,
                            maxStreams = if (expectedSize >= 64L * 1024L * 1024L) 8 else 1,
                            backend = "uidt",
                            profileId = byomProfileId,
                        ),
                    )
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        !stoppedFlag.get() &&
                        ModelDownloadWorker.notificationRateLimiter.tryAcquire(notifId)
                    ) {
                        val activeNotif = ModelDownloadWorker.buildDownloadNotification(
                            context = this@ModelTransferJobService,
                            filename = filename,
                            percent = 0,
                            bytesPerSec = 0L,
                            activeStreams = 1,
                            maxStreams = if (expectedSize >= 64L * 1024L * 1024L) 8 else 1,
                            done = false,
                            queued = false,
                        )
                        runCatching { setNotification(params, notifId, activeNotif, endNotifPolicy) }
                    }
                    var lastReportedNetBytes = 0L
                    var lastReportedNetMs = 0L
                    val wifiLock = ModelDownloadWorker.acquireDownloadWifiLock(this@ModelTransferJobService)
                    val res = try {
                        ResumableHttpDownloader.download(
                            url = url,
                            destFile = destFile,
                            expectedSizeBytes = expectedSize,
                            expectedSha256 = expectedSha,
                            mirrors = mirrors,
                            allowCustomValidatedUrl = !isOfficialDownload,
                            customExpectedRole = if (isOfficialDownload) null else expectedRole,
                            networkProvider = {
                                activeJobNetworks[params.jobId] ?: runCatching { params.network }.getOrNull()
                            },
                            requireExpectedSha256 = isOfficialDownload,
                            isCancelled = { stoppedFlag.get() || !coroutineContext.isActive },
                            onProgress = { prog ->
                                val pct = if (prog.totalBytes > 0L) {
                                    ((prog.bytesDownloaded * 100L) / prog.totalBytes).toInt().coerceIn(0, 100)
                                } else {
                                    0
                                }
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !stoppedFlag.get()) {
                                    val nowMs = System.currentTimeMillis()
                                    val deltaBytes = prog.bytesDownloaded - lastReportedNetBytes
                                    if (deltaBytes >= 1024L * 1024L || (deltaBytes > 0L && nowMs - lastReportedNetMs >= 2_000L)) {
                                        lastReportedNetBytes = prog.bytesDownloaded
                                        lastReportedNetMs = nowMs
                                        runCatching {
                                            updateTransferredNetworkBytes(
                                                params,
                                                prog.bytesDownloaded.coerceAtLeast(0L),
                                                0L,
                                            )
                                        }
                                    }
                                }
                                DownloadProgressBus.update(
                                    DownloadTransferStatus(
                                        filename = filename,
                                        state = "RUNNING",
                                        percent = pct,
                                        bytesDone = prog.bytesDownloaded,
                                        bytesTotal = prog.totalBytes,
                                        speedBps = prog.bytesPerSec,
                                        activeStreams = prog.activeStreams,
                                        maxStreams = prog.maxStreams,
                                        etaSeconds = prog.etaSeconds,
                                        backend = "uidt",
                                        profileId = byomProfileId,
                                    ),
                                )
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                                    !stoppedFlag.get() &&
                                    ModelDownloadWorker.notificationRateLimiter.tryAcquire(notifId)
                                ) {
                                    val notif = ModelDownloadWorker.buildDownloadNotification(
                                        context = this@ModelTransferJobService,
                                        filename = filename,
                                        percent = pct,
                                        bytesPerSec = prog.bytesPerSec,
                                        activeStreams = prog.activeStreams,
                                        maxStreams = prog.maxStreams,
                                        done = false,
                                    )
                                    runCatching {
                                        setNotification(params, notifId, notif, endNotifPolicy)
                                    }
                                }
                            },
                        )
                    } finally {
                        ModelDownloadWorker.releaseWifiLock(wifiLock)
                    }

                    ModelDownloadWorker.notificationRateLimiter.clearJob(notifId)
                    if (res.success) {
                        var validationFailedMsg: String? = null
                        if (isOfficialDownload && !filename.endsWith(".json", ignoreCase = true)) {
                            val shaGate = StoragePreflight.verifySupplementalArtifactStrict(
                                filename = filename,
                                role = expectedRole,
                                expectedSha256 = expectedSha,
                                actualSha256 = res.sha256,
                                requirePinnedHash = true,
                            )
                            if (!shaGate.ok) {
                                if (shaGate.mustDeleteCorruptFile) runCatching { destFile.delete() }
                                validationFailedMsg = shaGate.errorMessage
                            }
                        }
                        if (validationFailedMsg == null) {
                            val check = ModelDownloadWorker.validateDownloadedArtifact(
                                destFile = destFile,
                                expectedRole = expectedRole,
                                requireCommercialImageLicense = isOfficialDownload,
                            )
                            if (!check.valid) {
                                runCatching { destFile.delete() }
                                validationFailedMsg = check.errorMessage
                            }
                        }
                        if (validationFailedMsg != null) {
                            clearTransientRetryCount(params.jobId)
                            removeUidtNotificationOnError()
                            DownloadProgressBus.update(
                                DownloadTransferStatus(
                                    filename = filename,
                                    state = "FAILED",
                                    error = validationFailedMsg,
                                    backend = "uidt",
                                    profileId = byomProfileId,
                                ),
                            )
                        } else {
                            clearTransientRetryCount(params.jobId)
                            val finalEndPolicy = ModelDownloadWorker.uidtEndNotificationPolicyFor(filename, destFile.length())
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && !stoppedFlag.get()) {
                                val doneNotif = ModelDownloadWorker.buildDownloadNotification(
                                    context = this@ModelTransferJobService,
                                    filename = filename,
                                    percent = 100,
                                    bytesPerSec = 0L,
                                    activeStreams = 0,
                                    maxStreams = 0,
                                    done = true,
                                )
                                runCatching {
                                    setNotification(params, notifId, doneNotif, finalEndPolicy)
                                }
                            }
                            DownloadProgressBus.update(
                                DownloadTransferStatus(
                                    filename = filename,
                                    state = "SUCCEEDED",
                                    percent = 100,
                                    bytesDone = destFile.length().coerceAtLeast(expectedSize),
                                    bytesTotal = destFile.length().coerceAtLeast(expectedSize),
                                    backend = "uidt",
                                    profileId = byomProfileId,
                                ),
                            )
                        }
                    } else {
                        val cancelled = stoppedFlag.get() || !coroutineContext.isActive
                        val retryable = !cancelled &&
                            ModelDownloadWorker.isRetryableDownloadError(res.error) &&
                            consumeUidtTransientRetrySlot(params.jobId)
                        if (retryable) {
                            wantsReschedule = true
                            removeUidtNotificationOnError()
                            DownloadProgressBus.update(
                                DownloadTransferStatus(
                                    filename = filename,
                                    state = "ENQUEUED",
                                    error = res.error,
                                    backend = "uidt",
                                    profileId = byomProfileId,
                                ),
                            )
                        } else {
                            if (!cancelled) clearTransientRetryCount(params.jobId)
                            removeUidtNotificationOnError()
                            DownloadProgressBus.update(
                                DownloadTransferStatus(
                                    filename = filename,
                                    state = if (cancelled) "CANCELLED" else "FAILED",
                                    error = if (cancelled) "" else res.error,
                                    backend = "uidt",
                                    profileId = byomProfileId,
                                ),
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val errMsg = "Download error: ${t.message ?: t::class.java.simpleName}"
                val retryable = !stoppedFlag.get() &&
                    ModelDownloadWorker.isRetryableDownloadError(errMsg) &&
                    consumeUidtTransientRetrySlot(params.jobId)
                if (retryable) {
                    wantsReschedule = true
                    removeUidtNotificationOnError()
                    DownloadProgressBus.update(
                        DownloadTransferStatus(
                            filename = filename,
                            state = "ENQUEUED",
                            error = errMsg,
                            backend = "uidt",
                            profileId = byomProfileId,
                        ),
                    )
                } else {
                    clearTransientRetryCount(params.jobId)
                    removeUidtNotificationOnError()
                    DownloadProgressBus.update(
                        DownloadTransferStatus(
                            filename = filename,
                            state = "FAILED",
                            error = errMsg,
                            backend = "uidt",
                            profileId = byomProfileId,
                        ),
                    )
                }
            } finally {
                ModelDownloadWorker.notificationRateLimiter.clearJob(notifId)
                val removedOwnJob = jobs.remove(params.jobId, currentJob)
                stoppedByOsFlags.remove(params.jobId, stoppedFlag)
                if (removedOwnJob) {
                    activeJobNetworks.remove(params.jobId)
                }
                if (!stoppedFlag.get()) {
                    runCatching { jobFinished(params, wantsReschedule) }
                    if (!wantsReschedule) {
                        onUidtSlotReleased(applicationContext, params.jobId)
                    }
                }
            }
        }
        currentJob = job
        stoppedByOsFlags.put(params.jobId, stoppedFlag)?.set(true)
        jobs.put(params.jobId, job)?.cancel()
        job.start()
        return true
    }

    override fun onNetworkChanged(params: JobParameters) {
        val updatedNet = runCatching { params.network }.getOrNull()
        if (updatedNet != null) {
            activeJobNetworks[params.jobId] = updatedNet
        } else {
            activeJobNetworks.remove(params.jobId)
        }
        runCatching {
            android.util.Log.i(
                "ModelTransferJobService",
                "UIDT job ${params.jobId} network updated: ${updatedNet?.toString() ?: "none"}",
            )
        }
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val filename = ModelCatalog.sanitizeFilename(params.extras.getString(ModelDownloadWorker.KEY_FILENAME) ?: "")
        val customDestRel = params.extras.getString(ModelDownloadWorker.KEY_DEST_SUBDIR).orEmpty()
        val byomProfileId = if (ModelDownloadWorker.isOfficialDestSubdir(customDestRel)) {
            ""
        } else {
            CustomModelProfile.sanitizeProfileId(customDestRel)
        }
        stoppedByOsFlags.remove(params.jobId)?.set(true)
        jobs.remove(params.jobId)?.cancel()
        activeJobNetworks.remove(params.jobId)
        val cancelledByApp = userCancelledJobIds.remove(params.jobId) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                params.stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP)
        if (cancelledByApp) {
            clearTransientRetryCount(params.jobId)
            onUidtSlotReleased(applicationContext, params.jobId)
        }
        if (filename.isNotBlank()) {
            ModelDownloadWorker.notificationRateLimiter.clearJob(ModelDownloadWorker.notifIdFor(filename, byomProfileId))
            if (cancelledByApp) {
                DownloadProgressBus.removeForProfile(filename, byomProfileId, exactMatchWhenBlank = true)
            } else {
                DownloadProgressBus.update(
                    DownloadTransferStatus(
                        filename = filename,
                        state = "CANCELLED",
                        backend = "uidt",
                        profileId = byomProfileId,
                    ),
                )
            }
        }
        // Only reschedule when preempted by the OS — never resurrect explicitly user-cancelled jobs!
        return !cancelledByApp
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    data class PendingUidtTransfer(
        val jobId: Int,
        val url: String,
        val mirrors: List<String>,
        val filename: String,
        val sizeBytes: Long,
        val sha256: String,
        val destSubdir: String,
        val expectedRole: ModelRole,
        val wifiOnly: Boolean,
        val profileId: String = "",
        val isCorePack: Boolean = false,
        val enqueuedSeq: Long = 0L,
    )

    companion object {
        const val MAX_CONCURRENT_TRANSFERS: Int = 2
        const val MAX_UIDT_TRANSIENT_RETRIES: Int = 3
        const val SMALL_PRIORITY_MAX_BYTES: Long = 64L * 1024L * 1024L
        internal const val PENDING_QUEUE_FILENAME: String = "pending_uidt_queue.json"
        internal val transferSemaphore: Semaphore = Semaphore(MAX_CONCURRENT_TRANSFERS)
        internal val userCancelledJobIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        internal val activeByomProfilesByFilename = ConcurrentHashMap<String, MutableSet<String>>()
        internal val transientRetryCounts = ConcurrentHashMap<Int, Int>()
        internal val activeJobNetworks = ConcurrentHashMap<Int, android.net.Network>()
        private val queueLock = Any()
        private val enqueueSeqGen = AtomicLong(0L)
        internal val pendingTransferQueue = LinkedHashMap<Int, PendingUidtTransfer>()
        internal val scheduledActiveJobIds = LinkedHashSet<Int>()
        private var queueHydratedFromDisk: Boolean = false

        internal val corePackFilenames: Set<String> by lazy {
            (HarmonyPackCatalog.CORE_PACK.artifacts + HarmonyPackCatalog.V50_CORE_PACK.artifacts).flatMap { art ->
                buildList {
                    add(ModelCatalog.sanitizeFilename(art.filename))
                    if (art.companionFilename.isNotBlank()) add(ModelCatalog.sanitizeFilename(art.companionFilename))
                }
            }.toSet()
        }

        internal val catalogJobIds: Map<String, Int> by lazy {
            val names = LinkedHashSet<String>()
            fun addName(raw: String) {
                val clean = ModelCatalog.sanitizeFilename(raw)
                if (clean.isNotBlank()) names += clean
            }
            ModelCatalog.defaultArtifacts.forEach { art ->
                addName(art.filename)
                if (art.companionFilename.isNotBlank()) addName(art.companionFilename)
            }
            HarmonyPackCatalog.CORE_PACK.artifacts.forEach { art ->
                addName(art.filename)
                if (art.companionFilename.isNotBlank()) addName(art.companionFilename)
            }
            ImageModelCatalog.allCatalogPacks.forEach { pack ->
                ImageModelCatalog.allKnownFilenamesForPack(pack).forEach { fname ->
                    addName(fname)
                    addName("$fname.json")
                }
            }
            AudioModelCatalog.VOICE_PACK_ARTIFACTS.forEach { addName(it.filename) }
            AudioModelCatalog.ALL_KNOWN_PACKS.forEach { addName(it.filename) }
            listOf(
                "V4_fitq_10g_base.q4rm",
                "Qwen4-35B-A3B-Harmony-V6B_fitq_10g_ac.q4rm",
                "dflash2_harmony_v7_bilingual.q4d",
                "expert_freq.q4p",
                "expert_perm.q4ep",
                "flux1_vae_bf16.q4img",
                "lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc",
                "lm_head_2bit_fwht128_v41_bpw225_canonical.q4sc.json",
                ModelCatalog.V50_TRUNK_FILENAME,
                ModelCatalog.V50_EXPERT_PERM_FILENAME,
                ModelCatalog.V50_EXPERT_FREQ_FILENAME,
                ModelCatalog.V50_DFLASH2_FILENAME,
                ModelCatalog.V50_LM_HEAD_OVERLAY_FILENAME,
                ModelCatalog.V50_LM_HEAD_COMPANION_FILENAME,
                ModelCatalog.V50_ACE_GSP_FILENAME,
                ModelCatalog.V50_FRSPEC_VOCAB_FILENAME,
                AudioModelCatalog.LEGACY_SMART_TURN_V3_FILENAME,
            ).forEach { addName(it) }
            HarmonyPackCatalog.V50_CORE_PACK.artifacts.forEach { art ->
                addName(art.filename)
                if (art.companionFilename.isNotBlank()) addName(art.companionFilename)
            }
            names.withIndex().associate { (idx, name) -> name to (7100 + idx) }
        }

        internal fun consumeUidtTransientRetrySlot(jobId: Int): Boolean {
            val next = transientRetryCounts.compute(jobId) { _, cur -> (cur ?: 0) + 1 } ?: 1
            return next <= MAX_UIDT_TRANSIENT_RETRIES
        }

        internal fun clearTransientRetryCount(jobId: Int) {
            transientRetryCounts.remove(jobId)
        }

        internal fun shouldRescheduleOnStop(jobId: Int, stopReason: Int = 0): Boolean {
            val explicitlyCancelled = userCancelledJobIds.remove(jobId)
            val appCancelledReason = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                stopReason == JobParameters.STOP_REASON_CANCELLED_BY_APP
            return !explicitlyCancelled && !appCancelledReason
        }

        fun jobIdFor(filename: String): Int {
            val safe = ModelCatalog.sanitizeFilename(filename)
            catalogJobIds[safe]?.let { return it }
            val crc = CRC32()
            crc.update(safe.toByteArray(Charsets.UTF_8))
            return 0x0010_0000 + (crc.value.toInt() and 0x000F_FFFF)
        }

        internal fun prioritizePendingTransfers(items: Collection<PendingUidtTransfer>): List<PendingUidtTransfer> =
            items.sortedWith(
                compareBy<PendingUidtTransfer>(
                    { t ->
                        when {
                            t.sizeBytes in 1L..SMALL_PRIORITY_MAX_BYTES -> 0
                            t.isCorePack -> 1
                            else -> 2
                        }
                    },
                    { t -> if (t.isCorePack) 0 else 1 },
                    { t -> if (t.sizeBytes > 0L) t.sizeBytes else Long.MAX_VALUE },
                    { t -> t.enqueuedSeq },
                ),
            )

        internal fun resetQueueForTest() = synchronized(queueLock) {
            pendingTransferQueue.clear()
            scheduledActiveJobIds.clear()
            queueHydratedFromDisk = false
        }

        internal data class QueuePumpSummary(
            val promotedUidt: Int = 0,
            val fellBackWorkManager: Int = 0,
            val failedPermanent: Int = 0,
        )

        internal data class CancelPlan(
            val jobIdsToCancel: Set<Int>,
            val remainingTrackedProfiles: Set<String>,
            val scopedProfileId: String,
        )

        internal fun computeCancelPlan(
            filename: String,
            profileId: String,
            trackedByomProfiles: Set<String>,
        ): CancelPlan {
            val safeFile = ModelCatalog.sanitizeFilename(filename)
            val safeProfile = CustomModelProfile.sanitizeProfileId(profileId)
            return if (safeProfile.isNotBlank()) {
                // Strict profile-scoped cancel (#223 item 7): NEVER touch official jobIdFor(safeFile)
                // or sibling BYOM profiles sharing the same filename.
                CancelPlan(
                    jobIdsToCancel = setOf(jobIdFor("${safeProfile}_$safeFile")),
                    remainingTrackedProfiles = trackedByomProfiles - safeProfile,
                    scopedProfileId = safeProfile,
                )
            } else {
                val ids = linkedSetOf(jobIdFor(safeFile))
                trackedByomProfiles.forEach { tracked ->
                    val cleanTracked = CustomModelProfile.sanitizeProfileId(tracked)
                    if (cleanTracked.isNotBlank()) {
                        ids += jobIdFor("${cleanTracked}_$safeFile")
                    }
                }
                CancelPlan(
                    jobIdsToCancel = ids,
                    remainingTrackedProfiles = emptySet(),
                    scopedProfileId = "",
                )
            }
        }

        private fun pendingQueueFile(context: Context): File? =
            runCatching { File(context.noBackupFilesDir, PENDING_QUEUE_FILENAME) }.getOrNull()

        internal fun serializePendingQueue(items: Collection<PendingUidtTransfer>): String {
            val arr = JSONArray()
            for (item in items) {
                val obj = JSONObject().apply {
                    put("jobId", item.jobId)
                    put("url", item.url)
                    put("mirrors", JSONArray(item.mirrors))
                    put("filename", item.filename)
                    put("sizeBytes", item.sizeBytes)
                    put("sha256", item.sha256)
                    put("destSubdir", item.destSubdir)
                    put("expectedRole", item.expectedRole.wire)
                    put("wifiOnly", item.wifiOnly)
                    put("profileId", item.profileId)
                    put("isCorePack", item.isCorePack)
                    put("enqueuedSeq", item.enqueuedSeq)
                }
                arr.put(obj)
            }
            return arr.toString()
        }

        internal fun deserializePendingQueue(json: String): List<PendingUidtTransfer> =
            runCatching { deserializePendingQueueStrict(json) }.getOrDefault(emptyList())

        internal fun deserializePendingQueueStrict(json: String): List<PendingUidtTransfer> {
            val trimmed = json.trim()
            if (trimmed.isEmpty()) return emptyList()
            val arr = JSONArray(trimmed)
            val out = ArrayList<PendingUidtTransfer>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = obj.optString("url", "").trim()
                val filename = ModelCatalog.sanitizeFilename(obj.optString("filename", ""))
                if (url.isEmpty() || filename.isEmpty()) continue
                val mirrorsArr = obj.optJSONArray("mirrors")
                val mirrors = buildList {
                    if (mirrorsArr != null) {
                        for (m in 0 until mirrorsArr.length()) {
                            val v = mirrorsArr.optString(m, "").trim()
                            if (v.isNotEmpty()) add(v)
                        }
                    }
                }
                val profileId = CustomModelProfile.sanitizeProfileId(obj.optString("profileId", ""))
                val jobId = obj.optInt(
                    "jobId",
                    if (profileId.isNotBlank()) jobIdFor("${profileId}_$filename") else jobIdFor(filename),
                )
                val roleWire = obj.optString("expectedRole", "")
                out += PendingUidtTransfer(
                    jobId = jobId,
                    url = url,
                    mirrors = mirrors,
                    filename = filename,
                    sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                    sha256 = obj.optString("sha256", ""),
                    destSubdir = obj.optString("destSubdir", ""),
                    expectedRole = ModelRole.fromWire(roleWire, filename),
                    wifiOnly = obj.optBoolean("wifiOnly", false),
                    profileId = profileId,
                    isCorePack = obj.optBoolean("isCorePack", false),
                    enqueuedSeq = obj.optLong("enqueuedSeq", 0L),
                )
            }
            return out
        }

        @Volatile
        internal var lastQueueRecoveryError: String = ""
            private set

        internal fun backupQueueFileFor(file: File): File =
            File(file.parentFile, "${file.name}.bak")

        private fun moveAtomicallyOrReplace(src: File, dst: File) {
            try {
                java.nio.file.Files.move(
                    src.toPath(),
                    dst.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                java.nio.file.Files.move(
                    src.toPath(),
                    dst.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        }

        private fun writeSyncedFileViaTemp(target: File, payload: ByteArray) {
            val parent = target.parentFile ?: File(".")
            parent.mkdirs()
            val tmp = File(parent, "${target.name}.tmp.${System.nanoTime()}")
            try {
                FileOutputStream(tmp).use { fos ->
                    fos.write(payload)
                    fos.flush()
                    runCatching { fos.fd.sync() }
                }
                moveAtomicallyOrReplace(tmp, target)
            } catch (t: Throwable) {
                runCatching { tmp.delete() }
                throw t
            }
        }

        internal fun savePendingQueueAtomic(file: File, items: Collection<PendingUidtTransfer>) {
            runCatching {
                file.parentFile?.mkdirs()
                val bak = backupQueueFileFor(file)
                // Deduplicate by jobId (last entry wins) before serializing (#310).
                val deduped = LinkedHashMap<Int, PendingUidtTransfer>()
                for (item in items) {
                    deduped[item.jobId] = item
                }
                if (deduped.isEmpty()) {
                    if (file.exists()) file.delete()
                    if (bak.exists()) bak.delete()
                    return
                }
                // Preserve previous known-good queue as .bak before replacing live file (#310).
                if (file.isFile && file.length() > 0L) {
                    runCatching {
                        val prevBytes = file.readBytes()
                        if (prevBytes.isNotEmpty()) {
                            writeSyncedFileViaTemp(bak, prevBytes)
                        }
                    }
                }
                val payload = serializePendingQueue(deduped.values).toByteArray(Charsets.UTF_8)
                // Strictly tmp + fsync + Files.move (NEVER fall back to destructive in-place write!).
                writeSyncedFileViaTemp(file, payload)
            }
        }

        internal fun loadPendingQueueFromFile(file: File): List<PendingUidtTransfer> {
            val bak = backupQueueFileFor(file)
            if (file.isFile && file.length() > 0L) {
                val primaryResult = runCatching {
                    val parsed = deserializePendingQueueStrict(file.readText(Charsets.UTF_8))
                    val deduped = LinkedHashMap<Int, PendingUidtTransfer>()
                    for (item in parsed) deduped[item.jobId] = item
                    deduped.values.toList()
                }
                if (primaryResult.isSuccess) {
                    lastQueueRecoveryError = ""
                    return primaryResult.getOrDefault(emptyList())
                }
                // Quarantine corrupt primary queue file instead of silently discarding it (#310).
                val corruptCopy = File(file.parentFile, "${file.name}.corrupt-${System.currentTimeMillis()}")
                runCatching { moveAtomicallyOrReplace(file, corruptCopy) }
                lastQueueRecoveryError = "Recovered pending download queue from corrupt primary store (${corruptCopy.name})"
            }
            if (bak.isFile && bak.length() > 0L) {
                val bakResult = runCatching {
                    val parsed = deserializePendingQueueStrict(bak.readText(Charsets.UTF_8))
                    val deduped = LinkedHashMap<Int, PendingUidtTransfer>()
                    for (item in parsed) deduped[item.jobId] = item
                    deduped.values.toList()
                }
                if (bakResult.isSuccess) {
                    val recovered = bakResult.getOrDefault(emptyList())
                    if (recovered.isNotEmpty()) {
                        runCatching {
                            writeSyncedFileViaTemp(file, serializePendingQueue(recovered).toByteArray(Charsets.UTF_8))
                        }
                    }
                    return recovered
                }
            }
            return emptyList()
        }

        private fun hydratePendingQueueLocked(queueFile: File?) {
            if (queueFile == null || queueHydratedFromDisk) return
            queueHydratedFromDisk = true
            for (item in loadPendingQueueFromFile(queueFile)) {
                if (item.jobId in userCancelledJobIds || item.jobId in scheduledActiveJobIds) continue
                pendingTransferQueue.putIfAbsent(item.jobId, item)
                if (item.profileId.isNotBlank()) {
                    activeByomProfilesByFilename
                        .computeIfAbsent(item.filename) { ConcurrentHashMap.newKeySet() }
                        .add(item.profileId)
                }
            }
        }

        internal fun persistPendingTransferForTest(queueFile: File, req: PendingUidtTransfer) {
            synchronized(queueLock) {
                pendingTransferQueue[req.jobId] = req
                savePendingQueueAtomic(queueFile, pendingTransferQueue.values)
            }
        }

        internal fun buildUidtNetworkRequest(wifiOnly: Boolean): NetworkRequest {
            val builder = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            if (wifiOnly) {
                builder.addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            }
            return builder.build()
        }

        private fun buildWorkFallbackConstraints(wifiOnly: Boolean): Constraints {
            if (!wifiOnly) {
                return Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            }
            return Constraints.Builder()
                .setRequiredNetworkRequest(
                    buildUidtNetworkRequest(wifiOnly = true),
                    NetworkType.CONNECTED,
                )
                .build()
        }

        private fun enqueueWorkManagerFallback(context: Context, req: PendingUidtTransfer): Boolean {
            return runCatching {
                val safeFile = ModelCatalog.sanitizeFilename(req.filename)
                val safeProfile = CustomModelProfile.sanitizeProfileId(req.profileId)
                val constraints = buildWorkFallbackConstraints(req.wifiOnly)
                val inputData = if (safeProfile.isNotBlank()) {
                    ModelDownloadWorker.clearUserCancelled(safeFile, safeProfile)
                    ModelDownloadWorker.buildCustomInputData(
                        url = req.url,
                        filename = safeFile,
                        profileId = safeProfile,
                        expectedRole = req.expectedRole,
                    )
                } else {
                    ModelDownloadWorker.clearUserCancelled(safeFile, "")
                    workDataOf(
                        ModelDownloadWorker.KEY_URL to req.url,
                        ModelDownloadWorker.KEY_MIRRORS to req.mirrors.toTypedArray(),
                        ModelDownloadWorker.KEY_FILENAME to safeFile,
                        ModelDownloadWorker.KEY_SIZE_BYTES to req.sizeBytes,
                        ModelDownloadWorker.KEY_SHA256 to req.sha256,
                        ModelDownloadWorker.KEY_EXPECTED_ROLE to req.expectedRole.wire,
                        ModelDownloadWorker.KEY_DEST_SUBDIR to req.destSubdir,
                    )
                }
                val builder = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
                    .setConstraints(constraints)
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .setInputData(inputData)
                    .addTag(ModelRepository.WORK_TAG_MODEL_DL)
                val uniqueName = if (safeProfile.isNotBlank()) {
                    builder.addTag("byom:${safeProfile}:$safeFile")
                    "dl_byom_${safeProfile}_$safeFile"
                } else {
                    builder.addTag("file:$safeFile")
                    "dl_$safeFile"
                }
                WorkManager.getInstance(context).enqueueUniqueWork(
                    uniqueName,
                    ExistingWorkPolicy.KEEP,
                    builder.build(),
                )
                DownloadProgressBus.update(
                    DownloadTransferStatus(
                        filename = safeFile,
                        state = "ENQUEUED",
                        bytesTotal = req.sizeBytes,
                        maxStreams = if (req.sizeBytes == 0L || req.sizeBytes >= 64L * 1024L * 1024L) 8 else 1,
                        backend = "workmanager",
                        profileId = safeProfile,
                    ),
                )
                true
            }.getOrDefault(false)
        }

        private fun submitToJobScheduler(context: Context, req: PendingUidtTransfer): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
            val extras = PersistableBundle().apply {
                putString(ModelDownloadWorker.KEY_URL, req.url)
                putStringArray(ModelDownloadWorker.KEY_MIRRORS, req.mirrors.toTypedArray())
                putString(ModelDownloadWorker.KEY_FILENAME, req.filename)
                putLong(ModelDownloadWorker.KEY_SIZE_BYTES, req.sizeBytes)
                putString(ModelDownloadWorker.KEY_SHA256, req.sha256)
                putString(ModelDownloadWorker.KEY_EXPECTED_ROLE, req.expectedRole.wire)
                if (req.destSubdir.isNotBlank()) {
                    putString(ModelDownloadWorker.KEY_DEST_SUBDIR, req.destSubdir)
                }
            }
            val estDownloadBytes = if (req.sizeBytes > 0L) {
                req.sizeBytes.coerceAtLeast(1024L * 1024L)
            } else {
                64L * 1024L * 1024L
            }
            val info = JobInfo.Builder(req.jobId, ComponentName(context, ModelTransferJobService::class.java))
                .setUserInitiated(true)
                .setRequiredNetwork(buildUidtNetworkRequest(req.wifiOnly))
                .setEstimatedNetworkBytes(estDownloadBytes, 1024L * 1024L)
                .setExtras(extras)
                .build()
            return scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS
        }

        private fun syncActiveSlotsWithScheduler(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val liveIds = runCatching { scheduler.allPendingJobs.map { it.id }.toSet() }.getOrNull() ?: return
            scheduledActiveJobIds.retainAll { it in liveIds }
        }

        internal fun pumpTransferQueueWithHooks(
            queueFile: File?,
            maxConcurrent: Int = MAX_CONCURRENT_TRANSFERS,
            syncActiveSlots: () -> Unit = {},
            submitUidt: (PendingUidtTransfer) -> Boolean,
            fallbackWorkManager: (PendingUidtTransfer) -> Boolean,
            onUnschedulableFailure: (PendingUidtTransfer, String) -> Unit = { req, err ->
                DownloadProgressBus.update(
                    DownloadTransferStatus(
                        filename = req.filename,
                        state = "FAILED",
                        bytesTotal = req.sizeBytes,
                        error = err,
                        backend = "uidt",
                        profileId = req.profileId,
                    ),
                )
            },
        ): QueuePumpSummary {
            var promotedUidt = 0
            var fellBackWorkManager = 0
            var failedPermanent = 0
            val unschedulable = ArrayList<Pair<PendingUidtTransfer, String>>()
            synchronized(queueLock) {
                hydratePendingQueueLocked(queueFile)
                syncActiveSlots()
                while (scheduledActiveJobIds.size < maxConcurrent && pendingTransferQueue.isNotEmpty()) {
                    val next = prioritizePendingTransfers(pendingTransferQueue.values).firstOrNull() ?: break
                    pendingTransferQueue.remove(next.jobId)
                    if (next.jobId in scheduledActiveJobIds) continue
                    val ok = runCatching { submitUidt(next) }.getOrDefault(false)
                    if (ok) {
                        userCancelledJobIds.remove(next.jobId)
                        scheduledActiveJobIds.add(next.jobId)
                        promotedUidt++
                    } else {
                        // NEVER silently drop a queued pack file when UIDT rejects background scheduling
                        // (#223 item 1 P0): hand off immediately to durable WorkManager, or fail explicitly!
                        val wmOk = runCatching { fallbackWorkManager(next) }.getOrDefault(false)
                        if (wmOk) {
                            userCancelledJobIds.remove(next.jobId)
                            fellBackWorkManager++
                        } else {
                            failedPermanent++
                            unschedulable += next to "Background transfer scheduling failed (UIDT & WorkManager unavailable)."
                        }
                    }
                }
                if (queueFile != null) {
                    savePendingQueueAtomic(queueFile, pendingTransferQueue.values)
                }
            }
            for ((req, err) in unschedulable) {
                onUnschedulableFailure(req, err)
            }
            return QueuePumpSummary(
                promotedUidt = promotedUidt,
                fellBackWorkManager = fellBackWorkManager,
                failedPermanent = failedPermanent,
            )
        }

        private fun pumpTransferQueue(context: Context): Int {
            val summary = pumpTransferQueueWithHooks(
                queueFile = pendingQueueFile(context),
                syncActiveSlots = { syncActiveSlotsWithScheduler(context) },
                submitUidt = { req -> submitToJobScheduler(context, req) },
                fallbackWorkManager = { req -> enqueueWorkManagerFallback(context, req) },
            )
            return summary.promotedUidt + summary.fellBackWorkManager
        }

        internal fun onUidtSlotReleased(context: Context, finishedJobId: Int) {
            val queueFile = pendingQueueFile(context)
            synchronized(queueLock) {
                hydratePendingQueueLocked(queueFile)
                scheduledActiveJobIds.remove(finishedJobId)
                pendingTransferQueue.remove(finishedJobId)
                if (queueFile != null) {
                    savePendingQueueAtomic(queueFile, pendingTransferQueue.values)
                }
            }
            pumpTransferQueue(context)
        }

        fun buildTransferMetadata(artifact: ModelArtifact): Map<String, String> = buildMap {
            put(ModelDownloadWorker.KEY_URL, artifact.downloadUrl)
            put(ModelDownloadWorker.KEY_FILENAME, artifact.filename)
            put(ModelDownloadWorker.KEY_SHA256, artifact.sha256)
            put(ModelDownloadWorker.KEY_EXPECTED_ROLE, artifact.role.wire)
            when (artifact.role) {
                ModelRole.IMAGE_PACK -> put(ModelDownloadWorker.KEY_DEST_SUBDIR, ImageModelCatalog.IMAGE_MODELS_SUBDIR)
                ModelRole.AUDIO_PACK -> put(ModelDownloadWorker.KEY_DEST_SUBDIR, AudioModelCatalog.AUDIO_MODELS_SUBDIR)
                else -> Unit
            }
        }

        fun scheduleUserInitiatedTransfer(
            context: Context,
            artifact: ModelArtifact,
            wifiOnly: Boolean = false,
        ): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
            return try {
                context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
                val safeFile = ModelCatalog.sanitizeFilename(artifact.filename)
                val jobId = jobIdFor(safeFile)
                val destSubdir = when (artifact.role) {
                    ModelRole.IMAGE_PACK -> ImageModelCatalog.IMAGE_MODELS_SUBDIR
                    ModelRole.AUDIO_PACK -> AudioModelCatalog.AUDIO_MODELS_SUBDIR
                    else -> ""
                }
                val req = PendingUidtTransfer(
                    jobId = jobId,
                    url = artifact.downloadUrl,
                    mirrors = artifact.mirrors,
                    filename = safeFile,
                    sizeBytes = artifact.sizeBytes,
                    sha256 = artifact.sha256,
                    destSubdir = destSubdir,
                    expectedRole = artifact.role,
                    wifiOnly = wifiOnly,
                    profileId = "",
                    isCorePack = destSubdir.isBlank() && (safeFile in corePackFilenames || artifact.required),
                    enqueuedSeq = enqueueSeqGen.incrementAndGet(),
                )
                val queueFile = pendingQueueFile(context)
                var accepted = false
                synchronized(queueLock) {
                    hydratePendingQueueLocked(queueFile)
                    syncActiveSlotsWithScheduler(context)
                    if (jobId in scheduledActiveJobIds) {
                        accepted = true
                    } else {
                        // Submit directly to JobScheduler while foreground (#223 item 1 P0):
                        // system_server persists ALL pack jobs across :app process death and
                        // background transitions while transferSemaphore(2) caps active HTTP I/O.
                        // If JobScheduler rejects (e.g. backgrounded), return false so
                        // ModelRepository immediately falls back to durable WorkManager.
                        val ok = submitToJobScheduler(context, req)
                        if (ok) {
                            userCancelledJobIds.remove(jobId)
                            pendingTransferQueue.remove(jobId)
                            scheduledActiveJobIds.add(jobId)
                            if (queueFile != null) {
                                savePendingQueueAtomic(queueFile, pendingTransferQueue.values)
                            }
                            accepted = true
                        }
                    }
                }
                if (accepted) {
                    DownloadProgressBus.update(
                        DownloadTransferStatus(
                            filename = artifact.filename,
                            state = "ENQUEUED",
                            bytesTotal = artifact.sizeBytes,
                            maxStreams = if (artifact.sizeBytes >= 64L * 1024L * 1024L) 8 else 1,
                            backend = "uidt",
                        ),
                    )
                }
                accepted
            } catch (_: Throwable) {
                false
            }
        }

        fun scheduleCustomUserInitiatedTransfer(
            context: Context,
            url: String,
            filename: String,
            profileId: String,
            expectedRole: ModelRole,
            wifiOnly: Boolean = false,
        ): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
            val safeFile = ModelCatalog.sanitizeFilename(filename)
            val safeProfile = CustomModelProfile.sanitizeProfileId(profileId)
            if (safeProfile.isBlank()) return false
            return try {
                context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
                val jobId = jobIdFor("${safeProfile}_$safeFile")
                val req = PendingUidtTransfer(
                    jobId = jobId,
                    url = url,
                    mirrors = emptyList(),
                    filename = safeFile,
                    sizeBytes = 0L,
                    sha256 = "",
                    destSubdir = safeProfile,
                    expectedRole = expectedRole,
                    wifiOnly = wifiOnly,
                    profileId = safeProfile,
                    isCorePack = false,
                    enqueuedSeq = enqueueSeqGen.incrementAndGet(),
                )
                val queueFile = pendingQueueFile(context)
                var accepted = false
                synchronized(queueLock) {
                    hydratePendingQueueLocked(queueFile)
                    syncActiveSlotsWithScheduler(context)
                    if (jobId in scheduledActiveJobIds) {
                        accepted = true
                    } else {
                        val ok = submitToJobScheduler(context, req)
                        if (ok) {
                            userCancelledJobIds.remove(jobId)
                            pendingTransferQueue.remove(jobId)
                            scheduledActiveJobIds.add(jobId)
                            if (queueFile != null) {
                                savePendingQueueAtomic(queueFile, pendingTransferQueue.values)
                            }
                            accepted = true
                        }
                    }
                }
                if (accepted) {
                    activeByomProfilesByFilename
                        .computeIfAbsent(safeFile) { ConcurrentHashMap.newKeySet() }
                        .add(safeProfile)
                    DownloadProgressBus.update(
                        DownloadTransferStatus(
                            filename = safeFile,
                            state = "ENQUEUED",
                            bytesTotal = 0L,
                            maxStreams = 8,
                            backend = "uidt",
                            profileId = safeProfile,
                        ),
                    )
                }
                accepted
            } catch (_: Throwable) {
                false
            }
        }

        fun cancelUserInitiatedTransfer(context: Context, filename: String, profileId: String = "") {
            val safeFile = ModelCatalog.sanitizeFilename(filename)
            val safeProfile = CustomModelProfile.sanitizeProfileId(profileId)
            val trackedProfiles = activeByomProfilesByFilename[safeFile]?.toSet().orEmpty()
            val plan = computeCancelPlan(
                filename = safeFile,
                profileId = safeProfile,
                trackedByomProfiles = trackedProfiles,
            )
            if (plan.scopedProfileId.isNotBlank()) {
                activeByomProfilesByFilename[safeFile]?.let { set ->
                    set.remove(plan.scopedProfileId)
                    if (set.isEmpty()) activeByomProfilesByFilename.remove(safeFile, set)
                }
            } else {
                activeByomProfilesByFilename.remove(safeFile)
            }
            plan.jobIdsToCancel.forEach { userCancelledJobIds.add(it) }
            val queueFile = pendingQueueFile(context)
            synchronized(queueLock) {
                hydratePendingQueueLocked(queueFile)
                plan.jobIdsToCancel.forEach { id ->
                    pendingTransferQueue.remove(id)
                    scheduledActiveJobIds.remove(id)
                }
                if (queueFile != null) {
                    savePendingQueueAtomic(queueFile, pendingTransferQueue.values)
                }
            }
            runCatching {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                plan.jobIdsToCancel.forEach { scheduler?.cancel(it) }
            }
            DownloadProgressBus.removeForProfile(safeFile, plan.scopedProfileId)
            pumpTransferQueue(context)
        }
    }
}
