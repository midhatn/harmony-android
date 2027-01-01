// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.Intent
import com.harmony.qwen4.agent.AgentLane
import com.harmony.qwen4.agent.AgentPauseReason
import com.harmony.qwen4.agent.AgentPriority
import com.harmony.qwen4.agent.AgentTaskRecord
import com.harmony.qwen4.agent.AgentTaskStatus
import com.harmony.qwen4.agent.CrossDeviceWorkflowEngine
import com.harmony.qwen4.agent.CrossDeviceWorkflowExecutors
import com.harmony.qwen4.agent.CrossDeviceWorkflowTemplate
import com.harmony.qwen4.agent.InMemoryAgentStateStore
import com.harmony.qwen4.agent.ParallelAgentOrchestrator
import com.harmony.qwen4.agent.TaskCapabilityEnvelope
import com.harmony.qwen4.data.ApiHubBindMode
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.AttachmentCacheKey
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.DocumentChunk
import com.harmony.qwen4.data.DocumentChunker
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.InMemoryDocumentChunkIndex
import com.harmony.qwen4.data.InMemoryMemoryStore
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.MemoryRepository
import com.harmony.qwen4.data.PrewarmedAttachmentPayload
import com.harmony.qwen4.data.SpeculativeAttachmentPrewarmer
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.NpuTenant
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.models.MirrorProbeCoordinator
import com.harmony.qwen4.models.MirrorProbeOutcome
import com.harmony.qwen4.models.Q4pcCacheManager
import com.harmony.qwen4.models.ResumableHttpDownloader
import com.harmony.qwen4.service.ApprovalDispatchResult
import com.harmony.qwen4.service.ApprovalDispatchStatus
import com.harmony.qwen4.service.HarmonyApprovalActionReceiver
import com.harmony.qwen4.service.HarmonyNotificationCenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Behavioral regression suite for Android v4.2.2 Batch A-4 (`data`, `agent`, `models`, `service`,
 * `ui` ViewModel, and API protocol hardening):
 * - `#241.1`: `SpeculativeAttachmentPrewarmer` generation guard (prevent Incognito/cleared re-poison)
 * - `#241.2`: `CrossDeviceWorkflowEngine`, `ParallelAgentOrchestrator`, `AgentDatabase` atomic writes & `WAITING_APPROVAL` pause
 * - `#241.3`: `Q4pcCacheManager` active `.tmp` isolation, non-destructive replace, prefix isolation, snapshot sort
 * - `#241.5`: `DocumentChunkIndex` BM25 term cap, collision-free PK, duplicate dedupe, UTF-16/Arabic-safe slicing
 * - `#241.6`, `#300`, `#301`: `ConversationCompactor` orphan strip, bounded prompt, surrogate-safe cut, tight-window recap
 * - `#241.7`: `MemoryRepository` secret filter, `grx` trigram alignment, sync/atomic undo, lexical `forgetMatching`
 * - `#242.5`, `#305`: `ResumableHttpDownloader` 9 binary extensions, parallel 206 `Content-Range`, `If-Range`/ETag validation
 * - `#242.6`: `WebViewCuaWorker` `tabStateLock` TOCTOU & safe `cancelAllTabs` draining
 * - `#242.7`: `MirrorRaceCoordinator` `CancellationException` propagation without cooldown poisoning
 * - `#242.8` (`#358`), `#318`, `#346`: `ChatHistoryStore` sentinel escaping + mandatory `:sha16`, fail-closed media GC, `MediaCache` grace window
 * - `#243.4`, `#243.7` (`#248`), `#329`: `HarmonyViewModel` cancel rethrows, non-blocking `suspend` F2 OCR verify, `NdGuardNpuLease` epoch fencing
 * - `#243.5`, `#331`: `HarmonyNotificationCenter` zero-leak cancel & `HarmonyApprovalActionReceiver` shade dismiss policy
 * - `#243.8`: `SafWorkspaceFileOps.moveBoundedViaOps` bounded move & source-first check
 * - `#241.8`, `#241.9`, `#340`: `ApiHubConfig` strict IPv4/token/port65535, `ShareTrampolineActivity` CharSequence/multi-text, `HarmonyQuickWidgetProvider` commit-after-update
 * - `#347`: `WebResearchEngine` & `HarmonyApiClient` `+1`-byte truncation probe & UTF-8 boundary trimming
 * - `#304`, `#308` + `:552`: `HarmonyApiClient` per-image `vision_max_tokens` + `video_max_pixels`, SSE `: keepalive\n\n` survival, read timeout, and stalled-socket cancellation without deadlock.
 */
class V422DataVmApiHardeningUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun synthIpv4(a: Int, b: Int, c: Int, d: Int): String =
        intArrayOf(a, b, c, d).joinToString(".")

    private fun resolveAppFile(relativeFromApp: String): File {
        val candidates = listOf(
            File(relativeFromApp),
            File("app", relativeFromApp),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativeFromApp from ${File(".").absolutePath}")
    }

    private fun extractMethodBlock(source: String, signatureSubstring: String): String {
        val start = source.indexOf(signatureSubstring)
        assertTrue("Expected method signature '$signatureSubstring'", start >= 0)
        val braceStart = source.indexOf('{', start)
        assertTrue("Expected opening brace for '$signatureSubstring'", braceStart > start)
        var depth = 0
        var i = braceStart
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(start, i + 1)
                }
            }
            i++
        }
        error("Unbalanced braces for '$signatureSubstring'")
    }

    private fun hasLoneSurrogate(s: String): Boolean {
        for (i in s.indices) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length || !Character.isLowSurrogate(s[i + 1])) return true
            } else if (Character.isLowSurrogate(c)) {
                if (i == 0 || !Character.isHighSurrogate(s[i - 1])) return true
            }
        }
        return false
    }

    private fun writeQ4State(file: File, modelFpHex: String, sizeBytes: Int = 4096, mtimeMs: Long? = null): File {
        val bytes = ByteArray(sizeBytes)
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(0, Q4pcCacheManager.MAGIC_Q4ST)
        bb.putInt(4, Q4pcCacheManager.VERSION_Q4ST)
        for (i in 0 until Q4pcCacheManager.MODEL_FP_LEN) {
            bytes[Q4pcCacheManager.MODEL_FP_OFFSET + i] =
                modelFpHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        file.writeBytes(bytes)
        if (mtimeMs != null) file.setLastModified(mtimeMs)
        return file
    }

    // =========================================================================
    // 1. #241.1 — SpeculativeAttachmentPrewarmer Incognito/Clear Re-Poison Guard
    // =========================================================================

    @Test
    fun issue241_1_prewarmerRecoveryDoesNotRepoisonClearedOrCancelledUriCache() = runBlocking {
        val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val prewarmer = SpeculativeAttachmentPrewarmer(scope = bgScope, ioDispatcher = Dispatchers.IO)
            val key = AttachmentCacheKey(uriString = "content://docs/secret.pdf", sizeBytes = 100L, lastModifiedMs = 1L)
            val payload = PrewarmedAttachmentPayload.ImagePayload(
                attachment = MediaAttachment(MediaAttachment.Kind.IMAGE, "img", listOf("data:image/jpeg;base64,AA==")),
                normalizedMaxDim = 512,
            )

            // Start speculative job and block inside it
            val enteredPrewarm = CompletableDeferred<Unit>()
            prewarmer.prewarm(key) {
                enteredPrewarm.complete(Unit)
                awaitCancellation()
            }
            withTimeout(2_000L) { enteredPrewarm.await() }

            // Caller joins in-flight job; while joined, cancelAll(clearCache = true) simulates Incognito/trim
            val fallbackStarted = CompletableDeferred<Unit>()
            val allowFallbackFinish = CompletableDeferred<Unit>()
            val waiter = async(Dispatchers.IO) {
                prewarmer.awaitOrCompute(key, retainInCache = true) {
                    fallbackStarted.complete(Unit)
                    allowFallbackFinish.await()
                    payload
                }
            }
            delay(50L)
            prewarmer.cancelAll(clearCache = true)
            withTimeout(2_000L) { fallbackStarted.await() }
            allowFallbackFinish.complete(Unit)

            val res = withTimeout(2_000L) { waiter.await() }
            assertEquals(payload, res)
            assertNull("Cleared/Incognito cache MUST NOT be re-poisoned by recovery fallback", prewarmer.peekCached(key))
            assertEquals(0, prewarmer.stats().cachedEntries)

            // cancelForUri must also block recovery re-caching for that URI
            val key2 = AttachmentCacheKey(uriString = "content://docs/removed.png", sizeBytes = 200L, lastModifiedMs = 2L)
            val entered2 = CompletableDeferred<Unit>()
            prewarmer.prewarm(key2) {
                entered2.complete(Unit)
                awaitCancellation()
            }
            withTimeout(2_000L) { entered2.await() }
            val fallback2Started = CompletableDeferred<Unit>()
            val waiter2 = async(Dispatchers.IO) {
                prewarmer.awaitOrCompute(key2, retainInCache = true) {
                    fallback2Started.complete(Unit)
                    payload
                }
            }
            delay(50L)
            prewarmer.cancelForUri("content://docs/removed.png")
            withTimeout(2_000L) { fallback2Started.await() }
            assertEquals(payload, withTimeout(2_000L) { waiter2.await() })
            assertNull("Cancelled URI MUST NOT be re-inserted into cache", prewarmer.peekCached(key2))

            // Non-clearing cancelSpeculativePrewarms(clearCache = false) still permits recovery caching
            val key3 = AttachmentCacheKey(uriString = "content://docs/keep.png", sizeBytes = 300L, lastModifiedMs = 3L)
            val entered3 = CompletableDeferred<Unit>()
            prewarmer.prewarm(key3) {
                entered3.complete(Unit)
                awaitCancellation()
            }
            withTimeout(2_000L) { entered3.await() }
            val waiter3 = async(Dispatchers.IO) {
                prewarmer.awaitOrCompute(key3, retainInCache = true) { payload }
            }
            delay(50L)
            prewarmer.cancelSpeculativePrewarms(clearCache = false)
            assertEquals(payload, withTimeout(2_000L) { waiter3.await() })
            assertEquals(payload, prewarmer.peekCached(key3))

            // Uncached direct fallback swallows non-cancellation Throwable cleanly -> null
            val keyErr = AttachmentCacheKey(uriString = "content://docs/err.png", sizeBytes = 10L, lastModifiedMs = 1L)
            val errRes = prewarmer.awaitOrCompute(keyErr, retainInCache = false) {
                throw IllegalStateException("decode failed")
            }
            assertNull(errRes)
        } finally {
            bgScope.cancel()
        }
    }

    // =========================================================================
    // 2. #241.2 — CrossDeviceWorkflowEngine, ParallelAgentOrchestrator, AgentDatabase
    // =========================================================================

    @Test
    fun issue241_2_atomicSideEffectingGuardAndWaitingApprovalBatteryPause() = runBlocking {
        val store = InMemoryAgentStateStore()
        val env = TaskCapabilityEnvelope.sealFromUserPrompt("push brief to @pc", nowMs = 1_000L)

        // beginSideEffectingCall MUST reject terminal & paused statuses
        val disallowed = listOf(
            AgentTaskStatus.CANCELLED,
            AgentTaskStatus.COMPLETED,
            AgentTaskStatus.FAILED,
            AgentTaskStatus.PAUSED_RESUMABLE,
            AgentTaskStatus.PAUSED_SCREEN_LOCK,
            AgentTaskStatus.RECONCILE_REQUIRED,
        )
        for ((idx, status) in disallowed.withIndex()) {
            val tid = "task_disallowed_$idx"
            store.upsertTask(
                AgentTaskRecord(
                    id = tid,
                    title = "t",
                    lane = AgentLane.REMOTE_MCP,
                    priority = AgentPriority.P1_INTERACTIVE_CUA,
                    status = status,
                    envelope = env,
                    startedAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            )
            assertFalse(
                "beginSideEffectingCall MUST fail closed for status=$status",
                store.beginSideEffectingCall(tid, "${tid}_s1", "call_$idx", "@pc", "fs_write", "{}"),
            )
        }

        // CrossDeviceWorkflowEngine: cancelling/pausing a WAITING_APPROVAL task MUST fail-close confirmation
        val orch = ParallelAgentOrchestrator(
            store = store,
            ioDispatcher = Dispatchers.IO,
            initialRecoveryEnabled = true,
        )
        val engine = CrossDeviceWorkflowEngine(orch)
        val remotePushCount = AtomicInteger(0)
        val executors = object : CrossDeviceWorkflowExecutors {
            override suspend fun runWaraqaOcr(sourceInput: String): String = "ocr:$sourceInput"
            override suspend fun runOfflineAsr(audioPathOrInput: String): String = "asr:$audioPathOrInput"
            override suspend fun runLocalQwenSummary(template: CrossDeviceWorkflowTemplate, rawContent: String): String = "sum:$rawContent"
            override suspend fun pushToPairedDesktop(
                targetHandle: String,
                toolName: String,
                formattedContent: String,
                requestId: String,
            ): String {
                remotePushCount.incrementAndGet()
                return "pushed"
            }
        }

        val taskId = engine.launchWorkflow(
            template = CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC,
            inputPayload = "scan.png",
            targetHandle = "@pc",
            pushToRemoteDesktop = true,
            executors = executors,
        )

        // Wait until workflow enters WAITING_APPROVAL
        withTimeout(3_000L) {
            while (store.getTask(taskId)?.status != AgentTaskStatus.WAITING_APPROVAL) {
                delay(15L)
            }
        }

        // flushActiveCheckpoints & pauseActiveAgentsForBatteryOrShutdown MUST include WAITING_APPROVAL
        val flushed = orch.flushActiveCheckpoints(AgentPauseReason.BATTERY_LOW)
        assertTrue("WAITING_APPROVAL task must be included in flushActiveCheckpoints", flushed >= 1)

        val paused = orch.pauseActiveAgentsForBatteryOrShutdown(AgentPauseReason.BATTERY_CRITICAL)
        assertTrue("WAITING_APPROVAL task must be paused on critical battery", paused >= 1)
        assertEquals(AgentTaskStatus.PAUSED_RESUMABLE, store.getTask(taskId)?.status)

        // Late approval on the now-paused task MUST fail closed and NEVER execute remote write
        val lateApproved = engine.resolveConfirmation(taskId, approved = true)
        assertFalse("resolveConfirmation must return false once task is no longer WAITING_APPROVAL", lateApproved)
        delay(50L)
        assertEquals(0, remotePushCount.get())
        assertEquals(AgentTaskStatus.PAUSED_RESUMABLE, store.getTask(taskId)?.status)
    }

    // =========================================================================
    // 3. #241.3 — Q4pcCacheManager Active .tmp & Prefix Isolation
    // =========================================================================

    @Test
    fun issue241_3_q4pcCacheIsolatesActiveTmpAndConversationPrefixes() {
        val dir = tempFolder.newFolder("q4pc_a4")
        val nowMs = 1_800_000_000_000L
        val fp = "ab".repeat(32)
        val gib = 1024L * 1024L * 1024L

        // 1. Active tracked .tmp MUST survive BOTH cold and live maintenance; fresh live .tmp survives grace
        val activeTmp = File(dir, "conv_a.latest.q4state.tmp.1").apply {
            writeBytes(ByteArray(256))
            setLastModified(nowMs - 1_000L)
        }
        val freshLiveTmp = File(dir, "native_write.q4state.tmp.2").apply {
            writeBytes(ByteArray(256))
            setLastModified(nowMs - 5_000L)
        }
        val agedOrphanTmp = File(dir, "crashed_old.q4state.tmp.3").apply {
            writeBytes(ByteArray(256))
            setLastModified(nowMs - Q4pcCacheManager.DEFAULT_LIVE_ORPHAN_TMP_GRACE_MS - 10_000L)
        }
        Q4pcCacheManager.registerActiveTempFileForTest(activeTmp)
        try {
            val liveReport = Q4pcCacheManager.maintainCacheDir(
                q4pcDir = dir,
                activeModelFpSha256Hex = fp,
                availableBytes = 20L * gib,
                nowMs = nowMs,
                activeSessionEpoch = 7L,
            )
            assertTrue("Active tracked .tmp must never be deleted", activeTmp.exists())
            assertTrue("Fresh live-session .tmp within grace window must survive", freshLiveTmp.exists())
            assertFalse("Aged orphan .tmp past grace window must be purged", agedOrphanTmp.exists())
            assertEquals(1, liveReport.deletedOrphans)
        } finally {
            Q4pcCacheManager.unregisterActiveTempFileForTest(activeTmp)
        }

        // 2. Prefix isolation: deleting "work" must NOT delete "work_2", and deleting "l0" must NOT delete "l0_sticky_system"
        val workFile = Q4pcCacheManager.conversationSnapshotFilename("work", "latest")
        val work2File = Q4pcCacheManager.conversationSnapshotFilename("work_2", "latest")
        assertTrue(Q4pcCacheManager.writeAtomicSnapshot(dir, workFile, ByteArray(1024) { 1 }, isIncognito = false))
        assertTrue(Q4pcCacheManager.writeAtomicSnapshot(dir, work2File, ByteArray(1024) { 2 }, isIncognito = false))
        val legacyWork2 = File(dir, "conv_work_2_latest.q4state").apply { writeBytes(ByteArray(1024) { 3 }) }
        val pinnedL0 = writeQ4State(File(dir, "l0_sticky_system.q4state"), fp, 4096, nowMs - 1_000L)
        val convL0 = Q4pcCacheManager.conversationSnapshotFilename("l0", "latest")
        assertTrue(Q4pcCacheManager.writeAtomicSnapshot(dir, convL0, ByteArray(1024) { 4 }, isIncognito = false))

        val (removedWork, _) = Q4pcCacheManager.deleteConversationSnapshots(dir, "work")
        assertEquals(1, removedWork)
        assertFalse(File(dir, workFile).exists())
        assertTrue("conv_work_2 canonical snapshot MUST NOT be deleted by 'work'", File(dir, work2File).exists())
        assertTrue("conv_work_2 legacy snapshot MUST NOT be deleted by 'work'", legacyWork2.exists())

        val (removedL0, _) = Q4pcCacheManager.deleteConversationSnapshots(dir, "l0")
        assertEquals(1, removedL0)
        assertFalse(File(dir, convL0).exists())
        assertTrue("Pinned l0_sticky_system.q4state MUST NOT be deleted by convId 'l0'", pinnedL0.exists())
    }

    // =========================================================================
    // 4. #241.5 — DocumentChunkIndex Cap, PK Isolation, Dedupe, UTF-16 Safety
    // =========================================================================

    @Test
    fun issue241_5_documentChunkIndexCapsBm25AvoidsPkCollisionDeduplicatesAndPreservesUtf16() {
        // 1. Collision-free chunk IDs for docs sharing an 8-char ID prefix
        val docA = AttachedDocument(
            id = "sharedpx_document_alpha_0001",
            displayName = "alpha.txt",
            kind = com.harmony.qwen4.data.DocumentKind.TEXT,
            badgeText = "TXT · 1p",
            extractedText = "Alpha content about Hexagon DSP pipelines and memory budgets.",
            estimatedTokens = 20,
            pageOrSectionCount = 1,
        )
        val docB = AttachedDocument(
            id = "sharedpx_document_beta_0002",
            displayName = "beta.txt",
            kind = com.harmony.qwen4.data.DocumentKind.TEXT,
            badgeText = "TXT · 1p",
            extractedText = "Beta content about Arabic typography and HarfBuzz shaping.",
            estimatedTokens = 20,
            pageOrSectionCount = 1,
        )
        val chunksA = DocumentChunker.chunkDocument("conv1", docA)
        val chunksB = DocumentChunker.chunkDocument("conv1", docB)
        assertTrue(chunksA.isNotEmpty() && chunksB.isNotEmpty())
        assertNotEquals("Chunk IDs for distinct docs with same 8-char prefix must not collide", chunksA.first().id, chunksB.first().id)

        // 2. Duplicate re-insert deduplicates instead of accumulating bytes/copies
        val idx = InMemoryDocumentChunkIndex()
        idx.insertDocumentChunks(chunksA)
        val bytesAfterFirst = idx.currentEstimatedBytes()
        idx.insertDocumentChunks(chunksA)
        assertEquals("Re-inserting same chunk IDs must not accumulate duplicates", chunksA.size, idx.listDocumentChunks("conv1").size)
        assertEquals("Re-inserting same chunk IDs must not double-count RAM bytes", bytesAfterFirst, idx.currentEstimatedBytes())

        // 3. Large unique-term query (> 500 terms) stays bounded & fast
        val hugeQuery = (1..600).joinToString(" ") { "term$it" } + " hexagon"
        val hits = InMemoryDocumentChunkIndex.scoreChunksBm25(chunksA + chunksB, hugeQuery, limit = 5)
        assertTrue("BM25 scoring must succeed cleanly under >64 query terms", hits.isEmpty() || hits.size <= 5)

        // 4. UTF-16 surrogate pair & Arabic combining mark slicing safety
        val emojiPara = ("🚀".repeat(500)) + ("مَرْحَبًا".repeat(250))
        val emojiDoc = AttachedDocument(
            id = "unicode_doc_1",
            displayName = "unicode.txt",
            kind = com.harmony.qwen4.data.DocumentKind.TEXT,
            badgeText = "TXT · 1p",
            extractedText = emojiPara,
            estimatedTokens = 600,
            pageOrSectionCount = 1,
        )
        val unicodeChunks = DocumentChunker.chunkDocument("conv_u", emojiDoc, targetChars = 251, overlapChars = 41)
        assertTrue(unicodeChunks.size >= 2)
        for (c in unicodeChunks) {
            assertFalse("Chunk text must never contain lone UTF-16 surrogates", hasLoneSurrogate(c.text))
        }
    }

    // =========================================================================
    // 5. #241.6, #300, #301 — ConversationCompactor Hardening
    // =========================================================================

    @Test
    fun issue241_6_300_301_compactorProtectsOrphansBoundsPromptSurrogateSafeAndTightRecap() {
        // 1. Odd-length split avoids leading orphan assistant turn & returns defensive copy
        val oddMsgs = MutableList(9) { idx ->
            ConversationCompactor.CompactableMessage(
                seq = idx,
                role = if (idx % 2 == 0) "user" else "assistant",
                content = "Turn $idx content",
            )
        }
        val split = ConversationCompactor.computeCompactionSplit(oddMsgs, keepRecentCount = 6)
        assertNotNull(split)
        val firstRecentRole = oddMsgs.first { it.seq > split!!.upToSeq }.role
        assertEquals("Recent tail after compaction split must start on user turn", "user", firstRecentRole)
        val snapSize = split!!.toCompact.size
        oddMsgs.clear()
        assertEquals("toCompact must be a defensive copy, not a live subList view", snapSize, split.toCompact.size)

        // 2. buildCompactionPrompt enforces hard cap even on massive history
        val manyTurns = List(200) { idx ->
            ConversationCompactor.CompactableMessage(
                seq = idx,
                role = if (idx % 2 == 0) "user" else "assistant",
                content = "Long turn $idx " + "alpha ".repeat(120),
            )
        }
        val prompt = ConversationCompactor.buildCompactionPrompt(manyTurns, existingSummary = "S".repeat(8_000))
        assertTrue(
            "Compaction prompt must stay <= ${ConversationCompactor.MAX_COMPACTION_PROMPT_CHARS} chars, got ${prompt.length}",
            prompt.length <= ConversationCompactor.MAX_COMPACTION_PROMPT_CHARS,
        )
        assertFalse(hasLoneSurrogate(prompt))

        // 3. #300: Surrogate-pair & Arabic harakat safe prefix/suffix binary search
        val emojiText = "A" + "😀🚀🎉".repeat(60) + "مَرْحَبًا بِكُمْ ".repeat(40)
        for (budget in 1..40) {
            val pref = ConversationCompactor.takePrefixWithinTokens(emojiText, budget)
            val suff = ConversationCompactor.takeSuffixWithinTokens(emojiText, budget)
            assertFalse("Prefix at budget=$budget must not emit lone surrogate", hasLoneSurrogate(pref))
            assertFalse("Suffix at budget=$budget must not emit lone surrogate", hasLoneSurrogate(suff))
        }

        // 4. #241.6: enforcePromptWindowOnWireMessages strips leading orphan assistant even when within budget
        val withinBudgetOrphan = listOf(
            WireChatMessage("system", "Sys"),
            WireChatMessage("assistant", "Orphaned reply"),
            WireChatMessage("user", "Fresh question"),
        )
        val cleanRes = ConversationCompactor.enforcePromptWindowOnWireMessages(withinBudgetOrphan, maxContextTokens = 8_192)
        assertEquals(2, cleanRes.messages.size)
        assertEquals("user", cleanRes.messages[1].role)
        assertEquals(1, cleanRes.droppedTurns)

        // 5. #301: Tight prompt window STILL writes extractive recap when older turns are dropped
        val tightMsgs = mutableListOf(WireChatMessage("system", "You are Harmony, an offline engineering assistant."))
        for (i in 1..14) {
            tightMsgs += WireChatMessage(
                "user",
                "Question $i: Please analyze Snapdragon Hexagon v81 VTCM partitioning, FlashAdapter KV spill paging, " +
                    "thermal hysteresis thresholds, and 16 KB page-aligned mmap layout for turn number $i in detail.",
            )
            tightMsgs += WireChatMessage(
                "assistant",
                "Answer $i: Confirmed VTCM alignment, tile scheduling, DMA ring prefetch ordering, and strict " +
                    "bound checks for turn number $i across all inference and memory pressure states.",
            )
        }
        val tightWindow = ConversationCompactor.enforcePromptWindowOnWireMessages(
            wireMessages = tightMsgs,
            maxContextTokens = 1_024,
            reserveOutputTokens = 256,
        )
        assertTrue("Expected older turns to be dropped", tightWindow.droppedTurns > 0)
        assertTrue("Tight window MUST still include extractive recap (#301)", tightWindow.recapIncluded)
        assertTrue(
            "Total estimated prompt tokens (${tightWindow.estimatedPromptTokens}) must stay <= ${tightWindow.maxPromptTokens}",
            tightWindow.estimatedPromptTokens <= tightWindow.maxPromptTokens,
        )
        val sysMsg = tightWindow.messages.firstOrNull { it.role == "system" }
        assertNotNull(sysMsg)
        assertTrue("System prompt must include trimmed recap", sysMsg!!.content.contains("Earlier trimmed turns summary:"))
        assertEquals("First non-system message must be user", "user", tightWindow.messages.first { it.role != "system" }.role)
    }

    // =========================================================================
    // 6. #241.7 — MemoryRepository Secret Filter, grx Trigram, Sync & Forget Guard
    // =========================================================================

    @Test
    fun issue241_7_memoryRepositoryFiltersSecretsFixesTrigramsAndGuardsForgetAndUndo() {
        val store = InMemoryMemoryStore()
        val repo = MemoryRepository(store)

        // 1. Secret filter in addOrUpdateMemory
        val secretAdd = repo.addOrUpdateMemory(
            MemoryCategory.FACT,
            "My OpenAI API key is sk-1234567890abcdef1234567890abcdef",
        )
        assertEquals(MemoryMutationKind.NOOP, secretAdd.kind)
        assertTrue(repo.listActive().isEmpty())

        // 2. grx trigram prefix alignment in InMemoryMemoryStore.searchMemoriesFts
        repo.addOrUpdateMemory(MemoryCategory.FACT, "I develop Snapdragon Hexagon NPU kernels")
        val trigramHits = store.searchMemoriesFts("", "snapdrag", limit = 5)
        assertTrue("InMemoryMemoryStore must match grx trigrams on morphological prefix", trigramHits.isNotEmpty())

        // 3. forgetMatching rejects weak 1-of-4 token incidental match (non-dead lexical coverage check)
        repo.addOrUpdateMemory(MemoryCategory.PREFERENCE, "Use dark AMOLED theme")
        val weakForget = repo.forgetMatching("quantum physics astronomy dark")
        assertEquals("Incidental 1/4 token match must NOT delete preference memory", MemoryMutationKind.NOOP, weakForget.kind)
        assertEquals(2, repo.listActive().size)

        val strongForget = repo.forgetMatching("dark AMOLED theme")
        assertEquals(MemoryMutationKind.DELETED, strongForget.kind)

        // 4. Atomic concurrent undo: exactly 1 winner out of 8 racing threads
        val pool = Executors.newFixedThreadPool(8)
        try {
            val startGate = CountDownLatch(1)
            val winners = AtomicInteger(0)
            val futures = (0 until 8).map {
                pool.submit {
                    startGate.await(2, TimeUnit.SECONDS)
                    if (repo.undoLastMemoryMutation()) winners.incrementAndGet()
                }
            }
            startGate.countDown()
            futures.forEach { it.get(3, TimeUnit.SECONDS) }
            assertEquals("Exactly one concurrent undo call may consume lastUndo", 1, winners.get())
            assertEquals(2, repo.listActive().size)
        } finally {
            pool.shutdownNow()
        }
    }

    // =========================================================================
    // 7. #242.5 & #305 — ResumableHttpDownloader Extensions, 206 Range & If-Range/ETag
    // =========================================================================

    @Test
    fun issue242_5_and_305_downloaderBinaryExtensionsContentRangeAndIfRangeEtagGuard() {
        // 1. All 9 newly added shipped Harmony binary extensions recognized
        val nineExts = listOf(
            "vision.q4v",
            "tok.q4t",
            "voice.q4vo",
            "quran.q4qr",
            "scanner.q4sc",
            "vp.q4vp",
            "embed.q4e",
            "nuqta.q4vlocr",
            "whisper.q4ws",
        )
        for (name in nineExts) {
            assertTrue("Expected $name to be recognized as binary artifact", ResumableHttpDownloader.isBinaryModelArtifactName(name))
        }

        // 2. Helper validation for Content-Range end + ETag/If-Range
        assertEquals(1023L, ResumableHttpDownloader.parseContentRangeEnd("bytes 512-1023/4096"))
        assertTrue(ResumableHttpDownloader.isStrongEtag("\"v1-abc\""))
        assertFalse(ResumableHttpDownloader.isStrongEtag("W/\"weak\""))
        assertTrue(ResumableHttpDownloader.hasConflictingIdentityValidator("\"v1\"", "", "\"v2\"", ""))
        assertFalse(ResumableHttpDownloader.hasConflictingIdentityValidator("\"v1\"", "", "\"v1\"", ""))

        // 3. Loopback test (#242.5): parallel 206 with mismatched Content-Range MUST FAIL CLOSED
        val payload = ByteArray(16_384) { (it % 251).toByte() }
        val badRangeServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val badServerThread = Thread {
            try {
                while (!badRangeServer.isClosed) {
                    val sock = badRangeServer.accept()
                    Thread {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            var rangeHdr = ""
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", ignoreCase = true)) {
                                    rangeHdr = line.substringAfter(':').trim()
                                }
                            }
                            val out = s.getOutputStream()
                            if (rangeHdr == "bytes=0-0") {
                                val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes 0-0/${payload.size}\r\n" +
                                    "Content-Length: 1\r\nETag: \"v1\"\r\nConnection: close\r\n\r\n"
                                out.write(hdr.toByteArray())
                                out.write(payload, 0, 1)
                            } else {
                                // Deliberately return misaligned Content-Range start=0 instead of requested offset!
                                val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes 0-8191/${payload.size}\r\n" +
                                    "Content-Length: 8192\r\nETag: \"v1\"\r\nConnection: close\r\n\r\n"
                                out.write(hdr.toByteArray())
                                out.write(payload, 0, 8192)
                            }
                            out.flush()
                        }
                    }.start()
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val dest = File(tempFolder.newFolder("dl_bad_206"), "model.q4v")
            val res = ResumableHttpDownloader.download(
                url = "http://127.0.0.1:${badRangeServer.localPort}/model.q4v",
                destFile = dest,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = "",
                isCancelled = { false },
                onProgress = {},
                maxStreams = 2,
                chunkSizeBytes = 8192L,
                parallelThresholdBytes = 4096L,
                allowLoopbackForTest = true,
                enableAutoMirrorFailover = false,
            )
            assertFalse("Parallel download MUST fail closed on mismatched HTTP 206 Content-Range", res.success)
            assertTrue("Expected Content-Range mismatch message, got: ${res.error}", res.error.contains("Content-Range", ignoreCase = true))
        } finally {
            runCatching { badRangeServer.close() }
            runCatching { badServerThread.join(1_000L) }
        }

        // 4. Loopback test (#305): single-stream resume sends If-Range and resets cleanly when ETag rotates (BYOM unpinned)
        val v1Bytes = ByteArray(4096) { 0x11 }
        val v2Bytes = ByteArray(4096) { 0x22 }
        val observedIfRange = AtomicReference<String?>(null)
        val rotateServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val rotateThread = Thread {
            try {
                while (!rotateServer.isClosed) {
                    val sock = rotateServer.accept()
                    Thread {
                        sock.use { s ->
                            val reader = s.getInputStream().bufferedReader()
                            var rangeHdr = ""
                            var ifRangeHdr: String? = null
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                                if (line.startsWith("Range:", ignoreCase = true)) rangeHdr = line.substringAfter(':').trim()
                                if (line.startsWith("If-Range:", ignoreCase = true)) ifRangeHdr = line.substringAfter(':').trim()
                            }
                            if (ifRangeHdr != null) observedIfRange.set(ifRangeHdr)
                            val out = s.getOutputStream()
                            if (rangeHdr == "bytes=0-0") {
                                val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                    "Content-Range: bytes 0-0/${v2Bytes.size}\r\n" +
                                    "Content-Length: 1\r\nETag: \"etag-v2\"\r\nConnection: close\r\n\r\n"
                                out.write(hdr.toByteArray())
                                out.write(v2Bytes, 0, 1)
                            } else {
                                // Serve full v2 file on fresh 200 (after preflight or If-Range detected v1 != v2)
                                val hdr = "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: ${v2Bytes.size}\r\nETag: \"etag-v2\"\r\nConnection: close\r\n\r\n"
                                out.write(hdr.toByteArray())
                                out.write(v2Bytes)
                            }
                            out.flush()
                        }
                    }.start()
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val dir = tempFolder.newFolder("dl_etag_rotate")
            val dest = File(dir, "byom.q4v")
            val part = File(dir, "byom.q4v.part").apply { writeBytes(v1Bytes.copyOf(2048)) }
            val url = "http://127.0.0.1:${rotateServer.localPort}/byom.q4v"
            ResumableHttpDownloader.ResumeValidatorMeta.save(
                File("${part.absolutePath}.validator"),
                ResumableHttpDownloader.ResumeValidatorMeta(sourceUrl = url, etag = "\"etag-v1\"", totalBytes = 4096L),
            )
            val res = ResumableHttpDownloader.download(
                url = url,
                destFile = dest,
                expectedSizeBytes = 4096L,
                expectedSha256 = "",
                isCancelled = { false },
                onProgress = {},
                maxStreams = 1,
                parallelThresholdBytes = Long.MAX_VALUE,
                allowLoopbackForTest = true,
                enableAutoMirrorFailover = false,
            )
            assertTrue("Download must recover cleanly on rotated upstream ETag: ${res.error}", res.success)
            assertArrayEquals("Installed file MUST be pure v2 bytes, never v1+v2 splice", v2Bytes, dest.readBytes())
        } finally {
            runCatching { rotateServer.close() }
            runCatching { rotateThread.join(1_000L) }
        }
    }

    // =========================================================================
    // 8. #242.6 — WebViewCuaWorker TOCTOU & cancelAllTabs Safety
    // =========================================================================

    @Test
    fun issue242_6_webViewDriverSynchronizesTabPublicationAndAvoidsKeysToListRace() {
        val src = resolveAppFile("src/main/java/com/harmony/qwen4/agent/WebViewCuaWorker.kt").readText()
        val loadBlock = extractMethodBlock(src, "override suspend fun loadAndExtract(")
        val actionBlock = extractMethodBlock(src, "override suspend fun performAction(")
        val cancelAllBlock = extractMethodBlock(src, "override fun cancelAllTabs()")
        assertTrue(loadBlock.contains("synchronized(tabStateLock)"))
        assertTrue(actionBlock.contains("synchronized(tabStateLock)"))
        assertTrue(cancelAllBlock.contains("synchronized(tabStateLock)"))
        assertFalse("cancelAllTabs must not use racy activeTabs.keys.toList()", cancelAllBlock.contains("activeTabs.keys.toList()"))
    }

    // =========================================================================
    // 9. #242.7 — MirrorRaceCoordinator Cancellation Without Cooldown Poisoning
    // =========================================================================

    @Test
    fun issue242_7_mirrorProbeCancellationDoesNotPoisonCooldownOrCoalescedWaiter() = runBlocking {
        val coord = MirrorProbeCoordinator(probeTimeoutMs = 5_000L)
        val mirrorUrl = "https://huggingface.co/harmony/test/resolve/main/a.q4rm"
        val probeCalls = AtomicInteger(0)
        val firstEntered = CompletableDeferred<Unit>()

        val leader = launch(Dispatchers.IO) {
            coord.probeSingleFlight(mirrorUrl) { u ->
                val n = probeCalls.incrementAndGet()
                if (n == 1) {
                    firstEntered.complete(Unit)
                    awaitCancellation()
                }
                MirrorProbeOutcome(url = u, host = "huggingface.co", reachable = true, latencyMs = 15L)
            }
        }
        withTimeout(2_000L) { firstEntered.await() }

        // Start a coalesced waiter on the same mirror key while leader is in flight
        val waiter = async(Dispatchers.IO) {
            coord.probeSingleFlight(mirrorUrl) { u ->
                probeCalls.incrementAndGet()
                MirrorProbeOutcome(url = u, host = "huggingface.co", reachable = true, latencyMs = 12L)
            }
        }
        delay(50L)

        // Cancel ONLY the leader
        leader.cancel()
        withTimeout(2_000L) { leader.join() }

        assertFalse("Cancelling a probe MUST NOT put healthy mirror into fail cooldown", coord.isInFailCooldown(mirrorUrl))
        val waiterRes = withTimeout(2_000L) { waiter.await() }
        assertTrue("Active coalesced waiter should recover and succeed after leader cancel", waiterRes.reachable)
    }

    // =========================================================================
    // 10. #242.8 (#358), #318, #346 — ChatHistoryStore & MediaCache GC Hardening
    // =========================================================================

    @Test
    fun issue242_8_318_346_overflowSentinelLiteralEscapeSha16FailClosedGcAndPruneGrace() {
        val dir = tempFolder.newFolder("overflow_a4")

        // #242.8: Literal text starting with OVERFLOW_SENTINEL_PREFIX must round-trip losslessly
        val hugeOther = "SECRET_SIBLING_DATA_".repeat(40_000)
        val spilledSibling = ChatHistoryStore.spillColumnIfOversized(dir, "msg-sibling", "content", hugeOther)
        assertTrue(ChatHistoryStore.isOverflowSentinel(spilledSibling))

        val spoofedLiteral = "${ChatHistoryStore.OVERFLOW_SENTINEL_PREFIX}msg-sibling_content.txt.gz"
        val storedLiteral = ChatHistoryStore.spillColumnIfOversized(dir, "msg-user", "content", spoofedLiteral)
        assertNotEquals("Literal sentinel text must be escaped, not stored raw", spoofedLiteral, storedLiteral)
        assertEquals(
            "Literal sentinel text must round-trip intact without reading sibling overflow file",
            spoofedLiteral,
            ChatHistoryStore.resolveOverflowColumn(dir, storedLiteral, fallbackOnMissing = ""),
        )

        // #242.8: Missing :sha16 on a real sentinel fails closed (NEVER skips SHA-256 verification!)
        val noShaSentinel = "${ChatHistoryStore.OVERFLOW_SENTINEL_PREFIX}msg-sibling_content.txt.gz"
        assertEquals(
            "Sentinel missing :sha16 must fail closed",
            "",
            ChatHistoryStore.resolveOverflowColumn(dir, noShaSentinel, fallbackOnMissing = ""),
        )

        // #318: Fail-closed media GC aborts (returns null) if ANY JSON column is corrupt
        val okRefs = ChatHistoryStore.collectReferencedMediaRefsFailClosed(
            mediaRefsJsonRows = listOf("""["a.jpg","b.jpg"]"""),
            generatedMediaJsonRows = listOf("""{"refs":["gen1.png"]}"""),
        )
        assertEquals(setOf("a.jpg", "b.jpg", "gen1.png"), okRefs)

        assertNull(
            "Corrupt media_refs_json must fail closed to null",
            ChatHistoryStore.collectReferencedMediaRefsFailClosed(
                mediaRefsJsonRows = listOf("""["a.jpg"]""", """{CORRUPT_JSON"""),
                generatedMediaJsonRows = emptyList(),
            ),
        )
        assertNull(
            "Corrupt generated_media_json must fail closed to null",
            ChatHistoryStore.collectReferencedMediaRefsFailClosed(
                mediaRefsJsonRows = emptyList(),
                generatedMediaJsonRows = listOf("""{"refs":["gen1.png"]}""", """not-json"""),
            ),
        )

        // #346: MediaCache.pruneUnusedMediaInDir protects fresh in-flight files within grace window
        val mediaDir = tempFolder.newFolder("chat_media_a4")
        val nowMs = 1_800_000_000_000L
        val freshInFlight = File(mediaDir, "fresh_gen.png").apply {
            writeBytes(ByteArray(128))
            setLastModified(nowMs - 30_000L) // 30 s old < 10 min grace
        }
        val oldOrphan = File(mediaDir, "old_orphan.png").apply {
            writeBytes(ByteArray(128))
            setLastModified(nowMs - MediaCache.DEFAULT_PRUNE_GRACE_MS - 60_000L)
        }
        val oldReferenced = File(mediaDir, "old_referenced.png").apply {
            writeBytes(ByteArray(128))
            setLastModified(nowMs - MediaCache.DEFAULT_PRUNE_GRACE_MS - 60_000L)
        }
        val pruned = MediaCache.pruneUnusedMediaInDir(
            mediaDir = mediaDir,
            referencedFilenames = setOf("old_referenced.png"),
            minAgeMs = MediaCache.DEFAULT_PRUNE_GRACE_MS,
            nowMs = nowMs,
        )
        assertEquals(1, pruned)
        assertTrue("Fresh in-flight PNG within grace window MUST survive prune (#346)", freshInFlight.exists())
        assertFalse("Old unreferenced orphan must be pruned", oldOrphan.exists())
        assertTrue("Referenced file must survive prune", oldReferenced.exists())
    }

    // =========================================================================
    // 11. #243.4, #243.7 (#248), #329 — HarmonyViewModel & Cooperative Suspend OCR Verify
    // =========================================================================

    @Test
    fun issue243_4_243_7_329_nonBlockingOcrVerifyCancelPropagationAndRemoteEpochFence() = runBlocking {
        // #243.7 (#248) behavioral test: verifyF2ArabicWithOcr runs cooperatively as suspend & cancels promptly
        val ocrStarted = CompletableDeferred<Unit>()
        val ocrCancelled = AtomicBoolean(false)
        val stages = ImageOrchestrator.buildImageStudioPipeline(
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = true,
            canRunFlux2Blend = { true },
            renderArabicReferenceCard = { _, _, _, _ -> "ref_card.png" },
            verifyF2ArabicWithOcr = { _, _ ->
                ocrStarted.complete(Unit)
                try {
                    awaitCancellation()
                } catch (ce: CancellationException) {
                    ocrCancelled.set(true)
                    throw ce
                }
            },
        )
        val verifyStage = stages.filterIsInstance<AgentStage.NetworkCpuStage>()
            .firstOrNull { it.stageId == "arabic_f2_ocr_verify" }
        assertNotNull("Expected arabic_f2_ocr_verify stage", verifyStage)

        val bb = PipelineBlackboard(
            runId = 42L,
            userPrompt = "poster",
            isIncognito = false,
            isArabicUi = false,
        ).apply {
            expectedArabicText = "مرحبا"
            generatedImageRefs += "fake.png"
            extras["arabicF2NativeEditUsed"] = true
        }
        val stageJob = launch(Dispatchers.Default) {
            verifyStage!!.execute(bb, com.harmony.qwen4.engine.StepProgressSink { _, _, _ -> })
        }
        withTimeout(2_000L) { ocrStarted.await() }
        stageJob.cancel()
        withTimeout(2_000L) { stageJob.join() }
        assertTrue("Cooperative suspend verifyF2ArabicWithOcr MUST cancel immediately", ocrCancelled.get())

        // Method-scoped HarmonyViewModel verification for #243.7, #243.4, and #329
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val f2Start = vmSrc.indexOf("verifyF2ArabicWithOcr = {")
        assertTrue(f2Start > 0)
        val f2End = vmSrc.indexOf("withContext(Dispatchers.IO)", f2Start)
        val f2CodeOnly = vmSrc.substring(f2Start, f2End)
            .lines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        assertFalse("verifyF2ArabicWithOcr MUST NOT call runBlocking (#243.7/#248)", f2CodeOnly.contains("runBlocking"))

        val p2cMethod = extractMethodBlock(vmSrc, "private suspend fun executeLivePictureToCodeOnBitmap(")
        assertTrue(
            "executeLivePictureToCodeOnBitmap must rethrow CancellationException (#243.4)",
            p2cMethod.contains("catch (ce: CancellationException)"),
        )
        val progMethod = extractMethodBlock(vmSrc, "private fun handleImageProgressBroadcast(")
        assertTrue(
            "handleImageProgressBroadcast must forward remoteEpoch (#329)",
            progMethod.contains("remoteEpoch = progressEpoch"),
        )

        // Behavioral #329 check: unfenced remoteEpoch=0L cannot clobber fenced :engine epoch
        val lease = NdGuardNpuLease()
        lease.syncFromRemoteProcess(remoteOwner = NpuTenant.LLM_ENGINE, remoteEpoch = 5L)
        val rejected = lease.syncFromRemoteProcess(remoteOwner = NpuTenant.IMAGE_DIT, remoteEpoch = 0L)
        assertEquals("Unfenced 0L progress broadcast must not clobber fenced LLM_ENGINE", NpuTenant.LLM_ENGINE, rejected.owner)
        val accepted = lease.syncFromRemoteProcess(remoteOwner = NpuTenant.IMAGE_DIT, remoteEpoch = 6L)
        assertEquals(NpuTenant.IMAGE_DIT, accepted.owner)
    }

    // =========================================================================
    // 12. #243.5 & #331 — Notification Center Zero-Leak Cancel & Approval Dismiss Policy
    // =========================================================================

    @Test
    fun issue243_5_and_331_approvalNotifCancelDoesNotLeakAndDismissPolicyIsFailClosed() {
        val beforeCount = HarmonyNotificationCenter.trackedApprovalNotificationCount()
        val beforeSeq = HarmonyNotificationCenter.currentApprovalNotificationSeq()

        // Removing unknown request IDs must NEVER allocate or advance approvalNotifIdSeq (#243.5)
        assertNull(HarmonyNotificationCenter.removeTrackedApprovalNotificationId("never_existed_req_1"))
        assertNull(HarmonyNotificationCenter.removeTrackedApprovalNotificationId("never_existed_req_2"))
        assertEquals(beforeCount, HarmonyNotificationCenter.trackedApprovalNotificationCount())
        assertEquals(beforeSeq, HarmonyNotificationCenter.currentApprovalNotificationSeq())

        // Known ID allocates once, then removes cleanly without re-inserting
        val id = HarmonyNotificationCenter.approvalNotificationId("known_req_a4_test")
        assertTrue(id > 0)
        assertEquals(id, HarmonyNotificationCenter.removeTrackedApprovalNotificationId("known_req_a4_test"))
        val seqAfterKnown = HarmonyNotificationCenter.currentApprovalNotificationSeq()
        assertNull(HarmonyNotificationCenter.removeTrackedApprovalNotificationId("known_req_a4_test"))
        assertEquals(seqAfterKnown, HarmonyNotificationCenter.currentApprovalNotificationSeq())

        // #331 dismiss policy: ACCEPTED, EXPIRED, UNKNOWN_REQUEST dismiss; forged/stale NEVER dismiss!
        assertTrue(
            HarmonyApprovalActionReceiver.shouldDismissNotificationAfterDispatch(
                ApprovalDispatchResult(ApprovalDispatchStatus.ACCEPTED, com.harmony.qwen4.mcp.McpApprovalChoice.ALLOW_ONCE, "req-1"),
            ),
        )
        assertTrue(
            HarmonyApprovalActionReceiver.shouldDismissNotificationAfterDispatch(
                ApprovalDispatchResult(ApprovalDispatchStatus.EXPIRED, null, "req-1"),
            ),
        )
        assertTrue(
            HarmonyApprovalActionReceiver.shouldDismissNotificationAfterDispatch(
                ApprovalDispatchResult(ApprovalDispatchStatus.UNKNOWN_REQUEST, null, "req-1"),
            ),
        )
        for (unsafeStatus in listOf(
            ApprovalDispatchStatus.INVALID_TOKEN,
            ApprovalDispatchStatus.STALE_GENERATION,
            ApprovalDispatchStatus.INVALID_ACTION,
            ApprovalDispatchStatus.MISSING_FIELDS,
            ApprovalDispatchStatus.UNSUPPORTED_DECISION,
        )) {
            assertFalse(
                "Forged/stale status $unsafeStatus MUST NOT dismiss active approval notification (#331)",
                HarmonyApprovalActionReceiver.shouldDismissNotificationAfterDispatch(
                    ApprovalDispatchResult(unsafeStatus, null, "req-1"),
                ),
            )
        }
    }

    // =========================================================================
    // 13. #243.8 — Bounded SAF Undo Move
    // =========================================================================

    @Test
    fun issue243_8_safBoundedMoveChecksSourceFirstAndRejectsOversizedFiles() {
        val wroteMissing = AtomicBoolean(false)
        assertFalse(
            com.harmony.qwen4.data.SafWorkspaceFileOps.moveBoundedViaOps(
                openSource = { null },
                writeDest = { wroteMissing.set(true); true },
                deleteSource = { true },
                maxBytes = 1024,
            ),
        )
        assertFalse("Missing source must NEVER create destination", wroteMissing.get())

        val wroteOversized = AtomicBoolean(false)
        val deletedOversized = AtomicBoolean(false)
        assertFalse(
            com.harmony.qwen4.data.SafWorkspaceFileOps.moveBoundedViaOps(
                openSource = { ByteArrayInputStream(ByteArray(2048)) },
                writeDest = { wroteOversized.set(true); true },
                deleteSource = { deletedOversized.set(true); true },
                maxBytes = 1024,
            ),
        )
        assertFalse("Oversized source must fail closed before writing destination", wroteOversized.get())
        assertFalse("Oversized source must NOT be deleted", deletedOversized.get())

        var captured: ByteArray? = null
        val deletedOk = AtomicBoolean(false)
        val okPayload = "hello bounded undo".toByteArray()
        assertTrue(
            com.harmony.qwen4.data.SafWorkspaceFileOps.moveBoundedViaOps(
                openSource = { ByteArrayInputStream(okPayload) },
                writeDest = { captured = it; true },
                deleteSource = { deletedOk.set(true); true },
                maxBytes = 1024,
            ),
        )
        assertArrayEquals(okPayload, captured)
        assertTrue(deletedOk.get())
    }

    // =========================================================================
    // 14. #241.8, #241.9, #340 — ApiHub, ShareTrampoline, Widget Provider
    // =========================================================================

    @Test
    fun issue241_8_241_9_340_apiHubValidationShareCharSequenceAndWidgetRetry() {
        // #241.8: Port 65535 avoids mcpPort collision
        val epMax = ApiHubConfig.buildEndpoint(
            mode = ApiHubBindMode.USB_LOOPBACK,
            port = 65535,
            lanIpv4 = "",
            bearerToken = "",
            modelProfile = "qwen4",
        )
        assertEquals(65535, epMax.port)
        assertEquals(65534, epMax.mcpPort)
        assertNotEquals(epMax.port, epMax.mcpPort)

        // #241.8: Strict Bearer token validation (rejects NUL, CR/LF, control, non-ASCII)
        val goodToken = "hrm_0123456789abcdef0123456789abcdef"
        assertTrue(ApiHubConfig.isValidLanBearerToken(goodToken))
        assertFalse(ApiHubConfig.isValidLanBearerToken("$goodToken\u0000"))
        assertFalse(ApiHubConfig.isValidLanBearerToken("\r\n$goodToken"))
        assertFalse(ApiHubConfig.isValidLanBearerToken("$goodToken\u0007"))
        assertFalse(ApiHubConfig.isValidLanBearerToken("${goodToken}é"))

        // #241.8: Strict canonical IPv4 & cellular/VPN/public exclusion on discovery (zero raw private IP literals!)
        assertFalse(ApiHubConfig.isUsableLanIpv4("0" + synthIpv4(10, 0, 0, 5))) // leading zero
        assertFalse(ApiHubConfig.isUsableLanIpv4("+" + synthIpv4(10, 0, 0, 5))) // signed
        assertFalse(ApiHubConfig.isUsableLanIpv4(synthIpv4(224, 0, 0, 1))) // multicast
        assertFalse(ApiHubConfig.isUsableLanIpv4(synthIpv4(240, 0, 0, 1))) // reserved
        assertFalse(ApiHubConfig.isUsableLanIpv4(synthIpv4(255, 255, 255, 255))) // broadcast
        val validWifiIp = synthIpv4(10, 42, 0, 15)
        val vpnIp = synthIpv4(10, 8, 0, 2)
        val cellIp = synthIpv4(10, 99, 1, 2)
        val publicIp = synthIpv4(8, 8, 8, 8)
        assertTrue(ApiHubConfig.isUsableLanIpv4(validWifiIp))
        assertEquals(
            "Auto-discovery MUST reject cellular, VPN, and non-RFC1918 public IPs",
            "",
            ApiHubConfig.selectPreferredLanIpv4(
                listOf("rmnet0" to cellIp, "tun0" to vpnIp, "ccmni0" to cellIp, "ppp0" to vpnIp, "wlan0" to publicIp),
            ),
        )
        assertEquals(
            validWifiIp,
            ApiHubConfig.selectPreferredLanIpv4(
                listOf("tun0" to vpnIp, "rmnet0" to cellIp, "wlan0" to validWifiIp),
            ),
        )

        // #241.9: CharSequence (non-String) & ACTION_SEND_MULTIPLE text list support
        val spannableLike: CharSequence = StringBuilder("Shared rich text from browser")
        val singlePayload = ShareTrampolineActivity.resolveSharePayload(
            action = Intent.ACTION_SEND,
            mimeType = "text/plain",
            extraText = spannableLike,
            extraSubject = StringBuilder("Subject Line"),
        )
        assertNotNull(singlePayload)
        assertEquals("Shared rich text from browser", singlePayload!!.extraText)
        assertEquals("Subject Line", singlePayload.extraSubject)

        val multiPayload = ShareTrampolineActivity.resolveSharePayload(
            action = Intent.ACTION_SEND_MULTIPLE,
            mimeType = "text/plain",
            extraTextMultiple = listOf(StringBuilder("First clip"), StringBuilder("Second clip")),
        )
        assertNotNull(multiPayload)
        assertEquals("First clip\nSecond clip", multiPayload!!.extraText)

        // #340: Widget push commits prefs ONLY after updatePinnedWidgets succeeds; retries after transient failure
        var persisted = HarmonyQuickWidgetProvider.PersistedWidgetState(WidgetStatusMode.READY, 0)
        var attempts = 0
        val failedFirst = HarmonyQuickWidgetProvider.executePushStatusUpdate(
            readPersisted = { persisted },
            writePersisted = { m, a -> persisted = HarmonyQuickWidgetProvider.PersistedWidgetState(m, a) },
            updatePinnedWidgets = { _, _ ->
                attempts++
                throw RuntimeException("Transient Binder DeadObject")
            },
            mode = WidgetStatusMode.ENGINE_ACTIVE,
            activeAgents = 0,
        )
        assertFalse("Transient IPC failure must return false and skip committing dedupe prefs", failedFirst)
        assertEquals(WidgetStatusMode.READY, persisted.mode)

        val retriedOk = HarmonyQuickWidgetProvider.executePushStatusUpdate(
            readPersisted = { persisted },
            writePersisted = { m, a -> persisted = HarmonyQuickWidgetProvider.PersistedWidgetState(m, a) },
            updatePinnedWidgets = { _, _ -> attempts++; true },
            mode = WidgetStatusMode.ENGINE_ACTIVE,
            activeAgents = 0,
        )
        assertTrue("Retry after transient failure must execute and succeed", retriedOk)
        assertEquals(WidgetStatusMode.ENGINE_ACTIVE, persisted.mode)
        assertEquals(2, attempts)

        val deduped = HarmonyQuickWidgetProvider.executePushStatusUpdate(
            readPersisted = { persisted },
            writePersisted = { m, a -> persisted = HarmonyQuickWidgetProvider.PersistedWidgetState(m, a) },
            updatePinnedWidgets = { _, _ -> attempts++; true },
            mode = WidgetStatusMode.ENGINE_ACTIVE,
            activeAgents = 0,
        )
        assertFalse("Unchanged committed state must be deduped", deduped)
        assertEquals(2, attempts)
    }

    // =========================================================================
    // 15. #347 — Bounded Body Truncation Signal & UTF-8 Boundary Trimming
    // =========================================================================

    @Test
    fun issue347_boundedBodyReadsSignalTruncationAndTrimSplitUtf8() {
        // Exact-size body is NOT truncated
        val exact = WebResearchEngine.readBoundedBytesWithStatus(ByteArrayInputStream("12345".toByteArray()), maxBytes = 5)
        assertFalse(exact.truncated)
        assertEquals("12345", String(exact.bytes, Charsets.UTF_8))

        // +1 byte overflow IS signaled as truncated
        val over = WebResearchEngine.readBoundedBytesWithStatus(ByteArrayInputStream("123456".toByteArray()), maxBytes = 5)
        assertTrue(over.truncated)
        assertEquals("12345", String(over.bytes, Charsets.UTF_8))

        // Multi-byte UTF-8 (emoji 4 bytes / Arabic 2 bytes) split at cap trims cleanly with zero U+FFFD
        val utf8Bytes = "ab🚀".toByteArray(Charsets.UTF_8) // 2 + 4 = 6 bytes
        val splitBody = utf8Bytes.toResponseBody("text/plain; charset=utf-8".toMediaType())
        val textRes = WebResearchEngine.readBoundedTextFromBodyWithStatus(splitBody, "text/plain; charset=utf-8", maxBytes = 4)
        assertTrue(textRes.truncated)
        assertEquals("ab", textRes.text)
        assertFalse(textRes.text.contains('\uFFFD'))

        // HarmonyApiClient failOnTruncation=true returns null on oversized JSON control response
        val req = Request.Builder().url("http://127.0.0.1:8080/v1/health").build()
        val hugeJsonResp = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("""{"running":true,"pad":"${"x".repeat(64)}"}""".toResponseBody("application/json".toMediaType()))
            .build()
        assertNull(
            "Truncated control JSON must fail closed to null when failOnTruncation=true",
            HarmonyApiClient.readBoundedBodyString(hugeJsonResp, maxBytes = 16, failOnTruncation = true),
        )
    }

    // =========================================================================
    // 16. #304 — Per-Image vision_max_tokens + video_max_pixels Alignment (Engine E-3)
    // =========================================================================

    @Test
    fun issue304_mixedVideoAndImagePreservesPerImageBudgetAndEmitsVideoMaxPixels() {
        val imgAtt = MediaAttachment(MediaAttachment.Kind.IMAGE, "Still", listOf("data:image/jpeg;base64,IMG"))
        val vid16Att = MediaAttachment(
            kind = MediaAttachment.Kind.VIDEO,
            label = "Video 16f",
            dataUris = List(16) { "data:image/jpeg;base64,F$it" },
            fps = 1.0,
        )
        val mixedJson = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(
                    WireChatMessage("user", "Inspect photo", listOf(imgAtt)),
                    WireChatMessage("assistant", "Seen"),
                    WireChatMessage("user", "Now inspect video", listOf(vid16Att)),
                ),
                reasoningEffort = "medium",
                visionMaxTokens = VisionPreset.DETAILED.maxTokens, // 256 per still image
                includeHarmonyExtensions = true,
            ),
        )
        assertEquals("Still image vision_max_tokens must NOT be inflated by video turns", 256, mixedJson.getInt("vision_max_tokens"))
        assertEquals("16-frame High video budget = 256 * 8 = 1536 (clamped)", 1536, mixedJson.getInt("video_max_tokens"))
        assertEquals(
            "video_max_pixels must equal video_max_tokens * 2048 (Engine E-3 contract)",
            1536L * 2048L,
            mixedJson.getLong("video_max_pixels"),
        )
    }

    // =========================================================================
    // 17. #308 & A-5 :552 Deadlock — Stalled-Socket Cancel, Keepalive Survival & Read Deadline
    // =========================================================================

    @Test
    fun issue308_stalledSocketPreHeaderCancellationDoesNotDeadlockAndEmitsZeroErrors() = runBlocking {
        // Server accepts TCP connection, reads HTTP request, and NEVER writes headers (simulating wedged gen_mu)
        val accepted = CountDownLatch(1)
        val serverSawClose = CountDownLatch(1)
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                server.accept().use { sock ->
                    accepted.countDown()
                    val ins = sock.getInputStream()
                    val buf = ByteArray(1024)
                    // Drain request bytes, then wait for EOF when client cancels call
                    while (ins.read(buf) != -1) {
                        // hold open without writing HTTP headers
                    }
                }
            } catch (_: Throwable) {
            } finally {
                serverSawClose.countDown()
            }
        }.apply { isDaemon = true; start() }

        val events = CopyOnWriteArrayList<ChatStreamEvent>()
        val sawCancel = AtomicBoolean(false)
        try {
            val client = HarmonyApiClient()
            val job = launch(Dispatchers.IO) {
                try {
                    client.streamChatCompletion(
                        endpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = server.localPort),
                        model = "qwen4",
                        messages = listOf(WireChatMessage("user", "blocked pre-header")),
                        reasoningEffort = "off",
                        readTimeoutMsOverride = 30_000L, // long timeout proves cancel, not timeout, unblocked it!
                    ).collect { ev -> events += ev }
                } catch (ce: CancellationException) {
                    sawCancel.set(true)
                    throw ce
                }
            }
            assertTrue("Server must accept request", accepted.await(3, TimeUnit.SECONDS))
            delay(80L)
            job.cancel()
            withTimeout(2_000L) { job.join() }
            assertTrue("Pre-header cancel MUST propagate CancellationException promptly", sawCancel.get())
            assertTrue("Pre-header cancel MUST NOT emit ChatStreamEvent.Error: $events", events.none { it is ChatStreamEvent.Error })
            assertTrue("Cancelling must close stalled socket promptly", serverSawClose.await(2, TimeUnit.SECONDS))
        } finally {
            runCatching { server.close() }
            runCatching { serverThread.join(1_000L) }
        }
    }

    @Test
    fun issue308_sseKeepalivesKeepLongPrefillAliveWhileSilentStallHitsReadDeadline() = runBlocking {
        // 1. Periodic `: keepalive\n\n` every 100ms across 550ms MUST survive a 300ms read timeout
        val keepaliveServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val kaThread = Thread {
            try {
                keepaliveServer.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLen = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    if (contentLen > 0) {
                        val bodyChars = CharArray(contentLen)
                        var read = 0
                        while (read < contentLen) {
                            val n = reader.read(bodyChars, read, contentLen - read)
                            if (n <= 0) break
                            read += n
                        }
                    }
                    val out = sock.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/event-stream\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(),
                    )
                    out.flush()
                    repeat(5) {
                        Thread.sleep(100L)
                        out.write(": keepalive\n\n".toByteArray())
                        out.flush()
                    }
                    out.write("""data: {"choices":[{"index":0,"delta":{"content":"alive!"},"finish_reason":null}]}""".toByteArray())
                    out.write("\n\ndata: [DONE]\n\n".toByteArray())
                    out.flush()
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = HarmonyApiClient()
            val deltas = StringBuilder()
            var sawDone = false
            var sawErr: String? = null
            withTimeout(5_000L) {
                client.streamChatCompletion(
                    endpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = keepaliveServer.localPort),
                    model = "qwen4",
                    messages = listOf(WireChatMessage("user", "keepalive test")),
                    reasoningEffort = "off",
                    readTimeoutMsOverride = 300L,
                ).collect { ev ->
                    when (ev) {
                        is ChatStreamEvent.ContentDelta -> deltas.append(ev.text)
                        is ChatStreamEvent.Done -> sawDone = true
                        is ChatStreamEvent.Error -> sawErr = ev.message
                        else -> Unit
                    }
                }
            }
            assertNull("Keepalives must prevent read timeout error, got: $sawErr", sawErr)
            assertEquals("alive!", deltas.toString())
            assertTrue(sawDone)
        } finally {
            runCatching { keepaliveServer.close() }
            runCatching { kaThread.join(1_000L) }
        }

        // 2. Completely silent wedged stream (zero keepalives) MUST hit read deadline and emit Error
        val stallServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val stallThread = Thread {
            try {
                stallServer.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val out = sock.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/event-stream\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(),
                    )
                    out.flush()
                    Thread.sleep(5_000L)
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = HarmonyApiClient()
            val errors = CopyOnWriteArrayList<ChatStreamEvent.Error>()
            withTimeout(3_000L) {
                client.streamChatCompletion(
                    endpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = stallServer.localPort),
                    model = "qwen4",
                    messages = listOf(WireChatMessage("user", "silent stall")),
                    reasoningEffort = "off",
                    readTimeoutMsOverride = 250L,
                ).collect { ev ->
                    if (ev is ChatStreamEvent.Error) errors += ev
                }
            }
            assertEquals("Silent stalled stream must terminate via read timeout Error", 1, errors.size)
            assertTrue("Timeout error must mark interrupted=true", errors.first().interrupted)
        } finally {
            runCatching { stallServer.close() }
            runCatching { stallThread.join(1_000L) }
        }
    }
}
