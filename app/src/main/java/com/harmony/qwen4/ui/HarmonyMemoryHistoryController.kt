// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.lifecycle.viewModelScope
import com.harmony.qwen4.agent.AgentRecoverySettings
import com.harmony.qwen4.agent.WebViewCuaSecurity
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.ConversationMarkdownExport
import com.harmony.qwen4.data.ConversationMarkdownExporter
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.ExportableChatTurn
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.LscSearchHit
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryExtractor
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.MemoryPromptComposer
import com.harmony.qwen4.data.MemoryRepository
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.KvAeadShredTelemetry
import com.harmony.qwen4.models.Q4pcCacheManager
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.clearStudioExportCache
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.formatHistoryLoadErrorBanner
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.remapCompactedUpToSeqForFork
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.sanitizeLoadedMessages
import com.harmony.qwen4.ui.HarmonyViewModel.Companion.stripThinkTagsForSummary

/**
 * SQLite FTS5 MemoryRepository, conversation CRUD/pagination/compaction/fork, privacy wipe, and GenAI report controller.
 */
internal class HarmonyMemoryHistoryController(private val vm: HarmonyViewModel) {

    internal fun exportCurrentConversationMarkdown(): ConversationMarkdownExport {
        return with(vm) {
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
    }

    internal fun searchLocalLsc(query: String, limit: Int = 8): List<LscSearchHit> = with(vm) {
        localLscSearch.search(query = query, limit = limit)
    }

    /**
     * Single centralized Incognito session artifact wipe (`#200`, `#206`, `#208`):
     * cancels in-flight image leases & voice playback, clears in-memory Incognito indexes/handles/refs,
     * wipes `incognito_gen/`, `shared_media/`, `av_tmp/`, `doc_tmp/`, `offline_audio/`, `camera_captures/`,
     * `image_staging/`, `ar_clean_*`, `exports/incognito_office/`, and RAM thumbnails WITHOUT deleting
     * normal saved chats' `exports/office/` artifacts (unless [clearFullExports] is true for Clear All Data).
     */
    internal fun clearAllLocalChatsAndMedia() {
        with(vm) {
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
                clearSteerSupersededTurns()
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
                        activeVoiceNoteTranscript = null,
                        voiceNoteSearchQuery = "",
                        waraqaOcrPreview = null,
                        lastMushafPassage = null,
                        hifzInitialPassage = null,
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
    }

    internal fun setMemoryEnabled(enabled: Boolean) {
        with(vm) {
            prefs.memoryEnabled = enabled
            if (!enabled) memoryReflectionJob?.cancel()
            _ui.update { it.copy(memoryEnabled = enabled) }
        }
    }

    internal fun setMemoryAutoLearn(enabled: Boolean) {
        with(vm) {
            prefs.memoryAutoLearn = enabled
            if (!enabled) memoryReflectionJob?.cancel()
            _ui.update { it.copy(memoryAutoLearn = enabled) }
        }
    }

    internal fun toggleIncognitoChat() {
        with(vm) {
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
                    lastMushafPassage = null,
                    hifzInitialPassage = null,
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
    }

    internal fun cleanupIncognitoSessionArtifacts(clearFullExports: Boolean = false) {
        with(vm) {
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
    }

    internal fun addManualMemory(category: MemoryCategory, content: String, pinned: Boolean = false) {
        with(vm) {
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
    }

    internal fun editManualMemory(id: String, category: MemoryCategory, content: String, pinned: Boolean) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { memoryRepo.editMemory(id, content, category, pinned) }
                val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
                _ui.update { it.copy(memories = refreshed) }
            }
        }
    }

    internal fun toggleMemoryPinned(id: String) {
        with(vm) {
            val current = _ui.value.memories.firstOrNull { it.id == id } ?: return
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { memoryRepo.setPinned(id, !current.pinned) }
                val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
                _ui.update { it.copy(memories = refreshed) }
            }
        }
    }

    internal fun deleteManualMemory(id: String) {
        with(vm) {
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
    }

    internal fun undoLastMemoryMutation() {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                val undone = runCatching { memoryRepo.undoLastMemoryMutation() }.getOrDefault(false)
                if (undone) {
                    val refreshed = runCatching { memoryRepo.listActive() }.getOrDefault(_ui.value.memories)
                    _ui.update { it.copy(memories = refreshed, memoryFeedback = null) }
                }
            }
        }
    }

    internal fun dismissMemoryFeedback() {
        with(vm) {
            _ui.update { it.copy(memoryFeedback = null) }
        }
    }

    internal fun exportMemoriesJson(): String = with(vm) {
        runCatching {
        memoryRepo.exportActiveMemoriesJson()
        }.getOrDefault("{\"schema_version\":1,\"count\":0,\"memories\":[]}")
    }

    internal fun clearAllMemoriesOnly() {
        with(vm) {
            memoryReflectionJob?.cancel()
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { memoryRepo.clearAll() }
                _ui.update { it.copy(memories = emptyList(), memoryFeedback = null) }
            }
        }
    }

    /**
     * Forks the active conversation cleanly up to `messageId` into a brand-new branched thread
     * (`"Branch: ..."`), preserving the original conversation untouched.
     */
    internal fun forkConversationFrom(messageId: String) {
        with(vm) {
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
    }

    internal fun cancelLoadEarlierMessages() {
        with(vm) {
            loadEarlierMessagesToken.incrementAndGet()
            loadEarlierMessagesJob?.cancel()
            loadEarlierMessagesJob = null
            isLoadingEarlierMessages.set(false)
        }
    }

    internal fun newChat() {
        with(vm) {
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
    }

    internal fun clearChat() = with(vm) {
        newChat()
    }

    internal fun selectConversation(convId: String) {
        with(vm) {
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
    }

    internal fun loadEarlierMessages() {
        with(vm) {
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
    }

    internal fun togglePinConversation(convId: String) {
        with(vm) {
            val currentPinned = _ui.value.conversations.firstOrNull { it.id == convId }?.pinned ?: false
            val nextPinned = !currentPinned
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { historyStore.setConversationPinned(convId, nextPinned) }
                val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(emptyList())
                _ui.update { it.copy(conversations = list) }
            }
        }
    }

    internal fun renameConversation(convId: String, newTitle: String) {
        with(vm) {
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
    }

    internal fun deleteConversation(convId: String) {
        with(vm) {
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
                    if (prefs.activeConversationId == convId) {
                        prefs.activeConversationId = ""
                    }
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
                    val clearActive = cur.activeConversationId == convId
                    cur.copy(
                        kvAeadTelemetry = if (clearActive) (activeDeleteShredSnap ?: cur.kvAeadTelemetry) else cur.kvAeadTelemetry,
                        conversations = list,
                        pendingUndoDeleteTitle = existingConv?.title ?: "Chat",
                        activeConversationId = if (clearActive) "" else cur.activeConversationId,
                        activeConversationTitle = if (clearActive) "New Chat" else cur.activeConversationTitle,
                        activeMemorySnapshot = if (clearActive) "" else cur.activeMemorySnapshot,
                        activeVoiceNoteTranscript = if (clearActive) null else cur.activeVoiceNoteTranscript,
                        waraqaOcrPreview = if (clearActive) null else cur.waraqaOcrPreview,
                        trimmedOlderTurnsCount = if (clearActive) 0 else cur.trimmedOlderTurnsCount,
                        activeArtifact = if (clearActive) null else cur.activeArtifact,
                        messages = if (clearActive) emptyList() else cur.messages,
                        hasEarlierMessages = if (clearActive) false else cur.hasEarlierMessages,
                        totalMessagesCount = if (clearActive) 0 else cur.totalMessagesCount,
                        compactedSummary = if (clearActive) "" else cur.compactedSummary,
                        compactedUpToSeq = if (clearActive) -1 else cur.compactedUpToSeq,
                        composerText = if (clearActive) "" else cur.composerText,
                        composerExternalVersion = if (clearActive) cur.composerExternalVersion + 1L else cur.composerExternalVersion,
                        pendingAttachments = if (clearActive) emptyList() else cur.pendingAttachments,
                        pendingDocuments = if (clearActive) emptyList() else cur.pendingDocuments,
                        pendingQuotedReply = if (clearActive) null else cur.pendingQuotedReply,
                        contextUsedTokens = if (clearActive) 0 else cur.contextUsedTokens,
                        showContextWarning = if (clearActive) false else cur.showContextWarning,
                        unreadConversationIds = cur.unreadConversationIds - convId,
                        needsActionConversationIds = cur.needsActionConversationIds - convId,
                        queuedPrompts = PromptQueueReducer.clearForConversation(cur.queuedPrompts, convId),
                    )
                }
            }
        }
    }

    internal fun undoDeleteConversation() {
        with(vm) {
            val snap = lastDeletedSnapshot ?: return
            lastDeletedSnapshot = null
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { historyStore.restoreConversationSnapshot(snap.first, snap.second, snap.third) }
                val list = runCatching { historyStore.listConversations(_ui.value.historySearchQuery) }.getOrDefault(emptyList())
                _ui.update { it.copy(conversations = list, pendingUndoDeleteTitle = null) }
            }
        }
    }

    internal fun dismissUndoDelete() {
        with(vm) {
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
    }

    internal fun setHistorySearchQuery(query: String) {
        with(vm) {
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
    }

    internal fun exportActiveConversationMarkdown(): String {
        return with(vm) {
            val s = _ui.value
            val convId = s.activeConversationId.ifBlank { "draft" }
            val stored = s.messages.map { m -> m.toStoredMessage(convId, m.seq) }
            return ChatHistoryStore.exportConversationMarkdown(
                title = s.activeConversationTitle,
                modelProfile = s.telemetry.modelProfile,
                messages = stored,
            )
        }
    }

    internal fun compactConversationInPlace() {
        with(vm) {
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
    }

    internal fun summarizeAndContinue() {
        with(vm) {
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
    }

    internal fun loadInitialChatHistory() {
        with(vm) {
            val launchEpoch = chatSessionEpoch.get()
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
                    val canRestoreActiveChat = chatSessionEpoch.get() == launchEpoch &&
                        !cur.isIncognito &&
                        cur.messages.isEmpty() &&
                        cur.activeConversationId.isBlank()
                    if (!canRestoreActiveChat) {
                        return@update cur.copy(
                            conversations = list,
                            memories = activeMemories,
                            contextMaxTokens = maxCtx,
                            historyLoadErrorBanner = errorBanner,
                        )
                    }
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
    }

    internal fun persistIncrementalTurn(
        convId: String,
        title: String,
        touchedMessages: List<ChatMessage>,
        allLoadedMessages: List<ChatMessage>,
        clearDraft: Boolean = false,
        memorySnapshotToSave: String? = null,
        isIncognitoOverride: Boolean = false,
        checkpointCoordinator: StreamTurnCheckpointCoordinator? = null,
    ) {
        with(vm) {
            if (isIncognitoOverride) return
            if (_ui.value.isIncognito || convId.isBlank()) return
            val now = System.currentTimeMillis()
            val modelProfile = _ui.value.telemetry.modelProfile
            val existingCreated = _ui.value.conversations.firstOrNull { it.id == convId }?.createdAtMs ?: now
            val lastPromptTok = allLoadedMessages.lastOrNull { it.promptTokens > 0 }?.promptTokens ?: 0
            val lastCompTok = allLoadedMessages.lastOrNull { it.completionTokens > 0 }?.completionTokens ?: 0
            viewModelScope.launch(Dispatchers.IO) {
                if (isIncognitoOverride) return@launch
                try {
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
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort incremental persistence
                }
            }
        }
    }

    internal fun persistActiveConversation(
        convId: String,
        title: String,
        messages: List<ChatMessage>,
        isIncognitoOverride: Boolean = false,
        checkpointCoordinator: StreamTurnCheckpointCoordinator? = null,
    ) {
        with(vm) {
            if (isIncognitoOverride) return
            if (_ui.value.isIncognito || convId.isBlank()) return
            val now = System.currentTimeMillis()
            val modelProfile = _ui.value.telemetry.modelProfile
            val existingCreated = _ui.value.conversations.firstOrNull { it.id == convId }?.createdAtMs ?: now
            val lastPromptTok = messages.lastOrNull { it.promptTokens > 0 }?.promptTokens ?: 0
            val lastCompTok = messages.lastOrNull { it.completionTokens > 0 }?.completionTokens ?: 0
            viewModelScope.launch(Dispatchers.IO) {
                if (isIncognitoOverride) return@launch
                try {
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
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort conversation persistence
                }
            }
        }
    }

    /**
     * Tier 2 Optional Idle Post-Turn Micro-Reflection (`0 ms` user stall):
     * Strictly gated by thermal, battery, `:engine` loaded+idle, pre-filter, `>= 3`-turn cooldown,
     * and `4 s` idle delay; cancelled instantaneously on typing or next prompt.
     */
    internal fun scheduleTier2IdleReflection(convId: String, recentUserTurns: List<String>) {
        with(vm) {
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
                try {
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
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Best-effort idle reflection
                }
                if (!isActive || _ui.value.isIncognito || !_ui.value.memoryEnabled) return@launch
                turnsSinceLastReflection = 0

                val ops = MemoryExtractor.parseTier2ReflectionOps(outBuf.toString())
                if (ops.isEmpty()) return@launch
                var lastMut: com.harmony.qwen4.data.MemoryMutationResult? = null
                for (op in ops) {
                    val mut = when (op.op) {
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
                    if (mut != null && mut.kind != MemoryMutationKind.NOOP) {
                        lastMut = mut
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
    }

    internal fun computeContextTokens(
        messages: List<ChatMessage>,
        compactedSummary: String = vm._ui.value.compactedSummary,
        compactedUpToSeq: Int = vm._ui.value.compactedUpToSeq,
    ): Int {
        return with(vm) {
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
    }

    internal fun flagAssistantMessage(messageId: String, category: String, note: String, redactLocally: Boolean) {
        with(vm) {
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
    }
}
