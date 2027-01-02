// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.ComponentCallbacks2
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.LscSourceKind
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.NeuralVoicePreset
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.TtsVoiceQualityMode
import com.harmony.qwen4.engine.VoiceTurnPhase
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.quran.QuranTajweedByteSpan
import com.harmony.qwen4.quran.TilawaPassage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.DEFAULT_PHOTO_PROMPT
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.formatFriendlyTranscriptionError
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.resolveBannerAfterAttachmentSuccess

/**
 * Full-Duplex voice session, offline ASR/TTS, Live Voice, and voice-note transcription controller.
 */
internal class HarmonyVoiceSessionController(private val vm: HarmonyViewModel) {

    internal fun completeActiveFullDuplexTtsLease(expectedEpoch: Long? = null) {
        with(vm) {
            val current = activeFullDuplexTtsLease.get() ?: return
            if (expectedEpoch != null && current.first != expectedEpoch) return
            if (activeFullDuplexTtsLease.compareAndSet(current, null)) {
                viewModelScope.launch(Dispatchers.IO) {
                    runCatching { leaseScheduler.completeVoicePhase(current.second) }
                }
            }
        }
    }

    internal fun completeActiveFullDuplexAsrLease() {
        with(vm) {
            val current = activeFullDuplexAsrLease.getAndSet(null) ?: return
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { leaseScheduler.completeVoicePhase(current) }
            }
        }
    }

    internal fun openLiveVoice() {
        with(vm) {
            _ui.update {
                it.copy(
                    showLiveVoice = true,
                    liveVoiceInitialHifzMode = false,
                    hifzInitialPassage = null,
                )
            }
        }
    }

    internal fun openQuranHifz(passage: TilawaPassage? = null) {
        with(vm) {
            stopFullDuplexLiveVoice()
            releaseAudioNativeSession()
            stopSpeaking()
            // Coordinate memory budget cleanly with idle :app OCR/bitmap/audio caches before LiteRT boot (#224 P2-1).
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { WaraqaOcrService.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) }
                runCatching { MediaCache.clearMemoryCache() }
            }
            _ui.update {
                it.copy(
                    showLiveVoice = true,
                    liveVoiceInitialHifzMode = true,
                    hifzInitialPassage = passage?.takeIf { p -> p.isValid() },
                )
            }
        }
    }

    internal suspend fun lookupQuranHifzAyahs(surah: Int, fromAyah: Int, toAyah: Int): Map<Int, String> {
        return with(vm) {
            val st = _ui.value
            if (!st.telemetry.running) return emptyMap()
            val lookup = try {
                quranVerifyClient.lookupAyah(
                    surah = surah,
                    ayah = fromAyah,
                    ayahEnd = toAyah,
                    port = st.port,
                    apiKey = effectiveLocalServiceApiKey(st),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return emptyMap()
            }
            if (!lookup.ok || lookup.verses.isEmpty()) return emptyMap()
            lookup.verses.associate { it.ayah to it.textUthmani }
        }
    }

    internal suspend fun annotateQuranHifzTajweed(uthmaniText: String): List<QuranTajweedByteSpan> {
        return with(vm) {
            val st = _ui.value
            if (!st.telemetry.running || uthmaniText.isBlank()) return emptyList()
            val ann = try {
                quranTajweedClient.annotateUthmani(
                    uthmaniText = uthmaniText,
                    port = st.port,
                    apiKey = effectiveLocalServiceApiKey(st),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                return emptyList()
            }
            if (ann.ok) ann.spans else emptyList()
        }
    }

    internal fun closeLiveVoice() {
        with(vm) {
            stopFullDuplexLiveVoice()
            _ui.update {
                it.copy(
                    showLiveVoice = false,
                    liveVoiceInitialHifzMode = false,
                    hifzInitialPassage = null,
                )
            }
        }
    }

    internal fun appendVoiceTranscript(text: String) {
        with(vm) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            _ui.update { cur ->
                val merged = if (cur.composerText.isBlank()) clean else "${cur.composerText.trimEnd()} $clean"
                cur.withExternalComposerText(merged)
            }
        }
    }

    internal fun setTtsSpeechRate(rate: Float) {
        with(vm) {
            val clamped = HarmonyPreferences.clampSpeechRate(rate)
            prefs.ttsSpeechRate = clamped
            ttsController.setSpeechRate(clamped)
            fullDuplexSession.setSpeechRate(clamped)
            _ui.update { it.copy(ttsSpeechRate = clamped) }
        }
    }

    internal fun setTtsVoiceQualityMode(mode: TtsVoiceQualityMode) {
        with(vm) {
            prefs.ttsVoiceQualityModeWire = mode.wire
            fullDuplexSession.setQualityMode(mode)
            _ui.update { it.copy(ttsVoiceQualityMode = mode) }
        }
    }

    internal fun setVoiceHexagonNpuOffloadEnabled(enabled: Boolean) {
        with(vm) {
            prefs.voiceHexagonNpuOffloadEnabled = enabled
            offlineAudioOrchestrator.setVoiceHexagonNpuOffloadEnabled(
                enabled = enabled,
                forceCpuFallback = prefs.cachedCpuFallback,
            )
            _ui.update { cur -> withDerivedEngineState(cur.copy(voiceHexagonNpuOffloadEnabled = enabled)) }
            refreshAudioPacksStatus()
        }
    }

    internal fun acceptFullDuplexMicConsent() {
        with(vm) {
            prefs.fullDuplexMicConsentAccepted = true
            _ui.update { it.copy(fullDuplexMicConsentAccepted = true) }
        }
    }

    internal fun markRecordAudioPermissionRequested() {
        with(vm) {
            if (!prefs.recordAudioPermissionRequested) {
                prefs.recordAudioPermissionRequested = true
            }
            _ui.update { it.copy(recordAudioPermissionRequested = true) }
        }
    }

    internal fun markPostNotificationsPermissionRequested() {
        with(vm) {
            if (!prefs.postNotificationsPermissionRequested) {
                prefs.postNotificationsPermissionRequested = true
            }
            _ui.update { it.copy(postNotificationsPermissionRequested = true) }
        }
    }

    internal fun isLastTurnArabic(): Boolean {
        return with(vm) {
            val lastText = _ui.value.messages.asReversed()
                .firstOrNull { it.content.isNotBlank() }
                ?.content
                .orEmpty()
            return OfflineTtsController.containsArabicScript(lastText)
        }
    }

    internal fun startFullDuplexLiveVoice(): Boolean {
        return with(vm) {
            val hint = offlineAudioOrchestrator.buildConfiguredAsrLangHint(
                explicitLangHint = "auto",
                isArabicUi = _ui.value.appLanguage == AppLanguage.ARABIC,
                lastTurnWasArabic = isLastTurnArabic(),
                verbatim = false, // Live Voice always uses clean mode for crisp prompts to Qwen4
                partialIntervalMs = com.harmony.qwen4.data.AsrHotwordPolicy.DEFAULT_PARTIAL_INTERVAL_MS,
            )
            fullDuplexSession.setLanguageHint(hint)
            fullDuplexSession.setSpeechRate(_ui.value.ttsSpeechRate)
            fullDuplexSession.setQualityMode(_ui.value.ttsVoiceQualityMode)
            fullDuplexSession.setVoicePreset(_ui.value.neuralVoicePreset)
            val mediaFriendly = _ui.value.mediaFriendlyMicMode
            fullDuplexSession.setMediaFriendlyMicMode(mediaFriendly)
            val started = fullDuplexDriver.startForegroundCapture(
                mediaFriendlyMode = mediaFriendly,
                onCaptureError = { errorCode -> handleFullDuplexCaptureError(errorCode) },
            ) { frame ->
                fullDuplexSession.processMicFrame(frame, FullDuplexVoiceSession.CAPTURE_SAMPLE_RATE)
            }
            if (started) {
                fullDuplexSession.startFullDuplex(
                    aecActive = fullDuplexDriver.isAecEnabled,
                    noiseSuppressorActive = fullDuplexDriver.isNoiseSuppressorEnabled,
                    playbackSampleRateHz = fullDuplexDriver.activeSampleRateHz,
                    isHeadsetRoute = fullDuplexDriver.isHeadsetRoute,
                )
                // Warm native audio engine strictly off the Main UI thread (zero ANR on 300+ MB .q4aud open!),
                // applying P0-3 RAM-tier voice leasing (8 GB turn-taking ASR-only / 12 GB elastic shrink / 16 GB+ NONE).
                fullDuplexWarmupJob?.cancel()
                fullDuplexWarmupJob = viewModelScope.launch(Dispatchers.IO) {
                    runCatching {
                        val installed = offlineAudioOrchestrator.inspectPacks()
                        fullDuplexSession.setActiveTtsModelKind(installed.ttsModelKind)
                    }
                    val decision = try {
                        leaseScheduler.prepareForVoicePhase(
                            phase = VoiceTurnPhase.ASR_LISTENING,
                            threads = offlineAudioOrchestrator.configuredThreads,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        null
                    }
                    fun isWarmupStillListening(): Boolean {
                        val st = fullDuplexSession.snapshot.value.state
                        return isActive && (st == FullDuplexState.LISTENING || st == FullDuplexState.USER_SPEAKING)
                    }
                    if (isWarmupStillListening()) {
                        if (decision != null) {
                            val previous = activeFullDuplexAsrLease.getAndSet(decision)
                            if (previous != null) {
                                runCatching { leaseScheduler.completeVoicePhase(previous) }
                            }
                            // Close TOCTOU race if stop/send cancelled warmup between state check and getAndSet.
                            if (!isWarmupStillListening()) {
                                if (activeFullDuplexAsrLease.compareAndSet(decision, null)) {
                                    withContext(NonCancellable) {
                                        runCatching { leaseScheduler.completeVoicePhase(decision) }
                                    }
                                }
                                return@launch
                            }
                        }
                        try {
                            if (decision?.singleComponentOnly == true) {
                                offlineAudioOrchestrator.getOrOpenAsrOnlySessionHandle()
                            } else {
                                offlineAudioOrchestrator.getOrOpenSessionHandle()
                            }
                        } catch (ce: CancellationException) {
                            if (decision != null && activeFullDuplexAsrLease.compareAndSet(decision, null)) {
                                withContext(NonCancellable) {
                                    runCatching { leaseScheduler.completeVoicePhase(decision) }
                                }
                            }
                            throw ce
                        } catch (_: Throwable) {
                            // Best-effort warmup
                        }
                        // Blocking getOrOpen*SessionHandle() does not throw CancellationException:
                        // re-verify active/listening state on return so cancelled warmups never leak
                        // activeFullDuplexAsrLease or a freshly reopened native audio session.
                        if (!isWarmupStillListening()) {
                            withContext(NonCancellable) {
                                if (decision != null && activeFullDuplexAsrLease.compareAndSet(decision, null)) {
                                    runCatching { leaseScheduler.completeVoicePhase(decision) }
                                }
                                val postState = fullDuplexSession.snapshot.value.state
                                if (postState == FullDuplexState.IDLE ||
                                    postState == FullDuplexState.FALLBACK_HALF_DUPLEX
                                ) {
                                    runCatching { offlineAudioOrchestrator.releaseNativeSession() }
                                }
                            }
                        }
                    } else if (decision != null) {
                        withContext(NonCancellable) {
                            runCatching { leaseScheduler.completeVoicePhase(decision) }
                        }
                    }
                }
            } else {
                fullDuplexSession.markPermissionDeclined()
            }
            return started
        }
    }

    internal fun stopFullDuplexLiveVoice() {
        with(vm) {
            fullDuplexWarmupJob?.cancel()
            fullDuplexWarmupJob = null
            activeSystemTtsFallbackEpoch.set(-1L)
            fullDuplexSession.stop()
            completeActiveFullDuplexAsrLease()
            completeActiveFullDuplexTtsLease()
            // 8/12 GB RAM coexistence & zero Main-thread AudioRecord.join/munmap ANR (#154 [APK-9]).
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { fullDuplexDriver.stopAndRelease() }
                runCatching { offlineAudioOrchestrator.releaseNativeSession() }
            }
        }
    }

    internal fun releaseAudioNativeSession() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { offlineAudioOrchestrator.releaseNativeSession() }
            }
        }
    }

    /**
     * Returns `true` when Harmony's built-in offline Cohere Transcribe 2.0 Nano (or 2B Pro) pack
     * AND native audio library are ready — enabling zero-cloud Composer Voice Input (`#68`)
     * without requiring Google Speech Recognition Services.
     */
    internal fun hasBuiltInOfflineAsrReady(): Boolean {
        return with(vm) {
            val s = _ui.value
            return s.audioAsrPackInstalled && s.audioNativeEngineLoaded
        }
    }

    /**
     * Transcribes an in-memory PCM16 microphone utterance via built-in offline Cohere Nano strictly
     * on `Dispatchers.IO`, releasing `.q4aud` mmap weights immediately afterward if Live Voice is closed.
     */
    internal fun transcribeComposerPcm16(
        pcm16: ShortArray,
        sampleRate: Int = FullDuplexVoiceSession.CAPTURE_SAMPLE_RATE,
        onResult: (String?) -> Unit,
    ) {
        with(vm) {
            if (pcm16.isEmpty()) {
                onResult(null)
                return
            }
            val hint = offlineAudioOrchestrator.buildConfiguredAsrLangHint(
                explicitLangHint = "auto",
                isArabicUi = _ui.value.appLanguage == AppLanguage.ARABIC,
                lastTurnWasArabic = isLastTurnArabic(),
                verbatim = false,
            )
            viewModelScope.launch(Dispatchers.IO) {
                val voiceLease = try {
                    leaseScheduler.prepareForVoicePhase(
                        phase = VoiceTurnPhase.ASR_LISTENING,
                        threads = offlineAudioOrchestrator.configuredThreads,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                val transcript = try {
                    offlineAudioOrchestrator.withAsrHandle { handle ->
                        if (handle == 0L) {
                            null
                        } else {
                            val rawJson = com.harmony.qwen4.service.NativeHarmonyAudioBackend
                                .transcribePcm16(handle, pcm16, sampleRate, hint)
                            val parsed = com.harmony.qwen4.service.HarmonyAudioNative.parseTranscriptionJson(rawJson)
                            if (parsed.ok && parsed.text.isNotBlank()) {
                                OfflineAudioOrchestrator.normalizeArabicAsrTranscript(
                                    text = parsed.text.trim(),
                                    languageHint = parsed.language.ifBlank { hint },
                                )
                            } else {
                                null
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                } finally {
                    withContext(NonCancellable) {
                        if (!_ui.value.isLiveVoiceActive || voiceLease?.releaseVoiceAfterPhase == true) {
                            runCatching { offlineAudioOrchestrator.releaseNativeWeightsOnly() }
                        }
                        if (voiceLease != null) {
                            runCatching { leaseScheduler.completeVoicePhase(voiceLease) }
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    onResult(transcript)
                }
            }
        }
    }

    internal fun setAudioNoteVerbatimMode(enabled: Boolean) {
        with(vm) {
            prefs.audioNoteVerbatimMode = enabled
            _ui.update { it.copy(audioNoteVerbatimMode = enabled) }
        }
    }

    internal fun setPreferredAsrEngine(pref: com.harmony.qwen4.data.OfflineAsrEnginePreference) {
        with(vm) {
            prefs.preferredAsrEngine = pref
            _ui.update { it.copy(preferredAsrEngine = pref) }
            viewModelScope.launch(Dispatchers.IO) {
                offlineAudioOrchestrator.setPreferredAsrEngine(pref)
                refreshAudioPacksStatus()
            }
        }
    }

    internal fun setAsrWordTimestampsEnabled(enabled: Boolean) {
        with(vm) {
            prefs.asrWordTimestampsEnabled = enabled
            offlineAudioOrchestrator.setAsrWordTimestampsEnabled(enabled)
            _ui.update { it.copy(asrWordTimestampsEnabled = enabled) }
        }
    }

    internal fun setAsrHotwordPreset(preset: com.harmony.qwen4.data.AsrHotwordPreset) {
        with(vm) {
            prefs.asrHotwordPreset = preset
            val words = com.harmony.qwen4.data.AsrHotwordPolicy.resolveEffectiveHotwords(
                preset = preset,
                customRaw = _ui.value.asrCustomHotwords,
            )
            offlineAudioOrchestrator.setAsrHotwords(words)
            _ui.update { it.copy(asrHotwordPreset = preset) }
        }
    }

    internal fun setAsrCustomHotwords(raw: String) {
        with(vm) {
            val clamped = com.harmony.qwen4.data.AsrHotwordPolicy.clampCustomHotwordsInput(raw)
            prefs.asrCustomHotwords = clamped
            val words = com.harmony.qwen4.data.AsrHotwordPolicy.resolveEffectiveHotwords(
                preset = _ui.value.asrHotwordPreset,
                customRaw = clamped,
            )
            offlineAudioOrchestrator.setAsrHotwords(words)
            _ui.update { it.copy(asrCustomHotwords = clamped) }
        }
    }

    internal fun setNeuralVoicePreset(preset: NeuralVoicePreset) {
        with(vm) {
            prefs.neuralVoicePresetId = preset.id
            _ui.update { it.copy(neuralVoicePreset = preset) }
            fullDuplexSession.setVoicePreset(preset)
        }
    }

    internal fun setMediaFriendlyMicMode(enabled: Boolean) {
        with(vm) {
            prefs.mediaFriendlyMicMode = enabled
            _ui.update { it.copy(mediaFriendlyMicMode = enabled) }
            fullDuplexSession.setMediaFriendlyMicMode(enabled)
        }
    }

    internal fun cycleNeuralVoicePreset(): NeuralVoicePreset {
        return with(vm) {
            val next = NeuralVoicePreset.next(_ui.value.neuralVoicePreset)
            setNeuralVoicePreset(next)
            return next
        }
    }

    internal fun markFullDuplexPermissionDeclined() {
        with(vm) {
            fullDuplexWarmupJob?.cancel()
            fullDuplexWarmupJob = null
            fullDuplexSession.markPermissionDeclined()
            completeActiveFullDuplexAsrLease()
            completeActiveFullDuplexTtsLease()
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { fullDuplexDriver.stopAndRelease() }
            }
        }
    }

    internal fun handleFullDuplexCaptureError(errorCode: Int) {
        with(vm) {
            fullDuplexWarmupJob?.cancel()
            fullDuplexWarmupJob = null
            fullDuplexSession.handleCaptureFailure(errorCode)
            completeActiveFullDuplexAsrLease()
            completeActiveFullDuplexTtsLease()
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { fullDuplexDriver.stopAndRelease() }
            }
        }
    }

    internal fun triggerFullDuplexManualOverride() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                fullDuplexSession.triggerManualInterruptOrSend()
            }
        }
    }

    internal fun cycleTtsSpeechRate() {
        with(vm) {
            setTtsSpeechRate(HarmonyPreferences.nextSpeechRate(_ui.value.ttsSpeechRate))
        }
    }

    internal fun setNeuralVoiceTtsEnabled(enabled: Boolean) {
        with(vm) {
            prefs.neuralVoiceTtsEnabled = enabled
            _ui.update { it.copy(neuralVoiceTtsEnabled = enabled) }
            refreshAudioPacksStatus()
        }
    }

    internal fun refreshAudioPacksStatus() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val status = offlineAudioOrchestrator.inspectPacks()
                val nativeReady = offlineAudioOrchestrator.isNativeEngineAvailable
                val audioCaps = runCatching { offlineAudioOrchestrator.queryCapabilities() }.getOrNull()
                _ui.update { cur ->
                    withDerivedEngineState(
                        cur.copy(
                            audioAsrPackInstalled = status.asrValid,
                            cohereAsrPackInstalled = status.cohereAsrValid,
                            tinyAsrPackInstalled = status.tinyAsrValid,
                            audioTtsPackInstalled = status.ttsValid,
                            audioSmartTurnInstalled = status.smartTurnValid,
                            audioTilawaPackInstalled = status.tilawaPack.isCompletePackReady,
                            audioNativeEngineLoaded = nativeReady,
                            audioNpuHmxSupported = audioCaps?.npuAudioHmxSupported == true,
                            audioBackendName = audioCaps?.backend.orEmpty(),
                        ),
                    )
                }
            }
        }
    }

    /**
     * Zero-permission SAF audio note import (`ACTION_OPEN_DOCUMENT` for audio files):
     * copies the selected audio file to app-private cache, transcribes offline via
     * `Cohere Transcribe 2.0 Nano` (`libharmony_audio_engine.so`, with duration-aware
     * `"auto:ar"`/`"auto:en"` + optional `",verbatim"` mode), unmaps audio weights immediately if
     * Live Voice is closed (`0 MB` idle audio RAM), deletes the temp copy in `finally`, and inserts
     * the bilingual EN/AR transcript into the composer (or sends immediately when [autoSend] is `true`).
     */
    internal fun importAudioNoteUri(
        uri: Uri,
        autoSend: Boolean = false,
        onFeedback: (String) -> Unit = {},
    ) {
        with(vm) {
            if (_ui.value.isTranscribingAudioNote) return
            _ui.update { it.copy(isTranscribingAudioNote = true) }
            viewModelScope.launch(Dispatchers.IO) {
                val scratchDir = File(appContext.cacheDir, "offline_audio")
                val copied = OfflineAudioOrchestrator.copySafAudioUriToTempFile(appContext, uri, scratchDir)
                if (copied == null) {
                    val isAr = resolveIsArabic(_ui.value.appLanguage)
                    _ui.update { it.copy(isTranscribingAudioNote = false) }
                    withContext(Dispatchers.Main) {
                        onFeedback(
                            if (isAr) {
                                "تعذّرت قراءة الملف الصوتي المحدد (الحد الأقصى 50 ميغابايت)."
                            } else {
                                "Could not read selected audio file (max 50 MB)."
                            },
                        )
                    }
                    return@launch
                }
                val (tempFile, displayName) = copied
                var keepPreviewFile = false
                try {
                    val res = offlineAudioOrchestrator.transcribeAudioFile(
                        audioFile = tempFile,
                        displayName = displayName,
                        isArabicUi = _ui.value.appLanguage == AppLanguage.ARABIC,
                        lastTurnWasArabic = isLastTurnArabic(),
                        verbatim = _ui.value.audioNoteVerbatimMode,
                        releaseAfterTranscribe = !_ui.value.isLiveVoiceActive,
                    )
                    withContext(Dispatchers.Main) {
                        if (res.ok && res.transcript.isNotBlank()) {
                            if (!_ui.value.isIncognito) {
                                viewModelScope.launch(Dispatchers.IO) {
                                    localLscSearch.append(
                                        id = "asr_${System.currentTimeMillis()}",
                                        source = LscSourceKind.AUDIO_TRANSCRIPT,
                                        conversationId = _ui.value.activeConversationId,
                                        text = res.transcript,
                                    )
                                }
                            }
                            if (res.segments.isNotEmpty() && !autoSend) {
                                // Keep temporary preview audio until user dismisses timestamped search sheet
                                val prevPath = _ui.value.activeVoiceNoteTranscript?.audioFilePath.orEmpty()
                                if (prevPath.isNotBlank() && prevPath != tempFile.absolutePath) {
                                    runCatching { File(prevPath).delete() }
                                }
                                keepPreviewFile = true
                                _ui.update {
                                    it.copy(
                                        activeVoiceNoteTranscript = res,
                                        voiceNoteSearchQuery = "",
                                        voiceNoteSelectedTimestampMs = res.segments.firstOrNull()?.startMs,
                                    )
                                }
                            }
                            if (autoSend) {
                                _ui.update { it.copy(engineStatusBanner = resolveBannerAfterAttachmentSuccess(it.engineStatusBanner)) }
                                sendVoiceMessage(res.transcript)
                            } else {
                                val current = _ui.value.composerText.trim()
                                val merged = if (current.isEmpty()) res.transcript else "$current\n${res.transcript}"
                                _ui.update {
                                    it.withExternalComposerText(merged).copy(
                                        engineStatusBanner = resolveBannerAfterAttachmentSuccess(it.engineStatusBanner),
                                    )
                                }
                            }
                            val isArFeedback = resolveIsArabic(_ui.value.appLanguage)
                            val langTag = res.language.ifBlank { if (isArFeedback) "تلقائي" else "auto" }
                            onFeedback(
                                if (isArFeedback) {
                                    "تم تفريغ $displayName ($langTag)"
                                } else {
                                    "Transcribed $displayName ($langTag)"
                                },
                            )
                        } else {
                            val friendlyErr = formatFriendlyTranscriptionError(
                                rawError = res.error,
                                isArabic = resolveIsArabic(_ui.value.appLanguage),
                            )
                            onFeedback(friendlyErr)
                        }
                    }
                } finally {
                    if (!keepPreviewFile) {
                        runCatching { tempFile.delete() }
                    }
                    _ui.update { it.copy(isTranscribingAudioNote = false) }
                }
            }
        }
    }

    internal fun updateVoiceNoteSearchQuery(query: String) {
        with(vm) {
            _ui.update { it.copy(voiceNoteSearchQuery = query) }
        }
    }

    internal fun jumpVoiceNoteToTimestamp(startMs: Long) {
        with(vm) {
            val note = _ui.value.activeVoiceNoteTranscript ?: return
            val clampedMs = startMs.coerceAtLeast(0L)
            _ui.update { it.copy(voiceNoteSelectedTimestampMs = clampedMs) }
            val filePath = note.audioFilePath
            if (filePath.isBlank()) return
            val file = File(filePath)
            if (!file.isFile) return
            voiceNotePlaybackJob?.cancel()
            voiceNotePlaybackJob = viewModelScope.launch(Dispatchers.IO) {
                val wavBytes = runCatching { file.readBytes() }.getOrNull() ?: return@launch
                val parsed = OfflineAudioOrchestrator.parsePcm16Wav(wavBytes) ?: return@launch
                OfflineAudioOrchestrator.playPcm16ViaAudioTrack(parsed, wavBytes, startOffsetMs = clampedMs)
            }
        }
    }

    internal fun stopVoiceNotePreviewPlayback() {
        with(vm) {
            voiceNotePlaybackJob?.cancel()
            voiceNotePlaybackJob = null
            OfflineAudioOrchestrator.stopActivePlayback()
        }
    }

    internal fun dismissActiveVoiceNote() {
        with(vm) {
            stopVoiceNotePreviewPlayback()
            val prevPath = _ui.value.activeVoiceNoteTranscript?.audioFilePath.orEmpty()
            if (prevPath.isNotBlank()) {
                runCatching { File(prevPath).delete() }
            }
            _ui.update {
                it.copy(
                    activeVoiceNoteTranscript = null,
                    voiceNoteSearchQuery = "",
                    voiceNoteSelectedTimestampMs = null,
                )
            }
        }
    }

    internal fun setLiveVoiceActive(active: Boolean) {
        with(vm) {
            _ui.update { cur ->
                cur.copy(
                    isLiveVoiceActive = active,
                    liveVoiceCaptionUser = if (active) "" else cur.liveVoiceCaptionUser,
                    liveVoiceCaptionAssistant = if (active) "" else cur.liveVoiceCaptionAssistant,
                )
            }
            if (active) {
                autoStartColdEngineIfReady()
            } else {
                stopFullDuplexLiveVoice()
                ttsController.stop()
            }
        }
    }

    internal fun sendVoiceMessage(spokenText: String) {
        with(vm) {
            val trimmed = spokenText.trim()
            if (trimmed.isEmpty()) return
            fullDuplexWarmupJob?.cancel()
            fullDuplexWarmupJob = null
            completeActiveFullDuplexAsrLease()
            completeActiveFullDuplexTtsLease()
            if (_ui.value.fullDuplexSnapshot.usingFullDuplex) {
                activeFullDuplexTurnEpoch = fullDuplexSession.beginAssistantTurn()
            }
            _ui.update {
                it.copy(
                    liveVoiceCaptionUser = trimmed,
                    liveVoiceCaptionAssistant = "",
                )
            }
            sendMessageInternal(
                rawPrompt = trimmed,
                clearComposer = false,
                voiceMode = true,
            )
        }
    }

    internal fun sendVoicePhotoMessage(file: File) {
        with(vm) {
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            val maxDim = maxOf(_ui.value.visionPreset.maxDim, 1024)
            fullDuplexWarmupJob?.cancel()
            fullDuplexWarmupJob = null
            completeActiveFullDuplexAsrLease()
            completeActiveFullDuplexTtsLease()
            _ui.update {
                it.copy(
                    liveVoiceCaptionUser = if (isAr) "📷 جارٍ تحليل الصورة…" else "📷 Analyzing photo…",
                    liveVoiceCaptionAssistant = "",
                )
            }
            viewModelScope.launch {
                val res = MediaEncoder.encodeCameraFile(appContext, file, maxDim = maxDim)
                res.onSuccess { att ->
                    cacheAttachmentAsync(att)
                    if (_ui.value.fullDuplexSnapshot.usingFullDuplex) {
                        activeFullDuplexTurnEpoch = fullDuplexSession.beginAssistantTurn()
                    }
                    sendMessageInternal(
                        rawPrompt = DEFAULT_PHOTO_PROMPT,
                        clearComposer = false,
                        voiceMode = true,
                        explicitAttachments = listOf(att),
                    )
                }.onFailure { err ->
                    val detail = err.message.orEmpty().ifBlank { if (isAr) "خطأ غير معروف" else "unknown error" }
                    _ui.update {
                        it.copy(
                            liveVoiceCaptionAssistant = if (isAr) {
                                "تعذّرت قراءة هذه الصورة: $detail"
                            } else {
                                "Couldn't read that photo: $detail"
                            },
                        )
                    }
                }
            }
        }
    }

    internal fun toggleSpeakMessage(messageId: String, markdownText: String) {
        with(vm) {
            val cur = _ui.value
            val currentSpeaking = cur.speakingMessageId
            if (currentSpeaking == messageId) {
                stopSpeaking()
                return
            }
            // Only allocate a native neural-TTS voice lease when a real neural TTS pack is installed
            // and enabled; in Harmony v5.0 Android native TextToSpeech handles Read Aloud directly
            // with 0 Qwen4 shrink and 0 double-diacritization overhead.
            val canUseNeuralTts = cur.neuralVoiceTtsEnabled &&
                cur.audioTtsPackInstalled &&
                cur.audioNativeEngineLoaded
            if (!canUseNeuralTts) {
                ttsController.speak(messageId, markdownText)
                return
            }
            stopSpeaking()
            _ui.update { it.copy(speakingMessageId = messageId) }
            val speed = _ui.value.ttsSpeechRate
            val isAr = _ui.value.appLanguage == AppLanguage.ARABIC
            val voicePreset = _ui.value.neuralVoicePreset
            neuralTtsJob = viewModelScope.launch(Dispatchers.IO) {
                var fellBack = false
                val voiceLease = try {
                    leaseScheduler.prepareForVoicePhase(
                        phase = VoiceTurnPhase.TTS_SPEAKING,
                        threads = offlineAudioOrchestrator.configuredThreads,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                try {
                    offlineAudioOrchestrator.speakOrFallback(
                        text = markdownText,
                        neuralVoiceEnabled = true,
                        speed = speed,
                        isArabicUi = isAr,
                        voicePreset = voicePreset,
                        onFallbackToSystemTts = {
                            fellBack = true
                            ttsController.speak(messageId, markdownText)
                        },
                    )
                } finally {
                    if (voiceLease != null) {
                        withContext(NonCancellable) {
                            runCatching { leaseScheduler.completeVoicePhase(voiceLease) }
                        }
                    }
                }
                if (!fellBack) {
                    _ui.update { cur ->
                        if (cur.speakingMessageId == messageId) cur.copy(speakingMessageId = null) else cur
                    }
                }
            }
        }
    }

    internal fun stopSpeaking() {
        with(vm) {
            neuralTtsJob?.cancel()
            neuralTtsJob = null
            OfflineAudioOrchestrator.stopActivePlayback()
            ttsController.stop()
            _ui.update { cur ->
                if (cur.speakingMessageId != null) cur.copy(speakingMessageId = null) else cur
            }
        }
    }

    /**
     * Play 2026 mandatory offline in-app reporting for Live Voice replies: stores only a local
     * SHA-256 fingerprint (zero disk write in Temporary/Incognito mode, zero network), and when
     * [redactLocally] is checked immediately stops TTS, clears the live caption, and redacts any
     * matching latest assistant message in the active chat.
     */
    internal fun flagVoiceReply(
        spokenOrCaptionText: String,
        category: String,
        note: String,
        redactLocally: Boolean,
    ) {
        with(vm) {
            val text = spokenOrCaptionText.trim()
            if (text.isEmpty()) return
            if (redactLocally) {
                stopSpeaking()
            }
            val incognitoSnapshot = _ui.value.isIncognito
            val matchingMsgId = _ui.value.messages.lastOrNull {
                it.role == "assistant" && (it.content.trim() == text || it.content.contains(text))
            }?.id
            viewModelScope.launch(Dispatchers.IO) {
                val total = if (incognitoSnapshot) {
                    // Zero-disk Incognito invariant (#206): never persist voice flag reports in Incognito!
                    _ui.value.flagCount
                } else {
                    FlagReportStore.saveVoiceReport(
                        storeFile = flagStoreFile,
                        category = category,
                        note = note,
                        spokenOrCaptionText = text,
                        modelProfile = _ui.value.telemetry.modelProfile.ifBlank { "cohere-nano-voice" },
                        redactLocally = redactLocally,
                    )
                    FlagReportStore.listReports(flagStoreFile).size
                }
                _ui.update { cur ->
                    cur.copy(
                        flagCount = total,
                        liveVoiceCaptionAssistant = if (redactLocally) "" else cur.liveVoiceCaptionAssistant,
                        messages = if (matchingMsgId != null) {
                            cur.messages.map { m ->
                                if (m.id == matchingMsgId) {
                                    m.copy(
                                        flagged = true,
                                        redacted = redactLocally,
                                        flagCategory = category,
                                    )
                                } else {
                                    m
                                }
                            }
                        } else {
                            cur.messages
                        },
                    )
                }
                val flaggedMsg = matchingMsgId?.let { id -> _ui.value.messages.firstOrNull { it.id == id } }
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
}
