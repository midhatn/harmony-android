// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.app.ApplicationExitInfo
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.StoredMessage
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.EngineRebindPolicy
import com.harmony.qwen4.engine.LmkdExitEvent
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.models.ModelDownloadWorker
import com.harmony.qwen4.models.ModelTransferJobService
import com.harmony.qwen4.models.ResumableHttpDownloader
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ChatFeedItem
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.MarkdownBlockWindowing
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.StreamingContextTokenTracker
import com.harmony.qwen4.ui.buildChatFeedItems
import com.harmony.qwen4.ui.contextWindowTrimmedBanner
import com.harmony.qwen4.ui.continueActionLabel
import com.harmony.qwen4.ui.engineDisconnectedRetryBanner
import com.harmony.qwen4.ui.engineReconnectingBanner
import com.harmony.qwen4.ui.interruptedEmptyLabel
import com.harmony.qwen4.ui.interruptedResponseLabel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.StringReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class V41ChaosHighCtxHardeningUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("..", "app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. [P0-1] Strict Prompt-Window Sliding / Compaction Against maxContext ----

    @Test
    fun p0_1_promptWindowStrictlyBounds128kThreadInside32kMaxContext() {
        val turns = buildList {
            for (i in 0 until 48) {
                val role = if (i % 2 == 0) "user" else "assistant"
                val body = buildString {
                    append("Section $i: ")
                    repeat(65) { j ->
                        append("Quantum telemetry packet $i-$j with Arabic مرحباً بالعالم العربي لاختبار السياق الطويل. ")
                    }
                }
                add(ConversationCompactor.CompactableMessage(seq = i, role = role, content = body))
            }
            add(ConversationCompactor.CompactableMessage(seq = 48, role = "user", content = "FINAL_USER_QUESTION_48"))
        }

        val unbounded = ConversationCompactor.buildCompactedWireMessages(
            allMessages = turns,
            compactedSummary = "",
            compactedUpToSeq = -1,
            rsiDirective = "System directive: be concise and accurate.",
        )
        val unboundedTokens = ConversationCompactor.estimateWireMessagesTokens(unbounded)
        assertTrue("Expected > 60K unbounded tokens for 48-turn 128K thread, got $unboundedTokens", unboundedTokens > 60_000)

        val maxCtx = 32_768
        val maxPromptBudget = ConversationCompactor.computeMaxPromptTokens(maxCtx)
        assertEquals(30_720, maxPromptBudget)

        val bounded = ConversationCompactor.buildBoundedWireMessages(
            allMessages = turns,
            compactedSummary = "",
            compactedUpToSeq = -1,
            rsiDirective = "System directive: be concise and accurate.",
            maxContextTokens = maxCtx,
        )
        assertTrue("128K thread MUST be trimmed for 32K maxContext", bounded.wasTrimmed)
        assertTrue("Expected older turns dropped", bounded.droppedTurns > 0)
        assertTrue(
            "Bounded prompt (${bounded.estimatedPromptTokens}) must never exceed $maxPromptBudget",
            bounded.estimatedPromptTokens <= maxPromptBudget,
        )
        assertEquals("system", bounded.messages.first().role)
        assertTrue(bounded.messages.first().content.contains("System directive"))
        assertEquals("user", bounded.messages[1].role)
        assertEquals("FINAL_USER_QUESTION_48", bounded.messages.last().content)

        // Post-enrichment tool prompt injection must ALSO remain strictly <= maxPromptBudget
        val withHugeToolPrompt = bounded.messages.toMutableList().apply {
            val sys = first()
            set(0, sys.copy(content = sys.content + "\n\n" + "TOOL_SCHEMA_PARAM ".repeat(1500)))
        }
        val reBounded = ConversationCompactor.enforcePromptWindowOnWireMessages(
            wireMessages = withHugeToolPrompt,
            maxContextTokens = maxCtx,
        )
        assertTrue(
            "Post-tool re-bounded prompt (${reBounded.estimatedPromptTokens}) must stay <= $maxPromptBudget",
            reBounded.estimatedPromptTokens <= maxPromptBudget,
        )
        assertEquals("FINAL_USER_QUESTION_48", reBounded.messages.last().content)

        // Single giant latest user turn (> 8K) into 8K context gets head/tail sliced cleanly
        val giantTurn = listOf(
            WireChatMessage(role = "system", content = "System base."),
            WireChatMessage(role = "user", content = "HEAD_ANCHOR " + "word ".repeat(30_000) + " TAIL_ANCHOR"),
        )
        val fit8k = ConversationCompactor.enforcePromptWindowOnWireMessages(giantTurn, maxContextTokens = 8_192)
        val max8k = ConversationCompactor.computeMaxPromptTokens(8_192)
        assertTrue("Giant single turn must fit <= $max8k, got ${fit8k.estimatedPromptTokens}", fit8k.estimatedPromptTokens <= max8k)
        assertTrue(fit8k.messages.last().content.contains("HEAD_ANCHOR"))
        assertTrue(fit8k.messages.last().content.contains("TAIL_ANCHOR"))
        assertTrue(fit8k.messages.last().content.contains("truncated to fit context window"))

        // Bilingual trimmed banner copy verified
        assertTrue(EnglishStrings.contextWindowTrimmedBanner("32K", 14).contains("32K"))
        assertTrue(ArabicStrings.contextWindowTrimmedBanner("32K", 14).contains("32K"))
    }

    // ---- 2. [P0-2] Pagination Split-Brain Elimination ----

    @Test
    fun p0_2_fullConversationTokenCountAndPromptWindowBypass60TurnPaginationSplitBrain() {
        assertTrue("DB_VERSION must be >= 9 for est_tokens & interrupted", ChatHistoryStore.DB_VERSION >= 9)

        val all120 = List(120) { idx ->
            StoredMessage(
                id = "m_$idx",
                convId = "conv_120",
                seq = idx,
                role = if (idx % 2 == 0) "user" else "assistant",
                content = "Turn $idx payload " + "data ".repeat(800),
            )
        }
        val window60 = all120.takeLast(ChatHistoryStore.DEFAULT_PAGE_SIZE)
        val fullTokens = ChatHistoryStore.computeStoredMessagesTokenCount(all120)
        val windowTokens = ChatHistoryStore.computeStoredMessagesTokenCount(window60)
        assertTrue("Full 120-turn count ($fullTokens) must be ~2x 60-turn window ($windowTokens)", fullTokens > windowTokens * 1.8)

        // StreamingContextTokenTracker with priorTokensOverride preserves true full-conversation count
        val tracker = StreamingContextTokenTracker.fromConversation(
            messages = window60.map { ChatMessage(id = it.id, seq = it.seq, role = it.role, content = it.content) },
            streamingMessageId = "stream_120",
            compactedSummary = "",
            compactedUpToSeq = -1,
            priorTokensOverride = fullTokens,
        )
        val liveEst = tracker.estimateTotal("New streaming tokens arriving.", "")
        assertTrue("Live streaming ContextMeter ($liveEst) must stay >= full 120-turn total ($fullTokens)", liveEst >= fullTokens)

        // Verify ChatHistoryStore & HarmonyViewModel wiring for full token count + SQLite prompt window
        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("est_tokens INTEGER NOT NULL DEFAULT 0"))
        assertTrue(storeSrc.contains("interrupted INTEGER NOT NULL DEFAULT 0"))
        assertTrue(storeSrc.contains("if (oldVersion < 9)"))
        assertTrue(storeSrc.contains("fun computeConversationTokenCount("))
        assertTrue(storeSrc.contains("fun loadPromptWindowMessages("))
        assertTrue(storeSrc.contains("val fullContextTokens: Int = -1"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("historyStore.loadPromptWindowMessages("))
        assertTrue(vmSrc.contains("window.fullContextTokens"))
        assertTrue(vmSrc.contains("priorTokensOverride = priorTokensOverride"))
        assertTrue(vmSrc.contains("ConversationCompactor.buildBoundedWireMessages("))
        assertTrue(vmSrc.contains("ConversationCompactor.enforcePromptWindowOnWireMessages("))
    }

    // ---- 3. [P0-3] Non-Silent Corrupt-Row / DB Load Error Banner ----

    @Test
    fun p0_3_dbLoadErrorsAndCorruptRowsProduceNonSilentBilingualBanner() {
        assertEquals("", HarmonyViewModel.formatHistoryLoadErrorBanner(null, 0, isArabic = false))
        assertEquals("", HarmonyViewModel.formatHistoryLoadErrorBanner(null, 0, isArabic = true))

        val dbErr = RuntimeException("SQLiteDatabaseCorruptException: database disk image is malformed")
        val enErr = HarmonyViewModel.formatHistoryLoadErrorBanner(dbErr, 0, isArabic = false)
        val arErr = HarmonyViewModel.formatHistoryLoadErrorBanner(dbErr, 0, isArabic = true)
        assertTrue("EN banner must warn clearly: $enErr", enErr.contains("database error") && !enErr.contains("Exception:"))
        assertTrue("AR banner must warn clearly: $arErr", arErr.contains("قاعدة البيانات") && !arErr.contains("Exception:"))

        val enSkipped = HarmonyViewModel.formatHistoryLoadErrorBanner(null, 3, isArabic = false)
        val arSkipped = HarmonyViewModel.formatHistoryLoadErrorBanner(null, 3, isArabic = true)
        assertTrue(enSkipped.contains("3") && enSkipped.contains("damaged"))
        assertTrue(arSkipped.contains("3") && arSkipped.contains("تالفة"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("val historyLoadErrorBanner: String = \"\""))
        assertTrue(vmSrc.contains("fun dismissHistoryLoadErrorBanner()"))
        assertTrue(vmSrc.contains("formatHistoryLoadErrorBanner("))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("state.historyLoadErrorBanner.isNotBlank()"))
        assertTrue(chatSrc.contains("vm.dismissHistoryLoadErrorBanner()"))
    }

    // ---- 4. [P1-1] 128K Cold-Launch Block Pre-Parse, Flattening & Bottom Scroll Anchoring ----

    @Test
    fun p1_1_large128kMessagesPreparseOffMainFlattenInto4BlockSlicesAndAnchorBottom() {
        MarkdownParser.clearParsedCache()
        val largeAssistantBody = buildString {
            for (s in 0 until 20) {
                appendLine("### Heading $s — عنوان $s")
                appendLine()
                appendLine("Paragraph $s with **bold**, `inline_code`, and Arabic نص عربي متناسق للاختبار.")
                appendLine()
                appendLine("```kotlin\nval x$s = $s * 2\n```")
                appendLine()
            }
        }
        assertTrue(largeAssistantBody.length > MarkdownBlockWindowing.LAZY_FEED_FLATTEN_CHARS)
        assertNull(MarkdownParser.getCachedOrNull(largeAssistantBody))
        assertTrue(MarkdownBlockWindowing.shouldDeferParseOffMain(largeAssistantBody, isStreaming = false))

        // Off-Main preparseBatch populates cache so Main thread hits O(1) cache on Frame 1
        MarkdownParser.preparseBatch(listOf(largeAssistantBody))
        val cached = MarkdownParser.getCachedOrNull(largeAssistantBody)
        assertNotNull(cached)
        assertTrue("Expected > 20 Markdown blocks", cached!!.size > 20)
        assertFalse(MarkdownBlockWindowing.shouldDeferParseOffMain(largeAssistantBody, isStreaming = false))

        // Progressive cap bounds standalone unflattened messages on Frame 1
        assertEquals(
            MarkdownBlockWindowing.INITIAL_SYNC_BLOCKS_CAP,
            MarkdownBlockWindowing.computeVisibleBlockCount(totalBlocks = 60, revealedBlocks = 12, isStreaming = false),
        )
        assertEquals(
            60,
            MarkdownBlockWindowing.computeVisibleBlockCount(totalBlocks = 60, revealedBlocks = 12, isStreaming = true),
        )

        // Feed flattener splits pre-parsed large completed assistant turns into 4-block slices
        val msgs = listOf(
            ChatMessage(id = "u0", seq = 0, role = "user", content = "Ask 128K"),
            ChatMessage(id = "a1", seq = 1, role = "assistant", content = largeAssistantBody, reasoning = "Thought trace"),
            ChatMessage(id = "u2", seq = 2, role = "user", content = "Follow-up"),
            ChatMessage(id = "a3", seq = 3, role = "assistant", content = largeAssistantBody),
        )
        val feed = buildChatFeedItems(messages = msgs, isGenerating = true)
        val a1Slices = feed.filterIsInstance<ChatFeedItem.AssistantMarkdownSlice>().filter { it.msgId == "a1" }
        assertTrue("Completed huge assistant message must flatten into >= 5 slices, got ${a1Slices.size}", a1Slices.size >= 5)
        assertTrue("Every slice must contain <= 4 blocks", a1Slices.all { it.blocks.size <= MarkdownBlockWindowing.LAZY_FEED_BLOCKS_PER_SLICE })
        assertEquals(cached.size, a1Slices.sumOf { it.blocks.size })
        // Active streaming message a3 must stay a single FullMessage (never flattened mid-stream!)
        assertTrue(feed.none { it is ChatFeedItem.AssistantMarkdownSlice && it.msgId == "a3" })
        assertEquals("All feed keys must be unique", feed.size, feed.map { it.key }.toSet().size)

        // Verify ChatScreen cold-launch scroll anchoring keys on activeConversationId + hasMessages
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("LaunchedEffect(state.activeConversationId, hasMessages)"))
        assertTrue(chatSrc.contains("snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }"))
        assertTrue(chatSrc.contains("LaunchedEffect(lastMessageId)"))
        assertTrue(chatSrc.contains("MarkdownBlocksSliceBody("))
    }

    // ---- 5. [P1-2] Honest Mid-Stream SSE Interruption (Never Silent Done!) ----

    @Test
    fun p1_2_prematureSseEofAndTcpResetEmitInterruptedErrorInsteadOfDone() = runBlocking {
        assertTrue(HarmonyApiClient.hasFinishReason("""data: {"choices":[{"delta":{},"finish_reason":"stop"}]}"""))
        assertTrue(HarmonyApiClient.hasFinishReason("""data: {"choices":[{"delta":{},"finish_reason":"length"}]}"""))
        assertFalse(HarmonyApiClient.hasFinishReason("""data: {"choices":[{"delta":{"content":"hi"},"finish_reason":null}]}"""))
        assertFalse(HarmonyApiClient.hasFinishReason("data: [DONE]"))

        // Case A: Premature EOF after 4 chunks WITHOUT [DONE] or finish_reason -> interrupted Error, ZERO Done
        val truncatedSse = buildString {
            repeat(4) { i ->
                appendLine("""data: {"choices":[{"delta":{"content":"tok_$i "},"finish_reason":null}]}""")
            }
        }
        val truncEvents = mutableListOf<ChatStreamEvent>()
        HarmonyApiClient.readSseStream(BufferedReader(StringReader(truncatedSse)), port = 8080) { ev ->
            truncEvents += ev
        }
        assertEquals(4, truncEvents.filterIsInstance<ChatStreamEvent.ContentDelta>().size)
        assertTrue("Premature EOF must NEVER emit Done", truncEvents.none { it is ChatStreamEvent.Done })
        val errEv = truncEvents.last() as? ChatStreamEvent.Error
        assertNotNull("Premature EOF must emit Error", errEv)
        assertTrue("Premature EOF error must flag interrupted=true", errEv!!.interrupted)
        assertTrue("Mid-stream failure must stay dispatched=true (no blind replay)", errEv.dispatched)

        // Case B: Clean stream ending with finish_reason="stop" (even without [DONE]) -> emits Done cleanly
        val finishReasonSse = """
            data: {"choices":[{"delta":{"content":"Hello"},"finish_reason":null}]}
            data: {"choices":[{"delta":{"content":" world"},"finish_reason":"stop"}]}
        """.trimIndent()
        val okEvents = mutableListOf<ChatStreamEvent>()
        HarmonyApiClient.readSseStream(BufferedReader(StringReader(finishReasonSse)), port = 8080) { ev ->
            okEvents += ev
        }
        assertTrue(okEvents.last() is ChatStreamEvent.Done)
        assertTrue(okEvents.none { it is ChatStreamEvent.Error })

        // Case C: Real local loopback socket abruptly closed mid-stream without [DONE]
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val thread = Thread {
            try {
                val sock = server.accept()
                sock.use { s ->
                    val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = s.getOutputStream()
                    out.write(
                        ("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")
                            .toByteArray(Charsets.US_ASCII),
                    )
                    repeat(5) { idx ->
                        out.write(
                            """data: {"choices":[{"delta":{"content":"chunk_$idx "},"finish_reason":null}]}"""
                                .toByteArray(Charsets.UTF_8),
                        )
                        out.write("\n\n".toByteArray(Charsets.US_ASCII))
                    }
                    out.flush()
                    // Abrupt close WITHOUT data: [DONE] or finish_reason
                }
            } catch (_: Throwable) {
                // test teardown
            } finally {
                running.set(false)
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val client = HarmonyApiClient()
            val events = client.streamChatCompletion(
                endpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = server.localPort),
                model = "qwen4-test",
                messages = listOf(WireChatMessage(role = "user", content = "Hi")),
                reasoningEffort = "off",
            ).toList()
            val content = events.filterIsInstance<ChatStreamEvent.ContentDelta>().joinToString("") { it.text }
            assertEquals("chunk_0 chunk_1 chunk_2 chunk_3 chunk_4 ", content)
            assertTrue("Abrupt mid-stream close must NOT emit Done", events.none { it is ChatStreamEvent.Done })
            val finalErr = events.lastOrNull() as? ChatStreamEvent.Error
            assertNotNull("Abrupt mid-stream close must emit Error", finalErr)
            assertTrue("Mid-stream socket close must set interrupted=true", finalErr!!.interrupted)
        } finally {
            runCatching { server.close() }
            thread.join(1500)
        }
    }

    // ---- 6. [P1-3] Ghost Empty Assistant Row Cleanup & Periodic Checkpointing ----

    @Test
    fun p1_3_orphanEmptyAssistantRowsSanitizedAndPeriodicCheckpointingWired() {
        val orphanEmpty = ChatMessage(id = "ghost_1", seq = 3, role = "assistant", content = "", reasoning = "")
        val partialInterrupted = ChatMessage(
            id = "partial_2",
            seq = 5,
            role = "assistant",
            content = "Partial saved text",
            interrupted = true,
        )
        val thinkingOnly = ChatMessage(id = "think_3", seq = 7, role = "assistant", content = "", reasoning = "Step 1")
        val redactedEmpty = ChatMessage(id = "red_4", seq = 9, role = "assistant", content = "", redacted = true)
        val userBlank = ChatMessage(id = "u_0", seq = 0, role = "user", content = "Hello")

        assertTrue(HarmonyViewModel.isOrphanEmptyAssistantRow(orphanEmpty))
        assertFalse(HarmonyViewModel.isOrphanEmptyAssistantRow(partialInterrupted))
        assertFalse(HarmonyViewModel.isOrphanEmptyAssistantRow(thinkingOnly))
        assertFalse(HarmonyViewModel.isOrphanEmptyAssistantRow(redactedEmpty))
        assertFalse(HarmonyViewModel.isOrphanEmptyAssistantRow(userBlank))

        val (cleaned, removedIds) = HarmonyViewModel.sanitizeLoadedMessages(
            listOf(userBlank, orphanEmpty, partialInterrupted, thinkingOnly, redactedEmpty),
        )
        assertEquals(listOf("ghost_1"), removedIds)
        assertEquals(listOf("u_0", "partial_2", "think_3", "red_4"), cleaned.map { it.id })

        // Bilingual interrupted recovery strings verified
        assertTrue(EnglishStrings.interruptedResponseLabel.isNotBlank())
        assertTrue(ArabicStrings.interruptedResponseLabel.isNotBlank())
        assertTrue(EnglishStrings.interruptedEmptyLabel.isNotBlank())
        assertTrue(ArabicStrings.interruptedEmptyLabel.isNotBlank())
        assertEquals("Continue", EnglishStrings.continueActionLabel)
        assertEquals("متابعة", ArabicStrings.continueActionLabel)

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("STREAM_CHECKPOINT_INTERVAL_MS"))
        assertTrue(vmSrc.contains("STREAM_CHECKPOINT_CHAR_DELTA"))
        assertTrue(vmSrc.contains("historyStore.upsertMessage(ckStored)"))
        assertTrue(vmSrc.contains("fun continueInterruptedMessage("))
        assertTrue(vmSrc.contains("sanitizeLoadedMessages("))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("InterruptedResponseRecoveryChip("))
        assertTrue(chatSrc.contains("if (renderFooter && !isStreaming && !msg.redacted && !isOrphanEmpty)"))
    }

    // ---- 7. [P1-4] Live :engine Crash Detection, Bounded Auto-Rebind & Accurate LMKD ----

    @Test
    fun p1_4_engineRebindPolicyIsBoundedAndLmkdRejectsGenericSigkill() {
        val policy = EngineRebindPolicy(maxAttemptsInWindow = 2, windowMs = 60_000L)
        val d1 = policy.evaluateUnexpectedDeath(nowMs = 10_000L)
        assertTrue(d1.shouldRebind)
        assertEquals(1, d1.attemptNumber)
        assertEquals(1_000L, d1.backoffMs)

        val d2 = policy.evaluateUnexpectedDeath(nowMs = 15_000L)
        assertTrue(d2.shouldRebind)
        assertEquals(2, d2.attemptNumber)
        assertEquals(2_000L, d2.backoffMs)

        val d3 = policy.evaluateUnexpectedDeath(nowMs = 20_000L)
        assertFalse("3rd death within 60s window must stop auto-rebind loop", d3.shouldRebind)

        // After rolling window expires, bounded auto-rebind is re-armed cleanly
        val d4 = policy.evaluateUnexpectedDeath(nowMs = 90_000L)
        assertTrue(d4.shouldRebind)
        assertEquals(1, d4.attemptNumber)

        policy.reset()
        assertTrue(policy.evaluateUnexpectedDeath(nowMs = 91_000L).shouldRebind)

        // Accurate LMKD classification: generic REASON_SIGNALED(9) must NOT slash 8 GB RAM budget!
        val genericSigkill = MemoryGuard.evaluateEngineExitHistory(
            exits = listOf(
                LmkdExitEvent(
                    processName = "com.harmony.qwen4:engine",
                    reason = ApplicationExitInfo.REASON_SIGNALED,
                    status = 9,
                    timestampMs = 5_000L,
                    stateSummary = "phase=RUNNING",
                    description = "",
                ),
            ),
            lastHandledTs = 0L,
            currentBudgetMb = 3_072,
            memTotalMb = 7_600L,
        )
        assertFalse("Generic SIGKILL must NOT be misclassified as lmkd OOM", genericSigkill.detectedCrash)
        assertEquals(3_072, genericSigkill.newRamBudgetMb)
        assertEquals("", genericSigkill.userBanner)

        // Confirmed REASON_LOW_MEMORY still self-heals cleanly
        val trueLmkd = MemoryGuard.evaluateEngineExitHistory(
            exits = listOf(
                LmkdExitEvent(
                    processName = "com.harmony.qwen4:engine",
                    reason = ApplicationExitInfo.REASON_LOW_MEMORY,
                    status = 0,
                    timestampMs = 6_000L,
                    stateSummary = "phase=RUNNING",
                ),
            ),
            lastHandledTs = 5_000L,
            currentBudgetMb = 3_072,
            memTotalMb = 7_600L,
        )
        assertTrue(trueLmkd.detectedCrash)
        assertEquals(2_048, trueLmkd.newRamBudgetMb)

        // Bilingual reconnecting status banners verified
        assertTrue(EnglishStrings.engineReconnectingBanner.contains("reconnecting", ignoreCase = true))
        assertTrue(ArabicStrings.engineReconnectingBanner.contains("إعادة الاتصال"))
        assertTrue(EnglishStrings.engineDisconnectedRetryBanner.contains("Start Engine"))
        assertTrue(ArabicStrings.engineDisconnectedRetryBanner.contains("تشغيل المحرك"))

        // Live Binder + DeathRecipient + ServiceConnection wiring verified
        val engSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engSvcSrc.contains("override fun onBind(intent: Intent?): IBinder = clientMonitorBinder"))
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("IBinder.DeathRecipient"))
        assertTrue(vmSrc.contains("onServiceDisconnected"))
        assertTrue(vmSrc.contains("onBindingDied"))
        assertTrue(vmSrc.contains("handleUnexpectedEngineDeath("))
    }

    // ---- 8. [P1-5] Background/Doze Streaming Keep-Alive (Play-Safe, 0 New Perms) ----

    @Test
    fun p1_5_activeStreamKeepAliveServiceRegisteredWithZeroNewPermissions() {
        assertEquals(4109, HarmonyStreamKeepAliveService.NOTIF_ID)
        assertEquals(5L * 60L * 1000L, HarmonyStreamKeepAliveService.WAKELOCK_TIMEOUT_MS)

        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyStreamKeepAliveService.kt").readText()
        assertTrue(svcSrc.contains("FOREGROUND_SERVICE_TYPE_SPECIAL_USE"))
        assertTrue(svcSrc.contains("FOREGROUND_SERVICE_DEFERRED"))
        assertTrue(svcSrc.contains("START_NOT_STICKY"))
        assertTrue(svcSrc.contains("PARTIAL_WAKE_LOCK"))

        val manifestSrc = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertTrue(manifestSrc.contains(".service.HarmonyStreamKeepAliveService"))
        assertTrue(manifestSrc.contains("PROPERTY_SPECIAL_USE_FGS_SUBTYPE"))
        assertFalse(manifestSrc.contains("FOREGROUND_SERVICE_DATA_SYNC"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("acquireStreamKeepAlive("))
        assertTrue(vmSrc.contains("releaseStreamKeepAlive()"))
    }

    // ---- 9. [P1-6] + [P2-1] + [P2-2] Single-Stream Retries, Error Labels & onNetworkChanged ----

    @Test
    fun p1_6_singleStreamRetriesMidFlightTcpDropViaHttpRangeAndSeparatesStorageErrors() {
        val dir = tempFolder.newFolder("single_stream_chaos")
        val payload = ByteArray(128 * 1024) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }
        val expectedSha = ResumableHttpDownloader.computeSha256(
            File(dir, "ref.bin").apply { writeBytes(payload) },
        )

        val requestCount = AtomicInteger(0)
        val observedRanges = CopyOnWriteArrayList<String>()
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val thread = Thread {
            while (running.get()) {
                val sock = try {
                    server.accept()
                } catch (_: Throwable) {
                    break
                }
                try {
                    sock.soTimeout = 3000
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
                    val reqLine = reader.readLine() ?: continue
                    val path = reqLine.split(' ').getOrNull(1).orEmpty()
                    var rangeHeader = ""
                    while (true) {
                        val h = reader.readLine() ?: break
                        if (h.isEmpty()) break
                        if (h.startsWith("Range:", ignoreCase = true)) {
                            rangeHeader = h.substringAfter(':').trim()
                        }
                    }
                    val out = sock.getOutputStream()
                    if (path == "/rst_then_resume") {
                        if (rangeHeader == "bytes=0-0") {
                            out.write(
                                ("HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-0/${payload.size}\r\n" +
                                    "Content-Length: 1\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
                            )
                            out.write(byteArrayOf(payload[0]))
                            out.flush()
                            continue
                        }
                        val attempt = requestCount.incrementAndGet()
                        observedRanges += rangeHeader
                        val start = if (rangeHeader.startsWith("bytes=")) {
                            rangeHeader.removePrefix("bytes=").substringBefore('-').toIntOrNull() ?: 0
                        } else {
                            0
                        }
                        val remaining = payload.size - start
                        val headers = if (start > 0) {
                            "HTTP/1.1 206 Partial Content\r\n" +
                                "Content-Range: bytes $start-${payload.size - 1}/${payload.size}\r\n" +
                                "Content-Length: $remaining\r\nConnection: close\r\n\r\n"
                        } else {
                            "HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                        }
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        when (attempt) {
                            1 -> {
                                // Drop after 32 KiB on attempt 1
                                out.write(payload, start, minOf(32 * 1024, remaining))
                            }
                            2 -> {
                                // Drop after another 32 KiB on attempt 2
                                out.write(payload, start, minOf(32 * 1024, remaining))
                            }
                            else -> {
                                // Complete cleanly on attempt 3
                                out.write(payload, start, remaining)
                            }
                        }
                        out.flush()
                    } else if (path == "/ok_small") {
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n")
                                .toByteArray(Charsets.US_ASCII),
                        )
                        out.write(payload)
                        out.flush()
                    }
                } catch (_: Throwable) {
                    // ignore teardown
                } finally {
                    runCatching { sock.close() }
                }
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            val base = "http://127.0.0.1:${server.localPort}"
            val dest = File(dir, "chaos_single.q4d")
            val res = ResumableHttpDownloader.download(
                url = "$base/rst_then_resume",
                destFile = dest,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = expectedSha,
                isCancelled = { false },
                onProgress = {},
                maxStreams = 1,
                allowLoopbackForTest = true,
            )
            assertTrue("Single-stream download must auto-retry and succeed after 2 TCP drops: ${res.error}", res.success)
            assertEquals(expectedSha, res.sha256)
            assertEquals(3, requestCount.get())
            assertTrue("Attempt 2 must send HTTP Range resume header, got $observedRanges", observedRanges.getOrNull(1) == "bytes=32768-")
            assertTrue("Attempt 3 must resume from 64 KiB, got $observedRanges", observedRanges.getOrNull(2) == "bytes=65536-")
            assertFalse("Temporary .part file must be removed on completion", File(dir, "chaos_single.q4d.part").exists())

            // [P2-1] Storage open/write failure (target .part collides with directory -> EISDIR/EACCES IOException)
            // must be labeled "Storage ... error", NEVER "Network error:"!
            val badDest = File(dir, "unwritable.q4d")
            File(dir, "unwritable.q4d.part").mkdirs()
            val storageRes = ResumableHttpDownloader.download(
                url = "$base/ok_small",
                destFile = badDest,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = "",
                isCancelled = { false },
                onProgress = {},
                maxStreams = 1,
                allowLoopbackForTest = true,
            )
            assertFalse(storageRes.success)
            assertTrue(
                "Storage write failure must be labeled as Storage error, got: ${storageRes.error}",
                storageRes.error.startsWith("Storage "),
            )
            assertFalse(
                "Storage write failure must NEVER be mislabeled as Network error: ${storageRes.error}",
                storageRes.error.startsWith("Network error"),
            )
        } finally {
            running.set(false)
            runCatching { server.close() }
            thread.join(1500)
        }

        // [P1-6] Transient vs Permanent download error classifier
        assertTrue(ModelDownloadWorker.isRetryableDownloadError("Network error: unexpected end of stream"))
        assertTrue(ModelDownloadWorker.isRetryableDownloadError("Truncated download stream for tok.q4t: received 10/100 bytes"))
        assertTrue(ModelDownloadWorker.isRetryableDownloadError("HTTP 503 while downloading file"))
        assertTrue(ModelDownloadWorker.isRetryableDownloadError("Chunk 2 failed: Connection reset"))
        assertFalse(ModelDownloadWorker.isRetryableDownloadError("Storage permission error writing a.q4d: EACCES (Permission denied)"))
        assertFalse(ModelDownloadWorker.isRetryableDownloadError("SHA-256 mismatch for a.q4d"))
        assertFalse(ModelDownloadWorker.isRetryableDownloadError("HTTP 404 while downloading a.q4d"))
        assertFalse(ModelDownloadWorker.isRetryableDownloadError("Insufficient free F2FS storage for a.q4d."))

        // Bounded UIDT retry slot budget
        val testJobId = 99_123
        ModelTransferJobService.clearTransientRetryCount(testJobId)
        assertTrue(ModelTransferJobService.consumeUidtTransientRetrySlot(testJobId))
        assertTrue(ModelTransferJobService.consumeUidtTransientRetrySlot(testJobId))
        assertTrue(ModelTransferJobService.consumeUidtTransientRetrySlot(testJobId))
        assertFalse("4th transient retry must exhaust UIDT retry budget", ModelTransferJobService.consumeUidtTransientRetrySlot(testJobId))
        ModelTransferJobService.clearTransientRetryCount(testJobId)
        assertTrue(ModelTransferJobService.consumeUidtTransientRetrySlot(testJobId))
        ModelTransferJobService.clearTransientRetryCount(testJobId)

        // [P2-2] Verify onNetworkChanged() override & wantsReschedule wiring in ModelDownloadWorker.kt
        val workerSrc = resolveAppFile("src/main/java/com/harmony/qwen4/models/ModelDownloadWorker.kt").readText()
        assertTrue(workerSrc.contains("override fun onNetworkChanged(params: JobParameters)"))
        assertTrue(workerSrc.contains("jobFinished(params, reschedule)"))
        assertTrue(workerSrc.contains("isRetryableDownloadError(result.error)"))
    }
}
