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
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.harmony.qwen4.R
import com.harmony.qwen4.ocr.WaraqaAssetExtractor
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
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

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
        }

        notificationRateLimiter.clearJob(notifId)
        if (result.success) {
            // Strict supplemental SHA-256 gate for official DFlash2 / Vision / Overlay artifacts
            if (isOfficialDownload &&
                (expectedRole == ModelRole.DFLASH2 || expectedRole == ModelRole.VISION || expectedRole == ModelRole.OVERLAY) &&
                !filename.endsWith(".json", ignoreCase = true)
            ) {
                val shaGate = StoragePreflight.verifySupplementalArtifactStrict(
                    filename = filename,
                    role = expectedRole,
                    expectedSha256 = expectedSha,
                    actualSha256 = result.sha256,
                    requirePinnedHash = expectedRole == ModelRole.DFLASH2 || expectedSha.isNotBlank(),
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
                DownloadProgressBus.update(
                    DownloadTransferStatus(
                        filename = filename,
                        state = "CANCELLED",
                        backend = "workmanager",
                        profileId = byomProfileId,
                    ),
                )
                Result.retry()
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

        fun notifIdFor(filename: String, profileId: String = ""): Int {
            val key = if (profileId.isNotBlank()) "${profileId}_$filename" else filename
            return (key.hashCode() and 0x7FFF) + 5200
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
            return lower.endsWith(".json") || (sizeBytes in 1L..SMALL_COMPANION_MAX_BYTES && lower.endsWith(".json"))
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
                    } else if (!fileName.endsWith(".q4aud", ignoreCase = true)) {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = false,
                            errorMessage = "Audio pack must use .q4aud or .q4st container extension: $fileName",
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
                    if (fileName.endsWith(".q4vo", ignoreCase = true) || fileName.endsWith(".q4vlocr", ignoreCase = true)) {
                        if (magic == HarmonyBinaryValidator.MAGIC_Q4VO) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.OCR_PACK,
                                magicTag = "Q4VO",
                                badgeLabel = "Q4VO Vision-Language OCR Pack",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4VO OCR container header in $fileName",
                            )
                        }
                    } else if (!fileName.endsWith(".q4ocr", ignoreCase = true)) {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = false,
                            errorMessage = "OCR pack must use .q4vo, .q4vlocr, or .q4ocr container extension: $fileName",
                        )
                    } else {
                        val ok = WaraqaAssetExtractor.hasQ4OcrMagic(prefix, prefix.size)
                        if (ok) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.OCR_PACK,
                                magicTag = WaraqaAssetExtractor.Q4OCR_MAGIC_PREFIX,
                                badgeLabel = "Q4OCR Pack",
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
                    if (!fileName.endsWith(".q4rf", ignoreCase = true) || magic == HarmonyBinaryValidator.MAGIC_GGUF) {
                        HarmonyBinaryValidator.ValidationResult(
                            valid = false,
                            errorMessage = "Invalid Reflex (.q4rf) artifact header or extension: $fileName",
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
                        if (magic == HarmonyBinaryValidator.MAGIC_Q4EP) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.PROFILE,
                                magicTag = "Q4EP",
                                badgeLabel = "Q4EP Expert Permutation (.q4ep)",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4EP expert permutation header in $fileName",
                            )
                        }
                    } else if (fileName.endsWith(".q4p", ignoreCase = true)) {
                        if (magic == HarmonyBinaryValidator.MAGIC_Q4PR) {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = true,
                                detectedRole = ModelRole.PROFILE,
                                magicTag = "Q4PR",
                                badgeLabel = "Q4PR Routing Profile (.q4p)",
                            )
                        } else {
                            HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = "Invalid Q4PR expert routing profile header in $fileName",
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
        ): Notification {
            val speedMb = bytesPerSec / (1024.0 * 1024.0)
            val streamTag = if (maxStreams > 1) " • $activeStreams/$maxStreams streams" else ""
            val contentText = if (done) {
                DOWNLOAD_DONE_CONTENT_TEXT
            } else if (speedMb > 0.05) {
                String.format("%d%% • %.1f MB/s%s", percent, speedMb, streamTag)
            } else {
                "$percent%$streamTag"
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
                .setContentTitle(if (done) "Downloaded $filename" else "Downloading $filename")
                .setContentText(contentText)
                .setOnlyAlertOnce(true)
                .setOngoing(!done)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setProgress(100, percent, !done && percent == 0)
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

        ModelDownloadWorker.ensureDownloadChannel(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val initNotif = ModelDownloadWorker.buildDownloadNotification(
                context = this,
                filename = filename,
                percent = 0,
                bytesPerSec = 0L,
                activeStreams = 1,
                maxStreams = if (expectedSize >= 64L * 1024L * 1024L) 8 else 1,
                done = false,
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
                            isCancelled = { stoppedFlag.get() || !coroutineContext.isActive },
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
                        if (isOfficialDownload &&
                            (expectedRole == ModelRole.DFLASH2 || expectedRole == ModelRole.VISION || expectedRole == ModelRole.OVERLAY) &&
                            !filename.endsWith(".json", ignoreCase = true)
                        ) {
                            val shaGate = StoragePreflight.verifySupplementalArtifactStrict(
                                filename = filename,
                                role = expectedRole,
                                expectedSha256 = expectedSha,
                                actualSha256 = res.sha256,
                                requirePinnedHash = expectedRole == ModelRole.DFLASH2 || expectedSha.isNotBlank(),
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
        }
        if (filename.isNotBlank()) {
            ModelDownloadWorker.notificationRateLimiter.clearJob(ModelDownloadWorker.notifIdFor(filename, byomProfileId))
            if (cancelledByApp) {
                DownloadProgressBus.remove(filename)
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

    companion object {
        const val MAX_CONCURRENT_TRANSFERS: Int = 2
        const val MAX_UIDT_TRANSIENT_RETRIES: Int = 3
        internal val transferSemaphore: Semaphore = Semaphore(MAX_CONCURRENT_TRANSFERS)
        internal val userCancelledJobIds: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        internal val activeByomProfilesByFilename = ConcurrentHashMap<String, MutableSet<String>>()
        internal val transientRetryCounts = ConcurrentHashMap<Int, Int>()
        internal val activeJobNetworks = ConcurrentHashMap<Int, android.net.Network>()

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

        fun jobIdFor(filename: String): Int = 7100 + (ModelCatalog.sanitizeFilename(filename).hashCode() and 0x3FF)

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
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
                val jobId = jobIdFor(artifact.filename)
                val extras = PersistableBundle().apply {
                    putString(ModelDownloadWorker.KEY_URL, artifact.downloadUrl)
                    putStringArray(ModelDownloadWorker.KEY_MIRRORS, artifact.mirrors.toTypedArray())
                    putString(ModelDownloadWorker.KEY_FILENAME, artifact.filename)
                    putLong(ModelDownloadWorker.KEY_SIZE_BYTES, artifact.sizeBytes)
                    putString(ModelDownloadWorker.KEY_SHA256, artifact.sha256)
                    putString(ModelDownloadWorker.KEY_EXPECTED_ROLE, artifact.role.wire)
                    when (artifact.role) {
                        ModelRole.IMAGE_PACK -> putString(ModelDownloadWorker.KEY_DEST_SUBDIR, ImageModelCatalog.IMAGE_MODELS_SUBDIR)
                        ModelRole.AUDIO_PACK -> putString(ModelDownloadWorker.KEY_DEST_SUBDIR, AudioModelCatalog.AUDIO_MODELS_SUBDIR)
                        else -> Unit
                    }
                }
                val netReqBuilder = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (wifiOnly) {
                    netReqBuilder.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                }
                val info = JobInfo.Builder(jobId, ComponentName(context, ModelTransferJobService::class.java))
                    .setUserInitiated(true)
                    .setRequiredNetwork(netReqBuilder.build())
                    .setEstimatedNetworkBytes(artifact.sizeBytes.coerceAtLeast(1024L * 1024L), 1024L * 1024L)
                    .setExtras(extras)
                    .build()
                val ok = scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS
                if (ok) {
                    userCancelledJobIds.remove(jobId)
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
                ok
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
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
                val jobId = jobIdFor("${safeProfile}_$safeFile")
                val extras = PersistableBundle().apply {
                    putString(ModelDownloadWorker.KEY_URL, url)
                    putStringArray(ModelDownloadWorker.KEY_MIRRORS, emptyArray())
                    putString(ModelDownloadWorker.KEY_FILENAME, safeFile)
                    putLong(ModelDownloadWorker.KEY_SIZE_BYTES, 0L)
                    putString(ModelDownloadWorker.KEY_SHA256, "")
                    putString(ModelDownloadWorker.KEY_DEST_SUBDIR, safeProfile)
                    putString(ModelDownloadWorker.KEY_EXPECTED_ROLE, expectedRole.wire)
                }
                val netReqBuilder = NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (wifiOnly) {
                    netReqBuilder.addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                }
                val info = JobInfo.Builder(jobId, ComponentName(context, ModelTransferJobService::class.java))
                    .setUserInitiated(true)
                    .setRequiredNetwork(netReqBuilder.build())
                    .setEstimatedNetworkBytes(64L * 1024L * 1024L, 1024L * 1024L)
                    .setExtras(extras)
                    .build()
                val ok = scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS
                if (ok) {
                    userCancelledJobIds.remove(jobId)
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
                ok
            } catch (_: Throwable) {
                false
            }
        }

        fun cancelUserInitiatedTransfer(context: Context, filename: String, profileId: String = "") {
            val safeFile = ModelCatalog.sanitizeFilename(filename)
            val safeProfile = CustomModelProfile.sanitizeProfileId(profileId)
            val idsToCancel = linkedSetOf<Int>()
            idsToCancel += jobIdFor(safeFile)
            if (safeProfile.isNotBlank()) {
                idsToCancel += jobIdFor("${safeProfile}_$safeFile")
            }
            activeByomProfilesByFilename[safeFile]?.forEach { trackedProfile ->
                idsToCancel += jobIdFor("${trackedProfile}_$safeFile")
            }
            if (safeProfile.isNotBlank()) {
                activeByomProfilesByFilename[safeFile]?.remove(safeProfile)
            } else {
                activeByomProfilesByFilename.remove(safeFile)
            }
            idsToCancel.forEach { userCancelledJobIds.add(it) }
            runCatching {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
                idsToCancel.forEach { scheduler?.cancel(it) }
            }
            DownloadProgressBus.remove(safeFile)
        }
    }
}
