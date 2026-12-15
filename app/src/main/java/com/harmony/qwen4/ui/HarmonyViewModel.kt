// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.Application
import android.app.LocaleManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.LocaleList
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.MainActivity
import com.harmony.qwen4.R
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ContentSafetyFilter
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.DocumentChunker
import com.harmony.qwen4.data.DocumentPromptComposer
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.InMemoryDocumentChunkIndex
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryExtractor
import com.harmony.qwen4.data.MemoryItem
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.MemoryPromptComposer
import com.harmony.qwen4.data.MemoryRepository
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.Personalization
import com.harmony.qwen4.data.RepetitionLoopBreaker
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.RsiPreset
import com.harmony.qwen4.data.SecureKeyVault
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.StoredMessage
import com.harmony.qwen4.data.StreamingThinkTracker
import com.harmony.qwen4.data.ThemeMode
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.ToolCallRecord
import com.harmony.qwen4.data.TypingPrewarmController
import com.harmony.qwen4.data.TypingPrewarmPolicy
import com.harmony.qwen4.data.TypingPrewarmSnapshot
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.VitCritiqueOutcome
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineCapabilities
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FastRpcProbeResult
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HarmonyNative
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.engine.HardwareCompatibilityReport
import com.harmony.qwen4.engine.ImageHandoffPhase
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.engine.OemBackgroundGuidance
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.DownloadProgressBus
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ImageModelPack
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelDownloadWorker
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.PrefixCacheSummary
import com.harmony.qwen4.models.StorageSummary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

@Immutable
data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val seq: Int = 0,
    val role: String, // "user" or "assistant"
    val content: String = "",
    val reasoning: String = "",
    val thinkingMs: Long = 0L,
    val hasAnswerStarted: Boolean = false,
    val loopStopped: Boolean = false,
    val toolCalls: List<ToolCallRecord> = emptyList(),
    val attachments: List<MediaAttachment> = emptyList(),
    val attachmentLabels: List<String> = emptyList(),
    val mediaRefs: List<String> = emptyList(),
    val agentSteps: List<AgentStep> = emptyList(),
    val agentSummaryLabel: String = "",
    val sources: List<WebSource> = emptyList(),
    val ttftMs: Long? = null,
    val tokPerSec: Double? = null,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val flagged: Boolean = false,
    val redacted: Boolean = false,
    val flagCategory: String = "",
    val recalledContext: String = "",
    val generatedImageRefs: List<String> = emptyList(),
    val generatedImageAspect: String = "1:1",
    val imageGenState: ImageGenerationUiState? = null,
)

@Immutable
data class MemoryFeedbackEvent(
    val nonce: Long,
    val kind: MemoryMutationKind,
    val summary: String,
    val canUndo: Boolean = true,
)

data class DownloadUiState(
    val filename: String,
    val state: String,
    val percent: Int = 0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val speedBps: Long = 0L,
    val activeStreams: Int = 1,
    val maxStreams: Int = 1,
    val etaSeconds: Long = -1L,
    val error: String = "",
)

data class HarmonyUiState(
    val telemetry: EngineTelemetry = EngineTelemetry(),
    val deviceProbe: DeviceProbe = DeviceProbe(),
    val fastRpcProbe: FastRpcProbeResult? = null,
    val isProbingNpu: Boolean = false,
    val socProfile: DspSkelExtractor.SocProfile = DspSkelExtractor.SocProfile(
        tier = DspSkelExtractor.SupportTier.UNSUPPORTED,
        targetArch = null,
        detectedSoc = "Detecting…",
        badgeLabel = "Detecting SoC…",
    ),
    val memTotalMb: Long = 0L,
    val memAvailMb: Long = 0L,
    val swapTotalMb: Long = 0L,
    val totalPhysicalRamBytes: Long = 0L,
    val hardwareProbeReady: Boolean = false,
    val hardwareCompatibility: HardwareCompatibilityReport = HardwareCompatibility.classify(
        totalRamBytes = 0L,
        socProfile = DspSkelExtractor.SocProfile(
            tier = DspSkelExtractor.SupportTier.VERIFIED_SM8850,
            targetArch = "v81",
            detectedSoc = "Detecting…",
            badgeLabel = "Detecting SoC…",
        ),
    ),
    val selfHealBanner: String = "",
    val engineStatusBanner: String = "",
    val messages: List<ChatMessage> = emptyList(),
    val hasEarlierMessages: Boolean = false,
    val totalMessagesCount: Int = 0,
    val compactedSummary: String = "",
    val compactedUpToSeq: Int = -1,
    val isCompacting: Boolean = false,
    val speakingMessageId: String? = null,
    val isLiveVoiceActive: Boolean = false,
    val liveSpeechDoneNonce: Int = 0,
    val liveVoiceCaptionUser: String = "",
    val liveVoiceCaptionAssistant: String = "",
    val responseStyle: ResponseStyle = ResponseStyle.NATURAL,
    val customInstructions: String = "",
    val ttsSpeechRate: Float = HarmonyPreferences.DEFAULT_TTS_SPEECH_RATE,
    val agentMode: AgentMode = AgentMode.OFF,
    val singleLinkUrlToRead: String? = null,
    val customSearchEndpoint: String = "",
    val searxngUrl: String = "",
    val jsMarkdownReaderEnabled: Boolean = HarmonyPreferences.DEFAULT_JS_MARKDOWN_READER_ENABLED,
    val webSearchProvider: WebSearchProvider = HarmonyPreferences.DEFAULT_WEB_SEARCH_PROVIDER,
    val tavilySearchDepth: String = HarmonyPreferences.DEFAULT_TAVILY_SEARCH_DEPTH,
    val tavilyKeyMasked: String = "",
    val hasTavilyKey: Boolean = false,
    val serialTeamWebEnabled: Boolean = HarmonyPreferences.DEFAULT_SERIAL_TEAM_WEB_ENABLED,
    val cameraConsentAccepted: Boolean = HarmonyPreferences.DEFAULT_CAMERA_CONSENT,
    val voiceConsentAccepted: Boolean = HarmonyPreferences.DEFAULT_VOICE_CONSENT,
    val voiceOnlineFallbackConsented: Boolean = HarmonyPreferences.DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT,
    val webResearchConsentAccepted: Boolean = HarmonyPreferences.DEFAULT_WEB_RESEARCH_CONSENT,
    val themeMode: ThemeMode = HarmonyPreferences.DEFAULT_THEME_MODE,
    val appLanguage: AppLanguage = HarmonyPreferences.DEFAULT_APP_LANGUAGE,
    val pendingUndoDeleteTitle: String? = null,
    val conversations: List<ConversationSummary> = emptyList(),
    val activeConversationId: String = "",
    val activeConversationTitle: String = "New Chat",
    val historySearchQuery: String = "",
    val contextUsedTokens: Int = 0,
    val contextMaxTokens: Int = HarmonyPreferences.DEFAULT_MAX_CONTEXT,
    val showContextWarning: Boolean = false,
    val composerText: String = "",
    val composerExternalVersion: Long = 0L,
    val pendingAttachments: List<MediaAttachment> = emptyList(),
    val pendingDocuments: List<AttachedDocument> = emptyList(),
    val readingDocumentName: String? = null,
    val reasoningEffort: String = "medium",
    val thinkingMode: ThinkingMode = ThinkingMode.THINK,
    val rsiPreset: RsiPreset = RsiPreset.OFF,
    val visionPreset: VisionPreset = VisionPreset.BALANCED,
    val visionFreedNotice: Boolean = false,
    val pendingPhotoQaShortcut: Boolean = false,
    val isGenerating: Boolean = false,
    val lastTtftMs: Long? = null,
    val catalog: List<ModelArtifact> = ModelCatalog.defaultArtifacts,
    val localFiles: List<LocalModelFile> = emptyList(),
    val storageSummary: StorageSummary = StorageSummary("", 0L, 0L, 0L),
    val prefixCacheSummary: PrefixCacheSummary = PrefixCacheSummary("", 0, 0L),
    val stateCacheSummary: PrefixCacheSummary = PrefixCacheSummary("", 0, 0L),
    val swiftOverlayEnabled: Boolean = false,
    val prefixCacheRamSlots: Int = HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
    val moeTopK: Int = HarmonyPreferences.DEFAULT_MOE_TOP_K,
    val prefillGpuShare: Int = HarmonyPreferences.DEFAULT_PREFILL_GPU_SHARE,
    val draftAdaptiveEnabled: Boolean = HarmonyPreferences.DEFAULT_DRAFT_ADAPTIVE,
    val draftTreeEnabled: Boolean = HarmonyPreferences.DEFAULT_DRAFT_TREE,
    val typingPrewarmEnabled: Boolean = HarmonyPreferences.DEFAULT_TYPING_PREWARM,
    val stateCacheEnabled: Boolean = HarmonyPreferences.DEFAULT_STATE_CACHE_ENABLED,
    val twoPassPrefillEnabled: Boolean = HarmonyPreferences.DEFAULT_TWO_PASS_PREFILL,
    val showPerformanceStats: Boolean = HarmonyPreferences.DEFAULT_SHOW_PERFORMANCE_STATS,
    val lastPrewarmWarmedTokens: Int = 0,
    val v4Migration: ModelCatalog.V4MigrationState = ModelCatalog.V4MigrationState(showBanner = false),
    val engineCapabilities: EngineCapabilities = EngineCapabilities.resolve(
        socTier = DspSkelExtractor.SupportTier.UNSUPPORTED,
        telemetry = EngineTelemetry(),
        installedTrunkFilename = "",
        installedDrafterFilename = "",
        overlayInstalledReady = false,
        swiftOverlayEnabled = false,
        prefixCacheRamSlots = HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO,
        prefixCacheDiskFiles = 0,
        memTotalMb = 0L,
    ),
    val downloads: Map<String, DownloadUiState> = emptyMap(),
    val wifiOnlyDownloads: Boolean = true,
    val onboardingEngram: EngramChoice = EngramChoice.Q4_FAST,
    val onboardingIncludeDflash2: Boolean = true,
    val onboardingIncludeVision: Boolean = true,
    val onboardingIncludeImagePack: Boolean = false,
    val installedImagePackName: String? = null,
    val onboardingBundleFiles: List<String> = emptyList(),
    val onboardingAutoStartPending: Boolean = false,
    val manifestNotice: String? = null,
    val importBanner: String? = null,
    val verifyBanner: String? = null,
    val port: Int = HarmonyPreferences.DEFAULT_PORT,
    val lanEnabled: Boolean = false,
    val apiKey: String = "",
    val keepEngineLoaded: Boolean = false,
    val endpointMode: EndpointMode = EndpointMode.LOCAL_NPU,
    val customEndpointUrl: String = "",
    val customEndpointApiKey: String = "",
    val selectedModelFile: String = "",
    val selectedEngramFile: String = "",
    val onboardingDismissed: Boolean = HarmonyPreferences.DEFAULT_ONBOARDING_DISMISSED,
    val localFilesLoaded: Boolean = false,
    val customExternalModelDir: String = "",
    val customProfiles: List<CustomModelProfile> = emptyList(),
    val activeCustomProfileId: String = "",
    val customImportProgress: String? = null,
    val disclaimerAccepted: Boolean = false,
    val ignoringBatteryOpt: Boolean = false,
    val oemGuide: OemBackgroundGuidance.Guide = OemBackgroundGuidance.forManufacturer(),
    val flagCount: Int = 0,
    val activeArtifact: WebArtifact? = null,
    val showLiveVoice: Boolean = false,
    // On-device Self-Improving Memory & Rules + Temporary/Incognito Chat
    val memoryEnabled: Boolean = HarmonyPreferences.DEFAULT_MEMORY_ENABLED,
    val memoryAutoLearn: Boolean = HarmonyPreferences.DEFAULT_MEMORY_AUTO_LEARN,
    val isIncognito: Boolean = false,
    val activeMemorySnapshot: String = "",
    val memories: List<MemoryItem> = emptyList(),
    val memoryFeedback: MemoryFeedbackEvent? = null,
) {
    /**
     * Records user typing from `TextFieldState` without bumping [composerExternalVersion], so
     * Compose never echoes stale text back into `BasicTextField` and never wipes IME composing spans.
     */
    fun withImeComposerText(text: String): HarmonyUiState = copy(composerText = text)

    /**
     * Applies a programmatic/external composer mutation (Send clear, starter chip, slash command,
     * voice dictation, share intent, draft restore) and bumps [composerExternalVersion] so
     * `LaunchedEffect(state.composerExternalVersion)` always syncs `TextFieldState` — even across
     * same-frame `"" -> "hi" -> ""` `StateFlow` conflation.
     */
    fun withExternalComposerText(text: String): HarmonyUiState = copy(
        composerText = text,
        composerExternalVersion = composerExternalVersion + 1L,
    )
}

class HarmonyViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val prefs = HarmonyPreferences(appContext)
    private val keyVault = SecureKeyVault(appContext)
    private val repo = ModelRepository(appContext)
    private val api = HarmonyApiClient()
    private val historyStore = ChatHistoryStore(appContext)
    private val memoryRepo = MemoryRepository(historyStore)
    private val incognitoDocIndex = InMemoryDocumentChunkIndex()
    private val flagStoreFile = File(appContext.filesDir, "ai_flag_reports.json")
    private var memoryReflectionJob: Job? = null
    @Volatile
    private var turnsSinceLastReflection: Int = MemoryExtractor.TIER2_MIN_TURN_COOLDOWN
    private val memoryFeedbackSeq = AtomicLong(0L)
    @Volatile
    private var cachedTavilyApiKey: String = ""
    private val ttsController = OfflineTtsController(
        context = appContext,
        onStateChanged = { speakingId ->
            _ui.update { it.copy(speakingMessageId = speakingId) }
        },
        onAllSpoken = {
            if (_ui.value.isLiveVoiceActive) {
                _ui.update { it.copy(liveSpeechDoneNonce = it.liveSpeechDoneNonce + 1) }
            }
        },
    ).apply {
        setSpeechRate(prefs.ttsSpeechRate)
    }
    private var searchDebounceJob: Job? = null
    private var draftDebounceJob: Job? = null
    private var lastDeletedSnapshot: Pair<ConversationSummary, List<StoredMessage>>? = null
    private val activeTurnId = AtomicLong(0L)

    private val uiForeground = MutableStateFlow(false)

    private val _ui = MutableStateFlow(
        run {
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
                contextMaxTokens = prefs.maxContext,
                port = prefs.port,
                lanEnabled = prefs.lanEnabled,
                apiKey = prefs.apiKey,
                keepEngineLoaded = prefs.keepEngineLoaded,
                endpointMode = EndpointMode.fromName(prefs.endpointModeName),
                customEndpointUrl = prefs.customEndpointUrl,
                customEndpointApiKey = prefs.customEndpointApiKey,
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
                ignoringBatteryOpt = readBatteryOptIgnored(),
                oemGuide = OemBackgroundGuidance.forManufacturer(),
            )
        },
    )
    val ui: StateFlow<HarmonyUiState> = _ui.asStateFlow()

    private var streamJob: Job? = null
    private var pollJob: Job? = null
    private val prewarmController = TypingPrewarmController(
        scope = viewModelScope,
        debounceMs = HarmonyPreferences.TYPING_PREWARM_DEBOUNCE_MS,
        dispatch = { snap ->
            api.sendPrewarm(
                port = snap.port,
                apiKey = snap.apiKey,
                messages = snap.messages,
                draftText = snap.draftText,
                reasoningEffort = snap.reasoningEffort,
                priority = "typing",
            )
        },
        onResult = { res ->
            if (res.isSuccess && res.warmedTokens > 0) {
                _ui.update { it.copy(lastPrewarmWarmedTokens = res.warmedTokens) }
            }
        },
    )

    private data class PendingEphemeralBatch(
        val jobId: String,
        val messageId: String,
        val aspectRatio: String,
        val resultDeferred: CompletableDeferred<Intent>,
        val onProgress: (step: Int, totalSteps: Int, rgb: ByteArray?, w: Int, h: Int) -> Unit,
    )

    @Volatile
    private var pendingEphemeralBatch: PendingEphemeralBatch? = null

    @Volatile
    private var activeLeaseJob: Job? = null

    @Volatile
    private var pinnedEditImageRef: String? = null

    private val androidLeaseExecutor = object : HardwareLeaseExecutor {
        // HarmonyEngineService (`:engine` FGS) atomically suspends Qwen4, checks post-suspend `/proc/meminfo`,
        // runs `:image`, verifies PID death, and resumes Qwen4 — never abort on pre-suspend MemAvailable!
        override val defersSuspendAndMemCheckToService: Boolean = true

        override fun readThermalAndBattery() = ImageOrchestrator.readThermalAndBatterySnapshot(appContext)

        override fun readMemAvailableMb(): Long = MemoryGuard.readPhysicalMemInfo(appContext).memAvailMb

        // Actual native suspend/resume & PID-death verification are owned by HarmonyEngineService (`:engine` FGS).
        override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true

        override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true

        override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true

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
            // After `:engine` resumes, wait briefly for loopback `/v1/health` if needed (no stale telemetry poll!)
            val healthy = withTimeoutOrNull(4_000L) {
                var ok = false
                repeat(16) {
                    if (api.fetchHealth(st.port, st.apiKey) != null) {
                        ok = true
                        return@repeat
                    }
                    delay(200L)
                }
                ok
            } ?: false
            if (!healthy) return ""

            val sb = StringBuilder()
            runCatching {
                val endpoint = EndpointConfig(
                    mode = EndpointMode.LOCAL_NPU,
                    localPort = st.port,
                    apiKey = st.apiKey,
                )
                api.streamChatCompletion(
                    endpoint = endpoint,
                    model = st.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" },
                    messages = messages,
                    reasoningEffort = "low",
                    maxTokens = if (stage.role == com.harmony.qwen4.engine.LlmRole.HTML_DRAFTER) 2048 else 320,
                    temperature = if (stage.requiresVision) 0.0 else 0.2,
                    thinkingBudget = 0,
                ).collect { ev ->
                    if (ev is ChatStreamEvent.ContentDelta && ev.text.isNotEmpty()) {
                        sb.append(ev.text)
                    }
                }
            }
            return sb.toString()
        }

        override suspend fun runEphemeralImageBatch(
            jobs: List<ImageRenderJob>,
            blackboard: PipelineBlackboard,
            onSlotProgress: (slotIdx: Int, step: Int, totalSteps: Int, previewRgb: ByteArray?, w: Int, h: Int) -> Unit,
        ): List<ImageRenderSlotResult> {
            val pack = ImageModelCatalog.findInstalledOfficialPack(ImageModelCatalog.imageModelsDir(appContext))
                ?: return listOf(ImageRenderSlotResult("slot_1", success = false, errorMsg = "Optional Image Pack not installed"))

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
                requiredMb = pack.requiredRamMb,
                isIncognito = blackboard.isIncognito,
            ).apply {
                putExtra(HarmonyEngineService.EXTRA_IMAGE_BATCH_JSON, batchArr.toString())
            }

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

            val resIntent = withTimeoutOrNull(185_000L) { deferred.await() }
            pendingEphemeralBatch = null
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
        }
    }

    val leaseScheduler: HardwareLeaseScheduler = HardwareLeaseScheduler(androidLeaseExecutor)

    private suspend fun materializeSlotResult(
        slotId: String,
        ok: Boolean,
        outPath: String,
        errMsg: String,
        cancelled: Boolean,
        isIncognito: Boolean,
        modelLabel: String,
    ): ImageRenderSlotResult {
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

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                HarmonyEngineService.ACTION_ENGINE_STATE_BROADCAST -> {
                    val json = intent.getStringExtra(HarmonyEngineService.EXTRA_STATE_JSON) ?: return
                    val parsed = EngineTelemetry.fromJson(json, fallbackPort = prefs.port, fallbackHost = prefs.bindHost)
                    _ui.update { cur ->
                        cur.copy(
                            telemetry = if (parsed.running) {
                                cur.telemetry.copy(
                                    running = true,
                                    attachedExternal = parsed.attachedExternal,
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
                        cur.copy(
                            fastRpcProbe = probeRes,
                            isProbingNpu = false,
                            memTotalMb = if (probeRes.memTotalMb > 0L) probeRes.memTotalMb else cur.memTotalMb,
                            memAvailMb = if (probeRes.memAvailMb > 0L) probeRes.memAvailMb else cur.memAvailMb,
                            swapTotalMb = if (probeRes.swapTotalMb > 0L) probeRes.swapTotalMb else cur.swapTotalMb,
                        )
                    }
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

    init {
        // Cold-start Incognito zero-disk sweep: wipe orphaned generated PNGs + any stale suspend .q4state
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { MediaCache.clearIncognitoImageCache(appContext) }
            runCatching { HarmonyEngineService.clearOrphanedSuspendState(appContext.cacheDir) }
        }
        registerEngineReceiver()
        checkLmkdSelfHeal()
        loadInitialChatHistory()
        refreshLocalModels()
        refreshRemoteManifest()
        runSafeDeviceProbe()
        observeSharedDownloadBus()
        observeWorkDownloads()
    }

    private fun registerEngineReceiver() {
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

    private fun checkLmkdSelfHeal() {
        viewModelScope.launch(Dispatchers.IO) {
            val exits = MemoryGuard.inspectHistoricalEngineExits(appContext)
            val decision = MemoryGuard.evaluateEngineExitHistory(
                exits = exits,
                lastHandledTs = prefs.lastHandledCrashTimestampMs,
                currentBudgetMb = prefs.ramBudgetMb,
            )
            if (decision.latestTimestampMs > prefs.lastHandledCrashTimestampMs) {
                prefs.lastHandledCrashTimestampMs = decision.latestTimestampMs
            }
            if (decision.detectedCrash) {
                if (decision.recommendCpuFallback) {
                    prefs.cachedCpuFallback = true
                } else if (decision.newRamBudgetMb != prefs.ramBudgetMb) {
                    prefs.ramBudgetMb = decision.newRamBudgetMb
                }
                _ui.update { it.copy(selfHealBanner = decision.userBanner) }
            }
        }
    }

    private fun runSafeDeviceProbe() {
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

    /**
     * Triggers the <1s live FastRPC Unsigned PD + Q4_OP_PING + 64 KiB dma40 probe inside
     * the isolated `:engine` process BEFORE downloading 21 GB of weights.
     */
    fun runFastRpcSelfTest() {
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

    /**
     * Lifecycle-gated polling: ZERO background UI wakeups when Activity is stopped!
     */
    fun setUiForeground(foreground: Boolean) {
        uiForeground.value = foreground
        if (foreground) {
            _ui.update { it.copy(ignoringBatteryOpt = readBatteryOptIgnored()) }
            startTelemetryPolling()
        } else {
            pollJob?.cancel()
            pollJob = null
        }
    }

    fun openArtifact(artifact: WebArtifact) {
        _ui.update { it.copy(activeArtifact = artifact) }
    }

    fun closeArtifact() {
        _ui.update { it.copy(activeArtifact = null) }
    }

    fun openLiveVoice() {
        _ui.update { it.copy(showLiveVoice = true) }
    }

    fun closeLiveVoice() {
        _ui.update { it.copy(showLiveVoice = false) }
    }

    fun onUiMemoryTrim() {
        // Reclaim UI bitmap & parsed Markdown AST caches under Android 14-16 TRIM_MEMORY_UI_HIDDEN/BACKGROUND
        MediaCache.clearMemoryCache()
        MarkdownParser.clearParsedCache()
        _ui.update { it.copy(verifyBanner = null, importBanner = null) }
    }

    private fun startTelemetryPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            while (isActive && uiForeground.value) {
                val cur = _ui.value
                val mem = withContext(Dispatchers.IO) { MemoryGuard.readPhysicalMemInfo(appContext) }
                if (cur.endpointMode == EndpointMode.LOCAL_NPU) {
                    val stats = api.fetchStats(cur.port, cur.apiKey)
                    val health = stats ?: api.fetchHealth(cur.port, cur.apiKey)
                    if (health != null) {
                        _ui.update { s ->
                            s.copy(
                                telemetry = health.copy(
                                    running = true,
                                    port = s.port,
                                    bindHost = if (s.lanEnabled) "0.0.0.0" else "127.0.0.1",
                                    memTotalMb = if (health.memTotalMb > 0.0) health.memTotalMb else mem.memTotalMb.toDouble(),
                                    memAvailMb = if (health.memAvailMb > 0.0) health.memAvailMb else mem.memAvailMb.toDouble(),
                                ),
                                memTotalMb = mem.memTotalMb,
                                memAvailMb = mem.memAvailMb,
                                swapTotalMb = mem.swapTotalMb,
                            )
                        }
                    } else {
                        _ui.update { s ->
                            s.copy(
                                telemetry = s.telemetry.copy(
                                    running = false,
                                    busy = false,
                                    memAvailMb = mem.memAvailMb.toDouble(),
                                ),
                                memTotalMb = mem.memTotalMb,
                                memAvailMb = mem.memAvailMb,
                                swapTotalMb = mem.swapTotalMb,
                            )
                        }
                    }
                } else {
                    _ui.update { s ->
                        s.copy(
                            memTotalMb = mem.memTotalMb,
                            memAvailMb = mem.memAvailMb,
                            swapTotalMb = mem.swapTotalMb,
                        )
                    }
                }
                delay(2000L)
            }
        }
    }

    private fun observeSharedDownloadBus() {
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
                _ui.update { it.copy(downloads = uiMap) }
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

    private fun observeWorkDownloads() {
        viewModelScope.launch {
            WorkManager.getInstance(appContext)
                .getWorkInfosByTagFlow(ModelRepository.WORK_TAG_MODEL_DL)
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

    private suspend fun onDownloadCompletedRefresh() {
        val files = withContext(Dispatchers.IO) { repo.listLocalFiles(prefs.customExternalModelDir) }
        refreshLocalModels()
        val cur = _ui.value
        if (cur.onboardingAutoStartPending && cur.onboardingBundleFiles.isNotEmpty()) {
            val installedNames = files.filter { !it.isPartial }.map { it.file.name }.toSet()
            if (cur.onboardingBundleFiles.all { it in installedNames }) {
                if (uiForeground.value) {
                    _ui.update {
                        it.copy(
                            onboardingAutoStartPending = false,
                            engineStatusBanner = "Download verified! Starting local Qwen4 engine…",
                        )
                    }
                    startEngine()
                } else {
                    _ui.update {
                        it.copy(
                            onboardingAutoStartPending = false,
                            engineStatusBanner = "Download verified! Open Harmony to start the local Qwen4 engine.",
                        )
                    }
                }
            }
        }
    }

    fun isActiveNetworkMetered(): Boolean {
        return runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            cm?.isActiveNetworkMetered == true
        }.getOrDefault(false)
    }

    private fun readBatteryOptIgnored(): Boolean {
        return runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isIgnoringBatteryOptimizations(appContext.packageName) == true
        }.getOrDefault(false)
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

    fun updateComposerText(text: String) {
        if (text.isNotEmpty()) {
            memoryReflectionJob?.cancel()
        }
        _ui.update { it.withExternalComposerText(text) }
        scheduleTypingPrewarm(text)
        scheduleDraftSave(text)
    }

    /**
     * Called exclusively by `UnifiedComposerBar`'s `TextFieldState` `snapshotFlow` when the user
     * types via the soft/hardware keyboard. Intentionally does NOT bump `composerExternalVersion`.
     */
    fun updateComposerTextFromIme(text: String) {
        if (text.isNotEmpty()) {
            memoryReflectionJob?.cancel()
        }
        _ui.update { it.withImeComposerText(text) }
        scheduleTypingPrewarm(text)
        scheduleDraftSave(text)
    }

    private fun scheduleDraftSave(text: String) {
        val s = _ui.value
        if (s.isIncognito) return
        val convId = s.activeConversationId
        if (convId.isBlank()) return
        draftDebounceJob?.cancel()
        draftDebounceJob = viewModelScope.launch(Dispatchers.IO) {
            delay(400L)
            runCatching { historyStore.saveDraft(convId, text) }
        }
    }

    private fun scheduleTypingPrewarm(draftText: String) {
        val s = _ui.value
        val eligible = TypingPrewarmPolicy.shouldTrigger(
            enabled = s.typingPrewarmEnabled,
            endpointMode = s.endpointMode,
            engineRunning = s.telemetry.running,
            modelLoaded = s.telemetry.modelLoaded,
            isGenerating = s.isGenerating,
            hasPendingMedia = s.pendingAttachments.isNotEmpty(),
            draftText = draftText,
        )
        if (!eligible) {
            prewarmController.onDraftChanged(eligible = false, snapshot = null)
            return
        }
        val effectiveMemorySnapshot = when {
            s.isIncognito || !s.memoryEnabled -> ""
            s.activeMemorySnapshot.isNotBlank() -> s.activeMemorySnapshot
            s.messages.isEmpty() -> MemoryPromptComposer.buildSessionCoreSnapshot(s.memories).text
            else -> ""
        }
        val compactable = s.messages
            .filter { !it.redacted && it.attachments.isEmpty() && it.content.isNotBlank() }
            .map {
                ConversationCompactor.CompactableMessage(
                    seq = it.seq,
                    role = it.role,
                    content = it.content,
                    redacted = it.redacted,
                    recalledContext = if (s.isIncognito) {
                        DocumentPromptComposer.stripMemoryContextForIncognito(it.recalledContext)
                    } else {
                        it.recalledContext
                    },
                )
            }
        val prewarmDirective = Personalization.composeSystemDirective(
            style = s.responseStyle,
            customInstructions = s.customInstructions,
            memorySnapshot = effectiveMemorySnapshot,
            rsiDirective = s.rsiPreset.systemDirective,
        )
        val wireMsgs = ConversationCompactor.buildCompactedWireMessages(
            allMessages = compactable,
            compactedSummary = s.compactedSummary,
            compactedUpToSeq = s.compactedUpToSeq,
            rsiDirective = prewarmDirective,
        )
        val prewarmDraftText = if (!s.isIncognito && s.memoryEnabled && s.memories.isNotEmpty()) {
            val alreadyInjected = MemoryPromptComposer.collectAlreadyInjectedNormalizedBullets(
                memorySnapshot = effectiveMemorySnapshot,
                priorRecalledContexts = s.messages.map { it.recalledContext },
            )
            val hits = runCatching {
                memoryRepo.retrieveRelevant(
                    query = draftText,
                    excludeNormalizedContents = alreadyInjected,
                    limit = MemoryPromptComposer.MAX_ZONE_B_ITEMS,
                )
            }.getOrDefault(emptyList())
            val zoneB = MemoryPromptComposer.buildTurnRecalledContext(hits)
            if (zoneB.blockText.isNotBlank()) "${zoneB.blockText}\n\n$draftText" else draftText
        } else {
            draftText
        }
        prewarmController.onDraftChanged(
            eligible = true,
            snapshot = TypingPrewarmSnapshot(
                port = s.port,
                apiKey = s.apiKey,
                messages = wireMsgs,
                draftText = prewarmDraftText,
                reasoningEffort = s.thinkingMode.wireEffort,
            ),
        )
    }

    fun cancelTypingPrewarm(resetFingerprint: Boolean = false) {
        prewarmController.cancelActive(resetFingerprint = resetFingerprint)
    }

    fun setReasoningEffort(effort: String) {
        val mode = ThinkingMode.fromWire(effort)
        prefs.reasoningEffort = mode.wireEffort
        _ui.update { it.copy(reasoningEffort = mode.wireEffort, thinkingMode = mode) }
    }

    fun setThinkingMode(mode: ThinkingMode) {
        prefs.reasoningEffort = mode.wireEffort
        _ui.update { it.copy(reasoningEffort = mode.wireEffort, thinkingMode = mode) }
    }

    fun cycleThinkingMode() {
        setThinkingMode(_ui.value.thinkingMode.next())
    }

    fun setVisionPreset(preset: VisionPreset) {
        prefs.visionPresetName = preset.name
        _ui.update { it.copy(visionPreset = preset) }
    }

    fun cycleVisionPreset() {
        setVisionPreset(_ui.value.visionPreset.next())
    }

    fun appendVoiceTranscript(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        _ui.update { cur ->
            val merged = if (cur.composerText.isBlank()) clean else "${cur.composerText.trimEnd()} $clean"
            cur.withExternalComposerText(merged)
        }
    }

    fun setEndpointMode(mode: EndpointMode) {
        if (mode != EndpointMode.LOCAL_NPU) {
            cancelTypingPrewarm(resetFingerprint = true)
        }
        prefs.endpointModeName = mode.name
        _ui.update { it.copy(endpointMode = mode, engineStatusBanner = "") }
    }

    fun enterPreviewDemoMode() {
        setEndpointMode(EndpointMode.DEMO_REPLAY)
        _ui.update {
            it.copy(
                composerText = "What is 17 times 23? Show Harmony preview.",
                composerExternalVersion = it.composerExternalVersion + 1L,
                engineStatusBanner = "Preview Demo Mode active (zero download required).",
            )
        }
    }

    fun setCustomEndpoint(url: String, apiKey: String) {
        prefs.customEndpointUrl = url
        prefs.customEndpointApiKey = apiKey
        _ui.update { it.copy(customEndpointUrl = url.trim(), customEndpointApiKey = apiKey.trim()) }
    }

    fun setKeepEngineLoaded(enabled: Boolean) {
        prefs.keepEngineLoaded = enabled
        _ui.update { it.copy(keepEngineLoaded = enabled) }
    }

    fun setMaxContext(tokens: Int) {
        val clamped = HarmonyPreferences.clampMaxContext(tokens)
        prefs.maxContext = clamped
        _ui.update { cur ->
            cur.copy(
                contextMaxTokens = clamped,
                showContextWarning = cur.contextUsedTokens >= (clamped * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
            )
        }
    }

    fun applyMaxContextAndRestart(tokens: Int) {
        setMaxContext(tokens)
        applyEngineSettingsAndRestart()
    }

    fun applyEngineSettingsAndRestart() {
        if (_ui.value.telemetry.running && !_ui.value.telemetry.attachedExternal) {
            viewModelScope.launch {
                stopEngine()
                delay(600L)
                startEngine()
            }
        }
    }

    fun setSwiftOverlayEnabled(enabled: Boolean) {
        prefs.swiftOverlayEnabled = enabled
        _ui.update { cur -> withDerivedEngineState(cur.copy(swiftOverlayEnabled = enabled)) }
    }

    fun setRsiPreset(preset: RsiPreset) {
        prefs.rsiPresetName = preset.name
        _ui.update { it.copy(rsiPreset = preset) }
    }

    fun dismissV4MigrationBanner() {
        prefs.v4MigrationDismissed = true
        _ui.update { cur -> withDerivedEngineState(cur) }
    }

    fun downloadMatchingSwiftOverlay(): String {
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

    fun startV5aUpgrade(): String {
        val cur = _ui.value
        val mig = cur.v4Migration
        val v5a = mig.v5aArtifact ?: return "V5-A artifact is not yet in the catalog."
        if (!mig.v5aLiveDownloadable) {
            val msg = "Harmony V5-A is awaiting live release in manifest.json; your V4 trunk remains fully active."
            _ui.update { it.copy(manifestNotice = msg) }
            return msg
        }
        startArtifactDownload(v5a)
        val pairedDflash = ModelCatalog.resolveDrafterForTrunk(v5a.filename, cur.catalog)
        if (pairedDflash != null && pairedDflash.sha256.length == 64) {
            val hasIt = cur.localFiles.any { !it.isPartial && it.file.name == pairedDflash.filename }
            if (!hasIt) startArtifactDownload(pairedDflash)
        }
        return "Downloading Harmony V5-A trunk via 8-stream parallel HTTPS (V4 kept intact)…"
    }

    fun setPrefixCacheRamSlots(slots: Int) {
        val clamped = HarmonyPreferences.clampPrefixCacheRamSlots(slots)
        prefs.prefixCacheRamSlots = clamped
        _ui.update { cur -> withDerivedEngineState(cur.copy(prefixCacheRamSlots = clamped)) }
    }

    fun setMoeTopK(topK: Int) {
        val effective = HarmonyPreferences.resolveEffectiveMoeTopK(topK, _ui.value.memTotalMb)
        prefs.moeTopK = effective
        _ui.update { it.copy(moeTopK = effective) }
    }

    fun setPrefillGpuShare(pct: Int) {
        val clamped = HarmonyPreferences.clampPrefillGpuShare(pct)
        prefs.prefillGpuShare = clamped
        _ui.update { it.copy(prefillGpuShare = clamped) }
    }

    fun setDraftAdaptiveEnabled(enabled: Boolean) {
        prefs.draftAdaptiveEnabled = enabled
        _ui.update { it.copy(draftAdaptiveEnabled = enabled) }
    }

    fun setDraftTreeEnabled(enabled: Boolean) {
        prefs.draftTreeEnabled = enabled
        _ui.update { it.copy(draftTreeEnabled = enabled) }
    }

    fun setTypingPrewarmEnabled(enabled: Boolean) {
        prefs.typingPrewarmEnabled = enabled
        if (!enabled) {
            cancelTypingPrewarm(resetFingerprint = true)
        }
        _ui.update { it.copy(typingPrewarmEnabled = enabled) }
    }

    fun setStateCacheEnabled(enabled: Boolean) {
        prefs.stateCacheEnabled = enabled
        _ui.update { it.copy(stateCacheEnabled = enabled) }
    }

    fun setTwoPassPrefillEnabled(enabled: Boolean) {
        prefs.twoPassPrefillEnabled = enabled
        _ui.update { it.copy(twoPassPrefillEnabled = enabled) }
    }

    fun setShowPerformanceStats(enabled: Boolean) {
        prefs.showPerformanceStats = enabled
        _ui.update { it.copy(showPerformanceStats = enabled) }
    }

    fun setResponseStyle(style: ResponseStyle) {
        prefs.responseStyleName = style.name
        _ui.update { it.copy(responseStyle = style) }
    }

    fun setCustomInstructions(raw: String) {
        val clamped = HarmonyPreferences.clampCustomInstructions(raw)
        prefs.customInstructions = clamped
        _ui.update { it.copy(customInstructions = clamped) }
    }

    fun setTtsSpeechRate(rate: Float) {
        val clamped = HarmonyPreferences.clampSpeechRate(rate)
        prefs.ttsSpeechRate = clamped
        ttsController.setSpeechRate(clamped)
        _ui.update { it.copy(ttsSpeechRate = clamped) }
    }

    fun cycleTtsSpeechRate() {
        setTtsSpeechRate(HarmonyPreferences.nextSpeechRate(_ui.value.ttsSpeechRate))
    }

    fun setAgentMode(mode: AgentMode) {
        _ui.update { cur ->
            cur.copy(
                agentMode = mode,
                singleLinkUrlToRead = if (mode != AgentMode.OFF) null else cur.singleLinkUrlToRead,
            )
        }
    }

    fun toggleReadLinkUrl(url: String) {
        _ui.update { cur ->
            cur.copy(
                singleLinkUrlToRead = if (cur.singleLinkUrlToRead == url) null else url,
                agentMode = AgentMode.OFF,
            )
        }
    }

    fun setCustomSearchEndpoint(url: String) {
        val clean = url.trim()
        prefs.searxngUrl = clean
        _ui.update { it.copy(customSearchEndpoint = clean, searxngUrl = clean) }
    }

    fun setSearxngUrl(url: String) {
        val clean = url.trim()
        prefs.searxngUrl = clean
        _ui.update { it.copy(searxngUrl = clean, customSearchEndpoint = clean) }
    }

    fun setJsMarkdownReaderEnabled(enabled: Boolean) {
        prefs.jsMarkdownReaderEnabled = enabled
        _ui.update { it.copy(jsMarkdownReaderEnabled = enabled) }
    }

    fun setWebResearchEnabled(enabled: Boolean) {
        prefs.webResearchConsentAccepted = enabled
        _ui.update { cur ->
            cur.copy(
                webResearchConsentAccepted = enabled,
                agentMode = if (!enabled && (cur.agentMode == AgentMode.WEB_SEARCH || cur.agentMode == AgentMode.DEEP_RESEARCH)) {
                    AgentMode.OFF
                } else {
                    cur.agentMode
                },
                singleLinkUrlToRead = if (!enabled) null else cur.singleLinkUrlToRead,
            )
        }
    }

    fun setWebSearchProvider(provider: WebSearchProvider) {
        prefs.webSearchProvider = provider
        _ui.update { it.copy(webSearchProvider = provider) }
    }

    fun setTavilySearchDepth(depth: String) {
        val clamped = HarmonyPreferences.clampTavilySearchDepth(depth)
        prefs.tavilySearchDepth = clamped
        _ui.update { it.copy(tavilySearchDepth = clamped) }
    }

    fun setSerialTeamWebEnabled(enabled: Boolean) {
        prefs.serialTeamWebEnabled = enabled
        _ui.update { it.copy(serialTeamWebEnabled = enabled) }
    }

    fun saveTavilyApiKey(rawKey: String, onDone: (Boolean) -> Unit = {}) {
        val clean = rawKey.trim()
        viewModelScope.launch(Dispatchers.IO) {
            val saved = keyVault.putSecret(SecureKeyVault.KEY_TAVILY_API_KEY, clean)
            if (saved) {
                cachedTavilyApiKey = clean
                WebResearchEngine.resetTavilyCooldown()
                _ui.update {
                    it.copy(
                        tavilyKeyMasked = SecureKeyVault.maskApiKey(clean),
                        hasTavilyKey = clean.isNotBlank(),
                    )
                }
            }
            withContext(Dispatchers.Main) {
                onDone(saved)
            }
        }
    }

    fun clearTavilyApiKey() {
        viewModelScope.launch(Dispatchers.IO) {
            keyVault.clearSecret(SecureKeyVault.KEY_TAVILY_API_KEY)
            cachedTavilyApiKey = ""
            WebResearchEngine.resetTavilyCooldown()
            _ui.update {
                it.copy(
                    tavilyKeyMasked = "",
                    hasTavilyKey = false,
                )
            }
        }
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
        _ui.update {
            it.copy(
                cameraConsentAccepted = HarmonyPreferences.DEFAULT_CAMERA_CONSENT,
                voiceConsentAccepted = HarmonyPreferences.DEFAULT_VOICE_CONSENT,
                voiceOnlineFallbackConsented = HarmonyPreferences.DEFAULT_VOICE_ONLINE_FALLBACK_CONSENT,
                webResearchConsentAccepted = HarmonyPreferences.DEFAULT_WEB_RESEARCH_CONSENT,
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
        _ui.update { it.copy(appLanguage = language) }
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

    fun clearAllLocalChatsAndMedia() {
        cancelTypingPrewarm(resetFingerprint = true)
        memoryReflectionJob?.cancel()
        draftDebounceJob?.cancel()
        ttsController.stop()
        if (_ui.value.isGenerating) abortGeneration()
        lastDeletedSnapshot = null
        prefs.activeConversationId = ""
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { historyStore.clearAllConversations() }
            runCatching { memoryRepo.clearAll() }
            incognitoDocIndex.clearAllDocumentChunks()
            pinnedEditImageRef = null
            runCatching { MediaCache.clearExportCache(appContext) }
            runCatching { MediaCache.clearIncognitoImageCache(appContext) }
            runCatching { HarmonyEngineService.clearOrphanedSuspendState(appContext.cacheDir) }
            runCatching { MediaCache.pruneUnusedMedia(appContext, emptySet()) }
            runCatching { MediaCache.clearMemoryCache() }
            _ui.update {
                it.copy(
                    conversations = emptyList(),
                    activeConversationId = "",
                    activeConversationTitle = "New Chat",
                    activeMemorySnapshot = "",
                    memories = emptyList(),
                    memoryFeedback = null,
                    isIncognito = false,
                    messages = emptyList(),
                    hasEarlierMessages = false,
                    totalMessagesCount = 0,
                    compactedSummary = "",
                    compactedUpToSeq = -1,
                    composerText = "",
                    composerExternalVersion = it.composerExternalVersion + 1L,
                    pendingAttachments = emptyList(),
                    pendingDocuments = emptyList(),
                    readingDocumentName = null,
                    pendingUndoDeleteTitle = null,
                    lastTtftMs = null,
                    contextUsedTokens = 0,
                    showContextWarning = false,
                )
            }
        }
    }

    // ---- On-Device Self-Improving Memory & Rules Controls ----

    fun setMemoryEnabled(enabled: Boolean) {
        prefs.memoryEnabled = enabled
        if (!enabled) memoryReflectionJob?.cancel()
        _ui.update { it.copy(memoryEnabled = enabled) }
    }

    fun setMemoryAutoLearn(enabled: Boolean) {
        prefs.memoryAutoLearn = enabled
        if (!enabled) memoryReflectionJob?.cancel()
        _ui.update { it.copy(memoryAutoLearn = enabled) }
    }

    fun toggleIncognitoChat() {
        val next = !_ui.value.isIncognito
        cancelTypingPrewarm(resetFingerprint = true)
        memoryReflectionJob?.cancel()
        draftDebounceJob?.cancel()
        ttsController.stop()
        if (_ui.value.isGenerating) abortGeneration()
        incognitoDocIndex.clearAllDocumentChunks()
        pinnedEditImageRef = null
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { MediaCache.clearExportCache(appContext) }
            runCatching { MediaCache.clearIncognitoImageCache(appContext) }
            runCatching { HarmonyEngineService.clearOrphanedSuspendState(appContext.cacheDir) }
        }
        _ui.update {
            it.copy(
                isIncognito = next,
                activeConversationId = "",
                activeConversationTitle = if (next) "Temporary Chat" else "New Chat",
                activeMemorySnapshot = "",
                messages = emptyList(),
                hasEarlierMessages = false,
                totalMessagesCount = 0,
                compactedSummary = "",
                compactedUpToSeq = -1,
                composerText = "",
                composerExternalVersion = it.composerExternalVersion + 1L,
                pendingAttachments = emptyList(),
                pendingDocuments = emptyList(),
                readingDocumentName = null,
                lastTtftMs = null,
                lastPrewarmWarmedTokens = 0,
                contextUsedTokens = 0,
                showContextWarning = false,
                visionFreedNotice = false,
            )
        }
    }

    fun addManualMemory(category: MemoryCategory, content: String, pinned: Boolean = false) {
        val cleaned = content.trim()
        if (cleaned.length < 3) return
        viewModelScope.launch(Dispatchers.IO) {
            val res = runCatching {
                memoryRepo.addOrUpdateMemory(
                    category = category,
                    rawContent = cleaned,
                    confidence = 1.0,
                    pinned = pinned,
                    sourceChatId = _ui.value.activeConversationId.takeIf { !_ui.value.isIncognito }.orEmpty(),
                    recordUndo = true,
                )
            }.getOrNull() ?: return@launch
            val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
            _ui.update { cur ->
                cur.copy(
                    memories = refreshed,
                    memoryFeedback = if (res.kind != MemoryMutationKind.NOOP) {
                        MemoryFeedbackEvent(
                            nonce = memoryFeedbackSeq.incrementAndGet(),
                            kind = res.kind,
                            summary = res.summary,
                            canUndo = true,
                        )
                    } else {
                        cur.memoryFeedback
                    },
                )
            }
        }
    }

    fun editManualMemory(id: String, category: MemoryCategory, content: String, pinned: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { memoryRepo.editMemory(id, content, category, pinned) }
            val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
            _ui.update { it.copy(memories = refreshed) }
        }
    }

    fun toggleMemoryPinned(id: String) {
        val current = _ui.value.memories.firstOrNull { it.id == id } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { memoryRepo.setPinned(id, !current.pinned) }
            val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
            _ui.update { it.copy(memories = refreshed) }
        }
    }

    fun deleteManualMemory(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val res = runCatching { memoryRepo.softDeleteMemory(id, reason = "user_delete", recordUndo = true) }.getOrNull()
            val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
            _ui.update { cur ->
                cur.copy(
                    memories = refreshed,
                    memoryFeedback = if (res != null && res.kind == MemoryMutationKind.DELETED) {
                        MemoryFeedbackEvent(
                            nonce = memoryFeedbackSeq.incrementAndGet(),
                            kind = MemoryMutationKind.DELETED,
                            summary = res.summary,
                            canUndo = true,
                        )
                    } else {
                        cur.memoryFeedback
                    },
                )
            }
        }
    }

    fun undoLastMemoryMutation() {
        viewModelScope.launch(Dispatchers.IO) {
            val undone = runCatching { memoryRepo.undoLastMemoryMutation() }.getOrDefault(false)
            if (undone) {
                val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
                _ui.update { it.copy(memories = refreshed, memoryFeedback = null) }
            }
        }
    }

    fun dismissMemoryFeedback() {
        _ui.update { it.copy(memoryFeedback = null) }
    }

    fun exportMemoriesJson(): String = runCatching {
        memoryRepo.exportActiveMemoriesJson()
    }.getOrDefault("{\"schema_version\":1,\"count\":0,\"memories\":[]}")

    fun clearAllMemoriesOnly() {
        memoryReflectionJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { memoryRepo.clearAll() }
            _ui.update { it.copy(memories = emptyList(), memoryFeedback = null) }
        }
    }

    /**
     * Forks the active conversation cleanly up to `messageId` into a brand-new branched thread
     * (`"Branch: ..."`), preserving the original conversation untouched.
     */
    fun forkConversationFrom(messageId: String) {
        val state = _ui.value
        if (state.isGenerating) return
        val idx = state.messages.indexOfFirst { it.id == messageId }
        if (idx < 0) return
        val targetSeq = state.messages[idx].seq
        val keepCompaction = state.compactedSummary.isNotBlank() && state.compactedUpToSeq in 0..targetSeq

        // Incognito / Temporary Chat invariant: fork strictly in RAM (0 SQLite writes, 0 prefs writes!)
        if (state.isIncognito) {
            val ramPrefix = state.messages.subList(0, idx + 1).mapIndexed { i, m -> m.copy(seq = i) }
            val compSummary = if (keepCompaction) state.compactedSummary else ""
            val compUpTo = if (keepCompaction) state.compactedUpToSeq else -1
            val used = computeContextTokens(ramPrefix, compSummary, compUpTo)
            _ui.update { cur ->
                cur.copy(
                    activeConversationId = "",
                    activeConversationTitle = "Temporary Chat",
                    messages = ramPrefix,
                    hasEarlierMessages = false,
                    totalMessagesCount = ramPrefix.size,
                    compactedSummary = compSummary,
                    compactedUpToSeq = compUpTo,
                    composerText = "",
                    composerExternalVersion = cur.composerExternalVersion + 1L,
                    contextUsedTokens = used,
                    showContextWarning = used >= (cur.contextMaxTokens * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                )
            }
            return
        }

        val sourceConvId = state.activeConversationId
        val branchTitle = "Branch: ${state.activeConversationTitle.removePrefix("Branch: ").take(40)}"
        val newConvId = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()

        viewModelScope.launch(Dispatchers.IO) {
            val allSource = if (sourceConvId.isNotBlank()) {
                runCatching { historyStore.loadMessages(sourceConvId) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val prefixStored = if (allSource.isNotEmpty()) {
                allSource.filter { it.seq <= targetSeq }
            } else {
                state.messages.subList(0, idx + 1).map { m -> m.toStoredMessage(sourceConvId.ifBlank { newConvId }, m.seq) }
            }
            val clonedStored = prefixStored.mapIndexed { i, m ->
                m.copy(
                    id = UUID.randomUUID().toString(),
                    convId = newConvId,
                    seq = i,
                )
            }
            val newSummary = ConversationSummary(
                id = newConvId,
                title = branchTitle,
                createdAtMs = now,
                updatedAtMs = now,
                modelProfile = state.telemetry.modelProfile,
                compactedSummary = if (keepCompaction) state.compactedSummary else "",
                compactedUpToSeq = if (keepCompaction) state.compactedUpToSeq else -1,
                memorySnapshot = state.activeMemorySnapshot,
            )
            runCatching {
                historyStore.restoreConversationSnapshot(newSummary, clonedStored)
            }
            val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(state.conversations)
            val recent = clonedStored.takeLast(ChatHistoryStore.DEFAULT_PAGE_SIZE).map { it.toChatMessage() }
            prefs.activeConversationId = newConvId
            val compSummary = newSummary.compactedSummary
            val compUpTo = newSummary.compactedUpToSeq
            val used = computeContextTokens(recent, compSummary, compUpTo)
            _ui.update { cur ->
                cur.copy(
                    conversations = list,
                    activeConversationId = newConvId,
                    activeConversationTitle = branchTitle,
                    messages = recent,
                    hasEarlierMessages = recent.size < clonedStored.size,
                    totalMessagesCount = clonedStored.size,
                    compactedSummary = compSummary,
                    compactedUpToSeq = compUpTo,
                    composerText = "",
                    composerExternalVersion = cur.composerExternalVersion + 1L,
                    contextUsedTokens = used,
                    showContextWarning = used >= (cur.contextMaxTokens * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                )
            }
        }
    }

    fun setLiveVoiceActive(active: Boolean) {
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
            ttsController.stop()
        }
    }

    fun sendVoiceMessage(spokenText: String) {
        val trimmed = spokenText.trim()
        if (trimmed.isEmpty()) return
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

    fun sendVoicePhotoMessage(file: File) {
        val maxDim = maxOf(_ui.value.visionPreset.maxDim, 1024)
        _ui.update {
            it.copy(
                liveVoiceCaptionUser = "📷 Analyzing photo…",
                liveVoiceCaptionAssistant = "",
            )
        }
        viewModelScope.launch {
            val res = MediaEncoder.encodeCameraFile(appContext, file, maxDim = maxDim)
            res.onSuccess { att ->
                cacheAttachmentAsync(att)
                sendMessageInternal(
                    rawPrompt = DEFAULT_PHOTO_PROMPT,
                    clearComposer = false,
                    voiceMode = true,
                    explicitAttachments = listOf(att),
                )
            }.onFailure { err ->
                _ui.update {
                    it.copy(liveVoiceCaptionAssistant = "Couldn't read that photo: ${err.message}")
                }
            }
        }
    }

    fun clearSessionCache() {
        viewModelScope.launch(Dispatchers.IO) {
            val cur = _ui.value
            if (cur.telemetry.running && cur.telemetry.attachedExternal) {
                val msg = "Stop the external daemon first before clearing session cache."
                _ui.update { it.copy(verifyBanner = msg, engineStatusBanner = msg) }
                return@launch
            }
            if (cur.telemetry.running) {
                withContext(Dispatchers.Main) { stopEngine() }
                delay(600L)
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

    fun clearPrefixCache() {
        viewModelScope.launch(Dispatchers.IO) {
            val cur = _ui.value
            if (cur.telemetry.running && cur.telemetry.attachedExternal) {
                val msg = "Stop the external daemon first before clearing prefix_cache."
                _ui.update { it.copy(verifyBanner = msg, engineStatusBanner = msg) }
                return@launch
            }
            if (cur.telemetry.running) {
                withContext(Dispatchers.Main) { stopEngine() }
                delay(600L)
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

    fun handleIncomingShareText(text: String) {
        if (text.isBlank()) return
        _ui.update { cur ->
            val merged = if (cur.composerText.isBlank()) text else "${cur.composerText}\n$text"
            cur.withExternalComposerText(merged)
        }
        autoStartColdEngineIfReady()
    }

    fun handleIncomingProcessText(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        _ui.update { cur ->
            cur.withExternalComposerText("Explain or answer concisely:\n\n$clean")
        }
        autoStartColdEngineIfReady()
    }

    fun handleShortcutAction(action: String) {
        when (action) {
            SHORTCUT_NEW_CHAT -> newChat()
            SHORTCUT_PHOTO_QA -> {
                newChat()
                _ui.update { it.copy(pendingPhotoQaShortcut = true) }
            }
            SHORTCUT_TOGGLE_API -> {
                if (_ui.value.telemetry.running) stopEngine() else startEngine()
            }
        }
    }

    fun consumePendingPhotoQaShortcut() {
        _ui.update { it.copy(pendingPhotoQaShortcut = false) }
    }

    private fun autoStartColdEngineIfReady() {
        val s = _ui.value
        if (s.endpointMode != EndpointMode.LOCAL_NPU || s.telemetry.running) return
        val hasActiveCustom = s.activeCustomProfileId.isNotBlank() &&
            s.customProfiles.any { it.id == s.activeCustomProfileId && File(it.trunkPath).isFile }
        val hasTrunk = hasActiveCustom || s.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
        if (hasTrunk) {
            startEngine()
        }
    }

    private fun cacheAttachmentAsync(att: MediaAttachment) {
        if (_ui.value.isIncognito) return
        viewModelScope.launch(Dispatchers.IO) {
            for (uri in att.dataUris) {
                MediaCache.saveDataUriToDisk(appContext, uri)
            }
        }
    }

    fun attachImageUri(uri: Uri) {
        val maxDim = maxOf(_ui.value.visionPreset.maxDim, 1024)
        viewModelScope.launch {
            val res = MediaEncoder.encodeImageUri(appContext, uri, maxDim = maxDim)
            res.onSuccess { att ->
                cacheAttachmentAsync(att)
                _ui.update {
                    it.copy(
                        pendingAttachments = it.pendingAttachments + att,
                        visionFreedNotice = false,
                    )
                }
                autoStartColdEngineIfReady()
            }.onFailure { err ->
                _ui.update { it.copy(engineStatusBanner = "Image error: ${err.message}") }
            }
        }
    }

    fun attachCameraFile(file: File) {
        val maxDim = maxOf(_ui.value.visionPreset.maxDim, 1024)
        viewModelScope.launch {
            val res = MediaEncoder.encodeCameraFile(appContext, file, maxDim = maxDim)
            res.onSuccess { att ->
                cacheAttachmentAsync(att)
                _ui.update {
                    it.copy(
                        pendingAttachments = it.pendingAttachments + att,
                        visionFreedNotice = false,
                    )
                }
                autoStartColdEngineIfReady()
            }.onFailure { err ->
                _ui.update { it.copy(engineStatusBanner = "Camera error: ${err.message}") }
            }
        }
    }

    fun attachCameraBitmap(bitmap: Bitmap) {
        val maxDim = maxOf(_ui.value.visionPreset.maxDim, 1024)
        viewModelScope.launch {
            val res = MediaEncoder.encodeBitmap(bitmap, label = "Photo", maxDim = maxDim)
            res.onSuccess { att ->
                cacheAttachmentAsync(att)
                _ui.update {
                    it.copy(
                        pendingAttachments = it.pendingAttachments + att,
                        visionFreedNotice = false,
                    )
                }
                autoStartColdEngineIfReady()
            }.onFailure { err ->
                _ui.update { it.copy(engineStatusBanner = "Camera error: ${err.message}") }
            }
        }
    }

    fun attachVideoUri(uri: Uri) {
        val maxDim = _ui.value.visionPreset.maxDim
        viewModelScope.launch {
            _ui.update { it.copy(engineStatusBanner = "Extracting 4 video frames…") }
            val res = MediaEncoder.encodeVideo4Frames(appContext, uri, maxDim = maxDim)
            res.onSuccess { att ->
                cacheAttachmentAsync(att)
                _ui.update {
                    it.copy(
                        pendingAttachments = it.pendingAttachments + att,
                        engineStatusBanner = "",
                        visionFreedNotice = false,
                    )
                }
                autoStartColdEngineIfReady()
            }.onFailure { err ->
                _ui.update { it.copy(engineStatusBanner = "Video error: ${err.message}") }
            }
        }
    }

    fun removeAttachment(index: Int) {
        _ui.update { cur ->
            val list = cur.pendingAttachments.toMutableList()
            if (index in list.indices) list.removeAt(index)
            cur.copy(pendingAttachments = list)
        }
    }

    /**
     * Reads any user-picked or shared file (PDF, Markdown, HTML, DOCX/XLSX/PPTX/ODT/EPUB,
     * CSV, JSON, code, plain text) strictly on `Dispatchers.IO` with zero storage permissions.
     * Scanned PDF pages automatically route into `pendingAttachments` for Qwen4's 27L ViT!
     */
    fun attachDocumentUri(uri: Uri, mimeHint: String = "") {
        val tentativeName = uri.lastPathSegment?.substringAfterLast('/')?.take(48) ?: "file"
        viewModelScope.launch {
            _ui.update { it.copy(readingDocumentName = tentativeName) }
            val res = DocumentReader.readFromUri(appContext, uri, mimeHint = mimeHint)
            res.onSuccess { doc ->
                for (img in doc.scannedPageImages) {
                    cacheAttachmentAsync(img)
                }
                _ui.update { cur ->
                    val nextDocs = (cur.pendingDocuments + doc).takeLast(4)
                    val nextMedia = if (doc.scannedPageImages.isNotEmpty()) {
                        cur.pendingAttachments + doc.scannedPageImages
                    } else {
                        cur.pendingAttachments
                    }
                    cur.copy(
                        pendingDocuments = nextDocs,
                        pendingAttachments = nextMedia,
                        readingDocumentName = null,
                        engineStatusBanner = doc.warningNote.ifBlank { cur.engineStatusBanner },
                        visionFreedNotice = false,
                    )
                }
                autoStartColdEngineIfReady()
            }.onFailure { err ->
                _ui.update {
                    it.copy(
                        readingDocumentName = null,
                        engineStatusBanner = "Could not read file: ${err.message ?: "unsupported format"}",
                    )
                }
            }
        }
    }

    fun removePendingDocument(index: Int) {
        _ui.update { cur ->
            val list = cur.pendingDocuments.toMutableList()
            if (index in list.indices) list.removeAt(index)
            cur.copy(pendingDocuments = list)
        }
    }

    fun newChat() {
        cancelTypingPrewarm(resetFingerprint = true)
        memoryReflectionJob?.cancel()
        draftDebounceJob?.cancel()
        ttsController.stop()
        if (_ui.value.isGenerating) abortGeneration()
        if (_ui.value.isIncognito) {
            incognitoDocIndex.clearAllDocumentChunks()
        }
        val prevId = _ui.value.activeConversationId
        val prevDraft = _ui.value.composerText
        val wasIncognito = _ui.value.isIncognito
        if (!wasIncognito && prevId.isNotBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { historyStore.saveDraft(prevId, prevDraft) }
            }
        }
        prefs.activeConversationId = ""
        _ui.update {
            it.copy(
                isIncognito = false,
                activeConversationId = "",
                activeConversationTitle = "New Chat",
                activeMemorySnapshot = "",
                messages = emptyList(),
                hasEarlierMessages = false,
                totalMessagesCount = 0,
                compactedSummary = "",
                compactedUpToSeq = -1,
                composerText = "",
                composerExternalVersion = it.composerExternalVersion + 1L,
                pendingAttachments = emptyList(),
                pendingDocuments = emptyList(),
                readingDocumentName = null,
                lastTtftMs = null,
                lastPrewarmWarmedTokens = 0,
                contextUsedTokens = 0,
                showContextWarning = false,
                visionFreedNotice = false,
            )
        }
    }

    fun clearChat() = newChat()

    fun selectConversation(convId: String) {
        cancelTypingPrewarm(resetFingerprint = true)
        memoryReflectionJob?.cancel()
        draftDebounceJob?.cancel()
        ttsController.stop()
        if (_ui.value.isGenerating) abortGeneration()
        val prevId = _ui.value.activeConversationId
        val prevDraft = _ui.value.composerText
        val wasIncognito = _ui.value.isIncognito
        viewModelScope.launch(Dispatchers.IO) {
            if (!wasIncognito && prevId.isNotBlank() && prevId != convId) {
                runCatching { historyStore.saveDraft(prevId, prevDraft) }
            }
            val conv = runCatching { historyStore.getConversation(convId) }.getOrNull()
                ?: _ui.value.conversations.firstOrNull { it.id == convId }
            val totalCount = runCatching { historyStore.countMessages(convId) }.getOrDefault(0)
            val stored = runCatching {
                historyStore.loadRecentMessages(convId, ChatHistoryStore.DEFAULT_PAGE_SIZE)
            }.getOrDefault(emptyList())
            val loaded = stored.map { it.toChatMessage() }
            prefs.activeConversationId = convId
            val compSummary = conv?.compactedSummary.orEmpty()
            val compUpTo = conv?.compactedUpToSeq ?: -1
            val used = computeContextTokens(loaded, compSummary, compUpTo)
            val maxCtx = _ui.value.contextMaxTokens
            _ui.update {
                it.copy(
                    isIncognito = false,
                    activeConversationId = convId,
                    activeConversationTitle = conv?.title ?: "Chat",
                    activeMemorySnapshot = conv?.memorySnapshot.orEmpty(),
                    messages = loaded,
                    hasEarlierMessages = loaded.size < totalCount,
                    totalMessagesCount = totalCount,
                    compactedSummary = compSummary,
                    compactedUpToSeq = compUpTo,
                    composerText = conv?.draftText.orEmpty(),
                    composerExternalVersion = it.composerExternalVersion + 1L,
                    pendingDocuments = emptyList(),
                    readingDocumentName = null,
                    lastTtftMs = loaded.lastOrNull { m -> m.role == "assistant" }?.ttftMs,
                    contextUsedTokens = used,
                    showContextWarning = used >= (maxCtx * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                )
            }
        }
    }

    fun loadEarlierMessages() {
        val state = _ui.value
        val convId = state.activeConversationId
        if (convId.isBlank() || !state.hasEarlierMessages || state.messages.isEmpty()) return
        val earliestSeq = state.messages.first().seq
        viewModelScope.launch(Dispatchers.IO) {
            val older = runCatching {
                historyStore.loadMessagesBefore(convId, earliestSeq, ChatHistoryStore.DEFAULT_PAGE_SIZE)
            }.getOrDefault(emptyList())
            if (older.isEmpty()) {
                _ui.update { it.copy(hasEarlierMessages = false) }
                return@launch
            }
            val olderChat = older.map { it.toChatMessage() }
            _ui.update { cur ->
                if (cur.activeConversationId != convId) return@update cur
                val merged = olderChat + cur.messages
                cur.copy(
                    messages = merged,
                    hasEarlierMessages = merged.size < cur.totalMessagesCount,
                )
            }
        }
    }

    fun togglePinConversation(convId: String) {
        val currentPinned = _ui.value.conversations.firstOrNull { it.id == convId }?.pinned ?: false
        val nextPinned = !currentPinned
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { historyStore.setConversationPinned(convId, nextPinned) }
            val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(emptyList())
            _ui.update { it.copy(conversations = list) }
        }
    }

    fun renameConversation(convId: String, newTitle: String) {
        val cleaned = newTitle.trim()
        if (cleaned.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { historyStore.renameConversation(convId, cleaned) }
            val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(emptyList())
            _ui.update { cur ->
                cur.copy(
                    conversations = list,
                    activeConversationTitle = if (cur.activeConversationId == convId) cleaned else cur.activeConversationTitle,
                )
            }
        }
    }

    fun deleteConversation(convId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val existingConv = runCatching { historyStore.getConversation(convId) }.getOrNull()
            val existingMsgs = runCatching { historyStore.loadMessages(convId) }.getOrDefault(emptyList())
            if (existingConv != null) {
                lastDeletedSnapshot = existingConv to existingMsgs
            }
            runCatching { historyStore.deleteConversation(convId) }
            val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(emptyList())
            val deletingActive = _ui.value.activeConversationId == convId
            if (deletingActive) prefs.activeConversationId = ""
            _ui.update { cur ->
                cur.copy(
                    conversations = list,
                    pendingUndoDeleteTitle = existingConv?.title ?: "Chat",
                    activeConversationId = if (deletingActive) "" else cur.activeConversationId,
                    activeConversationTitle = if (deletingActive) "New Chat" else cur.activeConversationTitle,
                    messages = if (deletingActive) emptyList() else cur.messages,
                    hasEarlierMessages = if (deletingActive) false else cur.hasEarlierMessages,
                    totalMessagesCount = if (deletingActive) 0 else cur.totalMessagesCount,
                    compactedSummary = if (deletingActive) "" else cur.compactedSummary,
                    compactedUpToSeq = if (deletingActive) -1 else cur.compactedUpToSeq,
                    composerText = if (deletingActive) "" else cur.composerText,
                    composerExternalVersion = if (deletingActive) cur.composerExternalVersion + 1L else cur.composerExternalVersion,
                    pendingDocuments = if (deletingActive) emptyList() else cur.pendingDocuments,
                    contextUsedTokens = if (deletingActive) 0 else cur.contextUsedTokens,
                    showContextWarning = if (deletingActive) false else cur.showContextWarning,
                )
            }
        }
    }

    fun undoDeleteConversation() {
        val snap = lastDeletedSnapshot ?: return
        lastDeletedSnapshot = null
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { historyStore.restoreConversationSnapshot(snap.first, snap.second) }
            val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(emptyList())
            _ui.update { it.copy(conversations = list, pendingUndoDeleteTitle = null) }
        }
    }

    fun dismissUndoDelete() {
        lastDeletedSnapshot = null
        _ui.update { it.copy(pendingUndoDeleteTitle = null) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val refs = historyStore.listAllReferencedMediaRefs()
                MediaCache.pruneUnusedMedia(appContext, refs)
            }
        }
    }

    fun setHistorySearchQuery(query: String) {
        _ui.update { it.copy(historySearchQuery = query) }
        searchDebounceJob?.cancel()
        searchDebounceJob = viewModelScope.launch(Dispatchers.IO) {
            if (query.isNotBlank()) delay(150L)
            val list = runCatching { historyStore.listConversations(query) }.getOrDefault(emptyList())
            _ui.update { it.copy(conversations = list) }
        }
    }

    fun exportActiveConversationMarkdown(): String {
        val s = _ui.value
        val convId = s.activeConversationId.ifBlank { "draft" }
        val stored = s.messages.map { m -> m.toStoredMessage(convId, m.seq) }
        return ChatHistoryStore.exportConversationMarkdown(
            title = s.activeConversationTitle,
            modelProfile = s.telemetry.modelProfile,
            messages = stored,
        )
    }

    fun compactConversationInPlace() {
        val state = _ui.value
        if (state.isGenerating || state.isCompacting) return
        val convId = state.activeConversationId
        if (convId.isBlank() && state.messages.size <= ConversationCompactor.DEFAULT_KEEP_RECENT_COUNT + 1) return

        _ui.update { it.copy(isCompacting = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val allStored = if (convId.isNotBlank()) {
                    runCatching { historyStore.loadMessages(convId) }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                val compactable = if (allStored.isNotEmpty()) {
                    allStored.map {
                        ConversationCompactor.CompactableMessage(
                            seq = it.seq,
                            role = it.role,
                            content = it.content,
                            redacted = it.redacted,
                        )
                    }
                } else {
                    state.messages.map {
                        ConversationCompactor.CompactableMessage(
                            seq = it.seq,
                            role = it.role,
                            content = it.content,
                            redacted = it.redacted,
                        )
                    }
                }

                val split = ConversationCompactor.computeCompactionSplit(
                    messages = compactable,
                    keepRecentCount = ConversationCompactor.DEFAULT_KEEP_RECENT_COUNT,
                )
                if (split == null) {
                    _ui.update { it.copy(isCompacting = false) }
                    return@launch
                }

                val newlyCompacted = split.toCompact.filter { it.seq > state.compactedUpToSeq }
                val sourceForSummary = newlyCompacted.ifEmpty { split.toCompact }
                val existingSummary = if (newlyCompacted.isNotEmpty()) state.compactedSummary else ""

                var generatedSummary = ""
                val canQueryModel = state.endpointMode != EndpointMode.DEMO_REPLAY &&
                    (state.endpointMode == EndpointMode.CUSTOM_URL || state.telemetry.running)
                if (canQueryModel) {
                    val prompt = ConversationCompactor.buildCompactionPrompt(
                        olderMessages = sourceForSummary,
                        existingSummary = existingSummary,
                    )
                    val endpoint = EndpointConfig(
                        mode = state.endpointMode,
                        localPort = state.port,
                        customBaseUrl = state.customEndpointUrl,
                        apiKey = if (state.endpointMode == EndpointMode.CUSTOM_URL) state.customEndpointApiKey else state.apiKey,
                    )
                    val acc = StringBuilder()
                    runCatching {
                        api.streamChatCompletion(
                            endpoint = endpoint,
                            model = state.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" },
                            messages = listOf(WireChatMessage(role = "user", content = prompt)),
                            reasoningEffort = ThinkingMode.FAST.wireEffort,
                            thinkingBudget = 0,
                            maxTokens = 320,
                        ).collect { ev ->
                            if (ev is ChatStreamEvent.ContentDelta) acc.append(ev.text)
                        }
                    }
                    generatedSummary = acc.toString().trim()
                }

                val finalSummary = generatedSummary.ifBlank {
                    ConversationCompactor.buildExtractiveFallbackSummary(
                        olderMessages = sourceForSummary,
                        existingSummary = existingSummary,
                    )
                }

                val refreshedMemorySnap = if (!state.isIncognito && state.memoryEnabled) {
                    val activeMems = runCatching { memoryRepo.listActive() }.getOrDefault(state.memories)
                    MemoryPromptComposer.buildSessionCoreSnapshot(activeMems).text
                } else {
                    ""
                }
                if (!state.isIncognito && convId.isNotBlank()) {
                    runCatching {
                        historyStore.saveCompaction(convId, finalSummary, split.upToSeq)
                        historyStore.saveMemorySnapshot(convId, refreshedMemorySnap)
                    }
                }
                val refreshed = if (state.isIncognito) {
                    state.conversations
                } else {
                    runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(state.conversations)
                }
                _ui.update { cur ->
                    val used = computeContextTokens(cur.messages, finalSummary, split.upToSeq)
                    cur.copy(
                        isCompacting = false,
                        compactedSummary = finalSummary,
                        compactedUpToSeq = split.upToSeq,
                        activeMemorySnapshot = if (cur.isIncognito) "" else refreshedMemorySnap,
                        conversations = refreshed,
                        contextUsedTokens = used,
                        showContextWarning = used >= (cur.contextMaxTokens * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                    )
                }
            } catch (_: Throwable) {
                _ui.update { it.copy(isCompacting = false) }
            }
        }
    }

    fun summarizeAndContinue() {
        if (_ui.value.messages.size > ConversationCompactor.DEFAULT_KEEP_RECENT_COUNT + 1) {
            compactConversationInPlace()
            return
        }
        val currentMsgs = _ui.value.messages
        if (currentMsgs.isEmpty() || _ui.value.isGenerating) return
        val digest = buildString {
            appendLine("Continue our conversation cleanly using this compact recap:")
            currentMsgs.takeLast(8).forEach { m ->
                val who = if (m.role == "user") "User" else "Assistant"
                val snippet = m.content.replace('\n', ' ').trim().take(240)
                if (snippet.isNotBlank()) appendLine("- $who: $snippet")
            }
            append("\nPlease confirm you have this context in 2 bullet points and ask what to tackle next.")
        }
        newChat()
        _ui.update { it.withExternalComposerText(digest) }
        sendMessage()
    }

    fun toggleSpeakMessage(messageId: String, markdownText: String) {
        ttsController.speak(messageId, markdownText)
    }

    fun stopSpeaking() {
        ttsController.stop()
    }

    fun askQwenToFixArtifact(artifact: WebArtifact, errorMsg: String) {
        val fixPrompt = buildString {
            append("The live preview of \"${artifact.title}\" threw this JavaScript error:\n")
            append("`$errorMsg`\n\n")
            append("Please fix the issue and return the corrected complete HTML/CSS/JS code.")
        }
        sendMessageWithPrompt(fixPrompt)
    }

    private fun loadInitialChatHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            val list = runCatching { historyStore.listConversations() }.getOrDefault(emptyList())
            val activeMemories = runCatching { memoryRepo.listActive() }.getOrDefault(emptyList())
            val activeId = prefs.activeConversationId.takeIf { id -> list.any { it.id == id } }.orEmpty()
            val activeConv = list.firstOrNull { it.id == activeId }
            val totalCount = if (activeId.isNotBlank()) {
                runCatching { historyStore.countMessages(activeId) }.getOrDefault(0)
            } else {
                0
            }
            val msgs = if (activeId.isNotBlank()) {
                runCatching {
                    historyStore.loadRecentMessages(activeId, ChatHistoryStore.DEFAULT_PAGE_SIZE)
                        .map { it.toChatMessage() }
                }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            val compSummary = activeConv?.compactedSummary.orEmpty()
            val compUpTo = activeConv?.compactedUpToSeq ?: -1
            val used = computeContextTokens(msgs, compSummary, compUpTo)
            val maxCtx = prefs.maxContext
            _ui.update { cur ->
                val restoredDraft = activeConv?.draftText.orEmpty()
                val applyDraft = restoredDraft.isNotBlank() && restoredDraft != cur.composerText
                cur.copy(
                    conversations = list,
                    memories = activeMemories,
                    activeConversationId = activeId,
                    activeConversationTitle = activeConv?.title ?: "New Chat",
                    activeMemorySnapshot = activeConv?.memorySnapshot.orEmpty(),
                    messages = msgs,
                    hasEarlierMessages = msgs.size < totalCount,
                    totalMessagesCount = totalCount,
                    compactedSummary = compSummary,
                    compactedUpToSeq = compUpTo,
                    composerText = if (applyDraft) restoredDraft else cur.composerText,
                    composerExternalVersion = if (applyDraft) cur.composerExternalVersion + 1L else cur.composerExternalVersion,
                    contextUsedTokens = used,
                    contextMaxTokens = maxCtx,
                    showContextWarning = used >= (maxCtx * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                )
            }
        }
    }

    private fun persistIncrementalTurn(
        convId: String,
        title: String,
        touchedMessages: List<ChatMessage>,
        allLoadedMessages: List<ChatMessage>,
        clearDraft: Boolean = false,
        memorySnapshotToSave: String? = null,
    ) {
        if (_ui.value.isIncognito || convId.isBlank()) return
        val now = System.currentTimeMillis()
        val modelProfile = _ui.value.telemetry.modelProfile
        val existingCreated = _ui.value.conversations.firstOrNull { it.id == convId }?.createdAtMs ?: now
        val lastPromptTok = allLoadedMessages.lastOrNull { it.promptTokens > 0 }?.promptTokens ?: 0
        val lastCompTok = allLoadedMessages.lastOrNull { it.completionTokens > 0 }?.completionTokens ?: 0
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                // Persist any raw image dataUris into content-addressed disk storage -> store lightweight filenames in SQLite
                val storedBatch = touchedMessages.map { m ->
                    val resolvedRefs = if (m.mediaRefs.isNotEmpty() || m.attachments.isEmpty()) {
                        m.mediaRefs
                    } else {
                        m.attachments.flatMap { att -> att.dataUris }.mapNotNull { uri ->
                            MediaCache.saveDataUriToDisk(appContext, uri)
                        }
                    }
                    if (resolvedRefs.isNotEmpty() && m.mediaRefs.isEmpty()) {
                        _ui.update { cur ->
                            cur.copy(
                                messages = cur.messages.map { item ->
                                    if (item.id == m.id) item.copy(mediaRefs = resolvedRefs) else item
                                },
                            )
                        }
                    }
                    m.copy(mediaRefs = resolvedRefs).toStoredMessage(convId, m.seq)
                }
                historyStore.upsertConversationActivity(
                    id = convId,
                    title = title,
                    createdAtMs = existingCreated,
                    updatedAtMs = now,
                    modelProfile = modelProfile,
                    promptTokens = lastPromptTok,
                    completionTokens = lastCompTok,
                )
                if (memorySnapshotToSave != null) {
                    historyStore.saveMemorySnapshot(convId, memorySnapshotToSave)
                }
                if (clearDraft) {
                    historyStore.saveDraft(convId, "")
                }
                historyStore.upsertMessages(storedBatch)
                val refreshed = historyStore.listConversations(_ui.value.historySearchQuery)
                _ui.update { it.copy(conversations = refreshed) }
            }
        }
    }

    private fun persistActiveConversation(convId: String, title: String, messages: List<ChatMessage>) {
        if (_ui.value.isIncognito || convId.isBlank()) return
        val now = System.currentTimeMillis()
        val modelProfile = _ui.value.telemetry.modelProfile
        val existingCreated = _ui.value.conversations.firstOrNull { it.id == convId }?.createdAtMs ?: now
        val lastPromptTok = messages.lastOrNull { it.promptTokens > 0 }?.promptTokens ?: 0
        val lastCompTok = messages.lastOrNull { it.completionTokens > 0 }?.completionTokens ?: 0
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                historyStore.upsertConversationActivity(
                    id = convId,
                    title = title,
                    createdAtMs = existingCreated,
                    updatedAtMs = now,
                    modelProfile = modelProfile,
                    promptTokens = lastPromptTok,
                    completionTokens = lastCompTok,
                )
                historyStore.replaceConversationMessages(
                    convId = convId,
                    messages = messages.map { m -> m.toStoredMessage(convId, m.seq) },
                )
                val refreshed = historyStore.listConversations(_ui.value.historySearchQuery)
                _ui.update { it.copy(conversations = refreshed) }
            }
        }
    }

    fun sendMessage() {
        val state = _ui.value
        sendMessageInternal(
            rawPrompt = state.composerText,
            clearComposer = true,
        )
    }

    fun sendMessageWithPrompt(prompt: String) {
        sendMessageInternal(
            rawPrompt = prompt,
            clearComposer = true,
        )
    }

    private fun sendMessageInternal(
        rawPrompt: String,
        clearComposer: Boolean,
        voiceMode: Boolean = false,
        explicitAttachments: List<MediaAttachment>? = null,
    ) {
        cancelTypingPrewarm(resetFingerprint = true)
        memoryReflectionJob?.cancel()
        val state = _ui.value
        val atts = explicitAttachments ?: state.pendingAttachments
        val docs = if (explicitAttachments == null) state.pendingDocuments else emptyList()
        val prompt = resolveEffectivePrompt(rawPrompt, atts.isNotEmpty(), docs.isNotEmpty())
        if ((prompt.isEmpty() && atts.isEmpty() && docs.isEmpty()) || state.isGenerating) return

        val incognito = state.isIncognito
        val convId = state.activeConversationId.ifBlank { UUID.randomUUID().toString() }
        val docLabels = docs.map { "${it.displayName} (${it.badgeText})" }
        val combinedAttachmentLabels = atts.map { it.label } + docLabels
        val convTitle = if (state.messages.isEmpty() || state.activeConversationTitle == "New Chat" || state.activeConversationTitle == "Temporary Chat") {
            if (incognito) "Temporary Chat" else ChatHistoryStore.autoTitleFromPrompt(prompt, combinedAttachmentLabels)
        } else {
            state.activeConversationTitle
        }
        if (!incognito) {
            prefs.activeConversationId = convId
        }

        // Zone A — Frozen Session Core snapshot (computed ONCE at chat creation -> 100% Q4PC L0 hit!)
        var snapshotToPersist: String? = null
        val sessionMemorySnapshot = when {
            incognito || !state.memoryEnabled -> ""
            state.messages.isEmpty() && state.activeMemorySnapshot.isBlank() -> {
                val snap = MemoryPromptComposer.buildSessionCoreSnapshot(state.memories).text
                snapshotToPersist = snap
                snap
            }
            else -> state.activeMemorySnapshot
        }

        // Zone B — Session-Deduplicated Per-Turn FTS5 Recall (<= 200 tok, max 4 items; 0 for Incognito!)
        val zoneBRecall = if (!incognito && state.memoryEnabled && prompt.isNotBlank() && state.memories.isNotEmpty()) {
            val alreadyInjected = MemoryPromptComposer.collectAlreadyInjectedNormalizedBullets(
                memorySnapshot = sessionMemorySnapshot,
                priorRecalledContexts = state.messages.map { it.recalledContext },
            )
            val hits = runCatching {
                memoryRepo.retrieveRelevant(
                    query = prompt,
                    excludeNormalizedContents = alreadyInjected,
                    limit = MemoryPromptComposer.MAX_ZONE_B_ITEMS,
                )
            }.getOrDefault(emptyList())
            MemoryPromptComposer.buildTurnRecalledContext(hits)
        } else {
            MemoryPromptComposer.ZoneBRecall("", emptyList(), 0)
        }
        if (zoneBRecall.includedIds.isNotEmpty()) {
            val usedIds = zoneBRecall.includedIds
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { memoryRepo.markUsed(usedIds) }
            }
        }

        // Universal On-Device File Reader: silent wire-only context (0 leakage to UI/export/WebSearch!)
        val priorRecalled = state.messages.map { it.recalledContext }
        val alreadyInjectedChunkIds = DocumentPromptComposer.collectAlreadyInjectedChunkIds(priorRecalled).toMutableSet()
        val docContextParts = ArrayList<String>()
        var attachedLargeDocThisTurn = false

        for (doc in docs) {
            if (doc.extractedText.isBlank()) continue
            if (!doc.isLargeDocument) {
                docContextParts += DocumentPromptComposer.buildSmallDocumentBlock(doc)
            } else {
                attachedLargeDocThisTurn = true
                val chunks = DocumentChunker.chunkDocument(convId = convId, doc = doc)
                if (chunks.isNotEmpty()) {
                    val queryBackend = if (incognito) {
                        incognitoDocIndex.insertDocumentChunks(chunks)
                        incognitoDocIndex
                    } else {
                        // Score Turn 0 instantly in RAM (0 main-thread DB write) and persist FTS5 on Dispatchers.IO
                        viewModelScope.launch(Dispatchers.IO) {
                            runCatching { historyStore.insertDocumentChunks(chunks) }
                        }
                        InMemoryDocumentChunkIndex().apply { insertDocumentChunks(chunks) }
                    }
                    val block = DocumentPromptComposer.selectAndBuildLargeDocumentBlock(
                        doc = doc,
                        allChunks = chunks,
                        backend = queryBackend,
                        convId = convId,
                        userPrompt = prompt,
                        alreadyInjectedIds = alreadyInjectedChunkIds,
                        isInitialAttach = true,
                    )
                    if (block.isNotBlank()) {
                        docContextParts += block
                        alreadyInjectedChunkIds += DocumentPromptComposer.collectAlreadyInjectedChunkIds(listOf(block))
                    }
                }
            }
        }
        if (!attachedLargeDocThisTurn && prompt.isNotBlank()) {
            val followUpBackend = if (incognito) incognitoDocIndex else historyStore
            val followUpBlock = runCatching {
                DocumentPromptComposer.retrieveFollowUpChunksBlock(
                    backend = followUpBackend,
                    convId = convId,
                    userPrompt = prompt,
                    alreadyInjectedIds = alreadyInjectedChunkIds,
                )
            }.getOrDefault("")
            if (followUpBlock.isNotBlank()) {
                docContextParts += followUpBlock
            }
        }

        val combinedRecalledContext = listOfNotNull(
            zoneBRecall.blockText.takeIf { it.isNotBlank() },
            docContextParts.joinToString("\n\n").takeIf { it.isNotBlank() },
        ).joinToString("\n\n")

        val nextSeq = (state.messages.lastOrNull()?.seq ?: -1) + 1
        val userMsg = ChatMessage(
            seq = nextSeq,
            role = "user",
            content = prompt,
            attachments = atts,
            attachmentLabels = combinedAttachmentLabels,
            recalledContext = combinedRecalledContext,
        )

        // Google Play AI-Generated Content policy: deterministic on-device pre-inference guard for severe harms
        val safety = ContentSafetyFilter.evaluate(prompt)
        if (!safety.allowed) {
            val safeRefusal = ChatMessage(
                seq = nextSeq + 1,
                role = "assistant",
                content = safety.refusalMessage,
                hasAnswerStarted = true,
            )
            val updatedHistory = state.messages + userMsg + safeRefusal
            _ui.update {
                it.copy(
                    activeConversationId = convId,
                    activeConversationTitle = convTitle,
                    activeMemorySnapshot = sessionMemorySnapshot,
                    messages = updatedHistory,
                    totalMessagesCount = maxOf(it.totalMessagesCount + 2, updatedHistory.size),
                    composerText = if (clearComposer) "" else it.composerText,
                    composerExternalVersion = if (clearComposer) it.composerExternalVersion + 1L else it.composerExternalVersion,
                    pendingAttachments = if (explicitAttachments == null) emptyList() else it.pendingAttachments,
                    pendingDocuments = if (explicitAttachments == null) emptyList() else it.pendingDocuments,
                    singleLinkUrlToRead = null,
                    isGenerating = false,
                    liveVoiceCaptionAssistant = if (voiceMode) safety.refusalMessage else it.liveVoiceCaptionAssistant,
                )
            }
            persistIncrementalTurn(
                convId = convId,
                title = convTitle,
                touchedMessages = listOf(userMsg, safeRefusal),
                allLoadedMessages = updatedHistory,
                clearDraft = clearComposer,
                memorySnapshotToSave = snapshotToPersist,
            )
            if (voiceMode && _ui.value.isLiveVoiceActive) {
                ttsController.beginStreamingTurn(safeRefusal.id)
                ttsController.enqueueSentence(safety.refusalMessage, safeRefusal.id)
                ttsController.markStreamingTurnComplete()
            }
            return
        }

        // Tier 1 Instant Bilingual EN + Arabic Extractor (< 1 ms, 0 LLM stall, skips Incognito & paused)
        if (!incognito && state.memoryEnabled && prompt.isNotBlank()) {
            val hadPriorAssistant = state.messages.any { it.role == "assistant" }
            val tier1Actions = MemoryExtractor.extractTier1(prompt, previousAssistantExisted = hadPriorAssistant)
            if (tier1Actions.isNotEmpty()) {
                viewModelScope.launch(Dispatchers.IO) {
                    var lastMut: com.harmony.qwen4.data.MemoryMutationResult? = null
                    for (action in tier1Actions) {
                        lastMut = when (action) {
                            is MemoryExtractor.Tier1Action.Save -> runCatching {
                                memoryRepo.addOrUpdateMemory(
                                    category = action.category,
                                    rawContent = action.content,
                                    confidence = action.confidence,
                                    pinned = action.pinCandidate,
                                    sourceChatId = convId,
                                    recordUndo = true,
                                )
                            }.getOrNull()
                            is MemoryExtractor.Tier1Action.Forget -> runCatching {
                                memoryRepo.forgetMatching(action.query)
                            }.getOrNull()
                        }
                    }
                    if (lastMut != null && lastMut.kind != MemoryMutationKind.NOOP) {
                        val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
                        _ui.update { cur ->
                            cur.copy(
                                memories = refreshed,
                                memoryFeedback = MemoryFeedbackEvent(
                                    nonce = memoryFeedbackSeq.incrementAndGet(),
                                    kind = lastMut.kind,
                                    summary = lastMut.summary,
                                    canUndo = true,
                                ),
                            )
                        }
                    }
                }
            }
        }

        // Unified conversational image & research-artifact detection (silo removed — works across agent modes!)
        val latestGenRef = pinnedEditImageRef
            ?: state.messages.lastOrNull { it.generatedImageRefs.isNotEmpty() && !it.redacted }?.generatedImageRefs?.lastOrNull()
        val imgIntent = if (!voiceMode) {
            ImageOrchestrator.detectUserImageIntent(
                prompt = prompt,
                hasAttachedPhoto = atts.isNotEmpty() || !pinnedEditImageRef.isNullOrBlank(),
                latestGeneratedImageRef = latestGenRef,
            )
        } else {
            null
        }
        if (imgIntent != null) {
            val isArUi = resolveIsArabic(state.appLanguage)
            val imgSafety = ContentSafetyFilter.evaluateImageRequest(
                rawUserPrompt = prompt,
                isPhotoEdit = imgIntent.isEdit,
                isArabicUi = isArUi,
            )
            if (!imgSafety.allowed) {
                val safeRefusal = ChatMessage(
                    seq = nextSeq + 1,
                    role = "assistant",
                    content = imgSafety.refusalMessage,
                    hasAnswerStarted = true,
                )
                val updatedHistory = state.messages + userMsg + safeRefusal
                _ui.update {
                    it.copy(
                        activeConversationId = convId,
                        activeConversationTitle = convTitle,
                        activeMemorySnapshot = sessionMemorySnapshot,
                        messages = updatedHistory,
                        totalMessagesCount = maxOf(it.totalMessagesCount + 2, updatedHistory.size),
                        composerText = if (clearComposer) "" else it.composerText,
                        composerExternalVersion = if (clearComposer) it.composerExternalVersion + 1L else it.composerExternalVersion,
                        pendingAttachments = if (explicitAttachments == null) emptyList() else it.pendingAttachments,
                        pendingDocuments = if (explicitAttachments == null) emptyList() else it.pendingDocuments,
                        singleLinkUrlToRead = null,
                        isGenerating = false,
                    )
                }
                persistIncrementalTurn(convId, convTitle, listOf(userMsg, safeRefusal), updatedHistory, clearDraft = clearComposer, memorySnapshotToSave = snapshotToPersist)
                return
            }

            val refMediaRef = imgIntent.referenceMediaRef ?: pinnedEditImageRef
            pinnedEditImageRef = null
            startConversationalImageGeneration(
                convId = convId,
                convTitle = convTitle,
                sessionMemorySnapshot = sessionMemorySnapshot,
                snapshotToPersist = snapshotToPersist,
                priorMessages = state.messages,
                userMsg = userMsg,
                rawPrompt = prompt,
                aspectRatio = imgIntent.aspectRatio,
                referenceMediaRef = refMediaRef,
                isPhotoEdit = imgIntent.isEdit,
                isIncognito = incognito,
                clearComposer = clearComposer,
                clearPendingAttachments = explicitAttachments == null,
            )
            return
        }

        val assistantMsg = ChatMessage(seq = nextSeq + 1, role = "assistant")
        val updatedHistory = state.messages + userMsg + assistantMsg

        val selectedAgentMode = if (voiceMode) AgentMode.OFF else state.agentMode
        val selectedSingleUrl = if (voiceMode || selectedAgentMode != AgentMode.OFF) null else state.singleLinkUrlToRead

        _ui.update {
            it.copy(
                activeConversationId = convId,
                activeConversationTitle = convTitle,
                activeMemorySnapshot = sessionMemorySnapshot,
                messages = updatedHistory,
                totalMessagesCount = maxOf(it.totalMessagesCount + 2, updatedHistory.size),
                composerText = if (clearComposer) "" else it.composerText,
                composerExternalVersion = if (clearComposer) it.composerExternalVersion + 1L else it.composerExternalVersion,
                pendingAttachments = if (explicitAttachments == null) emptyList() else it.pendingAttachments,
                pendingDocuments = if (explicitAttachments == null) emptyList() else it.pendingDocuments,
                singleLinkUrlToRead = null,
                isGenerating = true,
                engineStatusBanner = "",
                visionFreedNotice = false,
            )
        }
        persistIncrementalTurn(
            convId = convId,
            title = convTitle,
            touchedMessages = listOf(userMsg, assistantMsg),
            allLoadedMessages = updatedHistory,
            clearDraft = clearComposer,
            memorySnapshotToSave = snapshotToPersist,
        )
        launchAssistantGeneration(
            convId = convId,
            convTitle = convTitle,
            promptHistory = state.messages + userMsg,
            assistantMsgId = assistantMsg.id,
            hadMedia = atts.isNotEmpty(),
            voiceMode = voiceMode,
            agentMode = selectedAgentMode,
            singleLinkUrl = selectedSingleUrl,
        )
    }

    fun regenerateFrom(assistantMessageId: String) {
        val state = _ui.value
        if (state.isGenerating) return
        val idx = state.messages.indexOfFirst { it.id == assistantMessageId }
        if (idx <= 0) return
        val prefix = state.messages.subList(0, idx)
        val targetSeq = state.messages[idx].seq
        val freshAssistant = ChatMessage(seq = targetSeq, role = "assistant")
        val convId = state.activeConversationId.ifBlank { UUID.randomUUID().toString() }
        val convTitle = state.activeConversationTitle
        val updatedHistory = prefix + freshAssistant
        val clearCompaction = state.compactedUpToSeq >= targetSeq
        _ui.update {
            it.copy(
                activeConversationId = convId,
                messages = updatedHistory,
                compactedSummary = if (clearCompaction) "" else it.compactedSummary,
                compactedUpToSeq = if (clearCompaction) -1 else it.compactedUpToSeq,
                isGenerating = true,
                engineStatusBanner = "",
            )
        }
        if (!state.isIncognito) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    historyStore.deleteMessagesFromSeq(convId, targetSeq)
                    if (clearCompaction) historyStore.saveCompaction(convId, "", -1)
                }
                persistIncrementalTurn(convId, convTitle, listOf(freshAssistant), updatedHistory)
            }
        }
        val hadMedia = prefix.lastOrNull()?.let { it.attachments.isNotEmpty() || it.mediaRefs.isNotEmpty() } == true
        launchAssistantGeneration(convId, convTitle, prefix, freshAssistant.id, hadMedia)
    }

    fun editAndResend(userMessageId: String, newText: String) {
        val trimmed = newText.trim()
        val state = _ui.value
        if (trimmed.isEmpty() || state.isGenerating) return
        val idx = state.messages.indexOfFirst { it.id == userMessageId && it.role == "user" }
        if (idx < 0) return
        val oldMsg = state.messages[idx]
        val editedUser = oldMsg.copy(content = trimmed)
        val prefix = state.messages.subList(0, idx) + editedUser
        val freshAssistant = ChatMessage(seq = editedUser.seq + 1, role = "assistant")
        val convId = state.activeConversationId.ifBlank { UUID.randomUUID().toString() }
        val convTitle = if (idx == 0 && !state.hasEarlierMessages) {
            ChatHistoryStore.autoTitleFromPrompt(trimmed, editedUser.attachmentLabels)
        } else {
            state.activeConversationTitle
        }
        val updatedHistory = prefix + freshAssistant
        val clearCompaction = state.compactedUpToSeq >= editedUser.seq
        _ui.update {
            it.copy(
                activeConversationId = convId,
                activeConversationTitle = convTitle,
                messages = updatedHistory,
                compactedSummary = if (clearCompaction) "" else it.compactedSummary,
                compactedUpToSeq = if (clearCompaction) -1 else it.compactedUpToSeq,
                isGenerating = true,
                engineStatusBanner = "",
            )
        }
        if (!state.isIncognito) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    historyStore.deleteMessagesFromSeq(convId, editedUser.seq)
                    if (clearCompaction) historyStore.saveCompaction(convId, "", -1)
                }
                persistIncrementalTurn(convId, convTitle, listOf(editedUser, freshAssistant), updatedHistory)
            }
        }
        launchAssistantGeneration(
            convId = convId,
            convTitle = convTitle,
            promptHistory = prefix,
            assistantMsgId = freshAssistant.id,
            hadMedia = editedUser.attachments.isNotEmpty() || editedUser.mediaRefs.isNotEmpty(),
        )
    }

    private fun launchAssistantGeneration(
        convId: String,
        convTitle: String,
        promptHistory: List<ChatMessage>,
        assistantMsgId: String,
        hadMedia: Boolean,
        voiceMode: Boolean = false,
        agentMode: AgentMode = AgentMode.OFF,
        singleLinkUrl: String? = null,
    ) {
        cancelTypingPrewarm(resetFingerprint = true)
        val turnId = activeTurnId.incrementAndGet()
        val state = _ui.value
        val activeMemSnap = if (state.isIncognito || !state.memoryEnabled) "" else state.activeMemorySnapshot
        val composedDirective = Personalization.composeSystemDirective(
            style = state.responseStyle,
            customInstructions = state.customInstructions,
            memorySnapshot = activeMemSnap,
            rsiDirective = state.rsiPreset.systemDirective,
            voiceMode = voiceMode,
        )
        val compactable = promptHistory.map {
            ConversationCompactor.CompactableMessage(
                seq = it.seq,
                role = it.role,
                content = it.content,
                redacted = it.redacted,
                attachments = it.attachments,
                recalledContext = if (state.isIncognito) {
                    DocumentPromptComposer.stripMemoryContextForIncognito(it.recalledContext)
                } else {
                    it.recalledContext
                },
            )
        }
        val wireMsgs = ConversationCompactor.buildCompactedWireMessages(
            allMessages = compactable,
            compactedSummary = state.compactedSummary,
            compactedUpToSeq = state.compactedUpToSeq,
            rsiDirective = composedDirective,
        )

        val endpoint = EndpointConfig(
            mode = state.endpointMode,
            localPort = state.port,
            customBaseUrl = state.customEndpointUrl,
            apiKey = if (state.endpointMode == EndpointMode.CUSTOM_URL) state.customEndpointApiKey else state.apiKey,
        )

        val startedMs = SystemClock.elapsedRealtime()
        var firstTokMs: Long? = null
        val thinkTracker = StreamingThinkTracker()
        val speechQueue = if (voiceMode) SentenceSpeechQueue() else null
        if (voiceMode) {
            ttsController.beginStreamingTurn(assistantMsgId)
        }
        val reasoningBuf = StringBuilder()
        val contentBuf = StringBuilder()
        val toolCallsAcc = mutableListOf<ToolCallRecord>()
        var lastFlushMs = 0L
        var dirty = false
        var loopTriggered = false

        fun flushUiNow(force: Boolean = false) {
            if (activeTurnId.get() != turnId) return
            val now = SystemClock.elapsedRealtime()
            if (!force && (!dirty || now - lastFlushMs < FRAME_COALESCE_MS)) return
            dirty = false
            lastFlushMs = now
            val rSnap = reasoningBuf.toString()
            val cSnap = contentBuf.toString()
            val tcSnap = toolCallsAcc.toList()
            val tMs = thinkTracker.elapsedThinkingMs(now)
            val ansStarted = thinkTracker.hasFirstAnswerToken
            val fTok = firstTokMs
            val lStopped = loopTriggered
            _ui.update { cur ->
                val updated = cur.messages.map { m ->
                    if (m.id == assistantMsgId) {
                        m.copy(
                            reasoning = rSnap,
                            content = cSnap,
                            thinkingMs = tMs,
                            hasAnswerStarted = ansStarted,
                            loopStopped = lStopped,
                            toolCalls = tcSnap,
                            ttftMs = m.ttftMs ?: fTok,
                        )
                    } else {
                        m
                    }
                }
                val used = computeContextTokens(updated, cur.compactedSummary, cur.compactedUpToSeq)
                cur.copy(
                    messages = updated,
                    lastTtftMs = fTok ?: cur.lastTtftMs,
                    contextUsedTokens = used,
                    showContextWarning = used >= (cur.contextMaxTokens * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                    liveVoiceCaptionAssistant = if (voiceMode) cSnap else cur.liveVoiceCaptionAssistant,
                )
            }
        }

        streamJob?.cancel()
        streamJob = viewModelScope.launch {
            try {
                // Auto-reload :engine transparently if it auto-unloaded after 15m idle and local trunk exists
                if (endpoint.mode == EndpointMode.LOCAL_NPU && !state.telemetry.running) {
                    val hasActiveCustom = state.activeCustomProfileId.isNotBlank() &&
                        state.customProfiles.any { it.id == state.activeCustomProfileId && File(it.trunkPath).isFile }
                    val hasTrunk = hasActiveCustom || state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
                    if (hasTrunk) {
                        startEngine()
                        val waitEnd = System.currentTimeMillis() + 30_000L
                        while (System.currentTimeMillis() < waitEnd && isActive) {
                            val h = api.fetchHealth(state.port, state.apiKey)
                            if (h != null && h.running && h.modelLoaded) break
                            delay(500L)
                        }
                    }
                }

                val hydratedWireMsgs = if (hadMedia && promptHistory.lastOrNull()?.let { it.attachments.isEmpty() && it.mediaRefs.isNotEmpty() } == true) {
                    val lastUser = promptHistory.last()
                    val hydratedUris = lastUser.mediaRefs.mapNotNull { ref -> MediaCache.loadDataUriFromRef(appContext, ref) }
                    if (hydratedUris.isNotEmpty()) {
                        val hydratedAtt = listOf(
                            MediaAttachment(
                                kind = MediaAttachment.Kind.IMAGE,
                                label = lastUser.attachmentLabels.firstOrNull() ?: "Photo",
                                dataUris = hydratedUris,
                            ),
                        )
                        val updatedHistory = promptHistory.dropLast(1) + lastUser.copy(attachments = hydratedAtt)
                        ConversationCompactor.buildCompactedWireMessages(
                            allMessages = updatedHistory.map {
                                ConversationCompactor.CompactableMessage(
                                    seq = it.seq,
                                    role = it.role,
                                    content = it.content,
                                    redacted = it.redacted,
                                    attachments = it.attachments,
                                    recalledContext = if (state.isIncognito) {
                                        DocumentPromptComposer.stripMemoryContextForIncognito(it.recalledContext)
                                    } else {
                                        it.recalledContext
                                    },
                                )
                            },
                            compactedSummary = state.compactedSummary,
                            compactedUpToSeq = state.compactedUpToSeq,
                            rsiDirective = composedDirective,
                        )
                    } else {
                        wireMsgs
                    }
                } else {
                    wireMsgs
                }

                var finalWireMsgs = hydratedWireMsgs
                var preparedAgentTurn: SerialAgentRunner.PreparedAgentTurn? = null
                val latestUserPrompt = DocumentPromptComposer.stripDocumentTagsForWebQuery(
                    promptHistory.lastOrNull { it.role == "user" }?.content.orEmpty(),
                )
                val modelId = state.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" }

                fun publishAgentProgress(steps: List<AgentStep>, sources: List<WebSource>? = null) {
                    if (activeTurnId.get() != turnId) return
                    updateAssistantMessage(assistantMsgId) { m ->
                        m.copy(
                            agentSteps = steps,
                            sources = sources ?: m.sources,
                        )
                    }
                }

                val tavilyKey = cachedTavilyApiKey
                val effectiveSearxng = state.searxngUrl.ifBlank { state.customSearchEndpoint }
                val allowJsReader = state.webResearchConsentAccepted && state.jsMarkdownReaderEnabled
                if (!voiceMode && singleLinkUrl != null) {
                    val prepared = SerialAgentRunner.prepareSingleUrlRead(
                        userPrompt = latestUserPrompt,
                        url = singleLinkUrl,
                        baseDirective = composedDirective,
                        searchProvider = state.webSearchProvider,
                        tavilyApiKey = tavilyKey,
                        jsMarkdownReaderEnabled = allowJsReader,
                        onStepsUpdate = { steps, srcs -> publishAgentProgress(steps, srcs) },
                    )
                    preparedAgentTurn = prepared
                    finalWireMsgs = prepared.wireMessages
                } else if (!voiceMode && agentMode == AgentMode.WEB_SEARCH) {
                    val prepared = SerialAgentRunner.prepareWebSearch(
                        userPrompt = latestUserPrompt,
                        customSearchEndpoint = effectiveSearxng,
                        baseDirective = composedDirective,
                        searchProvider = state.webSearchProvider,
                        tavilyApiKey = tavilyKey,
                        tavilySearchDepth = state.tavilySearchDepth,
                        jsMarkdownReaderEnabled = allowJsReader,
                        onStepsUpdate = { steps, srcs -> publishAgentProgress(steps, srcs) },
                    )
                    preparedAgentTurn = prepared
                    finalWireMsgs = prepared.wireMessages
                } else if (!voiceMode && agentMode == AgentMode.DEEP_RESEARCH) {
                    val prepared = SerialAgentRunner.prepareDeepResearch(
                        userPrompt = latestUserPrompt,
                        api = api,
                        endpoint = endpoint,
                        model = modelId,
                        customSearchEndpoint = effectiveSearxng,
                        baseDirective = composedDirective,
                        searchProvider = state.webSearchProvider,
                        tavilyApiKey = tavilyKey,
                        tavilySearchDepth = state.tavilySearchDepth,
                        jsMarkdownReaderEnabled = allowJsReader,
                        onStepsUpdate = { steps, srcs -> publishAgentProgress(steps, srcs) },
                    )
                    preparedAgentTurn = prepared
                    finalWireMsgs = prepared.wireMessages
                } else if (!voiceMode && agentMode == AgentMode.SERIAL_TEAM) {
                    val allowTeamWeb = state.webResearchConsentAccepted && state.serialTeamWebEnabled
                    val prepared = SerialAgentRunner.prepareSerialTeam(
                        userPrompt = latestUserPrompt,
                        api = api,
                        endpoint = endpoint,
                        model = modelId,
                        baseDirective = composedDirective,
                        webSearchAllowed = allowTeamWeb,
                        searchProvider = state.webSearchProvider,
                        tavilyApiKey = tavilyKey,
                        tavilySearchDepth = state.tavilySearchDepth,
                        customSearchEndpoint = effectiveSearxng,
                        jsMarkdownReaderEnabled = allowJsReader && allowTeamWeb,
                        onStepsUpdate = { steps, srcs -> publishAgentProgress(steps, srcs) },
                    )
                    preparedAgentTurn = prepared
                    finalWireMsgs = prepared.wireMessages
                }

                if (activeTurnId.get() != turnId) return@launch

                preparedAgentTurn?.let { prep ->
                    updateAssistantMessage(assistantMsgId) { m ->
                        m.copy(
                            agentSteps = prep.finalSteps,
                            agentSummaryLabel = prep.summaryLabel,
                            sources = prep.sources,
                        )
                    }
                }

                api.streamChatCompletion(
                    endpoint = endpoint,
                    model = modelId,
                    messages = finalWireMsgs,
                    reasoningEffort = if (voiceMode) ThinkingMode.FAST.wireEffort else state.thinkingMode.wireEffort,
                    thinkingBudget = if (voiceMode) 0 else state.thinkingMode.budgetTokens,
                    visionMaxTokens = if (state.visionPreset == VisionPreset.FAST) {
                        state.visionPreset.maxTokens
                    } else {
                        maxOf(state.visionPreset.maxTokens, VisionPreset.DETAILED.maxTokens)
                    },
                    includeLogprobs = state.rsiPreset.enableLogprobs,
                    draftAdaptive = state.draftAdaptiveEnabled && endpoint.mode == EndpointMode.LOCAL_NPU,
                    draftTree = state.draftTreeEnabled && endpoint.mode == EndpointMode.LOCAL_NPU,
                ).collect { ev ->
                    val now = SystemClock.elapsedRealtime()
                    when (ev) {
                        is ChatStreamEvent.ReasoningDelta -> {
                            if (firstTokMs == null) firstTokMs = now - startedMs
                            val rAdded = thinkTracker.onExplicitReasoning(ev.text, now)
                            if (rAdded.isNotEmpty()) {
                                reasoningBuf.append(rAdded)
                                dirty = true
                            }
                            val trig = RepetitionLoopBreaker.detect(reasoningBuf.toString())
                            if (trig != null) {
                                loopTriggered = true
                                val trimmed = RepetitionLoopBreaker.stripTrailingLoop(reasoningBuf.toString(), trig)
                                reasoningBuf.clear()
                                reasoningBuf.append(trimmed)
                                contentBuf.append("\n\n_[Auto-stopped: repetition loop detected (${trig.summary}) — tap Regenerate or switch Think mode]_")
                                flushUiNow(force = true)
                                if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                                    api.abortGeneration(state.port, state.apiKey)
                                }
                                streamJob?.cancel()
                                return@collect
                            }
                            flushUiNow(force = false)
                        }
                        is ChatStreamEvent.ContentDelta -> {
                            if (firstTokMs == null) firstTokMs = now - startedMs
                            val wasAnsStarted = thinkTracker.hasFirstAnswerToken
                            val split = thinkTracker.onContentDelta(ev.text, now)
                            if (split.reasoningDelta.isNotEmpty()) {
                                reasoningBuf.append(split.reasoningDelta)
                                dirty = true
                            }
                            if (split.contentDelta.isNotEmpty()) {
                                contentBuf.append(split.contentDelta)
                                dirty = true
                                if (speechQueue != null && _ui.value.isLiveVoiceActive) {
                                    for (sentence in speechQueue.pushDelta(split.contentDelta)) {
                                        ttsController.enqueueSentence(sentence, assistantMsgId)
                                    }
                                }
                            }
                            val trig = RepetitionLoopBreaker.detect(contentBuf.toString())
                            if (trig != null) {
                                loopTriggered = true
                                val trimmed = RepetitionLoopBreaker.stripTrailingLoop(contentBuf.toString(), trig)
                                contentBuf.clear()
                                contentBuf.append(trimmed)
                                if (contentBuf.isNotEmpty()) contentBuf.append("\n\n")
                                contentBuf.append("_[Auto-stopped: repetition loop detected (${trig.summary}) — tap Regenerate or switch Think mode]_")
                                flushUiNow(force = true)
                                if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                                    api.abortGeneration(state.port, state.apiKey)
                                }
                                streamJob?.cancel()
                                return@collect
                            }
                            // Force immediate flush when transitioning from thinking -> first answer token (instant auto-collapse!)
                            flushUiNow(force = !wasAnsStarted && thinkTracker.hasFirstAnswerToken)
                        }
                        is ChatStreamEvent.ToolCallDelta -> {
                            if (firstTokMs == null) firstTokMs = now - startedMs
                            val idx = toolCallsAcc.indexOfFirst { it.index == ev.index }
                            if (idx >= 0) {
                                val old = toolCallsAcc[idx]
                                toolCallsAcc[idx] = old.copy(
                                    id = ev.id ?: old.id,
                                    name = ev.name ?: old.name,
                                    arguments = old.arguments + (ev.argumentsDelta ?: ""),
                                )
                            } else {
                                toolCallsAcc += ToolCallRecord(
                                    index = ev.index,
                                    id = ev.id ?: "",
                                    name = ev.name ?: "",
                                    arguments = ev.argumentsDelta ?: "",
                                )
                            }
                            dirty = true
                            flushUiNow(force = true)
                        }
                        is ChatStreamEvent.TelemetryUpdate -> {
                            _ui.update { cur ->
                                cur.copy(
                                    telemetry = ev.telemetry.copy(
                                        running = true,
                                        modelLoaded = ev.telemetry.modelLoaded || cur.telemetry.modelLoaded,
                                        modelProfile = ev.telemetry.modelProfile.ifBlank { cur.telemetry.modelProfile },
                                        port = cur.port,
                                        bindHost = if (cur.lanEnabled) "0.0.0.0" else "127.0.0.1",
                                    ),
                                )
                            }
                            if (ev.telemetry.lastWriteTps > 0.0) {
                                updateAssistantMessage(assistantMsgId) { m ->
                                    m.copy(tokPerSec = ev.telemetry.lastWriteTps)
                                }
                            }
                        }
                        is ChatStreamEvent.UsageUpdate -> {
                            updateAssistantMessage(assistantMsgId) { m ->
                                m.copy(
                                    promptTokens = ev.promptTokens,
                                    completionTokens = ev.completionTokens,
                                )
                            }
                        }
                        is ChatStreamEvent.Error -> {
                            val tail = thinkTracker.flushTail(now)
                            if (tail.reasoningDelta.isNotEmpty()) reasoningBuf.append(tail.reasoningDelta)
                            if (tail.contentDelta.isNotEmpty()) contentBuf.append(tail.contentDelta)
                            if (contentBuf.isBlank()) {
                                contentBuf.append(
                                    "Endpoint unreachable (${endpoint.normalizedRootUrl}). " +
                                        "Start Local NPU, check Custom HTTPS URL, or try Preview Demo.\n(${ev.message})",
                                )
                            } else {
                                contentBuf.append("\n\n[Stream interrupted: ${ev.message}]")
                            }
                            dirty = true
                            flushUiNow(force = true)
                            _ui.update { it.copy(isGenerating = false) }
                        }
                        ChatStreamEvent.Done -> {
                            val tail = thinkTracker.flushTail(now)
                            if (tail.reasoningDelta.isNotEmpty()) reasoningBuf.append(tail.reasoningDelta)
                            if (tail.contentDelta.isNotEmpty()) contentBuf.append(tail.contentDelta)
                            dirty = true
                            flushUiNow(force = true)
                            _ui.update { it.copy(isGenerating = false) }
                        }
                    }
                }
            } finally {
                val tail = thinkTracker.flushTail(SystemClock.elapsedRealtime())
                if (tail.reasoningDelta.isNotEmpty()) reasoningBuf.append(tail.reasoningDelta)
                if (tail.contentDelta.isNotEmpty()) {
                    contentBuf.append(tail.contentDelta)
                    if (speechQueue != null && _ui.value.isLiveVoiceActive) {
                        for (sentence in speechQueue.pushDelta(tail.contentDelta)) {
                            ttsController.enqueueSentence(sentence, assistantMsgId)
                        }
                    }
                }
                if (speechQueue != null) {
                    if (_ui.value.isLiveVoiceActive) {
                        val finalSentence = speechQueue.flush()
                        if (finalSentence.isNotBlank()) {
                            ttsController.enqueueSentence(finalSentence, assistantMsgId)
                        }
                        ttsController.markStreamingTurnComplete()
                    } else {
                        speechQueue.reset()
                    }
                }
                dirty = true
                flushUiNow(force = true)
                val showVisionFreed = hadMedia && !_ui.value.telemetry.visionLoaded
                _ui.update { cur ->
                    cur.copy(
                        isGenerating = false,
                        visionFreedNotice = if (showVisionFreed) true else cur.visionFreedNotice,
                    )
                }
                val finalAssistant = _ui.value.messages.firstOrNull { it.id == assistantMsgId }
                if (finalAssistant != null) {
                    persistIncrementalTurn(convId, convTitle, listOf(finalAssistant), _ui.value.messages)
                } else {
                    persistActiveConversation(convId, convTitle, _ui.value.messages)
                }
                if (!uiForeground.value && contentBuf.isNotBlank()) {
                    postBackgroundReplyReadyNotification(convTitle, contentBuf.toString())
                }
                if (contentBuf.isNotBlank() && !_ui.value.isIncognito) {
                    turnsSinceLastReflection++
                    scheduleTier2IdleReflection(
                        convId = convId,
                        recentUserTurns = promptHistory.filter { it.role == "user" }.takeLast(2).map { it.content },
                    )
                }
            }
        }
    }

    private fun readBatteryInfo(): Pair<Int, Boolean> {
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

    private fun readCurrentThermalStatus(): Int {
        return runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
    }

    /**
     * Tier 2 Optional Idle Post-Turn Micro-Reflection (`0 ms` user stall):
     * Strictly gated by thermal, battery, `:engine` loaded+idle, pre-filter, `>= 3`-turn cooldown,
     * and `4 s` idle delay; cancelled instantaneously on typing or next prompt.
     */
    private fun scheduleTier2IdleReflection(convId: String, recentUserTurns: List<String>) {
        val latestUser = recentUserTurns.lastOrNull().orEmpty()
        val s0 = _ui.value
        val (batPct, charging) = readBatteryInfo()
        val thermal = readCurrentThermalStatus()
        val okNow = MemoryExtractor.shouldRunTier2Reflection(
            memoryEnabled = s0.memoryEnabled,
            memoryAutoLearn = s0.memoryAutoLearn,
            isIncognito = s0.isIncognito,
            engineRunning = s0.endpointMode == EndpointMode.LOCAL_NPU && s0.telemetry.running,
            modelLoaded = s0.telemetry.modelLoaded,
            isGenerating = s0.isGenerating,
            thermalStatus = thermal,
            batteryPct = batPct,
            isCharging = charging,
            turnsSinceLastReflection = turnsSinceLastReflection,
            latestUserPrompt = latestUser,
        )
        if (!okNow) return

        memoryReflectionJob?.cancel()
        memoryReflectionJob = viewModelScope.launch(Dispatchers.IO) {
            delay(4_000L)
            val cur = _ui.value
            val (curBat, curChg) = readBatteryInfo()
            val curTherm = readCurrentThermalStatus()
            val stillOk = MemoryExtractor.shouldRunTier2Reflection(
                memoryEnabled = cur.memoryEnabled,
                memoryAutoLearn = cur.memoryAutoLearn,
                isIncognito = cur.isIncognito,
                engineRunning = cur.endpointMode == EndpointMode.LOCAL_NPU && cur.telemetry.running,
                modelLoaded = cur.telemetry.modelLoaded,
                isGenerating = cur.isGenerating || cur.composerText.isNotBlank(),
                thermalStatus = curTherm,
                batteryPct = curBat,
                isCharging = curChg,
                turnsSinceLastReflection = turnsSinceLastReflection,
                latestUserPrompt = latestUser,
            )
            if (!stillOk) return@launch

            val similar = runCatching {
                memoryRepo.retrieveRelevant(query = latestUser, limit = 5).map { it.item }
            }.getOrDefault(emptyList())
            val reflectPrompt = MemoryExtractor.buildTier2ReflectionPrompt(recentUserTurns, similar)
            val endpoint = EndpointConfig(
                mode = EndpointMode.LOCAL_NPU,
                localPort = cur.port,
                apiKey = cur.apiKey,
            )
            val outBuf = StringBuilder()
            runCatching {
                api.streamChatCompletion(
                    endpoint = endpoint,
                    model = cur.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" },
                    messages = listOf(WireChatMessage(role = "user", content = reflectPrompt)),
                    reasoningEffort = "off",
                    maxTokens = 160,
                    temperature = 0.0,
                    thinkingBudget = 0,
                ).collect { ev ->
                    if (ev is ChatStreamEvent.ContentDelta) outBuf.append(ev.text)
                }
            }
            if (!isActive || _ui.value.isIncognito || !_ui.value.memoryEnabled) return@launch
            turnsSinceLastReflection = 0

            val ops = MemoryExtractor.parseTier2ReflectionOps(outBuf.toString())
            if (ops.isEmpty()) return@launch
            var lastMut: com.harmony.qwen4.data.MemoryMutationResult? = null
            for (op in ops) {
                lastMut = when (op.op) {
                    MemoryExtractor.Tier2OpKind.ADD -> runCatching {
                        memoryRepo.addOrUpdateMemory(
                            category = op.category,
                            rawContent = op.content,
                            confidence = op.confidence,
                            pinned = op.category == MemoryCategory.RULE || op.category == MemoryCategory.CORRECTION,
                            sourceChatId = convId,
                            recordUndo = true,
                        )
                    }.getOrNull()
                    MemoryExtractor.Tier2OpKind.UPDATE -> runCatching {
                        memoryRepo.addOrUpdateMemory(
                            category = op.category,
                            rawContent = op.content,
                            confidence = op.confidence,
                            explicitTargetId = op.targetId,
                            sourceChatId = convId,
                            recordUndo = true,
                        )
                    }.getOrNull()
                    MemoryExtractor.Tier2OpKind.DELETE -> runCatching {
                        memoryRepo.softDeleteMemory(op.targetId, reason = "tier2_delete", recordUndo = true)
                    }.getOrNull()
                    MemoryExtractor.Tier2OpKind.NOOP -> null
                }
            }
            if (lastMut != null && lastMut.kind != MemoryMutationKind.NOOP) {
                val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
                _ui.update { u ->
                    u.copy(
                        memories = refreshed,
                        memoryFeedback = MemoryFeedbackEvent(
                            nonce = memoryFeedbackSeq.incrementAndGet(),
                            kind = lastMut.kind,
                            summary = lastMut.summary,
                            canUndo = true,
                        ),
                    )
                }
            }
        }
    }

    private fun postBackgroundReplyReadyNotification(title: String, replyBody: String) {
        runCatching {
            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val ch = NotificationChannel(
                REPLY_CHANNEL_ID,
                "Harmony Replies",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "Notifies when an on-device reply finishes while Harmony is in the background."
            }
            nm.createNotificationChannel(ch)
            val openIntent = Intent(appContext, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                appContext,
                REPLY_NOTIF_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val preview = replyBody.replace('\n', ' ').trim().take(160)
            val notif = NotificationCompat.Builder(appContext, REPLY_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_tile_harmony)
                .setContentTitle("Harmony reply ready")
                .setContentText(preview)
                .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
                .setSubText(title)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .addAction(0, "Open", pi)
                .build()
            nm.notify(REPLY_NOTIF_ID, notif)
        }
    }

    private fun computeContextTokens(
        messages: List<ChatMessage>,
        compactedSummary: String = _ui.value.compactedSummary,
        compactedUpToSeq: Int = _ui.value.compactedUpToSeq,
    ): Int {
        val hasCompaction = compactedSummary.isNotBlank() && compactedUpToSeq >= 0
        val activeWindow = if (hasCompaction) {
            messages.filter { it.seq > compactedUpToSeq }
        } else {
            messages
        }
        val summaryTokens = if (hasCompaction) ContextMeter.estimateTokens(compactedSummary) + 16 else 0
        val lastUsage = activeWindow.lastOrNull { it.promptTokens > 0 || it.completionTokens > 0 }
        if (lastUsage != null && !hasCompaction) {
            val tailIdx = activeWindow.indexOfLast { it.id == lastUsage.id }
            val extra = activeWindow.drop(tailIdx + 1).sumOf {
                ContextMeter.estimateTokens(it.content) + ContextMeter.estimateTokens(it.reasoning)
            }
            return (lastUsage.promptTokens + lastUsage.completionTokens + extra).coerceAtLeast(0)
        }
        return summaryTokens + activeWindow.sumOf {
            ContextMeter.estimateTokens(it.content) + ContextMeter.estimateTokens(it.reasoning) + 4
        }
    }

    private fun ChatMessage.toStoredMessage(convId: String, seq: Int): StoredMessage = StoredMessage(
        id = id,
        convId = convId,
        seq = seq,
        role = role,
        content = content,
        reasoning = reasoning,
        thinkingMs = thinkingMs,
        toolCalls = toolCalls,
        attachmentLabels = attachmentLabels.ifEmpty { attachments.map { it.label } },
        mediaRefs = mediaRefs,
        sources = sources,
        agentSummary = agentSummaryLabel,
        ttftMs = ttftMs,
        tokPerSec = tokPerSec,
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        flagged = flagged,
        redacted = redacted,
        flagCategory = flagCategory,
        recalledContext = recalledContext,
    )

    private fun StoredMessage.toChatMessage(): ChatMessage = ChatMessage(
        id = id,
        seq = seq,
        role = role,
        content = content,
        reasoning = reasoning,
        thinkingMs = thinkingMs,
        hasAnswerStarted = content.isNotBlank(),
        toolCalls = toolCalls,
        attachmentLabels = attachmentLabels,
        mediaRefs = mediaRefs,
        agentSummaryLabel = agentSummary,
        sources = sources,
        ttftMs = ttftMs,
        tokPerSec = tokPerSec,
        promptTokens = promptTokens,
        completionTokens = completionTokens,
        flagged = flagged,
        redacted = redacted,
        flagCategory = flagCategory,
        recalledContext = recalledContext,
    )

    fun abortGeneration() {
        activeTurnId.incrementAndGet()
        cancelTypingPrewarm(resetFingerprint = true)
        streamJob?.cancel()
        _ui.update { it.copy(isGenerating = false) }
        if (_ui.value.endpointMode == EndpointMode.LOCAL_NPU) {
            viewModelScope.launch {
                api.abortGeneration(_ui.value.port, _ui.value.apiKey)
            }
        }
    }

    private fun updateAssistantMessage(id: String, transform: (ChatMessage) -> ChatMessage) {
        _ui.update { cur ->
            cur.copy(
                messages = cur.messages.map { if (it.id == id) transform(it) else it },
            )
        }
    }

    fun flagAssistantMessage(messageId: String, category: String, note: String, redactLocally: Boolean) {
        val target = _ui.value.messages.firstOrNull { it.id == messageId } ?: return
        if (target.generatedImageRefs.isNotEmpty()) {
            flagGeneratedImage(messageId, category, note, redactLocally)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            FlagReportStore.saveReport(
                storeFile = flagStoreFile,
                category = category,
                note = note,
                assistantOutput = target.content,
                modelProfile = _ui.value.telemetry.modelProfile,
                redactLocally = redactLocally,
            )
            val total = FlagReportStore.listReports(flagStoreFile).size
            _ui.update { cur ->
                cur.copy(
                    flagCount = total,
                    messages = cur.messages.map { m ->
                        if (m.id == messageId) {
                            m.copy(
                                flagged = true,
                                redacted = redactLocally,
                                flagCategory = category,
                            )
                        } else {
                            m
                        }
                    },
                )
            }
            val flaggedMsg = _ui.value.messages.firstOrNull { it.id == messageId }
            if (flaggedMsg != null && !_ui.value.isIncognito) {
                persistIncrementalTurn(
                    _ui.value.activeConversationId,
                    _ui.value.activeConversationTitle,
                    listOf(flaggedMsg),
                    _ui.value.messages,
                )
            }
        }
    }

    fun flagGeneratedImage(messageId: String, category: String, note: String, redactLocally: Boolean) {
        val target = _ui.value.messages.firstOrNull { it.id == messageId } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val fingerprint = target.generatedImageRefs.joinToString(",")
                .ifBlank { target.content }
            FlagReportStore.saveImageReport(
                storeFile = flagStoreFile,
                category = category,
                note = note,
                imageRefOrPromptFingerprint = fingerprint,
                modelProfile = "flux2-klein-4b",
                redactLocally = redactLocally,
            )
            val total = FlagReportStore.listReports(flagStoreFile).size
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
            if (flaggedMsg != null && !_ui.value.isIncognito) {
                persistIncrementalTurn(
                    _ui.value.activeConversationId,
                    _ui.value.activeConversationTitle,
                    listOf(flaggedMsg),
                    _ui.value.messages,
                )
            }
        }
    }

    fun pinGeneratedImageForEdit(mediaRef: String) {
        pinnedEditImageRef = mediaRef
    }

    fun cancelImageGeneration() {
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

    /**
     * Executes conversational image generation / self-healing strictly via ONE unified
     * [HardwareLeaseScheduler.run] call (`#1074`/`#1076`), eliminating recursive retry restarts
     * and publishing unified `agentSteps` + live shimmer progress.
     */
    private fun startConversationalImageGeneration(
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
    ) {
        val isArUi = resolveIsArabic(_ui.value.appLanguage)
        val strings = stringsForLanguage(isArUi)
        val runId = leaseScheduler.nextRunId()
        val jobId = "lease_$runId"
        val assistantMsgId = UUID.randomUUID().toString()

        val installedPack = ImageModelCatalog.findInstalledOfficialPack(ImageModelCatalog.imageModelsDir(appContext))
        if (installedPack == null) {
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
            persistIncrementalTurn(convId, convTitle, listOf(userMsg, packPromptMsg), updated, clearDraft = clearComposer, memorySnapshotToSave = snapshotToPersist)
            return
        }

        val initialGenUi = ImageGenerationUiState(
            jobId = jobId,
            phase = if (_ui.value.endpointMode == EndpointMode.LOCAL_NPU && _ui.value.telemetry.running) {
                ImageGenPhase.DRAFTING_SCENE
            } else {
                ImageGenPhase.PREPARING_ENGINE
            },
            step = 0,
            totalSteps = installedPack.defaultSteps,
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
            expectedArabicText = ImageOrchestrator.extractRequestedArabicText(userPrompt).orEmpty()
            extras["assistantMsgId"] = assistantMsgId
        }

        val stages = ImageOrchestrator.buildImageStudioPipeline(
            defaultSteps = installedPack.defaultSteps,
            requiredMemMb = installedPack.requiredRamMb,
            includePromptDrafting = _ui.value.endpointMode == EndpointMode.LOCAL_NPU && _ui.value.telemetry.running,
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
                ArabicTextOverlayCompositor.compositeFileInPlace(
                    context = appContext,
                    pngFile = f,
                    arabicText = targetArabic,
                    userPrompt = bb.userPrompt,
                    modelLabel = installedPack.displayName,
                )
            },
        )

        activeLeaseJob?.cancel()
        activeLeaseJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val runResult = leaseScheduler.run(
                    stages = stages,
                    blackboard = blackboard,
                    onStepsUpdated = { stepList ->
                        updateAssistantMessage(assistantMsgId) { m ->
                            m.copy(agentSteps = stepList)
                        }
                    },
                )

                val finalRefs = blackboard.generatedImageRefs.toList()
                if (runResult.success && finalRefs.isNotEmpty()) {
                    updateAssistantMessage(assistantMsgId) { m ->
                        m.copy(
                            imageGenState = null,
                            generatedImageRefs = finalRefs,
                            generatedImageAspect = blackboard.aspectRatio,
                            agentSteps = runResult.steps,
                            hasAnswerStarted = true,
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
                        runResult.cancelled -> "Image generation cancelled."
                        runResult.deferredThermal -> strings.imageGen.thermalCooldownNotice
                        runResult.abortedPhase == ImageGenPhase.BLOCKED_SAFETY ->
                            runResult.errorMessage.ifBlank { strings.imageGen.safetyBlockedOutputNotice }
                        runResult.errorMessage.isNotBlank() -> runResult.errorMessage
                        else -> "Could not generate image."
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
                blackboard.clearSensitiveData()
                _ui.update { it.copy(isGenerating = false) }
            }
        }
    }

    private fun handleImageProgressBroadcast(intent: Intent) {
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

        val previewBmp: Bitmap? = if (rgb != null && pw > 0 && ph > 0 && rgb.size >= pw * ph * 3) {
            runCatching { decodeRgbPreviewBitmap(rgb, pw, ph) }.getOrNull()
        } else {
            null
        }

        val uiPhase = when (phaseWire) {
            ImageHandoffPhase.SUSPENDING_ENGINE.wire,
            ImageHandoffPhase.PHASE_SUSPENDED.wire,
            ImageHandoffPhase.CHECKING_MEMORY.wire,
            -> ImageGenPhase.PREPARING_ENGINE
            ImageHandoffPhase.RUNNING_IMAGE.wire -> ImageGenPhase.CREATING_IMAGE
            ImageHandoffPhase.RESUMING_ENGINE.wire -> ImageGenPhase.REVIEWING_DETAILS
            else -> ImageGenPhase.CREATING_IMAGE
        }

        if (pending.messageId.isNotBlank()) {
            updateAssistantMessage(pending.messageId) { m ->
                val prev = m.imageGenState
                m.copy(
                    imageGenState = ImageGenerationUiState(
                        jobId = jobId,
                        phase = uiPhase,
                        step = step,
                        totalSteps = total,
                        aspectRatio = pending.aspectRatio,
                        previewBitmap = previewBmp ?: prev?.previewBitmap,
                    ),
                )
            }
        }
    }

    private fun handleImageResultBroadcast(intent: Intent) {
        val jobId = intent.getStringExtra(HarmonyEngineService.EXTRA_IMAGE_JOB_ID).orEmpty()
        val pending = pendingEphemeralBatch ?: return
        if (jobId != pending.jobId) return
        pending.resultDeferred.complete(intent)
    }

    private fun decodeRgbPreviewBitmap(rgb: ByteArray, width: Int, height: Int): Bitmap {
        val pixels = IntArray(width * height)
        var j = 0
        for (i in pixels.indices) {
            val r = rgb[j].toInt() and 0xFF
            val g = rgb[j + 1].toInt() and 0xFF
            val b = rgb[j + 2].toInt() and 0xFF
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            j += 3
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    fun startEngine() {
        if (prefs.lanEnabled) {
            val key = prefs.ensureApiKeyForLan()
            _ui.update { it.copy(apiKey = key) }
        }
        val err = HarmonyPreferences.validateBindConfig(prefs.bindHost, prefs.apiKey)
        if (err != null) {
            _ui.update { it.copy(engineStatusBanner = err) }
            return
        }
        _ui.update { it.copy(engineStatusBanner = "1/4 Starting isolated :engine service…") }
        viewModelScope.launch(Dispatchers.IO) {
            val cfg = repo.buildStartConfig(prefs)
            val startIntent = HarmonyEngineService.buildStartIntent(appContext, cfg)
            withContext(Dispatchers.Main) {
                runCatching {
                    ContextCompat.startForegroundService(appContext, startIntent)
                }.onFailure { launchErr ->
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

    fun stopEngine() {
        cancelTypingPrewarm(resetFingerprint = true)
        runCatching {
            appContext.stopService(Intent(appContext, HarmonyEngineService::class.java))
        }
        _ui.update {
            it.copy(
                telemetry = it.telemetry.copy(running = false, busy = false),
                engineStatusBanner = "Stopping engine & releasing RAM…",
            )
        }
    }

    fun refreshLocalModels() {
        viewModelScope.launch(Dispatchers.IO) {
            val files = repo.listLocalFiles(prefs.customExternalModelDir)
            val activeNames = _ui.value.downloads.keys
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
            val installedImgPackName = runCatching {
                ImageModelCatalog.findInstalledOfficialPack(ImageModelCatalog.imageModelsDir(appContext))?.displayName
            }.getOrNull()
            _ui.update { cur ->
                withDerivedEngineState(
                    cur.copy(
                        localFiles = files,
                        localFilesLoaded = true,
                        storageSummary = storage,
                        prefixCacheSummary = pcSummary,
                        stateCacheSummary = stSummary,
                        selectedModelFile = sel,
                        selectedEngramFile = selEngram,
                        installedImagePackName = installedImgPackName,
                    ),
                )
            }
        }
    }

    private fun withDerivedEngineState(state: HarmonyUiState): HarmonyUiState {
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
        val effectiveTrunkName = activeCustom?.let { File(it.trunkPath).name } ?: paired.trunk?.file?.name.orEmpty()
        val effectiveDrafterName = activeCustom?.let {
            if (it.drafterPath.isNotBlank()) File(it.drafterPath).name else ""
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
        return state.copy(
            v4Migration = migration,
            engineCapabilities = caps,
        )
    }

    fun cleanOrphanTempFiles() {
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

    fun refreshRemoteManifest() {
        viewModelScope.launch {
            val (items, notice) = repo.fetchRemoteCatalog()
            _ui.update { cur ->
                withDerivedEngineState(cur.copy(catalog = items, manifestNotice = notice))
            }
        }
    }

    fun setWifiOnlyDownloads(enabled: Boolean) {
        prefs.wifiOnlyDownloads = enabled
        _ui.update { it.copy(wifiOnlyDownloads = enabled) }
    }

    fun setOnboardingOptions(
        engram: EngramChoice = _ui.value.onboardingEngram,
        includeDflash2: Boolean = _ui.value.onboardingIncludeDflash2,
        includeVision: Boolean = _ui.value.onboardingIncludeVision,
    ) {
        _ui.update {
            it.copy(
                onboardingEngram = engram,
                onboardingIncludeDflash2 = includeDflash2,
                onboardingIncludeVision = includeVision,
            )
        }
    }

    fun setOnboardingIncludeImagePack(include: Boolean) {
        _ui.update { it.copy(onboardingIncludeImagePack = include) }
    }

    fun startOneTapOnboardingDownload(
        preferMaxQuality: Boolean? = null,
        includeImagePack: Boolean? = null,
    ) {
        val cur = _ui.value
        val chosenEngram = when {
            preferMaxQuality == true -> EngramChoice.I8_MAX
            preferMaxQuality == false -> EngramChoice.Q4_FAST
            cur.onboardingEngram == EngramChoice.I8_MAX -> EngramChoice.I8_MAX
            else -> EngramChoice.Q4_FAST
        }
        val wantImagePack = includeImagePack ?: cur.onboardingIncludeImagePack
        // Always include Core Trunk + Tokenizer + chosen 10 GB / 20 GB Engram + Vision + DFlash2 by default!
        val coreBundle = ModelCatalog.defaultBundleArtifacts(
            engramChoice = chosenEngram,
            catalog = cur.catalog,
        )
        if (coreBundle.isEmpty()) return
        val optionalImageArts = if (wantImagePack) {
            ImageModelCatalog.catalogArtifactsForPack(ImageModelCatalog.defaultOfficialPack(), cur.catalog)
        } else {
            emptyList()
        }
        val bundle = coreBundle + optionalImageArts
        val chosenEngramFilename = ModelCatalog.engramFilenameFor(chosenEngram)
        prefs.selectedEngramFile = chosenEngramFilename
        prefs.disclaimerAccepted = true
        val installedNames = cur.localFiles.filter { !it.isPartial }.map { it.file.name }.toSet()
        val pending = bundle.filter { it.filename !in installedNames }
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
            return
        }
        for (art in pending) {
            repo.enqueueDownload(art, preferUidt = true, wifiOnly = cur.wifiOnlyDownloads)
        }
        val imgPendingNotice = if (wantImagePack && optionalImageArts.isEmpty()) {
            val isAr = resolveIsArabic(cur.appLanguage)
            stringsForLanguage(isAr).imageGen.modelsImageStudioPendingNotice
        } else {
            cur.manifestNotice
        }
        _ui.update {
            it.copy(
                onboardingEngram = chosenEngram,
                onboardingIncludeDflash2 = true,
                onboardingIncludeVision = true,
                onboardingIncludeImagePack = wantImagePack,
                selectedEngramFile = chosenEngramFilename,
                disclaimerAccepted = true,
                onboardingBundleFiles = bundle.map { b -> b.filename },
                onboardingAutoStartPending = true,
                manifestNotice = imgPendingNotice,
                engineStatusBanner = "Downloading ${pending.size} files via 8-stream parallel HTTPS (UIDT)…",
            )
        }
    }

    fun startRecommendedDownload(
        preferMaxQuality: Boolean = false,
        includeImagePack: Boolean = false,
    ) {
        startOneTapOnboardingDownload(
            preferMaxQuality = preferMaxQuality,
            includeImagePack = includeImagePack,
        )
    }

    /**
     * One-tap optional download for Harmony Image Studio (strictly Play-legal commercial pack).
     */
    fun startOptionalImagePackDownload(
        pack: ImageModelPack = ImageModelCatalog.defaultOfficialPack(),
    ): String {
        val cur = _ui.value
        val isAr = resolveIsArabic(cur.appLanguage)
        val ig = stringsForLanguage(isAr).imageGen
        if (!ImageModelCatalog.isEligibleForOfficialDownload(pack)) {
            return "Selected image pack is not eligible for official download."
        }
        val arts = ImageModelCatalog.catalogArtifactsForPack(pack, cur.catalog)
        if (arts.isEmpty()) {
            refreshRemoteManifest()
            _ui.update { it.copy(manifestNotice = ig.modelsImageStudioPendingNotice) }
            return ig.modelsImageStudioPendingNotice
        }
        val installedNames = cur.localFiles.filter { !it.isPartial }.map { it.file.name }.toSet()
        val pending = arts.filter { it.filename !in installedNames }
        if (pending.isEmpty()) {
            refreshLocalModels()
            return ig.modelsImageStudioInstalledBadge
        }
        pending.forEach { art ->
            repo.enqueueDownload(art, preferUidt = true, wifiOnly = cur.wifiOnlyDownloads)
        }
        val sizeGb = ImageModelCatalog.formatPackSizeGb(pack.totalDiskBytes)
        return if (isAr) {
            "جارٍ تنزيل ${ig.onboardingImagePackTitle} (+$sizeGb)…"
        } else {
            "Downloading ${ig.onboardingImagePackTitle} (+$sizeGb)…"
        }
    }

    fun selectActiveEngram(filename: String) {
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

    fun pauseOnboardingDownloads() {
        val cur = _ui.value
        val targets = (cur.onboardingBundleFiles + cur.downloads.keys).distinct()
        targets.forEach { repo.cancelDownload(it) }
        _ui.update {
            it.copy(
                downloads = emptyMap(),
                onboardingAutoStartPending = false,
                engineStatusBanner = "Downloads paused (32 MiB chunk progress saved for resume).",
            )
        }
        refreshLocalModels()
    }

    fun startArtifactDownload(artifact: ModelArtifact) {
        try {
            repo.enqueueDownload(artifact, preferUidt = true, wifiOnly = _ui.value.wifiOnlyDownloads)
        } catch (t: Throwable) {
            _ui.update { it.copy(manifestNotice = t.message ?: "Download blocked") }
        }
    }

    fun cancelArtifactDownload(filename: String) {
        repo.cancelDownload(filename)
        _ui.update { it.copy(downloads = it.downloads - filename) }
    }

    fun selectActiveTrunk(filename: String) {
        prefs.selectedModelFile = filename
        prefs.activeCustomProfileId = ""
        _ui.update { cur ->
            withDerivedEngineState(cur.copy(selectedModelFile = filename, activeCustomProfileId = ""))
        }
    }

    fun importCustomFileForDraft(
        uri: Uri,
        profileId: String,
        role: ModelRole,
        onComplete: (File?, HarmonyBinaryValidator.ValidationResult) -> Unit,
    ) {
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

    fun validateLocalCustomPath(
        path: String,
        role: ModelRole,
    ): HarmonyBinaryValidator.ValidationResult {
        val trimmed = path.trim()
        if (trimmed.isBlank()) {
            return HarmonyBinaryValidator.ValidationResult(
                valid = false,
                errorMessage = "Enter a readable local file path.",
            )
        }
        return HarmonyBinaryValidator.validateFile(File(trimmed), role)
    }

    fun enqueueCustomUrlDownload(
        url: String,
        profileId: String,
        role: ModelRole,
    ): Result<File> {
        return repo.enqueueCustomModelDownload(
            url = url,
            profileId = profileId,
            expectedRole = role,
            preferUidt = true,
            wifiOnly = _ui.value.wifiOnlyDownloads,
        )
    }

    fun saveCustomProfile(profile: CustomModelProfile, activate: Boolean = true) {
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

    fun activateCustomProfile(profileId: String) {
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

    fun switchToOfficialHarmonyModel() {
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

    fun deleteCustomProfile(profileId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val cur = _ui.value
            val wasActive = cur.activeCustomProfileId == profileId
            if (wasActive && cur.telemetry.running && !cur.telemetry.attachedExternal) {
                withContext(Dispatchers.Main) { stopEngine() }
                delay(600L)
            }
            repo.deleteCustomProfileDir(profileId)
            val remaining = cur.customProfiles.filterNot { it.id == profileId }
            prefs.customProfilesJson = CustomModelProfile.toJsonArrayString(remaining)
            if (wasActive) prefs.activeCustomProfileId = ""
            _ui.update { s ->
                withDerivedEngineState(
                    s.copy(
                        customProfiles = remaining,
                        activeCustomProfileId = if (wasActive) "" else s.activeCustomProfileId,
                        verifyBanner = "Deleted custom model profile.",
                    ),
                )
            }
        }
    }

    fun importModelFromSaf(uri: Uri) {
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

    fun verifyLocalArtifact(file: File, expectedSha256: String) {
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

    /**
     * Safely stops `:engine` first if the user deletes an active/loaded weight file.
     */
    fun deleteLocalArtifact(file: File) {
        viewModelScope.launch(Dispatchers.IO) {
            val cur = _ui.value
            val paired = ModelRepository.resolvePairedLocalArtifacts(
                files = cur.localFiles,
                selectedTrunkFilename = cur.selectedModelFile,
                selectedEngramFilename = cur.selectedEngramFile,
            )
            val isEngramFile = file.name.endsWith(".q4e2", ignoreCase = true) || file.name.endsWith(".q4e", ignoreCase = true)
            val isInactiveEngram = isEngramFile && paired.engram?.file?.absolutePath != file.absolutePath
            if (cur.telemetry.running && !cur.telemetry.attachedExternal && !isInactiveEngram) {
                withContext(Dispatchers.Main) { stopEngine() }
                delay(600L)
            }
            repo.deleteLocalFile(file)
            if (prefs.selectedEngramFile == file.name) {
                prefs.selectedEngramFile = ""
            }
            refreshLocalModels()
        }
    }

    fun setPort(portText: String) {
        val parsed = portText.toIntOrNull() ?: return
        if (parsed in 1024..65535) {
            prefs.port = parsed
            _ui.update { it.copy(port = parsed) }
        }
    }

    fun setLanEnabled(enabled: Boolean) {
        var key = prefs.apiKey
        if (enabled && key.length < HarmonyPreferences.MIN_LAN_KEY_LENGTH) {
            key = prefs.ensureApiKeyForLan()
        }
        prefs.lanEnabled = enabled
        _ui.update { it.copy(lanEnabled = enabled, apiKey = key) }
    }

    fun regenerateApiKey() {
        val fresh = HarmonyPreferences.generateApiKey()
        prefs.apiKey = fresh
        _ui.update { it.copy(apiKey = fresh) }
    }

    fun clearApiKey() {
        if (prefs.lanEnabled) {
            _ui.update { it.copy(engineStatusBanner = "Disable LAN mode before clearing the Bearer API key.") }
            return
        }
        prefs.apiKey = ""
        _ui.update { it.copy(apiKey = "") }
    }

    fun setCustomExternalDir(path: String) {
        prefs.customExternalModelDir = path
        _ui.update { it.copy(customExternalModelDir = path) }
        refreshLocalModels()
    }

    fun buildHermesConfigSnippet(): String {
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

    fun buildTermuxPythonSnippet(): String {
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

    fun buildPiiFreeDiagnostics(): String {
        val s = _ui.value
        return buildDiagnosticsText(
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.FLAVOR_LABEL})",
            androidSdk = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS.joinToString(","),
            probe = s.deviceProbe,
            telemetry = s.telemetry,
            memAvailMb = s.memAvailMb,
            installedCount = s.localFiles.count { !it.isPartial },
            modelsUsedMb = s.storageSummary.usedBytes / (1024L * 1024L),
            storageFreeMb = s.storageSummary.freeBytes / (1024L * 1024L),
            socTier = "${s.socProfile.tier.wire} (${s.socProfile.targetArch ?: "cpu"})",
            memTotalMb = s.memTotalMb,
            swapTotalMb = s.swapTotalMb,
            fastRpcStage = s.fastRpcProbe?.let { "${it.stage}:${it.rcHex}" } ?: "not_run",
            capabilities = s.engineCapabilities,
        )
    }

    override fun onCleared() {
        runCatching { appContext.unregisterReceiver(stateReceiver) }
        cancelTypingPrewarm(resetFingerprint = true)
        searchDebounceJob?.cancel()
        draftDebounceJob?.cancel()
        ttsController.shutdown()
        pollJob?.cancel()
        streamJob?.cancel()
        runCatching { historyStore.close() }
        super.onCleared()
    }

    companion object {
        const val FRAME_COALESCE_MS = 40L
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
                appendLine("Storage (F2FS no_backup): files=$installedCount | used=${modelsUsedMb} MiB | free=${storageFreeMb} MiB")
                appendLine("App Repo: ${ModelCatalog.ANDROID_REPO_URL}")
                appendLine("Source: ${ModelCatalog.GITHUB_REPO_URL}")
                appendLine("Weights: ${ModelCatalog.HF_REPO_ID}")
            }
        }
    }
}
