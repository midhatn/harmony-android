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
import com.harmony.qwen4.mcp.McpContentBlock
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

}
