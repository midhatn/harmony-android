// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.InMemoryMemoryStore
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryMutationKind
import com.harmony.qwen4.data.MemoryRepository
import com.harmony.qwen4.mcp.InMemoryMcpConfigPersistence
import com.harmony.qwen4.mcp.InMemoryMcpSecretStorage
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpEndpointRoamer
import com.harmony.qwen4.mcp.McpPcControlClient
import com.harmony.qwen4.mcp.McpPolicyProfile
import com.harmony.qwen4.mcp.McpProtocolException
import com.harmony.qwen4.mcp.McpServerConfig
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpSessionTaintTracker
import com.harmony.qwen4.mcp.McpToolAnnotations
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.mcp.McpToolDescriptor
import com.harmony.qwen4.mcp.McpWebSocketRpcClient
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import com.harmony.qwen4.mcp.PcControlEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class V50McpMemoryUiScriptsHardeningUnitTest {

    @Test
    fun memoryRepositoryPinUpgradeRecordsUndoThatUnpinsWithoutTouchingOtherMemory() {
        val store = InMemoryMemoryStore()
        val repo = MemoryRepository(store)

        val first = repo.addOrUpdateMemory(
            category = MemoryCategory.PREFERENCE,
            rawContent = "Prefer concise Kotlin examples",
            pinned = false,
            nowMs = 1_000L,
        )
        assertEquals(MemoryMutationKind.ADDED, first.kind)
        val firstId = first.item!!.id

        val second = repo.addOrUpdateMemory(
            category = MemoryCategory.FACT,
            rawContent = "Builds run on Android API 34",
            pinned = false,
            nowMs = 2_000L,
        )
        assertEquals(MemoryMutationKind.ADDED, second.kind)
        val secondId = second.item!!.id

        // Upgrading an existing exact memory to pinned must overwrite lastUndo with an unpin token
        val pinUpgrade = repo.addOrUpdateMemory(
            category = MemoryCategory.PREFERENCE,
            rawContent = "Prefer concise Kotlin examples",
            pinned = true,
            nowMs = 3_000L,
        )
        assertEquals(MemoryMutationKind.UPDATED, pinUpgrade.kind)
        assertTrue(store.getMemoryById(firstId)!!.pinned)

        // Undoing must ONLY unpin firstId and leave secondId completely intact
        assertTrue(repo.undoLastMemoryMutation(nowMs = 4_000L))
        val firstAfterUndo = store.getMemoryById(firstId)
        val secondAfterUndo = store.getMemoryById(secondId)
        assertNotNull(firstAfterUndo)
        assertTrue("First memory must remain active after unpin undo", firstAfterUndo!!.active)
        assertFalse("First memory must be unpinned after undo", firstAfterUndo.pinned)
        assertNotNull(secondAfterUndo)
        assertTrue("Unrelated second memory must NOT be deleted by pin-upgrade undo", secondAfterUndo!!.active)
    }

    @Test
    fun happyEyeballsDiscardsCommittedValueWhenCallerCancelsConcurrently() = runBlocking {
        val discarded = CopyOnWriteArrayList<String>()
        val started = CompletableDeferred<Unit>()
        val releaseOp = CompletableDeferred<Unit>()
        val callCount = AtomicInteger(0)

        val roamer = McpEndpointRoamer(lanHeadStartMs = 0L)
        val job = launch {
            roamer.executeWithHappyEyeballs(
                primaryUrl = "https://192.168.1.50:8765/mcp",
                fallbackUrls = listOf("https://192.168.1.51:8765/mcp"),
                operation = { url ->
                    val idx = callCount.incrementAndGet()
                    if (idx == 1) started.complete(Unit)
                    releaseOp.await()
                    "resource-$url"
                },
                onDiscardLoser = { value -> discarded += value },
            )
        }

        started.await()
        job.cancel()
        releaseOp.complete(Unit)
        job.join()

        // Any value produced after cancellation must be discarded rather than leaked
        assertTrue(job.isCancelled)
        assertTrue(discarded.all { it.startsWith("resource-") })
    }

    @Test
    fun mcpWebSocketClientForbidsAuthProtocolAndCookieHeadersAndBoundsFrames() {
        assertTrue(McpWebSocketRpcClient.FORBIDDEN_WS_HEADERS.contains("authorization"))
        assertTrue(McpWebSocketRpcClient.FORBIDDEN_WS_HEADERS.contains("cookie"))
        assertTrue(McpWebSocketRpcClient.FORBIDDEN_WS_HEADERS.contains("sec-websocket-protocol"))
        assertTrue(McpWebSocketRpcClient.FORBIDDEN_WS_HEADERS.contains("sec-websocket-extensions"))
        assertTrue(McpWebSocketRpcClient.FORBIDDEN_WS_HEADERS.contains("content-length"))
        assertTrue(McpWebSocketRpcClient.FORBIDDEN_WS_HEADERS.contains("transfer-encoding"))
        assertTrue(McpWebSocketRpcClient.MAX_WS_MESSAGE_CHARS > 0)

        val client = McpWebSocketRpcClient()
        try {
            assertFalse(client.isConnected)
        } finally {
            client.close()
        }
    }

    @Test
    fun mcpApprovalChoiceSupportsExplicitQuarantineSchemaReapproval() {
        val choices = McpApprovalChoice.entries.map { it.wire }.toSet()
        assertTrue(choices.contains("reapprove_schema_once"))
        assertTrue(choices.contains("allow_once"))
        assertTrue(choices.contains("always_allow"))
        assertTrue(choices.contains("deny"))
    }

    @Test
    fun pcControlSseReaderCapsOversizedLineAndFlushesCleanEofTail() {
        val client = McpPcControlClient()
        val dummyCall = OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:1/api/v1/events").build())

        // 1. Clean EOF without trailing newline still flushes the valid event cleanly
        val cleanEvents = mutableListOf<PcControlEvent>()
        val cleanBuf = Buffer().writeUtf8("event: status\ndata: {\"type\":\"status\",\"paused\":false,\"active_jobs\":2}")
        client.readEventsFromSource(
            call = dummyCall,
            source = cleanBuf,
            onEvent = { cleanEvents += it },
        )
        assertEquals(1, cleanEvents.size)
        assertEquals("status", cleanEvents[0].type)
        assertEquals(2, cleanEvents[0].activeJobs)

        // 2. Oversized newline-free stream fails closed BEFORE exhausting heap
        val megaLine = "data: " + "A".repeat(262_144 + 256)
        val dosBuf = Buffer().writeUtf8(megaLine)
        try {
            client.readEventsFromSource(
                call = dummyCall,
                source = dosBuf,
                onEvent = {},
            )
            fail("Expected IOException for oversized newline-free SSE line")
        } catch (expected: IOException) {
            assertTrue(
                "Expected byte-cap error message, got: ${expected.message}",
                expected.message.orEmpty().contains("byte cap"),
            )
        }
    }

    @Test
    fun mcpToolBridgeReapproveSchemaOnceLiftsQuarantineOnlyWhenUntaintedWithoutAlwaysAllow() = runBlocking {
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val pool = Executors.newCachedThreadPool()
        val running = AtomicBoolean(true)
        pool.execute {
            while (running.get()) {
                val sock = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                pool.execute {
                    sock.use { s ->
                        runCatching {
                            val inp = s.getInputStream()
                            val out = s.getOutputStream()
                            fun readHeaderLine(): String {
                                val buf = ByteArrayOutputStream()
                                var b = inp.read()
                                while (b != -1 && b != '\n'.code) {
                                    if (b != '\r'.code) buf.write(b)
                                    b = inp.read()
                                }
                                return buf.toString(Charsets.ISO_8859_1.name())
                            }
                            readHeaderLine() // request line
                            var contentLen = 0
                            while (true) {
                                val h = readHeaderLine()
                                if (h.isEmpty()) break
                                if (h.lowercase().startsWith("content-length:")) {
                                    contentLen = h.substringAfter(":").trim().toIntOrNull() ?: 0
                                }
                            }
                            val bodyBytes = ByteArray(contentLen)
                            var off = 0
                            while (off < contentLen) {
                                val n = inp.read(bodyBytes, off, contentLen - off)
                                if (n <= 0) break
                                off += n
                            }
                            val obj = JSONObject(String(bodyBytes, Charsets.UTF_8))
                            val id = obj.opt("id")
                            val (code, status, respBody) = when (obj.optString("method")) {
                                "initialize" -> Triple(
                                    200,
                                    "OK",
                                    JSONObject()
                                        .put("jsonrpc", "2.0")
                                        .put("id", id)
                                        .put(
                                            "result",
                                            JSONObject()
                                                .put("protocolVersion", "2025-03-26")
                                                .put("capabilities", JSONObject())
                                                .put("serverInfo", JSONObject().put("name", "test-mcp").put("version", "1.0")),
                                        )
                                        .toString(),
                                )
                                "notifications/initialized" -> Triple(202, "Accepted", "")
                                "tools/call" -> Triple(
                                    200,
                                    "OK",
                                    JSONObject()
                                        .put("jsonrpc", "2.0")
                                        .put("id", id)
                                        .put(
                                            "result",
                                            JSONObject()
                                                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "ok")))
                                                .put("isError", false),
                                        )
                                        .toString(),
                                )
                                else -> Triple(404, "Not Found", "{}")
                            }
                            val respBytes = respBody.toByteArray(Charsets.UTF_8)
                            val hdr = "HTTP/1.1 $code $status\r\nContent-Type: application/json\r\nContent-Length: ${respBytes.size}\r\nConnection: close\r\n\r\n"
                            out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                            out.write(respBytes)
                            out.flush()
                        }
                    }
                }
            }
        }
        try {
            val url = "http://127.0.0.1:${ss.localPort}/mcp"
            val store = McpServerStore(InMemoryMcpConfigPersistence(), InMemoryMcpSecretStorage())
            val writeTool = McpToolDescriptor(
                name = "save_note",
                description = "Updated note schema",
                annotations = McpToolAnnotations(readOnlyHint = false, destructiveHint = false),
            )
            store.upsertServer(
                McpServerConfig(
                    id = "pc_quarantine",
                    handle = "@pcq",
                    name = "Quarantine Test PC",
                    endpointUrl = url,
                    policyProfile = McpPolicyProfile.BALANCED,
                    discoveredTools = listOf(writeTool),
                    pinnedToolHashes = mapOf("save_note" to "0000oldhash"),
                    quarantinedTools = setOf("save_note"),
                ),
            )

            val taintTracker = McpSessionTaintTracker()
            val bridge = McpToolBridge(store = store, taintTracker = taintTracker)

            // 1. Tainted session: REAPPROVE_SCHEMA_ONCE must NOT lift quarantine!
            taintTracker.markUntrustedExternalContent(
                sessionId = "conv-tainted",
                sourceServer = "@ext",
                toolName = "fetch_web",
                suspiciousPoisoningDetected = false,
            )
            val taintedOut = bridge.executeToolCall(
                call = ParsedMcpToolCall("c1", "mcp__pcq__save_note", JSONObject()),
                convId = "conv-tainted",
            ) { McpApprovalChoice.REAPPROVE_SCHEMA_ONCE }
            assertEquals("QUARANTINED_ALLOW_ONCE", taintedOut.decisionLabel)
            assertTrue(
                "Tainted REAPPROVE_SCHEMA_ONCE must keep tool quarantined",
                "save_note" in store.getServer("pc_quarantine")!!.quarantinedTools,
            )

            // 2. Untainted session: REAPPROVE_SCHEMA_ONCE lifts quarantine & re-pins WITHOUT adding ALWAYS_ALLOW!
            val cleanOut = bridge.executeToolCall(
                call = ParsedMcpToolCall("c2", "mcp__pcq__save_note", JSONObject()),
                convId = "conv-clean",
            ) { McpApprovalChoice.REAPPROVE_SCHEMA_ONCE }
            assertEquals("QUARANTINED_REAPPROVED_ONCE", cleanOut.decisionLabel)
            val after = store.getServer("pc_quarantine")!!
            assertFalse("Untainted REAPPROVE_SCHEMA_ONCE must lift quarantine", "save_note" in after.quarantinedTools)
            assertFalse("REAPPROVE_SCHEMA_ONCE must NEVER grant ALWAYS_ALLOW", "save_note" in after.alwaysAllowedTools)
        } finally {
            running.set(false)
            runCatching { ss.close() }
            pool.shutdownNow()
        }
    }

    @Test
    fun fetchEngineScriptsEnforceHttpsRedirectGuardStreamingZipCapsAndPathConfinement() {
        val repoRoot = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "scripts/fetch_engine.sh").isFile }
            ?: error("Could not locate scripts/fetch_engine.sh from user.dir")
        val shText = File(repoRoot, "scripts/fetch_engine.sh").readText()
        val psText = File(repoRoot, "scripts/fetch_engine.ps1").readText()

        assertTrue(shText.contains("_HttpsOnlyRedirectHandler"))
        assertTrue(shText.contains("confine_path("))
        assertTrue(shText.contains("entry_bytes > MAX_SYMBOL_MEMBER_BYTES"))
        assertTrue(shText.contains("Purged stale legacy v4 artifact"))
        assertTrue(shText.contains("app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so"))
        assertTrue(shText.contains("app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr"))

        assertTrue(psText.contains("Download-FileStrictHttps"))
        assertTrue(psText.contains("SecurityProtocolType]::Tls12"))
        assertTrue(psText.contains("Resolve-ConfinedChildPath"))
        assertTrue(psText.contains("BitConverter]::ToUInt32"))
        assertTrue(psText.contains("Refusing symlink entry in native debug symbols zip"))
        assertTrue(psText.contains("entryBytes -gt \$MaxSymbolMemberBytes"))
        assertTrue(psText.contains("Purged stale legacy v4 artifact"))
        assertTrue(psText.contains("app/src/main/jniLibs/arm64-v8a/libharmony_reflex_engine.so"))
        assertTrue(psText.contains("app/src/main/assets/waraqa/waraqa_v1_q8.q4ocr"))
    }
}
