// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import com.harmony.qwen4.agent.CrossDeviceWorkflowEngine
import com.harmony.qwen4.agent.CrossDeviceWorkflowExecutors
import com.harmony.qwen4.agent.CrossDeviceWorkflowTemplate
import com.harmony.qwen4.agent.CuaExecutionMode
import com.harmony.qwen4.agent.TaskCapabilityEnvelope
import com.harmony.qwen4.agent.TaskRiskTier
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AgentStepStatus
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ContentSafetyFilter
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.DocumentChunk
import com.harmony.qwen4.data.DocumentChunker
import com.harmony.qwen4.data.DocumentPromptComposer
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.InMemoryDocumentChunkIndex
import com.harmony.qwen4.data.LscSourceKind
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.MemoryExtractor
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.MemoryPromptComposer
import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.Personalization
import com.harmony.qwen4.data.QuranChatGrounder
import com.harmony.qwen4.data.QuranQuoteGuard
import com.harmony.qwen4.data.RepetitionLoopBreaker
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.PrewarmedAttachmentPayload
import com.harmony.qwen4.data.SafeAndroidIntents
import com.harmony.qwen4.data.SafeIntentResult
import com.harmony.qwen4.data.SecureKeyVault
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.SpeculativeAttachmentPrewarmer
import com.harmony.qwen4.data.StreamingThinkTracker
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.ToolCallRecord
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.VoiceTurnPhase
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.ocr.WaraqaOcrService
import com.harmony.qwen4.ocr.QuranMushafPipeline
import com.harmony.qwen4.ocr.QuranTajweedEndpointClient
import com.harmony.qwen4.ocr.QuranVerifyEndpointClient
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaPageResult
import com.harmony.qwen4.ocr.WaraqaVisionGrounder
import com.harmony.qwen4.service.HarmonyNotificationCenter
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import com.harmony.qwen4.arabic.ArabicProsodyToolset
import com.harmony.qwen4.office.OfficeDocumentToolset
import com.harmony.qwen4.video.VideoZoomToolset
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
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.ENGINE_READY_FALLBACK_POLL_MS
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.FRAME_COALESCE_MS
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.MAX_SESSION_VIDEO_HANDLE_ENTRIES
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.MAX_TRACKED_STEER_SUPERSEDED_TURNS
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.SHORTCUT_NEW_CHAT
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.SHORTCUT_PHOTO_QA
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.SHORTCUT_TOGGLE_API
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.STREAM_CHECKPOINT_CHAR_DELTA
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.STREAM_CHECKPOINT_INTERVAL_MS
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.STREAM_FIRST_CHECKPOINT_MIN_CHARS
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.applySteerSupersedeToMessages
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.awaitEngineModelReady
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.collectActiveVideoHandles
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.executeCappedVideoZoomCall
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.extractBitmapToRgbaBytesStriped
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.finalizePostToolLoopContent
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.formatStreamErrorMessage
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.hasConversationOfficeContext
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.hasConversationPoetryContext
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.mergeAttachedDocumentContextIntoWireMessages
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.mergeOpenAiToolsJson
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.resolveEffectiveAgentMode
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.resolveEffectivePrompt
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.resolveFinalTurnInterruptedState
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.serializeToolCallsAsQwenXml
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.shouldClearGeneratingFlag
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.shouldExposeVideoZoomToolForTurn
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.shouldFinalizeTurnIntoCurrentChat
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.shouldRouteRegenerateToImagePipeline
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.shouldSkipWebSearchForAttachedDocuments

/**
 * Chat send/steer/queue/regenerate state machine, streaming generation loop, multi-agent dispatch, and share/shortcut controller.
 */
internal class HarmonyChatGenerationController(private val vm: HarmonyViewModel) {

    internal fun markTurnSupersededBySteer(turnId: Long) {
        with(vm) {
            if (turnId <= 0L) return
            synchronized(steerSupersededLock) {
                steerSupersededTurnIds.remove(turnId)
                steerSupersededTurnIds.add(turnId)
                while (steerSupersededTurnIds.size > MAX_TRACKED_STEER_SUPERSEDED_TURNS) {
                    val oldest = steerSupersededTurnIds.iterator().next()
                    steerSupersededTurnIds.remove(oldest)
                }
            }
        }
    }

    internal fun consumeTurnSupersededBySteer(turnId: Long): Boolean = with(vm) {
        synchronized(steerSupersededLock) { steerSupersededTurnIds.remove(turnId) }
    }

    internal fun clearSteerSupersededTurns() {
        with(vm) {
            synchronized(steerSupersededLock) { steerSupersededTurnIds.clear() }
        }
    }

    internal fun clearActiveStreamingState() {
        with(vm) {
            _activeStreamingMessage.value = ActiveStreamingMessageState()
            _activeStreamingContent.value = ""
            _activeStreamingReasoning.value = ""
            _streamingContextUsedTokens.value = null
            activeStreamingAssistantSeq.set(-1)
        }
    }

    internal fun setAgentRestartRecoveryEnabled(enabled: Boolean) {
        with(vm) {
            prefs.agentRestartRecoveryEnabled = enabled
            parallelOrchestrator.setRecoveryEnabled(enabled)
            _ui.update { it.copy(agentRestartRecoveryEnabled = enabled) }
        }
    }

    internal fun resumePausedAgents(): Int = with(vm) {
        parallelOrchestrator.resumePausedAgents()
    }

    internal fun updateComposerText(text: String) {
        with(vm) {
            if (text.isNotEmpty()) {
                memoryReflectionJob?.cancel()
            }
            _ui.update { it.withExternalComposerText(text) }
            scheduleTypingPrewarm(text)
            scheduleDraftSave(text)
        }
    }

    /**
     * Called exclusively by `UnifiedComposerBar`'s `TextFieldState` `snapshotFlow` when the user
     * types via the soft/hardware keyboard. Intentionally does NOT bump `composerExternalVersion`.
     */
    internal fun updateComposerTextFromIme(text: String) {
        with(vm) {
            if (text.isNotEmpty()) {
                memoryReflectionJob?.cancel()
            }
            _ui.update { it.withImeComposerText(text) }
            scheduleTypingPrewarm(text)
            scheduleDraftSave(text)
        }
    }

    internal fun scheduleDraftSave(text: String) {
        with(vm) {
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
    }

    internal fun setReasoningEffort(effort: String) {
        with(vm) {
            val mode = ThinkingMode.fromWire(effort)
            prefs.reasoningEffort = mode.wireEffort
            _ui.update { it.copy(reasoningEffort = mode.wireEffort, thinkingMode = mode) }
        }
    }

    internal fun setThinkingMode(mode: ThinkingMode) {
        with(vm) {
            prefs.reasoningEffort = mode.wireEffort
            _ui.update { it.copy(reasoningEffort = mode.wireEffort, thinkingMode = mode) }
        }
    }

    internal fun cycleThinkingMode() {
        with(vm) {
            setThinkingMode(_ui.value.thinkingMode.next())
        }
    }

    internal fun setVisionPreset(preset: VisionPreset) {
        with(vm) {
            prefs.visionPresetName = preset.name
            _ui.update { it.copy(visionPreset = preset) }
        }
    }

    internal fun setHybridArabicVisionGrounding(enabled: Boolean) {
        with(vm) {
            prefs.hybridArabicVisionGrounding = enabled
            _ui.update { it.copy(hybridArabicVisionGrounding = enabled) }
        }
    }

    internal fun cycleVisionPreset() {
        with(vm) {
            setVisionPreset(_ui.value.visionPreset.next())
        }
    }

    internal fun setResponseStyle(style: ResponseStyle) {
        with(vm) {
            prefs.responseStyleName = style.name
            _ui.update { it.copy(responseStyle = style) }
        }
    }

    internal fun setCustomInstructions(raw: String) {
        with(vm) {
            val clamped = HarmonyPreferences.clampCustomInstructions(raw)
            prefs.customInstructions = clamped
            _ui.update { it.copy(customInstructions = clamped) }
        }
    }

    /**
     * Launches a Harmony v3 Cross-Device Agent Workflow (`Phone <-> Paired PC/Mac/Linux`) backed
     * directly by [parallelOrchestrator] (`#1500` crash/restart & low-battery recovery + explicit
     * remote write confirmation + fail-closed `RECONCILE_REQUIRED` on interrupted desktop writes).
     */
    internal fun launchCrossDeviceWorkflow(
        template: CrossDeviceWorkflowTemplate,
        inputPayload: String = "",
        targetHandle: String = "",
        pushToRemoteDesktop: Boolean = true,
        onFeedback: (String) -> Unit = {},
    ): String {
        return with(vm) {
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
                        try {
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
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            throw IllegalStateException("On-device summarization failed: ${t.message ?: "engine error"}", t)
                        }
                        val generated = out.toString()
                            .replace(Regex("(?is)<think>.*?</think>"), "")
                            .trim()
                        if (generated.isNotBlank()) return generated
                    }
                    if (clean.isBlank()) {
                        throw IllegalStateException("Workflow input is empty and local Qwen4 engine is unavailable.")
                    }
                    return when (template) {
                        CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC ->
                            "# Scanned Document\n\n$clean"
                        CrossDeviceWorkflowTemplate.VOICE_NOTE_TO_ACTION_PLAN ->
                            "# Voice Note Transcript\n\n$clean"
                        CrossDeviceWorkflowTemplate.DEEP_LOCAL_RESEARCH_TO_DESKTOP ->
                            "# Local Research Notes\n\n$clean"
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
    }

    internal fun resolveCrossDeviceConfirmation(taskId: String, approved: Boolean) {
        with(vm) {
            crossDeviceWorkflowEngine.resolveConfirmation(taskId, approved)
        }
    }

    internal fun setAgentMode(mode: AgentMode) {
        with(vm) {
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
    }

    internal fun toggleReadLinkUrl(url: String) {
        with(vm) {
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
    }

    internal fun setCustomSearchEndpoint(url: String) {
        with(vm) {
            val clean = url.trim()
            prefs.searxngUrl = clean
            _ui.update { it.copy(customSearchEndpoint = clean, searxngUrl = clean) }
        }
    }

    internal fun setSearxngUrl(url: String) {
        with(vm) {
            val clean = url.trim()
            prefs.searxngUrl = clean
            _ui.update { it.copy(searxngUrl = clean, customSearchEndpoint = clean) }
        }
    }

    internal fun setJsMarkdownReaderEnabled(enabled: Boolean) {
        with(vm) {
            prefs.jsMarkdownReaderEnabled = enabled
            _ui.update { it.copy(jsMarkdownReaderEnabled = enabled) }
        }
    }

    internal fun setWebResearchEnabled(enabled: Boolean) {
        with(vm) {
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
    }

    internal fun setWebSearchProvider(provider: WebSearchProvider) {
        with(vm) {
            prefs.webSearchProvider = provider
            _ui.update { it.copy(webSearchProvider = provider) }
        }
    }

    internal fun setTavilySearchDepth(depth: String) {
        with(vm) {
            val clamped = HarmonyPreferences.clampTavilySearchDepth(depth)
            prefs.tavilySearchDepth = clamped
            _ui.update { it.copy(tavilySearchDepth = clamped) }
        }
    }

    internal fun setSerialTeamWebEnabled(enabled: Boolean) {
        with(vm) {
            prefs.serialTeamWebEnabled = enabled
            _ui.update { it.copy(serialTeamWebEnabled = enabled) }
        }
    }

    internal fun saveTavilyApiKey(rawKey: String, onDone: (Boolean) -> Unit = {}) {
        with(vm) {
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
    }

    internal fun clearTavilyApiKey() {
        with(vm) {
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
    }

    internal fun handleIncomingShareText(text: String) {
        with(vm) {
            if (text.isBlank()) return
            _ui.update { cur ->
                val merged = if (cur.composerText.isBlank()) text else "${cur.composerText}\n$text"
                cur.withExternalComposerText(merged)
            }
            autoStartColdEngineIfReady()
        }
    }

    internal fun handleIncomingProcessText(text: String) {
        with(vm) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            _ui.update { cur ->
                cur.withExternalComposerText("Explain or answer concisely:\n\n$clean")
            }
            autoStartColdEngineIfReady()
        }
    }

    internal fun handleShortcutAction(action: String, requireExplicitConfirmation: Boolean = false) {
        with(vm) {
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
    }

    internal fun consumePendingPhotoQaShortcut() {
        with(vm) {
            _ui.update { it.copy(pendingPhotoQaShortcut = false) }
        }
    }

    /**
     * Play-safe `ROLE_ASSISTANT` (`ACTION_ASSIST`) launch handler (`AND-05`, 0 extra permissions).
     */
    internal fun handleAssistLaunch(
        queryText: String = "",
        assistPackage: String = "",
        launchVoice: Boolean = false,
    ) {
        with(vm) {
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
    }

    internal fun askQwenToFixArtifact(artifact: WebArtifact, errorMsg: String) {
        with(vm) {
            val fixPrompt = buildString {
                append("The live preview of \"${artifact.title}\" threw this JavaScript error:\n")
                append("`$errorMsg`\n\n")
                append("Please fix the issue and return the corrected complete HTML/CSS/JS code.")
            }
            sendMessageWithPrompt(fixPrompt)
        }
    }

    internal fun setQuotedReply(message: ChatMessage) {
        with(vm) {
            val draft = QuoteComposerFormatter.buildQuoteDraft(
                messageId = message.id,
                authorRole = message.role,
                rawContent = message.content,
            ) ?: return
            _ui.update { it.copy(pendingQuotedReply = draft) }
        }
    }

    internal fun clearQuotedReply() {
        with(vm) {
            _ui.update { it.copy(pendingQuotedReply = null) }
        }
    }

    internal fun queueFollowUpPrompt(rawPrompt: String = vm._ui.value.composerText) {
        with(vm) {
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
    }

    internal fun abortGenerationForSteer() {
        with(vm) {
            val supersededTurnId = activeTurnId.get()
            val liveMsgId = _activeStreamingMessage.value.messageId
            val fallbackAssistantId = _ui.value.messages.lastOrNull { it.role == "assistant" }?.id.orEmpty()
            val targetMsgId = liveMsgId.ifBlank { fallbackAssistantId }
            if (supersededTurnId > 0L) {
                markTurnSupersededBySteer(supersededTurnId)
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
    }

    internal fun cancelPendingSendPrepForSteer() {
        with(vm) {
            pendingSendPrepJob?.cancel()
            pendingSendPrepJob = null
            preparingSendTurn.set(false)
        }
    }

    internal fun steerWithPrompt(rawPrompt: String = vm._ui.value.composerText) {
        with(vm) {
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
    }

    internal fun steerQueuedPrompt(itemId: String) {
        with(vm) {
            val state = _ui.value
            val item = state.queuedPrompts.firstOrNull { it.id == itemId } ?: return
            cancelPendingSendPrepForSteer()
            _ui.update { it.copy(queuedPrompts = PromptQueueReducer.remove(it.queuedPrompts, itemId)) }
            if (state.isGenerating || state.generatingConversationId != null) {
                abortGenerationForSteer()
            }
            sendMessageInternal(rawPrompt = item.text, clearComposer = false)
        }
    }

    internal fun editQueuedPrompt(itemId: String) {
        with(vm) {
            val state = _ui.value
            val item = state.queuedPrompts.firstOrNull { it.id == itemId } ?: return
            _ui.update {
                it.withExternalComposerText(item.text).copy(
                    queuedPrompts = PromptQueueReducer.remove(it.queuedPrompts, itemId),
                )
            }
        }
    }

    internal fun removeQueuedPrompt(itemId: String) {
        with(vm) {
            _ui.update { it.copy(queuedPrompts = PromptQueueReducer.remove(it.queuedPrompts, itemId)) }
        }
    }

    internal fun sendMessage() {
        with(vm) {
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
    }

    internal fun sendMessageWithPrompt(prompt: String) {
        with(vm) {
            sendMessageInternal(
                rawPrompt = prompt,
                clearComposer = true,
            )
        }
    }

    internal fun sendMessageInternal(
        rawPrompt: String,
        clearComposer: Boolean,
        voiceMode: Boolean = false,
        explicitAttachments: List<MediaAttachment>? = null,
    ) {
        with(vm) {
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
    }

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
    ) {
        with(vm) {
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
    }

    internal fun regenerateFrom(assistantMessageId: String) {
        with(vm) {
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
    }

    /**
     * 1-tap recovery for interrupted mid-stream replies (`[P1-2]` / `[P1-3]`):
     * - If the interrupted message is empty, regenerates the turn cleanly via [regenerateFrom].
     * - If partial text was preserved, clears its interrupted flag and seamlessly continues right
     *   after the partial output without repeating or losing earlier tokens.
     */
    internal fun continueInterruptedMessage(assistantMessageId: String) {
        with(vm) {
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
    }

    internal fun editAndResend(userMessageId: String, newText: String) {
        with(vm) {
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
    }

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
    ) {
        with(vm) {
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
                            // Harmony v5.0 3-Stage Quran Mushaf Photo Pipeline (Pure-C11 Waraqa Turath -> HQUR Verifier -> Tajweed)
                            var mushafTriggered = false
                            val turathOcrModelFile = runCatching { WaraqaOcrService.findInstalledTurathModel(appContext) }.getOrNull()
                            val userPromptForMushaf = lastUserMsg?.content.orEmpty()
                            if (turathOcrModelFile != null && WaraqaNativeBridge.isNativeAvailable) {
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
                                                val state = _ui.value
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
                                                    ocrModelPath = turathOcrModelFile.absolutePath,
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
                                    val parsedMushafPassage = com.harmony.qwen4.quran.QuranWordSpanMapper
                                        .parseHifzPassageArg(mushafRes.verifiedVerseRef)
                                    val targetUserId = lastUserMsg?.id
                                    if (targetUserId != null) {
                                        val msgPassageRef = parsedMushafPassage?.displayRef.orEmpty()
                                        _ui.update { cur ->
                                            cur.copy(
                                                lastMushafPassage = parsedMushafPassage ?: cur.lastMushafPassage,
                                                messages = cur.messages.map { m ->
                                                    if (m.id == targetUserId) {
                                                        m.copy(
                                                            visionGroundingBadge = badge,
                                                            mushafPassageRef = msgPassageRef,
                                                        )
                                                    } else {
                                                        m
                                                    }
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
                    val modelId = _ui.value.telemetry.modelProfile.ifBlank {
                        state.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" }
                    }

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

                    // B12a: Deterministic `hqur_v1` chat grounding for explicit Surah/Ayah prompts
                    // (O(1) zero-overhead skip on non-Quran turns; preserves `.q4pc` prefix cache!)
                    if (
                        endpoint.mode == EndpointMode.LOCAL_NPU &&
                        _ui.value.telemetry.running &&
                        QuranChatGrounder.extractRequestedPassages(latestUserPrompt).isNotEmpty()
                    ) {
                        val curQState = _ui.value
                        val quranGrounding = QuranChatGrounder.buildDeterministicGroundingBlock(
                            userPrompt = latestUserPrompt,
                            client = quranVerifyClient,
                            port = curQState.port,
                            apiKey = effectiveLocalServiceApiKey(curQState),
                        )
                        if (quranGrounding.isNotBlank()) {
                            finalWireMsgs = appendTailNoteToLastUserWireMessage(finalWireMsgs, quranGrounding)
                        }
                    }

                    // B25: Multi-turn script-switch language guard (0 tokens & 0 `.q4pc` cache impact
                    // on same-language turns; triggers strictly when user switches AR <-> EN cleanly!)
                    val langSwitchNote = buildLanguageSwitchDirectiveIfNeeded(
                        promptHistory = promptHistory,
                        latestUserPrompt = latestUserPrompt,
                    )
                    if (!langSwitchNote.isNullOrBlank()) {
                        finalWireMsgs = appendTailNoteToLastUserWireMessage(
                            finalWireMsgs,
                            "[Language instruction: $langSwitchNote]",
                        )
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
                        v8AutoEffort = if (endpoint.mode == EndpointMode.LOCAL_NPU) {
                            HarmonyPreferences.resolveEffectiveV8AutoEffort(
                                reasoningEffort = if (voiceMode) ThinkingMode.FAST.wireEffort else state.thinkingMode.wireEffort,
                                prefAutoEffortEnabled = state.v8AutoEffortEnabled,
                            )
                        } else {
                            null
                        },
                    ).collect { ev ->
                        val now = SystemClock.elapsedRealtime()
                        when (ev) {
                            is ChatStreamEvent.ReasoningDelta -> {
                                com.harmony.qwen4.service.HarmonyStreamKeepAliveService.recordStreamPiece()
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
                                com.harmony.qwen4.service.HarmonyStreamKeepAliveService.recordStreamPiece()
                                if (firstTokMs == null) firstTokMs = now - startedMs
                                val wasAnsStarted = thinkTracker.hasFirstAnswerToken
                                val split = thinkTracker.onContentDelta(ev.text, now)
                                if (split.contentDelta.isNotEmpty() && _ui.value.isLiveVoiceActive) {
                                    if (_ui.value.fullDuplexSnapshot.usingFullDuplex) {
                                        val curVoiceUi = _ui.value
                                        val hasNativeNeuralTts = curVoiceUi.neuralVoiceTtsEnabled &&
                                            curVoiceUi.audioTtsPackInstalled &&
                                            curVoiceUi.audioNativeEngineLoaded
                                        if (!voiceTtsTurnLeasePrepared &&
                                            hasNativeNeuralTts &&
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
                                // Consume X-Harmony-Engine-Epoch on failed responses to detect local :engine restarts (#314).
                                if (endpoint.mode == EndpointMode.LOCAL_NPU && ev.engineEpoch > 0L) {
                                    val prevEpoch = _ui.value.telemetry.ownerEpoch
                                    if (prevEpoch > 0L && ev.engineEpoch != prevEpoch) {
                                        _ui.update { cur ->
                                            cur.copy(telemetry = cur.telemetry.copy(ownerEpoch = ev.engineEpoch))
                                        }
                                    }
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
                            val isProsodyCheckRound = exposeProsodyTool &&
                                cappedCalls.isNotEmpty() &&
                                cappedCalls.all { ArabicProsodyToolset.isProsodyTool(it.rawName) }

                            val responseBlocks = mutableListOf<String>()
                            val prosodyOutcomes = mutableListOf<com.harmony.qwen4.mcp.McpToolExecutionOutcome>()
                            val toolAttachments = mutableListOf<MediaAttachment>()
                            val ocrCandidateAttachments = mutableListOf<MediaAttachment>()
                            for (call in cappedCalls) {
                                if (activeTurnId.get() != turnId) break
                                val outcome = if (exposeOfficeTools && OfficeDocumentToolset.isOfficeTool(call.rawName)) {
                                    withContext(Dispatchers.IO) { turnOfficeToolset.execute(call) }
                                } else if (exposeProsodyTool && ArabicProsodyToolset.isProsodyTool(call.rawName)) {
                                    withContext(Dispatchers.Default) { ArabicProsodyToolset.execute(call) }.also {
                                        prosodyOutcomes += it
                                    }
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

                            val prosodyDirective = if (isProsodyCheckRound) {
                                val isArUi = resolveIsArabic(state.appLanguage)
                                val reasoningEntry = formatProsodyCheckReasoningEntry(
                                    round = round,
                                    rawDraftContent = roundContent,
                                    outcomes = prosodyOutcomes,
                                    isArabic = isArUi,
                                )
                                if (reasoningEntry.isNotBlank()) {
                                    val existingR = coalescer.currentReasoningString()
                                    val prefix = if (existingR.isNotBlank() && !existingR.endsWith("\n\n")) "\n\n" else ""
                                    coalescer.append(
                                        reasoningDelta = "$prefix$reasoningEntry",
                                        forceImmediate = true,
                                    )
                                }
                                "\n\n[Prosody check recorded in collapsible reasoning. When ready, present ONLY the final verified Arabic poem inside a ```poetry block (`صدر   عجز` per line) in 100% pure Arabic — NEVER apologize for or mention earlier draft attempts or tool rounds.]"
                            } else {
                                ""
                            }

                            val assistantToolWireContent = roundContent.ifBlank {
                                serializeToolCallsAsQwenXml(cappedCalls)
                            }
                            roundWire += WireChatMessage(role = "assistant", content = assistantToolWireContent)
                            roundWire += WireChatMessage(
                                role = "user",
                                content = responseBlocks.joinToString("\n") + ocrNote + fanoutNote + zoomCapDirective + prosodyDirective + finalRoundDirective,
                                attachments = toolAttachments,
                            )
                            val boundedRoundWire = ConversationCompactor.enforcePromptWindowOnWireMessages(
                                wireMessages = roundWire,
                                maxContextTokens = state.contextMaxTokens,
                            ).messages
                            roundWire = boundedRoundWire.toMutableList()

                            coalescer.clearContent(forceFlush = isProsodyCheckRound)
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
                                            com.harmony.qwen4.service.HarmonyStreamKeepAliveService.recordStreamPiece()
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
                                            com.harmony.qwen4.service.HarmonyStreamKeepAliveService.recordStreamPiece()
                                            val split = thinkTracker.onContentDelta(ev.text, now2)
                                            if (split.contentDelta.isNotEmpty() && _ui.value.isLiveVoiceActive) {
                                                if (_ui.value.fullDuplexSnapshot.usingFullDuplex) {
                                                    val curVoiceUi2 = _ui.value
                                                    val hasNativeNeuralTts2 = curVoiceUi2.neuralVoiceTtsEnabled &&
                                                        curVoiceUi2.audioTtsPackInstalled &&
                                                        curVoiceUi2.audioNativeEngineLoaded
                                                    if (!voiceTtsTurnLeasePrepared &&
                                                        hasNativeNeuralTts2 &&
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
                                            if (endpoint.mode == EndpointMode.LOCAL_NPU && ev.engineEpoch > 0L) {
                                                val prevEpoch = _ui.value.telemetry.ownerEpoch
                                                if (prevEpoch > 0L && ev.engineEpoch != prevEpoch) {
                                                    _ui.update { cur ->
                                                        cur.copy(telemetry = cur.telemetry.copy(ownerEpoch = ev.engineEpoch))
                                                    }
                                                }
                                            }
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
                    // assistant output contains ornate `﴿...﴾` Quran quotes OR bare hollow `۝` circles;
                    // verifies/repairs against local loopback `/v1/harmony/quran/verify` strictly with
                    // `effectiveLocalServiceApiKey`.
                    val preGuardContent = coalescer.currentContentString()
                    if (
                        activeTurnId.get() == turnId &&
                        !loopTriggered &&
                        !streamEncounteredError &&
                        QuranQuoteGuard.needsGuard(preGuardContent)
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
                                val curVoiceUiTail = _ui.value
                                val hasNativeNeuralTtsTail = curVoiceUiTail.neuralVoiceTtsEnabled &&
                                    curVoiceUiTail.audioTtsPackInstalled &&
                                    curVoiceUiTail.audioNativeEngineLoaded
                                if (isActive &&
                                    !voiceTtsTurnLeasePrepared &&
                                    hasNativeNeuralTtsTail &&
                                    endpoint.mode == EndpointMode.LOCAL_NPU &&
                                    activeFullDuplexTurnEpoch == fullDuplexSession.currentEpoch
                                ) {
                                    voiceTtsTurnLeasePrepared = true
                                    try {
                                        val ttsLease = leaseScheduler.prepareForVoicePhase(
                                            phase = VoiceTurnPhase.TTS_SPEAKING,
                                            threads = offlineAudioOrchestrator.configuredThreads,
                                        )
                                        activeFullDuplexTtsLease.set(activeFullDuplexTurnEpoch to ttsLease)
                                    } catch (ce: CancellationException) {
                                        throw ce
                                    } catch (_: Throwable) {
                                        // Best-effort lease prep on tail flush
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
                    val wasSupersededBySteer = consumeTurnSupersededBySteer(turnId)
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
    }

    internal fun postBackgroundReplyReadyNotification(convId: String, title: String, replyBody: String) {
        with(vm) {
            HarmonyNotificationCenter.postBackgroundReplyReady(
                context = appContext,
                convId = convId,
                convTitle = title,
                replyBody = replyBody,
                isArabic = resolveIsArabic(_ui.value.appLanguage),
            )
        }
    }

    internal fun abortGeneration() {
        with(vm) {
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
    }

    internal fun updateAssistantMessage(id: String, transform: (ChatMessage) -> ChatMessage) {
        with(vm) {
            _ui.update { cur ->
                cur.copy(
                    messages = cur.messages.map { if (it.id == id) transform(it) else it },
                )
            }
        }
    }

    internal fun dispatchSafeAndroidIntent(toolName: String, argsJson: String): SafeIntentResult = with(vm) {
        SafeAndroidIntents.dispatchOnAndroid(appContext, toolName, argsJson)
    }

    internal fun cancelAgentTask(taskId: String) {
        with(vm) {
            parallelOrchestrator.cancelTask(taskId)
        }
    }

    internal fun cancelAllBackgroundAgents() {
        with(vm) {
            parallelOrchestrator.cancelAllBackground()
        }
    }

    internal fun resolvePendingWebApproval(approved: Boolean) {
        with(vm) {
            parallelOrchestrator.resolvePendingWebApproval(approved)
        }
    }

    internal fun setCuaExecutionMode(mode: CuaExecutionMode) {
        with(vm) {
            parallelOrchestrator.setCuaExecutionMode(mode)
        }
    }

    internal fun dismissTeachGuideStep() {
        with(vm) {
            parallelOrchestrator.dismissTeachGuideStep()
        }
    }

    internal fun resolveUncertainAgentTask(taskId: String, confirmedExecuted: Boolean) {
        with(vm) {
            parallelOrchestrator.resolveUncertainTask(taskId, confirmedExecuted)
        }
    }

    internal fun launchParallelWebCua(
        title: String,
        url: String,
        userPrompt: String,
        maxRiskTier: TaskRiskTier = TaskRiskTier.READ_ONLY,
        executionMode: CuaExecutionMode = vm.parallelOrchestrator.cuaExecutionMode,
    ): String {
        return with(vm) {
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
    }

    internal fun launchParallelRemoteMcp(
        title: String,
        serverHandle: String,
        toolName: String,
        arguments: JSONObject,
        userPrompt: String,
        sideEffecting: Boolean = false,
        maxRiskTier: TaskRiskTier = TaskRiskTier.READ_ONLY,
    ): String {
        return with(vm) {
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
    }

    /**
     * Runs a single bounded JSON planning step for the Visible In-App Browser CUA (`LiveBrowserCuaDialog`)
     * directly on Harmony's real local `Qwen4-35B` engine (or configured custom OpenAI endpoint).
     * Never produces fake/stubbed responses: fails cleanly with an actionable message if no LLM is ready.
     */
    internal suspend fun runLiveBrowserCuaCompletion(messages: List<WireChatMessage>): String {
        return with(vm) {
            awaitDeferredStartupHydration()
            val cur = _ui.value
            val isAr = resolveIsArabic(cur.appLanguage)
            if (cur.isIncognito) {
                throw IllegalStateException(
                    if (isAr) {
                        "وكيل المتصفح المباشر معطّل في المحادثة المؤقتة."
                    } else {
                        "Live Web Agent is disabled in Temporary Chat."
                    },
                )
            }
            if (cur.endpointMode == EndpointMode.DEMO_REPLAY) {
                throw IllegalStateException(
                    if (isAr) {
                        "شغّل محرك Qwen4 المحلي أو اختر نقطة اتصال مخصصة لاستخدام وكيل المتصفح المباشر."
                    } else {
                        "Switch from Demo Replay to Local Qwen4 or a custom endpoint to run Live Web Agent."
                    },
                )
            }
            val endpoint = EndpointConfig(
                mode = cur.endpointMode,
                localPort = cur.port,
                customBaseUrl = cur.customEndpointUrl,
                apiKey = if (cur.endpointMode == EndpointMode.CUSTOM_URL) {
                    cur.customEndpointApiKey
                } else {
                    effectiveLocalServiceApiKey(cur)
                },
            )
            if (endpoint.mode == EndpointMode.LOCAL_NPU && !(_ui.value.telemetry.running && _ui.value.telemetry.modelLoaded)) {
                val hasActiveCustom = cur.activeCustomProfileId.isNotBlank() &&
                    cur.customProfiles.any { it.id == cur.activeCustomProfileId && it.isTrunkAvailable(cur.persistedSafReadUris) }
                val hasTrunk = hasActiveCustom || cur.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
                if (!hasTrunk) {
                    throw IllegalStateException(
                        if (isAr) {
                            "حمّل حزمة نواة هارموني أولاً لتشغيل وكيل المتصفح المباشر."
                        } else {
                            "Download Harmony V8 Core first to drive Live Web Agent locally."
                        },
                    )
                }
                if (!_ui.value.telemetry.running && !engineStartOrRunning.get()) {
                    startEngine()
                }
                val ready = awaitEngineModelReady(
                    telemetryFlow = _ui.map { it.telemetry },
                    timeoutMs = 30_000L,
                    fallbackPollMs = ENGINE_READY_FALLBACK_POLL_MS,
                    shouldAbort = {
                        userRequestedEngineStop.get() ||
                            (!engineStartOrRunning.get() && !_ui.value.telemetry.running)
                    },
                    probeHealth = { api.fetchHealth(cur.port, endpoint.apiKey) },
                )
                if (!ready) {
                    throw IllegalStateException(
                        if (isAr) {
                            "المحرك المحلي Qwen4 غير جاهز حالياً — حاول مرة أخرى بعد بدء التشغيل."
                        } else {
                            "Local Qwen4 engine is not ready yet — retry once the engine finishes loading."
                        },
                    )
                }
            }

            val contentSb = StringBuilder()
            val reasoningSb = StringBuilder()
            var streamError: ChatStreamEvent.Error? = null
            api.streamChatCompletion(
                endpoint = endpoint,
                model = _ui.value.telemetry.modelProfile.ifBlank { "qwen4-35b-a3b" },
                messages = messages,
                reasoningEffort = ThinkingMode.FAST.wireEffort,
                maxTokens = 512,
                temperature = 0.1,
                thinkingBudget = 0,
            ).collect { ev ->
                when (ev) {
                    is ChatStreamEvent.ContentDelta -> if (ev.text.isNotEmpty()) contentSb.append(ev.text)
                    is ChatStreamEvent.ReasoningDelta -> if (ev.text.isNotEmpty()) reasoningSb.append(ev.text)
                    is ChatStreamEvent.Error -> streamError = ev
                    else -> Unit
                }
            }
            val err = streamError
            if (err != null) {
                throw IllegalStateException(err.message.ifBlank { "LLM stream error (HTTP ${err.httpCode})" })
            }
            val finalContent = contentSb.toString().trim()
            if (finalContent.isNotEmpty()) finalContent else reasoningSb.toString().trim()
        }
    }

    /**
     * Appends the grounded Visible Browser CUA session result and visited HTTPS sources directly
     * into the active conversation thread and persists it incrementally (unless Incognito).
     */
    internal fun postLiveBrowserCuaResultToChat(
        goal: String,
        answer: String,
        visitedUrls: List<String>,
    ) {
        with(vm) {
            val cleanGoal = goal.trim()
            val cleanAnswer = answer.trim()
            if (cleanGoal.isEmpty() || cleanAnswer.isEmpty()) return

            val cur = _ui.value
            val isAr = resolveIsArabic(cur.appLanguage)
            val convId = cur.activeConversationId.ifBlank { UUID.randomUUID().toString() }
            val nextSeqBase = (cur.messages.maxOfOrNull { it.seq } ?: 0) + 1
            val sources = visitedUrls
                .filter { WebResearchEngine.isSafePublicHttpsUrl(it) }
                .distinct()
                .mapIndexed { idx, url ->
                    val domain = WebResearchEngine.domainFromUrl(url)
                    WebSource(
                        index = idx + 1,
                        title = domain.ifBlank { url },
                        url = url,
                        domain = domain,
                        snippet = "",
                        provider = "Live Web Agent",
                    )
                }

            val userMsg = ChatMessage(
                id = UUID.randomUUID().toString(),
                seq = nextSeqBase,
                role = "user",
                content = cleanGoal,
            )
            val assistantMsg = ChatMessage(
                id = UUID.randomUUID().toString(),
                seq = nextSeqBase + 1,
                role = "assistant",
                content = cleanAnswer,
                hasAnswerStarted = true,
                sources = sources,
                agentSummaryLabel = if (isAr) "وكيل المتصفح المباشر" else "Live Web Agent",
            )
            val updatedMessages = cur.messages + userMsg + assistantMsg
            val convTitle = cur.activeConversationTitle
                .takeIf { it.isNotBlank() && it != "New Chat" && it != "محادثة جديدة" }
                ?: cleanGoal.take(48)

            _ui.update {
                it.copy(
                    activeConversationId = convId,
                    activeConversationTitle = convTitle,
                    messages = updatedMessages,
                )
            }
            persistIncrementalTurn(
                convId = convId,
                title = convTitle,
                touchedMessages = listOf(userMsg, assistantMsg),
                allLoadedMessages = updatedMessages,
                isIncognitoOverride = cur.isIncognito,
            )
        }
    }
}

private val EXPLICIT_CROSS_LANG_CUE_RE = Regex(
    """(?i)(?:\b(?:translate|translation|in\s+arabic|to\s+arabic|into\s+arabic|in\s+english|to\s+english|into\s+english|reply\s+in\s+arabic|answer\s+in\s+arabic)\b|ترجم|ترجمة|بالعربي(?:ة|ه)?|بالإنجليزي(?:ة|ه)?|بالانجليزي(?:ة|ه)?)""",
)

private val TOOL_CALL_XML_BLOCK_RE = Regex("""(?is)<tool_call>.*?</tool_call>""")

/**
 * Appends an ephemeral wire-only tail note to the final `user` message without modifying UI
 * bubbles, SQLite history, or earlier prefix-cached system/conversation turns.
 */
internal fun appendTailNoteToLastUserWireMessage(
    wireMessages: List<WireChatMessage>,
    note: String,
): List<WireChatMessage> {
    if (note.isBlank() || wireMessages.isEmpty()) return wireMessages
    val lastUserIdx = wireMessages.indexOfLast { it.role == "user" }
    if (lastUserIdx < 0) return wireMessages
    val mutable = wireMessages.toMutableList()
    val orig = mutable[lastUserIdx]
    mutable[lastUserIdx] = orig.copy(content = "${orig.content.trimEnd()}\n\n$note")
    return mutable
}

/**
 * Detects clean multi-turn script switches (AR -> EN or EN -> AR) so Qwen4 matches the user's
 * latest message language instead of bleeding the previous turn's language (`B25`), with 0 extra
 * tokens on same-language conversations or explicit translation requests.
 */
internal fun buildLanguageSwitchDirectiveIfNeeded(
    promptHistory: List<ChatMessage>,
    latestUserPrompt: String,
): String? {
    val cleanLatest = latestUserPrompt.trim()
    if (cleanLatest.isEmpty() || EXPLICIT_CROSS_LANG_CUE_RE.containsMatchIn(cleanLatest)) return null

    // Find the most recent substantive prior turn (excluding the latest user turn at the tail)
    val latestIdx = promptHistory.indexOfLast { it.role == "user" }
    if (latestIdx <= 0) return null
    val priorMsg = promptHistory.subList(0, latestIdx)
        .lastOrNull { it.content.isNotBlank() && !it.redacted }
        ?: return null

    fun countScripts(s: String): Pair<Int, Int> {
        var ar = 0
        var lat = 0
        var i = 0
        while (i < s.length) {
            val cp = Character.codePointAt(s, i)
            if (Character.getDirectionality(cp) == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC &&
                Character.isLetter(cp)
            ) {
                ar++
            } else if (cp in 'A'.code..'Z'.code || cp in 'a'.code..'z'.code) {
                lat++
            }
            i += Character.charCount(cp)
        }
        return ar to lat
    }

    val (curAr, curLat) = countScripts(cleanLatest)
    val (prevAr, prevLat) = countScripts(priorMsg.content)

    return when {
        // Prior turn predominantly Arabic -> latest user prompt strictly English/Latin
        curAr == 0 && curLat >= 4 && prevAr >= 4 && prevAr > prevLat ->
            "Reply strictly in English to match the user's latest message."
        // Prior turn strictly English/Latin -> latest user prompt predominantly Arabic
        curAr >= 3 && curAr > curLat * 2 && prevAr == 0 && prevLat >= 4 ->
            "أجب باللغة العربية فقط لتتطابق مع رسالة المستخدم الأخيرة."
        else -> null
    }
}

/**
 * Formats an intermediate `verify_arabic_meter` prosody check round cleanly for the collapsible
 * `reasoning` dropdown (`B18`) so intermediate drafts & tool checks stay hidden by default while
 * remaining inspectable if the user expands the dropdown.
 */
internal fun formatProsodyCheckReasoningEntry(
    round: Int,
    rawDraftContent: String,
    outcomes: List<com.harmony.qwen4.mcp.McpToolExecutionOutcome>,
    isArabic: Boolean,
): String {
    val header = if (isArabic) {
        "التحقق من الوزن والعروض (جولة $round):"
    } else {
        "Checking Arabic meter (Round $round):"
    }
    val cleanedDraft = TOOL_CALL_XML_BLOCK_RE.replace(rawDraftContent, "").trim()
    val summaries = outcomes.mapNotNull { out ->
        val parsed = runCatching { org.json.JSONObject(out.textSummary) }.getOrNull()
        if (parsed != null) {
            val guidance = parsed.optString("guidance", "").trim()
            val error = parsed.optString("error", "").trim()
            guidance.ifBlank { error }.ifBlank { null }
        } else {
            out.textSummary.take(160).trim().ifBlank { null }
        }
    }
    return buildString {
        appendLine(header)
        if (cleanedDraft.isNotBlank()) {
            appendLine(cleanedDraft.take(400))
        }
        for (s in summaries) {
            appendLine("• $s")
        }
    }.trim()
}
