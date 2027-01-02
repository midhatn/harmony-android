// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.ComponentCallbacks2
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.lifecycle.viewModelScope
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ContentSafetyFilter
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.DocumentChunker
import com.harmony.qwen4.data.DocumentContextFit
import com.harmony.qwen4.data.DocumentContextFitAdvice
import com.harmony.qwen4.data.DocumentKind
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.SafPathSecurity
import com.harmony.qwen4.data.AttachmentCacheKey
import com.harmony.qwen4.data.PrewarmedAttachmentPayload
import com.harmony.qwen4.data.SafWorkspaceInfo
import com.harmony.qwen4.data.SpeculativeAttachmentPrewarmer
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.ImageHandoffPhase
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.NpuTenant
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.VoiceTurnPhase
import com.harmony.qwen4.image.ArabicPromptTypographyParser
import com.harmony.qwen4.image.ArabicTypographyHarmonizer
import com.harmony.qwen4.image.ArabicTypographyOptions
import com.harmony.qwen4.image.ArabicTypographyPreset
import com.harmony.qwen4.image.ImageEtaStage
import com.harmony.qwen4.image.ImageTimingKey
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.studio.NativePptxCompiler
import com.harmony.qwen4.office.OfficeDocumentToolset
import com.harmony.qwen4.studio.PictureToCodeEngine
import com.harmony.qwen4.studio.PictureToCodePath
import kotlinx.coroutines.CompletableDeferred
import com.harmony.qwen4.studio.PreImplementationAnalysis
import com.harmony.qwen4.studio.PreviewViewportPreset
import com.harmony.qwen4.studio.SlideToPptxEngine
import com.harmony.qwen4.studio.WebProjectZipExporter
import com.harmony.qwen4.video.AudioVisualVideoAnalyzer
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.UUID
import com.harmony.qwen4.ui.HarmonyViewModel.AttachmentUriRoute
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.MAX_BASE64_IMAGE_CHARS
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.MAX_DECODED_IMAGE_BYTES
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.MAX_DECODED_IMAGE_DIM
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.MAX_DECODED_IMAGE_PIXELS
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.classifyAttachmentUriRoute
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.computeSafeBitmapDecodeSampleSize
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.formatFriendlyAttachmentError
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.resolveBannerAfterAttachmentSuccess
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.shouldEnableArabicTypographyHarmonizer

/**
 * Creative Studio (SlideToPptx/PictureToCode/LiveCanvas), FLUX.2 Image Studio + Arabic Typography, AV-Video, and SAF workspace controller.
 */
internal class HarmonyCreativeMediaController(private val vm: HarmonyViewModel) {

    internal fun officeWorkspaceDir(isIncognito: Boolean): File = with(vm) {
        File(appContext.cacheDir, if (isIncognito) "exports/incognito_office" else "exports/office").apply { mkdirs() }
    }

    internal fun clearIncognitoOfficeWorkspace() {
        with(vm) {
            runCatching { File(appContext.cacheDir, "exports/incognito_office").deleteRecursively() }
        }
    }

    internal fun clearPendingAttachmentSourceTracking(
        clearAttachments: Boolean = true,
        clearDocuments: Boolean = true,
    ) {
        with(vm) {
            if (clearAttachments) pendingAttachmentSourceUris.clear()
            if (clearDocuments) pendingDocSourceUris.clear()
        }
    }

    internal suspend fun materializeSlotResult(
        slotId: String,
        ok: Boolean,
        outPath: String,
        errMsg: String,
        cancelled: Boolean,
        isIncognito: Boolean,
        modelLabel: String,
    ): ImageRenderSlotResult {
        return with(vm) {
            if (!ok || outPath.isBlank() || !File(outPath).isFile) {
                if (outPath.isNotBlank()) runCatching { File(outPath).delete() }
                return ImageRenderSlotResult(slotId, success = false, errorMsg = errMsg, cancelled = cancelled)
            }
            val rawPng = runCatching { File(outPath).readBytes() }.getOrNull()
            runCatching { File(outPath).delete() }
            if (rawPng == null || rawPng.isEmpty()) {
                return ImageRenderSlotResult(slotId, success = false, errorMsg = "Generated PNG file was empty")
            }
            val savedRef = MediaCache.saveGeneratedPng(
                context = appContext,
                rawPngBytes = rawPng,
                isIncognito = isIncognito,
                modelLabel = modelLabel,
            ) ?: return ImageRenderSlotResult(slotId, success = false, errorMsg = "Could not store generated PNG")
            val resolvedPath = MediaCache.resolveFullFile(appContext, savedRef)?.absolutePath.orEmpty()
            return ImageRenderSlotResult(
                slotId = slotId,
                success = true,
                outPngPath = resolvedPath,
                savedMediaRef = savedRef,
                pngBytes = rawPng,
            )
        }
    }

    internal fun openArtifact(artifact: WebArtifact) {
        with(vm) {
            _ui.update { it.copy(activeArtifact = artifact) }
        }
    }

    internal fun closeArtifact() {
        with(vm) {
            _ui.update { it.copy(activeArtifact = null) }
        }
    }

    internal fun evaluateAttachedDocumentContextFit(): DocumentContextFitAdvice? {
        return with(vm) {
            val s = _ui.value
            if (s.pendingDocuments.isEmpty()) return null
            val convTokens = s.messages.sumOf { ContextMeter.estimateTokens(it.content).coerceAtLeast(1) }
            return DocumentContextFit.evaluateContextFit(
                attachedDocuments = s.pendingDocuments,
                conversationTokens = convTokens,
                activeContextTokens = prefs.maxContext,
                memTotalMb = s.memTotalMb,
                streamingKvEnabled = false,
            )
        }
    }

    internal fun applyDocumentContextAutoFit(targetContextTokens: Int) {
        with(vm) {
            prefs.maxContext = targetContextTokens
            memoryPressureController.advanceEpoch()
        }
    }

    internal fun estimateImageEtaMs(
        packId: String,
        width: Int,
        height: Int,
        steps: Int,
        stage: ImageEtaStage = ImageEtaStage.DENOISING,
        completedSteps: Int = 0,
    ): Long = with(vm) {
        imageTimingEstimator.estimateRemainingMs(
        key = ImageTimingKey(packId, width, height, steps),
        stage = stage,
        completedSteps = completedSteps,
        )
    }

    internal fun cacheAttachmentAsync(att: MediaAttachment, isIncognitoOverride: Boolean = false) {
        with(vm) {
            if (isIncognitoOverride) return
            if (_ui.value.isIncognito) return
            viewModelScope.launch(Dispatchers.IO) {
                if (isIncognitoOverride || _ui.value.isIncognito) return@launch
                for (uri in att.dataUris) {
                    MediaCache.saveDataUriToDisk(appContext, uri)
                }
            }
        }
    }

    internal fun speculativelyPrewarmImageOcr(att: MediaAttachment) {
        with(vm) {
            val state = _ui.value
            if (att.kind != MediaAttachment.Kind.IMAGE) return
            if (!state.hybridArabicVisionGrounding || state.endpointMode == EndpointMode.DEMO_REPLAY) return
            if (!uiForeground.value) return
            val primaryRef = att.dataUris.firstOrNull()?.takeIf { it.isNotBlank() } ?: return
            val ocrKey = SpeculativeAttachmentPrewarmer.buildOcrKeyForMediaRef(primaryRef)
            attachmentPrewarmer.prewarm(ocrKey) {
                if (!WaraqaOcrService.isAvailable(appContext)) return@prewarm null
                val bmp = MediaCache.loadFullBitmapAsync(appContext, primaryRef, maxDim = 2048)
                    ?: return@prewarm null
                val pageRes = try {
                    WaraqaOcrService.recognizeBitmap(appContext, bmp, autoOrient = true)
                } finally {
                    if (!bmp.isRecycled) bmp.recycle()
                }
                PrewarmedAttachmentPayload.OcrPayload(pageRes)
            }
        }
    }

    internal fun speculativelyPrewarmDocumentChunks(doc: AttachedDocument) {
        with(vm) {
            if (!doc.isLargeDocument || doc.extractedText.isBlank() || !uiForeground.value) return
            val convId = _ui.value.activeConversationId.ifBlank { "__pending_conv__" }
            val chunkKey = SpeculativeAttachmentPrewarmer.buildDocChunksKey(doc)
            attachmentPrewarmer.prewarm(chunkKey) {
                val chunks = DocumentChunker.chunkDocument(convId = convId, doc = doc)
                if (chunks.isEmpty()) null else PrewarmedAttachmentPayload.DocumentChunksPayload(doc.id, chunks)
            }
        }
    }

    internal fun attachImageUri(uri: Uri) {
        with(vm) {
            val launchEpoch = chatSessionEpoch.get()
            val launchIncognito = _ui.value.isIncognito
            val maxDim = maxOf(_ui.value.visionPreset.maxDim, 1024)
            viewModelScope.launch {
                val (sizeBytes, lastModifiedMs) = withContext(Dispatchers.IO) {
                    SpeculativeAttachmentPrewarmer.resolveUriMetadata(appContext, uri)
                }
                val imgKey = AttachmentCacheKey(
                    uriString = uri.toString(),
                    sizeBytes = sizeBytes,
                    lastModifiedMs = lastModifiedMs,
                    variant = AttachmentCacheKey.imageVariant(maxDim),
                )
                var encodeError: Throwable? = null
                // retainInCache = false so final image decode never evicts speculative OCR/chunk cache slots (#160 [PR157-9]).
                val payload = attachmentPrewarmer.awaitOrCompute(imgKey, retainInCache = false) {
                    val res = MediaEncoder.encodeImageUri(appContext, uri, maxDim = maxDim)
                    res.onFailure { encodeError = it }
                    res.getOrNull()?.let { att ->
                        PrewarmedAttachmentPayload.ImagePayload(
                            attachment = att,
                            normalizedMaxDim = maxDim,
                        )
                    }
                } as? PrewarmedAttachmentPayload.ImagePayload

                if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito) {
                    return@launch
                }
                val att = payload?.attachment
                if (att != null) {
                    att.dataUris.firstOrNull()?.let { ref ->
                        val compactDigestKey = SpeculativeAttachmentPrewarmer.buildOcrKeyForMediaRef(ref).keyHash
                        pendingAttachmentSourceUris[compactDigestKey] = uri.toString()
                    }
                    cacheAttachmentAsync(att, isIncognitoOverride = launchIncognito)
                    _ui.update {
                        if (chatSessionEpoch.get() != launchEpoch || it.isIncognito != launchIncognito) return@update it
                        it.copy(
                            pendingAttachments = it.pendingAttachments + att,
                            engineStatusBanner = resolveBannerAfterAttachmentSuccess(it.engineStatusBanner),
                            visionFreedNotice = false,
                        )
                    }
                    speculativelyPrewarmImageOcr(att)
                    autoStartColdEngineIfReady()
                } else {
                    _ui.update {
                        it.copy(
                            engineStatusBanner = formatFriendlyAttachmentError(
                                kind = "image",
                                rawMessage = encodeError?.message,
                                isArabic = resolveIsArabic(it.appLanguage),
                                error = encodeError,
                            ),
                        )
                    }
                }
            }
        }
    }

    internal fun attachCameraFile(file: File) {
        with(vm) {
            val launchEpoch = chatSessionEpoch.get()
            val launchIncognito = _ui.value.isIncognito
            val maxDim = maxOf(_ui.value.visionPreset.maxDim, 1024)
            viewModelScope.launch {
                val res = MediaEncoder.encodeCameraFile(appContext, file, maxDim = maxDim)
                if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito) {
                    return@launch
                }
                res.onSuccess { att ->
                    cacheAttachmentAsync(att, isIncognitoOverride = launchIncognito)
                    _ui.update {
                        if (chatSessionEpoch.get() != launchEpoch || it.isIncognito != launchIncognito) return@update it
                        it.copy(
                            pendingAttachments = it.pendingAttachments + att,
                            engineStatusBanner = resolveBannerAfterAttachmentSuccess(it.engineStatusBanner),
                            visionFreedNotice = false,
                        )
                    }
                    speculativelyPrewarmImageOcr(att)
                    autoStartColdEngineIfReady()
                }.onFailure { err ->
                    _ui.update {
                        it.copy(
                            engineStatusBanner = formatFriendlyAttachmentError(
                                kind = "camera",
                                rawMessage = err.message,
                                isArabic = resolveIsArabic(it.appLanguage),
                                error = err,
                            ),
                        )
                    }
                }
            }
        }
    }

    internal fun attachCameraBitmap(bitmap: Bitmap) {
        with(vm) {
            val launchEpoch = chatSessionEpoch.get()
            val launchIncognito = _ui.value.isIncognito
            val maxDim = maxOf(_ui.value.visionPreset.maxDim, 1024)
            viewModelScope.launch {
                val res = MediaEncoder.encodeBitmap(bitmap, label = "Photo", maxDim = maxDim)
                if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito) {
                    return@launch
                }
                res.onSuccess { att ->
                    cacheAttachmentAsync(att, isIncognitoOverride = launchIncognito)
                    _ui.update {
                        if (chatSessionEpoch.get() != launchEpoch || it.isIncognito != launchIncognito) return@update it
                        it.copy(
                            pendingAttachments = it.pendingAttachments + att,
                            engineStatusBanner = resolveBannerAfterAttachmentSuccess(it.engineStatusBanner),
                            visionFreedNotice = false,
                        )
                    }
                    speculativelyPrewarmImageOcr(att)
                    autoStartColdEngineIfReady()
                }.onFailure { err ->
                    _ui.update {
                        it.copy(
                            engineStatusBanner = formatFriendlyAttachmentError(
                                kind = "camera",
                                rawMessage = err.message,
                                isArabic = resolveIsArabic(it.appLanguage),
                                error = err,
                            ),
                        )
                    }
                }
            }
        }
    }

    internal fun attachVideoUri(uri: Uri) {
        with(vm) {
            val launchEpoch = chatSessionEpoch.get()
            val launchIncognito = _ui.value.isIncognito
            val preset = _ui.value.visionPreset
            val isArUi = resolveIsArabic(_ui.value.appLanguage)
            val lastTurnAr = isLastTurnArabic()
            viewModelScope.launch {
                val extractingMsg = if (isArUi) {
                    "جارٍ استخراج إطارات الفيديو…"
                } else {
                    "Extracting video frames…"
                }
                _ui.update { it.copy(engineStatusBanner = extractingMsg) }
                var bannerHandled = false
                try {
                    val res = withContext(Dispatchers.IO) {
                        val audioDir = AudioModelCatalog.audioModelsDir(appContext)
                        val asrReady = offlineAudioOrchestrator.isNativeEngineAvailable &&
                            runCatching { offlineAudioOrchestrator.inspectPacks().asrValid }.getOrDefault(false)
                        val audioTranscriber: (suspend (FloatArray, Int) -> String?)? = if (asrReady) {
                            VideoAudioTrackTranscriber.createOrchestratorTranscriber(
                                orchestrator = offlineAudioOrchestrator,
                                isArabicUi = isArUi,
                                lastTurnWasArabic = lastTurnAr,
                                releaseWeightsAfterChunk = false,
                            )
                        } else {
                            null
                        }
                        val videoAsrLease = if (asrReady) {
                            try {
                                leaseScheduler.prepareForVoicePhase(
                                    phase = VoiceTurnPhase.ASR_LISTENING,
                                    threads = offlineAudioOrchestrator.configuredThreads,
                                )
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                        } else {
                            null
                        }
                        try {
                            MediaEncoder.encodeVideoFrames(
                                context = appContext,
                                uri = uri,
                                preset = preset,
                                maxDim = preset.maxDim,
                                audioTranscriber = audioTranscriber,
                                enableAudioVisualAnalysis = true,
                                audioModelsDir = audioDir,
                                audioVisualAnalyzer = AudioVisualVideoAnalyzer,
                                isIncognito = launchIncognito,
                            )
                        } finally {
                            if (asrReady && (!_ui.value.isLiveVoiceActive || offlineAudioOrchestrator.isTurnTakingSingleComponentMode)) {
                                withContext(NonCancellable + Dispatchers.IO) {
                                    runCatching { offlineAudioOrchestrator.releaseNativeWeightsOnly() }
                                }
                            }
                            if (videoAsrLease != null) {
                                withContext(NonCancellable + Dispatchers.IO) {
                                    runCatching { leaseScheduler.completeVoicePhase(videoAsrLease) }
                                }
                            }
                        }
                    }
                    if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito) {
                        return@launch
                    }
                    res.onSuccess { att ->
                        cacheAttachmentAsync(att, isIncognitoOverride = launchIncognito)
                        bannerHandled = true
                        _ui.update {
                            if (chatSessionEpoch.get() != launchEpoch || it.isIncognito != launchIncognito) return@update it
                            it.copy(
                                pendingAttachments = it.pendingAttachments + att,
                                engineStatusBanner = resolveBannerAfterAttachmentSuccess(it.engineStatusBanner),
                                visionFreedNotice = false,
                            )
                        }
                        autoStartColdEngineIfReady()
                    }.onFailure { err ->
                        bannerHandled = true
                        _ui.update {
                            it.copy(
                                engineStatusBanner = formatFriendlyAttachmentError(
                                    kind = "video",
                                    rawMessage = err.message,
                                    isArabic = resolveIsArabic(it.appLanguage),
                                    error = err,
                                ),
                            )
                        }
                    }
                } finally {
                    if (!bannerHandled) {
                        _ui.update { cur ->
                            if (cur.engineStatusBanner == extractingMsg) cur.copy(engineStatusBanner = "") else cur
                        }
                    }
                }
            }
        }
    }

    internal fun removeAttachment(index: Int) {
        with(vm) {
            var removed: MediaAttachment? = null
            _ui.update { cur ->
                val list = cur.pendingAttachments.toMutableList()
                if (index in list.indices) {
                    removed = list.removeAt(index)
                }
                cur.copy(pendingAttachments = list)
            }
            removed?.dataUris?.forEach { ref ->
                val ocrKey = SpeculativeAttachmentPrewarmer.buildOcrKeyForMediaRef(ref)
                pendingAttachmentSourceUris.remove(ocrKey.keyHash)?.let { srcUri ->
                    attachmentPrewarmer.cancelForUri(srcUri)
                }
                attachmentPrewarmer.cancelForUri(ocrKey.uriString)
            }
        }
    }

    /**
     * Reads any user-picked or shared file (PDF, Markdown, HTML, DOCX/XLSX/PPTX/ODT/EPUB,
     * CSV, JSON, code, plain text) strictly on `Dispatchers.IO` with zero storage permissions.
     * Scanned PDF pages automatically route into `pendingAttachments` for Qwen4's 27L ViT!
     */
    internal fun attachDocumentUri(uri: Uri, mimeHint: String = "") {
        with(vm) {
            val launchEpoch = chatSessionEpoch.get()
            val launchIncognito = _ui.value.isIncognito
            val tentativeName = uri.lastPathSegment?.substringAfterLast('/')?.take(48) ?: "file"
            viewModelScope.launch {
                val (resolvedMime, resolvedName) = withContext(Dispatchers.IO) {
                    val mime = mimeHint.ifBlank {
                        runCatching { appContext.contentResolver.getType(uri) }.getOrNull().orEmpty()
                    }
                    val queriedName = runCatching {
                        appContext.contentResolver.query(
                            uri,
                            arrayOf(OpenableColumns.DISPLAY_NAME),
                            null,
                            null,
                            null,
                        )?.use { c ->
                            if (c.moveToFirst()) {
                                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (idx >= 0) c.getString(idx)?.trim() else null
                            } else {
                                null
                            }
                        }
                    }.getOrNull().orEmpty()
                    mime to queriedName.ifBlank { uri.lastPathSegment?.substringAfterLast('/').orEmpty() }
                }
                when (classifyAttachmentUriRoute(resolvedMime, resolvedName)) {
                    AttachmentUriRoute.IMAGE -> {
                        attachImageUri(uri)
                        return@launch
                    }
                    AttachmentUriRoute.VIDEO -> {
                        attachVideoUri(uri)
                        return@launch
                    }
                    AttachmentUriRoute.AUDIO -> {
                        importAudioNoteUri(
                            uri = uri,
                            onFeedback = { msg ->
                                _ui.update { it.copy(engineStatusBanner = msg) }
                            },
                        )
                        return@launch
                    }
                    AttachmentUriRoute.DOCUMENT -> Unit
                }

                val (sizeBytes, lastModifiedMs) = withContext(Dispatchers.IO) {
                    SpeculativeAttachmentPrewarmer.resolveUriMetadata(appContext, uri)
                }
                val docKey = AttachmentCacheKey(
                    uriString = uri.toString(),
                    sizeBytes = sizeBytes,
                    lastModifiedMs = lastModifiedMs,
                    variant = AttachmentCacheKey.VARIANT_DOCUMENT,
                )
                val cachedPayload = attachmentPrewarmer.peekCached(docKey) as? PrewarmedAttachmentPayload.DocumentPayload
                if (cachedPayload == null) {
                    _ui.update {
                        it.copy(
                            readingDocumentName = resolvedName.take(48).ifBlank { tentativeName },
                            waraqaOcrProgressLabel = "",
                        )
                    }
                }
                var readError: Throwable? = null
                var clearedReadingIndicator = false
                try {
                    // retainInCache = false so final document read preserves speculative cache slots (#160 [PR157-9]).
                    val isArabicUi = resolveIsArabic(_ui.value.appLanguage, java.util.Locale.getDefault())
                    val payload = attachmentPrewarmer.awaitOrCompute(docKey, retainInCache = false) {
                        val res = DocumentReader.readFromUri(
                            context = appContext,
                            uri = uri,
                            mimeHint = resolvedMime,
                            isArabic = isArabicUi,
                            onOcrProgress = { prog ->
                                _ui.update {
                                    it.copy(
                                        waraqaOcrProgressLabel = if (isArabicUi) {
                                            "ورقة \u2066OCR\u2069 · صفحة \u2066${prog.completedPages}/${prog.totalPages}\u2069…"
                                        } else {
                                            "Waraqa OCR · page ${prog.completedPages}/${prog.totalPages}…"
                                        },
                                    )
                                }
                            },
                        )
                        res.onFailure { readError = it }
                        res.getOrNull()?.let { PrewarmedAttachmentPayload.DocumentPayload(it) }
                    } as? PrewarmedAttachmentPayload.DocumentPayload

                    if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito) {
                        return@launch
                    }
                    val rawDoc = payload?.document
                    if (rawDoc != null) {
                        val doc = if (rawDoc.kind in setOf(DocumentKind.DOCX, DocumentKind.XLSX, DocumentKind.PPTX)) {
                            val staged = withContext(Dispatchers.IO) {
                                runCatching {
                                    appContext.contentResolver.openInputStream(uri)?.use { stream ->
                                        OfficeDocumentToolset.stageInputStreamIntoWorkspace(
                                            workspaceDir = officeWorkspaceDir(launchIncognito),
                                            displayName = rawDoc.displayName,
                                            input = stream,
                                        )
                                    }
                                }.getOrNull()
                            }
                            if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito) {
                                if (staged != null) {
                                    withContext(Dispatchers.IO) { runCatching { staged.delete() } }
                                }
                                return@launch
                            }
                            if (staged != null) rawDoc.copy(stagedOfficePath = staged.absolutePath) else rawDoc
                        } else {
                            rawDoc
                        }
                        pendingDocSourceUris[doc.id] = uri.toString()
                        for (img in doc.scannedPageImages) {
                            cacheAttachmentAsync(img, isIncognitoOverride = launchIncognito)
                            speculativelyPrewarmImageOcr(img)
                        }
                        var keptDocIds: Set<String> = emptySet()
                        _ui.update { cur ->
                            if (chatSessionEpoch.get() != launchEpoch || cur.isIncognito != launchIncognito) {
                                return@update cur.copy(readingDocumentName = null, waraqaOcrProgressLabel = "")
                            }
                            val nextDocs = (cur.pendingDocuments + doc).takeLast(4)
                            keptDocIds = nextDocs.map { it.id }.toSet()
                            val nextMedia = if (doc.scannedPageImages.isNotEmpty()) {
                                cur.pendingAttachments + doc.scannedPageImages
                            } else {
                                cur.pendingAttachments
                            }
                            cur.copy(
                                pendingDocuments = nextDocs,
                                pendingAttachments = nextMedia,
                                readingDocumentName = null,
                                waraqaOcrProgressLabel = "",
                                engineStatusBanner = resolveBannerAfterAttachmentSuccess(
                                    currentBanner = cur.engineStatusBanner,
                                    warningNote = doc.warningNote,
                                ),
                                visionFreedNotice = false,
                            )
                        }
                        clearedReadingIndicator = true
                        if (keptDocIds.isNotEmpty()) {
                            pendingDocSourceUris.keys.retainAll(keptDocIds)
                        }
                        speculativelyPrewarmDocumentChunks(doc)
                        autoStartColdEngineIfReady()
                    } else {
                        _ui.update {
                            it.copy(
                                readingDocumentName = null,
                                waraqaOcrProgressLabel = "",
                                engineStatusBanner = formatFriendlyAttachmentError(
                                    kind = "file",
                                    rawMessage = readError?.message ?: "unsupported format",
                                    isArabic = resolveIsArabic(it.appLanguage),
                                    error = readError,
                                ),
                            )
                        }
                        clearedReadingIndicator = true
                    }
                } finally {
                    if (!clearedReadingIndicator) {
                        _ui.update {
                            it.copy(
                                readingDocumentName = null,
                                waraqaOcrProgressLabel = "",
                            )
                        }
                    }
                }
            }
        }
    }

    internal fun removePendingDocument(index: Int) {
        with(vm) {
            var removed: AttachedDocument? = null
            _ui.update { cur ->
                val list = cur.pendingDocuments.toMutableList()
                if (index in list.indices) {
                    removed = list.removeAt(index)
                }
                cur.copy(pendingDocuments = list)
            }
            removed?.let { doc ->
                pendingDocSourceUris.remove(doc.id)?.let { srcUri ->
                    attachmentPrewarmer.cancelForUri(srcUri)
                }
                attachmentPrewarmer.cancelForUri("doc://${doc.id}")
            }
        }
    }

    internal fun flagGeneratedImage(messageId: String, category: String, note: String, redactLocally: Boolean) {
        with(vm) {
            val target = _ui.value.messages.firstOrNull { it.id == messageId } ?: return
            val incognitoSnapshot = _ui.value.isIncognito
            viewModelScope.launch(Dispatchers.IO) {
                val total = if (incognitoSnapshot) {
                    // Zero-disk Incognito invariant (#206): never persist image flag reports to filesDir in Incognito!
                    _ui.value.flagCount
                } else {
                    val fingerprint = target.generatedImageRefs.joinToString(",")
                        .ifBlank { target.content }
                    FlagReportStore.saveImageReport(
                        storeFile = flagStoreFile,
                        category = category,
                        note = note,
                        imageRefOrPromptFingerprint = fingerprint,
                        modelProfile = _ui.value.installedImagePackName?.takeIf { it.isNotBlank() }
                            ?: ImageModelCatalog.defaultOfficialPack().id,
                        redactLocally = redactLocally,
                    )
                    FlagReportStore.listReports(flagStoreFile).size
                }
                _ui.update { cur ->
                    cur.copy(
                        flagCount = total,
                        messages = cur.messages.map { m ->
                            if (m.id == messageId) {
                                m.copy(
                                    flagged = true,
                                    redacted = redactLocally,
                                    flagCategory = category,
                                    generatedImageRefs = if (redactLocally) emptyList() else m.generatedImageRefs,
                                )
                            } else {
                                m
                            }
                        },
                    )
                }
                val flaggedMsg = _ui.value.messages.firstOrNull { it.id == messageId }
                if (flaggedMsg != null && !incognitoSnapshot && !_ui.value.isIncognito) {
                    persistIncrementalTurn(
                        _ui.value.activeConversationId,
                        _ui.value.activeConversationTitle,
                        listOf(flaggedMsg),
                        _ui.value.messages,
                    )
                }
            }
        }
    }

    internal fun pinGeneratedImageForEdit(mediaRef: String) {
        with(vm) {
            pinnedEditImageRef = mediaRef
        }
    }

    /**
     * Arms official `Ming-Image-0.2-Design` 2D Character Rigging layer decomposition
     * (`MingPromptEnhancer.LAYER_RIGGING_SYSTEM_PROMPT`) and populates the composer with an
     * editable rigging prompt ready to send with an attached or pinned illustration.
     */
    internal fun armMingCharacterRiggingPreset(subjectHint: String = "") {
        with(vm) {
            pendingMingRiggingMode = true
            val (_, userPrompt) = com.harmony.qwen4.image.MingPromptEnhancer.buildCharacterRiggingRequest(subjectHint)
            _ui.update {
                it.copy(
                    composerText = userPrompt,
                    composerExternalVersion = it.composerExternalVersion + 1L,
                )
            }
        }
    }

    /**
     * Inserts a zero-PE Bounding-Box-Guided Layer Decomposition prompt generated via
     * `MingPromptEnhancer.buildBboxLayerDecompositionPrompt(targets)` into the composer.
     */
    internal fun applyMingBboxLayerPrompt(targets: List<com.harmony.qwen4.image.LayerBboxTarget>): String {
        return with(vm) {
            pendingMingRiggingMode = false
            val prompt = com.harmony.qwen4.image.MingPromptEnhancer.buildBboxLayerDecompositionPrompt(targets)
            _ui.update {
                it.copy(
                    composerText = prompt,
                    composerExternalVersion = it.composerExternalVersion + 1L,
                )
            }
            return prompt
        }
    }

    internal fun cancelImageGeneration() {
        with(vm) {
            leaseScheduler.cancelActiveRun()
            activeLeaseJob?.cancel()
            activeLeaseJob = null
            val pending = pendingEphemeralBatch
            pendingEphemeralBatch = null
            if (pending != null) {
                updateAssistantMessage(pending.messageId) { m ->
                    m.copy(
                        imageGenState = null,
                        content = m.content.ifBlank { "Image generation cancelled." },
                        hasAnswerStarted = true,
                    )
                }
            }
            _ui.update { it.copy(isGenerating = false) }
        }
    }

    /**
     * Executes conversational image generation / self-healing strictly via ONE unified
     * [HardwareLeaseScheduler.run] call (`#1074`/`#1076`), eliminating recursive retry restarts
     * and publishing unified `agentSteps` + live shimmer progress.
     */
    internal fun startConversationalImageGeneration(
        convId: String,
        convTitle: String,
        sessionMemorySnapshot: String,
        snapshotToPersist: String?,
        priorMessages: List<ChatMessage>,
        userMsg: ChatMessage,
        rawPrompt: String,
        aspectRatio: String,
        referenceMediaRef: String?,
        isPhotoEdit: Boolean,
        isIncognito: Boolean,
        clearComposer: Boolean,
        clearPendingAttachments: Boolean,
        preferredPackIdOverride: String? = null,
        stepsOverride: Int? = null,
        enableMingPromptEnhanceOverride: Boolean? = null,
        qualityMode: String? = null,
        transparentRgbaOverride: Boolean? = null,
        flux2StudioConfigOverride: com.harmony.qwen4.image.Flux2StudioConfig? = null,
    ) {
        with(vm) {
            val isArUi = resolveIsArabic(_ui.value.appLanguage)
            val strings = stringsForLanguage(isArUi)
            val runId = leaseScheduler.nextRunId()
            val jobId = "lease_$runId"
            val assistantMsgId = UUID.randomUUID().toString()

            // Gate 2 Path-A-strict 8 GB unlock: guard `< 8 GB` cleanly with zero extra UI buttons!
            val imgCapability = leaseScheduler.checkImageGenerationCapability()
            if (!imgCapability.supported) {
                cleanupStagedFlux2TempFiles(flux2StudioConfigOverride)
                val blockedMsg = ChatMessage(
                    id = assistantMsgId,
                    seq = userMsg.seq + 1,
                    role = "assistant",
                    content = imgCapability.localizedMessage(isArUi),
                    hasAnswerStarted = true,
                )
                val updated = priorMessages + userMsg + blockedMsg
                _ui.update {
                    it.copy(
                        activeConversationId = convId,
                        activeConversationTitle = convTitle,
                        activeMemorySnapshot = sessionMemorySnapshot,
                        messages = updated,
                        totalMessagesCount = maxOf(it.totalMessagesCount + 2, updated.size),
                        composerText = if (clearComposer) "" else it.composerText,
                        composerExternalVersion = if (clearComposer) it.composerExternalVersion + 1L else it.composerExternalVersion,
                        pendingAttachments = if (clearPendingAttachments) emptyList() else it.pendingAttachments,
                        isGenerating = false,
                    )
                }
                if (clearPendingAttachments) {
                    clearPendingAttachmentSourceTracking(clearAttachments = true, clearDocuments = false)
                }
                persistIncrementalTurn(convId, convTitle, listOf(userMsg, blockedMsg), updated, clearDraft = clearComposer, memorySnapshotToSave = snapshotToPersist)
                return
            }

            val launchEpoch = chatSessionEpoch.get()
            val effectivePreferredPackId = preferredPackIdOverride?.takeIf { it.isNotBlank() } ?: prefs.selectedImagePackId
            val isMingRiggingRun = pendingMingRiggingMode
            pendingMingRiggingMode = false

            activeLeaseJob?.cancel()
            activeLeaseJob = viewModelScope.launch {
                // [P1-4] Run image pack directory scan, thermal probe, and /proc/meminfo strictly on Dispatchers.IO!
                val (installedPacks, thermalSnap, memAvailMb) = withContext(Dispatchers.IO) {
                    val packs = ImageModelCatalog.findAllInstalledOfficialPacks(ImageModelCatalog.imageModelsDir(appContext))
                    val therm = ImageOrchestrator.readThermalAndBatterySnapshot(appContext)
                    val mem = MemoryGuard.readPhysicalMemInfo(appContext).memAvailMb
                    Triple(packs, therm, mem)
                }
                if (!isActive || chatSessionEpoch.get() != launchEpoch) {
                    cleanupStagedFlux2TempFiles(flux2StudioConfigOverride)
                    return@launch
                }

                val (installedPack, _) = ImageModelCatalog.resolveEffectivePackForRun(
                    installedPacks = installedPacks,
                    preferredPackId = effectivePreferredPackId,
                    thermalStatus = thermalSnap.thermalStatus,
                    memAvailMb = memAvailMb,
                )
                if (installedPack == null) {
                    cleanupStagedFlux2TempFiles(flux2StudioConfigOverride)
                    val packPromptMsg = ChatMessage(
                        id = assistantMsgId,
                        seq = userMsg.seq + 1,
                        role = "assistant",
                        content = "",
                        hasAnswerStarted = true,
                        imageGenState = ImageGenerationUiState(
                            jobId = jobId,
                            phase = ImageGenPhase.NEEDS_PACK,
                            aspectRatio = aspectRatio,
                        ),
                    )
                    val updated = priorMessages + userMsg + packPromptMsg
                    _ui.update {
                        it.copy(
                            activeConversationId = convId,
                            activeConversationTitle = convTitle,
                            activeMemorySnapshot = sessionMemorySnapshot,
                            messages = updated,
                            totalMessagesCount = maxOf(it.totalMessagesCount + 2, updated.size),
                            composerText = if (clearComposer) "" else it.composerText,
                            composerExternalVersion = if (clearComposer) it.composerExternalVersion + 1L else it.composerExternalVersion,
                            pendingAttachments = if (clearPendingAttachments) emptyList() else it.pendingAttachments,
                            isGenerating = false,
                        )
                    }
                    if (clearPendingAttachments) {
                        clearPendingAttachmentSourceTracking(clearAttachments = true, clearDocuments = false)
                    }
                    persistIncrementalTurn(convId, convTitle, listOf(userMsg, packPromptMsg), updated, clearDraft = clearComposer, memorySnapshotToSave = snapshotToPersist)
                    return@launch
                }

                val effectiveSteps = stepsOverride?.coerceIn(1, 32) ?: installedPack.defaultSteps
                val extractedArabicText = ImageOrchestrator.extractRequestedArabicText(rawPrompt).orEmpty()
                val promptDraftingPolicy = resolveImagePromptDraftingPolicy(
                    packId = installedPack.packId,
                    isLocalNpuRunning = _ui.value.endpointMode == EndpointMode.LOCAL_NPU && _ui.value.telemetry.running,
                    isPhotoEdit = isPhotoEdit,
                    isMingRiggingRun = isMingRiggingRun,
                    expectedArabicText = extractedArabicText,
                    mingPromptEnhanceSetting = enableMingPromptEnhanceOverride ?: _ui.value.mingPromptEnhanceEnabled,
                )
                val initialGenUi = ImageGenerationUiState(
                    jobId = jobId,
                    phase = if (promptDraftingPolicy.includePromptDrafting) {
                        ImageGenPhase.DRAFTING_SCENE
                    } else {
                        ImageGenPhase.PREPARING_ENGINE
                    },
                    step = 0,
                    totalSteps = effectiveSteps,
                    aspectRatio = aspectRatio,
                )
                val assistantMsg = ChatMessage(
                    id = assistantMsgId,
                    seq = userMsg.seq + 1,
                    role = "assistant",
                    generatedImageAspect = aspectRatio,
                    imageGenState = initialGenUi,
                )
                val updated = priorMessages + userMsg + assistantMsg
                _ui.update {
                    it.copy(
                        activeConversationId = convId,
                        activeConversationTitle = convTitle,
                        activeMemorySnapshot = sessionMemorySnapshot,
                        messages = updated,
                        totalMessagesCount = maxOf(it.totalMessagesCount + 2, updated.size),
                        composerText = if (clearComposer) "" else it.composerText,
                        composerExternalVersion = if (clearComposer) it.composerExternalVersion + 1L else it.composerExternalVersion,
                        pendingAttachments = if (clearPendingAttachments) emptyList() else it.pendingAttachments,
                        isGenerating = true,
                    )
                }
                if (clearPendingAttachments) {
                    clearPendingAttachmentSourceTracking(clearAttachments = true, clearDocuments = false)
                }
                persistIncrementalTurn(convId, convTitle, listOf(userMsg, assistantMsg), updated, clearDraft = clearComposer, memorySnapshotToSave = snapshotToPersist)

                val refPath = referenceMediaRef?.let { MediaCache.resolveFullFile(appContext, it)?.absolutePath }.orEmpty()
                val blackboard = PipelineBlackboard(
                    runId = runId,
                    userPrompt = rawPrompt,
                    isIncognito = isIncognito,
                    isArabicUi = isArUi,
                    aspectRatio = aspectRatio,
                    isPhotoEdit = isPhotoEdit,
                    referenceMediaRef = referenceMediaRef,
                    referenceImagePath = refPath,
                ).apply {
                    expectedArabicText = extractedArabicText
                    extras["assistantMsgId"] = assistantMsgId
                    extras["activeModelId"] = installedPack.packId
                    extras["preferredImagePackId"] = installedPack.packId
                    if (!qualityMode.isNullOrBlank()) extras["qualityMode"] = qualityMode
                    if (isMingRiggingRun) extras["mingLayerRiggingMode"] = true
                    if (flux2StudioConfigOverride != null) extras["flux2StudioConfig"] = flux2StudioConfigOverride
                }

                val stages = ImageOrchestrator.buildImageStudioPipeline(
                    defaultSteps = effectiveSteps,
                    requiredMemMb = installedPack.requiredRamMb,
                    includePromptDrafting = promptDraftingPolicy.includePromptDrafting,
                    enableArabicTypographyHarmonizer = shouldEnableArabicTypographyHarmonizer(
                        settingEnabled = _ui.value.arabicTypographyHarmonizerEnabled,
                        rawPrompt = rawPrompt,
                        expectedArabicText = blackboard.expectedArabicText,
                    ),
                    enableMingPromptEnhance = promptDraftingPolicy.enableMingPromptEnhance,
                    transparentRgba = transparentRgbaOverride ?: _ui.value.imageTransparentRgbaEnabled,
                    readThermalPolicy = {
                        ImageOrchestrator.evaluateThermalAndBatteryPolicy(
                            snapshot = ImageOrchestrator.readThermalAndBatterySnapshot(appContext),
                            retriesUsed = blackboard.retriesUsed,
                        )
                    },
                    resolveCritiqueAttachment = { bb ->
                        val ref = bb.generatedImageRefs.lastOrNull() ?: return@buildImageStudioPipeline emptyList()
                        val f = MediaCache.resolveFullFile(appContext, ref)
                        if (f != null && f.isFile) {
                            val b64 = android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)
                            listOf(MediaAttachment(MediaAttachment.Kind.IMAGE, "Generated image", listOf("data:image/png;base64,$b64")))
                        } else {
                            emptyList()
                        }
                    },
                    compositeArabicText = { bb, targetArabic ->
                        val ref = bb.generatedImageRefs.lastOrNull() ?: return@buildImageStudioPipeline false
                        val f = MediaCache.resolveFullFile(appContext, ref) ?: return@buildImageStudioPipeline false
                        // Save clean blank-surface backup once so user position/preset adjustments re-render cleanly with 0 NPU cost
                        val backupParent = if (bb.isIncognito) MediaCache.incognitoGenDir(appContext) else appContext.cacheDir
                        val cleanBackup = File(backupParent, "ar_clean_${f.name}")
                        if (!cleanBackup.isFile && f.isFile) {
                            runCatching { f.copyTo(cleanBackup, overwrite = true) }
                        }
                        val signQuad = bb.extras["signQuadNorm"] as? com.harmony.qwen4.data.SignQuad
                        val preset = (bb.extras["arabicTypographyPreset"] as? ArabicTypographyPreset)
                            ?: ArabicPromptTypographyParser.inferPreset(bb.userPrompt)
                        val needsCleanPlateInpaint = (bb.extras["arabicNeedsCleanPlateInpaint"] as? Boolean) == true
                        bb.extras["arabicTypographyPreset"] = preset
                        val tashkeelState = _tashkeelRenderState.value
                        val ok = ArabicTypographyHarmonizer.harmonizeFileInPlace(
                            context = appContext,
                            pngFile = f,
                            options = ArabicTypographyOptions(
                                arabicText = targetArabic,
                                preset = preset,
                                customQuadNorm = signQuad,
                                inpaintBeforeComposite = needsCleanPlateInpaint,
                                tashkeelMode = tashkeelState.mode,
                                tashkeelPaletteChoice = tashkeelState.paletteChoice,
                                verifiedTashkeelTtfFile = tashkeelState.verifiedTtfFile,
                            ),
                            modelLabel = installedPack.displayName,
                        )
                        if (ok) {
                            MediaCache.invalidateMediaRef(appContext, ref)
                        }
                        ok
                    },
                    snapshotPath1Backup = { bb ->
                        val ref = bb.generatedImageRefs.lastOrNull() ?: return@buildImageStudioPipeline null
                        val f = MediaCache.resolveFullFile(appContext, ref) ?: return@buildImageStudioPipeline null
                        runCatching { if (f.isFile) f.readBytes() else null }.getOrNull()
                    },
                    restorePath1Backup = { bb, bytes ->
                        val ref = bb.generatedImageRefs.lastOrNull() ?: return@buildImageStudioPipeline false
                        val f = MediaCache.resolveFullFile(appContext, ref) ?: return@buildImageStudioPipeline false
                        runCatching {
                            val tmp = File(f.parentFile, "${f.name}.p1revert.tmp")
                            tmp.writeBytes(bytes)
                            if (!tmp.renameTo(f)) {
                                f.writeBytes(bytes)
                                runCatching { tmp.delete() }
                            }
                            MediaCache.invalidateMediaRef(appContext, ref)
                            true
                        }.getOrDefault(false)
                    },
                    verifyRelitArabicWithOcr = { _, targetArabic, relitBytes, fallbackBytes ->
                        val tashkeelState = _tashkeelRenderState.value
                        val allowTashkeelMarks = tashkeelState.mode.isEnabled &&
                            tashkeelState.verifiedTtfFile?.isFile == true &&
                            !TashkeelKitabEngine.isSacredQuranOrTajweedText(targetArabic)
                        kotlinx.coroutines.runBlocking {
                            ArabicTypographyHarmonizer.verifyRenderedArabicWithOcr(
                                context = appContext,
                                expectedArabic = targetArabic,
                                relightPngBytes = relitBytes,
                                harfBuzzFallbackPngBytes = fallbackBytes,
                                allowAutoTashkeelDiacritics = allowTashkeelMarks,
                            ).accepted
                        }
                    },
                    canRunFlux2Blend = {
                        installedPacks.isNotEmpty()
                    },
                    renderArabicReferenceCard = { bb, plan, width, height ->
                        val outFile = File(appContext.cacheDir, "exports/arabic_ref_${bb.runId}.png")
                        val tashkeelState = _tashkeelRenderState.value
                        runCatching {
                            ArabicTypographyHarmonizer.renderHarfBuzzReferenceCard(
                                context = appContext,
                                plan = plan,
                                width = width,
                                height = height,
                                outFile = outFile,
                                tashkeelMode = tashkeelState.mode,
                                tashkeelPaletteChoice = tashkeelState.paletteChoice,
                                verifiedTashkeelTtfFile = tashkeelState.verifiedTtfFile,
                            ).absolutePath
                        }.getOrNull()
                    },
                    verifyF2ArabicWithOcr = { bb, targetArabic ->
                        val ref = bb.generatedImageRefs.lastOrNull() ?: return@buildImageStudioPipeline false
                        val f = MediaCache.resolveFullFile(appContext, ref) ?: return@buildImageStudioPipeline false
                        val tashkeelState = _tashkeelRenderState.value
                        val allowTashkeelMarks = tashkeelState.mode.isEnabled &&
                            tashkeelState.verifiedTtfFile?.isFile == true &&
                            !TashkeelKitabEngine.isSacredQuranOrTajweedText(targetArabic)
                        // Cooperative suspend invocation (zero blocking thread pinning, #243.7 / #248).
                        ArabicTypographyHarmonizer.verifySinglePngArabicWithOcr(
                            context = appContext,
                            expectedArabic = targetArabic,
                            pngFile = f,
                            allowAutoTashkeelDiacritics = allowTashkeelMarks,
                        )
                    },
                )

                withContext(Dispatchers.IO) {
                    try {
                        // [P1-6] Release voice native arenas (Cohere 2.0 / Supertonic-3 / Smart Turn) and OCR
                        // handles BEFORE :engine checks MemAvailable and binds :image!
                        runCatching { offlineAudioOrchestrator.releaseNativeSession() }
                        runCatching { WaraqaOcrService.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) }
                        if (leaseScheduler.leaseMachine.isFaultLatched) {
                            leaseScheduler.reconcileFault()
                        }
                        val runResult = leaseScheduler.run(
                            stages = stages,
                            blackboard = blackboard,
                            totalBudgetMs = HardwareLeaseScheduler.recommendedImagePipelineBudgetMs(
                                steps = effectiveSteps,
                                memTotalMb = _ui.value.memTotalMb,
                            ),
                            onStepsUpdated = { stepList ->
                                updateAssistantMessage(assistantMsgId) { m ->
                                    m.copy(agentSteps = stepList)
                                }
                            },
                        )

                        val finalRefs = blackboard.generatedImageRefs.toList()
                        if (runResult.success && finalRefs.isNotEmpty()) {
                            val arText = blackboard.expectedArabicText.trim()
                            val arPreset = (blackboard.extras["arabicTypographyPreset"] as? ArabicTypographyPreset)?.wire.orEmpty()
                            _ui.update { cur ->
                                cur.copy(
                                    messages = cur.messages.map { m ->
                                        if (m.id == assistantMsgId) {
                                            m.copy(
                                                imageGenState = null,
                                                generatedImageRefs = finalRefs,
                                                generatedImageAspect = blackboard.aspectRatio,
                                                agentSteps = runResult.steps,
                                                hasAnswerStarted = true,
                                                harmonizedArabicText = arText,
                                                harmonizedArabicPresetWire = arPreset,
                                            )
                                        } else {
                                            m
                                        }
                                    },
                                    lastCompletedImageGenNonce = cur.lastCompletedImageGenNonce + 1L,
                                )
                            }
                            val finalMsg = _ui.value.messages.firstOrNull { it.id == assistantMsgId }
                            if (finalMsg != null && !isIncognito) {
                                persistIncrementalTurn(convId, convTitle, listOf(finalMsg), _ui.value.messages)
                            }
                        } else {
                            // Belt-and-suspenders cleanup of all tracked PNGs / media refs on abort/BlockUnsafe/cancel
                            blackboard.purgeTrackedFiles(
                                deleteMediaRef = { ref ->
                                    MediaCache.resolveFullFile(appContext, ref)?.let { runCatching { it.delete() } }
                                },
                            )
                            val messageText = when {
                                runResult.cancelled ->
                                    if (isArUi) "تم إلغاء إنشاء الصورة." else "Image generation cancelled."
                                runResult.deferredThermal -> strings.imageGen.thermalCooldownNotice
                                runResult.abortedPhase == ImageGenPhase.BLOCKED_SAFETY ->
                                    runResult.errorMessage.ifBlank { strings.imageGen.safetyBlockedOutputNotice }
                                runResult.errorMessage.isNotBlank() -> runResult.errorMessage
                                else ->
                                    if (isArUi) "تعذّر إنشاء الصورة." else "Could not generate image."
                            }
                            updateAssistantMessage(assistantMsgId) { m ->
                                m.copy(
                                    imageGenState = null,
                                    generatedImageRefs = emptyList(),
                                    agentSteps = runResult.steps,
                                    content = messageText,
                                    hasAnswerStarted = true,
                                )
                            }
                        }
                    } finally {
                        (blackboard.extras["arabicRefCardPath"] as? String)
                            ?.takeIf { it.isNotBlank() }
                            ?.let { runCatching { File(it).delete() } }
                        (blackboard.extras["flux2StudioConfig"] as? com.harmony.qwen4.image.Flux2StudioConfig)?.let { cfg ->
                            val tempDirs = listOf(
                                File(appContext.cacheDir, com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.STAGING_SUBDIR),
                                MediaCache.incognitoGenDir(appContext),
                            )
                            for (p in listOf(cfg.canvasImagePath, cfg.maskImagePath)) {
                                if (p.isNotBlank() &&
                                    com.harmony.qwen4.image.Flux2SnapbackCompositor.isSafeConfinedImageFile(p, tempDirs)
                                ) {
                                    runCatching { File(p).delete() }
                                }
                            }
                        }
                        blackboard.clearSensitiveData()
                        imagePreviewSeq.incrementAndGet()
                        imagePreviewDecodeJob?.cancel()
                        imagePreviewDecodeJob = null
                        imagePreviewDecoder.clear()
                        if (chatSessionEpoch.get() == launchEpoch) {
                            _ui.update { cur ->
                                if (chatSessionEpoch.get() == launchEpoch) {
                                    cur.copy(isGenerating = false)
                                } else {
                                    cur
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun handleImageProgressBroadcast(intent: Intent) {
        with(vm) {
            val jobId = intent.getStringExtra(HarmonyEngineService.EXTRA_IMAGE_JOB_ID).orEmpty()
            val pending = pendingEphemeralBatch ?: return
            if (jobId != pending.jobId) return

            val phaseWire = intent.getStringExtra(HarmonyEngineService.EXTRA_IMAGE_PHASE).orEmpty()
            val step = intent.getIntExtra(HarmonyEngineService.EXTRA_IMAGE_STEP, 0)
            val total = intent.getIntExtra(HarmonyEngineService.EXTRA_IMAGE_TOTAL_STEPS, 4).coerceAtLeast(1)
            val rgb = intent.getByteArrayExtra(HarmonyEngineService.EXTRA_IMAGE_PREVIEW_RGB)
            val pw = intent.getIntExtra(HarmonyEngineService.EXTRA_IMAGE_PREVIEW_WIDTH, 0)
            val ph = intent.getIntExtra(HarmonyEngineService.EXTRA_IMAGE_PREVIEW_HEIGHT, 0)

            pending.onProgress(step, total, rgb, pw, ph)

            val isUpscaleOnly = pending.isUpscaleOnly || jobId.startsWith("upscale4x_")
            if (phaseWire == ImageHandoffPhase.RUNNING_IMAGE.wire) {
                // Forward broadcast epoch if present; when absent (0L), NdGuardNpuLease's #329
                // epoch fence ensures delayed progress broadcasts never clobber a fenced :engine state.
                val progressEpoch = intent.getLongExtra(NdGuardNpuLease.JSON_KEY_EPOCH, 0L).coerceAtLeast(0L)
                NdGuardNpuLease.shared.syncFromRemoteProcess(
                    remoteOwner = NpuTenant.IMAGE_DIT,
                    remoteEpoch = progressEpoch,
                )
            }
            // [B30 P0] Upscale-only jobs display their own inline "Upscaling 4×…" state via
            // `upscalingImageRef` on the existing GeneratedImageResultCard — never overwrite
            // `m.imageGenState` with a second "Creating image (step 0/1)..." card!
            if (!shouldWriteProgressToMessageImageGenState(pending, jobId)) return

            val uiPhase = resolveImageProgressPhase(phaseWire = phaseWire, isUpscaleJob = isUpscaleOnly)

            if (pending.messageId.isNotBlank()) {
                val usingTaef2 = _ui.value.flux2Taef2PreviewEnabled && _ui.value.flux2Taef2Installed
                updateAssistantMessage(pending.messageId) { m ->
                    val prev = m.imageGenState
                    m.copy(
                        imageGenState = ImageGenerationUiState(
                            jobId = jobId,
                            phase = uiPhase,
                            step = step,
                            totalSteps = total,
                            aspectRatio = pending.aspectRatio,
                            previewBitmap = prev?.previewBitmap,
                            usingTaef2Preview = usingTaef2,
                        ),
                    )
                }
            }

            // Decode progressive RGB preview strictly off the Main Thread using a reusable IntArray
            // scratch, guarded by monotonic imagePreviewSeq so older steps never clobber newer frames!
            if (rgb != null && pw > 0 && ph > 0 && rgb.size.toLong() >= pw.toLong() * ph.toLong() * 3L && pending.messageId.isNotBlank()) {
                val previewGen = imagePreviewSeq.incrementAndGet()
                val targetMsgId = pending.messageId
                val aspectRatio = pending.aspectRatio
                imagePreviewDecodeJob?.cancel()
                imagePreviewDecodeJob = viewModelScope.launch(Dispatchers.Default) {
                    val decoded = runCatching {
                        imagePreviewDecoder.decodeRgbToBitmap(rgb, pw, ph)
                    }.getOrNull() ?: return@launch
                    if (imagePreviewSeq.get() != previewGen || pendingEphemeralBatch?.jobId != jobId) {
                        if (!decoded.isRecycled) decoded.recycle()
                        return@launch
                    }
                    var installed = false
                    updateAssistantMessage(targetMsgId) { m ->
                        installed = false
                        val prev = m.imageGenState ?: return@updateAssistantMessage m
                        if (prev.jobId != jobId || imagePreviewSeq.get() != previewGen) {
                            return@updateAssistantMessage m
                        }
                        installed = true
                        m.copy(
                            imageGenState = prev.copy(
                                aspectRatio = aspectRatio,
                                previewBitmap = decoded,
                            ),
                        )
                    }
                    if (!installed && !decoded.isRecycled) {
                        decoded.recycle()
                    }
                }
            }
        }
    }

    internal fun handleImageResultBroadcast(intent: Intent) {
        with(vm) {
            val jobId = intent.getStringExtra(HarmonyEngineService.EXTRA_IMAGE_JOB_ID).orEmpty()
            if (NdGuardNpuLease.shared.isOwnedBy(NpuTenant.IMAGE_DIT) && !_ui.value.telemetry.running) {
                NdGuardNpuLease.shared.clearRemoteProcessMirror("image_handoff_complete")
            }
            val pending = pendingEphemeralBatch ?: return
            if (jobId != pending.jobId) return
            imagePreviewSeq.incrementAndGet()
            imagePreviewDecodeJob?.cancel()
            imagePreviewDecodeJob = null
            imagePreviewDecoder.clear()
            pending.resultDeferred.complete(intent)
        }
    }

    internal fun decodeDataUriBitmap(dataUri: String): Bitmap? = with(vm) {
        decodeBase64OrDataUriBitmap(dataUri)
    }

    internal fun decodeBase64OrDataUriBitmap(raw: String): Bitmap? = with(vm) {
        runCatching {
        val trimmed = raw.trim()
        val b64 = trimmed.substringAfter("base64,", trimmed)
        .replace("\n", "")
        .replace("\r", "")
        // Reject oversized payloads before decoding base64 (#163 [C5-AND-5]: 12 MiB byte cap).
        if (b64.isEmpty() || b64.length > MAX_BASE64_IMAGE_CHARS) return@runCatching null
        val bytes = Base64.getDecoder().decode(b64)
        if (bytes.isEmpty() || bytes.size > MAX_DECODED_IMAGE_BYTES) return@runCatching null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sampleSize = computeSafeBitmapDecodeSampleSize(
        rawWidth = bounds.outWidth,
        rawHeight = bounds.outHeight,
        maxDim = MAX_DECODED_IMAGE_DIM,
        maxPixels = MAX_DECODED_IMAGE_PIXELS,
        ) ?: return@runCatching null
        val opts = BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val rawBmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@runCatching null
        val orient = MediaEncoder.readExifOrientationFromBytes(bytes)
        val oriented = MediaEncoder.applyExifOrientation(rawBmp, orient)
        if (oriented !== rawBmp && !rawBmp.isRecycled) rawBmp.recycle()
        oriented
        }.getOrNull()
    }

    internal fun setSafWorkspaceUri(treeUri: Uri): Boolean {
        return with(vm) {
            userMutatedSafWorkspace.set(true)
            val saved = safWorkspaceStore.saveWorkspaceUri(treeUri) ?: return false
            _ui.update {
                it.copy(
                    safWorkspace = saved,
                    canUndoWorkspaceEdit = false,
                    lastWorkspaceUndoSummary = "",
                )
            }
            viewModelScope.launch(Dispatchers.IO) {
                val hasUndo = agentWorkspaceUndoStore.hasUndoForWorkspace(saved.treeUriString)
                val undoSummary = agentWorkspaceUndoStore.peekLatestSummary(saved.treeUriString)
                _ui.update { cur ->
                    if (cur.safWorkspace.treeUriString == saved.treeUriString) {
                        cur.copy(
                            canUndoWorkspaceEdit = hasUndo,
                            lastWorkspaceUndoSummary = undoSummary,
                        )
                    } else {
                        cur
                    }
                }
            }
            return true
        }
    }

    internal fun setArabicTypographyHarmonizerEnabled(enabled: Boolean) {
        with(vm) {
            prefs.arabicTypographyHarmonizerEnabled = enabled
            _ui.update { it.copy(arabicTypographyHarmonizerEnabled = enabled) }
        }
    }

    internal fun setMingPromptEnhanceEnabled(enabled: Boolean) {
        with(vm) {
            prefs.mingPromptEnhanceEnabled = enabled
            _ui.update { it.copy(mingPromptEnhanceEnabled = enabled) }
        }
    }

    internal fun setImageTransparentRgbaEnabled(enabled: Boolean) {
        with(vm) {
            prefs.imageTransparentRgbaEnabled = enabled
            _ui.update { it.copy(imageTransparentRgbaEnabled = enabled) }
        }
    }

    internal fun setFlux2SnapbackLockEnabled(enabled: Boolean) {
        with(vm) {
            prefs.flux2SnapbackLockEnabled = enabled
            _ui.update { it.copy(flux2SnapbackLockEnabled = enabled) }
        }
    }

    internal fun setFlux2FacefixEnabled(enabled: Boolean) {
        with(vm) {
            prefs.flux2FacefixEnabled = enabled
            _ui.update { it.copy(flux2FacefixEnabled = enabled) }
        }
    }

    internal fun setFlux2Stream2SlotEnabled(enabled: Boolean) {
        with(vm) {
            prefs.flux2Stream2SlotEnabled = enabled
            _ui.update { it.copy(flux2Stream2SlotEnabled = enabled) }
        }
    }

    internal fun setFlux2VaeTiledBpbEnabled(enabled: Boolean) {
        with(vm) {
            prefs.flux2VaeTiledBpbEnabled = enabled
            _ui.update { it.copy(flux2VaeTiledBpbEnabled = enabled) }
        }
    }

    internal fun setFlux2VaeTilePx(tilePx: Int) {
        with(vm) {
            val clamped = com.harmony.qwen4.image.Flux2StudioConfig.clampVaeTilePx(tilePx)
            prefs.flux2VaeTilePx = clamped
            _ui.update { it.copy(flux2VaeTilePx = clamped) }
        }
    }

    internal fun setFlux2DiffDiffusionEnabled(enabled: Boolean) {
        with(vm) {
            prefs.flux2DiffDiffusionEnabled = enabled
            _ui.update { it.copy(flux2DiffDiffusionEnabled = enabled) }
        }
    }

    internal fun setFlux2Taef2PreviewEnabled(enabled: Boolean) {
        with(vm) {
            prefs.flux2Taef2PreviewEnabled = enabled
            _ui.update { it.copy(flux2Taef2PreviewEnabled = enabled) }
        }
    }

    internal fun setFlux2UpscalerChoice(choice: com.harmony.qwen4.image.ImageUpscalerModelChoice) {
        with(vm) {
            prefs.flux2UpscalerChoice = choice
            _ui.update { it.copy(flux2UpscalerChoice = choice) }
            viewModelScope.launch(Dispatchers.IO) {
                val installed = ImageModelCatalog.findInstalledUpscalerFile(
                    ImageModelCatalog.imageModelsDir(appContext),
                    choice,
                ) != null
                _ui.update { it.copy(flux2UpscalerInstalled = installed) }
            }
        }
    }

    internal fun setFlux2AutoUpscale4xEnabled(enabled: Boolean) {
        with(vm) {
            prefs.flux2AutoUpscale4xEnabled = enabled
            _ui.update { it.copy(flux2AutoUpscale4xEnabled = enabled) }
        }
    }

    /**
     * Runs an on-device 4× super-resolution upscale (`QuickSRNetLarge`, `BSD-3-Clause`,
     * scratch DIV2K) on an existing generated image inside the ephemeral `:image` process
     * (respecting Single-Accelerator Lease & Incognito zero-disk isolation).
     */
    internal fun upscaleGeneratedImage4x(
        messageId: String,
        mediaRef: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        with(vm) {
            val snap = _ui.value
            val isAr = resolveIsArabic(snap.appLanguage)
            val strings = stringsForLanguage(isAr)
            if (snap.isGenerating ||
                !leaseScheduler.isIdle ||
                snap.upscalingImageRef != null ||
                snap.isImageHandoffActive ||
                pendingEphemeralBatch != null
            ) {
                onResult(false, if (isAr) "معالج الصور مشغول حالياً" else "Image Studio is currently busy")
                return
            }
            val launchEpoch = chatSessionEpoch.get()
            _ui.update { it.copy(upscalingImageRef = mediaRef) }
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { offlineAudioOrchestrator.releaseNativeSession() }
                runCatching { com.harmony.qwen4.ocr.WaraqaOcrService.releaseHmxIfActive() }
                val imageDir = ImageModelCatalog.imageModelsDir(appContext)
                val upscalerFile = ImageModelCatalog.findInstalledUpscalerFile(imageDir, snap.flux2UpscalerChoice)
                if (upscalerFile == null) {
                    _ui.update { it.copy(upscalingImageRef = null, flux2UpscalerInstalled = false) }
                    withContext(Dispatchers.Main) {
                        onResult(false, strings.imageUpscalerPackMissingToast)
                    }
                    return@launch
                }
                val srcFile = MediaCache.resolveFullFile(appContext, mediaRef)
                if (srcFile == null || !srcFile.isFile) {
                    _ui.update { it.copy(upscalingImageRef = null) }
                    withContext(Dispatchers.Main) {
                        onResult(false, if (isAr) "تعذّر العثور على الصورة الأصلية" else "Source image not found")
                    }
                    return@launch
                }

                val isIncognito = _ui.value.isIncognito
                val outDir = if (isIncognito) {
                    MediaCache.incognitoGenDir(appContext)
                } else {
                    File(appContext.cacheDir, "image_staging").apply { mkdirs() }
                }
                val jobId = "upscale4x_${UUID.randomUUID().toString().take(8)}"
                val stagedOut = File(outDir, "${jobId}.png")
                val targetAspect = _ui.value.messages
                    .firstOrNull { it.id == messageId }
                    ?.generatedImageAspect
                    ?.takeIf { it.isNotBlank() }
                    ?: "1:1"
                val deferred = CompletableDeferred<Intent>()
                pendingEphemeralBatch = PendingEphemeralBatch(
                    jobId = jobId,
                    messageId = messageId,
                    aspectRatio = targetAspect,
                    resultDeferred = deferred,
                    onProgress = { _, _, _, _, _ -> },
                    isUpscaleOnly = true,
                )
                val intent = HarmonyEngineService.buildRunImageUpscaleIntent(
                    context = appContext,
                    jobId = jobId,
                    upscalerModelPath = upscalerFile.absolutePath,
                    inPngPath = srcFile.absolutePath,
                    outPngPath = stagedOut.absolutePath,
                    modelLabel = "Harmony Image Studio 4x (${upscalerFile.nameWithoutExtension})",
                    isIncognito = isIncognito,
                    scaleFactor = com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_4X,
                )
                _ui.update { it.copy(isImageHandoffActive = true) }
                try {
                    withContext(Dispatchers.Main) {
                        runCatching {
                            androidx.core.content.ContextCompat.startForegroundService(appContext, intent)
                        }.onFailure { err ->
                            val failIntent = Intent().apply {
                                putExtra(HarmonyEngineService.EXTRA_IMAGE_SUCCESS, false)
                                putExtra(HarmonyEngineService.EXTRA_IMAGE_ERROR_MSG, "Could not launch 4x upscaler: ${err.message}")
                            }
                            deferred.complete(failIntent)
                        }
                    }
                    val resIntent = kotlinx.coroutines.withTimeoutOrNull(120_000L) { deferred.await() }
                    val ok = resIntent?.getBooleanExtra(HarmonyEngineService.EXTRA_IMAGE_SUCCESS, false) == true
                    val outPath = resIntent?.getStringExtra(HarmonyEngineService.EXTRA_IMAGE_OUT_PATH).orEmpty()
                    val errMsg = resIntent?.getStringExtra(HarmonyEngineService.EXTRA_IMAGE_ERROR_MSG).orEmpty()
                    val outFile = outPath.takeIf { it.isNotBlank() }?.let { File(it) }
                    if (ok && outFile != null && outFile.isFile && outFile.length() > 8L) {
                        if (chatSessionEpoch.get() != launchEpoch) {
                            runCatching { outFile.delete() }
                            runCatching { stagedOut.delete() }
                            return@launch
                        }
                        // Atomically replace target generated PNG in place and refresh card thumbnail
                        val tmpTarget = File(srcFile.parentFile, "${srcFile.name}.4x.tmp")
                        val replaced = runCatching {
                            outFile.copyTo(tmpTarget, overwrite = true)
                            if (!tmpTarget.renameTo(srcFile)) {
                                tmpTarget.copyTo(srcFile, overwrite = true)
                                tmpTarget.delete()
                            }
                            true
                        }.getOrDefault(false)
                        runCatching { if (outFile.absolutePath != srcFile.absolutePath) outFile.delete() }
                        if (replaced) {
                            MediaCache.invalidateMediaRef(appContext, mediaRef)
                            updateAssistantMessage(messageId) { m ->
                                m.copy(harmonizedImageRevision = m.harmonizedImageRevision + 1)
                            }
                            withContext(Dispatchers.Main) {
                                onResult(true, strings.imageUpscaleSuccessToast)
                            }
                        } else {
                            runCatching { tmpTarget.delete() }
                            withContext(Dispatchers.Main) {
                                onResult(false, if (isAr) "تعذّر حفظ الصورة المكبّرة" else "Could not save upscaled image")
                            }
                        }
                    } else {
                        runCatching { stagedOut.delete() }
                        withContext(Dispatchers.Main) {
                            onResult(false, errMsg.ifBlank { if (isAr) "فشل تكبير الصورة 4×" else "4× upscale failed" })
                        }
                    }
                } finally {
                    pendingEphemeralBatch = null
                    updateAssistantMessage(messageId) { m -> clearImageGenStateForJob(m, jobId) }
                    _ui.update { it.copy(isImageHandoffActive = false, upscalingImageRef = null) }
                }
            }
        }
    }

    internal fun cleanupStagedFlux2TempFiles(cfg: com.harmony.qwen4.image.Flux2StudioConfig?) {
        with(vm) {
            if (cfg == null) return
            val tempDirs = listOf(
                File(appContext.cacheDir, com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.STAGING_SUBDIR),
                MediaCache.incognitoGenDir(appContext),
            )
            val paths = listOf(cfg.canvasImagePath, cfg.maskImagePath).filter { it.isNotBlank() }
            if (paths.isEmpty()) return
            viewModelScope.launch(Dispatchers.IO) {
                for (p in paths) {
                    if (com.harmony.qwen4.image.Flux2SnapbackCompositor.isSafeConfinedImageFile(p, tempDirs)) {
                        runCatching { File(p).delete() }
                    }
                }
            }
        }
    }

    /**
     * Stages a user-selected gallery photo (Android Photo Picker, `+0` storage permissions) into
     * Harmony's confined staging cache (or Incognito dir) with EXIF auto-rotation applied so
     * [Flux2InpaintEditorDialog] displays upright portrait/landscape geometry (`#225` #1 & #6).
     */
    internal fun stagePickedPhotoForInpaint(uri: Uri, onReady: (String?) -> Unit) {
        with(vm) {
            val launchEpoch = chatSessionEpoch.get()
            val incognitoSnapshot = _ui.value.isIncognito
            viewModelScope.launch(Dispatchers.IO) {
                val ref = try {
                    val bmp = decodeStudioBitmapFromUri(uri, maxSidePx = 1536) ?: return@launch withContext(Dispatchers.Main) {
                        onReady(null)
                    }
                    val pngBytes = try {
                        java.io.ByteArrayOutputStream().use { bos ->
                            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos)
                            bos.toByteArray()
                        }
                    } finally {
                        bmp.recycle()
                    }
                    val stagingDir = if (incognitoSnapshot) {
                        MediaCache.incognitoGenDir(appContext)
                    } else {
                        File(appContext.cacheDir, com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.STAGING_SUBDIR).apply { mkdirs() }
                    }
                    com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.stageRawUserPhotoBytesToStagingDir(
                        stagingDir = stagingDir,
                        rawPngBytes = pngBytes,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                val stillValid = isActive &&
                    chatSessionEpoch.get() == launchEpoch &&
                    _ui.value.isIncognito == incognitoSnapshot
                if (!stillValid) {
                    if (ref != null) {
                        com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.deleteStagedCanvasIfTemporary(appContext, ref)
                    }
                    withContext(Dispatchers.Main) { onReady(null) }
                    return@launch
                }
                withContext(Dispatchers.Main) {
                    onReady(ref)
                }
            }
        }
    }

    /**
     * Launches a clean-room `v4.2` FLUX.2 brush-mask inpainting run (`--canvas`, `--mask`,
     * `--denoise`, `--mask-feather`, Snapback lock, `--diff-diffusion`, `--facefix`,
     * `--stream-2slot`, `--vae-tiled-bpb`) strictly through `ContentSafetyFilter` and the
     * unified `HardwareLeaseScheduler` pipeline.
     */
    internal fun startFlux2BrushInpaint(
        canvasMediaRef: String,
        prompt: String,
        strokes: List<com.harmony.qwen4.image.Flux2BrushStroke>,
        canvasWidth: Int,
        canvasHeight: Int,
        denoiseStrength: Float,
        maskFeatherPx: Int,
        snapbackLock: Boolean,
        diffDiffusion: Boolean,
        facefixEnabled: Boolean,
    ) {
        with(vm) {
            val cleanPrompt = prompt.trim()
            if (cleanPrompt.isEmpty() || strokes.isEmpty()) return
            val state = _ui.value
            val isArUi = resolveIsArabic(state.appLanguage)
            val incognito = state.isIncognito
            val isTempStaged = com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.isStagedCanvasRef(canvasMediaRef)
            val convId = state.activeConversationId.ifBlank { UUID.randomUUID().toString() }
            val convTitle = state.activeConversationTitle.ifBlank {
                if (incognito) "Temporary Chat" else cleanPrompt.take(40)
            }
            val nextSeq = (state.messages.maxOfOrNull { it.seq } ?: -1) + 1
            val initialUserMsg = ChatMessage(
                seq = nextSeq,
                role = "user",
                content = cleanPrompt,
                mediaRefs = if (isTempStaged) emptyList() else listOf(canvasMediaRef),
            )

            val imgSafety = ContentSafetyFilter.evaluateImageRequest(
                rawUserPrompt = cleanPrompt,
                isPhotoEdit = true,
                isArabicUi = isArUi,
            )
            if (!imgSafety.allowed) {
                if (isTempStaged) {
                    viewModelScope.launch(Dispatchers.IO) {
                        com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.deleteStagedCanvasIfTemporary(appContext, canvasMediaRef)
                    }
                }
                val safeRefusal = ChatMessage(
                    seq = nextSeq + 1,
                    role = "assistant",
                    content = imgSafety.refusalMessage,
                    hasAnswerStarted = true,
                )
                val updatedHistory = state.messages + initialUserMsg + safeRefusal
                _ui.update {
                    it.copy(
                        activeConversationId = convId,
                        activeConversationTitle = convTitle,
                        messages = updatedHistory,
                        totalMessagesCount = maxOf(it.totalMessagesCount + 2, updatedHistory.size),
                        isGenerating = false,
                    )
                }
                persistIncrementalTurn(convId, convTitle, listOf(initialUserMsg, safeRefusal), updatedHistory, clearDraft = false, memorySnapshotToSave = null)
                return
            }

            val targetSpec = com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.resolveTargetSpec(canvasWidth, canvasHeight)
            val launchEpoch = chatSessionEpoch.get()
            viewModelScope.launch {
                data class StagedInpaintAssets(
                    val canvasPngPath: String,
                    val maskPngPath: String,
                    val bubbleMediaRef: String,
                )
                val stagedAssets = withContext(Dispatchers.IO) {
                    val sourceFile = if (isTempStaged) {
                        com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.resolveStagedCanvasFile(appContext, canvasMediaRef)
                    } else {
                        MediaCache.resolveFullFile(appContext, canvasMediaRef)
                    }?.takeIf { it.isFile } ?: return@withContext null

                    val outDir = if (incognito) {
                        MediaCache.incognitoGenDir(appContext)
                    } else {
                        File(appContext.cacheDir, com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.STAGING_SUBDIR).apply { mkdirs() }
                    }
                    val ts = System.currentTimeMillis()
                    val exactCanvasFile = File(outDir, "flux2_canvas_$ts.png")
                    val okCanvas = com.harmony.qwen4.image.Flux2InpaintCanvasPlanner.stageCanvasAsExactPng(
                        sourceFile = sourceFile,
                        targetWidth = targetSpec.targetWidth,
                        targetHeight = targetSpec.targetHeight,
                        outPngFile = exactCanvasFile,
                    )
                    if (!okCanvas) {
                        runCatching { exactCanvasFile.delete() }
                        if (isTempStaged) runCatching { sourceFile.delete() }
                        return@withContext null
                    }

                    val maskFile = File(outDir, "flux2_mask_$ts.png")
                    val okMask = com.harmony.qwen4.image.Flux2MaskRasterizer.writeMaskPngFile(
                        strokes = strokes,
                        width = targetSpec.targetWidth,
                        height = targetSpec.targetHeight,
                        outFile = maskFile,
                    )
                    if (!okMask) {
                        runCatching { exactCanvasFile.delete() }
                        runCatching { maskFile.delete() }
                        if (isTempStaged) runCatching { sourceFile.delete() }
                        return@withContext null
                    }

                    // Direct streaming file copy (ZERO ~65 MiB Base64 encode/decode churn, ZERO AI XMP stamp, `#225` #6).
                    val bubbleRef = if (isTempStaged) {
                        val savedRef = if (!incognito) {
                            MediaCache.saveRawUserImageFileToDisk(
                                context = appContext,
                                sourceFile = sourceFile,
                                extension = "png",
                            ).orEmpty()
                        } else {
                            ""
                        }
                        runCatching { sourceFile.delete() }
                        savedRef
                    } else {
                        canvasMediaRef
                    }

                    StagedInpaintAssets(
                        canvasPngPath = exactCanvasFile.absolutePath,
                        maskPngPath = maskFile.absolutePath,
                        bubbleMediaRef = bubbleRef,
                    )
                }
                if (!isActive || chatSessionEpoch.get() != launchEpoch || stagedAssets == null) {
                    if (stagedAssets != null) {
                        withContext(Dispatchers.IO) {
                            runCatching { File(stagedAssets.canvasPngPath).delete() }
                            runCatching { File(stagedAssets.maskPngPath).delete() }
                        }
                    }
                    return@launch
                }

                val curUi = _ui.value
                val postIoSeq = (curUi.messages.maxOfOrNull { it.seq } ?: -1) + 1
                val userMsg = initialUserMsg.copy(
                    seq = postIoSeq,
                    mediaRefs = if (stagedAssets.bubbleMediaRef.isNotBlank()) listOf(stagedAssets.bubbleMediaRef) else emptyList(),
                )
                val flux2Config = com.harmony.qwen4.image.Flux2StudioConfig(
                    snapbackBackgroundLock = snapbackLock,
                    canvasImagePath = stagedAssets.canvasPngPath,
                    maskImagePath = stagedAssets.maskPngPath,
                    denoiseStrength = com.harmony.qwen4.image.Flux2StudioConfig.clampDenoise(denoiseStrength),
                    diffDiffusion = diffDiffusion,
                    maskFeatherPx = com.harmony.qwen4.image.Flux2StudioConfig.clampFeatherPx(maskFeatherPx),
                    facefixEnabled = facefixEnabled,
                    facefixDenoise = if (facefixEnabled) com.harmony.qwen4.image.Flux2StudioConfig.DEFAULT_FACEFIX_DENOISE else 0.0f,
                    stream2SlotEnabled = curUi.flux2Stream2SlotEnabled,
                    vaeTiledBpbEnabled = curUi.flux2VaeTiledBpbEnabled,
                    vaeTilePx = curUi.flux2VaeTilePx,
                )
                startConversationalImageGeneration(
                    convId = convId,
                    convTitle = convTitle,
                    sessionMemorySnapshot = curUi.activeMemorySnapshot,
                    snapshotToPersist = null,
                    priorMessages = curUi.messages,
                    userMsg = userMsg,
                    rawPrompt = cleanPrompt,
                    aspectRatio = targetSpec.aspectRatio,
                    referenceMediaRef = stagedAssets.bubbleMediaRef,
                    isPhotoEdit = true,
                    isIncognito = incognito,
                    clearComposer = false,
                    clearPendingAttachments = false,
                    flux2StudioConfigOverride = flux2Config,
                )
            }
        }
    }

    /**
     * Re-harmonizes Arabic typography on a generated image in `< 40 ms` CPU (zero NPU cost)
     * whenever the user edits the Arabic text, switches preset, or nudges position.
     */
    internal fun reharmonizeArabicImage(
        messageId: String,
        mediaRef: String,
        arabicText: String,
        preset: ArabicTypographyPreset,
        offsetNormX: Float = 0f,
        offsetNormY: Float = 0f,
    ) {
        with(vm) {
            val cleanText = arabicText.trim()
            if (cleanText.isEmpty()) return
            viewModelScope.launch(Dispatchers.IO) {
                val targetFile = MediaCache.resolveFullFile(appContext, mediaRef) ?: return@launch
                if (!targetFile.isFile) return@launch
                val cleanBackupDir = if (MediaCache.isIncognitoMediaRef(mediaRef)) {
                    MediaCache.incognitoGenDir(appContext)
                } else {
                    appContext.cacheDir
                }
                val cleanBackup = File(cleanBackupDir, "ar_clean_${targetFile.name}")
                if (cleanBackup.isFile) {
                    runCatching { cleanBackup.copyTo(targetFile, overwrite = true) }
                }
                val tashkeelState = _tashkeelRenderState.value
                val ok = ArabicTypographyHarmonizer.harmonizeFileInPlace(
                    context = appContext,
                    pngFile = targetFile,
                    options = ArabicTypographyOptions(
                        arabicText = cleanText,
                        preset = preset,
                        offsetNormX = offsetNormX,
                        offsetNormY = offsetNormY,
                        tashkeelMode = tashkeelState.mode,
                        tashkeelPaletteChoice = tashkeelState.paletteChoice,
                        verifiedTashkeelTtfFile = tashkeelState.verifiedTtfFile,
                    ),
                    modelLabel = _ui.value.installedImagePackName ?: ImageModelCatalog.defaultOfficialPack().displayName,
                )
                if (ok) {
                    MediaCache.invalidateMediaRef(appContext, mediaRef)
                    updateAssistantMessage(messageId) { m ->
                        m.copy(
                            harmonizedArabicText = cleanText,
                            harmonizedArabicPresetWire = preset.wire,
                            harmonizedImageRevision = m.harmonizedImageRevision + 1,
                        )
                    }
                    val curSnap = _ui.value
                    val updatedMsg = curSnap.messages.firstOrNull { it.id == messageId }
                    if (updatedMsg != null && !curSnap.isIncognito && curSnap.activeConversationId.isNotBlank()) {
                        persistIncrementalTurn(
                            convId = curSnap.activeConversationId,
                            title = curSnap.activeConversationTitle,
                            touchedMessages = listOf(updatedMsg),
                            allLoadedMessages = curSnap.messages,
                        )
                    }
                }
            }
        }
    }

    internal fun clearSafWorkspace() {
        with(vm) {
            userMutatedSafWorkspace.set(true)
            val prevTreeUri = _ui.value.safWorkspace.treeUriString
            safWorkspaceStore.clearWorkspace()
            _ui.update {
                it.copy(
                    safWorkspace = SafWorkspaceInfo(),
                    canUndoWorkspaceEdit = false,
                    lastWorkspaceUndoSummary = "",
                )
            }
            if (prevTreeUri.isNotBlank()) {
                viewModelScope.launch(Dispatchers.IO) {
                    agentWorkspaceUndoStore.clearForWorkspace(prevTreeUri)
                }
            }
        }
    }

    /**
     * Applies an indentation-tolerant [com.harmony.qwen4.data.FuzzyEditPatch] to a file inside the
     * user's configured SAF workspace, recording an atomic pre-edit snapshot in app-private
     * `<filesDir>/agent-undo` strictly before writing (`[B1]`, `+0` permissions).
     */
    internal fun applyFuzzyPatchToSafWorkspaceFile(
        relativePath: String,
        search: String,
        replace: String,
        replaceAll: Boolean = false,
        onDone: (com.harmony.qwen4.data.EditPatchResult) -> Unit,
    ) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                awaitDeferredStartupHydration()
                val ws = _ui.value.safWorkspace
                val patch = if (!ws.isConfigured) {
                    com.harmony.qwen4.data.EditPatchResult(
                        applied = false,
                        updatedText = "",
                        error = "Configure a Workspace Folder in API Hub first.",
                    )
                } else {
                    com.harmony.qwen4.data.SafWorkspaceFileOps.applyFuzzyPatchToSafFile(
                        context = appContext,
                        workspace = ws,
                        relativePath = relativePath,
                        search = search,
                        replace = replace,
                        undoStore = agentWorkspaceUndoStore,
                        replaceAll = replaceAll,
                    )
                }
                if (patch.applied && ws.isConfigured) {
                    val hasUndo = agentWorkspaceUndoStore.hasUndoForWorkspace(ws.treeUriString)
                    val summary = agentWorkspaceUndoStore.peekLatestSummary(ws.treeUriString)
                    _ui.update {
                        it.copy(
                            canUndoWorkspaceEdit = hasUndo,
                            lastWorkspaceUndoSummary = summary,
                        )
                    }
                }
                withContext(Dispatchers.Main) {
                    onDone(patch)
                }
            }
        }
    }

    /**
     * Rolls back the most recent agent/studio file edit batch inside the user's SAF workspace
     * from app-private `<filesDir>/agent-undo` snapshots (`[B1]`, `+0` permissions).
     */
    internal fun undoLastSafWorkspaceEdit(onDone: (Boolean, String) -> Unit) {
        with(vm) {
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            viewModelScope.launch(Dispatchers.IO) {
                awaitDeferredStartupHydration()
                val ws = _ui.value.safWorkspace
                if (!ws.isConfigured) {
                    withContext(Dispatchers.Main) {
                        onDone(
                            false,
                            if (isAr) "لم يتم ربط مجلد مساحة عمل." else "No workspace folder connected.",
                        )
                    }
                    return@launch
                }
                val res = com.harmony.qwen4.data.SafWorkspaceFileOps.undoLastBatchInSafWorkspace(
                    context = appContext,
                    workspace = ws,
                    undoStore = agentWorkspaceUndoStore,
                )
                val hasUndo = agentWorkspaceUndoStore.hasUndoForWorkspace(ws.treeUriString)
                val summary = agentWorkspaceUndoStore.peekLatestSummary(ws.treeUriString)
                _ui.update {
                    it.copy(
                        canUndoWorkspaceEdit = hasUndo,
                        lastWorkspaceUndoSummary = summary,
                    )
                }
                val msg = if (res.success) {
                    val label = res.restoredPaths.firstOrNull().orEmpty()
                    if (isAr) "تم التراجع عن آخر تعديل: $label" else "Undid last workspace edit: $label"
                } else {
                    res.errors.firstOrNull() ?: if (isAr) "لا يوجد تعديل للتراجع عنه." else "Nothing to undo."
                }
                withContext(Dispatchers.Main) {
                    onDone(res.success, msg)
                }
            }
        }
    }

    internal fun runSlideToPptxFromUri(uri: Uri) {
        with(vm) {
            val sessionEpoch = chatSessionEpoch.get()
            val strings = stringsForLanguage(resolveIsArabic(_ui.value.appLanguage))
            creativeStudioJob?.cancel()
            _ui.update {
                it.copy(
                    creativeStudio = it.creativeStudio.copy(
                        isBusy = true,
                        statusText = strings.studioSlideStatusReconstructing,
                        errorText = "",
                    ),
                )
            }
            creativeStudioJob = viewModelScope.launch(Dispatchers.IO) {
                val bmp = decodeStudioBitmapFromUri(uri, maxSidePx = 1600)
                if (bmp == null) {
                    if (chatSessionEpoch.get() == sessionEpoch) {
                        _ui.update {
                            it.copy(
                                creativeStudio = it.creativeStudio.copy(
                                    isBusy = false,
                                    statusText = "",
                                    errorText = strings.studioSlideDecodeError,
                                ),
                            )
                        }
                    }
                    return@launch
                }
                try {
                    if (chatSessionEpoch.get() != sessionEpoch) return@launch
                    val outDir = File(appContext.cacheDir, "exports/studio").apply { mkdirs() }
                    val outFile = File(outDir, "harmony_slide_${System.currentTimeMillis()}.pptx")
                    val st = _ui.value
                    val visionSceneProvider: (suspend (String) -> String?)? =
                        if (st.endpointMode == EndpointMode.LOCAL_NPU && st.telemetry.running) {
                            { extractionPrompt ->
                                val baos = ByteArrayOutputStream()
                                val encoded = if (bmp.compress(Bitmap.CompressFormat.PNG, 95, baos)) {
                                    "data:image/png;base64," + android.util.Base64.encodeToString(
                                        baos.toByteArray(),
                                        android.util.Base64.NO_WRAP,
                                    )
                                } else {
                                    null
                                }
                                if (encoded == null) {
                                    null
                                } else {
                                    val sb = StringBuilder()
                                    val ep = EndpointConfig(
                                        mode = EndpointMode.LOCAL_NPU,
                                        localPort = st.port,
                                        apiKey = effectiveLocalServiceApiKey(st),
                                    )
                                    try {
                                        withTimeoutOrNull(45_000L) {
                                            api.streamChatCompletion(
                                                endpoint = ep,
                                                model = st.telemetry.modelProfile.ifBlank { ApiHubConfig.DEFAULT_MODEL_ID },
                                                messages = listOf(
                                                    WireChatMessage(
                                                        role = "user",
                                                        content = extractionPrompt,
                                                        attachments = listOf(
                                                            MediaAttachment(
                                                                kind = MediaAttachment.Kind.IMAGE,
                                                                label = "Slide",
                                                                dataUris = listOf(encoded),
                                                            ),
                                                        ),
                                                    ),
                                                ),
                                                reasoningEffort = ThinkingMode.FAST.wireEffort,
                                                maxTokens = 2048,
                                                temperature = 0.0,
                                                thinkingBudget = 0,
                                            ).collect { ev ->
                                                if (ev is ChatStreamEvent.ContentDelta) sb.append(ev.text)
                                            }
                                        }
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (_: Throwable) {
                                        // Degrade cleanly to fallback scene below
                                    }
                                    sb.toString().takeIf { it.isNotBlank() }
                                }
                            }
                        } else {
                            null
                        }
                    val result = SlideToPptxEngine.convertSlideBitmapToPptx(
                        context = appContext,
                        sourceBitmap = bmp,
                        outputFile = outFile,
                        sceneJsonProvider = visionSceneProvider,
                    )
                    if (chatSessionEpoch.get() != sessionEpoch) {
                        runCatching { if (outFile.exists()) outFile.delete() }
                        return@launch
                    }
                    val report = result.validationReport
                    val summary = if (result.ok && report != null) {
                        strings.studioSlideReadySummary(
                            textBoxes = report.totalTextBoxes,
                            nativeShapes = report.totalNativeShapes,
                            croppedAssets = result.croppedAssetCount,
                        )
                    } else {
                        ""
                    }
                    _ui.update {
                        it.copy(
                            creativeStudio = it.creativeStudio.copy(
                                isBusy = false,
                                statusText = "",
                                errorText = if (result.ok) "" else result.error.ifBlank { strings.studioSlideCompileFailed },
                                pptxOutputFilePath = if (result.ok) outFile.absolutePath else "",
                                pptxSummaryText = summary,
                            ),
                        )
                    }
                } finally {
                    runCatching { bmp.recycle() }
                }
            }
        }
    }

    internal fun runPictureToCodeFromUri(uri: Uri, brief: String = "") {
        with(vm) {
            val sessionEpoch = chatSessionEpoch.get()
            val st = _ui.value
            val isAr = resolveIsArabic(st.appLanguage)
            val qwenLive = st.endpointMode == EndpointMode.LOCAL_NPU &&
                st.telemetry.running &&
                !isApiHubPreviewDemo(st.endpointMode, st.telemetry)
            if (!qwenLive) {
                _ui.update {
                    it.copy(
                        creativeStudio = it.creativeStudio.copy(
                            isBusy = false,
                            statusText = "",
                            webProjectBundle = null,
                            webZipOutputFilePath = "",
                            visualFirstPromptUsed = "",
                            errorText = if (isAr) {
                                "يتطلب تحويل الصورة إلى كود تثبيت حزمة الذكاء الأساسي (Core AI) وتشغيل محرك Qwen4 المحلي أولاً."
                            } else {
                                "Picture-to-Code requires Harmony Core AI (Qwen4) to be installed and running locally. Please install/start Core AI and try again."
                            },
                        ),
                    )
                }
                return
            }

            creativeStudioJob?.cancel()
            _ui.update {
                it.copy(
                    creativeStudio = it.creativeStudio.copy(
                        isBusy = true,
                        statusText = if (isAr) {
                            "جاري تحليل الصورة عبر رؤية Qwen4 المحلية وكتابة الكود…"
                        } else {
                            "Analyzing screenshot with live local Qwen4 Vision & generating web code…"
                        },
                        errorText = "",
                    ),
                )
            }
            creativeStudioJob = viewModelScope.launch(Dispatchers.IO) {
                val bmp = decodeStudioBitmapFromUri(uri, maxSidePx = 1440)
                if (bmp == null) {
                    if (chatSessionEpoch.get() == sessionEpoch) {
                        _ui.update {
                            it.copy(
                                creativeStudio = it.creativeStudio.copy(
                                    isBusy = false,
                                    statusText = "",
                                    errorText = if (isAr) {
                                        "تعذّرت قراءة صورة الواجهة المختارة."
                                    } else {
                                        "Unable to decode selected UI screenshot."
                                    },
                                ),
                            )
                        }
                    }
                    return@launch
                }
                try {
                    if (chatSessionEpoch.get() != sessionEpoch) return@launch
                    val ocrText = if (WaraqaOcrService.isAvailable(appContext)) {
                        runCatching { WaraqaOcrService.recognizeBitmap(appContext, bmp, autoOrient = false).text }.getOrDefault("")
                    } else {
                        ""
                    }
                    executeLivePictureToCodeOnBitmap(
                        bmp = bmp,
                        path = PictureToCodePath.PICTURE_TO_CODE,
                        brief = brief.trim(),
                        viewport = PreviewViewportPreset.MOBILE,
                        waraqaOcrText = ocrText,
                        visualDirectionPrompt = "",
                        zipPrefix = "harmony_web_ui",
                        isAr = isAr,
                        waitForEngineResume = false,
                        sessionEpoch = sessionEpoch,
                    )
                } finally {
                    runCatching { bmp.recycle() }
                }
            }
        }
    }

    internal fun runVisualFirstPromptToCode(
        brief: String,
        viewport: PreviewViewportPreset = PreviewViewportPreset.MOBILE,
    ) {
        with(vm) {
            val cleanBrief = brief.trim()
            if (cleanBrief.isEmpty()) return
            val sessionEpoch = chatSessionEpoch.get()
            val st = _ui.value
            val isAr = resolveIsArabic(st.appLanguage)
            val qwenLive = st.endpointMode == EndpointMode.LOCAL_NPU &&
                st.telemetry.running &&
                !isApiHubPreviewDemo(st.endpointMode, st.telemetry)
            if (!qwenLive) {
                _ui.update {
                    it.copy(
                        creativeStudio = it.creativeStudio.copy(
                            isBusy = false,
                            statusText = "",
                            webProjectBundle = null,
                            webZipOutputFilePath = "",
                            visualFirstPromptUsed = "",
                            errorText = if (isAr) {
                                "يتطلب التحويل البصري أولاً تشغيل محرك Qwen4 المحلي وتثبيت حزمة استوديو الصور FLUX.2 من النماذج والتخزين."
                            } else {
                                "Visual-First Prompt-to-Code requires both the local Qwen4 engine running and the FLUX.2 Image Studio pack installed in Models & Storage."
                            },
                        ),
                    )
                }
                return
            }

            creativeStudioJob?.cancel()
            _ui.update {
                it.copy(
                    creativeStudio = it.creativeStudio.copy(
                        isBusy = true,
                        statusText = if (isAr) {
                            "جاري توليد النموذج البصري عبر استوديو الصور FLUX.2…"
                        } else {
                            "Generating live visual mockup with FLUX.2 Image Studio…"
                        },
                        errorText = "",
                    ),
                )
            }
            creativeStudioJob = viewModelScope.launch(Dispatchers.IO) {
                val installedPacks = ImageModelCatalog.findAllInstalledOfficialPacks(ImageModelCatalog.imageModelsDir(appContext))
                val thermalSnap = ImageOrchestrator.readThermalAndBatterySnapshot(appContext)
                val memAvailMb = MemoryGuard.readPhysicalMemInfo(appContext).memAvailMb
                val (installedPack, _) = ImageModelCatalog.resolveEffectivePackForRun(
                    installedPacks = installedPacks,
                    preferredPackId = prefs.selectedImagePackId,
                    thermalStatus = thermalSnap.thermalStatus,
                    memAvailMb = memAvailMb,
                )
                if (installedPack == null) {
                    _ui.update {
                        it.copy(
                            creativeStudio = it.creativeStudio.copy(
                                isBusy = false,
                                statusText = "",
                                webProjectBundle = null,
                                webZipOutputFilePath = "",
                                visualFirstPromptUsed = "",
                                errorText = if (isAr) {
                                    "حزمة استوديو الصور FLUX.2 غير مثبّتة. يرجى تثبيتها من النماذج والتخزين لتوليد النموذج البصري الحقيقي قبل كتابة الكود."
                                } else {
                                    "FLUX.2 Image Studio pack is not installed. Please download Image Generation in Models & Storage to generate a real visual mockup before Qwen4 codes the web app."
                                },
                            ),
                        )
                    }
                    return@launch
                }

                val aspectRatio = PictureToCodeEngine.aspectRatioForViewport(viewport)
                val (mockupW, mockupH) = ImageOrchestrator.dimensionsForAspectRatio(aspectRatio, baseRes = 672)
                val (_, visualDirectionPrompt) = PictureToCodeEngine.buildVisualFirstMockupRequest(cleanBrief, viewport)
                val directMockupPrompt = "Production web UI design mockup for: $cleanBrief. " +
                    "Clean full-bleed product interface without phone bezel or browser frame, crisp typography, structured layout grid, high contrast."

                val runId = leaseScheduler.nextRunId()
                val bb = PipelineBlackboard(
                    runId = runId,
                    userPrompt = cleanBrief,
                    isIncognito = st.isIncognito,
                    isArabicUi = isAr,
                    aspectRatio = aspectRatio,
                ).apply {
                    scenePrompt = directMockupPrompt
                    extras["preferredImagePackId"] = installedPack.packId
                    extras["activeModelId"] = installedPack.packId
                }
                val mockupStage = AgentStage.ImageT2iStage(
                    stageId = "studio_visual_first_mockup",
                    stepTitleEn = "Generating FLUX.2 UI mockup",
                    stepTitleAr = "توليد نموذج الواجهة عبر FLUX.2",
                    requiredMemMb = installedPack.requiredRamMb,
                    slotsProvider = {
                        listOf(
                            ImageRenderJob(
                                slotId = "visual_first_mockup",
                                prompt = directMockupPrompt,
                                aspectRatio = aspectRatio,
                                width = mockupW,
                                height = mockupH,
                                steps = installedPack.defaultSteps,
                                seed = System.currentTimeMillis(),
                            ),
                        )
                    },
                )
                val leaseRes = leaseScheduler.run(
                    stages = listOf(mockupStage),
                    blackboard = bb,
                    onStepsUpdated = { steps ->
                        val detail = steps.lastOrNull()?.detail.orEmpty()
                        if (detail.isNotBlank() && chatSessionEpoch.get() == sessionEpoch) {
                            _ui.update { cur ->
                                cur.copy(creativeStudio = cur.creativeStudio.copy(statusText = detail))
                            }
                        }
                    },
                )
                if (chatSessionEpoch.get() != sessionEpoch) return@launch
                val mockupRef = bb.generatedImageRefs.lastOrNull()
                val mockupFile = mockupRef?.let { MediaCache.resolveFullFile(appContext, it) }
                if (!leaseRes.success || mockupFile == null || !mockupFile.isFile) {
                    if (mockupFile != null && mockupFile.isFile) {
                        runCatching { mockupFile.delete() }
                    }
                    val errDetail = leaseRes.errorMessage.ifBlank { bb.abortedReason }
                    if (chatSessionEpoch.get() == sessionEpoch) {
                        _ui.update {
                            it.copy(
                                creativeStudio = it.creativeStudio.copy(
                                    isBusy = false,
                                    statusText = "",
                                    webProjectBundle = null,
                                    webZipOutputFilePath = "",
                                    visualFirstPromptUsed = "",
                                    errorText = if (isAr) {
                                        "فشل توليد النموذج البصري عبر FLUX.2${if (errDetail.isNotBlank()) ": $errDetail" else "."}"
                                    } else {
                                        "FLUX.2 mockup generation failed${if (errDetail.isNotBlank()) ": $errDetail" else "."}"
                                    },
                                ),
                            )
                        }
                    }
                    return@launch
                }

                val mockupBmp = runCatching { BitmapFactory.decodeFile(mockupFile.absolutePath) }.getOrNull()
                if (mockupBmp == null || mockupBmp.width < PictureToCodeEngine.MIN_REAL_CANVAS_SIDE_PX || mockupBmp.height < PictureToCodeEngine.MIN_REAL_CANVAS_SIDE_PX) {
                    if (mockupBmp != null && !mockupBmp.isRecycled) {
                        runCatching { mockupBmp.recycle() }
                    }
                    runCatching { mockupFile.delete() }
                    if (chatSessionEpoch.get() == sessionEpoch) {
                        _ui.update {
                            it.copy(
                                creativeStudio = it.creativeStudio.copy(
                                    isBusy = false,
                                    statusText = "",
                                    webProjectBundle = null,
                                    webZipOutputFilePath = "",
                                    errorText = if (isAr) {
                                        "تعذّرت قراءة صورة النموذج البصري المُولَّد من FLUX.2."
                                    } else {
                                        "Unable to decode generated FLUX.2 visual mockup."
                                    },
                                ),
                            )
                        }
                    }
                    return@launch
                }

                try {
                    if (chatSessionEpoch.get() != sessionEpoch) return@launch
                    _ui.update {
                        it.copy(
                            creativeStudio = it.creativeStudio.copy(
                                statusText = if (isAr) {
                                    "جاري كتابة كود التطبيق المطابق للنموذج البصري عبر رؤية Qwen4…"
                                } else {
                                    "Coding matching HTML/CSS/JS app from FLUX.2 mockup with live Qwen4 Vision…"
                                },
                            ),
                        )
                    }
                    executeLivePictureToCodeOnBitmap(
                        bmp = mockupBmp,
                        path = PictureToCodePath.VISUAL_FIRST_TEXT_TO_CODE,
                        brief = cleanBrief,
                        viewport = viewport,
                        waraqaOcrText = "",
                        visualDirectionPrompt = visualDirectionPrompt,
                        zipPrefix = "harmony_visual_web",
                        isAr = isAr,
                        waitForEngineResume = true,
                        sessionEpoch = sessionEpoch,
                    )
                } finally {
                    runCatching { mockupBmp.recycle() }
                    // Clean up temporary FLUX.2 mockup PNG & thumbnail after code generation finishes (#208)
                    runCatching { if (mockupFile.isFile) mockupFile.delete() }
                    mockupRef?.let { ref ->
                        MediaCache.resolveThumbFile(appContext, ref)?.let { tf ->
                            runCatching { if (tf.isFile) tf.delete() }
                        }
                    }
                }
            }
        }
    }

    internal suspend fun executeLivePictureToCodeOnBitmap(
        bmp: Bitmap,
        path: PictureToCodePath,
        brief: String,
        viewport: PreviewViewportPreset,
        waraqaOcrText: String,
        visualDirectionPrompt: String,
        zipPrefix: String,
        isAr: Boolean,
        waitForEngineResume: Boolean,
        sessionEpoch: Long,
    ) {
        with(vm) {
            if (chatSessionEpoch.get() != sessionEpoch) return
            val st = _ui.value
            val effKey = effectiveLocalServiceApiKey(st)
            if (waitForEngineResume) {
                val resumed = withTimeoutOrNull(8_000L) {
                    var ok = false
                    repeat(20) {
                        if (api.fetchHealth(st.port, effKey)?.running == true) {
                            ok = true
                            return@repeat
                        }
                        delay(250L)
                    }
                    ok
                } ?: false
                if (!resumed) {
                    if (chatSessionEpoch.get() == sessionEpoch) {
                        _ui.update {
                            it.copy(
                                creativeStudio = it.creativeStudio.copy(
                                    isBusy = false,
                                    statusText = "",
                                    webProjectBundle = null,
                                    webZipOutputFilePath = "",
                                    errorText = if (isAr) {
                                        "لم يستعد محرك Qwen4 المحلي عمله بعد توليد الصورة. يرجى تشغيل المحرك ثم المحاولة مجدداً."
                                    } else {
                                        "Local Qwen4 engine did not resume after mockup generation. Please start Qwen4 and try again."
                                    },
                                ),
                            )
                        }
                    }
                    return
                }
            }
            if (chatSessionEpoch.get() != sessionEpoch) return

            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)

            val baos = ByteArrayOutputStream()
            val encodedPng = if (bmp.compress(Bitmap.CompressFormat.PNG, 92, baos)) {
                "data:image/png;base64," + android.util.Base64.encodeToString(
                    baos.toByteArray(),
                    android.util.Base64.NO_WRAP,
                )
            } else {
                null
            }
            if (encodedPng == null) {
                if (chatSessionEpoch.get() == sessionEpoch) {
                    _ui.update {
                        it.copy(
                            creativeStudio = it.creativeStudio.copy(
                                isBusy = false,
                                statusText = "",
                                errorText = if (isAr) "تعذّر ترميز الصورة للتحليل البصري." else "Failed to encode image for Qwen4 Vision.",
                            ),
                        )
                    }
                }
                return
            }

            val isRtl = isAr ||
                NativePptxCompiler.containsArabicScript(brief) ||
                NativePptxCompiler.containsArabicScript(waraqaOcrText)
            val prompt = PictureToCodeEngine.buildPreImplementationAnalysisPrompt(
                userBrief = brief,
                waraqaOcrText = waraqaOcrText,
                imageWidth = w,
                imageHeight = h,
                viewport = viewport,
                isRtlArabic = isRtl,
            )
            val ep = EndpointConfig(
                mode = EndpointMode.LOCAL_NPU,
                localPort = st.port,
                apiKey = effKey,
            )
            val modelId = st.telemetry.modelProfile.ifBlank { ApiHubConfig.DEFAULT_MODEL_ID }
            val sb = StringBuilder()
            var streamError: String? = null
            val completed = try {
                withTimeoutOrNull(90_000L) {
                    api.streamChatCompletion(
                        endpoint = ep,
                        model = modelId,
                        messages = listOf(
                            WireChatMessage(
                                role = "user",
                                content = prompt,
                                attachments = listOf(
                                    MediaAttachment(
                                        kind = MediaAttachment.Kind.IMAGE,
                                        label = "UI Design",
                                        dataUris = listOf(encodedPng),
                                    ),
                                ),
                            ),
                        ),
                        reasoningEffort = ThinkingMode.FAST.wireEffort,
                        maxTokens = 4096,
                        temperature = 0.2,
                        thinkingBudget = 0,
                    ).collect { ev ->
                        when (ev) {
                            is ChatStreamEvent.ContentDelta -> sb.append(ev.text)
                            is ChatStreamEvent.Error -> streamError = ev.message
                            else -> Unit
                        }
                    }
                    true
                } ?: false
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                false
            }

            if (!completed || streamError != null) {
                val detail = streamError?.takeIf { it.isNotBlank() }
                    ?: if (isAr) "انتهت مهلة الاستجابة من محرك Qwen4 المحلي." else "Local Qwen4 Vision request timed out."
                if (chatSessionEpoch.get() == sessionEpoch) {
                    _ui.update {
                        it.copy(
                            creativeStudio = it.creativeStudio.copy(
                                isBusy = false,
                                statusText = "",
                                webProjectBundle = null,
                                webZipOutputFilePath = "",
                                errorText = if (isAr) "تعذّر توليد الكود عبر Qwen4: $detail" else "Live Qwen4 Vision code generation failed: $detail",
                            ),
                        )
                    }
                }
                return
            }
            if (chatSessionEpoch.get() != sessionEpoch) return

            val parsedPayload = PictureToCodeEngine.parseLiveModelWebOutput(
                rawModelOutput = sb.toString(),
                canvasWidth = w,
                canvasHeight = h,
                fallbackTitle = brief.lineSequence().firstOrNull()?.take(72).orEmpty(),
                preferRtlArabic = isRtl,
            )
            if (parsedPayload == null) {
                if (chatSessionEpoch.get() == sessionEpoch) {
                    _ui.update {
                        it.copy(
                            creativeStudio = it.creativeStudio.copy(
                                isBusy = false,
                                statusText = "",
                                webProjectBundle = null,
                                webZipOutputFilePath = "",
                                errorText = if (isAr) {
                                    "لم يُرجع محرك Qwen4 المحلي كود HTML صالحاً لهذه الصورة. حاول توضيح الوصف أو اختيار صورة أوضح."
                                } else {
                                    "Local Qwen4 Vision did not return valid HTML/CSS/JS code for this image. Please refine your brief or try a clearer image."
                                },
                            ),
                        )
                    }
                }
                return
            }

            val analysis = PreImplementationAnalysis(
                layoutRegions = emptyList(),
                headingCopy = parsedPayload.title,
                bodyCopy = brief,
                ctaLabel = "",
                isRtlArabic = parsedPayload.isRtlArabic,
                assetRegions = parsedPayload.assetRegions,
            )
            val build = PictureToCodeEngine.compileWebProject(
                path = path,
                analysis = analysis,
                sourcePixels = pixels,
                canvasWidth = w,
                canvasHeight = h,
                generatedCode = parsedPayload,
                visualDirectionPrompt = visualDirectionPrompt,
            )
            if (!build.ok || build.bundle == null) {
                if (chatSessionEpoch.get() == sessionEpoch) {
                    _ui.update {
                        it.copy(
                            creativeStudio = it.creativeStudio.copy(
                                isBusy = false,
                                statusText = "",
                                webProjectBundle = null,
                                webZipOutputFilePath = "",
                                errorText = build.error.ifBlank {
                                    if (isAr) "فشل تجميع مشروع الويب." else "Web project compilation failed."
                                },
                            ),
                        )
                    }
                }
                return
            }

            // Run structural visual validation loop; invoke live Qwen4 repair only if defects exist.
            val validated = PictureToCodeEngine.runVisualValidationLoop(
                initialBundle = build.bundle,
                maxCycles = 2,
                viewport = viewport,
                inspectBundle = { cycle, bundle, vp ->
                    PictureToCodeEngine.inspectBundleStructure(cycle, bundle, vp)
                },
                applyFix = { bundle, fb ->
                    val fixSb = StringBuilder()
                    try {
                        withTimeoutOrNull(45_000L) {
                            api.streamChatCompletion(
                                endpoint = ep,
                                model = modelId,
                                messages = listOf(
                                    WireChatMessage(
                                        role = "user",
                                        content = PictureToCodeEngine.buildVisualFixPrompt(bundle, fb),
                                    ),
                                ),
                                reasoningEffort = ThinkingMode.FAST.wireEffort,
                                maxTokens = 4096,
                                temperature = 0.1,
                                thinkingBudget = 0,
                            ).collect { ev ->
                                if (ev is ChatStreamEvent.ContentDelta) fixSb.append(ev.text)
                            }
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        Unit
                    }
                    val fixed = PictureToCodeEngine.parseLiveModelWebOutput(
                        rawModelOutput = fixSb.toString(),
                        canvasWidth = w,
                        canvasHeight = h,
                        fallbackTitle = bundle.title,
                        preferRtlArabic = bundle.isRtlArabic,
                    )
                    if (fixed != null) {
                        bundle.copy(
                            title = fixed.title,
                            isRtlArabic = fixed.isRtlArabic,
                            indexHtml = fixed.indexHtml,
                            stylesCss = fixed.stylesCss.ifBlank { bundle.stylesCss },
                            appJs = fixed.appJs.ifBlank { bundle.appJs },
                        )
                    } else {
                        bundle
                    }
                },
            )
            val finalBundle = validated.finalBundle
            if (chatSessionEpoch.get() != sessionEpoch) return
            val finalZipBytes = WebProjectZipExporter.exportToZipBytes(finalBundle)
            val outDir = File(appContext.cacheDir, "exports/studio").apply { mkdirs() }
            val zipFile = File(outDir, "${zipPrefix}_${System.currentTimeMillis()}.zip")
            if (chatSessionEpoch.get() != sessionEpoch) return
            zipFile.writeBytes(finalZipBytes)
            if (chatSessionEpoch.get() != sessionEpoch) {
                runCatching { if (zipFile.exists()) zipFile.delete() }
                return
            }

            _ui.update {
                it.copy(
                    creativeStudio = it.creativeStudio.copy(
                        isBusy = false,
                        statusText = "",
                        errorText = "",
                        webProjectBundle = finalBundle,
                        webZipOutputFilePath = zipFile.absolutePath,
                        visualFirstPromptUsed = visualDirectionPrompt,
                    ),
                )
            }
        }
    }

    internal fun saveStudioFileToSafWorkspace(
        file: File,
        mimeType: String,
        onDone: (Boolean, String) -> Unit,
    ) {
        with(vm) {
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            if (!file.isFile) {
                onDone(false, if (isAr) "ملف التصدير غير موجود." else "Export file not found.")
                return
            }
            viewModelScope.launch(Dispatchers.IO) {
                awaitDeferredStartupHydration()
                val ws = _ui.value.safWorkspace
                if (!ws.isConfigured) {
                    withContext(Dispatchers.Main) {
                        onDone(
                            false,
                            if (isAr) {
                                "قم بتهيئة مجلد مساحة العمل في مركز API أولاً."
                            } else {
                                "Configure a Workspace Folder in API Hub first."
                            },
                        )
                    }
                    return@launch
                }
                val safeName = file.name.replace(Regex("[^A-Za-z0-9._-]+"), "_").ifBlank { "harmony_export.bin" }
                val result = runCatching {
                    require(SafPathSecurity.resolveSafeChildDocumentId(ws, safeName) != null) {
                        "Rejected unsafe filename"
                    }
                    val treeUri = Uri.parse(ws.treeUriString)
                    val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, ws.rootTreeDocId)
                    require(SafPathSecurity.isUriContainedInWorkspace(ws, parentDocUri.toString())) {
                        "Workspace URI failed containment verification"
                    }
                    val createdUri = DocumentsContract.createDocument(
                        appContext.contentResolver,
                        parentDocUri,
                        mimeType,
                        safeName,
                    ) ?: error("Unable to create file in workspace")
                    require(SafPathSecurity.isUriContainedInWorkspace(ws, createdUri.toString())) {
                        "Created document URI escaped workspace"
                    }
                    appContext.contentResolver.openOutputStream(createdUri)?.use { out ->
                        file.inputStream().use { inp -> inp.copyTo(out) }
                    } ?: error("Unable to open workspace output stream")
                    val rawDocId = DocumentsContract.getDocumentId(createdUri)
                    val actualRel = if (rawDocId != null && rawDocId.startsWith(ws.rootTreeDocId)) {
                        rawDocId.removePrefix(ws.rootTreeDocId).trimStart('/').ifBlank { safeName }
                    } else {
                        safeName
                    }
                    agentWorkspaceUndoStore.recordMutation(
                        workspace = ws,
                        kind = com.harmony.qwen4.data.UndoMutationKind.CREATE,
                        relativePath = actualRel,
                        mimeType = mimeType,
                        summary = "Saved $actualRel",
                    )
                    val hasUndo = agentWorkspaceUndoStore.hasUndoForWorkspace(ws.treeUriString)
                    val undoSummary = agentWorkspaceUndoStore.peekLatestSummary(ws.treeUriString)
                    _ui.update {
                        it.copy(
                            canUndoWorkspaceEdit = hasUndo,
                            lastWorkspaceUndoSummary = undoSummary,
                        )
                    }
                    actualRel
                }
                withContext(Dispatchers.Main) {
                    result.fold(
                        onSuccess = { name ->
                            onDone(
                                true,
                                if (isAr) "تم حفظ $name في ${ws.displayName}" else "Saved $name to ${ws.displayName}",
                            )
                        },
                        onFailure = { err ->
                            onDone(
                                false,
                                err.message ?: if (isAr) "فشل الحفظ إلى مساحة العمل" else "Save to workspace failed",
                            )
                        },
                    )
                }
            }
        }
    }

    internal fun decodeStudioBitmapFromUri(uri: Uri, maxSidePx: Int): Bitmap? = with(vm) {
        runCatching {
        val orientation = MediaEncoder.readExifOrientationFromUri(appContext, uri)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        appContext.contentResolver.openInputStream(uri)?.use { inp ->
        BitmapFactory.decodeStream(inp, null, bounds)
        }
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return@runCatching null
        var sample = 1
        while ((rawW / sample) > maxSidePx || (rawH / sample) > maxSidePx) {
        sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = appContext.contentResolver.openInputStream(uri)?.use { inp ->
        BitmapFactory.decodeStream(inp, null, opts)
        } ?: return@runCatching null
        val oriented = MediaEncoder.applyExifOrientation(decoded, orientation)
        if (oriented !== decoded && !decoded.isRecycled) {
        runCatching { decoded.recycle() }
        }
        oriented
        }.getOrNull()
    }
}

internal data class ImagePromptDraftingPolicy(
    val includePromptDrafting: Boolean,
    val enableMingPromptEnhance: Boolean,
)

/**
 * Gates legacy `Ming-Image` Figma-JSON prompt expansion strictly to legacy `ming_image*` packs and
 * skips LLM `prompt_architect` drafting for standard `FLUX.2-klein-4B` prompts unless legacy Ming,
 * 2D rigging, or explicit Arabic sign typography is requested (eliminates the ~34 s Figma-JSON stall).
 */
internal fun resolveImagePromptDraftingPolicy(
    packId: String,
    isLocalNpuRunning: Boolean,
    isPhotoEdit: Boolean,
    isMingRiggingRun: Boolean,
    expectedArabicText: String,
    mingPromptEnhanceSetting: Boolean,
): ImagePromptDraftingPolicy {
    val isLegacyMingPack = packId.startsWith("ming_image", ignoreCase = true)
    val enableMingEnhance = isLegacyMingPack && mingPromptEnhanceSetting && !isPhotoEdit
    val includeDrafting = isLocalNpuRunning &&
        (isLegacyMingPack || isMingRiggingRun || expectedArabicText.isNotBlank())
    return ImagePromptDraftingPolicy(
        includePromptDrafting = includeDrafting,
        enableMingPromptEnhance = enableMingEnhance,
    )
}

internal fun shouldWriteProgressToMessageImageGenState(
    pending: PendingEphemeralBatch,
    jobId: String,
): Boolean {
    if (pending.isUpscaleOnly || jobId.startsWith("upscale4x_")) return false
    return pending.messageId.isNotBlank()
}

internal fun clearImageGenStateForJob(
    message: ChatMessage,
    jobId: String,
): ChatMessage = if (message.imageGenState?.jobId == jobId) {
    message.copy(imageGenState = null)
} else {
    message
}

internal fun resolveImageProgressPhase(
    phaseWire: String,
    isUpscaleJob: Boolean,
): ImageGenPhase {
    if (isUpscaleJob) return ImageGenPhase.UPSCALING_4X
    return when (phaseWire) {
        ImageHandoffPhase.SUSPENDING_ENGINE.wire,
        ImageHandoffPhase.PHASE_SUSPENDED.wire,
        ImageHandoffPhase.CHECKING_MEMORY.wire,
        -> ImageGenPhase.PREPARING_ENGINE
        ImageHandoffPhase.RUNNING_IMAGE.wire -> ImageGenPhase.CREATING_IMAGE
        ImageHandoffPhase.RESUMING_ENGINE.wire -> ImageGenPhase.REVIEWING_DETAILS
        else -> ImageGenPhase.CREATING_IMAGE
    }
}
