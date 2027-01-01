// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.Application
import android.app.LocaleManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.LocaleList
import android.os.PowerManager
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.harmony.app.cua.SideloadCuaBackend
import com.harmony.app.cua.SideloadCuaController
import com.harmony.app.cua.SideloadCuaUiState
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.MainActivity
import com.harmony.qwen4.R
import com.harmony.qwen4.appfunctions.HarmonyAppFunctionId
import com.harmony.qwen4.appfunctions.HarmonyAppFunctionResult
import com.harmony.qwen4.appfunctions.HarmonyAppFunctionsService
import com.harmony.qwen4.agent.AgentPauseReason
import com.harmony.qwen4.agent.AgentRecoverySettings
import com.harmony.qwen4.agent.AndroidSandboxedWebViewDriver
import com.harmony.qwen4.agent.BatteryAndShutdownCheckpointGuard
import com.harmony.qwen4.agent.CrossDeviceWorkflowEngine
import com.harmony.qwen4.agent.CrossDeviceWorkflowExecutors
import com.harmony.qwen4.agent.CrossDeviceWorkflowTemplate
import com.harmony.qwen4.agent.CuaExecutionMode
import com.harmony.qwen4.agent.MultiAgentUiSnapshot
import com.harmony.qwen4.agent.ParallelAgentOrchestrator
import com.harmony.qwen4.agent.PendingCrossDeviceConfirmation
import com.harmony.qwen4.agent.PrivacyControlledAgentStateStore
import com.harmony.qwen4.agent.SqliteAgentDatabase
import com.harmony.qwen4.agent.TaskCapabilityEnvelope
import com.harmony.qwen4.agent.TaskRiskTier
import com.harmony.qwen4.agent.WebViewCuaSecurity
import com.harmony.qwen4.agent.WebViewCuaWorker
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelFontFormat
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.arabic.TashkeelKitabPreDiacritizer
import com.harmony.qwen4.arabic.TashkeelPaletteChoice
import com.harmony.qwen4.arabic.TashkeelRenderState
import com.harmony.qwen4.data.AndroidFullDuplexAudioDriver
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AgentStepStatus
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.ArabicTextOverlayCompositor
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ContentSafetyFilter
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.ConversationMarkdownExport
import com.harmony.qwen4.data.ConversationMarkdownExporter
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.DiagnosticReportBuilder
import com.harmony.qwen4.data.DiagnosticsReportBuilder
import com.harmony.qwen4.data.DiagnosticsSnapshot
import com.harmony.qwen4.data.DocumentChunk
import com.harmony.qwen4.data.DocumentChunker
import com.harmony.qwen4.data.DocumentContextFit
import com.harmony.qwen4.data.DocumentContextFitAdvice
import com.harmony.qwen4.data.DocumentKind
import com.harmony.qwen4.data.DocumentPromptComposer
import com.harmony.qwen4.data.DocumentReader
import com.harmony.qwen4.data.ExportableChatTurn
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.FullDuplexSnapshot
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.InMemoryDocumentChunkIndex
import com.harmony.qwen4.data.LocalLscFusedSearch
import com.harmony.qwen4.data.LscSearchHit
import com.harmony.qwen4.data.LscSourceKind
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryExtractor
import com.harmony.qwen4.data.MemoryItem
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.MemoryPromptComposer
import com.harmony.qwen4.data.MemoryRepository
import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.NeuralVoicePreset
import com.harmony.qwen4.data.ImportedAudioNoteResult
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.Personalization
import com.harmony.qwen4.data.QuranQuoteGuard
import com.harmony.qwen4.data.RepetitionLoopBreaker
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.RsiPreset
import com.harmony.qwen4.data.SafPathSecurity
import com.harmony.qwen4.data.AttachmentCacheKey
import com.harmony.qwen4.data.PrewarmResult
import com.harmony.qwen4.data.PrewarmedAttachmentPayload
import com.harmony.qwen4.data.LocalApiServerConfig
import com.harmony.qwen4.data.SafWorkspaceInfo
import com.harmony.qwen4.data.SafWorkspaceStore
import com.harmony.qwen4.data.SafeAndroidIntents
import com.harmony.qwen4.data.SafeIntentResult
import com.harmony.qwen4.data.SecureKeyVault
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.SpeculativeAttachmentPrewarmer
import com.harmony.qwen4.data.LocalScrubbingNotesStore
import com.harmony.qwen4.data.Supertonic3StepMode
import com.harmony.qwen4.data.TtsVoiceQualityMode
import com.harmony.qwen4.data.UserNoteEntry
import com.harmony.qwen4.data.UserNotesClient
import com.harmony.qwen4.data.StoredMessage
import com.harmony.qwen4.data.StreamingThinkTracker
import com.harmony.qwen4.data.ThemeMode
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.ToolCallRecord
import com.harmony.qwen4.data.TypingPrewarmController
import com.harmony.qwen4.data.TypingPrewarmPolicy
import com.harmony.qwen4.data.TypingPrewarmSnapshot
import com.harmony.qwen4.data.TypingStartPrefixPrewarmPolicy
import com.harmony.qwen4.data.TypingStartPrefixPrewarmer
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.VitCritiqueOutcome
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AceGspVerifier
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.Android16RuntimeComplianceProbe
import com.harmony.qwen4.engine.Android16RuntimeComplianceSnapshot
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.DspSkelExtractor
import com.harmony.qwen4.engine.EngineCapabilities
import com.harmony.qwen4.engine.EngineRebindPolicy
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.FastRpcProbeResult
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HarmonyNative
import com.harmony.qwen4.engine.HarmonyQuickTileService
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.engine.HardwareCompatibilityReport
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.HtpLifecycleGuardService
import com.harmony.qwen4.engine.ImageHandoffPhase
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.NpuTenant
import com.harmony.qwen4.engine.ElasticTrimLevel
import com.harmony.qwen4.engine.KvAeadSessionCryptoShredder
import com.harmony.qwen4.engine.KvAeadShredTelemetry
import com.harmony.qwen4.engine.LiveMemorySnapshot
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.engine.MemoryPressureController
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.OemBackgroundGuidance
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.SiliconSanityCheck
import com.harmony.qwen4.engine.SiliconSanityResult
import com.harmony.qwen4.engine.SiliconSanityStore
import com.harmony.qwen4.engine.ThermalTelemetryCache
import com.harmony.qwen4.engine.VoiceNpuStatus
import com.harmony.qwen4.engine.VoiceNpuStatusResolver
import com.harmony.qwen4.engine.VoiceLeaseDecision
import com.harmony.qwen4.engine.VoiceTurnPhase
import com.harmony.qwen4.image.ArabicPromptTypographyParser
import com.harmony.qwen4.image.ArabicTypographyHarmonizer
import com.harmony.qwen4.image.ArabicTypographyOptions
import com.harmony.qwen4.image.ArabicTypographyPreset
import com.harmony.qwen4.image.ImageEtaStage
import com.harmony.qwen4.image.ImageTimingEstimator
import com.harmony.qwen4.image.ImageTimingKey
import com.harmony.qwen4.image.RgbPreviewPixelDecoder
import com.harmony.qwen4.mcp.DiscoveredMcpLanService
import com.harmony.qwen4.mcp.HarmonyMcpToolHost
import com.harmony.qwen4.mcp.KeyVaultMcpSecretStorage
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpAuditLogger
import com.harmony.qwen4.mcp.McpAuthMode
import com.harmony.qwen4.mcp.McpCimdClientMetadata
import com.harmony.qwen4.mcp.McpConfigImportResult
import com.harmony.qwen4.mcp.McpConfigImporter
import com.harmony.qwen4.mcp.McpContentBlock
import com.harmony.qwen4.mcp.McpCustomTabsLauncher
import com.harmony.qwen4.mcp.McpDevicePresetKind
import com.harmony.qwen4.mcp.McpElicitationAction
import com.harmony.qwen4.mcp.McpElicitationRequest
import com.harmony.qwen4.mcp.McpElicitationResponse
import com.harmony.qwen4.mcp.McpLanMdnsDiscovery
import com.harmony.qwen4.mcp.McpLocalHttpServer
import com.harmony.qwen4.mcp.McpLocalServerHandler
import com.harmony.qwen4.mcp.McpNetworkSecurityGuard
import com.harmony.qwen4.mcp.McpOAuthPkceClient
import com.harmony.qwen4.mcp.McpPairUri
import com.harmony.qwen4.mcp.McpPairUriParser
import com.harmony.qwen4.mcp.McpPcControlClient
import com.harmony.qwen4.mcp.McpPolicyProfile
import com.harmony.qwen4.mcp.McpRiskTier
import com.harmony.qwen4.mcp.McpServerConfig
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpStreamableHttpClient
import com.harmony.qwen4.mcp.McpTofuTlsMismatchException
import com.harmony.qwen4.mcp.McpTofuTlsPinStore
import com.harmony.qwen4.mcp.McpTofuVerificationResult
import com.harmony.qwen4.mcp.McpToolApprovalRequest
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.mcp.McpToolCallResult
import com.harmony.qwen4.mcp.PcControlLiveState
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.DownloadProgressBus
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ImageModelPack
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelDownloadWorker
import com.harmony.qwen4.models.ModelFingerprintCache
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.PrefixCacheSummary
import com.harmony.qwen4.models.Q4pcCacheManager
import com.harmony.qwen4.models.SafZeroCopyByomMount
import com.harmony.qwen4.models.StorageSummary
import com.harmony.qwen4.ocr.WaraqaOcrPackChoice
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.ocr.OkHttpQuranTajweedClient
import com.harmony.qwen4.ocr.OkHttpQuranVerifyClient
import com.harmony.qwen4.ocr.QuranMushafPipeline
import com.harmony.qwen4.ocr.QuranTajweedEndpointClient
import com.harmony.qwen4.ocr.QuranVerifyEndpointClient
import com.harmony.qwen4.ocr.QuranVerifyStatus
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.ocr.WaraqaPageResult
import com.harmony.qwen4.ocr.WaraqaVisionGrounder
import com.harmony.qwen4.reflex.ReflexNativeEngine
import com.harmony.qwen4.service.HarmonyApprovalNotificationBus
import com.harmony.qwen4.service.HarmonyImageService
import com.harmony.qwen4.service.HarmonyNotificationCenter
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import com.harmony.qwen4.studio.AssetGateOutcome
import com.harmony.qwen4.studio.AssetObjectFit
import com.harmony.qwen4.studio.MaterialRasterRegion
import com.harmony.qwen4.studio.NativePptxCompiler
import com.harmony.qwen4.arabic.ArabicProsodyToolset
import com.harmony.qwen4.office.OfficeDocumentToolset
import com.harmony.qwen4.office.OfficeFormat
import com.harmony.qwen4.studio.GeneratedWebCodePayload
import com.harmony.qwen4.studio.PictureToCodeEngine
import com.harmony.qwen4.studio.PictureToCodePath
import com.harmony.qwen4.studio.PixelRect
import com.harmony.qwen4.studio.PreImplementationAnalysis
import com.harmony.qwen4.studio.PreviewViewportPreset
import com.harmony.qwen4.studio.SlideToPptxEngine
import com.harmony.qwen4.studio.UiAssetCropper
import com.harmony.qwen4.studio.WebProjectZipExporter
import com.harmony.qwen4.video.ActiveVideoHandle
import com.harmony.qwen4.video.AudioVisualVideoAnalyzer
import com.harmony.qwen4.video.VideoAudioTrackTranscriber
import com.harmony.qwen4.video.VideoTimelineFormatter
import com.harmony.qwen4.video.VideoZoomToolset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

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
    val selectedWaraqaOcrPack: WaraqaOcrPackChoice = WaraqaOcrPackChoice.DAY_ONE_V1,
    val ocrUthmaniNormalizeEnabled: Boolean = HarmonyPreferences.DEFAULT_OCR_UTHMANI_NORMALIZE,
    val turathOcrPackInstalled: Boolean = false,
    val reflexModelInstalled: Boolean = false,
    val reflexModelFilename: String = "",
    val sideloadCuaState: SideloadCuaUiState = SideloadCuaUiState(),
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
    val visionFreedNotice: Boolean = false,
    val pendingPhotoQaShortcut: Boolean = false,
    val isGenerating: Boolean = false,
    val lastTtftMs: Long? = null,
    val lastCompletedImageGenNonce: Long = 0L,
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
    // On-device Self-Improving Memory & Rules + Temporary/Incognito Chat
    val memoryEnabled: Boolean = HarmonyPreferences.DEFAULT_MEMORY_ENABLED,
    val memoryAutoLearn: Boolean = HarmonyPreferences.DEFAULT_MEMORY_AUTO_LEARN,
    val isIncognito: Boolean = false,
    val activeMemorySnapshot: String = "",
    val memories: List<MemoryItem> = emptyList(),
    val memoryFeedback: MemoryFeedbackEvent? = null,
    // Bidirectional Streamable-HTTP MCP (Client + Local /mcp Server)
    val mcpServers: List<McpServerConfig> = emptyList(),
    val mcpLocalServerRunning: Boolean = false,
    val mcpLocalServerPort: Int = HarmonyPreferences.DEFAULT_MCP_SERVER_PORT,
    val mcpBusyServerId: String? = null,
    val pendingMcpApproval: McpToolApprovalRequest? = null,
    val pendingMcpElicitation: McpElicitationRequest? = null,
    val pendingMcpTofuMismatch: McpTofuVerificationResult? = null,
    val pendingMcpPairDeepLink: PendingMcpPairDeepLink? = null,
    val navigateToChatNonce: Long = 0L,
    val appFunctionsEnabled: Boolean = HarmonyPreferences.DEFAULT_APP_FUNCTIONS_ENABLED,
    val mcpLanDiscoveredServices: List<DiscoveredMcpLanService> = emptyList(),
    val mcpLanScanning: Boolean = false,
    val mcpLanStatusMessage: String = "",
    val pcControlStates: Map<String, PcControlLiveState> = emptyMap(),
    // Play-Compliant Parallel Multi-Agent Control Plane & Multi-Tab WebView CUA
    val multiAgentSnapshot: MultiAgentUiSnapshot = MultiAgentUiSnapshot(),
    val agentRestartRecoveryEnabled: Boolean = AgentRecoverySettings.DEFAULT_AGENT_RESTART_RECOVERY,
    // Zero-Permission SAF Local Workspace + Tier-0 Reflex Engine state
    val safWorkspace: SafWorkspaceInfo = SafWorkspaceInfo(),
    val canUndoWorkspaceEdit: Boolean = false,
    val lastWorkspaceUndoSummary: String = "",
    val reflexEngineReady: Boolean = false,
    // Day-One Offline Creative Studio (Slide -> Editable PPTX & Picture -> Live Code)
    val creativeStudio: CreativeStudioUiState = CreativeStudioUiState(),
    // Wave v2.2 / v3.0 Offline Bilingual Audio (Cohere Transcribe 2.0 Nano + SILMA TTS) & Cross-Device Workflows
    val neuralVoiceTtsEnabled: Boolean = HarmonyPreferences.DEFAULT_NEURAL_VOICE_TTS_ENABLED,
    val audioAsrPackInstalled: Boolean = false,
    val audioTtsPackInstalled: Boolean = false,
    val audioSmartTurnInstalled: Boolean = false,
    val audioNativeEngineLoaded: Boolean = false,
    val isTranscribingAudioNote: Boolean = false,
    val audioNoteVerbatimMode: Boolean = false,
    val activeVoiceNoteTranscript: ImportedAudioNoteResult? = null,
    val voiceNoteSearchQuery: String = "",
    val voiceNoteSelectedTimestampMs: Long? = null,
    val pendingCrossDeviceConfirmation: PendingCrossDeviceConfirmation? = null,
    // v3.0 Full-Duplex Barge-In + Clause-Streamed Neural TTS + Local LSC
    val ttsVoiceQualityMode: TtsVoiceQualityMode = TtsVoiceQualityMode.CONVERSATIONAL_10,
    val supertonic3Steps: Int = HarmonyPreferences.DEFAULT_SUPERTONIC3_STEPS,
    val neuralVoicePreset: NeuralVoicePreset = NeuralVoicePreset.DEFAULT,
    val fullDuplexMicConsentAccepted: Boolean = false,
    val recordAudioPermissionRequested: Boolean = false,
    val postNotificationsPermissionRequested: Boolean = false,
    val mediaFriendlyMicMode: Boolean = false,
    val fullDuplexSnapshot: FullDuplexSnapshot = FullDuplexSnapshot(),
    // v4.0.0 (V8) Engine Intelligence, Fastpath & Editable Personal Notes
    val v8ReflexFastpathEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_REFLEX_FASTPATH,
    val v8AutoEffortEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_AUTO_EFFORT,
    val v8NoiseGateEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_NOISE_GATE,
    val v8NotesDbEnabled: Boolean = HarmonyPreferences.DEFAULT_V8_NOTES_DB,
    val userNotes: List<UserNoteEntry> = emptyList(),
    val userNotesSearchQuery: String = "",
    val userNotesFromEngine: Boolean = false,
    val userNotesLoading: Boolean = false,
    val userNotesError: String = "",
    val showUserNotesSheet: Boolean = false,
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

class HarmonyViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val prefs = HarmonyPreferences(appContext)
    private val keyVault = SecureKeyVault(appContext)
    private val mcpServerStore = McpServerStore(appContext, keyVault)
    private val mcpTofuPinStore = McpTofuTlsPinStore(KeyVaultMcpSecretStorage(keyVault))
    private val mcpAuditLogger = McpAuditLogger(File(appContext.filesDir, McpAuditLogger.AUDIT_FILENAME))
    private val mcpHttpClient = McpStreamableHttpClient(tofuPinStore = mcpTofuPinStore)
    private val mcpOAuthClient = McpOAuthPkceClient(tofuPinStore = mcpTofuPinStore)
    private val mcpPcControlClientLazy = lazy {
        McpPcControlClient(tofuPinStore = mcpTofuPinStore)
    }
    private val mcpPcControlClient: McpPcControlClient
        get() = mcpPcControlClientLazy.value
    private val mcpLanDiscoveryLazy = lazy { McpLanMdnsDiscovery(appContext) }
    private val mcpLanDiscovery: McpLanMdnsDiscovery
        get() = mcpLanDiscoveryLazy.value
    private val pcControlCalls = java.util.concurrent.ConcurrentHashMap<String, okhttp3.Call>()
    private val mcpToolBridge = McpToolBridge(
        store = mcpServerStore,
        client = mcpHttpClient,
        oauthClient = mcpOAuthClient,
        auditLogger = mcpAuditLogger,
        outputSpillStoreProvider = { if (incognitoActiveFlag.get()) incognitoDocIndex else historyStore },
    )
    private val incognitoActiveFlag = java.util.concurrent.atomic.AtomicBoolean(false)
    private val recoveryCheckpointFile = File(appContext.filesDir, AgentRecoverySettings.RECOVERY_CHECKPOINT_FILENAME)
    private val agentDb = SqliteAgentDatabase(appContext)
    private val privacyAgentStore = PrivacyControlledAgentStateStore(
        persistentStore = agentDb,
        initialRecoveryEnabled = prefs.agentRestartRecoveryEnabled,
        isIncognitoProvider = { incognitoActiveFlag.get() },
        recoveryCheckpointFile = recoveryCheckpointFile,
    )
    private val safWorkspaceStore = SafWorkspaceStore(appContext)
    private val agentWorkspaceUndoStore = com.harmony.qwen4.data.AgentWorkspaceUndoStore.defaultForContext(appContext)
    private fun officeWorkspaceDir(isIncognito: Boolean): File =
        File(appContext.cacheDir, if (isIncognito) "exports/incognito_office" else "exports/office").apply { mkdirs() }
    private fun clearIncognitoOfficeWorkspace() {
        runCatching { File(appContext.cacheDir, "exports/incognito_office").deleteRecursively() }
    }
    private val reflexEngine = ReflexNativeEngine()
    private val modelFingerprintCache: ModelFingerprintCache by lazy {
        ModelFingerprintCache(File(appContext.filesDir, "model_sha256_cache.json"))
    }
    private val imageTimingEstimator: ImageTimingEstimator by lazy {
        ImageTimingEstimator(File(appContext.filesDir, "image_timing_profiles.json"))
    }
    private val memoryPressureController = MemoryPressureController(
        scope = viewModelScope,
        onExecuteElasticTrim = { level, _ ->
            executeElasticTrim(level)
        },
    )
    private val webViewCuaWorker = WebViewCuaWorker(AndroidSandboxedWebViewDriver(appContext))
    private val parallelOrchestrator = ParallelAgentOrchestrator(
        store = privacyAgentStore,
        mcpToolBridge = mcpToolBridge,
        webViewWorker = webViewCuaWorker,
        reflexEngine = reflexEngine,
        initialRecoveryEnabled = prefs.agentRestartRecoveryEnabled,
        isIncognitoProvider = { incognitoActiveFlag.get() },
        recoveryCheckpointFile = recoveryCheckpointFile,
    )
    private val batteryShutdownGuard = BatteryAndShutdownCheckpointGuard(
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
    private data class PendingMcpApprovalEntry(
        val request: McpToolApprovalRequest,
        val deferred: CompletableDeferred<McpApprovalChoice>,
    )

    private data class PendingMcpElicitationEntry(
        val request: McpElicitationRequest,
        val deferred: CompletableDeferred<McpElicitationResponse>,
    )

    private val mcpApprovalQueueLock = Any()
    private val pendingMcpApprovals = ArrayDeque<PendingMcpApprovalEntry>()
    private val mcpElicitationQueueLock = Any()
    private val pendingMcpElicitations = ArrayDeque<PendingMcpElicitationEntry>()
    private val mcpServerReconfigMutex = Mutex()
    private val ocrUthmaniMutex = Mutex()
    private val lastLiveStorageRefreshMs = AtomicLong(0L)
    private var mcpServerReconfigJob: Job? = null
    private val mcpServerStartOrRunning = AtomicBoolean(false)
    private val engineStartOrRunning = AtomicBoolean(false)
    private val userRequestedEngineStop = AtomicBoolean(false)
    private val engineBound = AtomicBoolean(false)
    private val engineRebindPolicy = EngineRebindPolicy()
    private var engineAutoRebindJob: Job? = null
    @Volatile
    private var boundEngineBinder: IBinder? = null
    private val chatSessionEpoch = AtomicLong(0L)
    private var pendingSendPrepJob: Job? = null
    private val userMutatedApiKey = AtomicBoolean(false)
    private val userMutatedCustomEndpointKey = AtomicBoolean(false)
    private val userMutatedMcpServers = AtomicBoolean(false)
    private val userMutatedSafWorkspace = AtomicBoolean(false)
    private var voiceNotePlaybackJob: Job? = null
    private val mcpLocalServerLazy = lazy {
        McpLocalHttpServer(
            handler = McpLocalServerHandler(
                host = buildLocalMcpToolHost(),
                bearerTokenProvider = { _ui.value.apiKey.ifEmpty { prefs.apiKey } },
                requireAuthProvider = { _ui.value.lanEnabled || _ui.value.localApiServerEnabled || isMcpBoundToLan() },
                lanExposureProvider = { (_ui.value.lanEnabled && _ui.value.localApiServerEnabled) || isMcpBoundToLan() },
                serverVersion = BuildConfig.VERSION_NAME,
                localControlConfirmCallback = { toolName, summary ->
                    val choice = requestMcpToolApproval(
                        McpToolApprovalRequest(
                            requestId = "local_${UUID.randomUUID().toString().take(8)}",
                            serverId = "local_mcp_server",
                            serverName = "Local /mcp Client",
                            toolName = toolName,
                            riskTier = McpRiskTier.STANDARD_WRITE,
                            policyProfile = McpPolicyProfile.BALANCED,
                            redactedArgsJson = JSONObject().put("summary", summary.take(240)).toString(),
                            description = "Incoming /mcp local phone-control request: $summary",
                        ),
                    )
                    choice == McpApprovalChoice.ALLOW_ONCE || choice == McpApprovalChoice.ALWAYS_ALLOW
                },
            ),
        )
    }
    private val mcpLocalServer: McpLocalHttpServer
        get() = mcpLocalServerLazy.value

    private fun isMcpBoundToLan(): Boolean =
        mcpLocalServerLazy.isInitialized() && mcpLocalServerLazy.value.isLanBound
    private val repo = ModelRepository(appContext)
    private val api = HarmonyApiClient()
    private val historyStore = ChatHistoryStore(appContext).apply {
        onConversationDeleted = { deletedConvId ->
            runCatching { Q4pcCacheManager.deleteConversationSnapshots(repo.stateCacheDir, deletedConvId) }
            runCatching { localLscSearch.deleteByConversationId(deletedConvId) }
        }
        onAllConversationsCleared = {
            runCatching { Q4pcCacheManager.clearAllSnapshots(repo.stateCacheDir) }
        }
    }
    private val memoryRepo = MemoryRepository(historyStore)
    private val incognitoDocIndex = InMemoryDocumentChunkIndex()
    private val kvAeadShredder = KvAeadSessionCryptoShredder()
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
    private val offlineAudioOrchestrator = OfflineAudioOrchestrator.createDefault(appContext).apply {
        setSupertonic3Steps(prefs.supertonic3Steps)
    }
    private val localLscSearch = LocalLscFusedSearch(File(appContext.noBackupFilesDir, "harmony_lsc.log"))
    private val fullDuplexDriver = AndroidFullDuplexAudioDriver(appContext)
    @Volatile
    private var activeFullDuplexTurnEpoch: Long = 0L
    private val activeFullDuplexTtsLease = AtomicReference<Pair<Long, VoiceLeaseDecision>?>(null)
    private var fullDuplexWarmupJob: Job? = null

    private fun completeActiveFullDuplexTtsLease(expectedEpoch: Long? = null) {
        val current = activeFullDuplexTtsLease.get() ?: return
        if (expectedEpoch != null && current.first != expectedEpoch) return
        if (activeFullDuplexTtsLease.compareAndSet(current, null)) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { leaseScheduler.completeVoicePhase(current.second) }
            }
        }
    }

    private val fullDuplexSession: FullDuplexVoiceSession = FullDuplexVoiceSession(
        playbackSink = fullDuplexDriver,
        audioHandleLease = offlineAudioOrchestrator,
        asrExecutor = { task ->
            viewModelScope.launch(Dispatchers.IO) {
                task()
            }
        },
        callbacks = object : FullDuplexTurnCallbacks {
            override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {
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
                        OfflineAudioOrchestrator.buildDurationAwareLangHint(
                            explicitLangHint = "auto",
                            isArabicUi = _ui.value.appLanguage == AppLanguage.ARABIC,
                            lastTurnWasArabic = heardArabic,
                            verbatim = false,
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
                    ttsController.enqueueSentence(clauseText)
                }
            }

            override fun onAssistantPlaybackDrained(epoch: Long) {
                completeActiveFullDuplexTtsLease(expectedEpoch = epoch)
            }
        },
    ).apply {
        setSpeechRate(prefs.ttsSpeechRate)
        setQualityMode(TtsVoiceQualityMode.fromWire(prefs.ttsVoiceQualityModeWire))
        setSupertonic3StepMode(Supertonic3StepMode.fromSteps(prefs.supertonic3Steps))
        setVoicePreset(NeuralVoicePreset.fromId(prefs.neuralVoicePresetId))
    }
    private val userNotesClient = UserNotesClient(
        fallbackStore = LocalScrubbingNotesStore(
            File(appContext.filesDir, UserNotesClient.FALLBACK_NOTES_FILENAME),
        ),
    )
    private val quranTajweedClient = OkHttpQuranTajweedClient()
    private val quranVerifyClient = OkHttpQuranVerifyClient()
    private val userNotesMutex = Mutex()
    private var userNotesSearchJob: Job? = null
    private val crossDeviceWorkflowEngine = CrossDeviceWorkflowEngine(parallelOrchestrator)
    private var neuralTtsJob: Job? = null
    private var typingPrewarmPrepJob: Job? = null
    private var typingColdWakeJob: Job? = null
    private var searchDebounceJob: Job? = null
    private var draftDebounceJob: Job? = null
    private var selectConversationJob: Job? = null
    @Volatile
    private var pendingSelectConversationId: String? = null
    private val isLoadingEarlierMessages = AtomicBoolean(false)
    private val loadEarlierMessagesToken = AtomicLong(0L)
    private var loadEarlierMessagesJob: Job? = null
    private var lastDeletedSnapshot: Triple<ConversationSummary, List<StoredMessage>, List<DocumentChunk>>? = null
    @Volatile
    private var installedReflexFile: File? = null
    private val activeTurnId = AtomicLong(0L)
    private val steerSupersededTurnIds: MutableSet<Long> = Collections.newSetFromMap(ConcurrentHashMap())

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
                hybridArabicVisionGrounding = prefs.hybridArabicVisionGrounding,
                selectedWaraqaOcrPack = WaraqaOcrPackChoice.fromWire(prefs.selectedWaraqaOcrPackWire),
                ocrUthmaniNormalizeEnabled = prefs.ocrUthmaniNormalizeEnabled,
                sideloadCuaState = SideloadCuaController.uiState.value,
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
                contextMaxTokens = prefs.maxContext,
                port = prefs.port,
                localApiServerEnabled = prefs.localApiServerEnabled,
                lanEnabled = prefs.lanEnabled,
                // Deferred to Dispatchers.IO in hydrateDeferredStartupState() so AndroidKeyStore
                // Binder IPCs and secondary SharedPreferences XML reads NEVER block Frame 1!
                apiKey = "",
                apiHubKeepAwake = prefs.apiHubKeepAwake,
                mcpServers = emptyList(),
                mcpLocalServerPort = prefs.mcpServerPort,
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
                reflexEngineReady = reflexEngine.isReady,
                agentRestartRecoveryEnabled = prefs.agentRestartRecoveryEnabled,
                neuralVoiceTtsEnabled = prefs.neuralVoiceTtsEnabled,
                audioNoteVerbatimMode = prefs.audioNoteVerbatimMode,
                ttsVoiceQualityMode = TtsVoiceQualityMode.fromWire(prefs.ttsVoiceQualityModeWire),
                supertonic3Steps = prefs.supertonic3Steps,
                neuralVoicePreset = NeuralVoicePreset.fromId(prefs.neuralVoicePresetId),
                fullDuplexMicConsentAccepted = prefs.fullDuplexMicConsentAccepted,
                recordAudioPermissionRequested = prefs.recordAudioPermissionRequested,
                postNotificationsPermissionRequested = prefs.postNotificationsPermissionRequested,
                mediaFriendlyMicMode = prefs.mediaFriendlyMicMode,
                appFunctionsEnabled = prefs.appFunctionsEnabled,
                v8ReflexFastpathEnabled = prefs.v8ReflexFastpathEnabled,
                v8AutoEffortEnabled = prefs.v8AutoEffortEnabled,
                v8NoiseGateEnabled = prefs.v8NoiseGateEnabled,
                v8NotesDbEnabled = prefs.v8NotesDbEnabled,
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
    private val _activeStreamingMessage = MutableStateFlow(ActiveStreamingMessageState())
    val activeStreamingMessage: StateFlow<ActiveStreamingMessageState> = _activeStreamingMessage.asStateFlow()

    private val _activeStreamingContent = MutableStateFlow("")
    val activeStreamingContent: StateFlow<String> = _activeStreamingContent.asStateFlow()

    private val _activeStreamingReasoning = MutableStateFlow("")
    val activeStreamingReasoning: StateFlow<String> = _activeStreamingReasoning.asStateFlow()

    private val _streamingContextUsedTokens = MutableStateFlow<Int?>(null)
    val streamingContextUsedTokens: StateFlow<Int?> = _streamingContextUsedTokens.asStateFlow()

    private val activeStreamingAssistantSeq = java.util.concurrent.atomic.AtomicInteger(-1)

    private fun clearActiveStreamingState() {
        _activeStreamingMessage.value = ActiveStreamingMessageState()
        _activeStreamingContent.value = ""
        _activeStreamingReasoning.value = ""
        _streamingContextUsedTokens.value = null
        activeStreamingAssistantSeq.set(-1)
    }

    private val _tashkeelRenderState = MutableStateFlow(
        TashkeelRenderState(
            mode = AutoTashkeelMode.fromWire(prefs.autoTashkeelModeWire),
            paletteChoice = TashkeelPaletteChoice.fromWire(prefs.autoTashkeelPaletteWire),
        ),
    )
    val tashkeelRenderState: StateFlow<TashkeelRenderState> = _tashkeelRenderState.asStateFlow()
    @Volatile
    private var effectiveDarkThemeForTashkeel: Boolean = true
    private val tashkeelRefreshSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private var tashkeelRefreshJob: Job? = null
    private val tashkeelComposeFontCache = ConcurrentHashMap<String, androidx.compose.ui.text.font.FontFamily>()

    private var streamJob: Job? = null
    private var pollJob: Job? = null
    private var startupHydrationJob: Job? = null
    private var siliconSanityJob: Job? = null
    private val imagePreviewDecoder = RgbPreviewPixelDecoder()
    private val imagePreviewSeq = AtomicLong(0L)
    private var imagePreviewDecodeJob: Job? = null
    private val siliconSanityStore = SiliconSanityStore(appContext)
    private val engineBuildId: String by lazy { SiliconSanityCheck.readEngineBuildId(appContext) }
    @Volatile
    private var autoSanityTriggeredThisSession: Boolean = false
    @Volatile
    private var autoSanityInFlight: Boolean = false
    private val attachmentPrewarmer = SpeculativeAttachmentPrewarmer(
        scope = viewModelScope,
        ioDispatcher = Dispatchers.IO,
        maxCacheEntries = SpeculativeAttachmentPrewarmer.DEFAULT_MAX_CACHE_ENTRIES,
    )
    // Keyed strictly by compact 64-char SHA-256 media digest (`buildOcrKeyForMediaRef(ref).keyHash`)
    // — NEVER raw base64 JPEG data URIs — and cleared on every Send / delete / reset.
    private val pendingAttachmentSourceUris = ConcurrentHashMap<String, String>()
    private val pendingDocSourceUris = ConcurrentHashMap<String, String>()
    // Session-scoped active video handles keyed by persisted user message ID (never populated for Incognito).
    private val sessionVideoHandlesByMessageId = ConcurrentHashMap<String, List<ActiveVideoHandle>>()
    private val preparingSendTurn = AtomicBoolean(false)

    private fun clearPendingAttachmentSourceTracking(
        clearAttachments: Boolean = true,
        clearDocuments: Boolean = true,
    ) {
        if (clearAttachments) pendingAttachmentSourceUris.clear()
        if (clearDocuments) pendingDocSourceUris.clear()
    }

    /**
     * Reads PowerManager / battery / thermal Binder state strictly on `Dispatchers.IO` right
     * before dispatching a debounced `/api/prewarm` call — ZERO Main-thread Binder IPC per keystroke!
     */
    private suspend fun isDeviceReadyForTypingPrewarmIo(): Boolean = withContext(Dispatchers.IO) {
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

    /**
     * Dedicated off-Main battery/thermal/interactive check for cold `:engine` typing-start
     * auto-wake (`[P0-1]`): evaluates hardware readiness without requiring `engineRunning && modelLoaded`.
     */
    private suspend fun isDeviceBatteryThermalReadyForColdWakeIo(): Boolean = withContext(Dispatchers.IO) {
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

    private val typingStartPrewarmer = TypingStartPrefixPrewarmer(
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

    private val prewarmController = TypingPrewarmController(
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
    private var creativeStudioJob: Job? = null

    @Volatile
    private var pinnedEditImageRef: String? = null

    private val androidLeaseExecutor = object : HardwareLeaseExecutor {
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
            val stageReasoningEffort = if (stageThinkingBudget == 0) {
                ThinkingMode.FAST.wireEffort
            } else {
                ThinkingMode.THINK.wireEffort
            }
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
            val effectiveFlux2Config = (firstJob.flux2StudioConfig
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
            applyReflexLeasePacing(HardwareLeaseState.RUNNING_EPHEMERAL, isVaePhase = false)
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
                applyReflexLeasePacing(HardwareLeaseState.IDLE, isVaePhase = false)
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
                    engineStartOrRunning.set(parsed.running || parsed.loadStage.isNotBlank())
                    if (!parsed.running && parsed.loadStage.isBlank()) {
                        unbindEngineServiceSafely()
                    }
                    // Mirror :engine NDGuard single-owner lease & thermal state into :app so Waraqa OCR
                    // and HtpLifecycleGuardService see live cross-process Hexagon ownership.
                    NdGuardNpuLease.shared.syncFromStateBroadcastJson(json)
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

    private val batteryShutdownReceiver = object : BroadcastReceiver() {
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
        // OCR-02 & GAP-A09: Wire selectable Waraqa OCR pack + Uthmani -> Imla'i normalization toggle
        WaraqaOcrService.setSelectedOcrPack(WaraqaOcrPackChoice.fromWire(prefs.selectedWaraqaOcrPackWire))
        WaraqaOcrService.setUthmaniNormalize(prefs.ocrUthmaniNormalizeEnabled)
        // AND-05: Register Android 16/17 Play-safe AppFunctions runtime executor honoring user toggle & all schema args
        HarmonyAppFunctionsService.registerRuntimeHost(enabledCheck = { prefs.appFunctionsEnabled }) { fnId, args, _ ->
            val host = buildLocalMcpToolHost()
            when (fnId) {
                HarmonyAppFunctionId.ASK_HARMONY -> {
                    val res = host.harmonyChat(
                        prompt = args.optString("prompt"),
                        systemPrompt = null,
                        reasoningEffort = args.optString("reasoning_effort", "").ifBlank { null },
                        maxTokens = if (args.has("max_tokens")) args.optInt("max_tokens") else null,
                    )
                    HarmonyAppFunctionResult(ok = !res.isError, functionId = fnId.wireId, outputText = res.combinedText)
                }
                HarmonyAppFunctionId.OCR_ARABIC_DOCUMENT -> {
                    val imgB64 = args.optString("image_base64")
                    val hasUthmaniOverride = args.has("uthmani_normalize")
                    val overrideUthmani = if (hasUthmaniOverride) {
                        args.optBoolean("uthmani_normalize", prefs.ocrUthmaniNormalizeEnabled)
                    } else {
                        prefs.ocrUthmaniNormalizeEnabled
                    }
                    ocrUthmaniMutex.withLock {
                        val prevUthmani = prefs.ocrUthmaniNormalizeEnabled
                        if (hasUthmaniOverride && overrideUthmani != prevUthmani) {
                            WaraqaOcrService.setUthmaniNormalize(overrideUthmani)
                        }
                        try {
                            if (args.optBoolean("export_searchable_pdf", false)) {
                                val res = host.phoneOcrSearchablePdf(imgB64, null)
                                HarmonyAppFunctionResult(ok = !res.isError, functionId = fnId.wireId, outputText = res.combinedText, structuredJson = res.structuredContentJson ?: "{}")
                            } else {
                                val res = host.harmonyOcrArabic(imgB64, args.optBoolean("auto_orient", true))
                                HarmonyAppFunctionResult(ok = !res.isError, functionId = fnId.wireId, outputText = res.combinedText, structuredJson = res.structuredContentJson ?: "{}")
                            }
                        } finally {
                            if (hasUthmaniOverride && overrideUthmani != prevUthmani) {
                                WaraqaOcrService.setUthmaniNormalize(prefs.ocrUthmaniNormalizeEnabled)
                            }
                        }
                    }
                }
                HarmonyAppFunctionId.GENERATE_IMAGE -> {
                    val reqRgba: Boolean? = if (args.has("transparent_rgba")) {
                        args.optBoolean("transparent_rgba", prefs.imageTransparentRgbaEnabled)
                    } else {
                        null
                    }
                    val res = host.harmonyGenerateImage(
                        prompt = args.optString("prompt"),
                        aspectRatio = args.optString("aspect_ratio", "").ifBlank { null },
                        qualityMode = args.optString("quality_mode", "").ifBlank { null },
                        transparentRgbaOverride = reqRgba,
                    )
                    HarmonyAppFunctionResult(ok = !res.isError, functionId = fnId.wireId, outputText = res.combinedText, structuredJson = res.structuredContentJson ?: "{}")
                }
                HarmonyAppFunctionId.SUMMARIZE_NOTE -> {
                    val bullets = args.optInt("bullet_count", 3).coerceIn(1, 10)
                    val lang = args.optString("language", "auto")
                    val res = host.harmonyChat(
                        prompt = "Summarize into $bullets concise bullet points (language=$lang):\n\n${args.optString("text")}",
                        systemPrompt = "You are Harmony offline note summarizer.",
                        reasoningEffort = "low",
                        maxTokens = 512,
                    )
                    HarmonyAppFunctionResult(ok = !res.isError, functionId = fnId.wireId, outputText = res.combinedText)
                }
                HarmonyAppFunctionId.VOICE_BRIEF -> {
                    val topic = args.optString("topic")
                    val speakAloud = args.optBoolean("speak_aloud", false)
                    val preset = NeuralVoicePreset.fromId(args.optString("voice_preset", _ui.value.neuralVoicePreset.id))
                    val res = host.harmonyChat(
                        prompt = "Give a short spoken briefing (<= 4 sentences) on:\n$topic",
                        systemPrompt = "You are Harmony offline voice assistant.",
                        reasoningEffort = "low",
                        maxTokens = 256,
                    )
                    var spokenAloud = false
                    if (!res.isError && speakAloud && res.combinedText.isNotBlank()) {
                        val synth = withContext(Dispatchers.IO) {
                            offlineAudioOrchestrator.speakOrFallback(
                                text = res.combinedText,
                                neuralVoiceEnabled = _ui.value.neuralVoiceTtsEnabled,
                                speed = _ui.value.ttsSpeechRate,
                                isArabicUi = _ui.value.appLanguage == AppLanguage.ARABIC,
                                voicePreset = preset,
                                supertonic3StepsOverride = _ui.value.supertonic3Steps,
                                onFallbackToSystemTts = { cleaned ->
                                    ttsController.speak("appfn_voice_brief", cleaned)
                                },
                            )
                        }
                        spokenAloud = synth.usedNeuralEngine || synth.fellBackToSystemTts
                    }
                    val meta = JSONObject()
                        .put("speak_aloud", speakAloud)
                        .put("spoken", spokenAloud)
                        .put("voice_preset", preset.id)
                        .toString()
                    HarmonyAppFunctionResult(
                        ok = !res.isError,
                        functionId = fnId.wireId,
                        outputText = res.combinedText,
                        structuredJson = meta,
                    )
                }
            }
        }
        WaraqaOcrService.setExternalOcrPackResolver { choice ->
            if (choice == WaraqaOcrPackChoice.TURATH_H96_PRO) {
                File(repo.modelsDir, ModelCatalog.OCR_WARAQA_TURATH_H96_FILENAME)
                    .takeIf { it.isFile && it.length() >= 8L }
            } else {
                null
            }
        }
        if (SideloadCuaController.isSupported) {
            viewModelScope.launch {
                SideloadCuaController.uiState.collect { cua ->
                    _ui.update { it.copy(sideloadCuaState = cua) }
                }
            }
        }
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

    private suspend fun awaitDeferredStartupHydration() {
        startupHydrationJob?.takeIf { !it.isCompleted }?.join()
    }

    private fun hydrateDeferredStartupState(): Job {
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
            if (SideloadCuaController.isSupported) {
                runCatching { SideloadCuaController.refreshDeveloperOptionsState(appContext) }
            }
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

    private fun registerBatteryShutdownReceiver() {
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

    fun setAgentRestartRecoveryEnabled(enabled: Boolean) {
        prefs.agentRestartRecoveryEnabled = enabled
        parallelOrchestrator.setRecoveryEnabled(enabled)
        _ui.update { it.copy(agentRestartRecoveryEnabled = enabled) }
    }

    fun resumePausedAgents(): Int = parallelOrchestrator.resumePausedAgents()

    private fun checkLmkdSelfHeal() {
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
            HarmonyNotificationCenter.clearPendingUnlockReveals()
            HarmonyNotificationCenter.cancelAllApprovalNotifications(appContext)
            memoryPressureController.onForegroundResumed()
            parallelOrchestrator.onScreenLockChanged(false)
            _ui.update { it.copy(ignoringBatteryOpt = readBatteryOptIgnored()) }
            startTelemetryPolling()
        } else {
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
        stopFullDuplexLiveVoice()
        _ui.update { it.copy(showLiveVoice = false) }
    }

    fun onUiMemoryTrim(level: Int = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
        memoryPressureController.onTrimMemory(level)
    }

    @Suppress("DEPRECATION")
    private fun executeElasticTrim(level: ElasticTrimLevel) {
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
        _ui.update { it.copy(verifyBanner = null, importBanner = null) }
    }

    fun setAppFunctionsEnabled(enabled: Boolean) {
        prefs.appFunctionsEnabled = enabled
        _ui.update { it.copy(appFunctionsEnabled = enabled) }
    }

    fun requestNavigateToChat() {
        _ui.update { it.copy(navigateToChatNonce = it.navigateToChatNonce + 1L) }
    }

    fun exportCurrentConversationMarkdown(): ConversationMarkdownExport {
        val s = _ui.value
        val activeConv = s.conversations.firstOrNull { it.id == s.activeConversationId }
        val turns: List<ExportableChatTurn> = if (
            s.hasEarlierMessages &&
            s.activeConversationId.isNotBlank() &&
            !s.isIncognito
        ) {
            val fullStored = runCatching { historyStore.loadMessages(s.activeConversationId) }
                .getOrDefault(emptyList())
            if (fullStored.isNotEmpty()) {
                fullStored.map { m ->
                    ExportableChatTurn(
                        role = m.role,
                        content = m.content,
                        reasoning = m.reasoning,
                        redacted = m.redacted,
                        flagCategory = m.flagCategory,
                    )
                }
            } else {
                s.messages.map { m ->
                    ExportableChatTurn(
                        role = m.role,
                        content = m.content,
                        reasoning = m.reasoning,
                        redacted = m.redacted,
                        flagCategory = m.flagCategory,
                    )
                }
            }
        } else {
            s.messages.map { m ->
                ExportableChatTurn(
                    role = m.role,
                    content = m.content,
                    reasoning = m.reasoning,
                    redacted = m.redacted,
                    flagCategory = m.flagCategory,
                )
            }
        }
        return ConversationMarkdownExporter.exportConversation(
            title = activeConv?.title ?: s.activeConversationTitle.ifBlank { "Harmony Conversation" },
            turns = turns,
        )
    }

    fun evaluateAttachedDocumentContextFit(): DocumentContextFitAdvice? {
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

    fun applyDocumentContextAutoFit(targetContextTokens: Int) {
        prefs.maxContext = targetContextTokens
        memoryPressureController.advanceEpoch()
    }

    fun getCachedOrComputeModelSha256(file: File): Pair<String, Boolean> =
        modelFingerprintCache.getOrComputeSha256(file)

    fun estimateImageEtaMs(
        packId: String,
        width: Int,
        height: Int,
        steps: Int,
        stage: ImageEtaStage = ImageEtaStage.DENOISING,
        completedSteps: Int = 0,
    ): Long = imageTimingEstimator.estimateRemainingMs(
        key = ImageTimingKey(packId, width, height, steps),
        stage = stage,
        completedSteps = completedSteps,
    )

    private val engineDeathRecipient = IBinder.DeathRecipient {
        handleUnexpectedEngineDeath("binder_death")
    }

    private val engineServiceConnection = object : ServiceConnection {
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

    private fun bindToEngineServiceIfNeeded() {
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

    private fun unbindEngineServiceSafely() {
        val prev = boundEngineBinder
        boundEngineBinder = null
        if (prev != null) {
            runCatching { prev.unlinkToDeath(engineDeathRecipient, 0) }
        }
        if (engineBound.compareAndSet(true, false)) {
            runCatching { appContext.unbindService(engineServiceConnection) }
        }
    }

    private fun hasInstalledCoreTrunk(s: HarmonyUiState): Boolean =
        (s.activeCustomProfileId.isNotBlank() &&
            s.customProfiles.any { it.id == s.activeCustomProfileId && it.isTrunkAvailable(s.persistedSafReadUris) }) ||
            s.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }

    /**
     * Live `:engine` crash / kill detector (`[P1-4]`): triggered immediately by `IBinder.DeathRecipient`,
     * `onServiceDisconnected`, `onBindingDied`, or a `running: true -> false` telemetry transition while
     * `:app` is foreground. Shows a concise bilingual reconnecting banner, runs live exit inspection,
     * and performs bounded auto-rebind instead of leaving `:engine` silently dead until cold restart.
     */
    private fun handleUnexpectedEngineDeath(source: String) {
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

    /**
     * Starts lightweight `:app`-process foreground keep-alive (`[P1-5]`) while an active SSE
     * stream is running so Android 12–16 keeps `:app` at `oom_score_adj = 200` instead of `700`
     * when the user switches apps or turns off the screen mid-generation.
     * Lifecycle coordination is handled by [HarmonyStreamKeepAliveService.lifecycleCoordinator]
     * to prevent `ForegroundServiceDidNotStartInTimeException` on fast-fail / fast-abort / `onCleared()`.
     */
    private fun acquireStreamKeepAlive(convTitle: String) {
        val safeTitle = if (_ui.value.isIncognito) "" else convTitle
        HarmonyStreamKeepAliveService.acquire(
            context = appContext,
            conversationTitle = safeTitle,
            isArabic = resolveIsArabic(_ui.value.appLanguage),
        )
    }

    private fun releaseStreamKeepAlive() {
        HarmonyStreamKeepAliveService.release(appContext)
    }

    private fun startTelemetryPolling() {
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

    private fun observeWorkDownloads() {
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

    private suspend fun onDownloadCompletedRefresh() {
        val files = withContext(Dispatchers.IO) { repo.listLocalFiles(prefs.customExternalModelDir) }
        refreshLocalModels()
        refreshAudioPacksStatus()
        val cur = _ui.value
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

    fun dismissHistoryLoadErrorBanner() {
        _ui.update { it.copy(historyLoadErrorBanner = "") }
    }

    fun dismissContextTrimmedNotice() {
        _ui.update { it.copy(trimmedOlderTurnsCount = 0) }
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

    /**
     * Off-Main (`Dispatchers.Default` / `Dispatchers.IO`) prewarm snapshot builder invoked strictly
     * AFTER the typing debounce window expires (`[P0-2]`): runs history compaction and optional
     * Zone-B memory retrieval off the Main UI thread so rapid IME typing never stutters.
     */
    private suspend fun buildDeferredTypingPrewarmSnapshot(
        expectedEpoch: Long,
        expectedDraftText: String,
        includeZoneBMemory: Boolean,
    ): TypingPrewarmSnapshot? {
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

    fun cancelTypingPrewarm(resetFingerprint: Boolean = false) {
        typingColdWakeJob?.cancel()
        typingColdWakeJob = null
        typingPrewarmPrepJob?.cancel()
        typingPrewarmPrepJob = null
        prewarmController.cancelActive(resetFingerprint = resetFingerprint)
        typingStartPrewarmer.cancelActive(resetRateLimit = false)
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

    fun setHybridArabicVisionGrounding(enabled: Boolean) {
        prefs.hybridArabicVisionGrounding = enabled
        _ui.update { it.copy(hybridArabicVisionGrounding = enabled) }
    }

    fun setSelectedWaraqaOcrPack(choice: WaraqaOcrPackChoice) {
        prefs.selectedWaraqaOcrPackWire = choice.wire
        WaraqaOcrService.setSelectedOcrPack(choice)
        _ui.update { it.copy(selectedWaraqaOcrPack = choice) }
    }

    fun setOcrUthmaniNormalizeEnabled(enabled: Boolean) {
        prefs.ocrUthmaniNormalizeEnabled = enabled
        WaraqaOcrService.setUthmaniNormalize(enabled)
        _ui.update { it.copy(ocrUthmaniNormalizeEnabled = enabled) }
    }

    fun setAutoTashkeelMode(mode: AutoTashkeelMode) {
        prefs.autoTashkeelModeWire = mode.wire
        _ui.update { it.copy(autoTashkeelMode = mode) }
        _tashkeelRenderState.update { it.copy(mode = mode) }
        TashkeelKitabPreDiacritizer.configureRuntime(mode, _tashkeelRenderState.value.verifiedTtfFile)
        if (mode.isEnabled) {
            refreshTashkeelFontAvailability()
        }
    }

    fun cycleAutoTashkeelMode(): AutoTashkeelMode {
        val next = _ui.value.autoTashkeelMode.nextMode()
        setAutoTashkeelMode(next)
        return next
    }

    fun setAutoTashkeelPalette(choice: TashkeelPaletteChoice) {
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

    fun setEffectiveDarkThemeForTashkeel(isDark: Boolean) {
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

    fun refreshTashkeelFontAvailability() {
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

    fun importTashkeelFontFromUri(
        uri: Uri,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        viewModelScope.launch(Dispatchers.IO) {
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
                    errorReason = "Unable to open selected file",
                )
            }.getOrElse { err ->
                com.harmony.qwen4.arabic.TashkeelFontVerificationResult(
                    valid = false,
                    format = TashkeelFontFormat.TTF,
                    errorReason = err.message ?: "Import error",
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
                "Verified & installed ${result.format.filename} (SHA-256 ${result.actualSha256.take(12)}…)"
            } else {
                result.errorReason.ifBlank { "Font SHA-256 verification failed" }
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

    fun removeInstalledTashkeelFonts(onResult: (Int) -> Unit = {}) {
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

    private fun resolveTashkeelRenderStateIo(
        mode: AutoTashkeelMode,
        paletteChoice: TashkeelPaletteChoice,
    ): Pair<TashkeelRenderState, TashkeelKitabPreDiacritizer.PrewarmedRuntime?> {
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

    fun downloadOptionalCatalogPack(filename: String): Boolean {
        val art = _ui.value.catalog.firstOrNull { it.filename.equals(filename, ignoreCase = true) }
            ?: ModelCatalog.defaultArtifacts.firstOrNull { it.filename.equals(filename, ignoreCase = true) }
            ?: return false
        startArtifactDownload(art)
        return true
    }

    fun refreshSideloadCuaState(): Boolean {
        if (!SideloadCuaController.isSupported) return false
        val devOn = SideloadCuaController.refreshDeveloperOptionsState(appContext)
        _ui.update { it.copy(sideloadCuaState = SideloadCuaController.uiState.value) }
        return devOn
    }

    fun setSideloadCuaConsentAndEnabled(enabled: Boolean, consentGranted: Boolean): Boolean {
        if (!SideloadCuaController.isSupported) return false
        val ok = SideloadCuaController.setConsentAndEnabled(enabled = enabled, consentGranted = consentGranted)
        _ui.update { it.copy(sideloadCuaState = SideloadCuaController.uiState.value) }
        return ok
    }

    fun selectSideloadCuaBackend(backend: SideloadCuaBackend) {
        if (!SideloadCuaController.isSupported) return
        SideloadCuaController.selectBackend(backend)
        _ui.update { it.copy(sideloadCuaState = SideloadCuaController.uiState.value) }
    }

    fun setSideloadCuaPipOverlay(active: Boolean) {
        if (!SideloadCuaController.isSupported) return
        SideloadCuaController.setPipOverlayActive(active)
        _ui.update { it.copy(sideloadCuaState = SideloadCuaController.uiState.value) }
    }

    fun abortSideloadCuaSession(reason: String = "user_cancelled") {
        if (!SideloadCuaController.isSupported) return
        SideloadCuaController.abortActiveSession(reason)
        _ui.update { it.copy(sideloadCuaState = SideloadCuaController.uiState.value) }
    }

    fun runSideloadCuaStep(
        actionSummary: String,
        normX: Int = 500,
        normY: Int = 500,
    ): Boolean {
        if (!SideloadCuaController.isSupported) return false
        val started = SideloadCuaController.beginAutonomousStep(
            actionSummary = actionSummary,
            normX = normX,
            normY = normY,
        )
        _ui.update { it.copy(sideloadCuaState = SideloadCuaController.uiState.value) }
        return started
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
        val banner = stringsForLanguage(resolveIsArabic(_ui.value.appLanguage)).bannerPreviewDemoActive
        _ui.update {
            it.copy(
                composerText = "",
                composerExternalVersion = it.composerExternalVersion + 1L,
                engineStatusBanner = banner,
            )
        }
    }

    fun setCustomEndpoint(url: String, apiKey: String) {
        userMutatedCustomEndpointKey.set(true)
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
        fullDuplexSession.setSpeechRate(clamped)
        _ui.update { it.copy(ttsSpeechRate = clamped) }
    }

    fun setTtsVoiceQualityMode(mode: TtsVoiceQualityMode) {
        prefs.ttsVoiceQualityModeWire = mode.wire
        fullDuplexSession.setQualityMode(mode)
        _ui.update { it.copy(ttsVoiceQualityMode = mode) }
    }

    fun setSupertonic3Steps(steps: Int) {
        val clamped = HarmonyPreferences.clampSupertonic3Steps(steps)
        prefs.supertonic3Steps = clamped
        offlineAudioOrchestrator.setSupertonic3Steps(clamped)
        fullDuplexSession.setSupertonic3StepMode(Supertonic3StepMode.fromSteps(clamped))
        _ui.update { it.copy(supertonic3Steps = clamped) }
    }

    fun setV8ReflexFastpathEnabled(enabled: Boolean) {
        prefs.v8ReflexFastpathEnabled = enabled
        _ui.update { it.copy(v8ReflexFastpathEnabled = enabled) }
    }

    fun setV8AutoEffortEnabled(enabled: Boolean) {
        prefs.v8AutoEffortEnabled = enabled
        _ui.update { it.copy(v8AutoEffortEnabled = enabled) }
    }

    fun setV8NoiseGateEnabled(enabled: Boolean) {
        prefs.v8NoiseGateEnabled = enabled
        _ui.update { it.copy(v8NoiseGateEnabled = enabled) }
    }

    fun setV8NotesDbEnabled(enabled: Boolean) {
        prefs.v8NotesDbEnabled = enabled
        _ui.update { it.copy(v8NotesDbEnabled = enabled) }
    }

    fun setMoeCacheMode(mode: MoeCacheMode) {
        prefs.moeCacheMode = mode
        _ui.update { it.copy(moeCacheMode = mode) }
    }

    fun setAceColdMissSkipEnabled(enabled: Boolean) {
        prefs.aceColdMissSkipEnabled = enabled
        _ui.update { it.copy(aceColdMissSkipEnabled = enabled) }
        refreshAceGspVerificationStatus()
    }

    fun refreshAceGspVerificationStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            val res = runCatching {
                repo.verifyAceGspArtifact(prefs.customExternalModelDir)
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

    fun importAceGspFromUri(uri: Uri, onComplete: (Boolean, String) -> Unit = { _, _ -> }) {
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
            _ui.update {
                it.copy(
                    aceGspVerified = result.verified,
                    aceGspStatusReason = result.reason,
                )
            }
            val msg = if (result.verified) {
                if (isArabic) {
                    "تم التحقق من q4ac_v7_gsp.bin واستيراده بنجاح (SHA-256 + CRC32)"
                } else {
                    "Verified & imported q4ac_v7_gsp.bin (SHA-256 + CRC32 OK)"
                }
            } else {
                if (isArabic) {
                    "فشل التحقق من q4ac_v7_gsp.bin (${result.reason}) — تم الرفض بأمان"
                } else {
                    "Rejected q4ac_v7_gsp.bin (${result.reason}) — fail-closed"
                }
            }
            withContext(Dispatchers.Main) {
                onComplete(result.verified, msg)
            }
        }
    }

    fun setVoiceHexagonNpuOffloadEnabled(enabled: Boolean) {
        prefs.voiceHexagonNpuOffloadEnabled = enabled
        offlineAudioOrchestrator.setVoiceHexagonNpuOffloadEnabled(
            enabled = enabled,
            forceCpuFallback = prefs.cachedCpuFallback,
        )
        _ui.update { cur -> withDerivedEngineState(cur.copy(voiceHexagonNpuOffloadEnabled = enabled)) }
        refreshAudioPacksStatus()
    }

    fun setHorizonKvRefreshMode(mode: HorizonKvRefreshMode) {
        prefs.horizonKvRefreshMode = mode
        _ui.update { it.copy(horizonKvRefreshMode = mode) }
    }

    fun setKvAeadEncryptionEnabled(enabled: Boolean) {
        prefs.kvAeadEncryptionEnabled = enabled
        val snap = kvAeadShredder.snapshot(aeadEnabled = enabled)
        _ui.update { it.copy(kvAeadEncryptionEnabled = enabled, kvAeadTelemetry = snap) }
    }

    fun setStrictFastPathEnabled(enabled: Boolean) {
        prefs.strictFastPathEnabled = enabled
        _ui.update { it.copy(strictFastPathEnabled = enabled) }
    }

    /**
     * Dispatches PR `#320` hardware `0 ms` AEAD crypto-shredding (`POST /api/trim` with
     * `shred_aead=true` + `reason`) to any live local `:engine` regardless of the currently
     * selected UI `endpointMode`, rethrowing [CancellationException] cleanly and reporting exact
     * native confirmation status (`shredded` | `aead_disabled` | `http_failed` | `not_running`).
     */
    private suspend fun notifyRunningLocalEngineCryptoShred(reason: String): Pair<String, Boolean> {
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

    fun triggerManualKvCryptoShred() {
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

    fun refreshRuntimeComplianceCheck() {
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

    fun openUserNotesSheet() {
        _ui.update { it.copy(showUserNotesSheet = true, userNotesError = "") }
        refreshUserNotes()
    }

    fun dismissUserNotesSheet() {
        _ui.update { it.copy(showUserNotesSheet = false, userNotesError = "") }
    }

    fun clearUserNotesError() {
        _ui.update { it.copy(userNotesError = "") }
    }

    private suspend fun refreshUserNotesLocked(
        port: Int,
        apiKey: String,
        query: String,
    ) {
        if (query.isEmpty()) {
            val res = userNotesClient.listNotes(port = port, apiKey = apiKey)
            _ui.update {
                if (res.error.isNotBlank()) {
                    it.copy(
                        userNotesFromEngine = res.fromEngine,
                        userNotesLoading = false,
                        userNotesError = res.error,
                    )
                } else {
                    it.copy(
                        userNotes = res.notes,
                        userNotesFromEngine = res.fromEngine,
                        userNotesLoading = false,
                        userNotesError = "",
                    )
                }
            }
        } else {
            val res = userNotesClient.searchNotes(port = port, apiKey = apiKey, query = query)
            _ui.update {
                if (res.error.isNotBlank()) {
                    it.copy(
                        userNotesFromEngine = res.fromEngine,
                        userNotesLoading = false,
                        userNotesError = res.error,
                    )
                } else {
                    it.copy(
                        userNotes = res.notes,
                        userNotesFromEngine = res.fromEngine,
                        userNotesLoading = false,
                        userNotesError = "",
                    )
                }
            }
        }
    }

    fun refreshUserNotes(queryOverride: String? = null, debounceMs: Long = 0L) {
        val st = _ui.value
        val query = (queryOverride ?: st.userNotesSearchQuery).trim()
        val apiKey = effectiveLocalServiceApiKey(st)
        val port = st.port
        _ui.update { it.copy(userNotesLoading = true, userNotesError = "") }
        userNotesSearchJob?.cancel()
        userNotesSearchJob = viewModelScope.launch(Dispatchers.IO) {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            userNotesMutex.withLock {
                refreshUserNotesLocked(port = port, apiKey = apiKey, query = query)
            }
        }
    }

    fun setUserNotesSearchQuery(query: String) {
        _ui.update { it.copy(userNotesSearchQuery = query) }
        refreshUserNotes(queryOverride = query, debounceMs = 150L)
    }

    fun addUserNote(subject: String, body: String, tags: String, onDone: (Boolean) -> Unit = {}) {
        val st = _ui.value
        val apiKey = effectiveLocalServiceApiKey(st)
        val port = st.port
        userNotesSearchJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            val ok = userNotesMutex.withLock {
                _ui.update { it.copy(userNotesLoading = true, userNotesError = "") }
                val res = userNotesClient.addNote(
                    port = port,
                    apiKey = apiKey,
                    subject = subject,
                    body = body,
                    tags = tags,
                )
                if (!res.ok) {
                    _ui.update {
                        it.copy(
                            userNotesLoading = false,
                            userNotesError = res.error.ifBlank { "Failed to save personal note" },
                        )
                    }
                    false
                } else {
                    refreshUserNotesLocked(port = port, apiKey = apiKey, query = _ui.value.userNotesSearchQuery.trim())
                    true
                }
            }
            withContext(Dispatchers.Main) {
                onDone(ok)
            }
        }
    }

    fun editUserNote(id: Long, subject: String, body: String, tags: String, onDone: (Boolean) -> Unit = {}) {
        val st = _ui.value
        val apiKey = effectiveLocalServiceApiKey(st)
        val port = st.port
        userNotesSearchJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            val ok = userNotesMutex.withLock {
                _ui.update { it.copy(userNotesLoading = true, userNotesError = "") }
                val res = userNotesClient.editNote(
                    port = port,
                    apiKey = apiKey,
                    id = id,
                    subject = subject,
                    body = body,
                    tags = tags,
                )
                if (!res.ok) {
                    _ui.update {
                        it.copy(
                            userNotesLoading = false,
                            userNotesError = res.error.ifBlank { "Failed to update personal note" },
                        )
                    }
                    false
                } else {
                    refreshUserNotesLocked(port = port, apiKey = apiKey, query = _ui.value.userNotesSearchQuery.trim())
                    true
                }
            }
            withContext(Dispatchers.Main) {
                onDone(ok)
            }
        }
    }

    fun eraseUserNotePermanently(id: Long, onDone: (Boolean) -> Unit = {}) {
        val st = _ui.value
        val apiKey = effectiveLocalServiceApiKey(st)
        val port = st.port
        userNotesSearchJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            val ok = userNotesMutex.withLock {
                _ui.update { it.copy(userNotesLoading = true, userNotesError = "") }
                val res = userNotesClient.eraseNotePermanently(
                    port = port,
                    apiKey = apiKey,
                    id = id,
                )
                if (!res.ok) {
                    _ui.update {
                        it.copy(
                            userNotesLoading = false,
                            userNotesError = res.error.ifBlank { "Failed to scrub-erase personal note" },
                        )
                    }
                    false
                } else {
                    refreshUserNotesLocked(port = port, apiKey = apiKey, query = _ui.value.userNotesSearchQuery.trim())
                    true
                }
            }
            withContext(Dispatchers.Main) {
                onDone(ok)
            }
        }
    }

    fun acceptFullDuplexMicConsent() {
        prefs.fullDuplexMicConsentAccepted = true
        _ui.update { it.copy(fullDuplexMicConsentAccepted = true) }
    }

    fun markRecordAudioPermissionRequested() {
        if (!prefs.recordAudioPermissionRequested) {
            prefs.recordAudioPermissionRequested = true
        }
        _ui.update { it.copy(recordAudioPermissionRequested = true) }
    }

    fun markPostNotificationsPermissionRequested() {
        if (!prefs.postNotificationsPermissionRequested) {
            prefs.postNotificationsPermissionRequested = true
        }
        _ui.update { it.copy(postNotificationsPermissionRequested = true) }
    }

    private fun isLastTurnArabic(): Boolean {
        val lastText = _ui.value.messages.asReversed()
            .firstOrNull { it.content.isNotBlank() }
            ?.content
            .orEmpty()
        return OfflineTtsController.containsArabicScript(lastText)
    }

    fun startFullDuplexLiveVoice(): Boolean {
        val hint = OfflineAudioOrchestrator.buildDurationAwareLangHint(
            explicitLangHint = "auto",
            isArabicUi = _ui.value.appLanguage == AppLanguage.ARABIC,
            lastTurnWasArabic = isLastTurnArabic(),
            verbatim = false, // Live Voice always uses clean mode for crisp prompts to Qwen4
        )
        fullDuplexSession.setLanguageHint(hint)
        fullDuplexSession.setSpeechRate(_ui.value.ttsSpeechRate)
        fullDuplexSession.setQualityMode(_ui.value.ttsVoiceQualityMode)
        fullDuplexSession.setSupertonic3StepMode(Supertonic3StepMode.fromSteps(_ui.value.supertonic3Steps))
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
                val decision = runCatching {
                    leaseScheduler.prepareForVoicePhase(
                        phase = VoiceTurnPhase.ASR_LISTENING,
                        threads = offlineAudioOrchestrator.configuredThreads,
                    )
                }.getOrNull()
                val stateNow = fullDuplexSession.snapshot.value.state
                if (stateNow == FullDuplexState.LISTENING || stateNow == FullDuplexState.USER_SPEAKING) {
                    runCatching {
                        if (decision?.singleComponentOnly == true) {
                            offlineAudioOrchestrator.getOrOpenAsrOnlySessionHandle()
                        } else {
                            offlineAudioOrchestrator.getOrOpenSessionHandle()
                        }
                    }
                }
            }
        } else {
            fullDuplexSession.markPermissionDeclined()
        }
        return started
    }

    fun stopFullDuplexLiveVoice() {
        fullDuplexWarmupJob?.cancel()
        fullDuplexWarmupJob = null
        fullDuplexSession.stop()
        completeActiveFullDuplexTtsLease()
        // 8/12 GB RAM coexistence & zero Main-thread AudioRecord.join/munmap ANR (#154 [APK-9]).
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { fullDuplexDriver.stopAndRelease() }
            runCatching { offlineAudioOrchestrator.releaseNativeSession() }
        }
    }

    fun releaseAudioNativeSession() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { offlineAudioOrchestrator.releaseNativeSession() }
        }
    }

    /**
     * Returns `true` when Harmony's built-in offline Cohere Transcribe 2.0 Nano (or 2B Pro) pack
     * AND native audio library are ready — enabling zero-cloud Composer Voice Input (`#68`)
     * without requiring Google Speech Recognition Services.
     */
    fun hasBuiltInOfflineAsrReady(): Boolean {
        val s = _ui.value
        return s.audioAsrPackInstalled && s.audioNativeEngineLoaded
    }

    /**
     * Transcribes an in-memory PCM16 microphone utterance via built-in offline Cohere Nano strictly
     * on `Dispatchers.IO`, releasing `.q4aud` mmap weights immediately afterward if Live Voice is closed.
     */
    fun transcribeComposerPcm16(
        pcm16: ShortArray,
        sampleRate: Int = FullDuplexVoiceSession.CAPTURE_SAMPLE_RATE,
        onResult: (String?) -> Unit,
    ) {
        if (pcm16.isEmpty()) {
            onResult(null)
            return
        }
        val hint = OfflineAudioOrchestrator.buildDurationAwareLangHint(
            explicitLangHint = "auto",
            isArabicUi = _ui.value.appLanguage == AppLanguage.ARABIC,
            lastTurnWasArabic = isLastTurnArabic(),
            verbatim = false,
        )
        viewModelScope.launch(Dispatchers.IO) {
            val voiceLease = runCatching {
                leaseScheduler.prepareForVoicePhase(
                    phase = VoiceTurnPhase.ASR_LISTENING,
                    threads = offlineAudioOrchestrator.configuredThreads,
                )
            }.getOrNull()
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
            } catch (_: Throwable) {
                null
            } finally {
                if (!_ui.value.isLiveVoiceActive || voiceLease?.releaseVoiceAfterPhase == true) {
                    runCatching { offlineAudioOrchestrator.releaseNativeWeightsOnly() }
                }
                if (voiceLease != null) {
                    runCatching { leaseScheduler.completeVoicePhase(voiceLease) }
                }
            }
            withContext(Dispatchers.Main) {
                onResult(transcript)
            }
        }
    }

    fun setAudioNoteVerbatimMode(enabled: Boolean) {
        prefs.audioNoteVerbatimMode = enabled
        _ui.update { it.copy(audioNoteVerbatimMode = enabled) }
    }

    fun setNeuralVoicePreset(preset: NeuralVoicePreset) {
        prefs.neuralVoicePresetId = preset.id
        _ui.update { it.copy(neuralVoicePreset = preset) }
        fullDuplexSession.setVoicePreset(preset)
    }

    fun setMediaFriendlyMicMode(enabled: Boolean) {
        prefs.mediaFriendlyMicMode = enabled
        _ui.update { it.copy(mediaFriendlyMicMode = enabled) }
        fullDuplexSession.setMediaFriendlyMicMode(enabled)
    }

    fun cycleNeuralVoicePreset(): NeuralVoicePreset {
        val next = NeuralVoicePreset.next(_ui.value.neuralVoicePreset)
        setNeuralVoicePreset(next)
        return next
    }

    fun markFullDuplexPermissionDeclined() {
        fullDuplexWarmupJob?.cancel()
        fullDuplexWarmupJob = null
        fullDuplexSession.markPermissionDeclined()
        completeActiveFullDuplexTtsLease()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { fullDuplexDriver.stopAndRelease() }
        }
    }

    private fun handleFullDuplexCaptureError(errorCode: Int) {
        fullDuplexWarmupJob?.cancel()
        fullDuplexWarmupJob = null
        fullDuplexSession.handleCaptureFailure(errorCode)
        completeActiveFullDuplexTtsLease()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { fullDuplexDriver.stopAndRelease() }
        }
    }

    fun triggerFullDuplexManualOverride() {
        viewModelScope.launch(Dispatchers.IO) {
            fullDuplexSession.triggerManualInterruptOrSend()
        }
    }

    fun searchLocalLsc(query: String, limit: Int = 8): List<LscSearchHit> =
        localLscSearch.search(query = query, limit = limit)

    fun cycleTtsSpeechRate() {
        setTtsSpeechRate(HarmonyPreferences.nextSpeechRate(_ui.value.ttsSpeechRate))
    }

    fun setNeuralVoiceTtsEnabled(enabled: Boolean) {
        prefs.neuralVoiceTtsEnabled = enabled
        _ui.update { it.copy(neuralVoiceTtsEnabled = enabled) }
        refreshAudioPacksStatus()
    }

    fun refreshAudioPacksStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            val status = offlineAudioOrchestrator.inspectPacks()
            val nativeReady = offlineAudioOrchestrator.isNativeEngineAvailable
            val audioCaps = runCatching { offlineAudioOrchestrator.queryCapabilities() }.getOrNull()
            _ui.update { cur ->
                withDerivedEngineState(
                    cur.copy(
                        audioAsrPackInstalled = status.asrValid,
                        audioTtsPackInstalled = status.ttsValid,
                        audioSmartTurnInstalled = status.smartTurnValid,
                        audioNativeEngineLoaded = nativeReady,
                        audioNpuHmxSupported = audioCaps?.npuAudioHmxSupported == true,
                        audioBackendName = audioCaps?.backend.orEmpty(),
                    ),
                )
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
    fun importAudioNoteUri(
        uri: Uri,
        autoSend: Boolean = false,
        onFeedback: (String) -> Unit = {},
    ) {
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

    fun updateVoiceNoteSearchQuery(query: String) {
        _ui.update { it.copy(voiceNoteSearchQuery = query) }
    }

    fun jumpVoiceNoteToTimestamp(startMs: Long) {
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

    fun stopVoiceNotePreviewPlayback() {
        voiceNotePlaybackJob?.cancel()
        voiceNotePlaybackJob = null
        OfflineAudioOrchestrator.stopActivePlayback()
    }

    fun dismissActiveVoiceNote() {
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

    /**
     * Launches a Harmony v3 Cross-Device Agent Workflow (`Phone <-> Paired PC/Mac/Linux`) backed
     * directly by [parallelOrchestrator] (`#1500` crash/restart & low-battery recovery + explicit
     * remote write confirmation + fail-closed `RECONCILE_REQUIRED` on interrupted desktop writes).
     */
    fun launchCrossDeviceWorkflow(
        template: CrossDeviceWorkflowTemplate,
        inputPayload: String = "",
        targetHandle: String = "",
        pushToRemoteDesktop: Boolean = true,
        onFeedback: (String) -> Unit = {},
    ): String {
        if (_ui.value.isIncognito) {
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            val msg = if (isAr) {
                "مسارات العمل بين الأجهزة معطّلة في وضع المحادثة المؤقتة."
            } else {
                "Cross-device workflows are disabled in Temporary Chat."
            }
            _ui.update { it.copy(engineStatusBanner = msg) }
            onFeedback(msg)
            return ""
        }
        val pairedServer = _ui.value.mcpServers.firstOrNull { it.enabled }
        val resolvedHandle = targetHandle.trim().ifBlank { pairedServer?.handle ?: "@pc" }
        val willPushRemote = pushToRemoteDesktop && pairedServer != null
        val seedInput = inputPayload.trim().ifBlank {
            _ui.value.composerText.trim().ifBlank {
                _ui.value.messages.lastOrNull { it.role == "assistant" && it.content.isNotBlank() }?.content.orEmpty()
                    .ifBlank { template.defaultTitleEn }
            }
        }
        val executors = object : CrossDeviceWorkflowExecutors {
            override suspend fun runWaraqaOcr(sourceInput: String): String {
                val imgRef = _ui.value.messages.lastOrNull { it.generatedImageRefs.isNotEmpty() }?.generatedImageRefs?.lastOrNull()
                val imgFile = imgRef?.let { MediaCache.resolveFullFile(appContext, it) }
                if (imgFile != null && imgFile.isFile && com.harmony.qwen4.ocr.WaraqaOcrService.isAvailable(appContext)) {
                    val rawBmp = BitmapFactory.decodeFile(imgFile.absolutePath)
                    if (rawBmp != null) {
                        val orient = MediaEncoder.readExifOrientationFromFile(imgFile)
                        val bmp = MediaEncoder.applyExifOrientation(rawBmp, orient)
                        if (bmp !== rawBmp && !rawBmp.isRecycled) rawBmp.recycle()
                        val recognized = try {
                            com.harmony.qwen4.ocr.WaraqaOcrService.recognizeBitmap(appContext, bmp).text
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                        if (recognized.isNotBlank()) return recognized
                    }
                }
                return sourceInput
            }

            override suspend fun runOfflineAsr(audioPathOrInput: String): String {
                val candidate = File(audioPathOrInput)
                if (candidate.isFile) {
                    val res = offlineAudioOrchestrator.transcribeAudioFile(
                        audioFile = candidate,
                        isArabicUi = _ui.value.appLanguage == AppLanguage.ARABIC,
                        lastTurnWasArabic = isLastTurnArabic(),
                        verbatim = _ui.value.audioNoteVerbatimMode,
                        releaseAfterTranscribe = !_ui.value.isLiveVoiceActive,
                    )
                    if (res.ok && res.transcript.isNotBlank()) return res.transcript
                }
                return audioPathOrInput
            }

            override suspend fun runLocalQwenSummary(
                template: CrossDeviceWorkflowTemplate,
                rawContent: String,
            ): String {
                val clean = rawContent
                    .replace(Regex("(?is)<think>.*?</think>"), "")
                    .replace(Regex("(?is)<invoke\\b[^>]*>.*?</invoke>"), "")
                    .trim()
                val st = _ui.value
                if (st.endpointMode == EndpointMode.LOCAL_NPU && st.telemetry.running && clean.isNotBlank()) {
                    val sysPrompt = when (template) {
                        CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC ->
                            "You are Harmony on-device document assistant. Produce a clean, well-structured Markdown summary preserving all key facts, dates, and numbers."
                        CrossDeviceWorkflowTemplate.VOICE_NOTE_TO_ACTION_PLAN ->
                            "You are Harmony on-device productivity assistant. Convert the transcript into a crisp Markdown Action Plan with checkboxes, owners, and next steps."
                        CrossDeviceWorkflowTemplate.DEEP_LOCAL_RESEARCH_TO_DESKTOP ->
                            "You are Harmony on-device research synthesizer. Produce a concise executive Markdown brief with Key Findings, Analysis, and Recommended Next Steps."
                    }
                    val out = StringBuilder()
                    val ep = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = st.port, apiKey = effectiveLocalServiceApiKey(st))
                    runCatching {
                        withTimeoutOrNull(45_000L) {
                            api.streamChatCompletion(
                                endpoint = ep,
                                model = st.telemetry.modelProfile.ifBlank { ApiHubConfig.DEFAULT_MODEL_ID },
                                messages = listOf(
                                    WireChatMessage("system", sysPrompt),
                                    WireChatMessage("user", clean.take(6_000)),
                                ),
                                reasoningEffort = ThinkingMode.FAST.wireEffort,
                                maxTokens = 768,
                                temperature = 0.2,
                                thinkingBudget = 0,
                            ).collect { ev ->
                                if (ev is ChatStreamEvent.ContentDelta) out.append(ev.text)
                            }
                        }
                    }
                    val generated = out.toString()
                        .replace(Regex("(?is)<think>.*?</think>"), "")
                        .trim()
                    if (generated.isNotBlank()) return generated
                }
                return when (template) {
                    CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC ->
                        "# Scanned Document Summary\n\n$clean"
                    CrossDeviceWorkflowTemplate.VOICE_NOTE_TO_ACTION_PLAN ->
                        "# Action Plan\n\n- Review transcript: ${clean.take(280)}\n- Next step: Confirm & sync tasks"
                    CrossDeviceWorkflowTemplate.DEEP_LOCAL_RESEARCH_TO_DESKTOP ->
                        "# Local Research Brief\n\n$clean"
                }
            }

            override suspend fun pushToPairedDesktop(
                targetHandle: String,
                toolName: String,
                formattedContent: String,
                requestId: String,
            ): String {
                val server = _ui.value.mcpServers.firstOrNull {
                    it.enabled && com.harmony.qwen4.mcp.McpServerStore.normalizeHandle(it.handle) ==
                        com.harmony.qwen4.mcp.McpServerStore.normalizeHandle(targetHandle)
                } ?: throw IllegalStateException("No enabled paired MCP server matches $targetHandle")
                val resolvedToolName = when {
                    server.discoveredTools.any { it.name == toolName } -> toolName
                    server.discoveredTools.any { it.name == "fs_write" } -> "fs_write"
                    server.discoveredTools.isEmpty() -> toolName
                    else -> throw IllegalStateException(
                        "Paired server ${server.handle} does not advertise '$toolName' or 'fs_write'. Refresh MCP tools first.",
                    )
                }
                val slug = com.harmony.qwen4.mcp.McpServerStore.sanitizeServerId(server.handleSlug)
                val qualifiedName = "mcp__${slug}__$resolvedToolName"
                val destPath = CrossDeviceWorkflowEngine.defaultDesktopFilePath(template, requestId)
                val argsObj = org.json.JSONObject().apply {
                    put("path", destPath)
                    put("content", formattedContent)
                }
                val outcome = mcpToolBridge.executeToolCall(
                    call = com.harmony.qwen4.mcp.ParsedMcpToolCall(
                        id = requestId,
                        rawName = qualifiedName,
                        arguments = argsObj,
                    ),
                    convId = _ui.value.activeConversationId.ifBlank { McpToolBridge.DEFAULT_SPILL_CONV_ID },
                    onRequestApproval = { req ->
                        if (req.isRugPullQuarantined || req.isTaintEscalated) {
                            requestMcpToolApproval(req)
                        } else {
                            com.harmony.qwen4.mcp.McpApprovalChoice.ALLOW_ONCE
                        }
                    },
                )
                if (!outcome.allowed || outcome.isError) {
                    throw IllegalStateException(outcome.textSummary.ifBlank { "Remote MCP tool $resolvedToolName failed" })
                }
                return outcome.textSummary.ifBlank { "Saved $destPath on ${server.name}" }
            }
        }
        val taskId = crossDeviceWorkflowEngine.launchWorkflow(
            template = template,
            inputPayload = seedInput,
            targetHandle = resolvedHandle,
            pushToRemoteDesktop = willPushRemote,
            executors = executors,
        )
        onFeedback(
            if (willPushRemote) {
                "Started ${template.defaultTitleEn} -> $resolvedHandle"
            } else {
                "Started ${template.defaultTitleEn} (local mode — pair harmony_mcp to push to PC/Mac)"
            },
        )
        return taskId
    }

    fun resolveCrossDeviceConfirmation(taskId: String, approved: Boolean) {
        crossDeviceWorkflowEngine.resolveConfirmation(taskId, approved)
    }

    fun setAgentMode(mode: AgentMode) {
        _ui.update { cur ->
            val isWebMode = mode == AgentMode.WEB_SEARCH || mode == AgentMode.DEEP_RESEARCH
            when {
                cur.isIncognito && isWebMode -> {
                    val msg = if (resolveIsArabic(cur.appLanguage)) {
                        "البحث على الويب معطّل في المحادثة المؤقتة للحفاظ على الخصوصية."
                    } else {
                        "Web search is disabled in Temporary Chat for privacy."
                    }
                    cur.copy(
                        agentMode = AgentMode.OFF,
                        singleLinkUrlToRead = null,
                        engineStatusBanner = msg,
                    )
                }
                !cur.webResearchConsentAccepted && isWebMode -> {
                    val msg = if (resolveIsArabic(cur.appLanguage)) {
                        "البحث على الويب معطّل للخصوصية دون اتصال. فعّل موافقة البحث على الويب أولاً."
                    } else {
                        "Web search is off for offline privacy. Enable Web Research consent first."
                    }
                    cur.copy(
                        agentMode = AgentMode.OFF,
                        singleLinkUrlToRead = null,
                        engineStatusBanner = msg,
                    )
                }
                else -> {
                    cur.copy(
                        agentMode = mode,
                        singleLinkUrlToRead = if (mode != AgentMode.OFF) null else cur.singleLinkUrlToRead,
                    )
                }
            }
        }
    }

    fun toggleReadLinkUrl(url: String) {
        _ui.update { cur ->
            when {
                cur.isIncognito -> {
                    val msg = if (resolveIsArabic(cur.appLanguage)) {
                        "قراءة روابط الويب معطّلة في المحادثة المؤقتة للحفاظ على الخصوصية."
                    } else {
                        "Web link reading is disabled in Temporary Chat for privacy."
                    }
                    cur.copy(
                        singleLinkUrlToRead = null,
                        agentMode = AgentMode.OFF,
                        engineStatusBanner = msg,
                    )
                }
                !cur.webResearchConsentAccepted -> {
                    val msg = if (resolveIsArabic(cur.appLanguage)) {
                        "قراءة روابط الويب معطّلة للخصوصية دون اتصال. فعّل موافقة البحث على الويب أولاً."
                    } else {
                        "Web link reading is off for offline privacy. Enable Web Research consent first."
                    }
                    cur.copy(
                        singleLinkUrlToRead = null,
                        agentMode = AgentMode.OFF,
                        engineStatusBanner = msg,
                    )
                }
                else -> {
                    cur.copy(
                        singleLinkUrlToRead = if (cur.singleLinkUrlToRead == url) null else url,
                        agentMode = AgentMode.OFF,
                    )
                }
            }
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

    private fun cancelActiveLeaseJobForSessionChange() {
        val job = activeLeaseJob
        activeLeaseJob = null
        if (job != null) {
            leaseScheduler.cancelActiveRun()
            job.cancel()
        }
        pendingEphemeralBatch = null
    }

    /**
     * Single centralized Incognito session artifact wipe (`#200`, `#206`, `#208`):
     * cancels in-flight image leases & voice playback, clears in-memory Incognito indexes/handles/refs,
     * wipes `incognito_gen/`, `shared_media/`, `av_tmp/`, `doc_tmp/`, `offline_audio/`, `camera_captures/`,
     * `image_staging/`, `ar_clean_*`, `exports/incognito_office/`, and RAM thumbnails WITHOUT deleting
     * normal saved chats' `exports/office/` artifacts (unless [clearFullExports] is true for Clear All Data).
     */
    fun clearAllLocalChatsAndMedia() {
        chatSessionEpoch.incrementAndGet()
        pendingSendPrepJob?.cancel()
        pendingSendPrepJob = null
        preparingSendTurn.set(false)
        cancelActiveLeaseJobForSessionChange()
        cancelTypingPrewarm(resetFingerprint = true)
        attachmentPrewarmer.cancelAll(clearCache = true)
        clearPendingAttachmentSourceTracking()
        sessionVideoHandlesByMessageId.clear()
        memoryReflectionJob?.cancel()
        draftDebounceJob?.cancel()
        selectConversationJob?.cancel()
        selectConversationJob = null
        pendingSelectConversationId = null
        creativeStudioJob?.cancel()
        creativeStudioJob = null
        cancelLoadEarlierMessages()
        voiceNotePlaybackJob?.cancel()
        voiceNotePlaybackJob = null
        ttsController.stop()
        if (_ui.value.isGenerating) abortGeneration()
        lastDeletedSnapshot = null
        prefs.activeConversationId = ""
        incognitoActiveFlag.set(false)
        val activePortSnapshot = _ui.value.port
        val activeKeySnapshot = effectiveLocalServiceApiKey(_ui.value)
        val engineRunningSnapshot = _ui.value.telemetry.running
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { historyStore.clearAllConversations() }
            runCatching { memoryRepo.clearAll() }
            runCatching { localLscSearch.wipeAll() }
            runCatching { parallelOrchestrator.clearAllPersistedRuns() }
            runCatching { privacyAgentStore.purgeEphemeralState() }
            runCatching { agentDb.purgeAllPersistedState() }
            runCatching {
                withContext(Dispatchers.Main) {
                    WebViewCuaSecurity.clearProcessWebViewStorage()
                }
            }
            runCatching { FlagReportStore.clearAll(flagStoreFile) }
            runCatching { if (flagStoreFile.exists()) flagStoreFile.delete() }
            runCatching { if (mcpAuditLogger.auditFile.exists()) mcpAuditLogger.auditFile.delete() }
            runCatching { AgentRecoverySettings.deleteRecoverySnapshot(recoveryCheckpointFile) }
            // Wipe Personal Notes (both local fallback store and engine journal, #206)
            runCatching {
                userNotesMutex.withLock {
                    if (engineRunningSnapshot) {
                        val existing = userNotesClient.listNotes(activePortSnapshot, activeKeySnapshot)
                        if (existing.fromEngine) {
                            for (n in existing.notes) {
                                runCatching { userNotesClient.eraseNotePermanently(activePortSnapshot, activeKeySnapshot, n.id) }
                            }
                        }
                    }
                    userNotesClient.clearLocalFallback()
                    val notesDb = File(appContext.filesDir, UserNotesClient.NOTES_DB_FILENAME)
                    if (notesDb.isFile) {
                        LocalScrubbingNotesStore.scrubFileBytesOnDisk(notesDb)
                        notesDb.delete()
                    }
                }
            }
            incognitoDocIndex.clearAllDocumentChunks()
            pinnedEditImageRef = null
            creativeStudioJob?.cancel()
            creativeStudioJob = null
            runCatching { MediaCache.clearExportCache(appContext) }
            clearIncognitoOfficeWorkspace()
            val shredSnap = runCatching {
                kvAeadShredder.shredAndPurgeStateArtifacts(
                    stateDir = repo.stateCacheDir,
                    cacheDir = appContext.cacheDir,
                    purgePersistentSnapshots = true,
                    reason = "clear_all",
                    rearmFreshSession = true,
                    aeadEnabled = prefs.kvAeadEncryptionEnabled,
                )
            }.getOrNull()
            val (engineShredStatus, engineShredConfirmed) = notifyRunningLocalEngineCryptoShred(reason = "clear_all")
            val syncedShredSnap = shredSnap?.copy(
                nativeEngineSyncStatus = engineShredStatus,
                nativeEngineShredConfirmed = engineShredConfirmed,
            )
            runCatching { MediaCache.clearIncognitoImageCache(appContext) }
            runCatching { HarmonyEngineService.clearOrphanedSuspendState(appContext.cacheDir) }
            runCatching { Q4pcCacheManager.clearAllSnapshots(repo.stateCacheDir) }
            runCatching { MediaCache.pruneUnusedMedia(appContext, emptySet()) }
            runCatching { MediaCache.clearMemoryCache() }
            _ui.update {
                it.copy(
                    kvAeadTelemetry = syncedShredSnap ?: it.kvAeadTelemetry,
                    conversations = emptyList(),
                    historySearchQuery = "",
                    lscSearchHits = emptyList(),
                    activeConversationId = "",
                    activeConversationTitle = "New Chat",
                    activeMemorySnapshot = "",
                    activeArtifact = null,
                    flagCount = 0,
                    memories = emptyList(),
                    memoryFeedback = null,
                    userNotes = emptyList(),
                    userNotesSearchQuery = "",
                    userNotesError = "",
                    activeVoiceNoteTranscript = null,
                    voiceNoteSearchQuery = "",
                    waraqaOcrPreview = null,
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
                    queuedPrompts = emptyList(),
                    generatingConversationId = null,
                    unreadConversationIds = emptySet(),
                    needsActionConversationIds = emptySet(),
                    sessionAutoApprovedTools = emptyList(),
                    pendingQuotedReply = null,
                    creativeStudio = CreativeStudioUiState(),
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
        chatSessionEpoch.incrementAndGet()
        pendingSendPrepJob?.cancel()
        pendingSendPrepJob = null
        preparingSendTurn.set(false)
        cancelTypingPrewarm(resetFingerprint = true)
        attachmentPrewarmer.cancelAll(clearCache = true)
        clearPendingAttachmentSourceTracking()
        memoryReflectionJob?.cancel()
        draftDebounceJob?.cancel()
        selectConversationJob?.cancel()
        selectConversationJob = null
        pendingSelectConversationId = null
        creativeStudioJob?.cancel()
        creativeStudioJob = null
        cancelLoadEarlierMessages()
        ttsController.stop()
        if (_ui.value.isGenerating || _ui.value.generatingConversationId != null) abortGeneration()
        clearActiveStreamingState()
        cleanupIncognitoSessionArtifacts(clearFullExports = false)
        incognitoActiveFlag.set(next)
        _ui.update {
            it.copy(
                isIncognito = next,
                isGenerating = false,
                generatingConversationId = null,
                agentMode = AgentMode.OFF,
                singleLinkUrlToRead = null,
                engineStatusBanner = "",
                historyLoadErrorBanner = "",
                trimmedOlderTurnsCount = 0,
                activeConversationId = "",
                activeConversationTitle = if (next) "Temporary Chat" else "New Chat",
                activeMemorySnapshot = "",
                activeArtifact = null,
                activeVoiceNoteTranscript = null,
                voiceNoteSearchQuery = "",
                waraqaOcrPreview = null,
                queuedPrompts = emptyList(),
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
                pendingQuotedReply = null,
                creativeStudio = CreativeStudioUiState(),
            )
        }
    }

    private fun cleanupIncognitoSessionArtifacts(clearFullExports: Boolean = false) {
        cancelActiveLeaseJobForSessionChange()
        voiceNotePlaybackJob?.cancel()
        voiceNotePlaybackJob = null
        val activeVoicePath = _ui.value.activeVoiceNoteTranscript?.audioFilePath
        incognitoDocIndex.clearAllDocumentChunks()
        pinnedEditImageRef = null
        sessionVideoHandlesByMessageId.clear()
        // Cancel active agent tasks and purge Incognito/ephemeral store synchronously BEFORE flipping
        // incognitoActiveFlag so in-flight Incognito tasks can never spill into persistent SQLite (#202 item 7).
        runCatching { parallelOrchestrator.cancelAll() }
        runCatching { privacyAgentStore.purgeEphemeralState() }
        viewModelScope.launch(Dispatchers.Main) {
            runCatching { WebViewCuaSecurity.clearProcessWebViewStorage() }
        }
        viewModelScope.launch(Dispatchers.IO) {
            activeVoicePath?.takeIf { it.isNotBlank() }?.let { path ->
                runCatching { File(path).delete() }
            }
            clearIncognitoOfficeWorkspace()
            if (clearFullExports) {
                runCatching { MediaCache.clearExportCache(appContext) }
            } else {
                runCatching { MediaCache.clearIncognitoExportsOnly(appContext) }
                runCatching { clearStudioExportCache(appContext.cacheDir) }
            }
            val shredSnap = runCatching {
                kvAeadShredder.shredAndPurgeStateArtifacts(
                    stateDir = null,
                    cacheDir = appContext.cacheDir,
                    purgePersistentSnapshots = false,
                    reason = "incognito_exit",
                    rearmFreshSession = true,
                    aeadEnabled = prefs.kvAeadEncryptionEnabled,
                )
            }.getOrNull()
            val (engineShredStatus, engineShredConfirmed) = notifyRunningLocalEngineCryptoShred(reason = "incognito_exit")
            runCatching { MediaCache.clearIncognitoImageCache(appContext) }
            runCatching { HarmonyEngineService.clearOrphanedSuspendState(appContext.cacheDir) }
            if (shredSnap != null) {
                _ui.update {
                    it.copy(
                        kvAeadTelemetry = shredSnap.copy(
                            nativeEngineSyncStatus = engineShredStatus,
                            nativeEngineShredConfirmed = engineShredConfirmed,
                        ),
                    )
                }
            }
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
            val rawPrefix = state.messages.subList(0, idx + 1)
            val ramPrefix = rawPrefix.mapIndexed { i, m -> m.copy(seq = i) }
            val remappedCompUpTo = if (keepCompaction) {
                remapCompactedUpToSeqForFork(rawPrefix.map { it.seq }, state.compactedUpToSeq)
            } else {
                -1
            }
            val compSummary = if (remappedCompUpTo >= 0) state.compactedSummary else ""
            val used = computeContextTokens(ramPrefix, compSummary, remappedCompUpTo)
            _ui.update { cur ->
                cur.copy(
                    activeConversationId = "",
                    activeConversationTitle = "Temporary Chat",
                    messages = ramPrefix,
                    hasEarlierMessages = false,
                    totalMessagesCount = ramPrefix.size,
                    compactedSummary = compSummary,
                    compactedUpToSeq = remappedCompUpTo,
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
        val launchEpoch = chatSessionEpoch.get()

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
            val remappedCompUpTo = if (keepCompaction) {
                remapCompactedUpToSeqForFork(prefixStored.map { it.seq }, state.compactedUpToSeq)
            } else {
                -1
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
                compactedSummary = if (remappedCompUpTo >= 0) state.compactedSummary else "",
                compactedUpToSeq = remappedCompUpTo,
                memorySnapshot = state.activeMemorySnapshot,
            )
            runCatching {
                historyStore.restoreConversationSnapshot(newSummary, clonedStored)
            }
            val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(state.conversations)
            if (chatSessionEpoch.get() != launchEpoch) {
                _ui.update { cur -> cur.copy(conversations = list) }
                return@launch
            }
            val recent = clonedStored.takeLast(ChatHistoryStore.DEFAULT_PAGE_SIZE).map { it.toChatMessage() }
            prefs.activeConversationId = newConvId
            val compSummary = newSummary.compactedSummary
            val compUpTo = newSummary.compactedUpToSeq
            val used = ChatHistoryStore.computeStoredMessagesTokenCount(clonedStored, compSummary, compUpTo)
            _ui.update { cur ->
                if (chatSessionEpoch.get() != launchEpoch) {
                    return@update cur.copy(conversations = list)
                }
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
                    trimmedOlderTurnsCount = 0,
                    historyLoadErrorBanner = "",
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
            stopFullDuplexLiveVoice()
            ttsController.stop()
        }
    }

    fun sendVoiceMessage(spokenText: String) {
        val trimmed = spokenText.trim()
        if (trimmed.isEmpty()) return
        fullDuplexWarmupJob?.cancel()
        fullDuplexWarmupJob = null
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

    fun handleShortcutAction(action: String, requireExplicitConfirmation: Boolean = false) {
        when (action) {
            SHORTCUT_NEW_CHAT -> {
                newChat()
                requestNavigateToChat()
            }
            SHORTCUT_PHOTO_QA -> {
                newChat()
                requestNavigateToChat()
                if (requireExplicitConfirmation || !_ui.value.cameraConsentAccepted) {
                    val msg = if (resolveIsArabic(_ui.value.appLanguage)) {
                        "افتح الكاميرا من داخل التطبيق للمتابعة."
                    } else {
                        "Tap the camera button inside Harmony to capture a photo."
                    }
                    _ui.update { it.copy(engineStatusBanner = msg) }
                } else {
                    _ui.update { it.copy(pendingPhotoQaShortcut = true) }
                }
            }
            SHORTCUT_TOGGLE_API -> {
                if (requireExplicitConfirmation) {
                    val msg = if (resolveIsArabic(_ui.value.appLanguage)) {
                        "تأكيد مطلوب: افتح إعدادات خادم API لتشغيل أو إيقاف المحرك يدوياً."
                    } else {
                        "Confirmation required: open API Hub inside Harmony to start or stop the local engine."
                    }
                    _ui.update { it.copy(engineStatusBanner = msg) }
                } else {
                    if (_ui.value.telemetry.running) stopEngine() else startEngine()
                }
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
            s.customProfiles.any { it.id == s.activeCustomProfileId && it.isTrunkAvailable(s.persistedSafReadUris) }
        val hasTrunk = hasActiveCustom || s.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
        if (hasTrunk) {
            startEngine()
        }
    }

    private fun cacheAttachmentAsync(att: MediaAttachment, isIncognitoOverride: Boolean = false) {
        if (isIncognitoOverride) return
        if (_ui.value.isIncognito) return
        viewModelScope.launch(Dispatchers.IO) {
            if (isIncognitoOverride || _ui.value.isIncognito) return@launch
            for (uri in att.dataUris) {
                MediaCache.saveDataUriToDisk(appContext, uri)
            }
        }
    }

    private fun speculativelyPrewarmImageOcr(att: MediaAttachment) {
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

    private fun speculativelyPrewarmDocumentChunks(doc: AttachedDocument) {
        if (!doc.isLargeDocument || doc.extractedText.isBlank() || !uiForeground.value) return
        val convId = _ui.value.activeConversationId.ifBlank { "__pending_conv__" }
        val chunkKey = SpeculativeAttachmentPrewarmer.buildDocChunksKey(doc)
        attachmentPrewarmer.prewarm(chunkKey) {
            val chunks = DocumentChunker.chunkDocument(convId = convId, doc = doc)
            if (chunks.isEmpty()) null else PrewarmedAttachmentPayload.DocumentChunksPayload(doc.id, chunks)
        }
    }

    fun attachImageUri(uri: Uri) {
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

    fun attachCameraFile(file: File) {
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

    fun attachCameraBitmap(bitmap: Bitmap) {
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

    fun attachVideoUri(uri: Uri) {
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

    fun removeAttachment(index: Int) {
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

    /**
     * Reads any user-picked or shared file (PDF, Markdown, HTML, DOCX/XLSX/PPTX/ODT/EPUB,
     * CSV, JSON, code, plain text) strictly on `Dispatchers.IO` with zero storage permissions.
     * Scanned PDF pages automatically route into `pendingAttachments` for Qwen4's 27L ViT!
     */
    fun attachDocumentUri(uri: Uri, mimeHint: String = "") {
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
                val payload = attachmentPrewarmer.awaitOrCompute(docKey, retainInCache = false) {
                    val res = DocumentReader.readFromUri(
                        context = appContext,
                        uri = uri,
                        mimeHint = resolvedMime,
                        onOcrProgress = { prog ->
                            _ui.update {
                                it.copy(
                                    waraqaOcrProgressLabel = "Waraqa OCR · page ${prog.completedPages}/${prog.totalPages}…",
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

    /**
     * Runs Day-One offline Arabic OCR (Waraqa v1 on ARM64 CPU) directly on pending attached
     * image(s) without loading or unloading Qwen4 — works immediately before any model download!
     */
    fun extractArabicTextFromPendingImages() {
        val attachments = _ui.value.pendingAttachments
        if (attachments.isEmpty() || _ui.value.waraqaOcrRunning) return
        val isAr = resolveIsArabic(_ui.value.appLanguage)
        val strings = stringsForLanguage(isAr)
        viewModelScope.launch {
            _ui.update {
                it.copy(
                    waraqaOcrRunning = true,
                    waraqaOcrProgressLabel = strings.waraqaOcrRunningLabel,
                )
            }
            val refs = attachments.mapNotNull { att ->
                att.dataUris.firstOrNull()?.let { ref -> att.label to ref }
            }
            val pageTexts = ArrayList<String>(refs.size)
            var totalLines = 0
            var totalElapsed = 0.0
            var backendName = ""
            var unavailableError: String? = null

            for ((idx, pair) in refs.withIndex()) {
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

            if (unavailableError != null) {
                _ui.update {
                    it.copy(
                        waraqaOcrRunning = false,
                        waraqaOcrProgressLabel = "",
                        engineStatusBanner = unavailableError,
                    )
                }
                return@launch
            }

            val combined = pageTexts.joinToString("\n\n").trim()
            if (combined.isBlank()) {
                _ui.update {
                    it.copy(
                        waraqaOcrRunning = false,
                        waraqaOcrProgressLabel = "",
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
                it.copy(
                    waraqaOcrRunning = false,
                    waraqaOcrProgressLabel = "",
                    waraqaOcrPreview = WaraqaOcrPreviewState(
                        extractedText = combined,
                        badgeLabel = badge,
                        lineCount = totalLines.coerceAtLeast(1),
                        elapsedMs = totalElapsed,
                        backend = backendName,
                        sourceLabel = refs.firstOrNull()?.first ?: "Photo",
                        sourceImageRef = refs.firstOrNull()?.second.orEmpty(),
                    ),
                )
            }
        }
    }

    fun attachWaraqaOcrPreviewToChat() {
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

    fun dismissWaraqaOcrPreview() {
        _ui.update { it.copy(waraqaOcrPreview = null) }
    }

    /**
     * `waraqa#26` 1-tap Searchable Arabic PDF export: writes into FileProvider-backed
     * `<cacheDir>/exports/waraqa_searchable_<ts>.pdf` preserving stacked Tashkeel diacritics.
     */
    fun exportWaraqaOcrPreviewToSearchablePdf(
        onResult: (com.harmony.qwen4.ocr.WaraqaPdfExportResult) -> Unit,
    ) {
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
        _ui.update { cur ->
            cur.copy(waraqaOcrPreview = cur.waraqaOcrPreview?.copy(exportingPdf = true))
        }
        viewModelScope.launch {
            val res = withContext(Dispatchers.IO) {
                val bmp = MediaCache.loadFullBitmapAsync(appContext, imageRef, maxDim = 2048)
                    ?: return@withContext com.harmony.qwen4.ocr.WaraqaPdfExportResult(
                        ok = false,
                        rc = com.harmony.qwen4.ocr.WaraqaNativeBridge.RC_INVALID_ARGS,
                        error = "Could not reload scanned image for PDF export.",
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
                }
            }
            _ui.update { cur ->
                cur.copy(waraqaOcrPreview = cur.waraqaOcrPreview?.copy(exportingPdf = false))
            }
            onResult(res)
        }
    }

    /**
     * Play-safe `ROLE_ASSISTANT` (`ACTION_ASSIST`) launch handler (`AND-05`, 0 extra permissions).
     */
    fun handleAssistLaunch(
        queryText: String = "",
        assistPackage: String = "",
        launchVoice: Boolean = false,
    ) {
        val cleanQuery = queryText.trim()
        _ui.update { cur ->
            val strings = stringsForLanguage(resolveIsArabic(cur.appLanguage))
            cur.copy(
                composerText = if (cleanQuery.isNotBlank()) cleanQuery else cur.composerText,
                composerExternalVersion = if (cleanQuery.isNotBlank()) cur.composerExternalVersion + 1L else cur.composerExternalVersion,
                navigateToChatNonce = cur.navigateToChatNonce + 1L,
                engineStatusBanner = strings.bannerAssistReady(assistPackage),
            )
        }
    }

    fun removePendingDocument(index: Int) {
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

    private fun cancelLoadEarlierMessages() {
        loadEarlierMessagesToken.incrementAndGet()
        loadEarlierMessagesJob?.cancel()
        loadEarlierMessagesJob = null
        isLoadingEarlierMessages.set(false)
    }

    fun newChat() {
        chatSessionEpoch.incrementAndGet()
        pendingSendPrepJob?.cancel()
        pendingSendPrepJob = null
        preparingSendTurn.set(false)
        cancelActiveLeaseJobForSessionChange()
        cancelTypingPrewarm(resetFingerprint = true)
        attachmentPrewarmer.cancelAll(clearCache = true)
        clearPendingAttachmentSourceTracking()
        memoryReflectionJob?.cancel()
        draftDebounceJob?.cancel()
        selectConversationJob?.cancel()
        selectConversationJob = null
        pendingSelectConversationId = null
        creativeStudioJob?.cancel()
        creativeStudioJob = null
        cancelLoadEarlierMessages()
        ttsController.stop()
        if (_ui.value.isGenerating || _ui.value.generatingConversationId != null) abortGeneration()
        clearActiveStreamingState()
        val prevId = _ui.value.activeConversationId
        val prevDraft = _ui.value.composerText
        val wasIncognito = _ui.value.isIncognito
        if (wasIncognito) {
            cleanupIncognitoSessionArtifacts(clearFullExports = false)
        } else if (prevId.isNotBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { historyStore.saveDraft(prevId, prevDraft) }
            }
        }
        prefs.activeConversationId = ""
        incognitoActiveFlag.set(false)
        _ui.update {
            it.copy(
                isIncognito = false,
                isGenerating = false,
                generatingConversationId = null,
                engineStatusBanner = "",
                historyLoadErrorBanner = "",
                trimmedOlderTurnsCount = 0,
                activeConversationId = "",
                activeConversationTitle = "New Chat",
                activeMemorySnapshot = "",
                activeArtifact = null,
                activeVoiceNoteTranscript = if (wasIncognito) null else it.activeVoiceNoteTranscript,
                voiceNoteSearchQuery = if (wasIncognito) "" else it.voiceNoteSearchQuery,
                waraqaOcrPreview = if (wasIncognito) null else it.waraqaOcrPreview,
                queuedPrompts = if (wasIncognito) emptyList() else it.queuedPrompts,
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
                pendingQuotedReply = null,
                creativeStudio = CreativeStudioUiState(),
            )
        }
    }

    fun clearChat() = newChat()

    fun selectConversation(convId: String) {
        chatSessionEpoch.incrementAndGet()
        pendingSendPrepJob?.cancel()
        pendingSendPrepJob = null
        preparingSendTurn.set(false)
        cancelActiveLeaseJobForSessionChange()
        cancelTypingPrewarm(resetFingerprint = true)
        attachmentPrewarmer.cancelAll(clearCache = true)
        clearPendingAttachmentSourceTracking()
        memoryReflectionJob?.cancel()
        draftDebounceJob?.cancel()
        selectConversationJob?.cancel()
        cancelLoadEarlierMessages()
        ttsController.stop()
        val prevId = _ui.value.activeConversationId
        val prevDraft = _ui.value.composerText
        val wasIncognito = _ui.value.isIncognito
        val keepBackgroundStream = DrawerStatusBadgeResolver.shouldPreserveBackgroundStreamOnSelect(
            isGenerating = _ui.value.isGenerating,
            generatingConversationId = _ui.value.generatingConversationId,
            isIncognito = wasIncognito,
            currentConversationId = prevId,
            targetConversationId = convId,
        )
        if (!keepBackgroundStream) {
            if (_ui.value.isGenerating || _ui.value.generatingConversationId != null) abortGeneration()
            clearActiveStreamingState()
        }
        if (wasIncognito) {
            cleanupIncognitoSessionArtifacts(clearFullExports = false)
        }
        pendingSelectConversationId = convId
        incognitoActiveFlag.set(false)
        selectConversationJob = viewModelScope.launch(Dispatchers.IO) {
            if (!wasIncognito && prevId.isNotBlank() && prevId != convId) {
                runCatching { historyStore.saveDraft(prevId, prevDraft) }
            }
            if (!isActive || pendingSelectConversationId != convId) return@launch
            val windowResult = runCatching {
                historyStore.loadConversationWindow(convId, ChatHistoryStore.DEFAULT_PAGE_SIZE)
            }
            val loadError = windowResult.exceptionOrNull()
            val window = windowResult.getOrNull()
            val conv = window?.summary
                ?: _ui.value.conversations.firstOrNull { it.id == convId }
            val rawStored = window?.recentMessages.orEmpty()
            if (!isActive || pendingSelectConversationId != convId) return@launch
            val rawLoaded = rawStored.map { it.toChatMessage() }.distinctBy { it.id }
            val liveStreamSnap = _activeStreamingMessage.value
            val inFlightMsgIdForConv = if (_ui.value.generatingConversationId == convId && liveStreamSnap.isActive) {
                liveStreamSnap.messageId
            } else {
                null
            }
            val (sanitizedLoaded, orphanIds) = sanitizeLoadedMessages(
                messages = rawLoaded,
                protectedInFlightMessageId = inFlightMsgIdForConv,
            )
            for (orphanId in orphanIds) {
                runCatching { historyStore.deleteMessageById(orphanId) }
            }
            val loaded = if (inFlightMsgIdForConv != null) {
                DrawerStatusBadgeResolver.reconcileReattachedStreamingMessage(
                    loadedMessages = sanitizedLoaded,
                    inFlightMessageId = inFlightMsgIdForConv,
                    inFlightSeq = activeStreamingAssistantSeq.get(),
                    liveContent = liveStreamSnap.content,
                    liveReasoning = liveStreamSnap.reasoning,
                    liveThinkingMs = liveStreamSnap.thinkingMs,
                    liveHasAnswerStarted = liveStreamSnap.hasAnswerStarted,
                    liveLoopStopped = liveStreamSnap.loopStopped,
                    liveToolCalls = liveStreamSnap.toolCalls,
                    liveTtftMs = liveStreamSnap.ttftMs,
                )
            } else {
                sanitizedLoaded
            }
            val totalCount = ((window?.totalMessages ?: 0) - orphanIds.size).coerceAtLeast(loaded.size)
            // [P1-1] Pre-parse newest completed assistant replies off-Main so Frame 1 renders cleanly!
            withContext(Dispatchers.Default) {
                MarkdownParser.preparseBatch(
                    loaded.filter { it.role == "assistant" && !it.redacted && it.content.isNotBlank() }.map { it.content },
                )
            }
            if (!isActive || pendingSelectConversationId != convId) return@launch
            prefs.activeConversationId = convId
            val compSummary = conv?.compactedSummary.orEmpty()
            val compUpTo = conv?.compactedUpToSeq ?: -1
            val used = if (window != null && window.fullContextTokens >= 0) {
                window.fullContextTokens
            } else {
                computeContextTokens(loaded, compSummary, compUpTo)
            }
            val maxCtx = _ui.value.contextMaxTokens
            val errorBanner = formatHistoryLoadErrorBanner(
                error = loadError,
                corruptRowsSkipped = window?.corruptRowsSkipped ?: 0,
                isArabic = resolveIsArabic(_ui.value.appLanguage),
            )
            _ui.update {
                if (pendingSelectConversationId != convId) return@update it
                val isConvGenerating = it.generatingConversationId == convId
                if (!isConvGenerating) {
                    _streamingContextUsedTokens.value = null
                }
                it.copy(
                    isIncognito = false,
                    isGenerating = isConvGenerating,
                    activeConversationId = convId,
                    activeConversationTitle = conv?.title ?: "Chat",
                    activeMemorySnapshot = conv?.memorySnapshot.orEmpty(),
                    activeArtifact = null,
                    activeVoiceNoteTranscript = if (wasIncognito) null else it.activeVoiceNoteTranscript,
                    voiceNoteSearchQuery = if (wasIncognito) "" else it.voiceNoteSearchQuery,
                    waraqaOcrPreview = if (wasIncognito) null else it.waraqaOcrPreview,
                    queuedPrompts = if (wasIncognito) emptyList() else it.queuedPrompts,
                    messages = loaded,
                    hasEarlierMessages = loaded.size < totalCount,
                    totalMessagesCount = totalCount,
                    compactedSummary = compSummary,
                    compactedUpToSeq = compUpTo,
                    composerText = conv?.draftText.orEmpty(),
                    composerExternalVersion = it.composerExternalVersion + 1L,
                    pendingAttachments = emptyList(),
                    pendingDocuments = emptyList(),
                    pendingQuotedReply = null,
                    readingDocumentName = null,
                    lastTtftMs = loaded.lastOrNull { m -> m.role == "assistant" }?.ttftMs,
                    contextUsedTokens = used,
                    trimmedOlderTurnsCount = 0,
                    historyLoadErrorBanner = errorBanner,
                    showContextWarning = used >= (maxCtx * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                    unreadConversationIds = it.unreadConversationIds - convId,
                    needsActionConversationIds = it.needsActionConversationIds - convId,
                )
            }
        }
    }

    fun loadEarlierMessages() {
        val state = _ui.value
        val convId = state.activeConversationId
        if (convId.isBlank() || !state.hasEarlierMessages || state.messages.isEmpty()) return
        if (!isLoadingEarlierMessages.compareAndSet(false, true)) return
        val token = loadEarlierMessagesToken.incrementAndGet()
        val earliestSeq = state.messages.first().seq
        loadEarlierMessagesJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val olderRes = runCatching {
                    historyStore.loadMessagesBefore(convId, earliestSeq, ChatHistoryStore.DEFAULT_PAGE_SIZE)
                }
                val olderErr = olderRes.exceptionOrNull()
                if (olderErr != null) {
                    val msg = formatHistoryLoadErrorBanner(
                        error = olderErr,
                        corruptRowsSkipped = 0,
                        isArabic = resolveIsArabic(_ui.value.appLanguage),
                    )
                    _ui.update { cur ->
                        if (cur.activeConversationId != convId) cur else cur.copy(historyLoadErrorBanner = msg)
                    }
                    return@launch
                }
                val older = olderRes.getOrDefault(emptyList())
                if (older.isEmpty()) {
                    _ui.update { cur ->
                        if (cur.activeConversationId != convId) cur else cur.copy(hasEarlierMessages = false)
                    }
                    return@launch
                }
                val (olderChat, orphanIds) = sanitizeLoadedMessages(older.map { it.toChatMessage() })
                for (orphanId in orphanIds) {
                    runCatching { historyStore.deleteMessageById(orphanId) }
                }
                withContext(Dispatchers.Default) {
                    MarkdownParser.preparseBatch(
                        olderChat.filter { it.role == "assistant" && !it.redacted && it.content.isNotBlank() }.map { it.content },
                    )
                }
                _ui.update { cur ->
                    if (cur.activeConversationId != convId) return@update cur
                    val merged = (olderChat + cur.messages).distinctBy { it.id }
                    val adjustedTotal = (cur.totalMessagesCount - orphanIds.size).coerceAtLeast(merged.size)
                    cur.copy(
                        messages = merged,
                        totalMessagesCount = adjustedTotal,
                        hasEarlierMessages = merged.size < adjustedTotal,
                    )
                }
            } finally {
                if (loadEarlierMessagesToken.get() == token) {
                    isLoadingEarlierMessages.set(false)
                }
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
            val existingChunks = runCatching { historyStore.listDocumentChunks(convId, limit = 1000) }.getOrDefault(emptyList())
            if (existingConv != null) {
                lastDeletedSnapshot = Triple(existingConv, existingMsgs, existingChunks)
            }
            existingMsgs.forEach { sessionVideoHandlesByMessageId.remove(it.id) }
            runCatching { historyStore.deleteConversation(convId) }
            runCatching { localLscSearch.deleteByConversationId(convId) }
            runCatching { Q4pcCacheManager.deleteConversationSnapshots(repo.stateCacheDir, convId) }
            val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(emptyList())
            val deletingActive = _ui.value.activeConversationId == convId
            if (_ui.value.generatingConversationId == convId) {
                withContext(Dispatchers.Main) { abortGeneration() }
            }
            var activeDeleteShredSnap: KvAeadShredTelemetry? = null
            if (deletingActive) {
                attachmentPrewarmer.cancelAll(clearCache = true)
                clearPendingAttachmentSourceTracking()
                if (pendingSelectConversationId == convId) {
                    selectConversationJob?.cancel()
                    selectConversationJob = null
                    pendingSelectConversationId = null
                }
                cancelLoadEarlierMessages()
                prefs.activeConversationId = ""
                val localShred = runCatching {
                    kvAeadShredder.shredAndPurgeStateArtifacts(
                        stateDir = null,
                        cacheDir = appContext.cacheDir,
                        purgePersistentSnapshots = false,
                        reason = "delete_active_chat",
                        rearmFreshSession = true,
                        aeadEnabled = prefs.kvAeadEncryptionEnabled,
                    )
                }.getOrNull()
                val (engStatus, engConfirmed) = notifyRunningLocalEngineCryptoShred(reason = "delete_active_chat")
                activeDeleteShredSnap = localShred?.copy(
                    nativeEngineSyncStatus = engStatus,
                    nativeEngineShredConfirmed = engConfirmed,
                )
            }
            _ui.update { cur ->
                cur.copy(
                    kvAeadTelemetry = activeDeleteShredSnap ?: cur.kvAeadTelemetry,
                    conversations = list,
                    pendingUndoDeleteTitle = existingConv?.title ?: "Chat",
                    activeConversationId = if (deletingActive) "" else cur.activeConversationId,
                    activeConversationTitle = if (deletingActive) "New Chat" else cur.activeConversationTitle,
                    activeArtifact = if (deletingActive) null else cur.activeArtifact,
                    messages = if (deletingActive) emptyList() else cur.messages,
                    hasEarlierMessages = if (deletingActive) false else cur.hasEarlierMessages,
                    totalMessagesCount = if (deletingActive) 0 else cur.totalMessagesCount,
                    compactedSummary = if (deletingActive) "" else cur.compactedSummary,
                    compactedUpToSeq = if (deletingActive) -1 else cur.compactedUpToSeq,
                    composerText = if (deletingActive) "" else cur.composerText,
                    composerExternalVersion = if (deletingActive) cur.composerExternalVersion + 1L else cur.composerExternalVersion,
                    pendingAttachments = if (deletingActive) emptyList() else cur.pendingAttachments,
                    pendingDocuments = if (deletingActive) emptyList() else cur.pendingDocuments,
                    pendingQuotedReply = if (deletingActive) null else cur.pendingQuotedReply,
                    contextUsedTokens = if (deletingActive) 0 else cur.contextUsedTokens,
                    showContextWarning = if (deletingActive) false else cur.showContextWarning,
                    unreadConversationIds = cur.unreadConversationIds - convId,
                    needsActionConversationIds = cur.needsActionConversationIds - convId,
                    queuedPrompts = PromptQueueReducer.clearForConversation(cur.queuedPrompts, convId),
                )
            }
        }
    }

    fun undoDeleteConversation() {
        val snap = lastDeletedSnapshot ?: return
        lastDeletedSnapshot = null
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { historyStore.restoreConversationSnapshot(snap.first, snap.second, snap.third) }
            val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(emptyList())
            _ui.update { it.copy(conversations = list, pendingUndoDeleteTitle = null) }
        }
    }

    fun dismissUndoDelete() {
        lastDeletedSnapshot = null
        _ui.update { it.copy(pendingUndoDeleteTitle = null) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                // Fail-closed (#318): listAllReferencedMediaRefs throws if any JSON column is corrupt,
                // aborting prune instead of deleting valid media. Also union in-memory active/staged
                // refs and apply the recency grace window (#346).
                val persistedRefs = historyStore.listAllReferencedMediaRefs()
                val cur = _ui.value
                val activeInMemoryRefs = buildSet {
                    addAll(persistedRefs)
                    for (m in cur.messages) {
                        addAll(m.mediaRefs)
                        addAll(m.generatedImageRefs)
                    }
                    for (att in cur.pendingAttachments) {
                        att.dataUris.forEach { uri ->
                            if (MediaCache.isSafeMediaRef(uri)) add(uri)
                        }
                    }
                }
                MediaCache.pruneUnusedMedia(appContext, activeInMemoryRefs)
            }
        }
    }

    fun setHistorySearchQuery(query: String) {
        _ui.update {
            it.copy(
                historySearchQuery = query,
                lscSearchHits = if (query.isBlank()) emptyList() else it.lscSearchHits,
            )
        }
        searchDebounceJob?.cancel()
        searchDebounceJob = viewModelScope.launch(Dispatchers.IO) {
            if (query.isNotBlank()) delay(150L)
            val list = runCatching { historyStore.listConversations(query) }.getOrDefault(emptyList())
            val lscHits = if (query.isNotBlank()) {
                runCatching { searchLocalLsc(query, limit = 8) }.getOrDefault(emptyList())
            } else {
                emptyList()
            }
            _ui.update { it.copy(conversations = list, lscSearchHits = lscHits) }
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
        val launchEpoch = chatSessionEpoch.get()
        val launchIncognito = state.isIncognito

        _ui.update { it.copy(isCompacting = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                awaitDeferredStartupHydration()
                if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito) {
                    _ui.update { it.copy(isCompacting = false) }
                    return@launch
                }
                val hydrated = _ui.value
                val allStored = if (!launchIncognito && convId.isNotBlank()) {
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
                        apiKey = if (state.endpointMode == EndpointMode.CUSTOM_URL) {
                            hydrated.customEndpointApiKey
                        } else {
                            effectiveLocalServiceApiKey(hydrated)
                        },
                    )
                    val acc = StringBuilder()
                    withTimeoutOrNull(45_000L) {
                        try {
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
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Throwable) {
                            // Fall back to extractive summary below
                        }
                    }
                    generatedSummary = stripThinkTagsForSummary(acc.toString())
                }

                if (chatSessionEpoch.get() != launchEpoch || _ui.value.isIncognito != launchIncognito || _ui.value.activeConversationId != convId) {
                    _ui.update { it.copy(isCompacting = false) }
                    return@launch
                }

                val finalSummary = generatedSummary.ifBlank {
                    ConversationCompactor.buildExtractiveFallbackSummary(
                        olderMessages = sourceForSummary,
                        existingSummary = existingSummary,
                    )
                }

                val refreshedMemorySnap = if (!launchIncognito && state.memoryEnabled) {
                    val activeMems = runCatching { memoryRepo.listActive() }.getOrDefault(state.memories)
                    MemoryPromptComposer.buildSessionCoreSnapshot(activeMems).text
                } else {
                    ""
                }
                if (!launchIncognito && convId.isNotBlank() && chatSessionEpoch.get() == launchEpoch) {
                    runCatching {
                        historyStore.saveCompaction(convId, finalSummary, split.upToSeq)
                        historyStore.saveMemorySnapshot(convId, refreshedMemorySnap)
                    }
                }
                val refreshed = if (launchIncognito) {
                    _ui.value.conversations
                } else {
                    runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(_ui.value.conversations)
                }
                val precomputedFullUsed = if (!launchIncognito && convId.isNotBlank() && _ui.value.hasEarlierMessages) {
                    runCatching {
                        historyStore.computeConversationTokenCount(convId, finalSummary, split.upToSeq)
                    }.getOrNull()
                } else {
                    null
                }
                _ui.update { cur ->
                    if (chatSessionEpoch.get() != launchEpoch || cur.activeConversationId != convId || cur.isIncognito != launchIncognito) {
                        return@update cur.copy(isCompacting = false)
                    }
                    val used = precomputedFullUsed ?: computeContextTokens(cur.messages, finalSummary, split.upToSeq)
                    cur.copy(
                        isCompacting = false,
                        compactedSummary = finalSummary,
                        compactedUpToSeq = split.upToSeq,
                        activeMemorySnapshot = if (cur.isIncognito) "" else refreshedMemorySnap,
                        conversations = refreshed,
                        contextUsedTokens = used,
                        trimmedOlderTurnsCount = 0,
                        showContextWarning = used >= (cur.contextMaxTokens * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                    )
                }
            } catch (ce: CancellationException) {
                _ui.update { it.copy(isCompacting = false) }
                throw ce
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
        val currentSpeaking = _ui.value.speakingMessageId
        if (currentSpeaking == messageId) {
            stopSpeaking()
            return
        }
        if (!_ui.value.neuralVoiceTtsEnabled) {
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
            val voiceLease = runCatching {
                leaseScheduler.prepareForVoicePhase(
                    phase = VoiceTurnPhase.TTS_SPEAKING,
                    threads = offlineAudioOrchestrator.configuredThreads,
                )
            }.getOrNull()
            try {
                offlineAudioOrchestrator.speakOrFallback(
                    text = markdownText,
                    neuralVoiceEnabled = true,
                    speed = speed,
                    isArabicUi = isAr,
                    voicePreset = voicePreset,
                    supertonic3StepsOverride = _ui.value.supertonic3Steps,
                    onFallbackToSystemTts = {
                        fellBack = true
                        ttsController.speak(messageId, markdownText)
                    },
                )
            } finally {
                if (voiceLease != null) {
                    runCatching { leaseScheduler.completeVoicePhase(voiceLease) }
                }
            }
            if (!fellBack) {
                _ui.update { cur ->
                    if (cur.speakingMessageId == messageId) cur.copy(speakingMessageId = null) else cur
                }
            }
        }
    }

    fun stopSpeaking() {
        neuralTtsJob?.cancel()
        neuralTtsJob = null
        OfflineAudioOrchestrator.stopActivePlayback()
        ttsController.stop()
        _ui.update { cur ->
            if (cur.speakingMessageId != null) cur.copy(speakingMessageId = null) else cur
        }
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
            val windowResult = if (activeId.isNotBlank()) {
                runCatching {
                    historyStore.loadConversationWindow(activeId, ChatHistoryStore.DEFAULT_PAGE_SIZE)
                }
            } else {
                null
            }
            val loadError = windowResult?.exceptionOrNull()
            val window = windowResult?.getOrNull()
            val activeConv = window?.summary ?: list.firstOrNull { it.id == activeId }
            val rawMsgs = window?.recentMessages?.map { it.toChatMessage() }.orEmpty()
            val (msgs, orphanIds) = sanitizeLoadedMessages(rawMsgs)
            for (orphanId in orphanIds) {
                runCatching { historyStore.deleteMessageById(orphanId) }
            }
            val totalCount = ((window?.totalMessages ?: 0) - orphanIds.size).coerceAtLeast(msgs.size)
            // [P1-1] Pre-parse newest completed assistant turns off-Main before first UI paint!
            withContext(Dispatchers.Default) {
                MarkdownParser.preparseBatch(
                    msgs.filter { it.role == "assistant" && !it.redacted && it.content.isNotBlank() }.map { it.content },
                )
            }
            val compSummary = activeConv?.compactedSummary.orEmpty()
            val compUpTo = activeConv?.compactedUpToSeq ?: -1
            val used = if (window != null && window.fullContextTokens >= 0) {
                window.fullContextTokens
            } else {
                computeContextTokens(msgs, compSummary, compUpTo)
            }
            val maxCtx = prefs.maxContext
            val errorBanner = formatHistoryLoadErrorBanner(
                error = loadError,
                corruptRowsSkipped = window?.corruptRowsSkipped ?: 0,
                isArabic = resolveIsArabic(_ui.value.appLanguage),
            )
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
                    historyLoadErrorBanner = errorBanner,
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
        isIncognitoOverride: Boolean = false,
        checkpointCoordinator: StreamTurnCheckpointCoordinator? = null,
    ) {
        if (isIncognitoOverride) return
        if (_ui.value.isIncognito || convId.isBlank()) return
        val now = System.currentTimeMillis()
        val modelProfile = _ui.value.telemetry.modelProfile
        val existingCreated = _ui.value.conversations.firstOrNull { it.id == convId }?.createdAtMs ?: now
        val lastPromptTok = allLoadedMessages.lastOrNull { it.promptTokens > 0 }?.promptTokens ?: 0
        val lastCompTok = allLoadedMessages.lastOrNull { it.completionTokens > 0 }?.completionTokens ?: 0
        viewModelScope.launch(Dispatchers.IO) {
            if (isIncognitoOverride) return@launch
            runCatching {
                val writeTurnToDb: suspend () -> Unit = {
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
                }
                if (checkpointCoordinator != null) {
                    HarmonyStreamKeepAliveService.withTeardownWakeLockGrace(appContext) {
                        checkpointCoordinator.runFinalWrite(writeTurnToDb)
                    }
                } else {
                    writeTurnToDb()
                }
                val refreshed = historyStore.listConversations(_ui.value.historySearchQuery)
                _ui.update { it.copy(conversations = refreshed) }
            }
        }
    }

    private fun persistActiveConversation(
        convId: String,
        title: String,
        messages: List<ChatMessage>,
        isIncognitoOverride: Boolean = false,
        checkpointCoordinator: StreamTurnCheckpointCoordinator? = null,
    ) {
        if (isIncognitoOverride) return
        if (_ui.value.isIncognito || convId.isBlank()) return
        val now = System.currentTimeMillis()
        val modelProfile = _ui.value.telemetry.modelProfile
        val existingCreated = _ui.value.conversations.firstOrNull { it.id == convId }?.createdAtMs ?: now
        val lastPromptTok = messages.lastOrNull { it.promptTokens > 0 }?.promptTokens ?: 0
        val lastCompTok = messages.lastOrNull { it.completionTokens > 0 }?.completionTokens ?: 0
        viewModelScope.launch(Dispatchers.IO) {
            if (isIncognitoOverride) return@launch
            runCatching {
                val writeConvToDb: suspend () -> Unit = {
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
                }
                if (checkpointCoordinator != null) {
                    HarmonyStreamKeepAliveService.withTeardownWakeLockGrace(appContext) {
                        checkpointCoordinator.runFinalWrite(writeConvToDb)
                    }
                } else {
                    writeConvToDb()
                }
                val refreshed = historyStore.listConversations(_ui.value.historySearchQuery)
                _ui.update { it.copy(conversations = refreshed) }
            }
        }
    }

    fun setQuotedReply(message: ChatMessage) {
        val draft = QuoteComposerFormatter.buildQuoteDraft(
            messageId = message.id,
            authorRole = message.role,
            rawContent = message.content,
        ) ?: return
        _ui.update { it.copy(pendingQuotedReply = draft) }
    }

    fun clearQuotedReply() {
        _ui.update { it.copy(pendingQuotedReply = null) }
    }

    fun queueFollowUpPrompt(rawPrompt: String = _ui.value.composerText) {
        val state = _ui.value
        val composed = QuoteComposerFormatter.composePromptWithQuote(state.pendingQuotedReply, rawPrompt)
        if (composed.isBlank()) return
        if (!state.isGenerating) {
            _ui.update { it.copy(pendingQuotedReply = null) }
            sendMessageInternal(rawPrompt = composed, clearComposer = true)
            return
        }
        val convKey = state.activeConversationId.ifBlank { "active_draft" }
        val nextQueue = PromptQueueReducer.enqueue(
            queue = state.queuedPrompts,
            rawText = composed,
            conversationId = convKey,
            mode = QueuedPromptMode.SEND_NEXT,
            nowMs = System.currentTimeMillis(),
        )
        _ui.update {
            it.withExternalComposerText("").copy(
                queuedPrompts = nextQueue,
                pendingQuotedReply = null,
            )
        }
    }

    private fun abortGenerationForSteer() {
        val supersededTurnId = activeTurnId.get()
        val liveMsgId = _activeStreamingMessage.value.messageId
        val fallbackAssistantId = _ui.value.messages.lastOrNull { it.role == "assistant" }?.id.orEmpty()
        val targetMsgId = liveMsgId.ifBlank { fallbackAssistantId }
        if (supersededTurnId > 0L) {
            steerSupersededTurnIds.add(supersededTurnId)
        }
        abortGeneration()
        if (targetMsgId.isNotBlank()) {
            _ui.update { cur ->
                cur.copy(
                    messages = applySteerSupersedeToMessages(cur.messages, targetMsgId),
                    needsActionConversationIds = cur.needsActionConversationIds - cur.activeConversationId,
                )
            }
        }
    }

    private fun cancelPendingSendPrepForSteer() {
        pendingSendPrepJob?.cancel()
        pendingSendPrepJob = null
        preparingSendTurn.set(false)
    }

    fun steerWithPrompt(rawPrompt: String = _ui.value.composerText) {
        val state = _ui.value
        val composed = QuoteComposerFormatter.composePromptWithQuote(state.pendingQuotedReply, rawPrompt)
        if (composed.isBlank()) return
        cancelPendingSendPrepForSteer()
        _ui.update { it.withExternalComposerText("").copy(pendingQuotedReply = null) }
        if (state.isGenerating || state.generatingConversationId != null) {
            abortGenerationForSteer()
        }
        sendMessageInternal(rawPrompt = composed, clearComposer = true)
    }

    fun steerQueuedPrompt(itemId: String) {
        val state = _ui.value
        val item = state.queuedPrompts.firstOrNull { it.id == itemId } ?: return
        cancelPendingSendPrepForSteer()
        _ui.update { it.copy(queuedPrompts = PromptQueueReducer.remove(it.queuedPrompts, itemId)) }
        if (state.isGenerating || state.generatingConversationId != null) {
            abortGenerationForSteer()
        }
        sendMessageInternal(rawPrompt = item.text, clearComposer = false)
    }

    fun editQueuedPrompt(itemId: String) {
        val state = _ui.value
        val item = state.queuedPrompts.firstOrNull { it.id == itemId } ?: return
        _ui.update {
            it.withExternalComposerText(item.text).copy(
                queuedPrompts = PromptQueueReducer.remove(it.queuedPrompts, itemId),
            )
        }
    }

    fun removeQueuedPrompt(itemId: String) {
        _ui.update { it.copy(queuedPrompts = PromptQueueReducer.remove(it.queuedPrompts, itemId)) }
    }

    fun sendMessage() {
        val state = _ui.value
        val composed = QuoteComposerFormatter.composePromptWithQuote(state.pendingQuotedReply, state.composerText)
        if (state.pendingQuotedReply != null) {
            _ui.update { it.copy(pendingQuotedReply = null) }
        }
        sendMessageInternal(
            rawPrompt = composed,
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
        // Single-flight local NPU guard: if a different background chat is still streaming, finish/stop it cleanly before starting here.
        val bgGenConvId = _ui.value.generatingConversationId
        if (bgGenConvId != null && bgGenConvId != _ui.value.activeConversationId) {
            abortGeneration()
        }
        cancelTypingPrewarm(resetFingerprint = true)
        memoryReflectionJob?.cancel()
        if (autoSanityInFlight) {
            siliconSanityJob?.cancel()
            autoSanityInFlight = false
            _ui.update { it.copy(siliconSanityRunning = false) }
        }
        val state = _ui.value
        val atts = explicitAttachments ?: state.pendingAttachments
        val docs = if (explicitAttachments == null) state.pendingDocuments else emptyList()
        val prompt = resolveEffectivePrompt(rawPrompt, atts.isNotEmpty(), docs.isNotEmpty())
        if ((prompt.isEmpty() && atts.isEmpty() && docs.isEmpty()) || state.isGenerating) return
        if (!preparingSendTurn.compareAndSet(false, true)) return

        val largeDocs = docs.filter { it.extractedText.isNotBlank() && it.isLargeDocument }
        val prewarmedChunksByDocId = HashMap<String, List<DocumentChunk>>(largeDocs.size)
        var needsAsyncDocChunkJoin = false
        for (doc in largeDocs) {
            val cached = (
                attachmentPrewarmer.peekCached(
                    SpeculativeAttachmentPrewarmer.buildDocChunksKey(doc),
                ) as? PrewarmedAttachmentPayload.DocumentChunksPayload
                )?.chunks
            if (cached != null) {
                prewarmedChunksByDocId[doc.id] = cached
            } else {
                needsAsyncDocChunkJoin = true
            }
        }

        // [P0-1] Move SQLite FTS4 memory recall, Turn-0 large-document scoring, AND follow-up document
        // retrieval (both SQLite AND Incognito RAM index) strictly onto Dispatchers.IO so tapping Send
        // NEVER runs document BM25 or SQLite queries on the UI Main thread.
        val needsZoneBRecallIo = !state.isIncognito && state.memoryEnabled && prompt.isNotBlank() && state.memories.isNotEmpty()
        val needsLargeDocTurn0Io = largeDocs.isNotEmpty()
        val needsFollowUpDocIo = prompt.isNotBlank() && largeDocs.isEmpty() && (
            if (state.isIncognito) {
                incognitoDocIndex.hasDocumentChunks(state.activeConversationId)
            } else {
                state.activeConversationId.isNotBlank()
            }
            )

        if (!needsAsyncDocChunkJoin && !needsLargeDocTurn0Io && !needsZoneBRecallIo && !needsFollowUpDocIo) {
            try {
                completeSendMessageInternal(
                    state = state,
                    atts = atts,
                    docs = docs,
                    prompt = prompt,
                    clearComposer = clearComposer,
                    voiceMode = voiceMode,
                    explicitAttachments = explicitAttachments,
                    prewarmedChunksByDocId = prewarmedChunksByDocId,
                )
            } finally {
                preparingSendTurn.set(false)
            }
            return
        }

        // Join any in-flight speculative document chunking AND run SQLite/InMemory document & memory
        // retrieval off-main-thread on Dispatchers.IO so tapping Send stays 100% jank-free!
        val initialConvId = state.activeConversationId
        val launchEpoch = chatSessionEpoch.get()
        val launchIncognito = state.isIncognito
        val initialSessionMemorySnapshot = when {
            launchIncognito || !state.memoryEnabled -> ""
            state.messages.isEmpty() && state.activeMemorySnapshot.isBlank() ->
                MemoryPromptComposer.buildSessionCoreSnapshot(state.memories).text
            else -> state.activeMemorySnapshot
        }
        val initialPriorRecalled = state.messages.map { it.recalledContext }
        pendingSendPrepJob?.cancel()
        pendingSendPrepJob = viewModelScope.launch {
            try {
                val targetConvId = initialConvId.ifBlank { UUID.randomUUID().toString() }
                for (doc in largeDocs) {
                    if (prewarmedChunksByDocId.containsKey(doc.id)) continue
                    val chunkKey = SpeculativeAttachmentPrewarmer.buildDocChunksKey(doc)
                    val payload = attachmentPrewarmer.awaitOrCompute(chunkKey) {
                        val computed = DocumentChunker.chunkDocument(convId = targetConvId, doc = doc)
                        PrewarmedAttachmentPayload.DocumentChunksPayload(documentId = doc.id, chunks = computed)
                    } as? PrewarmedAttachmentPayload.DocumentChunksPayload
                    if (payload != null) {
                        prewarmedChunksByDocId[doc.id] = payload.chunks
                    }
                }
                val (preFetchedZoneB, preFetchedLargeDocBlocks, preFetchedFollowUp) = withContext(Dispatchers.IO) {
                    val zoneB = if (needsZoneBRecallIo) {
                        val alreadyInjected = MemoryPromptComposer.collectAlreadyInjectedNormalizedBullets(
                            memorySnapshot = initialSessionMemorySnapshot,
                            priorRecalledContexts = initialPriorRecalled,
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

                    val alreadyInjectedChunkIds = DocumentPromptComposer.collectAlreadyInjectedChunkIds(initialPriorRecalled).toMutableSet()
                    val largeDocBlocks = ArrayList<String>(largeDocs.size)
                    for (doc in largeDocs) {
                        val rawPrewarmed = prewarmedChunksByDocId[doc.id]
                        val chunks = if (rawPrewarmed != null) {
                            if (rawPrewarmed.firstOrNull()?.convId == targetConvId) {
                                rawPrewarmed
                            } else {
                                rawPrewarmed.map { it.copy(convId = targetConvId) }
                            }
                        } else {
                            DocumentChunker.chunkDocument(convId = targetConvId, doc = doc)
                        }
                        if (chunks.isNotEmpty()) {
                            val queryBackend = if (launchIncognito) {
                                incognitoDocIndex.insertDocumentChunks(chunks)
                                incognitoDocIndex
                            } else {
                                runCatching { historyStore.insertDocumentChunks(chunks) }
                                InMemoryDocumentChunkIndex().apply { insertDocumentChunks(chunks) }
                            }
                            val block = DocumentPromptComposer.selectAndBuildLargeDocumentBlock(
                                doc = doc,
                                allChunks = chunks,
                                backend = queryBackend,
                                convId = targetConvId,
                                userPrompt = prompt,
                                alreadyInjectedIds = alreadyInjectedChunkIds,
                                isInitialAttach = true,
                            )
                            if (block.isNotBlank()) {
                                largeDocBlocks += block
                                alreadyInjectedChunkIds += DocumentPromptComposer.collectAlreadyInjectedChunkIds(listOf(block))
                            }
                        }
                    }

                    val followUp = if (needsFollowUpDocIo) {
                        val followUpBackend = if (launchIncognito) incognitoDocIndex else historyStore
                        runCatching {
                            DocumentPromptComposer.retrieveFollowUpChunksBlock(
                                backend = followUpBackend,
                                convId = targetConvId,
                                userPrompt = prompt,
                                alreadyInjectedIds = alreadyInjectedChunkIds,
                            )
                        }.getOrDefault("")
                    } else {
                        ""
                    }
                    Triple(zoneB, largeDocBlocks, followUp)
                }
                val freshState = _ui.value
                if (
                    chatSessionEpoch.get() != launchEpoch ||
                    freshState.isIncognito != launchIncognito ||
                    freshState.isGenerating ||
                    freshState.activeConversationId != initialConvId
                ) {
                    return@launch
                }
                completeSendMessageInternal(
                    state = freshState,
                    atts = atts,
                    docs = docs,
                    prompt = prompt,
                    clearComposer = clearComposer,
                    voiceMode = voiceMode,
                    explicitAttachments = explicitAttachments,
                    prewarmedChunksByDocId = prewarmedChunksByDocId,
                    overrideConvId = targetConvId,
                    preFetchedZoneBRecall = preFetchedZoneB,
                    preFetchedLargeDocBlocks = preFetchedLargeDocBlocks,
                    preFetchedFollowUpDocBlock = preFetchedFollowUp,
                )
            } finally {
                preparingSendTurn.set(false)
            }
        }
    }

    private fun completeSendMessageInternal(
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
    ) {
        val incognito = state.isIncognito
        val convId = overrideConvId?.takeIf { it.isNotBlank() }
            ?: state.activeConversationId.ifBlank { UUID.randomUUID().toString() }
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

        // Zone B — Session-Deduplicated Per-Turn FTS Recall (pre-fetched strictly on Dispatchers.IO; 0 for Incognito!)
        val zoneBRecall = if (!incognito && state.memoryEnabled && prompt.isNotBlank() && state.memories.isNotEmpty()) {
            preFetchedZoneBRecall ?: MemoryPromptComposer.ZoneBRecall("", emptyList(), 0)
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
        // Large-doc BM25 scoring & follow-up retrieval are pre-fetched strictly on Dispatchers.IO above.
        val docContextParts = ArrayList<String>()
        var attachedLargeDocThisTurn = false

        for (doc in docs) {
            if (doc.extractedText.isBlank()) continue
            if (!doc.isLargeDocument) {
                docContextParts += DocumentPromptComposer.buildSmallDocumentBlock(doc)
            } else {
                attachedLargeDocThisTurn = true
            }
        }
        if (!preFetchedLargeDocBlocks.isNullOrEmpty()) {
            docContextParts += preFetchedLargeDocBlocks
        }
        if (!attachedLargeDocThisTurn && !preFetchedFollowUpDocBlock.isNullOrBlank()) {
            docContextParts += preFetchedFollowUpDocBlock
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
        if (!incognito) {
            val videoHandles = collectActiveVideoHandles(listOf(userMsg))
            if (videoHandles.isNotEmpty()) {
                if (sessionVideoHandlesByMessageId.size >= MAX_SESSION_VIDEO_HANDLE_ENTRIES) {
                    sessionVideoHandlesByMessageId.clear()
                }
                sessionVideoHandlesByMessageId[userMsg.id] = videoHandles
            }
        }

        // Google Play AI-Generated Content policy: deterministic on-device pre-inference guard for severe harms
        val safety = ContentSafetyFilter.evaluate(prompt, isArabicUi = resolveIsArabic(state.appLanguage))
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
            if (explicitAttachments == null) {
                clearPendingAttachmentSourceTracking()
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
                hasAttachedPhoto = atts.any { it.kind == MediaAttachment.Kind.IMAGE } || !pinnedEditImageRef.isNullOrBlank(),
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
                if (explicitAttachments == null) {
                    clearPendingAttachmentSourceTracking()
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

        val assistantMsg = ChatMessage(seq = nextSeq + 1, role = "assistant", interrupted = true)
        val updatedHistory = state.messages + userMsg + assistantMsg

        val selectedAgentMode = resolveEffectiveAgentMode(
            requestedMode = state.agentMode,
            isIncognito = incognito,
            voiceMode = voiceMode,
        )
        val selectedSingleUrl = if (voiceMode || incognito || selectedAgentMode != AgentMode.OFF) {
            null
        } else {
            state.singleLinkUrlToRead
        }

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
        if (explicitAttachments == null) {
            clearPendingAttachmentSourceTracking()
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
            hasAttachedDocuments = docs.isNotEmpty(),
        )
    }

    fun regenerateFrom(assistantMessageId: String) {
        val state = _ui.value
        if (state.isGenerating) return
        val idx = state.messages.indexOfFirst { it.id == assistantMessageId }
        if (idx <= 0) return
        val prefix = state.messages.subList(0, idx)
        val targetAssistant = state.messages[idx]
        val targetSeq = targetAssistant.seq
        val convId = state.activeConversationId.ifBlank { UUID.randomUUID().toString() }
        val convTitle = state.activeConversationTitle
        val clearCompaction = state.compactedUpToSeq >= targetSeq
        val supersededIds = state.messages.subList(idx, state.messages.size).map { it.id }.toSet()
        val lastUser = prefix.lastOrNull()?.takeIf { it.role == "user" }
        val priorMessagesBeforeUser = if (lastUser != null) prefix.dropLast(1) else prefix
        val priorGenRef = priorMessagesBeforeUser
            .lastOrNull { it.generatedImageRefs.isNotEmpty() && !it.redacted }
            ?.generatedImageRefs?.lastOrNull()
        val retryImgIntent = if (lastUser != null) {
            ImageOrchestrator.detectUserImageIntent(
                prompt = lastUser.content,
                hasAttachedPhoto = lastUser.attachments.isNotEmpty() || lastUser.mediaRefs.isNotEmpty(),
                latestGeneratedImageRef = priorGenRef,
            )
        } else {
            null
        }
        if (lastUser != null && shouldRouteRegenerateToImagePipeline(
                targetHadImageState = targetAssistant.imageGenState != null || targetAssistant.generatedImageRefs.isNotEmpty(),
                detectedImageIntent = retryImgIntent != null,
            )
        ) {
            val isArUi = resolveIsArabic(state.appLanguage)
            val imgSafety = ContentSafetyFilter.evaluateImageRequest(
                rawUserPrompt = lastUser.content,
                rewrittenPrompt = "",
                isPhotoEdit = retryImgIntent?.isEdit == true,
                isArabicUi = isArUi,
            )
            if (!state.isIncognito) {
                viewModelScope.launch(Dispatchers.IO) {
                    runCatching {
                        historyStore.deleteMessagesFromSeq(convId, targetSeq)
                        localLscSearch.deleteByIds(supersededIds)
                        if (clearCompaction) historyStore.saveCompaction(convId, "", -1)
                    }
                }
            }
            if (!imgSafety.allowed) {
                val safeRefusal = ChatMessage(
                    seq = targetSeq,
                    role = "assistant",
                    content = imgSafety.refusalMessage,
                    hasAnswerStarted = true,
                )
                val updatedHistory = prefix + safeRefusal
                _ui.update {
                    it.copy(
                        activeConversationId = convId,
                        messages = updatedHistory,
                        compactedSummary = if (clearCompaction) "" else it.compactedSummary,
                        compactedUpToSeq = if (clearCompaction) -1 else it.compactedUpToSeq,
                        isGenerating = false,
                        engineStatusBanner = "",
                    )
                }
                if (!state.isIncognito) {
                    persistIncrementalTurn(convId, convTitle, listOf(safeRefusal), updatedHistory)
                }
                return
            }
            if (clearCompaction) {
                _ui.update { it.copy(compactedSummary = "", compactedUpToSeq = -1) }
            }
            startConversationalImageGeneration(
                convId = convId,
                convTitle = convTitle,
                sessionMemorySnapshot = state.activeMemorySnapshot,
                snapshotToPersist = null,
                priorMessages = priorMessagesBeforeUser,
                userMsg = lastUser,
                rawPrompt = lastUser.content,
                aspectRatio = retryImgIntent?.aspectRatio ?: targetAssistant.generatedImageAspect.ifBlank { "1:1" },
                referenceMediaRef = retryImgIntent?.referenceMediaRef ?: lastUser.mediaRefs.firstOrNull(),
                isPhotoEdit = retryImgIntent?.isEdit == true,
                isIncognito = state.isIncognito,
                clearComposer = false,
                clearPendingAttachments = false,
            )
            return
        }
        val freshAssistant = ChatMessage(seq = targetSeq, role = "assistant", interrupted = true)
        val updatedHistory = prefix + freshAssistant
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
        val preDbWork: (suspend () -> Unit)? = if (!state.isIncognito) {
            {
                withContext(Dispatchers.IO) {
                    runCatching {
                        historyStore.deleteMessagesFromSeq(convId, targetSeq)
                        localLscSearch.deleteByIds(supersededIds)
                        if (clearCompaction) historyStore.saveCompaction(convId, "", -1)
                    }
                }
                persistIncrementalTurn(convId, convTitle, listOf(freshAssistant), updatedHistory)
            }
        } else {
            null
        }
        val hadMedia = prefix.lastOrNull()?.let { it.attachments.isNotEmpty() || it.mediaRefs.isNotEmpty() } == true
        launchAssistantGeneration(
            convId = convId,
            convTitle = convTitle,
            promptHistory = prefix,
            assistantMsgId = freshAssistant.id,
            hadMedia = hadMedia,
            preGenerationDbWork = preDbWork,
        )
    }

    /**
     * 1-tap recovery for interrupted mid-stream replies (`[P1-2]` / `[P1-3]`):
     * - If the interrupted message is empty, regenerates the turn cleanly via [regenerateFrom].
     * - If partial text was preserved, clears its interrupted flag and seamlessly continues right
     *   after the partial output without repeating or losing earlier tokens.
     */
    fun continueInterruptedMessage(assistantMessageId: String) {
        val state = _ui.value
        if (state.isGenerating) return
        val target = state.messages.firstOrNull { it.id == assistantMessageId && it.role == "assistant" } ?: return
        if (target.content.isBlank()) {
            regenerateFrom(assistantMessageId)
            return
        }
        val cleared = target.copy(interrupted = false)
        _ui.update { cur ->
            cur.copy(messages = cur.messages.map { if (it.id == assistantMessageId) cleared else it })
        }
        if (!state.isIncognito && state.activeConversationId.isNotBlank()) {
            persistIncrementalTurn(
                convId = state.activeConversationId,
                title = state.activeConversationTitle,
                touchedMessages = listOf(cleared),
                allLoadedMessages = _ui.value.messages,
            )
        }
        val prompt = if (resolveIsArabic(state.appLanguage)) {
            "أكمل مباشرة من حيث توقف ردك السابق دون تكرار ما كتبته بالفعل."
        } else {
            "Continue directly from where your previous response stopped without repeating earlier text."
        }
        sendMessageWithPrompt(prompt)
    }

    fun editAndResend(userMessageId: String, newText: String) {
        val trimmed = newText.trim()
        val state = _ui.value
        if (trimmed.isEmpty() || state.isGenerating) return
        val idx = state.messages.indexOfFirst { it.id == userMessageId && it.role == "user" }
        if (idx < 0) return
        val oldMsg = state.messages[idx]
        val supersededIds = state.messages.subList(idx, state.messages.size).map { it.id }.toSet()
        // Clear pre-edit recalled context & web search sources so stale context never leaks into the edited prompt.
        val editedUser = oldMsg.copy(
            content = trimmed,
            recalledContext = "",
            sources = emptyList(),
        )
        val prefix = state.messages.subList(0, idx) + editedUser
        val convId = state.activeConversationId.ifBlank { UUID.randomUUID().toString() }
        val convTitle = if (state.isIncognito) {
            "Temporary Chat"
        } else if (idx == 0 && !state.hasEarlierMessages) {
            ChatHistoryStore.autoTitleFromPrompt(trimmed, editedUser.attachmentLabels)
        } else {
            state.activeConversationTitle
        }
        val clearCompaction = state.compactedUpToSeq >= editedUser.seq

        // Google Play mandatory pre-inference safety guard on editAndResend (#206 P0-1)
        val safety = ContentSafetyFilter.evaluate(trimmed, isArabicUi = resolveIsArabic(state.appLanguage))
        if (!safety.allowed) {
            val safeRefusal = ChatMessage(
                seq = editedUser.seq + 1,
                role = "assistant",
                content = safety.refusalMessage,
                hasAnswerStarted = true,
            )
            val blockedHistory = prefix + safeRefusal
            _ui.update {
                it.copy(
                    activeConversationId = convId,
                    activeConversationTitle = convTitle,
                    messages = blockedHistory,
                    compactedSummary = if (clearCompaction) "" else it.compactedSummary,
                    compactedUpToSeq = if (clearCompaction) -1 else it.compactedUpToSeq,
                    isGenerating = false,
                    engineStatusBanner = "",
                )
            }
            if (!state.isIncognito) {
                viewModelScope.launch(Dispatchers.IO) {
                    runCatching {
                        historyStore.deleteMessagesFromSeq(convId, editedUser.seq)
                        localLscSearch.deleteByIds(supersededIds)
                        if (clearCompaction) historyStore.saveCompaction(convId, "", -1)
                    }
                    persistIncrementalTurn(convId, convTitle, listOf(editedUser, safeRefusal), blockedHistory)
                }
            }
            return
        }

        val freshAssistant = ChatMessage(seq = editedUser.seq + 1, role = "assistant", interrupted = true)
        val updatedHistory = prefix + freshAssistant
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
        val preDbWork: (suspend () -> Unit)? = if (!state.isIncognito) {
            {
                withContext(Dispatchers.IO) {
                    runCatching {
                        historyStore.deleteMessagesFromSeq(convId, editedUser.seq)
                        localLscSearch.deleteByIds(supersededIds)
                        if (clearCompaction) historyStore.saveCompaction(convId, "", -1)
                    }
                }
                persistIncrementalTurn(convId, convTitle, listOf(editedUser, freshAssistant), updatedHistory)
            }
        } else {
            null
        }
        launchAssistantGeneration(
            convId = convId,
            convTitle = convTitle,
            promptHistory = prefix,
            assistantMsgId = freshAssistant.id,
            hadMedia = editedUser.attachments.isNotEmpty() || editedUser.mediaRefs.isNotEmpty(),
            preGenerationDbWork = preDbWork,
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
        hasAttachedDocuments: Boolean = false,
        preGenerationDbWork: (suspend () -> Unit)? = null,
    ) {
        cancelTypingPrewarm(resetFingerprint = true)
        val turnId = activeTurnId.incrementAndGet()
        val state = _ui.value
        val isIncognitoTurn = state.isIncognito
        val launchEpoch = chatSessionEpoch.get()
        val activeMemSnap = if (isIncognitoTurn || !state.memoryEnabled) "" else state.activeMemorySnapshot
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
        val initialWindow = ConversationCompactor.buildBoundedWireMessages(
            allMessages = compactable,
            compactedSummary = state.compactedSummary,
            compactedUpToSeq = state.compactedUpToSeq,
            rsiDirective = composedDirective,
            maxContextTokens = state.contextMaxTokens,
        )

        val startedMs = SystemClock.elapsedRealtime()
        var firstTokMs: Long? = null
        val thinkTracker = StreamingThinkTracker()
        val speechQueue = if (voiceMode) SentenceSpeechQueue() else null
        if (voiceMode) {
            ttsController.beginStreamingTurn(assistantMsgId)
        }
        val toolCallsAcc = mutableListOf<ToolCallRecord>()
        var loopTriggered = false
        val assistantSeq = state.messages.firstOrNull { it.id == assistantMsgId }?.seq
            ?: ((promptHistory.lastOrNull()?.seq ?: -1) + 1)
        val priorTokensOverride = if (state.hasEarlierMessages && state.contextUsedTokens > 0) {
            val latestUserExtra = promptHistory.lastOrNull()?.let {
                ContextMeter.estimateTokens(it.content) + 4
            } ?: 0
            (state.contextUsedTokens + latestUserExtra).coerceAtLeast(0)
        } else {
            null
        }
        val contextTracker = StreamingContextTokenTracker.fromConversation(
            messages = state.messages,
            streamingMessageId = assistantMsgId,
            compactedSummary = state.compactedSummary,
            compactedUpToSeq = state.compactedUpToSeq,
            priorTokensOverride = priorTokensOverride,
        )
        var ttftPublishedToRootUi = false
        var warningPublishedToRootUi = _ui.value.showContextWarning
        var lastVoiceCaptionPushMs = 0L
        var lastCheckpointMs = startedMs
        var lastCheckpointChars = 0
        val checkpointCoordinator = StreamTurnCheckpointCoordinator()

        _activeStreamingMessage.value = ActiveStreamingMessageState(messageId = assistantMsgId)
        _activeStreamingContent.value = ""
        _activeStreamingReasoning.value = ""
        _streamingContextUsedTokens.value = null
        activeStreamingAssistantSeq.set(assistantSeq)
        _ui.update { cur ->
            cur.copy(
                generatingConversationId = convId.ifBlank { cur.activeConversationId.ifBlank { null } },
                unreadConversationIds = cur.unreadConversationIds - convId,
                needsActionConversationIds = cur.needsActionConversationIds - convId,
            )
        }

        val liveTokPerSecRef = AtomicReference<Double?>(null)
        val liveCompletionTokensRef = AtomicInteger(0)
        var latestStreamTelemetry: EngineTelemetry? = null
        val telemetryThrottle = StreamingTelemetryThrottle()
        val reasoningLoopGate = LoopBreakerCadenceGate()
        val contentLoopGate = LoopBreakerCadenceGate()

        val coalescer = StreamingTokenCoalescer(
            scope = viewModelScope,
            intervalMs = FRAME_COALESCE_MS,
            clockMs = { SystemClock.elapsedRealtime() },
        ) { snap ->
            if (activeTurnId.get() != turnId) return@StreamingTokenCoalescer
            val tcSnap = toolCallsAcc.toList()
            val tMs = thinkTracker.elapsedThinkingMs(snap.timestampMs)
            val ansStarted = thinkTracker.hasFirstAnswerToken
            val fTok = firstTokMs
            val lStopped = loopTriggered
            val liveTps = liveTokPerSecRef.get()
            val estimatedCompletion = if (snap.contentEstimatedTokens >= 0 && snap.reasoningEstimatedTokens >= 0) {
                snap.contentEstimatedTokens + snap.reasoningEstimatedTokens
            } else {
                0
            }
            val liveCompletionTok = liveCompletionTokensRef.get().takeIf { it > 0 } ?: estimatedCompletion
            val used = if (snap.contentEstimatedTokens >= 0 && snap.reasoningEstimatedTokens >= 0) {
                contextTracker.estimateTotalFromCounts(snap.contentEstimatedTokens, snap.reasoningEstimatedTokens)
            } else {
                contextTracker.estimateTotal(snap.content, snap.reasoning)
            }

            if (!snap.isFinal) {
                // Hot streaming path ([P0-7] + [D2-5]): publish ONLY to dedicated active-card StateFlows
                // (including live tok/s & token count -> ZERO 12.5-41.6 Hz root HarmonyUiState / cur.messages clones!).
                _activeStreamingMessage.value = ActiveStreamingMessageState(
                    messageId = assistantMsgId,
                    content = snap.content,
                    reasoning = snap.reasoning,
                    thinkingMs = tMs,
                    hasAnswerStarted = ansStarted,
                    loopStopped = lStopped,
                    toolCalls = tcSnap,
                    ttftMs = fTok,
                    tokPerSec = liveTps,
                    completionTokens = liveCompletionTok,
                )
                _activeStreamingContent.value = snap.content
                _activeStreamingReasoning.value = snap.reasoning
                val curSnap = _ui.value
                val isViewingThisTurn = curSnap.activeConversationId == convId && curSnap.isIncognito == isIncognitoTurn
                if (isViewingThisTurn) {
                    _streamingContextUsedTokens.value = used
                }

                // [P1-3] Periodic off-Main SQLite checkpointing (~1.5 s or >= 256 chars) so force-stop /
                // kill -9 :app mid-stream preserves partial assistant text cleanly instead of 100% loss!
                val totalChars = snap.content.length + snap.reasoning.length
                val shouldCheckpoint = !isIncognitoTurn &&
                    convId.isNotBlank() &&
                    totalChars > lastCheckpointChars &&
                    (
                        (lastCheckpointChars == 0 && totalChars >= STREAM_FIRST_CHECKPOINT_MIN_CHARS) ||
                            (totalChars - lastCheckpointChars) >= STREAM_CHECKPOINT_CHAR_DELTA ||
                            (snap.timestampMs - lastCheckpointMs) >= STREAM_CHECKPOINT_INTERVAL_MS
                        )
                if (shouldCheckpoint && !checkpointCoordinator.isFinalized) {
                    val ckContent = snap.content
                    val ckReasoning = snap.reasoning
                    val ckThinkingMs = tMs
                    val ckToolCalls = tcSnap
                    val ckTtft = fTok
                    val launched = checkpointCoordinator.launchCheckpoint(
                        scope = viewModelScope,
                        dispatcher = Dispatchers.IO,
                    ) {
                        val baseMsg = _ui.value.messages.firstOrNull { it.id == assistantMsgId }
                            ?: ChatMessage(id = assistantMsgId, seq = assistantSeq, role = "assistant")
                        val ckStored = baseMsg.copy(
                            content = ckContent,
                            reasoning = ckReasoning,
                            thinkingMs = ckThinkingMs,
                            toolCalls = ckToolCalls,
                            ttftMs = baseMsg.ttftMs ?: ckTtft,
                            interrupted = true,
                        ).toStoredMessage(convId, baseMsg.seq)
                        runCatching { historyStore.upsertMessage(ckStored) }
                    }
                    if (launched) {
                        lastCheckpointMs = snap.timestampMs
                        lastCheckpointChars = totalChars
                    }
                }

                if (isViewingThisTurn) {
                    val shouldPublishTtft = fTok != null && !ttftPublishedToRootUi
                    val nowOverWarn = used >= (curSnap.contextMaxTokens * ContextMeter.SOFT_WARNING_THRESHOLD).toInt()
                    val shouldPublishWarn = nowOverWarn && !warningPublishedToRootUi
                    val shouldPublishVoiceCaption = voiceMode &&
                        snap.content != curSnap.liveVoiceCaptionAssistant &&
                        (snap.timestampMs - lastVoiceCaptionPushMs) >= 120L
                    if (shouldPublishTtft || shouldPublishWarn || shouldPublishVoiceCaption) {
                        if (shouldPublishTtft) ttftPublishedToRootUi = true
                        if (shouldPublishWarn) warningPublishedToRootUi = true
                        if (shouldPublishVoiceCaption) lastVoiceCaptionPushMs = snap.timestampMs
                        _ui.update { cur ->
                            if (cur.activeConversationId != convId || cur.isIncognito != isIncognitoTurn) {
                                return@update cur
                            }
                            cur.copy(
                                lastTtftMs = if (shouldPublishTtft) fTok else cur.lastTtftMs,
                                contextUsedTokens = if (shouldPublishWarn) used else cur.contextUsedTokens,
                                showContextWarning = if (shouldPublishWarn) true else cur.showContextWarning,
                                liveVoiceCaptionAssistant = if (shouldPublishVoiceCaption) snap.content else cur.liveVoiceCaptionAssistant,
                            )
                        }
                    }
                }
                return@StreamingTokenCoalescer
            }

            // Final turn commit: write exact accumulated message into root HarmonyUiState once and clear hot flows.
            _ui.update { cur ->
                val matchesActiveUi = (cur.activeConversationId == convId && cur.isIncognito == isIncognitoTurn)
                if (!matchesActiveUi) return@update cur
                val existing = cur.messages.firstOrNull { it.id == assistantMsgId }
                val finalizedMsg = (existing ?: ChatMessage(id = assistantMsgId, seq = assistantSeq, role = "assistant")).copy(
                    reasoning = snap.reasoning,
                    content = snap.content,
                    thinkingMs = tMs,
                    hasAnswerStarted = ansStarted,
                    loopStopped = lStopped,
                    toolCalls = tcSnap,
                    ttftMs = existing?.ttftMs ?: fTok,
                    tokPerSec = liveTps ?: existing?.tokPerSec,
                    completionTokens = liveCompletionTokensRef.get().takeIf { it > 0 }
                        ?: existing?.completionTokens?.takeIf { it > 0 }
                        ?: estimatedCompletion,
                )
                val updated = DrawerStatusBadgeResolver.upsertFinalizedAssistantMessage(
                    messages = cur.messages,
                    assistantMessage = finalizedMsg,
                )
                cur.copy(
                    messages = updated,
                    lastTtftMs = fTok ?: cur.lastTtftMs,
                    contextUsedTokens = used,
                    showContextWarning = used >= (cur.contextMaxTokens * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                    liveVoiceCaptionAssistant = if (voiceMode) snap.content else cur.liveVoiceCaptionAssistant,
                )
            }
            clearActiveStreamingState()
        }

        streamJob?.cancel()
        streamJob = viewModelScope.launch {
            awaitDeferredStartupHydration()
            val hydratedState = _ui.value
            val endpoint = EndpointConfig(
                mode = state.endpointMode,
                localPort = state.port,
                customBaseUrl = state.customEndpointUrl,
                apiKey = if (state.endpointMode == EndpointMode.CUSTOM_URL) {
                    hydratedState.customEndpointApiKey
                } else {
                    effectiveLocalServiceApiKey(hydratedState)
                },
            )
            var completedPreparedAgentTurn: SerialAgentRunner.PreparedAgentTurn? = null
            var lastPromptTokens = 0
            var lastCompletionTokens = 0
            var lastTokPerSec = 0.0
            var latestAgentSteps: List<AgentStep> = emptyList()
            val turnTouchedOfficePaths = LinkedHashSet<String>()
            var streamEncounteredError = false
            var streamInterrupted = false
            var streamFailureDetail = ""
            var hitCompactionTrim = false
            var voiceTtsTurnLeasePrepared = false
            val keepAliveAcquired = endpoint.mode != EndpointMode.DEMO_REPLAY
            if (keepAliveAcquired) {
                acquireStreamKeepAlive(if (isIncognitoTurn) "" else convTitle)
            }
            try {
                // Serialize any preceding SQLite truncation (editAndResend / regenerateFrom) strictly
                // BEFORE streaming begins so DB deletes can never race with new assistant writes.
                preGenerationDbWork?.invoke()
                // Auto-reload :engine transparently if it auto-unloaded after 15m idle and local trunk exists
                if (endpoint.mode == EndpointMode.LOCAL_NPU && !(_ui.value.telemetry.running && _ui.value.telemetry.modelLoaded)) {
                    val hasActiveCustom = state.activeCustomProfileId.isNotBlank() &&
                        state.customProfiles.any { it.id == state.activeCustomProfileId && it.isTrunkAvailable(state.persistedSafReadUris) }
                    val hasTrunk = hasActiveCustom || state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
                    if (hasTrunk) {
                        if (!_ui.value.telemetry.running && !engineStartOrRunning.get()) {
                            startEngine()
                        }
                        // [P0-1] + [D2-7]: reactive readiness await (<1 ms on broadcast, 50 ms fallback,
                        // short-circuiting early if startEngine() fails fatally or user tapped Stop!)
                        awaitEngineModelReady(
                            telemetryFlow = _ui.map { it.telemetry },
                            timeoutMs = 30_000L,
                            fallbackPollMs = ENGINE_READY_FALLBACK_POLL_MS,
                            shouldAbort = {
                                userRequestedEngineStop.get() ||
                                    (!engineStartOrRunning.get() && !_ui.value.telemetry.running)
                            },
                            probeHealth = { api.fetchHealth(state.port, endpoint.apiKey) },
                        )
                    }
                }

                // [P0-2] Eliminate pagination split-brain: when SQLite holds earlier pages beyond UI's
                // 60-message window, load the full uncompacted prompt window directly from SQLite on IO!
                val effectivePromptHistory: List<ChatMessage> = if (
                    state.hasEarlierMessages && !isIncognitoTurn && convId.isNotBlank()
                ) {
                    val fullWindowStored = withContext(Dispatchers.IO) {
                        runCatching {
                            historyStore.loadPromptWindowMessages(
                                convId = convId,
                                compactedUpToSeq = state.compactedUpToSeq,
                                maxPromptTokens = ConversationCompactor.computeMaxPromptTokens(state.contextMaxTokens),
                            )
                        }.getOrDefault(emptyList())
                    }
                    if (fullWindowStored.isNotEmpty()) {
                        val inMemById = promptHistory.associateBy { it.id }
                        val maxPromptSeq = promptHistory.lastOrNull()?.seq ?: Int.MAX_VALUE
                        val merged = fullWindowStored
                            .filter { it.id != assistantMsgId && it.seq <= maxPromptSeq }
                            .map { sm -> inMemById[sm.id] ?: sm.toChatMessage() }
                            .toMutableList()
                        for (pm in promptHistory) {
                            if (merged.none { it.id == pm.id }) {
                                merged += pm
                            }
                        }
                        merged.sortBy { it.seq }
                        merged
                    } else {
                        promptHistory
                    }
                } else {
                    promptHistory
                }

                val baseCompactable = if (effectivePromptHistory !== promptHistory) {
                    effectivePromptHistory.map {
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
                } else {
                    compactable
                }

                val hydratedWindow = if (hadMedia && effectivePromptHistory.lastOrNull()?.let { it.attachments.isEmpty() && it.mediaRefs.isNotEmpty() } == true) {
                    val lastUser = effectivePromptHistory.last()
                    val hydratedUris = lastUser.mediaRefs.mapNotNull { ref -> MediaCache.loadDataUriFromRef(appContext, ref) }
                    if (hydratedUris.isNotEmpty()) {
                        val hydratedAtt = listOf(
                            MediaAttachment(
                                kind = MediaAttachment.Kind.IMAGE,
                                label = lastUser.attachmentLabels.firstOrNull() ?: "Photo",
                                dataUris = hydratedUris,
                            ),
                        )
                        val updatedHistory = effectivePromptHistory.dropLast(1) + lastUser.copy(attachments = hydratedAtt)
                        ConversationCompactor.buildBoundedWireMessages(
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
                            maxContextTokens = state.contextMaxTokens,
                        )
                    } else {
                        ConversationCompactor.buildBoundedWireMessages(
                            allMessages = baseCompactable,
                            compactedSummary = state.compactedSummary,
                            compactedUpToSeq = state.compactedUpToSeq,
                            rsiDirective = composedDirective,
                            maxContextTokens = state.contextMaxTokens,
                        )
                    }
                } else if (effectivePromptHistory !== promptHistory) {
                    ConversationCompactor.buildBoundedWireMessages(
                        allMessages = baseCompactable,
                        compactedSummary = state.compactedSummary,
                        compactedUpToSeq = state.compactedUpToSeq,
                        rsiDirective = composedDirective,
                        maxContextTokens = state.contextMaxTokens,
                    )
                } else {
                    initialWindow
                }

                var finalWireMsgs = hydratedWindow.messages
                // Hybrid Vision + Waraqa Arabic OCR Auto-Grounding (CPU-only, never unloads Qwen4;
                // silently skips non-Arabic photos / low-conf / disabled toggle; keeps user bubble clean!)
                if (hadMedia && state.hybridArabicVisionGrounding && endpoint.mode != EndpointMode.DEMO_REPLAY) {
                    val lastUserMsg = promptHistory.lastOrNull { it.role == "user" }
                    val imageRefs = buildList {
                        lastUserMsg?.attachments
                            ?.filter { it.kind == MediaAttachment.Kind.IMAGE }
                            ?.forEach { att -> att.dataUris.firstOrNull()?.let { add(it) } }
                        if (isEmpty() && lastUserMsg != null) {
                            addAll(lastUserMsg.mediaRefs)
                        }
                    }
                    if (imageRefs.isNotEmpty()) {
                        // V8 2-Stage Quran Mushaf Photo Pipeline (Q4VLOCR Nuqta-0.8B -> /v1/harmony/quran/tajweed)
                        var mushafTriggered = false
                        val vlocrModelFile = runCatching { WaraqaOcrService.findInstalledVlocrModel(appContext) }.getOrNull()
                        val userPromptForMushaf = lastUserMsg?.content.orEmpty()
                        if (vlocrModelFile != null && WaraqaNativeBridge.isNativeAvailable) {
                            val firstRef = imageRefs.first()
                            val mushafRes = try {
                                val bmp = MediaCache.loadFullBitmapAsync(appContext, firstRef, maxDim = 2048)
                                if (bmp == null) {
                                    null
                                } else {
                                    try {
                                        if (!QuranMushafPipeline.shouldAttemptMushafVlocr(bmp.width, bmp.height, userPromptForMushaf)) {
                                            null
                                        } else {
                                            val w = bmp.width
                                            val h = bmp.height
                                            // [P2-4] Row-striped RGBA extraction eliminates the 16 MiB full-frame IntArray double copy!
                                            val rgba = extractBitmapToRgbaBytesStriped(
                                                bitmap = bmp,
                                                compositeAlphaOnWhite = true,
                                            )
                                            val localTajweedClient = if (state.telemetry.running) {
                                                quranTajweedClient
                                            } else {
                                                QuranTajweedEndpointClient.Unavailable
                                            }
                                            val localVerifyClient = if (state.telemetry.running) {
                                                quranVerifyClient
                                            } else {
                                                QuranVerifyEndpointClient.Unavailable
                                            }
                                            QuranMushafPipeline.runThreeStagePipeline(
                                                vlocrModelPath = vlocrModelFile.absolutePath,
                                                rgbaBytes = rgba,
                                                width = w,
                                                height = h,
                                                userPrompt = userPromptForMushaf,
                                                enginePort = state.port,
                                                engineApiKey = effectiveLocalServiceApiKey(state),
                                                verifyClient = localVerifyClient,
                                                tajweedClient = localTajweedClient,
                                            )
                                        }
                                    } finally {
                                        if (!bmp.isRecycled) bmp.recycle()
                                    }
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                            if (mushafRes != null && mushafRes.triggered && activeTurnId.get() == turnId) {
                                mushafTriggered = true
                                finalWireMsgs = QuranMushafPipeline.enrichWireMessages(finalWireMsgs, mushafRes)
                                val isArUi = resolveIsArabic(state.appLanguage)
                                val badge = stringsForLanguage(isArUi).quranMushafStatusPill(
                                    elapsedMs = mushafRes.ocrElapsedMs,
                                    tajweedVerified = mushafRes.tajweedEndpointUsed,
                                )
                                val targetUserId = lastUserMsg?.id
                                if (targetUserId != null) {
                                    _ui.update { cur ->
                                        cur.copy(
                                            messages = cur.messages.map { m ->
                                                if (m.id == targetUserId) m.copy(visionGroundingBadge = badge) else m
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        if (!mushafTriggered) {
                            val decision = try {
                                if (!WaraqaOcrService.isAvailable(appContext)) {
                                    WaraqaVisionGrounder.GroundingDecision(
                                        triggered = false,
                                        skipReason = "ocr_unavailable",
                                    )
                                } else {
                                    val ocrResults = ArrayList<WaraqaPageResult>(imageRefs.size)
                                    for (ref in imageRefs) {
                                        val ocrKey = SpeculativeAttachmentPrewarmer.buildOcrKeyForMediaRef(ref)
                                        val prewarmed = attachmentPrewarmer.awaitOrCompute(ocrKey) {
                                            val bmp = MediaCache.loadFullBitmapAsync(appContext, ref, maxDim = 2048)
                                                ?: return@awaitOrCompute null
                                            val pageRes = try {
                                                WaraqaOcrService.recognizeBitmap(appContext, bmp, autoOrient = true)
                                            } finally {
                                                if (!bmp.isRecycled) bmp.recycle()
                                            }
                                            PrewarmedAttachmentPayload.OcrPayload(pageRes)
                                        } as? PrewarmedAttachmentPayload.OcrPayload
                                        if (prewarmed != null) {
                                            ocrResults += prewarmed.pageResult
                                        }
                                    }
                                    WaraqaVisionGrounder.evaluateMultiPage(
                                        results = ocrResults,
                                        enabled = state.hybridArabicVisionGrounding,
                                    )
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                            if (decision != null && decision.triggered && activeTurnId.get() == turnId) {
                                finalWireMsgs = WaraqaVisionGrounder.enrichWireMessages(finalWireMsgs, decision)
                                val isArUi = resolveIsArabic(state.appLanguage)
                                val badge = WaraqaVisionGrounder.formatStatusPill(
                                    elapsedMs = decision.elapsedMs,
                                    isArabic = isArUi,
                                )
                                val targetUserId = lastUserMsg?.id
                                if (targetUserId != null) {
                                    _ui.update { cur ->
                                        cur.copy(
                                            messages = cur.messages.map { m ->
                                                if (m.id == targetUserId) m.copy(visionGroundingBadge = badge) else m
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                var preparedAgentTurn: SerialAgentRunner.PreparedAgentTurn? = null
                val latestUserMsg = promptHistory.lastOrNull { it.role == "user" }
                val latestUserPrompt = DocumentPromptComposer.stripDocumentTagsForWebQuery(
                    latestUserMsg?.content.orEmpty(),
                )
                val rawDocContext = DocumentPromptComposer.stripMemoryContextForIncognito(
                    latestUserMsg?.recalledContext.orEmpty(),
                ).trim()
                val attachedDocContext = if (
                    rawDocContext.contains("<attached_file", ignoreCase = true) ||
                    rawDocContext.contains("<document_chunks", ignoreCase = true)
                ) {
                    rawDocContext
                } else {
                    ""
                }
                val turnHasAttachedDocs = hasAttachedDocuments || attachedDocContext.isNotBlank()
                val latestUserAttachments = latestUserMsg?.attachments.orEmpty()
                val modelId = state.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" }

                fun publishAgentProgress(steps: List<AgentStep>, sources: List<WebSource>? = null) {
                    if (activeTurnId.get() != turnId) return
                    latestAgentSteps = steps
                    updateAssistantMessage(assistantMsgId) { m ->
                        m.copy(
                            agentSteps = steps,
                            sources = sources ?: m.sources,
                        )
                    }
                }

                // Hard privacy invariant (#26 / V4.1 [P0-1]): Temporary / Incognito Chat AND
                // unconsented offline privacy (webResearchConsentAccepted == false) block ALL
                // outbound web research (singleLinkUrl, WEB_SEARCH, DEEP_RESEARCH, Serial Team web).
                val isIncognitoTurn = state.isIncognito
                val allowOutboundWeb = !voiceMode && !isIncognitoTurn && state.webResearchConsentAccepted
                val effectiveAgentMode = resolveEffectiveAgentMode(
                    requestedMode = agentMode,
                    isIncognito = isIncognitoTurn,
                    voiceMode = voiceMode,
                    webResearchConsentAccepted = state.webResearchConsentAccepted,
                )
                val effectiveSingleLinkUrl = if (allowOutboundWeb) singleLinkUrl else null
                val skipWebSearchForLocalDocs = shouldSkipWebSearchForAttachedDocuments(
                    agentMode = effectiveAgentMode,
                    hasAttachedDocuments = turnHasAttachedDocs,
                    rawUserPrompt = latestUserPrompt,
                )

                val tavilyKey = cachedTavilyApiKey
                val effectiveSearxng = state.searxngUrl.ifBlank { state.customSearchEndpoint }
                val allowJsReader = allowOutboundWeb && state.webResearchConsentAccepted && state.jsMarkdownReaderEnabled
                val isDeviceOffline = allowOutboundWeb &&
                    NetworkMonitor.currentNetworkStatus(appContext) == NetworkStatus.OFFLINE
                if (allowOutboundWeb && effectiveSingleLinkUrl != null) {
                    val prepared = SerialAgentRunner.prepareSingleUrlRead(
                        userPrompt = latestUserPrompt,
                        url = effectiveSingleLinkUrl,
                        baseDirective = composedDirective,
                        searchProvider = state.webSearchProvider,
                        tavilyApiKey = tavilyKey,
                        jsMarkdownReaderEnabled = allowJsReader,
                        isOffline = isDeviceOffline,
                        onStepsUpdate = { steps, srcs -> publishAgentProgress(steps, srcs) },
                    )
                    preparedAgentTurn = prepared
                    finalWireMsgs = mergeAttachedDocumentContextIntoWireMessages(
                        preparedWireMessages = prepared.wireMessages,
                        attachedDocContext = attachedDocContext,
                        userAttachments = latestUserAttachments,
                    )
                } else if (allowOutboundWeb && effectiveAgentMode == AgentMode.WEB_SEARCH && !skipWebSearchForLocalDocs) {
                    val prepared = SerialAgentRunner.prepareWebSearch(
                        userPrompt = latestUserPrompt,
                        customSearchEndpoint = effectiveSearxng,
                        baseDirective = composedDirective,
                        searchProvider = state.webSearchProvider,
                        tavilyApiKey = tavilyKey,
                        tavilySearchDepth = state.tavilySearchDepth,
                        jsMarkdownReaderEnabled = allowJsReader,
                        isOffline = isDeviceOffline,
                        onStepsUpdate = { steps, srcs -> publishAgentProgress(steps, srcs) },
                    )
                    preparedAgentTurn = prepared
                    finalWireMsgs = mergeAttachedDocumentContextIntoWireMessages(
                        preparedWireMessages = prepared.wireMessages,
                        attachedDocContext = attachedDocContext,
                        userAttachments = latestUserAttachments,
                    )
                } else if (allowOutboundWeb && effectiveAgentMode == AgentMode.DEEP_RESEARCH) {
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
                        isOffline = isDeviceOffline,
                        onStepsUpdate = { steps, srcs -> publishAgentProgress(steps, srcs) },
                    )
                    preparedAgentTurn = prepared
                    finalWireMsgs = mergeAttachedDocumentContextIntoWireMessages(
                        preparedWireMessages = prepared.wireMessages,
                        attachedDocContext = attachedDocContext,
                        userAttachments = latestUserAttachments,
                    )
                } else if (!voiceMode && effectiveAgentMode == AgentMode.SERIAL_TEAM) {
                    val allowTeamWeb = !isIncognitoTurn && state.webResearchConsentAccepted && state.serialTeamWebEnabled
                    val serialTeamPrompt = if (!allowTeamWeb && attachedDocContext.isNotBlank()) {
                        "Attached Local Document Context:\n$attachedDocContext\n\n$latestUserPrompt"
                    } else {
                        latestUserPrompt
                    }
                    val prepared = SerialAgentRunner.prepareSerialTeam(
                        userPrompt = serialTeamPrompt,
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
                    finalWireMsgs = mergeAttachedDocumentContextIntoWireMessages(
                        preparedWireMessages = prepared.wireMessages,
                        attachedDocContext = attachedDocContext,
                        userAttachments = latestUserAttachments,
                    )
                }

                if (activeTurnId.get() != turnId) return@launch

                // Built-in 100% offline pure-Kotlin Office document tools (.docx / .xlsx / .pptx)
                // Scoped strictly to the current conversation so unrelated chats preserve .q4pc L0 prefix caching!
                val touchedOfficePaths = turnTouchedOfficePaths
                val turnOfficeToolset = OfficeDocumentToolset(
                    workspaceDirProvider = { officeWorkspaceDir(isIncognitoTurn) },
                    onFileTouched = { touched -> touchedOfficePaths += touched.file.absolutePath },
                )
                val conversationHasOfficeContext = hasConversationOfficeContext(promptHistory)
                val exposeOfficeTools = endpoint.mode != EndpointMode.DEMO_REPLAY &&
                    OfficeDocumentToolset.shouldExposeToolsForTurn(
                        userPrompt = latestUserPrompt,
                        attachedOfficeFileNames = latestUserMsg?.attachmentLabels.orEmpty(),
                        workspaceHasOfficeFiles = conversationHasOfficeContext,
                    )
                val officeSystemPrompt = if (exposeOfficeTools) {
                    withContext(Dispatchers.IO) { turnOfficeToolset.buildQwenToolSystemPrompt() }
                } else {
                    ""
                }
                val officeOpenAiTools = if (exposeOfficeTools) {
                    turnOfficeToolset.buildOpenAiToolsJson()
                } else {
                    null
                }

                // Built-in 100% offline deterministic Classical Arabic Prosody (علم العروض) verifier
                // Scoped strictly to poetry/prosody turns so unrelated chats keep .q4pc L0 prefix caching intact!
                val conversationHasPoetryContext = hasConversationPoetryContext(promptHistory)
                val exposeProsodyTool = endpoint.mode != EndpointMode.DEMO_REPLAY &&
                    ArabicProsodyToolset.shouldExposeToolForTurn(
                        userPrompt = latestUserPrompt,
                        conversationHasPoetryContext = conversationHasPoetryContext,
                    )
                val prosodySystemPrompt = if (exposeProsodyTool) {
                    ArabicProsodyToolset.buildQwenToolSystemPrompt()
                } else {
                    ""
                }
                val prosodyOpenAiTools = if (exposeProsodyTool) {
                    ArabicProsodyToolset.buildOpenAiToolsJson()
                } else {
                    null
                }

                // Built-in 100% offline Agentic Video Temporal Zoom (`video_inspect_clip`)
                // Scoped strictly to conversations with an active attached video so non-video chats
                // pay 0 extra prompt tokens and keep Harmony's `.q4pc` Sticky L0 prefix cache intact!
                val activeConversationVideos = collectActiveVideoHandles(
                    messages = effectivePromptHistory,
                    sessionFallbackByMessageId = if (isIncognitoTurn) emptyMap() else sessionVideoHandlesByMessageId,
                )
                val turnVideoZoomToolset = VideoZoomToolset(
                    activeVideosProvider = { activeConversationVideos },
                    frameExtractor = VideoZoomToolset.createAndroidExtractor(appContext),
                    allowedLocalRootDir = appContext.cacheDir,
                    maxDim = maxOf(state.visionPreset.maxDim, VideoZoomToolset.DEFAULT_ZOOM_MAX_DIM),
                    maxCallsPerTurn = VideoZoomToolset.MAX_CALLS_PER_TURN,
                    ownPackageName = appContext.packageName,
                )
                val exposeVideoZoomTool = shouldExposeVideoZoomToolForTurn(
                    endpointMode = endpoint.mode,
                    activeVideos = activeConversationVideos,
                )
                val videoZoomSystemPrompt = if (exposeVideoZoomTool) {
                    turnVideoZoomToolset.buildQwenToolSystemPrompt()
                } else {
                    ""
                }
                val videoZoomOpenAiTools = if (exposeVideoZoomTool) {
                    turnVideoZoomToolset.buildOpenAiToolsJson()
                } else {
                    null
                }

                // Temporary / Incognito Chat NEVER exposes external remote MCP tools!
                val mcpSystemPrompt = if (!isIncognitoTurn && endpoint.mode != EndpointMode.DEMO_REPLAY) {
                    mcpToolBridge.buildQwenToolSystemPrompt()
                } else {
                    ""
                }
                val mcpOpenAiTools = if (mcpSystemPrompt.isNotBlank()) {
                    mcpToolBridge.buildOpenAiToolsJson().takeIf { it.length() > 0 }
                } else {
                    null
                }
                val combinedToolPrompt = listOf(
                    officeSystemPrompt,
                    prosodySystemPrompt,
                    videoZoomSystemPrompt,
                    mcpSystemPrompt,
                )
                    .filter { it.isNotBlank() }
                    .joinToString("\n\n")
                var combinedOpenAiTools = mergeOpenAiToolsJson(
                    officeOpenAiTools,
                    prosodyOpenAiTools,
                    videoZoomOpenAiTools,
                    mcpOpenAiTools,
                )
                val toolHallucinatedResultStops = if (combinedToolPrompt.isNotBlank()) {
                    listOf("<function_results>", "<tool_response>")
                } else {
                    emptyList()
                }
                if (combinedToolPrompt.isNotBlank()) {
                    val mutableWire = finalWireMsgs.toMutableList()
                    val sysIdx = mutableWire.indexOfFirst { it.role == "system" }
                    if (sysIdx >= 0) {
                        val existingSys = mutableWire[sysIdx]
                        mutableWire[sysIdx] = existingSys.copy(content = "${existingSys.content}\n\n$combinedToolPrompt")
                    } else {
                        mutableWire.add(0, WireChatMessage(role = "system", content = combinedToolPrompt))
                    }
                    finalWireMsgs = mutableWire
                }

                // [P0-1] Final hard prompt-window enforcement right before wire serialization so
                // total prompt tokens NEVER exceed maxContextTokens - reserveOutputTokens (even after
                // tool schemas, OCR grounding, Quran verification, or web-research injection!).
                val boundedFinal = ConversationCompactor.enforcePromptWindowOnWireMessages(
                    wireMessages = finalWireMsgs,
                    maxContextTokens = state.contextMaxTokens,
                )
                finalWireMsgs = boundedFinal.messages
                val totalDroppedTurns = hydratedWindow.droppedTurns + boundedFinal.droppedTurns
                if (totalDroppedTurns > 0) {
                    hitCompactionTrim = true
                }
                if (activeTurnId.get() == turnId) {
                    _ui.update { cur ->
                        if (cur.activeConversationId == convId && cur.isIncognito == isIncognitoTurn) {
                            cur.copy(trimmedOlderTurnsCount = totalDroppedTurns)
                        } else {
                            cur
                        }
                    }
                }

                // Keep final Critic/Synthesis step RUNNING until SSE streaming actually finishes!
                preparedAgentTurn?.let { prep ->
                    completedPreparedAgentTurn = prep
                    val streamingSteps = if (prep.finalSteps.isNotEmpty()) {
                        prep.finalSteps.mapIndexed { idx, step ->
                            if (idx == prep.finalSteps.lastIndex && step.status == AgentStepStatus.DONE) {
                                step.copy(status = AgentStepStatus.RUNNING)
                            } else {
                                step
                            }
                        }
                    } else {
                        prep.finalSteps
                    }
                    updateAssistantMessage(assistantMsgId) { m ->
                        m.copy(
                            agentSteps = streamingSteps,
                            agentSummaryLabel = prep.summaryLabel,
                            sources = prep.sources,
                        )
                    }
                }

                // P0-3 RAM-tier Voice turn-taking & Vision shrink-LLM-before-load handoff (0 extra UI buttons!)
                if (voiceMode && endpoint.mode == EndpointMode.LOCAL_NPU) {
                    leaseScheduler.prepareForVoicePhase(VoiceTurnPhase.LLM_THINKING)
                }
                val hasVisionAttachments = finalWireMsgs.any { it.attachments.isNotEmpty() }
                val chatVisionLease = if (hasVisionAttachments && endpoint.mode == EndpointMode.LOCAL_NPU) {
                    leaseScheduler.prepareForVisionTurn("chat_vision_turn")
                } else {
                    null
                }
                try {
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
                    toolsJson = combinedOpenAiTools,
                    stopSequences = toolHallucinatedResultStops,
                    v8ReflexFastpath = if (endpoint.mode == EndpointMode.LOCAL_NPU) state.v8ReflexFastpathEnabled else null,
                    v8AutoEffort = if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                        HarmonyPreferences.resolveEffectiveV8AutoEffort(
                            reasoningEffort = if (voiceMode) ThinkingMode.FAST.wireEffort else state.thinkingMode.wireEffort,
                            prefAutoEffortEnabled = state.v8AutoEffortEnabled,
                        )
                    } else {
                        null
                    },
                    v8NoiseGate = if (endpoint.mode == EndpointMode.LOCAL_NPU) state.v8NoiseGateEnabled else null,
                    v8UseNotes = if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                        !state.isIncognito && state.v8NotesDbEnabled && state.memoryEnabled
                    } else {
                        null
                    },
                ).collect { ev ->
                    val now = SystemClock.elapsedRealtime()
                    when (ev) {
                        is ChatStreamEvent.ReasoningDelta -> {
                            if (firstTokMs == null) firstTokMs = now - startedMs
                            val rAdded = thinkTracker.onExplicitReasoning(ev.text, now)
                            if (rAdded.isNotEmpty()) {
                                coalescer.append(reasoningDelta = rAdded)
                            }
                            val trig = if (reasoningLoopGate.shouldCheck(now)) {
                                coalescer.withReasoningChars { RepetitionLoopBreaker.detect(it) }
                            } else {
                                null
                            }
                            if (trig != null) {
                                loopTriggered = true
                                val trimmed = RepetitionLoopBreaker.stripTrailingLoop(coalescer.currentReasoningString(), trig)
                                coalescer.replaceReasoning(trimmed, forceFlush = false)
                                coalescer.append(
                                    contentDelta = "\n\n_[Auto-stopped: repetition loop detected (${trig.summary}) — tap Regenerate or switch Think mode]_",
                                    forceImmediate = true,
                                )
                                if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                                    api.abortGeneration(state.port, endpoint.apiKey)
                                }
                                streamJob?.cancel()
                                return@collect
                            }
                        }
                        is ChatStreamEvent.ContentDelta -> {
                            if (firstTokMs == null) firstTokMs = now - startedMs
                            val wasAnsStarted = thinkTracker.hasFirstAnswerToken
                            val split = thinkTracker.onContentDelta(ev.text, now)
                            if (split.contentDelta.isNotEmpty() && _ui.value.isLiveVoiceActive) {
                                if (_ui.value.fullDuplexSnapshot.usingFullDuplex) {
                                    if (!voiceTtsTurnLeasePrepared &&
                                        endpoint.mode == EndpointMode.LOCAL_NPU &&
                                        activeFullDuplexTurnEpoch == fullDuplexSession.currentEpoch
                                    ) {
                                        voiceTtsTurnLeasePrepared = true
                                        val ttsLease = leaseScheduler.prepareForVoicePhase(
                                            phase = VoiceTurnPhase.TTS_SPEAKING,
                                            threads = offlineAudioOrchestrator.configuredThreads,
                                        )
                                        activeFullDuplexTtsLease.set(activeFullDuplexTurnEpoch to ttsLease)
                                    }
                                    fullDuplexSession.onAssistantTokenDelta(activeFullDuplexTurnEpoch, split.contentDelta)
                                } else if (speechQueue != null) {
                                    for (sentence in speechQueue.pushDelta(split.contentDelta)) {
                                        ttsController.enqueueSentence(sentence, assistantMsgId)
                                    }
                                }
                            }
                            // Force immediate flush when transitioning from thinking -> first answer token (instant auto-collapse!)
                            val transitionFlush = !wasAnsStarted && thinkTracker.hasFirstAnswerToken
                            if (split.reasoningDelta.isNotEmpty() || split.contentDelta.isNotEmpty() || transitionFlush) {
                                coalescer.append(
                                    reasoningDelta = split.reasoningDelta,
                                    contentDelta = split.contentDelta,
                                    forceImmediate = transitionFlush,
                                )
                            }
                            val trig = if (contentLoopGate.shouldCheck(now, force = transitionFlush)) {
                                coalescer.withContentChars { RepetitionLoopBreaker.detect(it) }
                            } else {
                                null
                            }
                            if (trig != null) {
                                loopTriggered = true
                                val trimmedBuf = StringBuilder(
                                    RepetitionLoopBreaker.stripTrailingLoop(coalescer.currentContentString(), trig),
                                )
                                // Close any open Markdown triple-backtick code fence so the auto-stop notice renders outside code!
                                val fenceCount = Regex("```").findAll(trimmedBuf).count()
                                if (fenceCount % 2 == 1) {
                                    trimmedBuf.append("\n```")
                                }
                                if (trimmedBuf.isNotEmpty()) trimmedBuf.append("\n\n")
                                trimmedBuf.append("_[Auto-stopped: repetition loop detected (${trig.summary}) — tap Regenerate or switch Think mode]_")
                                coalescer.replaceContent(trimmedBuf.toString(), forceFlush = true)
                                if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                                    api.abortGeneration(state.port, endpoint.apiKey)
                                }
                                streamJob?.cancel()
                                return@collect
                            }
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
                            coalescer.flushNow(emitIfClean = true)
                        }
                        is ChatStreamEvent.TelemetryUpdate -> {
                            // [D2-5] Keep live tok/s strictly inside _activeStreamingMessage (zero
                            // 12.5-25 Hz cur.messages clones!) and throttle root _ui.telemetry <= 2 Hz.
                            latestStreamTelemetry = ev.telemetry
                            if (ev.telemetry.lastWriteTps > 0.0) {
                                lastTokPerSec = ev.telemetry.lastWriteTps
                                liveTokPerSecRef.set(ev.telemetry.lastWriteTps)
                            }
                            if (telemetryThrottle.shouldPublishRootTelemetry(now, _ui.value.telemetry, ev.telemetry)) {
                                _ui.update { cur ->
                                    cur.copy(
                                        telemetry = ev.telemetry.copy(
                                            running = true,
                                            modelLoaded = ev.telemetry.modelLoaded || cur.telemetry.modelLoaded,
                                            modelProfile = ev.telemetry.modelProfile.ifBlank { cur.telemetry.modelProfile },
                                            port = cur.port,
                                            bindHost = effectiveLocalBindHost(cur),
                                        ),
                                    )
                                }
                            }
                        }
                        is ChatStreamEvent.UsageUpdate -> {
                            lastPromptTokens = ev.promptTokens
                            lastCompletionTokens = ev.completionTokens
                            if (ev.completionTokens > 0) liveCompletionTokensRef.set(ev.completionTokens)
                            val reported = contextTracker.recordServerUsage(ev.promptTokens, ev.completionTokens)
                            updateAssistantMessage(assistantMsgId) { m ->
                                m.copy(
                                    promptTokens = ev.promptTokens,
                                    completionTokens = ev.completionTokens,
                                )
                            }
                            if (reported > 0) {
                                _ui.update { cur ->
                                    if (cur.activeConversationId != convId || cur.isIncognito != isIncognitoTurn) {
                                        return@update cur
                                    }
                                    cur.copy(
                                        contextUsedTokens = reported,
                                        showContextWarning = reported >= (cur.contextMaxTokens * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                                    )
                                }
                            }
                        }
                        is ChatStreamEvent.Error -> {
                            streamEncounteredError = true
                            streamFailureDetail = ev.message.trim()
                            if (ev.interrupted) {
                                streamInterrupted = true
                            }
                            val tail = thinkTracker.flushTail(now)
                            val existingContent = coalescer.currentContentString()
                            val hasPartialContent = existingContent.isNotBlank() || tail.contentDelta.isNotBlank()
                            val errExtra = when {
                                // [P1-2] + Wave-D2 UX #4: keep partial prose clean; inline recovery row displays
                                // human-readable cause + collapsible technical details + Continue/Retry buttons.
                                hasPartialContent -> ""
                                else -> formatStreamErrorMessage(
                                    httpCode = ev.httpCode,
                                    rawMessage = ev.message,
                                    endpointRootUrl = endpoint.normalizedRootUrl,
                                )
                            }
                            coalescer.append(
                                reasoningDelta = tail.reasoningDelta,
                                contentDelta = tail.contentDelta + errExtra,
                                forceImmediate = true,
                            )
                            // Keep isGenerating = true until finally { coalescer.finish(emitIfClean = true) }
                            // commits the final message atomically into _ui.messages (zero blank-reply flash!).
                        }
                        ChatStreamEvent.Done -> {
                            val tail = thinkTracker.flushTail(now)
                            coalescer.append(
                                reasoningDelta = tail.reasoningDelta,
                                contentDelta = tail.contentDelta,
                                forceImmediate = true,
                            )
                            // Final flush cadence check ([D2-6]) so a loop landing in the last 1..5 tokens is still caught
                            if (!loopTriggered && contentLoopGate.shouldCheck(now, force = true)) {
                                val finalTrig = coalescer.withContentChars { RepetitionLoopBreaker.detect(it) }
                                if (finalTrig != null) {
                                    loopTriggered = true
                                    val trimmedBuf = StringBuilder(
                                        RepetitionLoopBreaker.stripTrailingLoop(coalescer.currentContentString(), finalTrig),
                                    )
                                    val fenceCount = Regex("```").findAll(trimmedBuf).count()
                                    if (fenceCount % 2 == 1) {
                                        trimmedBuf.append("\n```")
                                    }
                                    if (trimmedBuf.isNotEmpty()) trimmedBuf.append("\n\n")
                                    trimmedBuf.append("_[Auto-stopped: repetition loop detected (${finalTrig.summary}) — tap Regenerate or switch Think mode]_")
                                    coalescer.replaceContent(trimmedBuf.toString(), forceFlush = true)
                                }
                            }
                            // Commit latest throttled SSE telemetry snapshot once at turn completion ([D2-5])
                            latestStreamTelemetry?.let { finalTel ->
                                _ui.update { cur ->
                                    cur.copy(
                                        telemetry = finalTel.copy(
                                            running = true,
                                            modelLoaded = finalTel.modelLoaded || cur.telemetry.modelLoaded,
                                            modelProfile = finalTel.modelProfile.ifBlank { cur.telemetry.modelProfile },
                                            port = cur.port,
                                            bindHost = effectiveLocalBindHost(cur),
                                        ),
                                    )
                                }
                            }
                            coalescer.flushNow(emitIfClean = true)
                            // Keep isGenerating = true across post-stream tool loops & QuranQuoteGuard until
                            // finally commits exact final text via coalescer.finish(emitIfClean = true).
                        }
                    }
                }
                } finally {
                    if (chatVisionLease != null) {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            leaseScheduler.completeVisionTurn(chatVisionLease)
                        }
                    }
                }

                // Unified Built-in Office + Bidirectional MCP Tool-Call Execution Loop
                if (
                    combinedToolPrompt.isNotBlank() &&
                    activeTurnId.get() == turnId &&
                    !loopTriggered &&
                    endpoint.mode != EndpointMode.DEMO_REPLAY
                ) {
                    var roundWire = finalWireMsgs.toMutableList()
                    var roundContent = coalescer.currentContentString()
                    var roundStreamTools = toolCallsAcc.toList()
                    var round = 0
                    var videoZoomDispatchesThisTurn = 0
                    var executedAnyToolRound = false
                    while (round < McpToolBridge.MAX_TOOL_ROUNDS_PER_TURN && activeTurnId.get() == turnId) {
                        val parsedCalls = McpToolBridge.parseToolCalls(roundContent, roundStreamTools)
                        if (parsedCalls.isEmpty()) break
                        round++
                        executedAnyToolRound = true
                        _ui.update { cur ->
                            if (cur.activeConversationId == convId && cur.isIncognito == isIncognitoTurn) {
                                cur.copy(isGenerating = true)
                            } else {
                                cur
                            }
                        }

                        val cappedCalls = parsedCalls.take(McpToolBridge.MAX_TOOL_CALLS_PER_ROUND)
                        val droppedFanoutCount = (parsedCalls.size - cappedCalls.size).coerceAtLeast(0)
                        val isFinalToolRound = round >= McpToolBridge.MAX_TOOL_ROUNDS_PER_TURN

                        val responseBlocks = mutableListOf<String>()
                        val toolAttachments = mutableListOf<MediaAttachment>()
                        val ocrCandidateAttachments = mutableListOf<MediaAttachment>()
                        for (call in cappedCalls) {
                            if (activeTurnId.get() != turnId) break
                            val outcome = if (exposeOfficeTools && OfficeDocumentToolset.isOfficeTool(call.rawName)) {
                                withContext(Dispatchers.IO) { turnOfficeToolset.execute(call) }
                            } else if (exposeProsodyTool && ArabicProsodyToolset.isProsodyTool(call.rawName)) {
                                withContext(Dispatchers.Default) { ArabicProsodyToolset.execute(call) }
                            } else if (exposeVideoZoomTool && VideoZoomToolset.isVideoZoomTool(call.rawName)) {
                                videoZoomDispatchesThisTurn++
                                executeCappedVideoZoomCall(
                                    toolset = turnVideoZoomToolset,
                                    call = call,
                                    dispatchCountIncludingCurrent = videoZoomDispatchesThisTurn,
                                    maxCallsPerTurn = VideoZoomToolset.MAX_CALLS_PER_TURN,
                                )
                            } else if (mcpSystemPrompt.isNotBlank()) {
                                val mcpRes = mcpToolBridge.executeToolCall(call, convId = convId) { req ->
                                    requestMcpToolApproval(req)
                                }
                                val refreshedServers = withContext(Dispatchers.IO) {
                                    runCatching { mcpServerStore.loadServers() }.getOrNull()
                                }
                                if (refreshedServers != null) {
                                    _ui.update { it.copy(mcpServers = refreshedServers) }
                                }
                                mcpRes
                            } else {
                                com.harmony.qwen4.mcp.McpToolExecutionOutcome(
                                    callId = call.id,
                                    serverId = "",
                                    serverName = "unknown",
                                    toolName = call.rawName,
                                    allowed = false,
                                    decisionLabel = "UNKNOWN_TOOL",
                                    isError = true,
                                    textSummary = "Tool '${call.rawName}' is not available in this chat session.",
                                )
                            }
                            responseBlocks += outcome.toQwenToolResponseBlock()
                            toolAttachments += outcome.mediaAttachments
                            if (outcome.serverId != VideoZoomToolset.LOCAL_VIDEO_ZOOM_SERVER_ID) {
                                ocrCandidateAttachments += outcome.mediaAttachments
                            }
                        }
                        if (touchedOfficePaths.isNotEmpty()) {
                            val snapshotPaths = touchedOfficePaths.toList()
                            updateAssistantMessage(assistantMsgId) { m ->
                                m.copy(officeArtifactPaths = snapshotPaths)
                            }
                        }
                        if (activeTurnId.get() != turnId) break

                        // Optional Waraqa Arabic OCR grounding on returned PC screenshots (off Main thread #163 [C5-AND-5])
                        var ocrNote = ""
                        if (ocrCandidateAttachments.isNotEmpty() && _ui.value.hybridArabicVisionGrounding && WaraqaOcrService.isAvailable(appContext)) {
                            val ocrPages = mutableListOf<WaraqaPageResult>()
                            for (att in ocrCandidateAttachments) {
                                val uri = att.dataUris.firstOrNull() ?: continue
                                val bmp = withContext(Dispatchers.Default) { decodeDataUriBitmap(uri) } ?: continue
                                val res = try {
                                    withContext(Dispatchers.IO) {
                                        WaraqaOcrService.recognizeBitmap(appContext, bmp, autoOrient = true)
                                    }
                                } finally {
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                                ocrPages += res
                            }
                            val ground = WaraqaVisionGrounder.evaluateMultiPage(ocrPages, enabled = true)
                            if (ground.triggered) {
                                ocrNote = "\n\n${ground.groundingBlock}"
                            }
                        }

                        val fanoutNote = if (droppedFanoutCount > 0) {
                            "\n\n[Tool fan-out cap: executed ${cappedCalls.size} of ${parsedCalls.size} calls this round (max ${McpToolBridge.MAX_TOOL_CALLS_PER_ROUND} per round).]"
                        } else {
                            ""
                        }
                        val zoomCapReached = exposeVideoZoomTool && (
                            turnVideoZoomToolset.isZoomBudgetExhausted ||
                                videoZoomDispatchesThisTurn >= VideoZoomToolset.MAX_CALLS_PER_TURN
                            )
                        val zoomCapDirective = if (
                            zoomCapReached &&
                            !isFinalToolRound &&
                            cappedCalls.any { VideoZoomToolset.isVideoZoomTool(it.rawName) }
                        ) {
                            "\n\n[Video zoom limit (${VideoZoomToolset.MAX_CALLS_PER_TURN}) reached for this turn. Do NOT call video_inspect_clip again; write your concise final answer using the keyframes and zoomed frames above.]"
                        } else {
                            ""
                        }
                        val finalRoundDirective = if (isFinalToolRound) {
                            "\n\n[Tool step limit (${McpToolBridge.MAX_TOOL_ROUNDS_PER_TURN}) reached. Do NOT call any further tools; write your concise final natural-language answer summarizing the tool findings above.]"
                        } else {
                            ""
                        }

                        val assistantToolWireContent = roundContent.ifBlank {
                            serializeToolCallsAsQwenXml(cappedCalls)
                        }
                        roundWire += WireChatMessage(role = "assistant", content = assistantToolWireContent)
                        roundWire += WireChatMessage(
                            role = "user",
                            content = responseBlocks.joinToString("\n") + ocrNote + fanoutNote + zoomCapDirective + finalRoundDirective,
                            attachments = toolAttachments,
                        )
                        val boundedRoundWire = ConversationCompactor.enforcePromptWindowOnWireMessages(
                            wireMessages = roundWire,
                            maxContextTokens = state.contextMaxTokens,
                        ).messages
                        roundWire = boundedRoundWire.toMutableList()

                        coalescer.clearContent(forceFlush = false)
                        roundStreamTools = emptyList()
                        val nextRoundTools = mutableListOf<ToolCallRecord>()
                        val roundBaseToolIdx = toolCallsAcc.size
                        var roundFailed = false
                        if (zoomCapReached) {
                            combinedOpenAiTools = mergeOpenAiToolsJson(officeOpenAiTools, prosodyOpenAiTools, mcpOpenAiTools)
                        }
                        val nextRoundStops = if (isFinalToolRound || (zoomCapReached && combinedOpenAiTools == null)) {
                            emptyList()
                        } else {
                            toolHallucinatedResultStops
                        }
                        val roundVisionLease = if (toolAttachments.isNotEmpty() && endpoint.mode == EndpointMode.LOCAL_NPU) {
                            try {
                                leaseScheduler.prepareForVisionTurn("tool_round_$round")
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (_: Throwable) {
                                null
                            }
                        } else {
                            null
                        }
                        try {
                            api.streamChatCompletion(
                                endpoint = endpoint,
                                model = modelId,
                                messages = roundWire,
                                reasoningEffort = if (voiceMode) ThinkingMode.FAST.wireEffort else state.thinkingMode.wireEffort,
                                thinkingBudget = if (voiceMode) 0 else state.thinkingMode.budgetTokens,
                                visionMaxTokens = maxOf(state.visionPreset.maxTokens, VisionPreset.DETAILED.maxTokens),
                                includeLogprobs = false,
                                draftAdaptive = state.draftAdaptiveEnabled && endpoint.mode == EndpointMode.LOCAL_NPU,
                                draftTree = state.draftTreeEnabled && endpoint.mode == EndpointMode.LOCAL_NPU,
                                toolsJson = if (isFinalToolRound) null else combinedOpenAiTools,
                                stopSequences = nextRoundStops,
                            ).collect { ev ->
                                val now2 = SystemClock.elapsedRealtime()
                                when (ev) {
                                    is ChatStreamEvent.ReasoningDelta -> {
                                        val rAdded = thinkTracker.onExplicitReasoning(ev.text, now2)
                                        if (rAdded.isNotEmpty()) {
                                            coalescer.append(reasoningDelta = rAdded)
                                        }
                                        val trig2 = if (reasoningLoopGate.shouldCheck(now2)) {
                                            coalescer.withReasoningChars { RepetitionLoopBreaker.detect(it) }
                                        } else {
                                            null
                                        }
                                        if (trig2 != null) {
                                            loopTriggered = true
                                            val trimmed2 = RepetitionLoopBreaker.stripTrailingLoop(coalescer.currentReasoningString(), trig2)
                                            coalescer.replaceReasoning(trimmed2, forceFlush = false)
                                            coalescer.append(
                                                contentDelta = "\n\n_[Auto-stopped: repetition loop detected (${trig2.summary}) — tap Regenerate or switch Think mode]_",
                                                forceImmediate = true,
                                            )
                                            if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                                                api.abortGeneration(state.port, endpoint.apiKey)
                                            }
                                            streamJob?.cancel()
                                            return@collect
                                        }
                                    }
                                    is ChatStreamEvent.ContentDelta -> {
                                        val split = thinkTracker.onContentDelta(ev.text, now2)
                                        if (split.contentDelta.isNotEmpty() && _ui.value.isLiveVoiceActive) {
                                            if (_ui.value.fullDuplexSnapshot.usingFullDuplex) {
                                                if (!voiceTtsTurnLeasePrepared &&
                                                    endpoint.mode == EndpointMode.LOCAL_NPU &&
                                                    activeFullDuplexTurnEpoch == fullDuplexSession.currentEpoch
                                                ) {
                                                    voiceTtsTurnLeasePrepared = true
                                                    val ttsLease = leaseScheduler.prepareForVoicePhase(
                                                        phase = VoiceTurnPhase.TTS_SPEAKING,
                                                        threads = offlineAudioOrchestrator.configuredThreads,
                                                    )
                                                    activeFullDuplexTtsLease.set(activeFullDuplexTurnEpoch to ttsLease)
                                                }
                                                fullDuplexSession.onAssistantTokenDelta(activeFullDuplexTurnEpoch, split.contentDelta)
                                            } else if (speechQueue != null) {
                                                for (sentence in speechQueue.pushDelta(split.contentDelta)) {
                                                    ttsController.enqueueSentence(sentence, assistantMsgId)
                                                }
                                            }
                                        }
                                        if (split.reasoningDelta.isNotEmpty() || split.contentDelta.isNotEmpty()) {
                                            coalescer.append(
                                                reasoningDelta = split.reasoningDelta,
                                                contentDelta = split.contentDelta,
                                            )
                                        }
                                        val trig2 = if (contentLoopGate.shouldCheck(now2)) {
                                            coalescer.withContentChars { RepetitionLoopBreaker.detect(it) }
                                        } else {
                                            null
                                        }
                                        if (trig2 != null) {
                                            loopTriggered = true
                                            val trimmedBuf2 = StringBuilder(
                                                RepetitionLoopBreaker.stripTrailingLoop(coalescer.currentContentString(), trig2),
                                            )
                                            val fenceCount2 = Regex("```").findAll(trimmedBuf2).count()
                                            if (fenceCount2 % 2 == 1) {
                                                trimmedBuf2.append("\n```")
                                            }
                                            if (trimmedBuf2.isNotEmpty()) trimmedBuf2.append("\n\n")
                                            trimmedBuf2.append("_[Auto-stopped: repetition loop detected (${trig2.summary}) — tap Regenerate or switch Think mode]_")
                                            coalescer.replaceContent(trimmedBuf2.toString(), forceFlush = true)
                                            if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                                                api.abortGeneration(state.port, endpoint.apiKey)
                                            }
                                            streamJob?.cancel()
                                            return@collect
                                        }
                                    }
                                    is ChatStreamEvent.TelemetryUpdate -> {
                                        if (ev.telemetry.lastWriteTps > 0.0) {
                                            lastTokPerSec = ev.telemetry.lastWriteTps
                                            liveTokPerSecRef.set(ev.telemetry.lastWriteTps)
                                        }
                                    }
                                    is ChatStreamEvent.ToolCallDelta -> {
                                        val idx = nextRoundTools.indexOfFirst { it.index == ev.index }
                                        val updatedRec = if (idx >= 0) {
                                            val old = nextRoundTools[idx]
                                            old.copy(
                                                id = ev.id ?: old.id,
                                                name = ev.name ?: old.name,
                                                arguments = old.arguments + (ev.argumentsDelta ?: ""),
                                            ).also { nextRoundTools[idx] = it }
                                        } else {
                                            ToolCallRecord(
                                                index = ev.index,
                                                id = ev.id ?: "",
                                                name = ev.name ?: "",
                                                arguments = ev.argumentsDelta ?: "",
                                            ).also { nextRoundTools += it }
                                        }
                                        val accPos = if (idx >= 0) roundBaseToolIdx + idx else roundBaseToolIdx + nextRoundTools.lastIndex
                                        if (accPos < toolCallsAcc.size) {
                                            toolCallsAcc[accPos] = updatedRec
                                        } else {
                                            toolCallsAcc += updatedRec
                                        }
                                        coalescer.flushNow(emitIfClean = true)
                                    }
                                    is ChatStreamEvent.UsageUpdate -> {
                                        lastPromptTokens = ev.promptTokens
                                        lastCompletionTokens = ev.completionTokens
                                        if (ev.completionTokens > 0) liveCompletionTokensRef.set(ev.completionTokens)
                                        val reported = contextTracker.recordServerUsage(ev.promptTokens, ev.completionTokens)
                                        updateAssistantMessage(assistantMsgId) { m ->
                                            m.copy(
                                                promptTokens = ev.promptTokens,
                                                completionTokens = ev.completionTokens,
                                            )
                                        }
                                        if (reported > 0) {
                                            _ui.update { cur ->
                                                if (cur.activeConversationId != convId || cur.isIncognito != isIncognitoTurn) {
                                                    return@update cur
                                                }
                                                cur.copy(
                                                    contextUsedTokens = reported,
                                                    showContextWarning = reported >= (cur.contextMaxTokens * ContextMeter.SOFT_WARNING_THRESHOLD).toInt(),
                                                )
                                            }
                                        }
                                    }
                                    is ChatStreamEvent.Error -> {
                                        roundFailed = true
                                        streamEncounteredError = true
                                        streamFailureDetail = ev.message.trim()
                                        if (ev.interrupted) streamInterrupted = true
                                        val tail2 = thinkTracker.flushTail(now2)
                                        val hasPartial2 = coalescer.currentContentString().isNotBlank() || tail2.contentDelta.isNotBlank()
                                        val extra2 = if (hasPartial2) "" else "\n\n[MCP follow-up error: ${ev.message}]"
                                        coalescer.append(
                                            reasoningDelta = tail2.reasoningDelta,
                                            contentDelta = tail2.contentDelta + extra2,
                                            forceImmediate = true,
                                        )
                                    }
                                    ChatStreamEvent.Done -> {
                                        val tail2 = thinkTracker.flushTail(now2)
                                        if (tail2.reasoningDelta.isNotEmpty() || tail2.contentDelta.isNotEmpty()) {
                                            coalescer.append(
                                                reasoningDelta = tail2.reasoningDelta,
                                                contentDelta = tail2.contentDelta,
                                                forceImmediate = true,
                                            )
                                        }
                                        // Final flush cadence check ([D2-6] / [P2-C]) on post-tool stream completion
                                        if (!loopTriggered && contentLoopGate.shouldCheck(now2, force = true)) {
                                            val finalTrig2 = coalescer.withContentChars { RepetitionLoopBreaker.detect(it) }
                                            if (finalTrig2 != null) {
                                                loopTriggered = true
                                                val trimmedBuf2 = StringBuilder(
                                                    RepetitionLoopBreaker.stripTrailingLoop(coalescer.currentContentString(), finalTrig2),
                                                )
                                                val fenceCount2 = Regex("```").findAll(trimmedBuf2).count()
                                                if (fenceCount2 % 2 == 1) {
                                                    trimmedBuf2.append("\n```")
                                                }
                                                if (trimmedBuf2.isNotEmpty()) trimmedBuf2.append("\n\n")
                                                trimmedBuf2.append("_[Auto-stopped: repetition loop detected (${finalTrig2.summary}) — tap Regenerate or switch Think mode]_")
                                                coalescer.replaceContent(trimmedBuf2.toString(), forceFlush = true)
                                            }
                                        }
                                        coalescer.flushNow(emitIfClean = true)
                                    }
                                    else -> Unit
                                }
                            }
                        } finally {
                            if (roundVisionLease != null) {
                                withContext(kotlinx.coroutines.NonCancellable) {
                                    leaseScheduler.completeVisionTurn(roundVisionLease)
                                }
                            }
                        }
                        if (roundFailed) break
                        roundContent = coalescer.currentContentString()
                        roundStreamTools = nextRoundTools
                    }
                    if (executedAnyToolRound && activeTurnId.get() == turnId && !streamEncounteredError) {
                        val rawAfterLoop = coalescer.currentContentString()
                        val cleanedAfterLoop = finalizePostToolLoopContent(
                            rawContent = rawAfterLoop,
                            maxRounds = McpToolBridge.MAX_TOOL_ROUNDS_PER_TURN,
                            isArabic = resolveIsArabic(state.appLanguage),
                        )
                        if (cleanedAfterLoop != rawAfterLoop) {
                            coalescer.replaceContent(cleanedAfterLoop, forceFlush = true)
                        }
                    }
                }

                // Deterministic post-generation QuranQuoteGuard: O(N) zero-overhead skip unless
                // assistant output contains ornate `﴿...﴾` Quran quotes; verifies/repairs against
                // local loopback `/v1/harmony/quran/verify` strictly with `effectiveLocalServiceApiKey`.
                val preGuardContent = coalescer.currentContentString()
                if (
                    activeTurnId.get() == turnId &&
                    !loopTriggered &&
                    !streamEncounteredError &&
                    QuranQuoteGuard.containsOrnateQuranQuotes(preGuardContent)
                ) {
                    val curState = _ui.value
                    val activeVerifyClient = if (curState.telemetry.running) {
                        quranVerifyClient
                    } else {
                        QuranVerifyEndpointClient.Unavailable
                    }
                    val guardRes = QuranQuoteGuard.verifyAndGuardAssistantOutput(
                        assistantOutput = preGuardContent,
                        verifyClient = activeVerifyClient,
                        enginePort = curState.port,
                        engineApiKey = effectiveLocalServiceApiKey(curState),
                    )
                    if (guardRes.modified) {
                        coalescer.replaceContent(guardRes.outputText, forceFlush = true)
                    }
                }
            } finally {
                // [P1-A] Atomically stop any new periodic SQLite checkpoints before final persistence runs.
                checkpointCoordinator.markFinalized()
                if (keepAliveAcquired) {
                    releaseStreamKeepAlive()
                }
                val tail = thinkTracker.flushTail(SystemClock.elapsedRealtime())
                if (tail.reasoningDelta.isNotEmpty() || tail.contentDelta.isNotEmpty()) {
                    coalescer.append(
                        reasoningDelta = tail.reasoningDelta,
                        contentDelta = tail.contentDelta,
                        forceImmediate = false,
                    )
                }
                if (tail.contentDelta.isNotEmpty()) {
                    if (_ui.value.isLiveVoiceActive) {
                        if (_ui.value.fullDuplexSnapshot.usingFullDuplex) {
                            if (isActive &&
                                !voiceTtsTurnLeasePrepared &&
                                endpoint.mode == EndpointMode.LOCAL_NPU &&
                                activeFullDuplexTurnEpoch == fullDuplexSession.currentEpoch
                            ) {
                                voiceTtsTurnLeasePrepared = true
                                runCatching {
                                    leaseScheduler.prepareForVoicePhase(
                                        phase = VoiceTurnPhase.TTS_SPEAKING,
                                        threads = offlineAudioOrchestrator.configuredThreads,
                                    )
                                }.getOrNull()?.let { ttsLease ->
                                    activeFullDuplexTtsLease.set(activeFullDuplexTurnEpoch to ttsLease)
                                }
                            }
                            fullDuplexSession.onAssistantTokenDelta(activeFullDuplexTurnEpoch, tail.contentDelta)
                        } else if (speechQueue != null) {
                            for (sentence in speechQueue.pushDelta(tail.contentDelta)) {
                                ttsController.enqueueSentence(sentence, assistantMsgId)
                            }
                        }
                    }
                }
                if (_ui.value.isLiveVoiceActive &&
                    _ui.value.fullDuplexSnapshot.usingFullDuplex &&
                    activeFullDuplexTurnEpoch == fullDuplexSession.currentEpoch
                ) {
                    fullDuplexSession.onAssistantStreamDone(activeFullDuplexTurnEpoch)
                } else {
                    completeActiveFullDuplexTtsLease(expectedEpoch = activeFullDuplexTurnEpoch)
                }
                if (speechQueue != null) {
                    if (_ui.value.isLiveVoiceActive && !_ui.value.fullDuplexSnapshot.usingFullDuplex) {
                        val finalSentence = speechQueue.flush()
                        if (finalSentence.isNotBlank()) {
                            ttsController.enqueueSentence(finalSentence, assistantMsgId)
                        }
                        ttsController.markStreamingTurnComplete()
                    } else {
                        speechQueue.reset()
                    }
                }
                val sameActiveChat = shouldFinalizeTurnIntoCurrentChat(
                    currentConvId = _ui.value.activeConversationId,
                    turnConvId = convId,
                    currentSessionEpoch = chatSessionEpoch.get(),
                    turnSessionEpoch = launchEpoch,
                )
                val viewingTurnChatNow = sameActiveChat ||
                    (!isIncognitoTurn && !_ui.value.isIncognito && convId.isNotBlank() && _ui.value.activeConversationId == convId)
                val isCurrentTurn = shouldClearGeneratingFlag(
                    currentTurnId = activeTurnId.get(),
                    turnId = turnId,
                )
                val finalContentBlank = coalescer.currentContentString().isBlank()
                val wasSupersededBySteer = steerSupersededTurnIds.remove(turnId)
                val markFinalInterrupted = resolveFinalTurnInterruptedState(
                    supersededBySteer = wasSupersededBySteer,
                    streamInterrupted = streamInterrupted,
                    streamEncounteredError = streamEncounteredError,
                    finalContentBlank = finalContentBlank,
                    isCurrentTurn = isCurrentTurn,
                    viewingTurnChatNow = viewingTurnChatNow,
                    loopTriggered = loopTriggered,
                )
                val effectiveFailureDetail = if (wasSupersededBySteer) "" else streamFailureDetail
                val effectiveStreamError = if (wasSupersededBySteer) false else streamEncounteredError
                val effectiveLoopTriggered = if (wasSupersededBySteer) false else loopTriggered
                val effectiveHitCompaction = if (wasSupersededBySteer) false else hitCompactionTrim
                val bgFinishNeeded = DrawerStatusBadgeResolver.shouldPersistBackgroundCompletion(
                    sameActiveChat = viewingTurnChatNow,
                    isIncognitoTurn = isIncognitoTurn,
                    conversationId = convId,
                    isCurrentTurn = isCurrentTurn,
                )
                val snapFinalContent = coalescer.currentContentString()
                val snapFinalReasoning = coalescer.currentReasoningString()
                val snapFinalThinkMs = thinkTracker.elapsedThinkingMs(SystemClock.elapsedRealtime())
                val snapFinalTools = toolCallsAcc.toList()
                val snapOfficeArtifactPaths = turnTouchedOfficePaths.toList()
                val droppedEmptySteeredStub = wasSupersededBySteer &&
                    snapFinalContent.isBlank() &&
                    snapFinalReasoning.isBlank() &&
                    snapFinalTools.isEmpty()
                val bgAbortPersistNeeded = !viewingTurnChatNow &&
                    !bgFinishNeeded &&
                    !isIncognitoTurn &&
                    convId.isNotBlank() &&
                    !droppedEmptySteeredStub &&
                    (snapFinalContent.isNotBlank() || snapFinalReasoning.isNotBlank() || snapFinalTools.isNotEmpty() || snapOfficeArtifactPaths.isNotEmpty())
                val finalizedAgentSteps: List<AgentStep> = completedPreparedAgentTurn?.let { prep ->
                    if (effectiveStreamError || (finalContentBlank && !wasSupersededBySteer)) {
                        prep.finalSteps.mapIndexed { idx, step ->
                            if (idx == prep.finalSteps.lastIndex && step.status == AgentStepStatus.DONE) {
                                step.copy(status = AgentStepStatus.FAILED, detail = "Stream did not finish")
                            } else {
                                step
                            }
                        }
                    } else {
                        prep.finalSteps
                    }
                } ?: latestAgentSteps
                if (finalizedAgentSteps.isNotEmpty()) {
                    latestAgentSteps = finalizedAgentSteps
                }
                if (isCurrentTurn) {
                    coalescer.finish(emitIfClean = true)
                    clearActiveStreamingState()
                    if (viewingTurnChatNow && !droppedEmptySteeredStub) {
                        updateAssistantMessage(assistantMsgId) { m ->
                            m.copy(
                                interrupted = markFinalInterrupted,
                                failureDetail = effectiveFailureDetail,
                                loopStopped = effectiveLoopTriggered,
                                hitContextCompaction = effectiveHitCompaction,
                            )
                        }
                    }
                } else {
                    // Synchronously commit any buffered tokens before cancelling on abortGeneration()
                    // so Stop loses 0 ms of trailing text when staying on the same chat (#156 [PR153-4]).
                    if (viewingTurnChatNow && !droppedEmptySteeredStub) {
                        val ansStarted = thinkTracker.hasFirstAnswerToken || snapFinalContent.isNotBlank()
                        updateAssistantMessage(assistantMsgId) { m ->
                            m.copy(
                                reasoning = snapFinalReasoning,
                                content = snapFinalContent,
                                thinkingMs = snapFinalThinkMs,
                                hasAnswerStarted = ansStarted,
                                loopStopped = effectiveLoopTriggered,
                                toolCalls = snapFinalTools,
                                ttftMs = m.ttftMs ?: firstTokMs,
                                tokPerSec = liveTokPerSecRef.get() ?: m.tokPerSec,
                                completionTokens = lastCompletionTokens.takeIf { it > 0 } ?: m.completionTokens,
                                interrupted = markFinalInterrupted,
                                failureDetail = effectiveFailureDetail,
                                hitContextCompaction = effectiveHitCompaction,
                            )
                        }
                    }
                    coalescer.cancel()
                    if (_activeStreamingMessage.value.messageId == assistantMsgId) {
                        clearActiveStreamingState()
                    }
                }
                if (viewingTurnChatNow && !droppedEmptySteeredStub) {
                    completedPreparedAgentTurn?.let { prep ->
                        val finalizedSteps = if (effectiveStreamError || (finalContentBlank && !wasSupersededBySteer)) {
                            prep.finalSteps.mapIndexed { idx, step ->
                                if (idx == prep.finalSteps.lastIndex && step.status == AgentStepStatus.DONE) {
                                    step.copy(status = AgentStepStatus.FAILED, detail = "Stream did not finish")
                                } else {
                                    step
                                }
                            }
                        } else {
                            prep.finalSteps
                        }
                        updateAssistantMessage(assistantMsgId) { m ->
                            m.copy(agentSteps = finalizedSteps)
                        }
                    }
                }
                val showVisionFreed = viewingTurnChatNow && hadMedia && !_ui.value.telemetry.visionLoaded
                if (isCurrentTurn || showVisionFreed) {
                    _ui.update { cur ->
                        val clearGenFlag = isCurrentTurn && (cur.activeConversationId == convId || cur.generatingConversationId == convId)
                        val clearBgId = isCurrentTurn && cur.generatingConversationId == convId
                        cur.copy(
                            isGenerating = if (clearGenFlag) false else cur.isGenerating,
                            generatingConversationId = if (clearBgId) null else cur.generatingConversationId,
                            visionFreedNotice = if (showVisionFreed) true else cur.visionFreedNotice,
                        )
                    }
                }
                if (viewingTurnChatNow && !droppedEmptySteeredStub) {
                    var curSnap = _ui.value
                    var finalAssistant = curSnap.messages.firstOrNull { it.id == assistantMsgId }
                    if (finalAssistant == null && (snapFinalContent.isNotBlank() || snapFinalReasoning.isNotBlank() || snapFinalTools.isNotEmpty() || snapOfficeArtifactPaths.isNotEmpty())) {
                        val recovered = ChatMessage(
                            id = assistantMsgId,
                            seq = assistantSeq,
                            role = "assistant",
                            content = snapFinalContent,
                            reasoning = snapFinalReasoning,
                            thinkingMs = snapFinalThinkMs,
                            hasAnswerStarted = snapFinalContent.isNotBlank(),
                            loopStopped = effectiveLoopTriggered,
                            toolCalls = snapFinalTools,
                            agentSteps = latestAgentSteps,
                            agentSummaryLabel = completedPreparedAgentTurn?.summaryLabel.orEmpty(),
                            sources = completedPreparedAgentTurn?.sources.orEmpty(),
                            officeArtifactPaths = snapOfficeArtifactPaths,
                            ttftMs = firstTokMs,
                            tokPerSec = lastTokPerSec,
                            promptTokens = lastPromptTokens,
                            completionTokens = lastCompletionTokens,
                            interrupted = markFinalInterrupted,
                            failureDetail = effectiveFailureDetail,
                            hitContextCompaction = effectiveHitCompaction,
                        )
                        _ui.update { cur ->
                            if (cur.activeConversationId == convId && cur.isIncognito == isIncognitoTurn) {
                                cur.copy(
                                    messages = DrawerStatusBadgeResolver.upsertFinalizedAssistantMessage(
                                        messages = cur.messages,
                                        assistantMessage = recovered,
                                    ),
                                )
                            } else {
                                cur
                            }
                        }
                        curSnap = _ui.value
                        finalAssistant = curSnap.messages.firstOrNull { it.id == assistantMsgId } ?: recovered
                    }
                    if (finalAssistant != null) {
                        persistIncrementalTurn(
                            convId = convId,
                            title = convTitle,
                            touchedMessages = listOf(finalAssistant),
                            allLoadedMessages = curSnap.messages,
                            isIncognitoOverride = isIncognitoTurn,
                            checkpointCoordinator = checkpointCoordinator,
                        )
                        if (!isIncognitoTurn && !curSnap.isIncognito && finalAssistant.content.isNotBlank()) {
                            viewModelScope.launch(Dispatchers.IO) {
                                localLscSearch.append(
                                    id = finalAssistant.id,
                                    source = LscSourceKind.CHAT_TURN,
                                    conversationId = convId,
                                    text = finalAssistant.content,
                                )
                            }
                        }
                    } else if (curSnap.messages.isNotEmpty()) {
                        persistActiveConversation(
                            convId = convId,
                            title = convTitle,
                            messages = curSnap.messages,
                            isIncognitoOverride = isIncognitoTurn,
                            checkpointCoordinator = checkpointCoordinator,
                        )
                    }
                } else if ((bgFinishNeeded || bgAbortPersistNeeded) && !droppedEmptySteeredStub) {
                    // Wave-D2 UX #5 + Wave-D1 Sys #5 + #208: preserve token metadata, agent steps,
                    // Office artifacts, and partial text on background completion or background abort!
                    val bgCompletedMsg = ChatMessage(
                        id = assistantMsgId,
                        seq = assistantSeq,
                        role = "assistant",
                        content = snapFinalContent,
                        reasoning = snapFinalReasoning,
                        thinkingMs = snapFinalThinkMs,
                        hasAnswerStarted = snapFinalContent.isNotBlank(),
                        loopStopped = effectiveLoopTriggered,
                        toolCalls = snapFinalTools,
                        agentSteps = latestAgentSteps,
                        agentSummaryLabel = completedPreparedAgentTurn?.summaryLabel.orEmpty(),
                        sources = completedPreparedAgentTurn?.sources.orEmpty(),
                        officeArtifactPaths = snapOfficeArtifactPaths,
                        ttftMs = firstTokMs,
                        tokPerSec = lastTokPerSec,
                        promptTokens = lastPromptTokens,
                        completionTokens = lastCompletionTokens,
                        interrupted = markFinalInterrupted || bgAbortPersistNeeded,
                        failureDetail = effectiveFailureDetail,
                        hitContextCompaction = effectiveHitCompaction,
                    )
                    val bgNowMs = System.currentTimeMillis()
                    val bgModelProfile = _ui.value.telemetry.modelProfile
                    val bgCreatedAtMs = _ui.value.conversations.firstOrNull { it.id == convId }?.createdAtMs ?: bgNowMs
                    viewModelScope.launch(Dispatchers.IO) {
                        runCatching {
                            HarmonyStreamKeepAliveService.withTeardownWakeLockGrace(appContext) {
                                checkpointCoordinator.runFinalWrite {
                                    historyStore.upsertConversationActivity(
                                        id = convId,
                                        title = convTitle,
                                        createdAtMs = bgCreatedAtMs,
                                        updatedAtMs = bgNowMs,
                                        modelProfile = bgModelProfile,
                                        promptTokens = bgCompletedMsg.promptTokens,
                                        completionTokens = bgCompletedMsg.completionTokens,
                                    )
                                    historyStore.upsertMessage(bgCompletedMsg.toStoredMessage(convId, assistantSeq))
                                }
                            }
                            if (snapFinalContent.isNotBlank()) {
                                localLscSearch.append(
                                    id = bgCompletedMsg.id,
                                    source = LscSourceKind.CHAT_TURN,
                                    conversationId = convId,
                                    text = snapFinalContent,
                                )
                            }
                            val refreshed = historyStore.listConversations(_ui.value.historySearchQuery)
                            _ui.update { cur ->
                                cur.copy(
                                    conversations = refreshed,
                                    messages = if (cur.activeConversationId == convId && !cur.isIncognito) {
                                        DrawerStatusBadgeResolver.upsertFinalizedAssistantMessage(cur.messages, bgCompletedMsg)
                                    } else {
                                        cur.messages
                                    },
                                    unreadConversationIds = if (snapFinalContent.isNotBlank() && cur.activeConversationId != convId) {
                                        cur.unreadConversationIds + convId
                                    } else {
                                        cur.unreadConversationIds
                                    },
                                    needsActionConversationIds = if ((markFinalInterrupted || effectiveStreamError) && cur.activeConversationId != convId) {
                                        cur.needsActionConversationIds + convId
                                    } else {
                                        cur.needsActionConversationIds
                                    },
                                )
                            }
                        }
                    }
                }
                val finalContent = snapFinalContent
                if ((viewingTurnChatNow || bgFinishNeeded) && !isIncognitoTurn && !uiForeground.value && finalContent.isNotBlank()) {
                    postBackgroundReplyReadyNotification(convId, convTitle, finalContent)
                }
                if (viewingTurnChatNow && finalContent.isNotBlank() && !isIncognitoTurn && !_ui.value.isIncognito) {
                    turnsSinceLastReflection++
                    scheduleTier2IdleReflection(
                        convId = convId,
                        recentUserTurns = promptHistory.filter { it.role == "user" }.takeLast(2).map { it.content },
                    )
                }
                // Wave-D2 UX #2 + #208: auto-dispatch next queued follow-up prompt without wiping any
                // new user draft (clearComposer = false) and strictly verifying target chat & epoch!
                if (viewingTurnChatNow && isCurrentTurn && !markFinalInterrupted && !streamEncounteredError && !loopTriggered) {
                    val convKey = convId.ifBlank { "active_draft" }
                    val dispatchEpoch = chatSessionEpoch.get()
                    var poppedNext: QueuedPromptItem? = null
                    _ui.update { cur ->
                        if (cur.activeConversationId != convId || cur.isIncognito != isIncognitoTurn) {
                            return@update cur
                        }
                        val (nextItem, remaining) = PromptQueueReducer.popNextForConversation(cur.queuedPrompts, convKey)
                        poppedNext = nextItem
                        if (nextItem != null) cur.copy(queuedPrompts = remaining) else cur
                    }
                    poppedNext?.let { nextPrompt ->
                        viewModelScope.launch {
                            val cur = _ui.value
                            if (chatSessionEpoch.get() == dispatchEpoch &&
                                cur.activeConversationId == convId &&
                                cur.isIncognito == isIncognitoTurn &&
                                !cur.isGenerating
                            ) {
                                sendMessageInternal(rawPrompt = nextPrompt.text, clearComposer = false)
                            }
                        }
                    }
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
                apiKey = effectiveLocalServiceApiKey(cur),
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

    private fun postBackgroundReplyReadyNotification(convId: String, title: String, replyBody: String) {
        HarmonyNotificationCenter.postBackgroundReplyReady(
            context = appContext,
            convId = convId,
            convTitle = title,
            replyBody = replyBody,
            isArabic = resolveIsArabic(_ui.value.appLanguage),
        )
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
        recalledContext = buildPersistedRecalledContextWithVideoGrounding(recalledContext, attachments),
        generatedImageRefs = generatedImageRefs,
        generatedImageAspect = generatedImageAspect,
        harmonizedArabicText = harmonizedArabicText,
        harmonizedArabicPresetWire = harmonizedArabicPresetWire,
        officeArtifactPaths = officeArtifactPaths,
        interrupted = interrupted,
    )

    private fun StoredMessage.toChatMessage(): ChatMessage = ChatMessage(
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

    fun abortGeneration() {
        activeTurnId.incrementAndGet()
        cancelActiveLeaseJobForSessionChange()
        cancelTypingPrewarm(resetFingerprint = true)
        streamJob?.cancel()
        val live = _activeStreamingMessage.value
        _ui.update { cur ->
            val updatedMessages = if (live.isActive) {
                cur.messages.map { m ->
                    if (m.id == live.messageId) {
                        m.copy(
                            reasoning = live.reasoning.ifBlank { m.reasoning },
                            content = live.content.ifBlank { m.content },
                            thinkingMs = maxOf(m.thinkingMs, live.thinkingMs),
                            hasAnswerStarted = m.hasAnswerStarted || live.hasAnswerStarted || live.content.isNotBlank(),
                            loopStopped = m.loopStopped || live.loopStopped,
                            toolCalls = if (live.toolCalls.isNotEmpty()) live.toolCalls else m.toolCalls,
                            ttftMs = m.ttftMs ?: live.ttftMs,
                            tokPerSec = live.tokPerSec ?: m.tokPerSec,
                        )
                    } else {
                        m
                    }
                }
            } else {
                cur.messages
            }
            cur.copy(
                messages = updatedMessages,
                isGenerating = false,
                generatingConversationId = null,
            )
        }
        clearActiveStreamingState()
        if (_ui.value.endpointMode == EndpointMode.LOCAL_NPU) {
            viewModelScope.launch(Dispatchers.IO) {
                awaitDeferredStartupHydration()
                val st = _ui.value
                api.abortGeneration(st.port, effectiveLocalServiceApiKey(st))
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
        val incognitoSnapshot = _ui.value.isIncognito
        viewModelScope.launch(Dispatchers.IO) {
            val total = if (incognitoSnapshot) {
                // Zero-disk Incognito invariant (#206): never persist flag reports to filesDir in Incognito!
                _ui.value.flagCount
            } else {
                FlagReportStore.saveReport(
                    storeFile = flagStoreFile,
                    category = category,
                    note = note,
                    assistantOutput = target.content,
                    modelProfile = _ui.value.telemetry.modelProfile,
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

    fun flagGeneratedImage(messageId: String, category: String, note: String, redactLocally: Boolean) {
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

    /**
     * Play 2026 mandatory offline in-app reporting for Live Voice replies: stores only a local
     * SHA-256 fingerprint (zero disk write in Temporary/Incognito mode, zero network), and when
     * [redactLocally] is checked immediately stops TTS, clears the live caption, and redacts any
     * matching latest assistant message in the active chat.
     */
    fun flagVoiceReply(
        spokenOrCaptionText: String,
        category: String,
        note: String,
        redactLocally: Boolean,
    ) {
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
                    modelProfile = _ui.value.telemetry.modelProfile.ifBlank { "cohere-supertonic3-voice" },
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

    /**
     * Play 2026 mandatory offline in-app reporting for Waraqa/Nuqta OCR extracted text: stores only
     * a local SHA-256 fingerprint (zero disk write in Temporary/Incognito mode, zero network), and
     * immediately dismisses the OCR preview sheet when [redactLocally] is checked.
     */
    fun flagWaraqaOcrPreview(
        category: String,
        note: String,
        redactLocally: Boolean,
    ) {
        val preview = _ui.value.waraqaOcrPreview ?: return
        val extracted = preview.extractedText.trim()
        val modelLabel = preview.badgeLabel.ifBlank { "waraqa-nuqta-ocr" }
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

    @Volatile
    private var pendingMingRiggingMode: Boolean = false

    fun pinGeneratedImageForEdit(mediaRef: String) {
        pinnedEditImageRef = mediaRef
    }

    /**
     * Arms official `Ming-Image-0.2-Design` 2D Character Rigging layer decomposition
     * (`MingPromptEnhancer.LAYER_RIGGING_SYSTEM_PROMPT`) and populates the composer with an
     * editable rigging prompt ready to send with an attached or pinned illustration.
     */
    fun armMingCharacterRiggingPreset(subjectHint: String = "") {
        pendingMingRiggingMode = true
        val (_, userPrompt) = com.harmony.qwen4.image.MingPromptEnhancer.buildCharacterRiggingRequest(subjectHint)
        _ui.update {
            it.copy(
                composerText = userPrompt,
                composerExternalVersion = it.composerExternalVersion + 1L,
            )
        }
    }

    /**
     * Inserts a zero-PE Bounding-Box-Guided Layer Decomposition prompt generated via
     * `MingPromptEnhancer.buildBboxLayerDecompositionPrompt(targets)` into the composer.
     */
    fun applyMingBboxLayerPrompt(targets: List<com.harmony.qwen4.image.LayerBboxTarget>): String {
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
        preferredPackIdOverride: String? = null,
        stepsOverride: Int? = null,
        enableMingPromptEnhanceOverride: Boolean? = null,
        qualityMode: String? = null,
        transparentRgbaOverride: Boolean? = null,
        flux2StudioConfigOverride: com.harmony.qwen4.image.Flux2StudioConfig? = null,
    ) {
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
            val initialGenUi = ImageGenerationUiState(
                jobId = jobId,
                phase = if (_ui.value.endpointMode == EndpointMode.LOCAL_NPU && _ui.value.telemetry.running) {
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
                expectedArabicText = ImageOrchestrator.extractRequestedArabicText(userPrompt).orEmpty()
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
                includePromptDrafting = _ui.value.endpointMode == EndpointMode.LOCAL_NPU && _ui.value.telemetry.running,
                enableArabicTypographyHarmonizer = shouldEnableArabicTypographyHarmonizer(
                    settingEnabled = _ui.value.arabicTypographyHarmonizerEnabled,
                    rawPrompt = rawPrompt,
                    expectedArabicText = blackboard.expectedArabicText,
                ),
                enableMingPromptEnhance = (enableMingPromptEnhanceOverride ?: _ui.value.mingPromptEnhanceEnabled) && !isPhotoEdit,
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

        val uiPhase = when (phaseWire) {
            ImageHandoffPhase.SUSPENDING_ENGINE.wire,
            ImageHandoffPhase.PHASE_SUSPENDED.wire,
            ImageHandoffPhase.CHECKING_MEMORY.wire,
            -> {
                applyReflexLeasePacing(HardwareLeaseState.SUSPENDING, isVaePhase = false)
                ImageGenPhase.PREPARING_ENGINE
            }
            ImageHandoffPhase.RUNNING_IMAGE.wire -> {
                // Forward broadcast epoch if present; when absent (0L), NdGuardNpuLease's #329
                // epoch fence ensures delayed progress broadcasts never clobber a fenced :engine state.
                val progressEpoch = intent.getLongExtra(NdGuardNpuLease.JSON_KEY_EPOCH, 0L).coerceAtLeast(0L)
                NdGuardNpuLease.shared.syncFromRemoteProcess(
                    remoteOwner = NpuTenant.IMAGE_DIT,
                    remoteEpoch = progressEpoch,
                )
                val isVaeStep = step >= total && total > 0
                applyReflexLeasePacing(HardwareLeaseState.RUNNING_EPHEMERAL, isVaePhase = isVaeStep)
                ImageGenPhase.CREATING_IMAGE
            }
            ImageHandoffPhase.RESUMING_ENGINE.wire -> {
                applyReflexLeasePacing(HardwareLeaseState.RESUMING, isVaePhase = false)
                ImageGenPhase.REVIEWING_DETAILS
            }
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
                        previewBitmap = prev?.previewBitmap,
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

    private fun handleImageResultBroadcast(intent: Intent) {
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

    fun startEngine(isAutoRebind: Boolean = false) {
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
        viewModelScope.launch(Dispatchers.IO) {
            // Release hybrid HMX OCR session before starting :engine so Hexagon VTCM is free (#154 [APK-2]).
            runCatching { WaraqaOcrService.releaseHmxIfActive() }
            val cfg = repo.buildStartConfig(prefs)
            val startIntent = HarmonyEngineService.buildStartIntent(appContext, cfg).apply {
                putExtra(HarmonyEngineService.EXTRA_API_HUB_KEEP_AWAKE, prefs.apiHubKeepAwake)
            }
            withContext(Dispatchers.Main) {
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

    fun stopEngine() {
        userRequestedEngineStop.set(true)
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

    fun refreshLocalModels() {
        viewModelScope.launch(Dispatchers.IO) {
            val files = repo.listLocalFiles(prefs.customExternalModelDir)
            val activeNames = _ui.value.downloads.keys
            val pausedDownloads = repo.listPausedResumableDownloads(
                catalog = ModelCatalog.mergeBuiltInDayOneDefaults(_ui.value.catalog),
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
            val (reflexInstalled, reflexReady, reflexName) = syncReflexEngineWithLocalFiles(files)
            val audioStatus = runCatching { offlineAudioOrchestrator.inspectPacks() }.getOrNull()
            val audioNativeReady = offlineAudioOrchestrator.isNativeEngineAvailable
            val audioCaps = runCatching { offlineAudioOrchestrator.queryCapabilities() }.getOrNull()
            val aceRes = runCatching { repo.verifyAceGspArtifact(prefs.customExternalModelDir) }.getOrNull()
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
                        turathOcrPackInstalled = turathOcrInstalled,
                        reflexModelInstalled = reflexInstalled,
                        reflexEngineReady = reflexReady,
                        reflexModelFilename = reflexName,
                        audioAsrPackInstalled = audioStatus?.asrValid ?: cur.audioAsrPackInstalled,
                        audioTtsPackInstalled = audioStatus?.ttsValid ?: cur.audioTtsPackInstalled,
                        audioSmartTurnInstalled = audioStatus?.smartTurnValid ?: cur.audioSmartTurnInstalled,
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

    /**
     * Lazy on-demand Tier-0 Reflex tracking (`#88`): records whether `qwen35_0.8b_reflex_v1.q4rf`
     * is installed on disk WITHOUT burning startup SHA-256 CPU or 408 MB RAM idly on every
     * `refreshLocalModels()`. Use [ensureReflexEngineOpened] when Reflex triage is actually invoked.
     */
    private fun syncReflexEngineWithLocalFiles(files: List<LocalModelFile>): Triple<Boolean, Boolean, String> {
        val q4rf = files.firstOrNull {
            !it.isPartial && it.file.name.equals(ModelCatalog.REFLEX_QWEN35_FILENAME, ignoreCase = true)
        }?.file ?: files.firstOrNull {
            !it.isPartial && (it.role == ModelRole.REFLEX || it.file.name.endsWith(".q4rf", ignoreCase = true))
        }?.file
        installedReflexFile = q4rf
        if (q4rf == null) {
            if (reflexEngine.isReady) {
                runCatching { reflexEngine.close() }
            }
            return Triple(false, false, "")
        }
        return Triple(true, reflexEngine.isReady, q4rf.name)
    }

    /**
     * Lazily opens the installed Tier-0 Reflex 0.8B model strictly on demand when triage/routing runs.
     */
    fun ensureReflexEngineOpened(): Boolean {
        if (reflexEngine.isReady) return true
        val q4rf = installedReflexFile ?: return false
        if (!q4rf.isFile) return false
        val opened = runCatching {
            reflexEngine.openIfAvailable(
                q4rfFile = q4rf,
                numThreads = 2,
                maxCtx = 2048,
                verifySha256 = true,
            )
        }.getOrDefault(false)
        if (opened) {
            _ui.update { it.copy(reflexEngineReady = true) }
        }
        return opened
    }

    /**
     * Re-enqueues any paused/reboot-interrupted `.part` + `.part.meta` downloads cleanly (`#35`).
     */
    fun resumePausedDownloads(): Int {
        val cur = _ui.value
        val effectiveCatalog = ModelCatalog.mergeBuiltInDayOneDefaults(cur.catalog)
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
        startOneTapOnboardingDownloadWithStatus(
            preferMaxQuality = preferMaxQuality,
            includeImagePack = includeImagePack,
        )
    }

    private fun startOneTapOnboardingDownloadWithStatus(
        preferMaxQuality: Boolean? = null,
        includeImagePack: Boolean? = null,
    ): String {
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
        val bundle = if (chosenEngram == EngramChoice.Q4_FAST && !wantImagePack) {
            HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.CORE_AI, effectiveCatalog)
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
        if (!storage.hasRoomFor(pendingBytes)) {
            val needLabel = HarmonyPackCatalog.formatPackGib(pendingBytes)
            val freeLabel = HarmonyPackCatalog.formatPackGib(storage.freeBytes)
            val msg = if (isAr) {
                "لا توجد مساحة تخزين كافية للذكاء الأساسي (المطلوب ${isolateLtr("~$needLabel")} · المتاح ${isolateLtr(freeLabel)}) — أفرغ مساحة وحاول مجدداً."
            } else {
                "Not enough free storage for Core AI (need ~$needLabel, $freeLabel free) — free up space and retry."
            }
            _ui.update { it.copy(engineStatusBanner = msg) }
            return msg
        }
        repo.enqueueDownloadBatch(pending, preferUidt = true, wifiOnly = cur.wifiOnlyDownloads)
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
     * Switches the active Harmony Image Studio pack (`Fast` vs `Studio Max`) when installed.
     */
    fun selectImagePackMode(packId: String) {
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

    /**
     * Deletes an installed optional [ImageModelPack], preserving shared files needed by other installed packs.
     */
    fun removeImagePack(pack: ImageModelPack) {
        viewModelScope.launch(Dispatchers.IO) {
            val otherIds = _ui.value.installedImagePackIds - pack.id
            repo.deleteImagePackFiles(pack, otherIds)
            if (prefs.selectedImagePackId == pack.id) {
                prefs.selectedImagePackId = otherIds.firstOrNull() ?: HarmonyPreferences.DEFAULT_IMAGE_PACK_ID
            }
            refreshLocalModels()
        }
    }

    /**
     * One-tap optional download for Harmony Image Studio (strictly Play-legal commercial pack).
     */
    fun startOptionalImagePackDownload(
        pack: ImageModelPack = ImageModelCatalog.defaultOfficialPack(),
    ): String {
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
        val arts = ImageModelCatalog.catalogArtifactsForPack(pack, cur.catalog)
            .ifEmpty { ImageModelCatalog.builtInVerifiedArtifactsForPack(pack) }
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

    /**
     * Unified 1-click download entrypoint for the APK's ONLY 3 packs:
     * 1. [HarmonyPackId.CORE_AI] — Mandatory Core AI bundle (LLM + Engram + Vision + Arabic OCR + DFlash2 + tokenizer/companions)
     * 2. [HarmonyPackId.IMAGE_GENERATION] — Optional Image Generation pack
     * 3. [HarmonyPackId.VOICE] — Optional Voice pack (ASR + TTS + built-in native VAD)
     */
    fun startPackDownload(packId: HarmonyPackId): String {
        return when (packId) {
            HarmonyPackId.CORE_AI -> startOneTapOnboardingDownloadWithStatus(
                preferMaxQuality = false,
                includeImagePack = false,
            )
            HarmonyPackId.IMAGE_GENERATION -> startOptionalImagePackDownload(ImageModelCatalog.defaultOfficialPack())
            HarmonyPackId.VOICE -> startOptionalVoicePackDownload()
        }
    }

    /**
     * One-click atomic download for Pack #3 (**Voice**): bundles Cohere Transcribe 2.0 Nano (ASR)
     * and Audar-TTS-V1-Flash + NeuCodec Q8 (TTS) together under one button (native VAD is built-in).
     */
    fun startOptionalVoicePackDownload(): String {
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

    /**
     * One-click pause for any of the 3 packs (cancels both primary and companion `.json` transfers
     * while keeping resumable `.part` chunks).
     */
    fun pausePackDownload(packId: HarmonyPackId) {
        val cur = _ui.value
        val targets = HarmonyPackCatalog.packTransferFilenames(packId, cur.catalog)
        targets.forEach { repo.cancelDownload(it) }
        _ui.update { state ->
            state.copy(
                downloads = state.downloads - targets.toSet(),
                onboardingAutoStartPending = if (packId == HarmonyPackId.CORE_AI) false else state.onboardingAutoStartPending,
            )
        }
        refreshLocalModels()
    }

    /**
     * One-click atomic remove for any of the 3 packs (stops active engine/audio session safely first).
     */
    fun removePack(packId: HarmonyPackId) {
        when (packId) {
            HarmonyPackId.CORE_AI -> removeCorePack()
            HarmonyPackId.IMAGE_GENERATION -> removeImagePack(ImageModelCatalog.defaultOfficialPack())
            HarmonyPackId.VOICE -> removeVoicePack()
        }
    }

    fun removeVoicePack() {
        pausePackDownload(HarmonyPackId.VOICE)
        viewModelScope.launch(Dispatchers.IO) {
            withContext(Dispatchers.Main) {
                stopFullDuplexLiveVoice()
            }
            runCatching { offlineAudioOrchestrator.releaseNativeSession() }
            repo.deleteVoicePackFiles()
            refreshLocalModels()
        }
    }

    fun removeCorePack() {
        pausePackDownload(HarmonyPackId.CORE_AI)
        viewModelScope.launch(Dispatchers.IO) {
            val cur = _ui.value
            if (cur.telemetry.running && !cur.telemetry.attachedExternal) {
                withContext(Dispatchers.Main) { stopEngine() }
                delay(600L)
            }
            runCatching { reflexEngine.close() }
            runCatching { WaraqaOcrService.close() }
            repo.deleteCorePackFiles(cur.catalog)
            prefs.selectedModelFile = ""
            prefs.selectedEngramFile = ""
            refreshLocalModels()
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
                engineStatusBanner = stringsForLanguage(resolveIsArabic(it.appLanguage))
                    .bannerDownloadsPaused,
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

    fun mountCustomFileZeroCopyForDraft(
        uri: Uri,
        role: ModelRole,
        onComplete: (String?, String, Boolean, HarmonyBinaryValidator.ValidationResult) -> Unit,
    ) {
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

    fun releaseUnreferencedDraftSafGrants(
        candidateUris: Set<String>,
        keptUris: Set<String> = emptySet(),
    ) {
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
        if (SafZeroCopyByomMount.isContentUri(trimmed)) {
            return SafZeroCopyByomMount.validateMountedUri(appContext, trimmed, role)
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

    /**
     * Imports a user-selected BYOM `.q4img` pack strictly on `viewModelScope` (`Dispatchers.IO`),
     * surviving `LazyColumn` scroll/disposal and always cleaning up `.importing.tmp` (#156 [PR152-1]).
     */
    fun importByomImagePackFromSaf(
        uri: Uri,
        isArabic: Boolean,
        onComplete: (Boolean, String) -> Unit,
    ) {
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
            reconfigureRunningEngineLocalApi()
            reconfigureRunningMcpLocalServer()
        }
    }

    fun setLocalApiServerEnabled(enabled: Boolean) {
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
        reconfigureRunningMcpLocalServer()
    }

    fun setLanEnabled(enabled: Boolean) {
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
        reconfigureRunningMcpLocalServer()
    }

    private fun effectiveLocalServiceApiKey(s: HarmonyUiState): String =
        if (s.localApiServerEnabled) s.apiKey.ifEmpty { prefs.apiKey } else ""

    private fun effectiveLocalBindHost(s: HarmonyUiState): String =
        if (s.localApiServerEnabled && s.lanEnabled) {
            LocalApiServerConfig.LAN_BIND_HOST
        } else {
            LocalApiServerConfig.LOOPBACK_HOST
        }

    fun buildLocalApiServerConfig(): LocalApiServerConfig {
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

    private fun reconfigureRunningEngineLocalApi() {
        val s = _ui.value
        val engineActiveOrTransitioning =
            s.telemetry.running || s.isImageHandoffActive || engineStartOrRunning.get()
        if (!engineActiveOrTransitioning || s.telemetry.attachedExternal) return
        val cfg = buildLocalApiServerConfig()
        runCatching {
            appContext.startService(HarmonyEngineService.buildReconfigureLocalApiIntent(appContext, cfg))
        }
    }

    /**
     * Atomically rebinds a running `/mcp` local server whenever LAN, Local API, port, or Bearer key
     * changes — preventing stale `0.0.0.0` sockets after LAN/Local API toggle (#165 [PR162-1]).
     */
    private fun reconfigureRunningMcpLocalServer() {
        if (!shouldAttemptMcpReconfigure(
                serverLazyInitialized = mcpLocalServerLazy.isInitialized(),
                startOrRunning = mcpServerStartOrRunning.get(),
            )
        ) {
            return
        }
        mcpServerReconfigJob?.cancel()
        mcpServerReconfigJob = viewModelScope.launch(Dispatchers.IO) {
            mcpServerReconfigMutex.withLock {
                if (!mcpLocalServerLazy.isInitialized() || !mcpLocalServer.isRunning) return@withLock
                val s = _ui.value
                val bindHost = effectiveLocalBindHost(s)
                val token = if (s.localApiServerEnabled && s.lanEnabled) {
                    prefs.ensureApiKeyForLan()
                } else {
                    effectiveLocalServiceApiKey(s)
                }
                val desiredPort = s.mcpLocalServerPort.takeIf { it != s.port }
                    ?: (s.port + 1).coerceIn(1024, 65535)
                try {
                    val actualPort = mcpLocalServer.start(
                        bindHost = bindHost,
                        port = desiredPort,
                        requireValidLanToken = token,
                    )
                    mcpServerStartOrRunning.set(true)
                    prefs.mcpServerPort = actualPort
                    _ui.update {
                        it.copy(
                            apiKey = token.ifBlank { it.apiKey },
                            mcpLocalServerRunning = true,
                            mcpLocalServerPort = actualPort,
                        )
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    runCatching { mcpLocalServer.stop() }
                    mcpServerStartOrRunning.set(false)
                    prefs.mcpServerEnabled = false
                    _ui.update {
                        it.copy(
                            mcpLocalServerRunning = false,
                            engineStatusBanner = err.message ?: "Stopped local /mcp server after rebind failure.",
                        )
                    }
                }
            }
        }
    }

    fun regenerateApiKey() {
        userMutatedApiKey.set(true)
        val fresh = LocalApiServerConfig.generateBearerToken256()
        prefs.apiKey = fresh
        _ui.update { it.copy(apiKey = fresh) }
        reconfigureRunningEngineLocalApi()
        reconfigureRunningMcpLocalServer()
    }

    fun regenerateEphemeralLanToken() {
        userMutatedApiKey.set(true)
        val fresh = LocalApiServerConfig.generateBearerToken256()
        prefs.apiKey = fresh
        _ui.update { it.copy(apiKey = fresh) }
        reconfigureRunningEngineLocalApi()
        reconfigureRunningMcpLocalServer()
    }

    fun refreshLanIpAddress() {
        viewModelScope.launch(Dispatchers.IO) {
            val ip = ApiHubConfig.discoverLocalLanIpv4()
            _ui.update { it.copy(localLanIpv4 = ip) }
        }
    }

    fun setApiHubKeepAwake(enabled: Boolean) {
        prefs.apiHubKeepAwake = enabled
        _ui.update { it.copy(apiHubKeepAwake = enabled) }
        if (_ui.value.telemetry.running) {
            runCatching {
                appContext.startService(HarmonyEngineService.buildSetApiHubKeepAwakeIntent(appContext, enabled))
            }
        }
    }

    // ---- Bidirectional Streamable-HTTP MCP (Client + Local /mcp Server) ----

    private val mcpEndpointRoamer: com.harmony.qwen4.mcp.McpEndpointRoamer by lazy {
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

    private val pcControlSupervisorLazy = lazy {
        com.harmony.qwen4.mcp.PcControlEventSupervisor(
            client = mcpPcControlClient,
            scope = viewModelScope,
            isForegroundFlow = uiForeground,
            networkStatusFlow = NetworkMonitor.observeNetworkStatus(appContext),
            endpointRoamer = mcpEndpointRoamer,
            initialNetworkStatus = NetworkMonitor.currentNetworkStatus(appContext),
        )
    }

    private val pcControlSupervisor: com.harmony.qwen4.mcp.PcControlEventSupervisor
        get() = pcControlSupervisorLazy.value

    private val fastConnectOAuthClient: McpOAuthPkceClient by lazy {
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

    fun addMcpDevicePreset(
        kind: McpDevicePresetKind,
        host: String = "127.0.0.1",
        port: Int = kind.defaultPort,
        useHttps: Boolean = false,
    ): McpServerConfig {
        userMutatedMcpServers.set(true)
        val preset = McpServerStore.createDevicePreset(
            kind = kind,
            host = host,
            port = port,
            useHttps = useHttps,
        )
        val updated = mcpServerStore.upsertServer(preset)
        _ui.update { it.copy(mcpServers = updated) }
        return preset
    }

    fun addWindowsPcGeminiMcpPreset(
        host: String = "127.0.0.1",
        port: Int = McpServerStore.WINDOWS_PC_DEFAULT_PORT,
        useHttps: Boolean = false,
    ): McpServerConfig = addMcpDevicePreset(
        kind = McpDevicePresetKind.PC,
        host = host,
        port = port,
        useHttps = useHttps,
    )

    fun upsertMcpServer(
        config: McpServerConfig,
        bearerToken: String? = null,
        customHeaders: Map<String, String> = emptyMap(),
    ) {
        userMutatedMcpServers.set(true)
        val updated = mcpServerStore.upsertServer(config)
        if (!bearerToken.isNullOrBlank()) {
            mcpServerStore.saveBearerToken(config.id, bearerToken)
        }
        if (customHeaders.isNotEmpty()) {
            mcpServerStore.saveCustomHeaders(config.id, customHeaders)
        }
        _ui.update { it.copy(mcpServers = mcpServerStore.loadServers().ifEmpty { updated }) }
    }

    fun importMcpServersJson(rawJson: String): McpConfigImportResult {
        userMutatedMcpServers.set(true)
        val result = McpConfigImporter.applyImportToStore(mcpServerStore, rawJson)
        _ui.update { it.copy(mcpServers = mcpServerStore.loadServers()) }
        return result
    }

    fun removeMcpServer(serverId: String) {
        userMutatedMcpServers.set(true)
        stopPcControlEvents(serverId)
        val existing = mcpServerStore.getServer(serverId)
        val updated = mcpServerStore.removeServer(serverId)
        _ui.update { it.copy(mcpServers = updated) }
        if (existing != null) {
            viewModelScope.launch(Dispatchers.IO) {
                mcpHttpClient.closeSession(existing.endpointUrl)
                for (fb in existing.fallbackEndpointUrls) {
                    mcpHttpClient.closeSession(fb)
                }
            }
        }
    }

    fun setMcpServerEnabled(serverId: String, enabled: Boolean) {
        userMutatedMcpServers.set(true)
        if (!enabled) {
            stopPcControlEvents(serverId)
        }
        val updated = mcpServerStore.setServerEnabled(serverId, enabled)
        _ui.update { it.copy(mcpServers = updated) }
    }

    fun setMcpServerPolicyProfile(serverId: String, profile: McpPolicyProfile) {
        userMutatedMcpServers.set(true)
        val updated = mcpServerStore.setPolicyProfile(serverId, profile)
        _ui.update { it.copy(mcpServers = updated) }
    }

    fun saveMcpBearerToken(serverId: String, token: String) {
        userMutatedMcpServers.set(true)
        mcpServerStore.saveBearerToken(serverId, token)
        _ui.update { it.copy(mcpServers = mcpServerStore.loadServers()) }
    }

    fun saveMcpCustomHeaders(serverId: String, headers: Map<String, String>) {
        userMutatedMcpServers.set(true)
        mcpServerStore.saveCustomHeaders(serverId, headers)
        _ui.update { it.copy(mcpServers = mcpServerStore.loadServers()) }
    }

    /**
     * Stages an incoming `harmony-mcp://pair` deep link for explicit user confirmation (`#73`):
     * NEVER silently adds/overwrites an MCP server, pre-pins a TLS fingerprint, or initiates OAuth!
     */
    fun requestMcpPairDeepLinkConfirmation(
        rawUri: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val parsed = McpPairUriParser.parse(rawUri)
        if (parsed == null) {
            onResult(false, "Invalid harmony-mcp://pair URI")
            return
        }
        val id = McpServerStore.sanitizeServerId(parsed.handle)
        val exists = mcpServerStore.getServer(id) != null
        val fpNote = if (parsed.tlsFingerprintSha256.isNotBlank()) {
            " · TLS SHA-256 ${parsed.tlsFingerprintSha256.take(16)}…"
        } else {
            ""
        }
        val overwriteNote = if (exists) " (will replace existing ${parsed.handle})" else ""
        val notice = "Confirm MCP pairing for ${parsed.handle} (${parsed.endpointUrl}$fpNote)$overwriteNote before connecting."
        _ui.update {
            it.copy(
                pendingMcpPairDeepLink = PendingMcpPairDeepLink(
                    rawUri = rawUri,
                    parsed = parsed,
                    willOverwriteExisting = exists,
                ),
                manifestNotice = notice,
            )
        }
        onResult(true, notice)
    }

    /**
     * Executes a previously staged [PendingMcpPairDeepLink] ONLY after explicit user confirmation (`#73`).
     */
    fun confirmMcpPairDeepLink(
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val staged = _ui.value.pendingMcpPairDeepLink ?: run {
            onResult(false, "No pending MCP pairing request")
            return
        }
        _ui.update { it.copy(pendingMcpPairDeepLink = null) }
        val parsed = staged.parsed
        val id = McpServerStore.sanitizeServerId(parsed.handle)
        val existing = mcpServerStore.getServer(id)
        val fallbackUrls = McpServerConfig.sanitizeFallbackUrls(
            primaryEndpointUrl = parsed.endpointUrl,
            candidates = listOfNotNull(parsed.tailscaleUrl.takeIf { it.isNotBlank() }),
        )
        val serviceName = parsed.serviceName.ifBlank { existing?.discoveredServiceName.orEmpty() }
        val cfg = McpServerConfig(
            id = id,
            handle = parsed.handle,
            name = parsed.displayName,
            endpointUrl = parsed.endpointUrl,
            enabled = true,
            presetKind = McpServerConfig.PRESET_GEMINI_PC_MCP,
            authMode = McpAuthMode.OAUTH_PKCE_PIN,
            policyProfile = McpPolicyProfile.BALANCED,
            fallbackEndpointUrls = fallbackUrls,
            discoveredServiceName = serviceName,
        )
        if (parsed.tlsFingerprintSha256.isNotBlank() &&
            McpNetworkSecurityGuard.isEligibleForSelfSignedLanTofuUrl(parsed.endpointUrl)
        ) {
            mcpTofuPinStore.prePinFromPairing(parsed.endpointUrl, parsed.tlsFingerprintSha256)
        }
        upsertMcpServer(cfg)
        if (parsed.pin.length == 6) {
            pairMcpServerWithPin(cfg.id, parsed.pin) { ok, msg ->
                _ui.update { it.copy(manifestNotice = "${cfg.handle}: $msg") }
                onResult(ok, "${cfg.handle}: $msg")
            }
        } else {
            val msg = "Added ${cfg.handle} (${cfg.endpointUrl}) — enter 6-digit Pairing PIN to finish pairing"
            _ui.update { it.copy(manifestNotice = msg) }
            onResult(true, msg)
        }
    }

    fun dismissMcpPairDeepLink() {
        _ui.update { it.copy(pendingMcpPairDeepLink = null) }
    }

    /**
     * Safe alias preserving signature while enforcing explicit confirmation (`#73`).
     */
    fun handleMcpPairDeepLink(
        rawUri: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        requestMcpPairDeepLinkConfirmation(rawUri, onResult)
    }

    fun startMcpLanMdnsScan() {
        if (!ApiHubConfig.hasLocalNetworkPermission(appContext)) {
            _ui.update {
                it.copy(
                    mcpLanScanning = false,
                    mcpLanStatusMessage = "Local Network permission required for LAN mDNS discovery.",
                )
            }
            return
        }
        mcpLanDiscovery.start(
            onServicesChanged = { list ->
                _ui.update { it.copy(mcpLanDiscoveredServices = list) }
            },
            onStatusChanged = { scanning, status ->
                _ui.update { it.copy(mcpLanScanning = scanning, mcpLanStatusMessage = status) }
            },
        )
    }

    fun stopMcpLanMdnsScan() {
        mcpLanDiscovery.stop()
        _ui.update { it.copy(mcpLanScanning = false) }
    }

    fun addDiscoveredLanMcpService(svc: DiscoveredMcpLanService): McpServerConfig {
        val id = McpServerStore.sanitizeServerId(svc.handle)
        val fallbackUrls = McpServerConfig.sanitizeFallbackUrls(
            primaryEndpointUrl = svc.endpointUrl,
            candidates = listOfNotNull(svc.tailscaleUrl.takeIf { it.isNotBlank() }),
        )
        val cfg = McpServerConfig(
            id = id,
            handle = svc.handle,
            name = svc.displayName,
            endpointUrl = svc.endpointUrl,
            enabled = true,
            presetKind = McpServerConfig.PRESET_GEMINI_PC_MCP,
            authMode = McpAuthMode.OAUTH_PKCE_PIN,
            policyProfile = McpPolicyProfile.BALANCED,
            fallbackEndpointUrls = fallbackUrls,
            discoveredServiceName = svc.serviceName,
        )
        if (svc.tlsFingerprintSha256.isNotBlank() &&
            McpNetworkSecurityGuard.isEligibleForSelfSignedLanTofuUrl(svc.endpointUrl)
        ) {
            mcpTofuPinStore.prePinFromPairing(svc.endpointUrl, svc.tlsFingerprintSha256)
        }
        upsertMcpServer(cfg)
        return cfg
    }

    fun startPcControlEvents(serverId: String) {
        val srv = mcpServerStore.getServer(serverId) ?: return
        if (!srv.enabled) return
        pcControlCalls.remove(serverId)?.cancel()
        val initialJobs = _ui.value.pcControlStates[serverId]?.activeJobs ?: 0
        pcControlSupervisor.start(
            serverId = serverId,
            routeProvider = {
                mcpServerStore.getServer(serverId)
                    ?.takeIf { it.enabled }
                    ?.toEndpointRouteConfig()
            },
            authProvider = { forceRefresh ->
                val fresh = mcpServerStore.getServer(serverId) ?: return@start null
                mcpToolBridge.authorizationProviderFor(fresh).authorizationHeader(forceRefresh = forceRefresh)
            },
            customHeadersProvider = { mcpServerStore.getCustomHeaders(serverId) },
            initialActiveJobs = initialJobs,
            callbacks = com.harmony.qwen4.mcp.PcControlSupervisorCallbacks(
                onConnected = { activeUrl ->
                    _ui.update { st ->
                        val cur = st.pcControlStates[serverId] ?: PcControlLiveState(serverId)
                        st.copy(
                            pcControlStates = st.pcControlStates + (
                                serverId to cur.copy(
                                    connected = true,
                                    lastError = "",
                                    activeEndpointUrl = activeUrl,
                                )
                            ),
                        )
                    }
                },
                onEvent = { ev, activeUrl ->
                    _ui.update { st ->
                        val cur = st.pcControlStates[serverId] ?: PcControlLiveState(serverId, connected = true)
                        val next = cur.copy(
                            connected = true,
                            paused = ev.paused ?: cur.paused,
                            activeJobs = ev.activeJobs ?: if (ev.type == "cancelled_all") 0 else cur.activeJobs,
                            lastTool = ev.tool.ifBlank { cur.lastTool },
                            lastLabel = ev.label.ifBlank {
                                if (ev.type == "cancelled_all") "Emergency stop (${ev.cancelled ?: 0} cancelled)" else cur.lastLabel
                            },
                            serverVersion = ev.version.ifBlank { cur.serverVersion },
                            lastError = "",
                            activeEndpointUrl = activeUrl,
                        )
                        st.copy(pcControlStates = st.pcControlStates + (serverId to next))
                    }
                },
                onDisconnected = { err, _, pausedForBg ->
                    _ui.update { st ->
                        val cur = st.pcControlStates[serverId] ?: PcControlLiveState(serverId)
                        st.copy(
                            pcControlStates = st.pcControlStates + (
                                serverId to cur.copy(
                                    connected = false,
                                    lastError = if (pausedForBg) "" else err.orEmpty(),
                                )
                            ),
                        )
                    }
                },
            ),
        )
    }

    fun stopPcControlEvents(serverId: String) {
        pcControlCalls.remove(serverId)?.cancel()
        if (pcControlSupervisorLazy.isInitialized()) {
            pcControlSupervisorLazy.value.stop(serverId)
        }
        _ui.update { st ->
            val cur = st.pcControlStates[serverId] ?: return@update st
            st.copy(pcControlStates = st.pcControlStates + (serverId to cur.copy(connected = false)))
        }
    }

    fun sendPcControlEmergencyStop(
        serverId: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        dispatchPcControlAction(serverId, McpPcControlClient.ACTION_CANCEL_ALL, onResult)
    }

    fun togglePcControlPause(
        serverId: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        val currentlyPaused = _ui.value.pcControlStates[serverId]?.paused == true
        val action = if (currentlyPaused) McpPcControlClient.ACTION_RESUME else McpPcControlClient.ACTION_PAUSE
        dispatchPcControlAction(serverId, action, onResult)
    }

    private fun dispatchPcControlAction(
        serverId: String,
        action: String,
        onResult: (Boolean, String) -> Unit,
    ) {
        val srv = mcpServerStore.getServer(serverId) ?: run {
            onResult(false, "Unknown MCP server")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val auth = mcpToolBridge.authorizationProviderFor(srv)
                val headers = mcpServerStore.getCustomHeaders(serverId)
                val res = mcpPcControlClient.sendControlAction(
                    mcpEndpointUrl = srv.endpointUrl,
                    action = action,
                    auth = auth,
                    customHeaders = headers,
                    fallbackEndpointUrls = srv.fallbackEndpointUrls,
                    lastReachableEndpointUrl = srv.lastReachableEndpointUrl,
                    onEndpointPromoted = { winnerUrl ->
                        val updated = mcpServerStore.recordReachableEndpoint(serverId, winnerUrl)
                        _ui.update { it.copy(mcpServers = updated) }
                    },
                )
                if (action == McpPcControlClient.ACTION_CANCEL_ALL && pcControlSupervisorLazy.isInitialized()) {
                    pcControlSupervisorLazy.value.updateActiveJobs(serverId, 0)
                }
                _ui.update { st ->
                    val cur = st.pcControlStates[serverId] ?: PcControlLiveState(serverId)
                    val next = cur.copy(
                        paused = res.paused ?: cur.paused,
                        activeJobs = if (action == McpPcControlClient.ACTION_CANCEL_ALL) 0 else cur.activeJobs,
                        lastLabel = res.message,
                        lastError = "",
                    )
                    st.copy(pcControlStates = st.pcControlStates + (serverId to next))
                }
                withContext(Dispatchers.Main) { onResult(res.ok, res.message) }
            } catch (t: Throwable) {
                val msg = t.message ?: t.javaClass.simpleName
                withContext(Dispatchers.Main) { onResult(false, msg) }
            }
        }
    }

    fun pairMcpServerWithPin(
        serverId: String,
        pin: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(mcpBusyServerId = serverId) }
            try {
                val srv = mcpServerStore.getServer(serverId)
                    ?: throw IllegalArgumentException("Unknown MCP server: $serverId")
                if (srv.fallbackEndpointUrls.isNotEmpty() || srv.discoveredServiceName.isNotBlank()) {
                    // Strictly sequential single-use 6-digit PIN pairing: LAN first (fast 3 s
                    // connect timeout) -> optional mDNS re-resolve -> Tailscale fallback ONLY on
                    // unreachable error (never racing a single-use PIN in parallel!).
                    val paired = mcpEndpointRoamer.executePairingSequentially(
                        route = srv.toEndpointRouteConfig(),
                    ) { candidateUrl ->
                        fastConnectOAuthClient.pairWithPinAndExchangeToken(
                            mcpEndpointUrl = candidateUrl,
                            pairingPin = pin,
                        )
                    }
                    mcpServerStore.saveOAuthTokens(serverId, paired.value)
                } else {
                    mcpToolBridge.pairServerWithPin(serverId, pin)
                }
                val activeConvId = _ui.value.activeConversationId.ifBlank { McpToolBridge.DEFAULT_SPILL_CONV_ID }
                val tools = mcpToolBridge.discoverToolsForServer(serverId, convId = activeConvId)
                _ui.update { it.copy(mcpServers = mcpServerStore.loadServers(), mcpBusyServerId = null) }
                withContext(Dispatchers.Main) {
                    onResult(true, "Paired & discovered ${tools.size} tools")
                }
            } catch (t: Throwable) {
                val tofuMismatch = findTofuMismatch(t)
                val msg = tofuMismatch?.messageEn ?: (t.message ?: t.javaClass.simpleName)
                _ui.update {
                    it.copy(
                        mcpServers = mcpServerStore.loadServers(),
                        mcpBusyServerId = null,
                        pendingMcpTofuMismatch = tofuMismatch ?: it.pendingMcpTofuMismatch,
                    )
                }
                withContext(Dispatchers.Main) {
                    onResult(false, msg)
                }
            }
        }
    }

    fun discoverMcpServerTools(
        serverId: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            _ui.update { it.copy(mcpBusyServerId = serverId) }
            try {
                val activeConvId = _ui.value.activeConversationId.ifBlank { McpToolBridge.DEFAULT_SPILL_CONV_ID }
                val tools = mcpToolBridge.discoverToolsForServer(serverId, convId = activeConvId)
                _ui.update { it.copy(mcpServers = mcpServerStore.loadServers(), mcpBusyServerId = null) }
                withContext(Dispatchers.Main) {
                    onResult(true, "Discovered ${tools.size} tools")
                }
            } catch (t: Throwable) {
                val tofuMismatch = findTofuMismatch(t)
                val msg = tofuMismatch?.messageEn ?: (t.message ?: t.javaClass.simpleName)
                _ui.update {
                    it.copy(
                        mcpServers = mcpServerStore.loadServers(),
                        mcpBusyServerId = null,
                        pendingMcpTofuMismatch = tofuMismatch ?: it.pendingMcpTofuMismatch,
                    )
                }
                withContext(Dispatchers.Main) {
                    onResult(false, msg)
                }
            }
        }
    }

    private fun findTofuMismatch(t: Throwable?): McpTofuVerificationResult? {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is McpTofuTlsMismatchException) return cur.verification
            cur = cur.cause
            depth++
        }
        return null
    }

    fun resolveMcpApproval(
        choice: McpApprovalChoice,
        expectedRequestId: String? = null,
    ) {
        val (resolvedEntry, nextRequest) = synchronized(mcpApprovalQueueLock) {
            val entry = if (expectedRequestId == null) {
                pendingMcpApprovals.removeFirstOrNull() ?: return
            } else {
                val idx = pendingMcpApprovals.indexOfFirst { it.request.requestId == expectedRequestId }
                if (idx < 0) return
                pendingMcpApprovals.removeAt(idx)
            }
            entry to pendingMcpApprovals.firstOrNull()?.request
        }
        HarmonyApprovalNotificationBus.cancelTicket(resolvedEntry.request.requestId)
        HarmonyNotificationCenter.cancelToolApprovalNotification(appContext, resolvedEntry.request.requestId)
        _ui.update { cur ->
            val updatedGrants = if (choice == McpApprovalChoice.ALWAYS_ALLOW) {
                SessionAutoApproveReducer.recordGrant(
                    grants = cur.sessionAutoApprovedTools,
                    serverId = resolvedEntry.request.serverId,
                    serverName = resolvedEntry.request.serverName,
                    toolName = resolvedEntry.request.toolName,
                )
            } else {
                cur.sessionAutoApprovedTools
            }
            val clearedAttention = if (nextRequest == null) {
                val targetId = cur.generatingConversationId ?: cur.activeConversationId
                cur.needsActionConversationIds - targetId
            } else {
                cur.needsActionConversationIds
            }
            cur.copy(
                pendingMcpApproval = nextRequest,
                sessionAutoApprovedTools = updatedGrants,
                needsActionConversationIds = clearedAttention,
            )
        }
        if (!uiForeground.value && nextRequest != null) {
            HarmonyApprovalNotificationBus.peekTicket(nextRequest.requestId)?.let { nextTicket ->
                HarmonyNotificationCenter.postToolApprovalRequired(
                    context = appContext,
                    ticket = nextTicket,
                )
            }
        }
        resolvedEntry.deferred.complete(choice)
    }

    fun revokeSessionAutoApprove() {
        val grants = _ui.value.sessionAutoApprovedTools
        _ui.update { it.copy(sessionAutoApprovedTools = SessionAutoApproveReducer.revokeAll()) }
        if (grants.isEmpty()) return
        val serverIds = grants.mapTo(LinkedHashSet()) { it.serverId }
        viewModelScope.launch(Dispatchers.IO) {
            var latestServers = _ui.value.mcpServers
            for (sid in serverIds) {
                latestServers = mcpServerStore.clearAlwaysAllowedTools(sid)
            }
            _ui.update { it.copy(mcpServers = latestServers) }
        }
    }

    fun resolveMcpElicitation(
        response: McpElicitationResponse,
        expectedRequestId: String? = null,
    ) {
        val (resolvedEntry, nextRequest) = synchronized(mcpElicitationQueueLock) {
            val head = pendingMcpElicitations.firstOrNull() ?: return
            if (expectedRequestId != null && head.request.requestId != expectedRequestId) {
                return
            }
            pendingMcpElicitations.removeFirst()
            head to pendingMcpElicitations.firstOrNull()?.request
        }
        _ui.update { it.copy(pendingMcpElicitation = nextRequest) }
        resolvedEntry.deferred.complete(response)
    }

    suspend fun requestMcpElicitation(request: McpElicitationRequest): McpElicitationResponse {
        val entry = PendingMcpElicitationEntry(request, CompletableDeferred())
        val shouldDisplayNow = synchronized(mcpElicitationQueueLock) {
            pendingMcpElicitations.addLast(entry)
            pendingMcpElicitations.size == 1
        }
        if (shouldDisplayNow) {
            _ui.update { it.copy(pendingMcpElicitation = request) }
        }
        return try {
            entry.deferred.await()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            McpElicitationResponse(McpElicitationAction.CANCEL)
        } finally {
            val nextRequest = synchronized(mcpElicitationQueueLock) {
                pendingMcpElicitations.remove(entry)
                pendingMcpElicitations.firstOrNull()?.request
            }
            _ui.update { it.copy(pendingMcpElicitation = nextRequest) }
        }
    }

    fun reportMcpTofuMismatch(mismatch: McpTofuVerificationResult) {
        _ui.update { it.copy(pendingMcpTofuMismatch = mismatch) }
    }

    fun retrustMcpTofuPin(mismatch: McpTofuVerificationResult) {
        mcpTofuPinStore.retrustPin(mismatch.hostPort, mismatch.observedSha256)
        _ui.update {
            it.copy(
                pendingMcpTofuMismatch = null,
                manifestNotice = "Re-trusted LAN TLS certificate for ${mismatch.hostPort}",
            )
        }
    }

    fun dismissMcpTofuMismatch() {
        _ui.update { it.copy(pendingMcpTofuMismatch = null) }
    }

    fun launchMcpOAuthCustomTabs(
        authorizationEndpoint: String,
        cimdClientIdUrl: String = McpCimdClientMetadata.DEFAULT_CIMD_CLIENT_ID_URL,
        resource: String = "",
        scope: String = "",
    ): Boolean {
        val cimd = McpCimdClientMetadata(clientIdUrl = cimdClientIdUrl)
        if (!cimd.isValid()) return false
        val pkce = McpOAuthPkceClient.generatePkcePair()
        val stateNonce = McpOAuthPkceClient.generateStateNonce()
        val url = runCatching {
            cimd.buildAuthorizationUrl(
                authorizationEndpoint = authorizationEndpoint,
                pkce = pkce,
                stateNonce = stateNonce,
                resource = resource,
                scope = scope,
            )
        }.getOrNull() ?: return false
        return McpCustomTabsLauncher.launch(appContext, url)
    }

    private suspend fun requestMcpToolApproval(request: McpToolApprovalRequest): McpApprovalChoice {
        val entry = PendingMcpApprovalEntry(request, CompletableDeferred())
        val isArabic = resolveIsArabic(_ui.value.appLanguage)
        val ticket = HarmonyApprovalNotificationBus.registerTicket(
            request = request,
            isArabic = isArabic,
        ) { shadeChoice ->
            resolveMcpApproval(choice = shadeChoice, expectedRequestId = request.requestId)
        }
        val shouldDisplayNow = synchronized(mcpApprovalQueueLock) {
            pendingMcpApprovals.addLast(entry)
            pendingMcpApprovals.size == 1
        }
        if (shouldDisplayNow) {
            _ui.update { cur ->
                val targetConvId = cur.generatingConversationId ?: cur.activeConversationId
                cur.copy(
                    pendingMcpApproval = request,
                    needsActionConversationIds = if (targetConvId.isNotBlank()) {
                        cur.needsActionConversationIds + targetConvId
                    } else {
                        cur.needsActionConversationIds
                    },
                )
            }
        }
        if (!uiForeground.value) {
            HarmonyNotificationCenter.postToolApprovalRequired(
                context = appContext,
                ticket = ticket,
            )
        }
        return try {
            entry.deferred.await()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            McpApprovalChoice.DENY
        } finally {
            HarmonyApprovalNotificationBus.cancelTicket(request.requestId)
            HarmonyNotificationCenter.cancelToolApprovalNotification(appContext, request.requestId)
            val nextRequest = synchronized(mcpApprovalQueueLock) {
                pendingMcpApprovals.remove(entry)
                pendingMcpApprovals.firstOrNull()?.request
            }
            _ui.update { it.copy(pendingMcpApproval = nextRequest) }
        }
    }

    fun setMcpLocalServerRunning(
        running: Boolean,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        if (running) {
            mcpServerStartOrRunning.set(true)
        }
        mcpServerReconfigJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            awaitDeferredStartupHydration()
            mcpServerReconfigMutex.withLock {
                if (!running) {
                    mcpServerStartOrRunning.set(false)
                    if (mcpLocalServerLazy.isInitialized()) {
                        mcpLocalServer.stop()
                    }
                    prefs.mcpServerEnabled = false
                    _ui.update { it.copy(mcpLocalServerRunning = false) }
                    withContext(Dispatchers.Main) { onResult(true, "Local /mcp server stopped") }
                    return@withLock
                }
                try {
                    var s = _ui.value
                    var bindHost = effectiveLocalBindHost(s)
                    if (!McpLocalHttpServer.isLoopbackBindHost(bindHost) && !ApiHubConfig.hasLocalNetworkPermission(appContext)) {
                        mcpServerStartOrRunning.set(false)
                        _ui.update { it.copy(mcpLocalServerRunning = false) }
                        withContext(Dispatchers.Main) {
                            onResult(false, "Local Network permission required to bind /mcp on LAN.")
                        }
                        return@withLock
                    }
                    var token = if (s.localApiServerEnabled && s.lanEnabled) prefs.ensureApiKeyForLan() else effectiveLocalServiceApiKey(s)
                    var desiredPort = s.mcpLocalServerPort.takeIf { it != s.port } ?: (s.port + 1).coerceIn(1024, 65535)
                    var actualPort = mcpLocalServer.start(
                        bindHost = bindHost,
                        port = desiredPort,
                        requireValidLanToken = token,
                    )
                    // Re-check latest bindHost/token/port in case user flipped LAN/Local API mid-start.
                    val latest = _ui.value
                    val latestBindHost = effectiveLocalBindHost(latest)
                    val latestToken = if (latest.localApiServerEnabled && latest.lanEnabled) {
                        prefs.ensureApiKeyForLan()
                    } else {
                        effectiveLocalServiceApiKey(latest)
                    }
                    val latestDesiredPort = latest.mcpLocalServerPort.takeIf { it != latest.port }
                        ?: (latest.port + 1).coerceIn(1024, 65535)
                    if (latestBindHost != bindHost || latestToken != token || latestDesiredPort != desiredPort) {
                        bindHost = latestBindHost
                        token = latestToken
                        desiredPort = latestDesiredPort
                        actualPort = mcpLocalServer.start(
                            bindHost = bindHost,
                            port = desiredPort,
                            requireValidLanToken = token,
                        )
                    }
                    prefs.mcpServerEnabled = true
                    prefs.mcpServerPort = actualPort
                    _ui.update {
                        it.copy(
                            apiKey = token.ifBlank { it.apiKey },
                            mcpLocalServerRunning = true,
                            mcpLocalServerPort = actualPort,
                        )
                    }
                    withContext(Dispatchers.Main) {
                        onResult(true, "Local /mcp server listening on $bindHost:$actualPort/mcp")
                    }
                } catch (t: Throwable) {
                    mcpServerStartOrRunning.set(false)
                    runCatching { if (mcpLocalServerLazy.isInitialized()) mcpLocalServer.stop() }
                    val msg = t.message ?: t.javaClass.simpleName
                    _ui.update { it.copy(mcpLocalServerRunning = false) }
                    withContext(Dispatchers.Main) { onResult(false, msg) }
                }
            }
        }
    }

    private fun buildLocalMcpToolHost(): HarmonyMcpToolHost = object : HarmonyMcpToolHost {
        override suspend fun harmonyChat(
            prompt: String,
            systemPrompt: String?,
            reasoningEffort: String?,
            maxTokens: Int?,
        ): McpToolCallResult {
            val s = _ui.value
            val ep = EndpointConfig(
                mode = EndpointMode.LOCAL_NPU,
                localPort = s.port,
                apiKey = effectiveLocalServiceApiKey(s),
            )
            val msgs = buildList {
                if (!systemPrompt.isNullOrBlank()) add(WireChatMessage("system", systemPrompt))
                add(WireChatMessage("user", prompt))
            }
            val out = StringBuilder()
            var streamErr: String? = null
            api.streamChatCompletion(
                endpoint = ep,
                model = s.telemetry.modelProfile.ifBlank { ApiHubConfig.DEFAULT_MODEL_ID },
                messages = msgs,
                reasoningEffort = reasoningEffort ?: s.thinkingMode.wireEffort,
                maxTokens = maxTokens ?: 1024,
            ).collect { ev ->
                when (ev) {
                    is ChatStreamEvent.ContentDelta -> out.append(ev.text)
                    is ChatStreamEvent.Error -> streamErr = ev.message
                    else -> Unit
                }
            }
            if (out.isEmpty() && !streamErr.isNullOrBlank()) {
                return McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Harmony local engine error: $streamErr")),
                    isError = true,
                )
            }
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text(out.toString().ifBlank { "(empty reply)" })),
                isError = false,
            )
        }

        override suspend fun harmonyOcrArabic(
            imageBase64: String,
            autoOrient: Boolean,
        ): McpToolCallResult {
            if (!WaraqaOcrService.isAvailable(appContext)) {
                return McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Bundled Waraqa offline Arabic OCR engine is unavailable in this build.")),
                    isError = true,
                )
            }
            val bmp = decodeBase64OrDataUriBitmap(imageBase64)
                ?: return McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Invalid base64 PNG/JPEG image payload.")),
                    isError = true,
                )
            val res = try {
                WaraqaOcrService.recognizeBitmap(appContext, bmp, autoOrient = autoOrient)
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
            if (!res.error.isNullOrBlank() && res.text.isBlank()) {
                return McpToolCallResult(listOf(McpContentBlock.Text(res.error)), isError = true)
            }
            val structured = JSONObject().apply {
                put("text", res.text)
                put("lines", res.lines.size)
                put("elapsed_ms", res.elapsedMs)
                put("backend", res.backend)
                if (res.degenerateWarnings.isNotEmpty()) {
                    put("degenerate_warnings", JSONArray(res.degenerateWarnings))
                }
            }
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text(res.text.ifBlank { "(no Arabic text detected)" })),
                isError = false,
                structuredContentJson = structured.toString(),
            )
        }

        override suspend fun harmonyGenerateImage(
            prompt: String,
            aspectRatio: String?,
            qualityMode: String?,
        ): McpToolCallResult = harmonyGenerateImage(
            prompt = prompt,
            aspectRatio = aspectRatio,
            qualityMode = qualityMode,
            transparentRgbaOverride = null,
        )

        override suspend fun harmonyGenerateImage(
            prompt: String,
            aspectRatio: String?,
            qualityMode: String?,
            transparentRgbaOverride: Boolean?,
        ): McpToolCallResult {
            val s = _ui.value
            val imgCap = leaseScheduler.checkImageGenerationCapability()
            if (!imgCap.supported) {
                return McpToolCallResult(
                    content = listOf(McpContentBlock.Text(imgCap.localizedMessage(resolveIsArabic(s.appLanguage)))),
                    isError = true,
                )
            }
            if (s.installedImagePackIds.isEmpty()) {
                return McpToolCallResult(
                    content = listOf(
                        McpContentBlock.Text(
                            "No local Image Generation pack is installed yet on Harmony. Install the Image Generation Pack (FLUX.2-klein-4B) in Harmony Models to enable harmony_generate_image.",
                        ),
                    ),
                    isError = true,
                )
            }
            val spec = resolveMcpImageGenerationSpec(
                rawPrompt = prompt,
                aspectRatio = aspectRatio,
                qualityMode = qualityMode,
                installedPackIds = s.installedImagePackIds,
                defaultSelectedPackId = s.selectedImagePackId,
                transparentRgbaOverride = transparentRgbaOverride,
            )
            if (spec.prompt.isBlank()) {
                return McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Missing required image generation prompt.")),
                    isError = true,
                )
            }
            val safety = ContentSafetyFilter.evaluateImageRequest(
                rawUserPrompt = spec.prompt,
                isPhotoEdit = false,
                isArabicUi = resolveIsArabic(s.appLanguage),
            )
            if (!safety.allowed) {
                return McpToolCallResult(
                    content = listOf(McpContentBlock.Text(safety.refusalMessage)),
                    isError = true,
                )
            }
            val accepted = withContext(Dispatchers.Main) {
                enqueueLocalMcpImageGeneration(spec)
            }
            if (!accepted) {
                return McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Harmony is currently busy generating another response. Please retry once finished.")),
                    isError = true,
                )
            }
            val activePackLabel = ImageModelCatalog.packById(spec.preferredPackId)?.displayName
                ?: s.installedImagePackName
                ?: spec.preferredPackId
            val effectiveSteps = spec.stepsOverride
                ?: ImageModelCatalog.packById(spec.preferredPackId)?.defaultSteps
                ?: 12
            val queued = JSONObject().apply {
                put("status", "accepted")
                put("prompt", spec.prompt)
                put("aspect_ratio", spec.aspectRatio)
                put("quality_mode", spec.qualityMode)
                put("steps", effectiveSteps)
                put("active_pack", activePackLabel)
            }
            return McpToolCallResult(
                content = listOf(
                    McpContentBlock.Text(
                        "Queued on-device image generation on Harmony ($activePackLabel, ${spec.aspectRatio}, ${spec.qualityMode}): ${spec.prompt}",
                    ),
                ),
                isError = false,
                structuredContentJson = queued.toString(),
            )
        }

        override suspend fun harmonyStatus(): McpToolCallResult {
            val s = _ui.value
            val tel = s.telemetry
            val thermal = ThermalTelemetryCache.shared.readFromAndroid(appContext)
            val memAvailMb = MemoryGuard.readMemAvailableMb(appContext)
            val hubStatus = ApiHubConfig.resolveEngineStatus(tel, s.isImageHandoffActive)
            val payload = JSONObject().apply {
                put("engine_running", tel.running)
                put("api_hub_status", hubStatus.name)
                put("model_profile", tel.modelProfile.ifBlank { ApiHubConfig.DEFAULT_MODEL_ID })
                put("backend", tel.backend)
                put("thermal_status", thermal.thermalStatus)
                put("thermal_headroom_30s", thermal.headroom30sOrNull?.toDouble() ?: JSONObject.NULL)
                put("mem_avail_mb", memAvailMb)
                put("mcp_port", s.mcpLocalServerPort)
                put("mcp_protocol_version", com.harmony.qwen4.mcp.McpProtocolConstants.PROTOCOL_VERSION_LATEST)
                put("waraqa_ocr_available", WaraqaOcrService.isAvailable(appContext))
                put("image_packs_installed", s.installedImagePackIds.size)
                put("saf_workspace_configured", s.safWorkspace.isConfigured)
                put("reflex_ready", s.reflexEngineReady)
            }
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text(payload.toString(2))),
                isError = false,
                structuredContentJson = payload.toString(),
            )
        }

        override suspend fun phoneDeviceStatus(): McpToolCallResult {
            val base = harmonyStatus()
            val obj = runCatching { JSONObject(base.structuredContentJson ?: "{}") }.getOrElse { JSONObject() }
            val bm = runCatching { appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager }.getOrNull()
            val batteryPct = runCatching {
                bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            }.getOrDefault(-1)
            val storage = repo.getStorageSummary()
            obj.put("battery_percent", batteryPct)
            obj.put("storage_free_mb", storage.freeBytes / (1024L * 1024L))
            obj.put("platform_appfunctions_ready", HarmonyAppFunctionsService.isPlatformAppFunctionsAvailable())
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text(obj.toString(2))),
                isError = false,
                structuredContentJson = obj.toString(),
            )
        }

        override suspend fun phoneClipboardAction(action: String, text: String?): McpToolCallResult {
            return withContext(Dispatchers.Main) {
                val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@withContext McpToolCallResult(listOf(McpContentBlock.Text("ClipboardManager unavailable.")), isError = true)
                when (action) {
                    "read" -> {
                        val clip = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(appContext)?.toString().orEmpty()
                        McpToolCallResult(listOf(McpContentBlock.Text(clip.ifBlank { "(clipboard empty)" })), isError = false)
                    }
                    "write" -> {
                        cm.setPrimaryClip(ClipData.newPlainText("Harmony", text.orEmpty()))
                        McpToolCallResult(listOf(McpContentBlock.Text("Copied text to device clipboard.")), isError = false)
                    }
                    else -> McpToolCallResult(listOf(McpContentBlock.Text("Unsupported clipboard action '$action'.")), isError = true)
                }
            }
        }

        override suspend fun phoneSetTimerAlarm(
            kind: String,
            seconds: Int?,
            hour: Int?,
            minute: Int?,
            label: String?,
        ): McpToolCallResult {
            val built = if (kind == "timer") {
                SafeAndroidIntents.buildSetTimerSpec(seconds = seconds ?: 60, label = label)
            } else {
                SafeAndroidIntents.buildSetAlarmSpec(hour = hour ?: 8, minute = minute ?: 0, label = label)
            }
            val spec = built.spec
            val launched = built.ok && spec != null && SafeAndroidIntents.launch(appContext, spec)
            return if (launched) {
                McpToolCallResult(listOf(McpContentBlock.Text(built.message)))
            } else {
                McpToolCallResult(listOf(McpContentBlock.Text("No Clock app available to handle $kind intent.")), isError = true)
            }
        }

        override suspend fun phoneCreateNoteCalendar(
            kind: String,
            title: String,
            body: String?,
            startEpochMs: Long?,
            endEpochMs: Long?,
        ): McpToolCallResult {
            return if (kind == "calendar") {
                val built = SafeAndroidIntents.buildAddCalendarEventSpec(
                    title = title,
                    description = body,
                    beginTimeMs = startEpochMs,
                    endTimeMs = endEpochMs,
                )
                val spec = built.spec
                val launched = built.ok && spec != null && SafeAndroidIntents.launch(appContext, spec)
                if (launched) {
                    McpToolCallResult(listOf(McpContentBlock.Text(built.message)))
                } else {
                    McpToolCallResult(listOf(McpContentBlock.Text("No Calendar app available to create event.")), isError = true)
                }
            } else {
                val exportDir = File(appContext.cacheDir, "exports").apply { mkdirs() }
                val safeStem = title.replace(Regex("[^A-Za-z0-9._-]"), "_").take(36).ifBlank { "note" }
                val noteFile = File(exportDir, "${safeStem}_${System.currentTimeMillis()}.md")
                val md = "# $title\n\n${body.orEmpty()}\n"
                runCatching { noteFile.writeText(md, Charsets.UTF_8) }
                McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Saved local Markdown note '${noteFile.name}'.")),
                    structuredContentJson = JSONObject().put("path", noteFile.name).put("title", title).toString(),
                )
            }
        }

        override suspend fun phoneOpenAppOrUrl(url: String?, packageName: String?): McpToolCallResult {
            val ok = when {
                !url.isNullOrBlank() -> {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { appContext.startActivity(intent); true }.getOrDefault(false)
                }
                !packageName.isNullOrBlank() -> {
                    val built = SafeAndroidIntents.buildOpenAppSpec(packageName = packageName)
                    val spec = built.spec
                    built.ok && spec != null && SafeAndroidIntents.launch(appContext, spec)
                }
                else -> false
            }
            return if (ok) {
                McpToolCallResult(listOf(McpContentBlock.Text("Launched target cleanly.")))
            } else {
                McpToolCallResult(listOf(McpContentBlock.Text("Target app or URL could not be resolved.")), isError = true)
            }
        }

        override suspend fun phoneShareContent(text: String, subject: String?, mimeType: String?): McpToolCallResult {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = mimeType?.takeIf { it.startsWith("text/") } ?: "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
                if (!subject.isNullOrBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
            }
            val chooser = Intent.createChooser(send, subject ?: "Share via Harmony").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val ok = runCatching { appContext.startActivity(chooser); true }.getOrDefault(false)
            return if (ok) {
                McpToolCallResult(listOf(McpContentBlock.Text("Opened Android ShareSheet for user confirmation.")))
            } else {
                McpToolCallResult(listOf(McpContentBlock.Text("Could not open Android ShareSheet.")), isError = true)
            }
        }

        override suspend fun phoneOcrSearchablePdf(imageBase64: String, filename: String?): McpToolCallResult {
            val rawBytes = decodeBoundedBase64ImageBytes(imageBase64)
                ?: return McpToolCallResult(
                    listOf(McpContentBlock.Text("Invalid or oversized base64 image payload (max 12 MiB).")),
                    isError = true,
                )
            val exportDir = File(appContext.cacheDir, "exports").apply { mkdirs() }
            val safeName = (filename ?: "waraqa_searchable_${System.currentTimeMillis()}.pdf")
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .let { if (it.endsWith(".pdf", ignoreCase = true)) it else "$it.pdf" }
            val outPdf = File(exportDir, safeName)
            val res = WaraqaOcrService.exportSearchablePdf(appContext, rawBytes, outPdf)
            return if (res.ok && res.pdfFile != null) {
                McpToolCallResult(
                    content = listOf(McpContentBlock.Text("Exported searchable Arabic PDF '${res.pdfFile.name}' (${res.byteSize} bytes).")),
                    structuredContentJson = JSONObject()
                        .put("filename", res.pdfFile.name)
                        .put("bytes", res.byteSize)
                        .toString(),
                )
            } else {
                McpToolCallResult(listOf(McpContentBlock.Text(res.error.ifBlank { "Searchable PDF export failed." })), isError = true)
            }
        }

        override suspend fun quranVerifyQuote(
            text: String,
            expectedRef: String?,
        ): McpToolCallResult {
            val s = _ui.value
            val client = if (s.telemetry.running) quranVerifyClient else QuranVerifyEndpointClient.Unavailable
            val res = client.verifyText(
                text = text,
                port = s.port,
                apiKey = effectiveLocalServiceApiKey(s),
                expectedRef = expectedRef,
            )
            if (res.status == QuranVerifyStatus.UNAVAILABLE) {
                val errObj = JSONObject()
                    .put("ok", false)
                    .put("status", res.status.wire)
                    .put("fail_closed", true)
                    .put("endpoint_available", res.endpointAvailable)
                    .put("db_loaded", res.dbLoaded)
                    .put("error", res.error.ifBlank { "Offline Quran verifier unavailable" })
                    .put("guidance", "Do NOT quote Quran from memory while the offline verifier is unavailable.")
                return McpToolCallResult(
                    content = listOf(McpContentBlock.Text(errObj.toString())),
                    isError = true,
                    structuredContentJson = errObj.toString(),
                )
            }
            val diffsArr = JSONArray()
            for (d in res.wordDiffs) diffsArr.put(d.toJson())
            val outObj = JSONObject().apply {
                put("ok", true)
                put("verified", res.isVerifiedQuran)
                put("status", res.status.wire)
                val vk = res.effectiveVerseKey()
                if (vk.isNotBlank()) put("verse_key", vk)
                if (res.surah > 0) put("surah", res.surah)
                if (res.ayahStart > 0) put("ayah_start", res.ayahStart)
                if (res.ayahEnd > 0) put("ayah_end", res.ayahEnd)
                val p = res.effectiveMadaniPage()
                if (p > 0) put("madani_page", p)
                if (res.canonicalUthmani.isNotBlank()) put("canonical_uthmani", res.canonicalUthmani)
                put("word_diffs_count", res.wordDiffs.size)
                put("word_diffs", diffsArr)
                if (res.isFailClosedNonQuran) put("fail_closed", true)
            }
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text(outObj.toString())),
                isError = false,
                structuredContentJson = outObj.toString(),
            )
        }

        override suspend fun quranLookupAyah(
            ref: String?,
            surah: Int?,
            ayah: Int?,
            ayahEnd: Int?,
            query: String?,
        ): McpToolCallResult {
            val s = _ui.value
            val client = if (s.telemetry.running) quranVerifyClient else QuranVerifyEndpointClient.Unavailable
            val res = client.lookupAyah(
                ref = ref,
                surah = surah,
                ayah = ayah,
                ayahEnd = ayahEnd,
                query = query,
                port = s.port,
                apiKey = effectiveLocalServiceApiKey(s),
            )
            if (!res.ok) {
                val errObj = JSONObject()
                    .put("ok", false)
                    .put("status", if (!res.endpointAvailable || !res.dbLoaded) "unavailable" else "not_found")
                    .put("fail_closed", true)
                    .put("endpoint_available", res.endpointAvailable)
                    .put("db_loaded", res.dbLoaded)
                    .put("error", res.error.ifBlank { "Offline Quran canonical lookup unavailable" })
                    .put("guidance", "Do NOT quote Quran from memory when canonical lookup fails or is unavailable.")
                return McpToolCallResult(
                    content = listOf(McpContentBlock.Text(errObj.toString())),
                    isError = true,
                    structuredContentJson = errObj.toString(),
                )
            }
            val versesArr = JSONArray()
            for (v in res.verses) versesArr.put(v.toJson())
            val outObj = JSONObject()
                .put("ok", true)
                .put("count", res.verses.size)
                .put("verses", versesArr)
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text(outObj.toString())),
                isError = false,
                structuredContentJson = outObj.toString(),
            )
        }
    }

    private fun decodeDataUriBitmap(dataUri: String): Bitmap? = decodeBase64OrDataUriBitmap(dataUri)

    private fun decodeBase64OrDataUriBitmap(raw: String): Bitmap? = runCatching {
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

    fun clearApiKey() {
        val s = _ui.value
        if (prefs.lanEnabled || prefs.localApiServerEnabled || s.lanEnabled || s.localApiServerEnabled || isMcpBoundToLan()) {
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
        reconfigureRunningMcpLocalServer()
    }

    fun setCustomExternalDir(path: String) {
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

    private fun currentSiliconFingerprintKey(): String {
        val socModel = runCatching { Build.SOC_MODEL.orEmpty() }.getOrDefault("")
        return SiliconSanityCheck.buildFingerprintKey(
            buildFingerprint = Build.FINGERPRINT.orEmpty(),
            socModel = socModel,
            appVersionCode = BuildConfig.VERSION_CODE.toLong(),
            engineBuildId = engineBuildId,
        )
    }

    fun dismissSiliconSanityBanner() {
        _ui.update { it.copy(siliconSanityBanner = "") }
    }

    fun runSiliconSanityCheck(manual: Boolean = true) {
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

    fun dispatchSafeAndroidIntent(toolName: String, argsJson: String): SafeIntentResult =
        SafeAndroidIntents.dispatchOnAndroid(appContext, toolName, argsJson)

    fun buildPiiFreeDiagnostics(): String {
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

    fun setSafWorkspaceUri(treeUri: Uri): Boolean {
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

    fun setArabicTypographyHarmonizerEnabled(enabled: Boolean) {
        prefs.arabicTypographyHarmonizerEnabled = enabled
        _ui.update { it.copy(arabicTypographyHarmonizerEnabled = enabled) }
    }

    fun setMingPromptEnhanceEnabled(enabled: Boolean) {
        prefs.mingPromptEnhanceEnabled = enabled
        _ui.update { it.copy(mingPromptEnhanceEnabled = enabled) }
    }

    fun setImageTransparentRgbaEnabled(enabled: Boolean) {
        prefs.imageTransparentRgbaEnabled = enabled
        _ui.update { it.copy(imageTransparentRgbaEnabled = enabled) }
    }

    fun setFlux2SnapbackLockEnabled(enabled: Boolean) {
        prefs.flux2SnapbackLockEnabled = enabled
        _ui.update { it.copy(flux2SnapbackLockEnabled = enabled) }
    }

    fun setFlux2FacefixEnabled(enabled: Boolean) {
        prefs.flux2FacefixEnabled = enabled
        _ui.update { it.copy(flux2FacefixEnabled = enabled) }
    }

    fun setFlux2Stream2SlotEnabled(enabled: Boolean) {
        prefs.flux2Stream2SlotEnabled = enabled
        _ui.update { it.copy(flux2Stream2SlotEnabled = enabled) }
    }

    fun setFlux2VaeTiledBpbEnabled(enabled: Boolean) {
        prefs.flux2VaeTiledBpbEnabled = enabled
        _ui.update { it.copy(flux2VaeTiledBpbEnabled = enabled) }
    }

    fun setFlux2VaeTilePx(tilePx: Int) {
        val clamped = com.harmony.qwen4.image.Flux2StudioConfig.clampVaeTilePx(tilePx)
        prefs.flux2VaeTilePx = clamped
        _ui.update { it.copy(flux2VaeTilePx = clamped) }
    }

    fun setFlux2DiffDiffusionEnabled(enabled: Boolean) {
        prefs.flux2DiffDiffusionEnabled = enabled
        _ui.update { it.copy(flux2DiffDiffusionEnabled = enabled) }
    }

    private fun cleanupStagedFlux2TempFiles(cfg: com.harmony.qwen4.image.Flux2StudioConfig?) {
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

    /**
     * Stages a user-selected gallery photo (Android Photo Picker, `+0` storage permissions) into
     * Harmony's confined staging cache (or Incognito dir) with EXIF auto-rotation applied so
     * [Flux2InpaintEditorDialog] displays upright portrait/landscape geometry (`#225` #1 & #6).
     */
    fun stagePickedPhotoForInpaint(uri: Uri, onReady: (String?) -> Unit) {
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

    /**
     * Launches a clean-room `v4.2` FLUX.2 brush-mask inpainting run (`--canvas`, `--mask`,
     * `--denoise`, `--mask-feather`, Snapback lock, `--diff-diffusion`, `--facefix`,
     * `--stream-2slot`, `--vae-tiled-bpb`) strictly through `ContentSafetyFilter` and the
     * unified `HardwareLeaseScheduler` pipeline.
     */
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
    ) {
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

    /**
     * Re-harmonizes Arabic typography on a generated image in `< 40 ms` CPU (zero NPU cost)
     * whenever the user edits the Arabic text, switches preset, or nudges position.
     */
    fun reharmonizeArabicImage(
        messageId: String,
        mediaRef: String,
        arabicText: String,
        preset: ArabicTypographyPreset,
        offsetNormX: Float = 0f,
        offsetNormY: Float = 0f,
    ) {
        val cleanText = arabicText.trim()
        if (cleanText.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val targetFile = MediaCache.resolveFullFile(appContext, mediaRef) ?: return@launch
            if (!targetFile.isFile) return@launch
            val cleanBackup = File(appContext.cacheDir, "ar_clean_${targetFile.name}")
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

    fun clearSafWorkspace() {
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

    /**
     * Applies an indentation-tolerant [com.harmony.qwen4.data.FuzzyEditPatch] to a file inside the
     * user's configured SAF workspace, recording an atomic pre-edit snapshot in app-private
     * `<filesDir>/agent-undo` strictly before writing (`[B1]`, `+0` permissions).
     */
    fun applyFuzzyPatchToSafWorkspaceFile(
        relativePath: String,
        search: String,
        replace: String,
        replaceAll: Boolean = false,
        onDone: (com.harmony.qwen4.data.EditPatchResult) -> Unit,
    ) {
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

    /**
     * Rolls back the most recent agent/studio file edit batch inside the user's SAF workspace
     * from app-private `<filesDir>/agent-undo` snapshots (`[B1]`, `+0` permissions).
     */
    fun undoLastSafWorkspaceEdit(onDone: (Boolean, String) -> Unit) {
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

    fun applyReflexLeasePacing(
        leaseState: HardwareLeaseState,
        isVaePhase: Boolean = false,
    ): Float = parallelOrchestrator.applyReflexLeasePacing(leaseState, isVaePhase)

    fun cancelAgentTask(taskId: String) {
        parallelOrchestrator.cancelTask(taskId)
    }

    fun cancelAllBackgroundAgents() {
        parallelOrchestrator.cancelAllBackground()
    }

    fun resolvePendingWebApproval(approved: Boolean) {
        parallelOrchestrator.resolvePendingWebApproval(approved)
    }

    fun setCuaExecutionMode(mode: CuaExecutionMode) {
        parallelOrchestrator.setCuaExecutionMode(mode)
    }

    fun dismissTeachGuideStep() {
        parallelOrchestrator.dismissTeachGuideStep()
    }

    fun resolveUncertainAgentTask(taskId: String, confirmedExecuted: Boolean) {
        parallelOrchestrator.resolveUncertainTask(taskId, confirmedExecuted)
    }

    fun launchParallelWebCua(
        title: String,
        url: String,
        userPrompt: String,
        maxRiskTier: TaskRiskTier = TaskRiskTier.READ_ONLY,
        executionMode: CuaExecutionMode = parallelOrchestrator.cuaExecutionMode,
    ): String {
        if (_ui.value.isIncognito) {
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            _ui.update {
                it.copy(
                    engineStatusBanner = if (isAr) {
                        "لا يمكن تشغيل وكلاء الويب في وضع المحادثة المؤقتة."
                    } else {
                        "Background web agents are disabled in Temporary Chat."
                    },
                )
            }
            return ""
        }
        if (!_ui.value.webResearchConsentAccepted) {
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            _ui.update {
                it.copy(
                    engineStatusBanner = if (isAr) {
                        "وكلاء الويب معطّلون للخصوصية دون اتصال. فعّل موافقة البحث على الويب أولاً."
                    } else {
                        "Background web agents are off for offline privacy. Enable Web Research consent first."
                    },
                )
            }
            return ""
        }
        val env = TaskCapabilityEnvelope.sealFromUserPrompt(
            userPrompt = "$userPrompt $url",
            maxRiskTier = maxRiskTier,
        )
        return parallelOrchestrator.launchWebViewCuaTask(
            title = title,
            url = url,
            envelope = env,
            executionMode = executionMode,
        )
    }

    fun launchParallelRemoteMcp(
        title: String,
        serverHandle: String,
        toolName: String,
        arguments: JSONObject,
        userPrompt: String,
        sideEffecting: Boolean = false,
        maxRiskTier: TaskRiskTier = TaskRiskTier.READ_ONLY,
    ): String {
        if (_ui.value.isIncognito) {
            val isAr = resolveIsArabic(_ui.value.appLanguage)
            _ui.update {
                it.copy(
                    engineStatusBanner = if (isAr) {
                        "لا يمكن تشغيل أدوات MCP البعيدة في وضع المحادثة المؤقتة."
                    } else {
                        "Background remote MCP tasks are disabled in Temporary Chat."
                    },
                )
            }
            return ""
        }
        val env = TaskCapabilityEnvelope.sealFromUserPrompt(
            userPrompt = "$userPrompt $serverHandle",
            explicitMcpHandles = setOf(serverHandle),
            maxRiskTier = maxRiskTier,
        )
        return parallelOrchestrator.launchRemoteMcpTask(
            title = title,
            serverHandle = serverHandle,
            toolName = toolName,
            arguments = arguments,
            envelope = env,
            sideEffecting = sideEffecting,
            convId = _ui.value.activeConversationId.ifBlank { McpToolBridge.DEFAULT_SPILL_CONV_ID },
            onRequestApproval = { req -> requestMcpToolApproval(req) },
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Day-One Offline Creative Studio (inclusionAI/ling-cookbook MIT workflows):
    // 1) Slide -> Editable PowerPoint (.pptx)
    // 2) Picture -> Live Code (HTML/CSS/JS) + Visual-First Prompt -> Code
    // ---------------------------------------------------------------------------------------------

    fun runSlideToPptxFromUri(uri: Uri) {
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

    fun runPictureToCodeFromUri(uri: Uri, brief: String = "") {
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

    fun runVisualFirstPromptToCode(
        brief: String,
        viewport: PreviewViewportPreset = PreviewViewportPreset.MOBILE,
    ) {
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

    private suspend fun executeLivePictureToCodeOnBitmap(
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

    fun saveStudioFileToSafWorkspace(
        file: File,
        mimeType: String,
        onDone: (Boolean, String) -> Unit,
    ) {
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

    private fun decodeStudioBitmapFromUri(uri: Uri, maxSidePx: Int): Bitmap? = runCatching {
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
        mcpServerReconfigJob?.cancel()
        mcpServerReconfigJob = null
        searchDebounceJob?.cancel()
        draftDebounceJob?.cancel()
        ttsController.shutdown()
        neuralTtsJob?.cancel()
        fullDuplexWarmupJob?.cancel()
        fullDuplexWarmupJob = null
        activeFullDuplexTtsLease.set(null)
        fullDuplexSession.stop()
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
        val stopMcpServer = mcpLocalServerLazy.isInitialized()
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
            runCatching { reflexEngine.close() }
            if (closePcControlClient) {
                runCatching { mcpPcControlClientLazy.value.close() }
            }
            if (stopMcpServer) {
                runCatching { mcpLocalServerLazy.value.stop() }
            }
            runCatching { historyStore.close() }
        }, "harmony-vm-cleanup").apply {
            isDaemon = true
            start()
        }
        super.onCleared()
    }

    private fun enqueueLocalMcpImageGeneration(spec: McpImageGenerationSpec): Boolean {
        val state = _ui.value
        if (state.isGenerating) return false
        cancelTypingPrewarm(resetFingerprint = true)
        memoryReflectionJob?.cancel()
        val incognito = state.isIncognito
        val convId = state.activeConversationId.ifBlank { UUID.randomUUID().toString() }
        val convTitle = if (state.messages.isEmpty() ||
            state.activeConversationTitle == "New Chat" ||
            state.activeConversationTitle == "Temporary Chat"
        ) {
            if (incognito) "Temporary Chat" else ChatHistoryStore.autoTitleFromPrompt(spec.prompt)
        } else {
            state.activeConversationTitle
        }
        if (!incognito) {
            prefs.activeConversationId = convId
        }
        val nextSeq = (state.messages.lastOrNull()?.seq ?: -1) + 1
        val userMsg = ChatMessage(
            seq = nextSeq,
            role = "user",
            content = spec.prompt,
        )
        startConversationalImageGeneration(
            convId = convId,
            convTitle = convTitle,
            sessionMemorySnapshot = state.activeMemorySnapshot,
            snapshotToPersist = null,
            priorMessages = state.messages,
            userMsg = userMsg,
            rawPrompt = spec.prompt,
            aspectRatio = spec.aspectRatio,
            referenceMediaRef = null,
            isPhotoEdit = false,
            isIncognito = incognito,
            clearComposer = false,
            clearPendingAttachments = false,
            preferredPackIdOverride = spec.preferredPackId,
            stepsOverride = spec.stepsOverride,
            enableMingPromptEnhanceOverride = spec.enablePromptEnhance,
            qualityMode = spec.qualityMode,
            transparentRgbaOverride = spec.transparentRgbaOverride,
        )
        return true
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

    companion object {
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

        private val SUPPORTED_IMAGE_ASPECT_RATIOS = setOf("1:1", "16:9", "9:16", "4:3", "3:4", "3:2", "2:3")
        private val IMAGE_FILE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "heic", "heif", "bmp")
        private val VIDEO_FILE_EXTENSIONS = setOf("mp4", "mov", "webm", "mkv", "m4v", "3gp")
        private val AUDIO_FILE_EXTENSIONS = setOf("wav", "mp3", "m4a", "ogg", "opus", "flac", "aac")
        private val RAW_ERROR_CODE_RE = Regex("^[a-z0-9]+(?:_[a-z0-9]+)+$")
        private val DOC_ONLY_GENERIC_PROMPT_RE = Regex(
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

        private val ATTACHMENT_ACCESS_ERROR_RE = Regex(
            "(?i)(securityexception|filenotfoundexception|has no access|permission denial|permission denied|" +
                "requires permission|not permitted|\\beacces\\b|\\beperm\\b|setdatasource failed|" +
                "0xffffffea|0x80000000|status\\s*=\\s*-?(?:0x[0-9a-f]+|\\d+)|no such file|\\benoent\\b|" +
                "file not found|open failed)",
        )
        private val ATTACHMENT_HEX_STATUS_RE = Regex("(?i)\\b(?:status\\s*=\\s*-?(?:0x[0-9a-f]+|\\d+)|0x[0-9a-f]{4,})\\b")
        private val ATTACHMENT_UNIX_PATH_RE = Regex("/(?:data|storage|mnt|proc|vendor|system|cache|sdcard|tmp)/\\S+")
        private val ATTACHMENT_PACKAGE_ID_RE = Regex("\\b(?:com|org|net|io|android)\\.[a-zA-Z0-9_]+(?:\\.[a-zA-Z0-9_]+)+\\b")
        private val ATTACHMENT_UID_PID_RE = Regex("(?i)\\b(?:uid|pid)\\s*=?:?\\s*\\d+\\b")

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
        private val ATTACHMENT_DANGLING_TAIL_RE = Regex("(?i)(?:\\s+(?:to|from|for|of|at|on|in|by|with))?\\s*[:;,\\-]*$")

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
            } else {
                trimmed
            }
        }

        internal fun isAudioPackFilename(filename: String?): Boolean {
            val lower = filename.orEmpty().trim().lowercase()
            return lower.endsWith(".q4aud") ||
                lower.endsWith(".q4st") ||
                lower.contains("cohere_2b") ||
                lower.contains("supertonic") ||
                lower.contains("smart_turn") ||
                lower.contains("audar_tts") ||
                lower.contains("silma_tts") ||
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
                    msg.attachmentLabels.any { OfficeFormat.fromFileName(it) != null }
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
