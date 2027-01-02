// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.engine.EngineCapabilities
import com.harmony.qwen4.engine.VoiceNpuStatusResolver
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.DownloadProgressBus
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyCorePackSpec
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ImageModelPack
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelDownloadWorker
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.SafZeroCopyByomMount
import com.harmony.qwen4.models.StoragePreflight
import com.harmony.qwen4.models.V4ToV5UpgradeStrategy
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.engine.HarmonyEngineService
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.isAudioPackFilename

/**
 * Model catalog, 3-pack downloads, BYOM profiles, SAF imports, and local storage controller.
 */
internal class HarmonyDownloadStorageController(private val vm: HarmonyViewModel) {

    @Volatile
    private var activeV5CorePackSpec: HarmonyCorePackSpec? = HarmonyPackCatalog.V50_CORE_PACK

    private fun resolveEffectiveCorePackSpec(): HarmonyCorePackSpec =
        activeV5CorePackSpec?.takeIf { it.isLiveDownloadable } ?: HarmonyPackCatalog.CORE_PACK

    private fun hasSupersededLegacyFilesOnDisk(
        installedNames: Set<String>,
        coreSpec: HarmonyCorePackSpec,
    ): Boolean {
        val targetLower = coreSpec.toModelArtifacts().flatMap { art ->
            buildList {
                add(art.filename.lowercase(Locale.ROOT))
                if (art.companionFilename.isNotBlank()) add(art.companionFilename.lowercase(Locale.ROOT))
            }
        }.toSet()
        val supersededLower = StoragePreflight.LEGACY_V4_SUPERSEDED_CORE_FILENAMES +
            StoragePreflight.LEGACY_NON_TRUNK_RETIRED_FILENAMES +
            coreSpec.replacesLegacyFiles.map { it.lowercase(Locale.ROOT) }
        return installedNames.any { name ->
            val lower = name.lowercase(Locale.ROOT)
            lower in supersededLower && lower !in targetLower
        }
    }

    internal fun getCachedOrComputeModelSha256(file: File): Pair<String, Boolean> = with(vm) {
        modelFingerprintCache.getOrComputeSha256(file)
    }

    internal fun observeSharedDownloadBus() {
        with(vm) {
            viewModelScope.launch {
                DownloadProgressBus.transfers.collect { map ->
                    val uiMap = map.mapValues { (_, st) ->
                        DownloadUiState(
                            filename = st.filename,
                            state = st.state,
                            percent = st.percent,
                            bytesDone = st.bytesDone,
                            bytesTotal = st.bytesTotal,
                            speedBps = st.speedBps,
                            activeStreams = st.activeStreams,
                            maxStreams = st.maxStreams,
                            etaSeconds = st.etaSeconds,
                            error = st.error,
                        )
                    }
                    _ui.update { cur ->
                        var nextBanner = cur.engineStatusBanner
                        if (cur.onboardingAutoStartPending && cur.onboardingBundleFiles.isNotEmpty()) {
                            val installedNow = cur.localFiles.asSequence()
                                .filter { !it.isPartial }
                                .map { it.file.name }
                                .toSet()
                            val remainingCore = cur.onboardingBundleFiles.count { fname ->
                                fname !in installedNow && uiMap[fname]?.state != "SUCCEEDED"
                            }
                            if (remainingCore > 0 &&
                                (nextBanner.isBlank() ||
                                    nextBanner.startsWith("Setting up Harmony (") ||
                                    nextBanner.startsWith("جارٍ إعداد هارموني ("))
                            ) {
                                nextBanner = stringsForLanguage(resolveIsArabic(cur.appLanguage))
                                    .bannerSettingUpCore(remainingCore)
                            }
                        }
                        cur.copy(downloads = uiMap, engineStatusBanner = nextBanner)
                    }
                    if (map.values.any { it.state == "RUNNING" }) {
                        val nowMs = SystemClock.elapsedRealtime()
                        val prevMs = lastLiveStorageRefreshMs.get()
                        if (nowMs - prevMs >= 10_000L && lastLiveStorageRefreshMs.compareAndSet(prevMs, nowMs)) {
                            viewModelScope.launch(Dispatchers.IO) {
                                val activeNames = _ui.value.downloads.keys
                                val freshStorage = repo.getStorageSummary(activeNames)
                                _ui.update { it.copy(storageSummary = freshStorage) }
                            }
                        }
                    }
                    if (map.values.any { it.state == "SUCCEEDED" && isAudioPackFilename(it.filename) }) {
                        refreshAudioPacksStatus()
                    }
                }
            }
            viewModelScope.launch {
                DownloadProgressBus.completedCount.collect { count ->
                    if (count > 0L) {
                        onDownloadCompletedRefresh()
                    }
                }
            }
        }
    }

    internal fun observeWorkDownloads() {
        with(vm) {
            viewModelScope.launch {
                // Initialize WorkManager SQLite store off the Main thread to keep cold-start Frame 1 unblocked.
                val wm = withContext(Dispatchers.IO) { WorkManager.getInstance(appContext) }
                wm.getWorkInfosByTagFlow(ModelRepository.WORK_TAG_MODEL_DL)
                    .collect { infos ->
                        var anyFinished = false
                        val wmMap = mutableMapOf<String, DownloadUiState>()
                        for (info in infos) {
                            val fileTag = info.tags.firstOrNull { it.startsWith("file:") }?.removePrefix("file:")
                            val fname = info.progress.getString(ModelDownloadWorker.KEY_FILENAME)
                                ?: info.outputData.getString(ModelDownloadWorker.KEY_FILENAME)
                                ?: fileTag
                                ?: continue
                            if (info.state == WorkInfo.State.SUCCEEDED) anyFinished = true
                            if (info.state == WorkInfo.State.RUNNING || info.state == WorkInfo.State.ENQUEUED || info.state == WorkInfo.State.FAILED) {
                                wmMap[fname] = DownloadUiState(
                                    filename = fname,
                                    state = info.state.name,
                                    percent = info.progress.getInt(ModelDownloadWorker.KEY_PERCENT, 0),
                                    bytesDone = info.progress.getLong(ModelDownloadWorker.KEY_BYTES_DONE, 0L),
                                    bytesTotal = info.progress.getLong(ModelDownloadWorker.KEY_BYTES_TOTAL, 0L),
                                    speedBps = info.progress.getLong(ModelDownloadWorker.KEY_SPEED_BPS, 0L),
                                    activeStreams = info.progress.getInt(ModelDownloadWorker.KEY_ACTIVE_STREAMS, 1),
                                    maxStreams = info.progress.getInt(ModelDownloadWorker.KEY_MAX_STREAMS, 1),
                                    etaSeconds = info.progress.getLong(ModelDownloadWorker.KEY_ETA_SECONDS, -1L),
                                    error = info.outputData.getString(ModelDownloadWorker.KEY_ERROR).orEmpty(),
                                )
                            }
                        }
                        if (wmMap.isNotEmpty()) {
                            _ui.update { cur -> cur.copy(downloads = cur.downloads + wmMap) }
                        }
                        if (anyFinished) {
                            onDownloadCompletedRefresh()
                        }
                    }
            }
        }
    }

    internal suspend fun onDownloadCompletedRefresh() {
        with(vm) {
            val files = withContext(Dispatchers.IO) { repo.listLocalFiles(prefs.customExternalModelDir) }
            refreshLocalModels()
            refreshAudioPacksStatus()
            val cur = _ui.value
            // Atomic v4.2.2 -> v5.0 reclaim: once every active Core Pack artifact is verified on disk,
            // confirm `:engine` is stopped before unlinking superseded legacy weights.
            val coreSpec = resolveEffectiveCorePackSpec()
            val installedNow = files.filter { !it.isPartial }.map { it.file.name }.toSet()
            val shouldCheckReclaim = coreSpec.schema == HarmonyPackCatalog.CORE_PACK_MANIFEST_SCHEMA_V2 ||
                coreSpec.replacesLegacyFiles.isNotEmpty() ||
                hasSupersededLegacyFilesOnDisk(installedNow, coreSpec)
            if (shouldCheckReclaim) {
                val coreArtifacts = coreSpec.toModelArtifacts()
                val allV5Present = coreArtifacts.isNotEmpty() && coreArtifacts.all { art ->
                    art.filename in installedNow &&
                        (art.companionFilename.isBlank() || art.companionFilename in installedNow)
                }
                val hasLegacyToReclaim = hasSupersededLegacyFilesOnDisk(installedNow, coreSpec)
                if (allV5Present && hasLegacyToReclaim) {
                    val engineStopped = if (cur.telemetry.running && cur.telemetry.attachedExternal) {
                        false
                    } else if (cur.telemetry.running || engineStartOrRunning.get()) {
                        engineLifecycleController.awaitEngineStopped()
                    } else {
                        true
                    }
                    if (engineStopped) {
                        val reclaim = withContext(Dispatchers.IO) {
                            runCatching { WaraqaOcrService.close() }
                            runCatching { offlineAudioOrchestrator.quiesceAndReleaseNativeSession() }
                            runCatching { repo.commitAtomicV4ToV5Reclaim(coreSpec) }.getOrNull()
                        }
                        if (reclaim != null && reclaim.reclaimedFilenames.isNotEmpty()) {
                            refreshLocalModels()
                        }
                    }
                }
            }
            if (cur.onboardingAutoStartPending && cur.onboardingBundleFiles.isNotEmpty()) {
                val installedNames = files.filter { !it.isPartial }.map { it.file.name }.toSet()
                if (cur.onboardingBundleFiles.all { it in installedNames }) {
                    if (uiForeground.value) {
                        _ui.update {
                            it.copy(
                                onboardingAutoStartPending = false,
                                engineStatusBanner = stringsForLanguage(resolveIsArabic(it.appLanguage))
                                    .bannerDownloadVerifiedStarting,
                            )
                        }
                        startEngine()
                    } else {
                        _ui.update {
                            it.copy(
                                onboardingAutoStartPending = false,
                                engineStatusBanner = stringsForLanguage(resolveIsArabic(it.appLanguage))
                                    .bannerDownloadVerifiedOpenToStart,
                            )
                        }
                    }
                } else {
                    val remainingCore = cur.onboardingBundleFiles.count { it !in installedNames }
                    if (remainingCore > 0) {
                        _ui.update { st ->
                            val b = st.engineStatusBanner
                            if (b.isBlank() || b.startsWith("Setting up Harmony (") || b.startsWith("جارٍ إعداد هارموني (")) {
                                st.copy(
                                    engineStatusBanner = stringsForLanguage(resolveIsArabic(st.appLanguage))
                                        .bannerSettingUpCore(remainingCore),
                                )
                            } else {
                                st
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun isActiveNetworkMetered(): Boolean {
        return with(vm) {
            return runCatching {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                cm?.isActiveNetworkMetered == true
            }.getOrDefault(false)
        }
    }

    internal fun downloadOptionalCatalogPack(filename: String): Boolean {
        return with(vm) {
            val art = _ui.value.catalog.firstOrNull { it.filename.equals(filename, ignoreCase = true) }
                ?: ModelCatalog.defaultArtifacts.firstOrNull { it.filename.equals(filename, ignoreCase = true) }
                ?: return false
            startArtifactDownload(art)
            return true
        }
    }

    internal fun downloadMatchingSwiftOverlay(): String {
        return with(vm) {
            val cur = _ui.value
            val paired = ModelRepository.resolvePairedLocalArtifacts(cur.localFiles, cur.selectedModelFile)
            val trunkName = paired.trunk?.file?.name ?: cur.selectedModelFile
            val overlayArt = ModelCatalog.resolveOverlayForTrunk(trunkName, cur.catalog)
                ?: return "No Swift overlay found in catalog."
            if (overlayArt.generation == ModelGeneration.V5A && overlayArt.sha256.length != 64) {
                val msg = "V5-A Swift overlay unlocks automatically once manifest.json publishes."
                _ui.update { it.copy(manifestNotice = msg) }
                return msg
            }
            startArtifactDownload(overlayArt)
            return "Downloading ${overlayArt.filename} (+0 B RAM) via 8-stream parallel HTTPS…"
        }
    }

    internal fun startV5aUpgrade(): String {
        return with(vm) {
            val cur = _ui.value
            val mig = cur.v4Migration
            val target = mig.v5aArtifact ?: return "V6-B artifact is not yet in the catalog."
            val targetLabel = if (ModelCatalog.detectGeneration(target.filename) == ModelGeneration.V6B) "V6-B" else "V5-A"
            if (!mig.v5aLiveDownloadable) {
                val msg = "Harmony $targetLabel is awaiting live release in manifest.json; your installed trunk remains fully active."
                _ui.update { it.copy(manifestNotice = msg) }
                return msg
            }
            startArtifactDownload(target)
            val pairedDflash = ModelCatalog.resolveDrafterForTrunk(target.filename, cur.catalog)
            if (pairedDflash != null && pairedDflash.sha256.length == 64) {
                val hasIt = cur.localFiles.any { !it.isPartial && it.file.name == pairedDflash.filename }
                if (!hasIt) startArtifactDownload(pairedDflash)
            }
            val pairedLmHead = ModelCatalog.resolveLmHeadW2OverlayForTrunk(target.filename, cur.catalog)
            if (pairedLmHead != null && pairedLmHead.sha256.length == 64) {
                val hasLmHead = cur.localFiles.any { !it.isPartial && it.file.name == pairedLmHead.filename }
                if (!hasLmHead) startArtifactDownload(pairedLmHead)
            }
            return "Downloading Harmony $targetLabel trunk via 8-stream parallel HTTPS (existing weights kept intact)…"
        }
    }

    internal fun refreshLocalModels() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val files = repo.listLocalFiles(prefs.customExternalModelDir)
                val activeNames = _ui.value.downloads.keys
                val pausedDownloads = repo.listPausedResumableDownloads(
                    catalog = HarmonyPackCatalog.buildResumableDownloadCatalog(
                        coreSpec = resolveEffectiveCorePackSpec(),
                        catalog = _ui.value.catalog,
                    ),
                    activeFilenames = activeNames,
                ).map { it.filename }
                val storage = repo.getStorageSummary(activeNames)
                val pcSummary = repo.getPrefixCacheSummary(prefs)
                val stSummary = repo.getStateCacheSummary()
                var sel = prefs.selectedModelFile
                if (sel.isBlank()) {
                    sel = files.firstOrNull { it.role == ModelRole.TRUNK && !it.isPartial }?.file?.name.orEmpty()
                    if (sel.isNotBlank()) prefs.selectedModelFile = sel
                }
                var selEngram = prefs.selectedEngramFile
                val completeEngrams = files.filter { it.role == ModelRole.ENGRAM && !it.isPartial }
                if (selEngram.isNotBlank() && completeEngrams.none { it.file.name == selEngram }) {
                    selEngram = ""
                    prefs.selectedEngramFile = ""
                }
                if (selEngram.isBlank() && completeEngrams.isNotEmpty()) {
                    selEngram = ModelRepository.resolvePairedLocalArtifacts(files, sel, "").engram?.file?.name.orEmpty()
                    if (selEngram.isNotBlank()) prefs.selectedEngramFile = selEngram
                }
                val installedImgPacks = runCatching {
                    ImageModelCatalog.findAllInstalledOfficialPacks(ImageModelCatalog.imageModelsDir(appContext))
                }.getOrDefault(emptyList())
                val activeImgPack = installedImgPacks.firstOrNull { it.packId == prefs.selectedImagePackId }
                    ?: installedImgPacks.firstOrNull()
                val turathOcrInstalled = files.any {
                    !it.isPartial && it.file.name.equals(ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME, ignoreCase = true)
                }
                val audioStatus = runCatching { offlineAudioOrchestrator.inspectPacks() }.getOrNull()
                val audioNativeReady = offlineAudioOrchestrator.isNativeEngineAvailable
                val audioCaps = runCatching { offlineAudioOrchestrator.queryCapabilities() }.getOrNull()
                val imgAddonsDir = ImageModelCatalog.imageModelsDir(appContext)
                val taef2Installed = runCatching {
                    ImageModelCatalog.findInstalledTaef2PreviewFile(imgAddonsDir) != null
                }.getOrDefault(false)
                val upscalerInstalled = runCatching {
                    ImageModelCatalog.findInstalledUpscalerFile(imgAddonsDir, prefs.flux2UpscalerChoice) != null
                }.getOrDefault(false)
                val activeTrunkGen = ModelRepository.resolvePairedLocalArtifacts(files, sel, selEngram).trunk?.let {
                    ModelCatalog.detectGeneration(it.file.name)
                } ?: sel.takeIf { it.isNotBlank() }?.let(ModelCatalog::detectGeneration)
                val aceRes = runCatching {
                    repo.verifyAceGspArtifact(prefs.customExternalModelDir, trunkGeneration = activeTrunkGen)
                }.getOrNull()
                val persistedSafUris = SafZeroCopyByomMount.listPersistedReadUriStrings(appContext)
                _ui.update { cur ->
                    withDerivedEngineState(
                        cur.copy(
                            localFiles = files,
                            localFilesLoaded = true,
                            persistedSafReadUris = persistedSafUris,
                            pausedResumableDownloads = pausedDownloads,
                            storageSummary = storage,
                            prefixCacheSummary = pcSummary,
                            stateCacheSummary = stSummary,
                            selectedModelFile = sel,
                            selectedEngramFile = selEngram,
                            selectedImagePackId = prefs.selectedImagePackId,
                            installedImagePackIds = installedImgPacks.map { it.packId }.toSet(),
                            installedImagePackName = activeImgPack?.displayName,
                            activeImagePackLicense = activeImgPack?.licenseSpdx
                                ?: ImageModelCatalog.defaultOfficialPack().licenseSpdx,
                            flux2Taef2Installed = taef2Installed,
                            flux2UpscalerInstalled = upscalerInstalled,
                            turathOcrPackInstalled = turathOcrInstalled,
                            audioAsrPackInstalled = audioStatus?.asrValid ?: cur.audioAsrPackInstalled,
                            cohereAsrPackInstalled = audioStatus?.cohereAsrValid ?: cur.cohereAsrPackInstalled,
                            tinyAsrPackInstalled = audioStatus?.tinyAsrValid ?: cur.tinyAsrPackInstalled,
                            audioTtsPackInstalled = audioStatus?.ttsValid ?: cur.audioTtsPackInstalled,
                            audioSmartTurnInstalled = audioStatus?.smartTurnValid ?: cur.audioSmartTurnInstalled,
                            audioTilawaPackInstalled = audioStatus?.tilawaPack?.isCompletePackReady ?: cur.audioTilawaPackInstalled,
                            audioNativeEngineLoaded = audioNativeReady,
                            audioNpuHmxSupported = audioCaps?.npuAudioHmxSupported ?: cur.audioNpuHmxSupported,
                            audioBackendName = audioCaps?.backend ?: cur.audioBackendName,
                            aceGspVerified = aceRes?.verified ?: cur.aceGspVerified,
                            aceGspStatusReason = aceRes?.reason ?: cur.aceGspStatusReason,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Re-enqueues any paused/reboot-interrupted `.part` + `.part.meta` downloads cleanly (`#35`).
     */
    internal fun resumePausedDownloads(): Int {
        return with(vm) {
            val cur = _ui.value
            val effectiveCatalog = HarmonyPackCatalog.buildResumableDownloadCatalog(
                coreSpec = resolveEffectiveCorePackSpec(),
                catalog = cur.catalog,
            )
            val paused = repo.listPausedResumableDownloads(
                catalog = effectiveCatalog,
                activeFilenames = cur.downloads.keys,
            )
            if (paused.isEmpty()) return 0
            val toResume = paused.mapNotNull { entry ->
                effectiveCatalog.firstOrNull { it.filename.equals(entry.filename, ignoreCase = true) }
            }
            val resumed = runCatching {
                repo.enqueueDownloadBatch(toResume, preferUidt = true, wifiOnly = cur.wifiOnlyDownloads).size
            }.getOrElse {
                var count = 0
                for (art in ModelRepository.prioritizeArtifactsForBatch(toResume)) {
                    runCatching {
                        repo.enqueueDownload(art, preferUidt = true, wifiOnly = cur.wifiOnlyDownloads)
                        count++
                    }
                }
                count
            }
            if (resumed > 0) {
                _ui.update {
                    it.copy(
                        engineStatusBanner = stringsForLanguage(resolveIsArabic(it.appLanguage))
                            .bannerResumingPausedDownloads(resumed),
                    )
                }
            }
            return resumed
        }
    }

    internal fun withDerivedEngineState(state: HarmonyUiState): HarmonyUiState {
        return with(vm) {
            val activeCustom = state.customProfiles.firstOrNull { it.id == state.activeCustomProfileId }
            val paired = ModelRepository.resolvePairedLocalArtifacts(
                files = state.localFiles,
                selectedTrunkFilename = state.selectedModelFile,
                selectedEngramFilename = state.selectedEngramFile,
            )
            val overlayReady = if (activeCustom != null) {
                activeCustom.overlayPath.isNotBlank() && ModelRepository.isOverlayReady(File(activeCustom.overlayPath))
            } else {
                paired.overlay?.file?.let { ModelRepository.isOverlayReady(it) } == true
            }
            val migration = if (activeCustom != null) {
                ModelCatalog.V4MigrationState(showBanner = false)
            } else {
                ModelCatalog.evaluateV4Migration(
                    localFiles = state.localFiles,
                    catalog = state.catalog,
                    dismissed = prefs.v4MigrationDismissed,
                )
            }
            val effectiveTrunkName = activeCustom?.effectiveTrunkLabel() ?: paired.trunk?.file?.name.orEmpty()
            val effectiveDrafterName = activeCustom?.let {
                if (it.drafterPath.isNotBlank()) SafZeroCopyByomMount.displayNameForPath(it.drafterPath) else ""
            } ?: paired.dflash2?.file?.name.orEmpty()
            val caps = EngineCapabilities.resolve(
                socTier = state.socProfile.tier,
                telemetry = state.telemetry,
                installedTrunkFilename = effectiveTrunkName,
                installedDrafterFilename = effectiveDrafterName,
                overlayInstalledReady = overlayReady,
                swiftOverlayEnabled = if (activeCustom != null) overlayReady else state.swiftOverlayEnabled,
                prefixCacheRamSlots = state.prefixCacheRamSlots,
                prefixCacheDiskFiles = state.prefixCacheSummary.fileCount,
                memTotalMb = state.memTotalMb,
                activeCustomProfileName = activeCustom?.displayName.orEmpty(),
            )
            val voiceNpuStatus = VoiceNpuStatusResolver.resolve(
                offloadEnabled = state.voiceHexagonNpuOffloadEnabled,
                audioNativeLoaded = state.audioNativeEngineLoaded,
                audioNpuHmxSupported = state.audioNpuHmxSupported,
                hasCdsprpc = state.deviceProbe.hasCdsprpc || state.fastRpcProbe?.ok == true,
                forceCpuFallback = prefs.cachedCpuFallback,
            )
            return state.copy(
                v4Migration = migration,
                engineCapabilities = caps,
                voiceNpuStatus = voiceNpuStatus,
            )
        }
    }

    internal fun cleanOrphanTempFiles() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val active = _ui.value.downloads.keys
                val (count, freed) = repo.cleanOrphanTempFiles(active)
                val mb = freed / (1024.0 * 1024.0)
                _ui.update {
                    it.copy(
                        verifyBanner = if (count > 0) {
                            String.format("Cleaned %d orphan temp file(s), reclaimed %.1f MiB.", count, mb)
                        } else {
                            "No orphan temporary files found."
                        },
                    )
                }
                refreshLocalModels()
            }
        }
    }

    internal fun refreshRemoteManifest() {
        with(vm) {
            viewModelScope.launch {
                val (items, notice) = repo.fetchRemoteCatalog()
                val v5Spec = repo.fetchV5CorePackManifest()
                if (v5Spec != null && v5Spec.isLiveDownloadable) {
                    activeV5CorePackSpec = v5Spec
                }
                val liveSpec = activeV5CorePackSpec?.takeIf { it.isLiveDownloadable }
                _ui.update { cur ->
                    withDerivedEngineState(
                        cur.copy(
                            catalog = items,
                            activeCorePackSpec = liveSpec,
                            manifestNotice = notice,
                        ),
                    )
                }
            }
        }
    }

    internal fun setWifiOnlyDownloads(enabled: Boolean) {
        with(vm) {
            prefs.wifiOnlyDownloads = enabled
            _ui.update { it.copy(wifiOnlyDownloads = enabled) }
        }
    }

    internal fun setOnboardingOptions(
        engram: EngramChoice = vm._ui.value.onboardingEngram,
        includeDflash2: Boolean = vm._ui.value.onboardingIncludeDflash2,
        includeVision: Boolean = vm._ui.value.onboardingIncludeVision,
    ) {
        with(vm) {
            _ui.update {
                it.copy(
                    onboardingEngram = engram,
                    onboardingIncludeDflash2 = includeDflash2,
                    onboardingIncludeVision = includeVision,
                )
            }
        }
    }

    internal fun setOnboardingIncludeImagePack(include: Boolean) {
        with(vm) {
            _ui.update { it.copy(onboardingIncludeImagePack = include) }
        }
    }

    internal fun startOneTapOnboardingDownload(
        preferMaxQuality: Boolean? = null,
        includeImagePack: Boolean? = null,
    ) {
        with(vm) {
            startOneTapOnboardingDownloadWithStatus(
                preferMaxQuality = preferMaxQuality,
                includeImagePack = includeImagePack,
            )
        }
    }

    internal fun startOneTapOnboardingDownloadWithStatus(
        preferMaxQuality: Boolean? = null,
        includeImagePack: Boolean? = null,
    ): String {
        return with(vm) {
            val cur = _ui.value
            val isAr = resolveIsArabic(cur.appLanguage)
            val strings = stringsForLanguage(isAr)
            if (cur.hardwareCompatibility.blocksOfficial35bDownload) {
                val msg = strings.packCoreLowRamNotice(cur.hardwareCompatibility.detectedRamGbLabel)
                _ui.update { it.copy(engineStatusBanner = msg) }
                return msg
            }
            val hasExistingI8OnDisk = cur.localFiles.any {
                !it.isPartial && it.file.name.equals(ModelCatalog.ENGRAM_I8_FILENAME, ignoreCase = true)
            }
            val chosenEngram = when {
                preferMaxQuality == true -> EngramChoice.I8_MAX
                preferMaxQuality == false -> EngramChoice.Q4_FAST
                hasExistingI8OnDisk && cur.onboardingEngram == EngramChoice.I8_MAX -> EngramChoice.I8_MAX
                else -> EngramChoice.Q4_FAST
            }
            // Simplified 3-Pack UX: Pack #1 (Core AI) resolves directly from HarmonyPackCatalog.CORE_PACK
            // so swapping CORE_PACK for Harmony V7 drives UI, download, pause, and delete consistently.
            // Pack #2 (Image Generation) and Pack #3 (Voice) are optional 1-click packs.
            val effectiveCatalog = ModelCatalog.mergeBuiltInDayOneDefaults(cur.catalog)
            val wantImagePack = includeImagePack ?: cur.onboardingIncludeImagePack
            val v5SpecOverride = activeV5CorePackSpec?.takeIf { it.isLiveDownloadable }
            val bundle = if (chosenEngram == EngramChoice.Q4_FAST && !wantImagePack) {
                if (v5SpecOverride != null) {
                    HarmonyPackCatalog.resolvePackArtifacts(
                        HarmonyPackId.CORE_AI,
                        effectiveCatalog,
                        v7CorePackOverride = v5SpecOverride,
                    )
                } else {
                    HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.CORE_AI, effectiveCatalog)
                }
            } else {
                ModelCatalog.defaultBundleArtifacts(
                    engramChoice = chosenEngram,
                    catalog = effectiveCatalog,
                    includeImagePack = wantImagePack,
                    includeVoicePack = false,
                )
            }
            if (bundle.isEmpty()) {
                return if (isAr) "حزمة الذكاء الأساسي غير متوفرة حالياً." else "Core AI pack unavailable right now."
            }
            val chosenEngramFilename = bundle.firstOrNull { it.role == ModelRole.ENGRAM }?.filename
                ?: ModelCatalog.engramFilenameFor(chosenEngram)
            prefs.selectedEngramFile = chosenEngramFilename
            prefs.disclaimerAccepted = true
            val installedNames = cur.localFiles.filter { !it.isPartial }.map { it.file.name }.toSet()
            val partialSizesByName = cur.localFiles.filter { it.isPartial }
                .associate { it.file.name.removeSuffix(".part") to it.sizeBytes.coerceAtLeast(0L) }
            val pending = bundle.filter { art ->
                art.filename !in installedNames ||
                    (art.companionFilename.isNotBlank() && art.companionFilename !in installedNames)
            }
            if (pending.isEmpty()) {
                _ui.update {
                    it.copy(
                        onboardingEngram = chosenEngram,
                        onboardingIncludeDflash2 = true,
                        onboardingIncludeVision = true,
                        onboardingIncludeImagePack = wantImagePack,
                        selectedEngramFile = chosenEngramFilename,
                        disclaimerAccepted = true,
                    )
                }
                startEngine()
                return strings.packBadgeInstalled
            }
            val pendingBytes = pending.sumOf { art ->
                val primaryMissingBytes = if (art.filename !in installedNames) {
                    val alreadyPartial = partialSizesByName[art.filename] ?: 0L
                    (art.sizeBytes.coerceAtLeast(0L) - alreadyPartial).coerceAtLeast(0L)
                } else {
                    0L
                }
                val companionMissingBytes = if (art.companionFilename.isNotBlank() && art.companionFilename !in installedNames) {
                    val alreadyCompPartial = partialSizesByName[art.companionFilename] ?: 0L
                    (art.companionSizeBytes.coerceAtLeast(0L) - alreadyCompPartial).coerceAtLeast(0L)
                } else {
                    0L
                }
                primaryMissingBytes + companionMissingBytes
            }
            val storage = repo.getStorageSummary(cur.downloads.keys)
            val coreSpec = resolveEffectiveCorePackSpec()
            val shouldPlanV4ToV5 = chosenEngram == EngramChoice.Q4_FAST &&
                !wantImagePack &&
                (coreSpec.schema == HarmonyPackCatalog.CORE_PACK_MANIFEST_SCHEMA_V2 ||
                    coreSpec.replacesLegacyFiles.isNotEmpty() ||
                    hasSupersededLegacyFilesOnDisk(installedNames, coreSpec))
            val v4ToV5Plan = if (shouldPlanV4ToV5) {
                repo.planV4ToV5Upgrade(coreSpec, cur.downloads.keys)
            } else {
                null
            }
            val effectiveNeedBytes = v4ToV5Plan?.deltaDownloadBytes ?: pendingBytes
            val hasSufficientRoom = if (v4ToV5Plan != null) {
                v4ToV5Plan.strategy != V4ToV5UpgradeStrategy.INSUFFICIENT_STORAGE_EVEN_AFTER_RECLAIM &&
                    v4ToV5Plan.strategy != V4ToV5UpgradeStrategy.CONFIRM_TRUNK_RECLAIM_BEFORE_DOWNLOAD
            } else {
                storage.hasRoomFor(pendingBytes)
            }
            if (!hasSufficientRoom) {
                val needLabel = HarmonyPackCatalog.formatPackGib(effectiveNeedBytes)
                val freeLabel = HarmonyPackCatalog.formatPackGib(storage.freeBytes)
                val msg = if (isAr) {
                    "لا توجد مساحة تخزين كافية للذكاء الأساسي (المطلوب ${isolateLtr("~$needLabel")} · المتاح ${isolateLtr(freeLabel)}) — أفرغ مساحة وحاول مجدداً."
                } else {
                    "Not enough free storage for Core AI (need ~$needLabel, $freeLabel free) — free up space and retry."
                }
                _ui.update { it.copy(engineStatusBanner = msg) }
                return msg
            }
            if (v4ToV5Plan?.strategy == V4ToV5UpgradeStrategy.PRE_RECLAIM_NON_TRUNK_THEN_SHADOW) {
                val toPreReclaim = v4ToV5Plan.reclaimableNonTrunkFiles.toList()
                val wifiOnly = cur.wifiOnlyDownloads
                viewModelScope.launch(Dispatchers.IO) {
                    val engineStopped = if (_ui.value.telemetry.running && _ui.value.telemetry.attachedExternal) {
                        false
                    } else if (_ui.value.telemetry.running || engineStartOrRunning.get()) {
                        engineLifecycleController.awaitEngineStopped()
                    } else {
                        true
                    }
                    if (!engineStopped) {
                        val msg = if (isAr) {
                            "أوقف المحرك النشط أولاً لتحرير المساحة قبل تنزيل حزمة الذكاء الأساسي."
                        } else {
                            "Stop the active engine before reclaiming superseded models for download."
                        }
                        _ui.update {
                            it.copy(
                                onboardingAutoStartPending = false,
                                engineStatusBanner = msg,
                            )
                        }
                        return@launch
                    }
                    runCatching { WaraqaOcrService.close() }
                    runCatching { offlineAudioOrchestrator.quiesceAndReleaseNativeSession() }
                    toPreReclaim.forEach { legacyFile ->
                        runCatching { legacyFile.delete() }
                    }
                    repo.enqueueDownloadBatch(pending, preferUidt = true, wifiOnly = wifiOnly)
                }
            } else {
                repo.enqueueDownloadBatch(pending, preferUidt = true, wifiOnly = cur.wifiOnlyDownloads)
            }
            val trackedFilenames = bundle.flatMap { art ->
                buildList {
                    add(art.filename)
                    if (art.companionFilename.isNotBlank()) add(art.companionFilename)
                }
            }.distinct()
            _ui.update {
                it.copy(
                    onboardingEngram = chosenEngram,
                    onboardingIncludeDflash2 = true,
                    onboardingIncludeVision = true,
                    onboardingIncludeImagePack = wantImagePack,
                    selectedEngramFile = chosenEngramFilename,
                    disclaimerAccepted = true,
                    onboardingBundleFiles = trackedFilenames,
                    onboardingAutoStartPending = true,
                    engineStatusBanner = stringsForLanguage(resolveIsArabic(it.appLanguage))
                        .bannerSettingUpCore(pending.size),
                )
            }
            val sizeLabel = HarmonyPackCatalog.formatPackGib(pendingBytes.takeIf { it > 0L } ?: bundle.sumOf { it.sizeBytes })
            return if (isAr) {
                "جارٍ تنزيل الذكاء الأساسي (${isolateLtr("~$sizeLabel")})…"
            } else {
                "Downloading Core AI (~$sizeLabel)…"
            }
        }
    }

    internal fun startRecommendedDownload(
        preferMaxQuality: Boolean = false,
        includeImagePack: Boolean = false,
    ) {
        with(vm) {
            startOneTapOnboardingDownload(
                preferMaxQuality = preferMaxQuality,
                includeImagePack = includeImagePack,
            )
        }
    }

    /**
     * Switches the active Harmony Image Studio pack (`Fast` vs `Studio Max`) when installed.
     */
    internal fun selectImagePackMode(packId: String) {
        with(vm) {
            val clean = packId.trim()
            if (clean.isBlank()) return
            prefs.selectedImagePackId = clean
            viewModelScope.launch(Dispatchers.IO) {
                val installedImgPacks = runCatching {
                    ImageModelCatalog.findAllInstalledOfficialPacks(ImageModelCatalog.imageModelsDir(appContext))
                }.getOrDefault(emptyList())
                val activeImgPack = installedImgPacks.firstOrNull { it.packId == clean }
                    ?: installedImgPacks.firstOrNull()
                _ui.update { cur ->
                    cur.copy(
                        selectedImagePackId = clean,
                        installedImagePackIds = installedImgPacks.map { it.packId }.toSet(),
                        installedImagePackName = activeImgPack?.displayName,
                        activeImagePackLicense = activeImgPack?.licenseSpdx
                            ?: ImageModelCatalog.packById(clean)?.licenseSpdx
                            ?: ImageModelCatalog.defaultOfficialPack().licenseSpdx,
                    )
                }
            }
        }
    }

    /**
     * Deletes an installed optional [ImageModelPack], preserving shared files needed by other installed packs.
     */
    internal fun removeImagePack(pack: ImageModelPack) {
        with(vm) {
            pausePackDownload(HarmonyPackId.IMAGE_GENERATION)
            viewModelScope.launch(Dispatchers.IO) {
                val activeImgJob = activeLeaseJob
                withContext(Dispatchers.Main) {
                    cancelImageGeneration()
                }
                runCatching {
                    appContext.startService(HarmonyEngineService.buildCancelImageGenerationIntent(appContext))
                }
                if (activeImgJob != null) {
                    try {
                        kotlinx.coroutines.withTimeoutOrNull(4_000L) { activeImgJob.join() }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // Best-effort join before deleting pack files
                    }
                }
                val otherIds = _ui.value.installedImagePackIds - pack.id
                repo.deleteImagePackFiles(pack, otherIds)
                if (prefs.selectedImagePackId == pack.id) {
                    prefs.selectedImagePackId = otherIds.firstOrNull() ?: HarmonyPreferences.DEFAULT_IMAGE_PACK_ID
                }
                refreshLocalModels()
            }
        }
    }

    /**
     * One-tap optional download for Harmony Image Studio (strictly Play-legal commercial pack).
     */
    internal fun startOptionalImagePackDownload(
        pack: ImageModelPack = ImageModelCatalog.defaultOfficialPack(),
    ): String {
        return with(vm) {
            val cur = _ui.value
            val isAr = resolveIsArabic(cur.appLanguage)
            val strings = stringsForLanguage(isAr)
            val ig = strings.imageGen
            // Defense-in-depth < 8 GB RAM guard (matches ModelsScreen & ImagePackInstallPromptCard; >= 8 GB unlocked via Path-A-strict!)
            if (!HarmonyPackCatalog.isImageGenerationSupportedForRam(cur.hardwareCompatibility.totalRamBytes)) {
                return strings.packImageLowRamNotice(cur.hardwareCompatibility.detectedRamGbLabel)
            }
            if (!ImageModelCatalog.isEligibleForOfficialDownload(pack)) {
                return "Selected image pack is not eligible for official download."
            }
            val arts = ImageModelCatalog.resolveMergedArtifactsForPack(pack, cur.catalog)
            if (arts.isEmpty()) {
                refreshRemoteManifest()
                _ui.update { it.copy(manifestNotice = ig.modelsImageStudioPendingNotice) }
                return ig.modelsImageStudioPendingNotice
            }
            val installedNames = cur.localFiles.filter { !it.isPartial }.map { it.file.name }.toSet()
            val pending = arts.filter { art ->
                art.filename !in installedNames ||
                    (art.companionFilename.isNotBlank() && art.companionFilename !in installedNames)
            }
            if (pending.isEmpty()) {
                prefs.selectedImagePackId = pack.id
                refreshLocalModels()
                return ig.modelsImageStudioInstalledBadge
            }
            val pendingBytes = pending.sumOf { art ->
                val primaryMissing = if (art.filename !in installedNames) art.sizeBytes.coerceAtLeast(0L) else 0L
                val compMissing = if (art.companionFilename.isNotBlank() && art.companionFilename !in installedNames) {
                    art.companionSizeBytes.coerceAtLeast(0L)
                } else {
                    0L
                }
                primaryMissing + compMissing
            }
            val storage = repo.getStorageSummary(cur.downloads.keys)
            if (!storage.hasRoomFor(pendingBytes, safetyFloorBytes = 512L * 1024L * 1024L)) {
                return ig.insufficientStorageForPackNotice
            }
            repo.enqueueDownloadBatch(pending, preferUidt = true, wifiOnly = cur.wifiOnlyDownloads)
            val sizeGb = ImageModelCatalog.formatPackSizeGb(pack.totalDiskBytes)
            return if (isAr) {
                "جارٍ تنزيل ${ig.onboardingImagePackTitle} (+$sizeGb)…"
            } else {
                "Downloading ${ig.onboardingImagePackTitle} (+$sizeGb)…"
            }
        }
    }

    /**
     * Unified 1-click download entrypoint for the APK's ONLY 3 packs:
     * 1. [HarmonyPackId.CORE_AI] — Mandatory Core AI bundle (LLM + Engram + Vision + Arabic OCR + DFlash2 + tokenizer/companions)
     * 2. [HarmonyPackId.IMAGE_GENERATION] — Optional Image Generation pack
     * 3. [HarmonyPackId.VOICE] — Optional Voice pack (ASR + TTS + built-in native VAD)
     */
    internal fun startPackDownload(packId: HarmonyPackId): String {
        return with(vm) {
            return when (packId) {
                HarmonyPackId.CORE_AI -> startOneTapOnboardingDownloadWithStatus(
                    preferMaxQuality = false,
                    includeImagePack = false,
                )
                HarmonyPackId.IMAGE_GENERATION -> startOptionalImagePackDownload(ImageModelCatalog.defaultOfficialPack())
                HarmonyPackId.VOICE -> startOptionalVoicePackDownload()
            }
        }
    }

    /**
     * One-click atomic download for Pack #3 (**Voice**): bundles Cohere Transcribe 2.0 Nano (ASR)
     * and Audar-TTS-V1-Flash + NeuCodec Q8 (TTS) together under one button (native VAD is built-in).
     */
    internal fun startOptionalVoicePackDownload(): String {
        return with(vm) {
            val cur = _ui.value
            val isAr = resolveIsArabic(cur.appLanguage)
            val strings = stringsForLanguage(isAr)
            val voiceArtifacts = HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.VOICE, cur.catalog)
            if (voiceArtifacts.isEmpty()) {
                return if (isAr) "حزمة الصوت غير متوفرة حالياً" else "Voice pack unavailable right now."
            }
            val installedNames = cur.localFiles.filter { !it.isPartial }.map { it.file.name }.toSet()
            val pending = voiceArtifacts.filter { it.filename !in installedNames }
            if (pending.isEmpty()) {
                refreshLocalModels()
                return strings.packBadgeInstalled
            }
            val pendingBytes = pending.sumOf { it.sizeBytes.coerceAtLeast(0L) }
            val storage = repo.getStorageSummary(cur.downloads.keys)
            if (!storage.hasRoomFor(pendingBytes, safetyFloorBytes = 256L * 1024L * 1024L)) {
                return if (isAr) {
                    "لا توجد مساحة تخزين كافية لحزمة الصوت — أفرغ مساحة وحاول مجدداً."
                } else {
                    "Not enough free storage for Voice pack — free up space and retry."
                }
            }
            repo.enqueueDownloadBatch(pending, preferUidt = true, wifiOnly = cur.wifiOnlyDownloads)
            val sizeLabel = HarmonyPackCatalog.formatPackGib(voiceArtifacts.sumOf { it.sizeBytes })
            return if (isAr) {
                "جارٍ تنزيل حزمة الصوت (\u2066~$sizeLabel\u2069)…"
            } else {
                "Downloading Voice pack (~$sizeLabel)…"
            }
        }
    }

    /**
     * One-click pause for any of the 3 packs (cancels both primary and companion `.json` transfers
     * while keeping resumable `.part` chunks).
     */
    internal fun pausePackDownload(packId: HarmonyPackId) {
        with(vm) {
            val cur = _ui.value
            val baseTargets = HarmonyPackCatalog.packTransferFilenames(packId, cur.catalog)
            val v5Targets = if (packId == HarmonyPackId.CORE_AI) {
                activeV5CorePackSpec?.takeIf { it.isLiveDownloadable }?.let { spec ->
                    HarmonyPackCatalog.resolvePackArtifacts(
                        packId,
                        cur.catalog,
                        v7CorePackOverride = spec,
                    ).flatMap { art ->
                        buildList {
                            add(art.filename)
                            if (art.companionFilename.isNotBlank()) add(art.companionFilename)
                        }
                    }
                }.orEmpty()
            } else {
                emptyList()
            }
            val targets = (baseTargets + v5Targets).distinct()
            targets.forEach { repo.cancelDownload(it) }
            _ui.update { state ->
                state.copy(
                    downloads = state.downloads - targets.toSet(),
                    onboardingAutoStartPending = if (packId == HarmonyPackId.CORE_AI) false else state.onboardingAutoStartPending,
                )
            }
            refreshLocalModels()
        }
    }

    /**
     * One-click atomic remove for any of the 3 packs (stops active engine/audio session safely first).
     */
    internal fun removePack(packId: HarmonyPackId) {
        with(vm) {
            when (packId) {
                HarmonyPackId.CORE_AI -> removeCorePack()
                HarmonyPackId.IMAGE_GENERATION -> removeImagePack(ImageModelCatalog.defaultOfficialPack())
                HarmonyPackId.VOICE -> removeVoicePack()
            }
        }
    }

    internal fun removeVoicePack() {
        with(vm) {
            pausePackDownload(HarmonyPackId.VOICE)
            viewModelScope.launch(Dispatchers.IO) {
                withContext(Dispatchers.Main) {
                    stopFullDuplexLiveVoice()
                }
                runCatching { offlineAudioOrchestrator.quiesceAndReleaseNativeSession() }
                repo.deleteVoicePackFiles()
                refreshLocalModels()
            }
        }
    }

    internal fun removeCorePack() {
        with(vm) {
            pausePackDownload(HarmonyPackId.CORE_AI)
            viewModelScope.launch(Dispatchers.IO) {
                val cur = _ui.value
                if ((cur.telemetry.running || engineStartOrRunning.get()) && !cur.telemetry.attachedExternal) {
                    engineLifecycleController.awaitEngineStopped()
                }
                runCatching { WaraqaOcrService.close() }
                repo.deleteCorePackFiles(
                    catalog = cur.catalog,
                    v7CorePackOverride = activeV5CorePackSpec?.takeIf { it.isLiveDownloadable },
                )
                prefs.selectedModelFile = ""
                prefs.selectedEngramFile = ""
                refreshLocalModels()
            }
        }
    }

    internal fun selectActiveEngram(filename: String) {
        with(vm) {
            val clean = filename.trim()
            if (clean.isEmpty()) return
            prefs.selectedEngramFile = clean
            val choice = if (clean.equals(ModelCatalog.ENGRAM_I8_FILENAME, ignoreCase = true) || clean.contains("i8", ignoreCase = true)) {
                EngramChoice.I8_MAX
            } else {
                EngramChoice.Q4_FAST
            }
            _ui.update { cur ->
                withDerivedEngineState(
                    cur.copy(
                        selectedEngramFile = clean,
                        onboardingEngram = choice,
                    ),
                )
            }
        }
    }

    internal fun pauseOnboardingDownloads() {
        with(vm) {
            val cur = _ui.value
            val targets = (cur.onboardingBundleFiles + cur.downloads.keys).distinct()
            targets.forEach { repo.cancelDownload(it) }
            _ui.update {
                it.copy(
                    downloads = emptyMap(),
                    onboardingAutoStartPending = false,
                    engineStatusBanner = stringsForLanguage(resolveIsArabic(it.appLanguage))
                        .bannerDownloadsPaused,
                )
            }
            refreshLocalModels()
        }
    }

    internal fun startArtifactDownload(artifact: ModelArtifact) {
        with(vm) {
            try {
                repo.enqueueDownload(artifact, preferUidt = true, wifiOnly = _ui.value.wifiOnlyDownloads)
            } catch (t: Throwable) {
                _ui.update { it.copy(manifestNotice = t.message ?: "Download blocked") }
            }
        }
    }

    internal fun cancelArtifactDownload(filename: String) {
        with(vm) {
            repo.cancelDownload(filename)
            _ui.update { it.copy(downloads = it.downloads - filename) }
        }
    }

    internal fun selectActiveTrunk(filename: String) {
        with(vm) {
            prefs.selectedModelFile = filename
            prefs.activeCustomProfileId = ""
            _ui.update { cur ->
                withDerivedEngineState(cur.copy(selectedModelFile = filename, activeCustomProfileId = ""))
            }
            refreshAceGspVerificationStatus()
        }
    }

    internal fun importCustomFileForDraft(
        uri: Uri,
        profileId: String,
        role: ModelRole,
        onComplete: (File?, HarmonyBinaryValidator.ValidationResult) -> Unit,
    ) {
        with(vm) {
            viewModelScope.launch {
                _ui.update { it.copy(customImportProgress = "Validating header & importing ${role.label}…") }
                val (file, validation) = repo.importCustomFileFromSafUri(uri, profileId, role) { done, total ->
                    val pct = if (total > 0L) ((done * 100L) / total).toInt() else -1
                    val msg = if (pct >= 0) {
                        "Importing ${role.label}… $pct% (${done / (1024 * 1024)} MiB)"
                    } else {
                        "Importing ${role.label}… ${done / (1024 * 1024)} MiB"
                    }
                    _ui.update { it.copy(customImportProgress = msg) }
                }
                _ui.update { it.copy(customImportProgress = null) }
                onComplete(file, validation)
            }
        }
    }

    internal fun mountCustomFileZeroCopyForDraft(
        uri: Uri,
        role: ModelRole,
        onComplete: (String?, String, Boolean, HarmonyBinaryValidator.ValidationResult) -> Unit,
    ) {
        with(vm) {
            viewModelScope.launch {
                _ui.update { it.copy(customImportProgress = "Mounting ${role.label} in-place (0-copy SAF)…") }
                val result = repo.mountCustomFileZeroCopyFromSafUri(uri, role)
                val refreshedGrants = withContext(Dispatchers.IO) {
                    SafZeroCopyByomMount.listPersistedReadUriStrings(appContext)
                }
                _ui.update { cur ->
                    withDerivedEngineState(
                        cur.copy(
                            customImportProgress = null,
                            persistedSafReadUris = refreshedGrants,
                        ),
                    )
                }
                onComplete(
                    if (result.validation.valid) result.uriString else null,
                    result.displayName,
                    result.newlyPersistedGrant,
                    result.validation,
                )
            }
        }
    }

    internal fun releaseUnreferencedDraftSafGrants(
        candidateUris: Set<String>,
        keptUris: Set<String> = emptySet(),
    ) {
        with(vm) {
            if (candidateUris.isEmpty()) return
            val savedProfiles = _ui.value.customProfiles
            viewModelScope.launch(Dispatchers.IO) {
                val released = SafZeroCopyByomMount.releaseUnreferencedUris(
                    context = appContext,
                    candidateUris = candidateUris,
                    keptUris = keptUris,
                    savedProfiles = savedProfiles,
                )
                if (released > 0) {
                    val refreshedGrants = SafZeroCopyByomMount.listPersistedReadUriStrings(appContext)
                    _ui.update { cur ->
                        withDerivedEngineState(cur.copy(persistedSafReadUris = refreshedGrants))
                    }
                }
            }
        }
    }

    internal fun validateLocalCustomPath(
        path: String,
        role: ModelRole,
    ): HarmonyBinaryValidator.ValidationResult {
        return with(vm) {
            val trimmed = path.trim()
            if (trimmed.isBlank()) {
                return HarmonyBinaryValidator.ValidationResult(
                    valid = false,
                    errorMessage = "Enter a readable local file path.",
                )
            }
            if (SafZeroCopyByomMount.isContentUri(trimmed)) {
                return SafZeroCopyByomMount.validateMountedUri(appContext, trimmed, role)
            }
            return HarmonyBinaryValidator.validateFile(File(trimmed), role)
        }
    }

    internal fun enqueueCustomUrlDownload(
        url: String,
        profileId: String,
        role: ModelRole,
    ): Result<File> {
        return with(vm) {
            return repo.enqueueCustomModelDownload(
                url = url,
                profileId = profileId,
                expectedRole = role,
                preferUidt = true,
                wifiOnly = _ui.value.wifiOnlyDownloads,
            )
        }
    }

    internal fun saveCustomProfile(profile: CustomModelProfile, activate: Boolean = true) {
        with(vm) {
            val current = _ui.value.customProfiles.filterNot { it.id == profile.id }
            val updated = listOf(profile) + current
            prefs.customProfilesJson = CustomModelProfile.toJsonArrayString(updated)
            if (activate) {
                prefs.activeCustomProfileId = profile.id
            }
            val activeId = if (activate) profile.id else _ui.value.activeCustomProfileId
            _ui.update { cur ->
                withDerivedEngineState(
                    cur.copy(
                        customProfiles = updated,
                        activeCustomProfileId = activeId,
                        verifyBanner = "Saved Custom Model (BYOM): ${profile.displayName} (Locked Harmony Engine).",
                    ),
                )
            }
        }
    }

    internal fun activateCustomProfile(profileId: String) {
        with(vm) {
            val target = _ui.value.customProfiles.firstOrNull { it.id == profileId } ?: return
            prefs.activeCustomProfileId = target.id
            _ui.update { cur ->
                withDerivedEngineState(
                    cur.copy(
                        activeCustomProfileId = target.id,
                        verifyBanner = "Active BYOM: ${target.displayName} · Locked Harmony Engine",
                    ),
                )
            }
        }
    }

    internal fun switchToOfficialHarmonyModel() {
        with(vm) {
            prefs.activeCustomProfileId = ""
            _ui.update { cur ->
                withDerivedEngineState(
                    cur.copy(
                        activeCustomProfileId = "",
                        verifyBanner = "Switched back to Official Harmony Catalog.",
                    ),
                )
            }
        }
    }

    internal fun deleteCustomProfile(profileId: String) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val cur = _ui.value
                val wasActive = cur.activeCustomProfileId == profileId
                if (wasActive && (cur.telemetry.running || engineStartOrRunning.get()) && !cur.telemetry.attachedExternal) {
                    engineLifecycleController.awaitEngineStopped()
                }
                val removed = cur.customProfiles.firstOrNull { it.id == profileId }
                repo.deleteCustomProfileDir(profileId)
                val remaining = cur.customProfiles.filterNot { it.id == profileId }
                if (removed != null) {
                    SafZeroCopyByomMount.releaseUnreferencedReadGrants(
                        context = appContext,
                        removedProfile = removed,
                        remainingProfiles = remaining,
                    )
                }
                val refreshedGrants = SafZeroCopyByomMount.listPersistedReadUriStrings(appContext)
                prefs.customProfilesJson = CustomModelProfile.toJsonArrayString(remaining)
                if (wasActive) prefs.activeCustomProfileId = ""
                _ui.update { s ->
                    withDerivedEngineState(
                        s.copy(
                            customProfiles = remaining,
                            activeCustomProfileId = if (wasActive) "" else s.activeCustomProfileId,
                            persistedSafReadUris = refreshedGrants,
                            verifyBanner = "Deleted custom model profile.",
                        ),
                    )
                }
            }
        }
    }

    internal fun importModelFromSaf(uri: Uri) {
        with(vm) {
            viewModelScope.launch {
                _ui.update { it.copy(importBanner = "Copying model into fast internal F2FS storage…") }
                val res = repo.importFromSafUri(uri) { done, total ->
                    val pct = if (total > 0L) ((done * 100L) / total).toInt() else -1
                    val msg = if (pct >= 0) {
                        "Importing into F2FS… $pct% (${done / (1024 * 1024)} MiB)"
                    } else {
                        "Importing into F2FS… ${done / (1024 * 1024)} MiB"
                    }
                    _ui.update { it.copy(importBanner = msg) }
                }
                res.onSuccess { file ->
                    _ui.update { it.copy(importBanner = "Imported ${file.name} into native F2FS storage.") }
                    refreshLocalModels()
                }.onFailure { err ->
                    _ui.update { it.copy(importBanner = "Import failed: ${err.message}") }
                }
            }
        }
    }

    /**
     * Imports a user-selected BYOM `.q4img` pack strictly on `viewModelScope` (`Dispatchers.IO`),
     * surviving `LazyColumn` scroll/disposal and always cleaning up `.importing.tmp` (#156 [PR152-1]).
     */
    internal fun importByomImagePackFromSaf(
        uri: Uri,
        isArabic: Boolean,
        onComplete: (Boolean, String) -> Unit,
    ) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                var tmpFile: File? = null
                val (ok, msg) = try {
                    val cr = appContext.contentResolver
                    var rawName = "custom_byom_${System.currentTimeMillis()}.q4img"
                    cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (col >= 0) {
                                val candidate = c.getString(col).orEmpty().trim()
                                if (candidate.isNotBlank()) rawName = candidate
                            }
                        }
                    }
                    val safeBase = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    val finalName = if (safeBase.endsWith(".q4img", ignoreCase = true)) safeBase else "$safeBase.q4img"
                    val dir = ImageModelCatalog.imageModelsDir(appContext)
                    val staging = File(dir, "$finalName.importing.tmp")
                    tmpFile = staging
                    val destFile = File(dir, finalName)
                    val opened = cr.openInputStream(uri)?.use { input ->
                        staging.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                        true
                    } ?: false
                    if (!opened) {
                        false to (if (isArabic) "تعذر قراءة الملف المحدد" else "Could not open selected .q4img file")
                    } else {
                        val validation = ImageModelCatalog.validateByomPack(staging)
                        if (!validation.valid) {
                            false to validation.errorMessage.ifBlank {
                                if (isArabic) "ملف .q4img غير صالح" else "Invalid .q4img pack header"
                            }
                        } else {
                            if (destFile.exists()) destFile.delete()
                            if (!staging.renameTo(destFile)) {
                                staging.copyTo(destFile, overwrite = true)
                                staging.delete()
                            }
                            true to (
                                if (isArabic) {
                                    "تم استيراد حزمة الصور \u2066$finalName\u2069 بنجاح"
                                } else {
                                    "Imported image pack $finalName"
                                }
                            )
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    false to (
                        if (isArabic) {
                            "فشل استيراد ملف .q4img"
                        } else {
                            "Failed to import .q4img: ${err.message ?: "I/O error"}"
                        }
                    )
                } finally {
                    tmpFile?.let { staging ->
                        if (staging.exists()) {
                            runCatching { staging.delete() }
                        }
                    }
                }
                if (ok) refreshLocalModels()
                withContext(Dispatchers.Main) {
                    onComplete(ok, msg)
                }
            }
        }
    }

    internal fun verifyLocalArtifact(file: File, expectedSha256: String) {
        with(vm) {
            viewModelScope.launch {
                _ui.update { it.copy(verifyBanner = "Hashing ${file.name} (SHA-256)…") }
                val (ok, sha) = repo.verifyFileSha256(file, expectedSha256)
                val status = if (ok) {
                    "Verified ${file.name}: ${sha.take(16)}…"
                } else {
                    "SHA-256 MISMATCH for ${file.name}: got ${sha.take(16)}…"
                }
                _ui.update { it.copy(verifyBanner = status) }
            }
        }
    }

    /**
     * Safely stops `:engine` first if the user deletes an active/loaded weight file.
     */
    internal fun deleteLocalArtifact(file: File) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val cur = _ui.value
                val lowerName = file.name.lowercase()
                when {
                    lowerName.endsWith(".q4ocr") -> {
                        runCatching { WaraqaOcrService.close() }
                    }
                    lowerName.endsWith(".q4aud") || lowerName.endsWith(".q4st") -> {
                        withContext(Dispatchers.Main) { stopFullDuplexLiveVoice() }
                        runCatching { offlineAudioOrchestrator.quiesceAndReleaseNativeSession() }
                    }
                    lowerName.endsWith(".q4img") -> {
                        val activeImgJob = activeLeaseJob
                        withContext(Dispatchers.Main) { cancelImageGeneration() }
                        runCatching {
                            appContext.startService(HarmonyEngineService.buildCancelImageGenerationIntent(appContext))
                        }
                        if (activeImgJob != null) {
                            runCatching { kotlinx.coroutines.withTimeoutOrNull(4_000L) { activeImgJob.join() } }
                        }
                    }
                    else -> {
                        val paired = ModelRepository.resolvePairedLocalArtifacts(
                            files = cur.localFiles,
                            selectedTrunkFilename = cur.selectedModelFile,
                            selectedEngramFilename = cur.selectedEngramFile,
                        )
                        val isEngramFile = lowerName.endsWith(".q4e2") || lowerName.endsWith(".q4e")
                        val isInactiveEngram = isEngramFile && paired.engram?.file?.absolutePath != file.absolutePath
                        if ((cur.telemetry.running || engineStartOrRunning.get()) &&
                            !cur.telemetry.attachedExternal &&
                            !isInactiveEngram
                        ) {
                            engineLifecycleController.awaitEngineStopped()
                        }
                    }
                }
                repo.deleteLocalFile(file)
                if (prefs.selectedEngramFile == file.name) {
                    prefs.selectedEngramFile = ""
                }
                refreshLocalModels()
            }
        }
    }

    internal fun setCustomExternalDir(path: String) {
        with(vm) {
            val trimmed = path.trim()
            if (trimmed.isNotEmpty()) {
                val (ok, reason) = ModelRepository.validateExternalScanDir(trimmed)
                if (!ok) {
                    _ui.update { it.copy(verifyBanner = reason, engineStatusBanner = reason) }
                    return
                }
            }
            prefs.customExternalModelDir = trimmed
            _ui.update { it.copy(customExternalModelDir = trimmed) }
            refreshLocalModels()
        }
    }
}
