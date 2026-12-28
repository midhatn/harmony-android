// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.ClauseStreamSplitter
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.MultilingualSentenceSplitter
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.SentenceSpeechQueue
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.EngineStopDispatchMode
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HtpLifecycleGuardController
import com.harmony.qwen4.engine.HtpLifecycleGuardService
import com.harmony.qwen4.engine.HtpTeardownHooks
import com.harmony.qwen4.engine.HtpTeardownStep
import com.harmony.qwen4.engine.HtpTeardownTrigger
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.NdGuardRiskLevel
import com.harmony.qwen4.engine.NpuTenant
import com.harmony.qwen4.ocr.AlphaWhiteCompositor
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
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
import javax.xml.parsers.DocumentBuilderFactory

class V42HtpGuardNdGuardAlphaOcrSplitUnitTest {

    @Before
    fun setUp() {
        NdGuardNpuLease.shared.resetForTest()
    }

    @After
    fun tearDown() {
        NdGuardNpuLease.shared.resetForTest()
    }

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(
            File(relativePath),
            File("app", relativePath),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    // -------------------------------------------------------------------------
    // 1. Manifest & Zero-Extra-Permission Play Compliance (MobiInfer#766)
    // -------------------------------------------------------------------------

    @Test
    fun manifestRegistersHtpLifecycleGuardServiceWithStopWithTaskFalseAndZeroNewPermissions() {
        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)

        // Confirm HtpLifecycleGuardService is registered non-exported with stopWithTask="false"
        val services = doc.getElementsByTagName("service")
        var foundGuard = false
        for (i in 0 until services.length) {
            val attrs = services.item(i).attributes
            val name = attrs.getNamedItem("android:name")?.nodeValue.orEmpty()
            if (name == ".engine.HtpLifecycleGuardService") {
                foundGuard = true
                assertEquals("false", attrs.getNamedItem("android:exported")?.nodeValue)
                assertEquals("false", attrs.getNamedItem("android:stopWithTask")?.nodeValue)
                assertNull(
                    "HtpLifecycleGuardService must not declare foregroundServiceType",
                    attrs.getNamedItem("android:foregroundServiceType"),
                )
            }
        }
        assertTrue("HtpLifecycleGuardService must be declared in main AndroidManifest.xml", foundGuard)

        // Confirm exact +0 new permissions from PR #216 (10 main / 12 merged Play perms post-#215 SET_ALARM)
        // and 0 forbidden Play permissions.
        val perms = doc.getElementsByTagName("uses-permission")
        val declared = (0 until perms.length).mapNotNull {
            perms.item(it).attributes.getNamedItem("android:name")?.nodeValue
        }.toSet()
        val expectedMainPerms = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "android.permission.RUN_USER_INITIATED_JOBS",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.WAKE_LOCK",
            "android.permission.RECORD_AUDIO",
            "android.permission.MODIFY_AUDIO_SETTINGS",
            "com.android.alarm.permission.SET_ALARM",
        )
        assertEquals(
            "Main manifest permissions must remain strictly unchanged (+0 perms from PR #216)",
            expectedMainPerms,
            declared,
        )
    }

    // -------------------------------------------------------------------------
    // 2. Clean-Room MobiInfer#766: HtpLifecycleGuardController
    // -------------------------------------------------------------------------

    @Test
    fun onTaskRemovedExecutesOrderedCdspTeardownAndRevokesNpuLease() {
        var nowMs = 1_000L
        val lease = NdGuardNpuLease(clockMs = { nowMs })
        val events = mutableListOf<String>()
        val acq = lease.tryAcquire(NpuTenant.LLM_ENGINE, onRevoke = { events += "lease_cb" })
        assertTrue(acq.granted)

        val hooks = object : HtpTeardownHooks {
            override fun onHtpIfaceStop(trigger: HtpTeardownTrigger) {
                events += "htp_iface_stop:${trigger.wire}"
            }

            override fun onFastRpcMunmap(trigger: HtpTeardownTrigger) {
                events += "fastrpc_munmap:${trigger.wire}"
            }

            override fun onRpcMemFree(trigger: HtpTeardownTrigger) {
                events += "rpcmem_free:${trigger.wire}"
            }
        }

        val controller = HtpLifecycleGuardController(
            hooks = hooks,
            npuLease = lease,
            clockMs = { nowMs },
        )
        controller.markSessionActive()

        val receipt = controller.onTaskRemoved()
        assertTrue(receipt.executed)
        assertEquals(HtpTeardownTrigger.TASK_REMOVED, receipt.trigger)
        assertEquals(
            listOf(
                HtpTeardownStep.LEASE_REVOKED,
                HtpTeardownStep.HTP_IFACE_STOP,
                HtpTeardownStep.FASTRPC_MUNMAP,
                HtpTeardownStep.RPCMEM_FREE,
            ),
            receipt.steps,
        )
        assertEquals(
            listOf(
                "lease_cb",
                "htp_iface_stop:task_removed",
                "fastrpc_munmap:task_removed",
                "rpcmem_free:task_removed",
            ),
            events,
        )
        assertTrue("NPU lease must be idle after swipe-away teardown", lease.isIdle())
        assertFalse("Revoked token must no longer be active", lease.isTokenActive(acq.token))
    }

    @Test
    fun onTaskRemovedSkipsTeardownOnlyWhenHeadlessApiPersistenceExplicitlyEnabled() {
        var stopCount = 0
        val controller = HtpLifecycleGuardController(
            hooks = object : HtpTeardownHooks {
                override fun onHtpIfaceStop(trigger: HtpTeardownTrigger) { stopCount++ }
                override fun onFastRpcMunmap(trigger: HtpTeardownTrigger) {}
                override fun onRpcMemFree(trigger: HtpTeardownTrigger) {}
            },
            npuLease = NdGuardNpuLease(),
        )
        controller.markSessionActive(headlessApiPersistence = true)
        val receipt = controller.onTaskRemoved()
        assertFalse(receipt.executed)
        assertEquals("headless_api_persistence_enabled", receipt.skippedReason)
        assertEquals(0, stopCount)
    }

    @Test
    fun backgroundIdle60sTimerCancelsOnForegroundReturnAndUnloadsWhenExpired() {
        var scheduledDelayMs = -1L
        var scheduledAction: (() -> Unit)? = null
        var cancelledCount = 0
        val triggers = mutableListOf<HtpTeardownTrigger>()

        val controller = HtpLifecycleGuardController(
            hooks = object : HtpTeardownHooks {
                override fun onHtpIfaceStop(trigger: HtpTeardownTrigger) { triggers += trigger }
                override fun onFastRpcMunmap(trigger: HtpTeardownTrigger) {}
                override fun onRpcMemFree(trigger: HtpTeardownTrigger) {}
            },
            npuLease = NdGuardNpuLease(),
            scheduleDelay = { delayMs, action ->
                scheduledDelayMs = delayMs
                scheduledAction = action
                val captured = action
                return@HtpLifecycleGuardController {
                    cancelledCount++
                    if (scheduledAction === captured) scheduledAction = null
                }
            },
        )

        // Active session goes to background while busy -> timer NOT armed
        controller.markSessionActive()
        assertFalse(controller.onUiBackground(inferenceBusy = true, keepLoaded = false))
        assertFalse(controller.isBackgroundIdleTimerArmed)

        // Inference finishes while still backgrounded -> 60 s timer armed
        assertTrue(controller.updateRuntimeState(inferenceBusy = false))
        assertEquals(HtpLifecycleGuardController.DEFAULT_BACKGROUND_IDLE_UNLOAD_MS, scheduledDelayMs)
        assertTrue(controller.isBackgroundIdleTimerArmed)

        // Returning to foreground cancels timer cleanly (stale callback is a no-op)
        val staleAction = scheduledAction
        controller.onUiForeground()
        assertFalse(controller.isBackgroundIdleTimerArmed)
        assertEquals(1, cancelledCount)
        staleAction?.invoke()
        assertTrue("Stale timer callback must not trigger teardown", triggers.isEmpty())

        // Background again while idle -> let 60 s timer fire
        assertTrue(controller.onUiBackground(inferenceBusy = false, keepLoaded = false))
        assertNotNull(scheduledAction)
        scheduledAction?.invoke()
        assertEquals(listOf(HtpTeardownTrigger.BACKGROUND_IDLE_60S), triggers)
        assertEquals(HtpTeardownTrigger.BACKGROUND_IDLE_60S, controller.lastTeardownTrigger)
    }

    @Test
    fun thermalStatusCriticalPreemptivelyUnloadsEvenWhileForegrounded() {
        val lease = NdGuardNpuLease()
        val acq = lease.tryAcquire(NpuTenant.LLM_ENGINE)
        assertTrue(acq.granted)
        val triggers = mutableListOf<HtpTeardownTrigger>()
        val controller = HtpLifecycleGuardController(
            hooks = object : HtpTeardownHooks {
                override fun onHtpIfaceStop(trigger: HtpTeardownTrigger) { triggers += trigger }
                override fun onFastRpcMunmap(trigger: HtpTeardownTrigger) {}
                override fun onRpcMemFree(trigger: HtpTeardownTrigger) {}
            },
            npuLease = lease,
        )
        controller.markSessionActive()

        // NONE..SEVERE and unknown out-of-range codes must NOT unload prematurely
        for (status in listOf(
            PowerManager.THERMAL_STATUS_NONE,
            PowerManager.THERMAL_STATUS_LIGHT,
            PowerManager.THERMAL_STATUS_MODERATE,
            PowerManager.THERMAL_STATUS_SEVERE,
            -1,
            99,
        )) {
            val r = controller.onThermalStatusChanged(status)
            assertFalse("Status $status must not trigger CRITICAL unload", r.executed)
        }
        assertTrue(triggers.isEmpty())
        assertTrue(lease.isOwnedBy(NpuTenant.LLM_ENGINE))

        // API 29+ THERMAL_STATUS_CRITICAL immediately revokes lease & runs ordered teardown
        val crit = controller.onThermalStatusChanged(PowerManager.THERMAL_STATUS_CRITICAL)
        assertTrue(crit.executed)
        assertEquals(HtpTeardownTrigger.THERMAL_CRITICAL, crit.trigger)
        assertEquals(listOf(HtpTeardownTrigger.THERMAL_CRITICAL), triggers)
        assertTrue(lease.isIdle())

        // New acquisitions remain blocked while silicon is still CRITICAL
        val blocked = lease.tryAcquire(NpuTenant.LLM_ENGINE)
        assertFalse(blocked.granted)
        assertEquals(NdGuardRiskLevel.CRITICAL_UNLOAD, blocked.riskLevel)
    }

    // -------------------------------------------------------------------------
    // 3. Clean-Room NDGuard (arXiv:2612.40881): Single-Owner NPU Lease Guard
    // -------------------------------------------------------------------------

    @Test
    fun ndGuardEnforcesSingleOwnerMutualExclusionEpochFencingAndBurstRiskGating() {
        var nowMs = 10_000L
        val lease = NdGuardNpuLease(clockMs = { nowMs })

        // 1. Single-owner mutual exclusion: LLM owns NPU -> IMAGE_DIT & OCR_HMX denied
        val llm = lease.tryAcquire(NpuTenant.LLM_ENGINE)
        assertTrue(llm.granted)
        val imgDenied = lease.tryAcquire(NpuTenant.IMAGE_DIT)
        assertFalse(imgDenied.granted)
        assertEquals(NpuTenant.LLM_ENGINE, imgDenied.activeOwner)
        assertFalse(lease.canAcquireSecondary(nowMs))

        // 2. Monotonic epoch fencing: preempt LLM -> grant IMAGE_DIT -> stale LLM release fails safely
        val revoked = lease.preemptAndRevoke("handoff_to_image")
        assertEquals(NpuTenant.LLM_ENGINE, revoked)
        val img = lease.tryAcquire(NpuTenant.IMAGE_DIT)
        assertTrue(img.granted)
        assertFalse("Stale token release must fail", lease.release(llm.token))
        assertTrue("Active IMAGE_DIT lease must stay intact", lease.isOwnedBy(NpuTenant.IMAGE_DIT))
        assertTrue(lease.release(img.token))
        assertTrue(lease.isIdle())

        // 3. NDGuard back-to-back long prompt burst -> ELEVATED blocks secondary tenants
        lease.recordInferenceTurn(promptTokens = 4_096, nowMs = nowMs)
        nowMs += 5_000L
        val burstSnap = lease.recordInferenceTurn(promptTokens = 3_072, nowMs = nowMs)
        assertEquals(NdGuardRiskLevel.ELEVATED, burstSnap.riskLevel)
        assertFalse(lease.canAcquireSecondary(nowMs))
        val ocrBlocked = lease.tryAcquire(NpuTenant.OCR_HMX, nowMs = nowMs)
        assertFalse("Secondary OCR_HMX must be blocked during NDGuard burst", ocrBlocked.granted)
        // Primary LLM still allowed single-owner under ELEVATED
        val llmOk = lease.tryAcquire(NpuTenant.LLM_ENGINE, nowMs = nowMs)
        assertTrue(llmOk.granted)
        assertTrue(lease.release(llmOk.token))

        // 4. SEVERE thermal -> HIGH_CONTENTION flags deterministic CPU fallback
        val severeSnap = lease.onThermalStatusChanged(PowerManager.THERMAL_STATUS_SEVERE, nowMs = nowMs)
        assertEquals(NdGuardRiskLevel.HIGH_CONTENTION, severeSnap.riskLevel)
        assertTrue(severeSnap.forceDeterministicCpuFallback)
        assertFalse(severeSnap.shouldPreemptUnload)
        assertFalse(lease.canAcquireSecondary(nowMs))
    }

    @Test
    fun idleOnTaskRemovedAndThermalCriticalNeverColdSpawnEngine() {
        var hookCalls = 0
        val lease = NdGuardNpuLease()
        val controller = HtpLifecycleGuardController(
            hooks = object : HtpTeardownHooks {
                override fun onHtpIfaceStop(trigger: HtpTeardownTrigger) { hookCalls++ }
                override fun onFastRpcMunmap(trigger: HtpTeardownTrigger) { hookCalls++ }
                override fun onRpcMemFree(trigger: HtpTeardownTrigger) { hookCalls++ }
            },
            npuLease = lease,
        )

        // Fresh onboarding / Preview Mode (no active engine session, NPU lease idle):
        // Swiping away from Recents must NOT execute teardown hooks or cold-spawn :engine!
        val swipeIdle = controller.onTaskRemoved()
        assertFalse(swipeIdle.executed)
        assertEquals("no_active_session", swipeIdle.skippedReason)
        assertEquals(0, hookCalls)

        // Thermal CRITICAL while idle still records CRITICAL into NdGuard (blocking future starts)
        // without cold-spawning :engine!
        val thermIdle = controller.onThermalStatusChanged(PowerManager.THERMAL_STATUS_CRITICAL)
        assertFalse(thermIdle.executed)
        assertEquals("no_active_session", thermIdle.skippedReason)
        assertEquals(0, hookCalls)
        assertEquals(NdGuardRiskLevel.CRITICAL_UNLOAD, lease.snapshot().riskLevel)
    }

    @Test
    fun dispatchEngineStopSkipsWhenNotRunningAndUsesBackgroundSafeStopServiceFallback() {
        var startCalls = 0
        var stopServiceCalls = 0

        // 1. :engine process not running -> SKIPPED_NOT_RUNNING (0 startService / 0 stopService IPC!)
        val skipped = HtpLifecycleGuardService.dispatchEngineStop(
            trigger = HtpTeardownTrigger.TASK_REMOVED,
            isEngineRunningCheck = { false },
            startServiceStopFn = { startCalls++ },
            stopServiceFn = {
                stopServiceCalls++
                true
            },
        )
        assertEquals(EngineStopDispatchMode.SKIPPED_NOT_RUNNING, skipped)
        assertEquals(0, startCalls)
        assertEquals(0, stopServiceCalls)

        // 2. BACKGROUND_IDLE_60S while :engine IS running -> unbinds bound client BEFORE background-safe stopService()
        val stopOrder = mutableListOf<String>()
        val direct = HtpLifecycleGuardService.dispatchEngineStop(
            trigger = HtpTeardownTrigger.BACKGROUND_IDLE_60S,
            isEngineRunningCheck = { true },
            startServiceStopFn = { startCalls++ },
            stopServiceFn = {
                stopOrder += "stopService"
                stopServiceCalls++
                true
            },
            onBeforeStopService = { stopOrder += "unbindClient" },
        )
        assertEquals(EngineStopDispatchMode.STOP_SERVICE_DIRECT, direct)
        assertEquals(listOf("unbindClient", "stopService"), stopOrder)
        assertEquals(0, startCalls)
        assertEquals(1, stopServiceCalls)

        // 3. TASK_REMOVED when startService() throws BackgroundServiceStartNotAllowedException -> stopService fallback!
        val fallback = HtpLifecycleGuardService.dispatchEngineStop(
            trigger = HtpTeardownTrigger.TASK_REMOVED,
            isEngineRunningCheck = { true },
            startServiceStopFn = {
                startCalls++
                throw IllegalStateException("BackgroundServiceStartNotAllowedException")
            },
            stopServiceFn = {
                stopServiceCalls++
                true
            },
        )
        assertEquals(EngineStopDispatchMode.STOP_SERVICE_FALLBACK, fallback)
        assertEquals(1, startCalls)
        assertEquals(2, stopServiceCalls)

        // 4. TASK_REMOVED when startService() succeeds -> START_SERVICE_STOP
        val graceful = HtpLifecycleGuardService.dispatchEngineStop(
            trigger = HtpTeardownTrigger.TASK_REMOVED,
            isEngineRunningCheck = { true },
            startServiceStopFn = { startCalls++ },
            stopServiceFn = {
                stopServiceCalls++
                true
            },
        )
        assertEquals(EngineStopDispatchMode.START_SERVICE_STOP, graceful)
        assertEquals(2, startCalls)
        assertEquals(2, stopServiceCalls)
    }

    @Test
    fun ndGuardCrossProcessBroadcastSyncBlocksAppWaraqaHmxAndPreemptsSecondaryOwner() {
        var nowMs = 5_000L
        val engineLease = NdGuardNpuLease(clockMs = { nowMs })
        val appLease = NdGuardNpuLease.shared
        appLease.resetForTest()

        // Suppose :app currently holds secondary OCR_HMX before :engine acquires LLM_ENGINE
        var ocrRevoked = false
        val ocrAcq = appLease.tryAcquire(NpuTenant.OCR_HMX, onRevoke = { ocrRevoked = true }, nowMs = nowMs)
        assertTrue(ocrAcq.granted)

        // :engine acquires LLM_ENGINE and broadcasts state JSON
        val engAcq = engineLease.tryAcquire(NpuTenant.LLM_ENGINE, nowMs = nowMs)
        assertTrue(engAcq.granted)
        val payload = JSONObject().apply {
            put("running", true)
            put("attached_external", false)
            engineLease.writeSnapshotToJson(this, nowMs = nowMs)
        }.toString()

        // :app receives ACTION_ENGINE_STATE_BROADCAST -> syncs remote ownership & preempts local OCR_HMX!
        val synced = appLease.syncFromStateBroadcastJson(payload, nowMs = nowMs)
        assertNotNull(synced)
        assertTrue("Local secondary OCR_HMX must be preempted when :engine acquires LLM_ENGINE", ocrRevoked)
        assertEquals(NpuTenant.LLM_ENGINE, synced!!.owner)
        assertFalse(appLease.canAcquireSecondary(nowMs))

        val stubBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 1L
            override fun initEx(q4ocrPath: String, numThreads: Int, dspLibDir: String?): Long = 2L
            override fun destroy(handle: Long) {}
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String = "{}"
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
        }
        val ocrMgr = WaraqaOcrSessionManager(backend = stubBackend, isNpuIdleProvider = { true })
        assertNull("Waraqa OCR in :app must fail closed to CPU while :engine mirrors LLM_ENGINE", ocrMgr.resolveEffectiveDspLibDir("/dsp/v81"))

        // :engine stops & broadcasts idle -> :app clears mirror & restores HMX availability
        engineLease.preemptAndRevoke("engine_stopped")
        val stopPayload = JSONObject().apply {
            put("running", false)
            engineLease.writeSnapshotToJson(this, nowMs = nowMs + 100L)
        }.toString()
        val cleared = appLease.syncFromStateBroadcastJson(stopPayload, nowMs = nowMs + 100L)
        assertNotNull(cleared)
        assertNull(cleared!!.owner)
        assertTrue(appLease.isIdle())
        assertEquals("/dsp/v81", ocrMgr.resolveEffectiveDspLibDir("/dsp/v81"))
    }

    @Test
    fun preStartNpuGateBlocksCriticalThermalBeforeDspStartAndFallsBackToCpuWhenBusy() {
        val lease = NdGuardNpuLease()

        // 1. Nominal thermal -> grants LLM_ENGINE lease & preserves dspDir BEFORE safeStartServer()
        val ok = HarmonyEngineService.evaluatePreStartNpuGate(
            requestedDspDir = "/dsp/v81",
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            npuLease = lease,
        )
        assertTrue(ok.allowStart)
        assertEquals("/dsp/v81", ok.effectiveDspDir)
        assertNotNull(ok.token)
        assertTrue(lease.isOwnedBy(NpuTenant.LLM_ENGINE))
        lease.release(ok.token)

        // 2. Another tenant owns NPU (IMAGE_DIT) -> fails closed to CPU fallback (effectiveDspDir == "")
        val imgTok = lease.tryAcquire(NpuTenant.IMAGE_DIT).token
        val cpuFallback = HarmonyEngineService.evaluatePreStartNpuGate(
            requestedDspDir = "/dsp/v81",
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            npuLease = lease,
        )
        assertTrue(cpuFallback.allowStart)
        assertEquals("", cpuFallback.effectiveDspDir)
        assertNull(cpuFallback.token)
        lease.release(imgTok)

        // 3. THERMAL_STATUS_CRITICAL -> fails closed BEFORE calling safeStartServer()!
        val blocked = HarmonyEngineService.evaluatePreStartNpuGate(
            requestedDspDir = "/dsp/v81",
            thermalStatus = PowerManager.THERMAL_STATUS_CRITICAL,
            npuLease = lease,
        )
        assertFalse(blocked.allowStart)
        assertEquals("", blocked.effectiveDspDir)
        assertNull(blocked.token)
        assertEquals(NdGuardRiskLevel.CRITICAL_UNLOAD, blocked.riskLevel)
        assertEquals("Harmony Thermal Guard", blocked.failureTitle)

        // 4. Local prompt token estimator drives >= 2,048-token NDGuard burst threshold cleanly
        val longPrompt = "أ".repeat(6_200)
        val estTokens = HarmonyApiClient.estimateLocalPromptTokens(
            listOf(WireChatMessage(role = "user", content = longPrompt)),
        )
        assertTrue("Long prompt must exceed 2048-token NDGuard threshold (got $estTokens)", estTokens >= NdGuardNpuLease.DEFAULT_LONG_PROMPT_TOKEN_THRESHOLD)
    }

    @Test
    fun waraqaOcrSessionManagerRespectsNdGuardSharedLeaseBeforeUsingHmx() {
        val stubBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 1L
            override fun initEx(q4ocrPath: String, numThreads: Int, dspLibDir: String?): Long = 2L
            override fun destroy(handle: Long) {}
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String = "{}"
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
        }
        val mgr = WaraqaOcrSessionManager(
            backend = stubBackend,
            isNpuIdleProvider = { true },
        )
        // Idle + NOMINAL -> HMX dsp dir allowed
        assertEquals("/dsp/v81", mgr.resolveEffectiveDspLibDir("/dsp/v81"))

        // Primary LLM holds NdGuard lease -> OCR fails closed to CPU (null dsp dir)
        val tok = NdGuardNpuLease.shared.tryAcquire(NpuTenant.LLM_ENGINE).token
        assertNull(mgr.resolveEffectiveDspLibDir("/dsp/v81"))
        NdGuardNpuLease.shared.release(tok)
        assertEquals("/dsp/v81", mgr.resolveEffectiveDspLibDir("/dsp/v81"))
    }

    // -------------------------------------------------------------------------
    // 4. Clean-Room cactus#233: White-Composite Alpha PNGs Before OCR / Vision
    // -------------------------------------------------------------------------

    @Test
    fun alphaWhiteCompositorPreserves228AntialiasedDarkInkShadesInsteadOfBlackCollapse() {
        // Synthetic cactus#233 reproducer: black ink (RGB = 0,0,0) on transparent canvas with 228 alpha levels
        val width = 228
        val height = 1
        val srcPixels = IntArray(width) { x ->
            val alpha = x // 0 (fully transparent) .. 227 (antialiased ink edge -> dark core)
            (alpha shl 24) // RGB = (0, 0, 0)
        }

        // Baseline bug: dropping alpha directly collapses all 228 pixels to a single black shade (0x000000)!
        assertEquals(1, AlphaWhiteCompositor.countDistinctRgbShades(srcPixels))
        assertTrue(AlphaWhiteCompositor.hasAnyTransparentPixel(srcPixels))

        // Fix: white-compositing preserves all 228 shades and turns alpha=0 into opaque white (0xFFFFFFFF)
        val composited = AlphaWhiteCompositor.compositeArgbPixelsOnWhite(srcPixels, width, height)
        assertEquals(228, AlphaWhiteCompositor.countDistinctRgbShades(composited))
        assertFalse(AlphaWhiteCompositor.hasAnyTransparentPixel(composited))
        assertEquals(AlphaWhiteCompositor.OPAQUE_WHITE_ARGB, composited[0])
        // Mid-alpha (a=128) black ink over white -> round((0*128 + 255*127 + 127)/255) = 127 -> 0xFF7F7F7F
        assertEquals(0xFF7F7F7F.toInt(), composited[128])
        // Full opaque black ink stays pure black (0xFF000000)
        val solidBlack = AlphaWhiteCompositor.compositeArgbPixelsOnWhite(intArrayOf(0xFF000000.toInt()), 1, 1)
        assertEquals(0xFF000000.toInt(), solidBlack[0])
    }

    @Test
    fun alphaWhiteCompositorHandlesStraightAndPremultipliedRgbaInPlace() {
        // Straight RGBA: pixel 0 transparent black, pixel 1 50% red (200,0,0,128), pixel 2 opaque green
        val straight = byteArrayOf(
            0, 0, 0, 0,
            200.toByte(), 0, 0, 128.toByte(),
            0, 200.toByte(), 0, 255.toByte(),
        )
        AlphaWhiteCompositor.compositeRgbaBytesOnWhiteInPlace(straight, premultiplied = false)
        assertEquals(255, straight[0].toInt() and 0xFF)
        assertEquals(255, straight[1].toInt() and 0xFF)
        assertEquals(255, straight[2].toInt() and 0xFF)
        assertEquals(255, straight[3].toInt() and 0xFF)
        // Red channel: (200*128 + 255*127 + 127)/255 = 227; G/B channels: 127
        assertEquals(227, straight[4].toInt() and 0xFF)
        assertEquals(127, straight[5].toInt() and 0xFF)
        assertEquals(127, straight[6].toInt() and 0xFF)
        assertEquals(255, straight[7].toInt() and 0xFF)
        // Opaque pixel unchanged
        assertEquals(0, straight[8].toInt() and 0xFF)
        assertEquals(200, straight[9].toInt() and 0xFF)
        assertEquals(0, straight[10].toInt() and 0xFF)

        // Premultiplied RGBA: transparent pixel (0,0,0,0) -> (255,255,255,255), half-alpha black (0,0,0,128) -> (127,127,127,255)
        val premul = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 128.toByte())
        AlphaWhiteCompositor.compositeRgbaBytesOnWhiteInPlace(premul, premultiplied = true)
        assertEquals(255, premul[0].toInt() and 0xFF)
        assertEquals(127, premul[4].toInt() and 0xFF)
        assertEquals(255, premul[7].toInt() and 0xFF)
    }

    // -------------------------------------------------------------------------
    // 5. Clean-Room sherpa-onnx#4601: Arabic ؟, Urdu ۔, Hindi/Bengali । Splitting
    // -------------------------------------------------------------------------

    @Test
    fun multilingualSplitterRecognizesArabicQuestionUrduStopAndHindiDandaOverAbbreviationPeriods() {
        // Exact sherpa-onnx#4601 Hindi regression: danda `।` takes precedence over `डॉ.` abbreviation!
        val hindi = "डॉ. राव आए। वे कल जाएंगे।"
        val hindiChunks = MultilingualSentenceSplitter.splitLongTextAtSentenceEnds(hindi, maxLen = 14)
        assertEquals(listOf("डॉ. राव आए।", "वे कल जाएंगे।"), hindiChunks)

        // Arabic `؟` + short title abbreviation `د.`: must NOT cut right after `د.`, splits cleanly at `؟`!
        val arabic = "د. أحمد وصل؟ نعم وصل الآن."
        val arabicChunks = MultilingualSentenceSplitter.splitLongTextAtSentenceEnds(arabic, maxLen = 14)
        assertEquals(listOf("د. أحمد وصل؟", "نعم وصل الآن."), arabicChunks)

        // Urdu full stop `۔` (U+06D4) splits at sentence boundary
        val urdu = "یہ پہلا جملہ ہے۔ یہ دوسرا جملہ ہے۔"
        val urduChunks = MultilingualSentenceSplitter.splitLongTextAtSentenceEnds(urdu, maxLen = 18)
        assertEquals(listOf("یہ پہلا جملہ ہے۔", "یہ دوسرا جملہ ہے۔"), urduChunks)

        // Bengali danda `।` splits at sentence boundary
        val bengali = "আমি বাড়ি যাচ্ছি। তুমি কখন আসবে?"
        val bengaliChunks = MultilingualSentenceSplitter.splitLongTextAtSentenceEnds(bengali, maxLen = 20)
        assertEquals(listOf("আমি বাড়ি যাচ্ছি।", "তুমি কখন আসবে?"), bengaliChunks)
    }

    @Test
    fun clauseStreamSplitterAndOfflineTtsPreserveArabicUrduHindiSentenceBoundaries() {
        val splitter = ClauseStreamSplitter(softClauseMinChars = 24, hardClauseMaxChars = 60)
        val out = mutableListOf<String>()
        out += splitter.pushDelta("د. سَامِي هَلْ أَنْتَ هُنَا؟ ")
        out += splitter.pushDelta("یہ اُردو جملہ مکمل ہے۔ ")
        out += splitter.pushDelta("डॉ. राव आए। वे कल जाएंगे।")
        out += splitter.flush()

        assertEquals(4, out.size)
        assertEquals("د. سَامِي هَلْ أَنْتَ هُنَا؟", out[0])
        assertEquals("یہ اُردو جملہ مکمل ہے۔", out[1])
        assertEquals("डॉ. राव आए।", out[2])
        assertEquals("वे कल जाएंगे।", out[3])

        // SentenceSpeechQueue also handles `؟`, `۔`, `।` cleanly without splitting after `डॉ.`
        val queue = SentenceSpeechQueue()
        val spoken = queue.pushDelta("डॉ. राव आए। یہ مکمل ہے۔ هَلْ فَهِمْتَ؟ ")
        assertEquals(listOf("डॉ. राव आए।", "یہ مکمل ہے۔", "هَلْ فَهِمْتَ؟"), spoken)

        // OfflineTtsController.splitIntoTtsChunks respects Arabic `؟` on long text > 100 chars
        val longArabic = "هَلْ يُمْكِنُ تَشْغِيلُ هَارْمُونِي بِدُونِ إِنْتَرْنِت عَلَى الهَاتِفِ؟ " +
            "نَعَمْ يَعْمَلُ النِّظَامُ بِالكَامِلِ مَحَلِّيًّا بِدُونِ أَيِّ اتِّصَالٍ خَارِجِيٍّ."
        val ttsChunks = OfflineTtsController.splitIntoTtsChunks(longArabic, maxChunkLen = 100)
        assertEquals(2, ttsChunks.size)
        assertTrue("First chunk must end cleanly at Arabic ؟: ${ttsChunks[0]}", ttsChunks[0].endsWith("؟"))
    }
}
