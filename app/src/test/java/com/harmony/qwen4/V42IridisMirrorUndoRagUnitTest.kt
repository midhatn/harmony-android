// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.AgentWorkspaceUndoStore
import com.harmony.qwen4.data.DocumentChunk
import com.harmony.qwen4.data.DocumentChunkDiversifier
import com.harmony.qwen4.data.DocumentPromptComposer
import com.harmony.qwen4.data.EditPatchMatchTier
import com.harmony.qwen4.data.FuzzyEditPatch
import com.harmony.qwen4.data.InMemoryDocumentChunkIndex
import com.harmony.qwen4.data.SafPathSecurity
import com.harmony.qwen4.data.SafWorkspaceFileOps
import com.harmony.qwen4.data.ScoredDocumentChunk
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.UndoMutationKind
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSearchFreshness
import com.harmony.qwen4.data.WebSearchFreshnessWindow
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.data.WorkspaceUndoApplicator
import com.harmony.qwen4.models.DownloadStallWatchdog
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.MirrorProbeCoordinator
import com.harmony.qwen4.models.MirrorProbeOutcome
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ResumableHttpDownloader
import com.harmony.qwen4.models.TargetFileDownloadGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Clean-room JVM regression suite covering `v4.2` APK-only reliability upgrades (`[B1]`, `[B2]`, `[B6]`):
 * - `[B1]` Agent Atomic File Undo Stack (`AgentWorkspaceUndoStore`) + Indentation-Tolerant `FuzzyEditPatch`
 * - `[B2]` Fastest-Mirror Auto-Probe + Single-Flight `CompletableDeferred` + Cross-Mirror `.part` Range Resume
 * - `[B6]` Multi-Doc BM25 `diversify()` + Bilingual EN/AR Web Search Freshness Date-Window Injection
 */
class V42IridisMirrorUndoRagUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relPath: String): File {
        val candidates = listOf(File(relPath), File("app", relPath))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate '$relPath' from ${File(".").absolutePath}")
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    // ---------------------------------------------------------------------------------------------
    // [B1] Indentation-Tolerant FuzzyEditPatch & AgentWorkspaceUndoStore
    // ---------------------------------------------------------------------------------------------

    @Test
    fun b1_fuzzyEditPatch_exactEolAndIndentTolerantReindentationAndFailClosedAmbiguity() {
        // Tier 1: Exact match
        val exactSrc = "fun greet() {\n    println(\"hi\")\n}\n"
        val rExact = FuzzyEditPatch.apply(exactSrc, "println(\"hi\")", "println(\"hello\")")
        assertTrue(rExact.applied)
        assertEquals(EditPatchMatchTier.EXACT, rExact.matchTier)
        assertEquals(2, rExact.matchedStartLine)
        assertEquals("fun greet() {\n    println(\"hello\")\n}\n", rExact.updatedText)

        // Tier 2: CRLF vs LF normalized match preserving dominant CRLF
        val crlfSrc = "line1\r\n    val x = 1\r\n    val y = 2\r\n"
        val rEol = FuzzyEditPatch.apply(crlfSrc, "    val x = 1\n    val y = 2", "    val x = 10\n    val y = 20")
        assertTrue(rEol.applied)
        assertEquals(EditPatchMatchTier.NORMALIZED_EOL, rEol.matchTier)
        assertEquals("line1\r\n    val x = 10\r\n    val y = 20\r\n", rEol.updatedText)

        // Tier 3: Indentation-tolerant match (model emits 2-space search/replace against 8-space file!)
        val deepIndentSrc = buildString {
            appendLine("class Demo {")
            appendLine("    fun compute(n: Int): Int {")
            appendLine("        if (n <= 0) {")
            appendLine("            return 0")
            appendLine("        }")
            appendLine("        return n * 2")
            appendLine("    }")
            appendLine("}")
        }
        val driftedSearch = "  if (n <= 0) {\n      return 0\n  }"
        val driftedReplace = "  if (n <= 0) {\n      require(n >= 0)\n      return 0\n  }"
        val rIndent = FuzzyEditPatch.apply(deepIndentSrc, driftedSearch, driftedReplace)
        assertTrue("Expected indentation-tolerant patch to succeed: ${rIndent.error}", rIndent.applied)
        assertEquals(EditPatchMatchTier.INDENT_TOLERANT, rIndent.matchTier)
        assertTrue(rIndent.updatedText.contains("        if (n <= 0) {\n            require(n >= 0)\n            return 0\n        }"))
        // Untouched surrounding lines remain intact
        assertTrue(rIndent.updatedText.contains("        return n * 2"))

        // Ambiguous multi-match MUST fail closed unless replaceAll = true
        val dupSrc = "val a = 1\nval a = 1\n"
        val rAmbig = FuzzyEditPatch.apply(dupSrc, "val a = 1", "val a = 2", replaceAll = false)
        assertFalse("Ambiguous match must fail closed", rAmbig.applied)
        assertEquals(2, rAmbig.matchCount)
        assertEquals(dupSrc, rAmbig.updatedText)

        val rAll = FuzzyEditPatch.apply(dupSrc, "val a = 1", "val a = 2", replaceAll = true)
        assertTrue(rAll.applied)
        assertEquals("val a = 2\nval a = 2\n", rAll.updatedText)

        // Empty search fails closed
        assertFalse(FuzzyEditPatch.apply(exactSrc, "", "x").applied)
    }

    @Test
    fun b1_agentWorkspaceUndoStore_atomicBatchRollbackCapAndPathTraversalFencing() {
        val ws = SafPathSecurity.parseTreeUriMetadata(
            "content://com.android.externalstorage.documents/tree/primary%3AWork",
        )!!
        val undoDir = tempFolder.newFolder("agent-undo")
        val store = AgentWorkspaceUndoStore(undoRootDir = undoDir, maxSteps = 20, maxSnapshotBytes = 64 * 1024)

        // Path traversal and oversized snapshot MUST fail closed
        assertNull(store.recordMutation(ws, UndoMutationKind.MODIFY, "../secret.txt", "abc".toByteArray()))
        assertNull(store.recordMutation(ws, UndoMutationKind.MODIFY, "sub/%2e%2e/escape.txt", "abc".toByteArray()))
        assertNull(store.recordMutation(ws, UndoMutationKind.MODIFY, "huge.bin", ByteArray(65 * 1024)))

        // Simulated in-memory SAF filesystem
        val fs = LinkedHashMap<String, ByteArray>()
        fs["notes.txt"] = "original notes".toByteArray()
        fs["old.md"] = "old markdown".toByteArray()
        fs["rename_src.kt"] = "class Renamed".toByteArray()

        val applicator = object : WorkspaceUndoApplicator {
            override fun writeFileBytes(relativePath: String, mimeType: String, bytes: ByteArray): Boolean {
                fs[relativePath] = bytes.copyOf()
                return true
            }
            override fun deleteFile(relativePath: String): Boolean {
                return fs.remove(relativePath) != null
            }
            override fun moveFile(fromRelativePath: String, toRelativePath: String): Boolean {
                val data = fs.remove(fromRelativePath) ?: return false
                fs[toRelativePath] = data
                return true
            }
        }

        // Batch 1: atomic multi-file edit (CREATE + MODIFY + DELETE + MOVE)
        val batch1 = store.newBatchId()
        assertNotNull(store.recordMutation(ws, UndoMutationKind.CREATE, "created.txt", batchId = batch1))
        fs["created.txt"] = "brand new".toByteArray()

        assertNotNull(store.recordMutation(ws, UndoMutationKind.MODIFY, "notes.txt", fs["notes.txt"], batchId = batch1))
        fs["notes.txt"] = "mutated notes".toByteArray()

        assertNotNull(store.recordMutation(ws, UndoMutationKind.DELETE, "old.md", fs["old.md"], batchId = batch1))
        fs.remove("old.md")

        assertNotNull(
            store.recordMutation(
                ws,
                UndoMutationKind.MOVE,
                relativePath = "rename_dst.kt",
                previousRelativePath = "rename_src.kt",
                batchId = batch1,
            ),
        )
        fs["rename_dst.kt"] = fs.remove("rename_src.kt")!!

        // Reload store from disk to verify atomic persistence across process restarts
        val reloaded = AgentWorkspaceUndoStore(undoRootDir = undoDir, maxSteps = 20, maxSnapshotBytes = 64 * 1024)
        assertTrue(reloaded.hasUndoForWorkspace(ws.treeUriString))
        assertTrue(reloaded.peekLatestSummary(ws.treeUriString).contains("(+3)"))

        val rollback = reloaded.undoLastBatch(ws, applicator)
        assertTrue("Expected atomic batch rollback success: ${rollback.errors}", rollback.success)
        assertEquals(4, rollback.restoredPaths.size)
        assertFalse("Created file must be removed on undo", fs.containsKey("created.txt"))
        assertEquals("original notes", String(fs["notes.txt"]!!))
        assertEquals("old markdown", String(fs["old.md"]!!))
        assertEquals("class Renamed", String(fs["rename_src.kt"]!!))
        assertFalse(fs.containsKey("rename_dst.kt"))
        assertFalse("Undo stack must be empty after rollback", reloaded.hasUndoForWorkspace(ws.treeUriString))

        // Verify 20-step cap evicts oldest batches & cleans snapshot blobs on disk
        repeat(25) { i ->
            assertNotNull(
                reloaded.recordMutation(
                    workspace = ws,
                    kind = UndoMutationKind.MODIFY,
                    relativePath = "file_$i.txt",
                    previousBytes = "v$i".toByteArray(),
                ),
            )
        }
        val entries = reloaded.listEntries(ws.treeUriString)
        assertEquals(20, entries.size)
        assertEquals("file_5.txt", entries.first().relativePath)
        assertEquals("file_24.txt", entries.last().relativePath)
        val snapFiles = File(undoDir, AgentWorkspaceUndoStore.SNAPSHOTS_SUBDIR).listFiles().orEmpty()
        assertEquals("Evicted snapshot blobs must be deleted on disk", 20, snapFiles.size)
    }

    // ---------------------------------------------------------------------------------------------
    // [B2] Fastest-Mirror Auto-Probe, Single-Flight Coalescing & Cross-Mirror .part Range Resume
    // ---------------------------------------------------------------------------------------------

    @Test
    fun b2_modelCatalog_hfMirrorDerivationAndStrictAllowlist() {
        val officialHf = "${ModelCatalog.HF_BASE_URL}core/qwen4_35b_a3b_v41_bpw20.q4rm"
        val derived = ModelCatalog.deriveHfMirrorUrl(officialHf)
        assertEquals("${ModelCatalog.HF_MIRROR_BASE_URL}core/qwen4_35b_a3b_v41_bpw20.q4rm", derived)
        assertTrue(ModelCatalog.isAllowedDownloadUrl(derived!!))

        // Strictly reject other repos, cleartext HTTP, and path traversal on hf-mirror.com
        assertFalse(ModelCatalog.isAllowedDownloadUrl("https://hf-mirror.com/OtherUser/Model/resolve/main/a.q4rm"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("http://hf-mirror.com/MidhatN/Harmony-v4/resolve/main/a.q4rm"))
        assertFalse(ModelCatalog.isAllowedDownloadUrl("${ModelCatalog.HF_MIRROR_BASE_URL}../escape.q4rm"))
        assertNull(ModelCatalog.deriveHfMirrorUrl("https://example.com/model.q4rm"))
    }

    @Test
    fun b2_mirrorProbeCoordinator_singleFlightCoalescingFailTtlAndPrimarySlack() = runBlocking {
        val fakeClock = AtomicLong(1_000_000L)
        val coord = MirrorProbeCoordinator(
            probeTimeoutMs = 2_000L,
            failTtlMs = 600_000L, // 10 min
            primarySlackMs = 800L,
            clockMs = { fakeClock.get() },
        )

        // 1. Single-flight CompletableDeferred coalescing: 8 concurrent files in same repo -> 1 probe!
        val networkCalls = AtomicInteger(0)
        val outcomes = (1..8).map { idx ->
            async(Dispatchers.IO) {
                coord.probeSingleFlight("${ModelCatalog.HF_BASE_URL}core/shard_$idx.q4rm") { url ->
                    networkCalls.incrementAndGet()
                    delay(80L)
                    MirrorProbeOutcome(url, "huggingface.co", reachable = true, acceptsRanges = true, latencyMs = 120L)
                }
            }
        }.awaitAll()
        assertEquals(8, outcomes.size)
        assertTrue(outcomes.all { it.reachable })
        assertEquals("Concurrent same-repo probes must coalesce into 1 network call", 1, networkCalls.get())

        // 2. Primary-source 800 ms slack: primary=500ms vs mirror=100ms (400ms diff <= 800ms) -> primary stays first!
        coord.clearCache()
        val hfUrl = "${ModelCatalog.HF_BASE_URL}core/trunk.q4rm"
        val mirrorUrl = "${ModelCatalog.HF_MIRROR_BASE_URL}core/trunk.q4rm"
        val orderedWithinSlack = coord.orderMirrors(listOf(hfUrl, mirrorUrl)) { u ->
            if (u == hfUrl) {
                MirrorProbeOutcome(u, "huggingface.co", reachable = true, latencyMs = 500L)
            } else {
                MirrorProbeOutcome(u, "hf-mirror.com", reachable = true, latencyMs = 100L)
            }
        }
        assertEquals(listOf(hfUrl, mirrorUrl), orderedWithinSlack)

        // 3. Mirror > 800 ms faster (primary=1200ms vs mirror=150ms) -> promotes mirror to slot 0!
        coord.clearCache()
        val orderedMirrorFaster = coord.orderMirrors(listOf(hfUrl, mirrorUrl)) { u ->
            if (u == hfUrl) {
                MirrorProbeOutcome(u, "huggingface.co", reachable = true, latencyMs = 1_200L)
            } else {
                MirrorProbeOutcome(u, "hf-mirror.com", reachable = true, latencyMs = 150L)
            }
        }
        assertEquals(listOf(mirrorUrl, hfUrl), orderedMirrorFaster)

        // 4. 10-minute failure TTL skips failed mirror immediately until TTL expires
        coord.recordMirrorFailure(hfUrl)
        assertTrue(coord.isInFailCooldown(hfUrl))
        val probesDuringCooldown = AtomicInteger(0)
        val cooledRes = coord.probeSingleFlight(hfUrl) { u ->
            probesDuringCooldown.incrementAndGet()
            MirrorProbeOutcome(u, "huggingface.co", reachable = true, latencyMs = 50L)
        }
        assertFalse("Failed mirror must stay skipped during 10-min FAIL_TTL", cooledRes.reachable)
        assertEquals(0, probesDuringCooldown.get())

        // Advance clock past 10 minutes -> cooldown expires cleanly
        fakeClock.addAndGet(600_001L)
        assertFalse(coord.isInFailCooldown(hfUrl))
    }

    @Test
    fun b2_stallWatchdogAndPerTargetFileLockGuard() {
        val wd = DownloadStallWatchdog(stallTimeoutMs = 20_000L, initialBytes = 0L, nowMs = 1_000L)
        // Slow-but-steady progress (+1 byte every 15 s) MUST NEVER trip stall watchdog!
        wd.onProgress(1L, nowMs = 16_000L)
        assertFalse(wd.isStalled(1L, nowMs = 31_000L))
        wd.onProgress(2L, nowMs = 35_000L)
        assertFalse(wd.isStalled(2L, nowMs = 54_999L))
        // Zero advance for >= 20,000 ms trips stall cleanly
        assertTrue(wd.isStalled(2L, nowMs = 55_000L))

        // Per-target-file lock strictly serializes concurrent downloads of the same destination file
        val dest = File(tempFolder.root, "model.q4rm")
        val inside = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val latch = CountDownLatch(2)
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(2) {
                pool.submit {
                    try {
                        TargetFileDownloadGuard.withFileLock(dest) {
                            val c = inside.incrementAndGet()
                            maxConcurrent.accumulateAndGet(c, ::maxOf)
                            Thread.sleep(60L)
                            inside.decrementAndGet()
                        }
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(5, TimeUnit.SECONDS))
            assertEquals("Per-target-file lock must prevent concurrent .part clobbering", 1, maxConcurrent.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun b2_resumableHttpDownloader_crossMirrorPartRangeResumeOnStallAndPinnedSha256Gate() {
        // 128 KiB deterministic payload
        val payload = ByteArray(128 * 1024) { i -> ((i * 73 + 11) and 0xFF).toByte() }
        val expectedSha = sha256Hex(payload)
        val halfBytes = payload.size / 2
        val mirror2SeenRange = AtomicReference<String>("")

        // Mirror 1: answers Range: bytes=0-0 probe fast, then serves first 64 KiB and STALLS!
        val ss1 = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val ss2 = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val running = AtomicBoolean(true)
        val exec = Executors.newCachedThreadPool()

        fun startMirror(ss: ServerSocket, stallAfterFirstHalf: Boolean, corruptLastByte: Boolean = false) {
            exec.submit {
                while (running.get()) {
                    val sock = try {
                        ss.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    exec.submit {
                        sock.use { s ->
                            runCatching {
                                val inp = BufferedInputStream(s.getInputStream(), 4096)
                                val out = s.getOutputStream()
                                val reqLineBuf = ByteArrayOutputStream()
                                var b = inp.read()
                                while (b != -1 && b != '\n'.code) {
                                    if (b != '\r'.code) reqLineBuf.write(b)
                                    b = inp.read()
                                }
                                var rangeHeader = ""
                                while (true) {
                                    val hb = ByteArrayOutputStream()
                                    b = inp.read()
                                    while (b != -1 && b != '\n'.code) {
                                        if (b != '\r'.code) hb.write(b)
                                        b = inp.read()
                                    }
                                    val line = hb.toString(Charsets.ISO_8859_1.name())
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Range:", ignoreCase = true)) {
                                        rangeHeader = line.substringAfter(':').trim()
                                    }
                                }
                                val servedPayload = if (corruptLastByte) {
                                    payload.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte() }
                                } else {
                                    payload
                                }
                                if (rangeHeader == "bytes=0-0") {
                                    val hdr = "HTTP/1.1 206 Partial Content\r\n" +
                                        "Content-Range: bytes 0-0/${servedPayload.size}\r\n" +
                                        "Content-Length: 1\r\n" +
                                        "Accept-Ranges: bytes\r\n" +
                                        "Connection: close\r\n\r\n"
                                    out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                                    out.write(servedPayload, 0, 1)
                                    out.flush()
                                } else if (stallAfterFirstHalf) {
                                    // Advertise full file, flush exact first half, then stall past stallTimeoutMs!
                                    val hdr = "HTTP/1.1 200 OK\r\n" +
                                        "Content-Length: ${servedPayload.size}\r\n" +
                                        "Accept-Ranges: bytes\r\n" +
                                        "Connection: close\r\n\r\n"
                                    out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                                    out.write(servedPayload, 0, halfBytes)
                                    out.flush()
                                    runCatching { Thread.sleep(3_000L) }
                                } else {
                                    // Mirror 2: handle Range: bytes=<start>- resume!
                                    mirror2SeenRange.set(rangeHeader)
                                    val start = Regex("""bytes=(\d+)-""").find(rangeHeader)?.groupValues?.get(1)?.toLongOrNull()?.toInt() ?: 0
                                    val remLen = (servedPayload.size - start).coerceAtLeast(0)
                                    val hdr = if (start > 0) {
                                        "HTTP/1.1 206 Partial Content\r\n" +
                                            "Content-Range: bytes $start-${servedPayload.size - 1}/${servedPayload.size}\r\n" +
                                            "Content-Length: $remLen\r\n" +
                                            "Accept-Ranges: bytes\r\n" +
                                            "Connection: close\r\n\r\n"
                                    } else {
                                        "HTTP/1.1 200 OK\r\n" +
                                            "Content-Length: ${servedPayload.size}\r\n" +
                                            "Accept-Ranges: bytes\r\n" +
                                            "Connection: close\r\n\r\n"
                                    }
                                    out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                                    out.write(servedPayload, start, remLen)
                                    out.flush()
                                }
                            }
                        }
                    }
                }
            }
        }

        try {
            startMirror(ss1, stallAfterFirstHalf = true)
            startMirror(ss2, stallAfterFirstHalf = false)
            val url1 = "http://127.0.0.1:${ss1.localPort}/repo/model.q4rm"
            val url2 = "http://127.0.0.1:${ss2.localPort}/repo/model.q4rm"

            val dest = File(tempFolder.root, "resumed_model.q4rm")
            val testCoord = MirrorProbeCoordinator(probeTimeoutMs = 2_000L, failTtlMs = 600_000L, primarySlackMs = 800L)
            val res = ResumableHttpDownloader.download(
                url = url1,
                mirrors = listOf(url2),
                destFile = dest,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = expectedSha,
                isCancelled = { false },
                onProgress = {},
                maxStreams = 1,
                parallelThresholdBytes = Long.MAX_VALUE,
                allowLoopbackForTest = true,
                requireExpectedSha256 = true,
                enableAutoMirrorFailover = true,
                mirrorCoordinator = testCoord,
                stallTimeoutMs = 500L,
            )
            assertTrue("Expected seamless cross-mirror .part Range resume success: ${res.error}", res.success)
            assertEquals(expectedSha, res.sha256)
            assertArrayEquals(payload, dest.readBytes())
            assertEquals(
                "Mirror 2 MUST resume from flushed Mirror-1 .part offset via HTTP Range!",
                "bytes=$halfBytes-",
                mirror2SeenRange.get(),
            )
            assertTrue("Stalled Mirror 1 must enter 10-min failure cooldown", testCoord.isInFailCooldown(url1))

            // Negative security test: mirror serving a 1-bit tampered file MUST fail closed on pinned SHA-256!
            val ssBad = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            try {
                startMirror(ssBad, stallAfterFirstHalf = false, corruptLastByte = true)
                val badDest = File(tempFolder.root, "tampered_model.q4rm")
                val badRes = ResumableHttpDownloader.download(
                    url = "http://127.0.0.1:${ssBad.localPort}/repo/tampered.q4rm",
                    destFile = badDest,
                    expectedSizeBytes = payload.size.toLong(),
                    expectedSha256 = expectedSha,
                    isCancelled = { false },
                    onProgress = {},
                    maxStreams = 1,
                    parallelThresholdBytes = Long.MAX_VALUE,
                    allowLoopbackForTest = true,
                    requireExpectedSha256 = true,
                    enableAutoMirrorFailover = false,
                )
                assertFalse("Corrupted mirror payload MUST fail closed on SHA-256", badRes.success)
                assertTrue(badRes.error.contains("SHA-256 mismatch"))
                assertFalse(badDest.exists())
                assertFalse(File(tempFolder.root, "tampered_model.q4rm.part").exists())
            } finally {
                runCatching { ssBad.close() }
            }
        } finally {
            running.set(false)
            runCatching { ss1.close() }
            runCatching { ss2.close() }
            exec.shutdownNow()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // [B6] Multi-Doc BM25 diversify() & Web Search Freshness Date-Window Injection
    // ---------------------------------------------------------------------------------------------

    @Test
    fun b6_multiDocBm25DiversifyPreventsHugePdfFromCrowdingOutSmallerDocs() {
        val index = InMemoryDocumentChunkIndex()
        val convId = "conv_multi_doc"
        val chunks = mutableListOf<DocumentChunk>()

        // 1 huge PDF with 12 high-frequency matching chunks
        repeat(12) { i ->
            chunks += DocumentChunk(
                id = "big_$i",
                convId = convId,
                docId = "doc_big_pdf",
                docName = "AnnualReport2026.pdf",
                chunkIndex = i,
                sectionLabel = "Page ${i + 1}",
                text = "Quarterly revenue budget revenue budget forecast milestone details page $i",
                normalizedText = "",
            )
        }
        // 3 smaller attached documents with 1 relevant chunk each
        chunks += DocumentChunk(
            id = "small_a_0",
            convId = convId,
            docId = "doc_small_a",
            docName = "BudgetNotes.txt",
            chunkIndex = 0,
            sectionLabel = "Section 1",
            text = "Key budget exception approved by finance team.",
            normalizedText = "",
        )
        chunks += DocumentChunk(
            id = "small_b_0",
            convId = convId,
            docId = "doc_small_b",
            docName = "VendorQuote.docx",
            chunkIndex = 0,
            sectionLabel = "Section 1",
            text = "Updated revenue forecast and vendor quote terms.",
            normalizedText = "",
        )
        chunks += DocumentChunk(
            id = "small_c_0",
            convId = convId,
            docId = "doc_small_c",
            docName = "Schedule.md",
            chunkIndex = 0,
            sectionLabel = "Section 1",
            text = "Q4 milestone delivery schedule confirmed.",
            normalizedText = "",
        )
        index.insertDocumentChunks(chunks)

        // With diversify(), top-5 hits MUST cover ALL 4 distinct documents (not 5 chunks from big PDF!)
        val hits = index.searchDocumentChunks(convId, "", "revenue budget forecast milestone", limit = 5)
        assertEquals(5, hits.size)
        val distinctDocs = hits.map { it.chunk.docId }.distinct()
        assertEquals(
            "Multi-doc diversify() must represent all 4 attached documents in top-5: $distinctDocs",
            setOf("doc_big_pdf", "doc_small_a", "doc_small_b", "doc_small_c"),
            distinctDocs.toSet(),
        )

        // Follow-up block formats multi-doc attribution cleanly
        val block = DocumentPromptComposer.retrieveFollowUpChunksBlock(
            backend = index,
            convId = convId,
            userPrompt = "revenue budget forecast milestone",
            alreadyInjectedIds = emptySet(),
            maxChunks = 4,
        )
        assertTrue(block.contains("AnnualReport2026.pdf"))
        assertTrue(block.contains("BudgetNotes.txt"))
        assertTrue(block.contains("VendorQuote.docx"))
        assertTrue(block.contains("Schedule.md"))

        // Single-document queries remain strictly relevance-ordered unchanged
        val singleDocScored = listOf(
            ScoredDocumentChunk(chunks[0], 5.0),
            ScoredDocumentChunk(chunks[1], 4.0),
            ScoredDocumentChunk(chunks[2], 3.0),
        )
        val singleOut = DocumentChunkDiversifier.diversify(singleDocScored, limit = 2)
        assertEquals(listOf("big_0", "big_1"), singleOut.map { it.chunk.id })
    }

    @Test
    fun b6_webSearchFreshness_bilingualDetectionParamsAndPostTruncationGuardrail() {
        // Bilingual EN + Arabic recency detection
        assertEquals(WebSearchFreshnessWindow.DAY, WebSearchFreshness.detect("What happened in AI news today?"))
        assertEquals(WebSearchFreshnessWindow.DAY, WebSearchFreshness.detect("أخبار اليوم في التقنية"))
        assertEquals(WebSearchFreshnessWindow.DAY, WebSearchFreshness.detect("عاجل: آخر الأخبار"))
        assertEquals(WebSearchFreshnessWindow.WEEK, WebSearchFreshness.detect("Latest Snapdragon benchmarks this week"))
        assertEquals(WebSearchFreshnessWindow.WEEK, WebSearchFreshness.detect("الأحدث في نماذج الذكاء الاصطناعي هذا الأسبوع"))
        assertEquals(WebSearchFreshnessWindow.MONTH, WebSearchFreshness.detect("Top releases last month"))
        assertEquals(WebSearchFreshnessWindow.MONTH, WebSearchFreshness.detect("أهم الإصدارات الشهر الماضي"))
        // Evergreen queries stay NONE (zero over-filtering!)
        assertEquals(WebSearchFreshnessWindow.NONE, WebSearchFreshness.detect("How does Okapi BM25 scoring work?"))
        assertEquals(WebSearchFreshnessWindow.NONE, WebSearchFreshness.detect("شرح نظرية فيثاغورس في الهندسة"))

        // Backend URL / JSON date-window injection (`df=d|w`, `tbs=qdr:d|w`, `time_range=day|week`)
        assertEquals(
            "https://html.duckduckgo.com/html/?q=test&df=d",
            WebResearchEngine.buildDuckDuckGoSearchUrl("test", WebSearchFreshnessWindow.DAY),
        )
        assertEquals(
            "https://html.duckduckgo.com/html/?q=test&df=w",
            WebResearchEngine.buildDuckDuckGoSearchUrl("test", WebSearchFreshnessWindow.WEEK),
        )
        assertEquals(
            "https://html.duckduckgo.com/html/?q=test",
            WebResearchEngine.buildDuckDuckGoSearchUrl("test", WebSearchFreshnessWindow.NONE),
        )
        assertEquals(
            "https://search.example.org/search?q=test&tbs=qdr:d",
            WebResearchEngine.appendGoogleTbsParam("https://search.example.org/search?q=test", WebSearchFreshnessWindow.DAY),
        )
        assertEquals(
            "https://search.example.org/search?q=test&format=json&time_range=week",
            WebResearchEngine.normalizeSearxngSearchUrl("https://search.example.org", "test", WebSearchFreshnessWindow.WEEK),
        )
        val tavilyJson = JSONObject(
            WebResearchEngine.buildTavilySearchRequestJson(
                query = "breaking AI news today",
                topic = "news",
                timeRange = WebSearchFreshnessWindow.DAY.tavilyTimeRange,
            ),
        )
        assertEquals("day", tavilyJson.getString("time_range"))
        assertEquals("news", tavilyJson.getString("topic"))

        // Post-truncation freshness guardrail appears STRICTLY AFTER truncated retrieved sources
        val longBody = "A".repeat(4_000)
        val sources = listOf(
            WebSource(1, "Daily Update", "https://example.org/news", "example.org", "snippet", extractedText = longBody),
        )
        val groundedFresh = SerialAgentRunner.buildGroundedResearchMessages(
            userPrompt = "What is the latest news today?",
            sources = sources,
            dateIso = "2026-12-29",
        )
        val userContent = groundedFresh.last().content
        val sourcesPos = userContent.indexOf("Retrieved Web Sources:")
        val guardrailPos = userContent.indexOf("Today is 2026-12-29")
        assertTrue("Expected freshness guardrail in prompt", guardrailPos > 0)
        assertTrue("Freshness guardrail MUST appear strictly AFTER truncated sources", guardrailPos > sourcesPos)
        assertTrue(userContent.contains("do not present older hits as today's news"))

        // Evergreen query omits freshness guardrail cleanly
        val groundedEvergreen = SerialAgentRunner.buildGroundedResearchMessages(
            userPrompt = "Explain the Pythagorean theorem",
            sources = sources,
            dateIso = "2026-12-29",
        )
        assertFalse(groundedEvergreen.last().content.contains("Freshness check:"))
    }

    @Test
    fun b1b2b6_uxPlayPermissionsAndBilingualResourcesInvariantsIntact() {
        assertEquals(3, HarmonyPackCatalog.USER_VISIBLE_PACKS.size)
        val manifestNoComments = Regex("<!--[\\s\\S]*?-->").replace(
            resolveAppFile("src/main/AndroidManifest.xml").readText(),
            "",
        )
        assertFalse(manifestNoComments.contains("SYSTEM_ALERT_WINDOW"))
        assertFalse(manifestNoComments.contains("BIND_ACCESSIBILITY_SERVICE"))
        assertFalse(manifestNoComments.contains("MANAGE_EXTERNAL_STORAGE"))
        assertFalse(manifestNoComments.contains("REQUEST_INSTALL_PACKAGES"))

        val enXml = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arXml = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        assertTrue(enXml.contains("saf_workspace_undo_btn"))
        assertTrue(arXml.contains("saf_workspace_undo_btn"))
        assertTrue(arXml.contains("تراجع عن آخر تعديل"))
    }

    @Test
    fun b1_round2_fuzzyPatchPreservesTrailingBlankLineAndRejectsOverlappingAmbiguity() {
        // Intentional trailing blank line (\n\n) must NOT be double-stripped by applyIndentTolerant
        val original = "fun run() {\n    val a = 1\n    val b = 2\n\n    println(a + b)\n}\n"
        val res = FuzzyEditPatch.apply(
            original = original,
            search = "val a = 1\nval b = 2\n\n",
            replace = "val a = 10\nval b = 20\n\n",
        )
        assertTrue("Expected indent-tolerant patch with trailing blank line to apply: ${res.error}", res.applied)
        assertEquals(EditPatchMatchTier.INDENT_TOLERANT, res.matchTier)
        assertEquals(
            "fun run() {\n    val a = 10\n    val b = 20\n\n    println(a + b)\n}\n",
            res.updatedText,
        )

        // Overlapping identical-line multi-line windows MUST fail closed as ambiguous when replaceAll=false
        val overlapping = "fun steps() {\n    step()\n    step()\n    step()\n}\n"
        val ambig = FuzzyEditPatch.apply(
            original = overlapping,
            search = "step()\nstep()\n",
            replace = "done()\n",
            replaceAll = false,
        )
        assertFalse("Overlapping multi-line identical matches must fail closed as ambiguous", ambig.applied)
        assertEquals(2, ambig.matchCount)
    }

    @Test
    fun b1_round2_boundedReadRejectsOver4MiBAndMoveRollbackFailsClosedOnOverwriteRestoreError() {
        // Bounded read returns exact bytes up to cap and fails closed (null) at cap + 1
        val exact = ByteArray(1024) { (it and 0xFF).toByte() }
        val over = ByteArray(1025) { (it and 0xFF).toByte() }
        assertArrayEquals(exact, SafWorkspaceFileOps.readBoundedBytesOrNull(ByteArrayInputStream(exact), 1024))
        assertNull(SafWorkspaceFileOps.readBoundedBytesOrNull(ByteArrayInputStream(over), 1024))

        // MOVE rollback with overwritten destination must fail closed and KEEP snapshot when writeFileBytes fails
        val undoDir = tempFolder.newFolder("agent_undo_move_fail")
        val store = AgentWorkspaceUndoStore(undoDir)
        val ws = SafPathSecurity.parseTreeUriMetadata(
            "content://com.android.externalstorage.documents/tree/primary%3AWork",
        )!!
        val entry = store.recordMutation(
            workspace = ws,
            kind = UndoMutationKind.MOVE,
            relativePath = "dst.txt",
            previousRelativePath = "src.txt",
            previousBytes = "overwritten target content".toByteArray(),
            summary = "Moved src.txt -> dst.txt",
        )
        assertNotNull(entry)
        assertTrue(store.hasUndoForWorkspace(ws.treeUriString))

        val failingApplicator = object : WorkspaceUndoApplicator {
            override fun writeFileBytes(relativePath: String, mimeType: String, bytes: ByteArray): Boolean = false
            override fun deleteFile(relativePath: String): Boolean = true
            override fun moveFile(fromRelativePath: String, toRelativePath: String): Boolean = true
        }
        val rb = store.undoLastBatch(ws, failingApplicator)
        assertFalse("MOVE rollback must fail when overwritten target cannot be restored", rb.success)
        assertTrue(
            "Snapshot MUST remain preserved on disk after failed rollback so user does not lose data",
            store.hasUndoForWorkspace(ws.treeUriString),
        )
    }

    @Test
    fun b2b6_round2_fts5DiversifiesPreCancelSkipsProbeAndMainThreadIoOffloaded() {
        // Pre-cancelled download MUST exit before probing mirrors
        val probeCount = java.util.concurrent.atomic.AtomicInteger(0)
        val coord = MirrorProbeCoordinator(probeTimeoutMs = 1_000L)
        val dest = File(tempFolder.root, "cancelled_before_probe.q4rm")
        val res = ResumableHttpDownloader.download(
            url = "http://127.0.0.1:1/a.q4rm",
            mirrors = listOf("http://127.0.0.1:2/a.q4rm"),
            destFile = dest,
            expectedSizeBytes = 1024L,
            expectedSha256 = "0".repeat(64),
            isCancelled = { true },
            onProgress = { _ -> probeCount.incrementAndGet() },
            allowLoopbackForTest = true,
            requireExpectedSha256 = true,
            enableAutoMirrorFailover = true,
            mirrorCoordinator = coord,
        )
        assertFalse(res.success)
        assertEquals("Download paused/cancelled", res.error)
        assertEquals(0, probeCount.get())

        // Verify primary SQLite FTS5 branch widens LIMIT and invokes DocumentChunkDiversifier.diversify()
        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        val fnIdx = storeSrc.indexOf("override fun searchDocumentChunks(")
        assertTrue("Expected searchDocumentChunks() in ChatHistoryStore.kt", fnIdx > 0)
        val fts5Idx = storeSrc.indexOf("if (docChunksFtsMode == MEM_FTS_5", fnIdx)
        val fts4Idx = storeSrc.indexOf("if (docChunksFtsMode == MEM_FTS_4", fnIdx)
        assertTrue("FTS5 branch must precede FTS4 branch inside searchDocumentChunks", fts5Idx in (fnIdx + 1) until fts4Idx)
        val fts5Block = storeSrc.substring(fts5Idx, fts4Idx)
        assertTrue("Primary FTS5 branch must widen candidate cap", fts5Block.contains("val fts5Cap ="))
        assertTrue("Primary FTS5 branch must call DocumentChunkDiversifier.diversify", fts5Block.contains("DocumentChunkDiversifier.diversify(out, bounded)"))

        // Verify preResolvedEndpoint is only reused for primary mirror (idx == 0)
        val dlSrc = resolveAppFile("src/main/java/com/harmony/qwen4/models/ResumableHttpDownloader.kt").readText()
        assertTrue(dlSrc.contains("preResolvedEndpoint = if (idx == 0) preResolvedByUrl[candidateUrl] else null"))

        // Verify SAF workspace undo store checks are offloaded off Main thread and opaque SAF docIds fail safely
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val setSafIdx = vmSrc.indexOf("fun setSafWorkspaceUri(")
        val setSafBody = vmSrc.substring(setSafIdx, (setSafIdx + 900).coerceAtMost(vmSrc.length))
        assertTrue("setSafWorkspaceUri must offload undo store reads onto Dispatchers.IO", setSafBody.contains("viewModelScope.launch(Dispatchers.IO)"))
        val clrSafIdx = vmSrc.indexOf("fun clearSafWorkspace()")
        val clrSafBody = vmSrc.substring(clrSafIdx, (clrSafIdx + 600).coerceAtMost(vmSrc.length))
        assertTrue("clearSafWorkspace must offload undo store cleanup onto Dispatchers.IO", clrSafBody.contains("viewModelScope.launch(Dispatchers.IO)"))
        assertTrue(vmSrc.contains("rawDocId.startsWith(ws.rootTreeDocId)"))
    }
}
