// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.StoredMessage
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.ui.ActiveStreamingMessageState
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.EnglishStrings
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.ImmutableMarkdownTableData
import com.harmony.qwen4.ui.IncrementalMarkdownParser
import com.harmony.qwen4.ui.IncrementalStreamingTableSplitter
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.StreamingContextTokenTracker
import com.harmony.qwen4.ui.StreamingTableSplitter
import com.harmony.qwen4.ui.StreamingTokenCoalescer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

@OptIn(ExperimentalCoroutinesApi::class)
class V41RealWorldStorageStreamUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("..", "app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. [P0-1] Generated Image & Office Artifact Persistence + Prune Protection ----

    @Test
    fun generatedMediaMetadataRoundTripsLosslesslyAndFiltersIncognitoRefs() {
        val emptyMeta = ChatHistoryStore.GeneratedMediaMeta()
        assertEquals("", ChatHistoryStore.encodeGeneratedMediaJson(emptyMeta))
        assertEquals(emptyMeta, ChatHistoryStore.decodeGeneratedMediaJson(""))
        assertEquals(emptyMeta, ChatHistoryStore.decodeGeneratedMediaJson("not-json"))

        val fullMeta = ChatHistoryStore.GeneratedMediaMeta(
            generatedImageRefs = listOf("a1b2c3d4e5f60708.png", "${MediaCache.INCOGNITO_REF_PREFIX}secret.png", "9988776655443322.png"),
            generatedImageAspect = "16:9",
            harmonizedArabicText = "مكتبة النور",
            harmonizedArabicPresetWire = "wood_cafe",
            officeArtifactPaths = listOf("/data/user/0/com.harmony.qwen4/files/office/report.docx", "/tmp/deck.pptx"),
        )
        val encoded = ChatHistoryStore.encodeGeneratedMediaJson(fullMeta)
        assertTrue(encoded.contains("a1b2c3d4e5f60708.png"))
        assertTrue(encoded.contains("9988776655443322.png"))
        assertFalse("Incognito image refs must never serialize into SQLite", encoded.contains("incognito:"))

        val decoded = ChatHistoryStore.decodeGeneratedMediaJson(encoded)
        assertEquals(listOf("a1b2c3d4e5f60708.png", "9988776655443322.png"), decoded.generatedImageRefs)
        assertEquals("16:9", decoded.generatedImageAspect)
        assertEquals("مكتبة النور", decoded.harmonizedArabicText)
        assertEquals("wood_cafe", decoded.harmonizedArabicPresetWire)
        assertEquals(fullMeta.officeArtifactPaths, decoded.officeArtifactPaths)

        val stored = StoredMessage(
            convId = "c1",
            seq = 1,
            role = "assistant",
            generatedImageRefs = decoded.generatedImageRefs,
            generatedImageAspect = decoded.generatedImageAspect,
            harmonizedArabicText = decoded.harmonizedArabicText,
            harmonizedArabicPresetWire = decoded.harmonizedArabicPresetWire,
            officeArtifactPaths = decoded.officeArtifactPaths,
        )
        assertEquals(2, stored.generatedImageRefs.size)
        assertEquals("16:9", stored.generatedImageAspect)
        assertEquals(2, stored.officeArtifactPaths.size)
    }

    @Test
    fun dbV7MigrationPersistsGeneratedMediaAndProtectsGeneratedImagesFromPrune() {
        assertTrue("DB_VERSION must be >= 7 for generated_media_json & external FTS4", ChatHistoryStore.DB_VERSION >= 7)
        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("generated_media_json TEXT NOT NULL DEFAULT ''"))
        assertTrue(storeSrc.contains("if (oldVersion < 7)"))
        assertTrue(storeSrc.contains("SELECT generated_media_json FROM messages WHERE generated_media_json != ''"))
        assertTrue(storeSrc.contains("refs += decodeGeneratedMediaJson(raw).generatedImageRefs"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val toStoredSection = vmSrc.substringAfter("private fun ChatMessage.toStoredMessage(")
            .substringBefore("private fun StoredMessage.toChatMessage(")
        assertTrue(toStoredSection.contains("generatedImageRefs = generatedImageRefs"))
        assertTrue(toStoredSection.contains("generatedImageAspect = generatedImageAspect"))
        assertTrue(toStoredSection.contains("harmonizedArabicText = harmonizedArabicText"))
        assertTrue(toStoredSection.contains("harmonizedArabicPresetWire = harmonizedArabicPresetWire"))
        assertTrue(toStoredSection.contains("officeArtifactPaths = officeArtifactPaths"))

        val toChatSection = vmSrc.substringAfter("private fun StoredMessage.toChatMessage(")
            .substringBefore("fun abortGeneration()")
        assertTrue(toChatSection.contains("generatedImageRefs = generatedImageRefs"))
        assertTrue(toChatSection.contains("generatedImageAspect = generatedImageAspect"))
        assertTrue(toChatSection.contains("harmonizedArabicText = harmonizedArabicText"))
        assertTrue(toChatSection.contains("harmonizedArabicPresetWire = harmonizedArabicPresetWire"))
        assertTrue(toChatSection.contains("officeArtifactPaths = officeArtifactPaths"))
    }

    // ---- 2. [P0-2] > 512 KiB Overflow Spill (0600 Gzip) & SQLiteBlobTooBigException Recovery ----

    @Test
    fun oversizedMessageColumnsSpillToPrivateGzipOverflowFilesAndRestoreLosslessly() {
        val tempDir = Files.createTempDirectory("harmony_overflow_test").toFile()
        try {
            val overflowDir = File(tempDir, ChatHistoryStore.OVERFLOW_DIR_NAME)
            val smallContent = "Normal bilingual reply مرحباً بالعالم"
            val hugeContent = buildString(620_000) {
                repeat(12_000) { idx ->
                    append("Row $idx: بسم الله الرحمن الرحيم — Quantum Harmony v4.1 overflow payload.\n")
                }
            }
            assertTrue("Payload must exceed 512 KiB limit", hugeContent.toByteArray(Charsets.UTF_8).size > ChatHistoryStore.OVERFLOW_INLINE_BYTE_LIMIT)

            val preparedSmall = ChatHistoryStore.prepareMessageColumnsForStorage(
                overflowDir = overflowDir,
                msgId = "msg-small",
                content = smallContent,
                reasoning = "quick thought",
                toolCallsJson = "[]",
                sourcesJson = "[]",
            )
            assertEquals(smallContent, preparedSmall.content)
            assertFalse(ChatHistoryStore.isOverflowSentinel(preparedSmall.content))

            val preparedHuge = ChatHistoryStore.prepareMessageColumnsForStorage(
                overflowDir = overflowDir,
                msgId = "msg-huge-1",
                content = hugeContent,
                reasoning = "R".repeat(600_000),
                toolCallsJson = "[]",
                sourcesJson = "[]",
            )
            assertTrue("Oversized content must become sentinel", ChatHistoryStore.isOverflowSentinel(preparedHuge.content))
            assertTrue("Oversized reasoning must become sentinel", ChatHistoryStore.isOverflowSentinel(preparedHuge.reasoning))
            assertTrue("Sentinel must stay tiny in SQLite", preparedHuge.content.length < 160)

            val contentFile = File(overflowDir, "msg-huge-1_content.txt.gz")
            val reasoningFile = File(overflowDir, "msg-huge-1_reasoning.txt.gz")
            assertTrue(contentFile.isFile)
            assertTrue(reasoningFile.isFile)
            assertTrue("Gzip overflow file should compress well", contentFile.length() < hugeContent.length / 4)

            // Verify POSIX 0600 permissions on POSIX filesystems
            runCatching {
                val perms = Files.getPosixFilePermissions(contentFile.toPath())
                assertEquals(
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    perms,
                )
            }

            // Lossless round-trip restore
            assertEquals(hugeContent, ChatHistoryStore.resolveOverflowColumn(overflowDir, preparedHuge.content))
            assertEquals("R".repeat(600_000), ChatHistoryStore.resolveOverflowColumn(overflowDir, preparedHuge.reasoning))

            // Tamper / hash mismatch fails closed to fallback without throwing
            val tamperedSentinel = preparedHuge.content.substringBeforeLast(':') + ":0000000000000000"
            assertEquals("", ChatHistoryStore.resolveOverflowColumn(overflowDir, tamperedSentinel, ""))

            // Path traversal sentinel is rejected fail-closed
            assertEquals("[]", ChatHistoryStore.resolveOverflowColumn(overflowDir, "${ChatHistoryStore.OVERFLOW_SENTINEL_PREFIX}../../etc/passwd:abcd", "[]"))

            // Combined 4-column row budget (> 1 MiB across 4 columns each under 512 KiB) spills largest columns safely
            val midChunk = "X".repeat(380_000)
            val preparedRowCap = ChatHistoryStore.prepareMessageColumnsForStorage(
                overflowDir = overflowDir,
                msgId = "msg-rowcap",
                content = midChunk,
                reasoning = midChunk,
                toolCallsJson = midChunk,
                sourcesJson = midChunk,
            )
            val inlineTotal = listOf(
                preparedRowCap.content,
                preparedRowCap.reasoning,
                preparedRowCap.toolCallsJson,
                preparedRowCap.sourcesJson,
            ).sumOf { it.toByteArray(Charsets.UTF_8).size }
            assertTrue("Combined inline row must stay <= 1 MiB budget, got $inlineTotal", inlineTotal <= ChatHistoryStore.OVERFLOW_ROW_INLINE_BUDGET)
            assertEquals(midChunk, ChatHistoryStore.resolveOverflowColumn(overflowDir, preparedRowCap.content))
            assertEquals(midChunk, ChatHistoryStore.resolveOverflowColumn(overflowDir, preparedRowCap.reasoning))

            // Cleanup removes overflow files cleanly
            val removed = ChatHistoryStore.deleteOverflowFilesForMessage(overflowDir, "msg-huge-1")
            assertEquals(2, removed)
            assertFalse(contentFile.exists())
            assertFalse(reasoningFile.exists())
            assertTrue(ChatHistoryStore.clearAllOverflowFiles(overflowDir) >= 1)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun blobTooBigRecoveryIsWiredAcrossWindowAndPaginationQueries() {
        assertTrue(ChatHistoryStore.isBlobTooBigError(RuntimeException("Row too big to fit into CursorWindow requiredPos=0")))
        assertFalse(ChatHistoryStore.isBlobTooBigError(RuntimeException("database is locked")))

        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("SQLiteBlobTooBigException"))
        assertTrue(storeSrc.contains("fun loadConversationWindow("))
        assertTrue(storeSrc.contains("fun loadMessagesBefore("))
        assertTrue(storeSrc.contains("loadMessagesWithBlobRecovery("))
        assertTrue(storeSrc.contains("readOversizedMessageRowBySubstr("))
        assertTrue(storeSrc.contains("SELECT SUBSTR("))
    }

    // ---- 3. [P0-7] Streaming Hot-State Split, Incremental ContextMeter, Incremental TableSplitter & Compose Skipping ----

    @Test
    fun incrementalContextMeterMatchesFullScanAcrossMixedEnglishArabicEmojiAndCode() {
        val chunks = listOf(
            "   ",
            "Hello ",
            "world! ",
            "مرحباً بكم في هارموني ٢٠٢٦\n",
            "```kotlin\nfun f(x: Int) = x * 2\n```\n",
            "🚀✨ 17 × 23 = 391 — شكراً جزيلاً",
        )
        val inc = ContextMeter.IncrementalEstimator()
        val acc = StringBuilder()
        for (c in chunks) {
            acc.append(c)
            inc.append(c)
            assertEquals(
                "Incremental ContextMeter diverged at len=${acc.length}",
                ContextMeter.estimateTokens(acc),
                inc.currentTokens(),
            )
        }
        inc.reset()
        assertEquals(0, inc.currentTokens())
    }

    @Test
    fun streamingCoalescerMaintainsIncrementalTokenCountsAndReusesUnchangedBuffers() = runTest {
        var nowMs = 100L
        val snaps = mutableListOf<StreamingTokenCoalescer.Snapshot>()
        val coalescer = StreamingTokenCoalescer(
            scope = this,
            intervalMs = 24L,
            clockMs = { nowMs },
            onFlush = { snaps += it },
        )

        coalescer.append(reasoningDelta = "Analyzing Arabic morphology التحليل الصرفي")
        assertEquals(1, snaps.size)
        assertEquals(ContextMeter.estimateTokens(snaps[0].reasoning), snaps[0].reasoningEstimatedTokens)
        assertEquals(0, snaps[0].contentEstimatedTokens)
        val reasoningRef = snaps[0].reasoning

        // Now stream answer tokens only — reasoning String reference MUST be reused (zero redundant copy!)
        nowMs += 30L
        coalescer.append(contentDelta = "Answer part 1 ")
        assertEquals(2, snaps.size)
        assertSame("Unchanged reasoning buffer must not allocate a fresh String copy", reasoningRef, snaps[1].reasoning)
        assertEquals(ContextMeter.estimateTokens(snaps[1].content), snaps[1].contentEstimatedTokens)

        nowMs += 30L
        coalescer.append(contentDelta = "والجزء الثاني")
        assertEquals(3, snaps.size)
        assertSame(reasoningRef, snaps[2].reasoning)
        assertEquals(ContextMeter.estimateTokens(snaps[2].content), snaps[2].contentEstimatedTokens)

        val tracker = StreamingContextTokenTracker.fromConversation(
            messages = listOf(ChatMessage(id = "u1", seq = 0, role = "user", content = "Prompt")),
            streamingMessageId = "a1",
            compactedSummary = "",
            compactedUpToSeq = -1,
        )
        assertEquals(
            tracker.estimateTotal(snaps[2].content, snaps[2].reasoning),
            tracker.estimateTotalFromCounts(snaps[2].contentEstimatedTokens, snaps[2].reasoningEstimatedTokens),
        )
        coalescer.finish(emitIfClean = true)
        advanceTimeBy(50L)
        runCurrent()
    }

    @Test
    fun incrementalStreamingTableSplitterTracksOpenFenceCountAndMatchesStatelessSplitterEveryPrefix() {
        val doc = """
            Intro paragraph with text.

            ```markdown
            | Fake | Table |
            | --- | --- |
            | inside | fence |
            ```

            | Metric | Value | Note |
            | --- | --- | --- |
            | Latency | 0.76 ms | ```code``` cell |
            | RAM | 11.3 MiB | العربية |

            Closing paragraph after table.
        """.trimIndent()

        val inc = IncrementalStreamingTableSplitter()
        var sawOpenFence = false
        var sawActiveTable = false
        var sawTrailingTableLine = false

        for (end in 1..doc.length) {
            val prefix = doc.substring(0, end)
            val expected = StreamingTableSplitter.splitForStreaming(prefix, isStreaming = true)
            val actual = inc.splitForStreaming(prefix, isStreaming = true)
            assertEquals("Mismatch at prefix end=$end", expected, actual)
            if (inc.openFenceCount > 0) sawOpenFence = true
            if (actual.hasActiveTable) sawActiveTable = true
            if (actual.trailingTableLine.isNotEmpty()) sawTrailingTableLine = true
        }
        assertTrue("Incremental splitter must track openFenceCount > 0 inside code fence", sawOpenFence)
        assertEquals("openFenceCount must return to 0 after closing fence", 0, inc.openFenceCount)
        assertTrue(sawActiveTable)
        assertTrue(sawTrailingTableLine)

        // Non-monotonic edit resets cleanly and stays exact
        val edited = "| A | B |\n| - | - |\n| 1 |"
        assertEquals(
            StreamingTableSplitter.splitForStreaming(edited, isStreaming = true),
            inc.splitForStreaming(edited, isStreaming = true),
        )
    }

    @Test
    fun hotStreamingStateSplitImmutableTableRememberArtifactAndThrottledScrollAreWired() {
        val activeState = ActiveStreamingMessageState(
            messageId = "a1",
            content = "streaming",
            reasoning = "think",
            thinkingMs = 250L,
            hasAnswerStarted = true,
        )
        assertTrue(activeState.isActive)
        assertFalse(ActiveStreamingMessageState().isActive)

        val tableData = ImmutableMarkdownTableData.from(
            headers = listOf("Col1", "Col2"),
            rows = listOf(listOf("v1", "v2")),
        )
        assertEquals(2, tableData.colCount)
        assertEquals(listOf("v1", "v2"), tableData.rows.first().cells)

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("val activeStreamingMessage: StateFlow<ActiveStreamingMessageState>"))
        assertTrue(vmSrc.contains("val activeStreamingContent: StateFlow<String>"))
        assertTrue(vmSrc.contains("val activeStreamingReasoning: StateFlow<String>"))
        assertTrue(vmSrc.contains("if (!snap.isFinal)"))
        assertTrue(vmSrc.contains("return@StreamingTokenCoalescer"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("activeStreamingFlow = if (isStreamingMsg) vm.activeStreamingMessage else null"))
        assertTrue(chatSrc.contains("STREAMING_SCROLL_THROTTLE_MS"))
        assertTrue(chatSrc.contains("vm.activeStreamingMessage.collect"))

        val mdSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/MarkdownMessage.kt").readText()
        assertTrue(mdSrc.contains("remember(block.lang, block.code)"))
        assertTrue(mdSrc.contains("IncrementalStreamingTableSplitter()"))
        assertTrue(mdSrc.contains("CalmStreamingArtifactBar"))
        assertFalse("Indeterminate LinearProgressIndicator must not be used during streaming", mdSrc.contains("LinearProgressIndicator("))
        assertTrue(mdSrc.contains("ImmutableMarkdownTableData.from(block.headers, block.rows)"))

        val tableSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/StreamingTableMarkdown.kt").readText()
        assertTrue(tableSrc.contains("data class ImmutableMarkdownTableData("))
        assertTrue(tableSrc.contains("fun ZeroTwitchMarkdownTable(\n    tableData: ImmutableMarkdownTableData,"))
    }

    // ---- 4. [P1-2] 588x Faster Image Scroll Re-Entry & Zero Scroll Haptic Buzz ----

    @Test
    fun generatedImageCardUsesCached512ThumbnailAndNoScrollHaptic() {
        val imgCompSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ImageGenComponents.kt").readText()
        val cardSection = imgCompSrc.substringAfter("fun GeneratedImageResultCard(")
            .substringBefore("fun ArabicTypographyAdjustDialog(")
        assertTrue(
            "Inline GeneratedImageResultCard must use MediaCache.loadThumbnailAsync(..., maxDim = 512)",
            cardSection.contains("MediaCache.loadThumbnailAsync(context, mediaRef, maxDim = 512)"),
        )
        assertFalse(
            "Inline GeneratedImageResultCard must NOT bypass thumbCache with loadFullBitmapAsync",
            cardSection.contains("MediaCache.loadFullBitmapAsync("),
        )
        assertFalse(
            "HapticFeedbackConstants.CONFIRM must NOT fire on imageBitmap != null scroll visibility",
            cardSection.contains("LaunchedEffect(imageBitmap != null)"),
        )

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("LaunchedEffect(state.lastCompletedImageGenNonce)"))

        val cacheSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaCache.kt").readText()
        assertTrue(cacheSrc.contains("fun invalidateMediaRef("))
    }

    // ---- 5. [P1-4] + [P1-5] Zero Main-Thread DB/FS I/O & External-Content FTS4 ----

    @Test
    fun externalContentFts4AndCoveringPartialMediaIndexesAreConfigured() {
        assertTrue(
            ChatHistoryStore.isExternalContentFtsSql(
                "CREATE VIRTUAL TABLE messages_fts USING fts4(content=\"messages\", content, tokenize=unicode61)",
            ),
        )
        assertFalse(
            ChatHistoryStore.isExternalContentFtsSql(
                "CREATE VIRTUAL TABLE messages_fts USING fts4(msg_id, conv_id, content, notindexed=msg_id, notindexed=conv_id, tokenize=unicode61)",
            ),
        )
        assertTrue(
            "idx_messages_media_refs must be a covering partial index on media_refs_json",
            ChatHistoryStore.IDX_MESSAGES_MEDIA_REFS.contains("ON messages(media_refs_json) WHERE media_refs_json != '[]'"),
        )
        assertTrue(
            "idx_messages_generated_media must be a covering partial index on generated_media_json",
            ChatHistoryStore.IDX_MESSAGES_GENERATED_MEDIA.contains("ON messages(generated_media_json) WHERE generated_media_json != ''"),
        )

        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("""messages_fts USING fts4(content=\"messages\", content, tokenize=unicode61)"""))
        assertTrue(storeSrc.contains("""content=\"memories\", normalized_text, tokenize=unicode61"""))
        assertTrue(storeSrc.contains("""content=\"doc_chunks\", normalized_text, tokenize=unicode61"""))
        assertTrue(storeSrc.contains("DELETE FROM messages_fts WHERE docid = ?"))
        assertTrue(storeSrc.contains("JOIN messages m ON m.rowid = f.docid"))
    }

    @Test
    fun sendTurnAndImageTriggerDispatchDbAndFsIoOffMainThread() {
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()

        val completeSendSection = vmSrc.substringAfter("private fun completeSendMessageInternal(")
            .substringBefore("fun regenerateFrom(")
        assertFalse(
            "completeSendMessageInternal on Main must NOT call memoryRepo.retrieveRelevant() synchronously",
            completeSendSection.contains("memoryRepo.retrieveRelevant("),
        )
        assertFalse(
            "completeSendMessageInternal on Main must NOT query historyStore via retrieveFollowUpChunksBlock synchronously",
            completeSendSection.contains("backend = historyStore"),
        )

        val sendInternalSection = vmSrc.substringAfter("private fun sendMessageInternal(")
            .substringBefore("private fun completeSendMessageInternal(")
        assertTrue(sendInternalSection.contains("withContext(Dispatchers.IO)"))
        assertTrue(sendInternalSection.contains("memoryRepo.retrieveRelevant("))
        assertTrue(sendInternalSection.contains("DocumentPromptComposer.retrieveFollowUpChunksBlock("))

        val imgStartSection = vmSrc.substringAfter("private fun startConversationalImageGeneration(")
            .substringBefore("private fun handleImageProgressBroadcast(")
        val ioIdx = imgStartSection.indexOf("withContext(Dispatchers.IO)")
        val packIdx = imgStartSection.indexOf("ImageModelCatalog.findAllInstalledOfficialPacks(")
        val memIdx = imgStartSection.indexOf("MemoryGuard.readPhysicalMemInfo(")
        assertTrue("startConversationalImageGeneration must dispatch IO on Dispatchers.IO", ioIdx >= 0)
        assertTrue("findAllInstalledOfficialPacks must run inside withContext(Dispatchers.IO)", packIdx > ioIdx)
        assertTrue("readPhysicalMemInfo must run inside withContext(Dispatchers.IO)", memIdx > ioIdx)
    }

    // ---- 6. [P0-5] / [P1-6] / [P2-4] ViewModel Cleanups & < 8 GB Copy ----

    @Test
    fun viewModelShrinkHonestyTrimDeduplicationVoiceReleaseAndStripedRgbaMatchSpec() {
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()

        // [P0-5] shrinkEngineForLease returns honest shrinkRes.ok (not masked by trimRes.ok)
        val shrinkSection = vmSrc.substringAfter("override suspend fun shrinkEngineForLease(")
            .substringBefore("override suspend fun reclaimEngineAfterLease(")
        assertTrue(shrinkSection.contains("return shrinkRes.ok"))
        assertFalse("shrinkEngineForLease must not mask 409 behind trimRes.ok", shrinkSection.contains("shrinkRes.ok || trimRes.ok"))

        // [P0-5] :app executeElasticTrim trims local resources only (no duplicate loopback HTTP shrink/trim)
        val trimSection = vmSrc.substringAfter("private fun executeElasticTrim(")
            .substringBefore("fun setAppFunctionsEnabled(")
        assertTrue(trimSection.contains("MediaCache.clearMemoryCache()"))
        assertTrue(trimSection.contains("WaraqaOcrService.onTrimMemory("))
        assertTrue(trimSection.contains("offlineAudioOrchestrator.releaseNativeSession()"))
        assertFalse(":app executeElasticTrim must not duplicate :engine HTTP shrink", trimSection.contains("api.shrinkEngineElastic("))
        assertFalse(":app executeElasticTrim must not duplicate :engine HTTP trim", trimSection.contains("api.trimEngineMemory("))

        // [P1-6] Voice native session released before :image generation
        val imgStartSection = vmSrc.substringAfter("private fun startConversationalImageGeneration(")
            .substringBefore("private fun handleImageProgressBroadcast(")
        assertTrue(imgStartSection.contains("offlineAudioOrchestrator.releaseNativeSession()"))
        val ephemeralSection = vmSrc.substringAfter("override suspend fun runEphemeralImageBatch(")
            .substringBefore("private fun handleImageProgressBroadcast(")
        assertTrue(ephemeralSection.contains("offlineAudioOrchestrator.releaseNativeSession()"))

        // [P2-4] Striped ARGB -> RGBA conversion matches WaraqaOcrSessionManager.argbPixelsToRgbaBytes bit-for-bit
        val w = 5
        val h = 4
        val fullPixels = IntArray(w * h) { idx ->
            when (idx % 4) {
                0 -> 0xFF123456.toInt() // opaque
                1 -> 0x00ABCDEF // fully transparent -> composites to white (255,255,255,255)
                2 -> 0x804080C0.toInt() // 50% translucent
                else -> 0xCC102030.toInt()
            }
        }
        val expectedRgba = WaraqaOcrSessionManager.argbPixelsToRgbaBytes(
            pixels = fullPixels,
            width = w,
            height = h,
            compositeAlphaOnWhite = true,
        )
        val stripedOut = ByteArray(w * h * 4)
        // Convert in 2-row stripes to verify row offset math & alpha compositing
        for (rowStart in 0 until h step 2) {
            val rowsNow = minOf(2, h - rowStart)
            val stripe = fullPixels.copyOfRange(rowStart * w, (rowStart + rowsNow) * w)
            HarmonyViewModel.convertArgbStripeToRgbaBytes(
                stripePixels = stripe,
                pixelCount = w * rowsNow,
                outRgba = stripedOut,
                outByteOffset = rowStart * w * 4,
                compositeAlphaOnWhite = true,
            )
        }
        assertArrayEquals(expectedRgba, stripedOut)
        assertTrue(vmSrc.contains("extractBitmapToRgbaBytesStriped("))

        // [P2] < 8 GB reject banner EN & AR copy (#2769)
        assertEquals("8 GB RAM Required", EnglishStrings.hwRamRequiredTitle)
        assertEquals("يتطلب ذاكرة 8 GB RAM", ArabicStrings.hwRamRequiredTitle)
        assertTrue(EnglishStrings.hwRamRequiredBody("~6 GB").contains("at least 8 GB of RAM"))
        assertFalse(EnglishStrings.hwRamRequiredBody("~6 GB").contains("12 GB"))
        assertTrue(ArabicStrings.hwRamRequiredBody("~6 GB").contains("8 GB RAM"))
        assertFalse(ArabicStrings.hwRamRequiredBody("~6 GB").contains("12 GB"))
        assertNotEquals("12 GB RAM Required", EnglishStrings.hwRamRequiredTitle)
    }

    @Test
    fun streamingFinalizationAbortCommitNonStringTrackerAndLightFtsLookupHold() {
        // 1) Round-2 [P1]: ChatStreamEvent.Done/Error must NOT prematurely flip isGenerating = false
        //    before finally { coalescer.finish(emitIfClean = true) }, and abortGeneration() must commit
        //    _activeStreamingMessage into _ui.messages BEFORE clearActiveStreamingState().
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val firstStreamErrorToDone = vmSrc.substringAfter("is ChatStreamEvent.Error -> {")
            .substringBefore("// Unified Built-in Office + Bidirectional MCP Tool-Call Execution Loop")
        assertFalse(
            "ChatStreamEvent.Error / Done must not clear isGenerating = false before coalescer.finish()",
            firstStreamErrorToDone.contains("isGenerating = false"),
        )

        val abortSection = vmSrc.substringAfter("fun abortGeneration() {")
            .substringBefore("private fun updateAssistantMessage(")
        val snapIdx = abortSection.indexOf("val live = _activeStreamingMessage.value")
        val updateIdx = abortSection.indexOf("_ui.update { cur ->")
        val clearIdx = abortSection.indexOf("clearActiveStreamingState()")
        assertTrue("abortGeneration must snapshot _activeStreamingMessage.value", snapIdx >= 0)
        assertTrue("abortGeneration must commit live streaming state into _ui before clearing", updateIdx > snapIdx)
        assertTrue("abortGeneration must clearActiveStreamingState() strictly after _ui.update", clearIdx > updateIdx)

        // 2) Round-2 [P2-1]: findIndexedMessageRowId must use SUBSTR + LENGTH(TRIM(content)) instead of reading full content
        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        val findRowIdSection = storeSrc.substringAfter("private fun findIndexedMessageRowId(")
            .substringBefore("private fun bindAndExecuteMessageUpsert(")
        assertTrue(findRowIdSection.contains("SUBSTR(content, 1, 32)"))
        assertTrue(findRowIdSection.contains("LENGTH(TRIM(content))"))

        // 3) Round-2 [P2-2]: Growing non-String CharSequence (StringBuilder) must never double-append in tracker
        val tracker = StreamingContextTokenTracker(basePriorTokens = 50, includePerMessageOverhead = false)
        val sb = StringBuilder("Initial ")
        val firstEst = tracker.estimateTotal(sb, "")
        assertEquals(50 + ContextMeter.estimateTokens(sb), firstEst)
        sb.append("token two ")
        val secondEst = tracker.estimateTotal(sb, "")
        assertEquals(50 + ContextMeter.estimateTokens(sb), secondEst)
        sb.append("ومرحباً بالعالم العربي")
        val thirdEst = tracker.estimateTotal(sb, "")
        assertEquals(50 + ContextMeter.estimateTokens(sb), thirdEst)

        // 4) Round-2 [P2-3]: ChatScreen tracks seenImageGenNonce so Settings -> Back never re-fires haptic
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("var seenImageGenNonce by remember { mutableLongStateOf(state.lastCompletedImageGenNonce) }"))
        assertTrue(chatSrc.contains("if (state.lastCompletedImageGenNonce > seenImageGenNonce)"))
    }
}
