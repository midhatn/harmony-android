// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.Application
import android.app.LocaleManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.LocaleList
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.agent.AgentRecoverySettings
import com.harmony.qwen4.agent.AndroidSandboxedWebViewDriver
import com.harmony.qwen4.agent.BatteryAndShutdownCheckpointGuard
import com.harmony.qwen4.agent.CrossDeviceWorkflowEngine
import com.harmony.qwen4.agent.CrossDeviceWorkflowTemplate
import com.harmony.qwen4.agent.CuaExecutionMode
import com.harmony.qwen4.agent.ParallelAgentOrchestrator
import com.harmony.qwen4.agent.PrivacyControlledAgentStateStore
import com.harmony.qwen4.agent.SqliteAgentDatabase
import com.harmony.qwen4.agent.TaskRiskTier
import com.harmony.qwen4.agent.WebViewCuaWorker
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelKitabPreDiacritizer
import com.harmony.qwen4.arabic.TashkeelPaletteChoice
import com.harmony.qwen4.arabic.TashkeelRenderState
import com.harmony.qwen4.data.AndroidFullDuplexAudioDriver
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.ConversationMarkdownExport
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.DocumentChunk
import com.harmony.qwen4.data.DocumentContextFitAdvice
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.InMemoryDocumentChunkIndex
import com.harmony.qwen4.data.LocalLscFusedSearch
import com.harmony.qwen4.data.LscSearchHit
import com.harmony.qwen4.data.LscSourceKind
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryExtractor
import com.harmony.qwen4.data.MemoryPromptComposer
import com.harmony.qwen4.data.MemoryRepository
import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NeuralVoicePreset
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.RsiPreset
import com.harmony.qwen4.data.PrewarmResult
import com.harmony.qwen4.data.LocalApiServerConfig
import com.harmony.qwen4.data.SafWorkspaceInfo
import com.harmony.qwen4.data.SafWorkspaceStore
import com.harmony.qwen4.data.SafeIntentResult
import com.harmony.qwen4.data.SecureKeyVault
import com.harmony.qwen4.data.SpeculativeAttachmentPrewarmer
import com.harmony.qwen4.data.TtsVoiceQualityMode
import com.harmony.qwen4.data.StoredMessage
import com.harmony.qwen4.data.ThemeMode
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.TypingPrewarmController
import com.harmony.qwen4.data.TypingPrewarmSnapshot
import com.harmony.qwen4.data.TypingStartPrefixPrewarmPolicy
import com.harmony.qwen4.data.TypingStartPrefixPrewarmer
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.Android16RuntimeComplianceProbe
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineCapabilities
import com.harmony.qwen4.engine.EngineRebindPolicy
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FastRpcProbeResult
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HarmonyQuickTileService
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.HtpLifecycleGuardService
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.ElasticTrimLevel
import com.harmony.qwen4.engine.KvAeadSessionCryptoShredder
import com.harmony.qwen4.engine.LiveMemorySnapshot
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.engine.MemoryPressureController
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.OemBackgroundGuidance
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.SiliconSanityCheck
import com.harmony.qwen4.engine.SiliconSanityStore
import com.harmony.qwen4.engine.VoiceLeaseDecision
import com.harmony.qwen4.image.ArabicPromptTypographyParser
import com.harmony.qwen4.image.ArabicTypographyPreset
import com.harmony.qwen4.image.ImageEtaStage
import com.harmony.qwen4.image.ImageTimingEstimator
import com.harmony.qwen4.image.RgbPreviewPixelDecoder
import com.harmony.qwen4.mcp.DiscoveredMcpLanService
import com.harmony.qwen4.mcp.KeyVaultMcpSecretStorage
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpAuditLogger
import com.harmony.qwen4.mcp.McpCimdClientMetadata
import com.harmony.qwen4.mcp.McpConfigImportResult
import com.harmony.qwen4.mcp.McpDevicePresetKind
import com.harmony.qwen4.mcp.McpElicitationAction
import com.harmony.qwen4.mcp.McpElicitationRequest
import com.harmony.qwen4.mcp.McpElicitationResponse
import com.harmony.qwen4.mcp.McpLanMdnsDiscovery
import com.harmony.qwen4.mcp.McpNetworkSecurityGuard
import com.harmony.qwen4.mcp.McpOAuthPkceClient
import com.harmony.qwen4.mcp.McpPcControlClient
import com.harmony.qwen4.mcp.McpPolicyProfile
import com.harmony.qwen4.mcp.McpServerConfig
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpStreamableHttpClient
import com.harmony.qwen4.mcp.McpTofuTlsPinStore
import com.harmony.qwen4.mcp.McpTofuVerificationResult
import com.harmony.qwen4.mcp.McpToolApprovalRequest
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ImageModelPack
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelFingerprintCache
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.Q4pcCacheManager
import com.harmony.qwen4.ocr.WaraqaOcrPackChoice
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.ocr.OkHttpQuranTajweedClient
import com.harmony.qwen4.ocr.OkHttpQuranVerifyClient
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.service.HarmonyApprovalNotificationBus
import com.harmony.qwen4.service.HarmonyImageService
import com.harmony.qwen4.service.HarmonyNotificationCenter
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import com.harmony.qwen4.arabic.ArabicProsodyToolset
import com.harmony.qwen4.office.OfficeFormat
import com.harmony.qwen4.studio.PictureToCodePath
import com.harmony.qwen4.studio.PreviewViewportPreset
import com.harmony.qwen4.video.ActiveVideoHandle
import com.harmony.qwen4.video.VideoTimelineFormatter
import com.harmony.qwen4.video.VideoZoomToolset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class HarmonyViewModel(application: Application) : AndroidViewModel(application) {

    // ---- Modular v5.0 Domain Controllers ----
    internal val ocrTashkeelController: HarmonyOcrTashkeelController = HarmonyOcrTashkeelController(this)
    internal val voiceSessionController: HarmonyVoiceSessionController = HarmonyVoiceSessionController(this)
    internal val mcpClientController: HarmonyMcpClientController = HarmonyMcpClientController(this)
    internal val downloadStorageController: HarmonyDownloadStorageController = HarmonyDownloadStorageController(this)
    internal val creativeMediaController: HarmonyCreativeMediaController = HarmonyCreativeMediaController(this)
    internal val memoryHistoryController: HarmonyMemoryHistoryController = HarmonyMemoryHistoryController(this)
    internal val engineLifecycleController: HarmonyEngineLifecycleController = HarmonyEngineLifecycleController(this)
    internal val chatGenerationController: HarmonyChatGenerationController = HarmonyChatGenerationController(this)

    internal val appContext = application.applicationContext

    internal val prefs = HarmonyPreferences(appContext)

    internal val keyVault = SecureKeyVault(appContext)

    internal val mcpServerStore = McpServerStore(appContext, keyVault)

    internal val mcpTofuPinStore = McpTofuTlsPinStore(KeyVaultMcpSecretStorage(keyVault))

    internal val mcpAuditLogger = McpAuditLogger(File(appContext.filesDir, McpAuditLogger.AUDIT_FILENAME))

    internal val mcpHttpClient = McpStreamableHttpClient(tofuPinStore = mcpTofuPinStore)

    internal val mcpOAuthClient = McpOAuthPkceClient(tofuPinStore = mcpTofuPinStore)

    internal val mcpPcControlClientLazy = lazy {
        McpPcControlClient(tofuPinStore = mcpTofuPinStore)
    }

    internal val mcpPcControlClient: McpPcControlClient
        get() = mcpPcControlClientLazy.value

    internal val mcpLanDiscoveryLazy = lazy { McpLanMdnsDiscovery(appContext) }

    internal val mcpLanDiscovery: McpLanMdnsDiscovery
        get() = mcpLanDiscoveryLazy.value

    internal val pcControlCalls = java.util.concurrent.ConcurrentHashMap<String, okhttp3.Call>()

    internal val mcpToolBridge = McpToolBridge(
        store = mcpServerStore,
        client = mcpHttpClient,
        oauthClient = mcpOAuthClient,
        auditLogger = mcpAuditLogger,
        outputSpillStoreProvider = { if (incognitoActiveFlag.get()) incognitoDocIndex else historyStore },
    )

    internal val incognitoActiveFlag = java.util.concurrent.atomic.AtomicBoolean(false)

    internal val recoveryCheckpointFile = File(appContext.filesDir, AgentRecoverySettings.RECOVERY_CHECKPOINT_FILENAME)

    internal val agentDb = SqliteAgentDatabase(appContext)

    internal val privacyAgentStore = PrivacyControlledAgentStateStore(
        persistentStore = agentDb,
        initialRecoveryEnabled = prefs.agentRestartRecoveryEnabled,
        isIncognitoProvider = { incognitoActiveFlag.get() },
        recoveryCheckpointFile = recoveryCheckpointFile,
    )

    internal val safWorkspaceStore = SafWorkspaceStore(appContext)

    internal val agentWorkspaceUndoStore = com.harmony.qwen4.data.AgentWorkspaceUndoStore.defaultForContext(appContext)

    internal val modelFingerprintCache: ModelFingerprintCache by lazy {
        ModelFingerprintCache(File(appContext.filesDir, "model_sha256_cache.json"))
    }

    internal val imageTimingEstimator: ImageTimingEstimator by lazy {
        ImageTimingEstimator(File(appContext.filesDir, "image_timing_profiles.json"))
    }

    internal val memoryPressureController = MemoryPressureController(
        scope = viewModelScope,
        onExecuteElasticTrim = { level, _ ->
            executeElasticTrim(level)
        },
    )

    internal val webViewCuaWorker = WebViewCuaWorker(AndroidSandboxedWebViewDriver(appContext))

    internal val parallelOrchestrator = ParallelAgentOrchestrator(
        store = privacyAgentStore,
        mcpToolBridge = mcpToolBridge,
        webViewWorker = webViewCuaWorker,
        initialRecoveryEnabled = prefs.agentRestartRecoveryEnabled,
        isIncognitoProvider = { incognitoActiveFlag.get() },
        recoveryCheckpointFile = recoveryCheckpointFile,
    )

    internal val batteryShutdownGuard = BatteryAndShutdownCheckpointGuard(
        isRecoveryEnabled = { prefs.agentRestartRecoveryEnabled },
        isIncognito = { incognitoActiveFlag.get() },
        onFlushCheckpoints = { reason ->
            val partial = _ui.value.messages.lastOrNull { it.role == "assistant" }?.content.orEmpty()
            parallelOrchestrator.flushActiveCheckpoints(reason = reason, partialAssistantOutput = partial)
        },
        onPauseActiveLanes = { reason ->
            val partial = _ui.value.messages.lastOrNull { it.role == "assistant" }?.content.orEmpty()
            parallelOrchestrator.pauseActiveAgentsForBatteryOrShutdown(reason = reason, partialAssistantOutput = partial)
        },
        onFlushKvSessionCheckpoint = {
            memoryPressureController.triggerImageHandoffElasticTrim()
        },
        onSuspendHeavyInference = {
            streamJob?.cancel()
            activeLeaseJob?.cancel()
            if (_ui.value.telemetry.running && !_ui.value.telemetry.attachedExternal) {
                userRequestedEngineStop.set(true)
                engineStartOrRunning.set(false)
                unbindEngineServiceSafely()
                val stopSent = runCatching {
                    appContext.startService(HarmonyEngineService.buildStopIntent(appContext)) != null
                }.getOrDefault(false)
                if (!stopSent) {
                    runCatching { appContext.stopService(Intent(appContext, HarmonyEngineService::class.java)) }
                }
            }
        },
    )

    internal val mcpApprovalQueueLock = Any()

    internal val pendingMcpApprovals = ArrayDeque<PendingMcpApprovalEntry>()

    internal val mcpElicitationQueueLock = Any()

    internal val pendingMcpElicitations = ArrayDeque<PendingMcpElicitationEntry>()

    internal val lastLiveStorageRefreshMs = AtomicLong(0L)

    internal val engineStartOrRunning = AtomicBoolean(false)

    internal val userRequestedEngineStop = AtomicBoolean(false)

    internal val engineBound = AtomicBoolean(false)

    internal val engineRebindPolicy = EngineRebindPolicy()

    internal var engineAutoRebindJob: Job? = null
    @Volatile

    internal var boundEngineBinder: IBinder? = null

    internal val chatSessionEpoch = AtomicLong(0L)

    internal var pendingSendPrepJob: Job? = null

    internal val userMutatedApiKey = AtomicBoolean(false)

    internal val userMutatedCustomEndpointKey = AtomicBoolean(false)

    internal val userMutatedMcpServers = AtomicBoolean(false)

    internal val userMutatedSafWorkspace = AtomicBoolean(false)

    internal var voiceNotePlaybackJob: Job? = null

    internal val repo = ModelRepository(appContext)

    internal val api = HarmonyApiClient()

    internal val historyStore = ChatHistoryStore(appContext).apply {
        onConversationDeleted = { deletedConvId ->
            runCatching { Q4pcCacheManager.deleteConversationSnapshots(repo.stateCacheDir, deletedConvId) }
            runCatching { localLscSearch.deleteByConversationId(deletedConvId) }
        }
        onAllConversationsCleared = {
            runCatching { Q4pcCacheManager.clearAllSnapshots(repo.stateCacheDir) }
        }
    }

    internal val memoryRepo = MemoryRepository(historyStore)

    internal val incognitoDocIndex = InMemoryDocumentChunkIndex()

    internal val kvAeadShredder = KvAeadSessionCryptoShredder()

    internal val flagStoreFile = File(appContext.filesDir, "ai_flag_reports.json")

    internal var memoryReflectionJob: Job? = null
    @Volatile

    internal var turnsSinceLastReflection: Int = MemoryExtractor.TIER2_MIN_TURN_COOLDOWN

    internal val memoryFeedbackSeq = AtomicLong(0L)
    @Volatile

    internal var cachedTavilyApiKey: String = ""

    internal val ttsController = OfflineTtsController(
        context = appContext,
        onStateChanged = { speakingId ->
            _ui.update { it.copy(speakingMessageId = speakingId) }
            if (speakingId == null && _ui.value.isLiveVoiceActive) {
                val fbEp = activeSystemTtsFallbackEpoch.getAndSet(-1L)
                if (_ui.value.fullDuplexSnapshot.usingFullDuplex && fbEp > 0L) {
                    fullDuplexSession.onExternalSystemTtsDrained(fbEp)
                }
            }
        },
        onAllSpoken = {
            if (_ui.value.isLiveVoiceActive) {
                val fbEp = activeSystemTtsFallbackEpoch.getAndSet(-1L)
                if (_ui.value.fullDuplexSnapshot.usingFullDuplex && fbEp > 0L) {
                    fullDuplexSession.onExternalSystemTtsDrained(fbEp)
                }
                _ui.update { it.copy(liveSpeechDoneNonce = it.liveSpeechDoneNonce + 1) }
            }
        },
    ).apply {
        setSpeechRate(prefs.ttsSpeechRate)
    }

    internal val offlineAudioOrchestrator = OfflineAudioOrchestrator.createDefault(appContext)

    internal val localLscSearch = LocalLscFusedSearch(File(appContext.noBackupFilesDir, "harmony_lsc.log"))

    internal val fullDuplexDriver = AndroidFullDuplexAudioDriver(appContext)
    @Volatile

    internal var activeFullDuplexTurnEpoch: Long = 0L

    internal val activeSystemTtsFallbackEpoch = AtomicLong(-1L)

    internal val activeFullDuplexTtsLease = AtomicReference<Pair<Long, VoiceLeaseDecision>?>(null)

    internal val activeFullDuplexAsrLease = AtomicReference<VoiceLeaseDecision?>(null)

    internal var fullDuplexWarmupJob: Job? = null

    internal val fullDuplexSession: FullDuplexVoiceSession = FullDuplexVoiceSession(
        playbackSink = fullDuplexDriver,
        audioHandleLease = offlineAudioOrchestrator,
        deferListeningOnSystemTtsFallback = true,
        asrExecutor = { task ->
            viewModelScope.launch(Dispatchers.IO) {
                task()
            }
        },
        callbacks = object : FullDuplexTurnCallbacks {
            override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {
                activeSystemTtsFallbackEpoch.set(-1L)
                completeActiveFullDuplexTtsLease()
                viewModelScope.launch(Dispatchers.Main) {
                    ttsController.stop()
                    if (_ui.value.isGenerating) {
                        abortGeneration()
                    }
                    if (interruptedSnippet.isNotBlank()) {
                        _ui.update { it.copy(liveVoiceCaptionAssistant = interruptedSnippet) }
                    }
                }
            }

            override fun onPartialUserTranscript(epoch: Long, partialText: String) {
                val clean = partialText.trim()
                if (clean.isEmpty()) return
                viewModelScope.launch(Dispatchers.Main) {
                    if (_ui.value.isLiveVoiceActive) {
                        _ui.update { it.copy(liveVoiceCaptionUser = clean) }
                    }
                }
            }

            override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                viewModelScope.launch(Dispatchers.Main) {
                    if (!_ui.value.isIncognito) {
                        viewModelScope.launch(Dispatchers.IO) {
                            localLscSearch.append(
                                id = "voice_${epoch}_${System.currentTimeMillis()}",
                                source = LscSourceKind.AUDIO_TRANSCRIPT,
                                conversationId = _ui.value.activeConversationId,
                                text = transcript,
                            )
                        }
                    }
                    val heardArabic = language.equals("ar", ignoreCase = true) ||
                        OfflineTtsController.containsArabicScript(transcript)
                    fullDuplexSession.setLanguageHint(
                        offlineAudioOrchestrator.buildConfiguredAsrLangHint(
                            explicitLangHint = "auto",
                            isArabicUi = _ui.value.appLanguage == AppLanguage.ARABIC,
                            lastTurnWasArabic = heardArabic,
                            verbatim = false,
                            partialIntervalMs = com.harmony.qwen4.data.AsrHotwordPolicy.DEFAULT_PARTIAL_INTERVAL_MS,
                        ),
                    )
                    val priorInterrupt = _ui.value.fullDuplexSnapshot.lastInterruptedContext
                    val contextualPrompt = if (priorInterrupt.isNotBlank()) {
                        "$priorInterrupt\n$transcript"
                    } else {
                        transcript
                    }
                    sendVoiceMessage(contextualPrompt)
                }
            }

            override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {
                if (epoch == fullDuplexSession.currentEpoch && _ui.value.isLiveVoiceActive) {
                    if (activeSystemTtsFallbackEpoch.getAndSet(epoch) != epoch) {
                        ttsController.beginStreamingTurn()
                    }
                    ttsController.enqueueSentence(clauseText)
                }
            }

            override fun onFallbackSystemTtsStreamDone(epoch: Long) {
                if (epoch == fullDuplexSession.currentEpoch && activeSystemTtsFallbackEpoch.get() == epoch) {
                    ttsController.markStreamingTurnComplete()
                } else if (epoch == fullDuplexSession.currentEpoch) {
                    fullDuplexSession.onExternalSystemTtsDrained(epoch)
                }
            }

            override fun onAssistantPlaybackDrained(epoch: Long) {
                completeActiveFullDuplexTtsLease(expectedEpoch = epoch)
            }
        },
    ).apply {
        setSpeechRate(prefs.ttsSpeechRate)
        setQualityMode(TtsVoiceQualityMode.fromWire(prefs.ttsVoiceQualityModeWire))
        setVoicePreset(NeuralVoicePreset.fromId(prefs.neuralVoicePresetId))
    }

    internal val quranTajweedClient = OkHttpQuranTajweedClient()

    internal val quranVerifyClient = OkHttpQuranVerifyClient()

    internal val crossDeviceWorkflowEngine = CrossDeviceWorkflowEngine(parallelOrchestrator)

    internal var neuralTtsJob: Job? = null

    internal var typingPrewarmPrepJob: Job? = null

    internal var typingColdWakeJob: Job? = null

    internal var searchDebounceJob: Job? = null

    internal var draftDebounceJob: Job? = null

    internal var selectConversationJob: Job? = null
    @Volatile

    internal var pendingSelectConversationId: String? = null

    internal val isLoadingEarlierMessages = AtomicBoolean(false)

    internal val loadEarlierMessagesToken = AtomicLong(0L)

    internal var loadEarlierMessagesJob: Job? = null

    internal var lastDeletedSnapshot: Triple<ConversationSummary, List<StoredMessage>, List<DocumentChunk>>? = null

    internal val activeTurnId = AtomicLong(0L)
    // Bounded LRU eviction guard (#336) prevents steerSupersededTurnIds from growing without bound.

    internal val steerSupersededLock = Any()

    internal val steerSupersededTurnIds: LinkedHashSet<Long> = LinkedHashSet(16)

    internal val uiForeground = MutableStateFlow(false)

    internal val _ui = MutableStateFlow(
        run {
            com.harmony.qwen4.data.WebResearchEngine.activeEngineLoopbackPort = prefs.port
            val initMode = ThinkingMode.fromWire(prefs.reasoningEffort)
            val initRamBytes = HardwareCompatibility.readTotalPhysicalRamBytes(appContext)
            val initSoc = DspSkelExtractor.detectFastBuildSocProfile()
            val initCompat = HardwareCompatibility.classify(
                totalRamBytes = initRamBytes,
                socProfile = initSoc,
            )
            HarmonyUiState(
                socProfile = initSoc,
                memTotalMb = if (initRamBytes > 0L) initRamBytes / (1024L * 1024L) else 0L,
                totalPhysicalRamBytes = initRamBytes,
                hardwareCompatibility = initCompat,
                reasoningEffort = initMode.wireEffort,
                thinkingMode = initMode,
                rsiPreset = RsiPreset.fromName(prefs.rsiPresetName),
                visionPreset = VisionPreset.fromName(prefs.visionPresetName),
                hybridArabicVisionGrounding = prefs.hybridArabicVisionGrounding,
                selectedWaraqaOcrPack = WaraqaOcrPackChoice.fromWire(prefs.selectedWaraqaOcrPackWire),
                ocrUthmaniNormalizeEnabled = prefs.ocrUthmaniNormalizeEnabled,
                arabicTypographyHarmonizerEnabled = prefs.arabicTypographyHarmonizerEnabled,
                autoTashkeelMode = AutoTashkeelMode.fromWire(prefs.autoTashkeelModeWire),
                autoTashkeelPalette = TashkeelPaletteChoice.fromWire(prefs.autoTashkeelPaletteWire),
                mingPromptEnhanceEnabled = prefs.mingPromptEnhanceEnabled,
                imageTransparentRgbaEnabled = prefs.imageTransparentRgbaEnabled,
                flux2SnapbackLockEnabled = prefs.flux2SnapbackLockEnabled,
                flux2FacefixEnabled = prefs.flux2FacefixEnabled,
                flux2Stream2SlotEnabled = prefs.flux2Stream2SlotEnabled,
                flux2VaeTiledBpbEnabled = prefs.flux2VaeTiledBpbEnabled,
                flux2VaeTilePx = prefs.flux2VaeTilePx,
                flux2DiffDiffusionEnabled = prefs.flux2DiffDiffusionEnabled,
                flux2Taef2PreviewEnabled = prefs.flux2Taef2PreviewEnabled,
                flux2UpscalerChoice = prefs.flux2UpscalerChoice,
                flux2AutoUpscale4xEnabled = prefs.flux2AutoUpscale4xEnabled,
                contextMaxTokens = prefs.maxContext,
                port = prefs.port,
                localApiServerEnabled = prefs.localApiServerEnabled,
                lanEnabled = prefs.lanEnabled,
                // Deferred to Dispatchers.IO in hydrateDeferredStartupState() so AndroidKeyStore
                // Binder IPCs and secondary SharedPreferences XML reads NEVER block Frame 1!
                apiKey = "",
                apiHubKeepAwake = prefs.apiHubKeepAwake,
                mcpServers = emptyList(),
                keepEngineLoaded = prefs.keepEngineLoaded,
                endpointMode = EndpointMode.fromName(prefs.endpointModeName),
                customEndpointUrl = prefs.customEndpointUrl,
                customEndpointApiKey = "",
                selectedModelFile = prefs.selectedModelFile,
                selectedEngramFile = prefs.selectedEngramFile,
                onboardingDismissed = prefs.onboardingDismissed,
                onboardingEngram = if (prefs.selectedEngramFile.equals(ModelCatalog.ENGRAM_I8_FILENAME, ignoreCase = true)) {
                    EngramChoice.I8_MAX
                } else {
                    EngramChoice.Q4_FAST
                },
                customExternalModelDir = prefs.customExternalModelDir,
                customProfiles = CustomModelProfile.fromJsonArrayString(prefs.customProfilesJson),
                activeCustomProfileId = prefs.activeCustomProfileId,
                swiftOverlayEnabled = prefs.swiftOverlayEnabled,
                prefixCacheRamSlots = prefs.prefixCacheRamSlots,
                moeTopK = prefs.moeTopK,
                prefillGpuShare = prefs.prefillGpuShare,
                draftAdaptiveEnabled = prefs.draftAdaptiveEnabled,
                draftTreeEnabled = prefs.draftTreeEnabled,
                typingPrewarmEnabled = prefs.typingPrewarmEnabled,
                stateCacheEnabled = prefs.stateCacheEnabled,
                selectedImagePackId = prefs.selectedImagePackId,
                twoPassPrefillEnabled = prefs.twoPassPrefillEnabled,
                showPerformanceStats = prefs.showPerformanceStats,
                responseStyle = ResponseStyle.fromName(prefs.responseStyleName),
                customInstructions = prefs.customInstructions,
                ttsSpeechRate = prefs.ttsSpeechRate,
                customSearchEndpoint = prefs.customSearchEndpoint,
                searxngUrl = prefs.searxngUrl,
                jsMarkdownReaderEnabled = prefs.jsMarkdownReaderEnabled,
                webSearchProvider = prefs.webSearchProvider,
                tavilySearchDepth = prefs.tavilySearchDepth,
                serialTeamWebEnabled = prefs.serialTeamWebEnabled,
                cameraConsentAccepted = prefs.cameraConsentAccepted,
                voiceConsentAccepted = prefs.voiceConsentAccepted,
                voiceOnlineFallbackConsented = prefs.voiceOnlineFallbackConsented,
                webResearchConsentAccepted = prefs.webResearchConsentAccepted,
                themeMode = prefs.themeMode,
                appLanguage = prefs.appLanguage,
                disclaimerAccepted = prefs.disclaimerAccepted,
                wifiOnlyDownloads = prefs.wifiOnlyDownloads,
                memoryEnabled = prefs.memoryEnabled,
                memoryAutoLearn = prefs.memoryAutoLearn,
                ignoringBatteryOpt = false,
                oemGuide = OemBackgroundGuidance.forManufacturer(),
                safWorkspace = SafWorkspaceInfo(),
                agentRestartRecoveryEnabled = prefs.agentRestartRecoveryEnabled,
                neuralVoiceTtsEnabled = prefs.neuralVoiceTtsEnabled,
                preferredAsrEngine = prefs.preferredAsrEngine,
                asrWordTimestampsEnabled = prefs.asrWordTimestampsEnabled,
                asrHotwordPreset = prefs.asrHotwordPreset,
                asrCustomHotwords = prefs.asrCustomHotwords,
                audioNoteVerbatimMode = prefs.audioNoteVerbatimMode,
                ttsVoiceQualityMode = TtsVoiceQualityMode.fromWire(prefs.ttsVoiceQualityModeWire),
                neuralVoicePreset = NeuralVoicePreset.fromId(prefs.neuralVoicePresetId),
                fullDuplexMicConsentAccepted = prefs.fullDuplexMicConsentAccepted,
                recordAudioPermissionRequested = prefs.recordAudioPermissionRequested,
                postNotificationsPermissionRequested = prefs.postNotificationsPermissionRequested,
                mediaFriendlyMicMode = prefs.mediaFriendlyMicMode,
                v8AutoEffortEnabled = prefs.v8AutoEffortEnabled,
                v8NoiseGateEnabled = prefs.v8NoiseGateEnabled,
                moeCacheMode = prefs.moeCacheMode,
                aceColdMissSkipEnabled = prefs.aceColdMissSkipEnabled,
                voiceHexagonNpuOffloadEnabled = prefs.voiceHexagonNpuOffloadEnabled,
                horizonKvRefreshMode = prefs.horizonKvRefreshMode,
                kvAeadEncryptionEnabled = prefs.kvAeadEncryptionEnabled,
                strictFastPathEnabled = prefs.strictFastPathEnabled,
                kvAeadTelemetry = kvAeadShredder.snapshot(aeadEnabled = prefs.kvAeadEncryptionEnabled),
            )
        },
    )

    val ui: StateFlow<HarmonyUiState> = _ui.asStateFlow()

    // Dedicated hot streaming StateFlows collected ONLY inside the active streaming ChatMessageCard
    // and opt-in perf HUD, eliminating 41.6 Hz full HarmonyApp / ChatScreen / LazyColumn recompositions ([P0-7]).
    internal val _activeStreamingMessage = MutableStateFlow(ActiveStreamingMessageState())

    val activeStreamingMessage: StateFlow<ActiveStreamingMessageState> = _activeStreamingMessage.asStateFlow()

    internal val _activeStreamingContent = MutableStateFlow("")

    val activeStreamingContent: StateFlow<String> = _activeStreamingContent.asStateFlow()

    internal val _activeStreamingReasoning = MutableStateFlow("")

    val activeStreamingReasoning: StateFlow<String> = _activeStreamingReasoning.asStateFlow()

    internal val _streamingContextUsedTokens = MutableStateFlow<Int?>(null)

    val streamingContextUsedTokens: StateFlow<Int?> = _streamingContextUsedTokens.asStateFlow()

    internal val activeStreamingAssistantSeq = java.util.concurrent.atomic.AtomicInteger(-1)

    internal val _tashkeelRenderState = MutableStateFlow(
        TashkeelRenderState(
            mode = AutoTashkeelMode.fromWire(prefs.autoTashkeelModeWire),
            paletteChoice = TashkeelPaletteChoice.fromWire(prefs.autoTashkeelPaletteWire),
        ),
    )

    val tashkeelRenderState: StateFlow<TashkeelRenderState> = _tashkeelRenderState.asStateFlow()
    @Volatile

    internal var effectiveDarkThemeForTashkeel: Boolean = true

    internal val tashkeelRefreshSeq = java.util.concurrent.atomic.AtomicLong(0L)

    internal var tashkeelRefreshJob: Job? = null

    internal val tashkeelComposeFontCache = ConcurrentHashMap<String, androidx.compose.ui.text.font.FontFamily>()

    internal var streamJob: Job? = null

    internal var pollJob: Job? = null

    internal var startupHydrationJob: Job? = null

    internal var siliconSanityJob: Job? = null

    internal val imagePreviewDecoder = RgbPreviewPixelDecoder()

    internal val imagePreviewSeq = AtomicLong(0L)

    internal var imagePreviewDecodeJob: Job? = null

    internal val siliconSanityStore = SiliconSanityStore(appContext)

    internal val engineBuildId: String by lazy { SiliconSanityCheck.readEngineBuildId(appContext) }
    @Volatile

    internal var autoSanityTriggeredThisSession: Boolean = false
    @Volatile

    internal var autoSanityInFlight: Boolean = false

    internal val attachmentPrewarmer = SpeculativeAttachmentPrewarmer(
        scope = viewModelScope,
        ioDispatcher = Dispatchers.IO,
        maxCacheEntries = SpeculativeAttachmentPrewarmer.DEFAULT_MAX_CACHE_ENTRIES,
    )
    // Keyed strictly by compact 64-char SHA-256 media digest (`buildOcrKeyForMediaRef(ref).keyHash`)
    // — NEVER raw base64 JPEG data URIs — and cleared on every Send / delete / reset.

    internal val pendingAttachmentSourceUris = ConcurrentHashMap<String, String>()

    internal val pendingDocSourceUris = ConcurrentHashMap<String, String>()
    // Session-scoped active video handles keyed by persisted user message ID (never populated for Incognito).

    internal val sessionVideoHandlesByMessageId = ConcurrentHashMap<String, List<ActiveVideoHandle>>()

    internal val preparingSendTurn = AtomicBoolean(false)

    internal val typingStartPrewarmer = TypingStartPrefixPrewarmer(
        scope = viewModelScope,
        debounceMs = TypingStartPrefixPrewarmPolicy.DEFAULT_DEBOUNCE_MS,
        minIntervalMs = TypingStartPrefixPrewarmPolicy.DEFAULT_RATE_LIMIT_MS,
        dispatch = { snap ->
            if (!isDeviceReadyForTypingPrewarmIo()) {
                PrewarmResult(
                    httpCode = 202,
                    status = "skipped",
                    reason = "device_guard",
                    silentSkip = true,
                    dispatched = false,
                )
            } else {
                api.sendPrewarm(
                    port = snap.port,
                    apiKey = snap.apiKey,
                    messages = snap.messages,
                    draftText = snap.draftText,
                    reasoningEffort = snap.reasoningEffort,
                    priority = "typing",
                )
            }
        },
        onResult = { res ->
            if (res.isSuccess && res.warmedTokens > 0) {
                _ui.update { it.copy(lastPrewarmWarmedTokens = res.warmedTokens) }
            }
        },
    )

    internal val prewarmController = TypingPrewarmController(
        scope = viewModelScope,
        debounceMs = HarmonyPreferences.TYPING_PREWARM_DEBOUNCE_MS,
        dispatch = { snap ->
            if (!isDeviceReadyForTypingPrewarmIo()) {
                PrewarmResult(
                    httpCode = 202,
                    status = "skipped",
                    reason = "device_guard",
                    silentSkip = true,
                    dispatched = false,
                )
            } else {
                api.sendPrewarm(
                    port = snap.port,
                    apiKey = snap.apiKey,
                    messages = snap.messages,
                    draftText = snap.draftText,
                    reasoningEffort = snap.reasoningEffort,
                    priority = "typing",
                )
            }
        },
        onResult = { res ->
            if (res.isSuccess) {
                typingStartPrewarmer.markPrewarmedNow()
                if (res.warmedTokens > 0) {
                    _ui.update { it.copy(lastPrewarmWarmedTokens = res.warmedTokens) }
                }
            }
        },
    )

    @Volatile
    internal var pendingEphemeralBatch: PendingEphemeralBatch? = null

    @Volatile
    internal var activeLeaseJob: Job? = null

    @Volatile
    internal var creativeStudioJob: Job? = null

    @Volatile
    internal var pinnedEditImageRef: String? = null

    internal val androidLeaseExecutor = object : HardwareLeaseExecutor {
        // HarmonyEngineService (`:engine` FGS) atomically suspends Qwen4, checks post-suspend `/proc/meminfo`,
        // runs `:image`, verifies PID death, and resumes Qwen4 — never abort on pre-suspend MemAvailable!
        override val defersSuspendAndMemCheckToService: Boolean = true

        override fun readThermalAndBattery() = ImageOrchestrator.readThermalAndBatterySnapshot(appContext)

        override fun readMemAvailableMb(): Long = MemoryGuard.readLiveMemorySnapshot(appContext).effectiveAvailMb

        override fun readTotalPhysicalRamMb(): Long {
            val cachedMb = _ui.value.memTotalMb
            if (cachedMb > 0L) return cachedMb
            return MemoryGuard.readLiveMemorySnapshot(appContext).memTotalMb
        }

        override fun readSwapInfoMb(): Pair<Long, Long> {
            val snap = MemoryGuard.readLiveMemorySnapshot(appContext)
            return snap.swapTotalMb to snap.swapFreeMb
        }

        override fun readLowMemoryFlag(): Boolean =
            MemoryGuard.readLiveMemorySnapshot(appContext).lowMemoryFlag

        override fun readLiveMemorySnapshot(): LiveMemorySnapshot =
            MemoryGuard.readLiveMemorySnapshot(appContext)

        override suspend fun shrinkEngineForLease(reason: String, targetReclaimMb: Long): Boolean {
            val st = _ui.value
            if (st.endpointMode != EndpointMode.LOCAL_NPU || !st.telemetry.running) return false
            val key = effectiveLocalServiceApiKey(st)
            val shrinkRes = api.shrinkEngineElastic(port = st.port, apiKey = key)
            api.trimEngineMemory(port = st.port, apiKey = key, level = "moderate")
            // Return honest shrinkRes.ok so mid-stream 409 engine_busy is never masked by trimRes.ok ([P0-5]).
            return shrinkRes.ok
        }

        override suspend fun reclaimEngineAfterLease(reason: String): Boolean {
            val st = _ui.value
            if (st.endpointMode != EndpointMode.LOCAL_NPU || !st.telemetry.running) return false
            val live = MemoryGuard.readLiveMemorySnapshot(appContext)
            val canRegrow = memoryPressureController.canRegrowElasticCache(
                memTotalMb = live.memTotalMb,
                memAvailMb = live.effectiveAvailMb,
                swapTotalMb = live.swapTotalMb,
                swapFreeMb = live.swapFreeMb,
            )
            if (!canRegrow.allowed) return false
            return api.reclaimEngineElastic(port = st.port, apiKey = effectiveLocalServiceApiKey(st)).ok
        }

        override suspend fun releaseVoiceWeightsForTurnTaking(reason: String) {
            runCatching { offlineAudioOrchestrator.releaseNativeWeightsOnly() }
        }

        // Actual native suspend/resume & PID-death verification are owned by HarmonyEngineService (`:engine` FGS).
        override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true

        override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true

        override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true

        override suspend fun probeEngineHealthForReconcile(): Pair<Boolean, Long> {
            val st = _ui.value
            if (st.endpointMode != EndpointMode.LOCAL_NPU) return true to 0L
            val health = api.fetchHealth(st.port, effectiveLocalServiceApiKey(st)) ?: return false to 0L
            val ok = health.running && (health.ownerEpoch > 0L || health.backend != "stopped")
            return ok to health.ownerEpoch
        }

        override fun deleteMediaRef(mediaRef: String) {
            MediaCache.resolveFullFile(appContext, mediaRef)?.let { runCatching { it.delete() } }
        }

        override suspend fun runLlmStage(
            stage: com.harmony.qwen4.engine.AgentStage.LlmStage,
            messages: List<WireChatMessage>,
            blackboard: PipelineBlackboard,
        ): String {
            val st = _ui.value
            if (st.endpointMode != EndpointMode.LOCAL_NPU) return ""
            val effKey = effectiveLocalServiceApiKey(st)
            // After `:engine` resumes, wait briefly for loopback `/v1/health` if needed (no stale telemetry poll!)
            val healthy = withTimeoutOrNull(4_000L) {
                var ok = false
                repeat(16) {
                    if (api.fetchHealth(st.port, effKey) != null) {
                        ok = true
                        return@repeat
                    }
                    delay(200L)
                }
                ok
            } ?: false
            if (!healthy) return ""

            val sb = StringBuilder()
            var streamError: ChatStreamEvent.Error? = null
            val endpoint = EndpointConfig(
                mode = EndpointMode.LOCAL_NPU,
                localPort = st.port,
                apiKey = effKey,
            )
            val stageThinkingBudget = 0
            val stageReasoningEffort = ThinkingMode.FAST.wireEffort
            api.streamChatCompletion(
                endpoint = endpoint,
                model = st.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" },
                messages = messages,
                reasoningEffort = stageReasoningEffort,
                maxTokens = if (stage.role == com.harmony.qwen4.engine.LlmRole.HTML_DRAFTER) 2048 else 320,
                temperature = if (stage.requiresVision) 0.0 else 0.2,
                thinkingBudget = stageThinkingBudget,
            ).collect { ev ->
                when (ev) {
                    is ChatStreamEvent.ContentDelta -> if (ev.text.isNotEmpty()) sb.append(ev.text)
                    is ChatStreamEvent.Error -> streamError = ev
                    else -> Unit
                }
            }
            val err = streamError
            if (err != null) {
                android.util.Log.w(
                    "HarmonyViewModel",
                    "Lease LLM stage '${stage.stageId}' stream error (http=${err.httpCode}): ${err.message}",
                )
                blackboard.extras["lastLlmStageError"] = err.message
                throw IllegalStateException("LLM stage '${stage.stageId}' failed: ${err.message}")
            }
            return sb.toString()
        }

        override suspend fun runEphemeralImageBatch(
            jobs: List<ImageRenderJob>,
            blackboard: PipelineBlackboard,
            onSlotProgress: (slotIdx: Int, step: Int, totalSteps: Int, previewRgb: ByteArray?, w: Int, h: Int) -> Unit,
        ): List<ImageRenderSlotResult> {
            val installedPacks = ImageModelCatalog.findAllInstalledOfficialPacks(ImageModelCatalog.imageModelsDir(appContext))
            val preferredPackId = (blackboard.extras["preferredImagePackId"] as? String)
                ?.takeIf { it.isNotBlank() }
                ?: prefs.selectedImagePackId
            val thermalSnap = readThermalAndBattery()
            val (pack, _) = ImageModelCatalog.resolveEffectivePackForRun(
                installedPacks = installedPacks,
                preferredPackId = preferredPackId,
                thermalStatus = thermalSnap.thermalStatus,
                memAvailMb = readMemAvailableMb(),
            )
            if (pack == null) {
                return listOf(ImageRenderSlotResult("slot_1", success = false, errorMsg = "Optional Image Pack not installed"))
            }

            val jobId = "lease_${blackboard.runId}_${UUID.randomUUID().toString().take(6)}"
            val messageId = blackboard.extras["assistantMsgId"] as? String ?: ""
            val outDir = if (blackboard.isIncognito) {
                MediaCache.incognitoGenDir(appContext)
            } else {
                File(appContext.cacheDir, "image_staging").apply { mkdirs() }
            }

            val batchArr = JSONArray()
            val preparedJobs = jobs.take(HardwareLeaseScheduler.MAX_BATCHED_IMAGE_SLOTS).mapIndexed { idx, j ->
                val outPath = j.outPngPath.ifBlank { File(outDir, "${jobId}_${j.slotId}.png").absolutePath }
                val seed = if (j.seed != 0L) j.seed else System.currentTimeMillis() + idx
                batchArr.put(
                    JSONObject().apply {
                        put("slot_id", j.slotId)
                        put("prompt", j.prompt)
                        put("ref_image_path", j.refImagePath)
                        put("out_png_path", outPath)
                        put("width", j.width)
                        put("height", j.height)
                        put("steps", j.steps.coerceAtLeast(1))
                        put("seed", seed)
                    },
                )
                j.copy(outPngPath = outPath, seed = seed)
            }
            val firstJob = preparedJobs.first()
            val deferred = CompletableDeferred<Intent>()

            pendingEphemeralBatch = PendingEphemeralBatch(
                jobId = jobId,
                messageId = messageId,
                aspectRatio = blackboard.aspectRatio,
                resultDeferred = deferred,
                onProgress = { step, total, rgb, w, h ->
                    onSlotProgress(0, step, total, rgb, w, h)
                },
            )

            val wantRgba = (blackboard.extras["transparentRgba"] as? Boolean)
                ?: _ui.value.imageTransparentRgbaEnabled
            val uiSnap = _ui.value
            val imageModelsDir = ImageModelCatalog.imageModelsDir(appContext)
            val resolvedTaef2Path = if (uiSnap.flux2Taef2PreviewEnabled) {
                ImageModelCatalog.findInstalledTaef2PreviewFile(imageModelsDir)?.absolutePath.orEmpty()
            } else {
                ""
            }
            val resolvedUpscalerPath = if (uiSnap.flux2AutoUpscale4xEnabled) {
                ImageModelCatalog.findInstalledUpscalerFile(imageModelsDir, uiSnap.flux2UpscalerChoice)?.absolutePath.orEmpty()
            } else {
                ""
            }
            val resolvedUpscaleFactor = if (resolvedUpscalerPath.isNotBlank()) {
                com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_4X
            } else {
                com.harmony.qwen4.image.ImagePreviewAndUpscalePolicy.UPSCALE_FACTOR_NONE
            }
            val baseFlux2Config = (firstJob.flux2StudioConfig
                ?: (blackboard.extras["flux2StudioConfig"] as? com.harmony.qwen4.image.Flux2StudioConfig))
                ?: com.harmony.qwen4.image.Flux2StudioConfig(
                    snapbackBackgroundLock = uiSnap.flux2SnapbackLockEnabled,
                    denoiseStrength = 0.0f,
                    diffDiffusion = uiSnap.flux2DiffDiffusionEnabled,
                    maskFeatherPx = 0,
                    facefixEnabled = uiSnap.flux2FacefixEnabled,
                    facefixDenoise = if (uiSnap.flux2FacefixEnabled) com.harmony.qwen4.image.Flux2StudioConfig.DEFAULT_FACEFIX_DENOISE else 0.0f,
                    stream2SlotEnabled = uiSnap.flux2Stream2SlotEnabled,
                    vaeTiledBpbEnabled = uiSnap.flux2VaeTiledBpbEnabled,
                    vaeTilePx = uiSnap.flux2VaeTilePx,
                )
            val effectiveFlux2Config = baseFlux2Config.copy(
                taef2PreviewPath = baseFlux2Config.taef2PreviewPath.ifBlank { resolvedTaef2Path },
                upscalerModelPath = baseFlux2Config.upscalerModelPath.ifBlank { resolvedUpscalerPath },
                upscaleFactor = if (baseFlux2Config.upscalerModelPath.isNotBlank()) {
                    baseFlux2Config.upscaleFactor
                } else {
                    resolvedUpscaleFactor
                },
            )
            val imgProfile = DeviceMemoryTierPolicy.resolveImageGenExecutionProfile(readLiveMemorySnapshot())
            val baseDitCacheMb = (blackboard.extras[HardwareLeaseScheduler.EXTRA_IMAGE_DIT_CACHE_MB] as? Int)
                ?: imgProfile.ditCacheMb
            val effectiveDitCacheMb = if (effectiveFlux2Config.stream2SlotEnabled) {
                com.harmony.qwen4.engine.ImageDitCacheMode.PATH_A_STRICT.ditCacheMb
            } else {
                baseDitCacheMb
            }
            val effectiveEnableGpuVae = if (effectiveDitCacheMb < 0) {
                true
            } else {
                (blackboard.extras[HardwareLeaseScheduler.EXTRA_IMAGE_ENABLE_GPU_VAE] as? Boolean)
                    ?: imgProfile.enableGpuVae
            }
            val effectiveRequiredMb = HarmonyImageService.resolveEffectiveImageRequiredMb(
                requestedRequiredMb = pack.requiredRamMb,
                isImageWorker = true,
                ditCacheMb = effectiveDitCacheMb,
                profileRequiredMemMb = imgProfile.requiredMemMb,
            )
            // Release hybrid HMX OCR and voice native sessions before handing off Hexagon VTCM / RAM to :image ([P1-6]).
            runCatching { offlineAudioOrchestrator.releaseNativeSession() }
            runCatching { WaraqaOcrService.releaseHmxIfActive() }
            val intent = HarmonyEngineService.buildRunImageGenerationIntent(
                context = appContext,
                jobId = jobId,
                prompt = firstJob.prompt,
                refImagePath = firstJob.refImagePath,
                outPngPath = firstJob.outPngPath,
                ditPath = pack.ditFile.absolutePath,
                tePath = pack.teFile.absolutePath,
                vaePath = pack.vaeFile.absolutePath,
                modelLabel = pack.displayName,
                width = firstJob.width,
                height = firstJob.height,
                steps = firstJob.steps,
                seed = firstJob.seed,
                requiredMb = effectiveRequiredMb,
                isIncognito = blackboard.isIncognito,
                ditCacheMb = effectiveDitCacheMb,
                enableGpuVae = effectiveEnableGpuVae,
                flux2Config = effectiveFlux2Config,
            ).apply {
                putExtra(HarmonyEngineService.EXTRA_IMAGE_BATCH_JSON, batchArr.toString())
                putExtra(HarmonyEngineService.EXTRA_IMAGE_OUTPUT_RGBA, wantRgba)
            }

            _ui.update { it.copy(isImageHandoffActive = true) }
            val resIntent = try {
                withContext(Dispatchers.Main) {
                    runCatching { ContextCompat.startForegroundService(appContext, intent) }
                        .onFailure { err ->
                            val failIntent = Intent().apply {
                                putExtra(HarmonyEngineService.EXTRA_IMAGE_SUCCESS, false)
                                putExtra(HarmonyEngineService.EXTRA_IMAGE_ERROR_MSG, "Could not start image engine: ${err.message}")
                            }
                            deferred.complete(failIntent)
                        }
                }

                val imageWaitTimeoutMs = if (firstJob.steps >= 8) 325_000L else 185_000L
                withTimeoutOrNull(imageWaitTimeoutMs) { deferred.await() }
            } finally {
                pendingEphemeralBatch = null
                _ui.update { it.copy(isImageHandoffActive = false) }
            }
            if (resIntent == null) {
                preparedJobs.forEach { runCatching { File(it.outPngPath).delete() } }
                return listOf(ImageRenderSlotResult(firstJob.slotId, success = false, errorMsg = "Timed out waiting for image engine"))
            }

            val cancelled = resIntent.getBooleanExtra(HarmonyEngineService.EXTRA_IMAGE_CANCELLED, false)
            val errMsg = resIntent.getStringExtra(HarmonyEngineService.EXTRA_IMAGE_ERROR_MSG).orEmpty()
            val batchResultsJson = resIntent.getStringExtra(HarmonyEngineService.EXTRA_IMAGE_BATCH_RESULTS_JSON).orEmpty()
            val slotResults = mutableListOf<ImageRenderSlotResult>()

            if (batchResultsJson.isNotBlank()) {
                runCatching {
                    val arr = JSONArray(batchResultsJson)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val sid = o.optString("slot_id", "slot_${i + 1}")
                        val ok = o.optBoolean("success", false)
                        val path = o.optString("out_png_path")
                        val err = o.optString("error_msg", errMsg)
                        slotResults += materializeSlotResult(sid, ok, path, err, cancelled, blackboard.isIncognito, pack.displayName)
                    }
                }
            }
            if (slotResults.isEmpty()) {
                val ok = resIntent.getBooleanExtra(HarmonyEngineService.EXTRA_IMAGE_SUCCESS, false)
                val path = resIntent.getStringExtra(HarmonyEngineService.EXTRA_IMAGE_OUT_PATH).orEmpty()
                slotResults += materializeSlotResult(firstJob.slotId, ok, path, errMsg, cancelled, blackboard.isIncognito, pack.displayName)
            }
            return slotResults
        }

        override fun cancelActiveNativeWork(runId: Long) {
            runCatching {
                appContext.startService(HarmonyEngineService.buildCancelImageGenerationIntent(appContext))
            }
            pendingEphemeralBatch?.resultDeferred?.complete(
                Intent().apply {
                    putExtra(HarmonyEngineService.EXTRA_IMAGE_SUCCESS, false)
                    putExtra(HarmonyEngineService.EXTRA_IMAGE_CANCELLED, true)
                    putExtra(HarmonyEngineService.EXTRA_IMAGE_ERROR_MSG, "Cancelled")
                },
            )
            pendingEphemeralBatch = null
            imagePreviewSeq.incrementAndGet()
            imagePreviewDecodeJob?.cancel()
            imagePreviewDecodeJob = null
            imagePreviewDecoder.clear()
        }
    }

    val leaseScheduler: HardwareLeaseScheduler = HardwareLeaseScheduler(
        executor = androidLeaseExecutor,
        regrowChurnGuard = memoryPressureController.regrowChurnGuard,
    )

    private val npuStateSyncExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "harmony-npu-sync").apply { isDaemon = true }
    }

    internal val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                HarmonyEngineService.ACTION_ENGINE_STATE_BROADCAST -> {
                    val json = intent.getStringExtra(HarmonyEngineService.EXTRA_STATE_JSON) ?: return
                    val parsed = EngineTelemetry.fromJson(json, fallbackPort = prefs.port, fallbackHost = prefs.bindHost)
                    engineStartOrRunning.set(parsed.running || parsed.loadStage.isNotBlank())
                    if (!parsed.running && parsed.loadStage.isBlank()) {
                        unbindEngineServiceSafely()
                    }
                    // Mirror :engine NDGuard single-owner lease & thermal state into :app strictly off
                    // the Main thread (FIFO-ordered) so secondary-tenant revoke callbacks (e.g. OCR HMX
                    // JNI destroy) never stall the UI thread or risk ANR.
                    runCatching {
                        npuStateSyncExecutor.execute {
                            runCatching { NdGuardNpuLease.shared.syncFromStateBroadcastJson(json) }
                        }
                    }
                    val curUi = _ui.value
                    val localEngineSessionActive = !parsed.attachedExternal &&
                        (parsed.running || parsed.loadStage.isNotBlank() || curUi.isImageHandoffActive)
                    HtpLifecycleGuardService.notifySessionState(
                        context = appContext,
                        sessionActive = localEngineSessionActive,
                        keepLoaded = curUi.keepEngineLoaded,
                        headlessApiPersistence = curUi.apiHubKeepAwake,
                    )
                    _ui.update { cur ->
                        cur.copy(
                            telemetry = if (parsed.running) {
                                cur.telemetry.copy(
                                    running = true,
                                    attachedExternal = parsed.attachedExternal,
                                    modelLoaded = parsed.modelLoaded || (cur.telemetry.running && cur.telemetry.modelLoaded),
                                    modelProfile = parsed.modelProfile.ifBlank { cur.telemetry.modelProfile },
                                    backend = if (parsed.backend.isNotBlank() && parsed.backend != "stopped") {
                                        parsed.backend
                                    } else {
                                        cur.telemetry.backend
                                    },
                                    port = parsed.port,
                                    bindHost = parsed.bindHost,
                                    loadStage = parsed.loadStage,
                                    errorMsg = parsed.errorMsg,
                                )
                            } else {
                                parsed
                            },
                            engineStatusBanner = parsed.errorMsg.ifBlank { parsed.loadStage },
                        )
                    }
                }
                HarmonyEngineService.ACTION_PROBE_RESULT_BROADCAST -> {
                    val json = intent.getStringExtra(HarmonyEngineService.EXTRA_PROBE_JSON) ?: return
                    val probeRes = FastRpcProbeResult.fromJson(json)
                    _ui.update { cur ->
                        withDerivedEngineState(
                            cur.copy(
                                fastRpcProbe = probeRes,
                                isProbingNpu = false,
                                memTotalMb = if (probeRes.memTotalMb > 0L) probeRes.memTotalMb else cur.memTotalMb,
                                memAvailMb = if (probeRes.memAvailMb > 0L) probeRes.memAvailMb else cur.memAvailMb,
                                swapTotalMb = if (probeRes.swapTotalMb > 0L) probeRes.swapTotalMb else cur.swapTotalMb,
                            ),
                        )
                    }
                    refreshAudioPacksStatus()
                }
                HarmonyEngineService.ACTION_IMAGE_GEN_PROGRESS_BROADCAST -> {
                    handleImageProgressBroadcast(intent)
                }
                HarmonyEngineService.ACTION_IMAGE_GEN_RESULT_BROADCAST -> {
                    handleImageResultBroadcast(intent)
                }
            }
        }
    }

    internal val batteryShutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val parsedBattery = if (action == Intent.ACTION_BATTERY_CHANGED) {
                BatteryAndShutdownCheckpointGuard.parseBatteryIntent(intent) ?: return
            } else {
                null
            }
            val pending = runCatching { goAsync() }.getOrNull()
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    when (action) {
                        Intent.ACTION_BATTERY_CHANGED -> {
                            val (pct, charging) = parsedBattery ?: return@launch
                            val st = batteryShutdownGuard.onBatteryStatusChanged(pct, charging)
                            parallelOrchestrator.updateBatteryGuardStatus(st)
                        }
                        Intent.ACTION_BATTERY_LOW -> {
                            val cur = batteryShutdownGuard.currentStatus
                            val lowPct = minOf(cur.batteryPercent, BatteryAndShutdownCheckpointGuard.LOW_BATTERY_THRESHOLD_PCT)
                            val st = batteryShutdownGuard.onBatteryStatusChanged(lowPct, isCharging = false)
                            parallelOrchestrator.updateBatteryGuardStatus(st)
                        }
                        Intent.ACTION_SHUTDOWN -> {
                            val st = batteryShutdownGuard.onDeviceShutdown()
                            parallelOrchestrator.updateBatteryGuardStatus(st)
                        }
                    }
                } finally {
                    runCatching { pending?.finish() }
                }
            }
        }
    }

    init {
        // FIX-08 Hybrid Hexagon HMX Waraqa OCR: route OCR to Hexagon HMX (~55 ms) only when
        // Qwen4 & HardwareLeaseScheduler are idle; seamlessly stay on ARM64 I8MM/SDOT CPU otherwise.
        WaraqaOcrService.setNpuIdleProvider {
            val s = _ui.value
            leaseScheduler.isIdle && !s.isGenerating && !s.telemetry.running
        }
        // OCR-02 & GAP-A09: Wire pure-C11 Waraqa Turath H=96 OCR pack + Uthmani -> Imla'i normalization toggle
        WaraqaOcrService.setSelectedOcrPack(WaraqaOcrPackChoice.TURATH_H96_PRO)
        WaraqaOcrService.setUthmaniNormalize(prefs.ocrUthmaniNormalizeEnabled)
        WaraqaOcrService.setExternalOcrPackResolver {
            File(repo.modelsDir, ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME)
                .takeIf { it.isFile && it.length() >= 8L }
        }
        // Harmony v5.0 PR-3: sync offline ASR engine selector, 10 ms CTC timestamps & Aho-Corasick hotwords
        offlineAudioOrchestrator.setPreferredAsrEngine(prefs.preferredAsrEngine)
        offlineAudioOrchestrator.setAsrWordTimestampsEnabled(prefs.asrWordTimestampsEnabled)
        offlineAudioOrchestrator.setAsrHotwords(
            com.harmony.qwen4.data.AsrHotwordPolicy.resolveEffectiveHotwords(
                prefs.asrHotwordPreset,
                prefs.asrCustomHotwords,
            ),
        )
        // Unblock Frame 1: hydrate KeyStore-encrypted secrets, MCP servers, SAF workspace,
        // battery opt status, and incognito disk sweeps strictly on Dispatchers.IO.
        startupHydrationJob = hydrateDeferredStartupState()
        registerEngineReceiver()
        HtpLifecycleGuardService.registerEngineUnbindCallback {
            // Mark intentional HTP guard teardown BEFORE stopService() so :app never treats
            // STOP_SERVICE_DIRECT as an unexpected crash or fires spurious auto-rebind (#223 item 4).
            userRequestedEngineStop.set(true)
            engineStartOrRunning.set(false)
            engineAutoRebindJob?.cancel()
            engineAutoRebindJob = null
            _ui.update { s ->
                s.copy(telemetry = s.telemetry.copy(running = false, busy = false))
            }
            unbindEngineServiceSafely()
        }
        registerBatteryShutdownReceiver()
        checkLmkdSelfHeal()
        loadInitialChatHistory()
        refreshLocalModels()
        refreshRemoteManifest()
        runSafeDeviceProbe()
        observeSharedDownloadBus()
        observeWorkDownloads()
        viewModelScope.launch {
            _ui.collect { s -> incognitoActiveFlag.set(s.isIncognito) }
        }
        viewModelScope.launch {
            _ui
                .map { s ->
                    Triple(
                        s.isGenerating || s.telemetry.busy || s.isImageHandoffActive,
                        s.keepEngineLoaded,
                        s.apiHubKeepAwake,
                    )
                }
                .distinctUntilChanged()
                .collect { (busy, keepLoaded, headlessApi) ->
                    HtpLifecycleGuardService.notifyRuntimeState(
                        context = appContext,
                        inferenceBusy = busy,
                        keepLoaded = keepLoaded,
                        headlessApiPersistence = headlessApi,
                    )
                }
        }
        viewModelScope.launch {
            parallelOrchestrator.uiSnapshot.collect { snap ->
                _ui.update { it.copy(multiAgentSnapshot = snap) }
                HarmonyQuickTileService.updateActiveAgentCount(appContext, snap.activeCount)
            }
        }
        viewModelScope.launch {
            crossDeviceWorkflowEngine.activeConfirmation.collect { pending ->
                _ui.update { it.copy(pendingCrossDeviceConfirmation = pending) }
            }
        }
        viewModelScope.launch {
            fullDuplexSession.snapshot.collect { snap ->
                _ui.update { it.copy(fullDuplexSnapshot = snap) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            localLscSearch.loadOrRecover()
        }
        offlineAudioOrchestrator.setVoiceHexagonNpuOffloadEnabled(
            enabled = prefs.voiceHexagonNpuOffloadEnabled,
            forceCpuFallback = prefs.cachedCpuFallback,
        )
        refreshAudioPacksStatus()
    }

    internal suspend fun awaitDeferredStartupHydration() {
        startupHydrationJob?.takeIf { !it.isCompleted }?.join()
    }

    internal fun hydrateDeferredStartupState(): Job {
        // Decouple cold-start filesystem sweeps from secret hydration so awaitDeferredStartupHydration()
        // never stalls on directory traversal (#156 [PR152-2]).
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { clearStudioExportCache(appContext.cacheDir) }
            runCatching { MediaCache.clearIncognitoImageCache(appContext) }
            runCatching { HarmonyEngineService.clearOrphanedSuspendState(appContext.cacheDir) }
        }
        return viewModelScope.launch(Dispatchers.IO) {
            val loadedApiKey = runCatching { prefs.apiKey }.getOrDefault("")
            val loadedCustomKey = runCatching { prefs.customEndpointApiKey }.getOrDefault("")
            val loadedMcpServers = runCatching { mcpServerStore.loadServers() }.getOrDefault(emptyList())
            val loadedSafWorkspace = runCatching { safWorkspaceStore.loadWorkspace() }.getOrDefault(SafWorkspaceInfo())
            val loadedSafHasUndo = if (loadedSafWorkspace.isConfigured) {
                runCatching { agentWorkspaceUndoStore.hasUndoForWorkspace(loadedSafWorkspace.treeUriString) }.getOrDefault(false)
            } else {
                false
            }
            val loadedSafUndoSummary = if (loadedSafHasUndo) {
                runCatching { agentWorkspaceUndoStore.peekLatestSummary(loadedSafWorkspace.treeUriString) }.getOrDefault("")
            } else {
                ""
            }
            val loadedBatteryOpt = readBatteryOptIgnored()
            val loadedSanity = runCatching { siliconSanityStore.load() }.getOrNull()
            val loadedThermal = readCurrentThermalStatus()
            val loadedRuntimeCompliance = runCatching {
                Android16RuntimeComplianceProbe.probeRuntime(
                    context = appContext,
                    isPlayFlavor = !BuildConfig.ALLOW_SIDELOAD_EXTERNAL_STORAGE,
                )
            }.getOrNull()
            val currentKey = currentSiliconFingerprintKey()
            val sanityBanner = loadedSanity
                ?.takeIf { it.fingerprintKey == currentKey }
                ?.let { SiliconSanityCheck.failureBanner(it, resolveIsArabic(_ui.value.appLanguage)) }
                .orEmpty()
            val hydrateSeq = tashkeelRefreshSeq.incrementAndGet()
            val (hydratedTashkeel, hydratedPrewarmed) = resolveTashkeelRenderStateIo(
                mode = _ui.value.autoTashkeelMode,
                paletteChoice = _ui.value.autoTashkeelPalette,
            )
            if (tashkeelRefreshSeq.get() == hydrateSeq) {
                _tashkeelRenderState.value = hydratedTashkeel
                TashkeelKitabPreDiacritizer.configureRuntime(
                    mode = hydratedTashkeel.mode,
                    verifiedTtfFile = hydratedTashkeel.verifiedTtfFile,
                    prewarmed = hydratedPrewarmed,
                )
            }

            _ui.update { cur ->
                cur.copy(
                    tashkeelTtfInstalled = hydratedTashkeel.ttfInstalled,
                    tashkeelWoff2Installed = hydratedTashkeel.woff2Installed,
                    apiKey = if (userMutatedApiKey.get()) cur.apiKey else cur.apiKey.ifEmpty { loadedApiKey },
                    customEndpointApiKey = if (userMutatedCustomEndpointKey.get()) {
                        cur.customEndpointApiKey
                    } else {
                        cur.customEndpointApiKey.ifEmpty { loadedCustomKey }
                    },
                    mcpServers = if (userMutatedMcpServers.get()) {
                        cur.mcpServers
                    } else if (cur.mcpServers.isEmpty()) {
                        loadedMcpServers
                    } else {
                        cur.mcpServers
                    },
                    safWorkspace = if (userMutatedSafWorkspace.get()) {
                        cur.safWorkspace
                    } else if (cur.safWorkspace.isConfigured) {
                        cur.safWorkspace
                    } else {
                        loadedSafWorkspace
                    },
                    canUndoWorkspaceEdit = if (userMutatedSafWorkspace.get()) {
                        cur.canUndoWorkspaceEdit
                    } else {
                        cur.canUndoWorkspaceEdit || loadedSafHasUndo
                    },
                    lastWorkspaceUndoSummary = if (userMutatedSafWorkspace.get()) {
                        cur.lastWorkspaceUndoSummary
                    } else {
                        cur.lastWorkspaceUndoSummary.ifBlank { loadedSafUndoSummary }
                    },
                    ignoringBatteryOpt = loadedBatteryOpt,
                    siliconSanityResult = cur.siliconSanityResult ?: loadedSanity,
                    siliconSanityBanner = cur.siliconSanityBanner.ifEmpty { sanityBanner },
                    currentThermalStatus = loadedThermal,
                    runtimeCompliance = cur.runtimeCompliance ?: loadedRuntimeCompliance,
                )
            }
        }
    }

    /**
     * Lifecycle-gated polling: ZERO background UI wakeups when Activity is stopped!
     */
    fun setUiForeground(foreground: Boolean) {
        uiForeground.value = foreground
        if (foreground) {
            HarmonyNotificationCenter.clearPendingUnlockReveals()
            HarmonyNotificationCenter.cancelAllApprovalNotifications(appContext)
            memoryPressureController.onForegroundResumed()
            parallelOrchestrator.onScreenLockChanged(false)
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            val freezeAssessment = com.harmony.qwen4.service.HarmonyStreamKeepAliveService
                .onUiForegrounded(isArabic = isAr)
            _ui.update { cur ->
                cur.copy(
                    ignoringBatteryOpt = readBatteryOptIgnored(),
                    engineStatusBanner = if (freezeAssessment.likelyFrozen && freezeAssessment.guidanceMessage.isNotBlank()) {
                        freezeAssessment.guidanceMessage
                    } else {
                        cur.engineStatusBanner
                    },
                )
            }
            startTelemetryPolling()
        } else {
            com.harmony.qwen4.service.HarmonyStreamKeepAliveService.onUiBackgrounded()
            val pendingReq = _ui.value.pendingMcpApproval
            if (pendingReq != null) {
                HarmonyApprovalNotificationBus.peekTicket(pendingReq.requestId)?.let { ticket ->
                    HarmonyNotificationCenter.postToolApprovalRequired(
                        context = appContext,
                        ticket = ticket,
                    )
                }
            }
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val screenOff = pm != null && !pm.isInteractive
            if (screenOff) {
                parallelOrchestrator.onScreenLockChanged(true)
            }
            cancelTypingPrewarm(resetFingerprint = false)
            // Cancel only speculative background prewarms on Activity stop (e.g., SAF/Photo picker),
            // preserving cached attachment payloads and pending source URI tracking (#160 [PR157-4]).
            attachmentPrewarmer.cancelSpeculativePrewarms(clearCache = false)
            pollJob?.cancel()
            pollJob = null
        }
    }

    fun requestNavigateToChat() {
        _ui.update { it.copy(navigateToChatNonce = it.navigateToChatNonce + 1L) }
    }

    internal val engineDeathRecipient = IBinder.DeathRecipient {
        handleUnexpectedEngineDeath("binder_death")
    }

    internal val engineServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            boundEngineBinder = service
            if (service != null) {
                runCatching { service.linkToDeath(engineDeathRecipient, 0) }
            }
            engineBound.set(true)
            engineAutoRebindJob?.cancel()
            engineAutoRebindJob = null
            engineRebindPolicy.onEngineReconnected()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            val prev = boundEngineBinder
            boundEngineBinder = null
            if (prev != null) {
                runCatching { prev.unlinkToDeath(engineDeathRecipient, 0) }
            }
            handleUnexpectedEngineDeath("service_disconnected")
        }

        override fun onBindingDied(name: ComponentName?) {
            val prev = boundEngineBinder
            boundEngineBinder = null
            if (prev != null) {
                runCatching { prev.unlinkToDeath(engineDeathRecipient, 0) }
            }
            engineBound.set(false)
            handleUnexpectedEngineDeath("binding_died")
        }
    }

    fun acceptDisclaimer() {
        prefs.disclaimerAccepted = true
        _ui.update { it.copy(disclaimerAccepted = true) }
    }

    fun dismissOnboarding() {
        prefs.onboardingDismissed = true
        prefs.disclaimerAccepted = true
        _ui.update { it.copy(onboardingDismissed = true, disclaimerAccepted = true) }
    }

    fun dismissSelfHealBanner() {
        _ui.update { it.copy(selfHealBanner = "") }
    }

    fun dismissHistoryLoadErrorBanner() {
        _ui.update { it.copy(historyLoadErrorBanner = "") }
    }

    fun dismissContextTrimmedNotice() {
        _ui.update { it.copy(trimmedOlderTurnsCount = 0) }
    }

    fun acceptFeatureConsent(type: FeatureConsentType) {
        when (type) {
            FeatureConsentType.CAMERA -> {
                prefs.cameraConsentAccepted = true
                _ui.update { it.copy(cameraConsentAccepted = true) }
            }
            FeatureConsentType.VOICE -> {
                prefs.voiceConsentAccepted = true
                _ui.update { it.copy(voiceConsentAccepted = true) }
            }
            FeatureConsentType.FULL_DUPLEX_MIC -> {
                prefs.fullDuplexMicConsentAccepted = true
                _ui.update { it.copy(fullDuplexMicConsentAccepted = true) }
            }
            FeatureConsentType.WEB_RESEARCH -> {
                prefs.webResearchConsentAccepted = true
                _ui.update { it.copy(webResearchConsentAccepted = true) }
            }
        }
    }

    fun setVoiceOnlineFallbackConsented(consented: Boolean) {
        prefs.voiceOnlineFallbackConsented = consented
        _ui.update { it.copy(voiceOnlineFallbackConsented = consented) }
    }

    fun resetFeatureConsents() {
        prefs.resetFeatureConsents()
        prefs.fullDuplexMicConsentAccepted = false
        _ui.update {
            it.copy(
                cameraConsentAccepted = HarmonyPreferences.DEFAULT_CAMERA_CONSENT,
                voiceConsentAccepted = HarmonyPreferences.DEFAULT_VOICE_CONSENT,
                voiceOnlineFallbackConsented = HarmonyPreferences.DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT,
                webResearchConsentAccepted = HarmonyPreferences.DEFAULT_WEB_RESEARCH_CONSENT,
                fullDuplexMicConsentAccepted = false,
                agentMode = if (it.agentMode == AgentMode.WEB_SEARCH || it.agentMode == AgentMode.DEEP_RESEARCH) {
                    AgentMode.OFF
                } else {
                    it.agentMode
                },
                singleLinkUrlToRead = null,
            )
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        prefs.themeMode = mode
        _ui.update { it.copy(themeMode = mode) }
    }

    fun setAppLanguage(language: AppLanguage) {
        prefs.appLanguage = language
        val targetIsArabic = resolveIsArabic(language)
        _ui.update {
            it.copy(
                appLanguage = language,
                engineStatusBanner = retranslateKnownEngineBanner(it.engineStatusBanner, targetIsArabic),
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching {
                val lm = appContext.getSystemService(LocaleManager::class.java)
                lm?.applicationLocales = when (language) {
                    AppLanguage.SYSTEM -> LocaleList.getEmptyLocaleList()
                    AppLanguage.ENGLISH -> LocaleList.forLanguageTags("en")
                    AppLanguage.ARABIC -> LocaleList.forLanguageTags("ar")
                }
            }
        }
    }

    @Volatile
    internal var pendingMingRiggingMode: Boolean = false

    internal val mcpEndpointRoamer: com.harmony.qwen4.mcp.McpEndpointRoamer by lazy {
        com.harmony.qwen4.mcp.McpEndpointRoamer(
            routeConfigProvider = { primaryOrActiveUrl ->
                val norm = primaryOrActiveUrl.trim().trimEnd('/')
                mcpServerStore.loadServers().firstOrNull { srv ->
                    srv.endpointUrl.trim().trimEnd('/').equals(norm, ignoreCase = true) ||
                        srv.lastReachableEndpointUrl.trim().trimEnd('/').equals(norm, ignoreCase = true)
                }?.toEndpointRouteConfig()
            },
            mdnsReResolver = com.harmony.qwen4.mcp.McpMdnsServiceReResolver { serviceName, timeoutMs ->
                if (!ApiHubConfig.hasLocalNetworkPermission(appContext)) return@McpMdnsServiceReResolver null
                mcpLanDiscovery.resolveServiceByName(serviceName, timeoutMs)
            },
            tofuPinStore = mcpTofuPinStore,
            onRoutePromoted = { serverId, winnerUrl, _, refreshedViaMdns, discoveredServiceName ->
                if (serverId.isBlank()) return@McpEndpointRoamer
                val updated = if (refreshedViaMdns && discoveredServiceName.isNotBlank()) {
                    mcpServerStore.updatePrimaryEndpointFromMdns(serverId, winnerUrl, discoveredServiceName)
                } else {
                    mcpServerStore.recordReachableEndpoint(serverId, winnerUrl)
                }
                _ui.update { it.copy(mcpServers = updated) }
            },
        )
    }

    internal val pcControlSupervisorLazy = lazy {
        com.harmony.qwen4.mcp.PcControlEventSupervisor(
            client = mcpPcControlClient,
            scope = viewModelScope,
            isForegroundFlow = uiForeground,
            networkStatusFlow = NetworkMonitor.observeNetworkStatus(appContext),
            endpointRoamer = mcpEndpointRoamer,
            initialNetworkStatus = NetworkMonitor.currentNetworkStatus(appContext),
        )
    }

    internal val pcControlSupervisor: com.harmony.qwen4.mcp.PcControlEventSupervisor
        get() = pcControlSupervisorLazy.value

    internal val fastConnectOAuthClient: McpOAuthPkceClient by lazy {
        McpOAuthPkceClient(
            httpClient = com.harmony.qwen4.mcp.McpNetworkSecurityGuard.buildSecureOkHttpClient(
                tier = com.harmony.qwen4.mcp.McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
                connectTimeoutSec = 3L,
                readTimeoutSec = 10L,
                writeTimeoutSec = 10L,
                callTimeoutSec = 15L,
            ),
            tofuPinStore = mcpTofuPinStore,
        )
    }

    init {
        mcpHttpClient.attachEndpointRoamer(mcpEndpointRoamer)
    }

    override fun onCleared() {
        runCatching { appContext.unregisterReceiver(stateReceiver) }
        runCatching { appContext.unregisterReceiver(batteryShutdownReceiver) }
        engineAutoRebindJob?.cancel()
        engineAutoRebindJob = null
        HtpLifecycleGuardService.registerEngineUnbindCallback(null)
        unbindEngineServiceSafely()
        HarmonyStreamKeepAliveService.releaseAll(appContext)
        cancelTypingPrewarm(resetFingerprint = true)
        attachmentPrewarmer.cancelAll(clearCache = true)
        clearPendingAttachmentSourceTracking()
        sessionVideoHandlesByMessageId.clear()
        pendingSendPrepJob?.cancel()
        pendingSendPrepJob = null
        searchDebounceJob?.cancel()
        draftDebounceJob?.cancel()
        ttsController.shutdown()
        neuralTtsJob?.cancel()
        fullDuplexWarmupJob?.cancel()
        fullDuplexWarmupJob = null
        activeFullDuplexTtsLease.set(null)
        activeFullDuplexAsrLease.set(null)
        activeSystemTtsFallbackEpoch.set(-1L)
        fullDuplexSession.stop()
        runCatching { npuStateSyncExecutor.shutdownNow() }
        pollJob?.cancel()
        streamJob?.cancel()
        imagePreviewSeq.incrementAndGet()
        imagePreviewDecodeJob?.cancel()
        imagePreviewDecodeJob = null
        imagePreviewDecoder.clear()
        cancelActiveLeaseJobForSessionChange()
        siliconSanityJob?.cancel()
        siliconSanityJob = null
        autoSanityInFlight = false
        val approvalsToDeny = synchronized(mcpApprovalQueueLock) {
            pendingMcpApprovals.toList().also { pendingMcpApprovals.clear() }
        }
        HarmonyNotificationCenter.cancelAllApprovalNotifications(appContext)
        HarmonyApprovalNotificationBus.cancelAll()
        HarmonyNotificationCenter.clearPendingUnlockReveals()
        approvalsToDeny.forEach { it.deferred.complete(McpApprovalChoice.DENY) }
        val elicitationsToCancel = synchronized(mcpElicitationQueueLock) {
            pendingMcpElicitations.toList().also { pendingMcpElicitations.clear() }
        }
        elicitationsToCancel.forEach {
            it.deferred.complete(McpElicitationResponse(McpElicitationAction.CANCEL))
        }
        voiceNotePlaybackJob?.cancel()
        voiceNotePlaybackJob = null
        val voiceNotePath = _ui.value.activeVoiceNoteTranscript?.audioFilePath
        if (mcpLanDiscoveryLazy.isInitialized()) {
            runCatching { mcpLanDiscoveryLazy.value.stop() }
        }
        if (pcControlSupervisorLazy.isInitialized()) {
            runCatching { pcControlSupervisorLazy.value.stopAll() }
        }
        val closePcControlClient = mcpPcControlClientLazy.isInitialized()
        for (call in pcControlCalls.values) runCatching { call.cancel() }
        pcControlCalls.clear()
        clearSteerSupersededTurns()
        val wasIncognitoOnClear = incognitoActiveFlag.get()
        val uiSnapOnClear = _ui.value
        val localEngineRunningOnClear = uiSnapOnClear.telemetry.running && !uiSnapOnClear.telemetry.attachedExternal
        val localPortOnClear = uiSnapOnClear.telemetry.port.takeIf { it in 1024..65535 } ?: uiSnapOnClear.port
        val apiKeyOnClear = uiSnapOnClear.apiKey.ifBlank { runCatching { prefs.apiKey }.getOrDefault("") }
        val aeadEnabledOnClear = prefs.kvAeadEncryptionEnabled
        // Offload blocking native/AudioRecord/SQLite teardown off the Main thread (#154 [APK-9]).
        Thread({
            runCatching { fullDuplexDriver.stopAndRelease() }
            runCatching { offlineAudioOrchestrator.releaseNativeSession() }
            runCatching { clearIncognitoOfficeWorkspace() }
            if (wasIncognitoOnClear) {
                runCatching {
                    kvAeadShredder.shredAndPurgeStateArtifacts(
                        stateDir = null,
                        cacheDir = appContext.cacheDir,
                        purgePersistentSnapshots = false,
                        reason = "incognito_on_cleared",
                        rearmFreshSession = false,
                        aeadEnabled = aeadEnabledOnClear,
                    )
                }
                if (localEngineRunningOnClear && localPortOnClear in 1024..65535) {
                    runCatching {
                        api.trimEngineMemoryBlocking(
                            port = localPortOnClear,
                            apiKey = apiKeyOnClear,
                            level = "critical",
                            shredAead = true,
                            reason = "incognito_on_cleared",
                        )
                    }
                }
                runCatching { MediaCache.clearIncognitoExportsOnly(appContext) }
                runCatching { MediaCache.clearIncognitoImageCache(appContext) }
                runCatching { HarmonyEngineService.clearOrphanedSuspendState(appContext.cacheDir) }
            }
            voiceNotePath?.takeIf { it.isNotBlank() }?.let { path ->
                runCatching { File(path).delete() }
            }
            runCatching { parallelOrchestrator.shutdown() }
            if (closePcControlClient) {
                runCatching { mcpPcControlClientLazy.value.close() }
            }
            runCatching { historyStore.close() }
        }, "harmony-vm-cleanup").apply {
            isDaemon = true
            start()
        }
        super.onCleared()
    }

    internal enum class AttachmentUriRoute {
        IMAGE,
        VIDEO,
        AUDIO,
        DOCUMENT,
    }

    internal data class McpImageGenerationSpec(
        val prompt: String,
        val aspectRatio: String,
        val qualityMode: String,
        val preferredPackId: String,
        val stepsOverride: Int?,
        val enablePromptEnhance: Boolean?,
        val transparentRgbaOverride: Boolean? = null,
    )

    // ---- Delegates -> HarmonyOcrTashkeelController ----

    fun setSelectedWaraqaOcrPack(choice: WaraqaOcrPackChoice) = ocrTashkeelController.setSelectedWaraqaOcrPack(choice)

    fun setOcrUthmaniNormalizeEnabled(enabled: Boolean) = ocrTashkeelController.setOcrUthmaniNormalizeEnabled(enabled)

    fun setAutoTashkeelMode(mode: AutoTashkeelMode) = ocrTashkeelController.setAutoTashkeelMode(mode)

    fun cycleAutoTashkeelMode(): AutoTashkeelMode = ocrTashkeelController.cycleAutoTashkeelMode()

    fun setAutoTashkeelPalette(choice: TashkeelPaletteChoice) = ocrTashkeelController.setAutoTashkeelPalette(choice)

    fun setEffectiveDarkThemeForTashkeel(isDark: Boolean) = ocrTashkeelController.setEffectiveDarkThemeForTashkeel(isDark)

    fun refreshTashkeelFontAvailability() = ocrTashkeelController.refreshTashkeelFontAvailability()

    fun importTashkeelFontFromUri(
        uri: Uri,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) = ocrTashkeelController.importTashkeelFontFromUri(uri, onResult)

    fun removeInstalledTashkeelFonts(onResult: (Int) -> Unit = {}) = ocrTashkeelController.removeInstalledTashkeelFonts(onResult)

    internal fun resolveTashkeelRenderStateIo(
        mode: AutoTashkeelMode,
        paletteChoice: TashkeelPaletteChoice,
    ): Pair<TashkeelRenderState, TashkeelKitabPreDiacritizer.PrewarmedRuntime?> = ocrTashkeelController.resolveTashkeelRenderStateIo(mode, paletteChoice)

    fun extractArabicTextFromPendingImages() = ocrTashkeelController.extractArabicTextFromPendingImages()

    fun attachWaraqaOcrPreviewToChat() = ocrTashkeelController.attachWaraqaOcrPreviewToChat()

    fun dismissWaraqaOcrPreview() = ocrTashkeelController.dismissWaraqaOcrPreview()

    fun exportWaraqaOcrPreviewToSearchablePdf(
        onResult: (com.harmony.qwen4.ocr.WaraqaPdfExportResult) -> Unit,
    ) = ocrTashkeelController.exportWaraqaOcrPreviewToSearchablePdf(onResult)

    fun flagWaraqaOcrPreview(
        category: String,
        note: String,
        redactLocally: Boolean,
    ) = ocrTashkeelController.flagWaraqaOcrPreview(category, note, redactLocally)

    // ---- Delegates -> HarmonyVoiceSessionController ----

    internal fun completeActiveFullDuplexTtsLease(expectedEpoch: Long? = null) = voiceSessionController.completeActiveFullDuplexTtsLease(expectedEpoch)

    internal fun completeActiveFullDuplexAsrLease() = voiceSessionController.completeActiveFullDuplexAsrLease()

    fun openLiveVoice() = voiceSessionController.openLiveVoice()

    fun openQuranHifz(passage: com.harmony.qwen4.quran.TilawaPassage? = null) =
        voiceSessionController.openQuranHifz(passage)

    suspend fun lookupQuranHifzAyahs(surah: Int, fromAyah: Int, toAyah: Int): Map<Int, String> =
        voiceSessionController.lookupQuranHifzAyahs(surah, fromAyah, toAyah)

    suspend fun annotateQuranHifzTajweed(uthmaniText: String): List<com.harmony.qwen4.quran.QuranTajweedByteSpan> =
        voiceSessionController.annotateQuranHifzTajweed(uthmaniText)

    fun closeLiveVoice() = voiceSessionController.closeLiveVoice()

    fun appendVoiceTranscript(text: String) = voiceSessionController.appendVoiceTranscript(text)

    fun setTtsSpeechRate(rate: Float) = voiceSessionController.setTtsSpeechRate(rate)

    fun setTtsVoiceQualityMode(mode: TtsVoiceQualityMode) = voiceSessionController.setTtsVoiceQualityMode(mode)

    fun setVoiceHexagonNpuOffloadEnabled(enabled: Boolean) = voiceSessionController.setVoiceHexagonNpuOffloadEnabled(enabled)

    fun acceptFullDuplexMicConsent() = voiceSessionController.acceptFullDuplexMicConsent()

    fun markRecordAudioPermissionRequested() = voiceSessionController.markRecordAudioPermissionRequested()

    fun markPostNotificationsPermissionRequested() = voiceSessionController.markPostNotificationsPermissionRequested()

    internal fun isLastTurnArabic(): Boolean = voiceSessionController.isLastTurnArabic()

    internal val liveBrowserVoiceActive = AtomicBoolean(false)

    fun startFullDuplexLiveVoice(): Boolean = voiceSessionController.startFullDuplexLiveVoice()

    fun stopFullDuplexLiveVoice() {
        if (liveBrowserVoiceActive.get()) {
            // Preserve shared offlineAudioOrchestrator session while Live Browser CUA voice owns it.
            fullDuplexWarmupJob?.cancel()
            fullDuplexWarmupJob = null
            activeSystemTtsFallbackEpoch.set(-1L)
            fullDuplexSession.stop()
            completeActiveFullDuplexAsrLease()
            completeActiveFullDuplexTtsLease()
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { fullDuplexDriver.stopAndRelease() }
            }
            return
        }
        voiceSessionController.stopFullDuplexLiveVoice()
    }

    fun releaseAudioNativeSession() {
        if (liveBrowserVoiceActive.get()) return
        voiceSessionController.releaseAudioNativeSession()
    }

    fun hasBuiltInOfflineAsrReady(): Boolean = voiceSessionController.hasBuiltInOfflineAsrReady()

    fun transcribeComposerPcm16(
        pcm16: ShortArray,
        sampleRate: Int = FullDuplexVoiceSession.CAPTURE_SAMPLE_RATE,
        onResult: (String?) -> Unit,
    ) = voiceSessionController.transcribeComposerPcm16(pcm16, sampleRate, onResult)

    fun setAudioNoteVerbatimMode(enabled: Boolean) = voiceSessionController.setAudioNoteVerbatimMode(enabled)

    fun setPreferredAsrEngine(pref: com.harmony.qwen4.data.OfflineAsrEnginePreference) =
        voiceSessionController.setPreferredAsrEngine(pref)

    fun setAsrWordTimestampsEnabled(enabled: Boolean) =
        voiceSessionController.setAsrWordTimestampsEnabled(enabled)

    fun setAsrHotwordPreset(preset: com.harmony.qwen4.data.AsrHotwordPreset) =
        voiceSessionController.setAsrHotwordPreset(preset)

    fun setAsrCustomHotwords(raw: String) =
        voiceSessionController.setAsrCustomHotwords(raw)

    fun setNeuralVoicePreset(preset: NeuralVoicePreset) = voiceSessionController.setNeuralVoicePreset(preset)

    fun setMediaFriendlyMicMode(enabled: Boolean) = voiceSessionController.setMediaFriendlyMicMode(enabled)

    fun cycleNeuralVoicePreset(): NeuralVoicePreset = voiceSessionController.cycleNeuralVoicePreset()

    fun markFullDuplexPermissionDeclined() = voiceSessionController.markFullDuplexPermissionDeclined()

    internal fun handleFullDuplexCaptureError(errorCode: Int) = voiceSessionController.handleFullDuplexCaptureError(errorCode)

    fun triggerFullDuplexManualOverride() = voiceSessionController.triggerFullDuplexManualOverride()

    fun cycleTtsSpeechRate() = voiceSessionController.cycleTtsSpeechRate()

    fun setNeuralVoiceTtsEnabled(enabled: Boolean) = voiceSessionController.setNeuralVoiceTtsEnabled(enabled)

    fun refreshAudioPacksStatus() = voiceSessionController.refreshAudioPacksStatus()

    fun importAudioNoteUri(
        uri: Uri,
        autoSend: Boolean = false,
        onFeedback: (String) -> Unit = {},
    ) = voiceSessionController.importAudioNoteUri(uri, autoSend, onFeedback)

    fun updateVoiceNoteSearchQuery(query: String) = voiceSessionController.updateVoiceNoteSearchQuery(query)

    fun jumpVoiceNoteToTimestamp(startMs: Long) = voiceSessionController.jumpVoiceNoteToTimestamp(startMs)

    fun stopVoiceNotePreviewPlayback() = voiceSessionController.stopVoiceNotePreviewPlayback()

    fun dismissActiveVoiceNote() = voiceSessionController.dismissActiveVoiceNote()

    fun setLiveVoiceActive(active: Boolean) = voiceSessionController.setLiveVoiceActive(active)

    fun sendVoiceMessage(spokenText: String) {
        if (tryLaunchLiveBrowserFromVoice(spokenText)) return
        voiceSessionController.sendVoiceMessage(spokenText)
    }

    fun sendVoicePhotoMessage(file: File) = voiceSessionController.sendVoicePhotoMessage(file)

    fun toggleSpeakMessage(messageId: String, markdownText: String) = voiceSessionController.toggleSpeakMessage(messageId, markdownText)

    fun stopSpeaking() = voiceSessionController.stopSpeaking()

    fun flagVoiceReply(
        spokenOrCaptionText: String,
        category: String,
        note: String,
        redactLocally: Boolean,
    ) = voiceSessionController.flagVoiceReply(spokenOrCaptionText, category, note, redactLocally)

    // ---- Delegates -> HarmonyMcpClientController ----

    fun addMcpDevicePreset(
        kind: McpDevicePresetKind,
        host: String = "127.0.0.1",
        port: Int = kind.defaultPort,
        useHttps: Boolean = false,
    ): McpServerConfig = mcpClientController.addMcpDevicePreset(kind, host, port, useHttps)

    fun addWindowsPcGeminiMcpPreset(
        host: String = "127.0.0.1",
        port: Int = McpServerStore.WINDOWS_PC_DEFAULT_PORT,
        useHttps: Boolean = false,
    ): McpServerConfig = mcpClientController.addWindowsPcGeminiMcpPreset(host, port, useHttps)

    fun upsertMcpServer(
        config: McpServerConfig,
        bearerToken: String? = null,
        customHeaders: Map<String, String> = emptyMap(),
    ) = mcpClientController.upsertMcpServer(config, bearerToken, customHeaders)

    fun importMcpServersJson(rawJson: String): McpConfigImportResult = mcpClientController.importMcpServersJson(rawJson)

    fun removeMcpServer(serverId: String) = mcpClientController.removeMcpServer(serverId)

    fun setMcpServerEnabled(serverId: String, enabled: Boolean) = mcpClientController.setMcpServerEnabled(serverId, enabled)

    fun setMcpServerPolicyProfile(serverId: String, profile: McpPolicyProfile) = mcpClientController.setMcpServerPolicyProfile(serverId, profile)

    fun saveMcpBearerToken(serverId: String, token: String) = mcpClientController.saveMcpBearerToken(serverId, token)

    fun saveMcpCustomHeaders(serverId: String, headers: Map<String, String>) = mcpClientController.saveMcpCustomHeaders(serverId, headers)

    fun requestMcpPairDeepLinkConfirmation(
        rawUri: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) = mcpClientController.requestMcpPairDeepLinkConfirmation(rawUri, onResult)

    fun confirmMcpPairDeepLink(
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) = mcpClientController.confirmMcpPairDeepLink(onResult)

    fun dismissMcpPairDeepLink() = mcpClientController.dismissMcpPairDeepLink()

    fun handleMcpPairDeepLink(
        rawUri: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) = mcpClientController.handleMcpPairDeepLink(rawUri, onResult)

    fun startMcpLanMdnsScan() = mcpClientController.startMcpLanMdnsScan()

    fun stopMcpLanMdnsScan() = mcpClientController.stopMcpLanMdnsScan()

    fun addDiscoveredLanMcpService(svc: DiscoveredMcpLanService): McpServerConfig = mcpClientController.addDiscoveredLanMcpService(svc)

    fun startPcControlEvents(serverId: String) = mcpClientController.startPcControlEvents(serverId)

    fun stopPcControlEvents(serverId: String) = mcpClientController.stopPcControlEvents(serverId)

    fun sendPcControlEmergencyStop(
        serverId: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) = mcpClientController.sendPcControlEmergencyStop(serverId, onResult)

    fun togglePcControlPause(
        serverId: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) = mcpClientController.togglePcControlPause(serverId, onResult)

    internal fun dispatchPcControlAction(
        serverId: String,
        action: String,
        onResult: (Boolean, String) -> Unit,
    ) = mcpClientController.dispatchPcControlAction(serverId, action, onResult)

    fun pairMcpServerWithPin(
        serverId: String,
        pin: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) = mcpClientController.pairMcpServerWithPin(serverId, pin, onResult)

    fun discoverMcpServerTools(
        serverId: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) = mcpClientController.discoverMcpServerTools(serverId, onResult)

    internal fun findTofuMismatch(t: Throwable?): McpTofuVerificationResult? = mcpClientController.findTofuMismatch(t)

    fun resolveMcpApproval(
        choice: McpApprovalChoice,
        expectedRequestId: String? = null,
    ) = mcpClientController.resolveMcpApproval(choice, expectedRequestId)

    fun revokeSessionAutoApprove() = mcpClientController.revokeSessionAutoApprove()

    fun resolveMcpElicitation(
        response: McpElicitationResponse,
        expectedRequestId: String? = null,
    ) = mcpClientController.resolveMcpElicitation(response, expectedRequestId)

    suspend fun requestMcpElicitation(request: McpElicitationRequest): McpElicitationResponse = mcpClientController.requestMcpElicitation(request)

    fun reportMcpTofuMismatch(mismatch: McpTofuVerificationResult) = mcpClientController.reportMcpTofuMismatch(mismatch)

    fun retrustMcpTofuPin(mismatch: McpTofuVerificationResult) = mcpClientController.retrustMcpTofuPin(mismatch)

    fun dismissMcpTofuMismatch() = mcpClientController.dismissMcpTofuMismatch()

    fun launchMcpOAuthCustomTabs(
        authorizationEndpoint: String,
        cimdClientIdUrl: String = McpCimdClientMetadata.DEFAULT_CIMD_CLIENT_ID_URL,
        resource: String = "",
        scope: String = "",
    ): Boolean = mcpClientController.launchMcpOAuthCustomTabs(authorizationEndpoint, cimdClientIdUrl, resource, scope)

    internal suspend fun requestMcpToolApproval(request: McpToolApprovalRequest): McpApprovalChoice = mcpClientController.requestMcpToolApproval(request)

    // ---- Delegates -> HarmonyDownloadStorageController ----

    fun getCachedOrComputeModelSha256(file: File): Pair<String, Boolean> = downloadStorageController.getCachedOrComputeModelSha256(file)

    internal fun observeSharedDownloadBus() = downloadStorageController.observeSharedDownloadBus()

    internal fun observeWorkDownloads() = downloadStorageController.observeWorkDownloads()

    internal suspend fun onDownloadCompletedRefresh() = downloadStorageController.onDownloadCompletedRefresh()

    fun isActiveNetworkMetered(): Boolean = downloadStorageController.isActiveNetworkMetered()

    fun downloadOptionalCatalogPack(filename: String): Boolean = downloadStorageController.downloadOptionalCatalogPack(filename)

    fun downloadMatchingSwiftOverlay(): String = downloadStorageController.downloadMatchingSwiftOverlay()

    fun startV5aUpgrade(): String = downloadStorageController.startV5aUpgrade()

    fun refreshLocalModels() = downloadStorageController.refreshLocalModels()

    fun resumePausedDownloads(): Int = downloadStorageController.resumePausedDownloads()

    internal fun withDerivedEngineState(state: HarmonyUiState): HarmonyUiState = downloadStorageController.withDerivedEngineState(state)

    fun cleanOrphanTempFiles() = downloadStorageController.cleanOrphanTempFiles()

    fun refreshRemoteManifest() = downloadStorageController.refreshRemoteManifest()

    fun setWifiOnlyDownloads(enabled: Boolean) = downloadStorageController.setWifiOnlyDownloads(enabled)

    fun setOnboardingOptions(
        engram: EngramChoice = _ui.value.onboardingEngram,
        includeDflash2: Boolean = _ui.value.onboardingIncludeDflash2,
        includeVision: Boolean = _ui.value.onboardingIncludeVision,
    ) = downloadStorageController.setOnboardingOptions(engram, includeDflash2, includeVision)

    fun setOnboardingIncludeImagePack(include: Boolean) = downloadStorageController.setOnboardingIncludeImagePack(include)

    fun startOneTapOnboardingDownload(
        preferMaxQuality: Boolean? = null,
        includeImagePack: Boolean? = null,
    ) = downloadStorageController.startOneTapOnboardingDownload(preferMaxQuality, includeImagePack)

    internal fun startOneTapOnboardingDownloadWithStatus(
        preferMaxQuality: Boolean? = null,
        includeImagePack: Boolean? = null,
    ): String = downloadStorageController.startOneTapOnboardingDownloadWithStatus(preferMaxQuality, includeImagePack)

    fun startRecommendedDownload(
        preferMaxQuality: Boolean = false,
        includeImagePack: Boolean = false,
    ) = downloadStorageController.startRecommendedDownload(preferMaxQuality, includeImagePack)

    fun selectImagePackMode(packId: String) = downloadStorageController.selectImagePackMode(packId)

    fun removeImagePack(pack: ImageModelPack) = downloadStorageController.removeImagePack(pack)

    fun startOptionalImagePackDownload(
        pack: ImageModelPack = ImageModelCatalog.defaultOfficialPack(),
    ): String = downloadStorageController.startOptionalImagePackDownload(pack)

    fun startPackDownload(packId: HarmonyPackId): String = downloadStorageController.startPackDownload(packId)

    fun startOptionalVoicePackDownload(): String = downloadStorageController.startOptionalVoicePackDownload()

    fun pausePackDownload(packId: HarmonyPackId) = downloadStorageController.pausePackDownload(packId)

    fun removePack(packId: HarmonyPackId) = downloadStorageController.removePack(packId)

    fun removeVoicePack() = downloadStorageController.removeVoicePack()

    fun removeCorePack() = downloadStorageController.removeCorePack()

    fun selectActiveEngram(filename: String) = downloadStorageController.selectActiveEngram(filename)

    fun pauseOnboardingDownloads() = downloadStorageController.pauseOnboardingDownloads()

    fun startArtifactDownload(artifact: ModelArtifact) = downloadStorageController.startArtifactDownload(artifact)

    fun cancelArtifactDownload(filename: String) = downloadStorageController.cancelArtifactDownload(filename)

    fun selectActiveTrunk(filename: String) = downloadStorageController.selectActiveTrunk(filename)

    fun importCustomFileForDraft(
        uri: Uri,
        profileId: String,
        role: ModelRole,
        onComplete: (File?, HarmonyBinaryValidator.ValidationResult) -> Unit,
    ) = downloadStorageController.importCustomFileForDraft(uri, profileId, role, onComplete)

    fun mountCustomFileZeroCopyForDraft(
        uri: Uri,
        role: ModelRole,
        onComplete: (String?, String, Boolean, HarmonyBinaryValidator.ValidationResult) -> Unit,
    ) = downloadStorageController.mountCustomFileZeroCopyForDraft(uri, role, onComplete)

    fun releaseUnreferencedDraftSafGrants(
        candidateUris: Set<String>,
        keptUris: Set<String> = emptySet(),
    ) = downloadStorageController.releaseUnreferencedDraftSafGrants(candidateUris, keptUris)

    fun validateLocalCustomPath(
        path: String,
        role: ModelRole,
    ): HarmonyBinaryValidator.ValidationResult = downloadStorageController.validateLocalCustomPath(path, role)

    fun enqueueCustomUrlDownload(
        url: String,
        profileId: String,
        role: ModelRole,
    ): Result<File> = downloadStorageController.enqueueCustomUrlDownload(url, profileId, role)

    fun saveCustomProfile(profile: CustomModelProfile, activate: Boolean = true) = downloadStorageController.saveCustomProfile(profile, activate)

    fun activateCustomProfile(profileId: String) = downloadStorageController.activateCustomProfile(profileId)

    fun switchToOfficialHarmonyModel() = downloadStorageController.switchToOfficialHarmonyModel()

    fun deleteCustomProfile(profileId: String) = downloadStorageController.deleteCustomProfile(profileId)

    fun importModelFromSaf(uri: Uri) = downloadStorageController.importModelFromSaf(uri)

    fun importByomImagePackFromSaf(
        uri: Uri,
        isArabic: Boolean,
        onComplete: (Boolean, String) -> Unit,
    ) = downloadStorageController.importByomImagePackFromSaf(uri, isArabic, onComplete)

    fun verifyLocalArtifact(file: File, expectedSha256: String) = downloadStorageController.verifyLocalArtifact(file, expectedSha256)

    fun deleteLocalArtifact(file: File) = downloadStorageController.deleteLocalArtifact(file)

    fun setCustomExternalDir(path: String) = downloadStorageController.setCustomExternalDir(path)

    // ---- Delegates -> HarmonyCreativeMediaController ----

    internal fun officeWorkspaceDir(isIncognito: Boolean): File = creativeMediaController.officeWorkspaceDir(isIncognito)

    internal fun clearIncognitoOfficeWorkspace() = creativeMediaController.clearIncognitoOfficeWorkspace()

    internal fun clearPendingAttachmentSourceTracking(
        clearAttachments: Boolean = true,
        clearDocuments: Boolean = true,
    ) = creativeMediaController.clearPendingAttachmentSourceTracking(clearAttachments, clearDocuments)

    internal suspend fun materializeSlotResult(
        slotId: String,
        ok: Boolean,
        outPath: String,
        errMsg: String,
        cancelled: Boolean,
        isIncognito: Boolean,
        modelLabel: String,
    ): ImageRenderSlotResult = creativeMediaController.materializeSlotResult(slotId, ok, outPath, errMsg, cancelled, isIncognito, modelLabel)

    fun openArtifact(artifact: WebArtifact) = creativeMediaController.openArtifact(artifact)

    fun closeArtifact() = creativeMediaController.closeArtifact()

    fun evaluateAttachedDocumentContextFit(): DocumentContextFitAdvice? = creativeMediaController.evaluateAttachedDocumentContextFit()

    fun applyDocumentContextAutoFit(targetContextTokens: Int) = creativeMediaController.applyDocumentContextAutoFit(targetContextTokens)

    fun estimateImageEtaMs(
        packId: String,
        width: Int,
        height: Int,
        steps: Int,
        stage: ImageEtaStage = ImageEtaStage.DENOISING,
        completedSteps: Int = 0,
    ): Long = creativeMediaController.estimateImageEtaMs(packId, width, height, steps, stage, completedSteps)

    internal fun cacheAttachmentAsync(att: MediaAttachment, isIncognitoOverride: Boolean = false) = creativeMediaController.cacheAttachmentAsync(att, isIncognitoOverride)

    internal fun speculativelyPrewarmImageOcr(att: MediaAttachment) = creativeMediaController.speculativelyPrewarmImageOcr(att)

    internal fun speculativelyPrewarmDocumentChunks(doc: AttachedDocument) = creativeMediaController.speculativelyPrewarmDocumentChunks(doc)

    fun attachImageUri(uri: Uri) = creativeMediaController.attachImageUri(uri)

    fun attachCameraFile(file: File) = creativeMediaController.attachCameraFile(file)

    fun attachCameraBitmap(bitmap: Bitmap) = creativeMediaController.attachCameraBitmap(bitmap)

    fun attachVideoUri(uri: Uri) = creativeMediaController.attachVideoUri(uri)

    fun removeAttachment(index: Int) = creativeMediaController.removeAttachment(index)

    fun attachDocumentUri(uri: Uri, mimeHint: String = "") = creativeMediaController.attachDocumentUri(uri, mimeHint)

    fun removePendingDocument(index: Int) = creativeMediaController.removePendingDocument(index)

    fun flagGeneratedImage(messageId: String, category: String, note: String, redactLocally: Boolean) = creativeMediaController.flagGeneratedImage(messageId, category, note, redactLocally)

    fun pinGeneratedImageForEdit(mediaRef: String) = creativeMediaController.pinGeneratedImageForEdit(mediaRef)

    fun armMingCharacterRiggingPreset(subjectHint: String = "") = creativeMediaController.armMingCharacterRiggingPreset(subjectHint)

    fun applyMingBboxLayerPrompt(targets: List<com.harmony.qwen4.image.LayerBboxTarget>): String = creativeMediaController.applyMingBboxLayerPrompt(targets)

    fun cancelImageGeneration() = creativeMediaController.cancelImageGeneration()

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
    ) = creativeMediaController.startConversationalImageGeneration(convId, convTitle, sessionMemorySnapshot, snapshotToPersist, priorMessages, userMsg, rawPrompt, aspectRatio, referenceMediaRef, isPhotoEdit, isIncognito, clearComposer, clearPendingAttachments, preferredPackIdOverride, stepsOverride, enableMingPromptEnhanceOverride, qualityMode, transparentRgbaOverride, flux2StudioConfigOverride)

    internal fun handleImageProgressBroadcast(intent: Intent) = creativeMediaController.handleImageProgressBroadcast(intent)

    internal fun handleImageResultBroadcast(intent: Intent) = creativeMediaController.handleImageResultBroadcast(intent)

    internal fun decodeDataUriBitmap(dataUri: String): Bitmap? = creativeMediaController.decodeDataUriBitmap(dataUri)

    internal fun decodeBase64OrDataUriBitmap(raw: String): Bitmap? = creativeMediaController.decodeBase64OrDataUriBitmap(raw)

    fun setSafWorkspaceUri(treeUri: Uri): Boolean = creativeMediaController.setSafWorkspaceUri(treeUri)

    fun setArabicTypographyHarmonizerEnabled(enabled: Boolean) = creativeMediaController.setArabicTypographyHarmonizerEnabled(enabled)

    fun setMingPromptEnhanceEnabled(enabled: Boolean) = creativeMediaController.setMingPromptEnhanceEnabled(enabled)

    fun setImageTransparentRgbaEnabled(enabled: Boolean) = creativeMediaController.setImageTransparentRgbaEnabled(enabled)

    fun setFlux2SnapbackLockEnabled(enabled: Boolean) = creativeMediaController.setFlux2SnapbackLockEnabled(enabled)

    fun setFlux2FacefixEnabled(enabled: Boolean) = creativeMediaController.setFlux2FacefixEnabled(enabled)

    fun setFlux2Stream2SlotEnabled(enabled: Boolean) = creativeMediaController.setFlux2Stream2SlotEnabled(enabled)

    fun setFlux2VaeTiledBpbEnabled(enabled: Boolean) = creativeMediaController.setFlux2VaeTiledBpbEnabled(enabled)

    fun setFlux2VaeTilePx(tilePx: Int) = creativeMediaController.setFlux2VaeTilePx(tilePx)

    fun setFlux2DiffDiffusionEnabled(enabled: Boolean) = creativeMediaController.setFlux2DiffDiffusionEnabled(enabled)

    fun setFlux2Taef2PreviewEnabled(enabled: Boolean) =
        creativeMediaController.setFlux2Taef2PreviewEnabled(enabled)

    fun setFlux2UpscalerChoice(choice: com.harmony.qwen4.image.ImageUpscalerModelChoice) =
        creativeMediaController.setFlux2UpscalerChoice(choice)

    fun setFlux2AutoUpscale4xEnabled(enabled: Boolean) =
        creativeMediaController.setFlux2AutoUpscale4xEnabled(enabled)

    fun upscaleGeneratedImage4x(
        messageId: String,
        mediaRef: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) = creativeMediaController.upscaleGeneratedImage4x(messageId, mediaRef, onResult)

    internal fun cleanupStagedFlux2TempFiles(cfg: com.harmony.qwen4.image.Flux2StudioConfig?) = creativeMediaController.cleanupStagedFlux2TempFiles(cfg)

    fun stagePickedPhotoForInpaint(uri: Uri, onReady: (String?) -> Unit) = creativeMediaController.stagePickedPhotoForInpaint(uri, onReady)

    fun startFlux2BrushInpaint(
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
    ) = creativeMediaController.startFlux2BrushInpaint(canvasMediaRef, prompt, strokes, canvasWidth, canvasHeight, denoiseStrength, maskFeatherPx, snapbackLock, diffDiffusion, facefixEnabled)

    fun reharmonizeArabicImage(
        messageId: String,
        mediaRef: String,
        arabicText: String,
        preset: ArabicTypographyPreset,
        offsetNormX: Float = 0f,
        offsetNormY: Float = 0f,
    ) = creativeMediaController.reharmonizeArabicImage(messageId, mediaRef, arabicText, preset, offsetNormX, offsetNormY)

    fun clearSafWorkspace() = creativeMediaController.clearSafWorkspace()

    fun applyFuzzyPatchToSafWorkspaceFile(
        relativePath: String,
        search: String,
        replace: String,
        replaceAll: Boolean = false,
        onDone: (com.harmony.qwen4.data.EditPatchResult) -> Unit,
    ) = creativeMediaController.applyFuzzyPatchToSafWorkspaceFile(relativePath, search, replace, replaceAll, onDone)

    fun undoLastSafWorkspaceEdit(onDone: (Boolean, String) -> Unit) = creativeMediaController.undoLastSafWorkspaceEdit(onDone)

    fun runSlideToPptxFromUri(uri: Uri) = creativeMediaController.runSlideToPptxFromUri(uri)

    fun runPictureToCodeFromUri(uri: Uri, brief: String = "") = creativeMediaController.runPictureToCodeFromUri(uri, brief)

    fun runVisualFirstPromptToCode(
        brief: String,
        viewport: PreviewViewportPreset = PreviewViewportPreset.MOBILE,
    ) = creativeMediaController.runVisualFirstPromptToCode(brief, viewport)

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
    ) = creativeMediaController.executeLivePictureToCodeOnBitmap(bmp, path, brief, viewport, waraqaOcrText, visualDirectionPrompt, zipPrefix, isAr, waitForEngineResume, sessionEpoch)

    fun saveStudioFileToSafWorkspace(
        file: File,
        mimeType: String,
        onDone: (Boolean, String) -> Unit,
    ) = creativeMediaController.saveStudioFileToSafWorkspace(file, mimeType, onDone)

    internal fun decodeStudioBitmapFromUri(uri: Uri, maxSidePx: Int): Bitmap? = creativeMediaController.decodeStudioBitmapFromUri(uri, maxSidePx)

    // ---- Delegates -> HarmonyMemoryHistoryController ----

    fun exportCurrentConversationMarkdown(): ConversationMarkdownExport = memoryHistoryController.exportCurrentConversationMarkdown()

    fun searchLocalLsc(query: String, limit: Int = 8): List<LscSearchHit> = memoryHistoryController.searchLocalLsc(query, limit)

    fun clearAllLocalChatsAndMedia() = memoryHistoryController.clearAllLocalChatsAndMedia()

    fun setMemoryEnabled(enabled: Boolean) = memoryHistoryController.setMemoryEnabled(enabled)

    fun setMemoryAutoLearn(enabled: Boolean) = memoryHistoryController.setMemoryAutoLearn(enabled)

    fun toggleIncognitoChat() = memoryHistoryController.toggleIncognitoChat()

    internal fun cleanupIncognitoSessionArtifacts(clearFullExports: Boolean = false) = memoryHistoryController.cleanupIncognitoSessionArtifacts(clearFullExports)

    fun addManualMemory(category: MemoryCategory, content: String, pinned: Boolean = false) = memoryHistoryController.addManualMemory(category, content, pinned)

    fun editManualMemory(id: String, category: MemoryCategory, content: String, pinned: Boolean) = memoryHistoryController.editManualMemory(id, category, content, pinned)

    fun toggleMemoryPinned(id: String) = memoryHistoryController.toggleMemoryPinned(id)

    fun deleteManualMemory(id: String) = memoryHistoryController.deleteManualMemory(id)

    fun undoLastMemoryMutation() = memoryHistoryController.undoLastMemoryMutation()

    fun dismissMemoryFeedback() = memoryHistoryController.dismissMemoryFeedback()

    fun exportMemoriesJson(): String = memoryHistoryController.exportMemoriesJson()

    fun clearAllMemoriesOnly() = memoryHistoryController.clearAllMemoriesOnly()

    fun forkConversationFrom(messageId: String) = memoryHistoryController.forkConversationFrom(messageId)

    internal fun cancelLoadEarlierMessages() = memoryHistoryController.cancelLoadEarlierMessages()

    fun newChat() = memoryHistoryController.newChat()

    fun clearChat() = memoryHistoryController.clearChat()

    fun selectConversation(convId: String) = memoryHistoryController.selectConversation(convId)

    fun loadEarlierMessages() = memoryHistoryController.loadEarlierMessages()

    fun togglePinConversation(convId: String) = memoryHistoryController.togglePinConversation(convId)

    fun renameConversation(convId: String, newTitle: String) = memoryHistoryController.renameConversation(convId, newTitle)

    fun deleteConversation(convId: String) = memoryHistoryController.deleteConversation(convId)

    fun undoDeleteConversation() = memoryHistoryController.undoDeleteConversation()

    fun dismissUndoDelete() = memoryHistoryController.dismissUndoDelete()

    fun setHistorySearchQuery(query: String) = memoryHistoryController.setHistorySearchQuery(query)

    fun exportActiveConversationMarkdown(): String = memoryHistoryController.exportActiveConversationMarkdown()

    fun compactConversationInPlace() = memoryHistoryController.compactConversationInPlace()

    fun summarizeAndContinue() = memoryHistoryController.summarizeAndContinue()

    internal fun loadInitialChatHistory() = memoryHistoryController.loadInitialChatHistory()

    internal fun persistIncrementalTurn(
        convId: String,
        title: String,
        touchedMessages: List<ChatMessage>,
        allLoadedMessages: List<ChatMessage>,
        clearDraft: Boolean = false,
        memorySnapshotToSave: String? = null,
        isIncognitoOverride: Boolean = false,
        checkpointCoordinator: StreamTurnCheckpointCoordinator? = null,
    ) = memoryHistoryController.persistIncrementalTurn(convId, title, touchedMessages, allLoadedMessages, clearDraft, memorySnapshotToSave, isIncognitoOverride, checkpointCoordinator)

    internal fun persistActiveConversation(
        convId: String,
        title: String,
        messages: List<ChatMessage>,
        isIncognitoOverride: Boolean = false,
        checkpointCoordinator: StreamTurnCheckpointCoordinator? = null,
    ) = memoryHistoryController.persistActiveConversation(convId, title, messages, isIncognitoOverride, checkpointCoordinator)

    internal fun scheduleTier2IdleReflection(convId: String, recentUserTurns: List<String>) = memoryHistoryController.scheduleTier2IdleReflection(convId, recentUserTurns)

    internal fun computeContextTokens(
        messages: List<ChatMessage>,
        compactedSummary: String = _ui.value.compactedSummary,
        compactedUpToSeq: Int = _ui.value.compactedUpToSeq,
    ): Int = memoryHistoryController.computeContextTokens(messages, compactedSummary, compactedUpToSeq)

    fun flagAssistantMessage(messageId: String, category: String, note: String, redactLocally: Boolean) = memoryHistoryController.flagAssistantMessage(messageId, category, note, redactLocally)

    // ---- Delegates -> HarmonyEngineLifecycleController ----

    internal suspend fun isDeviceReadyForTypingPrewarmIo(): Boolean = engineLifecycleController.isDeviceReadyForTypingPrewarmIo()

    internal suspend fun isDeviceBatteryThermalReadyForColdWakeIo(): Boolean = engineLifecycleController.isDeviceBatteryThermalReadyForColdWakeIo()

    internal fun registerEngineReceiver() = engineLifecycleController.registerEngineReceiver()

    internal fun registerBatteryShutdownReceiver() = engineLifecycleController.registerBatteryShutdownReceiver()

    internal fun checkLmkdSelfHeal() = engineLifecycleController.checkLmkdSelfHeal()

    internal fun runSafeDeviceProbe() = engineLifecycleController.runSafeDeviceProbe()

    fun runFastRpcSelfTest() = engineLifecycleController.runFastRpcSelfTest()

    fun onUiMemoryTrim(level: Int = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) = engineLifecycleController.onUiMemoryTrim(level)

    internal fun executeElasticTrim(level: ElasticTrimLevel) = engineLifecycleController.executeElasticTrim(level)

    internal fun bindToEngineServiceIfNeeded() = engineLifecycleController.bindToEngineServiceIfNeeded()

    internal fun unbindEngineServiceSafely() = engineLifecycleController.unbindEngineServiceSafely()

    internal fun hasInstalledCoreTrunk(s: HarmonyUiState): Boolean = engineLifecycleController.hasInstalledCoreTrunk(s)

    internal fun handleUnexpectedEngineDeath(source: String) = engineLifecycleController.handleUnexpectedEngineDeath(source)

    internal fun acquireStreamKeepAlive(convTitle: String) = engineLifecycleController.acquireStreamKeepAlive(convTitle)

    internal fun releaseStreamKeepAlive() = engineLifecycleController.releaseStreamKeepAlive()

    internal fun startTelemetryPolling() = engineLifecycleController.startTelemetryPolling()

    internal fun readBatteryOptIgnored(): Boolean = engineLifecycleController.readBatteryOptIgnored()

    internal fun scheduleTypingPrewarm(draftText: String) = engineLifecycleController.scheduleTypingPrewarm(draftText)

    internal suspend fun buildDeferredTypingPrewarmSnapshot(
        expectedEpoch: Long,
        expectedDraftText: String,
        includeZoneBMemory: Boolean,
    ): TypingPrewarmSnapshot? = engineLifecycleController.buildDeferredTypingPrewarmSnapshot(expectedEpoch, expectedDraftText, includeZoneBMemory)

    fun cancelTypingPrewarm(resetFingerprint: Boolean = false) = engineLifecycleController.cancelTypingPrewarm(resetFingerprint)

    fun setEndpointMode(mode: EndpointMode) = engineLifecycleController.setEndpointMode(mode)

    fun enterPreviewDemoMode() = engineLifecycleController.enterPreviewDemoMode()

    fun setCustomEndpoint(url: String, apiKey: String) = engineLifecycleController.setCustomEndpoint(url, apiKey)

    fun setKeepEngineLoaded(enabled: Boolean) = engineLifecycleController.setKeepEngineLoaded(enabled)

    fun setMaxContext(tokens: Int) = engineLifecycleController.setMaxContext(tokens)

    fun applyMaxContextAndRestart(tokens: Int) = engineLifecycleController.applyMaxContextAndRestart(tokens)

    fun applyEngineSettingsAndRestart() = engineLifecycleController.applyEngineSettingsAndRestart()

    fun setSwiftOverlayEnabled(enabled: Boolean) = engineLifecycleController.setSwiftOverlayEnabled(enabled)

    fun setRsiPreset(preset: RsiPreset) = engineLifecycleController.setRsiPreset(preset)

    fun dismissV4MigrationBanner() = engineLifecycleController.dismissV4MigrationBanner()

    fun setPrefixCacheRamSlots(slots: Int) = engineLifecycleController.setPrefixCacheRamSlots(slots)

    fun setMoeTopK(topK: Int) = engineLifecycleController.setMoeTopK(topK)

    fun setPrefillGpuShare(pct: Int) = engineLifecycleController.setPrefillGpuShare(pct)

    fun setDraftAdaptiveEnabled(enabled: Boolean) = engineLifecycleController.setDraftAdaptiveEnabled(enabled)

    fun setDraftTreeEnabled(enabled: Boolean) = engineLifecycleController.setDraftTreeEnabled(enabled)

    fun setTypingPrewarmEnabled(enabled: Boolean) = engineLifecycleController.setTypingPrewarmEnabled(enabled)

    fun setStateCacheEnabled(enabled: Boolean) = engineLifecycleController.setStateCacheEnabled(enabled)

    fun setTwoPassPrefillEnabled(enabled: Boolean) = engineLifecycleController.setTwoPassPrefillEnabled(enabled)

    fun setShowPerformanceStats(enabled: Boolean) = engineLifecycleController.setShowPerformanceStats(enabled)

    fun setV8AutoEffortEnabled(enabled: Boolean) = engineLifecycleController.setV8AutoEffortEnabled(enabled)

    fun setV8NoiseGateEnabled(enabled: Boolean) = engineLifecycleController.setV8NoiseGateEnabled(enabled)

    fun setMoeCacheMode(mode: MoeCacheMode) = engineLifecycleController.setMoeCacheMode(mode)

    fun setAceColdMissSkipEnabled(enabled: Boolean) = engineLifecycleController.setAceColdMissSkipEnabled(enabled)

    fun refreshAceGspVerificationStatus() = engineLifecycleController.refreshAceGspVerificationStatus()

    fun importAceGspFromUri(uri: Uri, onComplete: (Boolean, String) -> Unit = { _, _ -> }) = engineLifecycleController.importAceGspFromUri(uri, onComplete)

    fun setHorizonKvRefreshMode(mode: HorizonKvRefreshMode) = engineLifecycleController.setHorizonKvRefreshMode(mode)

    fun setKvAeadEncryptionEnabled(enabled: Boolean) = engineLifecycleController.setKvAeadEncryptionEnabled(enabled)

    fun setStrictFastPathEnabled(enabled: Boolean) = engineLifecycleController.setStrictFastPathEnabled(enabled)

    internal suspend fun notifyRunningLocalEngineCryptoShred(reason: String): Pair<String, Boolean> = engineLifecycleController.notifyRunningLocalEngineCryptoShred(reason)

    fun triggerManualKvCryptoShred() = engineLifecycleController.triggerManualKvCryptoShred()

    fun refreshRuntimeComplianceCheck() = engineLifecycleController.refreshRuntimeComplianceCheck()

    internal fun cancelActiveLeaseJobForSessionChange() = engineLifecycleController.cancelActiveLeaseJobForSessionChange()

    fun clearSessionCache() = engineLifecycleController.clearSessionCache()

    fun clearPrefixCache() = engineLifecycleController.clearPrefixCache()

    internal fun autoStartColdEngineIfReady() = engineLifecycleController.autoStartColdEngineIfReady()

    internal fun readBatteryInfo(): Pair<Int, Boolean> = engineLifecycleController.readBatteryInfo()

    internal fun readCurrentThermalStatus(): Int = engineLifecycleController.readCurrentThermalStatus()

    fun startEngine(isAutoRebind: Boolean = false) = engineLifecycleController.startEngine(isAutoRebind)

    fun stopEngine() = engineLifecycleController.stopEngine()

    fun setPort(portText: String) = engineLifecycleController.setPort(portText)

    fun setLocalApiServerEnabled(enabled: Boolean) = engineLifecycleController.setLocalApiServerEnabled(enabled)

    fun setLanEnabled(enabled: Boolean) = engineLifecycleController.setLanEnabled(enabled)

    internal fun effectiveLocalServiceApiKey(s: HarmonyUiState): String = engineLifecycleController.effectiveLocalServiceApiKey(s)

    internal fun effectiveLocalBindHost(s: HarmonyUiState): String = engineLifecycleController.effectiveLocalBindHost(s)

    fun buildLocalApiServerConfig(): LocalApiServerConfig = engineLifecycleController.buildLocalApiServerConfig()

    internal fun reconfigureRunningEngineLocalApi() = engineLifecycleController.reconfigureRunningEngineLocalApi()

    fun regenerateApiKey() = engineLifecycleController.regenerateApiKey()

    fun regenerateEphemeralLanToken() = engineLifecycleController.regenerateEphemeralLanToken()

    fun refreshLanIpAddress() = engineLifecycleController.refreshLanIpAddress()

    fun setApiHubKeepAwake(enabled: Boolean) = engineLifecycleController.setApiHubKeepAwake(enabled)

    fun clearApiKey() = engineLifecycleController.clearApiKey()

    fun buildHermesConfigSnippet(): String = engineLifecycleController.buildHermesConfigSnippet()

    fun buildTermuxPythonSnippet(): String = engineLifecycleController.buildTermuxPythonSnippet()

    internal fun currentSiliconFingerprintKey(): String = engineLifecycleController.currentSiliconFingerprintKey()

    fun dismissSiliconSanityBanner() = engineLifecycleController.dismissSiliconSanityBanner()

    fun runSiliconSanityCheck(manual: Boolean = true) = engineLifecycleController.runSiliconSanityCheck(manual)

    fun buildPiiFreeDiagnostics(): String = engineLifecycleController.buildPiiFreeDiagnostics()

    // ---- Delegates -> HarmonyChatGenerationController ----

    internal fun markTurnSupersededBySteer(turnId: Long) = chatGenerationController.markTurnSupersededBySteer(turnId)

    internal fun consumeTurnSupersededBySteer(turnId: Long): Boolean = chatGenerationController.consumeTurnSupersededBySteer(turnId)

    internal fun clearSteerSupersededTurns() = chatGenerationController.clearSteerSupersededTurns()

    internal fun clearActiveStreamingState() = chatGenerationController.clearActiveStreamingState()

    fun setAgentRestartRecoveryEnabled(enabled: Boolean) = chatGenerationController.setAgentRestartRecoveryEnabled(enabled)

    fun resumePausedAgents(): Int = chatGenerationController.resumePausedAgents()

    fun updateComposerText(text: String) = chatGenerationController.updateComposerText(text)

    fun updateComposerTextFromIme(text: String) = chatGenerationController.updateComposerTextFromIme(text)

    internal fun scheduleDraftSave(text: String) = chatGenerationController.scheduleDraftSave(text)

    fun setReasoningEffort(effort: String) = chatGenerationController.setReasoningEffort(effort)

    fun setThinkingMode(mode: ThinkingMode) = chatGenerationController.setThinkingMode(mode)

    fun cycleThinkingMode() = chatGenerationController.cycleThinkingMode()

    fun setVisionPreset(preset: VisionPreset) = chatGenerationController.setVisionPreset(preset)

    fun setHybridArabicVisionGrounding(enabled: Boolean) = chatGenerationController.setHybridArabicVisionGrounding(enabled)

    fun cycleVisionPreset() = chatGenerationController.cycleVisionPreset()

    fun setResponseStyle(style: ResponseStyle) = chatGenerationController.setResponseStyle(style)

    fun setCustomInstructions(raw: String) = chatGenerationController.setCustomInstructions(raw)

    fun launchCrossDeviceWorkflow(
        template: CrossDeviceWorkflowTemplate,
        inputPayload: String = "",
        targetHandle: String = "",
        pushToRemoteDesktop: Boolean = true,
        onFeedback: (String) -> Unit = {},
    ): String = chatGenerationController.launchCrossDeviceWorkflow(template, inputPayload, targetHandle, pushToRemoteDesktop, onFeedback)

    fun resolveCrossDeviceConfirmation(taskId: String, approved: Boolean) = chatGenerationController.resolveCrossDeviceConfirmation(taskId, approved)

    fun setAgentMode(mode: AgentMode) = chatGenerationController.setAgentMode(mode)

    fun toggleReadLinkUrl(url: String) = chatGenerationController.toggleReadLinkUrl(url)

    fun setCustomSearchEndpoint(url: String) = chatGenerationController.setCustomSearchEndpoint(url)

    fun setSearxngUrl(url: String) = chatGenerationController.setSearxngUrl(url)

    fun setJsMarkdownReaderEnabled(enabled: Boolean) = chatGenerationController.setJsMarkdownReaderEnabled(enabled)

    fun setWebResearchEnabled(enabled: Boolean) = chatGenerationController.setWebResearchEnabled(enabled)

    fun setWebSearchProvider(provider: WebSearchProvider) = chatGenerationController.setWebSearchProvider(provider)

    fun setTavilySearchDepth(depth: String) = chatGenerationController.setTavilySearchDepth(depth)

    fun setSerialTeamWebEnabled(enabled: Boolean) = chatGenerationController.setSerialTeamWebEnabled(enabled)

    fun saveTavilyApiKey(rawKey: String, onDone: (Boolean) -> Unit = {}) = chatGenerationController.saveTavilyApiKey(rawKey, onDone)

    fun clearTavilyApiKey() = chatGenerationController.clearTavilyApiKey()

    fun handleIncomingShareText(text: String) = chatGenerationController.handleIncomingShareText(text)

    fun handleIncomingProcessText(text: String) = chatGenerationController.handleIncomingProcessText(text)

    fun handleShortcutAction(action: String, requireExplicitConfirmation: Boolean = false) = chatGenerationController.handleShortcutAction(action, requireExplicitConfirmation)

    fun consumePendingPhotoQaShortcut() = chatGenerationController.consumePendingPhotoQaShortcut()

    fun handleAssistLaunch(
        queryText: String = "",
        assistPackage: String = "",
        launchVoice: Boolean = false,
    ) = chatGenerationController.handleAssistLaunch(queryText, assistPackage, launchVoice)

    fun askQwenToFixArtifact(artifact: WebArtifact, errorMsg: String) = chatGenerationController.askQwenToFixArtifact(artifact, errorMsg)

    fun setQuotedReply(message: ChatMessage) = chatGenerationController.setQuotedReply(message)

    fun clearQuotedReply() = chatGenerationController.clearQuotedReply()

    fun queueFollowUpPrompt(rawPrompt: String = _ui.value.composerText) = chatGenerationController.queueFollowUpPrompt(rawPrompt)

    internal fun abortGenerationForSteer() = chatGenerationController.abortGenerationForSteer()

    internal fun cancelPendingSendPrepForSteer() = chatGenerationController.cancelPendingSendPrepForSteer()

    fun steerWithPrompt(rawPrompt: String = _ui.value.composerText) = chatGenerationController.steerWithPrompt(rawPrompt)

    fun steerQueuedPrompt(itemId: String) = chatGenerationController.steerQueuedPrompt(itemId)

    fun editQueuedPrompt(itemId: String) = chatGenerationController.editQueuedPrompt(itemId)

    fun removeQueuedPrompt(itemId: String) = chatGenerationController.removeQueuedPrompt(itemId)

    fun sendMessage() = chatGenerationController.sendMessage()

    fun sendMessageWithPrompt(prompt: String) = chatGenerationController.sendMessageWithPrompt(prompt)

    internal fun sendMessageInternal(
        rawPrompt: String,
        clearComposer: Boolean,
        voiceMode: Boolean = false,
        explicitAttachments: List<MediaAttachment>? = null,
    ) = chatGenerationController.sendMessageInternal(rawPrompt, clearComposer, voiceMode, explicitAttachments)

    internal fun completeSendMessageInternal(
        state: HarmonyUiState,
        atts: List<MediaAttachment>,
        docs: List<AttachedDocument>,
        prompt: String,
        clearComposer: Boolean,
        voiceMode: Boolean,
        explicitAttachments: List<MediaAttachment>?,
        prewarmedChunksByDocId: Map<String, List<DocumentChunk>>,
        overrideConvId: String? = null,
        preFetchedZoneBRecall: MemoryPromptComposer.ZoneBRecall? = null,
        preFetchedLargeDocBlocks: List<String>? = null,
        preFetchedFollowUpDocBlock: String? = null,
    ) = chatGenerationController.completeSendMessageInternal(state, atts, docs, prompt, clearComposer, voiceMode, explicitAttachments, prewarmedChunksByDocId, overrideConvId, preFetchedZoneBRecall, preFetchedLargeDocBlocks, preFetchedFollowUpDocBlock)

    fun regenerateFrom(assistantMessageId: String) = chatGenerationController.regenerateFrom(assistantMessageId)

    fun continueInterruptedMessage(assistantMessageId: String) = chatGenerationController.continueInterruptedMessage(assistantMessageId)

    fun editAndResend(userMessageId: String, newText: String) = chatGenerationController.editAndResend(userMessageId, newText)

    internal fun launchAssistantGeneration(
        convId: String,
        convTitle: String,
        promptHistory: List<ChatMessage>,
        assistantMsgId: String,
        hadMedia: Boolean,
        voiceMode: Boolean = false,
        agentMode: AgentMode = AgentMode.OFF,
        singleLinkUrl: String? = null,
        hasAttachedDocuments: Boolean = false,
        preGenerationDbWork: (suspend () -> Unit)? = null,
    ) = chatGenerationController.launchAssistantGeneration(convId, convTitle, promptHistory, assistantMsgId, hadMedia, voiceMode, agentMode, singleLinkUrl, hasAttachedDocuments, preGenerationDbWork)

    internal fun postBackgroundReplyReadyNotification(convId: String, title: String, replyBody: String) = chatGenerationController.postBackgroundReplyReadyNotification(convId, title, replyBody)

    fun abortGeneration() = chatGenerationController.abortGeneration()

    internal fun updateAssistantMessage(id: String, transform: (ChatMessage) -> ChatMessage) = chatGenerationController.updateAssistantMessage(id, transform)

    fun dispatchSafeAndroidIntent(toolName: String, argsJson: String): SafeIntentResult = chatGenerationController.dispatchSafeAndroidIntent(toolName, argsJson)

    fun cancelAgentTask(taskId: String) = chatGenerationController.cancelAgentTask(taskId)

    fun cancelAllBackgroundAgents() = chatGenerationController.cancelAllBackgroundAgents()

    fun resolvePendingWebApproval(approved: Boolean) = chatGenerationController.resolvePendingWebApproval(approved)

    fun setCuaExecutionMode(mode: CuaExecutionMode) = chatGenerationController.setCuaExecutionMode(mode)

    fun dismissTeachGuideStep() = chatGenerationController.dismissTeachGuideStep()

    fun resolveUncertainAgentTask(taskId: String, confirmedExecuted: Boolean) = chatGenerationController.resolveUncertainAgentTask(taskId, confirmedExecuted)

    fun launchParallelWebCua(
        title: String,
        url: String,
        userPrompt: String,
        maxRiskTier: TaskRiskTier = TaskRiskTier.READ_ONLY,
        executionMode: CuaExecutionMode = parallelOrchestrator.cuaExecutionMode,
    ): String = chatGenerationController.launchParallelWebCua(title, url, userPrompt, maxRiskTier, executionMode)

    fun openLiveBrowserCua(
        initialGoal: String = "",
        autoStartVoice: Boolean = false,
    ) {
        val st = _ui.value
        if (st.isIncognito || !st.webResearchConsentAccepted) return
        if (autoStartVoice) {
            liveBrowserVoiceActive.set(true)
            if (st.showLiveVoice) {
                fullDuplexWarmupJob?.cancel()
                fullDuplexWarmupJob = null
                activeSystemTtsFallbackEpoch.set(-1L)
                fullDuplexSession.stop()
                completeActiveFullDuplexAsrLease()
                completeActiveFullDuplexTtsLease()
                stopSpeaking()
            }
        }
        _ui.update {
            it.copy(
                showLiveVoice = if (autoStartVoice) false else it.showLiveVoice,
                isLiveVoiceActive = if (autoStartVoice) false else it.isLiveVoiceActive,
                showLiveBrowserCua = true,
                liveBrowserInitialGoal = initialGoal.trim(),
                liveBrowserAutoStartVoice = autoStartVoice,
            )
        }
    }

    fun closeLiveBrowserCua() {
        liveBrowserVoiceActive.set(false)
        _ui.update {
            it.copy(
                showLiveBrowserCua = false,
                liveBrowserInitialGoal = "",
                liveBrowserAutoStartVoice = false,
            )
        }
    }

    internal fun tryLaunchLiveBrowserFromVoice(spokenText: String): Boolean {
        val st = _ui.value
        if (!com.harmony.qwen4.agent.LiveBrowserVoiceTriggerDetector.canLaunchLiveBrowserFromVoice(
                isIncognito = st.isIncognito,
                webResearchConsentAccepted = st.webResearchConsentAccepted,
            )
        ) {
            return false
        }
        val detectedGoal = com.harmony.qwen4.agent.LiveBrowserVoiceTriggerDetector
            .detectBrowseWebsiteRequest(spokenText) ?: return false
        openLiveBrowserCua(initialGoal = detectedGoal, autoStartVoice = true)
        return true
    }

    suspend fun runLiveBrowserCuaCompletion(messages: List<WireChatMessage>): String =
        chatGenerationController.runLiveBrowserCuaCompletion(messages)

    fun postLiveBrowserCuaResultToChat(
        goal: String,
        answer: String,
        visitedUrls: List<String>,
    ) = chatGenerationController.postLiveBrowserCuaResultToChat(goal, answer, visitedUrls)

    fun launchParallelRemoteMcp(
        title: String,
        serverHandle: String,
        toolName: String,
        arguments: JSONObject,
        userPrompt: String,
        sideEffecting: Boolean = false,
        maxRiskTier: TaskRiskTier = TaskRiskTier.READ_ONLY,
    ): String = chatGenerationController.launchParallelRemoteMcp(title, serverHandle, toolName, arguments, userPrompt, sideEffecting, maxRiskTier)

    companion object {
        const val MAX_TRACKED_STEER_SUPERSEDED_TURNS: Int = 64
        const val STREAM_CHECKPOINT_INTERVAL_MS: Long = 1_500L
        const val STREAM_CHECKPOINT_CHAR_DELTA: Int = 256
        const val STREAM_FIRST_CHECKPOINT_MIN_CHARS: Int = 32

        /**
         * Returns `true` iff [m] is a non-streaming orphaned empty assistant placeholder row (`[P1-3]`)
         * left behind by a mid-stream crash or `am force-stop` before any token was persisted.
         */
        internal fun isOrphanEmptyAssistantRow(m: ChatMessage): Boolean =
            m.role == "assistant" &&
                !m.redacted &&
                m.content.isBlank() &&
                m.reasoning.isBlank() &&
                m.toolCalls.isEmpty() &&
                m.generatedImageRefs.isEmpty() &&
                m.officeArtifactPaths.isEmpty() &&
                m.imageGenState == null &&
                m.agentSteps.isEmpty() &&
                m.sources.isEmpty()

        /**
         * Filters orphaned empty ghost assistant rows from a freshly loaded conversation window
         * (`[P1-3]`), returning `(cleanedMessages, removedOrphanIds)` so floating action icons
         * never hang under an empty gap.
         */
        internal fun sanitizeLoadedMessages(
            messages: List<ChatMessage>,
            protectedInFlightMessageId: String? = null,
        ): Pair<List<ChatMessage>, List<String>> {
            if (messages.isEmpty()) return emptyList<ChatMessage>() to emptyList()
            val kept = ArrayList<ChatMessage>(messages.size)
            val removedIds = ArrayList<String>()
            for (m in messages) {
                if (isOrphanEmptyAssistantRow(m) && (protectedInFlightMessageId == null || m.id != protectedInFlightMessageId)) {
                    removedIds += m.id
                } else {
                    kept += m
                }
            }
            return kept to removedIds
        }

        /**
         * Formats a non-silent bilingual warning banner when SQLite conversation load fails or
         * skips damaged rows (`[P0-3]`), preventing chats from silently rendering blank.
         */
        internal fun formatHistoryLoadErrorBanner(
            error: Throwable?,
            corruptRowsSkipped: Int,
            isArabic: Boolean,
        ): String {
            if (error == null && corruptRowsSkipped <= 0) return ""
            if (error != null) {
                val rawReason = (error.message ?: error::class.java.simpleName)
                    .replace(Regex("[A-Za-z0-9_.]+Exception:\\s*"), "")
                    .trim()
                    .take(96)
                return if (isArabic) {
                    if (rawReason.isNotBlank()) {
                        "تعذّر تحميل سجل المحادثة بالكامل (خطأ في قاعدة البيانات: $rawReason). يمكنك المتابعة أو بدء محادثة جديدة."
                    } else {
                        "تعذّر تحميل سجل المحادثة بالكامل بسبب خطأ في قاعدة البيانات. يمكنك المتابعة أو بدء محادثة جديدة."
                    }
                } else {
                    if (rawReason.isNotBlank()) {
                        "Some chat history could not be loaded (database error: $rawReason). You can continue or start a new chat."
                    } else {
                        "Some chat history could not be loaded due to a database error. You can continue or start a new chat."
                    }
                }
            }
            return if (isArabic) {
                "تمت استعادة المحادثة، لكن تعذّرت قراءة $corruptRowsSkipped رسالة تالفة."
            } else {
                "Recovered conversation, but $corruptRowsSkipped damaged message(s) could not be read."
            }
        }

        internal val SUPPORTED_IMAGE_ASPECT_RATIOS = setOf("1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3")
        internal val IMAGE_FILE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "heic", "heif", "bmp")
        internal val VIDEO_FILE_EXTENSIONS = setOf("mp4", "mov", "webm", "mkv", "m4v", "3gp")
        internal val AUDIO_FILE_EXTENSIONS = setOf("wav", "mp3", "m4a", "ogg", "opus", "flac", "aac")
        internal val RAW_ERROR_CODE_RE = Regex("^[a-z0-9]+(?:_[a-z0-9]+)+$")
        internal val DOC_ONLY_GENERIC_PROMPT_RE = Regex(
            "(?i)^(?:please\\s+)?(?:summarize|summarise|read|explain|translate|review|analyze|analyse|list(?:\\s+the)?\\s+key\\s+points(?:\\s+(?:of|from|in))?|give\\s+(?:me\\s+)?(?:a\\s+)?summary\\s+of)\\s+(?:this|the)\\s+(?:file|document|doc|pdf|attachment|attached\\s+(?:file|document)|text)\\b[^?]{0,80}[.!]?$|" +
                "^(?:لخص|لخّص|اقرأ|اشرح|ترجم|راجع)\\s+(?:هذا\\s+)?(?:الملف|المستند|المرفق)[^؟?]{0,60}[.!]?$",
        )

        internal fun formatStreamErrorMessage(
            httpCode: Int?,
            rawMessage: String,
            endpointRootUrl: String,
        ): String {
            val detail = rawMessage.trim().ifBlank { "Unknown stream error" }
            return when {
                httpCode == 401 || httpCode == 403 ->
                    "Authentication rejected (HTTP $httpCode) by $endpointRootUrl. Check your API key.\n($detail)"
                httpCode == 404 ->
                    "Endpoint or model not found (HTTP 404) at $endpointRootUrl.\n($detail)"
                httpCode == 429 ->
                    "Rate limited (HTTP 429) by $endpointRootUrl. Wait briefly and retry.\n($detail)"
                httpCode != null && httpCode in 500..599 ->
                    "Server error (HTTP $httpCode) from $endpointRootUrl.\n($detail)"
                httpCode != null && httpCode in 400..499 ->
                    "Request rejected (HTTP $httpCode) by $endpointRootUrl.\n($detail)"
                else ->
                    "Endpoint unreachable ($endpointRootUrl). Start Local NPU, check Custom HTTPS URL, or try Preview Demo.\n($detail)"
            }
        }

        internal val ATTACHMENT_ACCESS_ERROR_RE = Regex(
            "(?i)(securityexception|filenotfoundexception|has no access|permission denial|permission denied|" +
                "requires permission|not permitted|\\beacces\\b|\\beperm\\b|setdatasource failed|" +
                "0xffffffea|0x80000000|status\\s*=\\s*-?(?:0x[0-9a-f]+|\\d+)|no such file|\\benoent\\b|" +
                "file not found|open failed)",
        )
        internal val ATTACHMENT_HEX_STATUS_RE = Regex("(?i)\\b(?:status\\s*=\\s*-?(?:0x[0-9a-f]+|\\d+)|0x[0-9a-f]{4,})\\b")
        internal val ATTACHMENT_UNIX_PATH_RE = Regex("/(?:data|storage|mnt|proc|vendor|system|cache|sdcard|tmp)/\\S+")
        internal val ATTACHMENT_PACKAGE_ID_RE = Regex("\\b(?:com|org|net|io|android)\\.[a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+\\b")
        internal val ATTACHMENT_UID_PID_RE = Regex("(?i)\\b(?:uid|pid)\\s*=?:?\\s*\\d+\\b")

        /**
         * Sweeps ONLY Creative Studio temporary exports (`<cacheDir>/exports/studio`) on cold
         * startup or Incognito exit without touching saved normal-chat Office documents in
         * `<cacheDir>/exports/office` (#204).
         */
        internal fun clearStudioExportCache(cacheDir: File) {
            val studioDir = File(cacheDir, "exports/studio")
            if (studioDir.exists()) {
                studioDir.deleteRecursively()
            }
        }
        internal val ATTACHMENT_DANGLING_TAIL_RE = Regex("(?i)(?:\\s+(?:to|from|for|of|at|on|in|by|with))?\\s*[:;,\\-]*$")

        internal fun isAttachmentAccessError(
            rawMessage: String?,
            error: Throwable? = null,
        ): Boolean {
            if (error is SecurityException || error is FileNotFoundException) return true
            var cause = error?.cause
            var depth = 0
            while (cause != null && depth < 4) {
                if (cause is SecurityException || cause is FileNotFoundException) return true
                if (ATTACHMENT_ACCESS_ERROR_RE.containsMatchIn(cause.message.orEmpty())) return true
                cause = cause.cause
                depth++
            }
            val raw = rawMessage.orEmpty()
            return raw.isNotBlank() && ATTACHMENT_ACCESS_ERROR_RE.containsMatchIn(raw)
        }

        internal fun formatFriendlyAttachmentError(
            kind: String,
            rawMessage: String?,
            isArabic: Boolean,
            error: Throwable? = null,
        ): String {
            if (isAttachmentAccessError(rawMessage, error)) {
                return stringsForLanguage(isArabic).attachmentAccessDeniedNotice
            }
            val clean = rawMessage.orEmpty()
                .replace(Regex("(?:content|file|android\\.resource)://\\S+", RegexOption.IGNORE_CASE), "")
                .replace(ATTACHMENT_UNIX_PATH_RE, "")
                .replace(Regex("[A-Za-z0-9_.]+(?:Exception|Error):\\s*"), "")
                .replace(ATTACHMENT_PACKAGE_ID_RE, "")
                .replace(ATTACHMENT_UID_PID_RE, "")
                .replace(ATTACHMENT_HEX_STATUS_RE, "")
                .replace(Regex("\\s+"), " ")
                .trim()
                .replace(ATTACHMENT_DANGLING_TAIL_RE, "")
                .trim()
                .take(120)
            val usableDetail = clean.takeIf { it.count { ch -> ch.isLetter() } >= 3 }.orEmpty()
            return if (isArabic) {
                when (kind) {
                    "video" -> "تعذّر قراءة الفيديو المحدد. جرّب مقطع MP4 أو MOV آخر."
                    "camera" -> "تعذّر قراءة الصورة الملتقطة. حاول مرة أخرى."
                    "image" -> "تعذّر قراءة الصورة المحددة. جرّب ملفاً آخر."
                    else -> if (usableDetail.isNotBlank()) "تعذّر قراءة الملف: $usableDetail" else "تعذّر قراءة الملف المحدد."
                }
            } else {
                when (kind) {
                    "video" -> if (usableDetail.isNotBlank()) "Could not read video: $usableDetail" else "Could not read selected video."
                    "camera" -> if (usableDetail.isNotBlank()) "Could not read photo: $usableDetail" else "Could not read captured photo."
                    "image" -> if (usableDetail.isNotBlank()) "Could not read image: $usableDetail" else "Could not read selected image."
                    else -> if (usableDetail.isNotBlank()) "Could not read file: $usableDetail" else "Could not read selected file."
                }
            }
        }

        internal fun formatFriendlyMediaError(
            kind: String,
            rawMessage: String?,
            isArabic: Boolean,
        ): String = formatFriendlyAttachmentError(
            kind = kind,
            rawMessage = rawMessage,
            isArabic = isArabic,
            error = null,
        )

        internal fun sanitizeAttachmentErrorBanner(
            banner: String,
            isArabic: Boolean,
        ): String? {
            val trimmed = banner.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.equals(EnglishStrings.attachmentAccessDeniedNotice, ignoreCase = true) ||
                trimmed.equals(ArabicStrings.attachmentAccessDeniedNotice, ignoreCase = true)
            ) {
                return stringsForLanguage(isArabic).attachmentAccessDeniedNotice
            }
            val kind = when {
                trimmed.startsWith("Could not read file", ignoreCase = true) ||
                    trimmed.startsWith("تعذر قراءة الملف", ignoreCase = true) ||
                    trimmed.startsWith("تعذّر قراءة الملف", ignoreCase = true) -> "file"
                trimmed.startsWith("Could not read video", ignoreCase = true) ||
                    trimmed.startsWith("Video error", ignoreCase = true) ||
                    trimmed.startsWith("تعذّر قراءة الفيديو", ignoreCase = true) -> "video"
                trimmed.startsWith("Could not read photo", ignoreCase = true) ||
                    trimmed.startsWith("Camera error", ignoreCase = true) ||
                    trimmed.startsWith("تعذّر قراءة الصورة الملتقطة", ignoreCase = true) -> "camera"
                trimmed.startsWith("Could not read image", ignoreCase = true) ||
                    trimmed.startsWith("Image error", ignoreCase = true) ||
                    trimmed.startsWith("Media error", ignoreCase = true) ||
                    trimmed.startsWith("تعذر تحميل الصورة", ignoreCase = true) ||
                    trimmed.startsWith("تعذّر قراءة الصورة", ignoreCase = true) -> "image"
                else -> return null
            }
            val afterColon = trimmed.substringAfter(":", "").trim()
            return formatFriendlyAttachmentError(
                kind = kind,
                rawMessage = afterColon,
                isArabic = isArabic,
                error = null,
            )
        }

        internal fun isAttachmentErrorBanner(banner: String): Boolean {
            val trimmed = banner.trim()
            if (trimmed.isEmpty()) return false
            return trimmed.equals(EnglishStrings.attachmentAccessDeniedNotice, ignoreCase = true) ||
                trimmed.equals(ArabicStrings.attachmentAccessDeniedNotice, ignoreCase = true) ||
                trimmed.startsWith("Could not read file", ignoreCase = true) ||
                trimmed.startsWith("Could not read selected file", ignoreCase = true) ||
                trimmed.startsWith("Could not read video", ignoreCase = true) ||
                trimmed.startsWith("Could not read selected video", ignoreCase = true) ||
                trimmed.startsWith("Could not read photo", ignoreCase = true) ||
                trimmed.startsWith("Could not read captured photo", ignoreCase = true) ||
                trimmed.startsWith("Could not read image", ignoreCase = true) ||
                trimmed.startsWith("Could not read selected image", ignoreCase = true) ||
                trimmed.startsWith("Image error:", ignoreCase = true) ||
                trimmed.startsWith("Camera error:", ignoreCase = true) ||
                trimmed.startsWith("Video error:", ignoreCase = true) ||
                trimmed.startsWith("Media error:", ignoreCase = true) ||
                trimmed.startsWith("Unsupported binary file", ignoreCase = true) ||
                trimmed.startsWith("Extracting video frames", ignoreCase = true) ||
                trimmed.startsWith("جارٍ استخراج إطارات الفيديو", ignoreCase = true) ||
                trimmed.startsWith("تعذّر قراءة ", ignoreCase = true) ||
                trimmed.startsWith("تعذر قراءة ", ignoreCase = true) ||
                trimmed.startsWith("تعذر تحميل الصورة", ignoreCase = true) ||
                trimmed.startsWith("Could not read selected audio file", ignoreCase = true) ||
                trimmed.startsWith("Could not transcribe", ignoreCase = true)
        }

        /**
         * Resolves whether a finished assistant turn should be marked `interrupted = true`
         * (surfacing the amber Continue / Retry recovery card). Intentional `Steer Now`
         * redirection cleanly supersedes the prior turn (`false`), whereas real user stops,
         * stream EOFs, network failures, and process kills keep full recovery intact (`true`).
         */
        internal fun resolveFinalTurnInterruptedState(
            supersededBySteer: Boolean,
            streamInterrupted: Boolean,
            streamEncounteredError: Boolean,
            finalContentBlank: Boolean,
            isCurrentTurn: Boolean,
            viewingTurnChatNow: Boolean,
            loopTriggered: Boolean,
        ): Boolean {
            if (supersededBySteer) return false
            return streamInterrupted ||
                (streamEncounteredError && !finalContentBlank) ||
                (!isCurrentTurn && viewingTurnChatNow && !loopTriggered)
        }

        /**
         * Marks a superseded assistant turn clean when intentionally redirected via `Steer Now`:
         * clears recovery/interrupted flags when partial content or reasoning exists, or drops
         * the empty placeholder stub if no output had arrived yet.
         */
        internal fun applySteerSupersedeToMessages(
            messages: List<ChatMessage>,
            supersededMessageId: String,
        ): List<ChatMessage> {
            val targetIdx = if (supersededMessageId.isNotBlank()) {
                messages.indexOfLast { it.id == supersededMessageId && it.role == "assistant" }
            } else {
                messages.indexOfLast { it.role == "assistant" }
            }
            if (targetIdx < 0) return messages
            val target = messages[targetIdx]
            if (isOrphanEmptyAssistantRow(target)) {
                return messages.filterIndexed { idx, _ -> idx != targetIdx }
            }
            return messages.mapIndexed { idx, msg ->
                if (idx == targetIdx) {
                    msg.copy(
                        interrupted = false,
                        failureDetail = "",
                        loopStopped = false,
                        hitContextCompaction = false,
                    )
                } else {
                    msg
                }
            }
        }

        /**
         * Pure JVM-testable Temporary / Incognito Chat & offline privacy consent agent-mode guard
         * (`#26` / V4.1 `[P0-1]`): hard-blocks outbound web research modes (`WEB_SEARCH`,
         * `DEEP_RESEARCH`) whenever [isIncognito], [voiceMode], or `!webResearchConsentAccepted`.
         */
        internal fun resolveEffectiveAgentMode(
            requestedMode: AgentMode,
            isIncognito: Boolean,
            voiceMode: Boolean,
            webResearchConsentAccepted: Boolean = true,
        ): AgentMode = when {
            voiceMode -> AgentMode.OFF
            (isIncognito || !webResearchConsentAccepted) &&
                (requestedMode == AgentMode.WEB_SEARCH || requestedMode == AgentMode.DEEP_RESEARCH) ->
                AgentMode.OFF
            else -> requestedMode
        }

        /**
         * Strips any residual inline `<tool_call>` / `<invoke>` / `<function_results>` tags after
         * the tool-call loop exits and ensures a non-blank localized fallback message when the
         * model exhausted `MAX_TOOL_ROUNDS_PER_TURN` without producing final prose (`V4.1 [P1-3]`).
         */
        internal fun finalizePostToolLoopContent(
            rawContent: String,
            maxRounds: Int = McpToolBridge.MAX_TOOL_ROUNDS_PER_TURN,
            isArabic: Boolean = false,
        ): String {
            val stripped = McpToolBridge.stripInlineToolCallTags(rawContent)
            if (stripped.isNotBlank()) return stripped
            return if (isArabic) {
                "تم الوصول إلى الحد الأقصى لخطوات الأدوات ($maxRounds)."
            } else {
                "Reached maximum tool steps ($maxRounds)."
            }
        }

        /**
         * Only schedule Arabic HarfBuzz reference-card / Waraqa verification stages when the user's
         * prompt actually requests Arabic lettering — avoids misleading "Preparing Arabic typography
         * reference…" and "Verifying Arabic lettering…" steps on pure English image prompts (`#26`).
         */
        internal fun shouldEnableArabicTypographyHarmonizer(
            settingEnabled: Boolean,
            rawPrompt: String,
            expectedArabicText: String = "",
        ): Boolean {
            if (!settingEnabled) return false
            if (expectedArabicText.isNotBlank()) return true
            return ArabicPromptTypographyParser.parseAndRewrite(rawPrompt).hasRequestedArabicText
        }

        /**
         * Retry (`regenerateFrom`) on an image-generation turn must re-enter the image pipeline
         * instead of sending "Generate an image of..." to the text chat endpoint (`#26`).
         */
        internal fun shouldRouteRegenerateToImagePipeline(
            targetHadImageState: Boolean,
            detectedImageIntent: Boolean,
        ): Boolean = targetHadImageState || detectedImageIntent

        /**
         * Avoids issuing a generic web search (e.g. querying DuckDuckGo for `"Summarize this document..."`)
         * when the user attaches local file(s) with `WEB_SEARCH` armed and sends a local document prompt.
         */
        internal fun shouldSkipWebSearchForAttachedDocuments(
            agentMode: AgentMode,
            hasAttachedDocuments: Boolean,
            rawUserPrompt: String,
        ): Boolean {
            if (!hasAttachedDocuments || agentMode != AgentMode.WEB_SEARCH) return false
            val trimmed = rawUserPrompt.trim()
            if (trimmed.isEmpty()) return true
            if (trimmed.equals(DEFAULT_DOC_PROMPT, ignoreCase = true) ||
                trimmed.equals(QUICK_DOC_SUMMARIZE_PROMPT, ignoreCase = true) ||
                trimmed.equals(QUICK_DOC_KEY_POINTS_PROMPT, ignoreCase = true) ||
                trimmed.equals(QUICK_DOC_TRANSLATE_PROMPT, ignoreCase = true)
            ) {
                return true
            }
            return DOC_ONLY_GENERIC_PROMPT_RE.matches(trimmed)
        }

        /**
         * Preserves local `<attached_file>` / `<document_chunks>` context and media attachments
         * whenever an armed agent mode (`WEB_SEARCH`, `DEEP_RESEARCH`, `SERIAL_TEAM`, or single-URL read)
         * produces a fresh `prepared.wireMessages` list.
         */
        internal fun mergeAttachedDocumentContextIntoWireMessages(
            preparedWireMessages: List<WireChatMessage>,
            attachedDocContext: String,
            userAttachments: List<MediaAttachment> = emptyList(),
        ): List<WireChatMessage> {
            val cleanDoc = attachedDocContext.trim()
            if (cleanDoc.isEmpty() && userAttachments.isEmpty()) return preparedWireMessages
            if (preparedWireMessages.isEmpty()) return preparedWireMessages
            val lastUserIdx = preparedWireMessages.indexOfLast { it.role == "user" }
            if (lastUserIdx < 0) return preparedWireMessages
            val out = preparedWireMessages.toMutableList()
            val target = out[lastUserIdx]
            val mergedContent = if (cleanDoc.isNotEmpty() && !target.content.contains(cleanDoc)) {
                buildString {
                    appendLine("Attached Local Document Context:")
                    appendLine(cleanDoc)
                    appendLine()
                    append(target.content)
                }
            } else {
                target.content
            }
            val mergedAttachments = if (target.attachments.isEmpty() && userAttachments.isNotEmpty()) {
                userAttachments
            } else {
                target.attachments
            }
            out[lastUserIdx] = target.copy(content = mergedContent, attachments = mergedAttachments)
            return out
        }

        /**
         * Clears stale attachment/media/file error banners after a subsequent successful attachment
         * while preserving non-attachment engine notices and explicit document warning notes.
         */
        internal fun resolveBannerAfterAttachmentSuccess(
            currentBanner: String,
            warningNote: String = "",
        ): String {
            if (warningNote.isNotBlank()) return warningNote
            val trimmed = currentBanner.trim()
            if (trimmed.isEmpty()) return ""
            return if (isAttachmentErrorBanner(trimmed)) "" else currentBanner
        }

        /**
         * Routes user-picked URIs from `"Attach File"` by resolved MIME type and filename extension
         * so images, videos, and audio files go to their native encoders/ASR pipelines instead of
         * failing binary rejection in [DocumentReader].
         */
        internal fun classifyAttachmentUriRoute(
            mimeType: String?,
            fileNameOrPath: String?,
        ): AttachmentUriRoute {
            val mime = mimeType.orEmpty().trim().lowercase()
            val ext = fileNameOrPath.orEmpty()
                .substringBefore('?')
                .substringBefore('#')
                .substringAfterLast('/')
                .substringAfterLast('.', "")
                .trim()
                .lowercase()
            return when {
                mime.startsWith("image/") || ext in IMAGE_FILE_EXTENSIONS -> AttachmentUriRoute.IMAGE
                mime.startsWith("video/") || ext in VIDEO_FILE_EXTENSIONS -> AttachmentUriRoute.VIDEO
                mime.startsWith("audio/") || ext in AUDIO_FILE_EXTENSIONS -> AttachmentUriRoute.AUDIO
                else -> AttachmentUriRoute.DOCUMENT
            }
        }

        /**
         * Converts raw native snake_case ASR error codes (such as `"transcribe_failed"`) into a
         * clear user-facing explanation while preserving already-localized/descriptive messages.
         */
        internal fun formatFriendlyTranscriptionError(
            rawError: String?,
            isArabic: Boolean = false,
        ): String {
            val trimmed = rawError.orEmpty().trim()
            val norm = trimmed.lowercase()
            val isRawCode = trimmed.isEmpty() ||
                norm == "transcribe_failed" ||
                norm == "asr_failed" ||
                norm == "decode_failed" ||
                norm == "invalid_wav" ||
                norm == "unsupported_format" ||
                norm == "empty_audio" ||
                norm == "not_loaded" ||
                norm == "native_error" ||
                RAW_ERROR_CODE_RE.matches(trimmed)
            return if (isRawCode) {
                if (isArabic) {
                    "تعذّر نسخ هذا الملف الصوتي. يُرجى استخدام تسجيل صوتي بصيغة WAV بتردد 16 كيلوهرتز أو التحقق من حزمة الصوت المحلية في النماذج والتخزين."
                } else {
                    "Could not transcribe this audio file. Please use a 16 kHz WAV voice note or verify the offline voice pack in Models & Storage."
                }
            } else if (isArabic && !OfflineTtsController.containsArabicScript(trimmed)) {
                when {
                    norm.contains("empty or unreadable") ->
                        "الملف الصوتي المحدد فارغ أو غير قابل للقراءة."
                    norm.contains("exceeds the 50 mb") ->
                        "يتجاوز الملف الصوتي الحد الأقصى البالغ 50 ميغابايت."
                    norm.contains("download the optional voice pack") ->
                        "نزّل حزمة الصوت الاختيارية (Cohere Transcribe 2.0 Nano) لتفريغ الملاحظات الصوتية بدون إنترنت."
                    norm.contains("not bundled in this build") ->
                        "محرك الصوت المحلي غير مضمّن في هذا الإصدار."
                    norm.contains("could not decode compressed audio") ->
                        "تعذّر فك تشفير تنسيق الصوت المضغوط إلى WAV."
                    norm.contains("failed to initialize offline asr") ->
                        "تعذّرت تهيئة جلسة التفريغ الصوتي المحلية."
                    norm.contains("produced no speech text") ->
                        "لم يُنتج التفريغ الصوتي المحلي أي نص منطوق."
                    else -> trimmed
                }
            } else {
                trimmed
            }
        }

        internal fun isAudioPackFilename(filename: String?): Boolean {
            val lower = filename.orEmpty().trim().lowercase()
            return lower.endsWith(".q4aud") ||
                lower.endsWith(".q4st") ||
                lower.endsWith(".tflite") ||
                lower == com.harmony.qwen4.models.AudioModelCatalog.V42_TILAWA_REF_FILENAME.lowercase() ||
                lower.contains("tilawa") ||
                lower.contains("cohere_2b") ||
                lower.contains("smart_turn") ||
                lower.contains("facedet") ||
                lower.contains("cohere_transcribe")
        }

        internal fun resolveMcpImageGenerationSpec(
            rawPrompt: String,
            aspectRatio: String?,
            qualityMode: String?,
            installedPackIds: Set<String>,
            defaultSelectedPackId: String,
            transparentRgbaOverride: Boolean? = null,
        ): McpImageGenerationSpec {
            val cleanPrompt = rawPrompt.trim()
            val normalizedExplicitAspect = aspectRatio
                ?.trim()
                ?.replace(" ", "")
                ?.replace('x', ':')
                ?.replace('×', ':')
            val resolvedAspect = if (normalizedExplicitAspect in SUPPORTED_IMAGE_ASPECT_RATIOS) {
                normalizedExplicitAspect!!
            } else {
                ImageOrchestrator.detectAspectRatio(cleanPrompt)
            }
            val normQuality = when (qualityMode?.trim()?.lowercase()) {
                "studio_max", "studio", "high", "quality" -> "studio_max"
                "fast", "quick", "draft" -> "fast"
                else -> "fast"
            }
            val (preferredPack, stepsOverride, enhanceOverride) = when (normQuality) {
                "studio_max" -> {
                    val packId = if (ImageModelCatalog.MING_IMAGE_02_PACK.id in installedPackIds) {
                        ImageModelCatalog.MING_IMAGE_02_PACK.id
                    } else {
                        defaultSelectedPackId
                    }
                    val packSteps = ImageModelCatalog.packById(packId)?.defaultSteps ?: 12
                    Triple(packId, maxOf(packSteps, 12), true)
                }
                else -> {
                    val packId = if (ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id in installedPackIds) {
                        ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id
                    } else {
                        defaultSelectedPackId
                    }
                    val steps = when (packId) {
                        ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id -> ImageModelCatalog.FLUX2_KLEIN_4B_PACK.defaultSteps
                        ImageModelCatalog.MING_IMAGE_02_PACK.id -> 8
                        else -> ImageModelCatalog.packById(packId)?.defaultSteps
                    }
                    Triple(packId, steps, false)
                }
            }
            return McpImageGenerationSpec(
                prompt = cleanPrompt,
                aspectRatio = resolvedAspect,
                qualityMode = normQuality,
                preferredPackId = preferredPack,
                stepsOverride = stepsOverride,
                enablePromptEnhance = enhanceOverride,
                transparentRgbaOverride = transparentRgbaOverride,
            )
        }
        const val FRAME_COALESCE_MS = StreamingTokenCoalescer.DEFAULT_COALESCE_INTERVAL_MS
        const val TYPING_COLD_WAKE_DEBOUNCE_MS = 180L
        const val ENGINE_READY_FALLBACK_POLL_MS = 50L

        /**
         * Pure JVM-testable policy for cold `:engine` auto-wake on typing start (`[P0-1]`):
         * starts `:engine` strictly in the foreground once the user types >= 3 chars so mmap +
         * CDSP init overlaps typing, while NEVER restarting if the user explicitly tapped Stop.
         */
        fun shouldAutoWakeColdEngineOnTyping(
            isForeground: Boolean,
            typingPrewarmEnabled: Boolean,
            endpointMode: EndpointMode,
            engineRunning: Boolean,
            engineStartOrRunning: Boolean,
            userRequestedEngineStop: Boolean,
            isGenerating: Boolean,
            isImageHandoffActive: Boolean,
            hasInstalledTrunk: Boolean,
            draftText: String,
            isLiveVoiceActive: Boolean = false,
            minChars: Int = TypingStartPrefixPrewarmPolicy.DEFAULT_MIN_CHARS,
        ): Boolean {
            if (!isForeground || !typingPrewarmEnabled) return false
            if (endpointMode != EndpointMode.LOCAL_NPU) return false
            if (engineRunning || engineStartOrRunning) return false
            if (userRequestedEngineStop) return false
            if (isGenerating || isImageHandoffActive || isLiveVoiceActive) return false
            if (!hasInstalledTrunk) return false
            return draftText.trim().length >= minChars.coerceAtLeast(1)
        }

        /**
         * Pure JVM-testable reactive `:engine` readiness await (`[P0-1]` / `[D2-7]`):
         * wakes immediately (< 1 ms) when [telemetryFlow] reports `running && modelLoaded` (e.g.
         * via `ACTION_ENGINE_STATE_BROADCAST`), backed by a fast [fallbackPollMs] (`50 ms`) health
         * probe instead of blocking in a `500 ms` poll loop, and short-circuits early when
         * [shouldAbort] indicates fatal start failure or explicit user Stop (`[P2-B]`).
         */
        suspend fun awaitEngineModelReady(
            telemetryFlow: Flow<EngineTelemetry>,
            timeoutMs: Long = 30_000L,
            fallbackPollMs: Long = ENGINE_READY_FALLBACK_POLL_MS,
            shouldAbort: () -> Boolean = { false },
            probeHealth: suspend () -> EngineTelemetry?,
        ): Boolean {
            val pollStepMs = fallbackPollMs.coerceAtLeast(10L)
            return withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) {
                coroutineScope {
                    val ready = CompletableDeferred<Boolean>()
                    val flowJob = launch {
                        telemetryFlow.first { it.running && it.modelLoaded }
                        ready.complete(true)
                    }
                    val pollJob = launch {
                        while (isActive && !ready.isCompleted) {
                            val h = runCatching { probeHealth() }.getOrNull()
                            if (h != null && h.running && h.modelLoaded) {
                                ready.complete(true)
                                break
                            }
                            if (shouldAbort()) {
                                ready.complete(false)
                                break
                            }
                            delay(pollStepMs)
                        }
                    }
                    try {
                        ready.await()
                    } finally {
                        flowJob.cancel()
                        pollJob.cancel()
                    }
                }
            } ?: false
        }
        const val REPLY_CHANNEL_ID = "harmony_replies"
        const val REPLY_NOTIF_ID = 7020
        const val SHORTCUT_NEW_CHAT = "com.harmony.qwen4.SHORTCUT_NEW_CHAT"
        const val SHORTCUT_PHOTO_QA = "com.harmony.qwen4.SHORTCUT_PHOTO_QA"
        const val SHORTCUT_TOGGLE_API = "com.harmony.qwen4.SHORTCUT_TOGGLE_API"

        const val DEFAULT_PHOTO_PROMPT =
            "What is in this photo? Read any visible text or signs and explain clearly."
        const val QUICK_PHOTO_TRANSLATE_PROMPT =
            "Read all text in this photo and translate it to English if it's in another language."
        const val QUICK_PHOTO_EXPLAIN_PROMPT =
            "Explain what's shown in this photo in simple, clear terms."
        const val DEFAULT_DOC_PROMPT =
            "Summarize this document and highlight its key points."
        const val QUICK_DOC_SUMMARIZE_PROMPT =
            "Summarize this file clearly and concisely."
        const val QUICK_DOC_KEY_POINTS_PROMPT =
            "List the most important key points and takeaways from this file."
        const val QUICK_DOC_TRANSLATE_PROMPT =
            "Translate the key content of this file clearly."

        const val MAX_DECODED_IMAGE_BYTES = 12 * 1024 * 1024
        const val MAX_BASE64_IMAGE_CHARS = ((MAX_DECODED_IMAGE_BYTES + 2) / 3) * 4 + 16
        const val MAX_DECODED_IMAGE_DIM = 2048
        const val MAX_DECODED_IMAGE_PIXELS = 36_000_000L
        internal const val OCR_RGBA_STRIPE_ROWS = 16

        /**
         * Pure-JVM row-striped ARGB -> RGBA converter used by [extractBitmapToRgbaBytesStriped]
         * so `2048×2048` OCR avoids allocating a redundant `16 MiB` full-frame `IntArray` alongside
         * the `16 MiB` RGBA output buffer (`[P2-4]`: `32 MiB -> 16.1 MiB` peak Java heap).
         */
        internal fun convertArgbStripeToRgbaBytes(
            stripePixels: IntArray,
            pixelCount: Int,
            outRgba: ByteArray,
            outByteOffset: Int,
            compositeAlphaOnWhite: Boolean = true,
        ) {
            var dst = outByteOffset
            for (i in 0 until pixelCount) {
                val px = stripePixels[i]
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
                outRgba[dst++] = r.toByte()
                outRgba[dst++] = g.toByte()
                outRgba[dst++] = b.toByte()
                outRgba[dst++] = (if (compositeAlphaOnWhite) 255 else a).toByte()
            }
        }

        internal fun extractBitmapToRgbaBytesStriped(
            bitmap: Bitmap,
            compositeAlphaOnWhite: Boolean = true,
            stripeRows: Int = OCR_RGBA_STRIPE_ROWS,
        ): ByteArray {
            val w = bitmap.width
            val h = bitmap.height
            require(w > 0 && h > 0) { "Invalid image dimensions (${w}x$h)" }
            val countLong = w.toLong() * h.toLong()
            require(countLong in 1L..WaraqaOcrSessionManager.MAX_OCR_IMAGE_PIXELS && countLong * 4L <= Int.MAX_VALUE.toLong()) {
                "Image dimensions exceed safe OCR bounds (${w}x$h)"
            }
            val out = ByteArray((countLong * 4L).toInt())
            val rowsPerStripe = stripeRows.coerceIn(1, h)
            val stripePixels = IntArray(w * rowsPerStripe)
            var y = 0
            while (y < h) {
                val rowsNow = minOf(rowsPerStripe, h - y)
                bitmap.getPixels(stripePixels, 0, w, 0, y, w, rowsNow)
                convertArgbStripeToRgbaBytes(
                    stripePixels = stripePixels,
                    pixelCount = w * rowsNow,
                    outRgba = out,
                    outByteOffset = y * w * 4,
                    compositeAlphaOnWhite = compositeAlphaOnWhite,
                )
                y += rowsNow
            }
            return out
        }

        /**
         * Pure-JVM helper for 2-pass BitmapFactory bounds screening (`#163 [C5-AND-5]`):
         * rejects malformed dimensions or PNG decompression bombs (`> 36 MP`) and returns a
         * power-of-2 `inSampleSize` bounding both dimensions to [maxDim].
         */
        internal fun computeSafeBitmapDecodeSampleSize(
            rawWidth: Int,
            rawHeight: Int,
            maxDim: Int = MAX_DECODED_IMAGE_DIM,
            maxPixels: Long = MAX_DECODED_IMAGE_PIXELS,
        ): Int? {
            if (rawWidth <= 0 || rawHeight <= 0) return null
            val totalPixels = rawWidth.toLong() * rawHeight.toLong()
            if (totalPixels > maxPixels) return null
            var sample = 1
            while ((rawWidth / sample) > maxDim || (rawHeight / sample) > maxDim) {
                sample *= 2
            }
            return sample
        }

        /**
         * Strips `<think>...</think>` and unclosed `<think>...` reasoning blocks from
         * compaction summaries so internal chain-of-thought never leaks into saved summaries (`#163 [C5-AND-9]`).
         */
        internal fun stripThinkTagsForSummary(raw: String): String {
            if (raw.isBlank()) return ""
            val closedStripped = Regex("(?is)<think>.*?</think>").replace(raw, "")
            val unclosedStripped = Regex("(?is)<think>.*$").replace(closedStripped, "")
            return unclosedStripped.trim()
        }

        internal fun serializeToolCallsAsQwenXml(calls: List<com.harmony.qwen4.mcp.ParsedMcpToolCall>): String =
            calls.joinToString("\n") { call ->
                val obj = JSONObject()
                    .put("name", call.rawName)
                    .put("arguments", call.arguments)
                "<tool_call>\n$obj\n</tool_call>"
            }

        internal fun shouldFinalizeTurnIntoCurrentChat(
            currentConvId: String,
            turnConvId: String,
            currentSessionEpoch: Long,
            turnSessionEpoch: Long,
        ): Boolean = currentConvId == turnConvId && currentSessionEpoch == turnSessionEpoch

        internal fun shouldClearGeneratingFlag(
            currentTurnId: Long,
            turnId: Long,
        ): Boolean = currentTurnId == turnId

        internal fun shouldAttemptMcpReconfigure(
            serverLazyInitialized: Boolean,
            startOrRunning: Boolean,
        ): Boolean = serverLazyInitialized || startOrRunning

        internal const val MAX_SESSION_VIDEO_HANDLE_ENTRIES: Int = 64

        internal fun hasConversationOfficeContext(messages: List<ChatMessage>): Boolean =
            messages.any { msg ->
                msg.officeArtifactPaths.isNotEmpty() ||
                    msg.attachmentLabels.any { OfficeFormat.fromFileName(it)?.isEditableOoxml == true }
            }

        internal fun hasConversationPoetryContext(messages: List<ChatMessage>): Boolean =
            messages.any { msg -> ArabicProsodyToolset.shouldExposeToolForTurn(msg.content) }

        /**
         * Remaps [originalCompactedUpToSeq] onto densely renumbered `[0..N-1]` indices produced by
         * `forkConversationFrom` (`#208 P1-1`) so sparse seq gaps from prior edits/regenerations
         * never cause `ConversationCompactor` to drop live post-compaction messages.
         */
        internal fun remapCompactedUpToSeqForFork(
            originalSeqs: List<Int>,
            originalCompactedUpToSeq: Int,
        ): Int {
            if (originalCompactedUpToSeq < 0 || originalSeqs.isEmpty()) return -1
            return originalSeqs.indexOfLast { it <= originalCompactedUpToSeq }
        }

        /**
         * Bounded Base64 image decoder for `phoneOcrSearchablePdf` (`#206 P0-3`): rejects empty or
         * oversized payloads BEFORE allocating stripped string copies or decoding into heap.
         */
        internal fun decodeBoundedBase64ImageBytes(
            raw: String,
            maxBase64Chars: Int = MAX_BASE64_IMAGE_CHARS,
            maxDecodedBytes: Int = MAX_DECODED_IMAGE_BYTES,
        ): ByteArray? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val commaIdx = trimmed.indexOf("base64,")
            val startIdx = if (commaIdx >= 0) commaIdx + "base64,".length else 0
            val rawPayloadLen = trimmed.length - startIdx
            // Allow at most ~4% whitespace overhead before rejecting without copying!
            val preStripCap = maxBase64Chars + (maxBase64Chars / 16) + 64
            if (rawPayloadLen <= 0 || rawPayloadLen > preStripCap) return null
            val b64 = trimmed.substring(startIdx)
                .replace("\n", "")
                .replace("\r", "")
            if (b64.isEmpty() || b64.length > maxBase64Chars) return null
            val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return null
            if (bytes.isEmpty() || bytes.size > maxDecodedBytes) return null
            return bytes
        }

        /**
         * Collects path-safe [ActiveVideoHandle]s strictly scoped to the active conversation's
         * non-redacted messages (combining live in-memory [ChatMessage.attachments] with bounded
         * session-scoped fallback handles for SQLite-reloaded messages). Rejects `file://` and
         * traversal/own-FileProvider URIs and assigns deterministic safe IDs (`video_1`, `video_2`, ...).
         */
        internal fun collectActiveVideoHandles(
            messages: List<ChatMessage>,
            sessionFallbackByMessageId: Map<String, List<ActiveVideoHandle>> = emptyMap(),
        ): List<ActiveVideoHandle> {
            val bySourceUri = LinkedHashMap<String, ActiveVideoHandle>()
            var nextIdx = 1

            fun registerValidHandle(sourceUriRaw: String, label: String, durationMs: Long, localFile: File? = null) {
                val cleanUri = sourceUriRaw.trim()
                if (cleanUri.isEmpty() || durationMs <= 0L) return
                if (VideoZoomToolset.isUnsafeVideoSourceUri(cleanUri)) return
                val lowerUri = cleanUri.lowercase()
                if (!lowerUri.startsWith("content://")) return
                if (bySourceUri.containsKey(cleanUri)) return
                val id = "video_${nextIdx++}"
                bySourceUri[cleanUri] = ActiveVideoHandle(
                    videoId = id,
                    displayLabel = label.ifBlank { "Video" },
                    durationMs = durationMs,
                    sourceUri = cleanUri,
                    localFile = localFile,
                )
            }

            for (msg in messages) {
                if (msg.redacted) continue
                val inlineVideos = msg.attachments.filter {
                    it.kind == MediaAttachment.Kind.VIDEO && it.sourceUri.isNotBlank() && it.durationMs > 0L
                }
                if (inlineVideos.isNotEmpty()) {
                    for (att in inlineVideos) {
                        registerValidHandle(
                            sourceUriRaw = att.sourceUri,
                            label = att.label,
                            durationMs = att.durationMs,
                        )
                    }
                } else {
                    for (cached in sessionFallbackByMessageId[msg.id].orEmpty()) {
                        registerValidHandle(
                            sourceUriRaw = cached.sourceUri,
                            label = cached.displayLabel,
                            durationMs = cached.durationMs,
                            localFile = cached.localFile,
                        )
                    }
                }
            }
            return bySourceUri.values.toList()
        }

        /**
         * Registers `video_inspect_clip` strictly when the active conversation has at least one
         * attached video handle (and endpoint is not `DEMO_REPLAY`) so non-video chats pay `0`
         * extra prompt tokens and keep `.q4pc` Sticky L0 prefix caching intact.
         */
        internal fun shouldExposeVideoZoomToolForTurn(
            endpointMode: EndpointMode,
            activeVideos: List<ActiveVideoHandle>,
        ): Boolean = endpointMode != EndpointMode.DEMO_REPLAY && activeVideos.isNotEmpty()

        /**
         * Executes `video_inspect_clip` strictly on [ioDispatcher] with a hard per-turn dispatch
         * cap (`[VideoZoomToolset.MAX_CALLS_PER_TURN]`) so neither valid nor malformed repeated
         * calls can ever infinite-loop.
         */
        internal suspend fun executeCappedVideoZoomCall(
            toolset: VideoZoomToolset,
            call: com.harmony.qwen4.mcp.ParsedMcpToolCall,
            dispatchCountIncludingCurrent: Int,
            maxCallsPerTurn: Int = VideoZoomToolset.MAX_CALLS_PER_TURN,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        ): com.harmony.qwen4.mcp.McpToolExecutionOutcome {
            val safeCap = maxCallsPerTurn.coerceAtLeast(1)
            if (dispatchCountIncludingCurrent > safeCap || toolset.isZoomBudgetExhausted) {
                val errObj = JSONObject()
                    .put("ok", false)
                    .put("tool", VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP)
                    .put(
                        "error",
                        "Video zoom call cap ($safeCap per turn) reached. Do not call video_inspect_clip again; answer using the keyframes and zoomed clips already inspected.",
                    )
                return com.harmony.qwen4.mcp.McpToolExecutionOutcome(
                    callId = call.id,
                    serverId = VideoZoomToolset.LOCAL_VIDEO_ZOOM_SERVER_ID,
                    serverName = VideoZoomToolset.LOCAL_VIDEO_ZOOM_SERVER_NAME,
                    serverHandle = McpServerStore.LOCAL_PHONE_HANDLE,
                    toolName = VideoZoomToolset.TOOL_VIDEO_INSPECT_CLIP,
                    allowed = false,
                    decisionLabel = "BLOCKED_ZOOM_CALL_LIMIT",
                    isError = true,
                    textSummary = errObj.toString(),
                )
            }
            return withContext(ioDispatcher) { toolset.execute(call) }
        }

        /**
         * Persists compact `[Video timeline: ...]` + `[Audio-visual timeline]` / `[Audio transcript]`
         * metadata cleanly into `StoredMessage.recalledContext` on SQLite write so follow-up turns
         * after conversation reload retain grounded audio-visual context without duplicating onto
         * live Turn-1 wire prompts (which serialize `MediaAttachment` directly before user text).
         */
        internal fun buildPersistedRecalledContextWithVideoGrounding(
            recalledContext: String,
            attachments: List<MediaAttachment>,
        ): String {
            val videoBlocks = attachments
                .asSequence()
                .filter { it.kind == MediaAttachment.Kind.VIDEO }
                .map { att ->
                    VideoTimelineFormatter.formatVideoGroundingBlock(
                        frameTimestampsMs = att.frameTimestampsMs,
                        frameCount = att.dataUris.size,
                        durationMs = att.durationMs,
                        audioTranscript = att.audioTranscript,
                    )
                }
                .filter { it.isNotBlank() }
                .toList()
            if (videoBlocks.isEmpty()) return recalledContext
            val existing = recalledContext.trim()
            val toAppend = videoBlocks.filter { block -> !existing.contains(block) }
            if (toAppend.isEmpty()) return recalledContext
            return listOf(existing, toAppend.joinToString("\n\n"))
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
        }

        internal fun mergeOpenAiToolsJson(vararg arrays: JSONArray?): JSONArray? {
            val merged = JSONArray()
            for (arr in arrays) {
                if (arr == null) continue
                for (i in 0 until arr.length()) {
                    merged.put(arr.get(i))
                }
            }
            return merged.takeIf { it.length() > 0 }
        }

        fun resolveEffectivePrompt(
            rawPrompt: String,
            hasAttachments: Boolean,
            hasDocuments: Boolean = false,
        ): String {
            val trimmed = rawPrompt.trim()
            if (trimmed.isNotEmpty()) return trimmed
            return when {
                hasDocuments && !hasAttachments -> DEFAULT_DOC_PROMPT
                hasAttachments -> DEFAULT_PHOTO_PROMPT
                else -> ""
            }
        }

        fun buildDiagnosticsText(
            appVersion: String,
            androidSdk: Int,
            supportedAbis: String,
            probe: DeviceProbe,
            telemetry: EngineTelemetry,
            memAvailMb: Long,
            installedCount: Int,
            modelsUsedMb: Long,
            storageFreeMb: Long,
            socTier: String = "UNSUPPORTED (cpu)",
            memTotalMb: Long = 0L,
            swapTotalMb: Long = 0L,
            fastRpcStage: String = "not_run",
            capabilities: EngineCapabilities? = null,
            contextMaxTokens: Int = HarmonyPreferences.DEFAULT_MAX_CONTEXT,
        ): String {
            return buildString {
                appendLine("=== Harmony: Chat with Qwen4 — Diagnostics (PII-Free) ===")
                appendLine("App: $appVersion | Android API: $androidSdk | ABIs: $supportedAbis")
                appendLine("SoC Tier: $socTier | PageSize: ${probe.pageSize} B | FastRPC libcdsprpc: ${probe.hasCdsprpc} ($fastRpcStage) | i8mm: ${probe.hasI8mm}")
                appendLine("Engine: running=${telemetry.running} attached_external=${telemetry.attachedExternal} backend=${telemetry.backend}")
                if (capabilities != null) {
                    appendLine("Engine Target: ${capabilities.engineFamily}")
                    appendLine("Model Source: ${capabilities.modelSourceStatus}")
                    appendLine("Capabilities: FITQ=${capabilities.fitqKernelStatus} | DFlash2=${capabilities.dflash2Status} | Swift=${capabilities.swiftOverlayStatus} | Q4PC=${capabilities.q4pcRamLruStatus}")
                }
                appendLine("Model: ${telemetry.modelProfile.ifBlank { "none" }} | Vision: ${telemetry.visionLoaded} | Engram O_DIRECT: ${telemetry.engramOdirect}")
                appendLine("Memory: PhysicalMemTotal=${memTotalMb} MiB | MemAvail=${memAvailMb} MiB | SwapTotal=${swapTotalMb} MiB | VmRSS=${telemetry.vmRssMb.toInt()} MiB | DMA-BUF=${telemetry.dmaBufMb.toInt()} MiB")
                appendLine("Perf: write=${String.format("%.2f", telemetry.lastWriteTps)} tok/s | read=${String.format("%.2f", telemetry.lastReadTps)} tok/s | zero_miss=${String.format("%.2f", telemetry.lastZeroMissTps)} tok/s")
                if (telemetry.hasAdaptiveStats) {
                    appendLine("Adaptive Spec: ${telemetry.formatAdaptiveDiagnostics()}")
                }
                if (telemetry.hasTreeStats) {
                    appendLine("Spine Tree: ${telemetry.formatTreeDiagnostics()}")
                }
                appendLine("FlashAdapter-KV: ${telemetry.flashAdapterKv.formatRedactedReportLine(contextMaxTokens)}")
                appendLine("Storage (F2FS no_backup): files=$installedCount | used=${modelsUsedMb} MiB | free=${storageFreeMb} MiB")
                appendLine("App Repo: ${ModelCatalog.ANDROID_REPO_URL}")
                appendLine("Source: ${ModelCatalog.GITHUB_REPO_URL}")
                appendLine("Weights: ${ModelCatalog.HF_REPO_ID}")
            }
        }
    }
}
