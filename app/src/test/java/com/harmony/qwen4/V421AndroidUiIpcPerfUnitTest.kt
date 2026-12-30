// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.PrewarmResult
import com.harmony.qwen4.data.TypingPrewarmController
import com.harmony.qwen4.data.TypingPrewarmSnapshot
import com.harmony.qwen4.data.TypingStartPrefixPrewarmPolicy
import com.harmony.qwen4.data.TypingStartPrefixPrewarmer
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AdpfWorkDurationController
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.ui.ActiveStreamingMessageState
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.ui.IncrementalMarkdownParser
import com.harmony.qwen4.ui.LoopBreakerCadenceGate
import com.harmony.qwen4.ui.MarkdownParser
import com.harmony.qwen4.ui.MdBlock
import com.harmony.qwen4.ui.StreamingTelemetryThrottle
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class V421AndroidUiIpcPerfUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
            File("..", "app/$relativePath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    /** Chunked Okio Source that delivers at most [maxBytesPerRead] bytes per read to stress UTF-8 splits. */
    private class ChunkedByteSource(
        private val bytes: ByteArray,
        private val maxBytesPerRead: Int,
    ) : Source {
        private var pos = 0
        override fun read(sink: Buffer, byteCount: Long): Long {
            if (pos >= bytes.size) return -1L
            val n = minOf(byteCount.toInt(), maxBytesPerRead, bytes.size - pos)
            sink.write(bytes, pos, n)
            pos += n
            return n.toLong()
        }
        override fun timeout(): Timeout = Timeout.NONE
        override fun close() = Unit
    }

    // ---- 1. [P0-4 + D2-6] Zero-Lock Okio BufferedSource SSE Reader & Fast-Path Delta Parser ----

    @Test
    fun okioBoundedLineReaderHandlesMultiByteArabicEmojiChunkSplitsAndLineEndings() {
        val payload = "data: {\"choices\":[{\"delta\":{\"content\":\"بِسْمِ اللَّهِ 🚀\"}}]}\r\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"السَّلَامُ عَلَيْكُمْ\"}}]}\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"Standalone CR\"}}]}\r" +
            "data: [DONE]"
        val utf8Bytes = payload.toByteArray(Charsets.UTF_8)

        // Deliver 1 byte at a time so every 2-, 3-, and 4-byte UTF-8 sequence splits across reads!
        val source = ChunkedByteSource(utf8Bytes, maxBytesPerRead = 1).buffer()
        val lines = mutableListOf<String>()
        while (true) {
            val ln = HarmonyApiClient.readBoundedUtf8Line(source, maxChars = 1024) ?: break
            lines += ln
        }

        assertEquals(4, lines.size)
        assertEquals("data: {\"choices\":[{\"delta\":{\"content\":\"بِسْمِ اللَّهِ 🚀\"}}]}", lines[0])
        assertEquals("data: {\"choices\":[{\"delta\":{\"content\":\"السَّلَامُ عَلَيْكُمْ\"}}]}", lines[1])
        assertEquals("data: {\"choices\":[{\"delta\":{\"content\":\"Standalone CR\"}}]}", lines[2])
        assertEquals("data: [DONE]", lines[3])
    }

    @Test
    fun okioBoundedLineReaderEnforcesExactMaxCharsCapWithoutUnboundedBuffering() {
        val exactLimit = "ع".repeat(16) + "\n"
        val okSource = ChunkedByteSource(exactLimit.toByteArray(Charsets.UTF_8), maxBytesPerRead = 3).buffer()
        assertEquals("ع".repeat(16), HarmonyApiClient.readBoundedUtf8Line(okSource, maxChars = 16))
        assertNull(HarmonyApiClient.readBoundedUtf8Line(okSource, maxChars = 16))

        val overLimit = "ع".repeat(17) + "\n"
        val badSource = ChunkedByteSource(overLimit.toByteArray(Charsets.UTF_8), maxBytesPerRead = 5).buffer()
        try {
            HarmonyApiClient.readBoundedUtf8Line(badSource, maxChars = 16)
            fail("Expected IOException when UTF-16 char length exceeds maxChars")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("exceeded maximum allowed length"))
        }

        // Unterminated infinite-like stream without newline must fail boundedly
        val noNewlineOver = "A".repeat(100)
        val noNlSource = ChunkedByteSource(noNewlineOver.toByteArray(Charsets.UTF_8), maxBytesPerRead = 7).buffer()
        try {
            HarmonyApiClient.readBoundedUtf8Line(noNlSource, maxChars = 16)
            fail("Expected IOException on unterminated oversized line")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("exceeded maximum allowed length"))
        }
    }

    @Test
    fun okioReadSseStreamAndFastPathDeltaParserMatchJsonObjectAcrossAllChunkTypes() = runTest {
        val ssePayload = buildString {
            // Fast-path standard content + unicode escapes + quotes + Arabic + emoji
            append("data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello \\\"world\\\"\\n\\u0645\\u0631\\u062D\\u0628\\u0627 🚀\"},\"finish_reason\":null}]}\n\n")
            // Fast-path reasoning_content
            append("data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"Step 1\\t->\\t2\"},\"finish_reason\":null}]}\n\n")
            // Fallback path: timings object parsed via EngineTelemetry.fromJsonObject (no .toString()!)
            append("data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"!\"},\"finish_reason\":null}],\"timings\":{\"running\":true,\"backend\":\"hexagon-v81\",\"last_write_tps\":54.2,\"model_loaded\":true}}\n\n")
            // Fallback path: finish_reason != null + usage
            append("data: {\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":35,\"total_tokens\":155}}\n\n")
            append("data: [DONE]\n\n")
        }

        // Verify fast path directly handles standard delta chunks and defers complex chunks to JSONObject
        val fastLine = "{\"id\":\"cmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello \\\"world\\\"\\n\\u0645\\u0631\\u062D\\u0628\\u0627 🚀\"},\"finish_reason\":null}]}"
        val fastParsed = HarmonyApiClient.tryParseFastDeltaOnly(fastLine)
        assertNotNull("Standard delta chunk should hit zero-JSONObject fast path", fastParsed)
        assertEquals(listOf(ChatStreamEvent.ContentDelta("Hello \"world\"\nمرحبا 🚀")), fastParsed)

        // Content quoting "finish_reason":null alongside a real finish_reason:"stop" must fall back safely!
        val quotedFinishPayload = "{\"choices\":[{\"delta\":{\"content\":\"example \\\"finish_reason\\\":null\"},\"finish_reason\":\"stop\"}]}"
        assertNull("Duplicate finish_reason token must safely fall back to JSONObject", HarmonyApiClient.tryParseFastDeltaOnly(quotedFinishPayload))
        val (quotedEvents, quotedHasFinish) = HarmonyApiClient.parseSseLineWithMeta("data: $quotedFinishPayload", port = 8080)
        assertTrue(quotedHasFinish)
        assertEquals(listOf(ChatStreamEvent.ContentDelta("example \"finish_reason\":null")), quotedEvents)

        // [R1 P1] Non-choices "delta" object MUST NOT hijack fast path (must match JSONObject -> empty!)
        val metaDeltaPayload = "{\"metadata\":{\"delta\":{\"content\":\"hijack\"}},\"choices\":[]}"
        assertNull("Non-choices metadata.delta must reject fast path", HarmonyApiClient.tryParseFastDeltaOnly(metaDeltaPayload))
        assertEquals(emptyList<ChatStreamEvent>(), HarmonyApiClient.parseSseLine("data: $metaDeltaPayload", port = 8080))

        // [R1 P1] Truncated / malformed JSON tail MUST reject fast path AND be rejected by parseSseLine!
        val truncatedTail = "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"}},{\"trunc"
        assertNull("Truncated JSON tail must reject fast path", HarmonyApiClient.tryParseFastDeltaOnly(truncatedTail))
        assertEquals(emptyList<ChatStreamEvent>(), HarmonyApiClient.parseSseLine("data: $truncatedTail", port = 8080))

        // [R1 P1] Non-null token starting with "null" (e.g. nullish) MUST reject fast path so
        // JSONObject handles it identically (preserving finish_reason detection instead of dropping it!)
        val badNullSuffix = "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hi\"},\"finish_reason\":nullish}]}"
        assertNull("Non-delimited nullish must reject fast path", HarmonyApiClient.tryParseFastDeltaOnly(badNullSuffix))
        val (badNullEvents, badNullHasFinish) = HarmonyApiClient.parseSseLineWithMeta("data: $badNullSuffix", port = 8080)
        assertTrue("Fallback JSONObject preserves non-null finish_reason", badNullHasFinish)
        assertEquals(listOf(ChatStreamEvent.ContentDelta("hi")), badNullEvents)

        val doubleCommaDelta = "{\"choices\":[{\"index\":0,\"delta\":{,\"content\":\"hi\"},\"finish_reason\":null}]}"
        assertNull("Malformed leading comma in delta must reject fast path", HarmonyApiClient.tryParseFastDeltaOnly(doubleCommaDelta))
        assertEquals(emptyList<ChatStreamEvent>(), HarmonyApiClient.parseSseLine("data: $doubleCommaDelta", port = 8080))

        val secondChoiceDelta = "{\"choices\":[{},{\"delta\":{\"content\":\"second\"}}]}"
        assertNull("choices[1].delta must fall back to JSONObject (choices[0] has no delta)", HarmonyApiClient.tryParseFastDeltaOnly(secondChoiceDelta))
        assertEquals(emptyList<ChatStreamEvent>(), HarmonyApiClient.parseSseLine("data: $secondChoiceDelta", port = 8080))

        // Full Okio stream end-to-end (3-byte chunk splits)
        val source = ChunkedByteSource(ssePayload.toByteArray(Charsets.UTF_8), maxBytesPerRead = 3).buffer()
        val emitted = mutableListOf<ChatStreamEvent>()
        HarmonyApiClient.readSseStream(
            source = source,
            port = 8080,
            emitEvent = { emitted += it },
        )

        assertTrue(emitted.any { it == ChatStreamEvent.ContentDelta("Hello \"world\"\nمرحبا 🚀") })
        assertTrue(emitted.any { it == ChatStreamEvent.ReasoningDelta("Step 1\t->\t2") })
        val telEvent = emitted.filterIsInstance<ChatStreamEvent.TelemetryUpdate>().single()
        assertEquals(54.2, telEvent.telemetry.lastWriteTps, 1e-6)
        assertEquals("hexagon-v81", telEvent.telemetry.backend)
        assertTrue(telEvent.telemetry.modelLoaded)
        val usageEvent = emitted.filterIsInstance<ChatStreamEvent.UsageUpdate>().single()
        assertEquals(155, usageEvent.totalTokens)
        assertEquals(ChatStreamEvent.Done, emitted.last())

        // Direct EngineTelemetry.fromJsonObject parity with fromJson
        val rawObj = JSONObject("{\"running\":true,\"backend\":\"hexagon-v81\",\"model_loaded\":true,\"last_write_tps\":51.7,\"thermal_status\":1}")
        assertEquals(
            EngineTelemetry.fromJson(rawObj.toString(), fallbackPort = 8080),
            EngineTelemetry.fromJsonObject(rawObj, fallbackPort = 8080),
        )
    }

    // ---- 2. [D2-5 + D2-6] Streaming Telemetry Throttle & Loop-Breaker Cadence Gate ----

    @Test
    fun streamingTelemetryThrottleCapsRootUpdatesAtTwoHzAndAllowsTransitionsImmediately() {
        val throttle = StreamingTelemetryThrottle(minIntervalMs = 500L)
        val warm = EngineTelemetry(running = true, modelLoaded = true, modelProfile = "qwen4-35b", busy = true, lastWriteTps = 45.0)

        // First telemetry chunk publishes immediately
        assertTrue(throttle.shouldPublishRootTelemetry(1_000L, warm, warm.copy(lastWriteTps = 46.0)))
        // Rapid 25 Hz ticks (every 40 ms) within 500 ms window are suppressed -> 0 root recompositions!
        var allowedInBurst = 0
        for (t in 1_040L..1_480L step 40L) {
            if (throttle.shouldPublishRootTelemetry(t, warm, warm.copy(lastWriteTps = 46.0 + (t - 1_000L) * 0.01))) {
                allowedInBurst++
            }
        }
        assertEquals("Rapid steady-state telemetry within 500 ms must emit 0 root updates", 0, allowedInBurst)

        // At +500 ms (>= 2 Hz boundary), update is allowed
        assertTrue(throttle.shouldPublishRootTelemetry(1_500L, warm, warm.copy(lastWriteTps = 50.0)))
        // Critical thermal transition inside cooldown still publishes immediately!
        assertTrue(throttle.shouldPublishRootTelemetry(1_550L, warm, warm.copy(thermalStatus = 2)))

        // ActiveStreamingMessageState holds live tokPerSec without mutating cur.messages
        val live = ActiveStreamingMessageState(messageId = "a1", content = "hi", tokPerSec = 52.4)
        assertEquals(52.4, live.tokPerSec ?: 0.0, 1e-6)
    }

    @Test
    fun loopBreakerCadenceGateReducesPerTokenScansAndHonorsIntervalAndForce() {
        val gate = LoopBreakerCadenceGate(tokenStride = 6, minIntervalMs = 24L)
        var checks = 0
        // Simulate 100 tok/s burst (10 ms/tok -> 20 tokens in 200 ms)
        var now = 1_000L
        for (i in 0 until 20) {
            if (gate.shouldCheck(now)) checks++
            now += 10L
        }
        // Checked ~every 3 tokens (30 ms >= 24 ms) instead of all 20 tokens
        assertTrue("Expected <= 8 cadence checks for 20 tokens, got $checks", checks in 3..8)

        // Ultra-fast 500 tok/s burst (2 ms/tok): triggers strictly at stride = 6
        gate.reset()
        var fastChecks = 0
        for (i in 0 until 12) {
            if (gate.shouldCheck(2_000L + i * 2L)) fastChecks++
        }
        assertEquals("Fast burst must check every 6 tokens (2 checks in 12 tokens)", 2, fastChecks)

        // Force flush always checks immediately
        assertTrue(gate.shouldCheck(2_025L, force = true))
    }

    // ---- 3. [P0-1 + D2-7] Cold Engine Typing-Start Wake Policy & Reactive Readiness Await ----

    @Test
    fun coldEngineTypingWakeRespectsUserStopAndForegroundInvariants() {
        // Eligible cold typing >= 3 chars in foreground -> wakes :engine!
        assertTrue(
            HarmonyViewModel.shouldAutoWakeColdEngineOnTyping(
                isForeground = true,
                typingPrewarmEnabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false,
                engineStartOrRunning = false,
                userRequestedEngineStop = false,
                isGenerating = false,
                isImageHandoffActive = false,
                hasInstalledTrunk = true,
                draftText = "مرح",
            ),
        )
        // Explicit user Stop MUST NOT be overridden by typing!
        assertFalse(
            HarmonyViewModel.shouldAutoWakeColdEngineOnTyping(
                isForeground = true,
                typingPrewarmEnabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false,
                engineStartOrRunning = false,
                userRequestedEngineStop = true,
                isGenerating = false,
                isImageHandoffActive = false,
                hasInstalledTrunk = true,
                draftText = "Explain Hexagon v81",
            ),
        )
        // < 3 chars, background, already running, image handoff active, or no trunk -> false
        assertFalse(
            HarmonyViewModel.shouldAutoWakeColdEngineOnTyping(
                isForeground = true, typingPrewarmEnabled = true, endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false, engineStartOrRunning = false, userRequestedEngineStop = false,
                isGenerating = false, isImageHandoffActive = false, hasInstalledTrunk = true, draftText = "hi",
            ),
        )
        assertFalse(
            HarmonyViewModel.shouldAutoWakeColdEngineOnTyping(
                isForeground = false, typingPrewarmEnabled = true, endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false, engineStartOrRunning = false, userRequestedEngineStop = false,
                isGenerating = false, isImageHandoffActive = false, hasInstalledTrunk = true, draftText = "hello",
            ),
        )
        assertFalse(
            HarmonyViewModel.shouldAutoWakeColdEngineOnTyping(
                isForeground = true, typingPrewarmEnabled = true, endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false, engineStartOrRunning = false, userRequestedEngineStop = false,
                isGenerating = false, isImageHandoffActive = true, hasInstalledTrunk = true, draftText = "hello",
            ),
        )
        assertFalse(
            HarmonyViewModel.shouldAutoWakeColdEngineOnTyping(
                isForeground = true, typingPrewarmEnabled = true, endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = false, engineStartOrRunning = false, userRequestedEngineStop = false,
                isGenerating = false, isImageHandoffActive = false, hasInstalledTrunk = true,
                draftText = "hello", isLiveVoiceActive = true,
            ),
        )

        // [R1 P0] Device battery/thermal wake gate succeeds even when engine is COLD (engineRunning=false)!
        assertTrue(
            TypingStartPrefixPrewarmPolicy.isDeviceReadyForTypingWake(
                isUiForeground = true,
                isScreenInteractive = true,
                batteryPercent = 45,
                isCharging = false,
                isPowerSaveMode = false,
                thermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
            ),
        )
        // Low unplugged battery, power save, screen off, or MODERATE+ thermal must block cold wake
        assertFalse(
            TypingStartPrefixPrewarmPolicy.isDeviceReadyForTypingWake(
                isUiForeground = true, isScreenInteractive = true,
                batteryPercent = 10, isCharging = false, isPowerSaveMode = false,
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            ),
        )
        assertTrue(
            "Charging at 10% battery is permitted to warm cold engine",
            TypingStartPrefixPrewarmPolicy.isDeviceReadyForTypingWake(
                isUiForeground = true, isScreenInteractive = true,
                batteryPercent = 10, isCharging = true, isPowerSaveMode = false,
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            ),
        )
        assertFalse(
            TypingStartPrefixPrewarmPolicy.isDeviceReadyForTypingWake(
                isUiForeground = true, isScreenInteractive = true,
                batteryPercent = 80, isCharging = false, isPowerSaveMode = true,
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            ),
        )
        assertFalse(
            TypingStartPrefixPrewarmPolicy.isDeviceReadyForTypingWake(
                isUiForeground = true, isScreenInteractive = true,
                batteryPercent = 80, isCharging = false, isPowerSaveMode = false,
                thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            ),
        )
    }

    @Test
    fun awaitEngineModelReadyShortCircuitsImmediatelyOnFatalStartFailure() = runTest {
        val telemetryFlow = MutableStateFlow(EngineTelemetry(running = false, modelLoaded = false))
        val probeCalls = AtomicInteger(0)
        var aborted = false
        var readyResult: Boolean? = null

        val waiter = launch {
            readyResult = HarmonyViewModel.awaitEngineModelReady(
                telemetryFlow = telemetryFlow,
                timeoutMs = 30_000L,
                fallbackPollMs = 50L,
                shouldAbort = { aborted },
                probeHealth = {
                    val n = probeCalls.incrementAndGet()
                    if (n >= 2) aborted = true
                    null
                },
            )
        }

        advanceTimeBy(100L)
        runCurrent()
        waiter.join()

        assertEquals("Fatal start failure must short-circuit early instead of polling 30 s", false, readyResult)
        assertEquals(2, probeCalls.get())
    }

    @Test
    fun awaitEngineModelReadyWakesImmediatelyOnBroadcastWithout500MsPollBubble() = runTest {
        val telemetryFlow = MutableStateFlow(EngineTelemetry(running = false, modelLoaded = false))
        val probeCalls = AtomicInteger(0)
        var readyResult: Boolean? = null

        val waiter = launch {
            readyResult = HarmonyViewModel.awaitEngineModelReady(
                telemetryFlow = telemetryFlow,
                timeoutMs = 5_000L,
                fallbackPollMs = 50L,
                probeHealth = {
                    probeCalls.incrementAndGet()
                    null // health endpoint still warming
                },
            )
        }

        // Advance only 15 ms (well below even 50 ms fallback and 33x below old 500 ms sleep!), then fire broadcast
        advanceTimeBy(15L)
        runCurrent()
        assertNull(readyResult)

        telemetryFlow.value = EngineTelemetry(running = true, modelLoaded = true, modelProfile = "qwen4")
        runCurrent()
        waiter.join()

        assertEquals("Reactive broadcast must wake waiter immediately", true, readyResult)
        assertEquals("Should only have fired 1 initial fallback probe before broadcast woke waiter", 1, probeCalls.get())
    }

    @Test
    fun awaitEngineModelReadyFallsBackToFast50MsHealthProbeWhenBroadcastMissed() = runTest {
        val telemetryFlow = MutableStateFlow(EngineTelemetry(running = false, modelLoaded = false))
        val probeCalls = AtomicInteger(0)
        var readyResult: Boolean? = null

        val waiter = launch {
            readyResult = HarmonyViewModel.awaitEngineModelReady(
                telemetryFlow = telemetryFlow,
                timeoutMs = 5_000L,
                fallbackPollMs = 50L,
                probeHealth = {
                    val n = probeCalls.incrementAndGet()
                    if (n >= 3) EngineTelemetry(running = true, modelLoaded = true) else null
                },
            )
        }

        advanceTimeBy(100L)
        runCurrent()
        waiter.join()

        assertEquals(true, readyResult)
        assertEquals(3, probeCalls.get())
    }

    // ---- 4. [P0-2] Debounced Off-Main Typing Prewarm (Zero Per-Keystroke Compaction/SHA-256) ----

    @Test
    fun deferredTypingPrewarmSkipsSnapshotBuildAndSha256UntilDebounceExpires() = runTest {
        val testDisp = StandardTestDispatcher(testScheduler)
        val buildCalls = AtomicInteger(0)
        val dispatchCalls = AtomicInteger(0)

        val controller = TypingPrewarmController(
            scope = this,
            debounceMs = 350L,
            computeDispatcher = testDisp,
            dispatch = {
                dispatchCalls.incrementAndGet()
                PrewarmResult(httpCode = 200, status = "ok", warmedTokens = 64)
            },
        )

        // Rapid typing: 10 keystrokes spaced 50 ms apart (< 350 ms debounce)
        for (k in 1..10) {
            val draft = "Explain Hexagon v81 HVX token $k"
            controller.onDraftChangedDeferred(eligible = true, dispatcher = testDisp) {
                buildCalls.incrementAndGet()
                TypingPrewarmSnapshot(
                    port = 8080,
                    apiKey = "",
                    messages = listOf(WireChatMessage("user", "prior turn")),
                    draftText = draft,
                    reasoningEffort = "medium",
                )
            }
            advanceTimeBy(50L)
            runCurrent()
        }

        assertEquals("Rapid keystrokes must perform 0 snapshot/compaction/SHA-256 builds before pause!", 0, buildCalls.get())
        assertEquals(0, dispatchCalls.get())

        // User pauses >= 350 ms -> exactly ONE off-Main build + SHA-256 + dispatch runs!
        advanceTimeBy(360L)
        runCurrent()
        assertEquals(1, buildCalls.get())
        assertEquals(1, dispatchCalls.get())

        // Same draft re-submitted after pause -> fingerprint dedup suppresses redundant HTTP prewarm!
        controller.onDraftChangedDeferred(eligible = true, dispatcher = testDisp) {
            buildCalls.incrementAndGet()
            TypingPrewarmSnapshot(
                port = 8080,
                apiKey = "",
                messages = listOf(WireChatMessage("user", "prior turn")),
                draftText = "Explain Hexagon v81 HVX token 10",
                reasoningEffort = "medium",
            )
        }
        advanceTimeBy(360L)
        runCurrent()
        assertEquals(2, buildCalls.get())
        assertEquals("Identical fingerprint must deduplicate /api/prewarm dispatch", 1, dispatchCalls.get())
    }

    @Test
    fun deferredTypingStartPrewarmerDefersBuildAndRollsBackCooldownIfNull() = runTest {
        val testDisp = StandardTestDispatcher(testScheduler)
        var nowMs = 10_000L
        val buildCalls = AtomicInteger(0)
        val dispatchCalls = AtomicInteger(0)
        val prewarmer = TypingStartPrefixPrewarmer(
            scope = this,
            debounceMs = 400L,
            minIntervalMs = 30_000L,
            clockMs = { nowMs },
            computeDispatcher = testDisp,
            dispatch = {
                dispatchCalls.incrementAndGet()
                PrewarmResult(httpCode = 200, status = "ok", warmedTokens = 16)
            },
        )

        // Rapid typing cancels before 400 ms -> 0 builds
        prewarmer.onTypingChangedDeferred(eligible = true, dispatcher = testDisp) {
            buildCalls.incrementAndGet()
            TypingPrewarmSnapshot(8080, "", emptyList(), "hel", "medium")
        }
        advanceTimeBy(150L); nowMs += 150L; runCurrent()
        assertEquals(0, buildCalls.get())

        // Stale builder returns null -> must NOT consume 30 s cooldown!
        prewarmer.onTypingChangedDeferred(eligible = true, dispatcher = testDisp) {
            buildCalls.incrementAndGet()
            null
        }
        advanceTimeBy(450L); nowMs += 450L; runCurrent()
        assertEquals(1, buildCalls.get())
        assertEquals(0, dispatchCalls.get())
        assertEquals("Null deferred snapshot must roll back cooldown", 0L, prewarmer.remainingCooldownMs(nowMs))

        // Valid snapshot fires once and arms 30 s cooldown
        prewarmer.onTypingChangedDeferred(eligible = true, dispatcher = testDisp) {
            buildCalls.incrementAndGet()
            TypingPrewarmSnapshot(8080, "", listOf(WireChatMessage("system", "You are Harmony")), "hello", "medium")
        }
        advanceTimeBy(450L); nowMs += 450L; runCurrent()
        assertEquals(2, buildCalls.get())
        assertEquals(1, dispatchCalls.get())
        assertTrue(prewarmer.remainingCooldownMs(nowMs) > 25_000L)
    }

    // ---- 5. [P0-3] Live-Streaming Markdown Split Identity & Zero-Leak Wiring ----

    @Test
    fun incrementalMarkdownSplitMatchesFullParseAndPreservesStableWrapperIdentity() {
        val doc = """
            # Title

            Paragraph one with **bold** and `code`.

            ```kotlin
            val x = 42
            ```

            Live tail paragraph growing word by word with العربية
        """.trimIndent()

        val parser = IncrementalMarkdownParser()
        var firstStableWrapper: Any? = null
        var wrapperReusedCount = 0

        for (end in 1..doc.length) {
            val prefix = doc.substring(0, end)
            val split = parser.parseIncrementalSplit(prefix)
            val combined = split.stableBlocks.items + split.tailBlocks.items
            assertEquals("Split blocks must match MarkdownParser.parse at len=$end", MarkdownParser.parse(prefix), combined)
            assertEquals(combined.size, split.totalCount)

            if (split.stableBlocks.items.size == 3) {
                assertTrue(split.stableBlocks.items[2] is MdBlock.CodeBlock)
                if (firstStableWrapper == null) {
                    firstStableWrapper = split.stableBlocks
                } else {
                    assertSame(
                        "StableMdBlockList wrapper MUST stay === identical while tail paragraph grows (len=$end)",
                        firstStableWrapper,
                        split.stableBlocks,
                    )
                    wrapperReusedCount++
                }
            }
        }
        assertTrue("Expected >= 20 O(1) stable-wrapper reuses while tail grew, got $wrapperReusedCount", wrapperReusedCount >= 20)
    }

    // ---- 6. [P1-5 + P2-7 + D2-8] ADPF Frame Sample Helper, Profiles, CacheWindow & OkHttp Reuse ----

    @Test
    fun adpfUiFrameMetricsSampleSplitsCpuAndGpuAndRejectsInvalidOrOutlierDurations() {
        assertNull(AdpfWorkDurationController.buildUiFrameMetricsWorkDurationSample(0L))
        assertNull(AdpfWorkDurationController.buildUiFrameMetricsWorkDurationSample(-5_000L))
        // >250 ms outlier pause dropped cleanly
        assertNull(AdpfWorkDurationController.buildUiFrameMetricsWorkDurationSample(300_000_000L))

        val valid = AdpfWorkDurationController.buildUiFrameMetricsWorkDurationSample(
            totalDurationNs = 8_500_000L,
            gpuDurationNs = 2_100_000L,
            workPeriodStartNs = 100_000_000L,
        )
        assertNotNull(valid)
        assertEquals(8_500_000L, valid!!.actualTotalDurationNs)
        assertEquals(6_400_000L, valid.actualCpuDurationNs)
        assertEquals(2_100_000L, valid.actualGpuDurationNs)
        assertEquals(100_000_000L, valid.workPeriodStartTimestampNs)
        assertTrue(valid.isValid)

        // GPU duration exceeding total clamps cleanly without negative CPU duration
        val gpuHeavy = AdpfWorkDurationController.buildUiFrameMetricsWorkDurationSample(
            totalDurationNs = 5_000_000L,
            gpuDurationNs = 7_000_000L,
        )
        assertNotNull(gpuHeavy)
        assertEquals(0L, gpuHeavy!!.actualCpuDurationNs)
        assertEquals(5_000_000L, gpuHeavy.actualGpuDurationNs)
        assertTrue(gpuHeavy.isValid)
    }

    @Test
    fun sourceWiringInvariantsHoldForProfilesCacheWindowAdpfOkHttpAndStreamingIsolation() {
        // [D2-5] Zero updateAssistantMessage calls inside TelemetryUpdate + direct fromJsonObject
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val firstTelemetryBranch = vmSrc.substringAfter("is ChatStreamEvent.TelemetryUpdate -> {")
            .substringBefore("is ChatStreamEvent.UsageUpdate -> {")
        assertFalse(
            "Streaming TelemetryUpdate must NEVER call updateAssistantMessage (clones cur.messages at 12.5-25 Hz!)",
            firstTelemetryBranch.contains("updateAssistantMessage("),
        )
        assertTrue(firstTelemetryBranch.contains("telemetryThrottle.shouldPublishRootTelemetry("))
        assertTrue(firstTelemetryBranch.contains("liveTokPerSecRef.set("))
        assertFalse("sendMessageInternal must not sleep in legacy delay(500L) reload poll", vmSrc.contains("delay(500L)"))
        assertTrue(vmSrc.contains("awaitEngineModelReady("))
        assertTrue(vmSrc.contains("onDraftChangedDeferred("))
        assertTrue(vmSrc.contains("onTypingChangedDeferred("))
        // [R1 P0] Cold wake must use dedicated isDeviceBatteryThermalReadyForColdWakeIo() without requiring engineRunning!
        assertTrue(vmSrc.contains("isDeviceBatteryThermalReadyForColdWakeIo()"))
        // [R1 P2-A/C] stopEngine clears modelLoaded=false, post-tool Done runs forced contentLoopGate check
        val stopSection = vmSrc.substringAfter("fun stopEngine() {")
            .substringBefore("fun refreshLocalModels()")
        assertTrue("stopEngine must clear modelLoaded = false", stopSection.contains("modelLoaded = false"))
        val postToolDone = vmSrc.substringAfter("val tail2 = thinkTracker.flushTail(now2)")
            .substringBefore("roundContent = coalescer.currentContentString()")
        assertTrue("Post-tool Done must run final forced loop-breaker check", postToolDone.contains("contentLoopGate.shouldCheck(now2, force = true)"))

        // [P0-4] Okio BufferedSource & direct EngineTelemetry.fromJsonObject
        val apiSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/HarmonyApiClient.kt").readText()
        assertTrue(apiSrc.contains("readSseStream(\n                        source = body.source(),"))
        assertTrue(apiSrc.contains("EngineTelemetry.fromJsonObject(timings, fallbackPort = port)"))
        assertFalse("Must not re-serialize timings.toString() for re-parsing", apiSrc.contains("EngineTelemetry.fromJson(timings.toString()"))

        // [P0-3] Streaming Markdown gates completed cache/produceState & extracts MdCodeBlock
        val mdSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/MarkdownMessage.kt").readText()
        assertTrue(mdSrc.contains("val completedLookupKey = if (isStreaming) \"\" else committed"))
        assertTrue(mdSrc.contains("private fun MdCodeBlock("))
        assertTrue(mdSrc.contains("private fun StableMarkdownBlocksSection("))

        // [P2-7 + D2-8] ChatScreen CacheWindow + real FrameMetrics ADPF (ZERO 120 Hz withFrameNanos loop!)
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("LazyLayoutCacheWindow(ahead = 240.dp, behind = 160.dp)"))
        assertTrue(chatSrc.contains("rememberLazyListState(cacheWindow = chatCacheWindow)"))
        assertTrue(chatSrc.contains("OnFrameMetricsAvailableListener"))
        assertTrue(chatSrc.contains("AdpfWorkDurationController.shared.reportUiFrameMetricsAsync("))
        assertFalse("ChatScreen must NOT spin a 120 Hz withFrameNanos loop during generation", chatSrc.contains("withFrameNanos"))
        assertTrue(chatSrc.contains("liveStream?.tokPerSec ?: msg.tokPerSec"))

        // [D2-8 + R1 P2-A] HarmonyEngineService reuses sharedBaseOkHttpClient & broadcasts explicit model_loaded
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(svcSrc.contains("HarmonyApiClient.sharedBaseOkHttpClient.newBuilder()"))
        assertFalse("HarmonyEngineService must not allocate standalone OkHttpClient.Builder()", svcSrc.contains("OkHttpClient.Builder()"))
        assertTrue("broadcastState must emit explicit model_loaded boolean", svcSrc.contains("put(\"model_loaded\", modelLoaded)"))

        // [P1-5] Baseline Profile covers $** Kotlin/Compose lambdas; R8 Startup Profile requires exact class descriptors (no wildcards)
        val baselineProf = resolveAppFile("src/main/baseline-prof.txt").readText()
        val startupProf = resolveAppFile("src/main/baselineProfiles/startup-prof.txt").readText()
        val requiredBaselineRules = listOf(
            "Lcom/harmony/qwen4/MainActivity\$**;",
            "Lcom/harmony/qwen4/ui/ChatScreenKt\$**;",
            "Lcom/harmony/qwen4/ui/HarmonyViewModel\$**;",
            "Lcom/harmony/qwen4/ui/MarkdownMessageKt\$**;",
            "Lcom/harmony/qwen4/ui/ActiveStreamingMessageState;",
            "Lcom/harmony/qwen4/ui/ChatFeedItem\$**;",
            "Lcom/harmony/qwen4/engine/AdpfWorkDurationController;",
            "Lcom/harmony/qwen4/arabic/TashkeelKitabEngine;",
        )
        for (rule in requiredBaselineRules) {
            assertTrue("baseline-prof.txt missing $rule", baselineProf.contains(rule))
        }
        val requiredStartupClasses = listOf(
            "Lcom/harmony/qwen4/MainActivity;",
            "Lcom/harmony/qwen4/ui/ChatScreenKt;",
            "Lcom/harmony/qwen4/ui/HarmonyViewModel;",
            "Lcom/harmony/qwen4/ui/MarkdownMessageKt;",
            "Lcom/harmony/qwen4/ui/ActiveStreamingMessageState;",
            "Lcom/harmony/qwen4/ui/ChatFeedItem;",
            "Lcom/harmony/qwen4/engine/AdpfWorkDurationController;",
            "Lcom/harmony/qwen4/arabic/TashkeelKitabEngine;",
        )
        for (cls in requiredStartupClasses) {
            assertTrue("startup-prof.txt missing $cls", startupProf.contains(cls))
        }
        val startupRuleLines = startupProf.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
        for (line in startupRuleLines) {
            assertFalse("startup-prof.txt must not contain R8-incompatible wildcard '*': $line", line.contains("*"))
        }
    }
}
