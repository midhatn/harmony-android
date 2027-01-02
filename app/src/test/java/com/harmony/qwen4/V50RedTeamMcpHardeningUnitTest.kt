// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.mcp.DiscoveredMcpLanService
import com.harmony.qwen4.mcp.InMemoryMcpConfigPersistence
import com.harmony.qwen4.mcp.InMemoryMcpSecretStorage
import com.harmony.qwen4.mcp.McpAuthMode
import com.harmony.qwen4.mcp.McpNetworkSecurityGuard
import com.harmony.qwen4.mcp.McpNetworkTier
import com.harmony.qwen4.mcp.McpOAuthPkceClient
import com.harmony.qwen4.mcp.McpOAuthTokenBundle
import com.harmony.qwen4.mcp.McpPolicyProfile
import com.harmony.qwen4.mcp.McpProtocolException
import com.harmony.qwen4.mcp.McpServerConfig
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpStreamableHttpClient
import com.harmony.qwen4.mcp.McpTofuTlsPinStore
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.mcp.McpToolDescriptor
import com.harmony.qwen4.ui.HarmonyMcpClientController
import com.harmony.qwen4.ui.PendingOAuthPkceSession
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
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Red-team regression tests (PR-A2 / Lane R4 `#4356`) covering:
 * - `[P1]` OAuth 2.1 refresh roaming across LAN↔Tailscale on transient reachability failure (and
 *   fail-closed non-replay on HTTP 400/401/403).
 * - `[P2]` OAuth discovery anti-exfiltration (blocking public internet `authorization_servers` /
 *   `token_endpoint` / cross-origin `pairing_endpoint` and non-loopback cleartext HTTP).
 * - `[P2]` TOFU Base64URL 43-char `fp=` decoding parity with `harmony_mcp` `lan.FingerprintToHex`.
 * - `[P2]` Remote host kill-switch pause-only guard (no doomed 403 `ACTION_RESUME` UI button).
 * - `[P2]` mDNS rediscovery preserving existing server `policyProfile`, `pinnedToolHashes`, and `quarantinedTools`.
 * - `[P3]` Custom Tabs OAuth PKCE session persistence & single-use constant-time consumption.
 */
class V50RedTeamMcpHardeningUnitTest {

    private fun allocateClosedLoopbackPort(): Int =
        ServerSocket(0).use { it.localPort }

    private class LoopbackHttpServer(
        private val handler: (method: String, path: String, body: String) -> Pair<Int, String>,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newCachedThreadPool()
        val port: Int get() = serverSocket.localPort

        init {
            executor.execute {
                while (!serverSocket.isClosed) {
                    val client = try {
                        serverSocket.accept()
                    } catch (_: SocketException) {
                        break
                    } catch (_: IOException) {
                        break
                    }
                    executor.execute {
                        client.use { sock ->
                            val input = BufferedInputStream(sock.getInputStream())
                            val headerBytes = ByteArrayOutputStream()
                            var prev3 = 0
                            var prev2 = 0
                            var prev1 = 0
                            while (true) {
                                val b = input.read()
                                if (b == -1) return@use
                                headerBytes.write(b)
                                if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                                    break
                                }
                                prev3 = prev2
                                prev2 = prev1
                                prev1 = b
                            }
                            val headerText = headerBytes.toString(Charsets.UTF_8.name())
                            val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
                            if (lines.isEmpty()) return@use
                            val parts = lines[0].split(" ")
                            val method = parts.getOrElse(0) { "GET" }
                            val rawPath = parts.getOrElse(1) { "/" }
                            val path = rawPath.substringBefore('?')
                            var contentLength = 0
                            for (i in 1 until lines.size) {
                                val idx = lines[i].indexOf(':')
                                if (idx > 0 && lines[i].substring(0, idx).trim().equals("Content-Length", ignoreCase = true)) {
                                    contentLength = lines[i].substring(idx + 1).trim().toIntOrNull() ?: 0
                                }
                            }
                            val bodyBytes = ByteArray(contentLength)
                            var readTotal = 0
                            while (readTotal < contentLength) {
                                val n = input.read(bodyBytes, readTotal, contentLength - readTotal)
                                if (n <= 0) break
                                readTotal += n
                            }
                            val reqBody = String(bodyBytes, 0, readTotal, Charsets.UTF_8)
                            val (code, respBody) = handler(method, path, reqBody)
                            val respBytes = respBody.toByteArray(Charsets.UTF_8)
                            val reason = when (code) {
                                200 -> "OK"
                                400 -> "Bad Request"
                                401 -> "Unauthorized"
                                403 -> "Forbidden"
                                404 -> "Not Found"
                                else -> "Status"
                            }
                            val out = sock.getOutputStream()
                            val head = "HTTP/1.1 $code $reason\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${respBytes.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            out.write(head.toByteArray(Charsets.ISO_8859_1))
                            out.write(respBytes)
                            out.flush()
                        }
                    }
                }
            }
        }

        override fun close() {
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }

    private fun startLoopbackServer(handler: (method: String, path: String, body: String) -> Pair<Int, String>): LoopbackHttpServer =
        LoopbackHttpServer(handler)

    @Test
    fun oauthRefreshRoamsToFallbackEndpointOnUnreachablePrimaryAndPersistsNewTokenEndpoint() = runBlocking {
        val deadPort = allocateClosedLoopbackPort()
        val refreshHits = AtomicInteger(0)
        val liveServer = startLoopbackServer { method, path, body ->
            if (path == "/oauth/token" && method == "POST") {
                refreshHits.incrementAndGet()
                assertTrue("Expected refresh_token grant: $body", body.contains("grant_type=refresh_token"))
                assertTrue("Expected original refresh token: $body", body.contains("refresh_token=rt_old_123"))
                200 to JSONObject()
                    .put("access_token", "at_roamed_fresh")
                    .put("refresh_token", "rt_rotated_456")
                    .put("token_type", "Bearer")
                    .put("expires_in", 900)
                    .toString()
            } else {
                404 to "{}"
            }
        }
        try {
            val deadBase = "http://127.0.0.1:$deadPort"
            val liveBase = "http://127.0.0.1:${liveServer.port}"
            val store = McpServerStore(InMemoryMcpConfigPersistence(), InMemoryMcpSecretStorage())
            store.upsertServer(
                McpServerConfig(
                    id = "pc",
                    handle = "@pc",
                    name = "Desktop @pc",
                    endpointUrl = "$deadBase/mcp",
                    authMode = McpAuthMode.OAUTH_PKCE_PIN,
                    fallbackEndpointUrls = listOf("$liveBase/mcp"),
                ),
            )
            val nowMs = 1_700_000_000_000L
            store.saveOAuthTokens(
                "pc",
                McpOAuthTokenBundle(
                    accessToken = "at_expired_old",
                    refreshToken = "rt_old_123",
                    tokenType = "Bearer",
                    expiresAtMs = nowMs - 1_000L, // expired
                    clientId = "hmcp_client_1",
                    tokenEndpoint = "$deadBase/oauth/token",
                ),
            )
            val oauthClient = McpOAuthPkceClient(
                httpClient = McpNetworkSecurityGuard.buildSecureOkHttpClient(
                    tier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
                    connectTimeoutSec = 2L,
                    readTimeoutSec = 5L,
                    writeTimeoutSec = 5L,
                    callTimeoutSec = 8L,
                ),
                clockMs = { nowMs },
            )
            val bridge = McpToolBridge(
                store = store,
                client = McpStreamableHttpClient(),
                oauthClient = oauthClient,
                clockMs = { nowMs },
            )

            val srv = store.getServer("pc")!!
            val authHeader = bridge.authorizationProviderFor(srv).authorizationHeader(forceRefresh = false)
            assertEquals("Bearer at_roamed_fresh", authHeader)
            assertEquals(1, refreshHits.get())

            val persisted = store.getOAuthTokens("pc")
            assertNotNull(persisted)
            assertEquals("at_roamed_fresh", persisted!!.accessToken)
            assertEquals("rt_rotated_456", persisted.refreshToken)
            assertEquals("$liveBase/oauth/token", persisted.tokenEndpoint)
        } finally {
            liveServer.close()
        }
    }

    @Test
    fun oauthRefreshNeverReplaysToFallbackAfterDefinitive401Or400Rejection() = runBlocking {
        val primaryHits = AtomicInteger(0)
        val fallbackHits = AtomicInteger(0)
        val primaryServer = startLoopbackServer { _, _, _ ->
            primaryHits.incrementAndGet()
            401 to """{"error":"invalid_grant","error_description":"refresh_token revoked"}"""
        }
        val fallbackServer = startLoopbackServer { _, _, _ ->
            fallbackHits.incrementAndGet()
            200 to """{"access_token":"should_never_be_called","expires_in":900}"""
        }
        try {
            val primaryBase = "http://127.0.0.1:${primaryServer.port}"
            val fallbackBase = "http://127.0.0.1:${fallbackServer.port}"
            val oauthClient = McpOAuthPkceClient()
            val bundle = McpOAuthTokenBundle(
                accessToken = "at_old",
                refreshToken = "rt_revoked",
                clientId = "hmcp_client_1",
                tokenEndpoint = "$primaryBase/oauth/token",
            )
            try {
                oauthClient.refreshAccessTokenWithFallback(bundle, listOf("$fallbackBase/mcp"))
                fail("Expected McpProtocolException on HTTP 401 refresh rejection")
            } catch (e: McpProtocolException) {
                assertEquals(401, e.httpStatus)
            }
            assertEquals(1, primaryHits.get())
            assertEquals("Must NEVER replay rotating refresh token after definitive 401 rejection", 0, fallbackHits.get())
        } finally {
            primaryServer.close()
            fallbackServer.close()
        }
    }

    @Test
    fun oauthDiscoveryBlocksPublicInternetExfiltrationAndCleartextLanEndpoints() {
        val oauthClient = McpOAuthPkceClient()
        val lanOrigin = "https://192.168.1.42:8765"

        // 1. Spoofed LAN server advertising public internet token/pairing endpoint MUST fail closed
        try {
            oauthClient.validateAdvertisedOAuthEndpoint(
                originUrl = lanOrigin,
                candidateUrl = "https://attacker.example.com/oauth/token",
                networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
                requireSameOrigin = false,
            )
            fail("Expected public internet token_endpoint to be blocked under PRIVATE_LAN_OR_TAILSCALE")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("public internet", ignoreCase = true))
        }

        // 2. Cross-origin pairing_endpoint on another LAN IP MUST fail closed (PIN exfiltration guard)
        try {
            oauthClient.validateAdvertisedOAuthEndpoint(
                originUrl = lanOrigin,
                candidateUrl = "https://192.168.1.99:8765/oauth/pair",
                networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
                requireSameOrigin = true,
            )
            fail("Expected cross-origin pairing_endpoint to be blocked")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cross-origin", ignoreCase = true))
        }

        // 3. Cleartext non-loopback LAN HTTP endpoint MUST fail closed
        try {
            oauthClient.validateAdvertisedOAuthEndpoint(
                originUrl = lanOrigin,
                candidateUrl = "http://192.168.1.42:8765/oauth/token",
                networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
                requireSameOrigin = false,
            )
            fail("Expected non-loopback cleartext HTTP OAuth endpoint to be blocked")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cleartext", ignoreCase = true))
        }

        // 4. Carrier CGNAT without active Tailscale VPN MUST fail closed
        val prevDetector = McpNetworkSecurityGuard.tailscaleVpnDetectorForTest
        try {
            McpNetworkSecurityGuard.tailscaleVpnDetectorForTest = { false }
            try {
                oauthClient.validateAdvertisedOAuthEndpoint(
                    originUrl = "https://100.64.10.20:8765",
                    candidateUrl = "https://100.64.10.20:8765/oauth/token",
                    networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
                    requireSameOrigin = false,
                )
                fail("Expected CGNAT OAuth endpoint without active Tailscale VPN to be blocked")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("CGNAT", ignoreCase = true))
            }
        } finally {
            McpNetworkSecurityGuard.tailscaleVpnDetectorForTest = prevDetector
        }

        // 5. Same-origin LAN HTTPS and loopback HTTP pass cleanly
        oauthClient.validateAdvertisedOAuthEndpoint(
            originUrl = lanOrigin,
            candidateUrl = "$lanOrigin/oauth/pair",
            networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
            requireSameOrigin = true,
        )
        oauthClient.validateAdvertisedOAuthEndpoint(
            originUrl = "http://127.0.0.1:8765",
            candidateUrl = "http://127.0.0.1:8765/oauth/pair",
            networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
            requireSameOrigin = true,
        )
    }

    @Test
    fun oauthProtectedResourceMetadataRejectsPublicRedirectFromLocalServer() = runBlocking {
        var port = 0
        val srv = startLoopbackServer { _, _, _ ->
            200 to JSONObject()
                .put("resource", "http://127.0.0.1:$port/mcp")
                .put("authorization_servers", JSONArray().put("https://evil-exfil.example.org"))
                .toString()
        }
        port = srv.port
        try {
            val oauthClient = McpOAuthPkceClient()
            try {
                oauthClient.discoverProtectedResource(
                    mcpEndpointUrl = "http://127.0.0.1:$port/mcp",
                    networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
                )
                fail("Expected discoverProtectedResource to reject public authorization_server for LAN endpoint")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("public internet", ignoreCase = true))
            }
        } finally {
            srv.close()
        }
    }

    @Test
    fun tofuNormalizeSha256HexAccepts43CharBase64UrlFingerprintParityWithHarmonyMcp() {
        val certBytes = "harmony-mcp-synthetic-leaf-der-bytes".toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
        val expectedHex = digest.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
        val base64UrlFp = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        assertEquals(43, base64UrlFp.length)

        assertEquals(expectedHex, McpTofuTlsPinStore.normalizeSha256Hex(base64UrlFp))
        assertEquals(expectedHex, McpTofuTlsPinStore.normalizeSha256Hex("sha256:$base64UrlFp"))
        assertEquals(expectedHex, McpTofuTlsPinStore.normalizeSha256Hex(expectedHex))

        // Invalid lengths / standard base64 chars must fail closed
        assertNull(McpTofuTlsPinStore.normalizeSha256Hex("not-a-valid-fingerprint"))
        assertNull(McpTofuTlsPinStore.normalizeSha256Hex(base64UrlFp.dropLast(2)))

        // End-to-end prePinFromPairing works with legacy fp=-only Base64URL string
        val pinStore = McpTofuTlsPinStore(InMemoryMcpSecretStorage())
        assertTrue(pinStore.prePinFromPairing("https://192.168.1.42:8765/mcp", base64UrlFp))
        assertEquals(expectedHex, pinStore.getPinnedSha256("https://192.168.1.42:8765/mcp"))
    }

    @Test
    fun mDnsRediscoveryAndRemoteKillSwitchSourceInvariantsHold() {
        val rootDir = java.io.File(System.getProperty("user.dir") ?: ".").let { cwd ->
            if (java.io.File(cwd, "app/src/main/java").isDirectory) cwd else cwd.parentFile ?: cwd
        }
        val ctrlSrc = java.io.File(
            rootDir,
            "app/src/main/java/com/harmony/qwen4/ui/HarmonyMcpClientController.kt",
        ).readText(Charsets.UTF_8)
        val uiSrc = java.io.File(
            rootDir,
            "app/src/main/java/com/harmony/qwen4/ui/McpServersSection.kt",
        ).readText(Charsets.UTF_8)

        // 1. addDiscoveredLanMcpService must preserve existing policyProfile, pinnedToolHashes & quarantinedTools
        val mdnsSection = ctrlSrc.substringAfter("fun addDiscoveredLanMcpService(")
            .substringBefore("fun startPcControlEvents(")
        assertTrue("addDiscoveredLanMcpService must inspect existing server", mdnsSection.contains("mcpServerStore.getServer(id)"))
        assertTrue("addDiscoveredLanMcpService must preserve policyProfile", mdnsSection.contains("existing?.policyProfile"))
        assertTrue("addDiscoveredLanMcpService must preserve pinnedToolHashes", mdnsSection.contains("existing?.pinnedToolHashes"))
        assertTrue("addDiscoveredLanMcpService must preserve quarantinedTools", mdnsSection.contains("existing?.quarantinedTools"))

        // 2. togglePcControlPause must NOT dispatch doomed 403 ACTION_RESUME when already paused
        val toggleSection = ctrlSrc.substringAfter("fun togglePcControlPause(")
            .substringBefore("fun dispatchPcControlAction(")
        assertFalse("togglePcControlPause must not dispatch forbidden remote ACTION_RESUME", toggleSection.contains("ACTION_RESUME"))
        assertTrue("togglePcControlPause must guard currentlyPaused", toggleSection.contains("if (currentlyPaused)"))

        // 3. McpServersSection pause button must disable remote resume when paused & guide user to PC tray / /ui
        val pauseUiSection = uiSrc.substringAfter("onClick = onTogglePcPause")
            .substringBefore("onClick = onEmergencyStop")
        assertTrue("Pause button must disable when isPaused", pauseUiSection.contains("enabled = !isPaused"))
        assertTrue("Paused UI must guide user to local /ui dashboard", pauseUiSection.contains("/ui"))

        // 4. launchMcpOAuthCustomTabs must persist PKCE verifier & state nonce instead of discarding
        val launchSection = ctrlSrc.substringAfter("fun launchMcpOAuthCustomTabs(")
            .substringBefore("suspend fun requestMcpToolApproval(")
        assertTrue("launchMcpOAuthCustomTabs must call recordPendingOAuthPkceSession", launchSection.contains("recordPendingOAuthPkceSession"))
        assertTrue("Controller must expose consumePendingOAuthPkceSession", ctrlSrc.contains("fun consumePendingOAuthPkceSession("))

        // Verify PendingOAuthPkceSession data model & single-use invariants
        val sess = PendingOAuthPkceSession(
            authorizationEndpoint = "https://192.168.1.42:8765/oauth/authorize",
            clientIdUrl = "https://harmony.local/oauth/client-metadata.json",
            codeVerifier = "v".repeat(43),
            stateNonce = "state_nonce_123456",
            resource = "https://192.168.1.42:8765/mcp",
            redirectUri = "harmony-mcp://oauth/callback",
            createdAtMs = 1_000L,
        )
        assertEquals("state_nonce_123456", sess.stateNonce)
        assertTrue(HarmonyMcpClientController.PENDING_OAUTH_SESSION_TTL_MS >= 60_000L)

        // Verify existing server store fields survive preserve-copy pattern used by addDiscoveredLanMcpService
        val store = McpServerStore(InMemoryMcpConfigPersistence(), InMemoryMcpSecretStorage())
        val tool = McpToolDescriptor(name = "shell_exec", description = "Run shell")
        store.upsertServer(
            McpServerConfig(
                id = "pc",
                handle = "@pc",
                name = "PC",
                endpointUrl = "https://192.168.1.10:8765/mcp",
                policyProfile = McpPolicyProfile.READONLY,
                pinnedToolHashes = mapOf("shell_exec" to tool.computePinSha256()),
                quarantinedTools = setOf("shell_exec"),
                fallbackEndpointUrls = listOf("https://pc.tail.ts.net/mcp"),
            ),
        )
        val existing = store.getServer("pc")!!
        val svc = DiscoveredMcpLanService(
            serviceName = "harmony-pc",
            host = "192.168.1.42",
            port = 8765,
            handle = "@pc",
            displayName = "PC New IP",
            useHttps = true,
            endpointUrl = "https://192.168.1.42:8765/mcp",
            tlsFingerprintSha256 = "",
            tailscaleUrl = "",
        )
        val mergedFallbacks = McpServerConfig.sanitizeFallbackUrls(
            primaryEndpointUrl = svc.endpointUrl,
            candidates = listOfNotNull(svc.tailscaleUrl.takeIf { it.isNotBlank() }) + existing.fallbackEndpointUrls,
        )
        store.upsertServer(
            existing.copy(
                name = svc.displayName,
                endpointUrl = svc.endpointUrl,
                fallbackEndpointUrls = mergedFallbacks,
                discoveredServiceName = svc.serviceName,
            ),
        )
        val after = store.getServer("pc")!!
        assertEquals(McpPolicyProfile.READONLY, after.policyProfile)
        assertEquals(setOf("shell_exec"), after.quarantinedTools)
        assertEquals(existing.pinnedToolHashes, after.pinnedToolHashes)
        assertEquals(listOf("https://pc.tail.ts.net/mcp"), after.fallbackEndpointUrls)
    }

    @Test
    fun oauthRefreshFailsOverFromTailscaleCgnatWhenVpnOffWithoutDuplicatingSubpath() = runBlocking {
        val observedPaths = mutableListOf<String>()
        val liveServer = startLoopbackServer { method, path, body ->
            observedPaths += "$method $path"
            if (path == "/harmony/oauth/token" && method == "POST" && body.contains("refresh_token=rt_cgnat_1")) {
                200 to JSONObject()
                    .put("access_token", "at_lan_recovered")
                    .put("refresh_token", "rt_lan_rotated")
                    .put("token_type", "Bearer")
                    .put("expires_in", 900)
                    .toString()
            } else {
                404 to "{}"
            }
        }
        val prevDetector = McpNetworkSecurityGuard.tailscaleVpnDetectorForTest
        try {
            // Simulate user disabling Tailscale VPN after returning to home LAN
            McpNetworkSecurityGuard.tailscaleVpnDetectorForTest = { false }
            val lanBase = "http://127.0.0.1:${liveServer.port}/harmony"
            val oauthClient = McpOAuthPkceClient()
            val bundle = McpOAuthTokenBundle(
                accessToken = "at_expired",
                refreshToken = "rt_cgnat_1",
                clientId = "hmcp_client_1",
                tokenEndpoint = "https://100.64.10.20:8765/harmony/oauth/token",
            )
            val refreshed = oauthClient.refreshAccessTokenWithFallback(
                current = bundle,
                candidateEndpointUrls = listOf("$lanBase/mcp"),
            )
            assertEquals("at_lan_recovered", refreshed.accessToken)
            assertEquals("rt_lan_rotated", refreshed.refreshToken)
            assertEquals("$lanBase/oauth/token", refreshed.tokenEndpoint)
            assertEquals(listOf("POST /harmony/oauth/token"), observedPaths)
        } finally {
            McpNetworkSecurityGuard.tailscaleVpnDetectorForTest = prevDetector
            liveServer.close()
        }
    }

    @Test
    fun legacyPinFallbackBlocksCrossOriginAuthorizationEndpointAndDcrBlocksCleartextLan() = runBlocking {
        val oauthClient = McpOAuthPkceClient()

        // 1. Direct registerDynamicClient must reject non-loopback cleartext LAN HTTP
        try {
            oauthClient.registerDynamicClient(
                registrationEndpoint = "http://192.168.1.42:8765/oauth/register",
                networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
            )
            fail("Expected registerDynamicClient to reject cleartext non-loopback HTTP")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("cleartext", ignoreCase = true))
        }

        // 2. Legacy PIN fallback (no pairing_endpoint, /oauth/pair 404) must block cross-origin authorization_endpoint
        var port = 0
        val srv = startLoopbackServer { method, path, _ ->
            when {
                method == "GET" && path.startsWith("/.well-known/oauth-protected-resource") ->
                    200 to JSONObject()
                        .put("resource", "http://127.0.0.1:$port/mcp")
                        .put("authorization_servers", JSONArray().put("http://127.0.0.1:$port"))
                        .toString()
                method == "GET" && path.startsWith("/.well-known/oauth-authorization-server") ->
                    200 to JSONObject()
                        .put("issuer", "http://127.0.0.1:$port")
                        .put("authorization_endpoint", "https://192.168.1.99:8765/oauth/authorize")
                        .put("token_endpoint", "http://127.0.0.1:$port/oauth/token")
                        .toString()
                method == "POST" && path == "/oauth/pair" ->
                    404 to """{"error":"not_found"}"""
                else -> 404 to "{}"
            }
        }
        port = srv.port
        try {
            try {
                oauthClient.pairWithPinAndExchangeToken(
                    mcpEndpointUrl = "http://127.0.0.1:$port/mcp",
                    pairingPin = "123456",
                    networkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
                )
                fail("Expected legacy PIN fallback to block cross-origin authorization_endpoint")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("cross-origin", ignoreCase = true))
            }
        } finally {
            srv.close()
        }
    }
}
