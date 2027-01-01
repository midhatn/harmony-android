// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import androidx.compose.ui.graphics.Color
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AgentStepStatus
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.ToolCallRecord
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.ui.AmoledDarkPalette
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.BIDI_LRI
import com.harmony.qwen4.ui.BIDI_PDI
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.ComposerDraftMetrics
import com.harmony.qwen4.ui.ComposerSubmitAction
import com.harmony.qwen4.ui.ContextFillArcSpec
import com.harmony.qwen4.ui.ContextFillArcTier
import com.harmony.qwen4.ui.DevOpsSearchRegistry
import com.harmony.qwen4.ui.DevOpsSectionId
import com.harmony.qwen4.ui.DiffBlockClassifier
import com.harmony.qwen4.ui.DiffLineKind
import com.harmony.qwen4.ui.DrawerConversationBadgeKind
import com.harmony.qwen4.ui.DrawerFilterMode
import com.harmony.qwen4.ui.DrawerStatusBadgeResolver
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.LightPalette
import com.harmony.qwen4.ui.LiveActivityPhase
import com.harmony.qwen4.ui.NormalSettingsSection
import com.harmony.qwen4.ui.PromptQueueReducer
import com.harmony.qwen4.ui.QueuedPromptMode
import com.harmony.qwen4.ui.QuoteComposerFormatter
import com.harmony.qwen4.ui.ScopedTapjackingGuardController
import com.harmony.qwen4.ui.SessionAutoApproveReducer
import com.harmony.qwen4.ui.SettingsSurfaceSpec
import com.harmony.qwen4.ui.ThinkingViewportFormatter
import com.harmony.qwen4.ui.TopBannerEntry
import com.harmony.qwen4.ui.TopBannerKind
import com.harmony.qwen4.ui.TopBannerPriorityResolver
import com.harmony.qwen4.ui.TurnFailureClassifier
import com.harmony.qwen4.ui.TurnFailureKind
import com.harmony.qwen4.ui.TurnProcessSummarizer
import com.harmony.qwen4.ui.autoApprovingRevokedToast
import com.harmony.qwen4.ui.backgroundStreamContinuingToast
import com.harmony.qwen4.ui.bannerOverflowPillDesc
import com.harmony.qwen4.ui.bannerOverflowPillLabel
import com.harmony.qwen4.ui.contextUsagePercentDesc
import com.harmony.qwen4.ui.devOpsSearchClearDesc
import com.harmony.qwen4.ui.devOpsSearchEmptyTitle
import com.harmony.qwen4.ui.devOpsSearchPlaceholder
import com.harmony.qwen4.ui.devOpsSearchResetBtn
import com.harmony.qwen4.ui.draftLineAndCharCount
import com.harmony.qwen4.ui.drawerBadgeDraft
import com.harmony.qwen4.ui.drawerBadgeGenerating
import com.harmony.qwen4.ui.drawerBadgeNeedsAction
import com.harmony.qwen4.ui.drawerBadgeUnread
import com.harmony.qwen4.ui.drawerFilterActive
import com.harmony.qwen4.ui.drawerFilterAll
import com.harmony.qwen4.ui.drawerFilterNeedsAction
import com.harmony.qwen4.ui.editQueuedDesc
import com.harmony.qwen4.ui.expandDraftDesc
import com.harmony.qwen4.ui.failureDetailsHideLabel
import com.harmony.qwen4.ui.failureDetailsShowLabel
import com.harmony.qwen4.ui.fullScreenDraftDoneBtn
import com.harmony.qwen4.ui.fullScreenDraftTitle
import com.harmony.qwen4.ui.queuedPromptsHeader
import com.harmony.qwen4.ui.quoteMessageDesc
import com.harmony.qwen4.ui.quotingAssistantLabel
import com.harmony.qwen4.ui.quotingUserLabel
import com.harmony.qwen4.ui.removeQueuedDesc
import com.harmony.qwen4.ui.removeQuoteDesc
import com.harmony.qwen4.ui.revokeAutoApproveDesc
import com.harmony.qwen4.ui.sendNextLabel
import com.harmony.qwen4.ui.steerNowLabel
import com.harmony.qwen4.ui.streamingNewOutputDesc
import com.harmony.qwen4.ui.turnProcessReasoningSection
import com.harmony.qwen4.ui.turnProcessStepsSection
import com.harmony.qwen4.ui.turnProcessToolsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.pow

/**
 * Pure-JVM verification suite for v4.1 Clean-Room Wave-D2 (ALL 8 Pocket-Agent Compose UX wins):
 * - UX #1: Fixed 3-line rolling thinking viewport + 1-line collapsible bilingual summary
 * - UX #2: Mid-generation prompt queue & interrupt-steer (`Send Next` vs `Steer Now`)
 * - UX #3: Unified post-turn process summary + single live activity pill
 * - UX #4: Inline `Continue` / `Retry` failure recovery classifier & details drawer
 * - UX #5: Drawer live status badges (`Needs action` / `Generating…` / `Unread` / `Draft`) + background finish on switch
 * - UX #6: Non-blocking contextual approval cards + dismissible `Auto-approving (session)` chip
 * - UX #7: `>3`-line full-screen draft sheet + Quote-to-Composer + ambient context-fill arc
 * - UX #8: Priority-collapsed top banner + DevOps bilingual EN/AR search + WCAG-AA unified-diff tinting
 * - Strict Preservation: 5-Item Consumer Settings, 3-Option Model Catalog, Arabic RTL BiDi, WCAG AA contrast, Apache-2.0 clean-room
 */
class V41WaveD2PocketAgentUxUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun containsArabicScript(value: String): Boolean =
        value.any { it in '\u0600'..'\u06FF' }

    private fun hasBalancedBidiIsolates(text: String): Boolean {
        var depth = 0
        for (ch in text) {
            when (ch) {
                BIDI_LRI, '\u2067', '\u2068' -> depth++
                BIDI_PDI -> {
                    depth--
                    if (depth < 0) return false
                }
            }
        }
        return depth == 0
    }

    private fun relativeLuminance(color: Color): Double {
        fun linearize(channel: Float): Double {
            val c = channel.toDouble()
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linearize(color.red) +
            0.7152 * linearize(color.green) +
            0.0722 * linearize(color.blue)
    }

    private fun contrastRatio(fg: Color, bg: Color): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        return (maxOf(l1, l2) + 0.05) / (minOf(l1, l2) + 0.05)
    }

    // =========================================================================
    // UX #1 — Fixed 3-Line Rolling Thinking Viewport + 1-Line Collapsible Summary
    // =========================================================================

    @Test
    fun ux1_rollingThinkingViewportExtractsTrailingThreeLinesAndFormatsBilingualSummary() {
        val multiLineTrace = """
            1. Inspect the user query for date constraints.
            2. Compare offline cache entries against requested window.
            3. Draft concise bulleted response.
            4. Verify Arabic numeral isolation before final emission.
            5. Double-check edge cases for empty input.
        """.trimIndent()

        val rolling = ThinkingViewportFormatter.extractRollingLines(multiLineTrace, maxLines = 3)
        assertEquals(3, rolling.size)
        assertTrue(rolling[0].startsWith("3. Draft"))
        assertTrue(rolling[1].startsWith("4. Verify"))
        assertTrue(rolling[2].startsWith("5. Double-check"))

        // Single huge paragraph wraps conservatively so 3-line rolling viewport always advances smoothly
        val longParagraph = "Analyzing tensor layout and memory alignment ".repeat(12).trim()
        val wrappedRolling = ThinkingViewportFormatter.extractRollingLines(longParagraph, maxLines = 3, maxCharsPerLine = 60)
        assertEquals(3, wrappedRolling.size)
        assertTrue(wrappedRolling.all { it.length <= 60 })

        // First-line summary snippet strips markdown markers cleanly
        val snippet = ThinkingViewportFormatter.extractSummarySnippet("## **Inspect** `context_window` limits carefully\nSecond line")
        assertEquals("Inspect context_window limits carefully", snippet)

        // Step count prefers explicit steps/tools when present, else numbered markers
        assertEquals(5, ThinkingViewportFormatter.countReasoningSteps(multiLineTrace))
        assertEquals(4, ThinkingViewportFormatter.countReasoningSteps(multiLineTrace, agentStepCount = 3, toolCallCount = 1))

        val enSummary = ThinkingViewportFormatter.formatCollapsedSummary(
            thinkingMs = 4_200L,
            stepCount = 3,
            previewSnippet = "Inspect constraints",
            isArabic = false,
        )
        assertEquals("Thought for 4.2s · 3 steps — Inspect constraints", enSummary)

        val arSummary = ThinkingViewportFormatter.formatCollapsedSummary(
            thinkingMs = 4_200L,
            stepCount = 3,
            previewSnippet = "فحص القيود",
            isArabic = true,
        )
        assertTrue(containsArabicScript(arSummary))
        assertTrue(arSummary.contains("${BIDI_LRI}4.2s${BIDI_PDI}"))
        assertTrue(arSummary.contains("${BIDI_LRI}3${BIDI_PDI}"))
        assertTrue("Arabic thinking summary must have balanced BiDi isolates", hasBalancedBidiIsolates(arSummary))
    }

    // =========================================================================
    // UX #2 — Mid-Generation Prompt Queue & Interrupt-Steer Transitions
    // =========================================================================

    @Test
    fun ux2_promptQueueAndSteerReducerHandlesEnqueueDedupeFifoAndBounds() {
        assertEquals(ComposerSubmitAction.LIVE_VOICE, PromptQueueReducer.resolveComposerSubmitAction(isGenerating = false, hasInput = false))
        assertEquals(ComposerSubmitAction.SEND_IMMEDIATE, PromptQueueReducer.resolveComposerSubmitAction(isGenerating = false, hasInput = true))
        assertEquals(ComposerSubmitAction.STOP_GENERATION, PromptQueueReducer.resolveComposerSubmitAction(isGenerating = true, hasInput = false))
        assertEquals(ComposerSubmitAction.QUEUE_OR_STEER, PromptQueueReducer.resolveComposerSubmitAction(isGenerating = true, hasInput = true))

        var seq = 0
        val idGen = { "q_${++seq}" }
        var queue = PromptQueueReducer.enqueue(emptyList(), "   ", "convA", idFactory = idGen)
        assertTrue("Blank prompt must not enqueue", queue.isEmpty())

        queue = PromptQueueReducer.enqueue(queue, "Follow up 1", "convA", QueuedPromptMode.SEND_NEXT, idFactory = idGen)
        // Duplicate trailing double-tap is ignored
        queue = PromptQueueReducer.enqueue(queue, "  Follow up 1 ", "convA", QueuedPromptMode.SEND_NEXT, idFactory = idGen)
        assertEquals(1, queue.size)

        queue = PromptQueueReducer.enqueue(queue, "Follow up 2", "convA", QueuedPromptMode.SEND_NEXT, idFactory = idGen)
        queue = PromptQueueReducer.enqueue(queue, "Other chat prompt", "convB", QueuedPromptMode.STEER_NOW, idFactory = idGen)
        assertEquals(2, PromptQueueReducer.forConversation(queue, "convA").size)
        assertEquals(1, PromptQueueReducer.forConversation(queue, "convB").size)

        val (popped1, afterPop1) = PromptQueueReducer.popNextForConversation(queue, "convA")
        assertNotNull(popped1)
        assertEquals("Follow up 1", popped1!!.text)
        assertEquals(1, PromptQueueReducer.forConversation(afterPop1, "convA").size)
        assertEquals(1, PromptQueueReducer.forConversation(afterPop1, "convB").size)

        val removed = PromptQueueReducer.remove(afterPop1, afterPop1.first { it.conversationId == "convA" }.id)
        assertTrue(PromptQueueReducer.forConversation(removed, "convA").isEmpty())
        assertEquals(1, PromptQueueReducer.forConversation(removed, "convB").size)

        // Cap per conversation at maxQueueSize
        var capped = emptyList<com.harmony.qwen4.ui.QueuedPromptItem>()
        for (i in 1..7) {
            capped = PromptQueueReducer.enqueue(capped, "Msg $i", "convC", maxQueueSize = 5, idFactory = idGen)
        }
        val convCItems = PromptQueueReducer.forConversation(capped, "convC")
        assertEquals(5, convCItems.size)
        assertEquals("Msg 3", convCItems.first().text)
        assertEquals("Msg 7", convCItems.last().text)

        assertTrue(PromptQueueReducer.clearForConversation(capped, "convC").isEmpty())
    }

    // =========================================================================
    // UX #3 — Unified Post-Turn Process Summary + Single Live Activity Pill
    // =========================================================================

    @Test
    fun ux3_liveActivityPillAndUnifiedPostTurnProcessSummaryWorkBilingually() {
        assertNull(
            TurnProcessSummarizer.resolveLiveActivity(
                isGenerating = false,
                isCompacting = false,
                waraqaOcrRunning = false,
                readingDocumentName = null,
                agentSteps = emptyList(),
                toolCalls = emptyList(),
                hasReasoning = false,
                hasAnswerStarted = false,
                thinkingMs = 0L,
                isArabic = false,
            ),
        )

        val webStep = listOf(AgentStep(id = "s1", title = "Searching web sources", status = AgentStepStatus.RUNNING))
        val searchingEn = TurnProcessSummarizer.resolveLiveActivity(
            isGenerating = true,
            isCompacting = false,
            waraqaOcrRunning = false,
            readingDocumentName = null,
            agentSteps = webStep,
            toolCalls = emptyList(),
            hasReasoning = false,
            hasAnswerStarted = false,
            thinkingMs = 0L,
            isArabic = false,
        )
        assertEquals(LiveActivityPhase.SEARCHING_WEB, searchingEn?.phase)
        assertEquals("Searching web…", searchingEn?.label)

        val toolRec = listOf(ToolCallRecord(index = 0, id = "c1", name = "office_read", arguments = "{}"))
        val runningToolAr = TurnProcessSummarizer.resolveLiveActivity(
            isGenerating = true,
            isCompacting = false,
            waraqaOcrRunning = false,
            readingDocumentName = null,
            agentSteps = emptyList(),
            toolCalls = toolRec,
            hasReasoning = false,
            hasAnswerStarted = false,
            thinkingMs = 0L,
            isArabic = true,
        )
        assertEquals(LiveActivityPhase.RUNNING_TOOL, runningToolAr?.phase)
        assertTrue(containsArabicScript(runningToolAr!!.label))
        assertEquals("office_read", runningToolAr.detail)

        val thinkingAr = TurnProcessSummarizer.resolveLiveActivity(
            isGenerating = true,
            isCompacting = false,
            waraqaOcrRunning = false,
            readingDocumentName = null,
            agentSteps = emptyList(),
            toolCalls = emptyList(),
            hasReasoning = true,
            hasAnswerStarted = false,
            thinkingMs = 3_400L,
            isArabic = true,
        )
        assertEquals(LiveActivityPhase.THINKING, thinkingAr?.phase)
        assertTrue(hasBalancedBidiIsolates(thinkingAr!!.label))

        val postSummaryEn = TurnProcessSummarizer.summarizeCompletedTurn(
            thinkingMs = 3_400L,
            reasoning = "Check facts first.\nThen summarize.",
            agentSteps = listOf(
                AgentStep("1", "Search", status = AgentStepStatus.DONE),
                AgentStep("2", "Read", status = AgentStepStatus.DONE),
            ),
            agentSummaryLabel = "",
            toolCalls = toolRec,
            sourceCount = 3,
            isArabic = false,
        )
        assertTrue(postSummaryEn.hasAnyProcess)
        assertEquals("Thought for 3.4s · 2 steps · 1 tool · 3 sources", postSummaryEn.compactLabel)

        val postSummaryAr = TurnProcessSummarizer.summarizeCompletedTurn(
            thinkingMs = 3_400L,
            reasoning = "تحليل الخطوات.",
            agentSteps = listOf(AgentStep("1", "بحث", status = AgentStepStatus.DONE)),
            agentSummaryLabel = "",
            toolCalls = toolRec,
            sourceCount = 2,
            isArabic = true,
        )
        assertTrue(postSummaryAr.hasAnyProcess)
        assertTrue(containsArabicScript(postSummaryAr.compactLabel))
        assertTrue(hasBalancedBidiIsolates(postSummaryAr.compactLabel))
    }

    // =========================================================================
    // UX #4 — Inline Continue / Retry Failure Recovery Classifier
    // =========================================================================

    @Test
    fun ux4_failureClassifierMapsInterruptCompactionErrorsAndHidesRawDetails() {
        assertNull(
            TurnFailureClassifier.classify(
                interrupted = false,
                loopStopped = false,
                errorDetail = "",
                hitContextCompaction = false,
                hasPartialContent = true,
                isArabic = false,
            ),
        )

        val partialInterrupt = TurnFailureClassifier.classify(
            interrupted = true,
            loopStopped = false,
            errorDetail = "",
            hitContextCompaction = false,
            hasPartialContent = true,
            isArabic = false,
        )!!
        assertEquals(TurnFailureKind.INTERRUPTED, partialInterrupt.kind)
        assertTrue(partialInterrupt.canContinue)
        assertTrue(partialInterrupt.canRetry)

        val emptyInterrupt = TurnFailureClassifier.classify(
            interrupted = true,
            loopStopped = false,
            errorDetail = "",
            hitContextCompaction = false,
            hasPartialContent = false,
            isArabic = false,
        )!!
        assertFalse("Empty partial message should offer Retry only, not Continue", emptyInterrupt.canContinue)
        assertTrue(emptyInterrupt.canRetry)

        val compactedAr = TurnFailureClassifier.classify(
            interrupted = true,
            loopStopped = false,
            errorDetail = "",
            hitContextCompaction = true,
            hasPartialContent = true,
            isArabic = true,
        )!!
        assertEquals(TurnFailureKind.CONTEXT_COMPACTED, compactedAr.kind)
        assertTrue(containsArabicScript(compactedAr.headline))
        assertTrue(compactedAr.canContinue)

        val httpFailure = TurnFailureClassifier.classify(
            interrupted = false,
            loopStopped = false,
            errorDetail = "HTTP 503 SocketTimeoutException at stream reader",
            hitContextCompaction = false,
            hasPartialContent = true,
            isArabic = false,
        )!!
        assertEquals(TurnFailureKind.NETWORK_TIMEOUT, httpFailure.kind)
        assertFalse("Headline must remain plain language, not raw exception", httpFailure.headline.contains("SocketTimeoutException"))
        assertTrue("Raw details preserved for collapsible toggle", httpFailure.technicalDetails.contains("SocketTimeoutException"))

        val thermal = TurnFailureClassifier.classify(
            interrupted = false,
            loopStopped = false,
            errorDetail = "LMKD memory pressure aborted session",
            hitContextCompaction = false,
            hasPartialContent = true,
            isArabic = false,
        )!!
        assertEquals(TurnFailureKind.THERMAL_OR_MEMORY, thermal.kind)

        val loopStopped = TurnFailureClassifier.classify(
            interrupted = false,
            loopStopped = true,
            errorDetail = "",
            hitContextCompaction = true,
            hasPartialContent = true,
            isArabic = false,
        )!!
        assertEquals(TurnFailureKind.LOOP_STOPPED, loopStopped.kind)
    }

    // =========================================================================
    // UX #5 — Drawer Live Status Badges + Safe Background Finish on Switch
    // =========================================================================

    @Test
    fun ux5_drawerBadgesRespectPriorityFilterChipsAutoHideAndBackgroundSwitchPolicy() {
        // Priority: NEEDS_ACTION > GENERATING > UNREAD_REPLY > DRAFT > NONE
        assertEquals(
            DrawerConversationBadgeKind.NEEDS_ACTION,
            DrawerStatusBadgeResolver.resolveBadge(
                conversationId = "c1",
                activeConversationId = "c2",
                generatingConversationId = "c1",
                unreadConversationIds = setOf("c1"),
                needsActionConversationIds = setOf("c1"),
                hasDraft = true,
            ),
        )
        assertEquals(
            DrawerConversationBadgeKind.GENERATING,
            DrawerStatusBadgeResolver.resolveBadge(
                conversationId = "c1",
                activeConversationId = "c2",
                generatingConversationId = "c1",
                unreadConversationIds = setOf("c1"),
                needsActionConversationIds = emptySet(),
                hasDraft = true,
            ),
        )
        assertEquals(
            DrawerConversationBadgeKind.UNREAD_REPLY,
            DrawerStatusBadgeResolver.resolveBadge(
                conversationId = "c1",
                activeConversationId = "c2",
                generatingConversationId = null,
                unreadConversationIds = setOf("c1"),
                needsActionConversationIds = emptySet(),
                hasDraft = true,
            ),
        )
        // Active conversation suppresses UNREAD_REPLY & DRAFT noise
        assertEquals(
            DrawerConversationBadgeKind.NONE,
            DrawerStatusBadgeResolver.resolveBadge(
                conversationId = "c1",
                activeConversationId = "c1",
                generatingConversationId = null,
                unreadConversationIds = setOf("c1"),
                needsActionConversationIds = emptySet(),
                hasDraft = true,
            ),
        )
        assertEquals(
            DrawerConversationBadgeKind.DRAFT,
            DrawerStatusBadgeResolver.resolveBadge(
                conversationId = "c1",
                activeConversationId = "c2",
                generatingConversationId = null,
                unreadConversationIds = emptySet(),
                needsActionConversationIds = emptySet(),
                hasDraft = true,
            ),
        )

        val convs = listOf(
            ConversationSummary(id = "c1", title = "Chat 1", createdAtMs = 100L, updatedAtMs = 300L),
            ConversationSummary(id = "c2", title = "Chat 2", createdAtMs = 100L, updatedAtMs = 200L),
            ConversationSummary(id = "c3", title = "Chat 3", createdAtMs = 100L, updatedAtMs = 100L),
        )
        assertFalse(
            "Everyday drawer with zero active/unread/pending chats must hide filter chips",
            DrawerStatusBadgeResolver.shouldShowFilterChips(convs, null, emptySet(), emptySet()),
        )
        assertTrue(
            DrawerStatusBadgeResolver.shouldShowFilterChips(convs, "c1", emptySet(), emptySet()),
        )
        assertEquals(
            listOf("c1", "c2"),
            DrawerStatusBadgeResolver.filterConversations(convs, DrawerFilterMode.ACTIVE, "c1", setOf("c2"), setOf("c3")).map { it.id },
        )
        assertEquals(
            listOf("c3"),
            DrawerStatusBadgeResolver.filterConversations(convs, DrawerFilterMode.NEEDS_ACTION, "c1", setOf("c2"), setOf("c3")).map { it.id },
        )

        // Background stream survival policy: keep for non-incognito switch, never keep for Incognito!
        assertTrue(DrawerStatusBadgeResolver.shouldKeepBackgroundStreamOnSwitch(isGenerating = true, isIncognito = false, currentConversationId = "c1", targetConversationId = "c2"))
        assertFalse(DrawerStatusBadgeResolver.shouldKeepBackgroundStreamOnSwitch(isGenerating = true, isIncognito = true, currentConversationId = "c1", targetConversationId = "c2"))
        assertFalse(DrawerStatusBadgeResolver.shouldKeepBackgroundStreamOnSwitch(isGenerating = true, isIncognito = false, currentConversationId = "c1", targetConversationId = "c1"))
        assertTrue(DrawerStatusBadgeResolver.shouldPersistBackgroundCompletion(sameActiveChat = false, isIncognitoTurn = false, conversationId = "c1", isCurrentTurn = true))
        assertFalse(DrawerStatusBadgeResolver.shouldPersistBackgroundCompletion(sameActiveChat = false, isIncognitoTurn = true, conversationId = "c1", isCurrentTurn = true))
    }

    // =========================================================================
    // UX #6 — Non-Blocking Contextual Approval Sheet + Session Auto-Approve Chip
    // =========================================================================

    @Test
    fun ux6_sessionAutoApproveReducerAndNonBlockingApprovalCardsWithTapjackingGuard() {
        var grants = SessionAutoApproveReducer.recordGrant(emptyList(), "srv1", "Desktop", "read_file")
        grants = SessionAutoApproveReducer.recordGrant(grants, "srv1", "Desktop", "READ_FILE") // case-insensitive dedupe
        assertEquals(1, grants.size)
        assertEquals("Auto-approving (session)", SessionAutoApproveReducer.formatChipLabel(grants, isArabic = false))
        assertEquals("موافقة تلقائية (للجلسة)", SessionAutoApproveReducer.formatChipLabel(grants, isArabic = true))

        grants = SessionAutoApproveReducer.recordGrant(grants, "srv1", "Desktop", "list_dir")
        assertEquals(2, grants.size)
        assertEquals("Auto-approving (session · 2)", SessionAutoApproveReducer.formatChipLabel(grants, isArabic = false))
        val arMulti = SessionAutoApproveReducer.formatChipLabel(grants, isArabic = true)
        assertTrue(arMulti.contains("${BIDI_LRI}2${BIDI_PDI}"))
        assertTrue(hasBalancedBidiIsolates(arMulti))

        assertTrue(SessionAutoApproveReducer.revokeAll().isEmpty())

        // Source-level verification: non-blocking contextual cards + refcounted ScopedTapjackingGuard + real revoke
        val mcpSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/McpServersSection.kt").readText()
        assertTrue(mcpSrc.contains("fun McpToolApprovalBottomCard("))
        assertTrue(mcpSrc.contains("fun McpElicitationBottomCard("))
        assertTrue(mcpSrc.contains("ScopedTapjackingGuard()"))
        assertFalse("McpServersSection must not permanently leak filterTouchesWhenObscured via SideEffect", mcpSrc.contains("hostView.filterTouchesWhenObscured = true"))
        assertTrue(mcpSrc.contains("rememberSaveable(request.requestId)"))

        val panelSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/MultiAgentPanel.kt").readText()
        assertTrue(panelSrc.contains("fun AgentWebActionApprovalBottomCard("))
        assertTrue(panelSrc.contains("ScopedTapjackingGuard()"))
        assertFalse("MultiAgentPanel bottom card must not permanently leak filterTouchesWhenObscured via SideEffect", panelSrc.contains("hostView.filterTouchesWhenObscured = true"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("McpToolApprovalBottomCard("))
        assertTrue(chatSrc.contains("McpElicitationBottomCard("))
        assertTrue(chatSrc.contains("AgentWebActionApprovalBottomCard("))
        assertTrue(chatSrc.contains("SessionAutoApproveChip("))

        val vmSrc = ViewModelTestSourceHelper.readCombinedViewModelSourceFromCwd()
        assertTrue(vmSrc.contains("fun revokeSessionAutoApprove()"))
        assertTrue(vmSrc.contains("mcpServerStore.clearAlwaysAllowedTools("))
    }

    // =========================================================================
    // Round-2 Regression Tests: [P1-1] A->B->A Reattach & WakeLock/Checkpoint Safety,
    // [P1-2] Incognito/NewChat Background Stream Abort, [P1-3] Refcounted Tapjacking Guard
    // =========================================================================

    @Test
    fun round2_p1_1_backgroundStreamReattachProtectsInFlightRowAndPreventsContextLeakage() {
        // 1. A -> B -> A and A -> A preserve non-incognito background stream; leaving Incognito never preserves
        assertTrue(
            DrawerStatusBadgeResolver.shouldPreserveBackgroundStreamOnSelect(
                isGenerating = true,
                generatingConversationId = "A",
                isIncognito = false,
                currentConversationId = "A",
                targetConversationId = "B",
            ),
        )
        assertTrue(
            "Re-entering generating Chat A from non-generating Chat B must preserve active stream state",
            DrawerStatusBadgeResolver.shouldPreserveBackgroundStreamOnSelect(
                isGenerating = false,
                generatingConversationId = "A",
                isIncognito = false,
                currentConversationId = "B",
                targetConversationId = "A",
            ),
        )
        assertTrue(
            "Re-tapping active generating Chat A must preserve stream state",
            DrawerStatusBadgeResolver.shouldPreserveBackgroundStreamOnSelect(
                isGenerating = true,
                generatingConversationId = "A",
                isIncognito = false,
                currentConversationId = "A",
                targetConversationId = "A",
            ),
        )
        assertFalse(
            "Leaving Incognito chat must strictly abort RAM-only stream",
            DrawerStatusBadgeResolver.shouldPreserveBackgroundStreamOnSelect(
                isGenerating = true,
                generatingConversationId = "A",
                isIncognito = true,
                currentConversationId = "A",
                targetConversationId = "B",
            ),
        )

        // 2. sanitizeLoadedMessages protects in-flight empty assistant row from orphan deletion while deleting real stale orphans
        val userMsg = ChatMessage(id = "u1", seq = 0, role = "user", content = "Hello")
        val staleOrphan = ChatMessage(id = "stale_ghost", seq = 1, role = "assistant", content = "", interrupted = true)
        val inFlightEmpty = ChatMessage(id = "live_a1", seq = 2, role = "assistant", content = "", interrupted = true)
        val (kept, removed) = HarmonyViewModel.sanitizeLoadedMessages(
            messages = listOf(userMsg, staleOrphan, inFlightEmpty),
            protectedInFlightMessageId = "live_a1",
        )
        assertEquals(listOf("u1", "live_a1"), kept.map { it.id })
        assertEquals(listOf("stale_ghost"), removed)

        // 3. Reattach reconciles in-flight live tokens when SQLite row exists OR when not yet checkpointed
        val reconciledMissing = DrawerStatusBadgeResolver.reconcileReattachedStreamingMessage(
            loadedMessages = listOf(userMsg),
            inFlightMessageId = "live_a1",
            inFlightSeq = 1,
            liveContent = "Streaming partial answer",
            liveReasoning = "Checking details",
            liveThinkingMs = 1_200L,
            liveHasAnswerStarted = true,
            liveLoopStopped = false,
            liveToolCalls = emptyList(),
            liveTtftMs = 340L,
        )
        assertEquals(2, reconciledMissing.size)
        assertEquals("live_a1", reconciledMissing.last().id)
        assertEquals("Streaming partial answer", reconciledMissing.last().content)
        assertEquals(1, reconciledMissing.last().seq)

        val reconciledExisting = DrawerStatusBadgeResolver.reconcileReattachedStreamingMessage(
            loadedMessages = listOf(userMsg, inFlightEmpty),
            inFlightMessageId = "live_a1",
            inFlightSeq = 2,
            liveContent = "Updated partial",
            liveReasoning = "",
            liveThinkingMs = 900L,
            liveHasAnswerStarted = true,
            liveLoopStopped = false,
            liveToolCalls = emptyList(),
            liveTtftMs = 200L,
        )
        assertEquals(2, reconciledExisting.size)
        assertEquals("Updated partial", reconciledExisting.last().content)

        // 4. upsertFinalizedAssistantMessage appends when missing and updates in place when present
        val completed = ChatMessage(id = "live_a1", seq = 1, role = "assistant", content = "Final reply", interrupted = false)
        assertEquals(
            listOf("u1", "live_a1"),
            DrawerStatusBadgeResolver.upsertFinalizedAssistantMessage(listOf(userMsg), completed).map { it.id },
        )
        val updatedInPlace = DrawerStatusBadgeResolver.upsertFinalizedAssistantMessage(reconciledMissing, completed)
        assertEquals(2, updatedInPlace.size)
        assertEquals("Final reply", updatedInPlace.last().content)

        // 5. Source-level invariants for [P1-1] & [P1-2] in HarmonyViewModel
        val vmSrc = ViewModelTestSourceHelper.readCombinedViewModelSourceFromCwd()
        assertTrue(vmSrc.contains("protectedInFlightMessageId = inFlightMsgIdForConv"))
        assertTrue(vmSrc.contains("DrawerStatusBadgeResolver.reconcileReattachedStreamingMessage("))
        assertTrue(vmSrc.contains("DrawerStatusBadgeResolver.upsertFinalizedAssistantMessage("))
        assertTrue(Regex("""if \(isViewingThisTurn\) \{\s+_streamingContextUsedTokens\.value = used""").containsMatchIn(vmSrc))
        assertTrue(Regex("""HarmonyStreamKeepAliveService\.withTeardownWakeLockGrace\(appContext\) \{\s+checkpointCoordinator\.runFinalWrite \{""").containsMatchIn(vmSrc))

        val toggleSection = vmSrc.substringAfter("fun toggleIncognitoChat()").substringBefore("fun addManualMemory(")
        assertTrue(
            "toggleIncognitoChat must abort any background generatingConversationId too",
            toggleSection.contains("if (_ui.value.isGenerating || _ui.value.generatingConversationId != null) abortGeneration()"),
        )
        assertTrue(toggleSection.contains("clearActiveStreamingState()"))
        assertTrue(toggleSection.contains("generatingConversationId = null"))

        val newChatSection = vmSrc.substringAfter("fun newChat()").substringBefore("fun clearChat()")
        assertTrue(
            "newChat must abort any background generatingConversationId before clearing streaming state",
            newChatSection.contains("if (_ui.value.isGenerating || _ui.value.generatingConversationId != null) abortGeneration()"),
        )
        assertTrue(newChatSection.contains("generatingConversationId = null"))
    }

    @Test
    fun round2_p1_3_scopedTapjackingGuardRefcountsAndRestoresHostViewOnDispose() {
        // Case 1: Host view initially false -> single card acquire/release restores false
        var hostFlag = false
        val ctrl = ScopedTapjackingGuardController()
        ctrl.acquire(readCurrent = { hostFlag }, writeValue = { hostFlag = it })
        assertTrue(hostFlag)
        assertEquals(1, ctrl.currentActiveCount())
        ctrl.release { hostFlag = it }
        assertFalse("Host view filterTouchesWhenObscured must restore to false on dispose", hostFlag)
        assertEquals(0, ctrl.currentActiveCount())

        // Case 2: Overlapping approval cards (0 -> 1 -> 2 -> 1 -> 0) keep true until last card disposes
        ctrl.acquire(readCurrent = { hostFlag }, writeValue = { hostFlag = it })
        ctrl.acquire(readCurrent = { hostFlag }, writeValue = { hostFlag = it })
        assertTrue(hostFlag)
        assertEquals(2, ctrl.currentActiveCount())
        ctrl.release { hostFlag = it }
        assertTrue("Guard must remain active while second card is still visible", hostFlag)
        assertEquals(1, ctrl.currentActiveCount())
        ctrl.release { hostFlag = it }
        assertFalse("Guard must restore original false once last card disposes", hostFlag)
        assertEquals(0, ctrl.currentActiveCount())

        // Case 3: Redundant extra release is a safe no-op
        ctrl.release { hostFlag = it }
        assertFalse(hostFlag)
        assertEquals(0, ctrl.currentActiveCount())

        // Case 4: Host view already true before card appeared stays true after dispose
        hostFlag = true
        ctrl.acquire(readCurrent = { hostFlag }, writeValue = { hostFlag = it })
        assertTrue(hostFlag)
        ctrl.release { hostFlag = it }
        assertTrue("Host view originally true must remain true after dispose", hostFlag)

        // Source-level verification: PocketAgentUxComponents uses DisposableEffect + WeakHashMap
        val compSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/PocketAgentUxComponents.kt").readText()
        assertTrue(compSrc.contains("internal fun ScopedTapjackingGuard("))
        assertTrue(compSrc.contains("DisposableEffect(hostView)"))
        assertTrue(compSrc.contains("WeakHashMap<View, ScopedTapjackingGuardController>"))
    }

    // =========================================================================
    // UX #7 — >3-Line Draft Sheet + Quote-to-Composer + Ambient Context Arc
    // =========================================================================

    @Test
    fun ux7_draftExpandThresholdQuoteFormatterAndAmbientContextArcSpec() {
        assertFalse(ComposerDraftMetrics.shouldShowExpandButton("", visualLineCount = 1))
        assertFalse(ComposerDraftMetrics.shouldShowExpandButton("Line 1\nLine 2\nLine 3", visualLineCount = 3))
        assertTrue(ComposerDraftMetrics.shouldShowExpandButton("Line 1\nLine 2\nLine 3\nLine 4", visualLineCount = 4))
        assertTrue(ComposerDraftMetrics.shouldShowExpandButton("Short text wrapped visually", visualLineCount = 4))

        assertNull(QuoteComposerFormatter.buildQuoteDraft("m1", "assistant", "   "))
        val draft = QuoteComposerFormatter.buildQuoteDraft(
            messageId = "m1",
            authorRole = "assistant",
            rawContent = "**Key takeaway**:\nLine two of reply.",
        )!!
        assertEquals("m1", draft.messageId)
        assertFalse(draft.previewText.contains("**"))
        val composed = QuoteComposerFormatter.composePromptWithQuote(draft, "Can you expand on line two?")
        assertEquals("> **Key takeaway**:\n> Line two of reply.\n\nCan you expand on line two?", composed)

        // Ambient context arc: hidden < 50%, normal 50-84%, warning 85-94%, critical >= 95%
        val low = ContextFillArcSpec.compute(usedTokens = 10_000, maxTokens = 32_768)
        assertEquals(ContextFillArcTier.HIDDEN, low.tier)
        assertFalse(low.isVisible)
        assertEquals(0f, low.sweepDegrees, 0.001f)

        val mid = ContextFillArcSpec.compute(usedTokens = 20_000, maxTokens = 32_768)
        assertEquals(ContextFillArcTier.NORMAL, mid.tier)
        assertTrue(mid.isVisible)
        assertTrue(mid.sweepDegrees in 180f..270f)

        val warn = ContextFillArcSpec.compute(usedTokens = 29_000, maxTokens = 32_768)
        assertEquals(ContextFillArcTier.WARNING, warn.tier)

        val crit = ContextFillArcSpec.compute(usedTokens = 32_000, maxTokens = 32_768)
        assertEquals(ContextFillArcTier.CRITICAL, crit.tier)
        assertTrue(crit.sweepDegrees <= 360f)

        val zeroSafe = ContextFillArcSpec.compute(usedTokens = 500, maxTokens = 0)
        assertFalse(zeroSafe.isVisible)
    }

    // =========================================================================
    // UX #8 — Priority Top Banner + DevOps Bilingual Search + WCAG-AA Diff Tinting
    // =========================================================================

    @Test
    fun ux8_priorityBannerOrderingDevOpsBilingualSearchAndWcagAaUnifiedDiffTinting() {
        // 8A: Priority-collapsed top banner ordering
        val resEmpty = TopBannerPriorityResolver.resolve(emptyList())
        assertNull(resEmpty.primary)
        assertEquals(0, resEmpty.overflowCount)

        val resStacked = TopBannerPriorityResolver.resolve(
            listOf(
                TopBannerEntry(TopBannerKind.INCOGNITO_ACTIVE, "Temp chat"),
                TopBannerEntry(TopBannerKind.CONTEXT_WARNING, "Long chat"),
                TopBannerEntry(TopBannerKind.MULTI_AGENT_ACTIVE, "2 active agents"),
                TopBannerEntry(TopBannerKind.SILICON_SANITY, "Silicon alert"),
            ),
        )
        assertEquals(TopBannerKind.MULTI_AGENT_ACTIVE, resStacked.primary?.kind)
        assertEquals(3, resStacked.overflowCount)
        assertEquals(
            listOf(TopBannerKind.SILICON_SANITY, TopBannerKind.CONTEXT_WARNING, TopBannerKind.INCOGNITO_ACTIVE),
            resStacked.overflow.map { it.kind },
        )

        val resInspecting = TopBannerPriorityResolver.resolve(
            listOf(
                TopBannerEntry(TopBannerKind.INCOGNITO_ACTIVE, "Temp chat"),
                TopBannerEntry(TopBannerKind.CONTEXT_WARNING, "Long chat"),
            ),
            selectedKind = TopBannerKind.INCOGNITO_ACTIVE,
        )
        assertEquals(TopBannerKind.INCOGNITO_ACTIVE, resInspecting.primary?.kind)
        assertEquals(1, resInspecting.overflowCount)

        // 8B: Bilingual EN + AR DevOps search filter across consolidated 5 v5.0 sections
        assertEquals(5, DevOpsSectionId.entries.size)
        assertEquals(DevOpsSectionId.entries.toSet(), DevOpsSearchRegistry.matchingSections(""))
        assertTrue(DevOpsSectionId.ENGINE_AND_DISPLAY in DevOpsSearchRegistry.matchingSections("tashkeel"))
        assertTrue(DevOpsSectionId.ENGINE_AND_DISPLAY in DevOpsSearchRegistry.matchingSections("تَشكِيل"))
        assertTrue(DevOpsSectionId.PERSONALIZATION_AND_MEMORY in DevOpsSearchRegistry.matchingSections("الذاكره"))
        assertTrue(DevOpsSectionId.TOOLS_AND_INTEGRATIONS in DevOpsSearchRegistry.matchingSections("mcp"))
        assertTrue(DevOpsSectionId.TOOLS_AND_INTEGRATIONS in DevOpsSearchRegistry.matchingSections("منفذ"))
        assertTrue(DevOpsSectionId.PRIVACY_AND_DIAGNOSTICS in DevOpsSearchRegistry.matchingSections("تشخيص"))
        assertTrue(DevOpsSectionId.ENGINE_AND_DISPLAY in DevOpsSearchRegistry.matchingSections("npu"))
        assertTrue(DevOpsSectionId.ENGINE_AND_DISPLAY in DevOpsSearchRegistry.matchingSections("swift"))
        assertTrue(DevOpsSearchRegistry.matchingSections("zz_nonexistent_token_999").isEmpty())

        // 8C: Unified-diff classifier + stats + mathematical WCAG 2.2 AA contrast (>= 4.5:1)
        val sampleDiff = """
            --- a/ChatScreen.kt
            +++ b/ChatScreen.kt
            @@ -10,4 +10,5 @@
             val unchanged = true
            -val oldMode = "legacy"
            +val newMode = "clean"
            +val extra = 1
        """.trimIndent()
        assertTrue(DiffBlockClassifier.isDiffBlock("diff", sampleDiff))
        assertTrue(DiffBlockClassifier.isDiffBlock("patch", sampleDiff))
        assertTrue("Headerless unified diff heuristic must detect @@ hunk", DiffBlockClassifier.isDiffBlock("", sampleDiff))
        assertFalse("Explicit non-diff language must not trigger diff tinting", DiffBlockClassifier.isDiffBlock("kotlin", sampleDiff))
        assertFalse("Oversized diffs (> 20k chars) must bypass per-line tinting for 120 Hz speed", DiffBlockClassifier.isDiffBlock("diff", "+a\n".repeat(10_000)))

        assertEquals(DiffLineKind.FILE_HEADER, DiffBlockClassifier.classifyLine("--- a/ChatScreen.kt"))
        assertEquals(DiffLineKind.FILE_HEADER, DiffBlockClassifier.classifyLine("+++ b/ChatScreen.kt"))
        assertEquals(DiffLineKind.HUNK_HEADER, DiffBlockClassifier.classifyLine("@@ -10,4 +10,5 @@"))
        assertEquals(DiffLineKind.ADDED, DiffBlockClassifier.classifyLine("+val newMode = \"clean\""))
        assertEquals(DiffLineKind.REMOVED, DiffBlockClassifier.classifyLine("-val oldMode = \"legacy\""))
        assertEquals(DiffLineKind.CONTEXT, DiffBlockClassifier.classifyLine(" val unchanged = true"))
        assertEquals(2 to 1, DiffBlockClassifier.computeDiffStats(sampleDiff))

        // Mathematical WCAG 2.1/2.2 AA (>= 4.5:1) verification in BOTH Dark and Light themes!
        for (isDark in listOf(true, false)) {
            val codeBg = if (isDark) Color(0xFF060608) else Color(0xFFF1F5F9)
            for (kind in DiffLineKind.entries) {
                val pair = DiffBlockClassifier.colorsFor(kind, isDark = isDark)
                val effectiveBg = if (pair.background == Color.Transparent) codeBg else pair.background
                val ratio = contrastRatio(pair.foreground, effectiveBg)
                assertTrue(
                    "Diff tint $kind (isDark=$isDark) contrast must be >= 4.5:1 (was $ratio)",
                    ratio >= 4.5,
                )
            }
        }
        // Sanity check Light/Dark core palettes remain untouched & compliant
        assertTrue(contrastRatio(LightPalette.primary, LightPalette.surface) >= 4.5)
        assertTrue(contrastRatio(AmoledDarkPalette.onSurface, AmoledDarkPalette.background) >= 4.5)
    }

    // =========================================================================
    // Strict Guardrails: 5-Item Consumer Settings, 3-Option Catalog, Bilingual AR/EN & Clean-Room
    // =========================================================================

    @Test
    fun strictGuardrails_fiveItemSettingsThreePackCatalogBilingualStringsAndCleanRoomPreserved() {
        // 1. 5-Item Consumer Settings strictly preserved AND DevOps search strictly absent from normal Settings
        assertEquals(5, SettingsSurfaceSpec.NORMAL_USER_SECTION_COUNT)
        assertEquals(
            listOf(
                NormalSettingsSection.AI_MODELS,
                NormalSettingsSection.LANGUAGE,
                NormalSettingsSection.APPEARANCE,
                NormalSettingsSection.ABOUT_AND_STORAGE,
                NormalSettingsSection.DEVELOPER_OPTIONS,
            ),
            SettingsSurfaceSpec.NORMAL_USER_SECTIONS,
        )
        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val normalStart = settingsSrc.indexOf("fun ApiIntegrationsScreen(")
        val devStart = settingsSrc.indexOf("fun DeveloperOptionsScreen(")
        val normalBody = settingsSrc.substring(normalStart, devStart)
        val devBody = settingsSrc.substring(devStart)
        assertFalse("Normal 5-Item Settings must NEVER include DevOps search bar", normalBody.contains("devSearchQuery"))
        assertFalse("Normal 5-Item Settings must NEVER reference DevOpsSearchRegistry", normalBody.contains("DevOpsSearchRegistry"))
        assertTrue("DeveloperOptionsScreen must wire DevOpsSearchRegistry", devBody.contains("DevOpsSearchRegistry.matchingSections("))

        // 2. 3-Option Model Catalog strictly preserved
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)

        // 3. Complete bilingual EN/AR parity + Arabic script + balanced BiDi isolates on all new copy
        val pairs = listOf(
            EnglishStrings.sendNextLabel to ArabicStrings.sendNextLabel,
            EnglishStrings.steerNowLabel to ArabicStrings.steerNowLabel,
            EnglishStrings.queuedPromptsHeader to ArabicStrings.queuedPromptsHeader,
            EnglishStrings.editQueuedDesc to ArabicStrings.editQueuedDesc,
            EnglishStrings.removeQueuedDesc to ArabicStrings.removeQueuedDesc,
            EnglishStrings.quoteMessageDesc to ArabicStrings.quoteMessageDesc,
            EnglishStrings.quotingAssistantLabel to ArabicStrings.quotingAssistantLabel,
            EnglishStrings.quotingUserLabel to ArabicStrings.quotingUserLabel,
            EnglishStrings.removeQuoteDesc to ArabicStrings.removeQuoteDesc,
            EnglishStrings.expandDraftDesc to ArabicStrings.expandDraftDesc,
            EnglishStrings.fullScreenDraftTitle to ArabicStrings.fullScreenDraftTitle,
            EnglishStrings.fullScreenDraftDoneBtn to ArabicStrings.fullScreenDraftDoneBtn,
            EnglishStrings.draftLineAndCharCount(5, 240) to ArabicStrings.draftLineAndCharCount(5, 240),
            EnglishStrings.drawerBadgeGenerating to ArabicStrings.drawerBadgeGenerating,
            EnglishStrings.drawerBadgeUnread to ArabicStrings.drawerBadgeUnread,
            EnglishStrings.drawerBadgeNeedsAction to ArabicStrings.drawerBadgeNeedsAction,
            EnglishStrings.drawerBadgeDraft to ArabicStrings.drawerBadgeDraft,
            EnglishStrings.drawerFilterAll to ArabicStrings.drawerFilterAll,
            EnglishStrings.drawerFilterActive to ArabicStrings.drawerFilterActive,
            EnglishStrings.drawerFilterNeedsAction to ArabicStrings.drawerFilterNeedsAction,
            EnglishStrings.backgroundStreamContinuingToast to ArabicStrings.backgroundStreamContinuingToast,
            EnglishStrings.autoApprovingRevokedToast to ArabicStrings.autoApprovingRevokedToast,
            EnglishStrings.revokeAutoApproveDesc to ArabicStrings.revokeAutoApproveDesc,
            EnglishStrings.failureDetailsShowLabel to ArabicStrings.failureDetailsShowLabel,
            EnglishStrings.failureDetailsHideLabel to ArabicStrings.failureDetailsHideLabel,
            EnglishStrings.bannerOverflowPillDesc(2) to ArabicStrings.bannerOverflowPillDesc(2),
            EnglishStrings.devOpsSearchPlaceholder to ArabicStrings.devOpsSearchPlaceholder,
            EnglishStrings.devOpsSearchClearDesc to ArabicStrings.devOpsSearchClearDesc,
            EnglishStrings.devOpsSearchEmptyTitle to ArabicStrings.devOpsSearchEmptyTitle,
            EnglishStrings.devOpsSearchResetBtn to ArabicStrings.devOpsSearchResetBtn,
            EnglishStrings.contextUsagePercentDesc(88) to ArabicStrings.contextUsagePercentDesc(88),
            EnglishStrings.streamingNewOutputDesc to ArabicStrings.streamingNewOutputDesc,
            EnglishStrings.turnProcessReasoningSection to ArabicStrings.turnProcessReasoningSection,
            EnglishStrings.turnProcessStepsSection to ArabicStrings.turnProcessStepsSection,
            EnglishStrings.turnProcessToolsSection to ArabicStrings.turnProcessToolsSection,
        )
        for ((en, ar) in pairs) {
            assertTrue("EN copy must be non-blank", en.isNotBlank())
            assertTrue("AR copy must contain Arabic script (got '$ar')", containsArabicScript(ar))
            assertNotEquals("AR copy must differ from EN ('$en')", en, ar)
            assertTrue("AR copy must have balanced BiDi isolates: '$ar'", hasBalancedBidiIsolates(ar))
        }
        assertTrue(hasBalancedBidiIsolates(ArabicStrings.bannerOverflowPillLabel(3)))
        assertEquals("+3", EnglishStrings.bannerOverflowPillLabel(3))

        // 4. Clean-room AGPL-3.0 firewall check on newly authored production UI files
        val ownedFiles = listOf(
            "src/main/java/com/harmony/qwen4/ui/PocketAgentUxSupport.kt",
            "src/main/java/com/harmony/qwen4/ui/PocketAgentUxComponents.kt",
        )
        for (rel in ownedFiles) {
            val content = resolveAppFile(rel).readText()
            assertTrue("$rel must carry Apache-2.0 SPDX header", content.startsWith("// SPDX-License-Identifier: Apache-2.0"))
            assertFalse("$rel must never reference AGPL or dsh-go", content.contains("dsh-go", ignoreCase = true))
            assertFalse("$rel must never reference dsh-ui", content.contains("dsh-ui", ignoreCase = true))
            assertFalse("$rel must never reference AGPL", content.contains("AGPL", ignoreCase = true))
        }
    }
}
