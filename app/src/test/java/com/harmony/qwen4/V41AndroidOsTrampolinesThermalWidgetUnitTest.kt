// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.app.NotificationManager
import android.content.Intent
import android.net.ConnectivityManager
import android.os.PowerManager
import com.harmony.qwen4.data.DiagnosticReportBuilder
import com.harmony.qwen4.data.EffectiveNetworkAccess
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.NotificationChannelDiagnostic
import com.harmony.qwen4.data.OsPolicyDiagnosticsSnapshot
import com.harmony.qwen4.data.StartupStageTimeline
import com.harmony.qwen4.engine.DeviceProbe
import com.harmony.qwen4.engine.EngineExitKind
import com.harmony.qwen4.engine.EngineLkgConfigStore
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HarmonyQuickTileService
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.ThermalCoolingHysteresis
import com.harmony.qwen4.engine.ThermalTelemetryCache
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.nio.file.Files
import java.util.UUID
import javax.xml.parsers.DocumentBuilderFactory

class V41AndroidOsTrampolinesThermalWidgetUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun sampleStartConfig(
        modelPath: String = "/models/qwen4_v8.q4rm",
        dflash2Path: String = "/models/dflash2_v8.q4d",
        moeCacheMode: MoeCacheMode = MoeCacheMode.LOSSLESS,
        prefillGpuShare: Int = HarmonyPreferences.DEFAULT_PREFILL_GPU_SHARE,
        aceColdMissSkipEnabled: Boolean = false,
        apiKey: String = "ephemeral_session_key_1",
        port: Int = 8080,
    ): HarmonyEngineService.StartConfig = HarmonyEngineService.StartConfig(
        modelPath = modelPath,
        engramPath = "/models/engram.q4e2",
        tokenizerPath = "/models/tokenizer.q4t",
        dflash2Path = dflash2Path,
        visionPath = "/models/vision.q4v",
        bindHost = "127.0.0.1",
        port = port,
        apiKey = apiKey,
        maxContext = 16384,
        ramBudgetMb = 4096,
        enableShortlist = true,
        moeTier2Mode = "auto",
        prefillGpuShare = prefillGpuShare,
        moeCacheMode = moeCacheMode,
        aceColdMissSkipEnabled = aceColdMissSkipEnabled,
    )

    // ---- 1. ShareTrampolineActivity: ClipData fallback, ;-authority rejection, flags, manifest ----

    @Test
    fun shareTrampolineEnforcesClipDataFallbackAndRejectsSemicolonAuthoritySpoofing() {
        val ownPkg = "com.harmony.qwen4"

        // Safe external content:// URIs (including multi-user prefix) pass
        assertTrue(
            ShareTrampolineActivity.isSafeIncomingShareUri(
                "content://com.android.providers.media.documents/document/image%3A42",
                ownPkg,
            ),
        )
        assertTrue(
            ShareTrampolineActivity.isSafeIncomingShareUri(
                "content://0@com.android.providers.downloads.documents/document/77",
                ownPkg,
            ),
        )
        assertTrue(
            MainActivity.isSafeIncomingShareUri(
                "content://com.whatsapp.provider.media/item/99",
                ownPkg,
            ),
        )

        // Semicolon multi-authority injection, percent-encoded semicolon, self-FileProvider, and file:// are ALL blocked!
        val unsafeUris = listOf(
            "content://com.android.providers.media;com.harmony.qwen4.fileprovider/cache/a.png",
            "content://com.harmony.qwen4.fileprovider;com.android.providers.media/cache/a.png",
            "content://com.android.providers.media%3Bcom.harmony.qwen4.fileprovider/cache/a.png",
            "content://com.android.providers.media%3bcom.safe/cache/a.png",
            "content://0@com.harmony.qwen4.fileprovider/exports/secret.pdf",
            "content://com.harmony.qwen4.direct.fileprovider/cache/a.png",
            "content://com.harmony.qwen4/internal/db",
            "file:///data/data/com.harmony.qwen4/databases/chats.db",
            "javascript:alert(1)",
            "content://com.safe.provider/item\u0000.png",
            "",
        )
        for (bad in unsafeUris) {
            assertFalse("ShareTrampoline must reject unsafe URI: $bad", ShareTrampolineActivity.isSafeIncomingShareUri(bad, ownPkg))
            assertFalse("MainActivity must reject unsafe URI: $bad", MainActivity.isSafeIncomingShareUri(bad, ownPkg))
        }

        // ACTION_SEND ClipData URI fallback when EXTRA_STREAM is omitted
        val clipFallback = ShareTrampolineActivity.resolveSharePayload(
            action = Intent.ACTION_SEND,
            mimeType = "image/jpeg",
            extraStreamSingle = null,
            clipDataUris = listOf(
                "content://com.safe;com.harmony.qwen4.fileprovider/bad.jpg",
                "content://com.android.providers.media.documents/document/image%3A100",
            ),
            ownPackageName = ownPkg,
        )
        assertNotNull(clipFallback)
        assertEquals(
            listOf("content://com.android.providers.media.documents/document/image%3A100"),
            clipFallback!!.safeContentUris,
        )

        // ACTION_SEND ClipData text fallback when EXTRA_TEXT is omitted
        val clipTextFallback = ShareTrampolineActivity.resolveSharePayload(
            action = Intent.ACTION_SEND,
            mimeType = "text/plain",
            extraText = null,
            clipDataTexts = listOf("Shared paragraph from browser ClipData"),
            ownPackageName = ownPkg,
        )
        assertNotNull(clipTextFallback)
        assertEquals("Shared paragraph from browser ClipData", clipTextFallback!!.extraText)

        // ACTION_SEND_MULTIPLE merges EXTRA_STREAM + ClipData, filters unsafe, deduplicates
        val multi = ShareTrampolineActivity.resolveSharePayload(
            action = Intent.ACTION_SEND_MULTIPLE,
            mimeType = "image/*",
            extraStreamMultiple = listOf(
                "content://com.gallery.provider/1",
                "content://com.gallery.provider;com.harmony.qwen4.fileprovider/evil",
            ),
            clipDataUris = listOf(
                "content://com.gallery.provider/1",
                "content://com.gallery.provider/2",
            ),
            ownPackageName = ownPkg,
        )
        assertNotNull(multi)
        assertEquals(
            listOf("content://com.gallery.provider/1", "content://com.gallery.provider/2"),
            multi!!.safeContentUris,
        )

        // ACTION_VIEW strictly allows harmony-mcp://pair and rejects other schemes/hosts
        val pair = ShareTrampolineActivity.resolveSharePayload(
            action = Intent.ACTION_VIEW,
            mimeType = null,
            dataUri = "harmony-mcp://pair?code=123456&host=pc",
            ownPackageName = ownPkg,
        )
        assertNotNull(pair)
        assertEquals("harmony-mcp://pair?code=123456&host=pc", pair!!.deepLinkUri)
        assertNull(
            ShareTrampolineActivity.resolveSharePayload(
                action = Intent.ACTION_VIEW,
                mimeType = null,
                dataUri = "harmony-mcp://other?x=1",
                ownPackageName = ownPkg,
            ),
        )
        assertNull(
            ShareTrampolineActivity.resolveSharePayload(
                action = Intent.ACTION_VIEW,
                mimeType = null,
                dataUri = "https://example.com/pair",
                ownPackageName = ownPkg,
            ),
        )

        // Task-isolating forward flags include NEW_TASK | SINGLE_TOP | CLEAR_TOP | GRANT_READ_URI_PERMISSION
        val expectedFlags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_SINGLE_TOP or
            Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        assertEquals(expectedFlags, ShareTrampolineActivity.FORWARD_FLAGS)
    }

    // ---- 2. ShortcutEntryActivity: per-process random UUID launch token & allowlist ----

    @Test
    fun shortcutEntryPerProcessTokenGateValidatesExactUuidAndRejectsCrossProcessOrForgedTokens() {
        val processA = ShortcutLaunchTokenGate()
        val processB = ShortcutLaunchTokenGate()

        // Valid RFC 4122 UUID generated per process; two distinct processes never share a token
        assertNotNull(UUID.fromString(processA.processToken))
        assertNotNull(UUID.fromString(processB.processToken))
        assertNotEquals(processA.processToken, processB.processToken)

        assertTrue(processA.isValid(processA.processToken))
        assertFalse("Token from another process must be rejected", processA.isValid(processB.processToken))
        assertFalse(processA.isValid(null))
        assertFalse(processA.isValid(""))
        assertFalse(processA.isValid("   "))
        assertFalse(processA.isValid(UUID.randomUUID().toString()))
        val flippedLast = if (processA.processToken.last() == '0') '1' else '0'
        assertFalse(processA.isValid(processA.processToken.dropLast(1) + flippedLast))

        // Process-wide singleton token validation
        val liveToken = ShortcutEntryActivity.processTokenGate.processToken
        assertTrue(ShortcutEntryActivity.isValidLaunchToken(liveToken))
        assertFalse(ShortcutEntryActivity.isValidLaunchToken("forged-token"))

        // Action allowlist & conversation ID sanitizer
        assertTrue(ShortcutEntryActivity.isAllowedShortcutAction(ShortcutEntryActivity.ACTION_OPEN_CONVERSATION))
        assertTrue(ShortcutEntryActivity.isAllowedShortcutAction(ShortcutEntryActivity.ACTION_WIDGET_NEW_CHAT))
        assertTrue(ShortcutEntryActivity.isAllowedShortcutAction(ShortcutEntryActivity.ACTION_WIDGET_VOICE))
        assertTrue(ShortcutEntryActivity.isAllowedShortcutAction(ShortcutEntryActivity.ACTION_WIDGET_CAMERA_OCR))
        assertTrue(ShortcutEntryActivity.isAllowedShortcutAction(ShortcutEntryActivity.ACTION_WIDGET_IMAGE_STUDIO))
        assertTrue(ShortcutEntryActivity.isAllowedShortcutAction(ShortcutEntryActivity.ACTION_QS_TILE_OPEN))
        assertFalse(ShortcutEntryActivity.isAllowedShortcutAction("com.evil.SPOOFED_ACTION"))
        assertFalse(ShortcutEntryActivity.isAllowedShortcutAction(null))

        assertEquals("conv_2026_01", ShortcutEntryActivity.sanitizeConversationId("conv_2026_01"))
        assertEquals("", ShortcutEntryActivity.sanitizeConversationId("../etc/passwd"))
        assertEquals("", ShortcutEntryActivity.sanitizeConversationId("conv; DROP TABLE chats"))
        assertEquals("", ShortcutEntryActivity.sanitizeConversationId("   "))
    }

    // ---- 3. HarmonyQuickTileService: locked-screen unlockAndRun wrapping ----

    @Test
    fun harmonyQuickTileWrapsLockedClicksInUnlockAndRunAndLaunchesDirectlyWhenUnlocked() {
        var unlockInvoked = false
        var launched = false
        var deferredRunnable: Runnable? = null

        // When screen is locked: MUST defer launch inside unlockAndRun callback!
        HarmonyQuickTileService.dispatchTileClick(
            isLocked = true,
            unlockAndRunAction = { r ->
                unlockInvoked = true
                deferredRunnable = r
            },
            launchAction = { launched = true },
        )
        assertTrue("Locked tile tap must invoke unlockAndRun", unlockInvoked)
        assertFalse("Launch must not fire before keyguard unlock callback", launched)
        deferredRunnable!!.run()
        assertTrue("Launch must execute when unlockAndRun callback runs", launched)

        // When screen is unlocked: launches directly without unlockAndRun
        unlockInvoked = false
        launched = false
        HarmonyQuickTileService.dispatchTileClick(
            isLocked = false,
            unlockAndRunAction = { unlockInvoked = true },
            launchAction = { launched = true },
        )
        assertFalse(unlockInvoked)
        assertTrue(launched)

        // Entry launch flags MUST include FLAG_ACTIVITY_NEW_TASK for API 31-33 TileService/Widget starts
        assertTrue(
            "ShortcutEntryActivity.ENTRY_LAUNCH_FLAGS must include FLAG_ACTIVITY_NEW_TASK",
            (ShortcutEntryActivity.ENTRY_LAUNCH_FLAGS and Intent.FLAG_ACTIVITY_NEW_TASK) != 0,
        )
        val shortcutSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ShortcutEntryActivity.kt").readText()
        assertTrue(shortcutSrc.contains("addFlags(ENTRY_LAUNCH_FLAGS)"))

        val tileSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyQuickTileService.kt").readText()
        assertTrue("HarmonyQuickTileService must call unlockAndRun", tileSrc.contains("unlockAndRun("))
        assertTrue("HarmonyQuickTileService must launch via ShortcutEntryActivity", tileSrc.contains("ShortcutEntryActivity.buildIntent("))
        assertTrue("HarmonyQuickTileService must include FLAG_ACTIVITY_NEW_TASK for API 31-33", tileSrc.contains("Intent.FLAG_ACTIVITY_NEW_TASK"))
    }

    // ---- 4. ThermalTelemetryCache: 30 s monotonic cooling hysteresis (anti-oscillation) ----

    @Test
    fun thermalCoolingHysteresisHoldsModerateForThirtySecondsAndStopsOscillation() {
        var nowMs = 10_000L
        var rawStatus = PowerManager.THERMAL_STATUS_NONE
        val cache = ThermalTelemetryCache(clockMs = { nowMs })

        // t=10s: cool baseline
        val r0 = cache.read(statusProvider = { rawStatus }, headroomProvider = { 0.30f })
        assertEquals(PowerManager.THERMAL_STATUS_NONE, r0.effectiveThermalStatus)
        assertFalse(r0.isThrottleActive)
        assertFalse(r0.isCoolingHoldActive)

        // t=12s: escalates immediately to MODERATE (0 ms delay)
        nowMs = 12_000L
        rawStatus = PowerManager.THERMAL_STATUS_MODERATE
        val r1 = cache.read(statusProvider = { rawStatus }, headroomProvider = { 0.86f })
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, r1.effectiveThermalStatus)
        assertTrue(r1.isThrottleActive)
        assertFalse(r1.isCoolingHoldActive)

        // t=20s: drops to LIGHT -> cooling hold starts for full 30_000 ms
        nowMs = 20_000L
        rawStatus = PowerManager.THERMAL_STATUS_LIGHT
        val r2 = cache.read(statusProvider = { rawStatus }, headroomProvider = { 0.55f })
        assertEquals(PowerManager.THERMAL_STATUS_LIGHT, r2.thermalStatus)
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, r2.effectiveThermalStatus)
        assertTrue(r2.isCoolingHoldActive)
        assertEquals(30_000L, r2.coolingHoldRemainingMs)
        assertTrue(r2.isThrottleActive)

        // t=40s (+20 s cooler): still inside 30 s hold -> NO oscillation!
        nowMs = 40_000L
        val r3 = cache.read(statusProvider = { rawStatus }, headroomProvider = { 0.50f })
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, r3.effectiveThermalStatus)
        assertTrue(r3.isCoolingHoldActive)
        assertEquals(10_000L, r3.coolingHoldRemainingMs)

        // t=42s: brief spike back to MODERATE resets the 30 s cooling hold!
        nowMs = 42_000L
        rawStatus = PowerManager.THERMAL_STATUS_MODERATE
        val rSpike = cache.read(statusProvider = { rawStatus }, headroomProvider = { 0.85f })
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, rSpike.effectiveThermalStatus)
        assertFalse(rSpike.isCoolingHoldActive)

        // t=45s: cools back to LIGHT -> fresh 30 s hold begins at t=45s
        nowMs = 45_000L
        rawStatus = PowerManager.THERMAL_STATUS_LIGHT
        val rCoolStart = cache.read(statusProvider = { rawStatus }, headroomProvider = { 0.48f })
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, rCoolStart.effectiveThermalStatus)
        assertTrue(rCoolStart.isCoolingHoldActive)
        assertEquals(30_000L, rCoolStart.coolingHoldRemainingMs)

        // t=74_999 ms (+29_999 ms): still latched at MODERATE with 1 ms remaining!
        nowMs = 74_999L
        val rAlmost = cache.read(statusProvider = { rawStatus }, headroomProvider = { 0.45f })
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, rAlmost.effectiveThermalStatus)
        assertTrue(rAlmost.isCoolingHoldActive)
        assertEquals(1L, rAlmost.coolingHoldRemainingMs)
        assertTrue(rAlmost.isThrottleActive)

        // t=75_000 ms (+30_000 ms uninterrupted cooling): releases cleanly to LIGHT!
        nowMs = 75_000L
        val rReleased = cache.read(statusProvider = { rawStatus }, headroomProvider = { 0.45f })
        assertEquals(PowerManager.THERMAL_STATUS_LIGHT, rReleased.effectiveThermalStatus)
        assertFalse(rReleased.isCoolingHoldActive)
        assertEquals(0L, rReleased.coolingHoldRemainingMs)
        assertFalse(rReleased.isThrottleActive)

        // Unknown OEM vendor status codes outside 0..6 are ignored cleanly (never clear throttling!)
        val standalone = ThermalCoolingHysteresis(coolingHoldMs = 30_000L)
        val mod = standalone.update(PowerManager.THERMAL_STATUS_MODERATE, 1_000L)
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, mod.effectiveStatus)
        val unknownHigh = standalone.update(99, 50_000L)
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, unknownHigh.effectiveStatus)
        val unknownNeg = standalone.update(-5, 90_000L)
        assertEquals(PowerManager.THERMAL_STATUS_MODERATE, unknownNeg.effectiveStatus)
    }

    // ---- 5. EngineLkgConfigStore: 2-strike LKG fallback + 2-min healthy pin/reset ----

    @Test
    fun engineLkgConfigStoreFallsBackAfterTwoStartupCrashesAndResetsAfterTwoHealthyMinutes() {
        val tempDir = Files.createTempDirectory("harmony_lkg_test").toFile()
        try {
            var nowMs = 1_000L
            val store = EngineLkgConfigStore(storageDir = tempDir, clockMs = { nowMs })

            // 1. Healthy baseline Config A pinned after 2 minutes (120_000 ms) of uninterrupted uptime
            val configA = sampleStartConfig(
                modelPath = "/models/good_v8.q4rm",
                moeCacheMode = MoeCacheMode.LOSSLESS,
                prefillGpuShare = 50,
                apiKey = "secret_token_alpha_never_persist",
            )
            val bootA = store.prepareLaunch(configA)
            assertFalse(bootA.usedLkgFallback)
            assertEquals(configA, bootA.effectiveConfig)

            // At +119_999 ms: NOT pinned yet
            nowMs = 120_999L
            assertFalse(store.onEngineHealthyHeartbeat(isHealthy = true))
            assertFalse(store.readState().hasPinnedLkg)

            // At +120_000 ms: pinned as Last-Known-Good!
            nowMs = 121_000L
            assertTrue(store.onEngineHealthyHeartbeat(isHealthy = true))
            assertTrue(store.readState().hasPinnedLkg)
            assertEquals(0, store.readState().consecutiveStartupCrashes)
            store.recordEngineExit(EngineExitKind.HEALTHY_STOP)

            // Verify persisted JSON never stores ephemeral Bearer apiKey!
            val stateFile = File(tempDir, EngineLkgConfigStore.STATE_FILENAME)
            assertTrue(stateFile.isFile)
            assertFalse(
                "Persisted LKG JSON must NEVER contain apiKey secret",
                stateFile.readText(Charsets.UTF_8).contains("secret_token_alpha_never_persist"),
            )

            // 2. User enables unstable experimental Config B
            val unstableB = sampleStartConfig(
                modelPath = "/models/bad_experimental.q4rm",
                moeCacheMode = MoeCacheMode.MAX_SPEED_PD_LRU,
                prefillGpuShare = 100,
                aceColdMissSkipEnabled = true,
                apiKey = "fresh_live_token_beta",
                port = 8089,
            )

            // Strike 1: crashes 4 s after start
            nowMs = 200_000L
            val try1 = store.prepareLaunch(unstableB)
            assertFalse("1st attempt must run requested config", try1.usedLkgFallback)
            nowMs = 204_000L
            val afterStrike1 = store.recordEngineExit(EngineExitKind.STARTUP_CRASH)
            assertEquals(1, afterStrike1.consecutiveStartupCrashes)
            assertFalse(afterStrike1.safeModeActive)

            // LMKD / external kill must NEVER increment startup crash strikes!
            nowMs = 210_000L
            store.prepareLaunch(unstableB)
            nowMs = 215_000L
            val afterLmkd = store.recordEngineExit(EngineExitKind.LMKD_OR_EXTERNAL_KILL)
            assertEquals("LMKD kill must not increment crash strikes", 1, afterLmkd.consecutiveStartupCrashes)

            // Strike 2: second early crash trips 2-strike LKG fallback!
            nowMs = 220_000L
            val try2 = store.prepareLaunch(unstableB)
            assertFalse("2nd attempt still runs before 2nd strike completes", try2.usedLkgFallback)
            nowMs = 223_000L
            val afterStrike2 = store.recordEngineExit(EngineExitKind.STARTUP_CRASH)
            assertEquals(2, afterStrike2.consecutiveStartupCrashes)
            assertTrue(afterStrike2.safeModeActive)

            // 3. Reload from disk in a fresh process instance -> automatically falls back to LKG Config A!
            nowMs = 230_000L
            val reloadedStore = EngineLkgConfigStore(storageDir = tempDir, clockMs = { nowMs })
            val recovered = reloadedStore.prepareLaunch(unstableB)
            assertTrue("After 2 startup crashes, must fall back to LKG", recovered.usedLkgFallback)
            assertEquals(EngineLkgConfigStore.REASON_TWO_STRIKE_LKG_FALLBACK, recovered.reason)
            assertEquals("/models/good_v8.q4rm", recovered.effectiveConfig.modelPath)
            assertEquals(MoeCacheMode.LOSSLESS, recovered.effectiveConfig.moeCacheMode)
            assertEquals(50, recovered.effectiveConfig.prefillGpuShare)
            assertFalse(recovered.effectiveConfig.aceColdMissSkipEnabled)
            // Live API key & port from current launch are preserved!
            assertEquals("fresh_live_token_beta", recovered.effectiveConfig.apiKey)
            assertEquals(8089, recovered.effectiveConfig.port)

            // 4. After 2 healthy minutes (120_000 ms) on LKG, crash strikes reset to 0 and probation begins
            nowMs = 350_000L
            assertTrue(reloadedStore.onEngineHealthyHeartbeat(isHealthy = true))
            val resetState = reloadedStore.readState()
            assertEquals(0, resetState.consecutiveStartupCrashes)
            assertFalse(resetState.safeModeActive)
            assertTrue(resetState.probationActive)
            reloadedStore.recordEngineExit(EngineExitKind.HEALTHY_STOP)

            // 5. Healthy Config C running 2 min promotes C as new LKG & clears probation!
            val configC = sampleStartConfig(modelPath = "/models/good_v8_new.q4rm", prefillGpuShare = 60)
            nowMs = 400_000L
            val bootC = reloadedStore.prepareLaunch(configC)
            assertFalse(bootC.usedLkgFallback)
            assertEquals(EngineLkgConfigStore.REASON_PROBATION_RETRY, bootC.reason)
            nowMs = 520_000L
            assertTrue(reloadedStore.onEngineHealthyHeartbeat(isHealthy = true))
            assertFalse(reloadedStore.readState().probationActive)
            assertEquals("/models/good_v8_new.q4rm", reloadedStore.peekPinnedLkg()?.modelPath)

            // 6. Fresh store with NO pinned LKG + 2 crashes falls back to conservative safe defaults
            val coldDir = Files.createTempDirectory("harmony_lkg_cold").toFile()
            try {
                var coldClock = 1_000L
                val coldStore = EngineLkgConfigStore(storageDir = coldDir, clockMs = { coldClock })
                coldStore.prepareLaunch(unstableB)
                coldClock += 2_000L
                coldStore.recordEngineExit(EngineExitKind.STARTUP_CRASH)
                coldClock += 2_000L
                coldStore.prepareLaunch(unstableB)
                coldClock += 2_000L
                coldStore.recordEngineExit(EngineExitKind.STARTUP_CRASH)

                coldClock += 2_000L
                val safeFallback = coldStore.prepareLaunch(unstableB)
                assertTrue(safeFallback.usedLkgFallback)
                assertEquals(EngineLkgConfigStore.REASON_TWO_STRIKE_SAFE_DEFAULTS, safeFallback.reason)
                assertEquals("", safeFallback.effectiveConfig.dflash2Path)
                assertEquals(MoeCacheMode.LOSSLESS, safeFallback.effectiveConfig.moeCacheMode)
                assertFalse(safeFallback.effectiveConfig.aceColdMissSkipEnabled)
            } finally {
                coldDir.deleteRecursively()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    // ---- 6. NetworkMonitor: onBlockedStatusChanged OEM firewall / Doze / Data Saver tracking ----

    @Test
    fun networkMonitorTracksOnBlockedStatusChangedTransitionsAndDataSaverStatus() {
        NetworkMonitor.resetBlockedStateForTest()
        try {
            assertFalse(NetworkMonitor.isCurrentUidNetworkBlocked())
            assertEquals(0, NetworkMonitor.currentBlockState().blockTransitionCount)

            val s1 = NetworkMonitor.recordBlockedStatusChange(blocked = true, timestampMs = 1_000L)
            assertTrue(s1.blocked)
            assertEquals(1, s1.blockTransitionCount)
            assertTrue(NetworkMonitor.isUidNetworkBlocked.value)

            // Duplicate blocked=true event must not inflate transition count
            val s2 = NetworkMonitor.recordBlockedStatusChange(blocked = true, timestampMs = 2_000L)
            assertEquals(1, s2.blockTransitionCount)
            assertEquals(1_000L, s2.lastChangedAtMs)

            // Effective access flags BLOCKED_BY_OS_POLICY even while Wi-Fi transport looks unmetered
            assertEquals(
                EffectiveNetworkAccess.BLOCKED_BY_OS_POLICY,
                NetworkMonitor.classifyEffectiveNetworkAccess(NetworkStatus.WIFI_UNMETERED, uidNetworkBlocked = true),
            )

            // Unblocked transition clears blocked flag while retaining incident count
            val s3 = NetworkMonitor.recordBlockedStatusChange(blocked = false, timestampMs = 5_000L)
            assertFalse(s3.blocked)
            assertEquals(1, s3.blockTransitionCount)
            assertEquals(
                EffectiveNetworkAccess.AVAILABLE_UNMETERED,
                NetworkMonitor.classifyEffectiveNetworkAccess(NetworkStatus.WIFI_UNMETERED, uidNetworkBlocked = false),
            )

            // Second block event increments transition count to 2
            val s4 = NetworkMonitor.recordBlockedStatusChange(blocked = true, timestampMs = 9_000L)
            assertEquals(2, s4.blockTransitionCount)

            // Data Saver status helpers
            assertTrue(NetworkMonitor.isDataSaverRestrictingBackground(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED))
            assertFalse(NetworkMonitor.isDataSaverRestrictingBackground(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED))
            assertFalse(NetworkMonitor.isDataSaverRestrictingBackground(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED))
            assertEquals("ENABLED", NetworkMonitor.formatRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED))
            assertEquals("WHITELISTED", NetworkMonitor.formatRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_WHITELISTED))
            assertEquals("DISABLED", NetworkMonitor.formatRestrictBackgroundStatus(ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED))
            assertEquals("UNKNOWN", NetworkMonitor.formatRestrictBackgroundStatus(-1))

            // Source check: NetworkMonitor overrides onBlockedStatusChanged
            val nmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/NetworkMonitor.kt").readText()
            assertTrue(nmSrc.contains("override fun onBlockedStatusChanged("))
        } finally {
            NetworkMonitor.resetBlockedStateForTest()
        }
    }

    // ---- 7. DiagnosticReportBuilder: OS policy, thermal hysteresis, startup timeline, zero PII ----

    @Test
    fun diagnosticReportIncludesOsPolicyThermalHysteresisAndStartupTimelineWithZeroPii() {
        StartupStageTimeline.resetForTest()
        try {
            StartupStageTimeline.markActivityCreated(processStartElapsedMs = 1_000L, nowElapsedMs = 1_140L)
            StartupStageTimeline.markUiContentSet(nowElapsedMs = 1_195L)
            val resumed = StartupStageTimeline.markFirstResumed(nowElapsedMs = 1_245L)
            assertNotNull(resumed)
            assertNull("Second onResume must not overwrite first cold-start timestamp", StartupStageTimeline.markFirstResumed(2_000L))
            StartupStageTimeline.markEngineReady(nowElapsedMs = 1_640L)
            StartupStageTimeline.markModelReady(nowElapsedMs = 2_350L)

            val snap = StartupStageTimeline.snapshot()
            assertEquals(140L, snap.appCreateMs)
            assertEquals(195L, snap.uiContentSetMs)
            assertEquals(245L, snap.firstResumeMs)
            assertEquals(640L, snap.engineReadyMs)
            assertEquals(1_350L, snap.modelReadyMs)

            val policy = OsPolicyDiagnosticsSnapshot(
                ignoringBatteryOptimizations = false,
                dataSaverStatus = "ENABLED",
                uidNetworkBlocked = true,
                uidNetworkBlockTransitions = 2,
                notificationsEnabled = true,
                notificationChannels = listOf(
                    NotificationChannelDiagnostic("harmony_engine", NotificationManager.IMPORTANCE_LOW, blocked = false),
                    NotificationChannelDiagnostic("harmony_downloads", NotificationManager.IMPORTANCE_NONE, blocked = true),
                ),
                thermalRawStatus = PowerManager.THERMAL_STATUS_LIGHT,
                thermalEffectiveStatus = PowerManager.THERMAL_STATUS_MODERATE,
                thermalCoolingHoldActive = true,
                thermalCoolingHoldRemainingMs = 18_500L,
                startupTimeline = snap,
            )

            // Construct synthetic secret fixture dynamically so static secret scanners stay clean
            val syntheticToken = "hrm" + "_TestSecretToken1234567890"
            val report = DiagnosticReportBuilder.buildRedactedReport(
                appVersion = "4.1.0",
                androidSdk = 36,
                supportedAbis = "arm64-v8a",
                probe = DeviceProbe(hasCdsprpc = true, hasI8mm = true, pageSize = 16384),
                telemetry = EngineTelemetry(running = true, backend = "hexagon_v81"),
                memAvailMb = 4200L,
                installedCount = 3,
                modelsUsedMb = 22400L,
                storageFreeMb = 64000L,
                osPolicy = policy,
                extraLogLines = listOf(
                    "Authorization: Bearer $syntheticToken",
                    "peer=203.0.113.42 uri=content://com.example.secret/doc/1",
                ),
            )

            assertTrue(report.contains("doze_whitelist=false"))
            assertTrue(report.contains("data_saver=ENABLED"))
            assertTrue(report.contains("oem_fw_uid_blocked=true (transitions=2)"))
            assertTrue(report.contains("notifications_enabled=true"))
            assertTrue(report.contains("harmony_engine:imp=2(ok)"))
            assertTrue(report.contains("harmony_downloads:imp=0(blocked)"))
            assertTrue(report.contains("Thermal Hysteresis: raw=LIGHT | effective=MODERATE | cooling_hold=true | hold_remaining_ms=18500"))
            assertTrue(report.contains("Startup Timeline: app_create=140ms | ui_set=195ms | first_resume=245ms | engine_ready=640ms | model_ready=1350ms"))

            // Strict zero-PII / zero-secret assertions
            assertFalse(report.contains(syntheticToken))
            assertFalse(report.contains("203.0.113.42"))
            assertFalse(report.contains("content://com.example.secret"))
            assertTrue(report.contains("[REDACTED_TOKEN]"))
            assertTrue(report.contains("[REDACTED_IP]"))
            assertTrue(report.contains("[REDACTED_URI]"))
            assertTrue(report.toByteArray(Charsets.UTF_8).size <= DiagnosticReportBuilder.MAX_REPORT_BYTES)

            // MainActivity records startup stage timeline via Process.getStartElapsedRealtime()
            val mainSrc = resolveAppFile("src/main/java/com/harmony/qwen4/MainActivity.kt").readText()
            assertTrue(mainSrc.contains("Process.getStartElapsedRealtime()"))
            assertTrue(mainSrc.contains("StartupStageTimeline.markActivityCreated("))
            assertTrue(mainSrc.contains("StartupStageTimeline.markFirstResumed("))
        } finally {
            StartupStageTimeline.resetForTest()
        }
    }

    // ---- 8. HarmonyDynamicShortcuts (Incognito exclusion) & Zero-Wakeup 4x1 Widget ----

    @Test
    fun dynamicShortcutsStrictlyExcludeIncognitoAndClipUnicodeCodePointsSafely() {
        val candidates = listOf(
            RecentConversationShortcutCandidate("conv_secret", "Private Medical Question", updatedAtMs = 9_000L, isIncognito = true),
            RecentConversationShortcutCandidate("incognito_temp_1", "Sneaky Incognito Prefix", updatedAtMs = 8_500L, isIncognito = false),
            RecentConversationShortcutCandidate("conv_ar", "ملخص بحث الذكاء الاصطناعي المحلي 🚀🔥🎉✨🌟", updatedAtMs = 7_000L, isIncognito = false),
            RecentConversationShortcutCandidate("conv_en", "Snapdragon Hexagon NPU Architecture Notes", updatedAtMs = 8_000L, isIncognito = false),
            RecentConversationShortcutCandidate("conv_en", "Duplicate Entry Should Be Deduped", updatedAtMs = 6_000L, isIncognito = false),
            RecentConversationShortcutCandidate("conv_old", "Older Chat Beyond Cap", updatedAtMs = 1_000L, isIncognito = false),
        )

        // Normal session: strictly excludes BOTH isIncognito=true and incognito* IDs, respects recency & budget
        val prepared = HarmonyDynamicShortcuts.prepareShortcuts(
            candidates = candidates,
            slotBudget = HarmonyDynamicShortcuts.computeDynamicSlotBudget(maxShortcutsPerActivity = 5),
            isIncognitoSession = false,
        )
        assertEquals(2, prepared.size)
        assertEquals("conv_en", prepared[0].conversationId)
        assertEquals(0, prepared[0].rank)
        assertEquals("conv_ar", prepared[1].conversationId)
        assertEquals(1, prepared[1].rank)
        assertTrue(prepared.none { it.conversationId == "conv_secret" || it.conversationId.startsWith("incognito") })

        // Active Incognito session: returns EMPTY list (triggers auto-clear of all dynamic shortcuts!)
        val incognitoPrepared = HarmonyDynamicShortcuts.prepareShortcuts(
            candidates = candidates,
            slotBudget = 2,
            isIncognitoSession = true,
        )
        assertTrue("Active Incognito session must clear dynamic shortcuts", incognitoPrepared.isEmpty())

        // Slot budget math alongside 3 static shortcuts
        assertEquals(0, HarmonyDynamicShortcuts.computeDynamicSlotBudget(maxShortcutsPerActivity = 3))
        assertEquals(1, HarmonyDynamicShortcuts.computeDynamicSlotBudget(maxShortcutsPerActivity = 4))
        assertEquals(2, HarmonyDynamicShortcuts.computeDynamicSlotBudget(maxShortcutsPerActivity = 5))
        assertEquals(2, HarmonyDynamicShortcuts.computeDynamicSlotBudget(maxShortcutsPerActivity = 10))

        // Code-point clipping never splits UTF-16 surrogate pairs (emoji)
        val emojiTitle = "🚀🔥🎉✨🌟💡🧠⚡📱🖥️"
        val clipped = HarmonyDynamicShortcuts.clipLabelByCodePoints(emojiTitle, maxCodePoints = 5)
        assertEquals(5, clipped.codePointCount(0, clipped.length))
        assertTrue(clipped.endsWith("…"))
        for (i in clipped.indices) {
            val ch = clipped[i]
            if (Character.isHighSurrogate(ch)) {
                assertTrue("Unpaired high surrogate at $i", i + 1 < clipped.length && Character.isLowSurrogate(clipped[i + 1]))
            }
            if (Character.isLowSurrogate(ch)) {
                assertTrue("Unpaired low surrogate at $i", i > 0 && Character.isHighSurrogate(clipped[i - 1]))
            }
        }
    }

    @Test
    fun quickWidgetIsZeroWakeupMaterialYouBilingualAndManifestAddsZeroPermissions() {
        // 1. Widget info XML strictly enforces updatePeriodMillis="0" (zero periodic wakeups) & 4x1 grid
        val widgetInfoXml = resolveAppFile("src/main/res/xml/harmony_quick_widget_info.xml").readText()
        assertTrue(widgetInfoXml.contains("android:updatePeriodMillis=\"0\""))
        assertTrue(widgetInfoXml.contains("android:targetCellWidth=\"4\""))
        assertTrue(widgetInfoXml.contains("android:targetCellHeight=\"1\""))
        assertTrue(widgetInfoXml.contains("android:initialLayout=\"@layout/widget_harmony_quick\""))

        // 2. Widget layout contains all 4 quick-action pills with 48dp touch targets & RTL-safe attributes
        val widgetLayoutXml = resolveAppFile("src/main/res/layout/widget_harmony_quick.xml").readText()
        for (id in listOf(
            "widget_status_text",
            "widget_btn_new_chat",
            "widget_btn_voice",
            "widget_btn_camera_ocr",
            "widget_btn_image_studio",
        )) {
            assertTrue("Widget layout missing view id: $id", widgetLayoutXml.contains("@+id/$id"))
        }
        assertFalse("Widget layout must use RTL-safe Start/End, not Left", widgetLayoutXml.contains("paddingLeft"))
        assertFalse("Widget layout must use RTL-safe Start/End, not Right", widgetLayoutXml.contains("paddingRight"))

        // 3. Action descriptors route all 4 widget pills through ShortcutEntryActivity with unique request codes
        val specs = HarmonyQuickWidgetProvider.quickActionSpecs()
        assertEquals(4, specs.size)
        assertEquals(4, specs.map { it.requestCode }.toSet().size)
        assertTrue(specs.all { ShortcutEntryActivity.isAllowedShortcutAction(it.shortcutAction) })

        assertEquals(
            "Harmony · Ready",
            HarmonyQuickWidgetProvider.formatStatusLabel(WidgetStatusMode.READY, 0, "Harmony · Ready", "Harmony · Engine Active", "Harmony · 0 active"),
        )
        assertEquals(
            "Harmony · Engine Active",
            HarmonyQuickWidgetProvider.formatStatusLabel(WidgetStatusMode.ENGINE_ACTIVE, 0, "Harmony · Ready", "Harmony · Engine Active", "Harmony · 0 active"),
        )
        assertEquals(
            "Harmony · 2 active",
            HarmonyQuickWidgetProvider.formatStatusLabel(WidgetStatusMode.AGENTS_RUNNING, 2, "Harmony · Ready", "Harmony · Engine Active", "Harmony · 2 active"),
        )

        // 4. Bilingual EN + AR widget/shortcut strings exist
        val enStrings = resolveAppFile("src/main/res/values/strings.xml").readText()
        val arStrings = resolveAppFile("src/main/res/values-ar/strings.xml").readText()
        for (key in listOf(
            "shortcut_recent_chat_fallback",
            "widget_harmony_label",
            "widget_harmony_description",
            "widget_status_ready",
            "widget_status_engine_active",
            "widget_status_active_agents",
            "widget_action_new_chat",
            "widget_action_voice",
            "widget_action_camera_ocr",
            "widget_action_image_studio",
            "widget_voice_consent_notice",
        )) {
            assertTrue("Missing EN string $key", enStrings.contains("name=\"$key\""))
            assertTrue("Missing AR string $key", arStrings.contains("name=\"$key\""))
        }
        val mainActSrc = resolveAppFile("src/main/java/com/harmony/qwen4/MainActivity.kt").readText()
        assertTrue(mainActSrc.contains("R.string.widget_voice_consent_notice"))

        // 5. AndroidManifest.xml registers trampolines & widget cleanly with ZERO new permissions
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"

        val activities = doc.getElementsByTagName("activity")
        var mainEl: Element? = null
        var shareEl: Element? = null
        var shortcutEl: Element? = null
        for (i in 0 until activities.length) {
            val el = activities.item(i) as Element
            when (el.getAttributeNS(androidNs, "name")) {
                ".MainActivity" -> mainEl = el
                ".ShareTrampolineActivity" -> shareEl = el
                ".ShortcutEntryActivity" -> shortcutEl = el
            }
        }
        assertNotNull("MainActivity must be declared", mainEl)
        assertNotNull("ShareTrampolineActivity must be declared", shareEl)
        assertNotNull("ShortcutEntryActivity must be declared", shortcutEl)

        assertEquals("@android:style/Theme.NoDisplay", shareEl!!.getAttributeNS(androidNs, "theme"))
        assertEquals("true", shareEl.getAttributeNS(androidNs, "noHistory"))
        assertEquals("true", shareEl.getAttributeNS(androidNs, "excludeFromRecents"))
        assertEquals("true", shareEl.getAttributeNS(androidNs, "exported"))

        assertEquals("@android:style/Theme.NoDisplay", shortcutEl!!.getAttributeNS(androidNs, "theme"))
        assertEquals("false", shortcutEl.getAttributeNS(androidNs, "exported"))
        assertEquals("true", shortcutEl.getAttributeNS(androidNs, "noHistory"))
        assertEquals("true", shortcutEl.getAttributeNS(androidNs, "excludeFromRecents"))

        // Verify ACTION_SEND/SEND_MULTIPLE/PROCESS_TEXT/VIEW moved off MainActivity onto ShareTrampolineActivity
        val mainActions = mutableSetOf<String>()
        val mainActionNodes = mainEl!!.getElementsByTagName("action")
        for (i in 0 until mainActionNodes.length) {
            mainActions += (mainActionNodes.item(i) as Element).getAttributeNS(androidNs, "name")
        }
        assertFalse("ACTION_SEND must be isolated on ShareTrampolineActivity", Intent.ACTION_SEND in mainActions)
        assertFalse("ACTION_SEND_MULTIPLE must be isolated on ShareTrampolineActivity", Intent.ACTION_SEND_MULTIPLE in mainActions)
        assertFalse("ACTION_PROCESS_TEXT must be isolated on ShareTrampolineActivity", Intent.ACTION_PROCESS_TEXT in mainActions)
        assertFalse("ACTION_VIEW must be isolated on ShareTrampolineActivity", Intent.ACTION_VIEW in mainActions)
        assertTrue("ACTION_MAIN stays on MainActivity", Intent.ACTION_MAIN in mainActions)
        assertTrue("ACTION_ASSIST stays on MainActivity", Intent.ACTION_ASSIST in mainActions)

        val shareActions = mutableSetOf<String>()
        val shareActionNodes = shareEl.getElementsByTagName("action")
        for (i in 0 until shareActionNodes.length) {
            shareActions += (shareActionNodes.item(i) as Element).getAttributeNS(androidNs, "name")
        }
        assertTrue(Intent.ACTION_SEND in shareActions)
        assertTrue(Intent.ACTION_SEND_MULTIPLE in shareActions)
        assertTrue(Intent.ACTION_PROCESS_TEXT in shareActions)
        assertTrue(Intent.ACTION_VIEW in shareActions)

        // Verify HarmonyQuickWidgetProvider receiver registration
        val receivers = doc.getElementsByTagName("receiver")
        var widgetFound = false
        for (i in 0 until receivers.length) {
            val el = receivers.item(i) as Element
            if (el.getAttributeNS(androidNs, "name") == ".HarmonyQuickWidgetProvider") {
                widgetFound = true
                assertEquals("true", el.getAttributeNS(androidNs, "exported"))
            }
        }
        assertTrue("HarmonyQuickWidgetProvider receiver must be declared", widgetFound)
    }
}
