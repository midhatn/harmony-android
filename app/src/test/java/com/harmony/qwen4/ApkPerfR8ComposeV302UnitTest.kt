// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.RepetitionLoopBreaker
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.IncrementalMarkdownParser
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.MdBlock
import com.harmony.qwen4.ui.StreamingContextTokenTracker
import com.harmony.qwen4.ui.StreamingTableSplitter
import com.harmony.qwen4.ui.StreamingTokenCoalescer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ApkPerfR8ComposeV302UnitTest {

    private fun resolveRepoFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("..", relativePath),
            File("app", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. Frame-Paced Streaming Token Coalescer (0-ms TTFT + 120 Hz Burst Bound + Exact Final Text) ----

    @Test
    fun streamingCoalescerEmitsFirstTokenAtZeroMsAndCapsHighRateBurstEmissions() = runTest {
        var nowMs = 1_000L
        val emissions = mutableListOf<StreamingTokenCoalescer.Snapshot>()
        val coalescer = StreamingTokenCoalescer(
            scope = this,
            intervalMs = 24L,
            clockMs = { nowMs },
            onFlush = { emissions += it },
        )

        // Token 0 arrives at t=1000ms -> MUST flush immediately with 0 ms TTFT delay
        coalescer.append(contentDelta = "Tok0")
        assertEquals("First token must emit immediately (0 ms TTFT)", 1, emissions.size)
        assertEquals("Tok0", emissions.first().content)
        assertEquals(1_000L, emissions.first().timestampMs)

        // Simulate 100 tok/s DFlash2 burst (99 more tokens spaced 10 ms apart = 990 ms total)
        val expected = StringBuilder("Tok0")
        for (i in 1 until 100) {
            nowMs += 10L
            advanceTimeBy(10L)
            runCurrent()
            val tok = " t$i"
            expected.append(tok)
            coalescer.append(contentDelta = tok)
        }

        // Before finish, trailing timer should eventually flush buffered tail on pause
        nowMs += 30L
        advanceTimeBy(30L)
        runCurrent()
        assertEquals("Trailing timer must flush buffered tokens on pause", expected.toString(), emissions.last().content)

        // Final finish guarantees exact final text and ignores any stale post-finish appends
        coalescer.finish(emitIfClean = true)
        assertTrue(emissions.last().isFinal)
        assertEquals(expected.toString(), emissions.last().content)
        val countAtFinish = emissions.size
        coalescer.append(contentDelta = "STALE_AFTER_FINISH", forceImmediate = true)
        assertEquals("Post-finish appends must be ignored", countAtFinish, emissions.size)

        // 100 tokens over ~1s at 24 ms cadence should emit far fewer than 100 StateFlow updates
        assertTrue(
            "Expected coalesced emissions <= 50 for 100-token burst, got $countAtFinish",
            countAtFinish in 10..50,
        )
    }

    @Test
    fun streamingCoalescerFlushesImmediatelyOnPhaseTransitionAndFinishWithoutWaitingForTimer() = runTest {
        var nowMs = 500L
        val emissions = mutableListOf<StreamingTokenCoalescer.Snapshot>()
        val coalescer = StreamingTokenCoalescer(
            scope = this,
            intervalMs = 24L,
            clockMs = { nowMs },
            onFlush = { emissions += it },
        )

        coalescer.append(reasoningDelta = "Thinking step 1.")
        assertEquals(1, emissions.size)
        assertEquals("Thinking step 1.", emissions[0].reasoning)

        // 4 ms later (inside 24 ms window): buffered reasoning does NOT emit immediately
        nowMs += 4L
        coalescer.append(reasoningDelta = " step 2.")
        assertEquals(1, emissions.size)

        // 2 ms later: first answer token triggers forceImmediate phase-transition flush!
        nowMs += 2L
        coalescer.append(contentDelta = "Answer: 42", forceImmediate = true)
        assertEquals(2, emissions.size)
        assertEquals("Thinking step 1. step 2.", emissions[1].reasoning)
        assertEquals("Answer: 42", emissions[1].content)

        // 3 ms later: trailing punctuation buffered then immediately flushed by finish()
        nowMs += 3L
        coalescer.append(contentDelta = "!")
        assertEquals(2, emissions.size)
        coalescer.finish(emitIfClean = false)
        assertEquals(3, emissions.size)
        assertTrue(emissions[2].isFinal)
        assertEquals("Answer: 42!", emissions[2].content)
    }

    @Test
    fun streamingContextTokenTrackerMatchesFullConversationScan() {
        val history = listOf(
            ChatMessage(id = "u1", seq = 0, role = "user", content = "مرحبا بالعالم — explain Hexagon v81 HVX"),
            ChatMessage(id = "a1", seq = 1, role = "assistant", content = "Hexagon v81 executes 128-byte vectors.", reasoning = "Check specs"),
            ChatMessage(id = "u2", seq = 2, role = "user", content = "Show code example"),
            ChatMessage(id = "a2", seq = 3, role = "assistant", content = ""),
        )
        val tracker = StreamingContextTokenTracker.fromConversation(
            messages = history,
            streamingMessageId = "a2",
            compactedSummary = "",
            compactedUpToSeq = -1,
        )
        val liveContent = "Here is the **fast** Kotlin coalescer with Arabic سلام"
        val liveReasoning = "Verify token counts"
        val expected = history.filter { it.id != "a2" }.sumOf {
            ContextMeter.estimateTokens(it.content) + ContextMeter.estimateTokens(it.reasoning) + 4
        } + ContextMeter.estimateTokens(liveContent) + ContextMeter.estimateTokens(liveReasoning) + 4

        assertEquals(expected, tracker.estimateTotal(liveContent, liveReasoning))
        assertEquals(
            ContextMeter.estimateTokens(liveContent),
            ContextMeter.estimateTokens(StringBuilder(liveContent)),
        )
    }

    @Test
    fun repetitionLoopBreakerCharSequenceOverloadMatchesStringOverloadExactly() {
        val normalSb = StringBuilder("Regular prose about Qualcomm Hexagon v81 and Arabic RTL typography.")
        assertNull(RepetitionLoopBreaker.detect(normalSb))
        assertEquals(RepetitionLoopBreaker.detect(normalSb.toString()), RepetitionLoopBreaker.detect(normalSb))

        val charRunSb = StringBuilder("prefix text ").append("a".repeat(30))
        val charTrig = RepetitionLoopBreaker.detect(charRunSb)
        assertNotNull(charTrig)
        assertEquals(RepetitionLoopBreaker.detect(charRunSb.toString()), charTrig)

        val phrase = "repeat this exact phrase! "
        val phraseSb = StringBuilder("intro ").append(phrase.repeat(4))
        val phraseTrig = RepetitionLoopBreaker.detect(phraseSb)
        assertNotNull(phraseTrig)
        assertEquals(RepetitionLoopBreaker.detect(phraseSb.toString()), phraseTrig)

        // Decorative dividers under threshold stay allowed
        val dividerSb = StringBuilder("header\n").append("-".repeat(80))
        assertNull(RepetitionLoopBreaker.detect(dividerSb))
    }

    // ---- 2. Incremental Markdown Block Memoization & Zero-Alloc Streaming Table Splitter ----

    @Test
    fun incrementalMarkdownParserMatchesFullParseOnEveryStreamingPrefixAndPreservesBlockIdentity() {
        val fullDoc = """
            # Harmony v3.0.2 Performance

            First paragraph with **bold**, *italic*, and `inline_code()` plus 17 × 23 = 391.

            ```kotlin
            fun fastStream(x: Int): Int {
                // Blank line inside code fence MUST NOT split the code block!

                return x * 2
            }
            ```

            - Bullet one
            - Bullet two with `code`

            1. Step one
            2. Step two

            | Metric | Before | After |
            | --- | --- | --- |
            | Cold Start | 650 ms | 320 ms |
            | Streaming | 60 re-parses/s | O(tail) |

            > Blockquote with العربية RTL support

            ---

            Final Arabic paragraph: مرحباً بكم في هارموني
        """.trimIndent()

        val inc = IncrementalMarkdownParser()
        var snapshotAfterFirstPara: MdBlock? = null
        var snapshotAfterCodeBlock: MdBlock? = null

        // Stream in uneven token chunks (1..7 chars) verifying exact equivalence at every single step
        var cursor = 0
        var step = 0
        while (cursor < fullDoc.length) {
            val chunkLen = (step % 7) + 1
            cursor = (cursor + chunkLen).coerceAtMost(fullDoc.length)
            step++
            val prefix = fullDoc.substring(0, cursor)

            val incrementalBlocks = inc.parseIncremental(prefix)
            val fullBlocks = MarkdownParser.parse(prefix)
            assertEquals("Mismatch at streaming prefix len=$cursor", fullBlocks, incrementalBlocks)

            if (inc.stableBlockCount >= 2 && snapshotAfterFirstPara == null) {
                snapshotAfterFirstPara = incrementalBlocks[0]
            }
            if (snapshotAfterFirstPara != null) {
                assertSame(
                    "Completed heading block must stay referentially identical across frames (len=$cursor)",
                    snapshotAfterFirstPara,
                    incrementalBlocks[0],
                )
            }
            if (inc.stableBlockCount >= 3 && snapshotAfterCodeBlock == null && incrementalBlocks[2] is MdBlock.CodeBlock) {
                snapshotAfterCodeBlock = incrementalBlocks[2]
            }
            if (snapshotAfterCodeBlock != null) {
                assertSame(
                    "Closed CodeBlock must stay referentially identical across later frames (len=$cursor)",
                    snapshotAfterCodeBlock,
                    incrementalBlocks[2],
                )
            }
        }

        assertTrue("Expected >= 6 memoized stable blocks, got ${inc.stableBlockCount}", inc.stableBlockCount >= 6)

        // Non-monotonic edit / truncation must transparently reset and stay exact
        val edited = "# Edited Title\n\nNew body paragraph"
        assertEquals(MarkdownParser.parse(edited), inc.parseIncremental(edited))
        assertEquals(emptyList<MdBlock>(), inc.parseIncremental(""))
        assertEquals(0, inc.stableBlockCount)
    }

    @Test
    fun streamingTableSplitterZeroAllocBackwardScanAndDanglingMarkerStripperAreExact() {
        val openTable = "Intro\n\n| Col A | Col B |\n| --- | --- |\n| 1 | 2 |\n| 3 | "
        val split = StreamingTableSplitter.splitForStreaming(openTable, isStreaming = true)
        assertTrue(split.hasActiveTable)
        assertEquals("| 3 | ", split.trailingTableLine)
        assertTrue(split.committedMarkdown.endsWith("| 1 | 2 |\n"))

        val closedTable = "Intro\n\n| Col A | Col B |\n| --- | --- |\n| 1 | 2 |\n\nNormal tail"
        val closedSplit = StreamingTableSplitter.splitForStreaming(closedTable, isStreaming = true)
        assertFalse(closedSplit.hasActiveTable)
        assertEquals("", closedSplit.trailingTableLine)
        assertEquals(closedTable, closedSplit.committedMarkdown)

        // Dangling inline markers stripped cleanly without regex compilation
        assertEquals("hello ", MarkdownParser.stripDanglingInlineMarkers("hello **"))
        assertEquals("**bold**", MarkdownParser.stripDanglingInlineMarkers("**bold**"))
        assertEquals("hello ", MarkdownParser.stripDanglingInlineMarkers("hello __"))
        assertEquals("__bold__", MarkdownParser.stripDanglingInlineMarkers("__bold__"))
        assertEquals("hello ", MarkdownParser.stripDanglingInlineMarkers("hello *"))
        assertEquals("hello ", MarkdownParser.stripDanglingInlineMarkers("hello `"))
    }

    // ---- 3. SQLite WAL, mmap_size, Covering Indexes & Prepared Statements ----

    @Test
    fun chatHistoryStoreDeclaresWalMmapPragmasCoveringIndexesAndPreparedStatements() {
        assertTrue("DB_VERSION must be >= 6 for covering timestamp & chunk indexes", ChatHistoryStore.DB_VERSION >= 6)
        val pragmas = ChatHistoryStore.STARTUP_PRAGMAS
        assertTrue(pragmas.any { it.equals("PRAGMA synchronous=NORMAL", ignoreCase = true) })
        assertTrue(pragmas.any { it.equals("PRAGMA temp_store=MEMORY", ignoreCase = true) })
        assertTrue(pragmas.any { it.startsWith("PRAGMA cache_size=", ignoreCase = true) })
        assertTrue(pragmas.any { it.startsWith("PRAGMA mmap_size=", ignoreCase = true) })
        assertTrue(pragmas.any { it.startsWith("PRAGMA busy_timeout=", ignoreCase = true) })
        assertTrue(pragmas.any { it.startsWith("PRAGMA journal_size_limit=", ignoreCase = true) })

        val indexes = ChatHistoryStore.SCHEMA_INDEX_STATEMENTS
        assertTrue(indexes.any { it.contains("idx_messages_conv_seq") && it.contains("(conv_id, seq)") })
        assertTrue(indexes.any { it.contains("idx_messages_conv_created") && it.contains("(conv_id, created_at DESC)") })
        assertTrue(indexes.any { it.contains("idx_messages_media_refs") })
        assertTrue(indexes.any { it.contains("idx_doc_chunks_conv_created") && it.contains("(conv_id, created_at ASC, chunk_index ASC)") })

        val storeSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("enableWriteAheadLogging()"))
        assertTrue(storeSrc.contains("db.compileStatement("))
        assertTrue(storeSrc.contains("fun loadConversationWindow("))

        val agentDbSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/agent/AgentDatabase.kt").readText()
        assertTrue(agentDbSrc.contains("enableWriteAheadLogging()"))
        assertTrue(agentDbSrc.contains("PRAGMA mmap_size="))
        assertTrue(agentDbSrc.contains("PRAGMA busy_timeout="))
    }

    // ---- 4. R8 Full Mode, Resource Shrinking, ProGuard Keep-Rules, Baseline Profile & Compose Stability ----

    @Test
    fun buildConfigEnablesR8FullModeResourceShrinkingDexStartupAndPlayDebugSymbols() {
        val props = resolveRepoFile("gradle.properties").readText()
        assertTrue(props.contains("android.enableR8.fullMode=true"))

        val gradle = resolveRepoFile("app/build.gradle.kts").readText()
        assertTrue(gradle.contains("isMinifyEnabled = true"))
        assertTrue(gradle.contains("isShrinkResources = true"))
        assertTrue(gradle.contains("debugSymbolLevel = \"FULL\""))
        assertTrue(gradle.contains("android.experimental.art-profile-r8-rewriting"))
        assertTrue(gradle.contains("android.experimental.r8.dex-startup-optimization"))

        val proguard = resolveRepoFile("app/proguard-rules.pro").readText()
        val requiredKeeps = listOf(
            "com.harmony.qwen4.engine.HarmonyNative",
            "com.harmony.qwen4.service.HarmonyImageNative",
            "HarmonyImageNative\$ImageProgressCallback",
            "com.harmony.qwen4.service.HarmonyAudioNative",
            "com.harmony.qwen4.service.PcmChunkCallback",
            "com.harmony.qwen4.ocr.WaraqaNativeBridge",
            "com.harmony.qwen4.reflex.ReflexNativeBridge",
            "com.harmony.qwen4.models.ModelDownloadWorker",
            "com.harmony.qwen4.models.ModelTransferJobService",
            "com.harmony.qwen4.appfunctions.HarmonyAppFunctionsService",
        )
        for (rule in requiredKeeps) {
            assertTrue("Missing R8 keep rule for $rule", proguard.contains(rule))
        }
    }

    @Test
    fun baselineAndStartupProfilesCoverAllColdStartAndStreamingHotClasses() {
        val baselineProf = resolveRepoFile("app/src/main/baseline-prof.txt").readText()
        val startupProf = resolveRepoFile("app/src/main/baselineProfiles/startup-prof.txt").readText()

        val requiredClasses = listOf(
            "Lcom/harmony/qwen4/MainActivity;",
            "Lcom/harmony/qwen4/ui/HarmonyAppKt;",
            "Lcom/harmony/qwen4/ui/HarmonyViewModel;",
            "Lcom/harmony/qwen4/ui/HarmonyUiState;",
            "Lcom/harmony/qwen4/ui/ChatScreenKt;",
            "Lcom/harmony/qwen4/ui/MarkdownMessageKt;",
            "Lcom/harmony/qwen4/ui/MarkdownParser;",
            "Lcom/harmony/qwen4/ui/IncrementalMarkdownParser;",
            "Lcom/harmony/qwen4/ui/StreamingTableMarkdownKt;",
            "Lcom/harmony/qwen4/ui/StreamingTokenCoalescer;",
            "Lcom/harmony/qwen4/data/ChatHistoryStore;",
            "Lcom/harmony/qwen4/data/HarmonyApiClient;",
            "Lcom/harmony/qwen4/models/ModelRepository;",
        )
        for (cls in requiredClasses) {
            assertTrue("baseline-prof.txt missing $cls", baselineProf.contains(cls))
            assertTrue("startup-prof.txt missing $cls", startupProf.contains(cls))
        }
        assertTrue("baseline-prof.txt must include hot method AOT rules", baselineProf.contains("HSPLcom/harmony/qwen4/ui/MarkdownMessageKt;->**(**)**"))
        assertTrue("baseline-prof.txt must include HarmonyApiClient hot methods", baselineProf.contains("HSPLcom/harmony/qwen4/data/HarmonyApiClient;->**(**)**"))
    }

    @Test
    fun composeHotUiStateModelsCarryImmutableAnnotationAndMainActivityScopesRootState() {
        // @Immutable has BINARY retention (consumed by Compose Compiler at compile time, not JVM runtime reflection)
        val vmSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(Regex("@Immutable\\s+data class HarmonyUiState\\b").containsMatchIn(vmSrc))
        assertTrue(Regex("@Immutable\\s+data class ChatMessage\\b").containsMatchIn(vmSrc))
        assertTrue(Regex("@Immutable\\s+data class DownloadUiState\\b").containsMatchIn(vmSrc))

        val mdSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/ui/MarkdownMessage.kt").readText()
        assertTrue(Regex("@Immutable\\s+sealed interface MdBlock\\b").containsMatchIn(mdSrc))

        val storeSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(Regex("@Immutable\\s+data class ConversationSummary\\b").containsMatchIn(storeSrc))
        assertTrue(Regex("@Immutable\\s+data class StoredMessage\\b").containsMatchIn(storeSrc))

        assertTrue(
            "Streaming coalesce cadence must be frame-paced in 16..32 ms",
            HarmonyViewModel.FRAME_COALESCE_MS in 16L..32L,
        )

        val mainActSrc = resolveRepoFile("app/src/main/java/com/harmony/qwen4/MainActivity.kt").readText()
        assertTrue(mainActSrc.contains(".distinctUntilChanged()"))
        assertTrue(mainActSrc.contains("if (action == Intent.ACTION_MAIN) return"))

        assertTrue(vmSrc.contains("hydrateDeferredStartupState()"))
        assertTrue(vmSrc.contains("StreamingTokenCoalescer("))
        assertTrue(vmSrc.contains("StreamingContextTokenTracker.fromConversation("))
    }
}
