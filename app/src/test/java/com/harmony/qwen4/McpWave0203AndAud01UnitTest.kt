// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.media.AudioManager
import android.media.MediaRecorder
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.InMemoryDocumentChunkIndex
import com.harmony.qwen4.mcp.HarmonyMcpToolHost
import com.harmony.qwen4.mcp.InMemoryMcpConfigPersistence
import com.harmony.qwen4.mcp.InMemoryMcpSecretStorage
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpAuthMode
import com.harmony.qwen4.mcp.McpCancelledNotification
import com.harmony.qwen4.mcp.McpContentBlock
import com.harmony.qwen4.mcp.McpLanMdnsDiscovery
import com.harmony.qwen4.mcp.McpLocalServerHandler
import com.harmony.qwen4.mcp.McpPairUriParser
import com.harmony.qwen4.mcp.McpPcControlClient
import com.harmony.qwen4.mcp.McpPolicyProfile
import com.harmony.qwen4.mcp.McpProgressNotification
import com.harmony.qwen4.mcp.McpProtocolConstants
import com.harmony.qwen4.mcp.McpProtocolException
import com.harmony.qwen4.mcp.McpServerConfig
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpStreamEventListener
import com.harmony.qwen4.mcp.McpStreamableHttpClient
import com.harmony.qwen4.mcp.McpToolAnnotations
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.mcp.McpToolCallResult
import com.harmony.qwen4.mcp.McpToolDescriptor
import com.harmony.qwen4.mcp.ParsedMcpToolCall
import com.harmony.qwen4.mcp.PcControlEvent
import com.harmony.qwen4.mcp.StaticBearerMcpProvider
import com.harmony.qwen4.service.HarmonyAudioBackend
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class McpWave0203AndAud01UnitTest {

    private data class StubReq(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    ) {
        fun header(name: String): String = headers[name.lowercase(Locale.ROOT)].orEmpty()
    }

    private data class StubResp(
        val code: Int,
        val body: String,
        val contentType: String = "application/json; charset=utf-8",
        val headers: Map<String, String> = emptyMap(),
    )

    private class SocketHttpStub(
        private val handler: (StubReq) -> StubResp,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val pool = Executors.newCachedThreadPool()
        private val running = AtomicBoolean(true)

        val port: Int get() = serverSocket.localPort
        val baseUrl: String get() = "http://127.0.0.1:$port"

        init {
            pool.execute {
                while (running.get()) {
                    val sock = try {
                        serverSocket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    pool.execute {
                        sock.use { s ->
                            runCatching {
                                val inp = s.getInputStream()
                                val out = s.getOutputStream()
                                val buf = ByteArrayOutputStream()
                                var b = inp.read()
                                while (b != -1 && b != '\n'.code) {
                                    if (b != '\r'.code) buf.write(b)
                                    b = inp.read()
                                }
                                val reqLine = buf.toString(Charsets.ISO_8859_1.name())
                                if (reqLine.isBlank()) return@runCatching
                                val parts = reqLine.split(' ')
                                val method = parts.getOrNull(0).orEmpty()
                                val path = parts.getOrNull(1).orEmpty().substringBefore('?')
                                val hdrs = linkedMapOf<String, String>()
                                while (true) {
                                    buf.reset()
                                    b = inp.read()
                                    while (b != -1 && b != '\n'.code) {
                                        if (b != '\r'.code) buf.write(b)
                                        b = inp.read()
                                    }
                                    val ln = buf.toString(Charsets.ISO_8859_1.name())
                                    if (ln.isEmpty()) break
                                    val c = ln.indexOf(':')
                                    if (c > 0) hdrs[ln.substring(0, c).trim().lowercase(Locale.ROOT)] = ln.substring(c + 1).trim()
                                }
                                val clen = hdrs["content-length"]?.toIntOrNull() ?: 0
                                val bodyBytes = ByteArray(clen)
                                var off = 0
                                while (off < clen) {
                                    val r = inp.read(bodyBytes, off, clen - off)
                                    if (r <= 0) break
                                    off += r
                                }
                                val resp = handler(StubReq(method, path, hdrs, String(bodyBytes, Charsets.UTF_8)))
                                val respBytes = resp.body.toByteArray(Charsets.UTF_8)
                                val sb = StringBuilder()
                                sb.append("HTTP/1.1 ").append(resp.code).append(" OK\r\n")
                                sb.append("Content-Type: ").append(resp.contentType).append("\r\n")
                                sb.append("Content-Length: ").append(respBytes.size).append("\r\n")
                                sb.append("Connection: close\r\n")
                                for ((k, v) in resp.headers) {
                                    sb.append(k).append(": ").append(v).append("\r\n")
                                }
                                sb.append("\r\n")
                                out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                                if (respBytes.isNotEmpty()) out.write(respBytes)
                                out.flush()
                            }
                        }
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { serverSocket.close() }
            pool.shutdownNow()
        }
    }

    private fun resolveAppFile(rel: String): File {
        val direct = File(rel)
        if (direct.isFile) return direct
        val fromRoot = File("app", rel)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $rel from cwd=${File(".").absolutePath}")
    }

    // ---- MCP-02: harmony-mcp://pair URI Parser, LAN mDNS _mcp._tcp & CUSTOM_HEADERS ----

    @Test
    fun mcp02ParsesOfficialHarmonyMcpPairUriAndHostShorthandAndRejectsUnsafeSchemes() {
        val official = McpPairUriParser.parse(
            "harmony-mcp://pair?url=https%3A%2F%2Fworkstation.local%3A8765&pin=482-915&fp=sha256_abc&handle=pc&ts=https%3A%2F%2Fpc.tail.ts.net&name=Main+PC",
        )
        assertNotNull(official)
        assertEquals("https://workstation.local:8765/mcp", official!!.endpointUrl)
        assertEquals("482915", official.pin)
        assertEquals("@pc", official.handle)
        assertEquals("Main PC", official.displayName)
        assertEquals("sha256_abc", official.tlsFingerprintSha256)
        assertEquals("https://pc.tail.ts.net/mcp", official.tailscaleUrl)

        val shorthand = McpPairUriParser.parse(
            "harmony-mcp://pair?host=my-mac.local&port=9001&scheme=https&pin=651904&handle=mac",
        )
        assertNotNull(shorthand)
        assertEquals("https://my-mac.local:9001/mcp", shorthand!!.endpointUrl)
        assertEquals("651904", shorthand.pin)
        assertEquals("@mac", shorthand.handle)

        val loopbackHttpShorthand = McpPairUriParser.parse(
            "harmony-mcp://pair?host=127.0.0.1&port=9001&scheme=http&pin=651904&handle=mac",
        )
        assertNotNull(loopbackHttpShorthand)
        assertEquals("http://127.0.0.1:9001/mcp", loopbackHttpShorthand!!.endpointUrl)
        // Cleartext non-loopback LAN HTTP rejected to match Android network_security_config.xml
        assertNull(McpPairUriParser.parse("harmony-mcp://pair?host=my-mac.local&port=9001&scheme=http&pin=651904&handle=mac"))

        assertNull(McpPairUriParser.parse("javascript:alert(1)"))
        assertNull(McpPairUriParser.parse("harmony-mcp://pair?url=file:///etc/passwd&pin=123456"))
        assertNull(McpPairUriParser.parse("harmony-mcp://pair?pin=123456"))
        assertNull(McpPairUriParser.parse("https://example.com/pair"))
    }

    @Test
    fun mcp02ParsesLanMdnsRecordsAndEncryptedCustomHeadersAuthMode() = runBlocking {
        val tlsSvc = McpLanMdnsDiscovery.parseMdnsRecord(
            serviceName = "harmony-studio-pc",
            hostAddress = "127.0.0.1",
            port = 8765,
            attributes = mapOf("handle" to "pc", "tls" to "1", "fp" to "fp_deadbeef", "name" to "Studio PC"),
        )
        assertNotNull(tlsSvc)
        assertEquals("https://127.0.0.1:8765/mcp", tlsSvc!!.endpointUrl)
        assertEquals("@pc", tlsSvc.handle)
        assertEquals("Studio PC", tlsSvc.displayName)
        assertTrue(tlsSvc.useHttps)

        val httpSvc = McpLanMdnsDiscovery.parseMdnsRecord(
            serviceName = "harmony-devbox",
            hostAddress = "127.0.0.1",
            port = 8765,
            attributes = mapOf("tls" to "0", "handle" to "server"),
        )
        assertNotNull(httpSvc)
        assertEquals("http://127.0.0.1:8765/mcp", httpSvc!!.endpointUrl)
        assertFalse(httpSvc.useHttps)

        val parsedHeaders = McpServerStore.parseCustomHeadersText(
            """
            # comment line
            X-API-Key: super-secret-key-99
            X-Tenant-Id=acme-lab
            Host: evil.example
            Content-Length: 999
            """.trimIndent(),
        )
        assertEquals(mapOf("X-API-Key" to "super-secret-key-99", "X-Tenant-Id" to "acme-lab"), parsedHeaders)

        val seenApiKey = AtomicReference("")
        val seenTenant = AtomicReference("")
        SocketHttpStub { ex ->
            seenApiKey.set(ex.header("X-API-Key"))
            seenTenant.set(ex.header("X-Tenant-Id"))
            val req = JSONObject(ex.body)
            when (req.optString("method")) {
                "initialize" -> StubResp(
                    200,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", req.get("id"))
                        .put(
                            "result",
                            JSONObject()
                                .put("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_LATEST)
                                .put("capabilities", JSONObject().put("tools", JSONObject()))
                                .put("serverInfo", JSONObject().put("name", "hdr-mcp").put("version", "1.0")),
                        )
                        .toString(),
                )
                "notifications/initialized" -> StubResp(202, "")
                "tools/list" -> StubResp(
                    200,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", req.get("id"))
                        .put("result", JSONObject().put("tools", JSONArray()))
                        .toString(),
                )
                else -> StubResp(200, JSONObject().put("jsonrpc", "2.0").put("id", req.opt("id")).put("result", JSONObject()).toString())
            }
        }.use { srv ->
            val persistence = InMemoryMcpConfigPersistence()
            val secrets = InMemoryMcpSecretStorage()
            val store = McpServerStore(persistence, secrets)
            val cfg = McpServerConfig(
                id = "hdr_srv",
                handle = "@hdr",
                name = "Custom Header MCP",
                endpointUrl = "${srv.baseUrl}/mcp",
                authMode = McpAuthMode.CUSTOM_HEADERS,
                policyProfile = McpPolicyProfile.BALANCED,
            )
            store.upsertServer(cfg)
            store.saveCustomHeaders(cfg.id, parsedHeaders)

            val persistedJson = persistence.readServersJson()
            assertFalse(persistedJson.contains("super-secret-key-99"))
            assertTrue(persistedJson.contains("X-API-Key"))
            assertEquals(McpAuthMode.CUSTOM_HEADERS, store.getServer(cfg.id)?.authMode)

            val bridge = McpToolBridge(store = store)
            bridge.discoverToolsForServer(cfg.id)
            assertEquals("super-secret-key-99", seenApiKey.get())
            assertEquals("acme-lab", seenTenant.get())
        }
    }

    // ---- MCP-03: True Streaming OkHttp BufferedSource SSE (progress, cancelled, Last-Event-ID) ----

    @Test
    fun mcp03StreamingSseDispatchesProgressHandlesCancelAndResumesWithLastEventId() = runBlocking {
        val receivedLastEventId = AtomicReference("")
        val getReconnectCalls = AtomicInteger(0)
        val resumeRpcId = AtomicLong(0L)

        SocketHttpStub { ex ->
            if (ex.method.equals("GET", ignoreCase = true)) {
                getReconnectCalls.incrementAndGet()
                receivedLastEventId.set(ex.header("Last-Event-ID"))
                val targetId = resumeRpcId.get()
                val resumeSse = buildString {
                    append("id: ev-2\n")
                    append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progressToken\":\"tok-r\",\"progress\":100,\"total\":100,\"message\":\"done\"}}\n\n")
                    append("id: ev-3\n")
                    append("data: {\"jsonrpc\":\"2.0\",\"id\":$targetId,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"resumed-ok\"}],\"isError\":false}}\n\n")
                }
                return@SocketHttpStub StubResp(200, resumeSse, contentType = "text/event-stream; charset=utf-8")
            }
            val req = JSONObject(ex.body)
            when (req.optString("method")) {
                "initialize" -> StubResp(
                    200,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", req.get("id"))
                        .put(
                            "result",
                            JSONObject()
                                .put("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_LATEST)
                                .put("capabilities", JSONObject().put("tools", JSONObject()))
                                .put("serverInfo", JSONObject().put("name", "sse-stream-mcp").put("version", "1.0")),
                        )
                        .toString(),
                    headers = mapOf(McpProtocolConstants.HEADER_SESSION_ID to "sse-sess-1"),
                )
                "notifications/initialized" -> StubResp(202, "")
                "tools/call" -> {
                    val id = req.getLong("id")
                    val toolName = req.getJSONObject("params").optString("name")
                    val sse = when (toolName) {
                        "progress_tool" -> buildString {
                            append("id: p1\n")
                            append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progressToken\":\"t1\",\"progress\":25,\"total\":100,\"message\":\"scanning\"}}\n\n")
                            append("id: p2\n")
                            append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progressToken\":\"t1\",\"progress\":80,\"total\":100,\"message\":\"packing\"}}\n\n")
                            append("id: p3\n")
                            append("data: {\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"streamed-done\"}],\"isError\":false}}\n\n")
                        }
                        "resume_tool" -> {
                            resumeRpcId.set(id)
                            buildString {
                                append("id: ev-1\n")
                                append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progressToken\":\"tok-r\",\"progress\":40,\"total\":100,\"message\":\"halfway\"}}\n\n")
                            }
                        }
                        else -> buildString {
                            append("data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":\"$id\",\"reason\":\"user_abort\"}}\n\n")
                        }
                    }
                    StubResp(200, sse, contentType = "text/event-stream; charset=utf-8")
                }
                else -> StubResp(200, """{"jsonrpc":"2.0","id":${req.opt("id")},"result":{}}""")
            }
        }.use { srv ->
            val endpoint = "${srv.baseUrl}/mcp"
            val client = McpStreamableHttpClient()
            client.initialize(endpoint)

            // 1) Incremental notifications/progress delivery + final result
            val progressList = CopyOnWriteArrayList<McpProgressNotification>()
            val r1 = client.callTool(
                endpointUrl = endpoint,
                toolName = "progress_tool",
                streamListener = object : McpStreamEventListener {
                    override fun onProgress(notification: McpProgressNotification) {
                        progressList += notification
                    }
                },
            )
            assertEquals("streamed-done", r1.combinedText)
            assertEquals(2, progressList.size)
            assertEquals(25.0, progressList[0].progress, 0.001)
            assertEquals("scanning", progressList[0].message)
            assertEquals(80.0, progressList[1].progress, 0.001)

            // 2) Resumable Last-Event-ID reconnect after mid-stream disconnect
            val resumeProgress = CopyOnWriteArrayList<McpProgressNotification>()
            val r2 = client.callTool(
                endpointUrl = endpoint,
                toolName = "resume_tool",
                streamListener = object : McpStreamEventListener {
                    override fun onProgress(notification: McpProgressNotification) {
                        resumeProgress += notification
                    }
                },
            )
            assertEquals("resumed-ok", r2.combinedText)
            assertEquals(1, getReconnectCalls.get())
            assertEquals("ev-1", receivedLastEventId.get())
            assertEquals(2, resumeProgress.size)

            // 3) notifications/cancelled aborts cleanly with rpcErrorCode -32800
            val cancelRef = AtomicReference<McpCancelledNotification?>(null)
            var thrown: McpProtocolException? = null
            try {
                client.callTool(
                    endpointUrl = endpoint,
                    toolName = "cancel_tool",
                    streamListener = object : McpStreamEventListener {
                        override fun onCancelled(notification: McpCancelledNotification) {
                            cancelRef.set(notification)
                        }
                    },
                )
            } catch (e: McpProtocolException) {
                thrown = e
            }
            assertNotNull("Expected McpProtocolException on notifications/cancelled", thrown)
            assertEquals(-32800, thrown!!.rpcErrorCode)
            assertEquals("user_abort", cancelRef.get()?.reason)
        }
    }

    // ---- MCP-03: Two-Zone .q4pc-Safe Tool Search (> 12 tools) + Oversized Spill into DocumentChunkIndex ----

    @Test
    fun mcp03TwoZoneToolSearchPreservesPrefixCacheAndSpillsOversizedOutputIntoDocumentChunkIndex() = runBlocking {
        val store = McpServerStore(InMemoryMcpConfigPersistence(), InMemoryMcpSecretStorage())
        val spillIndex = InMemoryDocumentChunkIndex()

        // 1) <= 12 tools -> Zone 1 inline
        val twelveTools = (1..12).map { i -> McpToolDescriptor("tool_$i", "Inline tool number $i") }
        store.upsertServer(
            McpServerConfig(
                id = "pc",
                handle = "@pc",
                name = "Workstation",
                endpointUrl = "http://127.0.0.1:8765/mcp",
                discoveredTools = twelveTools,
            ),
        )
        val bridge = McpToolBridge(store = store, outputSpillStoreProvider = { spillIndex })
        val zone1Prompt = bridge.buildQwenToolSystemPrompt()
        assertTrue(zone1Prompt.contains("mcp__pc__tool_1"))
        assertFalse(zone1Prompt.contains(McpToolBridge.META_TOOL_SEARCH_NAME))

        // 2) > 12 tools -> Zone 2 compact BM25 mcp_tool_search + deterministic server summary
        val sixteenTools = twelveTools + listOf(
            McpToolDescriptor("screen_capture", "Capture desktop screenshot PNG for vision inspection"),
            McpToolDescriptor("shell_exec", "Run PowerShell command on desktop"),
            McpToolDescriptor("git_status", "Inspect git repository status and modified files"),
            McpToolDescriptor("window_focus", "Focus an application window by title"),
        )
        store.upsertServer(store.getServer("pc")!!.copy(discoveredTools = sixteenTools))
        val zone2Prompt = bridge.buildQwenToolSystemPrompt()
        assertTrue(zone2Prompt.contains(McpToolBridge.META_TOOL_SEARCH_NAME))
        assertTrue(zone2Prompt.contains(McpToolBridge.META_OUTPUT_SEARCH_NAME))
        assertTrue(zone2Prompt.contains("@pc (16 tools)"))
        assertFalse("Zone 2 must NOT inline all 16 full tool schemas", zone2Prompt.contains("mcp__pc__tool_1"))

        val searchOutcome = bridge.executeToolCall(
            call = ParsedMcpToolCall(
                id = "tc_search_1",
                rawName = McpToolBridge.META_TOOL_SEARCH_NAME,
                arguments = JSONObject().put("query", "desktop screenshot vision").put("limit", 3),
            ),
            onRequestApproval = { McpApprovalChoice.DENY },
        )
        assertTrue(searchOutcome.allowed)
        assertFalse(searchOutcome.isError)
        val searchJson = JSONObject(searchOutcome.textSummary)
        assertTrue(searchJson.getInt("matched_count") >= 1)
        val topToolName = searchJson.getJSONArray("tools").getJSONObject(0).getJSONObject("function").getString("name")
        assertEquals("mcp__pc__screen_capture", topToolName)

        // 3) Oversized tool output (> 4,096 chars) spills into DocumentChunkIndex & is searchable via mcp_output_search
        val hugeBodyText = buildString {
            repeat(120) { i ->
                append("Log line #$i: routine telemetry heartbeat payload padding text for chunking verification.\n")
            }
            append("CRITICAL_NEEDLE_ALPHA_7742: root cause identified in shader cache pipeline.\n")
            repeat(20) { i ->
                append("Trailing log line #$i: shutdown complete.\n")
            }
        }
        assertTrue(hugeBodyText.length > McpToolBridge.MAX_INLINE_OUTPUT_CHARS)

        SocketHttpStub { ex ->
            val req = JSONObject(ex.body)
            when (req.optString("method")) {
                "initialize" -> StubResp(
                    200,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", req.get("id"))
                        .put(
                            "result",
                            JSONObject()
                                .put("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_LATEST)
                                .put("capabilities", JSONObject().put("tools", JSONObject()))
                                .put("serverInfo", JSONObject().put("name", "huge-mcp").put("version", "1.0")),
                        )
                        .toString(),
                )
                "notifications/initialized" -> StubResp(202, "")
                "tools/call" -> StubResp(
                    200,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", req.get("id"))
                        .put(
                            "result",
                            JSONObject()
                                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", hugeBodyText)))
                                .put("isError", false),
                        )
                        .toString(),
                )
                else -> StubResp(200, """{"jsonrpc":"2.0","id":${req.opt("id")},"result":{}}""")
            }
        }.use { srv ->
            store.upsertServer(
                McpServerConfig(
                    id = "loghost",
                    handle = "@logs",
                    name = "Logs Host",
                    endpointUrl = "${srv.baseUrl}/mcp",
                    policyProfile = McpPolicyProfile.READONLY,
                    discoveredTools = listOf(
                        McpToolDescriptor(
                            name = "read_huge_log",
                            description = "Reads full log file",
                            annotations = McpToolAnnotations(readOnlyHint = true),
                        ),
                    ),
                ),
            )

            val hugeOutcome = bridge.executeToolCall(
                call = ParsedMcpToolCall(id = "call_huge_1", rawName = "mcp__logs__read_huge_log", arguments = JSONObject()),
                convId = "conv_spill_test",
                onRequestApproval = { McpApprovalChoice.DENY },
            )
            assertTrue(hugeOutcome.allowed)
            assertFalse(hugeOutcome.isError)
            assertNotNull("Oversized output must spill into DocumentChunkIndex", hugeOutcome.spilledDocId)
            assertTrue("Expected multiple spilled chunks", hugeOutcome.spilledChunkCount >= 4)
            assertTrue(hugeOutcome.textSummary.contains(McpToolBridge.META_OUTPUT_SEARCH_NAME))
            assertTrue(spillIndex.hasDocumentChunks("conv_spill_test"))

            val retrieveOutcome = bridge.executeToolCall(
                call = ParsedMcpToolCall(
                    id = "call_lookup_1",
                    rawName = McpToolBridge.META_OUTPUT_SEARCH_NAME,
                    arguments = JSONObject()
                        .put("doc_id", hugeOutcome.spilledDocId)
                        .put("query", "CRITICAL_NEEDLE_ALPHA_7742 shader cache"),
                ),
                convId = "conv_spill_test",
                onRequestApproval = { McpApprovalChoice.DENY },
            )
            assertTrue(retrieveOutcome.allowed)
            assertTrue(retrieveOutcome.textSummary.contains("CRITICAL_NEEDLE_ALPHA_7742"))
        }
    }

    // ---- MCP-03: Bounded activeSessions LRU Cap (64) + TTL Eviction in McpLocalServerHandler ----

    @Test
    fun mcp03LocalServerBoundsActiveSessionsWithLruCapAndTtlEviction() = runBlocking {
        val nowMs = AtomicLong(1_000_000L)
        val fakeHost = object : HarmonyMcpToolHost {
            override suspend fun harmonyChat(prompt: String, systemPrompt: String?, reasoningEffort: String?, maxTokens: Int?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyOcrArabic(imageBase64: String, autoOrient: Boolean) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyGenerateImage(prompt: String, aspectRatio: String?, qualityMode: String?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyStatus() =
                McpToolCallResult(listOf(McpContentBlock.Text("{}")))
        }
        val handler = McpLocalServerHandler(
            host = fakeHost,
            requireAuthProvider = { false },
            maxActiveSessions = McpLocalServerHandler.MAX_ACTIVE_SESSIONS,
            sessionTtlMs = 60_000L,
            clockMs = { nowMs.get() },
        )

        val initBody = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18"}}"""
        val issuedIds = mutableListOf<String>()
        repeat(70) {
            nowMs.addAndGet(100L)
            val resp = handler.handleHttpRequest("POST", "/mcp", mapOf("Host" to "127.0.0.1:8081"), initBody)
            assertEquals(200, resp.statusCode)
            val sid = resp.extraHeaders[McpProtocolConstants.HEADER_SESSION_ID].orEmpty()
            assertTrue(sid.isNotBlank())
            issuedIds += sid
        }
        assertEquals(64, handler.activeSessionCount())
        assertFalse(handler.isSessionActive(issuedIds[0]))
        assertFalse(handler.isSessionActive(issuedIds[5]))
        assertTrue(handler.isSessionActive(issuedIds[6]))
        assertTrue(handler.isSessionActive(issuedIds.last()))

        nowMs.addAndGet(65_000L)
        assertEquals(0, handler.activeSessionCount())
        assertFalse(handler.isSessionActive(issuedIds.last()))
    }

    // ---- MCP-03: Live harmony_mcp /api/v1/events SSE & /api/v1/control cancel_all / pause / resume ----

    @Test
    fun mcp03PcControlClientStreamsLiveEventsAndDispatchesEmergencyStopAndPause() = runBlocking {
        val lastControlAction = AtomicReference("")
        val authHeaderSeen = AtomicReference("")
        SocketHttpStub { ex ->
            when (ex.path) {
                "/api/v1/events" -> {
                    authHeaderSeen.set(ex.header("Authorization"))
                    val sse = buildString {
                        append("event: snapshot\n")
                        append("data: {\"type\":\"snapshot\",\"paused\":false,\"active_jobs\":2,\"version\":\"1.0.0\"}\n\n")
                        append("event: activity\n")
                        append("data: {\"type\":\"activity\",\"tool\":\"shell_exec\",\"label\":\"Running pytest\"}\n\n")
                    }
                    StubResp(200, sse, contentType = "text/event-stream; charset=utf-8")
                }
                "/api/v1/control" -> {
                    val req = JSONObject(ex.body)
                    val action = req.optString("action")
                    lastControlAction.set(action)
                    val reply = when (action) {
                        "cancel_all" -> """{"status":"ok","action":"cancel_all","cancelled_jobs":2}"""
                        "pause" -> """{"status":"ok","action":"pause","paused":true}"""
                        "resume" -> """{"status":"ok","action":"resume","paused":false}"""
                        else -> """{"error":"bad_action"}"""
                    }
                    StubResp(200, reply)
                }
                else -> StubResp(404, """{"error":"not_found"}""")
            }
        }.use { srv ->
            val mcpUrl = "${srv.baseUrl}/mcp"
            assertEquals(srv.baseUrl, McpPcControlClient.deriveControlBaseUrl(mcpUrl))

            val client = McpPcControlClient()
            val events = CopyOnWriteArrayList<PcControlEvent>()
            val latch = CountDownLatch(2)
            val call = client.openEventsStream(
                mcpEndpointUrl = mcpUrl,
                authHeader = "Bearer live_tok_123",
                onEvent = { ev ->
                    events += ev
                    latch.countDown()
                },
            )
            assertTrue("Expected 2 SSE events from /api/v1/events", latch.await(5, TimeUnit.SECONDS))
            call.cancel()
            assertEquals("Bearer live_tok_123", authHeaderSeen.get())
            assertEquals("snapshot", events[0].type)
            assertEquals(2, events[0].activeJobs)
            assertEquals("activity", events[1].type)
            assertEquals("shell_exec", events[1].tool)

            val auth = StaticBearerMcpProvider { "live_tok_123" }
            val stopRes = client.sendControlAction(mcpUrl, McpPcControlClient.ACTION_CANCEL_ALL, auth)
            assertTrue(stopRes.ok)
            assertEquals(2, stopRes.cancelledJobs)
            assertEquals("cancel_all", lastControlAction.get())

            val pauseRes = client.sendControlAction(mcpUrl, McpPcControlClient.ACTION_PAUSE, auth)
            assertTrue(pauseRes.ok)
            assertEquals(true, pauseRes.paused)
        }
    }

    // ---- AUD-01: Opt-In Media-Friendly Mic Mode (VOICE_RECOGNITION + MAY_DUCK + pause-mic-during-TTS) ----

    @Test
    fun aud01MediaFriendlyMicModePausesVadDuringTtsAndPreservesDefaultFullDuplexAec() {
        assertEquals(MediaRecorder.AudioSource.VOICE_COMMUNICATION, FullDuplexVoiceSession.selectAudioSourceForMode(false))
        assertEquals(MediaRecorder.AudioSource.VOICE_RECOGNITION, FullDuplexVoiceSession.selectAudioSourceForMode(true))
        assertEquals(AudioManager.AUDIOFOCUS_NONE, FullDuplexVoiceSession.selectAudioFocusGainForMode(false))
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, FullDuplexVoiceSession.selectAudioFocusGainForMode(true))

        val vadProb = AtomicReference(0.95f)
        val bargeInCount = AtomicInteger(0)
        val transcribed = AtomicReference("")
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 1L
            override fun close(handle: Long) = Unit
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String =
                """{"ok":true,"text":"wav","language":"en"}"""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = """{"native_loaded":true,"asr_ready":true,"tts_ready":true}"""
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = vadProb.get()
            override fun vadReset(handle: Long) = Unit
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String =
                """{"ok":true,"text":"hello after tts","language":"en"}"""
            override fun synthesizePcm16(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
            ): ShortArray = ShortArray(320)
        }
        val fakeSink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() = Unit
            override fun resumeSoft() = Unit
            override fun flushImmediately() = Unit
            override fun release() = Unit
        }
        val callbacks = object : FullDuplexTurnCallbacks {
            override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {
                bargeInCount.incrementAndGet()
            }
            override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                transcribed.set(transcript)
            }
            override fun onFallbackToSystemTts(epoch: Long, clauseText: String) = Unit
        }

        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = fakeSink,
            callbacks = callbacks,
            audioEngineHandleProvider = { 1L },
            tentativeBargeInFrames = 3,
            commitBargeInFrames = 6,
            speechStartFrames = 2,
            normalSilenceEndpointFrames = 3,
            briefSpeechSilenceEndpointFrames = 3,
        )
        session.setMediaFriendlyMicMode(true)
        session.startFullDuplex(aecActive = false, noiseSuppressorActive = true)
        assertTrue(session.snapshot.value.mediaFriendlyMicMode)

        // While assistant is speaking in Media-Friendly Mic Mode, high VAD energy MUST NOT trigger echo barge-in!
        session.beginAssistantTurn()
        val frame = ShortArray(320) { 1000 }
        repeat(10) { session.processMicFrame(frame) }
        assertEquals(FullDuplexState.THINKING_AND_SPEAKING, session.snapshot.value.state)
        assertEquals(0, bargeInCount.get())

        // Explicit manual orb interrupt STILL works immediately!
        session.triggerManualInterruptOrSend()
        assertEquals(1, bargeInCount.get())
        assertEquals(FullDuplexState.LISTENING, session.snapshot.value.state)

        // After returning to LISTENING, normal user speech captures & transcribes cleanly!
        vadProb.set(0.90f)
        repeat(4) { session.processMicFrame(frame) }
        assertEquals(FullDuplexState.USER_SPEAKING, session.snapshot.value.state)
        vadProb.set(0.05f)
        repeat(4) { session.processMicFrame(frame) }
        assertEquals("hello after tts", transcribed.get())

        // Verify sacred manifest & deep-link wiring (ZERO CAMERA, ZERO FOREGROUND_SERVICE_MICROPHONE!)
        val manifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:scheme=\"harmony-mcp\""))
        assertTrue(manifest.contains("android:host=\"pair\""))
        assertFalse(manifest.contains("android.permission.CAMERA"))
        assertFalse(manifest.contains("android.permission.FOREGROUND_SERVICE_MICROPHONE"))
    }
}
