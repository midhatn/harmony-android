// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelFontFormat
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.arabic.TashkeelKitabPreDiacritizer
import com.harmony.qwen4.arabic.TashkeelPaletteChoice
import com.harmony.qwen4.arabic.TashkeelRenderState
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.DocumentKind
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.ocr.WaraqaOcrPackChoice
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Waraqa Turath H=96 OCR preview, searchable PDF export, and Auto-Tashkeel font/palette controller.
 */
internal class HarmonyOcrTashkeelController(private val vm: HarmonyViewModel) {

    internal fun setSelectedWaraqaOcrPack(choice: WaraqaOcrPackChoice) {
        with(vm) {
            prefs.selectedWaraqaOcrPackWire = choice.wire
            WaraqaOcrService.setSelectedOcrPack(choice)
            _ui.update { it.copy(selectedWaraqaOcrPack = choice) }
        }
    }

    internal fun setOcrUthmaniNormalizeEnabled(enabled: Boolean) {
        with(vm) {
            prefs.ocrUthmaniNormalizeEnabled = enabled
            WaraqaOcrService.setUthmaniNormalize(enabled)
            _ui.update { it.copy(ocrUthmaniNormalizeEnabled = enabled) }
        }
    }

    internal fun setAutoTashkeelMode(mode: AutoTashkeelMode) {
        with(vm) {
            prefs.autoTashkeelModeWire = mode.wire
            _ui.update { it.copy(autoTashkeelMode = mode) }
            _tashkeelRenderState.update { it.copy(mode = mode) }
            TashkeelKitabPreDiacritizer.configureRuntime(mode, _tashkeelRenderState.value.verifiedTtfFile)
            if (mode.isEnabled) {
                refreshTashkeelFontAvailability()
            }
        }
    }

    internal fun cycleAutoTashkeelMode(): AutoTashkeelMode {
        return with(vm) {
            val next = _ui.value.autoTashkeelMode.nextMode()
            setAutoTashkeelMode(next)
            return next
        }
    }

    internal fun setAutoTashkeelPalette(choice: TashkeelPaletteChoice) {
        with(vm) {
            prefs.autoTashkeelPaletteWire = choice.wire
            val effectivePalette = TashkeelKitabEngine.resolveCpalPaletteForDarkTheme(
                isDarkTheme = effectiveDarkThemeForTashkeel,
                choice = choice,
            )
            _ui.update { it.copy(autoTashkeelPalette = choice) }
            _tashkeelRenderState.update {
                it.copy(paletteChoice = choice, effectivePalette = effectivePalette)
            }
            if (_ui.value.autoTashkeelMode.isEnabled) {
                refreshTashkeelFontAvailability()
            }
        }
    }

    internal fun setEffectiveDarkThemeForTashkeel(isDark: Boolean) {
        with(vm) {
            val changed = effectiveDarkThemeForTashkeel != isDark
            effectiveDarkThemeForTashkeel = isDark
            val effectivePalette = TashkeelKitabEngine.resolveCpalPaletteForDarkTheme(
                isDarkTheme = isDark,
                choice = _ui.value.autoTashkeelPalette,
            )
            val paletteChanged = _tashkeelRenderState.value.effectivePalette != effectivePalette
            if (changed || paletteChanged) {
                _tashkeelRenderState.update { it.copy(effectivePalette = effectivePalette) }
                if (_ui.value.autoTashkeelMode.isEnabled) {
                    refreshTashkeelFontAvailability()
                }
            }
        }
    }

    internal fun refreshTashkeelFontAvailability() {
        with(vm) {
            val seq = tashkeelRefreshSeq.incrementAndGet()
            tashkeelRefreshJob?.cancel()
            tashkeelRefreshJob = viewModelScope.launch(Dispatchers.IO) {
                val (resolved, prewarmed) = resolveTashkeelRenderStateIo(
                    mode = _ui.value.autoTashkeelMode,
                    paletteChoice = _ui.value.autoTashkeelPalette,
                )
                if (tashkeelRefreshSeq.get() != seq) return@launch
                _tashkeelRenderState.value = resolved
                TashkeelKitabPreDiacritizer.configureRuntime(
                    mode = resolved.mode,
                    verifiedTtfFile = resolved.verifiedTtfFile,
                    prewarmed = prewarmed,
                )
                _ui.update {
                    it.copy(
                        tashkeelTtfInstalled = resolved.ttfInstalled,
                        tashkeelWoff2Installed = resolved.woff2Installed,
                    )
                }
            }
        }
    }

    internal fun importTashkeelFontFromUri(
        uri: Uri,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val isAr = resolveIsArabic(_ui.value.appLanguage)
                _ui.update { it.copy(tashkeelBusy = true, tashkeelStatusMessage = "") }
                val result = runCatching {
                    val fontsDir = TashkeelKitabEngine.fontsDir(appContext)
                    appContext.contentResolver.openInputStream(uri)?.use { stream ->
                        TashkeelKitabEngine.importVerifiedFont(
                            input = stream,
                            fontsDir = fontsDir,
                        )
                    } ?: com.harmony.qwen4.arabic.TashkeelFontVerificationResult(
                        valid = false,
                        format = TashkeelFontFormat.TTF,
                        errorReason = if (isAr) "تعذّر فتح الملف المحدد" else "Unable to open selected file",
                    )
                }.getOrElse { err ->
                    com.harmony.qwen4.arabic.TashkeelFontVerificationResult(
                        valid = false,
                        format = TashkeelFontFormat.TTF,
                        errorReason = err.message ?: if (isAr) "خطأ في الاستيراد" else "Import error",
                    )
                }
                if (result.valid) {
                    tashkeelComposeFontCache.clear()
                    TashkeelKitabEngine.clearDerivedPaletteCache(appContext.cacheDir)
                    TashkeelKitabPreDiacritizer.clearCaches()
                }
                val importSeq = tashkeelRefreshSeq.incrementAndGet()
                val (resolved, prewarmed) = resolveTashkeelRenderStateIo(
                    mode = _ui.value.autoTashkeelMode,
                    paletteChoice = _ui.value.autoTashkeelPalette,
                )
                if (tashkeelRefreshSeq.get() == importSeq) {
                    _tashkeelRenderState.value = resolved
                    TashkeelKitabPreDiacritizer.configureRuntime(
                        mode = resolved.mode,
                        verifiedTtfFile = resolved.verifiedTtfFile,
                        prewarmed = prewarmed,
                    )
                }
                val msg = if (result.valid) {
                    if (isAr) {
                        "تم التحقق وتثبيت ${result.format.filename} (SHA-256 ${result.actualSha256.take(12)}…)"
                    } else {
                        "Verified & installed ${result.format.filename} (SHA-256 ${result.actualSha256.take(12)}…)"
                    }
                } else {
                    result.errorReason.ifBlank {
                        if (isAr) "فشل التحقق من بصمة SHA-256 للخط" else "Font SHA-256 verification failed"
                    }
                }
                _ui.update {
                    it.copy(
                        tashkeelBusy = false,
                        tashkeelTtfInstalled = resolved.ttfInstalled,
                        tashkeelWoff2Installed = resolved.woff2Installed,
                        tashkeelStatusMessage = msg,
                    )
                }
                withContext(Dispatchers.Main) {
                    onResult(result.valid, msg)
                }
            }
        }
    }

    internal fun removeInstalledTashkeelFonts(onResult: (Int) -> Unit = {}) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val searchDirs = listOf(TashkeelKitabEngine.fontsDir(appContext), repo.modelsDir)
                var removed = 0
                for (dir in searchDirs) {
                    for (fmt in TashkeelFontFormat.entries) {
                        val f = File(dir, fmt.filename)
                        if (f.isFile && f.delete()) removed++
                    }
                }
                tashkeelComposeFontCache.clear()
                TashkeelKitabEngine.clearDerivedPaletteCache(appContext.cacheDir)
                TashkeelKitabEngine.clearVerificationCache()
                TashkeelKitabPreDiacritizer.clearCaches()
                val removeSeq = tashkeelRefreshSeq.incrementAndGet()
                val (resolved, prewarmed) = resolveTashkeelRenderStateIo(
                    mode = _ui.value.autoTashkeelMode,
                    paletteChoice = _ui.value.autoTashkeelPalette,
                )
                if (tashkeelRefreshSeq.get() == removeSeq) {
                    _tashkeelRenderState.value = resolved
                    TashkeelKitabPreDiacritizer.configureRuntime(
                        mode = resolved.mode,
                        verifiedTtfFile = resolved.verifiedTtfFile,
                        prewarmed = prewarmed,
                    )
                }
                _ui.update {
                    it.copy(
                        tashkeelTtfInstalled = resolved.ttfInstalled,
                        tashkeelWoff2Installed = resolved.woff2Installed,
                        tashkeelStatusMessage = "",
                    )
                }
                withContext(Dispatchers.Main) {
                    onResult(removed)
                }
            }
        }
    }

    internal fun resolveTashkeelRenderStateIo(
        mode: AutoTashkeelMode,
        paletteChoice: TashkeelPaletteChoice,
    ): Pair<TashkeelRenderState, TashkeelKitabPreDiacritizer.PrewarmedRuntime?> {
        return with(vm) {
            val fontsDir = TashkeelKitabEngine.fontsDir(appContext)
            val modelsDir = repo.modelsDir
            val verifiedTtf = TashkeelKitabEngine.resolveVerifiedFont(
                fontsDir = fontsDir,
                modelsDir = modelsDir,
                format = TashkeelFontFormat.TTF,
            )
            val verifiedWoff2 = TashkeelKitabEngine.resolveVerifiedFont(
                fontsDir = fontsDir,
                modelsDir = modelsDir,
                format = TashkeelFontFormat.WOFF2,
            )
            val surface = com.harmony.qwen4.arabic.TashkeelSurfaceTheme.fromDarkFlag(effectiveDarkThemeForTashkeel)
            val effectivePalette = TashkeelKitabEngine.resolveCpalPalette(
                surface = surface,
                choice = paletteChoice,
            )
            val effectiveHex = effectivePalette.hexColorFor(surface)
            // Lazy Compose Typeface + CPAL palette materialization & off-thread pre-diacritizer warm:
            // ZERO Typeface, SFNT parse, or disk copy while OFF!
            val composeFamily = if (mode.isEnabled && verifiedTtf != null) {
                val targetTtf = TashkeelKitabEngine.materializePaletteTtf(
                    sourceTtf = verifiedTtf,
                    targetPalette = effectivePalette,
                    cacheDir = appContext.cacheDir,
                    overrideHexColor = effectiveHex,
                )
                val cacheKey = "${targetTtf.absolutePath}:${targetTtf.lastModified()}:${effectivePalette.index}:$effectiveHex"
                tashkeelComposeFontCache[cacheKey] ?: TashkeelKitabEngine.loadComposeFontFamily(targetTtf)?.also { loaded ->
                    tashkeelComposeFontCache[cacheKey] = loaded
                }
            } else {
                null
            }
            val prewarmedTts = if (mode.isEnabled && verifiedTtf != null) {
                TashkeelKitabPreDiacritizer.warmRuntimeCachesIo(verifiedTtf)
            } else {
                null
            }
            val (webFormat, webFile) = when {
                verifiedWoff2 != null -> TashkeelFontFormat.WOFF2 to verifiedWoff2
                verifiedTtf != null -> TashkeelFontFormat.TTF to verifiedTtf
                else -> null to null
            }
            return TashkeelRenderState(
                mode = mode,
                paletteChoice = paletteChoice,
                effectivePalette = effectivePalette,
                composeFontFamily = composeFamily,
                ttfInstalled = verifiedTtf != null,
                woff2Installed = verifiedWoff2 != null,
                verifiedTtfFile = verifiedTtf,
                webViewFontFormat = webFormat,
                webViewFontFile = webFile,
            ) to prewarmedTts
        }
    }

    /**
     * Runs Day-One offline Arabic OCR (Waraqa v1 on ARM64 CPU) directly on pending attached
     * image(s) without loading or unloading Qwen4 — works immediately before any model download!
     */
    internal fun extractArabicTextFromPendingImages() {
        with(vm) {
            val attachments = _ui.value.pendingAttachments
            if (attachments.isEmpty() || _ui.value.waraqaOcrRunning) return
            val launchEpoch = chatSessionEpoch.get()
            val launchIncognito = _ui.value.isIncognito
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            val strings = stringsForLanguage(isAr)
            viewModelScope.launch {
                _ui.update {
                    it.copy(
                        waraqaOcrRunning = true,
                        waraqaOcrProgressLabel = strings.waraqaOcrRunningLabel,
                    )
                }
                try {
                    val refs = attachments.mapNotNull { att ->
                        att.dataUris.firstOrNull()?.let { ref -> att.label to ref }
                    }
                    val pageTexts = ArrayList<String>(refs.size)
                    var totalLines = 0
                    var totalElapsed = 0.0
                    var backendName = ""
                    var unavailableError: String? = null

                    for ((idx, pair) in refs.withIndex()) {
                        if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito) {
                            return@launch
                        }
                        val (label, ref) = pair
                        val bmp = MediaCache.loadFullBitmapAsync(appContext, ref, maxDim = 2048) ?: continue
                        val pageRes = try {
                            WaraqaOcrService.recognizeBitmap(appContext, bmp, autoOrient = true)
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                        if (!pageRes.available) {
                            unavailableError = pageRes.error.ifBlank { strings.waraqaOcrUnavailableToast }
                            break
                        }
                        totalElapsed += pageRes.elapsedMs
                        if (pageRes.backend.isNotBlank()) backendName = pageRes.backend
                        if (pageRes.text.isNotBlank()) {
                            totalLines += pageRes.lines.size.coerceAtLeast(1)
                            pageTexts += if (refs.size > 1) {
                                "${WaraqaOcrSessionManager.formatPageMarkdownHeading(idx + 1)}\n${pageRes.text}"
                            } else {
                                pageRes.text
                            }
                        }
                    }

                    if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito) {
                        return@launch
                    }

                    if (unavailableError != null) {
                        _ui.update {
                            it.copy(
                                engineStatusBanner = unavailableError,
                            )
                        }
                        return@launch
                    }

                    val combined = pageTexts.joinToString("\n\n").trim()
                    if (combined.isBlank()) {
                        _ui.update {
                            it.copy(
                                engineStatusBanner = strings.waraqaOcrEmptyToast,
                            )
                        }
                        return@launch
                    }

                    val badge = WaraqaOcrSessionManager.formatImageOcrBadge(
                        lineCount = totalLines.coerceAtLeast(1),
                        elapsedMs = totalElapsed,
                        isArabic = isAr,
                    )
                    _ui.update {
                        if (chatSessionEpoch.get() != launchEpoch || it.isIncognito != launchIncognito) {
                            it
                        } else {
                            it.copy(
                                waraqaOcrPreview = WaraqaOcrPreviewState(
                                    extractedText = combined,
                                    badgeLabel = badge,
                                    lineCount = totalLines.coerceAtLeast(1),
                                    elapsedMs = totalElapsed,
                                    backend = backendName,
                                    sourceLabel = refs.firstOrNull()?.first ?: if (isAr) "صورة" else "Photo",
                                    sourceImageRef = refs.firstOrNull()?.second.orEmpty(),
                                ),
                            )
                        }
                    }
                } finally {
                    // Release idle OCR_HMX NPU lease promptly at turn end so VOICE_NPU / :engine are never blocked.
                    runCatching { WaraqaOcrService.releaseHmxIfActive() }
                    _ui.update {
                        it.copy(
                            waraqaOcrRunning = false,
                            waraqaOcrProgressLabel = "",
                        )
                    }
                }
            }
        }
    }

    internal fun attachWaraqaOcrPreviewToChat() {
        with(vm) {
            val preview = _ui.value.waraqaOcrPreview ?: return
            val words = DocumentReader.countWords(preview.extractedText)
            val tokens = ContextMeter.estimateTokens(preview.extractedText)
            val doc = AttachedDocument(
                displayName = "${preview.sourceLabel} (Waraqa OCR).md",
                kind = DocumentKind.MARKDOWN,
                badgeText = preview.badgeLabel,
                extractedText = preview.extractedText,
                estimatedTokens = tokens,
                pageOrSectionCount = 1,
                wordCount = words,
                isLargeDocument = tokens > DocumentReader.SMALL_DOC_MAX_TOKENS,
            )
            _ui.update { cur ->
                cur.copy(
                    pendingDocuments = (cur.pendingDocuments + doc).takeLast(4),
                    waraqaOcrPreview = null,
                )
            }
        }
    }

    internal fun dismissWaraqaOcrPreview() {
        with(vm) {
            _ui.update { it.copy(waraqaOcrPreview = null) }
        }
    }

    /**
     * `waraqa#26` 1-tap Searchable Arabic PDF export: writes into FileProvider-backed
     * `<cacheDir>/exports/waraqa_searchable_<ts>.pdf` preserving stacked Tashkeel diacritics.
     */
    internal fun exportWaraqaOcrPreviewToSearchablePdf(
        onResult: (com.harmony.qwen4.ocr.WaraqaPdfExportResult) -> Unit,
    ) {
        with(vm) {
            val preview = _ui.value.waraqaOcrPreview ?: return
            val imageRef = preview.sourceImageRef
            if (imageRef.isBlank()) {
                val isAr = resolveIsArabic(_ui.value.appLanguage)
                onResult(
                    com.harmony.qwen4.ocr.WaraqaPdfExportResult(
                        ok = false,
                        rc = com.harmony.qwen4.ocr.WaraqaNativeBridge.RC_INVALID_ARGS,
                        error = if (isAr) {
                            "لم تعد صورة الصفحة الممسوحة ضوئياً مرفقة."
                        } else {
                            "Original scanned page image is no longer attached."
                        },
                    ),
                )
                return
            }
            val launchEpoch = chatSessionEpoch.get()
            val launchIncognito = _ui.value.isIncognito
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            _ui.update { cur ->
                cur.copy(waraqaOcrPreview = cur.waraqaOcrPreview?.copy(exportingPdf = true))
            }
            viewModelScope.launch {
                val res = try {
                    withContext(Dispatchers.IO) {
                        val bmp = MediaCache.loadFullBitmapAsync(appContext, imageRef, maxDim = 2048)
                            ?: return@withContext com.harmony.qwen4.ocr.WaraqaPdfExportResult(
                                ok = false,
                                rc = com.harmony.qwen4.ocr.WaraqaNativeBridge.RC_INVALID_ARGS,
                                error = if (isAr) {
                                    "تعذّرت إعادة تحميل الصورة الممسوحة لتصدير PDF."
                                } else {
                                    "Could not reload scanned image for PDF export."
                                },
                            )
                        try {
                            val exportDir = File(appContext.cacheDir, "exports").apply { mkdirs() }
                            val safeStem = preview.sourceLabel
                                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                                .take(40)
                                .ifBlank { "waraqa_ocr" }
                            val outPdf = File(exportDir, "${safeStem}_searchable_${System.currentTimeMillis()}.pdf")
                            WaraqaOcrService.exportBitmapToSearchablePdf(appContext, bmp, outPdf)
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                            runCatching { WaraqaOcrService.releaseHmxIfActive() }
                        }
                    }
                } finally {
                    _ui.update { cur ->
                        cur.copy(waraqaOcrPreview = cur.waraqaOcrPreview?.copy(exportingPdf = false))
                    }
                }
                if (chatSessionEpoch.get() == launchEpoch && _ui.value.isIncognito == launchIncognito) {
                    onResult(res)
                }
            }
        }
    }

    /**
     * Play 2026 mandatory offline in-app reporting for Waraqa/Nuqta OCR extracted text: stores only
     * a local SHA-256 fingerprint (zero disk write in Temporary/Incognito mode, zero network), and
     * immediately dismisses the OCR preview sheet when [redactLocally] is checked.
     */
    internal fun flagWaraqaOcrPreview(
        category: String,
        note: String,
        redactLocally: Boolean,
    ) {
        with(vm) {
            val preview = _ui.value.waraqaOcrPreview ?: return
            val extracted = preview.extractedText.trim()
            val modelLabel = preview.badgeLabel.ifBlank { "waraqa-turath-ocr" }
            val incognitoSnapshot = _ui.value.isIncognito
            if (redactLocally) {
                dismissWaraqaOcrPreview()
            }
            viewModelScope.launch(Dispatchers.IO) {
                val total = if (incognitoSnapshot) {
                    // Zero-disk Incognito invariant (#206): never persist OCR flag reports in Incognito!
                    _ui.value.flagCount
                } else {
                    FlagReportStore.saveOcrReport(
                        storeFile = flagStoreFile,
                        category = category,
                        note = note,
                        extractedOcrText = extracted,
                        modelProfile = modelLabel,
                        redactLocally = redactLocally,
                    )
                    FlagReportStore.listReports(flagStoreFile).size
                }
                _ui.update { cur -> cur.copy(flagCount = total) }
            }
        }
    }
}
