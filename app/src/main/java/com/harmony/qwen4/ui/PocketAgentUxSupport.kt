// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AgentStepStatus
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.ToolCallRecord
import java.util.Locale
import java.util.UUID

// =============================================================================
// UX #1 — Fixed 3-Line Rolling Thinking Viewport + 1-Line Collapsible Summary
// =============================================================================

@Immutable
data class ThinkingViewportSlice(
    val rollingLines: List<String>,
    val summaryPreview: String,
    val stepCount: Int,
)

object ThinkingViewportFormatter {
    const val DEFAULT_VIEWPORT_LINES: Int = 3
    private const val DEFAULT_WRAP_CHARS: Int = 92
    private const val DEFAULT_PREVIEW_CHARS: Int = 72
    private val MARKDOWN_PREFIX_REGEX = Regex("""^(?:[#>*-]+|\d+[.)])\s+""")
    private val INLINE_MD_REGEX = Regex("""(?:\*{1,3}|`+|~{1,2}|(?<!\w)_{1,2}|_{1,2}(?!\w))""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")
    private val STEP_MARKER_REGEX = Regex("""(?m)^\s*(?:\d+[.)]|[-*•]|Step\s+\d+|الخطوة\s+\d+)\s+\S+""", RegexOption.IGNORE_CASE)

    /**
     * Extracts the latest [maxLines] visual lines of streaming reasoning so the thinking viewport
     * maintains a constant height with zero vertical list jitter.
     */
    fun extractRollingLines(
        reasoning: String,
        maxLines: Int = DEFAULT_VIEWPORT_LINES,
        maxCharsPerLine: Int = DEFAULT_WRAP_CHARS,
    ): List<String> {
        if (reasoning.isBlank() || maxLines <= 0) return emptyList()
        val limit = maxCharsPerLine.coerceAtLeast(24)
        // Inspect only the trailing window for O(1) streaming frame cost even on 20K+ char chains.
        val tailWindow = if (reasoning.length > 2_400) reasoning.takeLast(2_400) else reasoning
        val wrapped = ArrayList<String>(16)
        for (rawParagraph in tailWindow.split('\n')) {
            val cleaned = rawParagraph.trim()
            if (cleaned.isEmpty()) continue
            if (cleaned.length <= limit) {
                wrapped += cleaned
            } else {
                var start = 0
                while (start < cleaned.length) {
                    val endCandidate = (start + limit).coerceAtMost(cleaned.length)
                    val cut = if (endCandidate < cleaned.length) {
                        val lastSpace = cleaned.lastIndexOf(' ', endCandidate)
                        if (lastSpace > start + limit / 3) lastSpace else endCandidate
                    } else {
                        endCandidate
                    }
                    val piece = cleaned.substring(start, cut).trim()
                    if (piece.isNotEmpty()) wrapped += piece
                    start = if (cut < cleaned.length && cleaned[cut] == ' ') cut + 1 else cut
                }
            }
        }
        return if (wrapped.size <= maxLines) wrapped else wrapped.takeLast(maxLines)
    }

    /**
     * Extracts a clean single-line summary snippet from reasoning text for the collapsed pill.
     */
    fun extractSummarySnippet(
        reasoning: String,
        maxChars: Int = DEFAULT_PREVIEW_CHARS,
    ): String {
        if (reasoning.isBlank() || maxChars <= 0) return ""
        val firstLine = reasoning.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return ""
        val cleaned = firstLine
            .replace(MARKDOWN_PREFIX_REGEX, "")
            .replace(INLINE_MD_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
        if (cleaned.length <= maxChars) return cleaned
        val cut = cleaned.lastIndexOf(' ', (maxChars - 1).coerceAtLeast(1))
        val safeCut = if (cut >= maxChars / 2) cut else (maxChars - 1).coerceAtLeast(1)
        return cleaned.substring(0, safeCut).trimEnd() + "…"
    }

    /**
     * Counts visible reasoning/process steps for the collapsed summary badge.
     */
    fun countReasoningSteps(
        reasoning: String,
        agentStepCount: Int = 0,
        toolCallCount: Int = 0,
    ): Int {
        val explicit = (agentStepCount.coerceAtLeast(0) + toolCallCount.coerceAtLeast(0))
        if (explicit > 0) return explicit
        if (reasoning.isBlank()) return 0
        val sample = if (reasoning.length > 6_000) reasoning.take(6_000) else reasoning
        val markerHits = STEP_MARKER_REGEX.findAll(sample).count()
        if (markerHits >= 2) return markerHits.coerceAtMost(99)
        val paragraphs = sample.split(Regex("""\n\s*\n""")).count { it.isNotBlank() }
        return if (paragraphs >= 2) paragraphs.coerceAtMost(99) else 1
    }

    /**
     * Formats the crisp 1-line collapsed thinking summary pill (`Thought for 4.2s · 3 steps`)
     * with balanced BiDi LTR isolates for Arabic RTL safety.
     */
    fun formatCollapsedSummary(
        thinkingMs: Long,
        stepCount: Int,
        previewSnippet: String,
        isArabic: Boolean,
    ): String {
        val secs = String.format(Locale.US, "%.1fs", (thinkingMs / 1000.0).coerceAtLeast(0.1))
        val base = if (isArabic) {
            val secIso = isolateLtr(secs)
            val stepsPart = if (stepCount > 0) {
                val nIso = isolateLtr(stepCount.toString())
                val unit = if (stepCount == 1) "خطوة" else "خطوات"
                " · $nIso $unit"
            } else {
                ""
            }
            "فكّر لـ $secIso$stepsPart"
        } else {
            val stepsPart = if (stepCount > 0) {
                val unit = if (stepCount == 1) "step" else "steps"
                " · $stepCount $unit"
            } else {
                ""
            }
            "Thought for $secs$stepsPart"
        }
        return if (previewSnippet.isNotBlank()) "$base — $previewSnippet" else base
    }

    fun slice(
        reasoning: String,
        agentStepCount: Int = 0,
        toolCallCount: Int = 0,
    ): ThinkingViewportSlice = ThinkingViewportSlice(
        rollingLines = extractRollingLines(reasoning),
        summaryPreview = extractSummarySnippet(reasoning),
        stepCount = countReasoningSteps(reasoning, agentStepCount, toolCallCount),
    )
}

// =============================================================================
// UX #2 — Mid-Generation Prompt Queue & Interrupt-Steer State Machine
// =============================================================================

enum class QueuedPromptMode {
    SEND_NEXT,
    STEER_NOW,
}

@Immutable
data class QueuedPromptItem(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val conversationId: String,
    val mode: QueuedPromptMode = QueuedPromptMode.SEND_NEXT,
    val createdAtMs: Long = 0L,
)

enum class ComposerSubmitAction {
    SEND_IMMEDIATE,
    QUEUE_OR_STEER,
    STOP_GENERATION,
    LIVE_VOICE,
}

object PromptQueueReducer {
    const val MAX_QUEUED_PROMPTS: Int = 5

    fun resolveComposerSubmitAction(
        isGenerating: Boolean,
        hasInput: Boolean,
    ): ComposerSubmitAction = when {
        isGenerating && hasInput -> ComposerSubmitAction.QUEUE_OR_STEER
        isGenerating -> ComposerSubmitAction.STOP_GENERATION
        hasInput -> ComposerSubmitAction.SEND_IMMEDIATE
        else -> ComposerSubmitAction.LIVE_VOICE
    }

    fun enqueue(
        queue: List<QueuedPromptItem>,
        rawText: String,
        conversationId: String,
        mode: QueuedPromptMode = QueuedPromptMode.SEND_NEXT,
        nowMs: Long = 0L,
        maxQueueSize: Int = MAX_QUEUED_PROMPTS,
        idFactory: () -> String = { UUID.randomUUID().toString() },
    ): List<QueuedPromptItem> {
        val cleaned = rawText.trim()
        if (cleaned.isEmpty()) return queue
        val convQueue = queue.filter { it.conversationId == conversationId }
        // Guard against accidental double-tap enqueuing the exact same trailing prompt twice.
        if (convQueue.lastOrNull()?.text == cleaned) return queue
        val cap = maxQueueSize.coerceAtLeast(1)
        val trimmedConvQueue = if (convQueue.size >= cap) convQueue.drop(convQueue.size - cap + 1) else convQueue
        val otherConvs = queue.filterNot { it.conversationId == conversationId }
        val nextItem = QueuedPromptItem(
            id = idFactory(),
            text = cleaned,
            conversationId = conversationId,
            mode = mode,
            createdAtMs = nowMs,
        )
        return otherConvs + trimmedConvQueue + nextItem
    }

    fun remove(
        queue: List<QueuedPromptItem>,
        itemId: String,
    ): List<QueuedPromptItem> = queue.filterNot { it.id == itemId }

    fun forConversation(
        queue: List<QueuedPromptItem>,
        conversationId: String,
    ): List<QueuedPromptItem> = queue.filter { it.conversationId == conversationId }

    fun popNextForConversation(
        queue: List<QueuedPromptItem>,
        conversationId: String,
    ): Pair<QueuedPromptItem?, List<QueuedPromptItem>> {
        val idx = queue.indexOfFirst { it.conversationId == conversationId }
        if (idx < 0) return null to queue
        val item = queue[idx]
        val remaining = ArrayList<QueuedPromptItem>(queue.size - 1).apply {
            addAll(queue.subList(0, idx))
            addAll(queue.subList(idx + 1, queue.size))
        }
        return item to remaining
    }

    fun clearForConversation(
        queue: List<QueuedPromptItem>,
        conversationId: String,
    ): List<QueuedPromptItem> = queue.filterNot { it.conversationId == conversationId }
}

// =============================================================================
// UX #3 — Unified Post-Turn Process Summary + Single Live Activity Pill
// =============================================================================

enum class LiveActivityPhase {
    IDLE,
    COMPACTING,
    READING_FILE,
    SEARCHING_WEB,
    RUNNING_TOOL,
    THINKING,
    WRITING,
}

@Immutable
data class LiveActivitySummary(
    val phase: LiveActivityPhase,
    val label: String,
    val detail: String = "",
)

@Immutable
data class TurnProcessSummaryModel(
    val hasAnyProcess: Boolean,
    val thinkingMs: Long,
    val thinkingPreview: String,
    val agentStepCount: Int,
    val toolCallCount: Int,
    val sourceCount: Int,
    val compactLabel: String,
)

object TurnProcessSummarizer {

    fun resolveLiveActivity(
        isGenerating: Boolean,
        isCompacting: Boolean,
        waraqaOcrRunning: Boolean,
        readingDocumentName: String?,
        agentSteps: List<AgentStep>,
        toolCalls: List<ToolCallRecord>,
        hasReasoning: Boolean,
        hasAnswerStarted: Boolean,
        thinkingMs: Long,
        isArabic: Boolean,
    ): LiveActivitySummary? {
        if (isCompacting) {
            return LiveActivitySummary(
                phase = LiveActivityPhase.COMPACTING,
                label = if (isArabic) "جارٍ ضغط الذاكرة…" else "Compacting memory…",
            )
        }
        if (waraqaOcrRunning) {
            return LiveActivitySummary(
                phase = LiveActivityPhase.READING_FILE,
                label = if (isArabic) "جارٍ استخراج النص العربي…" else "Extracting Arabic text…",
            )
        }
        if (!readingDocumentName.isNullOrBlank()) {
            return LiveActivitySummary(
                phase = LiveActivityPhase.READING_FILE,
                label = if (isArabic) "جارٍ قراءة الملف…" else "Reading file…",
                detail = readingDocumentName,
            )
        }
        if (!isGenerating) return null

        val runningStep = agentSteps.firstOrNull { it.status == AgentStepStatus.RUNNING }
        if (runningStep != null && !hasAnswerStarted) {
            val stepTitle = runningStep.title.trim()
            val isWeb = stepTitle.contains("search", ignoreCase = true) ||
                stepTitle.contains("web", ignoreCase = true) ||
                stepTitle.contains("source", ignoreCase = true) ||
                stepTitle.contains("بحث", ignoreCase = false)
            return LiveActivitySummary(
                phase = if (isWeb) LiveActivityPhase.SEARCHING_WEB else LiveActivityPhase.RUNNING_TOOL,
                label = if (isWeb) {
                    if (isArabic) "جارٍ البحث على الويب…" else "Searching web…"
                } else {
                    if (isArabic) "جارٍ تنفيذ خطوة…" else "Running step…"
                },
                detail = stepTitle,
            )
        }

        val latestTool = toolCalls.lastOrNull()
        if (latestTool != null && !hasAnswerStarted) {
            val cleanToolName = latestTool.name.trim()
            return LiveActivitySummary(
                phase = LiveActivityPhase.RUNNING_TOOL,
                label = if (isArabic) "جارٍ تشغيل الأداة…" else "Running tool…",
                detail = cleanToolName,
            )
        }

        if (hasReasoning && !hasAnswerStarted) {
            val secs = String.format(Locale.US, "%.0fs", (thinkingMs / 1000.0).coerceAtLeast(1.0))
            val secLabel = if (isArabic) isolateLtr(secs) else secs
            return LiveActivitySummary(
                phase = LiveActivityPhase.THINKING,
                label = if (isArabic) "جارٍ التفكير… · $secLabel" else "Thinking… · $secLabel",
            )
        }

        return LiveActivitySummary(
            phase = LiveActivityPhase.WRITING,
            label = if (isArabic) "جارٍ كتابة الرد…" else "Writing reply…",
        )
    }

    fun summarizeCompletedTurn(
        thinkingMs: Long,
        reasoning: String,
        agentSteps: List<AgentStep>,
        agentSummaryLabel: String,
        toolCalls: List<ToolCallRecord>,
        sourceCount: Int,
        isArabic: Boolean,
    ): TurnProcessSummaryModel {
        val hasReasoning = reasoning.isNotBlank()
        val stepCount = agentSteps.size
        val toolCount = toolCalls.size
        val hasSummaryOnly = agentSummaryLabel.isNotBlank()
        val hasAny = hasReasoning || stepCount > 0 || toolCount > 0 || hasSummaryOnly
        if (!hasAny) {
            return TurnProcessSummaryModel(
                hasAnyProcess = false,
                thinkingMs = 0L,
                thinkingPreview = "",
                agentStepCount = 0,
                toolCallCount = 0,
                sourceCount = sourceCount,
                compactLabel = "",
            )
        }
        val preview = if (hasReasoning) ThinkingViewportFormatter.extractSummarySnippet(reasoning, 56) else ""
        val parts = ArrayList<String>(4)
        if (hasReasoning) {
            val secs = String.format(Locale.US, "%.1fs", (thinkingMs / 1000.0).coerceAtLeast(0.1))
            parts += if (isArabic) "فكّر لـ ${isolateLtr(secs)}" else "Thought for $secs"
        }
        if (stepCount > 0) {
            parts += if (isArabic) {
                "${isolateLtr(stepCount.toString())} ${if (stepCount == 1) "خطوة" else "خطوات"}"
            } else {
                "$stepCount ${if (stepCount == 1) "step" else "steps"}"
            }
        } else if (hasSummaryOnly && !hasReasoning) {
            parts += agentSummaryLabel.trim()
        }
        if (toolCount > 0) {
            parts += if (isArabic) {
                "${isolateLtr(toolCount.toString())} ${if (toolCount == 1) "أداة" else "أدوات"}"
            } else {
                "$toolCount ${if (toolCount == 1) "tool" else "tools"}"
            }
        }
        if (sourceCount > 0) {
            parts += if (isArabic) {
                "${isolateLtr(sourceCount.toString())} ${if (sourceCount == 1) "مصدر" else "مصادر"}"
            } else {
                "$sourceCount ${if (sourceCount == 1) "source" else "sources"}"
            }
        }
        val joined = parts.joinToString(" · ")
        val compact = if (parts.size == 1 && hasReasoning && preview.isNotBlank()) {
            "$joined — $preview"
        } else {
            joined
        }
        return TurnProcessSummaryModel(
            hasAnyProcess = true,
            thinkingMs = thinkingMs,
            thinkingPreview = preview,
            agentStepCount = stepCount,
            toolCallCount = toolCount,
            sourceCount = sourceCount,
            compactLabel = compact,
        )
    }
}

// =============================================================================
// UX #4 — Inline Continue / Retry Failure Recovery Classifier
// =============================================================================

enum class TurnFailureKind {
    NONE,
    INTERRUPTED,
    CONTEXT_COMPACTED,
    NETWORK_TIMEOUT,
    ENGINE_UNAVAILABLE,
    THERMAL_OR_MEMORY,
    LOOP_STOPPED,
    GENERIC_ERROR,
}

@Immutable
data class TurnFailurePresentation(
    val kind: TurnFailureKind,
    val headline: String,
    val guidance: String,
    val technicalDetails: String,
    val canContinue: Boolean,
    val canRetry: Boolean,
)

object TurnFailureClassifier {

    fun classify(
        interrupted: Boolean,
        loopStopped: Boolean,
        errorDetail: String,
        hitContextCompaction: Boolean,
        hasPartialContent: Boolean,
        isArabic: Boolean,
    ): TurnFailurePresentation? {
        val raw = errorDetail.trim()
        val lower = raw.lowercase(Locale.US)
        val kind = when {
            loopStopped -> TurnFailureKind.LOOP_STOPPED
            hitContextCompaction && (interrupted || raw.isNotBlank()) -> TurnFailureKind.CONTEXT_COMPACTED
            lower.contains("oom") || lower.contains("memory") || lower.contains("lmkd") || lower.contains("thermal") ->
                TurnFailureKind.THERMAL_OR_MEMORY
            lower.contains("timeout") || lower.contains("timed out") || lower.contains("connection") ||
                lower.contains("http 5") || lower.contains("http 4") || lower.contains("network") ||
                lower.contains("socket") || lower.contains("eof") ->
                TurnFailureKind.NETWORK_TIMEOUT
            lower.contains("engine") || lower.contains("not running") || lower.contains("rebind") ->
                TurnFailureKind.ENGINE_UNAVAILABLE
            hitContextCompaction -> TurnFailureKind.CONTEXT_COMPACTED
            interrupted -> TurnFailureKind.INTERRUPTED
            raw.isNotBlank() -> TurnFailureKind.GENERIC_ERROR
            else -> TurnFailureKind.NONE
        }
        if (kind == TurnFailureKind.NONE) return null

        val (headline, guidance) = when (kind) {
            TurnFailureKind.LOOP_STOPPED -> if (isArabic) {
                "توقّف الرد تلقائياً لتفادي التكرار" to "اضغط متابعة للإكمال أو إعادة المحاولة لبداية جديدة."
            } else {
                "Paused automatically to avoid repetition" to "Tap Continue to pick up or Retry for a fresh answer."
            }
            TurnFailureKind.CONTEXT_COMPACTED -> if (isArabic) {
                "تم ضغط السياق أثناء المحادثة الطويلة" to "يمكنك المتابعة مباشرة أو إعادة المحاولة بأحدث سياق."
            } else {
                "Context window was compacted mid-conversation" to "Continue right from here or Retry with the trimmed context."
            }
            TurnFailureKind.THERMAL_OR_MEMORY -> if (isArabic) {
                "توقّف الرد بسبب ضغط الذاكرة أو الحرارة" to "انتظر لحظة ثم اضغط متابعة أو إعادة المحاولة."
            } else {
                "Paused due to device memory or thermal pressure" to "Give the device a moment, then tap Continue or Retry."
            }
            TurnFailureKind.NETWORK_TIMEOUT -> if (isArabic) {
                "انقطع الاتصال أثناء بث الرد" to "تحقّق من الاتصال ثم اضغط متابعة أو إعادة المحاولة."
            } else {
                "Connection dropped while streaming" to "Check your connection, then tap Continue or Retry."
            }
            TurnFailureKind.ENGINE_UNAVAILABLE -> if (isArabic) {
                "المحرك المحلي أُعيد تشغيله أثناء التوليد" to "اضغط متابعة لإكمال الرد دون فقدان ما كُتب."
            } else {
                "Local engine restarted mid-response" to "Tap Continue to resume without losing partial output."
            }
            TurnFailureKind.INTERRUPTED -> if (isArabic) {
                if (hasPartialContent) {
                    "توقّف الرد قبل اكتماله" to "أكمل مباشرة من آخر نقطة أو أعد التوليد."
                } else {
                    "توقّف الرد قبل وصول النص" to "اضغط إعادة المحاولة لتوليد الإجابة."
                }
            } else {
                if (hasPartialContent) {
                    "Response stopped before finishing" to "Continue right where it left off or Retry from scratch."
                } else {
                    "Response stopped before any text arrived" to "Tap Retry to generate this turn again."
                }
            }
            TurnFailureKind.GENERIC_ERROR -> if (isArabic) {
                "تعذّر إكمال هذا الرد" to "اضغط متابعة أو إعادة المحاولة."
            } else {
                "Could not finish this response" to "Tap Continue or Retry to try again."
            }
            TurnFailureKind.NONE -> "" to ""
        }

        return TurnFailurePresentation(
            kind = kind,
            headline = headline,
            guidance = guidance,
            technicalDetails = raw,
            canContinue = hasPartialContent,
            canRetry = true,
        )
    }
}

// =============================================================================
// UX #5 — Drawer Live Status Badges + Safe Background Finish Policy
// =============================================================================

enum class DrawerConversationBadgeKind {
    NEEDS_ACTION,
    GENERATING,
    UNREAD_REPLY,
    DRAFT,
    NONE,
}

enum class DrawerFilterMode {
    ALL,
    ACTIVE,
    NEEDS_ACTION,
}

object DrawerStatusBadgeResolver {

    /**
     * Resolves at most ONE quiet status indicator per drawer row in strict priority order:
     * `NEEDS_ACTION` > `GENERATING` > `UNREAD_REPLY` > `DRAFT` > `NONE`.
     */
    fun resolveBadge(
        conversationId: String,
        activeConversationId: String,
        generatingConversationId: String?,
        unreadConversationIds: Set<String>,
        needsActionConversationIds: Set<String>,
        hasDraft: Boolean,
    ): DrawerConversationBadgeKind = when {
        conversationId.isBlank() -> DrawerConversationBadgeKind.NONE
        conversationId in needsActionConversationIds -> DrawerConversationBadgeKind.NEEDS_ACTION
        conversationId == generatingConversationId -> DrawerConversationBadgeKind.GENERATING
        conversationId in unreadConversationIds && conversationId != activeConversationId ->
            DrawerConversationBadgeKind.UNREAD_REPLY
        hasDraft && conversationId != activeConversationId -> DrawerConversationBadgeKind.DRAFT
        else -> DrawerConversationBadgeKind.NONE
    }

    /**
     * Filter chips auto-hide when no chat has active, pending, or unread status so everyday
     * drawers remain calm and uncluttered.
     */
    fun shouldShowFilterChips(
        conversations: List<ConversationSummary>,
        generatingConversationId: String?,
        unreadConversationIds: Set<String>,
        needsActionConversationIds: Set<String>,
    ): Boolean {
        if (conversations.isEmpty()) return false
        val knownIds = conversations.mapTo(HashSet(conversations.size)) { it.id }
        return (generatingConversationId != null && generatingConversationId in knownIds) ||
            unreadConversationIds.any { it in knownIds } ||
            needsActionConversationIds.any { it in knownIds }
    }

    fun filterConversations(
        conversations: List<ConversationSummary>,
        filterMode: DrawerFilterMode,
        generatingConversationId: String?,
        unreadConversationIds: Set<String>,
        needsActionConversationIds: Set<String>,
    ): List<ConversationSummary> = when (filterMode) {
        DrawerFilterMode.ALL -> conversations
        DrawerFilterMode.ACTIVE -> conversations.filter { c ->
            c.id == generatingConversationId || c.id in unreadConversationIds
        }
        DrawerFilterMode.NEEDS_ACTION -> conversations.filter { c ->
            c.id in needsActionConversationIds
        }
    }

    /**
     * Non-incognito active streams keep running in the background when the user switches to
     * another conversation in the drawer; RAM-only Incognito turns always abort on switch.
     */
    fun shouldKeepBackgroundStreamOnSwitch(
        isGenerating: Boolean,
        isIncognito: Boolean,
        currentConversationId: String,
        targetConversationId: String,
    ): Boolean = isGenerating &&
        !isIncognito &&
        currentConversationId.isNotBlank() &&
        targetConversationId.isNotBlank() &&
        currentConversationId != targetConversationId

    /**
     * Preserves an active non-incognito background stream across ALL non-incognito drawer
     * navigations (`A -> B`, `B -> A` reattach, or re-selecting active `A -> A`), while strictly
     * aborting when leaving an Incognito chat or when no background stream is active.
     */
    fun shouldPreserveBackgroundStreamOnSelect(
        isGenerating: Boolean,
        generatingConversationId: String?,
        isIncognito: Boolean,
        currentConversationId: String,
        targetConversationId: String,
    ): Boolean {
        if (isIncognito) return false
        if (!generatingConversationId.isNullOrBlank()) return true
        return isGenerating && currentConversationId.isNotBlank() && targetConversationId.isNotBlank()
    }

    /**
     * Reconciles SQLite-loaded messages with an in-flight streaming assistant message when the user
     * navigates back (`A -> B -> A`) before the first periodic checkpoint has landed.
     */
    fun reconcileReattachedStreamingMessage(
        loadedMessages: List<ChatMessage>,
        inFlightMessageId: String?,
        inFlightSeq: Int,
        liveContent: String,
        liveReasoning: String,
        liveThinkingMs: Long,
        liveHasAnswerStarted: Boolean,
        liveLoopStopped: Boolean,
        liveToolCalls: List<ToolCallRecord>,
        liveTtftMs: Long?,
    ): List<ChatMessage> {
        if (inFlightMessageId.isNullOrBlank()) return loadedMessages
        val existingIdx = loadedMessages.indexOfFirst { it.id == inFlightMessageId }
        if (existingIdx >= 0) {
            val cur = loadedMessages[existingIdx]
            val merged = cur.copy(
                content = liveContent.ifEmpty { cur.content },
                reasoning = liveReasoning.ifEmpty { cur.reasoning },
                thinkingMs = maxOf(cur.thinkingMs, liveThinkingMs),
                hasAnswerStarted = cur.hasAnswerStarted || liveHasAnswerStarted || liveContent.isNotBlank(),
                loopStopped = cur.loopStopped || liveLoopStopped,
                toolCalls = if (liveToolCalls.isNotEmpty()) liveToolCalls else cur.toolCalls,
                ttftMs = cur.ttftMs ?: liveTtftMs,
            )
            return loadedMessages.toMutableList().apply { set(existingIdx, merged) }
        }
        val nextSeq = if (inFlightSeq >= 0) {
            inFlightSeq
        } else {
            (loadedMessages.maxOfOrNull { it.seq } ?: -1) + 1
        }
        val synthetic = ChatMessage(
            id = inFlightMessageId,
            seq = nextSeq,
            role = "assistant",
            content = liveContent,
            reasoning = liveReasoning,
            thinkingMs = liveThinkingMs,
            hasAnswerStarted = liveHasAnswerStarted || liveContent.isNotBlank(),
            loopStopped = liveLoopStopped,
            toolCalls = liveToolCalls,
            ttftMs = liveTtftMs,
            interrupted = true,
        )
        return loadedMessages + synthetic
    }

    /**
     * Updates an assistant message in place if present, or appends it if missing so finalization
     * never silently drops a completed reply.
     */
    fun upsertFinalizedAssistantMessage(
        messages: List<ChatMessage>,
        assistantMessage: ChatMessage,
    ): List<ChatMessage> {
        val idx = messages.indexOfFirst { it.id == assistantMessage.id }
        return if (idx >= 0) {
            messages.toMutableList().apply { set(idx, assistantMessage) }
        } else {
            messages + assistantMessage
        }
    }

    fun shouldPersistBackgroundCompletion(
        sameActiveChat: Boolean,
        isIncognitoTurn: Boolean,
        conversationId: String,
        isCurrentTurn: Boolean,
    ): Boolean = !sameActiveChat && !isIncognitoTurn && conversationId.isNotBlank() && isCurrentTurn
}

// =============================================================================
// UX #6A — Refcounted Scoped Tapjacking Guard Controller (Restores Host View on Dispose)
// =============================================================================

/**
 * Refcounted controller ensuring inline contextual approval cards enforce
 * `filterTouchesWhenObscured = true` ONLY while at least one approval card is active, and restore
 * the host Activity view's original value cleanly on the last `release` (`0 -> 1 -> 2 -> 1 -> 0`).
 */
class ScopedTapjackingGuardController {
    private var activeCount: Int = 0
    private var savedOriginalValue: Boolean = false

    @Synchronized
    fun acquire(readCurrent: () -> Boolean, writeValue: (Boolean) -> Unit) {
        if (activeCount == 0) {
            savedOriginalValue = readCurrent()
        }
        activeCount++
        writeValue(true)
    }

    @Synchronized
    fun release(writeValue: (Boolean) -> Unit) {
        if (activeCount <= 0) return
        activeCount--
        if (activeCount == 0) {
            writeValue(savedOriginalValue)
        }
    }

    @Synchronized
    fun currentActiveCount(): Int = activeCount
}

// =============================================================================
// UX #6 — Session Auto-Approve Chip State Reducer
// =============================================================================

@Immutable
data class SessionAutoApproveGrant(
    val serverId: String,
    val serverName: String,
    val toolName: String,
)

object SessionAutoApproveReducer {

    fun recordGrant(
        grants: List<SessionAutoApproveGrant>,
        serverId: String,
        serverName: String,
        toolName: String,
    ): List<SessionAutoApproveGrant> {
        val normTool = toolName.trim()
        if (serverId.isBlank() || normTool.isEmpty()) return grants
        if (grants.any { it.serverId == serverId && it.toolName.equals(normTool, ignoreCase = true) }) {
            return grants
        }
        return grants + SessionAutoApproveGrant(
            serverId = serverId,
            serverName = serverName.ifBlank { serverId },
            toolName = normTool,
        )
    }

    fun revokeAll(): List<SessionAutoApproveGrant> = emptyList()

    fun formatChipLabel(
        grants: List<SessionAutoApproveGrant>,
        isArabic: Boolean,
    ): String {
        val count = grants.size
        if (count <= 0) return ""
        return if (isArabic) {
            if (count == 1) {
                "موافقة تلقائية (للجلسة)"
            } else {
                "موافقة تلقائية (للجلسة · ${isolateLtr(count.toString())})"
            }
        } else {
            if (count == 1) {
                "Auto-approving (session)"
            } else {
                "Auto-approving (session · $count)"
            }
        }
    }
}

// =============================================================================
// UX #7 — >3-Line Full-Screen Draft Sheet + Quote-to-Composer + Ambient Arc
// =============================================================================

@Immutable
data class QuotedMessageDraft(
    val messageId: String,
    val authorRole: String,
    val previewText: String,
    val quoteBody: String,
)

object ComposerDraftMetrics {
    const val EXPAND_LINE_THRESHOLD: Int = 3
    private const val ESTIMATED_CHARS_PER_LINE: Int = 42

    fun countLogicalLines(text: String): Int {
        if (text.isEmpty()) return 0
        var lines = 0
        for (segment in text.split('\n')) {
            lines += if (segment.isEmpty()) {
                1
            } else {
                ((segment.length - 1) / ESTIMATED_CHARS_PER_LINE) + 1
            }
        }
        return lines
    }

    fun shouldShowExpandButton(
        text: String,
        visualLineCount: Int = 0,
        lineThreshold: Int = EXPAND_LINE_THRESHOLD,
    ): Boolean {
        if (text.isBlank()) return false
        return visualLineCount > lineThreshold || countLogicalLines(text) > lineThreshold
    }
}

object QuoteComposerFormatter {
    private const val MAX_PREVIEW_CHARS: Int = 110
    private const val MAX_QUOTE_BODY_CHARS: Int = 600

    fun buildQuoteDraft(
        messageId: String,
        authorRole: String,
        rawContent: String,
    ): QuotedMessageDraft? {
        val trimmed = rawContent.trim()
        if (trimmed.isEmpty()) return null
        val cleanPreview = stripMarkdownPreview(trimmed)
            .replace(Regex("""\s+"""), " ")
            .trim()
            .let { s ->
                if (s.length <= MAX_PREVIEW_CHARS) s else s.take(MAX_PREVIEW_CHARS - 1).trimEnd() + "…"
            }
        val boundedBody = if (trimmed.length <= MAX_QUOTE_BODY_CHARS) {
            trimmed
        } else {
            trimmed.take(MAX_QUOTE_BODY_CHARS).trimEnd() + "…"
        }
        return QuotedMessageDraft(
            messageId = messageId,
            authorRole = authorRole,
            previewText = cleanPreview,
            quoteBody = boundedBody,
        )
    }

    fun composePromptWithQuote(
        quote: QuotedMessageDraft?,
        userPrompt: String,
    ): String {
        val body = userPrompt.trim()
        if (quote == null || quote.quoteBody.isBlank()) return body
        val quotedBlock = quote.quoteBody
            .lines()
            .joinToString("\n") { line -> "> $line" }
        return if (body.isEmpty()) quotedBlock else "$quotedBlock\n\n$body"
    }
}

enum class ContextFillArcTier {
    HIDDEN,
    NORMAL,
    WARNING,
    CRITICAL,
}

@Immutable
data class ContextFillArcSpec(
    val fillFraction: Float,
    val sweepDegrees: Float,
    val tier: ContextFillArcTier,
    val percentInt: Int,
) {
    val isVisible: Boolean get() = tier != ContextFillArcTier.HIDDEN

    companion object {
        const val VISIBILITY_THRESHOLD: Float = 0.50f
        const val WARNING_THRESHOLD: Float = 0.85f
        const val CRITICAL_THRESHOLD: Float = 0.95f

        fun compute(usedTokens: Int, maxTokens: Int): ContextFillArcSpec {
            if (usedTokens <= 0 || maxTokens <= 0) {
                return ContextFillArcSpec(0f, 0f, ContextFillArcTier.HIDDEN, 0)
            }
            val frac = (usedTokens.toFloat() / maxTokens.toFloat()).coerceIn(0f, 1f)
            val pct = (frac * 100f).toInt().coerceIn(0, 100)
            val tier = when {
                frac < VISIBILITY_THRESHOLD -> ContextFillArcTier.HIDDEN
                frac >= CRITICAL_THRESHOLD -> ContextFillArcTier.CRITICAL
                frac >= WARNING_THRESHOLD -> ContextFillArcTier.WARNING
                else -> ContextFillArcTier.NORMAL
            }
            val sweep = if (tier == ContextFillArcTier.HIDDEN) 0f else (frac * 360f).coerceIn(18f, 360f)
            return ContextFillArcSpec(
                fillFraction = frac,
                sweepDegrees = sweep,
                tier = tier,
                percentInt = pct,
            )
        }
    }
}

// =============================================================================
// UX #8A — Priority-Collapsed Top Banner Resolver
// =============================================================================

/**
 * Priority-ordered transient banner categories (lower [priorityRank] always wins).
 * Critical multi-agent safety kill switch (`MULTI_AGENT_ACTIVE`) is ALWAYS highest priority.
 */
enum class TopBannerKind(val priorityRank: Int) {
    MULTI_AGENT_ACTIVE(0),
    SILICON_SANITY(1),
    HISTORY_LOAD_ERROR(2),
    CONTEXT_WARNING(3),
    SELF_HEAL(4),
    SYSTEM_SPEECH_FALLBACK(5),
    ENGINE_WARMING(6),
    INCOGNITO_ACTIVE(7),
}

@Immutable
data class TopBannerEntry(
    val kind: TopBannerKind,
    val summaryLabel: String,
)

@Immutable
data class TopBannerResolution(
    val primary: TopBannerEntry?,
    val overflow: List<TopBannerEntry>,
) {
    val overflowCount: Int get() = overflow.size
}

object TopBannerPriorityResolver {

    fun resolve(
        candidates: List<TopBannerEntry>,
        selectedKind: TopBannerKind? = null,
    ): TopBannerResolution {
        if (candidates.isEmpty()) return TopBannerResolution(primary = null, overflow = emptyList())
        val sorted = candidates
            .distinctBy { it.kind }
            .sortedBy { it.kind.priorityRank }
        // Safety rule: if MULTI_AGENT_ACTIVE is present, keep it pinned as primary unless user explicitly selects another to inspect.
        val chosen = if (selectedKind != null) {
            sorted.firstOrNull { it.kind == selectedKind } ?: sorted.first()
        } else {
            sorted.first()
        }
        return TopBannerResolution(
            primary = chosen,
            overflow = sorted.filterNot { it.kind == chosen.kind },
        )
    }
}

// =============================================================================
// UX #8B — Bilingual EN/AR Search Registry Strictly for DeveloperOptionsScreen
// =============================================================================

enum class DevOpsSectionId {
    API_HUB_CTA,
    BYOM_STORAGE,
    ANSWER_STYLE_ENGINE,
    PERSONALIZATION,
    MEMORY,
    WEB_RESEARCH,
    PRIVACY_LEGAL,
    MCP_SERVERS,
    SAF_AND_AGENTS,
    DISPLAY_VISION_CONTEXT,
    ENGINE_ACCELERATORS,
    V41_CONTROLS,
    LOCAL_API_HERMES_NETWORK,
    DIAGNOSTICS,
}

@Immutable
data class DevOpsSectionDescriptor(
    val id: DevOpsSectionId,
    val keywordsEn: List<String>,
    val keywordsAr: List<String>,
)

object DevOpsSearchRegistry {
    private val ARABIC_DIACRITICS_REGEX = Regex("""[\u064B-\u065F\u0670\u0640]""")

    val sections: List<DevOpsSectionDescriptor> = listOf(
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.API_HUB_CTA,
            keywordsEn = listOf("api hub", "openai", "sdk", "endpoints", "lan", "token", "server", "local api"),
            keywordsAr = listOf("محطة", "خادم", "واجهة", "برمجة", "شبكة", "مفتاح"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.BYOM_STORAGE,
            keywordsEn = listOf("byom", "custom model", "gguf", "q4rm", "q4img", "import", "saf", "storage", "temp", "cache", "sideload", "folder", "external"),
            keywordsAr = listOf("نماذج", "مخصص", "استيراد", "تخزين", "ملفات", "مؤقتة", "مجلد", "خارجي"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.ANSWER_STYLE_ENGINE,
            keywordsEn = listOf("answer style", "instant", "balanced", "deep think", "swift", "overlay", "keep ready", "background", "export", "markdown", "session cache"),
            keywordsAr = listOf("أسلوب", "الإجابة", "سريع", "متوازن", "عميق", "الخلفية", "تصدير", "جلسات", "ذاكرة الجلسات"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.PERSONALIZATION,
            keywordsEn = listOf(
                "personalize", "instructions", "tone", "voice", "tts", "neural", "speech", "rate",
                "mic", "microphone", "audio", "verbatim", "ode", "transcription", "asr", "cohere",
                "supertonic", "diarization", "itn", "arabic itn", "voice note",
            ),
            keywordsAr = listOf(
                "التخصيص", "تعليمات", "نبرة", "صوت", "صوتي", "سرعة", "ميكروفون", "نطق",
                "تفريغ", "التفريغ الصوتي", "تمييز المتحدثين", "ملاحظات صوتية", "تطبيع الأرقام",
            ),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.MEMORY,
            keywordsEn = listOf("memory", "memories", "auto learn", "rules", "notes", "forget", "clear", "profile"),
            keywordsAr = listOf("الذاكرة", "ذكريات", "تعلم", "قواعد", "ملاحظات", "مسح"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.WEB_RESEARCH,
            keywordsEn = listOf("web", "search", "research", "searxng", "tavily", "duckduckgo", "js reader", "serial team", "provider"),
            keywordsAr = listOf("ويب", "بحث", "سيركس", "تافيلي", "فريق", "مصادر"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.PRIVACY_LEGAL,
            keywordsEn = listOf("privacy", "legal", "consent", "policy", "disclaimer", "flag", "report", "delete all"),
            keywordsAr = listOf("خصوصية", "قانوني", "موافقة", "بلاغات", "حذف"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.MCP_SERVERS,
            keywordsEn = listOf("mcp", "server", "servers", "tools", "pc control", "pairing", "qr", "lan", "approval", "claude", "cursor"),
            keywordsAr = listOf("خوادم", "أدوات", "تحكم", "الحاسوب", "اقتران", "موافقة"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.SAF_AND_AGENTS,
            keywordsEn = listOf("saf", "workspace", "folder", "agent", "agents", "multi-agent", "cua", "sideload", "recovery", "restart", "battery", "appfunctions"),
            keywordsAr = listOf("مساحة", "العمل", "وكيل", "وكلاء", "استعادة", "بطارية"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.DISPLAY_VISION_CONTEXT,
            keywordsEn = listOf(
                "context", "32k", "64k", "128k", "vision", "ocr", "waraqa", "turath", "tashkeel",
                "diacritics", "arabic", "font", "kitab", "hud", "stats", "performance",
                "horizonkv", "horizon kv", "av video", "audio-visual", "video", "diarization",
                "uthmani", "imla",
            ),
            keywordsAr = listOf(
                "سياق", "رؤية", "ورقة", "تراث", "تشكيل", "حركات", "عربي", "خطوط", "أداء", "إحصائيات",
                "فيديو", "فيديو سمعي", "تمييز المتحدثين", "عثماني", "إملائي",
            ),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.ENGINE_ACCELERATORS,
            keywordsEn = listOf(
                "npu", "hexagon", "accelerator", "moe", "top-k", "dflash2", "speculative", "draft",
                "tree", "gpu", "prefill", "two-pass", "state cache", "prefix cache", "prewarm",
                "rsi", "reflex", "cecar", "ace", "pd-lru", "primal-dual", "horizonkv", "horizon kv",
                "voice npu", "cdsp",
            ),
            keywordsAr = listOf("مسرعات", "المحرك", "معالج", "مسودة", "تخزين", "مؤقت", "تسخين", "تخزين خبراء"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.V41_CONTROLS,
            keywordsEn = listOf(
                "v4.1", "v8", "reflex", "fastpath", "auto effort", "noise gate", "notes db",
                "image", "studio", "flux", "ming", "rgba", "transparent", "typography", "harmonizer",
                "cecar", "ace", "cold-miss", "gsp", "pd-lru", "primal-dual", "lru", "moe cache",
                "horizonkv", "horizon kv", "kv cache", "av video", "audio-visual", "diarization",
                "cam++", "ced-tiny", "lr-asd", "voice npu", "cdsp", "arabic itn", "itn",
            ),
            keywordsAr = listOf(
                "صور", "استوديو", "شفاف", "خط عربي", "تناغم", "ضوضاء", "تلقائي",
                "تخزين خبراء", "فيديو سمعي", "تمييز المتحدثين", "التفريغ الصوتي", "معالج الصوت",
            ),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.LOCAL_API_HERMES_NETWORK,
            keywordsEn = listOf("port", "127.0.0.1", "localhost", "lan", "network", "api key", "rotate", "curl", "python", "hermes", "sdk", "custom url", "https", "endpoint"),
            keywordsAr = listOf("منفذ", "محلي", "شبكة", "مفتاح", "رابط", "اتصال"),
        ),
        DevOpsSectionDescriptor(
            id = DevOpsSectionId.DIAGNOSTICS,
            keywordsEn = listOf(
                "diagnostics", "soc", "fastrpc", "self-test", "selftest", "ram", "thermal",
                "telemetry", "kernel", "i8mm", "version", "copy", "pii", "silicon", "ace", "gsp",
            ),
            keywordsAr = listOf("تشخيص", "اختبار", "حرارة", "معالج", "إصدار", "تقرير", "نسخ"),
        ),
    )

    private val sectionIndex: Map<DevOpsSectionId, String> = sections.associate { desc ->
        val joined = (desc.keywordsEn + desc.keywordsAr).joinToString(" ")
        desc.id to normalizeSearchText(joined)
    }

    private fun isArabicLetterWord(word: String): Boolean =
        word.isNotEmpty() && word.all { it in '\u0600'..'\u06FF' }

    internal fun normalizeSearchText(raw: String): String {
        val stripped = ARABIC_DIACRITICS_REGEX.replace(raw.trim().lowercase(Locale.ROOT), "")
        if (stripped.isEmpty()) return ""
        val folded = StringBuilder(stripped.length)
        for (ch in stripped) {
            folded.append(
                when (ch) {
                    'أ', 'إ', 'آ', 'ٱ' -> 'ا'
                    'ة' -> 'ه'
                    'ى' -> 'ي'
                    else -> ch
                },
            )
        }
        val words = folded.toString().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return ""
        return words.joinToString(" ") { word ->
            // Strip Arabic definite article "ال" on stems >= 2 chars (word length >= 4) so
            // natural queries like "التشكيل", "الرؤية", "السياق", "البحث", "التفريغ الصوتي"
            // match bare and definite indexed keywords seamlessly.
            if (word.length >= 4 && word.startsWith("ال") && isArabicLetterWord(word)) {
                word.substring(2)
            } else {
                word
            }
        }
    }

    fun matches(sectionId: DevOpsSectionId, rawQuery: String): Boolean {
        val normalizedQuery = normalizeSearchText(rawQuery)
        if (normalizedQuery.isEmpty()) return true
        val tokens = normalizedQuery.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return true
        val haystack = sectionIndex[sectionId].orEmpty()
        return tokens.all { token -> haystack.contains(token) }
    }

    fun matchingSections(rawQuery: String): Set<DevOpsSectionId> =
        sections.asSequence()
            .map { it.id }
            .filter { matches(it, rawQuery) }
            .toSet()
}

// =============================================================================
// UX #8C — Unified-Diff Line Classifier & WCAG-AA Contrast-Verified Palette
// =============================================================================

enum class DiffLineKind {
    ADDED,
    REMOVED,
    HUNK_HEADER,
    FILE_HEADER,
    CONTEXT,
}

@Immutable
data class DiffLineColors(
    val background: Color,
    val foreground: Color,
)

object DiffBlockClassifier {
    const val MAX_DIFF_HIGHLIGHT_CHARS: Int = 20_000
    private val HUNK_HEADER_REGEX = Regex("""(?m)^@@\s+-\d+(?:,\d+)?\s+\+\d+(?:,\d+)?\s+@@""")

    fun isDiffBlock(lang: String, code: String): Boolean {
        if (code.isBlank() || code.length > MAX_DIFF_HIGHLIGHT_CHARS) return false
        val normLang = lang.trim().lowercase(Locale.US).substringBefore(' ').substringBefore(':')
        if (normLang == "diff" || normLang == "patch" || normLang == "udiff") return true
        if (normLang.isNotEmpty()) return false
        return HUNK_HEADER_REGEX.containsMatchIn(code)
    }

    fun classifyLine(line: String): DiffLineKind = when {
        line.startsWith("+++") || line.startsWith("---") || line.startsWith("diff --git ") || line.startsWith("index ") ->
            DiffLineKind.FILE_HEADER
        line.startsWith("@@") -> DiffLineKind.HUNK_HEADER
        line.startsWith("+") -> DiffLineKind.ADDED
        line.startsWith("-") -> DiffLineKind.REMOVED
        else -> DiffLineKind.CONTEXT
    }

    fun computeDiffStats(code: String): Pair<Int, Int> {
        var added = 0
        var removed = 0
        for (line in code.lineSequence()) {
            when (classifyLine(line)) {
                DiffLineKind.ADDED -> added++
                DiffLineKind.REMOVED -> removed++
                else -> Unit
            }
        }
        return added to removed
    }

    /**
     * Strictly WCAG 2.1/2.2 AA contrast-verified (`>= 4.5:1`) foreground/background pairs
     * for BOTH AMOLED Dark and Light palettes.
     */
    fun colorsFor(kind: DiffLineKind, isDark: Boolean): DiffLineColors = if (isDark) {
        when (kind) {
            DiffLineKind.ADDED -> DiffLineColors(
                background = Color(0xFF0A291C),
                foreground = Color(0xFFA7F3D0),
            )
            DiffLineKind.REMOVED -> DiffLineColors(
                background = Color(0xFF321216),
                foreground = Color(0xFFFECACA),
            )
            DiffLineKind.HUNK_HEADER -> DiffLineColors(
                background = Color(0xFF0E2238),
                foreground = Color(0xFFBAE6FD),
            )
            DiffLineKind.FILE_HEADER -> DiffLineColors(
                background = Color(0xFF181C24),
                foreground = Color(0xFFCBD5E1),
            )
            DiffLineKind.CONTEXT -> DiffLineColors(
                background = Color.Transparent,
                foreground = Color(0xFFE2E8F0),
            )
        }
    } else {
        when (kind) {
            DiffLineKind.ADDED -> DiffLineColors(
                background = Color(0xFFDCFCE7),
                foreground = Color(0xFF14532D),
            )
            DiffLineKind.REMOVED -> DiffLineColors(
                background = Color(0xFFFEE2E2),
                foreground = Color(0xFF7F1D1D),
            )
            DiffLineKind.HUNK_HEADER -> DiffLineColors(
                background = Color(0xFFE0F2FE),
                foreground = Color(0xFF0C4A6E),
            )
            DiffLineKind.FILE_HEADER -> DiffLineColors(
                background = Color(0xFFE2E8F0),
                foreground = Color(0xFF1E293B),
            )
            DiffLineKind.CONTEXT -> DiffLineColors(
                background = Color.Transparent,
                foreground = Color(0xFF0F172A),
            )
        }
    }
}
