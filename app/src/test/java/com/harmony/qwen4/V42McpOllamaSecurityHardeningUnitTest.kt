// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.mcp.McpProtocolException
import com.harmony.qwen4.mcp.McpStreamableHttpClient
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket

/**
 * Verifies MCP client host-only error redaction and cross-origin redirect redaction
 * (in-app `@me` `McpLocalServer` / Ollama local server was removed in Harmony v5.0 Phase 0).
 */
class V42McpOllamaSecurityHardeningUnitTest {

    @Test
    fun item3_hostOnlyClientErrorStringsAndCrossOriginRedaction() = runBlocking {
        assertEquals(
            "https://mcp.example.com",
            McpStreamableHttpClient.formatHostOnlyForError("https://user:pass@mcp.example.com:443/v1/mcp?token=secret_abc#x"),
        )
        assertEquals(
            "http://127.0.0.1:8765",
            McpStreamableHttpClient.formatHostOnlyForError("http://127.0.0.1:8765/mcp?api_key=super_secret"),
        )
        assertEquals(
            "https://[::1]:8443",
            McpStreamableHttpClient.formatHostOnlyForError("https://[::1]:8443/sse?key=xyz"),
        )

        try {
            McpStreamableHttpClient.resolveSameOriginEndpoint(
                "https://good.example.com/mcp?api_key=base_secret_123",
                "https://evil.example.com/steal?token=redirect_secret_456",
            )
            fail("Expected cross-origin McpProtocolException")
        } catch (e: McpProtocolException) {
            val msg = e.message.orEmpty()
            assertTrue("Expected blocked host in error: $msg", msg.contains("https://evil.example.com"))
            assertFalse("Must never leak redirect query token: $msg", msg.contains("redirect_secret_456"))
            assertFalse("Must never leak base query token: $msg", msg.contains("base_secret_123"))
        }

        // Live McpStreamableHttpClient HTTP error reports host-only without query string
        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { ss ->
            val port = ss.localPort
            val srvThread = Thread {
                repeat(2) {
                    runCatching {
                        ss.accept().use { sock ->
                            sock.soTimeout = 3000
                            val br = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                            while (true) {
                                val line = br.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            val errBody = """{"error":"boom"}"""
                            val http = "HTTP/1.1 500 Internal Server Error\r\n" +
                                "Content-Type: application/json\r\n" +
                                "Content-Length: ${errBody.length}\r\n" +
                                "Connection: close\r\n\r\n$errBody"
                            sock.getOutputStream().write(http.toByteArray(Charsets.UTF_8))
                            sock.getOutputStream().flush()
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val client = McpStreamableHttpClient(discoverProbeTimeoutSec = 2L)
            try {
                client.initialize("http://127.0.0.1:$port/secret/path?api_key=ultra_secret_token_42")
                fail("Expected McpProtocolException on HTTP 500")
            } catch (e: McpProtocolException) {
                assertEquals(500, e.httpStatus)
                val msg = e.message.orEmpty()
                assertTrue("Expected host:port in error: $msg", msg.contains("http://127.0.0.1:$port"))
                assertFalse("Query token must NEVER leak in exception message: $msg", msg.contains("ultra_secret_token_42"))
                assertFalse("Sensitive path must NEVER leak in exception message: $msg", msg.contains("/secret/path"))
            } finally {
                srvThread.join(1000)
            }
        }
    }
}
