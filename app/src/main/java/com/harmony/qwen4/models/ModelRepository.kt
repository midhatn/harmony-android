// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.models

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import androidx.compose.runtime.Immutable
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.engine.AceGspVerifier
import com.harmony.qwen4.engine.HarmonyEngineService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class LocalModelFile(
    val file: File,
    val role: ModelRole,
    val sizeBytes: Long,
    val isPartial: Boolean = false,
)

@Immutable
data class PrefixCacheSummary(
    val dirPath: String,
    val fileCount: Int,
    val totalBytes: Long,
)

data class PausedResumableDownload(
    val filename: String,
    val partFile: File,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val artifact: ModelArtifact?,
)

@Immutable
data class StorageSummary(
    val modelsDirPath: String,
    val usedBytes: Long,
    val freeBytes: Long,
    val totalBytes: Long,
    val orphanTempBytes: Long = 0L,
    val orphanTempCount: Int = 0,
) {
    fun hasRoomFor(requiredBytes: Long, safetyFloorBytes: Long = ModelRepository.STORAGE_SAFETY_FLOOR_BYTES): Boolean {
        if (freeBytes <= 0L) {
            // Fail closed when real StatFs reports 0 free bytes on a non-zero partition;
            // only fall back open when (freeBytes == 0 && totalBytes == 0) indicates unavailable StatFs.
            return totalBytes <= 0L
        }
        return freeBytes >= requiredBytes.coerceAtLeast(0L) + safetyFloorBytes
    }
}

/**
 * Manages Harmony model files inside native F2FS (`context.noBackupFilesDir/models/`),
 * fetches remote `manifest.json` (falling back to `manifests/SHA256SUMS.json`) strictly from
 * `MidhatN/Harmony-v4`, routes API 34+ downloads primarily through `ModelTransferJobService`
 * (UIDT) with API 31–33 `WorkManager` `setForeground()` fallback, and manages SAF import &
 * orphan cleanup.
 */
class ModelRepository(private val context: Context) {

    private val startupLicenseCleanupDone = java.util.concurrent.atomic.AtomicBoolean(false)

    val modelsDir: File
        get() = File(context.noBackupFilesDir, "models").apply { mkdirs() }

    private val customModelsMigrated = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Stores BYOM custom weight packs under `noBackupFilesDir/custom_models/` so Android 12+
     * D2D `<device-transfer>` never attempts to migrate multi-GB weights. Performs a one-time
     * best-effort move of any legacy `filesDir/custom_models/` subdirectories (#367: zero repeated
     * filesystem I/O on subsequent accesses).
     */
    val customModelsRootDir: File by lazy {
        val target = File(context.noBackupFilesDir, "custom_models").apply { mkdirs() }
        if (customModelsMigrated.compareAndSet(false, true)) {
            val legacy = File(context.filesDir, "custom_models")
            if (legacy.isDirectory) {
                legacy.listFiles()?.forEach { child ->
                    val dest = File(target, child.name)
                    if (!dest.exists()) {
                        runCatching { child.renameTo(dest) }
                    }
                }
                if (legacy.listFiles()?.isEmpty() == true) {
                    runCatching { legacy.delete() }
                }
            }
        }
        target
    }

    /**
     * Android 16 background-safe `.q4state` v2 SSD prefix tree cache directory
     * (`<noBackupFilesDir>/q4pc_v2`, immune to OS `cacheDir` wipes, zero Cloud Backup).
     * Intentionally lazy (does NOT create directories on disk unless explicitly written).
     */
    val stateCacheDir: File
        get() = Q4pcCacheManager.canonicalCacheDir(context)

    fun customProfileDir(profileId: String): File {
        val safeId = CustomModelProfile.sanitizeProfileId(profileId).ifBlank { CustomModelProfile.newProfileId() }
        return File(customModelsRootDir, safeId).apply { mkdirs() }
    }

    internal val httpClient: OkHttpClient by lazy {
        HarmonyApiClient.sharedBaseOkHttpClient.newBuilder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .dns(ResumableHttpDownloader.buildValidatedDns(network = null, allowLoopback = false))
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    suspend fun fetchRemoteCatalog(): Pair<List<ModelArtifact>, String?> = withContext(Dispatchers.IO) {
        try {
            // Dual-repo allowlist resolution: try Harmony v5.0 hub first, seamlessly falling back
            // to immutable read-only MidhatN/Harmony-v4 (zero lockout for existing v4.2.2 users).
            val candidates = listOf(
                ModelCatalog.V5_MANIFEST_URL to ModelCatalog.HF_V5_REPO_ID,
                ModelCatalog.V5_SHA256SUMS_URL to ModelCatalog.HF_V5_REPO_ID,
                ModelCatalog.MANIFEST_URL to ModelCatalog.HF_V4_LEGACY_REPO_ID,
                ModelCatalog.SHA256SUMS_URL to ModelCatalog.HF_V4_LEGACY_REPO_ID,
            )
            var lastCode = 0
            val currentJob = currentCoroutineContext().job
            for ((manifestUrl, fallbackRepo) in candidates) {
                if (!ModelCatalog.isAllowedDownloadUrl(manifestUrl)) continue
                val activeCall = AtomicReference<Call?>(null)
                val cancelHandle = currentJob.invokeOnCompletion { cause ->
                    if (cause != null) activeCall.get()?.cancel()
                }
                try {
                    val (code, body) = fetchManifestBodyWithValidatedRedirects(
                        client = httpClient,
                        initialUrl = manifestUrl,
                        maxBytes = MAX_MANIFEST_BODY_BYTES,
                        allowLoopback = false,
                        onCallCreated = { call ->
                            activeCall.set(call)
                            if (!currentJob.isActive) call.cancel()
                        },
                    )
                    if (code in 200..299 && !body.isNullOrBlank()) {
                        val parsed = ModelCatalog.parseManifestJson(body, fallbackHfRepoId = fallbackRepo)
                        if (parsed.isNotEmpty()) {
                            return@withContext parsed to null
                        }
                    } else if (code != 0) {
                        lastCode = code
                    }
                } finally {
                    cancelHandle.dispose()
                }
            }
            val detail = when {
                lastCode > 0 -> "Manifest HTTP $lastCode"
                lastCode == -1 -> "Blocked unsafe manifest redirect"
                else -> "Empty manifest"
            }
            ModelCatalog.defaultArtifacts to "$detail; using built-in catalog."
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            ModelCatalog.defaultArtifacts to "Offline or unreachable (${t.message ?: "network"}); using built-in catalog."
        }
    }

    /**
     * Fetches and fail-closed validates `MidhatN/Harmony-v5/harmony_v5_core_pack.json`
     * (`harmony_core_pack_manifest_v2`), returning `null` if offline, 404, or incompatible with
     * this APK's `min_engine_version` / `format_features` so callers keep the live fallback.
     */
    suspend fun fetchV5CorePackManifest(): HarmonyCorePackSpec? = withContext(Dispatchers.IO) {
        try {
            val manifestUrl = HarmonyPackCatalog.V5_TARGET_MANIFEST_URL
            if (!ModelCatalog.isAllowedDownloadUrl(manifestUrl)) return@withContext null
            val currentJob = currentCoroutineContext().job
            val activeCall = AtomicReference<Call?>(null)
            val cancelHandle = currentJob.invokeOnCompletion { cause ->
                if (cause != null) activeCall.get()?.cancel()
            }
            try {
                val (code, body) = fetchManifestBodyWithValidatedRedirects(
                    client = httpClient,
                    initialUrl = manifestUrl,
                    maxBytes = MAX_MANIFEST_BODY_BYTES,
                    allowLoopback = false,
                    onCallCreated = { call ->
                        activeCall.set(call)
                        if (!currentJob.isActive) call.cancel()
                    },
                )
                if (code !in 200..299 || body.isNullOrBlank()) return@withContext null
                HarmonyPackCatalog.parseCorePackManifestJson(body)?.takeIf { it.isLiveDownloadable }
            } finally {
                cancelHandle.dispose()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Auto-removes legacy OpenRAIL-M (`supertonic3_q8.q4aud`, `BIGSCIENCE_OPEN_RAIL_M.txt`) and
     * WIDER-FACE (`yunet_q8.q4aud`) weights on v5.0 startup and upgrade flows.
     */
    fun runV5LicenseCleanup(): LegacyLicenseCleanupReport {
        val audioDir = File(context.noBackupFilesDir, AudioModelCatalog.AUDIO_MODELS_SUBDIR)
        return StoragePreflight.purgeLegacyForbiddenLicenseArtifacts(
            modelsRootDir = modelsDir,
            audioSubdir = audioDir,
            extraWritableDirs = listOf(context.filesDir, context.noBackupFilesDir),
        )
    }

    fun planV4ToV5Upgrade(
        targetSpec: HarmonyCorePackSpec,
        activeFilenames: Set<String> = emptySet(),
    ): V4ToV5UpgradePlan {
        val summary = getStorageSummary(activeFilenames)
        return StoragePreflight.planV4ToV5Upgrade(
            localFiles = listLocalFiles(),
            targetV5Artifacts = targetSpec.toModelArtifacts(),
            availableBytes = summary.freeBytes,
            replacesLegacyFiles = targetSpec.replacesLegacyFiles,
        )
    }

    fun commitAtomicV4ToV5Reclaim(targetSpec: HarmonyCorePackSpec): V4ToV5ReclaimResult {
        val audioDir = File(context.noBackupFilesDir, AudioModelCatalog.AUDIO_MODELS_SUBDIR)
        return StoragePreflight.commitAtomicV4ToV5Reclaim(
            modelsRootDir = modelsDir,
            audioSubdir = audioDir,
            targetV5Artifacts = targetSpec.toModelArtifacts(),
            replacesLegacyFiles = targetSpec.replacesLegacyFiles,
        )
    }

    fun listLocalFiles(extraExternalDir: String = ""): List<LocalModelFile> {
        if (startupLicenseCleanupDone.compareAndSet(false, true)) {
            val report = runCatching { runV5LicenseCleanup() }.getOrNull()
            if (report != null && report.deletedFilenames.isNotEmpty()) {
                runCatching {
                    android.util.Log.i(
                        "HarmonyV5Upgrade",
                        "Auto-purged ${report.deletedFilenames.size} legacy forbidden-license artifact(s) (${report.freedBytes} B): ${report.deletedFilenames.joinToString(", ")}",
                    )
                }
            }
        }
        val imageDir = File(context.noBackupFilesDir, ImageModelCatalog.IMAGE_MODELS_SUBDIR)
        val audioDir = File(context.noBackupFilesDir, AudioModelCatalog.AUDIO_MODELS_SUBDIR)
        val extraDir = if (BuildConfig.ALLOW_SIDELOAD_EXTERNAL_STORAGE && extraExternalDir.isNotBlank()) {
            val (validPath, _) = validateExternalScanDir(extraExternalDir)
            if (validPath) File(extraExternalDir) else null
        } else {
            null
        }
        return scanLocalModelFiles(
            modelsRootDir = modelsDir,
            imageSubdir = imageDir,
            audioSubdir = audioDir,
            extraExternalDir = extraDir,
        )
    }

    /**
     * Lists genuinely orphaned temporary files across `models/`, `models/image/`, `models/audio/`,
     * and `custom_models/`. By default (`includePausedResumable = false`), valid paused resumable
     * downloads (`.part` + `.part.meta` with resumable chunk metadata) are EXCLUDED so 1-tap
     * `Clean Temp` never silently destroys gigabytes of paused download progress.
     */
    fun listOrphanTempFiles(
        activeFilenames: Set<String> = emptySet(),
        includePausedResumable: Boolean = false,
    ): List<File> {
        val imageDir = File(context.noBackupFilesDir, ImageModelCatalog.IMAGE_MODELS_SUBDIR)
        val audioDir = File(context.noBackupFilesDir, AudioModelCatalog.AUDIO_MODELS_SUBDIR)
        return scanOrphanTempFiles(
            dirs = listOf(modelsDir, imageDir, audioDir, customModelsRootDir),
            activeFilenames = activeFilenames,
            includePausedResumable = includePausedResumable,
        )
    }

    fun cleanOrphanTempFiles(
        activeFilenames: Set<String> = emptySet(),
        includePausedResumable: Boolean = false,
    ): Pair<Int, Long> {
        val licenseCleanup = runV5LicenseCleanup()
        val orphans = listOrphanTempFiles(activeFilenames, includePausedResumable = includePausedResumable)
        var count = licenseCleanup.deletedFilenames.size
        var freed = licenseCleanup.freedBytes
        for (f in orphans) {
            val sz = if (f.name.endsWith(".part")) {
                ResumableHttpDownloader.estimateDownloadedBytes(f)
            } else {
                f.length().coerceAtLeast(0L)
            }
            if (f.delete()) {
                count++
                freed += sz
            }
        }
        return count to freed
    }

    /**
     * Reconciles persisted `.part` / `.part.meta` files across `models/`, `models/image/`, and
     * `models/audio/` after app restart or device reboot, reporting accurate completed bytes
     * (never sparse pre-allocated logical lengths) so the user can resume in 1 tap.
     */
    fun listPausedResumableDownloads(
        catalog: List<ModelArtifact>,
        activeFilenames: Set<String> = emptySet(),
    ): List<PausedResumableDownload> {
        val imageDir = File(context.noBackupFilesDir, ImageModelCatalog.IMAGE_MODELS_SUBDIR)
        val audioDir = File(context.noBackupFilesDir, AudioModelCatalog.AUDIO_MODELS_SUBDIR)
        return scanPausedResumableDownloads(
            dirs = listOf(modelsDir, imageDir, audioDir),
            catalog = catalog,
            activeFilenames = activeFilenames,
        )
    }

    /**
     * Queries true allocatable space via Android `StorageManager.getAllocatableBytes(uuid)`
     * (accounting for reclaimable OS caches), falling back cleanly to `StatFs`, while summing
     * true downloaded bytes across `models/`, `models/image/`, `models/audio/`, and
     * `custom_models/` (never overcounting sparse pre-allocated `.part` files).
     */
    fun getStorageSummary(activeFilenames: Set<String> = emptySet()): StorageSummary {
        val dir = modelsDir
        val imageDir = File(context.noBackupFilesDir, ImageModelCatalog.IMAGE_MODELS_SUBDIR)
        val audioDir = File(context.noBackupFilesDir, AudioModelCatalog.AUDIO_MODELS_SUBDIR)
        val used = computeModelStorageUsedBytes(dir, imageDir, audioDir, customModelsRootDir)
        val orphans = listOrphanTempFiles(activeFilenames)
        val orphanBytes = orphans.sumOf { f ->
            if (f.name.endsWith(".part")) {
                ResumableHttpDownloader.estimateDownloadedBytes(f)
            } else {
                f.length().coerceAtLeast(0L)
            }
        }

        var allocatable = -1L
        runCatching {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            if (sm != null) {
                val uuid = sm.getUuidForPath(dir)
                allocatable = sm.getAllocatableBytes(uuid)
            }
        }

        return try {
            val sf = StatFs(dir.absolutePath)
            val free = if (allocatable > 0L) maxOf(allocatable, sf.availableBytes) else sf.availableBytes
            StorageSummary(
                modelsDirPath = dir.absolutePath,
                usedBytes = used,
                freeBytes = free,
                totalBytes = sf.totalBytes,
                orphanTempBytes = orphanBytes,
                orphanTempCount = orphans.size,
            )
        } catch (_: Throwable) {
            StorageSummary(dir.absolutePath, used, allocatable.coerceAtLeast(0L), 0L, orphanBytes, orphans.size)
        }
    }

    /**
     * Sorts an entire pack download batch by priority BEFORE scheduling (#223 item 1 P0):
     * expands missing companion manifests (`.q4sc.json`, `.q4img.json`, `.q4aud.json`),
     * deduplicates by sanitized filename, puts small files (`<= 64 MiB`) and Core AI files
     * ahead of multi-GB blobs, and schedules every prioritized job while foreground so
     * Android 14–16 `JobScheduler` persists all pack transfers durably (falling back cleanly
     * to WorkManager per item if UIDT is unavailable).
     */
    fun enqueueDownloadBatch(
        artifacts: List<ModelArtifact>,
        preferUidt: Boolean = true,
        wifiOnly: Boolean = false,
    ): List<String> {
        if (artifacts.isEmpty()) return emptyList()
        val expanded = ArrayList<ModelArtifact>(artifacts.size * 2)
        for (art in artifacts) {
            if (!ModelCatalog.isAllowedDownloadUrl(art.downloadUrl)) {
                throw IllegalArgumentException("Untrusted URL rejected: ${art.downloadUrl}")
            }
            art.companionArtifact?.let { comp ->
                val compDir = when (comp.role) {
                    ModelRole.IMAGE_PACK -> ImageModelCatalog.imageModelsDir(context)
                    ModelRole.AUDIO_PACK -> AudioModelCatalog.audioModelsDir(context).apply { mkdirs() }
                    else -> modelsDir
                }
                val compDest = File(compDir, comp.filename)
                if ((!compDest.isFile || compDest.length() <= 0L) && ModelCatalog.isAllowedDownloadUrl(comp.downloadUrl)) {
                    expanded += comp
                }
            }
            expanded += art
        }
        val ordered = prioritizeArtifactsForBatch(expanded)
        return ordered.map { art ->
            enqueueSingleDownload(art, preferUidt = preferUidt, wifiOnly = wifiOnly)
        }
    }

    /**
     * Schedules download using Android 14–16 User-Initiated Data Transfer (`ModelTransferJobService`)
     * as PRIMARY on API 34+ (zero 10-minute WorkManager timeout, zero 6-hour `dataSync` cliff!),
     * with `WorkManager` `setForeground()` fallback on API 31–33.
     */
    fun enqueueDownload(
        artifact: ModelArtifact,
        preferUidt: Boolean = true,
        wifiOnly: Boolean = false,
    ): String {
        if (!ModelCatalog.isAllowedDownloadUrl(artifact.downloadUrl)) {
            throw IllegalArgumentException("Untrusted URL rejected: ${artifact.downloadUrl}")
        }
        // Automatically enqueue companion manifest (e.g. .q4sc.json, .q4img.json, .q4aud.json)
        // in the exact subdirectory matching its preserved parent role when missing.
        artifact.companionArtifact?.let { comp ->
            val compDir = when (comp.role) {
                ModelRole.IMAGE_PACK -> ImageModelCatalog.imageModelsDir(context)
                ModelRole.AUDIO_PACK -> AudioModelCatalog.audioModelsDir(context).apply { mkdirs() }
                else -> modelsDir
            }
            val compDest = File(compDir, comp.filename)
            if ((!compDest.isFile || compDest.length() <= 0L) && ModelCatalog.isAllowedDownloadUrl(comp.downloadUrl)) {
                enqueueSingleDownload(comp, preferUidt = preferUidt, wifiOnly = wifiOnly)
            }
        }
        return enqueueSingleDownload(artifact, preferUidt = preferUidt, wifiOnly = wifiOnly)
    }

    private fun enqueueSingleDownload(
        artifact: ModelArtifact,
        preferUidt: Boolean,
        wifiOnly: Boolean,
    ): String {
        ModelDownloadWorker.clearUserCancelled(artifact.filename)
        if (preferUidt && ModelTransferJobService.scheduleUserInitiatedTransfer(context, artifact, wifiOnly = wifiOnly)) {
            return "uidt:${artifact.filename}"
        }
        val constraints = buildWorkDownloadConstraints(wifiOnly)
        val req = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
            .setConstraints(constraints)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(ModelDownloadWorker.buildInputData(artifact))
            .addTag(WORK_TAG_MODEL_DL)
            .addTag("file:${artifact.filename}")
            .build()
        val uniqueName = "dl_${artifact.filename}"
        WorkManager.getInstance(context).enqueueUniqueWork(uniqueName, ExistingWorkPolicy.KEEP, req)
        DownloadProgressBus.update(
            DownloadTransferStatus(
                filename = artifact.filename,
                state = "ENQUEUED",
                bytesTotal = artifact.sizeBytes,
                maxStreams = if (artifact.sizeBytes >= 64L * 1024L * 1024L) 8 else 1,
                backend = "workmanager",
            ),
        )
        return uniqueName
    }

    fun cancelDownload(filename: String, profileId: String = "") {
        val safeFile = ModelCatalog.sanitizeFilename(filename)
        val safeProfile = CustomModelProfile.sanitizeProfileId(profileId)
        ModelDownloadWorker.markUserCancelled(safeFile, safeProfile)
        ModelTransferJobService.cancelUserInitiatedTransfer(context, safeFile, profileId = safeProfile)
        val wm = WorkManager.getInstance(context)
        if (safeProfile.isNotBlank()) {
            // Profile-scoped BYOM cancel MUST NOT kill official catalog downloads sharing the same filename (#209).
            wm.cancelUniqueWork("dl_byom_${safeProfile}_$safeFile")
            wm.cancelAllWorkByTag("byom:${safeProfile}:$safeFile")
        } else {
            wm.cancelUniqueWork("dl_$safeFile")
            wm.cancelAllWorkByTag("file:$safeFile")
        }
        DownloadProgressBus.removeForProfile(safeFile, safeProfile)
    }

    private fun buildWorkDownloadConstraints(wifiOnly: Boolean): Constraints {
        if (!wifiOnly) {
            return Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
        }
        return Constraints.Builder()
            .setRequiredNetworkRequest(
                ModelTransferJobService.buildUidtNetworkRequest(wifiOnly = true),
                NetworkType.CONNECTED,
            )
            .build()
    }

    /**
     * Safely removes an installed official [ImageModelPack] from `noBackupFilesDir/models/image/`,
     * preserving any shared files (such as `qwen_wan_vae_bf16.q4img`) still needed by another
     * installed pack in [otherInstalledPackIds].
     */
    fun deleteImagePackFiles(
        pack: ImageModelPack,
        otherInstalledPackIds: Set<String> = emptySet(),
    ): Pair<Int, Long> {
        val imageDir = ImageModelCatalog.imageModelsDir(context)
        val keepNames = buildSet {
            for (otherId in otherInstalledPackIds) {
                if (otherId == pack.id) continue
                ImageModelCatalog.packById(otherId)?.let { addAll(ImageModelCatalog.allKnownFilenamesForPack(it)) }
            }
        }
        val candidates = ImageModelCatalog.allKnownFilenamesForPack(pack) - keepNames
        var removed = 0
        var freed = 0L
        for (fname in candidates) {
            val f = File(imageDir, fname)
            if (f.isFile) {
                val sz = f.length()
                if (f.delete()) {
                    removed++
                    freed += sz
                }
            }
            // Also clean any companion manifest (.json) and leftover .part / .part.meta for this pack file
            for (suffix in listOf(".json", ".part", ".part.meta")) {
                val pf = File(imageDir, "$fname$suffix")
                if (pf.isFile) {
                    freed += pf.length()
                    pf.delete()
                }
            }
        }
        return removed to freed
    }

    /**
     * Safely removes the optional 1-click Voice Pack (`noBackupFilesDir/models/audio/`:
     * Cohere Transcribe 2.0 2B ASR + Supertonic-3 Q8 TTS + Smart Turn v3.2 + any legacy
     * installed voice files and companion/partial temp files) cleanly in one atomic operation.
     */
    fun deleteVoicePackFiles(): Pair<Int, Long> {
        val audioDir = AudioModelCatalog.audioModelsDir(context)
        if (!audioDir.isDirectory) return 0 to 0L
        var removed = 0
        var freed = 0L
        val targetNames = (
            AudioModelCatalog.VOICE_PACK_ARTIFACTS.map { it.filename } +
                AudioModelCatalog.ALL_KNOWN_PACKS.map { it.filename } +
                listOf(AudioModelCatalog.LEGACY_SMART_TURN_V3_FILENAME)
            ).distinct()
        for (fname in targetNames) {
            val f = File(audioDir, fname)
            if (f.isFile) {
                val sz = f.length()
                if (f.delete()) {
                    removed++
                    freed += sz
                }
            }
            for (suffix in listOf(".json", ".manifest.json", ".part", ".part.meta")) {
                val pf = File(audioDir, "$fname$suffix")
                if (pf.isFile) {
                    freed += pf.length()
                    pf.delete()
                }
            }
        }
        AudioModelCatalog.clearSha256Cache()
        return removed to freed
    }

    /**
     * Safely removes all Core AI Pack files (Pack #1: LLM trunk, Engram, Vision, Arabic OCR,
     * DFlash2 drafter, tokenizer & runtime companions) from `noBackupFilesDir/models/`,
     * leaving optional Image Generation (`models/image/`) and Voice (`models/audio/`) untouched.
     */
    fun deleteCorePackFiles(
        catalog: List<ModelArtifact> = ModelCatalog.defaultArtifacts,
        v7CorePackOverride: HarmonyCorePackSpec? = null,
    ): Pair<Int, Long> {
        val dir = modelsDir
        val baseCoreArtifacts = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.CORE_AI, catalog)
        val overrideCoreArtifacts = if (v7CorePackOverride != null) {
            HarmonyPackCatalog.resolvePackArtifacts(
                HarmonyPackId.CORE_AI,
                catalog,
                v7CorePackOverride = v7CorePackOverride,
            )
        } else {
            emptyList()
        }
        val coreArtifacts = (baseCoreArtifacts + overrideCoreArtifacts).distinctBy {
            "${it.filename.lowercase(Locale.ROOT)}|${it.companionFilename.lowercase(Locale.ROOT)}"
        }
        var removed = 0
        var freed = 0L
        for (art in coreArtifacts) {
            val filenamesToDelete = buildList {
                add(art.filename)
                if (art.companionFilename.isNotBlank()) add(art.companionFilename)
            }.distinct()
            for (fname in filenamesToDelete) {
                val target = File(dir, fname)
                if (target.isFile && isContainedPath(dir, target, allowEqualRoot = false)) {
                    val sz = target.length()
                    if (deleteLocalFile(target)) {
                        removed++
                        freed += sz
                    }
                }
                for (suffix in listOf(".json", ".part", ".part.meta")) {
                    val pf = File(dir, "$fname$suffix")
                    if (pf.isFile && isContainedPath(dir, pf, allowEqualRoot = false)) {
                        freed += pf.length()
                        pf.delete()
                    }
                }
            }
        }
        return removed to freed
    }

    /**
     * Enqueues a user-initiated BYOM custom model download into `filesDir/custom_models/<profileId>/`
     * reusing the 8-stream resumable HTTPS downloader (UIDT primary, WorkManager fallback) and
     * enforcing post-download magic-byte validation (`HarmonyBinaryValidator`).
     */
    fun enqueueCustomModelDownload(
        url: String,
        profileId: String,
        expectedRole: ModelRole,
        preferUidt: Boolean = true,
        wifiOnly: Boolean = false,
    ): Result<File> {
        val (err, safeName) = CustomModelProfile.validateCustomDownloadUrl(url, expectedRole)
        if (err != null) {
            return Result.failure(IllegalArgumentException(err))
        }
        val safeProfile = CustomModelProfile.sanitizeProfileId(profileId)
        if (safeProfile.isBlank()) {
            return Result.failure(IllegalArgumentException("Invalid custom profile ID."))
        }
        val destDir = customProfileDir(safeProfile)
        val destFile = File(destDir, safeName)
        ModelDownloadWorker.clearUserCancelled(safeName, safeProfile)
        if (preferUidt && ModelTransferJobService.scheduleCustomUserInitiatedTransfer(
                context = context,
                url = url.trim(),
                filename = safeName,
                profileId = safeProfile,
                expectedRole = expectedRole,
                wifiOnly = wifiOnly,
            )
        ) {
            return Result.success(destFile)
        }
        val constraints = buildWorkDownloadConstraints(wifiOnly)
        val req = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
            .setConstraints(constraints)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(ModelDownloadWorker.buildCustomInputData(url.trim(), safeName, safeProfile, expectedRole))
            .addTag(WORK_TAG_MODEL_DL)
            .addTag("byom:${safeProfile}:$safeName")
            .build()
        val uniqueName = "dl_byom_${safeProfile}_$safeName"
        WorkManager.getInstance(context).enqueueUniqueWork(uniqueName, ExistingWorkPolicy.KEEP, req)
        DownloadProgressBus.update(
            DownloadTransferStatus(
                filename = safeName,
                state = "ENQUEUED",
                bytesTotal = 0L,
                maxStreams = 8,
                backend = "workmanager",
                profileId = safeProfile,
            ),
        )
        return Result.success(destFile)
    }

    /**
     * Imports a user-selected BYOM weight file via SAF into `filesDir/custom_models/<profileId>/`,
     * peeking magic bytes BEFORE copying so raw `.gguf` or blocked `.so`/ELF files fail fast
     * without wasting gigabytes of F2FS writes!
     */
    suspend fun importCustomFileFromSafUri(
        uri: Uri,
        profileId: String,
        expectedRole: ModelRole,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Pair<File?, HarmonyBinaryValidator.ValidationResult> = withContext(Dispatchers.IO) {
        try {
            val cr = context.contentResolver
            var displayName = when (expectedRole) {
                ModelRole.TRUNK -> "custom_trunk.q4rm"
                ModelRole.ENGRAM -> "custom_engram.q4e"
                ModelRole.TOKENIZER -> "custom_tokenizer.q4t"
                ModelRole.DFLASH2 -> "custom_drafter.q4d"
                ModelRole.OVERLAY -> "custom_overlay.q4sc"
                ModelRole.VISION -> "custom_vision.q4v"
                else -> "custom_artifact.bin"
            }
            var totalSize = -1L
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val n = c.getString(nameIdx)
                        if (!n.isNullOrBlank()) displayName = n
                    }
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                        totalSize = c.getLong(sizeIdx)
                    }
                }
            }

            val safeName = ModelCatalog.sanitizeFilename(displayName)
            if (HarmonyBinaryValidator.isBlockedEngineFilename(safeName)) {
                return@withContext null to HarmonyBinaryValidator.validateBytes(ByteArray(0), safeName, expectedRole)
            }

            val destDir = customProfileDir(profileId)
            val destFile = File(destDir, safeName)
            if (!isContainedPath(destDir, destFile, allowEqualRoot = false)) {
                return@withContext null to HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Rejected path outside custom profile directory: $safeName",
                )
            }
            val isOverlayManifest = expectedRole == ModelRole.OVERLAY && safeName.lowercase(Locale.ROOT).endsWith(".q4sc.json")

            // 1. Fast header peek BEFORE allocating/copying multi-GB files (including .q4sc.json to reject ELF/corrupt files immediately!)
            val peekStream = cr.openInputStream(uri)
                ?: return@withContext null to HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Unable to open selected document.",
                )
            val siblingJson = if (expectedRole == ModelRole.OVERLAY && !isOverlayManifest) {
                val s = File(destDir, "$safeName.json")
                s.isFile && s.length() > 0L
            } else {
                false
            }
            val peekRes = peekStream.use {
                HarmonyBinaryValidator.validateStreamPrefix(it, safeName, expectedRole, siblingJsonExists = siblingJson)
            }
            val allowOverlayPendingJson = expectedRole == ModelRole.OVERLAY &&
                !isOverlayManifest &&
                !peekRes.isBlockedEngineBinary &&
                !peekRes.isRawGguf &&
                safeName.lowercase(Locale.ROOT).endsWith(".q4sc")
            if (!peekRes.valid && !allowOverlayPendingJson) {
                return@withContext null to peekRes
            }

            if (totalSize > 0L && !getStorageSummary().hasRoomFor(totalSize)) {
                return@withContext null to HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Insufficient free F2FS storage for $safeName (requires file size + 2 GiB safety margin).",
                )
            }

            val tmpFile = File(destDir, "$safeName.import.tmp")
            val input = cr.openInputStream(uri)
                ?: return@withContext null to HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Unable to open selected document.",
                )
            val buf = ByteArray(4 * 1024 * 1024)
            var copied = 0L
            try {
                input.use { ins ->
                    FileOutputStream(tmpFile).use { fos ->
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            copied += n
                            onProgress(copied, totalSize)
                        }
                        fos.flush()
                        fos.fd.sync()
                    }
                }

                // 2. Validate tmpFile BEFORE publishing/renaming to destFile (eliminates TOCTOU window
                //    and prevents corrupt imports from destroying an existing valid model at destFile!).
                val prePublishCheck = validateStagedCustomFile(
                    tmpFile = tmpFile,
                    logicalFileName = safeName,
                    expectedRole = expectedRole,
                    siblingJsonExists = siblingJson,
                )
                val keepPendingOverlay = expectedRole == ModelRole.OVERLAY &&
                    !isOverlayManifest &&
                    !prePublishCheck.isBlockedEngineBinary &&
                    !prePublishCheck.isRawGguf &&
                    safeName.lowercase(Locale.ROOT).endsWith(".q4sc")
                if (!prePublishCheck.valid && !keepPendingOverlay) {
                    runCatching { tmpFile.delete() }
                    return@withContext null to prePublishCheck
                }

                if (!tmpFile.renameTo(destFile)) {
                    if (destFile.exists()) destFile.delete()
                    if (!tmpFile.renameTo(destFile)) {
                        tmpFile.copyTo(destFile, overwrite = true)
                        tmpFile.delete()
                    }
                }

                if (isOverlayManifest) {
                    val parentQ4sc = File(destDir, safeName.removeSuffix(".json"))
                    val check = if (parentQ4sc.isFile) {
                        HarmonyBinaryValidator.validateFile(parentQ4sc, ModelRole.OVERLAY)
                    } else {
                        prePublishCheck
                    }
                    return@withContext (if (parentQ4sc.isFile) parentQ4sc else destFile) to check
                }

                return@withContext destFile to prePublishCheck
            } catch (t: Throwable) {
                runCatching { tmpFile.delete() }
                if (t is CancellationException) throw t
                return@withContext null to HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Import failed: ${t.message ?: "I/O error"}",
                )
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null to HarmonyBinaryValidator.ValidationResult(
                valid = false,
                errorMessage = "Import failed: ${t.message ?: "I/O error"}",
            )
        }
    }

    /**
     * Zero-copy SAF mount for BYOM weight files (`TRUNK`, `ENGRAM`, `TOKENIZER`, `DFLASH2`,
     * `VISION`): takes a persistable read-only URI permission and verifies regular seekable FD +
     * Harmony magic bytes via `Os.pread()` without copying gigabytes onto internal F2FS flash.
     */
    suspend fun mountCustomFileZeroCopyFromSafUri(
        uri: Uri,
        expectedRole: ModelRole,
    ): SafZeroCopyByomMount.MountInspectionResult = withContext(Dispatchers.IO) {
        SafZeroCopyByomMount.inspectAndTakePersistableMount(
            context = context,
            uri = uri,
            expectedRole = expectedRole,
        )
    }

    fun deleteCustomProfileDir(profileId: String): Boolean {
        val safeId = CustomModelProfile.sanitizeProfileId(profileId)
        if (safeId.isBlank()) return false
        val target = File(customModelsRootDir, safeId)
        if (!isContainedPath(customModelsRootDir, target, allowEqualRoot = false)) {
            return false
        }
        return runCatching { target.canonicalFile.deleteRecursively() }.getOrDefault(false)
    }

    suspend fun verifyFileSha256(file: File, expectedSha256: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        verifyFileSha256Sync(file, expectedSha256)
    }

    suspend fun importFromSafUri(
        uri: Uri,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val cr = context.contentResolver
            var displayName = "imported_model.q4rm"
            var totalSize = -1L
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) {
                        val n = c.getString(nameIdx)
                        if (!n.isNullOrBlank()) displayName = n
                    }
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                        totalSize = c.getLong(sizeIdx)
                    }
                }
            }

            val safeName = ModelCatalog.sanitizeFilename(displayName)
            if (HarmonyBinaryValidator.isBlockedEngineFilename(safeName)) {
                return@withContext Result.failure(SecurityException(HarmonyBinaryValidator.ENGINE_LOCK_ERROR))
            }

            val destFile = File(modelsDir, safeName)
            val tmpFile = File(modelsDir, "$safeName.import.tmp")
            if (!isContainedPath(modelsDir, destFile, allowEqualRoot = false)) {
                return@withContext Result.failure(SecurityException("Rejected path outside models directory: $safeName"))
            }

            val siblingJsonExists = if (safeName.lowercase(Locale.ROOT).endsWith(".q4sc")) {
                val s = File(modelsDir, "$safeName.json")
                s.isFile && s.length() > 0L
            } else {
                false
            }

            // 1. Fail-closed header magic-byte peek BEFORE copying multi-GB files
            val peekStream = cr.openInputStream(uri)
                ?: return@withContext Result.failure(IllegalStateException("Unable to open selected document"))
            val peekBytes = peekStream.use { ins ->
                val pBuf = ByteArray(896)
                var off = 0
                while (off < pBuf.size) {
                    val n = ins.read(pBuf, off, pBuf.size - off)
                    if (n <= 0) break
                    off += n
                }
                if (off == pBuf.size) pBuf else pBuf.copyOf(off)
            }
            val peekValidation = validateSafImportBytes(
                headerBytes = peekBytes,
                fileName = safeName,
                siblingJsonExists = siblingJsonExists,
            )
            if (!peekValidation.valid) {
                return@withContext Result.failure(
                    SecurityException(peekValidation.errorMessage.ifBlank { "Rejected invalid model artifact: $safeName" }),
                )
            }

            if (totalSize > 0L && !getStorageSummary().hasRoomFor(totalSize)) {
                return@withContext Result.failure(
                    IllegalStateException("Insufficient free F2FS storage for $safeName (requires file size + 2 GiB safety margin)."),
                )
            }

            val input = cr.openInputStream(uri)
                ?: return@withContext Result.failure(IllegalStateException("Unable to open selected document"))

            val buf = ByteArray(4 * 1024 * 1024)
            var copied = 0L
            try {
                input.use { ins ->
                    FileOutputStream(tmpFile).use { fos ->
                        while (true) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            fos.write(buf, 0, n)
                            copied += n
                            onProgress(copied, totalSize)
                        }
                        fos.flush()
                        fos.fd.sync()
                    }
                }

                // 2. Post-copy TOCTOU re-validation on the written file before publishing into modelsDir
                val finalValidation = validateSafImportFile(tmpFile, logicalFileName = safeName, siblingJsonExists = siblingJsonExists)
                if (!finalValidation.valid) {
                    runCatching { tmpFile.delete() }
                    return@withContext Result.failure(
                        SecurityException(finalValidation.errorMessage.ifBlank { "Rejected invalid model artifact: $safeName" }),
                    )
                }

                if (!tmpFile.renameTo(destFile)) {
                    if (destFile.exists()) destFile.delete()
                    if (!tmpFile.renameTo(destFile)) {
                        tmpFile.copyTo(destFile, overwrite = true)
                        tmpFile.delete()
                    }
                }
            } catch (t: Throwable) {
                runCatching { tmpFile.delete() }
                if (t is CancellationException) throw t
                return@withContext Result.failure(t)
            }
            Result.success(destFile)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Result.failure(t)
        }
    }

    fun deleteLocalFile(file: File): Boolean {
        if (!isContainedPath(modelsDir, file, allowEqualRoot = false)) {
            return false
        }
        val canonical = runCatching { file.canonicalFile }.getOrElse { return false }
        val metaName = if (canonical.name.endsWith(".part", ignoreCase = true)) {
            "${canonical.name}.meta"
        } else {
            "${canonical.name}.part.meta"
        }
        val meta = File(canonical.parentFile, metaName)
        if (meta.isFile) meta.delete()
        if (canonical.name.endsWith(".q4sc", ignoreCase = true)) {
            val comp = File(canonical.parentFile, "${canonical.name}.json")
            if (comp.isFile) comp.delete()
        }
        return canonical.delete()
    }

    fun resolvePrefixCacheDir(prefs: HarmonyPreferences): File {
        val activeCustom = loadActiveCustomProfile(prefs)
        if (activeCustom != null) {
            if (!SafZeroCopyByomMount.isContentUri(activeCustom.trunkPath)) {
                val customParent = File(activeCustom.trunkPath).parentFile
                if (customParent != null && customParent.isDirectory && customParent.canWrite()) {
                    return File(customParent, "prefix_cache")
                }
            }
            return File(customProfileDir(activeCustom.id), "prefix_cache")
        }
        val files = listLocalFiles(prefs.customExternalModelDir).filter { !it.isPartial }
        val selectedTrunk = files.firstOrNull {
            it.role == ModelRole.TRUNK && it.file.name == prefs.selectedModelFile
        } ?: files.firstOrNull { it.role == ModelRole.TRUNK }
        val parent = selectedTrunk?.file?.parentFile ?: modelsDir
        return File(parent, "prefix_cache")
    }

    fun loadActiveCustomProfile(prefs: HarmonyPreferences): CustomModelProfile? {
        val activeId = prefs.activeCustomProfileId
        if (activeId.isBlank()) return null
        val profiles = CustomModelProfile.fromJsonArrayString(prefs.customProfilesJson)
        return profiles.firstOrNull { it.id == activeId }
    }

    fun getPrefixCacheSummary(prefs: HarmonyPreferences): PrefixCacheSummary {
        return inspectPrefixCacheDir(resolvePrefixCacheDir(prefs))
    }

    fun getStateCacheSummary(): PrefixCacheSummary {
        return inspectStateCacheDir(stateCacheDir)
    }

    fun clearPrefixCache(prefs: HarmonyPreferences): Pair<Int, Long> {
        return clearPrefixCacheDir(resolvePrefixCacheDir(prefs))
    }

    /**
     * One-tap session cache cleanup reclaiming persistent `.q4state` v2 checkpoints
     * (`<noBackupFilesDir>/q4pc_v2`) plus any legacy `cacheDir/q4state` and `prefix_cache/` files.
     */
    fun clearSessionCache(prefs: HarmonyPreferences): Pair<Int, Long> {
        val (pcRemoved, pcFreed) = clearPrefixCacheDir(resolvePrefixCacheDir(prefs))
        val (stRemoved, stFreed) = Q4pcCacheManager.clearAllSnapshots(stateCacheDir)
        val legacy = Q4pcCacheManager.migrateAndCleanLegacyCaches(context.noBackupFilesDir, context.cacheDir)
        return (pcRemoved + stRemoved + legacy.deletedFiles) to (pcFreed + stFreed + legacy.bytesFreed)
    }

    fun buildStartConfig(prefs: HarmonyPreferences): HarmonyEngineService.StartConfig {
        val files = listLocalFiles(prefs.customExternalModelDir).filter { !it.isPartial }
        val (availStorageBytes, totalStorageBytes) = Q4pcCacheManager.queryStorageStats(modelsDir)
        val cacheBudget = Q4pcCacheManager.resolveBudget(
            prefEnabled = prefs.stateCacheEnabled,
            availableBytes = availStorageBytes,
            totalStorageBytes = totalStorageBytes,
            isIncognito = false,
            requireDefaultOnFreeFloor = true,
        )
        val effStateEnabled = cacheBudget.effectiveEnabled
        val effStateDir = if (effStateEnabled) stateCacheDir.absolutePath else ""
        val effStateMaxMb = if (effStateEnabled) cacheBudget.maxMb else HarmonyPreferences.DEFAULT_STATE_CACHE_MAX_MB
        val effV8AutoEffort = HarmonyPreferences.resolveEffectiveV8AutoEffort(
            reasoningEffort = prefs.reasoningEffort,
            prefAutoEffortEnabled = prefs.v8AutoEffortEnabled,
        )
        val localApiCfg = com.harmony.qwen4.data.LocalApiServerConfig(
            enabled = prefs.localApiServerEnabled,
            lanAccessEnabled = prefs.localApiLanAccess,
            port = prefs.port,
            bearerToken = prefs.apiKey,
        )
        val activeCustom = loadActiveCustomProfile(prefs)
        if (activeCustom != null) {
            val resolved = CustomModelProfile.resolveCustomStartPaths(
                profile = activeCustom,
                officialFiles = files,
                fallbackModelsDir = modelsDir,
                swiftOverlayEnabled = prefs.swiftOverlayEnabled,
            )
            val customTrunkGen = ModelCatalog.detectGeneration(File(resolved.trunkPath).name)
            val verifiedCustomAce = if (prefs.aceColdMissSkipEnabled) {
                verifyAceGspArtifact(prefs.customExternalModelDir, trunkGeneration = customTrunkGen).takeIf { it.verified }
            } else {
                null
            }
            return HarmonyEngineService.StartConfig(
                modelPath = resolved.trunkPath,
                engramPath = resolved.engramPath,
                tokenizerPath = resolved.tokenizerPath,
                dflash2Path = resolved.drafterPath,
                visionPath = resolved.visionPath,
                bindHost = localApiCfg.effectiveBindHost,
                port = localApiCfg.safePort,
                apiKey = localApiCfg.effectiveServiceApiKey,
                localApiServerEnabled = localApiCfg.enabled,
                maxContext = prefs.maxContext,
                ramBudgetMb = prefs.ramBudgetMb,
                enableShortlist = prefs.enableShortlist,
                moeTier2Mode = prefs.moeTier2Mode,
                keepEngineLoaded = prefs.keepEngineLoaded,
                forceCpuFallback = prefs.cachedCpuFallback,
                denseOverlayPath = resolved.overlayPath,
                prefixCacheRamSlots = prefs.prefixCacheRamSlots,
                moeTopK = prefs.moeTopK,
                prefillGpuShare = prefs.prefillGpuShare,
                stateCacheEnabled = effStateEnabled,
                stateCacheDir = effStateDir,
                stateCacheMaxMb = effStateMaxMb,
                twoPassPrefillEnabled = prefs.twoPassPrefillEnabled,
                twoPassKSuper = HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER,
                v8AutoEffortEnabled = effV8AutoEffort,
                v8NoiseGateEnabled = prefs.v8NoiseGateEnabled,
                moeCacheMode = prefs.moeCacheMode,
                aceColdMissSkipEnabled = prefs.aceColdMissSkipEnabled,
                aceGspPath = verifiedCustomAce?.filePath.orEmpty(),
                aceGspExpectedSha256 = verifiedCustomAce?.sha256Hex.orEmpty(),
                voiceHexagonNpuOffloadEnabled = prefs.voiceHexagonNpuOffloadEnabled,
                horizonKvRefreshMode = prefs.horizonKvRefreshMode,
                kvAeadEncryptionEnabled = prefs.kvAeadEncryptionEnabled,
                strictFastPathEnabled = prefs.strictFastPathEnabled,
            )
        }
        val paired = resolvePairedLocalArtifacts(
            files = files,
            selectedTrunkFilename = prefs.selectedModelFile,
            selectedEngramFilename = prefs.selectedEngramFile,
        )
        val verifiedAce = if (prefs.aceColdMissSkipEnabled) {
            verifyAceGspArtifact(prefs.customExternalModelDir, trunkGeneration = paired.trunkGeneration).takeIf { it.verified }
        } else {
            null
        }
        val activeOverlayPath = if (prefs.swiftOverlayEnabled && paired.overlay != null && isOverlayReady(paired.overlay.file)) {
            paired.overlay.file.absolutePath
        } else {
            ""
        }
        val activeLmHeadW2Path = paired.lmHeadW2Overlay?.file?.takeIf { isOverlayReady(it) }?.absolutePath ?: ""
        val activeQuranDbPath = paired.quranDb?.file?.takeIf { it.isFile && it.length() > 0L }?.absolutePath ?: ""
        val activeWarmseedPath = paired.warmseed?.file?.takeIf { it.isFile && it.length() > 0L }?.absolutePath ?: ""
        val activeFrspecVocabPath = paired.frspecVocab?.file?.takeIf { it.isFile && it.length() > 0L }?.absolutePath ?: ""
        val activeExpertPermPath = paired.expertPerm?.file?.takeIf { it.isFile && it.length() > 0L }?.absolutePath ?: ""
        val activeExpertProfilePath = paired.expertProfile?.file?.takeIf { it.isFile && it.length() > 0L }?.absolutePath ?: ""

        return HarmonyEngineService.StartConfig(
            modelPath = paired.trunk?.file?.absolutePath ?: File(modelsDir, ModelCatalog.V8_TRUNK_FILENAME).absolutePath,
            engramPath = paired.engram?.file?.absolutePath ?: "",
            tokenizerPath = paired.tokenizer?.file?.absolutePath ?: File(modelsDir, "tokenizer.q4t").absolutePath,
            dflash2Path = paired.dflash2?.file?.absolutePath ?: "",
            visionPath = paired.vision?.file?.absolutePath ?: "",
            bindHost = localApiCfg.effectiveBindHost,
            port = localApiCfg.safePort,
            apiKey = localApiCfg.effectiveServiceApiKey,
            localApiServerEnabled = localApiCfg.enabled,
            maxContext = prefs.maxContext,
            ramBudgetMb = prefs.ramBudgetMb,
            enableShortlist = prefs.enableShortlist,
            moeTier2Mode = prefs.moeTier2Mode,
            keepEngineLoaded = prefs.keepEngineLoaded,
            forceCpuFallback = prefs.cachedCpuFallback,
            denseOverlayPath = activeOverlayPath,
            lmHeadW2Path = activeLmHeadW2Path,
            prefixCacheRamSlots = prefs.prefixCacheRamSlots,
            moeTopK = prefs.moeTopK,
            prefillGpuShare = prefs.prefillGpuShare,
            stateCacheEnabled = effStateEnabled,
            stateCacheDir = effStateDir,
            stateCacheMaxMb = effStateMaxMb,
            twoPassPrefillEnabled = prefs.twoPassPrefillEnabled,
            twoPassKSuper = HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER,
            v8AutoEffortEnabled = effV8AutoEffort,
            v8NoiseGateEnabled = prefs.v8NoiseGateEnabled,
            quranDbPath = activeQuranDbPath,
            engramWarmseedPath = activeWarmseedPath,
            frspecVocabPath = activeFrspecVocabPath,
            expertPermPath = activeExpertPermPath,
            expertProfilePath = activeExpertProfilePath,
            moeCacheMode = prefs.moeCacheMode,
            aceColdMissSkipEnabled = prefs.aceColdMissSkipEnabled,
            aceGspPath = verifiedAce?.filePath.orEmpty(),
            aceGspExpectedSha256 = verifiedAce?.sha256Hex.orEmpty(),
            voiceHexagonNpuOffloadEnabled = prefs.voiceHexagonNpuOffloadEnabled,
            horizonKvRefreshMode = prefs.horizonKvRefreshMode,
            kvAeadEncryptionEnabled = prefs.kvAeadEncryptionEnabled,
            strictFastPathEnabled = prefs.strictFastPathEnabled,
        )
    }

    /**
     * Fail-closed lookup & SHA-256 + CRC32 verification of the 20,736-byte official `Q4AC` v1
     * ACE Global Significance Prior table (`q4ac_v50_gsp.bin` for Harmony v5.0 trunks, or
     * legacy `q4ac_v7_gsp.bin` for Harmony v4.1/V7 trunks) inside app-private `models/` (and
     * optional external folder).
     */
    fun verifyAceGspArtifact(
        customExternalDir: String = "",
        trunkGeneration: ModelGeneration? = null,
    ): AceGspVerifier.VerificationResult {
        val dirs = mutableListOf(modelsDir)
        val cleanExt = customExternalDir.trim()
        if (BuildConfig.ALLOW_SIDELOAD_EXTERNAL_STORAGE && cleanExt.isNotEmpty()) {
            val (validPath, _) = validateExternalScanDir(cleanExt)
            if (validPath) {
                dirs += File(cleanExt)
            }
        }
        return when (trunkGeneration) {
            ModelGeneration.V50 -> AceGspVerifier.locateVerifiedOfficialInDirs(
                dirs = dirs,
                preferV50 = true,
                requireGenerationMatch = true,
            )
            null -> AceGspVerifier.locateVerifiedOfficialInDirs(
                dirs = dirs,
                preferV50 = true,
                requireGenerationMatch = false,
            )
            else -> AceGspVerifier.locateVerifiedOfficialInDirs(
                dirs = dirs,
                preferV50 = false,
                requireGenerationMatch = true,
            )
        }
    }

    /**
     * Imports a user-selected official `q4ac_v50_gsp.bin` or legacy `q4ac_v7_gsp.bin` into
     * app-private `models/` strictly after full `Q4AC` v1 header, CRC32, exact 20,736 B size,
     * and pinned SHA-256 verification.
     */
    fun importVerifiedAceGspBytes(bytes: ByteArray): AceGspVerifier.VerificationResult {
        val v50Check = AceGspVerifier.verifyBytes(
            bytes = bytes,
            expectedSha256 = AceGspVerifier.V50_EXPECTED_SHA256,
            filePath = File(modelsDir, AceGspVerifier.V50_FILENAME).absolutePath,
        )
        val (targetName, expectedSha, check) = if (v50Check.verified) {
            Triple(AceGspVerifier.V50_FILENAME, AceGspVerifier.V50_EXPECTED_SHA256, v50Check)
        } else {
            val v41Check = AceGspVerifier.verifyBytes(
                bytes = bytes,
                expectedSha256 = AceGspVerifier.EXPECTED_SHA256,
                filePath = File(modelsDir, AceGspVerifier.FILENAME).absolutePath,
            )
            Triple(AceGspVerifier.FILENAME, AceGspVerifier.EXPECTED_SHA256, v41Check)
        }
        if (!check.verified) return check
        val dest = File(modelsDir, targetName)
        val tmp = File(modelsDir, "$targetName.import.tmp")
        return runCatching {
            modelsDir.mkdirs()
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!tmp.renameTo(dest)) {
                if (dest.exists()) dest.delete()
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
            }
            AceGspVerifier.verifyFile(dest, expectedSha256 = expectedSha)
        }.getOrElse {
            runCatching { tmp.delete() }
            AceGspVerifier.VerificationResult(verified = false, reason = "io_error")
        }
    }

    data class PairedLocalArtifacts(
        val trunk: LocalModelFile?,
        val trunkGeneration: ModelGeneration,
        val tokenizer: LocalModelFile?,
        val engram: LocalModelFile?,
        val dflash2: LocalModelFile?,
        val vision: LocalModelFile?,
        val overlay: LocalModelFile?,
        val lmHeadW2Overlay: LocalModelFile? = null,
        val quranDb: LocalModelFile? = null,
        val warmseed: LocalModelFile? = null,
        val frspecVocab: LocalModelFile? = null,
        val expertPerm: LocalModelFile? = null,
        val expertProfile: LocalModelFile? = null,
    )

    companion object {
        const val WORK_TAG_MODEL_DL = "harmony_model_download"
        const val MAX_MANIFEST_BODY_BYTES: Int = 2 * 1024 * 1024
        internal const val MAX_MANIFEST_REDIRECT_HOPS: Int = 5
        private val MANIFEST_REDIRECT_CODES: Set<Int> = setOf(301, 302, 303, 307, 308)
        private val ALLOWED_MANIFEST_EXACT_HOSTS: Set<String> = setOf(
            "huggingface.co",
            "hf-mirror.com",
            "github.com",
            "raw.githubusercontent.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )
        private val ALLOWED_MANIFEST_HOST_SUFFIXES: List<String> = listOf(
            ".huggingface.co",
            ".hf.co",
            ".hf-mirror.com",
            ".githubusercontent.com",
        )
        const val STORAGE_SAFETY_FLOOR_BYTES: Long = 2L * 1024L * 1024L * 1024L // Required + 2 GiB safety margin

        /**
         * Strictly validates every manifest redirect hop (`301/302/303/307/308`): blocks cleartext
         * downgrade, userinfo, control chars, trailing-dot spoofs, SSRF / private / loopback IPs,
         * and any host outside Harmony's official Hugging Face / CDN / GitHub release allowlist.
         */
        internal fun isAllowedManifestRedirectUrl(
            url: String,
            allowLoopback: Boolean = false,
        ): Boolean {
            if (!ResumableHttpDownloader.isAllowedRedirectUrl(url, allowLoopback)) return false
            val parsed = url.trim().toHttpUrlOrNull() ?: return false
            val host = parsed.host.lowercase(Locale.ROOT).trimStart('[').trimEnd(']')
            if (host.isBlank() || host.endsWith(".")) return false
            if (allowLoopback && (host == "localhost" || host == "127.0.0.1" || host == "::1")) {
                return true
            }
            if (parsed.scheme != "https") return false
            return host in ALLOWED_MANIFEST_EXACT_HOSTS ||
                ALLOWED_MANIFEST_HOST_SUFFIXES.any { suffix ->
                    host.endsWith(suffix) && host.length > suffix.length
                }
        }

        /**
         * Executes an HTTP GET for a model catalog / Core Pack manifest with bounded (`<= 5` hops)
         * fail-closed HTTPS redirect resolution so Hugging Face `HTTP 307` redirects to
         * `/api/resolve-cache/...` or `cas-bridge.xethub.hf.co` / `cdn-lfs*.hf.co` succeed cleanly
         * while preserving SSRF, DNS-rebinding, and bounded-body (`MAX_MANIFEST_BODY_BYTES`) guards.
         *
         * Returns `(httpStatusCode, boundedBody)` or `(-1, null)` when an unsafe redirect is blocked.
         */
        internal fun fetchManifestBodyWithValidatedRedirects(
            client: OkHttpClient,
            initialUrl: String,
            maxBytes: Int = MAX_MANIFEST_BODY_BYTES,
            allowLoopback: Boolean = false,
            onCallCreated: ((Call) -> Unit)? = null,
        ): Pair<Int, String?> {
            var curUrl = initialUrl
            for (hop in 0..MAX_MANIFEST_REDIRECT_HOPS) {
                if (!isAllowedManifestRedirectUrl(curUrl, allowLoopback)) {
                    return -1 to null
                }
                val req = Request.Builder()
                    .url(curUrl)
                    .header("User-Agent", "HarmonyQwen4-Android/5.0")
                    .get()
                    .build()
                val call = client.newCall(req)
                onCallCreated?.invoke(call)
                call.execute().use { resp ->
                    if (resp.code in MANIFEST_REDIRECT_CODES) {
                        if (hop >= MAX_MANIFEST_REDIRECT_HOPS) {
                            return resp.code to null
                        }
                        val loc = resp.header("Location")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: return resp.code to null
                        val nextUrl = resp.request.url.resolve(loc)?.toString()
                            ?: return -1 to null
                        if (!isAllowedManifestRedirectUrl(nextUrl, allowLoopback)) {
                            return -1 to null
                        }
                        curUrl = nextUrl
                    } else if (resp.isSuccessful) {
                        val body = HarmonyApiClient.readBoundedBodyString(resp, maxBytes)
                        return resp.code to body
                    } else {
                        return resp.code to null
                    }
                }
            }
            return -1 to null
        }
        private val SHA256_HEX_64_RE = Regex("^[0-9a-f]{64}$")
        private val BLOCKED_EXTERNAL_SCAN_PREFIXES: List<String> = listOf(
            "/etc",
            "/system",
            "/proc",
            "/sys",
            "/vendor",
            "/dev",
            "/apex",
            "/oem",
            "/odm",
            "/product",
            "/system_ext",
            "/root",
            "/sbin",
            "/bin",
            "/data/system",
        )

        /**
         * Validates a sideload BYOM external folder path before scanning or persisting:
         * strictly rejects filesystem root (`/`) and Android/Linux system mount prefixes
         * (`/etc`, `/system`, `/proc`, `/sys`, `/vendor`, `/dev`, etc.), plus `..` traversal.
         * Empty string is allowed to clear the external scan directory.
         */
        fun validateExternalScanDir(rawPath: String): Pair<Boolean, String> {
            val trimmed = rawPath.trim()
            if (trimmed.isEmpty()) return true to ""
            if (trimmed.contains('\u0000') || trimmed.split('/', '\\').any { it == ".." }) {
                return false to "Invalid folder path. Choose a user storage folder such as /sdcard/Download."
            }
            val normalizedRaw = trimmed.replace('\\', '/').trimEnd('/').ifEmpty { "/" }
            val canonicalPath = runCatching {
                File(trimmed).canonicalPath.replace('\\', '/').trimEnd('/').ifEmpty { "/" }
            }.getOrDefault(normalizedRaw)
            for (candidate in listOf(normalizedRaw, canonicalPath)) {
                val lower = candidate.lowercase(Locale.ROOT)
                if (lower == "/") {
                    return false to "System root '/' is not allowed. Choose a user folder such as /sdcard/Download."
                }
                for (blocked in BLOCKED_EXTERNAL_SCAN_PREFIXES) {
                    if (lower == blocked || lower.startsWith("$blocked/")) {
                        return false to "System directory '$blocked' cannot be scanned. Choose a user storage folder such as /sdcard/Download."
                    }
                }
            }
            return true to ""
        }

        /**
         * Scans directories recursively (1 level for custom_models profiles) for orphan temp files,
         * excluding active transfers AND (unless [includePausedResumable] is true) valid paused
         * resumable `.part` + `.part.meta` sets so `Clean Temp` never wipes paused multi-GB downloads.
         */
        fun scanOrphanTempFiles(
            dirs: List<File>,
            activeFilenames: Set<String> = emptySet(),
            includePausedResumable: Boolean = false,
        ): List<File> {
            val scanDirs = linkedSetOf<File>()
            for (d in dirs) {
                if (d.isDirectory && d.canRead()) {
                    scanDirs += d
                    d.listFiles()?.forEach { sub ->
                        if (sub.isDirectory && sub.canRead()) scanDirs += sub
                    }
                }
            }
            val out = mutableListOf<File>()
            val seen = HashSet<String>()
            for (dir in scanDirs) {
                val entries = dir.listFiles() ?: continue
                for (f in entries) {
                    if (!f.isFile || !seen.add(f.absolutePath)) continue
                    val name = f.name
                    val isPart = name.endsWith(".part")
                    val isPartMeta = name.endsWith(".part.meta")
                    val isOtherTemp = name.endsWith(".import.tmp") || name.endsWith(".tmp")
                    if (!isPart && !isPartMeta && !isOtherTemp) continue
                    val base = name
                        .removeSuffix(".part.meta")
                        .removeSuffix(".part")
                        .removeSuffix(".import.tmp")
                        .removeSuffix(".tmp")
                    if (base in activeFilenames) continue
                    if (!includePausedResumable && (isPart || isPartMeta)) {
                        val partFile = if (isPart) f else File(dir, "$base.part")
                        val metaFile = if (isPartMeta) f else File(dir, "$base.part.meta")
                        val hasValidMeta = partFile.isFile &&
                            metaFile.isFile &&
                            ResumableHttpDownloader.ChunkMeta.load(metaFile) != null
                        val hasNonZeroSingleStreamPart = isPart &&
                            !metaFile.isFile &&
                            partFile.length() > 0L
                        if (hasValidMeta || hasNonZeroSingleStreamPart) {
                            continue
                        }
                    }
                    out += f
                }
            }
            return out
        }

        fun scanPausedResumableDownloads(
            dirs: List<File>,
            catalog: List<ModelArtifact>,
            activeFilenames: Set<String> = emptySet(),
        ): List<PausedResumableDownload> {
            val catalogByName = catalog.associateBy { it.filename.lowercase(Locale.ROOT) }
            val out = mutableListOf<PausedResumableDownload>()
            val seen = HashSet<String>()
            for (dir in dirs) {
                if (!dir.isDirectory || !dir.canRead()) continue
                for (f in dir.listFiles().orEmpty()) {
                    if (!f.isFile || !f.name.endsWith(".part")) continue
                    val logicalName = f.name.removeSuffix(".part")
                    if (logicalName in activeFilenames || !seen.add(f.absolutePath)) continue
                    val meta = ResumableHttpDownloader.ChunkMeta.load(File(dir, "${f.name}.meta"))
                    val downloaded = ResumableHttpDownloader.estimateDownloadedBytes(f)
                    val matched = catalogByName[logicalName.lowercase(Locale.ROOT)]
                    val total = meta?.totalBytes ?: matched?.sizeBytes ?: f.length()
                    if (meta != null || downloaded > 0L) {
                        out += PausedResumableDownload(
                            filename = logicalName,
                            partFile = f,
                            downloadedBytes = downloaded,
                            totalBytes = total.coerceAtLeast(downloaded),
                            artifact = matched,
                        )
                    }
                }
            }
            return out.sortedBy { it.filename.lowercase(Locale.ROOT) }
        }

        /**
         * Scans `models/`, `models/image/`, `models/audio/` (plus optional sideload external dir)
         * and uses [ResumableHttpDownloader.estimateDownloadedBytes] for `.part` files so sparse
         * pre-allocated files never report phantom multi-GB progress.
         */
        fun scanLocalModelFiles(
            modelsRootDir: File,
            imageSubdir: File = File(modelsRootDir, "image"),
            audioSubdir: File = File(modelsRootDir, "audio"),
            extraExternalDir: File? = null,
        ): List<LocalModelFile> {
            val dirs = mutableListOf<File>()
            if (modelsRootDir.isDirectory && modelsRootDir.canRead()) dirs += modelsRootDir
            if (imageSubdir.isDirectory && imageSubdir.canRead()) dirs += imageSubdir
            if (audioSubdir.isDirectory && audioSubdir.canRead()) dirs += audioSubdir
            if (extraExternalDir != null && extraExternalDir.isDirectory && extraExternalDir.canRead()) {
                dirs += extraExternalDir
            }
            val out = mutableListOf<LocalModelFile>()
            val seen = mutableSetOf<String>()
            for (dir in dirs) {
                val isImageSubdir = dir.absolutePath == imageSubdir.absolutePath
                val entries = dir.listFiles() ?: continue
                for (f in entries) {
                    if (!f.isFile) continue
                    if (f.name.endsWith(".part.meta") ||
                        f.name.endsWith(".import.tmp") ||
                        f.name.endsWith(".tmp") ||
                        f.name.endsWith(".q4kv", ignoreCase = true) ||
                        f.name.startsWith(".harmony_kv_spill")
                    ) {
                        continue
                    }
                    val isPart = f.name.endsWith(".part")
                    val logicalName = if (isPart) f.name.removeSuffix(".part") else f.name
                    val role = if (isImageSubdir && (
                            logicalName.equals("mllm_tokenizer.json", ignoreCase = true) ||
                                logicalName.equals("flux2_qwen3_tokenizer.json", ignoreCase = true)
                        )
                    ) {
                        ModelRole.IMAGE_PACK
                    } else {
                        ModelRole.fromWire("", logicalName)
                    }
                    if (role == ModelRole.OTHER && !isPart) continue
                    if (seen.add(f.absolutePath)) {
                        val effectiveBytes = if (isPart) {
                            ResumableHttpDownloader.estimateDownloadedBytes(f)
                        } else {
                            f.length().coerceAtLeast(0L)
                        }
                        out += LocalModelFile(
                            file = f,
                            role = role,
                            sizeBytes = effectiveBytes,
                            isPartial = isPart,
                        )
                    }
                }
            }
            return out.sortedBy { it.file.name.lowercase() }
        }

        /**
         * Sums actual downloaded bytes across `models/`, `models/image/`, and `models/audio/`:
         * uses [ResumableHttpDownloader.estimateDownloadedBytes] for `.part` files (preventing
         * sparse pre-allocated logical lengths from inflating reported storage usage) and skips
         * `.part.meta` / `.tmp` / `.import.tmp` metadata files.
         */
        fun computeModelStorageUsedBytes(
            modelsRootDir: File,
            imageSubdir: File = File(modelsRootDir, "image"),
            audioSubdir: File = File(modelsRootDir, "audio"),
            customModelsRootDir: File? = null,
        ): Long {
            val dirs = linkedSetOf<File>()
            if (modelsRootDir.isDirectory && modelsRootDir.canRead()) dirs += modelsRootDir
            if (imageSubdir.isDirectory && imageSubdir.canRead()) dirs += imageSubdir
            if (audioSubdir.isDirectory && audioSubdir.canRead()) dirs += audioSubdir
            if (customModelsRootDir != null && customModelsRootDir.isDirectory && customModelsRootDir.canRead()) {
                dirs += customModelsRootDir
                customModelsRootDir.listFiles()?.forEach { sub ->
                    if (sub.isDirectory && sub.canRead()) dirs += sub
                }
            }
            val seen = HashSet<String>()
            var total = 0L
            for (dir in dirs) {
                val entries = dir.listFiles() ?: continue
                for (f in entries) {
                    if (!f.isFile) continue
                    val name = f.name
                    if (name.endsWith(".part.meta") ||
                        name.endsWith(".import.tmp") ||
                        name.endsWith(".tmp")
                    ) {
                        continue
                    }
                    if (!seen.add(f.absolutePath)) continue
                    total += if (name.endsWith(".part")) {
                        ResumableHttpDownloader.estimateDownloadedBytes(f)
                    } else {
                        f.length().coerceAtLeast(0L)
                    }
                }
            }
            return total
        }

        /**
         * Separator-bounded canonical path containment check preventing sibling-prefix escapes
         * (e.g., `/data/.../models_evil/secret` MUST NOT match root `/data/.../models`).
         */
        fun isContainedPath(
            rootDir: File,
            candidateFile: File,
            allowEqualRoot: Boolean = false,
        ): Boolean {
            val canonicalRoot = runCatching { rootDir.canonicalFile }.getOrElse { return false }
            val canonicalTarget = runCatching { candidateFile.canonicalFile }.getOrElse { return false }
            if (canonicalTarget == canonicalRoot) return allowEqualRoot
            val rootPrefix = if (canonicalRoot.path.endsWith(File.separator)) {
                canonicalRoot.path
            } else {
                canonicalRoot.path + File.separator
            }
            return canonicalTarget.path.startsWith(rootPrefix)
        }

        /**
         * Fail-closed SHA-256 verification: rejects missing files, blank hashes, non-64-char
         * hashes, and non-hex strings instead of returning `true` on invalid expected hashes.
         */
        fun verifyFileSha256Sync(file: File, expectedSha256: String): Pair<Boolean, String> {
            if (!file.isFile) return false to "File not found"
            val actual = ResumableHttpDownloader.computeSha256(file)
            val norm = expectedSha256.trim().lowercase(Locale.ROOT)
            if (!SHA256_HEX_64_RE.matches(norm)) {
                return false to actual
            }
            val matched = MessageDigest.isEqual(
                actual.toByteArray(Charsets.US_ASCII),
                norm.toByteArray(Charsets.US_ASCII),
            )
            return matched to actual
        }

        internal fun isKnownJsonManifestFilename(safeName: String): Boolean {
            val lower = safeName.lowercase(Locale.ROOT)
            return lower.endsWith(".q4sc.json") ||
                lower.endsWith(".q4img.json") ||
                lower.endsWith(".q4aud.json") ||
                lower.endsWith(".q4aud.manifest.json") ||
                lower.endsWith(".q4qr.json") ||
                lower.endsWith(".q4qr.manifest.json") ||
                lower == "mllm_tokenizer.json" ||
                lower == "flux2_qwen3_tokenizer.json"
        }

        internal fun inferJsonManifestRole(safeName: String): ModelRole {
            val lower = safeName.lowercase(Locale.ROOT)
            return when {
                lower.endsWith(".q4sc.json") -> ModelRole.OVERLAY
                lower.endsWith(".q4img.json") || lower == "mllm_tokenizer.json" || lower == "flux2_qwen3_tokenizer.json" -> ModelRole.IMAGE_PACK
                lower.endsWith(".q4aud.json") || lower.endsWith(".q4aud.manifest.json") -> ModelRole.AUDIO_PACK
                lower.endsWith(".q4qr.json") || lower.endsWith(".q4qr.manifest.json") -> ModelRole.QURAN_DB
                else -> ModelRole.fromWire("", safeName)
            }
        }

        internal fun validateStagedCustomFile(
            tmpFile: File,
            logicalFileName: String,
            expectedRole: ModelRole,
            siblingJsonExists: Boolean = false,
        ): HarmonyBinaryValidator.ValidationResult {
            val safeName = ModelCatalog.sanitizeFilename(logicalFileName)
            if (HarmonyBinaryValidator.isBlockedEngineFilename(safeName)) {
                return HarmonyBinaryValidator.validateBytes(ByteArray(0), safeName, expectedRole)
            }
            if (!tmpFile.isFile || !tmpFile.canRead() || tmpFile.length() <= 0L) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Imported file is missing, unreadable, or empty: $safeName",
                )
            }
            if (safeName.endsWith(".json", ignoreCase = true) &&
                (expectedRole == ModelRole.OVERLAY ||
                    expectedRole == ModelRole.IMAGE_PACK ||
                    expectedRole == ModelRole.AUDIO_PACK ||
                    expectedRole == ModelRole.QURAN_DB)
            ) {
                return HarmonyBinaryValidator.validateJsonManifestFile(
                    file = tmpFile,
                    expectedRole = expectedRole,
                    logicalFileName = safeName,
                )
            }
            if (expectedRole == ModelRole.IMAGE_PACK &&
                safeName.endsWith(".q4img", ignoreCase = true) &&
                tmpFile.length() < HarmonyBinaryValidator.Q4IMG_HEADER_BYTES.toLong()
            ) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Image pack file is missing, unreadable, or truncated: $safeName",
                )
            }
            val prefix = runCatching {
                FileInputStream(tmpFile).use { fis ->
                    val buf = ByteArray(HarmonyBinaryValidator.HEADER_PEEK_BYTES)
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
                    errorMessage = "Failed reading header from $safeName: ${it.message}",
                )
            }
            return HarmonyBinaryValidator.validateBytes(
                headerBytes = prefix,
                fileName = safeName,
                expectedRole = expectedRole,
                siblingJsonExists = siblingJsonExists,
            )
        }

        /**
         * Fail-closed SAF import header & filename validator enforcing [HarmonyBinaryValidator]
         * engine-binary locks (`\x7fELF`, `.so`, `.apk`, `.dex`) and exact container magics.
         */
        fun validateSafImportBytes(
            headerBytes: ByteArray,
            fileName: String,
            siblingJsonExists: Boolean = false,
        ): HarmonyBinaryValidator.ValidationResult {
            val safeName = ModelCatalog.sanitizeFilename(fileName)
            if (HarmonyBinaryValidator.isBlockedEngineFilename(safeName)) {
                return HarmonyBinaryValidator.validateBytes(ByteArray(0), safeName, ModelRole.TRUNK)
            }
            val lower = safeName.lowercase(Locale.ROOT)
            val isKnownJsonManifest = isKnownJsonManifestFilename(safeName)
            if ((!isKnownJsonManifest && headerBytes.size < 4) || (isKnownJsonManifest && headerBytes.size < 2)) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "File too small (< 4 bytes) to be a valid Harmony model artifact: $safeName",
                )
            }
            val magic = if (headerBytes.size >= 4) {
                ByteBuffer.wrap(headerBytes, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
            } else {
                0
            }
            if (headerBytes.size >= 4 && magic == HarmonyBinaryValidator.MAGIC_ELF) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    magicTag = "ELF",
                    errorMessage = HarmonyBinaryValidator.ENGINE_LOCK_ERROR,
                    isBlockedEngineBinary = true,
                )
            }
            if (isKnownJsonManifest) {
                return if (HarmonyBinaryValidator.hasValidJsonHeader(headerBytes)) {
                    HarmonyBinaryValidator.ValidationResult(
                        valid = true,
                        detectedRole = inferJsonManifestRole(safeName),
                        magicTag = "JSON",
                        badgeLabel = "Companion Manifest JSON ($safeName)",
                    )
                } else {
                    HarmonyBinaryValidator.ValidationResult(
                        valid = false,
                        errorMessage = "Invalid JSON manifest header in $safeName",
                    )
                }
            }

            val inferredRole = ModelRole.fromWire("", safeName)
            return when (inferredRole) {
                ModelRole.OVERLAY -> {
                    val res = HarmonyBinaryValidator.validateBytes(
                        headerBytes = headerBytes,
                        fileName = safeName,
                        expectedRole = ModelRole.OVERLAY,
                        siblingJsonExists = siblingJsonExists,
                    )
                    if (!res.valid && !res.isBlockedEngineBinary && !res.isRawGguf && lower.endsWith(".q4sc")) {
                        res.copy(valid = true)
                    } else {
                        res
                    }
                }
                ModelRole.OTHER -> HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Unsupported model file format: $safeName",
                )
                else -> HarmonyBinaryValidator.validateBytes(
                    headerBytes = headerBytes,
                    fileName = safeName,
                    expectedRole = inferredRole,
                    siblingJsonExists = siblingJsonExists,
                )
            }
        }

        fun validateSafImportFile(
            file: File,
            logicalFileName: String = file.name,
            siblingJsonExists: Boolean = false,
        ): HarmonyBinaryValidator.ValidationResult {
            if (!file.isFile || !file.canRead() || file.length() <= 0L) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Imported file is missing, unreadable, or empty: $logicalFileName",
                )
            }
            val safeName = ModelCatalog.sanitizeFilename(logicalFileName)
            if (isKnownJsonManifestFilename(safeName)) {
                return HarmonyBinaryValidator.validateJsonManifestFile(
                    file = file,
                    expectedRole = inferJsonManifestRole(safeName),
                    logicalFileName = safeName,
                )
            }
            if (safeName.endsWith(".q4img", ignoreCase = true) &&
                file.length() < HarmonyBinaryValidator.Q4IMG_HEADER_BYTES.toLong()
            ) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Image pack file is missing, unreadable, or truncated: $safeName",
                )
            }
            val prefix = runCatching {
                val buf = ByteArray(896)
                FileInputStream(file).use { fis ->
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
                    errorMessage = "Failed reading imported file header: ${it.message}",
                )
            }
            return validateSafImportBytes(prefix, logicalFileName, siblingJsonExists)
        }

        /**
         * Resolves generation-consistent local artifacts for engine startup:
         *  - V5-A trunk pairs strictly with V5-A `.q4sc` overlay (never cross-applies V4 `.q4sc`!)
         *    and prefers unified `dflash2_harmony_v5_ac_swift_w4q8.q4d` (falling back to any `.q4d`).
         *  - V4 trunk pairs strictly with V4 `.q4sc` overlay and prefers OceanZ `.q4d`.
         */
        fun resolvePairedLocalArtifacts(
            files: List<LocalModelFile>,
            selectedTrunkFilename: String = "",
            selectedEngramFilename: String = "",
        ): PairedLocalArtifacts {
            val complete = files.filter { !it.isPartial }
            val trunks = complete.filter { it.role == ModelRole.TRUNK }
            // Prefer Harmony v5.0 trunk when verified on disk, cleanly falling back to runnable v4.1
            // Core trunk (zero lockout across in-place v4.2.2 -> v5.0 upgrades).
            val trunk = trunks.firstOrNull { it.file.name == selectedTrunkFilename }
                ?: trunks
                    .filter { ModelCatalog.isV50GenerationFilename(it.file.name) }
                    .maxByOrNull { it.file.name.lowercase(Locale.ROOT) }
                ?: trunks.firstOrNull { it.file.name.equals(ModelCatalog.V8_TRUNK_FILENAME, ignoreCase = true) }
                ?: trunks
                    .filter { ModelCatalog.isV41GenerationFilename(it.file.name) }
                    .maxByOrNull { it.file.name.lowercase(Locale.ROOT) }
                ?: trunks.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V8 }
                ?: trunks.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V7 }
                ?: trunks.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V6B }
                ?: trunks.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V5A }
                ?: trunks.firstOrNull()
            val gen = trunk?.let { ModelCatalog.detectGeneration(it.file.name) } ?: ModelGeneration.V8

            val tok = complete.firstOrNull { it.role == ModelRole.TOKENIZER }
            val engrams = complete.filter { it.role == ModelRole.ENGRAM }
            val engram = engrams.firstOrNull {
                selectedEngramFilename.isNotBlank() && it.file.name == selectedEngramFilename
            } ?: engrams.firstOrNull {
                it.file.name.contains("q4", ignoreCase = true) && !it.file.name.contains("i8", ignoreCase = true)
            } ?: engrams.firstOrNull()

            val drafters = complete.filter { it.role == ModelRole.DFLASH2 }
            val dflash = when (gen) {
                ModelGeneration.V50 -> drafters.firstOrNull { it.file.name.equals(ModelCatalog.V50_DFLASH2_FILENAME, ignoreCase = true) }
                    ?: drafters.firstOrNull { ModelCatalog.isV50GenerationFilename(it.file.name) }
                    ?: drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V50 }
                    ?: drafters.firstOrNull { it.file.name.equals(ModelCatalog.V8_DFLASH2_FILENAME, ignoreCase = true) }
                    ?: drafters.firstOrNull()
                ModelGeneration.V8 -> drafters.firstOrNull { it.file.name.equals(ModelCatalog.V8_DFLASH2_FILENAME, ignoreCase = true) }
                    ?: drafters.firstOrNull { ModelCatalog.isV41GenerationFilename(it.file.name) }
                    ?: drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V8 }
                    ?: drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V7 }
                    ?: drafters.firstOrNull()
                ModelGeneration.V7 -> drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V7 }
                    ?: drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V8 }
                    ?: drafters.firstOrNull { it.file.name.equals(ModelCatalog.V6B_DFLASH2_FILENAME, ignoreCase = true) }
                    ?: drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V6B }
                    ?: drafters.firstOrNull()
                ModelGeneration.V6B -> drafters.firstOrNull { it.file.name.equals(ModelCatalog.V6B_DFLASH2_FILENAME, ignoreCase = true) }
                    ?: drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V6B }
                    ?: drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V5A }
                    ?: drafters.firstOrNull()
                ModelGeneration.V5A -> drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V5A }
                    ?: drafters.firstOrNull()
                else -> drafters.firstOrNull { ModelCatalog.detectGeneration(it.file.name) == ModelGeneration.V4 }
                    ?: drafters.firstOrNull()
            }

            val vision = complete.firstOrNull { it.role == ModelRole.VISION }

            // Fail-closed generation matching for .q4sc dense attention overlays (never mix V4/V5-A/V6-B/V7/V8/V50
            // and never conflate lm_head_2bit_fwht128_v6b.q4sc with Swift attention overlays!)
            val overlays = complete.filter { it.role == ModelRole.OVERLAY }
            val swiftOverlays = overlays.filter { !it.file.name.contains("lm_head", ignoreCase = true) }
            val overlay = when (gen) {
                ModelGeneration.V50 -> swiftOverlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    og == ModelGeneration.V50 || og == ModelGeneration.SHARED
                }
                ModelGeneration.V8 -> swiftOverlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    og == ModelGeneration.V8 || og == ModelGeneration.SHARED
                }
                ModelGeneration.V7 -> swiftOverlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    og == ModelGeneration.V7 || og == ModelGeneration.SHARED
                }
                ModelGeneration.V6B -> swiftOverlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    og == ModelGeneration.V6B || og == ModelGeneration.SHARED
                }
                ModelGeneration.V5A -> swiftOverlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    og == ModelGeneration.V5A || og == ModelGeneration.SHARED
                }
                ModelGeneration.V4 -> swiftOverlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    og == ModelGeneration.V4 || og == ModelGeneration.SHARED
                }
                ModelGeneration.SHARED -> swiftOverlays.firstOrNull()
            }
            val lmHeadW2Overlay = when (gen) {
                ModelGeneration.V50 -> overlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    it.file.name.contains("lm_head", ignoreCase = true) &&
                        (og == ModelGeneration.V50 || og == ModelGeneration.SHARED)
                }
                ModelGeneration.V8 -> overlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    it.file.name.contains("lm_head", ignoreCase = true) &&
                        (og == ModelGeneration.V8 || og == ModelGeneration.SHARED)
                }
                ModelGeneration.V7 -> overlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    it.file.name.contains("lm_head", ignoreCase = true) &&
                        (og == ModelGeneration.V7 || og == ModelGeneration.SHARED)
                }
                ModelGeneration.V6B -> overlays.firstOrNull {
                    val og = ModelCatalog.detectGeneration(it.file.name)
                    it.file.name.contains("lm_head", ignoreCase = true) &&
                        (og == ModelGeneration.V6B || og == ModelGeneration.SHARED)
                }
                else -> null
            }

            val quranDb = complete.firstOrNull {
                it.role == ModelRole.QURAN_DB && it.file.name.endsWith(".q4qr", ignoreCase = true)
            }
            val warmseed = complete.firstOrNull { it.role == ModelRole.WARMSEED }
            val frspecFiles = complete.filter {
                it.role == ModelRole.PROFILE && it.file.name.endsWith(".q4vp", ignoreCase = true)
            }
            val frspecVocab = if (gen == ModelGeneration.V50) {
                frspecFiles.firstOrNull { it.file.name.equals(ModelCatalog.V50_FRSPEC_VOCAB_FILENAME, ignoreCase = true) }
                    ?: frspecFiles.firstOrNull { ModelCatalog.isV50GenerationFilename(it.file.name) }
                    ?: frspecFiles.firstOrNull()
            } else {
                frspecFiles.firstOrNull { it.file.name.equals(ModelCatalog.V8_FRSPEC_VOCAB_FILENAME, ignoreCase = true) }
                    ?: frspecFiles.firstOrNull()
            }
            val trunkStem = trunk?.file?.name
                ?.removeSuffix(".q4rm")
                ?.removeSuffix(".Q4RM")
                .orEmpty()
            val permFiles = complete.filter {
                it.role == ModelRole.PROFILE && it.file.name.endsWith(".q4ep", ignoreCase = true)
            }
            val expertPerm = (if (trunkStem.isNotBlank()) {
                permFiles.firstOrNull { it.file.name.equals("$trunkStem.q4ep", ignoreCase = true) }
            } else {
                null
            })
                ?: if (gen == ModelGeneration.V50) {
                    permFiles.firstOrNull { it.file.name.equals(ModelCatalog.V50_EXPERT_PERM_FILENAME, ignoreCase = true) }
                        ?: permFiles.firstOrNull { ModelCatalog.isV50GenerationFilename(it.file.name) }
                } else {
                    (if (trunk != null && ModelCatalog.isV41GenerationFilename(trunk.file.name)) {
                        permFiles.firstOrNull { it.file.name.equals(ModelCatalog.V8_EXPERT_PERM_FILENAME, ignoreCase = true) }
                    } else {
                        null
                    })
                        ?: permFiles.firstOrNull { it.file.name.equals("expert_perm_v7.q4ep", ignoreCase = true) }
                        ?: permFiles.firstOrNull { it.file.name.equals("expert_perm.q4ep", ignoreCase = true) }
                        ?: permFiles.firstOrNull { !ModelCatalog.isV50GenerationFilename(it.file.name) }
                }

            val profileFiles = complete.filter {
                it.role == ModelRole.PROFILE && it.file.name.endsWith(".q4p", ignoreCase = true)
            }
            val expertProfile = (if (trunkStem.isNotBlank()) {
                profileFiles.firstOrNull { it.file.name.equals("$trunkStem.q4p", ignoreCase = true) }
            } else {
                null
            })
                ?: if (gen == ModelGeneration.V50) {
                    profileFiles.firstOrNull { it.file.name.equals(ModelCatalog.V50_EXPERT_FREQ_FILENAME, ignoreCase = true) }
                        ?: profileFiles.firstOrNull { ModelCatalog.isV50GenerationFilename(it.file.name) }
                } else {
                    (if (trunk != null && ModelCatalog.isV41GenerationFilename(trunk.file.name)) {
                        profileFiles.firstOrNull { it.file.name.equals(ModelCatalog.V8_EXPERT_FREQ_FILENAME, ignoreCase = true) }
                    } else {
                        null
                    })
                        ?: profileFiles.firstOrNull { it.file.name.equals("expert_freq_v7_40x256.q4p", ignoreCase = true) }
                        ?: profileFiles.firstOrNull { it.file.name.equals("expert_freq_40x256.q4p", ignoreCase = true) }
                        ?: profileFiles.firstOrNull { it.file.name.equals("expert_freq.q4p", ignoreCase = true) }
                        ?: profileFiles.firstOrNull { !ModelCatalog.isV50GenerationFilename(it.file.name) }
                }

            return PairedLocalArtifacts(
                trunk = trunk,
                trunkGeneration = gen,
                tokenizer = tok,
                engram = engram,
                dflash2 = dflash,
                vision = vision,
                overlay = overlay,
                lmHeadW2Overlay = lmHeadW2Overlay,
                quranDb = quranDb,
                warmseed = warmseed,
                frspecVocab = frspecVocab,
                expertPerm = expertPerm,
                expertProfile = expertProfile,
            )
        }

        /**
         * Fail-closed check matching native `q4_dense_overlay_apply_slabs()`:
         * requires both `<file>.q4sc` AND its non-empty companion `<file>.q4sc.json`.
         */
        fun isOverlayReady(q4scFile: File): Boolean {
            if (!q4scFile.isFile || q4scFile.length() <= 0L) return false
            val manifest = File(q4scFile.parentFile, "${q4scFile.name}.json")
            return manifest.isFile && manifest.length() > 0L
        }

        fun inspectPrefixCacheDir(cacheDir: File): PrefixCacheSummary {
            if (!cacheDir.isDirectory) return PrefixCacheSummary(cacheDir.absolutePath, 0, 0L)
            val entries = cacheDir.listFiles()?.filter {
                it.isFile && (it.name.endsWith(".q4pc", ignoreCase = true) || it.name.contains(".q4pc.tmp"))
            }.orEmpty()
            return PrefixCacheSummary(
                dirPath = cacheDir.absolutePath,
                fileCount = entries.size,
                totalBytes = entries.sumOf { it.length() },
            )
        }

        fun clearPrefixCacheDir(cacheDir: File): Pair<Int, Long> {
            if (!cacheDir.isDirectory) return 0 to 0L
            val entries = cacheDir.listFiles()?.filter {
                it.isFile && (it.name.endsWith(".q4pc", ignoreCase = true) || it.name.contains(".q4pc.tmp"))
            }.orEmpty()
            var removed = 0
            var freed = 0L
            for (f in entries) {
                val sz = f.length()
                if (f.delete()) {
                    removed++
                    freed += sz
                }
            }
            return removed to freed
        }

        fun inspectStateCacheDir(stateDir: File): PrefixCacheSummary {
            if (!stateDir.isDirectory) return PrefixCacheSummary(stateDir.absolutePath, 0, 0L)
            val entries = stateDir.listFiles()?.filter {
                it.isFile && (it.name.endsWith(".q4state", ignoreCase = true) || it.name.contains(".q4state.tmp"))
            }.orEmpty()
            return PrefixCacheSummary(
                dirPath = stateDir.absolutePath,
                fileCount = entries.size,
                totalBytes = entries.sumOf { it.length() },
            )
        }

        /**
         * Pure-JVM batch priority sorter (#223 item 1 P0): deduplicates by sanitized filename
         * and orders small companions/metadata (`<= 64 MiB`) first, then Core/required artifacts,
         * then optional large blobs in ascending `sizeBytes` order so multi-GB trunk/Engram files
         * never invert queue priority ahead of `.json` / `.q4t` / `.q4ep` / `.q4p` companions.
         */
        fun prioritizeArtifactsForBatch(artifacts: List<ModelArtifact>): List<ModelArtifact> {
            if (artifacts.size <= 1) return artifacts
            val dedup = LinkedHashMap<String, Pair<Int, ModelArtifact>>(artifacts.size)
            artifacts.forEachIndexed { idx, art ->
                val key = ModelCatalog.sanitizeFilename(art.filename)
                if (key.isNotEmpty() && key !in dedup) {
                    dedup[key] = idx to art
                }
            }
            fun isCore(art: ModelArtifact): Boolean =
                art.required || (art.role != ModelRole.IMAGE_PACK && art.role != ModelRole.AUDIO_PACK)

            return dedup.values
                .sortedWith(
                    compareBy<Pair<Int, ModelArtifact>>(
                        { (_, art) ->
                            when {
                                art.sizeBytes in 1L..ModelTransferJobService.SMALL_PRIORITY_MAX_BYTES -> 0
                                isCore(art) -> 1
                                else -> 2
                            }
                        },
                        { (_, art) -> if (isCore(art)) 0 else 1 },
                        { (_, art) -> if (art.sizeBytes > 0L) art.sizeBytes else Long.MAX_VALUE },
                        { (idx, _) -> idx },
                    ),
                )
                .map { it.second }
        }

        fun clearStateCacheDir(stateDir: File): Pair<Int, Long> {
            if (!stateDir.isDirectory) return 0 to 0L
            val entries = stateDir.listFiles()?.filter {
                it.isFile && (it.name.endsWith(".q4state", ignoreCase = true) || it.name.contains(".q4state.tmp"))
            }.orEmpty()
            var removed = 0
            var freed = 0L
            for (f in entries) {
                val sz = f.length()
                if (f.delete()) {
                    removed++
                    freed += sz
                }
            }
            return removed to freed
        }
    }
}
