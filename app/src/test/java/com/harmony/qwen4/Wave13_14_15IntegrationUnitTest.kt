// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.PrewarmResult
import com.harmony.qwen4.data.TypingPrewarmController
import com.harmony.qwen4.data.TypingPrewarmPolicy
import com.harmony.qwen4.data.TypingPrewarmSnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HarmonyNative
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.ui.HarmonyViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.lang.reflect.Modifier
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class Wave13_14_15IntegrationUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleStartConfig(): HarmonyEngineService.StartConfig = HarmonyEngineService.StartConfig(
        modelPath = "/tmp/model.q4rm",
        engramPath = "",
        tokenizerPath = "/tmp/tokenizer.q4t",
        dflash2Path = "",
        visionPath = "",
        bindHost = "127.0.0.1",
        port = 8080,
        apiKey = "",
        maxContext = 32_768,
        ramBudgetMb = 0,
        enableShortlist = true,
        moeTier2Mode = "dma40",
    )

    // ---- 1. Settings Defaults & Clamping (10 tests) ----

    @Test
    fun defaultDraftAdaptiveIsFalseMatchingEngineDefault() {
        assertFalse(HarmonyPreferences.DEFAULT_DRAFT_ADAPTIVE)
    }

    @Test
    fun defaultTypingPrewarmIsTrueWithZeroFlashWearPolicy() {
        assertTrue(HarmonyPreferences.DEFAULT_TYPING_PREWARM)
    }

    @Test
    fun defaultStateCacheEnabledIsTrueStorageGatedAndMaxMbIs2048() {
        assertTrue(HarmonyPreferences.DEFAULT_STATE_CACHE_ENABLED)
        assertEquals(2048, HarmonyPreferences.DEFAULT_STATE_CACHE_MAX_MB)
        assertEquals(1024, HarmonyPreferences.DEFAULT_STATE_CACHE_MAX_MB_128GB)
    }

    @Test
    fun defaultTwoPassPrefillIsTrueAndKSuperIs2048() {
        assertTrue(HarmonyPreferences.DEFAULT_TWO_PASS_PREFILL)
        assertEquals(2048, HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER)
    }

    @Test
    fun typingPrewarmConstantsMatch350MsAnd24Chars() {
        assertEquals(350L, HarmonyPreferences.TYPING_PREWARM_DEBOUNCE_MS)
        assertEquals(24, HarmonyPreferences.TYPING_PREWARM_MIN_CHARS)
    }

    @Test
    fun clampTwoPassKSuperAccepts512_1024_2048AndFallsBackTo2048() {
        assertEquals(512, HarmonyPreferences.clampTwoPassKSuper(512))
        assertEquals(1024, HarmonyPreferences.clampTwoPassKSuper(1024))
        assertEquals(2048, HarmonyPreferences.clampTwoPassKSuper(2048))
        assertEquals(2048, HarmonyPreferences.clampTwoPassKSuper(256))
        assertEquals(2048, HarmonyPreferences.clampTwoPassKSuper(-1))
    }

    @Test
    fun clampStateCacheMaxMbEnforcesFloorAndCeiling() {
        assertEquals(64, HarmonyPreferences.clampStateCacheMaxMb(0))
        assertEquals(64, HarmonyPreferences.clampStateCacheMaxMb(-512))
        assertEquals(2048, HarmonyPreferences.clampStateCacheMaxMb(2048))
        assertEquals(16_384, HarmonyPreferences.clampStateCacheMaxMb(99_999))
    }

    @Test
    fun startConfigDefaultValuesMatchV300Defaults() {
        val cfg = sampleStartConfig()
        assertTrue(cfg.stateCacheEnabled)
        assertEquals("", cfg.stateCacheDir)
        assertEquals(2048, cfg.stateCacheMaxMb)
        assertTrue(cfg.twoPassPrefillEnabled)
        assertEquals(2048, cfg.twoPassKSuper)
    }

    @Test
    fun buildWaveCliFlagsPreviewIsEmptyWhenTwoPassExplicitlyDisabled() {
        val flags = HarmonyEngineService.buildWaveCliFlagsPreview(
            sampleStartConfig().copy(twoPassPrefillEnabled = false),
        )
        assertTrue(flags.isEmpty())
    }

    @Test
    fun buildWaveCliFlagsPreviewEmitsStateCacheAndTwoPassFlags() {
        val cfg = sampleStartConfig().copy(
            stateCacheEnabled = true,
            stateCacheDir = "/data/cache/q4state",
            stateCacheMaxMb = 2048,
            twoPassPrefillEnabled = true,
            twoPassKSuper = 512,
        )
        val flags = HarmonyEngineService.buildWaveCliFlagsPreview(cfg)
        assertEquals(
            listOf(
                "--state-cache-dir",
                "/data/cache/q4state",
                "--state-cache-max-mb",
                "2048",
                "--prefill-mode",
                "two-pass",
                "--k-super",
                "512",
            ),
            flags,
        )
    }

    // ---- 2. Wave-14C-1 draft_adaptive Request Serialization (6 tests) ----

    @Test
    fun chatRequestJsonEmitsDraftAdaptiveFalseByDefault() {
        val json = HarmonyApiClient.buildChatRequestJson(
            model = "qwen4-35b-a3b",
            messages = listOf(WireChatMessage("user", "Hello")),
            reasoningEffort = "low",
        )
        val root = JSONObject(json)
        assertTrue(root.has("draft_adaptive"))
        assertFalse(root.getBoolean("draft_adaptive"))
    }

    @Test
    fun chatRequestJsonEmitsDraftAdaptiveTrueWhenEnabled() {
        val json = HarmonyApiClient.buildChatRequestJson(
            model = "qwen4-35b-a3b",
            messages = listOf(WireChatMessage("user", "Solve 19 * 23")),
            reasoningEffort = "medium",
            draftAdaptive = true,
        )
        val root = JSONObject(json)
        assertTrue(root.has("draft_adaptive"))
        assertTrue(root.getBoolean("draft_adaptive"))
    }

    @Test
    fun chatRequestJsonOmitsDraftAdaptiveWhenHarmonyExtensionsDisabled() {
        val json = HarmonyApiClient.buildChatRequestJson(
            model = "gpt-compatible",
            messages = listOf(WireChatMessage("user", "Hi")),
            reasoningEffort = "low",
            draftAdaptive = true,
            includeHarmonyExtensions = false,
        )
        val root = JSONObject(json)
        assertFalse("Third-party OpenAI endpoints should not receive Harmony-only draft_adaptive", root.has("draft_adaptive"))
    }

    @Test
    fun chatRequestJsonCombinesDraftAdaptiveWithLogprobsAndReasoningEffort() {
        val json = HarmonyApiClient.buildChatRequestJson(
            model = "qwen4-35b-a3b",
            messages = listOf(WireChatMessage("user", "Verify proof")),
            reasoningEffort = "high",
            thinkingBudget = 4096,
            includeLogprobs = true,
            topLogprobs = 4,
            draftAdaptive = true,
        )
        val root = JSONObject(json)
        assertTrue(root.getBoolean("draft_adaptive"))
        assertTrue(root.getBoolean("logprobs"))
        assertEquals(4, root.getInt("top_logprobs"))
        assertEquals("high", root.getString("reasoning_effort"))
        assertEquals(4096, root.getInt("thinking_budget"))
    }

    @Test
    fun streamChatCompletionSendsDraftAdaptiveTrueToLocalNpuLoopback(): Unit = runBlocking {
        val capturedBody = AtomicReference("")
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val exec = Executors.newSingleThreadExecutor()
        try {
            val fut = exec.submit {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            contentLen = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                    val buf = CharArray(contentLen)
                    var read = 0
                    while (read < contentLen) {
                        val n = reader.read(buf, read, contentLen - read)
                        if (n <= 0) break
                        read += n
                    }
                    capturedBody.set(String(buf, 0, read))
                    val sse = buildString {
                        append("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OK\"}}],")
                        append("\"timings\":{\"write_tok_s\":44.2,\"adaptive_k4_cycles\":3,\"adaptive_k6_cycles\":9,\"adaptive_k8_cycles\":14,\"ema_p_hat\":0.8425}}\n\n")
                        append("data: [DONE]\n\n")
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${sse.toByteArray().size}\r\nConnection: close\r\n\r\n$sse"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
            val client = HarmonyApiClient()
            val events = client.streamChatCompletion(
                endpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = server.localPort),
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "Test adaptive")),
                reasoningEffort = "low",
                draftAdaptive = true,
            ).toList()
            fut.get(5, TimeUnit.SECONDS)

            val sent = JSONObject(capturedBody.get())
            assertTrue(sent.getBoolean("draft_adaptive"))

            val tel = events.filterIsInstance<ChatStreamEvent.TelemetryUpdate>().single().telemetry
            assertEquals(3L, tel.adaptiveK4Cycles)
            assertEquals(9L, tel.adaptiveK6Cycles)
            assertEquals(14L, tel.adaptiveK8Cycles)
            assertEquals(0.8425, tel.emaPHat, 1e-4)
        } finally {
            server.close()
            exec.shutdownNow()
        }
    }

    @Test
    fun streamChatCompletionOmitsDraftAdaptiveForCustomLoopbackEndpoint(): Unit = runBlocking {
        val capturedBody = AtomicReference("")
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val exec = Executors.newSingleThreadExecutor()
        try {
            val fut = exec.submit {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            contentLen = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                    val buf = CharArray(contentLen)
                    var read = 0
                    while (read < contentLen) {
                        val n = reader.read(buf, read, contentLen - read)
                        if (n <= 0) break
                        read += n
                    }
                    capturedBody.set(String(buf, 0, read))
                    val sse = "data: [DONE]\n\n"
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${sse.toByteArray().size}\r\nConnection: close\r\n\r\n$sse"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
            val client = HarmonyApiClient()
            client.streamChatCompletion(
                endpoint = EndpointConfig(
                    mode = EndpointMode.CUSTOM_URL,
                    customBaseUrl = "http://127.0.0.1:${server.localPort}/v1",
                ),
                model = "external-model",
                messages = listOf(WireChatMessage("user", "Hello external")),
                reasoningEffort = "low",
                draftAdaptive = true,
            ).toList()
            fut.get(5, TimeUnit.SECONDS)

            val sent = JSONObject(capturedBody.get())
            assertFalse(sent.has("draft_adaptive"))
        } finally {
            server.close()
            exec.shutdownNow()
        }
    }

    // ---- 3. Wave-14C-1 Adaptive Telemetry Parsing & Formatting (10 tests) ----

    @Test
    fun telemetryFromJsonParsesAdaptiveCyclesAndEmaPHatFromApiStats() {
        val raw = """
            {
              "running": true,
              "backend": "hexagon-v81-dsp",
              "write_tok_s": 43.7,
              "read_tok_s": 310.5,
              "adaptive_k4_cycles": 12,
              "adaptive_k6_cycles": 25,
              "adaptive_k8_cycles": 40,
              "ema_p_hat": 0.8750
            }
        """.trimIndent()
        val tel = EngineTelemetry.fromJson(raw, fallbackPort = 8080)
        assertEquals(12L, tel.adaptiveK4Cycles)
        assertEquals(25L, tel.adaptiveK6Cycles)
        assertEquals(40L, tel.adaptiveK8Cycles)
        assertEquals(77L, tel.totalAdaptiveCycles)
        assertEquals(0.875, tel.emaPHat, 1e-4)
        assertTrue(tel.hasAdaptiveStats)
    }

    @Test
    fun telemetryFromJsonDefaultsAdaptiveFieldsToZeroWhenAbsent() {
        val tel = EngineTelemetry.fromJson("""{"running":true,"backend":"hexagon-v81-dsp"}""")
        assertEquals(0L, tel.adaptiveK4Cycles)
        assertEquals(0L, tel.adaptiveK6Cycles)
        assertEquals(0L, tel.adaptiveK8Cycles)
        assertEquals(0.0, tel.emaPHat, 1e-6)
        assertFalse(tel.hasAdaptiveStats)
    }

    @Test
    fun telemetryFromJsonClampsNegativeAdaptiveCyclesAndOutOfRangeEmaPHat() {
        val raw = """{"adaptive_k4_cycles":-5,"adaptive_k6_cycles":4,"adaptive_k8_cycles":-1,"ema_p_hat":1.75}"""
        val tel = EngineTelemetry.fromJson(raw)
        assertEquals(0L, tel.adaptiveK4Cycles)
        assertEquals(4L, tel.adaptiveK6Cycles)
        assertEquals(0L, tel.adaptiveK8Cycles)
        assertEquals(1.0, tel.emaPHat, 1e-6)
    }

    @Test
    fun telemetryFromJsonHandlesNaNAndInvalidAdaptiveEmaPHatSafely() {
        val raw = """{"adaptive_k4_cycles":2,"ema_p_hat":"not_a_number"}"""
        val tel = EngineTelemetry.fromJson(raw)
        assertEquals(2L, tel.adaptiveK4Cycles)
        assertEquals(0.0, tel.emaPHat, 1e-6)
        assertTrue(tel.hasAdaptiveStats)
    }

    @Test
    fun sseParserExtractsAdaptiveCyclesAndEmaPHatFromTimingsBlock() {
        val line = """data: {"choices":[],"timings":{"write_tok_s":46.1,"adaptive_k4_cycles":5,"adaptive_k6_cycles":11,"adaptive_k8_cycles":22,"ema_p_hat":0.9125,"backend":"dsp_v81"}}"""
        val events = HarmonyApiClient.parseSseLine(line, 8080)
        assertEquals(1, events.size)
        val tel = (events[0] as ChatStreamEvent.TelemetryUpdate).telemetry
        assertEquals(5L, tel.adaptiveK4Cycles)
        assertEquals(11L, tel.adaptiveK6Cycles)
        assertEquals(22L, tel.adaptiveK8Cycles)
        assertEquals(0.9125, tel.emaPHat, 1e-4)
    }

    @Test
    fun telemetryHasAdaptiveStatsFalseWhenAllCycleCountsZero() {
        val tel = EngineTelemetry(emaPHat = 0.85)
        assertFalse(tel.hasAdaptiveStats)
        assertEquals("", tel.formatAdaptiveCompact())
    }

    @Test
    fun telemetryHasAdaptiveStatsTrueWhenAnyCycleBucketNonZero() {
        assertTrue(EngineTelemetry(adaptiveK4Cycles = 1L).hasAdaptiveStats)
        assertTrue(EngineTelemetry(adaptiveK6Cycles = 1L).hasAdaptiveStats)
        assertTrue(EngineTelemetry(adaptiveK8Cycles = 1L).hasAdaptiveStats)
    }

    @Test
    fun telemetryFormatAdaptiveCompactFormatsK4K6K8AndEmaPHat() {
        val tel = EngineTelemetry(
            adaptiveK4Cycles = 4L,
            adaptiveK6Cycles = 10L,
            adaptiveK8Cycles = 18L,
            emaPHat = 0.824,
        )
        assertEquals("K4/6/8 4/10/18 (p=0.82)", tel.formatAdaptiveCompact())
    }

    @Test
    fun telemetryFormatAdaptiveDiagnosticsReportsInactiveWhenZero() {
        assertEquals("Inactive (fixed K)", EngineTelemetry().formatAdaptiveDiagnostics())
        val active = EngineTelemetry(adaptiveK4Cycles = 1L, adaptiveK6Cycles = 2L, adaptiveK8Cycles = 3L, emaPHat = 0.75)
        assertEquals("K4=1 · K6=2 · K8=3 · ema_p_hat=0.750", active.formatAdaptiveDiagnostics())
    }

    @Test
    fun diagnosticsTextIncludesAdaptiveSpecLineOnlyWhenActive() {
        val inactive = HarmonyViewModel.buildDiagnosticsText(
            appVersion = "0.4.0 (play)",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(),
            telemetry = EngineTelemetry(running = true, backend = "dsp_v81"),
            memAvailMb = 8192L,
            installedCount = 3,
            modelsUsedMb = 10_240L,
            storageFreeMb = 50_000L,
        )
        assertFalse(inactive.contains("Adaptive Spec:"))

        val active = HarmonyViewModel.buildDiagnosticsText(
            appVersion = "0.4.0 (play)",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(),
            telemetry = EngineTelemetry(
                running = true,
                backend = "dsp_v81",
                adaptiveK4Cycles = 6L,
                adaptiveK6Cycles = 12L,
                adaptiveK8Cycles = 19L,
                emaPHat = 0.861,
            ),
            memAvailMb = 8192L,
            installedCount = 3,
            modelsUsedMb = 10_240L,
            storageFreeMb = 50_000L,
        )
        assertTrue(active.contains("Adaptive Spec: K4=6 · K6=12 · K8=19 · ema_p_hat=0.861"))
    }

    // ---- 4. Wave-15B RAM-Only Typing Pre-Warm Request Builder & Parser (10 tests) ----

    @Test
    fun prewarmRequestJsonIncludesPriorityTypingMessagesDraftAndEffort() {
        val payload = HarmonyApiClient.buildPrewarmRequestJson(
            messages = listOf(
                WireChatMessage("system", "You are helpful."),
                WireChatMessage("user", "First turn"),
                WireChatMessage("assistant", "First reply"),
            ),
            draftText = "Explain how Hexagon HVX vector scatter works in detail",
            reasoningEffort = "MEDIUM",
        )
        val root = JSONObject(payload)
        assertEquals("typing", root.getString("priority"))
        assertEquals("medium", root.getString("reasoning_effort"))
        assertEquals("Explain how Hexagon HVX vector scatter works in detail", root.getString("draft_text"))
        val msgs = root.getJSONArray("messages")
        assertEquals(3, msgs.length())
        assertEquals("system", msgs.getJSONObject(0).getString("role"))
        assertEquals("assistant", msgs.getJSONObject(2).getString("role"))
    }

    @Test
    fun prewarmRequestJsonSupportsEmptyHistoryWithDraftText() {
        val payload = HarmonyApiClient.buildPrewarmRequestJson(
            messages = emptyList(),
            draftText = "This is a fresh first-turn user prompt exceeding twenty-four chars",
            reasoningEffort = "low",
        )
        val root = JSONObject(payload)
        assertEquals(0, root.getJSONArray("messages").length())
        assertTrue(root.getString("draft_text").startsWith("This is a fresh"))
    }

    @Test
    fun prewarmRequestJsonFiltersOutMultimodalMessagesAndBlankContent() {
        val img = MediaAttachment(MediaAttachment.Kind.IMAGE, "Photo", listOf("data:image/jpeg;base64,AAA"))
        val payload = HarmonyApiClient.buildPrewarmRequestJson(
            messages = listOf(
                WireChatMessage("user", "Text only"),
                WireChatMessage("user", "With photo", attachments = listOf(img)),
                WireChatMessage("assistant", "   "),
            ),
            draftText = "Follow up question with sufficient length for prewarm",
            reasoningEffort = "low",
        )
        val msgs = JSONObject(payload).getJSONArray("messages")
        assertEquals(1, msgs.length())
        assertEquals("Text only", msgs.getJSONObject(0).getString("content"))
    }

    @Test
    fun prewarmRequestJsonNormalizesUnknownPriorityToTyping() {
        val payload = HarmonyApiClient.buildPrewarmRequestJson(
            messages = emptyList(),
            draftText = "Draft prompt of sufficient length for prewarm",
            reasoningEffort = "low",
            priority = "unknown_mode",
        )
        assertEquals("typing", JSONObject(payload).getString("priority"))
    }

    @Test
    fun prewarmRequestJsonPreservesIdleAndExplicitPriorities() {
        val pIdle = HarmonyApiClient.buildPrewarmRequestJson(emptyList(), "Draft text", "low", priority = "idle")
        val pExp = HarmonyApiClient.buildPrewarmRequestJson(emptyList(), "Draft text", "low", priority = "EXPLICIT")
        assertEquals("idle", JSONObject(pIdle).getString("priority"))
        assertEquals("explicit", JSONObject(pExp).getString("priority"))
    }

    @Test
    fun parsePrewarmResponseHandles200OkWithWarmedTokensAndZeroDiskBytes() {
        val body = """{"status":"ok","priority":"typing","reason":"","raw_tokens":48,"target_tokens":44,"matched_tokens":16,"warmed_tokens":28,"slices":1,"disk_bytes_written":0,"elapsed_ms":38.5}"""
        val res = HarmonyApiClient.parsePrewarmResponse(200, body)
        assertEquals(200, res.httpCode)
        assertEquals("ok", res.status)
        assertEquals(28, res.warmedTokens)
        assertEquals(44, res.targetTokens)
        assertEquals(16, res.matchedTokens)
        assertEquals(0L, res.diskBytesWritten)
        assertTrue(res.isSuccess)
        assertTrue(res.isSilentNonError)
        assertFalse(res.cancelled)
    }

    @Test
    fun parsePrewarmResponseHandles200AlreadyCached() {
        val body = """{"status":"already_cached","warmed_tokens":0,"matched_tokens":44,"disk_bytes_written":0}"""
        val res = HarmonyApiClient.parsePrewarmResponse(200, body)
        assertTrue(res.isSuccess)
        assertTrue(res.isSilentNonError)
        assertEquals("already_cached", res.status)
        assertEquals(0L, res.diskBytesWritten)
    }

    @Test
    fun parsePrewarmResponseHandles202BusySilentlyAsNonError() {
        val body = """{"status":"busy","skipped":true,"warmed_tokens":0,"disk_bytes_written":0}"""
        val res = HarmonyApiClient.parsePrewarmResponse(202, body)
        assertEquals(202, res.httpCode)
        assertEquals("busy", res.status)
        assertFalse(res.isSuccess)
        assertTrue(res.silentSkip)
        assertTrue(res.isSilentNonError)
        assertEquals(0L, res.diskBytesWritten)
    }

    @Test
    fun parsePrewarmResponseHandles202ThermalAndLowMemorySilently() {
        val thermal = HarmonyApiClient.parsePrewarmResponse(
            202,
            """{"status":"skipped","reason":"thermal","warmed_tokens":0,"disk_bytes_written":0}""",
        )
        assertTrue(thermal.silentSkip)
        assertTrue(thermal.isSilentNonError)
        assertEquals("thermal", thermal.reason)

        val lowMem = HarmonyApiClient.parsePrewarmResponse(
            202,
            """{"status":"skipped","reason":"low_memory","warmed_tokens":0,"disk_bytes_written":0}""",
        )
        assertTrue(lowMem.silentSkip)
        assertTrue(lowMem.isSilentNonError)
        assertEquals("low_memory", lowMem.reason)
    }

    @Test
    fun parsePrewarmResponseHandles202CancelledAndMalformedBodySafely() {
        val cancelled = HarmonyApiClient.parsePrewarmResponse(
            202,
            """{"status":"cancelled","warmed_tokens":0,"disk_bytes_written":0}""",
        )
        assertTrue(cancelled.cancelled)
        assertTrue(cancelled.silentSkip)
        assertTrue(cancelled.isSilentNonError)

        val malformed = HarmonyApiClient.parsePrewarmResponse(202, "<<<not-json>>>")
        assertEquals(202, malformed.httpCode)
        assertEquals("busy", malformed.status)
        assertTrue(malformed.silentSkip)
        assertTrue(malformed.isSilentNonError)
    }

    // ---- 5. Wave-15B Typing Pre-Warm Policy, Debounce, Cancellation & Live Loopback (9 tests) ----

    @Test
    fun typingPrewarmPolicyTriggersOnlyWhenAllPreconditionsMet() {
        assertTrue(
            TypingPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                hasPendingMedia = false,
                draftText = "123456789012345678901234", // exact 24 chars
            ),
        )
    }

    @Test
    fun typingPrewarmPolicyBlocksShortDraftsBelow24TrimmedChars() {
        assertFalse(
            TypingPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                hasPendingMedia = false,
                draftText = "   12345678901234567890123   ", // 23 trimmed chars
            ),
        )
    }

    @Test
    fun typingPrewarmPolicyBlocksWhenDisabledGeneratingNotLoadedOrMediaAttached() {
        val validText = "A long enough prompt that exceeds twenty-four characters"
        assertFalse(TypingPrewarmPolicy.shouldTrigger(false, EndpointMode.LOCAL_NPU, true, true, false, false, validText))
        assertFalse(TypingPrewarmPolicy.shouldTrigger(true, EndpointMode.LOCAL_NPU, false, true, false, false, validText))
        assertFalse(TypingPrewarmPolicy.shouldTrigger(true, EndpointMode.LOCAL_NPU, true, false, false, false, validText))
        assertFalse(TypingPrewarmPolicy.shouldTrigger(true, EndpointMode.LOCAL_NPU, true, true, true, false, validText))
        assertFalse(TypingPrewarmPolicy.shouldTrigger(true, EndpointMode.LOCAL_NPU, true, true, false, true, validText))
    }

    @Test
    fun typingPrewarmPolicyBlocksNonLocalNpuEndpoints() {
        val validText = "A long enough prompt that exceeds twenty-four characters"
        assertFalse(TypingPrewarmPolicy.shouldTrigger(true, EndpointMode.CUSTOM_URL, true, true, false, false, validText))
        assertFalse(TypingPrewarmPolicy.shouldTrigger(true, EndpointMode.DEMO_REPLAY, true, true, false, false, validText))
    }

    @Test
    fun typingPrewarmControllerDebounces350MsAndCoalescesRapidKeystrokes() = runTest {
        val dispatched = mutableListOf<String>()
        val ctrl = TypingPrewarmController(
            scope = this,
            debounceMs = 350L,
            dispatch = { snap ->
                dispatched += snap.draftText
                PrewarmResult(httpCode = 200, status = "ok", warmedTokens = 18)
            },
        )
        fun snap(t: String) = TypingPrewarmSnapshot(8080, "", emptyList(), t, "low")

        ctrl.onDraftChanged(true, snap("First draft typing text > 24 chars"))
        advanceTimeBy(200L)
        runCurrent()
        assertTrue("Must not fire before 350 ms idle pause", dispatched.isEmpty())

        // User keeps typing at t=200ms -> resets the 350 ms timer!
        ctrl.onDraftChanged(true, snap("Second draft typing text > 24 chars"))
        advanceTimeBy(250L) // t=450ms total, 250ms since second edit
        runCurrent()
        assertTrue("Debounce must reset after each keystroke", dispatched.isEmpty())

        advanceTimeBy(100L) // t=550ms total, 350ms since second edit
        runCurrent()
        assertEquals(listOf("Second draft typing text > 24 chars"), dispatched)
    }

    @Test
    fun typingPrewarmControllerCancelsPendingDebounceImmediatelyOnSend() = runTest {
        val calls = AtomicInteger(0)
        val ctrl = TypingPrewarmController(
            scope = this,
            debounceMs = 350L,
            dispatch = {
                calls.incrementAndGet()
                PrewarmResult(httpCode = 200, status = "ok")
            },
        )
        ctrl.onDraftChanged(true, TypingPrewarmSnapshot(8080, "", emptyList(), "Prompt ready to send right away!", "low"))
        advanceTimeBy(300L)
        runCurrent()
        assertTrue(ctrl.isActiveOrPending)

        // User taps Send at 300ms -> pending prewarm must cancel cleanly and never fire!
        ctrl.cancelActive(resetFingerprint = true)
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(0, calls.get())
        assertFalse(ctrl.isActiveOrPending)
    }

    @Test
    fun typingPrewarmControllerCancelsInFlightDispatchImmediatelyOnSend() = runTest {
        val started = CompletableDeferred<Unit>()
        val cancelledFlag = AtomicBoolean(false)
        val ctrl = TypingPrewarmController(
            scope = this,
            debounceMs = 350L,
            dispatch = {
                started.complete(Unit)
                try {
                    CompletableDeferred<PrewarmResult>().await()
                } finally {
                    cancelledFlag.set(true)
                }
            },
        )
        ctrl.onDraftChanged(true, TypingPrewarmSnapshot(8080, "", emptyList(), "Long draft that starts prewarming now", "low"))
        advanceTimeBy(350L)
        runCurrent()
        started.await()
        assertTrue(ctrl.isActiveOrPending)

        // User taps Send while HTTP /api/prewarm is in flight -> immediate cancellation!
        ctrl.cancelActive(resetFingerprint = true)
        runCurrent()
        assertTrue("In-flight prewarm coroutine must cancel immediately on Send", cancelledFlag.get())
        assertFalse(ctrl.isActiveOrPending)
    }

    @Test
    fun typingPrewarmControllerSkipsDuplicateCompletedFingerprintUntilReset() = runTest {
        val calls = AtomicInteger(0)
        val ctrl = TypingPrewarmController(
            scope = this,
            debounceMs = 350L,
            dispatch = {
                calls.incrementAndGet()
                PrewarmResult(httpCode = 200, status = "ok", warmedTokens = 20)
            },
        )
        val snap = TypingPrewarmSnapshot(8080, "", emptyList(), "Identical draft text exceeding 24 chars", "low")
        ctrl.onDraftChanged(true, snap)
        advanceTimeBy(350L)
        runCurrent()
        assertEquals(1, calls.get())

        // Same trimmed draft again -> deduplicated, zero redundant prewarm RPC
        ctrl.onDraftChanged(true, snap.copy(draftText = "  Identical draft text exceeding 24 chars  "))
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(1, calls.get())

        // After reset (e.g. new chat), fires cleanly again
        ctrl.cancelActive(resetFingerprint = true)
        ctrl.onDraftChanged(true, snap)
        advanceTimeBy(350L)
        runCurrent()
        assertEquals(2, calls.get())
    }

    @Test
    fun sendPrewarmLoopbackHandles200And202SilentlyAndAbortsOnCoroutineCancel(): Unit = runBlocking {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val exec = Executors.newSingleThreadExecutor()
        val thirdRequestEntered = CountDownLatch(1)
        val thirdSocketClosed = CountDownLatch(1)
        val thirdBodyCaptured = AtomicReference("")
        try {
            val fut = exec.submit {
                // Request 1: HTTP 200 OK
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    var len = 0
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (l.isEmpty()) break
                        if (l.lowercase().startsWith("content-length:")) len = l.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                    val buf = CharArray(len)
                    var r = 0
                    while (r < len) {
                        val n = reader.read(buf, r, len - r)
                        if (n <= 0) break
                        r += n
                    }
                    thirdBodyCaptured.set(String(buf, 0, r))
                    val b = """{"status":"ok","priority":"typing","warmed_tokens":32,"disk_bytes_written":0}"""
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${b.length}\r\nConnection: close\r\n\r\n$b"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
                // Request 2: HTTP 202 Accepted (busy)
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    var len = 0
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (l.isEmpty()) break
                        if (l.lowercase().startsWith("content-length:")) len = l.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                    if (len > 0) reader.read(CharArray(len))
                    val b = """{"status":"busy","skipped":true,"warmed_tokens":0,"disk_bytes_written":0}"""
                    val resp = "HTTP/1.1 202 Accepted\r\nContent-Type: application/json\r\nContent-Length: ${b.length}\r\nConnection: close\r\n\r\n$b"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
                // Request 3: Hold response open until client cancels OkHttp call!
                server.accept().use { sock ->
                    sock.soTimeout = 3000
                    val ins = sock.getInputStream()
                    val reader = BufferedReader(InputStreamReader(ins, Charsets.UTF_8))
                    var len = 0
                    while (true) {
                        val l = reader.readLine() ?: break
                        if (l.isEmpty()) break
                        if (l.lowercase().startsWith("content-length:")) len = l.substringAfter(":").trim().toIntOrNull() ?: 0
                    }
                    if (len > 0) reader.read(CharArray(len))
                    thirdRequestEntered.countDown()
                    // Wait until client cancels socket (EOF or SocketException)
                    runCatching { while (reader.read() != -1) { /* wait */ } }
                    thirdSocketClosed.countDown()
                }
            }

            val client = HarmonyApiClient()
            val url = "http://127.0.0.1:${server.localPort}"

            val res200 = client.sendPrewarm(
                port = server.localPort,
                messages = listOf(WireChatMessage("user", "Prior turn")),
                draftText = "Typing a longer second turn message now",
                reasoningEffort = "medium",
                baseUrlOverride = url,
            )
            assertTrue(res200.isSuccess)
            assertEquals(32, res200.warmedTokens)
            assertEquals(0L, res200.diskBytesWritten)
            assertEquals("typing", JSONObject(thirdBodyCaptured.get()).getString("priority"))

            val res202 = client.sendPrewarm(
                port = server.localPort,
                messages = emptyList(),
                draftText = "Second prewarm while server is busy",
                reasoningEffort = "low",
                baseUrlOverride = url,
            )
            assertEquals(202, res202.httpCode)
            assertEquals("busy", res202.status)
            assertTrue(res202.silentSkip)
            assertTrue(res202.isSilentNonError)

            val job = launch(Dispatchers.IO) {
                client.sendPrewarm(
                    port = server.localPort,
                    messages = emptyList(),
                    draftText = "Third prewarm that gets cancelled on Send",
                    reasoningEffort = "low",
                    baseUrlOverride = url,
                )
            }
            assertTrue("Server must receive third prewarm request", thirdRequestEntered.await(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue("Client cancel must close in-flight TCP call promptly", thirdSocketClosed.await(3, TimeUnit.SECONDS))
            fut.get(5, TimeUnit.SECONDS)
        } finally {
            server.close()
            exec.shutdownNow()
        }
    }

    // ---- 6. Wave-15B .q4state v2, Wave-13B Two-Pass Env Plan & JNI ABI Guard (6 tests) ----

    @Test
    fun v11EnvPlanEnablesTwoPassK2048AndGpuPassBAutoByDefault() {
        val plan = HarmonyEngineService.buildV11EnvPlan(sampleStartConfig(), memTotalMb = 15_872L)
        assertNull(plan[HarmonyEngineService.ENV_STATE_CACHE_DIR])
        assertNull(plan[HarmonyEngineService.ENV_STATE_CACHE_MAX_MB])
        assertEquals("two-pass", plan[HarmonyEngineService.ENV_PREFILL_MODE])
        assertEquals("2048", plan[HarmonyEngineService.ENV_K_SUPER])
        assertEquals("0", plan[HarmonyEngineService.ENV_PREFILL_GPU_SHARE])
        assertEquals("auto", plan[HarmonyEngineService.ENV_GPU_PASS_B])
    }

    @Test
    fun v11EnvPlanSetsStateCacheDirAndMaxMbWhenOptedIn() {
        val cfg = sampleStartConfig().copy(
            stateCacheEnabled = true,
            stateCacheDir = "/tmp/app_cache/q4state",
            stateCacheMaxMb = 2048,
            twoPassPrefillEnabled = false,
        )
        val plan = HarmonyEngineService.buildV11EnvPlan(cfg, memTotalMb = 15_872L)
        assertEquals("/tmp/app_cache/q4state", plan[HarmonyEngineService.ENV_STATE_CACHE_DIR])
        assertEquals("2048", plan[HarmonyEngineService.ENV_STATE_CACHE_MAX_MB])
        assertNull(plan[HarmonyEngineService.ENV_PREFILL_MODE])
        assertNull(plan[HarmonyEngineService.ENV_K_SUPER])
        assertEquals("55", plan[HarmonyEngineService.ENV_PREFILL_GPU_SHARE])
        assertEquals("auto", plan[HarmonyEngineService.ENV_GPU_PASS_B])
    }

    @Test
    fun v11EnvPlanFailClosesStateCacheWhenDirBlank() {
        val cfg = sampleStartConfig().copy(
            stateCacheEnabled = true,
            stateCacheDir = "   ",
            stateCacheMaxMb = 2048,
        )
        val plan = HarmonyEngineService.buildV11EnvPlan(cfg, memTotalMb = 15_872L)
        assertNull(plan[HarmonyEngineService.ENV_STATE_CACHE_DIR])
        assertNull(plan[HarmonyEngineService.ENV_STATE_CACHE_MAX_MB])
    }

    @Test
    fun v11EnvPlanSetsTwoPassModeKSuperAndForcesSoloNpuGpuShareZero() {
        val cfg = sampleStartConfig().copy(
            prefillGpuShare = 65,
            twoPassPrefillEnabled = true,
            twoPassKSuper = 512,
        )
        val plan = HarmonyEngineService.buildV11EnvPlan(cfg, memTotalMb = 15_872L)
        assertEquals("two-pass", plan[HarmonyEngineService.ENV_PREFILL_MODE])
        assertEquals("512", plan[HarmonyEngineService.ENV_K_SUPER])
        assertEquals("0", plan[HarmonyEngineService.ENV_PREFILL_GPU_SHARE])
    }

    @Test
    fun stateCacheInspectAndClearDeletesOnlyQ4stateArtifacts() {
        val dir = tempFolder.newFolder("q4state")
        val s1 = File(dir, "session_01_root.q4state").apply { writeBytes(ByteArray(4096) { 0x33 }) }
        val s2 = File(dir, "session_02_branch.q4state").apply { writeBytes(ByteArray(8192) { 0x44 }) }
        val tmp = File(dir, "session_03.q4state.tmp.999").apply { writeBytes(ByteArray(1024)) }
        val keep = File(dir, "notes.txt").apply { writeText("keep") }

        val before = ModelRepository.inspectStateCacheDir(dir)
        assertEquals(3, before.fileCount)
        assertEquals(4096L + 8192L + 1024L, before.totalBytes)

        val (removed, freed) = ModelRepository.clearStateCacheDir(dir)
        assertEquals(3, removed)
        assertEquals(4096L + 8192L + 1024L, freed)
        assertFalse(s1.exists())
        assertFalse(s2.exists())
        assertFalse(tmp.exists())
        assertTrue("Unrelated files inside cache dir must not be deleted", keep.exists())

        val after = ModelRepository.inspectStateCacheDir(dir)
        assertEquals(0, after.fileCount)
        assertEquals(0L, after.totalBytes)
    }

    @Test
    fun harmonyNativeExportsStayLockedAtExactEightLegacyPlusThreeAdditiveSuspendHooks() {
        val nativeNames = HarmonyNative::class.java.declaredMethods
            .filter { Modifier.isNative(it.modifiers) }
            .map { it.name }
            .sorted()
        assertEquals(
            listOf(
                "nativeGetTelemetryJson",
                "nativeIsBusy",
                "nativeIsRunning",
                "nativeIsSuspended",
                "nativeProbeDeviceJson",
                "nativeProbeNpuFastRpc",
                "nativeResumeEngine",
                "nativeSetThermalStatus",
                "nativeStartServer",
                "nativeStopServer",
                "nativeSuspendEngine",
            ),
            nativeNames,
        )
    }

    // ---- 7. Wave-14C-2 Spine-Tree Speculation (draft_tree + tree_* telemetry) (9 tests) ----

    @Test
    fun defaultDraftTreeIsTrueMatchingV300EngineDefault() {
        assertTrue(HarmonyPreferences.DEFAULT_DRAFT_TREE)
    }

    @Test
    fun chatRequestJsonEmitsDraftTreeTrueByDefaultAndFalseWhenDisabled() {
        val defRoot = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "Hello")),
                reasoningEffort = "low",
            ),
        )
        assertTrue(defRoot.has("draft_tree"))
        assertTrue(defRoot.getBoolean("draft_tree"))

        val offRoot = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "Hello")),
                reasoningEffort = "medium",
                draftAdaptive = true,
                draftTree = false,
            ),
        )
        assertTrue(offRoot.getBoolean("draft_adaptive"))
        assertFalse(offRoot.getBoolean("draft_tree"))
    }

    @Test
    fun chatRequestJsonOmitsDraftTreeWhenHarmonyExtensionsDisabled() {
        val root = JSONObject(
            HarmonyApiClient.buildChatRequestJson(
                model = "external-model",
                messages = listOf(WireChatMessage("user", "Hi")),
                reasoningEffort = "low",
                draftAdaptive = true,
                draftTree = true,
                includeHarmonyExtensions = false,
            ),
        )
        assertFalse(root.has("draft_adaptive"))
        assertFalse(root.has("draft_tree"))
    }

    @Test
    fun streamChatCompletionSendsDraftTreeTrueAndParsesTreeTimingsOnLocalNpu(): Unit = runBlocking {
        val capturedBody = AtomicReference("")
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val exec = Executors.newSingleThreadExecutor()
        try {
            val fut = exec.submit {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            contentLen = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                    val buf = CharArray(contentLen)
                    var read = 0
                    while (read < contentLen) {
                        val n = reader.read(buf, read, contentLen - read)
                        if (n <= 0) break
                        read += n
                    }
                    capturedBody.set(String(buf, 0, read))
                    val sse = buildString {
                        append("data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"TreeOK\"}}],")
                        append("\"timings\":{\"write_tok_s\":47.5,\"adaptive_k8_cycles\":10,\"ema_p_hat\":0.81,")
                        append("\"tree_cycles\":16,\"tree_fork_hits\":7,\"tree_mean_forks\":1.375}}\n\n")
                        append("data: [DONE]\n\n")
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${sse.toByteArray().size}\r\nConnection: close\r\n\r\n$sse"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
            val client = HarmonyApiClient()
            val events = client.streamChatCompletion(
                endpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = server.localPort),
                model = "qwen4-35b-a3b",
                messages = listOf(WireChatMessage("user", "Test spine tree")),
                reasoningEffort = "low",
                draftAdaptive = true,
                draftTree = true,
            ).toList()
            fut.get(5, TimeUnit.SECONDS)

            val sent = JSONObject(capturedBody.get())
            assertTrue(sent.getBoolean("draft_tree"))
            assertTrue(sent.getBoolean("draft_adaptive"))

            val tel = events.filterIsInstance<ChatStreamEvent.TelemetryUpdate>().single().telemetry
            assertEquals(16L, tel.treeCycles)
            assertEquals(7L, tel.treeForkHits)
            assertEquals(1.375, tel.treeMeanForks, 1e-4)
            assertTrue(tel.hasTreeStats)
        } finally {
            server.close()
            exec.shutdownNow()
        }
    }

    @Test
    fun streamChatCompletionOmitsDraftTreeForCustomLoopbackEndpoint(): Unit = runBlocking {
        val capturedBody = AtomicReference("")
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val exec = Executors.newSingleThreadExecutor()
        try {
            val fut = exec.submit {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
                    var contentLen = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.lowercase().startsWith("content-length:")) {
                            contentLen = line.substringAfter(":").trim().toIntOrNull() ?: 0
                        }
                    }
                    val buf = CharArray(contentLen)
                    var read = 0
                    while (read < contentLen) {
                        val n = reader.read(buf, read, contentLen - read)
                        if (n <= 0) break
                        read += n
                    }
                    capturedBody.set(String(buf, 0, read))
                    val sse = "data: [DONE]\n\n"
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nContent-Length: ${sse.toByteArray().size}\r\nConnection: close\r\n\r\n$sse"
                    sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }
            val client = HarmonyApiClient()
            client.streamChatCompletion(
                endpoint = EndpointConfig(
                    mode = EndpointMode.CUSTOM_URL,
                    customBaseUrl = "http://127.0.0.1:${server.localPort}/v1",
                ),
                model = "external-model",
                messages = listOf(WireChatMessage("user", "Hello external")),
                reasoningEffort = "low",
                draftTree = true,
            ).toList()
            fut.get(5, TimeUnit.SECONDS)

            val sent = JSONObject(capturedBody.get())
            assertFalse(sent.has("draft_tree"))
            assertFalse(sent.has("draft_adaptive"))
        } finally {
            server.close()
            exec.shutdownNow()
        }
    }

    @Test
    fun telemetryFromJsonParsesTreeCyclesForkHitsAndMeanForksFromApiStats() {
        val raw = """
            {
              "running": true,
              "backend": "hexagon-v81-dsp",
              "tree_cycles": 24,
              "tree_fork_hits": 9,
              "tree_mean_forks": 1.250
            }
        """.trimIndent()
        val tel = EngineTelemetry.fromJson(raw)
        assertEquals(24L, tel.treeCycles)
        assertEquals(9L, tel.treeForkHits)
        assertEquals(1.25, tel.treeMeanForks, 1e-4)
        assertTrue(tel.hasTreeStats)
    }

    @Test
    fun telemetryFromJsonClampsNegativeAndOutOfRangeTreeTelemetrySafely() {
        val bad = EngineTelemetry.fromJson("""{"tree_cycles":-3,"tree_fork_hits":-1,"tree_mean_forks":9.5}""")
        assertEquals(0L, bad.treeCycles)
        assertEquals(0L, bad.treeForkHits)
        assertEquals(2.0, bad.treeMeanForks, 1e-6)
        assertFalse(bad.hasTreeStats)

        val nanVal = EngineTelemetry.fromJson("""{"tree_cycles":4,"tree_fork_hits":2,"tree_mean_forks":"invalid"}""")
        assertEquals(4L, nanVal.treeCycles)
        assertEquals(2L, nanVal.treeForkHits)
        assertEquals(0.0, nanVal.treeMeanForks, 1e-6)
        assertTrue(nanVal.hasTreeStats)
    }

    @Test
    fun telemetryFormatTreeAndCombinedSpecCompactHeaderBadges() {
        val idle = EngineTelemetry()
        assertEquals("", idle.formatTreeCompact())
        assertEquals("Inactive (linear)", idle.formatTreeDiagnostics())
        assertEquals("", idle.formatSpecTelemetryCompact())

        val treeOnly = EngineTelemetry(treeCycles = 12L, treeForkHits = 5L, treeMeanForks = 1.167)
        assertEquals("Tree 5/12 (1.17f)", treeOnly.formatTreeCompact())
        assertEquals("cycles=12 · fork_hits=5 · mean_forks=1.17", treeOnly.formatTreeDiagnostics())
        assertEquals("Tree 5/12 (1.17f)", treeOnly.formatSpecTelemetryCompact())

        val combined = EngineTelemetry(
            adaptiveK4Cycles = 2L,
            adaptiveK6Cycles = 5L,
            adaptiveK8Cycles = 9L,
            emaPHat = 0.84,
            treeCycles = 12L,
            treeForkHits = 5L,
            treeMeanForks = 1.167,
        )
        assertEquals(
            "K4/6/8 2/5/9 (p=0.84) · Tree 5/12 (1.17f)",
            combined.formatSpecTelemetryCompact(),
        )
    }

    @Test
    fun diagnosticsTextIncludesSpineTreeLineOnlyWhenTreeCyclesPositive() {
        val off = HarmonyViewModel.buildDiagnosticsText(
            appVersion = "0.4.0 (play)",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(),
            telemetry = EngineTelemetry(running = true, backend = "dsp_v81"),
            memAvailMb = 8192L,
            installedCount = 3,
            modelsUsedMb = 10_240L,
            storageFreeMb = 50_000L,
        )
        assertFalse(off.contains("Spine Tree:"))

        val on = HarmonyViewModel.buildDiagnosticsText(
            appVersion = "0.4.0 (play)",
            androidSdk = 36,
            supportedAbis = "arm64-v8a",
            probe = DeviceProbe(),
            telemetry = EngineTelemetry(
                running = true,
                backend = "dsp_v81",
                treeCycles = 20L,
                treeForkHits = 8L,
                treeMeanForks = 1.4,
            ),
            memAvailMb = 8192L,
            installedCount = 3,
            modelsUsedMb = 10_240L,
            storageFreeMb = 50_000L,
        )
        assertTrue(on.contains("Spine Tree: cycles=20 · fork_hits=8 · mean_forks=1.40"))
    }
}
