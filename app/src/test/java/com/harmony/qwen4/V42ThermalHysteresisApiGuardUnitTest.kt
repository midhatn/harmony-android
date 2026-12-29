// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import android.provider.Settings
import com.harmony.qwen4.data.LocalApiRequestGuard
import com.harmony.qwen4.data.LocalApiServerConfig
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.engine.BackgroundFreezeDetector
import com.harmony.qwen4.engine.HtpLifecycleGuardController
import com.harmony.qwen4.engine.HtpTeardownHooks
import com.harmony.qwen4.engine.HtpTeardownStep
import com.harmony.qwen4.engine.HtpTeardownTrigger
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.NpuTenant
import com.harmony.qwen4.engine.SerenoPacingTier
import com.harmony.qwen4.engine.SerenoThermalPacingController
import com.harmony.qwen4.engine.SustainedHeadroomGuard
import com.harmony.qwen4.mcp.HarmonyMcpToolHost
import com.harmony.qwen4.mcp.McpContentBlock
import com.harmony.qwen4.mcp.McpLocalHttpServer
import com.harmony.qwen4.mcp.McpLocalServerHandler
import com.harmony.qwen4.mcp.McpToolCallResult
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Pure-JVM unit and live loopback TCP integration tests for v4.2 clean-room `[B4]` & `[B3]`:
 * - `[B4]` HyperOS / Android 16 sustained-headroom thermal hysteresis (`>= 1.0` held `>= 20 s`
 *   across `>= 3` readings + re-arm hysteresis + immediate OS `CRITICAL` escalation) wired into
 *   [SerenoThermalPacingController] and [HtpLifecycleGuardController].
 * - `[B4]` Silent OEM background FGS freeze detector ([BackgroundFreezeDetector]) wired into
 *   [HarmonyStreamKeepAliveService] with strictly Play-safe `Settings.ACTION_APPLICATION_DETAILS_SETTINGS`
 *   routing (`+0` permissions).
 * - `[B3]` Local API pre-body auth (`Authorization: Bearer` + `X-Api-Key`), strict `Origin: null`
 *   and DNS-rebinding `Host` defense, live TCP client-disconnect EOF cancellation, and Ollama
 *   `GET /api/tags` + `POST /api/chat` (NDJSON streaming + non-streaming + model fallback).
 */
class V42ThermalHysteresisApiGuardUnitTest {

    @Before
    fun setUp() {
        NdGuardNpuLease.shared.resetForTest()
        SerenoThermalPacingController.shared.resetForTest()
        HarmonyStreamKeepAliveService.backgroundFreezeDetector.resetForTest()
    }

    @After
    fun tearDown() {
        NdGuardNpuLease.shared.resetForTest()
        SerenoThermalPacingController.shared.resetForTest()
        HarmonyStreamKeepAliveService.backgroundFreezeDetector.resetForTest()
    }

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("app", relativePath))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    // =========================================================================
    // [B4] Sustained-Headroom Thermal Hysteresis Guard
    // =========================================================================

    @Test
    fun sustainedHeadroomGuardDebouncesTransientSpikesLatchesAt20s3ReadingsAndEnforcesRearmHysteresis() {
        var nowMs = 10_000L
        val guard = SustainedHeadroomGuard(clockMs = { nowMs })

        // 1. Single HyperOS cold-start spike (1.05f, OS NONE) -> suppressed, NOT critical
        val s1 = guard.recordSample(headroom30s = 1.05f, thermalStatus = PowerManager.THERMAL_STATUS_NONE)
        assertFalse(s1.sustainedCritical)
        assertTrue(s1.transientSpikeSuppressed)
        assertEquals(1, s1.consecutiveHighReadings)
        assertEquals(0L, s1.highStreakDurationMs)

        // 2. Two readings spanning 25 s (count=2 < 3) -> still NOT latched
        nowMs += 25_000L
        val s2 = guard.recordSample(headroom30s = 1.02f, thermalStatus = PowerManager.THERMAL_STATUS_LIGHT)
        assertFalse("Only 2 readings must NOT latch sustained cutoff", s2.sustainedCritical)
        assertTrue(s2.transientSpikeSuppressed)
        assertEquals(2, s2.consecutiveHighReadings)

        // 3. Single cool drop resets streak completely
        nowMs += 1_000L
        val cool = guard.recordSample(headroom30s = 0.72f, thermalStatus = PowerManager.THERMAL_STATUS_NONE)
        assertFalse(cool.sustainedCritical)
        assertFalse(cool.transientSpikeSuppressed)
        assertEquals(0, cool.consecutiveHighReadings)
        assertEquals(0L, cool.highStreakDurationMs)

        // 4. Three readings spanning only 19_999 ms (< 20_000 ms) -> still NOT latched
        nowMs += 1_000L
        guard.recordSample(headroom30s = 1.00f, thermalStatus = PowerManager.THERMAL_STATUS_MODERATE)
        nowMs += 10_000L
        guard.recordSample(headroom30s = 1.01f, thermalStatus = PowerManager.THERMAL_STATUS_MODERATE)
        nowMs += 9_999L
        val justShort = guard.recordSample(headroom30s = 1.03f, thermalStatus = PowerManager.THERMAL_STATUS_MODERATE)
        assertFalse("19_999 ms must NOT latch 20 s sustained cutoff", justShort.sustainedCritical)
        assertTrue(justShort.transientSpikeSuppressed)
        assertEquals(3, justShort.consecutiveHighReadings)

        // 5. +1 ms (20_000 ms, count=4 >= 3) -> LATCHES sustained critical!
        nowMs += 1L
        val latched = guard.recordSample(headroom30s = 1.04f, thermalStatus = PowerManager.THERMAL_STATUS_MODERATE)
        assertTrue(latched.sustainedCritical)
        assertFalse(latched.transientSpikeSuppressed)
        assertFalse(latched.latchedByOsCritical)
        assertTrue(latched.rearmPending)
        assertEquals(20_000L, latched.highStreakDurationMs)

        // 6. Re-arm hysteresis: dropping to 0.95f (>= 0.92f re-arm threshold) still refuses start!
        nowMs += 5_000L
        val stillWarmGate = guard.evaluateStartOrRefuse(
            headroom30s = 0.95f,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
        )
        assertFalse("0.95f is inside re-arm hysteresis band [0.92..1.00) and must refuse start", stillWarmGate.allowed)
        assertEquals("thermal_rearm_hysteresis_cooldown", stillWarmGate.reason)
        assertTrue(stillWarmGate.state.sustainedCritical)

        // 6b. Rate-limited Float.NaN / null headroom or status-only MODERATE callback MUST NOT defeat re-arm hysteresis!
        nowMs += 2_000L
        val nanAfterLatch = guard.evaluateStartOrRefuse(
            headroom30s = Float.NaN,
            thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
        )
        assertFalse("Rate-limited NaN headroom MUST NOT unlatch sustained-headroom cooldown", nanAfterLatch.allowed)
        assertTrue(nanAfterLatch.state.sustainedCritical)

        nowMs += 2_000L
        val nullAfterLatch = guard.evaluateStartOrRefuse(
            headroom30s = null,
            thermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
        )
        assertFalse("Null headroom MUST NOT unlatch sustained-headroom cooldown", nullAfterLatch.allowed)
        assertTrue(nullAfterLatch.state.sustainedCritical)

        nowMs += 2_000L
        val statusOnlyAfterLatch = guard.recordThermalStatusOnly(PowerManager.THERMAL_STATUS_MODERATE, nowMs)
        assertTrue("Status-only MODERATE callback MUST NOT unlatch sustained-headroom cooldown", statusOnlyAfterLatch.sustainedCritical)

        // 7. Cooling strictly below 0.92f (e.g. 0.90f) with status < SEVERE clears latch and allows start!
        nowMs += 5_000L
        val cooledGate = guard.evaluateStartOrRefuse(
            headroom30s = 0.90f,
            thermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
        )
        assertTrue("0.90f < 0.92f must re-arm guard cleanly", cooledGate.allowed)
        assertEquals("nominal", cooledGate.reason)
        assertFalse(cooledGate.state.sustainedCritical)
        assertFalse(cooledGate.state.rearmPending)
    }

    @Test
    fun sustainedHeadroomGuardEscalatesImmediatelyOnOsCriticalAndResetsStreakOnNan() {
        var nowMs = 5_000L
        val guard = SustainedHeadroomGuard(clockMs = { nowMs })

        // High reading followed by NaN resets streak cleanly
        guard.recordSample(1.10f, PowerManager.THERMAL_STATUS_NONE)
        nowMs += 10_000L
        val afterNan = guard.recordSample(Float.NaN, PowerManager.THERMAL_STATUS_NONE)
        assertNull(afterNan.lastHeadroom)
        assertEquals(0, afterNan.consecutiveHighReadings)
        assertFalse(afterNan.sustainedCritical)

        // OS THERMAL_STATUS_CRITICAL latches immediately (0 ms delay) and refuses start
        val critGate = guard.evaluateStartOrRefuse(
            headroom30s = null,
            thermalStatus = PowerManager.THERMAL_STATUS_CRITICAL,
        )
        assertFalse(critGate.allowed)
        assertEquals("thermal_critical_os", critGate.reason)
        assertTrue(critGate.state.sustainedCritical)
        assertTrue(critGate.state.latchedByOsCritical)

        // While status remains SEVERE, latch does not clear even with null headroom
        nowMs += 5_000L
        val severeGate = guard.evaluateStartOrRefuse(
            headroom30s = 0.50f,
            thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
        )
        assertFalse(severeGate.allowed)

        // Explicit rearm() clears immediately
        guard.rearm()
        assertFalse(guard.snapshot().sustainedCritical)
        assertTrue(guard.evaluateStartOrRefuse(0.40f, PowerManager.THERMAL_STATUS_NONE).allowed)
    }

    @Test
    fun serenoAndHtpLifecycleGuardWireSustainedHeadroomHysteresisLive() {
        var nowMs = 1_000L
        val sereno = SerenoThermalPacingController(clockMs = { nowMs })
        val baseSnap = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = 1.05f,
            severeHeadroomThreshold = 1.0f,
            moderateHeadroomThreshold = 0.85f,
            batteryPercent = 80,
            isCharging = false,
            cpuHeadroomPct = 70f,
            gpuHeadroomPct = 70f,
        )

        // 1. SERENO: transient single spike steps to THERMAL_STEP_DOWN (not premature CRITICAL_DEFER)
        val d1 = sereno.evaluate(baseSnap, nowMs = nowMs)
        assertEquals(SerenoPacingTier.THERMAL_STEP_DOWN, d1.tier)
        assertTrue(d1.sustainedHeadroomDebounced)
        assertEquals("thermal_headroom_transient_spike", d1.reason)

        nowMs += 10_000L
        val d2 = sereno.evaluate(baseSnap, nowMs = nowMs)
        assertEquals(SerenoPacingTier.THERMAL_STEP_DOWN, d2.tier)
        assertTrue(d2.sustainedHeadroomDebounced)

        // 3rd reading at +20 s -> escalates cleanly to CRITICAL_DEFER
        nowMs += 10_000L
        val d3 = sereno.evaluate(baseSnap, nowMs = nowMs)
        assertEquals(SerenoPacingTier.CRITICAL_DEFER, d3.tier)
        assertFalse(d3.sustainedHeadroomDebounced)
        assertEquals("thermal_headroom_sustained", d3.reason)

        // OS SEVERE still escalates immediately even on a fresh controller
        val freshSereno = SerenoThermalPacingController(clockMs = { nowMs })
        val dOsSevere = freshSereno.evaluate(
            baseSnap.copy(thermalStatus = PowerManager.THERMAL_STATUS_SEVERE, thermalHeadroom30s = 0.50f),
            nowMs = nowMs,
        )
        assertEquals(SerenoPacingTier.CRITICAL_DEFER, dOsSevere.tier)
        assertEquals("thermal_severe", dOsSevere.reason)

        // 2. HtpLifecycleGuardController: debounces transient spikes, tears down CDSP on sustained >= 20s / 3 readings
        var htpNowMs = 20_000L
        val lease = NdGuardNpuLease(clockMs = { htpNowMs })
        assertTrue(lease.tryAcquire(NpuTenant.LLM_ENGINE).granted)
        val stepsLog = mutableListOf<String>()
        val htpCtrl = HtpLifecycleGuardController(
            hooks = object : HtpTeardownHooks {
                override fun onHtpIfaceStop(trigger: HtpTeardownTrigger) { stepsLog += "stop:${trigger.wire}" }
                override fun onFastRpcMunmap(trigger: HtpTeardownTrigger) { stepsLog += "munmap:${trigger.wire}" }
                override fun onRpcMemFree(trigger: HtpTeardownTrigger) { stepsLog += "free:${trigger.wire}" }
            },
            npuLease = lease,
            clockMs = { htpNowMs },
        )
        htpCtrl.markSessionActive()

        val r1 = htpCtrl.onHeadroomSampled(1.04f, PowerManager.THERMAL_STATUS_LIGHT)
        assertFalse(r1.executed)
        assertEquals("transient_headroom_spike_debounced", r1.skippedReason)
        assertTrue("Transient spike must NOT revoke active NPU lease", lease.isOwnedBy(NpuTenant.LLM_ENGINE))

        // Interleaved OS thermal status transitions (LIGHT -> MODERATE) during warming MUST NOT wipe the streak!
        htpNowMs += 5_000L
        val osWarm = htpCtrl.onThermalStatusChanged(PowerManager.THERMAL_STATUS_MODERATE)
        assertFalse(osWarm.executed)
        assertEquals(1, htpCtrl.sustainedHeadroomState().consecutiveHighReadings)

        htpNowMs += 5_000L
        val r2 = htpCtrl.onHeadroomSampled(1.05f, PowerManager.THERMAL_STATUS_MODERATE)
        assertFalse(r2.executed)
        assertEquals(2, htpCtrl.sustainedHeadroomState().consecutiveHighReadings)
        assertTrue(stepsLog.isEmpty())

        // Another interleaved status callback before reading #3 still preserves streak
        htpNowMs += 5_000L
        assertFalse(htpCtrl.onThermalStatusChanged(PowerManager.THERMAL_STATUS_MODERATE).executed)
        assertEquals(2, htpCtrl.sustainedHeadroomState().consecutiveHighReadings)

        htpNowMs += 5_000L
        val r3 = htpCtrl.onHeadroomSampled(1.06f, PowerManager.THERMAL_STATUS_MODERATE)
        assertTrue("3rd consecutive reading at 20 s MUST execute ordered CDSP teardown despite interleaved OS callbacks", r3.executed)
        assertEquals(HtpTeardownTrigger.THERMAL_SUSTAINED_HEADROOM, r3.trigger)
        assertEquals(
            listOf(
                HtpTeardownStep.LEASE_REVOKED,
                HtpTeardownStep.HTP_IFACE_STOP,
                HtpTeardownStep.FASTRPC_MUNMAP,
                HtpTeardownStep.RPCMEM_FREE,
            ),
            r3.steps,
        )
        assertTrue("NPU lease must be revoked after sustained thermal teardown", lease.isIdle())

        // Interleaved OS status callback & NaN headroom after sustained latch MUST NOT bypass re-arm cooldown!
        htpNowMs += 2_000L
        assertFalse(htpCtrl.onThermalStatusChanged(PowerManager.THERMAL_STATUS_MODERATE).executed)
        assertFalse(htpCtrl.canStartEngineForThermal(Float.NaN, PowerManager.THERMAL_STATUS_MODERATE).allowed)
        assertFalse(htpCtrl.canStartEngineForThermal(0.95f, PowerManager.THERMAL_STATUS_MODERATE).allowed)
        htpNowMs += 5_000L
        assertTrue(htpCtrl.canStartEngineForThermal(0.85f, PowerManager.THERMAL_STATUS_LIGHT).allowed)
    }

    // =========================================================================
    // [B4] Silent Background FGS Freeze Detector & Play-Safe Settings Intent
    // =========================================================================

    @Test
    fun backgroundFreezeDetectorFlagsSilentOemFreezeAndUsesZeroPermAppDetailsIntentOnly() {
        // 1. Pure threshold predicate boundaries
        assertFalse(BackgroundFreezeDetector.isLikelyBackgroundFrozen(awayMs = 19_999L, piecesWhileAway = 0L, stillRunning = true))
        assertFalse(BackgroundFreezeDetector.isLikelyBackgroundFrozen(awayMs = 25_000L, piecesWhileAway = 3L, stillRunning = true))
        assertFalse(BackgroundFreezeDetector.isLikelyBackgroundFrozen(awayMs = 25_000L, piecesWhileAway = 0L, stillRunning = false))
        assertTrue(BackgroundFreezeDetector.isLikelyBackgroundFrozen(awayMs = 20_000L, piecesWhileAway = 2L, stillRunning = true))
        assertTrue(BackgroundFreezeDetector.isLikelyBackgroundFrozen(awayMs = 60_000L, piecesWhileAway = 0L, stillRunning = true))

        // 2. Stateful tracker: active stream silently frozen in background for 25 s with only 1 piece
        var nowMs = 1_000L
        val detector = BackgroundFreezeDetector(clockMs = { nowMs })
        detector.onStreamStarted(nowMs)
        detector.onUiBackgrounded(nowMs)
        nowMs += 5_000L
        detector.onStreamPiece(1L)
        nowMs += 20_000L // total 25 s away, 1 piece, still running -> frozen!
        val frozenEn = detector.onUiForegrounded(isArabic = false, nowMs = nowMs)
        assertTrue(frozenEn.likelyFrozen)
        assertEquals(25_000L, frozenEn.awayDurationMs)
        assertEquals(1L, frozenEn.piecesWhileAway)
        assertTrue(frozenEn.streamStillRunning)
        assertTrue(frozenEn.guidanceMessage.contains("Unrestricted", ignoreCase = true))

        // 3. Healthy background stream (5 pieces over 30 s) -> NOT frozen
        detector.onUiBackgrounded(nowMs)
        nowMs += 30_000L
        detector.onStreamPiece(5L)
        val healthy = detector.onUiForegrounded(isArabic = true, nowMs = nowMs)
        assertFalse(healthy.likelyFrozen)
        assertEquals("", healthy.guidanceMessage)

        // 4. Arabic localized freeze guidance
        detector.onUiBackgrounded(nowMs)
        nowMs += 22_000L
        val frozenAr = detector.onUiForegrounded(isArabic = true, nowMs = nowMs)
        assertTrue(frozenAr.likelyFrozen)
        assertTrue(frozenAr.guidanceMessage.contains("البطارية"))

        // 5. Completed stream -> NOT frozen on foreground return
        detector.onUiBackgrounded(nowMs)
        detector.onStreamEnded()
        nowMs += 30_000L
        assertFalse(detector.onUiForegrounded(isArabic = false, nowMs = nowMs).likelyFrozen)

        // 6. Strict Play compliance source & constant check: standard ACTION_APPLICATION_DETAILS_SETTINGS only!
        assertEquals("android.settings.APPLICATION_DETAILS_SETTINGS", Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        val forbiddenBatteryPerm = "REQUEST_IGNORE_BATTERY_" + "OPTIMIZATIONS"
        val forbiddenBatteryAction = "ACTION_" + forbiddenBatteryPerm
        val guardSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/SustainedHeadroomThermalGuard.kt").readText()
        val keepAliveSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyStreamKeepAliveService.kt").readText()
        val manifestSrc = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertTrue(guardSrc.contains("Settings.ACTION_APPLICATION_DETAILS_SETTINGS"))
        assertFalse("Must NEVER invoke $forbiddenBatteryAction", guardSrc.contains(forbiddenBatteryAction))
        assertFalse("Must NEVER invoke $forbiddenBatteryAction", keepAliveSrc.contains(forbiddenBatteryAction))
        assertFalse("Main source must NOT reference $forbiddenBatteryPerm", guardSrc.contains(forbiddenBatteryPerm))
        assertFalse("Main source must NOT reference $forbiddenBatteryPerm", keepAliveSrc.contains(forbiddenBatteryPerm))
        assertFalse("Manifest must NEVER add $forbiddenBatteryPerm", manifestSrc.contains(forbiddenBatteryPerm))
    }

    // =========================================================================
    // [B3] Local API Pre-Body Auth, Origin/Host Guard, Client-Disconnect Cancel,
    //      & Ollama /api/tags + /api/chat Compatibility
    // =========================================================================

    private fun stubOllamaHost(
        activeModel: String = "harmony-qwen4-26b-a4b-q4",
        onChat: suspend (prompt: String, systemPrompt: String?, reasoningEffort: String?, maxTokens: Int?) -> McpToolCallResult = { p, _, _, _ ->
            McpToolCallResult(listOf(McpContentBlock.Text("Echo: $p")), isError = false)
        },
    ): HarmonyMcpToolHost = object : HarmonyMcpToolHost {
        override suspend fun harmonyChat(
            prompt: String,
            systemPrompt: String?,
            reasoningEffort: String?,
            maxTokens: Int?,
        ): McpToolCallResult = onChat(prompt, systemPrompt, reasoningEffort, maxTokens)

        override suspend fun harmonyOcrArabic(imageBase64: String, autoOrient: Boolean) =
            McpToolCallResult(listOf(McpContentBlock.Text("ok")), isError = false)

        override suspend fun harmonyGenerateImage(prompt: String, aspectRatio: String?, qualityMode: String?) =
            McpToolCallResult(listOf(McpContentBlock.Text("ok")), isError = false)

        override suspend fun harmonyStatus(): McpToolCallResult {
            val statusJson = JSONObject()
                .put("status", "ready")
                .put("model", activeModel)
                .toString()
            return McpToolCallResult(
                content = listOf(McpContentBlock.Text(statusJson)),
                isError = false,
                structuredContentJson = statusJson,
            )
        }
    }

    @Test
    fun localApiRequestGuardVerifiesBearerAndXApiKeyAndBlocksOriginNullAndDnsRebinding() {
        val tok = LocalApiServerConfig.generateBearerToken256()

        // Constant-time credential verification accepts BOTH Bearer and X-Api-Key
        assertTrue(LocalApiRequestGuard.verifyApiCredential("Bearer $tok", null, tok))
        assertTrue(LocalApiRequestGuard.verifyApiCredential("bearer $tok", null, tok))
        assertTrue(LocalApiRequestGuard.verifyApiCredential(null, tok, tok))
        assertFalse(LocalApiRequestGuard.verifyApiCredential("Bearer wrong_key", null, tok))
        assertFalse(LocalApiRequestGuard.verifyApiCredential(null, "wrong_key", tok))
        assertFalse(LocalApiRequestGuard.verifyApiCredential("Basic $tok", null, tok))
        assertFalse(LocalApiRequestGuard.verifyApiCredential(null, "$tok extra", tok))

        // Loopback Host header validation
        assertTrue(LocalApiRequestGuard.isLoopbackHostHeader("127.0.0.1"))
        assertTrue(LocalApiRequestGuard.isLoopbackHostHeader("127.0.0.1:8081"))
        assertTrue(LocalApiRequestGuard.isLoopbackHostHeader("localhost:11434"))
        assertTrue(LocalApiRequestGuard.isLoopbackHostHeader("[::1]:8081"))
        assertFalse(LocalApiRequestGuard.isLoopbackHostHeader(""))
        assertFalse(LocalApiRequestGuard.isLoopbackHostHeader("evil.rebind.example:8081"))
        assertFalse(LocalApiRequestGuard.isLoopbackHostHeader("127.0.0.1.evil.example:8081"))
        val lanHost = listOf(192, 168, 1, 50).joinToString(".") + ":8081"
        assertFalse(LocalApiRequestGuard.isLoopbackHostHeader(lanHost))
        assertFalse(LocalApiRequestGuard.isLoopbackHostHeader("127.0.0.1:99999"))
        assertFalse(LocalApiRequestGuard.isLoopbackHostHeader("user@127.0.0.1:8081"))

        // Pre-body browser guard: Origin: null always 403; unauthenticated browser Origin on loopback 403
        val nullOriginRej = LocalApiRequestGuard.evaluatePreBodyBrowserGuard(
            hostHeader = "127.0.0.1:8081",
            originHeader = "null",
            isAuthenticated = true,
        )
        assertNotNull(nullOriginRej)
        assertEquals(403, nullOriginRej!!.statusCode)

        val unauthBrowserOriginRej = LocalApiRequestGuard.evaluatePreBodyBrowserGuard(
            hostHeader = "127.0.0.1:8081",
            originHeader = "http://127.0.0.1:5173",
            isAuthenticated = false,
        )
        assertNotNull(unauthBrowserOriginRej)
        assertEquals(403, unauthBrowserOriginRej!!.statusCode)

        // Authenticated loopback browser Origin OR CLI without Origin -> allowed
        assertNull(
            LocalApiRequestGuard.evaluatePreBodyBrowserGuard(
                hostHeader = "127.0.0.1:8081",
                originHeader = "http://127.0.0.1:5173",
                isAuthenticated = true,
            ),
        )
        assertNull(
            LocalApiRequestGuard.evaluatePreBodyBrowserGuard(
                hostHeader = "127.0.0.1:8081",
                originHeader = null,
                isAuthenticated = false,
            ),
        )
    }

    @Test
    fun preBodyAuthRejectsOversizedUnauthorizedRequestBeforeReadingBodyAndSupportsXApiKey() {
        val secret = "hrm_" + "a1b2c3d4".repeat(8)
        val handler = McpLocalServerHandler(
            host = stubOllamaHost(),
            bearerTokenProvider = { secret },
            requireAuthProvider = { true },
            lanExposureProvider = { false },
        )
        val server = McpLocalHttpServer(handler)
        val port = server.start(bindHost = "127.0.0.1", port = 0)
        try {
            // 1. Send headers claiming a 100 MB body WITHOUT sending a single body byte and WITHOUT auth.
            // Pre-body auth MUST immediately reply 401 without waiting for body or returning 413!
            val unauthResp = Socket("127.0.0.1", port).use { sock ->
                sock.soTimeout = 3_000
                val req = buildString {
                    append("POST /api/chat HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: 104857600\r\n")
                    append("\r\n")
                }
                sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                sock.getOutputStream().flush()
                sock.getInputStream().readBytes().toString(Charsets.UTF_8)
            }
            assertTrue("Expected immediate 401 pre-body rejection, got: $unauthResp", unauthResp.startsWith("HTTP/1.1 401"))
            assertTrue("preAuthRejectedCount should increment", server.preAuthRejectedCount >= 1L)

            // 2. Duplicate X-Api-Key header rejected 400 pre-body
            val dupKeyErr = handler.validateRequestPreBody(
                method = "GET",
                path = "/api/tags",
                headers = linkedMapOf(
                    "Host" to "127.0.0.1:$port",
                    "X-Api-Key" to secret,
                    "x-api-key" to "other",
                ),
            )
            assertNotNull(dupKeyErr)
            assertEquals(400, dupKeyErr!!.statusCode)

            // 3. Valid X-Api-Key succeeds on GET /api/tags
            val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
            val tagsReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/tags")
                .header("X-Api-Key", secret)
                .get()
                .build()
            client.newCall(tagsReq).execute().use { resp ->
                assertEquals(200, resp.code)
                val body = JSONObject(resp.body!!.string())
                val models = body.getJSONArray("models")
                assertEquals(1, models.length())
                assertEquals("harmony-qwen4-26b-a4b-q4", models.getJSONObject(0).getString("name"))
                assertEquals("q4rm", models.getJSONObject(0).getJSONObject("details").getString("format"))
            }

            // 4. Origin: null rejected 403 even WITH valid Bearer token
            val nullOriginReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/tags")
                .header("Authorization", "Bearer $secret")
                .header("Origin", "null")
                .get()
                .build()
            client.newCall(nullOriginReq).execute().use { resp ->
                assertEquals(403, resp.code)
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun ollamaApiTagsAndChatSupportNonStreamingNdjsonStreamingModelFallbackAndErrors() {
        val capturedSystem = AtomicReference<String?>()
        val capturedPrompt = AtomicReference<String?>()
        val capturedEffort = AtomicReference<String?>()
        val capturedMaxTokens = AtomicReference<Int?>()

        val handler = McpLocalServerHandler(
            host = stubOllamaHost(activeModel = "harmony-qwen4-active") { prompt, sys, effort, maxTok ->
                capturedPrompt.set(prompt)
                capturedSystem.set(sys)
                capturedEffort.set(effort)
                capturedMaxTokens.set(maxTok)
                McpToolCallResult(listOf(McpContentBlock.Text("Salam from Harmony local engine")), isError = false)
            },
            requireAuthProvider = { false },
            lanExposureProvider = { false },
        )
        val server = McpLocalHttpServer(handler)
        val port = server.start(bindHost = "127.0.0.1", port = 0)
        try {
            val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
            val jsonMedia = "application/json".toMediaType()

            // 1. Unauthenticated browser Origin on loopback /api/chat -> 403 Forbidden
            val unauthBrowserReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/chat")
                .header("Origin", "http://127.0.0.1:5173")
                .post("""{"messages":[{"role":"user","content":"hi"}],"stream":false}""".toRequestBody(jsonMedia))
                .build()
            client.newCall(unauthBrowserReq).execute().use { resp ->
                assertEquals(403, resp.code)
            }

            // 2. POST /api/chat (stream=false + unknown model graceful fallback + options + think=false)
            val nonStreamBody = """
                {
                  "model": "llama3:latest",
                  "stream": false,
                  "think": false,
                  "options": { "num_predict": 256 },
                  "messages": [
                    { "role": "system", "content": "Be concise." },
                    { "role": "user", "content": "Hello Harmony" }
                  ]
                }
            """.trimIndent()
            val nonStreamReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/chat")
                .post(nonStreamBody.toRequestBody(jsonMedia))
                .build()
            client.newCall(nonStreamReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals("harmony-qwen4-active", resp.header("X-Harmony-Model-Fallback"))
                val obj = JSONObject(resp.body!!.string())
                assertEquals("harmony-qwen4-active", obj.getString("model"))
                assertTrue(obj.getBoolean("done"))
                assertEquals("stop", obj.getString("done_reason"))
                assertEquals("assistant", obj.getJSONObject("message").getString("role"))
                assertEquals("Salam from Harmony local engine", obj.getJSONObject("message").getString("content"))
            }
            assertEquals("Be concise.", capturedSystem.get())
            assertEquals("Hello Harmony", capturedPrompt.get())
            assertEquals("off", capturedEffort.get())
            assertEquals(256, capturedMaxTokens.get())

            // 3. POST /api/chat (default stream=true -> NDJSON lines ending with done=true)
            val streamBody = """{"model":"harmony-qwen4-active","messages":[{"role":"user","content":"Stream please"}]}"""
            val streamReq = Request.Builder()
                .url("http://127.0.0.1:$port/api/chat")
                .post(streamBody.toRequestBody(jsonMedia))
                .build()
            client.newCall(streamReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(
                    "Expected application/x-ndjson, got ${resp.header("Content-Type")}",
                    resp.header("Content-Type").orEmpty().startsWith("application/x-ndjson"),
                )
                assertNull(resp.header("X-Harmony-Model-Fallback"))
                val lines = resp.body!!.string().trim().lines().filter { it.isNotBlank() }
                assertEquals("Expected 2 NDJSON lines (content + terminal done)", 2, lines.size)
                val first = JSONObject(lines[0])
                assertFalse(first.getBoolean("done"))
                assertEquals("Salam from Harmony local engine", first.getJSONObject("message").getString("content"))
                val last = JSONObject(lines[1])
                assertTrue(last.getBoolean("done"))
                assertEquals("stop", last.getString("done_reason"))
                assertEquals("", last.getJSONObject("message").getString("content"))
            }

            // 4. Ollama error format on bad JSON, missing messages, 405 method, and unknown /api/* route
            client.newCall(
                Request.Builder().url("http://127.0.0.1:$port/api/chat").post("{not-json".toRequestBody(jsonMedia)).build(),
            ).execute().use { resp ->
                assertEquals(400, resp.code)
                assertTrue(JSONObject(resp.body!!.string()).has("error"))
            }
            client.newCall(
                Request.Builder().url("http://127.0.0.1:$port/api/tags").delete().build(),
            ).execute().use { resp ->
                assertEquals(405, resp.code)
                assertEquals("GET", resp.header("Allow"))
            }
            client.newCall(
                Request.Builder().url("http://127.0.0.1:$port/api/nonexistent").get().build(),
            ).execute().use { resp ->
                assertEquals(404, resp.code)
                val errObj = JSONObject(resp.body!!.string())
                assertTrue(errObj.has("error"))
                assertFalse("Ollama /api/* 404 should not emit JSON-RPC envelope", errObj.has("jsonrpc"))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun clientDisconnectEofCancelsInFlightChatPromptlyWithoutWedgingServer() = runBlocking {
        val chatStarted = CompletableDeferred<Unit>()
        val chatCancelled = CompletableDeferred<Boolean>()

        val handler = McpLocalServerHandler(
            host = stubOllamaHost { _, _, _, _ ->
                chatStarted.complete(Unit)
                try {
                    delay(10_000L)
                    McpToolCallResult(listOf(McpContentBlock.Text("should have been cancelled")), isError = false)
                } catch (ce: CancellationException) {
                    chatCancelled.complete(true)
                    throw ce
                }
            },
            requireAuthProvider = { false },
            lanExposureProvider = { false },
        )
        val server = McpLocalHttpServer(handler)
        val port = server.start(bindHost = "127.0.0.1", port = 0)
        try {
            val payload = """{"messages":[{"role":"user","content":"long generation"}],"stream":false}"""
            val payloadBytes = payload.toByteArray(Charsets.UTF_8)
            val clientSock = Socket("127.0.0.1", port)
            try {
                val rawReq = buildString {
                    append("POST /api/chat HTTP/1.1\r\n")
                    append("Host: 127.0.0.1:$port\r\n")
                    append("Content-Type: application/json\r\n")
                    append("Content-Length: ").append(payloadBytes.size).append("\r\n")
                    append("\r\n")
                }
                clientSock.getOutputStream().write(rawReq.toByteArray(Charsets.US_ASCII))
                clientSock.getOutputStream().write(payloadBytes)
                clientSock.getOutputStream().flush()

                // Wait until server enters harmonyChat(), then abruptly close client TCP socket!
                withTimeout(3_000L) { chatStarted.await() }
            } finally {
                clientSock.close()
            }

            val wasCancelled = withTimeout(2_000L) { chatCancelled.await() }
            assertTrue("In-flight harmonyChat MUST be cancelled promptly when client disconnects", wasCancelled)
            assertTrue("clientDisconnectedCancelCount must increment", server.clientDisconnectedCancelCount >= 1L)

            // Verify server remains completely healthy and responsive immediately after client disconnect!
            val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
            client.newCall(Request.Builder().url("http://127.0.0.1:$port/api/tags").get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                assertTrue(JSONObject(resp.body!!.string()).has("models"))
            }
        } finally {
            server.stop()
        }
    }
}
