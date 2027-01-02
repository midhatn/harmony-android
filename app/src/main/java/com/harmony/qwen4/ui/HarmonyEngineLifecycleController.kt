// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewModelScope
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.DiagnosticsReportBuilder
import com.harmony.qwen4.data.DiagnosticsSnapshot
import com.harmony.qwen4.data.DocumentPromptComposer
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MemoryPromptComposer
import com.harmony.qwen4.data.Personalization
import com.harmony.qwen4.data.RsiPreset
import com.harmony.qwen4.data.LocalApiServerConfig
import com.harmony.qwen4.data.SecureKeyVault
import com.harmony.qwen4.data.TypingPrewarmPolicy
import com.harmony.qwen4.data.TypingPrewarmSnapshot
import com.harmony.qwen4.data.TypingStartPrefixPrewarmPolicy
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AceGspVerifier
import com.harmony.qwen4.engine.Android16RuntimeComplianceProbe
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineRebindPolicy
import com.harmony.qwen4.engine.FastRpcProbeResult
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HarmonyNative
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.HtpLifecycleGuardService
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.ElasticTrimLevel
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.SiliconSanityCheck
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.TYPING_COLD_WAKE_DEBOUNCE_MS
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.shouldAutoWakeColdEngineOnTyping

/**
 * Hexagon :engine process lifecycle, telemetry polling, elastic trim, typing prewarm, Silicon Sanity, and local OpenAI /v1 API controller.
 */
internal class HarmonyEngineLifecycleController(private val vm: HarmonyViewModel) {

    private var engineStartLaunchJob: kotlinx.coroutines.Job? = null
    private val engineStartSeq = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Reads PowerManager / battery / thermal Binder state strictly on `Dispatchers.IO` right
     * before dispatching a debounced `/api/prewarm` call — ZERO Main-thread Binder IPC per keystroke!
     */
    internal suspend fun isDeviceReadyForTypingPrewarmIo(): Boolean = with(vm) {
        withContext(Dispatchers.IO) {
        if (!uiForeground.value) return@withContext false
        val pm = runCatching {
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        }.getOrNull()
        val isScreenInteractive = runCatching { pm?.isInteractive ?: true }.getOrDefault(true)
        val isPowerSave = runCatching { pm?.isPowerSaveMode ?: false }.getOrDefault(false)
        val thermalBattery = runCatching {
        ImageOrchestrator.readThermalAndBatterySnapshot(appContext)
        }.getOrNull()
        val batteryPct = thermalBattery?.batteryPercent ?: 100
        val isCharging = thermalBattery?.isCharging ?: false
        val thermalStatus = thermalBattery?.thermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        val s = _ui.value
        TypingStartPrefixPrewarmPolicy.shouldTrigger(
        enabled = s.typingPrewarmEnabled,
        endpointMode = s.endpointMode,
        engineRunning = s.telemetry.running,
        modelLoaded = s.telemetry.modelLoaded,
        isGenerating = s.isGenerating,
        isUiForeground = uiForeground.value,
        isScreenInteractive = isScreenInteractive,
        batteryPercent = batteryPct,
        isCharging = isCharging,
        isPowerSaveMode = isPowerSave,
        thermalStatus = thermalStatus,
        draftText = "wake",
        )
        }
    }

    /**
     * Dedicated off-Main battery/thermal/interactive check for cold `:engine` typing-start
     * auto-wake (`[P0-1]`): evaluates hardware readiness without requiring `engineRunning && modelLoaded`.
     */
    internal suspend fun isDeviceBatteryThermalReadyForColdWakeIo(): Boolean = with(vm) {
        withContext(Dispatchers.IO) {
        if (!uiForeground.value) return@withContext false
        val pm = runCatching {
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        }.getOrNull()
        val isScreenInteractive = runCatching { pm?.isInteractive ?: true }.getOrDefault(true)
        val isPowerSave = runCatching { pm?.isPowerSaveMode ?: false }.getOrDefault(false)
        val thermalBattery = runCatching {
        ImageOrchestrator.readThermalAndBatterySnapshot(appContext)
        }.getOrNull()
        val batteryPct = thermalBattery?.batteryPercent ?: 100
        val isCharging = thermalBattery?.isCharging ?: false
        val thermalStatus = thermalBattery?.thermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        val s = _ui.value
        TypingStartPrefixPrewarmPolicy.isDeviceReadyForTypingWake(
        isUiForeground = uiForeground.value,
        isScreenInteractive = isScreenInteractive,
        batteryPercent = batteryPct,
        isCharging = isCharging,
        isPowerSaveMode = isPowerSave,
        thermalStatus = thermalStatus,
        ) && shouldAutoWakeColdEngineOnTyping(
        isForeground = uiForeground.value,
        typingPrewarmEnabled = s.typingPrewarmEnabled,
        endpointMode = s.endpointMode,
        engineRunning = s.telemetry.running,
        engineStartOrRunning = engineStartOrRunning.get(),
        userRequestedEngineStop = userRequestedEngineStop.get(),
        isGenerating = s.isGenerating,
        isImageHandoffActive = s.isImageHandoffActive,
        isLiveVoiceActive = s.isLiveVoiceActive,
        hasInstalledTrunk = hasInstalledCoreTrunk(s),
        draftText = s.composerText,
        )
        }
    }

    internal fun registerEngineReceiver() {
        with(vm) {
            val filter = IntentFilter().apply {
                addAction(HarmonyEngineService.ACTION_ENGINE_STATE_BROADCAST)
                addAction(HarmonyEngineService.ACTION_PROBE_RESULT_BROADCAST)
                addAction(HarmonyEngineService.ACTION_IMAGE_GEN_PROGRESS_BROADCAST)
                addAction(HarmonyEngineService.ACTION_IMAGE_GEN_RESULT_BROADCAST)
            }
            ContextCompat.registerReceiver(
                appContext,
                stateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    internal fun registerBatteryShutdownReceiver() {
        with(vm) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_CHANGED)
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_SHUTDOWN)
            }
            runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    batteryShutdownReceiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
            }
        }
    }

    internal fun checkLmkdSelfHeal() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val exits = MemoryGuard.inspectHistoricalEngineExits(appContext)
                val memInfo = MemoryGuard.readPhysicalMemInfo(appContext)
                val decision = MemoryGuard.evaluateEngineExitHistory(
                    exits = exits,
                    lastHandledTs = prefs.lastHandledCrashTimestampMs,
                    currentBudgetMb = prefs.ramBudgetMb,
                    memTotalMb = memInfo.memTotalMb,
                )
                if (decision.latestTimestampMs > prefs.lastHandledCrashTimestampMs) {
                    prefs.lastHandledCrashTimestampMs = decision.latestTimestampMs
                }
                if (decision.detectedCrash) {
                    if (decision.recommendCpuFallback) {
                        prefs.cachedCpuFallback = true
                        offlineAudioOrchestrator.setVoiceHexagonNpuOffloadEnabled(
                            enabled = prefs.voiceHexagonNpuOffloadEnabled,
                            forceCpuFallback = true,
                        )
                    } else if (decision.newRamBudgetMb != prefs.ramBudgetMb) {
                        prefs.ramBudgetMb = decision.newRamBudgetMb
                    }
                    _ui.update { cur -> withDerivedEngineState(cur.copy(selfHealBanner = decision.userBanner)) }
                }
            }
        }
    }

    internal fun runSafeDeviceProbe() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val skel = DspSkelExtractor.extractIfNeeded(appContext)
                val probe = DeviceProbe.fromJson(HarmonyNative.safeProbeDeviceJson(skel.dspDirPath))
                val mem = MemoryGuard.readPhysicalMemInfo(appContext)
                val totalRamBytes = HardwareCompatibility.readTotalPhysicalRamBytes(appContext)
                    .takeIf { it > 0L }
                    ?: if (mem.memTotalMb > 0L) mem.memTotalMb * 1024L * 1024L else 0L
                val hwCompat = HardwareCompatibility.classify(
                    totalRamBytes = totalRamBytes,
                    socProfile = skel.socProfile,
                )
                val flags = FlagReportStore.listReports(flagStoreFile).size
                val effectiveMoeTopK = HarmonyPreferences.resolveEffectiveMoeTopK(prefs.moeTopK, mem.memTotalMb)
                val storedTavilyKey = keyVault.getSecret(SecureKeyVault.KEY_TAVILY_API_KEY)
                cachedTavilyApiKey = storedTavilyKey
                _ui.update { cur ->
                    withDerivedEngineState(
                        cur.copy(
                            deviceProbe = probe,
                            socProfile = skel.socProfile,
                            memTotalMb = mem.memTotalMb,
                            memAvailMb = mem.memAvailMb,
                            swapTotalMb = mem.swapTotalMb,
                            totalPhysicalRamBytes = totalRamBytes,
                            hardwareProbeReady = true,
                            hardwareCompatibility = hwCompat,
                            moeTopK = effectiveMoeTopK,
                            flagCount = flags,
                            tavilyKeyMasked = SecureKeyVault.maskApiKey(storedTavilyKey),
                            hasTavilyKey = storedTavilyKey.isNotBlank(),
                            ignoringBatteryOpt = readBatteryOptIgnored(),
                        ),
                    )
                }
            }
        }
    }

    /**
     * Triggers the <1s live FastRPC Unsigned PD + Q4_OP_PING + 64 KiB dma40 probe inside
     * the isolated `:engine` process BEFORE downloading 21 GB of weights.
     */
    internal fun runFastRpcSelfTest() {
        with(vm) {
            _ui.update { it.copy(isProbingNpu = true) }
            runCatching {
                appContext.startService(HarmonyEngineService.buildProbeIntent(appContext))
            }.onFailure { err ->
                _ui.update {
                    it.copy(
                        isProbingNpu = false,
                        fastRpcProbe = FastRpcProbeResult(
                            ok = false,
                            stage = "service_launch",
                            reason = err.message ?: "Unable to launch isolated probe service",
                        ),
                    )
                }
            }
        }
    }

    internal fun onUiMemoryTrim(level: Int = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
        with(vm) {
            memoryPressureController.onTrimMemory(level)
        }
    }

    @Suppress("DEPRECATION")
    internal fun executeElasticTrim(level: ElasticTrimLevel) {
        with(vm) {
            // Reclaim :app-local UI bitmap, parsed Markdown AST, prewarm, OCR & idle audio resources only.
            // Loopback `/v1/harmony/shrink` + `/api/trim` are dispatched exclusively by `:engine`
            // (`HarmonyEngineService.onTrimMemory`) to eliminate duplicate trim storms ([P0-5]).
            attachmentPrewarmer.onTrimMemory()
            MediaCache.clearMemoryCache()
            MarkdownParser.clearParsedCache()
            val androidLevel = when (level) {
                ElasticTrimLevel.CRITICAL_RELEASE -> ComponentCallbacks2.TRIM_MEMORY_COMPLETE
                ElasticTrimLevel.MODERATE_KV -> ComponentCallbacks2.TRIM_MEMORY_MODERATE
                else -> ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
            }
            val liveVoiceActive = _ui.value.isLiveVoiceActive
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { WaraqaOcrService.onTrimMemory(androidLevel) }
                if (!liveVoiceActive && !_ui.value.isLiveVoiceActive) {
                    runCatching { offlineAudioOrchestrator.releaseNativeSession() }
                }
            }
            val shouldTrimTilawa = level == ElasticTrimLevel.CRITICAL_RELEASE || !_ui.value.showLiveVoice
            _ui.update {
                it.copy(
                    verifyBanner = null,
                    importBanner = null,
                    tilawaMemoryTrimNonce = if (shouldTrimTilawa) it.tilawaMemoryTrimNonce + 1L else it.tilawaMemoryTrimNonce,
                )
            }
        }
    }

    internal fun bindToEngineServiceIfNeeded() {
        with(vm) {
            if (engineBound.get() || userRequestedEngineStop.get()) return
            runCatching {
                val intent = Intent(appContext, HarmonyEngineService::class.java).apply {
                    action = HarmonyEngineService.ACTION_BIND_CLIENT
                }
                // Bind with flags = 0 so we monitor an already-started :engine without auto-creating it when stopped.
                val ok = appContext.bindService(intent, engineServiceConnection, 0)
                if (ok) engineBound.set(true)
            }
        }
    }

    internal fun unbindEngineServiceSafely() {
        with(vm) {
            val prev = boundEngineBinder
            boundEngineBinder = null
            if (prev != null) {
                runCatching { prev.unlinkToDeath(engineDeathRecipient, 0) }
            }
            if (engineBound.compareAndSet(true, false)) {
                runCatching { appContext.unbindService(engineServiceConnection) }
            }
        }
    }

    internal fun hasInstalledCoreTrunk(s: HarmonyUiState): Boolean = with(vm) {
        (s.activeCustomProfileId.isNotBlank() &&
        s.customProfiles.any { it.id == s.activeCustomProfileId && it.isTrunkAvailable(s.persistedSafReadUris) }) ||
        s.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
    }

    /**
     * Live `:engine` crash / kill detector (`[P1-4]`): triggered immediately by `IBinder.DeathRecipient`,
     * `onServiceDisconnected`, `onBindingDied`, or a `running: true -> false` telemetry transition while
     * `:app` is foreground. Shows a concise bilingual reconnecting banner, runs live exit inspection,
     * and performs bounded auto-rebind instead of leaving `:engine` silently dead until cold restart.
     */
    internal fun handleUnexpectedEngineDeath(source: String) {
        with(vm) {
            val cur = _ui.value
            if (userRequestedEngineStop.get() || cur.isImageHandoffActive || cur.endpointMode != EndpointMode.LOCAL_NPU) {
                return
            }
            engineStartOrRunning.set(false)
            NdGuardNpuLease.shared.clearRemoteProcessMirror("engine_$source")
            HtpLifecycleGuardService.notifySessionState(
                context = appContext,
                sessionActive = false,
            )
            unbindEngineServiceSafely()

            val canRebind = (uiForeground.value || cur.isGenerating) && hasInstalledCoreTrunk(cur)
            val action = engineRebindPolicy.tryBeginCrashRecovery(
                nowMs = SystemClock.elapsedRealtime(),
                canRebind = canRebind,
            )
            if (action.outcome == EngineRebindPolicy.RecoveryOutcome.COALESCED_IN_FLIGHT) {
                // Concurrent callback (binder_death / service_disconnected / binding_died / telemetry_drop)
                // for the same single :engine crash — preserve active engineReconnectingBanner and rolling budget!
                _ui.update { s ->
                    s.copy(telemetry = s.telemetry.copy(running = false, busy = false))
                }
                return
            }

            // Inspect ApplicationExitInfo live (not only at cold init) so genuine REASON_LOW_MEMORY kills self-heal immediately!
            checkLmkdSelfHeal()
            val isAr = resolveIsArabic(cur.appLanguage)
            val strings = stringsForLanguage(isAr)
            val isStartingRebind = action.outcome == EngineRebindPolicy.RecoveryOutcome.START_REBIND

            _ui.update { s ->
                s.copy(
                    telemetry = s.telemetry.copy(running = false, busy = false),
                    engineStatusBanner = if (isStartingRebind) {
                        strings.engineReconnectingBanner
                    } else {
                        strings.engineDisconnectedRetryBanner
                    },
                )
            }

            if (isStartingRebind) {
                engineAutoRebindJob?.cancel()
                try {
                    engineAutoRebindJob = viewModelScope.launch {
                        try {
                            delay(action.backoffMs)
                            if (userRequestedEngineStop.get() || _ui.value.telemetry.running || _ui.value.isImageHandoffActive) {
                                return@launch
                            }
                            if (!uiForeground.value && !_ui.value.isGenerating) return@launch
                            startEngine(isAutoRebind = true)
                        } finally {
                            engineRebindPolicy.onRebindLaunchFinished()
                        }
                    }
                } catch (t: Throwable) {
                    engineRebindPolicy.onRebindLaunchFinished()
                    throw t
                }
            }
        }
    }

    /**
     * Starts lightweight `:app`-process foreground keep-alive (`[P1-5]`) while an active SSE
     * stream is running so Android 12–16 keeps `:app` at `oom_score_adj = 200` instead of `700`
     * when the user switches apps or turns off the screen mid-generation.
     * Lifecycle coordination is handled by [HarmonyStreamKeepAliveService.lifecycleCoordinator]
     * to prevent `ForegroundServiceDidNotStartInTimeException` on fast-fail / fast-abort / `onCleared()`.
     */
    internal fun acquireStreamKeepAlive(convTitle: String) {
        with(vm) {
            val safeTitle = if (_ui.value.isIncognito) "" else convTitle
            HarmonyStreamKeepAliveService.acquire(
                context = appContext,
                conversationTitle = safeTitle,
                isArabic = resolveIsArabic(_ui.value.appLanguage),
            )
        }
    }

    internal fun releaseStreamKeepAlive() {
        with(vm) {
            HarmonyStreamKeepAliveService.release(appContext)
        }
    }

    internal fun startTelemetryPolling() {
        with(vm) {
            pollJob?.cancel()
            pollJob = viewModelScope.launch {
                awaitDeferredStartupHydration()
                while (isActive && uiForeground.value) {
                    val cur = _ui.value
                    val wasRunning = cur.telemetry.running
                    val liveMem = withContext(Dispatchers.IO) { MemoryGuard.readLiveMemorySnapshot(appContext) }
                    if (liveMem.effectiveAvailMb > 0L || liveMem.isSwapExhausted || liveMem.lowMemoryFlag) {
                        memoryPressureController.evaluateLiveSnapshot(
                            snapshot = liveMem,
                            streamingKvActive = false,
                        )
                    }
                    if (cur.endpointMode == EndpointMode.LOCAL_NPU) {
                        val effKey = effectiveLocalServiceApiKey(cur)
                        val stats = api.fetchStats(cur.port, effKey)
                        val health = stats ?: api.fetchHealth(cur.port, effKey)
                        val liveThermal = readCurrentThermalStatus()
                        if (health != null) {
                            if (!engineBound.get() && !health.attachedExternal) {
                                withContext(Dispatchers.Main) { bindToEngineServiceIfNeeded() }
                            }
                            if (health.modelLoaded) {
                                engineRebindPolicy.reset()
                            }
                            _ui.update { s ->
                                val clearReconnect = s.engineStatusBanner == EnglishStrings.engineReconnectingBanner ||
                                    s.engineStatusBanner == ArabicStrings.engineReconnectingBanner ||
                                    s.engineStatusBanner == EnglishStrings.engineDisconnectedRetryBanner ||
                                    s.engineStatusBanner == ArabicStrings.engineDisconnectedRetryBanner
                                s.copy(
                                    telemetry = health.copy(
                                        running = true,
                                        port = s.port,
                                        bindHost = effectiveLocalBindHost(s),
                                        memTotalMb = if (health.memTotalMb > 0.0) health.memTotalMb else liveMem.memTotalMb.toDouble(),
                                        memAvailMb = if (health.memAvailMb > 0.0) health.memAvailMb else liveMem.effectiveAvailMb.toDouble(),
                                    ),
                                    engineStatusBanner = if (clearReconnect) "" else s.engineStatusBanner,
                                    memTotalMb = liveMem.memTotalMb,
                                    memAvailMb = liveMem.effectiveAvailMb,
                                    swapTotalMb = liveMem.swapTotalMb,
                                    currentThermalStatus = liveThermal,
                                )
                            }
                            val deferAuto = SiliconSanityCheck.shouldDeferAutoRun(
                                engineRunning = health.running,
                                modelLoaded = health.modelLoaded,
                                engineBusy = health.busy,
                                userGenerating = _ui.value.isGenerating || (streamJob?.isActive == true),
                                sanityRunning = _ui.value.siliconSanityRunning || autoSanityInFlight,
                            )
                            if (!deferAuto && !autoSanityTriggeredThisSession) {
                                val key = currentSiliconFingerprintKey()
                                if (SiliconSanityCheck.shouldAutoRun(siliconSanityStore.lastConclusiveKey, key)) {
                                    autoSanityInFlight = true
                                    runSiliconSanityCheck(manual = false)
                                } else {
                                    autoSanityTriggeredThisSession = true
                                }
                            }
                        } else {
                            if (wasRunning && !userRequestedEngineStop.get() && !cur.isImageHandoffActive) {
                                handleUnexpectedEngineDeath("telemetry_drop")
                            } else {
                                _ui.update { s ->
                                    s.copy(
                                        telemetry = s.telemetry.copy(
                                            running = false,
                                            busy = false,
                                            memAvailMb = liveMem.effectiveAvailMb.toDouble(),
                                        ),
                                        memTotalMb = liveMem.memTotalMb,
                                        memAvailMb = liveMem.effectiveAvailMb,
                                        swapTotalMb = liveMem.swapTotalMb,
                                        currentThermalStatus = liveThermal,
                                    )
                                }
                            }
                        }
                    } else {
                        _ui.update { s ->
                            s.copy(
                                memTotalMb = liveMem.memTotalMb,
                                memAvailMb = liveMem.effectiveAvailMb,
                                swapTotalMb = liveMem.swapTotalMb,
                            )
                        }
                    }
                    delay(2000L)
                }
            }
        }
    }

    internal fun readBatteryOptIgnored(): Boolean {
        return with(vm) {
            return runCatching {
                val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isIgnoringBatteryOptimizations(appContext.packageName) == true
            }.getOrDefault(false)
        }
    }

    internal fun scheduleTypingPrewarm(draftText: String) {
        with(vm) {
            // Pure O(1) in-memory short-circuit on Main thread (0 Binder IPCs, 0 history compaction,
            // 0 SHA-256 hashing per keystroke — [P0-2] defers ALL compaction & SHA-256 strictly onto
            // Dispatchers.Default AFTER the debounce window expires!).
            val s = _ui.value
            val isForeground = uiForeground.value
            val trimmedLen = draftText.trim().length

            // [P0-1] Cold TTFT recovery: if :engine is stopped/idle-unloaded while the user types
            // >= 3 chars in the foreground (and didn't explicitly tap Stop), wake :engine after a brief
            // 180 ms battery/thermal-gated debounce so mmap + CDSP init overlaps user typing!
            if (shouldAutoWakeColdEngineOnTyping(
                    isForeground = isForeground,
                    typingPrewarmEnabled = s.typingPrewarmEnabled,
                    endpointMode = s.endpointMode,
                    engineRunning = s.telemetry.running,
                    engineStartOrRunning = engineStartOrRunning.get(),
                    userRequestedEngineStop = userRequestedEngineStop.get(),
                    isGenerating = s.isGenerating,
                    isImageHandoffActive = s.isImageHandoffActive,
                    isLiveVoiceActive = s.isLiveVoiceActive,
                    hasInstalledTrunk = hasInstalledCoreTrunk(s),
                    draftText = draftText,
                )
            ) {
                if (typingColdWakeJob?.isActive != true) {
                    val wakeEpoch = chatSessionEpoch.get()
                    typingColdWakeJob = viewModelScope.launch {
                        delay(TYPING_COLD_WAKE_DEBOUNCE_MS)
                        if (!isActive || chatSessionEpoch.get() != wakeEpoch || !uiForeground.value) return@launch
                        if (userRequestedEngineStop.get() || engineStartOrRunning.get()) return@launch
                        val cur = _ui.value
                        if (cur.telemetry.running || cur.isGenerating || cur.isImageHandoffActive || !cur.typingPrewarmEnabled) {
                            return@launch
                        }
                        if (!isDeviceBatteryThermalReadyForColdWakeIo()) return@launch
                        if (!uiForeground.value || userRequestedEngineStop.get() || engineStartOrRunning.get()) return@launch
                        autoStartColdEngineIfReady()
                    }
                }
                prewarmController.onDraftChangedDeferred(eligible = false, buildSnapshot = null)
                typingStartPrewarmer.onTypingChangedDeferred(eligible = false, buildSnapshot = null)
                return
            }

            if (
                !isForeground ||
                !s.typingPrewarmEnabled ||
                s.endpointMode != EndpointMode.LOCAL_NPU ||
                !s.telemetry.running ||
                !s.telemetry.modelLoaded ||
                s.isGenerating ||
                trimmedLen < TypingStartPrefixPrewarmPolicy.DEFAULT_MIN_CHARS
            ) {
                if (trimmedLen < TypingStartPrefixPrewarmPolicy.DEFAULT_MIN_CHARS) {
                    typingColdWakeJob?.cancel()
                    typingColdWakeJob = null
                }
                prewarmController.onDraftChangedDeferred(eligible = false, buildSnapshot = null)
                typingStartPrewarmer.onTypingChangedDeferred(eligible = false, buildSnapshot = null)
                return
            }

            val fullDraftEligible = TypingPrewarmPolicy.shouldTrigger(
                enabled = s.typingPrewarmEnabled,
                endpointMode = s.endpointMode,
                engineRunning = s.telemetry.running,
                modelLoaded = s.telemetry.modelLoaded,
                isGenerating = s.isGenerating,
                hasPendingMedia = s.pendingAttachments.isNotEmpty(),
                draftText = draftText,
            )
            if (!fullDraftEligible) {
                prewarmController.onDraftChangedDeferred(eligible = false, buildSnapshot = null)
                if (typingStartPrewarmer.remainingCooldownMs() > 0L || typingStartPrewarmer.isDispatchInFlight) {
                    return
                }
            }

            val launchEpoch = chatSessionEpoch.get()
            if (fullDraftEligible) {
                typingStartPrewarmer.cancelActive()
                typingPrewarmPrepJob?.cancel()
                typingPrewarmPrepJob = null
                prewarmController.onDraftChangedDeferred(eligible = true) {
                    buildDeferredTypingPrewarmSnapshot(
                        expectedEpoch = launchEpoch,
                        expectedDraftText = draftText,
                        includeZoneBMemory = true,
                    )
                }
            } else {
                typingPrewarmPrepJob?.cancel()
                typingPrewarmPrepJob = null
                prewarmController.onDraftChangedDeferred(eligible = false, buildSnapshot = null)
                typingStartPrewarmer.onTypingChangedDeferred(eligible = true) {
                    buildDeferredTypingPrewarmSnapshot(
                        expectedEpoch = launchEpoch,
                        expectedDraftText = draftText,
                        includeZoneBMemory = false,
                    )
                }
            }
        }
    }

    /**
     * Off-Main (`Dispatchers.Default` / `Dispatchers.IO`) prewarm snapshot builder invoked strictly
     * AFTER the typing debounce window expires (`[P0-2]`): runs history compaction and optional
     * Zone-B memory retrieval off the Main UI thread so rapid IME typing never stutters.
     */
    internal suspend fun buildDeferredTypingPrewarmSnapshot(
        expectedEpoch: Long,
        expectedDraftText: String,
        includeZoneBMemory: Boolean,
    ): TypingPrewarmSnapshot? {
        return with(vm) {
            if (chatSessionEpoch.get() != expectedEpoch || !uiForeground.value) return null
            val cur = _ui.value
            if (
                cur.isGenerating ||
                !cur.typingPrewarmEnabled ||
                cur.endpointMode != EndpointMode.LOCAL_NPU ||
                !cur.telemetry.running ||
                !cur.telemetry.modelLoaded ||
                cur.composerText != expectedDraftText
            ) {
                return null
            }
            val effectiveMemorySnapshot = when {
                cur.isIncognito || !cur.memoryEnabled -> ""
                cur.activeMemorySnapshot.isNotBlank() -> cur.activeMemorySnapshot
                cur.messages.isEmpty() -> MemoryPromptComposer.buildSessionCoreSnapshot(cur.memories).text
                else -> ""
            }
            val compactable = cur.messages
                .takeWhile { !it.redacted && it.attachments.isEmpty() && it.mediaRefs.isEmpty() }
                .map {
                    ConversationCompactor.CompactableMessage(
                        seq = it.seq,
                        role = it.role,
                        content = it.content,
                        redacted = it.redacted,
                        recalledContext = if (cur.isIncognito) {
                            DocumentPromptComposer.stripMemoryContextForIncognito(it.recalledContext)
                        } else {
                            it.recalledContext
                        },
                    )
                }
            val prewarmDirective = Personalization.composeSystemDirective(
                style = cur.responseStyle,
                customInstructions = cur.customInstructions,
                memorySnapshot = effectiveMemorySnapshot,
                rsiDirective = cur.rsiPreset.systemDirective,
            )
            val wireMsgs = ConversationCompactor.buildCompactedWireMessages(
                allMessages = compactable,
                compactedSummary = cur.compactedSummary,
                compactedUpToSeq = cur.compactedUpToSeq,
                rsiDirective = prewarmDirective,
                maxContextTokens = cur.contextMaxTokens,
            )
            val prewarmDraftText = if (includeZoneBMemory && !cur.isIncognito && cur.memoryEnabled && cur.memories.isNotEmpty()) {
                val alreadyInjected = MemoryPromptComposer.collectAlreadyInjectedNormalizedBullets(
                    memorySnapshot = effectiveMemorySnapshot,
                    priorRecalledContexts = cur.messages.map { it.recalledContext },
                )
                val hits = withContext(Dispatchers.IO) {
                    runCatching {
                        memoryRepo.retrieveRelevant(
                            query = expectedDraftText,
                            excludeNormalizedContents = alreadyInjected,
                            limit = MemoryPromptComposer.MAX_ZONE_B_ITEMS,
                        )
                    }.getOrDefault(emptyList())
                }
                if (chatSessionEpoch.get() != expectedEpoch) return null
                val latest = _ui.value
                if (latest.isGenerating || latest.isIncognito || latest.composerText != expectedDraftText) return null
                val zoneB = MemoryPromptComposer.buildTurnRecalledContext(hits)
                if (zoneB.blockText.isNotBlank()) "${zoneB.blockText}\n\n$expectedDraftText" else expectedDraftText
            } else {
                expectedDraftText
            }
            val latestSnap = _ui.value
            if (chatSessionEpoch.get() != expectedEpoch || latestSnap.isGenerating || latestSnap.composerText != expectedDraftText) {
                return null
            }
            return TypingPrewarmSnapshot(
                port = latestSnap.port,
                apiKey = effectiveLocalServiceApiKey(latestSnap),
                messages = wireMsgs,
                draftText = prewarmDraftText,
                reasoningEffort = latestSnap.thinkingMode.wireEffort,
            )
        }
    }

    internal fun cancelTypingPrewarm(resetFingerprint: Boolean = false) {
        with(vm) {
            typingColdWakeJob?.cancel()
            typingColdWakeJob = null
            typingPrewarmPrepJob?.cancel()
            typingPrewarmPrepJob = null
            prewarmController.cancelActive(resetFingerprint = resetFingerprint)
            typingStartPrewarmer.cancelActive(resetRateLimit = false)
        }
    }

    internal fun setEndpointMode(mode: EndpointMode) {
        with(vm) {
            if (mode != EndpointMode.LOCAL_NPU) {
                cancelTypingPrewarm(resetFingerprint = true)
            }
            prefs.endpointModeName = mode.name
            _ui.update { it.copy(endpointMode = mode, engineStatusBanner = "") }
        }
    }

    internal fun enterPreviewDemoMode() {
        with(vm) {
            setEndpointMode(EndpointMode.DEMO_REPLAY)
            val banner = stringsForLanguage(resolveIsArabic(_ui.value.appLanguage)).bannerPreviewDemoActive
            _ui.update {
                it.copy(
                    composerText = "",
                    composerExternalVersion = it.composerExternalVersion + 1L,
                    engineStatusBanner = banner,
                )
            }
        }
    }

    internal fun setCustomEndpoint(url: String, apiKey: String) {
        with(vm) {
            userMutatedCustomEndpointKey.set(true)
            prefs.customEndpointUrl = url
            prefs.customEndpointApiKey = apiKey
            _ui.update { it.copy(customEndpointUrl = url.trim(), customEndpointApiKey = apiKey.trim()) }
        }
    }

    internal fun setKeepEngineLoaded(enabled: Boolean) {
        with(vm) {
            prefs.keepEngineLoaded = enabled
            _ui.update { it.copy(keepEngineLoaded = enabled) }
        }
    }

    internal fun setMaxContext(tokens: Int) {
        with(vm) {
            val clamped = HarmonyPreferences.clampMaxContext(tokens)
            prefs.maxContext = clamped
            _ui.update { cur ->
                cur.copy(
                    contextMaxTokens = clamped,
                    showContextWarning = cur.contextUsedTokens >= (clamped * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                )
            }
        }
    }

    internal fun applyMaxContextAndRestart(tokens: Int) {
        with(vm) {
            setMaxContext(tokens)
            applyEngineSettingsAndRestart()
        }
    }

    internal fun applyEngineSettingsAndRestart() {
        with(vm) {
            if (_ui.value.telemetry.running && !_ui.value.telemetry.attachedExternal) {
                viewModelScope.launch {
                    stopEngine()
                    delay(600L)
                    startEngine()
                }
            }
        }
    }

    internal fun setSwiftOverlayEnabled(enabled: Boolean) {
        with(vm) {
            prefs.swiftOverlayEnabled = enabled
            _ui.update { cur -> withDerivedEngineState(cur.copy(swiftOverlayEnabled = enabled)) }
        }
    }

    internal fun setRsiPreset(preset: RsiPreset) {
        with(vm) {
            prefs.rsiPresetName = preset.name
            _ui.update { it.copy(rsiPreset = preset) }
        }
    }

    internal fun dismissV4MigrationBanner() {
        with(vm) {
            prefs.v4MigrationDismissed = true
            _ui.update { cur -> withDerivedEngineState(cur) }
        }
    }

    internal fun setPrefixCacheRamSlots(slots: Int) {
        with(vm) {
            val clamped = HarmonyPreferences.clampPrefixCacheRamSlots(slots)
            prefs.prefixCacheRamSlots = clamped
            _ui.update { cur -> withDerivedEngineState(cur.copy(prefixCacheRamSlots = clamped)) }
        }
    }

    internal fun setMoeTopK(topK: Int) {
        with(vm) {
            val effective = HarmonyPreferences.resolveEffectiveMoeTopK(topK, _ui.value.memTotalMb)
            prefs.moeTopK = effective
            _ui.update { it.copy(moeTopK = effective) }
        }
    }

    internal fun setPrefillGpuShare(pct: Int) {
        with(vm) {
            val clamped = HarmonyPreferences.clampPrefillGpuShare(pct)
            prefs.prefillGpuShare = clamped
            _ui.update { it.copy(prefillGpuShare = clamped) }
        }
    }

    internal fun setDraftAdaptiveEnabled(enabled: Boolean) {
        with(vm) {
            prefs.draftAdaptiveEnabled = enabled
            _ui.update { it.copy(draftAdaptiveEnabled = enabled) }
        }
    }

    internal fun setDraftTreeEnabled(enabled: Boolean) {
        with(vm) {
            prefs.draftTreeEnabled = enabled
            _ui.update { it.copy(draftTreeEnabled = enabled) }
        }
    }

    internal fun setTypingPrewarmEnabled(enabled: Boolean) {
        with(vm) {
            prefs.typingPrewarmEnabled = enabled
            if (!enabled) {
                cancelTypingPrewarm(resetFingerprint = true)
            }
            _ui.update { it.copy(typingPrewarmEnabled = enabled) }
        }
    }

    internal fun setStateCacheEnabled(enabled: Boolean) {
        with(vm) {
            prefs.stateCacheEnabled = enabled
            _ui.update { it.copy(stateCacheEnabled = enabled) }
        }
    }

    internal fun setTwoPassPrefillEnabled(enabled: Boolean) {
        with(vm) {
            prefs.twoPassPrefillEnabled = enabled
            _ui.update { it.copy(twoPassPrefillEnabled = enabled) }
        }
    }

    internal fun setShowPerformanceStats(enabled: Boolean) {
        with(vm) {
            prefs.showPerformanceStats = enabled
            _ui.update { it.copy(showPerformanceStats = enabled) }
        }
    }

    internal fun setV8AutoEffortEnabled(enabled: Boolean) {
        with(vm) {
            prefs.v8AutoEffortEnabled = enabled
            _ui.update { it.copy(v8AutoEffortEnabled = enabled) }
        }
    }

    internal fun setV8NoiseGateEnabled(enabled: Boolean) {
        with(vm) {
            prefs.v8NoiseGateEnabled = enabled
            _ui.update { it.copy(v8NoiseGateEnabled = enabled) }
        }
    }

    internal fun setMoeCacheMode(mode: MoeCacheMode) {
        with(vm) {
            prefs.moeCacheMode = mode
            _ui.update { it.copy(moeCacheMode = mode) }
        }
    }

    internal fun setAceColdMissSkipEnabled(enabled: Boolean) {
        with(vm) {
            prefs.aceColdMissSkipEnabled = enabled
            _ui.update { it.copy(aceColdMissSkipEnabled = enabled) }
            refreshAceGspVerificationStatus()
        }
    }

    internal fun refreshAceGspVerificationStatus() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val activeTrunkGen = _ui.value.selectedModelFile
                    .ifBlank { prefs.selectedModelFile }
                    .takeIf { it.isNotBlank() }
                    ?.let(ModelCatalog::detectGeneration)
                val res = runCatching {
                    repo.verifyAceGspArtifact(prefs.customExternalModelDir, trunkGeneration = activeTrunkGen)
                }.getOrElse {
                    AceGspVerifier.VerificationResult(verified = false, reason = "io_error")
                }
                _ui.update {
                    it.copy(
                        aceGspVerified = res.verified,
                        aceGspStatusReason = res.reason,
                    )
                }
            }
        }
    }

    internal fun importAceGspFromUri(uri: Uri, onComplete: (Boolean, String) -> Unit = { _, _ -> }) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val isArabic = resolveIsArabic(_ui.value.appLanguage)
                val result = runCatching {
                    val maxRead = AceGspVerifier.EXPECTED_FILE_BYTES.toInt() + 1
                    val bytes = appContext.contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        var total = 0
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            total += n
                            if (total > maxRead) {
                                return@use ByteArray(maxRead) // bounded fail-closed on oversized file
                            }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    } ?: return@runCatching AceGspVerifier.VerificationResult(verified = false, reason = "io_error")
                    repo.importVerifiedAceGspBytes(bytes)
                }.getOrElse {
                    AceGspVerifier.VerificationResult(verified = false, reason = "io_error")
                }
                val activeTrunkGen = _ui.value.selectedModelFile
                    .ifBlank { prefs.selectedModelFile }
                    .takeIf { it.isNotBlank() }
                    ?.let(ModelCatalog::detectGeneration)
                val uiStatus = if (result.verified && activeTrunkGen != null) {
                    runCatching {
                        repo.verifyAceGspArtifact(prefs.customExternalModelDir, trunkGeneration = activeTrunkGen)
                    }.getOrDefault(result)
                } else {
                    result
                }
                _ui.update {
                    it.copy(
                        aceGspVerified = uiStatus.verified,
                        aceGspStatusReason = uiStatus.reason,
                    )
                }
                val importedName = File(result.filePath).name.ifBlank { AceGspVerifier.V50_FILENAME }
                val msg = if (result.verified) {
                    if (isArabic) {
                        "تم التحقق من $importedName واستيراده بنجاح (SHA-256 + CRC32)"
                    } else {
                        "Verified & imported $importedName (SHA-256 + CRC32 OK)"
                    }
                } else {
                    if (isArabic) {
                        "فشل التحقق من q4ac_v50_gsp.bin / q4ac_v7_gsp.bin (${result.reason}) — تم الرفض بأمان"
                    } else {
                        "Rejected q4ac_v50_gsp.bin / q4ac_v7_gsp.bin (${result.reason}) — fail-closed"
                    }
                }
                withContext(Dispatchers.Main) {
                    onComplete(result.verified, msg)
                }
            }
        }
    }

    internal fun setHorizonKvRefreshMode(mode: HorizonKvRefreshMode) {
        with(vm) {
            prefs.horizonKvRefreshMode = mode
            _ui.update { it.copy(horizonKvRefreshMode = mode) }
        }
    }

    internal fun setKvAeadEncryptionEnabled(enabled: Boolean) {
        with(vm) {
            prefs.kvAeadEncryptionEnabled = enabled
            val snap = kvAeadShredder.snapshot(aeadEnabled = enabled)
            _ui.update { it.copy(kvAeadEncryptionEnabled = enabled, kvAeadTelemetry = snap) }
        }
    }

    internal fun setStrictFastPathEnabled(enabled: Boolean) {
        with(vm) {
            prefs.strictFastPathEnabled = enabled
            _ui.update { it.copy(strictFastPathEnabled = enabled) }
        }
    }

    /**
     * Dispatches PR `#320` hardware `0 ms` AEAD crypto-shredding (`POST /api/trim` with
     * `shred_aead=true` + `reason`) to any live local `:engine` regardless of the currently
     * selected UI `endpointMode`, rethrowing [CancellationException] cleanly and reporting exact
     * native confirmation status (`shredded` | `aead_disabled` | `http_failed` | `not_running`).
     */
    internal suspend fun notifyRunningLocalEngineCryptoShred(reason: String): Pair<String, Boolean> {
        return with(vm) {
            val snap = _ui.value
            if (!snap.telemetry.running || snap.telemetry.attachedExternal) {
                return "not_running" to false
            }
            val activePort = snap.telemetry.port.takeIf { it in 1024..65535 } ?: snap.port
            if (activePort !in 1024..65535) {
                return "not_running" to false
            }
            val key = snap.apiKey.ifBlank { runCatching { prefs.apiKey }.getOrDefault("") }
            return try {
                val res = api.trimEngineMemory(
                    port = activePort,
                    apiKey = key,
                    level = "critical",
                    shredAead = true,
                    reason = reason,
                )
                when {
                    !res.ok -> "http_failed" to false
                    res.kvAeadShredded -> "shredded" to true
                    else -> "aead_disabled" to false
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                "http_failed" to false
            }
        }
    }

    internal fun triggerManualKvCryptoShred() {
        with(vm) {
            val aeadEnabled = prefs.kvAeadEncryptionEnabled
            viewModelScope.launch(Dispatchers.IO) {
                val shredSnap = kvAeadShredder.shredAndPurgeStateArtifacts(
                    stateDir = null,
                    cacheDir = appContext.cacheDir,
                    purgePersistentSnapshots = false,
                    reason = "manual_dev_shred",
                    rearmFreshSession = true,
                    aeadEnabled = aeadEnabled,
                )
                val (engineStatus, engineConfirmed) = notifyRunningLocalEngineCryptoShred(reason = "manual_dev_shred")
                _ui.update {
                    it.copy(
                        kvAeadTelemetry = shredSnap.copy(
                            nativeEngineSyncStatus = engineStatus,
                            nativeEngineShredConfirmed = engineConfirmed,
                        ),
                    )
                }
            }
        }
    }

    internal fun refreshRuntimeComplianceCheck() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val snap = runCatching {
                    Android16RuntimeComplianceProbe.probeRuntime(
                        context = appContext,
                        isPlayFlavor = !BuildConfig.ALLOW_SIDELOAD_EXTERNAL_STORAGE,
                    )
                }.getOrNull()
                if (snap != null) {
                    _ui.update { it.copy(runtimeCompliance = snap) }
                }
            }
        }
    }

    internal fun cancelActiveLeaseJobForSessionChange() {
        with(vm) {
            val job = activeLeaseJob
            activeLeaseJob = null
            if (job != null) {
                leaseScheduler.cancelActiveRun()
                job.cancel()
            }
            pendingEphemeralBatch = null
        }
    }

    internal suspend fun awaitEngineStopped(timeoutMs: Long = 8_500L): Boolean {
        return with(vm) {
            val cur = _ui.value
            if (!cur.telemetry.running && !engineStartOrRunning.get()) return true
            if (cur.telemetry.attachedExternal) return false
            withContext(Dispatchers.Main) { stopEngine() }
            val deadlineMs = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(500L)
            while (SystemClock.elapsedRealtime() < deadlineMs) {
                val st = _ui.value
                if (!st.telemetry.running && !engineStartOrRunning.get()) {
                    return true
                }
                delay(100L)
            }
            !_ui.value.telemetry.running && !engineStartOrRunning.get()
        }
    }

    internal fun clearSessionCache() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val cur = _ui.value
                if (cur.telemetry.running && cur.telemetry.attachedExternal) {
                    val msg = "Stop the external daemon first before clearing session cache."
                    _ui.update { it.copy(verifyBanner = msg, engineStatusBanner = msg) }
                    return@launch
                }
                if (cur.telemetry.running || engineStartOrRunning.get()) {
                    awaitEngineStopped()
                }
                val (count, freed) = repo.clearSessionCache(prefs)
                val mb = freed / (1024.0 * 1024.0)
                val msg = if (count > 0) {
                    String.format("Cleared %d session cache file(s), reclaimed %.1f MiB.", count, mb)
                } else {
                    "Session cache is already empty."
                }
                _ui.update { it.copy(verifyBanner = msg, engineStatusBanner = msg) }
                refreshLocalModels()
            }
        }
    }

    internal fun clearPrefixCache() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val cur = _ui.value
                if (cur.telemetry.running && cur.telemetry.attachedExternal) {
                    val msg = "Stop the external daemon first before clearing prefix_cache."
                    _ui.update { it.copy(verifyBanner = msg, engineStatusBanner = msg) }
                    return@launch
                }
                if (cur.telemetry.running || engineStartOrRunning.get()) {
                    awaitEngineStopped()
                }
                val (count, freed) = repo.clearPrefixCache(prefs)
                val mb = freed / (1024.0 * 1024.0)
                val msg = if (count > 0) {
                    String.format("Cleared %d prefix cache file(s), reclaimed %.1f MiB.", count, mb)
                } else {
                    "Prefix cache is already empty."
                }
                _ui.update { it.copy(verifyBanner = msg, engineStatusBanner = msg) }
                refreshLocalModels()
            }
        }
    }

    internal fun autoStartColdEngineIfReady() {
        with(vm) {
            val s = _ui.value
            if (s.endpointMode != EndpointMode.LOCAL_NPU || s.telemetry.running) return
            val hasActiveCustom = s.activeCustomProfileId.isNotBlank() &&
                s.customProfiles.any { it.id == s.activeCustomProfileId && it.isTrunkAvailable(s.persistedSafReadUris) }
            val hasTrunk = hasActiveCustom || s.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
            if (hasTrunk) {
                startEngine()
            }
        }
    }

    internal fun readBatteryInfo(): Pair<Int, Boolean> {
        return with(vm) {
            return runCatching {
                val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
                val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val pct = if (level >= 0) (level * 100) / scale else 100
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                pct to charging
            }.getOrDefault(100 to false)
        }
    }

    internal fun readCurrentThermalStatus(): Int {
        return with(vm) {
            return runCatching {
                val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        }
    }

    internal fun startEngine(isAutoRebind: Boolean = false) {
        with(vm) {
            userRequestedEngineStop.set(false)
            if (!isAutoRebind) {
                engineAutoRebindJob?.cancel()
                engineRebindPolicy.reset()
            }
            var key = prefs.apiKey
            if ((prefs.localApiServerEnabled || prefs.lanEnabled) && !LocalApiServerConfig.isValidBearerToken(key)) {
                key = LocalApiServerConfig.generateBearerToken256()
                prefs.apiKey = key
                _ui.update { it.copy(apiKey = key) }
            }
            val localApiCfg = LocalApiServerConfig(
                enabled = prefs.localApiServerEnabled,
                lanAccessEnabled = prefs.localApiLanAccess,
                port = prefs.port,
                bearerToken = key,
            )
            val err = LocalApiServerConfig.validateForStart(localApiCfg)
                ?: HarmonyPreferences.validateBindConfig(localApiCfg.effectiveBindHost, localApiCfg.effectiveServiceApiKey)
            if (err != null) {
                _ui.update { it.copy(engineStatusBanner = err) }
                return
            }
            val curSnap = _ui.value
            val hasCoreTrunk = hasInstalledCoreTrunk(curSnap)
            if (curSnap.localFilesLoaded && !hasCoreTrunk) {
                val missingMsg = if (resolveIsArabic(curSnap.appLanguage)) {
                    "النموذج الأساسي غير مثبّت بعد — افتح النماذج والتخزين لتحميل Qwen4 أولاً."
                } else {
                    "Core Qwen4 model not downloaded yet — open Models & Storage to download before starting the local engine."
                }
                _ui.update { it.copy(engineStatusBanner = missingMsg) }
                return
            }
            engineStartOrRunning.set(true)
            if (!isAutoRebind) {
                _ui.update {
                    it.copy(
                        engineStatusBanner = stringsForLanguage(resolveIsArabic(it.appLanguage))
                            .bannerStartingIsolatedEngine,
                    )
                }
            }
            val myStartSeq = engineStartSeq.incrementAndGet()
            engineStartLaunchJob?.cancel()
            engineStartLaunchJob = viewModelScope.launch(Dispatchers.IO) {
                // Release hybrid HMX OCR session before starting :engine so Hexagon VTCM is free (#154 [APK-2]).
                runCatching { WaraqaOcrService.releaseHmxIfActive() }
                if (userRequestedEngineStop.get() || engineStartSeq.get() != myStartSeq) return@launch
                val cfg = repo.buildStartConfig(prefs)
                val startIntent = HarmonyEngineService.buildStartIntent(appContext, cfg).apply {
                    putExtra(HarmonyEngineService.EXTRA_API_HUB_KEEP_AWAKE, prefs.apiHubKeepAwake)
                }
                withContext(Dispatchers.Main) {
                    if (userRequestedEngineStop.get() || engineStartSeq.get() != myStartSeq) return@withContext
                    runCatching {
                        ContextCompat.startForegroundService(appContext, startIntent)
                        bindToEngineServiceIfNeeded()
                    }.onFailure { launchErr ->
                        engineStartOrRunning.set(false)
                        _ui.update {
                            it.copy(
                                engineStatusBanner = launchErr.message
                                    ?: "Unable to launch engine in background — return to Harmony and tap Start.",
                            )
                        }
                    }
                }
            }
        }
    }

    internal fun stopEngine() {
        with(vm) {
            userRequestedEngineStop.set(true)
            engineStartSeq.incrementAndGet()
            engineStartLaunchJob?.cancel()
            engineStartLaunchJob = null
            engineStartOrRunning.set(false)
            engineAutoRebindJob?.cancel()
            engineRebindPolicy.reset()
            unbindEngineServiceSafely()
            cancelTypingPrewarm(resetFingerprint = true)
            val stopSent = runCatching {
                appContext.startService(HarmonyEngineService.buildStopIntent(appContext)) != null
            }.getOrDefault(false)
            if (!stopSent) {
                runCatching {
                    appContext.stopService(Intent(appContext, HarmonyEngineService::class.java))
                }
            }
            _ui.update {
                it.copy(
                    telemetry = it.telemetry.copy(running = false, busy = false, modelLoaded = false),
                    engineStatusBanner = stringsForLanguage(resolveIsArabic(it.appLanguage))
                        .bannerStoppingEngine,
                )
            }
        }
    }

    internal fun setPort(portText: String) {
        with(vm) {
            val parsed = portText.toIntOrNull() ?: return
            if (parsed in 1024..65535) {
                prefs.port = parsed
                com.harmony.qwen4.data.WebResearchEngine.activeEngineLoopbackPort = parsed
                _ui.update { it.copy(port = parsed) }
                reconfigureRunningEngineLocalApi()
            }
        }
    }

    internal fun setLocalApiServerEnabled(enabled: Boolean) {
        with(vm) {
            userMutatedApiKey.set(true)
            if (enabled) {
                var key = prefs.apiKey
                if (!LocalApiServerConfig.isValidBearerToken(key)) {
                    key = LocalApiServerConfig.generateBearerToken256()
                    prefs.apiKey = key
                }
                prefs.localApiServerEnabled = true
                _ui.update { it.copy(localApiServerEnabled = true, apiKey = key) }
                refreshLanIpAddress()
            } else {
                prefs.localApiServerEnabled = false
                prefs.localApiLanAccess = false
                _ui.update { it.copy(localApiServerEnabled = false, lanEnabled = false) }
            }
            reconfigureRunningEngineLocalApi()
        }
    }

    internal fun setLanEnabled(enabled: Boolean) {
        with(vm) {
            if (enabled && !ApiHubConfig.hasLocalNetworkPermission(appContext)) {
                val isAr = resolveIsArabic(_ui.value.appLanguage)
                _ui.update {
                    it.copy(
                        engineStatusBanner = if (isAr) {
                            "يتطلب الوصول عبر الشبكة المحلية إذن الشبكة المحلية في إعدادات النظام."
                        } else {
                            "Local Network permission is required to enable LAN access on this Android version."
                        },
                    )
                }
                return
            }
            userMutatedApiKey.set(true)
            var key = prefs.apiKey
            if (enabled && !LocalApiServerConfig.isValidBearerToken(key)) {
                key = LocalApiServerConfig.generateBearerToken256()
                prefs.apiKey = key
            }
            if (enabled && !prefs.localApiServerEnabled) {
                prefs.localApiServerEnabled = true
            }
            prefs.localApiLanAccess = enabled
            _ui.update {
                it.copy(
                    localApiServerEnabled = if (enabled) true else it.localApiServerEnabled,
                    lanEnabled = enabled,
                    apiKey = key,
                )
            }
            if (enabled) {
                refreshLanIpAddress()
            }
            reconfigureRunningEngineLocalApi()
        }
    }

    internal fun effectiveLocalServiceApiKey(s: HarmonyUiState): String = with(vm) {
        if (s.localApiServerEnabled) s.apiKey.ifEmpty { prefs.apiKey } else ""
    }

    internal fun effectiveLocalBindHost(s: HarmonyUiState): String = with(vm) {
        if (s.localApiServerEnabled && s.lanEnabled) {
        LocalApiServerConfig.LAN_BIND_HOST
        } else {
        LocalApiServerConfig.LOOPBACK_HOST
        }
    }

    internal fun buildLocalApiServerConfig(): LocalApiServerConfig {
        return with(vm) {
            val s = _ui.value
            return LocalApiServerConfig(
                enabled = s.localApiServerEnabled,
                lanAccessEnabled = s.lanEnabled,
                port = s.port,
                bearerToken = s.apiKey,
                lanIpv4 = s.localLanIpv4,
                modelId = s.telemetry.modelProfile.ifBlank { ApiHubConfig.DEFAULT_MODEL_ID },
            )
        }
    }

    internal fun reconfigureRunningEngineLocalApi() {
        with(vm) {
            val s = _ui.value
            val engineActiveOrTransitioning =
                s.telemetry.running || s.isImageHandoffActive || engineStartOrRunning.get()
            if (!engineActiveOrTransitioning || s.telemetry.attachedExternal) return
            val cfg = buildLocalApiServerConfig()
            runCatching {
                appContext.startService(HarmonyEngineService.buildReconfigureLocalApiIntent(appContext, cfg))
            }
        }
    }

    internal fun regenerateApiKey() {
        with(vm) {
            userMutatedApiKey.set(true)
            val fresh = LocalApiServerConfig.generateBearerToken256()
            prefs.apiKey = fresh
            _ui.update { it.copy(apiKey = fresh) }
            reconfigureRunningEngineLocalApi()
        }
    }

    internal fun regenerateEphemeralLanToken() {
        with(vm) {
            userMutatedApiKey.set(true)
            val fresh = LocalApiServerConfig.generateBearerToken256()
            prefs.apiKey = fresh
            _ui.update { it.copy(apiKey = fresh) }
            reconfigureRunningEngineLocalApi()
        }
    }

    internal fun refreshLanIpAddress() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val ip = ApiHubConfig.discoverLocalLanIpv4()
                _ui.update { it.copy(localLanIpv4 = ip) }
            }
        }
    }

    internal fun setApiHubKeepAwake(enabled: Boolean) {
        with(vm) {
            prefs.apiHubKeepAwake = enabled
            _ui.update { it.copy(apiHubKeepAwake = enabled) }
            if (_ui.value.telemetry.running) {
                runCatching {
                    appContext.startService(HarmonyEngineService.buildSetApiHubKeepAwakeIntent(appContext, enabled))
                }
            }
        }
    }

    internal fun clearApiKey() {
        with(vm) {
            val s = _ui.value
            if (prefs.lanEnabled || prefs.localApiServerEnabled || s.lanEnabled || s.localApiServerEnabled) {
                _ui.update {
                    it.copy(
                        engineStatusBanner = stringsForLanguage(resolveIsArabic(it.appLanguage))
                            .bannerDisableApiBeforeClearKey,
                    )
                }
                return
            }
            userMutatedApiKey.set(true)
            prefs.apiKey = ""
            _ui.update { it.copy(apiKey = "") }
            reconfigureRunningEngineLocalApi()
        }
    }

    internal fun buildHermesConfigSnippet(): String {
        return with(vm) {
            val s = _ui.value
            val keyHint = if (s.apiKey.isNotBlank()) s.apiKey else "harmony-local"
            return """
                {
                  "provider": "openai_compatible",
                  "name": "Harmony Qwen4-35B-A3B (On-Device)",
                  "base_url": "http://127.0.0.1:${s.port}/v1",
                  "api_key": "$keyHint",
                  "model": "${s.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" }}"
                }
            """.trimIndent()
        }
    }

    internal fun buildTermuxPythonSnippet(): String {
        return with(vm) {
            val s = _ui.value
            val keyHint = if (s.apiKey.isNotBlank()) s.apiKey else "harmony-local"
            val model = s.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" }
            return """
                # Python OpenAI SDK (Termux / Hermes / DeepConf & local RSI loops)
                # Supports Sticky L0 System-Prompt Prefix Caching (26-71x faster warm TTFT)
                # and OpenAI logprobs=True / top_logprobs=0..5 (0% overhead when False).
                from openai import OpenAI

                client = OpenAI(
                    base_url="http://127.0.0.1:${s.port}/v1",
                    api_key="$keyHint",
                )
                resp = client.chat.completions.create(
                    model="$model",
                    messages=[
                        {"role": "system", "content": "You are a concise on-device coding assistant."},
                        {"role": "user", "content": "Hello from Termux!"},
                    ],
                    logprobs=True,
                    top_logprobs=3,
                    extra_body={"reasoning_effort": "${s.reasoningEffort}"},
                    stream=True,
                )
                for chunk in resp:
                    delta = chunk.choices[0].delta
                    if getattr(delta, "content", None):
                        print(delta.content, end="", flush=True)
            """.trimIndent()
        }
    }

    internal fun currentSiliconFingerprintKey(): String {
        return with(vm) {
            val socModel = runCatching { Build.SOC_MODEL.orEmpty() }.getOrDefault("")
            return SiliconSanityCheck.buildFingerprintKey(
                buildFingerprint = Build.FINGERPRINT.orEmpty(),
                socModel = socModel,
                appVersionCode = BuildConfig.VERSION_CODE.toLong(),
                engineBuildId = engineBuildId,
            )
        }
    }

    internal fun dismissSiliconSanityBanner() {
        with(vm) {
            _ui.update { it.copy(siliconSanityBanner = "") }
        }
    }

    internal fun runSiliconSanityCheck(manual: Boolean = true) {
        with(vm) {
            if (!manual && (_ui.value.isGenerating || streamJob?.isActive == true)) {
                autoSanityInFlight = false
                return
            }
            val prevJob = siliconSanityJob
            autoSanityInFlight = !manual
            siliconSanityJob = viewModelScope.launch(Dispatchers.IO) {
                val myJob = coroutineContext[Job]
                prevJob?.cancelAndJoin()
                ensureActive()
                _ui.update { it.copy(siliconSanityRunning = true) }
                try {
                    val key = currentSiliconFingerprintKey()
                    val s = _ui.value
                    val result = SiliconSanityCheck.run(
                        fingerprintKey = key,
                        manual = manual,
                        generate = {
                            if (!s.telemetry.running) {
                                throw IllegalStateException("Local engine is not running.")
                            }
                            if (!manual && (_ui.value.isGenerating || streamJob?.isActive == true)) {
                                throw IllegalStateException("Deferred while user generation is active.")
                            }
                            val ep = EndpointConfig(
                                mode = EndpointMode.LOCAL_NPU,
                                localPort = s.port,
                                apiKey = effectiveLocalServiceApiKey(s),
                            )
                            val out = StringBuilder()
                            var streamErr: String? = null
                            api.streamChatCompletion(
                                endpoint = ep,
                                model = s.telemetry.modelProfile.ifBlank { ApiHubConfig.DEFAULT_MODEL_ID },
                                messages = listOf(
                                    WireChatMessage("system", SiliconSanityCheck.KAT_SYSTEM_PROMPT),
                                    WireChatMessage("user", SiliconSanityCheck.KAT_USER_PROMPT),
                                ),
                                reasoningEffort = "off",
                                maxTokens = SiliconSanityCheck.KAT_MAX_TOKENS,
                                temperature = 0.0,
                                thinkingBudget = 0,
                            ).collect { ev ->
                                when (ev) {
                                    is ChatStreamEvent.ContentDelta -> out.append(ev.text)
                                    is ChatStreamEvent.Error -> streamErr = ev.message
                                    else -> Unit
                                }
                            }
                            streamErr?.let { throw IllegalStateException(it) }
                            out.toString()
                        },
                    )
                    runCatching { siliconSanityStore.save(result) }
                    if (SiliconSanityCheck.shouldLatchSessionAutoRun(result)) {
                        autoSanityTriggeredThisSession = true
                    }
                    val thermal = readCurrentThermalStatus()
                    _ui.update { cur ->
                        val banner = SiliconSanityCheck.failureBanner(result, resolveIsArabic(cur.appLanguage)).orEmpty()
                        cur.copy(
                            siliconSanityResult = result,
                            siliconSanityRunning = false,
                            siliconSanityBanner = banner,
                            currentThermalStatus = thermal,
                        )
                    }
                } finally {
                    if (siliconSanityJob === myJob) {
                        autoSanityInFlight = false
                        _ui.update { it.copy(siliconSanityRunning = false) }
                    }
                }
            }
        }
    }

    internal fun buildPiiFreeDiagnostics(): String {
        return with(vm) {
            val s = _ui.value
            val thermal = readCurrentThermalStatus()
            val socModel = runCatching { Build.SOC_MODEL.orEmpty() }.getOrDefault("")
            val ramTier = DeviceMemoryTierPolicy.classifyRamTier(s.memTotalMb)
            return DiagnosticsReportBuilder.buildMarkdownReport(
                DiagnosticsSnapshot(
                    appVersionName = BuildConfig.VERSION_NAME,
                    appVersionCode = BuildConfig.VERSION_CODE.toLong(),
                    flavorLabel = BuildConfig.FLAVOR_LABEL,
                    androidApi = Build.VERSION.SDK_INT,
                    androidRelease = Build.VERSION.RELEASE.orEmpty(),
                    buildId = Build.ID.orEmpty(),
                    socModel = socModel,
                    hardware = Build.HARDWARE.orEmpty(),
                    supportedAbis = Build.SUPPORTED_ABIS.toList(),
                    socTierLabel = "${s.socProfile.tier.wire} (${s.socProfile.targetArch ?: "cpu"})",
                    totalRamMb = s.memTotalMb,
                    availRamMb = s.memAvailMb,
                    ramTier = ramTier,
                    thermalStatusCode = thermal,
                    engineBuildId = engineBuildId,
                    engineRunning = s.telemetry.running,
                    engineBackend = s.telemetry.backend,
                    siliconSanity = s.siliconSanityResult,
                    moeCacheMode = s.moeCacheMode,
                    aceColdMissSkipEnabled = s.aceColdMissSkipEnabled,
                    aceGspVerified = s.aceGspVerified,
                    aceGspReason = s.aceGspStatusReason,
                    voiceNpuStatus = s.voiceNpuStatus,
                    voiceAudioBackend = s.audioBackendName,
                    contextMaxTokens = s.contextMaxTokens,
                    flashAdapterKv = s.telemetry.flashAdapterKv,
                    adaptiveSpec = s.telemetry.adaptiveSpec,
                    horizonKvRefreshMode = s.horizonKvRefreshMode,
                    kvAeadTelemetry = s.kvAeadTelemetry,
                    q4Perf = s.telemetry.q4Perf,
                    runtimeCompliance = s.runtimeCompliance,
                    extraNotes = listOf(
                        "PageSize=${s.deviceProbe.pageSize} B, FastRPC=${s.deviceProbe.hasCdsprpc}, i8mm=${s.deviceProbe.hasI8mm}",
                    ),
                ),
            )
        }
    }
}
