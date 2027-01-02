// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.Intent
import android.os.PowerManager
import androidx.compose.runtime.Immutable
import com.harmony.qwen4.agent.AgentRecoverySettings
import com.harmony.qwen4.agent.MultiAgentUiSnapshot
import com.harmony.qwen4.agent.PendingCrossDeviceConfirmation
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelPaletteChoice
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.AsrHotwordPreset
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FullDuplexSnapshot
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.LscSearchHit
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MemoryItem
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.MemoryRepository
import com.harmony.qwen4.data.NeuralVoicePreset
import com.harmony.qwen4.data.ImportedAudioNoteResult
import com.harmony.qwen4.data.OfflineAsrEnginePreference
import com.harmony.qwen4.data.RepetitionLoopBreaker
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.RsiPreset
import com.harmony.qwen4.data.SafWorkspaceInfo
import com.harmony.qwen4.data.TtsVoiceQualityMode
import com.harmony.qwen4.data.StoredMessage
import com.harmony.qwen4.data.ThemeMode
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.ToolCallRecord
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.engine.Android16RuntimeComplianceSnapshot
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineCapabilities
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FastRpcProbeResult
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.engine.HardwareCompatibilityReport
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.KvAeadShredTelemetry
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.OemBackgroundGuidance
import com.harmony.qwen4.engine.SiliconSanityResult
import com.harmony.qwen4.engine.VoiceNpuStatus
import com.harmony.qwen4.image.ImageUpscalerModelChoice
import com.harmony.qwen4.mcp.DiscoveredMcpLanService
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpElicitationRequest
import com.harmony.qwen4.mcp.McpElicitationResponse
import com.harmony.qwen4.mcp.McpPairUri
import com.harmony.qwen4.mcp.McpServerConfig
import com.harmony.qwen4.mcp.McpTofuVerificationResult
import com.harmony.qwen4.mcp.McpToolApprovalRequest
import com.harmony.qwen4.mcp.PcControlLiveState
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.PrefixCacheSummary
import com.harmony.qwen4.models.StorageSummary
import com.harmony.qwen4.ocr.WaraqaOcrPackChoice
import com.harmony.qwen4.quran.TilawaPassage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import java.util.UUID
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.buildPersistedRecalledContextWithVideoGrounding

@Immutable
data class ActiveStreamingMessageState(
    val messageId: String = "",
    val content: String = "",
    val reasoning: String = "",
    val thinkingMs: Long = 0L,
    val hasAnswerStarted: Boolean = false,
    val loopStopped: Boolean = false,
    val toolCalls: List<ToolCallRecord> = emptyList(),
    val ttftMs: Long? = null,
    val tokPerSec: Double? = null,
    val completionTokens: Int = 0,
) {
    val isActive: Boolean get() = messageId.isNotEmpty()
}

/**
 * Pure JVM-testable root-state telemetry throttle (`[D2-5]`): caps non-transition SSE
 * `TelemetryUpdate` writes to root `HarmonyUiState` at `<= 2 Hz` (`>= 500 ms`) while allowing
 * immediate propagation on the first chunk or any `running` / `modelLoaded` / `thermalStatus` /
 * `busy` / `errorMsg` state transition. Live `tok/s` stays inside [ActiveStreamingMessageState].
 */
class StreamingTelemetryThrottle(
    private val minIntervalMs: Long = DEFAULT_ROOT_TELEMETRY_INTERVAL_MS,
) {
    private var lastPublishedAtMs: Long = Long.MIN_VALUE

    fun shouldPublishRootTelemetry(
        nowMs: Long,
        previous: EngineTelemetry,
        incoming: EngineTelemetry,
        force: Boolean = false,
    ): Boolean {
        val stateChanged = previous.running != true ||
            (!previous.modelLoaded && incoming.modelLoaded) ||
            previous.thermalStatus != incoming.thermalStatus ||
            previous.busy != incoming.busy ||
            previous.errorMsg != incoming.errorMsg ||
            (previous.modelProfile.isBlank() && incoming.modelProfile.isNotBlank())
        val elapsedOk = lastPublishedAtMs == Long.MIN_VALUE ||
            (nowMs - lastPublishedAtMs) >= minIntervalMs.coerceAtLeast(0L)
        if (force || stateChanged || elapsedOk) {
            lastPublishedAtMs = nowMs
            return true
        }
        return false
    }

    fun reset() {
        lastPublishedAtMs = Long.MIN_VALUE
    }

    companion object {
        const val DEFAULT_ROOT_TELEMETRY_INTERVAL_MS: Long = 500L // <= 2 Hz root telemetry writes
    }
}

/**
 * Pure JVM-testable cadence gate for [RepetitionLoopBreaker.detect] (`[D2-6]`): avoids scanning
 * the trailing 512-char window on every single token during 80–150 tok/s DFlash-2 bursts by
 * running every [tokenStride] tokens (default 6) OR when [minIntervalMs] (default 24 ms) elapses,
 * plus unconditionally on `force = true` (phase transitions / stream completion).
 */
class LoopBreakerCadenceGate(
    private val tokenStride: Int = DEFAULT_TOKEN_STRIDE,
    private val minIntervalMs: Long = StreamingTokenCoalescer.DEFAULT_COALESCE_INTERVAL_MS,
) {
    private var tokensSinceLastCheck: Int = 0
    private var lastCheckMs: Long = Long.MIN_VALUE

    fun shouldCheck(nowMs: Long, force: Boolean = false): Boolean {
        if (force) {
            tokensSinceLastCheck = 0
            lastCheckMs = nowMs
            return true
        }
        tokensSinceLastCheck++
        val strideHit = tokensSinceLastCheck >= tokenStride.coerceAtLeast(1)
        val intervalHit = lastCheckMs != Long.MIN_VALUE && (nowMs - lastCheckMs) >= minIntervalMs.coerceAtLeast(0L)
        if (strideHit || intervalHit) {
            tokensSinceLastCheck = 0
            lastCheckMs = nowMs
            return true
        }
        if (lastCheckMs == Long.MIN_VALUE) {
            lastCheckMs = nowMs
        }
        return false
    }

    fun reset() {
        tokensSinceLastCheck = 0
        lastCheckMs = Long.MIN_VALUE
    }

    companion object {
        const val DEFAULT_TOKEN_STRIDE: Int = 6
    }
}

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
    val visionGroundingBadge: String = "",
    val mushafPassageRef: String = "",
    val generatedImageRefs: List<String> = emptyList(),
    val generatedImageAspect: String = "1:1",
    val imageGenState: ImageGenerationUiState? = null,
    val harmonizedArabicText: String = "",
    val harmonizedArabicPresetWire: String = "",
    val harmonizedImageRevision: Int = 0,
    val officeArtifactPaths: List<String> = emptyList(),
    val interrupted: Boolean = false,
    val failureDetail: String = "",
    val hitContextCompaction: Boolean = false,
)

@Immutable
data class MemoryFeedbackEvent(
    val nonce: Long,
    val kind: MemoryMutationKind,
    val summary: String,
    val canUndo: Boolean = true,
)

@Immutable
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

@Immutable
data class PendingMcpPairDeepLink(
    val rawUri: String,
    val parsed: McpPairUri,
    val willOverwriteExisting: Boolean = false,
)

@Immutable
data class WaraqaOcrPreviewState(
    val extractedText: String,
    val badgeLabel: String,
    val lineCount: Int,
    val elapsedMs: Double,
    val backend: String = "",
    val sourceLabel: String = "Photo",
    val sourceImageRef: String = "",
    val exportingPdf: Boolean = false,
)

@Immutable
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
    val historyLoadErrorBanner: String = "",
    val trimmedOlderTurnsCount: Int = 0,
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
    val lscSearchHits: List<LscSearchHit> = emptyList(),
    val contextUsedTokens: Int = 0,
    val contextMaxTokens: Int = HarmonyPreferences.DEFAULT_MAX_CONTEXT,
    val showContextWarning: Boolean = false,
    val composerText: String = "",
    val composerExternalVersion: Long = 0L,
    val pendingAttachments: List<MediaAttachment> = emptyList(),
    val pendingDocuments: List<AttachedDocument> = emptyList(),
    val readingDocumentName: String? = null,
    val waraqaOcrRunning: Boolean = false,
    val waraqaOcrProgressLabel: String = "",
    val waraqaOcrPreview: WaraqaOcrPreviewState? = null,
    val reasoningEffort: String = ThinkingMode.THINK.wireEffort,
    val thinkingMode: ThinkingMode = ThinkingMode.THINK,
    val rsiPreset: RsiPreset = RsiPreset.OFF,
    val visionPreset: VisionPreset = VisionPreset.BALANCED,
    val hybridArabicVisionGrounding: Boolean = HarmonyPreferences.DEFAULT_HYBRID_ARABIC_VISION_GROUNDING,
    val selectedWaraqaOcrPack: WaraqaOcrPackChoice = WaraqaOcrPackChoice.TURATH_H96_PRO,
    val ocrUthmaniNormalizeEnabled: Boolean = HarmonyPreferences.DEFAULT_OCR_UTHMANI_NORMALIZE,
    val turathOcrPackInstalled: Boolean = false,
    val arabicTypographyHarmonizerEnabled: Boolean = HarmonyPreferences.DEFAULT_ARABIC_TYPOGRAPHY_HARMONIZER,
    val autoTashkeelMode: AutoTashkeelMode = HarmonyPreferences.DEFAULT_AUTO_TASHKEEL_MODE,
    val autoTashkeelPalette: TashkeelPaletteChoice = HarmonyPreferences.DEFAULT_AUTO_TASHKEEL_PALETTE,
    val tashkeelTtfInstalled: Boolean = false,
    val tashkeelWoff2Installed: Boolean = false,
    val tashkeelBusy: Boolean = false,
    val tashkeelStatusMessage: String = "",
    val mingPromptEnhanceEnabled: Boolean = HarmonyPreferences.DEFAULT_MING_PROMPT_ENHANCE,
    val imageTransparentRgbaEnabled: Boolean = HarmonyPreferences.DEFAULT_IMAGE_TRANSPARENT_RGBA,
    val flux2SnapbackLockEnabled: Boolean = HarmonyPreferences.DEFAULT_FLUX2_SNAPBACK_LOCK,
    val flux2FacefixEnabled: Boolean = HarmonyPreferences.DEFAULT_FLUX2_FACEFIX,
    val flux2Stream2SlotEnabled: Boolean = HarmonyPreferences.DEFAULT_FLUX2_STREAM_2SLOT,
    val flux2VaeTiledBpbEnabled: Boolean = HarmonyPreferences.DEFAULT_FLUX2_VAE_TILED_BPB,
    val flux2VaeTilePx: Int = HarmonyPreferences.DEFAULT_FLUX2_VAE_TILE_PX,
    val flux2DiffDiffusionEnabled: Boolean = HarmonyPreferences.DEFAULT_FLUX2_DIFF_DIFFUSION,
    val flux2Taef2PreviewEnabled: Boolean = HarmonyPreferences.DEFAULT_FLUX2_TAEF2_PREVIEW,
    val flux2Taef2Installed: Boolean = false,
    val flux2UpscalerChoice: ImageUpscalerModelChoice = HarmonyPreferences.DEFAULT_FLUX2_UPSCALER_CHOICE,
    val flux2UpscalerInstalled: Boolean = false,
    val flux2AutoUpscale4xEnabled: Boolean = HarmonyPreferences.DEFAULT_FLUX2_AUTO_UPSCALE_4X,
    val upscalingImageRef: String? = null,
    val visionFreedNotice: Boolean = false,
    val pendingPhotoQaShortcut: Boolean = false,
    val isGenerating: Boolean = false,
    val lastTtftMs: Long? = null,
    val lastCompletedImageGenNonce: Long = 0L,
    val catalog: List<ModelArtifact> = ModelCatalog.defaultArtifacts,
    val activeCorePackSpec: com.harmony.qwen4.models.HarmonyCorePackSpec? = com.harmony.qwen4.models.HarmonyPackCatalog.V50_CORE_PACK,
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
    val pausedResumableDownloads: List<String> = emptyList(),
    val wifiOnlyDownloads: Boolean = true,
    val onboardingEngram: EngramChoice = EngramChoice.Q4_FAST,
    val onboardingIncludeDflash2: Boolean = true,
    val onboardingIncludeVision: Boolean = true,
    // v3.0.1: Lazy on-demand 16.05 GiB Image Studio (Day-1 onboarding downloads core ~23.4 GiB only!)
    val onboardingIncludeImagePack: Boolean = false,
    val selectedImagePackId: String = HarmonyPreferences.DEFAULT_IMAGE_PACK_ID,
    val installedImagePackIds: Set<String> = emptySet(),
    val installedImagePackName: String? = null,
    val activeImagePackLicense: String = ImageModelCatalog.defaultOfficialPack().licenseSpdx,
    val onboardingBundleFiles: List<String> = emptyList(),
    val onboardingAutoStartPending: Boolean = false,
    val manifestNotice: String? = null,
    val importBanner: String? = null,
    val verifyBanner: String? = null,
    val port: Int = HarmonyPreferences.DEFAULT_PORT,
    val localApiServerEnabled: Boolean = HarmonyPreferences.DEFAULT_LOCAL_API_SERVER_ENABLED,
    val lanEnabled: Boolean = false,
    val apiKey: String = "",
    val apiHubKeepAwake: Boolean = HarmonyPreferences.DEFAULT_API_HUB_KEEP_AWAKE,
    val localLanIpv4: String = "",
    val siliconSanityResult: SiliconSanityResult? = null,
    val siliconSanityRunning: Boolean = false,
    val siliconSanityBanner: String = "",
    val currentThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val isImageHandoffActive: Boolean = false,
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
    val persistedSafReadUris: Set<String> = emptySet(),
    val customImportProgress: String? = null,
    val disclaimerAccepted: Boolean = false,
    val ignoringBatteryOpt: Boolean = false,
    val oemGuide: OemBackgroundGuidance.Guide = OemBackgroundGuidance.forManufacturer(),
    val flagCount: Int = 0,
    val activeArtifact: WebArtifact? = null,
    val showLiveVoice: Boolean = false,
    val liveVoiceInitialHifzMode: Boolean = false,
    val hifzInitialPassage: TilawaPassage? = null,
    val lastMushafPassage: TilawaPassage? = null,
    val showLiveBrowserCua: Boolean = false,
    val liveBrowserInitialGoal: String = "",
    val liveBrowserAutoStartVoice: Boolean = false,
    // On-device Self-Improving Memory & Rules + Temporary/Incognito Chat
    val memoryEnabled: Boolean = HarmonyPreferences.DEFAULT_MEMORY_ENABLED,
    val memoryAutoLearn: Boolean = HarmonyPreferences.DEFAULT_MEMORY_AUTO_LEARN,
    val isIncognito: Boolean = false,
    val activeMemorySnapshot: String = "",
    val memories: List<MemoryItem> = emptyList(),
    val memoryFeedback: MemoryFeedbackEvent? = null,
    // Streamable-HTTP MCP Client (connects to harmony_mcp; in-app @me McpLocalServer & AppFunctions dropped in v5.0)
    val mcpServers: List<McpServerConfig> = emptyList(),
    val mcpBusyServerId: String? = null,
    val pendingMcpApproval: McpToolApprovalRequest? = null,
    val pendingMcpElicitation: McpElicitationRequest? = null,
    val pendingMcpTofuMismatch: McpTofuVerificationResult? = null,
    val pendingMcpPairDeepLink: PendingMcpPairDeepLink? = null,
    val navigateToChatNonce: Long = 0L,
    val mcpLanDiscoveredServices: List<DiscoveredMcpLanService> = emptyList(),
    val mcpLanScanning: Boolean = false,
    val mcpLanStatusMessage: String = "",
    val pcControlStates: Map<String, PcControlLiveState> = emptyMap(),
    // Play-Compliant Parallel Multi-Agent Control Plane & Multi-Tab WebView CUA
    val multiAgentSnapshot: MultiAgentUiSnapshot = MultiAgentUiSnapshot(),
    val agentRestartRecoveryEnabled: Boolean = AgentRecoverySettings.DEFAULT_AGENT_RESTART_RECOVERY,
    // Zero-Permission SAF Local Workspace state
    val safWorkspace: SafWorkspaceInfo = SafWorkspaceInfo(),
    val canUndoWorkspaceEdit: Boolean = false,
    val lastWorkspaceUndoSummary: String = "",
    // Day-One Offline Creative Studio (Slide -> Editable PPTX & Picture -> Live Code)
    val creativeStudio: CreativeStudioUiState = CreativeStudioUiState(),
    // Harmony v5.0 Clean-License Offline Bilingual Voice (Cohere 2.0 Nano + Android Native Offline TTS + Smart Turn v3.2 + Tilawa v3.2.0)
    val neuralVoiceTtsEnabled: Boolean = HarmonyPreferences.DEFAULT_NEURAL_VOICE_TTS_ENABLED,
    val audioAsrPackInstalled: Boolean = false,
    val cohereAsrPackInstalled: Boolean = false,
    val tinyAsrPackInstalled: Boolean = false,
    val preferredAsrEngine: OfflineAsrEnginePreference = HarmonyPreferences.DEFAULT_PREFERRED_ASR_ENGINE,
    val asrWordTimestampsEnabled: Boolean = HarmonyPreferences.DEFAULT_ASR_WORD_TIMESTAMPS,
    val asrHotwordPreset: AsrHotwordPreset = HarmonyPreferences.DEFAULT_ASR_HOTWORD_PRESET,
    val asrCustomHotwords: String = "",
    val audioTtsPackInstalled: Boolean = true,
    val audioSmartTurnInstalled: Boolean = false,
    val audioTilawaPackInstalled: Boolean = false,
    val tilawaMemoryTrimNonce: Long = 0L,
    val audioNativeEngineLoaded: Boolean = false,
    val isTranscribingAudioNote: Boolean = false,
    val audioNoteVerbatimMode: Boolean = false,
    val activeVoiceNoteTranscript: ImportedAudioNoteResult? = null,
    val voiceNoteSearchQuery: String = "",
    val voiceNoteSelectedTimestampMs: Long? = null,
    val pendingCrossDeviceConfirmation: PendingCrossDeviceConfirmation? = null,
    // v5.0 Full-Duplex Barge-In + Offline TTS + Local LSC (OpenRAIL-M Supertonic-3 removed)
    val ttsVoiceQualityMode: TtsVoiceQualityMode = TtsVoiceQualityMode.CONVERSATIONAL_10,
    val neuralVoicePreset: NeuralVoicePreset = NeuralVoicePreset.DEFAULT,
    val fullDuplexMicConsentAccepted: Boolean = false,
    val recordAudioPermissionRequested: Boolean = false,
    val postNotificationsPermissionRequested: Boolean = false,
    val mediaFriendlyMicMode: Boolean = false,
    val fullDuplexSnapshot: FullDuplexSnapshot = FullDuplexSnapshot(),
    // v5.0 Engine Intelligence (SQLite FTS5 MemoryRepository kept; duplicate UserNotes & Reflex removed)
    val v8AutoEffortEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_AUTO_EFFORT,
    val v8NoiseGateEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_NOISE_GATE,
    // v4.1 Developer Options Controls & Diagnostics (strictly inside Developer Options)
    val moeCacheMode: MoeCacheMode = HarmonyPreferences.DEFAULT_MOE_CACHE_MODE,
    val aceColdMissSkipEnabled: Boolean = HarmonyPreferences.DEFAULT_ACE_COLD_MISS_SKIP,
    val aceGspVerified: Boolean = false,
    val aceGspStatusReason: String = "missing",
    val voiceHexagonNpuOffloadEnabled: Boolean = HarmonyPreferences.DEFAULT_VOICE_HEXAGON_NPU_OFFLOAD,
    val audioNpuHmxSupported: Boolean = false,
    val audioBackendName: String = "",
    val voiceNpuStatus: VoiceNpuStatus = VoiceNpuStatus.AUTO_CPU_FALLBACK,
    // v4.2 Developer Options Controls: HorizonKV v0.5.1 + Ephemeral KV AEAD + [q4:perf] + Android 16 16KB Check
    val horizonKvRefreshMode: HorizonKvRefreshMode = HarmonyPreferences.DEFAULT_HORIZON_KV_REFRESH_MODE,
    val kvAeadEncryptionEnabled: Boolean = HarmonyPreferences.DEFAULT_KV_AEAD_ENCRYPTION,
    val strictFastPathEnabled: Boolean = HarmonyPreferences.DEFAULT_STRICT_FASTPATH,
    val kvAeadTelemetry: KvAeadShredTelemetry = KvAeadShredTelemetry(),
    val runtimeCompliance: Android16RuntimeComplianceSnapshot? = null,
    // v4.1 Wave-D2 Pocket-Agent Compose UX state (prompt queue, background drawer badges, session auto-approve, quote)
    val queuedPrompts: List<QueuedPromptItem> = emptyList(),
    val generatingConversationId: String? = null,
    val unreadConversationIds: Set<String> = emptySet(),
    val needsActionConversationIds: Set<String> = emptySet(),
    val sessionAutoApprovedTools: List<SessionAutoApproveGrant> = emptyList(),
    val pendingQuotedReply: QuotedMessageDraft? = null,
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

internal data class PendingMcpApprovalEntry(
    val request: McpToolApprovalRequest,
    val deferred: CompletableDeferred<McpApprovalChoice>,
)

internal data class PendingMcpElicitationEntry(
    val request: McpElicitationRequest,
    val deferred: CompletableDeferred<McpElicitationResponse>,
)

internal data class PendingEphemeralBatch(
    val jobId: String,
    val messageId: String,
    val aspectRatio: String,
    val resultDeferred: CompletableDeferred<Intent>,
    val onProgress: (step: Int, totalSteps: Int, rgb: ByteArray?, w: Int, h: Int) -> Unit,
    val isUpscaleOnly: Boolean = false,
)

internal fun ChatMessage.toStoredMessage(convId: String, seq: Int): StoredMessage = StoredMessage(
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
    recalledContext = buildPersistedRecalledContextWithVideoGrounding(recalledContext, attachments),
    generatedImageRefs = generatedImageRefs,
    generatedImageAspect = generatedImageAspect,
    harmonizedArabicText = harmonizedArabicText,
    harmonizedArabicPresetWire = harmonizedArabicPresetWire,
    officeArtifactPaths = officeArtifactPaths,
    interrupted = interrupted,
)

internal fun StoredMessage.toChatMessage(): ChatMessage = ChatMessage(
    id = id,
    seq = seq,
    role = role,
    content = content,
    reasoning = reasoning,
    thinkingMs = thinkingMs,
    hasAnswerStarted = content.isNotBlank() || generatedImageRefs.isNotEmpty() || officeArtifactPaths.isNotEmpty(),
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
    generatedImageRefs = generatedImageRefs,
    generatedImageAspect = generatedImageAspect,
    harmonizedArabicText = harmonizedArabicText,
    harmonizedArabicPresetWire = harmonizedArabicPresetWire,
    officeArtifactPaths = officeArtifactPaths,
    interrupted = interrupted,
)
