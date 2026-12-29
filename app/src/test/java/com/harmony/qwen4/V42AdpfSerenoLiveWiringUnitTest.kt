// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.engine.ComputeHeadroomReading
import com.harmony.qwen4.engine.FastRpcRttSnapshot
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.SerenoPacingTier
import com.harmony.qwen4.engine.SerenoThermalPacingController
import com.harmony.qwen4.engine.ThermalTelemetryCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pure-JVM verification suite for v4.2 ADPF `:app` lifecycle, `SERENO` -> `safeSetThermalStatus`
 * live forwarding (`V42_ENGINE_APK_ABI_CONTRACT` [M4]), and `CachedThermalReading` 5-field wiring.
 */
class V42AdpfSerenoLiveWiringUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate app file $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun thermalTelemetryCacheReadPopulatesAllFiveComputeAndFastRpcFields() {
        var nowMs = 5_000L
        val cache = ThermalTelemetryCache(clockMs = { nowMs })

        // Default call omits optional providers -> preserves null/0.0/false defaults cleanly
        val defaultReading = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = { 0.35f },
        )
        assertNull(defaultReading.cpuHeadroomPct)
        assertNull(defaultReading.gpuHeadroomPct)
        assertEquals(0.0, defaultReading.fastRpcRttMs, 1e-6)
        assertEquals(0.0, defaultReading.fastRpcBaselineRttMs, 1e-6)
        assertFalse(defaultReading.npuThermalBlindSpotActive)

        // With compute headroom + FastRPC providers -> all 5 fields populated verbatim
        nowMs += 2_000L
        val populated = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_LIGHT },
            headroomProvider = { 0.45f },
            computeHeadroomProvider = {
                ComputeHeadroomReading(
                    cpuHeadroomPct = 42.5f,
                    gpuHeadroomPct = 18.0f,
                    cpuSampledAtMs = nowMs,
                    gpuSampledAtMs = nowMs,
                    apiSupported = true,
                )
            },
            fastRpcProvider = {
                FastRpcRttSnapshot(
                    sampleCount = 6L,
                    lastRttMs = 19.2,
                    baselineRttMs = 8.0,
                    ewmaRttMs = 17.8,
                    p95RttMs = 21.0,
                    spikeRatio = 2.225,
                    npuThermalBlindSpotDetected = true,
                    lastSampledAtMs = nowMs,
                )
            },
        )
        assertEquals(42.5f, populated.cpuHeadroomPct)
        assertEquals(18.0f, populated.gpuHeadroomPct)
        assertEquals(17.8, populated.fastRpcRttMs, 1e-6)
        assertEquals(8.0, populated.fastRpcBaselineRttMs, 1e-6)
        assertTrue(populated.npuThermalBlindSpotActive)

        // Throwing providers fail safely back to null/0.0/false without failing thermal read
        nowMs += 2_000L
        val faultSafe = cache.read(
            statusProvider = { PowerManager.THERMAL_STATUS_NONE },
            headroomProvider = { 0.30f },
            computeHeadroomProvider = { throw IllegalStateException("HAL unavailable") },
            fastRpcProvider = { throw RuntimeException("tracker fault") },
        )
        assertNull(faultSafe.cpuHeadroomPct)
        assertNull(faultSafe.gpuHeadroomPct)
        assertEquals(0.0, faultSafe.fastRpcRttMs, 1e-6)
        assertEquals(0.0, faultSafe.fastRpcBaselineRttMs, 1e-6)
        assertFalse(faultSafe.npuThermalBlindSpotActive)
    }

    @Test
    fun harmonyEngineServiceSerenoThermalResolverEscalatesBlindSpotsWithoutDowngradingRawStatus() {
        val pacer = SerenoThermalPacingController()

        // 1. Nominal cool device -> stays THERMAL_STATUS_NONE (0)
        val nominal = HarmonyEngineService.resolveSerenoEffectiveEngineThermalStatus(
            rawThermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalSnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                thermalHeadroom30s = 0.25f,
                batteryPercent = 85,
                isCharging = false,
                headroomAvailable = true,
            ),
            fastRpcSnapshot = FastRpcRttSnapshot(npuThermalBlindSpotDetected = false),
            serenoPacer = pacer,
        )
        assertEquals(PowerManager.THERMAL_STATUS_NONE, nominal)
        assertEquals(SerenoPacingTier.FULL_PERFORMANCE, pacer.currentDecision().tier)

        // 2. BALANCED_EFFICIENT (low battery / tight CPU headroom) -> escalates NONE to LIGHT (1), NOT MODERATE (2)
        val balanced = HarmonyEngineService.resolveSerenoEffectiveEngineThermalStatus(
            rawThermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalSnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                thermalHeadroom30s = 0.30f,
                batteryPercent = 12,
                isCharging = false,
                headroomAvailable = true,
            ),
            fastRpcSnapshot = FastRpcRttSnapshot(npuThermalBlindSpotDetected = false),
            serenoPacer = pacer,
        )
        assertEquals(PowerManager.THERMAL_STATUS_LIGHT, balanced)
        assertEquals(SerenoPacingTier.BALANCED_EFFICIENT, pacer.currentDecision().tier)

        // 3. Cool skin NONE (0) + Hexagon FastRPC NPU blind-spot -> escalates to MODERATE (2)
        val blindSpotCool = HarmonyEngineService.resolveSerenoEffectiveEngineThermalStatus(
            rawThermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalSnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                thermalHeadroom30s = 0.30f,
                batteryPercent = 80,
                isCharging = false,
                headroomAvailable = true,
                npuBlindSpotActive = true,
            ),
            fastRpcSnapshot = FastRpcRttSnapshot(
                ewmaRttMs = 20.0,
                baselineRttMs = 8.0,
                spikeRatio = 2.5,
                npuThermalBlindSpotDetected = true,
            ),
            serenoPacer = pacer,
        )
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, blindSpotCool)
        assertEquals(SerenoPacingTier.THERMAL_STEP_DOWN, pacer.currentDecision().tier)

        // 4. Warm skin MODERATE (2) + NPU blind-spot -> CRITICAL_DEFER -> escalates to SEVERE (3)
        val blindSpotWarm = HarmonyEngineService.resolveSerenoEffectiveEngineThermalStatus(
            rawThermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
            thermalSnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
                thermalHeadroom30s = 0.86f,
                batteryPercent = 80,
                isCharging = false,
                headroomAvailable = true,
                npuBlindSpotActive = true,
            ),
            fastRpcSnapshot = FastRpcRttSnapshot(npuThermalBlindSpotDetected = true),
            serenoPacer = pacer,
        )
        assertEquals(PowerManager.THERMAL_STATUS_SEVERE, blindSpotWarm)
        assertEquals(SerenoPacingTier.CRITICAL_DEFER, pacer.currentDecision().tier)

        // 5. High raw OS CRITICAL (4) is NEVER downgraded even if snapshot looks cool
        val criticalPreserved = HarmonyEngineService.resolveSerenoEffectiveEngineThermalStatus(
            rawThermalStatus = PowerManager.THERMAL_STATUS_CRITICAL,
            thermalSnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                thermalHeadroom30s = 0.20f,
                batteryPercent = 90,
                isCharging = true,
                headroomAvailable = true,
            ),
            fastRpcSnapshot = FastRpcRttSnapshot(npuThermalBlindSpotDetected = false),
            serenoPacer = pacer,
        )
        assertEquals(PowerManager.THERMAL_STATUS_CRITICAL, criticalPreserved)
    }

    @Test
    fun mainActivityEngineServiceAndThermalCacheWireAdpfSerenoAndFiveReadingFieldsLive() {
        val mainActivitySrc = resolveAppFile("src/main/java/com/harmony/qwen4/MainActivity.kt").readText(Charsets.UTF_8)
        assertTrue(
            "MainActivity.onStart must start :app-scoped ADPF session off the Main Thread",
            mainActivitySrc.contains("AdpfWorkDurationController.shared.startFromAndroidAsync(this)"),
        )
        assertTrue(
            "MainActivity.onStop/onDestroy must close :app-scoped ADPF session off the Main Thread",
            mainActivitySrc.contains("AdpfWorkDurationController.shared.closeAsync()"),
        )

        val engineSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText(Charsets.UTF_8)
        assertFalse(
            "M4 boundary: :engine must NEVER start :app AdpfWorkDurationController (native adpf_hint.c owns :engine TIDs)",
            engineSvcSrc.contains("AdpfWorkDurationController.shared.startFromAndroid"),
        )
        assertTrue(
            "HarmonyEngineService must serialize thermal forwarding under thermalForwardLock, dispatch listener off Main Thread, and forward overrideRawThermalStatus",
            engineSvcSrc.contains("synchronized(thermalForwardLock)") &&
                engineSvcSrc.contains("pm.addThermalStatusListener(executor, listener)") &&
                engineSvcSrc.contains("overrideRawThermalStatus = rawThermalStatus") &&
                engineSvcSrc.contains("forwardSerenoEffectiveThermalStatus(postThermal, force = true)") &&
                engineSvcSrc.contains("forwardSerenoEffectiveThermalStatus(status, force = true)") &&
                engineSvcSrc.contains("forwardSerenoEffectiveThermalStatus(pollRawThermal, force = false)") &&
                engineSvcSrc.contains("resolveSerenoEffectiveEngineThermalStatus(") &&
                engineSvcSrc.contains("HarmonyNative.safeSetThermalStatus(effective)"),
        )

        val thermalCacheSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/ThermalTelemetryCache.kt").readText(Charsets.UTF_8)
        assertTrue(
            "ThermalTelemetryCache.read must populate all 5 compute/FastRPC fields on CachedThermalReading",
            thermalCacheSrc.contains("cpuHeadroomPct = computeHr?.cpuHeadroomPct") &&
                thermalCacheSrc.contains("gpuHeadroomPct = computeHr?.gpuHeadroomPct") &&
                thermalCacheSrc.contains("fastRpcRttMs = fastRpc?.ewmaRttMs ?: 0.0") &&
                thermalCacheSrc.contains("fastRpcBaselineRttMs = fastRpc?.baselineRttMs ?: 0.0") &&
                thermalCacheSrc.contains("npuThermalBlindSpotActive = fastRpc?.npuThermalBlindSpotDetected ?: false"),
        )
        assertTrue(
            "ThermalTelemetryCache.readFromAndroid must propagate reading's 5 fields cleanly",
            thermalCacheSrc.contains("cpuHeadroomPct = reading.cpuHeadroomPct ?: Float.NaN") &&
                thermalCacheSrc.contains("npuBlindSpotActive = reading.npuThermalBlindSpotActive"),
        )
    }
}
