// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.mcp.DiscoveredMcpLanService
import com.harmony.qwen4.mcp.InMemoryMcpConfigPersistence
import com.harmony.qwen4.mcp.InMemoryMcpSecretStorage
import com.harmony.qwen4.mcp.McpAuthMode
import com.harmony.qwen4.mcp.McpConfigImporter
import com.harmony.qwen4.mcp.McpEndpointRoamer
import com.harmony.qwen4.mcp.McpEndpointRouteConfig
import com.harmony.qwen4.mcp.McpLanMdnsDiscovery
import com.harmony.qwen4.mcp.McpMdnsServiceReResolver
import com.harmony.qwen4.mcp.McpOAuthPkceClient
import com.harmony.qwen4.mcp.McpPairUriParser
import com.harmony.qwen4.mcp.McpPcControlClient
import com.harmony.qwen4.mcp.McpProtocolConstants
import com.harmony.qwen4.mcp.McpProtocolException
import com.harmony.qwen4.mcp.McpServerConfig
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpStreamableHttpClient
import com.harmony.qwen4.mcp.McpTofuPinStatus
import com.harmony.qwen4.mcp.McpTofuTlsMismatchException
import com.harmony.qwen4.mcp.McpTofuTlsPinStore
import com.harmony.qwen4.mcp.McpTofuVerificationResult
import com.harmony.qwen4.mcp.PcControlBackoffPolicy
import com.harmony.qwen4.mcp.PcControlEvent
import com.harmony.qwen4.mcp.PcControlEventSupervisor
import com.harmony.qwen4.mcp.PcControlSupervisorCallbacks
import com.harmony.qwen4.mcp.StaticBearerMcpProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class V41McpRoamingSseSupervisorUnitTest {

    private data class Req(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    ) {
        fun header(name: String): String = headers[name.lowercase(Locale.ROOT)].orEmpty()
    }

    private data class Resp(
        val code: Int = 200,
        val body: String = "",
        val contentType: String = "application/json; charset=utf-8",
        val headers: Map<String, String> = emptyMap(),
    )

    private class LoopbackHttpServer(
        private val rawHandler: (Req, OutputStream) -> Unit,
    ) : Closeable {
        private val ss = bindNonEphemeralLoopbackSocket(backlog = 32)
        private val pool = Executors.newCachedThreadPool { r ->
            Thread(r, "loopback-http-worker-${ss.localPort}").apply { isDaemon = true }
        }
        private val running = AtomicBoolean(true)
        private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
        private val acceptDoneLatch = CountDownLatch(1)
        private val acceptThread: Thread

        val port: Int get() = ss.localPort
        val baseUrl: String get() = "http://127.0.0.1:$port"

        init {
            acceptThread = Thread(
                {
                    try {
                        while (running.get() && !ss.isClosed) {
                            val sock = try {
                                ss.accept()
                            } catch (_: Throwable) {
                                break
                            }
                            if (!running.get() || ss.isClosed) {
                                runCatching { sock.close() }
                                break
                            }
                            activeSockets.add(sock)
                            try {
                                pool.execute {
                                    try {
                                        sock.use { s ->
                                            runCatching {
                                                s.soTimeout = 15_000
                                                val inp = BufferedInputStream(s.getInputStream(), 4096)
                                                val out = s.getOutputStream()
                                                val buf = ByteArrayOutputStream()
                                                var b = inp.read()
                                                while (b != -1 && b != '\n'.code) {
                                                    if (b != '\r'.code) buf.write(b)
                                                    b = inp.read()
                                                }
                                                val line = buf.toString(Charsets.ISO_8859_1.name())
                                                if (line.isBlank()) return@runCatching
                                                val parts = line.split(' ')
                                                val method = parts.getOrNull(0).orEmpty()
                                                val path = parts.getOrNull(1).orEmpty()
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
                                                    val idx = ln.indexOf(':')
                                                    if (idx > 0) {
                                                        hdrs[ln.substring(0, idx).trim().lowercase(Locale.ROOT)] =
                                                            ln.substring(idx + 1).trim()
                                                    }
                                                }
                                                val clen = hdrs["content-length"]?.toIntOrNull() ?: 0
                                                val bodyBytes = ByteArray(clen)
                                                var off = 0
                                                while (off < clen) {
                                                    val r = inp.read(bodyBytes, off, clen - off)
                                                    if (r <= 0) break
                                                    off += r
                                                }
                                                rawHandler(Req(method, path, hdrs, String(bodyBytes, Charsets.UTF_8)), out)
                                            }
                                        }
                                    } finally {
                                        activeSockets.remove(sock)
                                    }
                                }
                            } catch (_: Throwable) {
                                // Executor shut down concurrently — close sock immediately so the peer never hangs!
                                activeSockets.remove(sock)
                                runCatching { sock.close() }
                                break
                            }
                        }
                    } finally {
                        runCatching { ss.close() }
                        acceptDoneLatch.countDown()
                    }
                },
                "loopback-http-accept-${ss.localPort}",
            ).apply {
                isDaemon = true
                start()
            }
        }

        override fun close() {
            running.set(false)
            runCatching { ss.close() }
            // Wait for acceptThread to exit ss.accept() so JDK 17 NioSocketImpl.endAccept() ->
            // tryFinishClose() actually closes the OS listening FD on Linux BEFORE close() returns.
            runCatching { acceptDoneLatch.await(2, TimeUnit.SECONDS) }
            runCatching { acceptThread.join(2_000L) }
            // Drain via iterator (never ConcurrentHashMap.KeySetView.toList() size==1 TOCTOU).
            val it = activeSockets.iterator()
            while (it.hasNext()) {
                val s = it.next()
                it.remove()
                runCatching { s.close() }
            }
            pool.shutdownNow()
            runCatching { pool.awaitTermination(2, TimeUnit.SECONDS) }
        }

        companion object {
            fun writeHttpResponse(out: OutputStream, resp: Resp) {
                val bytes = resp.body.toByteArray(Charsets.UTF_8)
                val sb = StringBuilder()
                sb.append("HTTP/1.1 ").append(resp.code).append(" OK\r\n")
                sb.append("Content-Type: ").append(resp.contentType).append("\r\n")
                sb.append("Content-Length: ").append(bytes.size).append("\r\n")
                sb.append("Connection: close\r\n")
                for ((k, v) in resp.headers) {
                    sb.append(k).append(": ").append(v).append("\r\n")
                }
                sb.append("\r\n")
                out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
                if (bytes.isNotEmpty()) out.write(bytes)
                out.flush()
            }

            fun writeSseHeaders(out: OutputStream) {
                val hdr = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: text/event-stream; charset=utf-8\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }

            fun simple(handler: (Req) -> Resp): LoopbackHttpServer =
                LoopbackHttpServer { req, out -> writeHttpResponse(out, handler(req)) }
        }
    }

    private fun allocateClosedLoopbackUrl(): String {
        val port = bindNonEphemeralLoopbackSocket(backlog = 1).use { it.localPort }
        return "http://127.0.0.1:$port/mcp"
    }

    companion object {
        private val nextTestPortCursor = AtomicInteger(21_000 + (System.nanoTime().toInt() and 0x0FFF))

        /**
         * Binds a loopback [ServerSocket] strictly inside `20000..29999` (below Linux's
         * `32768..60999` and Windows' `49152..65535` client ephemeral port ranges) so closing
         * a server socket and immediately dialing it can NEVER trigger Linux TCP self-connect!
         */
        private fun bindNonEphemeralLoopbackSocket(backlog: Int): ServerSocket {
            val loopback = InetAddress.getByName("127.0.0.1")
            repeat(512) {
                val candidate = 20_000 + Math.floorMod(nextTestPortCursor.getAndIncrement(), 10_000)
                try {
                    return ServerSocket(candidate, backlog, loopback)
                } catch (_: IOException) {
                    // Port in use; advance cursor
                }
            }
            return ServerSocket(0, backlog, loopback)
        }
    }

    private fun resolveAppFile(rel: String): File {
        val direct = File(rel)
        if (direct.isFile) return direct
        val fromRoot = File("app", rel)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $rel from cwd=${File(".").absolutePath}")
    }

    private fun initOkJson(id: Any?, serverName: String = "test-mcp"): String = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id)
        .put(
            "result",
            JSONObject()
                .put("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_LATEST)
                .put("capabilities", JSONObject().put("tools", JSONObject()))
                .put("serverInfo", JSONObject().put("name", serverName).put("version", "4.1.0")),
        )
        .toString()

    private fun lanIp(a: Int, b: Int, c: Int, d: Int): String = "$a.$b.$c.$d"

    // =========================================================================
    // Sys #1: fallbackEndpointUrls persistence + SSRF/cleartext firewall + parsing
    // =========================================================================

    @Test
    fun sys1_fallbackEndpointUrlsJsonPersistenceBackwardCompatAndFirewallEnforcement() {
        val persistence = InMemoryMcpConfigPersistence()
        val store = McpServerStore(persistence, InMemoryMcpSecretStorage())
        val lanHost42 = "10.20.30.42"
        val lanHost50 = "10.20.30.50"
        val lanHost99 = "10.20.30.99"

        // 1. Legacy JSON without fallback_endpoint_urls / last_reachable_endpoint_url / discovered_service_name
        val legacyJson = JSONArray().put(
            JSONObject()
                .put("id", "legacy_pc")
                .put("handle", "@pc")
                .put("name", "Legacy PC")
                .put("endpoint_url", "https://$lanHost42:8765/mcp")
                .put("enabled", true),
        ).toString()
        persistence.writeServersJson(legacyJson)
        val loadedLegacy = store.getServer("legacy_pc")
        assertNotNull(loadedLegacy)
        assertEquals(emptyList<String>(), loadedLegacy!!.fallbackEndpointUrls)
        assertEquals("", loadedLegacy.lastReachableEndpointUrl)
        assertEquals("", loadedLegacy.discoveredServiceName)

        // 2. Persist valid Tailscale HTTPS fallback while attempting to smuggle SSRF + cleartext URLs
        val dirtyConfig = McpServerConfig(
            id = "pc",
            handle = "@pc",
            name = "Workstation",
            endpointUrl = "https://$lanHost42:8765/mcp",
            authMode = McpAuthMode.OAUTH_PKCE_PIN,
            fallbackEndpointUrls = listOf(
                "https://$lanHost42:8765/mcp/", // duplicate of primary -> stripped
                "https://my-pc.tailnet123.ts.net/mcp", // valid Tailscale HTTPS -> kept
                "http://$lanHost42:8765/mcp", // cleartext LAN HTTP -> BLOCKED
                "http://example.com/mcp", // cleartext public HTTP -> BLOCKED
                "ws://10.20.30.5:8765/mcp", // cleartext LAN WS -> BLOCKED
                "https://169.254.169.254/latest/meta-data/", // cloud metadata SSRF -> BLOCKED
                "https://[fe80::1]:8765/mcp", // IPv6 link-local -> BLOCKED
                "https://0.0.0.0:8765/mcp", // unspecified -> BLOCKED
                "https://metadata.google.internal/computeMetadata/v1/", // GCP metadata -> BLOCKED
                "https://user:pass@my-pc.tailnet123.ts.net/mcp", // embedded credentials -> BLOCKED
                "https://my-pc.tailnet123.ts.net/mcp", // duplicate -> stripped
                "https://backup.example.org/mcp", // arbitrary public HTTPS domain -> BLOCKED (#199 P1-1)
                "https://10.20.30.99:8765/mcp", // valid private LAN HTTPS fallback -> kept
            ),
            lastReachableEndpointUrl = "https://169.254.169.254/latest/meta-data/", // poisoned -> stripped
            discoveredServiceName = "harmony-pc\r\n",
        )
        store.upsertServer(dirtyConfig)

        val reloaded = store.getServer("pc")
        assertNotNull(reloaded)
        assertEquals(
            listOf("https://my-pc.tailnet123.ts.net/mcp", "https://10.20.30.99:8765/mcp"),
            reloaded!!.fallbackEndpointUrls,
        )
        assertEquals("", reloaded.lastReachableEndpointUrl)
        assertEquals("harmony-pc", reloaded.discoveredServiceName)

        // 3. Direct JSON tampering in persistence is ALSO sanitized on loadServers() / fromJson()
        val tamperedRaw = JSONArray(persistence.readServersJson())
        val pcIdx = (0 until tamperedRaw.length()).first { tamperedRaw.getJSONObject(it).optString("id") == "pc" }
        tamperedRaw.getJSONObject(pcIdx).put(
            "fallback_endpoint_urls",
            JSONArray(
                listOf(
                    "https://169.254.169.254/latest/meta-data/",
                    "http://10.20.30.40:8765/mcp",
                    "https://my-pc.tailnet123.ts.net/mcp",
                ),
            ),
        )
        tamperedRaw.getJSONObject(pcIdx).put("last_reachable_endpoint_url", "https://evil.unlisted.example/mcp")
        persistence.writeServersJson(tamperedRaw.toString())

        val rehydrated = store.getServer("pc")!!
        assertEquals(listOf("https://my-pc.tailnet123.ts.net/mcp"), rehydrated.fallbackEndpointUrls)
        assertEquals(
            "lastReachableEndpointUrl must only accept URLs present in primary or validated fallbacks",
            "",
            rehydrated.lastReachableEndpointUrl,
        )

        // 4. recordReachableEndpoint persists valid fallback winner & rejects unlisted/unsafe URLs
        store.recordReachableEndpoint("pc", "https://169.254.169.254/latest/meta-data/")
        assertEquals("", store.getServer("pc")!!.lastReachableEndpointUrl)
        store.recordReachableEndpoint("pc", "https://my-pc.tailnet123.ts.net/mcp")
        assertEquals("https://my-pc.tailnet123.ts.net/mcp", store.getServer("pc")!!.lastReachableEndpointUrl)

        // 5. updatePrimaryEndpointFromMdns updates LAN IP only for matching serviceName & private tier
        store.updatePrimaryEndpointFromMdns("pc", "https://evil-public.example.com/mcp", "harmony-pc")
        assertEquals("https://$lanHost42:8765/mcp", store.getServer("pc")!!.endpointUrl)
        store.updatePrimaryEndpointFromMdns("pc", "https://$lanHost99:8765/mcp", "wrong-service")
        assertEquals("https://$lanHost42:8765/mcp", store.getServer("pc")!!.endpointUrl)
        store.updatePrimaryEndpointFromMdns("pc", "https://$lanHost99:8765/mcp", "harmony-pc")
        val mdnsUpdated = store.getServer("pc")!!
        assertEquals("https://$lanHost99:8765/mcp", mdnsUpdated.endpointUrl)
        assertEquals("https://$lanHost99:8765/mcp", mdnsUpdated.lastReachableEndpointUrl)
        assertEquals(listOf("https://my-pc.tailnet123.ts.net/mcp"), mdnsUpdated.fallbackEndpointUrls)

        // 6. McpConfigImporter validates fallbackUrls & reports policy errors on bad ones
        val importJson = """
            {
              "mcpServers": {
                "workpc": {
                  "url": "https://$lanHost50:8765/mcp",
                  "fallbackUrls": [
                    "https://workpc.tailnet.ts.net/mcp",
                    "http://$lanHost50:8765/mcp",
                    "https://169.254.169.254/latest/meta-data/"
                  ]
                }
              }
            }
        """.trimIndent()
        val imp = McpConfigImporter.parseConfigJson(importJson)
        assertEquals(1, imp.importedServers.size)
        assertEquals(
            listOf("https://workpc.tailnet.ts.net/mcp"),
            imp.importedServers[0].config.fallbackEndpointUrls,
        )
        assertEquals("Expected 2 firewall errors for cleartext LAN + metadata fallbacks", 2, imp.errors.size)

        // 7. Pair URI & mDNS parsing preserve valid `ts` Tailscale URL and reject unsafe `ts`
        val pair = McpPairUriParser.parse(
            "harmony-mcp://pair?url=https://$lanHost42:8765/mcp&pin=654321&handle=pc&svc=harmony-pc&ts=https://my-pc.tailnet.ts.net",
        )
        assertNotNull(pair)
        assertEquals("https://my-pc.tailnet.ts.net/mcp", pair!!.tailscaleUrl)
        assertEquals("harmony-pc", pair.serviceName)

        val pairBadTs = McpPairUriParser.parse(
            "harmony-mcp://pair?url=https://$lanHost42:8765/mcp&pin=654321&ts=https://169.254.169.254/mcp",
        )
        assertNotNull(pairBadTs)
        assertEquals("", pairBadTs!!.tailscaleUrl)

        val mdns = McpLanMdnsDiscovery.parseMdnsRecord(
            serviceName = "harmony-pc",
            hostAddress = lanHost42,
            port = 8765,
            attributes = mapOf("tls" to "1", "ts" to "https://my-pc.tailnet.ts.net/mcp"),
        )
        assertNotNull(mdns)
        assertEquals("https://my-pc.tailnet.ts.net/mcp", mdns!!.tailscaleUrl)
        assertEquals("harmony-pc", mdns.serviceName)
    }

    // =========================================================================
    // Sys #1: Happy-Eyeballs 800 ms LAN head start + automatic Tailscale failover
    // =========================================================================

    @Test
    fun sys1_happyEyeballsLanHeadStartWinsWithoutTouchingFallback() = runBlocking {
        val fallbackCalls = AtomicInteger(0)
        val promoted = AtomicReference<Triple<String, Boolean, Boolean>?>(null)
        val roamer = McpEndpointRoamer(lanHeadStartMs = 800L)

        val primaryUrl = "http://127.0.0.1:18081/mcp"
        val fallbackUrl = "https://my-pc.tailnet.ts.net/mcp"

        val startedMs = System.currentTimeMillis()
        val result = roamer.executeWithHappyEyeballs(
            primaryUrl = primaryUrl,
            fallbackUrls = listOf(fallbackUrl),
            onEndpointPromoted = { url, fb, mdns -> promoted.set(Triple(url, fb, mdns)) },
        ) { url ->
            if (url == fallbackUrl) {
                fallbackCalls.incrementAndGet()
                "fallback-ok"
            } else {
                delay(25)
                "lan-ok"
            }
        }
        val elapsedMs = System.currentTimeMillis() - startedMs

        assertEquals(primaryUrl, result.endpointUrl)
        assertEquals("lan-ok", result.value)
        assertFalse(result.usedFallback)
        assertEquals("Fallback must NOT be dialed when LAN succeeds within 800 ms", 0, fallbackCalls.get())
        assertTrue("Fast LAN win should complete well under 800 ms (took ${elapsedMs}ms)", elapsedMs < 500L)
        assertEquals(Triple(primaryUrl, false, false), promoted.get())
    }

    @Test
    fun sys1_happyEyeballsStalledLanWaitsHeadStartThenFailsOverAtomicallyToTailscale() = runBlocking {
        val primaryStartedAt = AtomicLong(0L)
        val fallbackStartedAt = AtomicLong(0L)
        val primaryCancelled = AtomicBoolean(false)
        val promotedCount = AtomicInteger(0)
        val roamer = McpEndpointRoamer(lanHeadStartMs = 800L)

        val primaryUrl = "http://127.0.0.1:18082/mcp"
        val fallbackUrl = "https://my-pc.tailnet.ts.net/mcp"

        val result = roamer.executeWithHappyEyeballs(
            primaryUrl = primaryUrl,
            fallbackUrls = listOf(fallbackUrl),
            onEndpointPromoted = { _, _, _ -> promotedCount.incrementAndGet() },
        ) { url ->
            if (url == primaryUrl) {
                primaryStartedAt.set(System.currentTimeMillis())
                try {
                    delay(10_000L) // simulated blackholed LAN SYN stall
                } finally {
                    primaryCancelled.set(true)
                }
                "lan-never"
            } else {
                fallbackStartedAt.set(System.currentTimeMillis())
                delay(20L)
                "tailscale-ok"
            }
        }

        val headStartObserved = fallbackStartedAt.get() - primaryStartedAt.get()
        assertEquals(fallbackUrl, result.endpointUrl)
        assertEquals("tailscale-ok", result.value)
        assertTrue(result.usedFallback)
        assertTrue(
            "Fallback must wait ~800 ms LAN head start before racing stalled LAN (observed=${headStartObserved}ms)",
            headStartObserved >= 700L,
        )
        assertTrue("Winning fallback must cancel hung primary LAN job", primaryCancelled.get())
        assertEquals("Winner promotion callback must fire atomically once", 1, promotedCount.get())
    }

    @Test
    fun sys1_happyEyeballsImmediateLanRefusalFailsOverImmediatelyAndDiscardsLoser() = runBlocking {
        val roamer = McpEndpointRoamer(lanHeadStartMs = 800L)
        val primaryUrl = "http://127.0.0.1:18083/mcp"
        val fallbackUrl = "https://my-pc.tailnet.ts.net/mcp"

        val startMs = System.currentTimeMillis()
        val result = roamer.executeWithHappyEyeballs(
            primaryUrl = primaryUrl,
            fallbackUrls = listOf(fallbackUrl),
        ) { url ->
            if (url == primaryUrl) {
                throw ConnectException("Connection refused")
            }
            "tailscale-fast-ok"
        }
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals(fallbackUrl, result.endpointUrl)
        assertEquals("tailscale-fast-ok", result.value)
        assertTrue(result.usedFallback)
        assertTrue("Immediate LAN refusal must fail over immediately without waiting 800 ms (took ${elapsedMs}ms)", elapsedMs < 500L)

        // Verify atomic loser discard when two paths succeed concurrently (headStart = 0)
        val discarded = CopyOnWriteArrayList<String>()
        val raceRoamer = McpEndpointRoamer(lanHeadStartMs = 0L)
        val winner = raceRoamer.executeWithHappyEyeballs(
            primaryUrl = primaryUrl,
            fallbackUrls = listOf(fallbackUrl),
            onDiscardLoser = { v -> discarded += v },
        ) { url ->
            if (url == primaryUrl) {
                delay(15L)
                "primary-res"
            } else {
                delay(15L)
                "fallback-res"
            }
        }
        assertTrue(winner.value == "primary-res" || winner.value == "fallback-res")
        assertTrue("At most one loser discarded", discarded.size <= 1)
    }

    @Test
    fun sys1_streamableHttpClientRoamsOnInitializeAndPreSendCallToolButNeverBlindReplaysTimeout() = runBlocking {
        val tsToolCalls = AtomicInteger(0)
        val lanToolCalls = AtomicInteger(0)

        // Tailscale stand-in server (loopback) responds cleanly to initialize, tools/list, tools/call
        LoopbackHttpServer.simple { req ->
            val rpc = runCatching { JSONObject(req.body) }.getOrNull() ?: JSONObject()
            val method = rpc.optString("method")
            val id = rpc.opt("id")
            when (method) {
                "server/discover" -> Resp(404, """{"error":"not_supported"}""")
                "initialize" -> Resp(200, initOkJson(id, "tailscale-pc"), headers = mapOf("Mcp-Session-Id" to "sid-ts-1"))
                "notifications/initialized" -> Resp(202, "")
                "tools/list" -> Resp(
                    200,
                    JSONObject()
                        .put("jsonrpc", "2.0")
                        .put("id", id)
                        .put(
                            "result",
                            JSONObject().put(
                                "tools",
                                JSONArray().put(JSONObject().put("name", "screen_info").put("description", "Read screen")),
                            ),
                        )
                        .toString(),
                )
                "tools/call" -> {
                    tsToolCalls.incrementAndGet()
                    Resp(
                        200,
                        JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", id)
                            .put(
                                "result",
                                JSONObject()
                                    .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "ts-ok")))
                                    .put("isError", false),
                            )
                            .toString(),
                    )
                }
                else -> Resp(404, """{"error":"unknown"}""")
            }
        }.use { tsServer ->
            val deadLanUrl = allocateClosedLoopbackUrl()
            val tsUrl = "${tsServer.baseUrl}/mcp"
            val promotedUrls = CopyOnWriteArrayList<String>()

            val roamer = McpEndpointRoamer(
                routeConfigProvider = { url ->
                    if (url == deadLanUrl) {
                        McpEndpointRouteConfig(
                            serverId = "pc",
                            primaryEndpointUrl = deadLanUrl,
                            fallbackEndpointUrls = listOf(tsUrl),
                        )
                    } else {
                        null
                    }
                },
                lanHeadStartMs = 800L,
                onRoutePromoted = { _, winner, _, _, _ -> promotedUrls += winner },
            )

            val clientHttp = okhttp3.OkHttpClient.Builder()
                .connectTimeout(20L, TimeUnit.SECONDS)
                .readTimeout(25L, TimeUnit.SECONDS)
                .writeTimeout(15L, TimeUnit.SECONDS)
                .callTimeout(30L, TimeUnit.SECONDS)
                .build()
            val warmHttp = okhttp3.OkHttpClient.Builder()
                .connectTimeout(20L, TimeUnit.SECONDS)
                .readTimeout(25L, TimeUnit.SECONDS)
                .writeTimeout(15L, TimeUnit.SECONDS)
                .callTimeout(30L, TimeUnit.SECONDS)
                .build()
            val shortTimeoutHttp = okhttp3.OkHttpClient.Builder()
                .connectTimeout(20L, TimeUnit.SECONDS)
                .readTimeout(25L, TimeUnit.SECONDS)
                .writeTimeout(15L, TimeUnit.SECONDS)
                .callTimeout(30L, TimeUnit.SECONDS)
                .build()
            try {
                val client = McpStreamableHttpClient(
                    httpClient = clientHttp,
                    discoverProbeTimeoutSec = 20L,
                    unaryCallTimeoutSec = 25L,
                    endpointRoamer = roamer,
                )
                val initRes = client.initialize(deadLanUrl)
                assertEquals("tailscale-pc", initRes.serverName)
                assertEquals(tsUrl, client.resolveActiveEndpointUrl(deadLanUrl))
                assertEquals("sid-ts-1", client.currentSessionId(deadLanUrl))
                assertTrue(promotedUrls.contains(tsUrl))

                val tools = client.listTools(deadLanUrl)
                assertEquals(1, tools.size)
                assertEquals("screen_info", tools[0].name)

                val callRes = client.callTool(deadLanUrl, "screen_info")
                assertEquals("ts-ok", callRes.combinedText)
                assertEquals("tools/call must execute exactly once on elected Tailscale endpoint", 1, tsToolCalls.get())

                // Verify pre-send ConnectException failover on callTool when a warm LAN server disappears!
                val ephemeralLan = LoopbackHttpServer.simple { req ->
                    val rpc = runCatching { JSONObject(req.body) }.getOrNull() ?: JSONObject()
                    when (rpc.optString("method")) {
                        "server/discover" -> Resp(404, """{"error":"no"}""")
                        "initialize" -> Resp(200, initOkJson(rpc.opt("id"), "warm-lan"), headers = mapOf("Mcp-Session-Id" to "sid-lan-1"))
                        "notifications/initialized" -> Resp(202, "")
                        else -> Resp(404, "")
                    }
                }
                val warmLanUrl = "${ephemeralLan.baseUrl}/mcp"
                val warmRoamer = McpEndpointRoamer(
                    routeConfigProvider = { url ->
                        if (url == warmLanUrl) {
                            McpEndpointRouteConfig(
                                serverId = "warm_pc",
                                primaryEndpointUrl = warmLanUrl,
                                fallbackEndpointUrls = listOf(tsUrl),
                            )
                        } else {
                            null
                        }
                    },
                    lanHeadStartMs = 4_000L,
                )
                val warmClient = McpStreamableHttpClient(
                    httpClient = warmHttp,
                    discoverProbeTimeoutSec = 20L,
                    unaryCallTimeoutSec = 25L,
                    endpointRoamer = warmRoamer,
                )
                try {
                    warmClient.initialize(warmLanUrl)
                    assertEquals(warmLanUrl, warmClient.resolveActiveEndpointUrl(warmLanUrl))
                } finally {
                    // Simulate leaving Wi-Fi: LAN socket shuts down cleanly BEFORE tools/call is sent
                    ephemeralLan.close()
                }
                warmHttp.connectionPool.evictAll()
                val roamedCallRes = warmClient.callTool(warmLanUrl, "screen_info")
                assertEquals("ts-ok", roamedCallRes.combinedText)
                assertEquals(tsUrl, warmClient.resolveActiveEndpointUrl(warmLanUrl))
                assertEquals("Pre-send ConnectException failover must execute tools/call once on Tailscale", 2, tsToolCalls.get())

                // Now test NO blind replay of mutating tools/call after a mid-request read timeout
                LoopbackHttpServer { req, out ->
                    val rpc = runCatching { JSONObject(req.body) }.getOrNull() ?: JSONObject()
                    val method = rpc.optString("method")
                    val id = rpc.opt("id")
                    when (method) {
                        "server/discover" -> LoopbackHttpServer.writeHttpResponse(out, Resp(404, """{"error":"no"}"""))
                        "initialize" -> LoopbackHttpServer.writeHttpResponse(out, Resp(200, initOkJson(id, "slow-lan")))
                        "notifications/initialized" -> LoopbackHttpServer.writeHttpResponse(out, Resp(202, ""))
                        "tools/call" -> {
                            lanToolCalls.incrementAndGet()
                            // Server received request and stalls longer than toolCallTimeoutSec (2s)
                            runCatching { Thread.sleep(6_000L) }
                        }
                        else -> LoopbackHttpServer.writeHttpResponse(out, Resp(404, ""))
                    }
                }.use { slowLanServer ->
                    val slowLanUrl = "${slowLanServer.baseUrl}/mcp"
                    val timeoutRoamer = McpEndpointRoamer(
                        routeConfigProvider = { url ->
                            if (url == slowLanUrl) {
                                McpEndpointRouteConfig(
                                    serverId = "slow_pc",
                                    primaryEndpointUrl = slowLanUrl,
                                    fallbackEndpointUrls = listOf(tsUrl),
                                )
                            } else {
                                null
                            }
                        },
                        lanHeadStartMs = 4_000L,
                    )
                    val shortTimeoutClient = McpStreamableHttpClient(
                        httpClient = shortTimeoutHttp,
                        discoverProbeTimeoutSec = 20L,
                        unaryCallTimeoutSec = 25L,
                        toolCallTimeoutSec = 2L,
                        endpointRoamer = timeoutRoamer,
                    )
                    shortTimeoutClient.initialize(slowLanUrl)
                    assertEquals(slowLanUrl, shortTimeoutClient.resolveActiveEndpointUrl(slowLanUrl))
                    val tsCallsBefore = tsToolCalls.get()
                    try {
                        shortTimeoutClient.callTool(slowLanUrl, "shell_exec")
                        fail("Expected SocketTimeoutException / InterruptedIOException on stalled tools/call")
                    } catch (_: IOException) {
                        // Expected
                    }
                    assertEquals(1, lanToolCalls.get())
                    assertEquals(
                        "Mutating tools/call MUST NOT blindly replay onto Tailscale after a mid-request timeout!",
                        tsCallsBefore,
                        tsToolCalls.get(),
                    )
                }
            } finally {
                for (hc in listOf(clientHttp, warmHttp, shortTimeoutHttp)) {
                    runCatching { hc.connectionPool.evictAll() }
                    runCatching { hc.dispatcher.executorService.shutdown() }
                }
            }
        }
    }

    @Test
    fun sys1_staleDhcpMdnsReResolutionWorksAndBlocksRogueFingerprintHijack() = runBlocking {
        val primaryLanHost = "10.20.30.42"
        val rogueLanHost = "10.20.30.66"
        val newDhcpHost = "10.20.30.99"
        val primaryLanUrl = "https://$primaryLanHost:8765/mcp"
        val rogueLanUrl = "https://$rogueLanHost:8765/mcp"
        val newDhcpLanUrl = "https://$newDhcpHost:8765/mcp"
        val trustedPin = "a".repeat(64)
        val roguePin = "b".repeat(64)

        val pinStore = McpTofuTlsPinStore(InMemoryMcpSecretStorage())
        assertTrue(pinStore.prePinFromPairing(primaryLanUrl, trustedPin))

        // 1. Rogue mDNS advertisement with mismatched fingerprint MUST be rejected!
        val rogueRoamer = McpEndpointRoamer(
            mdnsReResolver = McpMdnsServiceReResolver { _, _ ->
                DiscoveredMcpLanService(
                    serviceName = "harmony-pc",
                    host = rogueLanHost,
                    port = 8765,
                    handle = "@pc",
                    displayName = "Rogue PC",
                    useHttps = true,
                    endpointUrl = rogueLanUrl,
                    tlsFingerprintSha256 = roguePin,
                )
            },
            tofuPinStore = pinStore,
        )
        val contactedUrls = CopyOnWriteArrayList<String>()
        try {
            rogueRoamer.executeWithHappyEyeballs(
                primaryUrl = primaryLanUrl,
                fallbackUrls = emptyList(),
                discoveredServiceName = "harmony-pc",
            ) { url ->
                contactedUrls += url
                throw ConnectException("Old LAN IP unreachable")
            }
            fail("Expected ConnectException when rogue mDNS candidate is rejected")
        } catch (_: ConnectException) {
            // Expected
        }
        assertEquals(
            "Rogue mDNS candidate with mismatched TLS fingerprint must NEVER be dialed",
            listOf(primaryLanUrl),
            contactedUrls,
        )
        assertNull(pinStore.getPinnedSha256(rogueLanUrl))

        // 2. Legitimate mDNS re-resolve with matching cert fingerprint succeeds & carries over trusted pin
        val promotedRef = AtomicReference<String?>(null)
        val legitRoamer = McpEndpointRoamer(
            mdnsReResolver = McpMdnsServiceReResolver { name, _ ->
                if (name == "harmony-pc") {
                    DiscoveredMcpLanService(
                        serviceName = "harmony-pc",
                        host = newDhcpHost,
                        port = 8765,
                        handle = "@pc",
                        displayName = "My PC",
                        useHttps = true,
                        endpointUrl = newDhcpLanUrl,
                        tlsFingerprintSha256 = trustedPin,
                    )
                } else {
                    null
                }
            },
            tofuPinStore = pinStore,
            onRoutePromoted = { _, winner, _, refreshedViaMdns, _ ->
                if (refreshedViaMdns) promotedRef.set(winner)
            },
        )
        val outcome = legitRoamer.executeWithHappyEyeballs(
            primaryUrl = primaryLanUrl,
            fallbackUrls = emptyList(),
            discoveredServiceName = "harmony-pc",
            serverId = "pc",
        ) { url ->
            if (url == primaryLanUrl) throw ConnectException("Stale DHCP IP")
            "dhcp-recovered-ok"
        }
        assertEquals(newDhcpLanUrl, outcome.endpointUrl)
        assertTrue(outcome.refreshedViaMdns)
        assertFalse(outcome.usedFallback)
        assertEquals("dhcp-recovered-ok", outcome.value)
        assertEquals(newDhcpLanUrl, promotedRef.get())
        assertEquals(
            "Trusted primary TLS pin must carry over to the mDNS-refreshed IP",
            trustedPin,
            pinStore.getPinnedSha256(newDhcpLanUrl),
        )
    }

    // =========================================================================
    // Sys #1: Strictly Sequential Single-Use 6-Digit PIN Pairing (Zero Double-Submit!)
    // =========================================================================

    @Test
    fun sys1_singleUsePinPairingIsStrictlySequentialNeverParallelAndAbortsOnDefinitive401() = runBlocking {
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val callOrder = CopyOnWriteArrayList<String>()
        val roamer = McpEndpointRoamer(lanHeadStartMs = 0L) // even with 0ms headStart, pairing MUST stay sequential!

        val primaryUrl = "http://127.0.0.1:18091/mcp"
        val fallbackUrl = "https://my-pc.tailnet.ts.net/mcp"

        // 1. Primary LAN takes 120 ms then fails unreachable -> fallback runs strictly AFTER primary finishes
        val result = roamer.executePairingSequentially(
            primaryUrl = primaryUrl,
            fallbackUrls = listOf(fallbackUrl),
        ) { url ->
            val cur = inFlight.incrementAndGet()
            maxConcurrent.accumulateAndGet(cur, Math::max)
            callOrder += "start:$url"
            try {
                if (url == primaryUrl) {
                    delay(120L)
                    throw ConnectException("LAN unreachable")
                }
                "token-from-tailscale"
            } finally {
                callOrder += "end:$url"
                inFlight.decrementAndGet()
            }
        }

        assertEquals(fallbackUrl, result.endpointUrl)
        assertTrue(result.usedFallback)
        assertEquals("token-from-tailscale", result.value)
        assertEquals("Single-use PIN pairing must NEVER have >1 concurrent attempt", 1, maxConcurrent.get())
        assertEquals(
            listOf("start:$primaryUrl", "end:$primaryUrl", "start:$fallbackUrl", "end:$fallbackUrl"),
            callOrder,
        )

        // 2. Definitive HTTP 401/403/429 PIN rejection from primary MUST abort immediately (0 fallback calls!)
        val fallbackCallsOn401 = AtomicInteger(0)
        try {
            roamer.executePairingSequentially(
                primaryUrl = primaryUrl,
                fallbackUrls = listOf(fallbackUrl),
            ) { url ->
                if (url == primaryUrl) {
                    throw IOException("Pairing PIN rejected (HTTP 401): invalid or expired PIN")
                }
                fallbackCallsOn401.incrementAndGet()
                "must-not-run"
            }
            fail("Expected IOException on definitive HTTP 401 PIN rejection")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("HTTP 401"))
        }
        assertEquals("Definitive 401 PIN rejection must NOT retry fallback URLs", 0, fallbackCallsOn401.get())

        // 3. TOFU TLS mismatch on primary MUST abort immediately (0 fallback calls!)
        val fallbackCallsOnTofu = AtomicInteger(0)
        val mismatch = McpTofuVerificationResult(
            status = McpTofuPinStatus.MISMATCH_BLOCKED,
            hostPort = "10.20.30.42:8765",
            expectedSha256 = "a".repeat(64),
            observedSha256 = "b".repeat(64),
            messageEn = "TLS fingerprint mismatch",
            messageAr = "عدم تطابق بصمة TLS",
        )
        try {
            roamer.executePairingSequentially(
                primaryUrl = primaryUrl,
                fallbackUrls = listOf(fallbackUrl),
            ) { url ->
                if (url == primaryUrl) throw McpTofuTlsMismatchException(mismatch)
                fallbackCallsOnTofu.incrementAndGet()
                "must-not-run"
            }
            fail("Expected McpTofuTlsMismatchException")
        } catch (_: McpTofuTlsMismatchException) {
            // Expected
        }
        assertEquals(0, fallbackCallsOnTofu.get())

        // 4. End-to-end real HTTP PIN exchange via McpOAuthPkceClient sequential fallback
        val pairPostHits = AtomicInteger(0)
        LoopbackHttpServer.simple { req ->
            when {
                req.path.contains("/.well-known/oauth-protected-resource") -> Resp(
                    200,
                    JSONObject()
                        .put("resource", "http://127.0.0.1/mcp")
                        .put("authorization_servers", JSONArray().put("http://127.0.0.1:${req.header("host").substringAfter(':')}"))
                        .toString(),
                )
                req.path.contains("/.well-known/oauth-authorization-server") -> {
                    val hostHdr = req.header("host")
                    Resp(
                        200,
                        JSONObject()
                            .put("issuer", "http://$hostHdr")
                            .put("authorization_endpoint", "http://$hostHdr/oauth/authorize")
                            .put("token_endpoint", "http://$hostHdr/oauth/token")
                            .put("pairing_endpoint", "http://$hostHdr/oauth/pair")
                            .toString(),
                    )
                }
                req.path == "/oauth/pair" -> {
                    pairPostHits.incrementAndGet()
                    val body = JSONObject(req.body)
                    if (body.optString("pin") == "123456") {
                        Resp(
                            200,
                            JSONObject()
                                .put("access_token", "tok_roam_pin_ok")
                                .put("refresh_token", "ref_roam_1")
                                .put("token_type", "Bearer")
                                .put("expires_in", 3600)
                                .toString(),
                        )
                    } else {
                        Resp(401, """{"error":"invalid_pin"}""")
                    }
                }
                else -> Resp(404, """{"error":"not_found"}""")
            }
        }.use { tsPairSrv ->
            val deadLan = allocateClosedLoopbackUrl()
            val tsEndpoint = "${tsPairSrv.baseUrl}/mcp"
            val oauthClient = McpOAuthPkceClient()
            val paired = roamer.executePairingSequentially(
                primaryUrl = deadLan,
                fallbackUrls = listOf(tsEndpoint),
            ) { ep ->
                oauthClient.pairWithPinAndExchangeToken(mcpEndpointUrl = ep, pairingPin = "123-456")
            }
            assertEquals(tsEndpoint, paired.endpointUrl)
            assertTrue(paired.usedFallback)
            assertEquals("tok_roam_pin_ok", paired.value.accessToken)
            assertEquals("Single-use PIN must be submitted exactly once to /oauth/pair", 1, pairPostHits.get())
        }
    }

    // =========================================================================
    // Sys #2: PcControlEventSupervisor — Backoff, 45s Watchdog, Failover,
    //         Monotonic Generations, Network Wakeup, & Zero-Idle Background Pause
    // =========================================================================

    @Test
    fun sys2_backoffPolicyMathAndDefaultWatchdogAndLanHostClassification() {
        assertEquals(45_000L, McpPcControlClient.DEFAULT_SSE_KEEPALIVE_WATCHDOG_MS)
        assertEquals(500L, PcControlBackoffPolicy.BASE_DELAY_MS)
        assertEquals(10_000L, PcControlBackoffPolicy.MAX_DELAY_MS)

        val expectedCaps = listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 10_000L, 10_000L, 10_000L)
        for (attempt in expectedCaps.indices) {
            val cap = expectedCaps[attempt]
            val minJitter = PcControlBackoffPolicy.computeDelayMs(attempt, jitterFraction = 0.0)
            val maxJitter = PcControlBackoffPolicy.computeDelayMs(attempt, jitterFraction = 1.0)
            val midJitter = PcControlBackoffPolicy.computeDelayMs(attempt, jitterFraction = 0.5)
            assertEquals("attempt=$attempt min jitter (50%)", cap / 2L, minJitter)
            assertEquals("attempt=$attempt max jitter (100%)", cap, maxJitter)
            assertTrue("attempt=$attempt mid in [min,max]", midJitter in minJitter..maxJitter)
        }

        // Verify RFC1918/.local vs Tailscale/loopback classification for WIFI->CELLULAR socket recycling
        assertTrue(McpEndpointRoamer.isPrivateLanOnlyHost("https://${lanIp(192, 168, 1, 42)}:8765/mcp"))
        assertTrue(McpEndpointRoamer.isPrivateLanOnlyHost("https://${lanIp(10, 0, 0, 15)}:8765/mcp"))
        assertTrue(McpEndpointRoamer.isPrivateLanOnlyHost("https://${lanIp(172, 16, 4, 9)}:8765/mcp"))
        assertTrue(McpEndpointRoamer.isPrivateLanOnlyHost("https://workstation.local:8765/mcp"))
        assertFalse(McpEndpointRoamer.isPrivateLanOnlyHost("https://my-pc.tailnet123.ts.net/mcp"))
        assertFalse(McpEndpointRoamer.isPrivateLanOnlyHost("https://100.100.12.34:8765/mcp"))
        assertFalse(McpEndpointRoamer.isPrivateLanOnlyHost("https://[fd7a:115c:a1e0::1]:8765/mcp"))
        assertFalse(McpEndpointRoamer.isPrivateLanOnlyHost("http://127.0.0.1:8765/mcp"))
        assertFalse(McpEndpointRoamer.isPrivateLanOnlyHost("http://[::1]:8765/mcp"))
    }

    @Test
    fun sys2_sseSupervisorWatchdogTimeoutKeepaliveHeartbeatAndAutoReconnect() = runBlocking {
        // 1. Healthy `: keepalive` heartbeats keep stream alive past multiple watchdog intervals
        val healthyConnects = AtomicInteger(0)
        val healthyDisconnects = AtomicInteger(0)
        val gotSnapshot = CountDownLatch(1)
        val keepRunningHealthy = AtomicBoolean(true)

        LoopbackHttpServer { req, out ->
            if (req.path == "/api/v1/events") {
                healthyConnects.incrementAndGet()
                LoopbackHttpServer.writeSseHeaders(out)
                out.write("event: connected\ndata: {\"type\":\"connected\",\"active_jobs\":0,\"version\":\"4.1.0\"}\n\n".toByteArray())
                out.flush()
                while (keepRunningHealthy.get()) {
                    try {
                        Thread.sleep(100L)
                        out.write(": keepalive\n\n".toByteArray())
                        out.flush()
                    } catch (_: Throwable) {
                        break
                    }
                }
            }
        }.use { srv ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val supervisor = PcControlEventSupervisor(
                    client = McpPcControlClient(),
                    scope = scope,
                    keepaliveWatchdogMs = 500L,
                    backoffBaseDelayMs = 40L,
                    backoffMaxDelayMs = 160L,
                    jitterProvider = { 1.0 },
                )
                supervisor.start(
                    serverId = "pc",
                    routeProvider = { McpEndpointRouteConfig(serverId = "pc", primaryEndpointUrl = "${srv.baseUrl}/mcp") },
                    authProvider = { "Bearer tok" },
                    callbacks = PcControlSupervisorCallbacks(
                        onEvent = { ev, _ -> if (ev.type == "connected") gotSnapshot.countDown() },
                        onDisconnected = { _, _, _ -> healthyDisconnects.incrementAndGet() },
                    ),
                )
                assertTrue("Expected initial connected snapshot", gotSnapshot.await(3, TimeUnit.SECONDS))
                delay(1150L) // > 2.3x watchdog (500ms); `: keepalive` every 100ms (5x margin) must prevent any timeout!
                assertEquals("Keepalive heartbeats must keep SSE alive with 0 reconnects", 1, healthyConnects.get())
                assertEquals(0, healthyDisconnects.get())
                keepRunningHealthy.set(false)
                supervisor.stop("pc")
            } finally {
                keepRunningHealthy.set(false)
                scope.cancel()
            }
        }

        // 2. Silent half-open server triggers watchdog timeout & automatically reconnects with jittered backoff
        val silentConnects = AtomicInteger(0)
        val watchdogDisconnectErrors = CopyOnWriteArrayList<String>()
        val reconnectedLatch = CountDownLatch(2)
        val silentHold = AtomicBoolean(true)

        LoopbackHttpServer { req, out ->
            if (req.path == "/api/v1/events") {
                val n = silentConnects.incrementAndGet()
                LoopbackHttpServer.writeSseHeaders(out)
                out.write("event: connected\ndata: {\"type\":\"connected\",\"active_jobs\":$n}\n\n".toByteArray())
                out.flush()
                // Go completely silent (no `: keepalive`!) so watchdog must trip and force reconnect
                val deadline = System.currentTimeMillis() + 3_000L
                while (silentHold.get() && System.currentTimeMillis() < deadline) {
                    runCatching { Thread.sleep(40L) }
                }
            }
        }.use { silentSrv ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val supervisor = PcControlEventSupervisor(
                    client = McpPcControlClient(),
                    scope = scope,
                    keepaliveWatchdogMs = 260L,
                    backoffBaseDelayMs = 40L,
                    backoffMaxDelayMs = 160L,
                    jitterProvider = { 0.5 },
                )
                supervisor.start(
                    serverId = "pc_silent",
                    routeProvider = { McpEndpointRouteConfig(serverId = "pc_silent", primaryEndpointUrl = "${silentSrv.baseUrl}/mcp") },
                    authProvider = { "Bearer tok" },
                    callbacks = PcControlSupervisorCallbacks(
                        onConnected = { reconnectedLatch.countDown() },
                        onDisconnected = { err, willReconnect, pausedForBg ->
                            if (!err.isNullOrBlank() && willReconnect && !pausedForBg) {
                                watchdogDisconnectErrors += err
                            }
                        },
                    ),
                )
                assertTrue(
                    "Watchdog timeout must tear down silent stream and auto-reconnect",
                    reconnectedLatch.await(4, TimeUnit.SECONDS),
                )
                assertTrue("Expected >= 2 connections after watchdog reconnect", silentConnects.get() >= 2)
                assertTrue(
                    "Expected watchdog timeout disconnect reason, got: $watchdogDisconnectErrors",
                    watchdogDisconnectErrors.any { it.contains("watchdog", ignoreCase = true) || it.contains("timed out", ignoreCase = true) },
                )
                silentHold.set(false)
                supervisor.stop("pc_silent")
            } finally {
                silentHold.set(false)
                scope.cancel()
            }
        }
    }

    @Test
    fun sys2_sseSupervisorFailoverMonotonicGenerationAuthStopAndNetworkWakeup() = runBlocking {
        // 1. Automatic LAN -> Tailscale SSE failover + sendControlAction failover
        val tsEventLatch = CountDownLatch(1)
        val connectedEndpoint = AtomicReference("")
        val keepTsOpen = AtomicBoolean(true)

        LoopbackHttpServer { req, out ->
            when (req.path) {
                "/api/v1/events" -> {
                    LoopbackHttpServer.writeSseHeaders(out)
                    out.write("event: connected\ndata: {\"type\":\"connected\",\"active_jobs\":1,\"version\":\"4.1-ts\"}\n\n".toByteArray())
                    out.flush()
                    val deadline = System.currentTimeMillis() + 3_000L
                    while (keepTsOpen.get() && System.currentTimeMillis() < deadline) {
                        runCatching { Thread.sleep(50L) }
                    }
                }
                "/api/v1/control" -> {
                    LoopbackHttpServer.writeHttpResponse(
                        out,
                        Resp(200, """{"status":"ok","action":"cancel_all","cancelled_jobs":1}"""),
                    )
                }
                else -> LoopbackHttpServer.writeHttpResponse(out, Resp(404, ""))
            }
        }.use { tsSrv ->
            val deadLanUrl = allocateClosedLoopbackUrl()
            val tsUrl = "${tsSrv.baseUrl}/mcp"
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val client = McpPcControlClient()
            try {
                val roamer = McpEndpointRoamer(lanHeadStartMs = 800L)
                val supervisor = PcControlEventSupervisor(
                    client = client,
                    scope = scope,
                    endpointRoamer = roamer,
                    keepaliveWatchdogMs = 2_000L,
                    backoffBaseDelayMs = 50L,
                    backoffMaxDelayMs = 200L,
                )
                val gen1 = supervisor.start(
                    serverId = "pc_roam",
                    routeProvider = {
                        McpEndpointRouteConfig(
                            serverId = "pc_roam",
                            primaryEndpointUrl = deadLanUrl,
                            fallbackEndpointUrls = listOf(tsUrl),
                        )
                    },
                    authProvider = { "Bearer tok" },
                    callbacks = PcControlSupervisorCallbacks(
                        onConnected = { url -> connectedEndpoint.set(url) },
                        onEvent = { ev, _ -> if (ev.type == "connected") tsEventLatch.countDown() },
                    ),
                )
                assertTrue("Expected SSE failover to Tailscale", tsEventLatch.await(3, TimeUnit.SECONDS))
                assertEquals(tsUrl, connectedEndpoint.get())

                // Verify sendControlAction also fails over cleanly to Tailscale when LAN is dead
                val promotedCtrl = AtomicReference("")
                val ctrlRes = client.sendControlAction(
                    mcpEndpointUrl = deadLanUrl,
                    action = McpPcControlClient.ACTION_CANCEL_ALL,
                    auth = StaticBearerMcpProvider { "tok" },
                    fallbackEndpointUrls = listOf(tsUrl),
                    onEndpointPromoted = { promotedCtrl.set(it) },
                )
                assertTrue(ctrlRes.ok)
                assertEquals(1, ctrlRes.cancelledJobs)
                assertEquals(tsUrl, promotedCtrl.get())

                // 2. Monotonic generation ID: restarting invalidates gen1 so gen1 can NEVER deliver callbacks!
                val gen1CallbacksAfterRestart = AtomicInteger(0)
                val gen2Connected = CountDownLatch(1)
                val gen2 = supervisor.start(
                    serverId = "pc_roam",
                    routeProvider = {
                        McpEndpointRouteConfig(
                            serverId = "pc_roam",
                            primaryEndpointUrl = tsUrl,
                        )
                    },
                    authProvider = { "Bearer tok2" },
                    callbacks = PcControlSupervisorCallbacks(
                        onConnected = { gen2Connected.countDown() },
                        onEvent = { _, _ ->
                            if (supervisor.currentGeneration("pc_roam") == gen1) {
                                gen1CallbacksAfterRestart.incrementAndGet()
                            }
                        },
                    ),
                )
                assertTrue("Monotonic generation ID must strictly increase ($gen1 -> $gen2)", gen2 > gen1)
                assertTrue(gen2Connected.await(3, TimeUnit.SECONDS))
                assertEquals(0, gen1CallbacksAfterRestart.get())

                supervisor.stop("pc_roam")
                assertEquals(0L, supervisor.currentGeneration("pc_roam"))
                assertFalse(supervisor.isSupervising("pc_roam"))
            } finally {
                keepTsOpen.set(false)
                scope.cancel()
            }
        }

        // 3. HTTP 401/403 stops reconnecting immediately (after 1 refresh attempt on 401)
        val auth401Hits = AtomicInteger(0)
        val refreshAttempts = AtomicInteger(0)
        val terminalStopLatch = CountDownLatch(1)
        val willReconnectRef = AtomicReference<Boolean?>(null)

        LoopbackHttpServer.simple { Resp(401, """{"error":"revoked"}""") }.use { authSrv ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val supervisor = PcControlEventSupervisor(
                    client = McpPcControlClient(),
                    scope = scope,
                    backoffBaseDelayMs = 30L,
                    backoffMaxDelayMs = 60L,
                )
                supervisor.start(
                    serverId = "pc_auth",
                    routeProvider = { McpEndpointRouteConfig(serverId = "pc_auth", primaryEndpointUrl = "${authSrv.baseUrl}/mcp") },
                    authProvider = { forceRefresh ->
                        if (forceRefresh) {
                            refreshAttempts.incrementAndGet()
                            "Bearer refreshed_still_revoked"
                        } else {
                            auth401Hits.incrementAndGet()
                            "Bearer old_revoked"
                        }
                    },
                    callbacks = PcControlSupervisorCallbacks(
                        onDisconnected = { _, willReconnect, _ ->
                            willReconnectRef.set(willReconnect)
                            if (!willReconnect) terminalStopLatch.countDown()
                        },
                    ),
                )
                assertTrue("Expected immediate terminal stop on persistent 401", terminalStopLatch.await(3, TimeUnit.SECONDS))
                assertEquals(false, willReconnectRef.get())
                assertEquals("Should try exactly 1 reactive token refresh on 401", 1, refreshAttempts.get())
                delay(180L) // ensure ZERO reconnect loop after terminal stop
                assertEquals(1, auth401Hits.get())
                assertFalse(supervisor.isSupervising("pc_auth"))
            } finally {
                scope.cancel()
            }
        }

        // 4. Network-change wakeup cancels long backoff sleep immediately!
        val netAttempts = AtomicInteger(0)
        val secondAttemptLatch = CountDownLatch(2)
        val netFlow = MutableSharedFlow<NetworkStatus>(replay = 1)
        netFlow.emit(NetworkStatus.WIFI_UNMETERED)

        LoopbackHttpServer.simple {
            netAttempts.incrementAndGet()
            secondAttemptLatch.countDown()
            Resp(503, """{"error":"temporary"}""")
        }.use { flakySrv ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val supervisor = PcControlEventSupervisor(
                    client = McpPcControlClient(),
                    scope = scope,
                    networkStatusFlow = netFlow,
                    backoffBaseDelayMs = 8_000L, // huge 8s backoff that MUST be cut short by network wakeup!
                    backoffMaxDelayMs = 10_000L,
                    jitterProvider = { 1.0 },
                )
                supervisor.start(
                    serverId = "pc_net",
                    routeProvider = { McpEndpointRouteConfig(serverId = "pc_net", primaryEndpointUrl = "${flakySrv.baseUrl}/mcp") },
                    authProvider = { "Bearer tok" },
                )
                // Wait for first failed attempt to enter 8s backoff sleep
                val waitFirst = System.currentTimeMillis() + 2_000L
                while (netAttempts.get() < 1 && System.currentTimeMillis() < waitFirst) delay(20L)
                assertEquals(1, netAttempts.get())

                val wakeupStart = System.currentTimeMillis()
                netFlow.emit(NetworkStatus.CELLULAR_OR_METERED)
                assertTrue(
                    "Network transition must interrupt 8s backoff sleep immediately",
                    secondAttemptLatch.await(1500, TimeUnit.MILLISECONDS),
                )
                val wakeupElapsed = System.currentTimeMillis() - wakeupStart
                assertTrue("Expected wakeup well under 8000 ms (took ${wakeupElapsed}ms)", wakeupElapsed < 1500L)
                supervisor.stop("pc_net")
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun sys2_sseSupervisorPausesCleanlyInBackgroundWhenActiveJobsZeroAndResumesOnForeground() = runBlocking {
        val fgFlow = MutableStateFlow(true)
        val connectCount = AtomicInteger(0)
        val firstConnected = CountDownLatch(1)
        val bgPausedLatch = CountDownLatch(1)
        val resumedConnected = CountDownLatch(2)
        val serverOpen = AtomicBoolean(true)
        val jobFinishTrigger = CountDownLatch(1)

        LoopbackHttpServer { req, out ->
            if (req.path == "/api/v1/events") {
                val n = connectCount.incrementAndGet()
                LoopbackHttpServer.writeSseHeaders(out)
                if (n == 1) {
                    // First connection reports active_jobs = 2 -> must stay alive when backgrounded until active_jobs drops to 0!
                    out.write("event: connected\ndata: {\"type\":\"connected\",\"active_jobs\":2}\n\n".toByteArray())
                    out.flush()
                    jobFinishTrigger.await(3, TimeUnit.SECONDS)
                    out.write("event: activity\ndata: {\"type\":\"activity\",\"active_jobs\":0,\"tool\":\"shell_exec\"}\n\n".toByteArray())
                    out.flush()
                } else {
                    out.write("event: connected\ndata: {\"type\":\"connected\",\"active_jobs\":0}\n\n".toByteArray())
                    out.flush()
                }
                val deadline = System.currentTimeMillis() + 4_000L
                while (serverOpen.get() && System.currentTimeMillis() < deadline) {
                    runCatching { Thread.sleep(30L) }
                }
            }
        }.use { srv ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val supervisor = PcControlEventSupervisor(
                    client = McpPcControlClient(),
                    scope = scope,
                    isForegroundFlow = fgFlow,
                    keepaliveWatchdogMs = 3_000L,
                    backoffBaseDelayMs = 40L,
                    backoffMaxDelayMs = 160L,
                )
                supervisor.start(
                    serverId = "pc_bg",
                    routeProvider = { McpEndpointRouteConfig(serverId = "pc_bg", primaryEndpointUrl = "${srv.baseUrl}/mcp") },
                    authProvider = { "Bearer tok" },
                    callbacks = PcControlSupervisorCallbacks(
                        onConnected = {
                            firstConnected.countDown()
                            resumedConnected.countDown()
                        },
                        onDisconnected = { _, _, pausedForBg ->
                            if (pausedForBg) bgPausedLatch.countDown()
                        },
                    ),
                )

                assertTrue(firstConnected.await(3, TimeUnit.SECONDS))
                delay(80L) // allow initial active_jobs=2 event to be processed

                // Background app while activeJobs == 2 -> MUST stay connected (NOT paused yet!)
                fgFlow.value = false
                delay(150L)
                assertFalse(
                    "Supervisor must stay connected in background while activeJobs > 0",
                    supervisor.isPausedForBackground("pc_bg"),
                )

                // Now remote job finishes (active_jobs -> 0) while still backgrounded -> MUST pause cleanly!
                jobFinishTrigger.countDown()
                assertTrue(
                    "Supervisor must pause cleanly once activeJobs == 0 in background",
                    bgPausedLatch.await(3, TimeUnit.SECONDS),
                )
                assertTrue(supervisor.isPausedForBackground("pc_bg"))

                // Verify ZERO idle reconnects while parked in background!
                val countWhilePaused = connectCount.get()
                delay(350L)
                assertEquals("Zero idle reconnect attempts allowed while background-paused", countWhilePaused, connectCount.get())

                // Return to foreground -> MUST wake up and reconnect immediately!
                fgFlow.value = true
                assertTrue(
                    "Supervisor must reconnect immediately on foreground resume",
                    resumedConnected.await(3, TimeUnit.SECONDS),
                )
                assertFalse(supervisor.isPausedForBackground("pc_bg"))
                assertTrue(connectCount.get() >= 2)
                supervisor.stop("pc_bg")
            } finally {
                serverOpen.set(false)
                scope.cancel()
            }
        }
    }

    // =========================================================================
    // Source-level wiring & hygiene assertions (HarmonyViewModel + McpProtocol + McpPairingAndDiscovery)
    // =========================================================================

    @Test
    fun wiring_viewModelPersistsFallbacksDrivesSupervisorAndNoRawThreadOrSafeCallWarn() {
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val confirmSection = vmSrc.substringAfter("fun confirmMcpPairDeepLink(").substringBefore("fun dismissMcpPairDeepLink(")
        assertTrue("confirmMcpPairDeepLink must persist fallbackEndpointUrls", confirmSection.contains("fallbackEndpointUrls = fallbackUrls"))
        assertTrue("confirmMcpPairDeepLink must consume parsed.tailscaleUrl", confirmSection.contains("parsed.tailscaleUrl"))

        val mdnsAddSection = vmSrc.substringAfter("fun addDiscoveredLanMcpService(").substringBefore("fun startPcControlEvents(")
        assertTrue("addDiscoveredLanMcpService must persist fallbackEndpointUrls", mdnsAddSection.contains("fallbackEndpointUrls = fallbackUrls"))
        assertTrue("addDiscoveredLanMcpService must consume svc.tailscaleUrl", mdnsAddSection.contains("svc.tailscaleUrl"))
        assertTrue("addDiscoveredLanMcpService must persist discoveredServiceName", mdnsAddSection.contains("discoveredServiceName = svc.serviceName"))

        val startCtrlSection = vmSrc.substringAfter("fun startPcControlEvents(").substringBefore("fun stopPcControlEvents(")
        assertTrue("startPcControlEvents must drive pcControlSupervisor", startCtrlSection.contains("pcControlSupervisor.start("))

        val pairSection = vmSrc.substringAfter("fun pairMcpServerWithPin(").substringBefore("fun discoverMcpServerTools(")
        assertTrue("pairMcpServerWithPin must use executePairingSequentially", pairSection.contains("executePairingSequentially("))
        assertTrue(
            "[P2] pairMcpServerWithPin must reuse shared fastConnectOAuthClient",
            pairSection.contains("fastConnectOAuthClient.pairWithPinAndExchangeToken("),
        )

        val onClearedSection = vmSrc.substringAfter("override fun onCleared()").substringBefore("super.onCleared()")
        assertTrue(
            "[P1-1] HarmonyViewModel.onCleared() must stop initialized pcControlSupervisorLazy",
            onClearedSection.contains("pcControlSupervisorLazy.isInitialized()") &&
                onClearedSection.contains("pcControlSupervisorLazy.value.stopAll()"),
        )

        val pairingSrc = resolveAppFile("src/main/java/com/harmony/qwen4/mcp/McpPairingAndDiscovery.kt").readText()
        val pcClientSection = pairingSrc.substringAfter("class McpPcControlClient(")
        assertFalse("McpPcControlClient must NOT use raw Thread", pcClientSection.contains("val thread = Thread {"))
        assertFalse("McpPcControlClient must NOT use .readTimeout(0", pcClientSection.contains(".readTimeout(0"))

        val protocolSrc = resolveAppFile("src/main/java/com/harmony/qwen4/mcp/McpProtocol.kt").readText()
        assertFalse(
            "[P2] unnecessary safe-call activeState.legacySse?.isAlive must be removed",
            protocolSrc.contains("activeState.legacySse?.isAlive"),
        )
    }

    // =========================================================================
    // Round-2 Regression Tests ([P1-1] scope.cancel unblock, [P1-2] cancel-race
    // response/session cleanup, [P1-3] offline local Wi-Fi LAN/loopback survival)
    // =========================================================================

    @Test
    fun round2_p1_1_scopeCancelUnblocksActiveSseReadImmediatelyWithoutStop() = runBlocking {
        val connectedAndReading = CountDownLatch(1)
        val serverHoldOpen = AtomicBoolean(true)

        LoopbackHttpServer { req, out ->
            if (req.path == "/api/v1/events") {
                LoopbackHttpServer.writeSseHeaders(out)
                out.write("event: connected\ndata: {\"type\":\"connected\",\"active_jobs\":1}\n\n".toByteArray())
                out.flush()
                val deadline = System.currentTimeMillis() + 10_000L
                while (serverHoldOpen.get() && System.currentTimeMillis() < deadline) {
                    runCatching { Thread.sleep(30L) }
                }
            }
        }.use { srv ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val supervisor = PcControlEventSupervisor(
                    client = McpPcControlClient(),
                    scope = scope,
                    keepaliveWatchdogMs = 15_000L, // long 15 s watchdog — MUST NOT block scope.cancel()!
                    backoffBaseDelayMs = 50L,
                    backoffMaxDelayMs = 200L,
                )
                supervisor.start(
                    serverId = "pc_cancel_unblock",
                    routeProvider = {
                        McpEndpointRouteConfig(
                            serverId = "pc_cancel_unblock",
                            primaryEndpointUrl = "${srv.baseUrl}/mcp",
                        )
                    },
                    authProvider = { "Bearer tok" },
                    callbacks = PcControlSupervisorCallbacks(
                        onEvent = { _, _ -> connectedAndReading.countDown() },
                    ),
                )
                assertTrue(
                    "Supervisor must connect and enter blocking readUtf8Line()",
                    connectedAndReading.await(3, TimeUnit.SECONDS),
                )
                delay(80L) // ensure reader loop is blocked on source.readUtf8Line()

                val t0 = System.currentTimeMillis()
                // Deliberately cancel scope WITHOUT calling supervisor.stop() (simulating viewModelScope cancel)
                scope.cancel()
                scope.coroutineContext[Job]!!.join()
                val joinMs = System.currentTimeMillis() - t0
                assertTrue(
                    "[P1-1] scope.cancel() must unblock active SSE read immediately (took ${joinMs}ms vs 15000ms watchdog)",
                    joinMs < 1_500L,
                )
            } finally {
                serverHoldOpen.set(false)
                scope.cancel()
            }
        }
    }

    @Test
    fun round2_p1_2_openEventsStreamCancelRaceClosesResponseAndInitializeCleansLoser() = runBlocking {
        // Part A: Race cancellation against 200 OK headers in openEventsStreamWithAuthRetry
        val client = McpPcControlClient()
        val delaysMs = longArrayOf(0L, 0L, 1L, 2L, 5L, 10L, 15L, 25L)
        var cancelledIterationsObserved = 0

        for (cancelDelayMs in delaysMs) {
            val serverSocket = bindNonEphemeralLoopbackSocket(backlog = 16)
            val headersReceived = CountDownLatch(1)
            val sendHeadersGate = CountDownLatch(1)
            val clientClosedLatch = CountDownLatch(1)
            val serverThread = Thread {
                try {
                    serverSocket.accept().use { sock ->
                        sock.soTimeout = 3_000
                        val input = sock.getInputStream()
                        val buf = ByteArrayOutputStream()
                        val b = ByteArray(1024)
                        while (true) {
                            val n = input.read(b)
                            if (n <= 0) break
                            buf.write(b, 0, n)
                            if (buf.toString(Charsets.UTF_8.name()).contains("\r\n\r\n")) break
                        }
                        headersReceived.countDown()
                        sendHeadersGate.await(2, TimeUnit.SECONDS)
                        val out = sock.getOutputStream()
                        runCatching {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray())
                            out.flush()
                        }
                        // Wait for client FIN/RST proving response body + socket were closed cleanly.
                        // Explicitly do NOT count SocketTimeoutException as client socket closure!
                        var closedByClient = false
                        try {
                            while (input.read() != -1) { /* drain */ }
                            closedByClient = true
                        } catch (_: SocketTimeoutException) {
                            closedByClient = false
                        } catch (_: IOException) {
                            // Connection reset by client cancel also proves socket closure
                            closedByClient = true
                        }
                        if (closedByClient) {
                            clientClosedLatch.countDown()
                        }
                    }
                } catch (_: Throwable) {
                    // Leave clientClosedLatch uncounted on unexpected server errors
                }
            }.apply {
                isDaemon = true
                start()
            }

            try {
                val url = "http://127.0.0.1:${serverSocket.localPort}/mcp"
                val returnedStream = AtomicReference<McpPcControlClient.OpenedSseStream?>(null)
                val caughtCancel = AtomicBoolean(false)
                val job = launch(Dispatchers.Default) {
                    try {
                        val s = client.openEventsStreamWithAuthRetry(
                            mcpEndpointUrl = url,
                            authProvider = { "Bearer tok" },
                            readTimeoutMs = 4_000L,
                        )
                        returnedStream.set(s)
                    } catch (_: CancellationException) {
                        caughtCancel.set(true)
                    } catch (_: IOException) {
                        // Acceptable if call.cancel() raced before headers arrived
                        caughtCancel.set(true)
                    }
                }

                assertTrue("Server must receive GET /api/v1/events", headersReceived.await(3, TimeUnit.SECONDS))
                sendHeadersGate.countDown()
                if (cancelDelayMs > 0L) delay(cancelDelayMs)
                job.cancel()
                job.join()

                val got = returnedStream.getAndSet(null)
                if (got != null) {
                    got.closeQuietly()
                } else {
                    cancelledIterationsObserved++
                    assertTrue(
                        "[P1-2] Cancelled openEventsStreamWithAuthRetry must close ResponseBody/socket (cancelDelayMs=$cancelDelayMs)",
                        clientClosedLatch.await(2, TimeUnit.SECONDS),
                    )
                }
            } finally {
                runCatching { serverSocket.close() }
                runCatching { serverThread.join(1_000L) }
            }
        }
        assertTrue("Expected at least one cancelled openEventsStreamWithAuthRetry iteration", cancelledIterationsObserved >= 1)

        // Part B: Happy-Eyeballs initialize() cancels losing legacy /sse candidate and cleans up sessions + socket
        val slowSseConnected = CountDownLatch(1)
        val slowSseClosed = CountDownLatch(1)
        val slowServerOpen = AtomicBoolean(true)

        val slowSseSocket = bindNonEphemeralLoopbackSocket(backlog = 16)
        val slowAcceptThread = Thread {
            val pool = Executors.newCachedThreadPool()
            try {
                while (slowServerOpen.get()) {
                    val sock = try {
                        slowSseSocket.accept()
                    } catch (_: IOException) {
                        break
                    }
                    pool.execute {
                        try {
                            sock.use { s ->
                                val input = s.getInputStream()
                                val buf = ByteArrayOutputStream()
                                val b = ByteArray(1024)
                                while (true) {
                                    val n = input.read(b)
                                    if (n <= 0) break
                                    buf.write(b, 0, n)
                                    if (buf.toString(Charsets.UTF_8.name()).contains("\r\n\r\n")) break
                                }
                                val reqLine = buf.toString(Charsets.UTF_8.name()).lineSequence().firstOrNull().orEmpty()
                                val path = reqLine.split(" ").getOrElse(1) { "/" }
                                val out = s.getOutputStream()
                                if (path == "/sse") {
                                    LoopbackHttpServer.writeSseHeaders(out)
                                    out.write("event: endpoint\ndata: /messages\n\n".toByteArray())
                                    out.flush()
                                    slowSseConnected.countDown()
                                    try {
                                        while (slowServerOpen.get() && input.read() != -1) { /* wait for client close */ }
                                    } catch (_: IOException) {
                                        // client cancelled socket
                                    }
                                    slowSseClosed.countDown()
                                } else {
                                    // Stall POST /messages so fallback wins Happy-Eyeballs and cancels this candidate
                                    runCatching { Thread.sleep(2_500L) }
                                    LoopbackHttpServer.writeHttpResponse(out, Resp(202, ""))
                                }
                            }
                        } catch (_: Throwable) {
                            slowSseClosed.countDown()
                        }
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }.apply {
            isDaemon = true
            start()
        }

        try {
            LoopbackHttpServer { req, out ->
                if (req.path == "/mcp") {
                    val body = JSONObject(req.body)
                    when (body.optString("method")) {
                        "initialize" -> LoopbackHttpServer.writeHttpResponse(
                            out = out,
                            resp = Resp(
                                code = 200,
                                body = JSONObject()
                                    .put("jsonrpc", "2.0")
                                    .put("id", body.get("id"))
                                    .put(
                                        "result",
                                        JSONObject()
                                            .put("protocolVersion", McpProtocolConstants.PROTOCOL_VERSION_LATEST)
                                            .put("serverInfo", JSONObject().put("name", "FastFallback"))
                                            .put("capabilities", JSONObject()),
                                    )
                                    .toString(),
                                headers = mapOf("Mcp-Session-Id" to "sess-fast-winner"),
                            ),
                        )
                        "notifications/initialized" -> LoopbackHttpServer.writeHttpResponse(out, Resp(202, ""))
                        else -> LoopbackHttpServer.writeHttpResponse(out, Resp(404, """{"error":"unknown"}"""))
                    }
                }
            }.use { fastSrv ->
                val slowUrl = "http://127.0.0.1:${slowSseSocket.localPort}/sse"
                val fastUrl = "${fastSrv.baseUrl}/mcp"
                val roamer = McpEndpointRoamer(
                    routeConfigProvider = {
                        McpEndpointRouteConfig(
                            serverId = "pc_legacy_race",
                            primaryEndpointUrl = slowUrl,
                            fallbackEndpointUrls = listOf(fastUrl),
                        )
                    },
                    lanHeadStartMs = 200L,
                )
                val mcpClient = McpStreamableHttpClient(
                    endpointRoamer = roamer,
                    unaryCallTimeoutSec = 5L,
                    discoverProbeTimeoutSec = 1L,
                )
                val initRes = mcpClient.initialize(slowUrl)
                assertEquals("FastFallback", initRes.serverName)
                assertEquals("sess-fast-winner", mcpClient.currentSessionId(slowUrl))
                assertTrue("Slow /sse must have connected before losing race", slowSseConnected.await(2, TimeUnit.SECONDS))
                assertTrue(
                    "[P1-2] Cancelled losing legacy /sse channel must close its socket promptly",
                    slowSseClosed.await(2, TimeUnit.SECONDS),
                )
            }
        } finally {
            slowServerOpen.set(false)
            runCatching { slowSseSocket.close() }
            runCatching { slowAcceptThread.join(1_000L) }
        }
    }

    @Test
    fun round2_p1_3_offlineStatusKeepsLocalLanAndLoopbackAliveWhilePausingPublicOrTailscaleOnly() = runBlocking {
        // Part A: Classification contract for local LAN / loopback vs Tailscale / public endpoints
        assertTrue(PcControlEventSupervisor.isLocalLanOrLoopbackUrl("http://${lanIp(192, 168, 1, 42)}:8765/mcp"))
        assertTrue(PcControlEventSupervisor.isLocalLanOrLoopbackUrl("https://10.20.30.40:8765/mcp"))
        assertTrue(PcControlEventSupervisor.isLocalLanOrLoopbackUrl("https://studio-pc.local:8765/mcp"))
        assertTrue(PcControlEventSupervisor.isLocalLanOrLoopbackUrl("http://127.0.0.1:21234/mcp"))
        assertTrue(PcControlEventSupervisor.isLocalLanOrLoopbackUrl("http://[::1]:21234/mcp"))
        assertTrue(PcControlEventSupervisor.isLocalLanOrLoopbackUrl("http://localhost:8765/mcp"))

        assertFalse(PcControlEventSupervisor.isLocalLanOrLoopbackUrl("https://pc.tail1234.ts.net/mcp"))
        assertFalse(PcControlEventSupervisor.isLocalLanOrLoopbackUrl("https://100.64.0.10:8765/mcp"))
        assertFalse(PcControlEventSupervisor.isLocalLanOrLoopbackUrl("https://mcp.example.com/mcp"))

        assertTrue(
            PcControlEventSupervisor.routeHasLocalLanOrLoopback(
                McpEndpointRouteConfig(
                    serverId = "s1",
                    primaryEndpointUrl = "http://${lanIp(192, 168, 1, 42)}:8765/mcp",
                    fallbackEndpointUrls = listOf("https://pc.tail1234.ts.net/mcp"),
                ),
            ),
        )
        assertTrue(
            PcControlEventSupervisor.routeHasLocalLanOrLoopback(
                McpEndpointRouteConfig(
                    serverId = "s2",
                    primaryEndpointUrl = "https://pc.tail1234.ts.net/mcp",
                    discoveredServiceName = "StudioPC._harmony-mcp._tcp",
                ),
            ),
        )
        assertFalse(
            PcControlEventSupervisor.routeHasLocalLanOrLoopback(
                McpEndpointRouteConfig(
                    serverId = "s3",
                    primaryEndpointUrl = "https://pc.tail1234.ts.net/mcp",
                ),
            ),
        )
        assertFalse(
            PcControlEventSupervisor.routeHasLocalLanOrLoopback(
                McpEndpointRouteConfig(
                    serverId = "s4",
                    primaryEndpointUrl = "https://mcp.example.com/mcp",
                ),
            ),
        )

        // Part B: Live local loopback/LAN SSE MUST survive NetworkStatus.OFFLINE without being killed,
        // receive subsequent live events, AND reconnect cleanly if dropped while still OFFLINE!
        val netFlowLocal = MutableStateFlow(NetworkStatus.WIFI_UNMETERED)
        val connectCount = AtomicInteger(0)
        val disconnectReasons = CopyOnWriteArrayList<String>()
        val event1Latch = CountDownLatch(1)
        val event2Latch = CountDownLatch(1)
        val pushSecondEventGate = CountDownLatch(1)
        val dropFirstConnGate = CountDownLatch(1)
        val reconnectWhileOfflineLatch = CountDownLatch(1)
        val serverOpen = AtomicBoolean(true)

        LoopbackHttpServer { req, out ->
            if (req.path == "/api/v1/events") {
                val n = connectCount.incrementAndGet()
                LoopbackHttpServer.writeSseHeaders(out)
                if (n == 1) {
                    out.write("event: connected\ndata: {\"type\":\"connected\",\"active_jobs\":1}\n\n".toByteArray())
                    out.flush()
                    if (pushSecondEventGate.await(3, TimeUnit.SECONDS)) {
                        out.write("event: activity\ndata: {\"type\":\"activity\",\"active_jobs\":1,\"tool\":\"offline_lan_ok\"}\n\n".toByteArray())
                        out.flush()
                    }
                    dropFirstConnGate.await(3, TimeUnit.SECONDS)
                    // Intentionally close connection #1 while OFFLINE to prove reconnect works too
                } else {
                    out.write("event: connected\ndata: {\"type\":\"connected\",\"active_jobs\":0}\n\n".toByteArray())
                    out.flush()
                    reconnectWhileOfflineLatch.countDown()
                    val deadline = System.currentTimeMillis() + 3_000L
                    while (serverOpen.get() && System.currentTimeMillis() < deadline) {
                        runCatching { Thread.sleep(30L) }
                    }
                }
            }
        }.use { srv ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val supervisor = PcControlEventSupervisor(
                    client = McpPcControlClient(),
                    scope = scope,
                    networkStatusFlow = netFlowLocal,
                    keepaliveWatchdogMs = 5_000L,
                    backoffBaseDelayMs = 40L,
                    backoffMaxDelayMs = 160L,
                )
                supervisor.start(
                    serverId = "pc_offline_lan",
                    routeProvider = {
                        McpEndpointRouteConfig(
                            serverId = "pc_offline_lan",
                            primaryEndpointUrl = "${srv.baseUrl}/mcp",
                            fallbackEndpointUrls = listOf("https://pc.tail1234.ts.net/mcp"),
                        )
                    },
                    authProvider = { "Bearer tok" },
                    callbacks = PcControlSupervisorCallbacks(
                        onEvent = { ev, _ ->
                            if (ev.type == "connected") event1Latch.countDown()
                            if (ev.tool == "offline_lan_ok") event2Latch.countDown()
                        },
                        onDisconnected = { err, _, _ ->
                            disconnectReasons += err.orEmpty()
                        },
                    ),
                )

                assertTrue("Initial loopback SSE event must arrive", event1Latch.await(3, TimeUnit.SECONDS))
                // Simulate offline local Wi-Fi router (!NET_CAPABILITY_VALIDATED -> NetworkStatus.OFFLINE)
                netFlowLocal.value = NetworkStatus.OFFLINE
                delay(180L)
                assertEquals(
                    "[P1-3] Local LAN/loopback SSE must NOT be killed by NetworkStatus.OFFLINE (disconnects=$disconnectReasons)",
                    0,
                    disconnectReasons.size,
                )
                assertEquals(1, connectCount.get())

                // Push live event #2 over the SAME socket while OFFLINE
                pushSecondEventGate.countDown()
                assertTrue(
                    "[P1-3] Live SSE event must continue flowing on local LAN/loopback while OFFLINE",
                    event2Latch.await(3, TimeUnit.SECONDS),
                )
                assertEquals(1, connectCount.get())

                // Drop connection #1 while STILL OFFLINE -> supervisor must reconnect cleanly over local loopback!
                dropFirstConnGate.countDown()
                assertTrue(
                    "[P1-3] Local LAN/loopback supervisor must reconnect while still OFFLINE",
                    reconnectWhileOfflineLatch.await(3, TimeUnit.SECONDS),
                )
                assertTrue(connectCount.get() >= 2)
                supervisor.stop("pc_offline_lan")
            } finally {
                serverOpen.set(false)
                scope.cancel()
            }
        }

        // Part C: Pure Tailscale/public route (no LAN/loopback/mDNS) MUST pause passively on OFFLINE,
        // emit "Offline — waiting for network" when going offline after an attempt, and wake immediately on WIFI!
        val netFlowPublic = MutableStateFlow(NetworkStatus.OFFLINE)
        val publicAuthCalls = AtomicInteger(0)
        val publicWakeupLatch = CountDownLatch(1)
        val publicOfflineNoticeLatch = CountDownLatch(1)
        val publicResumeLatch = CountDownLatch(2)
        val blockedDnsClient = okhttp3.OkHttpClient.Builder()
            .dns(
                object : okhttp3.Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        throw java.net.UnknownHostException("test-blocked-dns: $hostname")
                },
            )
            .build()
        val publicScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val supervisor = PcControlEventSupervisor(
                client = McpPcControlClient(httpClient = blockedDnsClient),
                scope = publicScope,
                networkStatusFlow = netFlowPublic,
                backoffBaseDelayMs = 40L,
                backoffMaxDelayMs = 160L,
            )
            supervisor.start(
                serverId = "pc_ts_only",
                routeProvider = {
                    McpEndpointRouteConfig(
                        serverId = "pc_ts_only",
                        primaryEndpointUrl = "https://unreachable.tail1234.ts.net/mcp",
                    )
                },
                authProvider = {
                    publicAuthCalls.incrementAndGet()
                    publicWakeupLatch.countDown()
                    publicResumeLatch.countDown()
                    "Bearer tok"
                },
                callbacks = PcControlSupervisorCallbacks(
                    onDisconnected = { err, _, _ ->
                        if (err?.contains("Offline", ignoreCase = true) == true) {
                            publicOfflineNoticeLatch.countDown()
                        }
                    },
                ),
            )
            delay(220L)
            assertEquals(
                "[P1-3] Pure Tailscale/public route must park passively with 0 attempts while OFFLINE",
                0,
                publicAuthCalls.get(),
            )

            netFlowPublic.value = NetworkStatus.WIFI_UNMETERED
            assertTrue(
                "[P1-3] Pure Tailscale/public route must wake immediately when network returns",
                publicWakeupLatch.await(2, TimeUnit.SECONDS),
            )
            assertTrue(publicAuthCalls.get() >= 1)

            // Transition back to OFFLINE -> must emit Offline notice and freeze attempts cleanly
            netFlowPublic.value = NetworkStatus.OFFLINE
            assertTrue(
                "[P1-3] Pure Tailscale/public route must enter offline pause when network drops",
                publicOfflineNoticeLatch.await(2, TimeUnit.SECONDS),
            )
            delay(80L)
            val frozenAttempts = publicAuthCalls.get()
            delay(220L)
            assertEquals(
                "[P1-3] Pure Tailscale/public route must make 0 reconnect attempts while paused OFFLINE",
                frozenAttempts,
                publicAuthCalls.get(),
            )

            // Return to WIFI_UNMETERED -> resumes immediately
            netFlowPublic.value = NetworkStatus.WIFI_UNMETERED
            assertTrue(
                "[P1-3] Pure Tailscale/public route must resume on subsequent WIFI_UNMETERED",
                publicResumeLatch.await(2, TimeUnit.SECONDS),
            )
            supervisor.stop("pc_ts_only")
        } finally {
            publicScope.cancel()
        }
    }
}
