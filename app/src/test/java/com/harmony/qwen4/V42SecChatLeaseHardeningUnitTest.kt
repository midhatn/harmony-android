// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.app.ApplicationExitInfo
import android.content.ComponentCallbacks2
import android.os.PowerManager
import com.harmony.qwen4.data.ChatStreamEvent
import com.harmony.qwen4.data.DiagnosticReportBuilder
import com.harmony.qwen4.data.DiagnosticsReportBuilder
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.LocalLscFusedSearch
import com.harmony.qwen4.data.LocalScrubbingNotesStore
import com.harmony.qwen4.data.LscSourceKind
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryExtractor
import com.harmony.qwen4.data.QuranQuoteGuard
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.UserNotesClient
import com.harmony.qwen4.data.UserNotesHttpTransport
import com.harmony.qwen4.data.VitCritiqueOutcome
import com.harmony.qwen4.data.VitCritiqueResult
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.BoundedWakeLockGracePolicy
import com.harmony.qwen4.engine.EarnedRecoveryThermalGate
import com.harmony.qwen4.engine.EngineExitKind
import com.harmony.qwen4.engine.EngineLkgConfigStore
import com.harmony.qwen4.engine.EngineLkgSessionHook
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HistoricalEngineExit
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.MemoryPressureController
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.ThermalGateSample
import com.harmony.qwen4.engine.TrimDispatchOutcome
import com.harmony.qwen4.mcp.McpPolicyProfile
import com.harmony.qwen4.mcp.McpRiskTier
import com.harmony.qwen4.mcp.McpToolApprovalRequest
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.service.ApprovalTicketRegistry
import com.harmony.qwen4.service.HarmonyAvVideoBackend
import com.harmony.qwen4.service.HarmonyAvVideoNative
import com.harmony.qwen4.service.HarmonyAvVideoSession
import com.harmony.qwen4.service.HarmonyNotificationCenter
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import com.harmony.qwen4.service.KeepAliveLifecycleCoordinator
import com.harmony.qwen4.ui.ChatMessage
import com.harmony.qwen4.ui.HarmonyViewModel
import com.harmony.qwen4.video.ActiveVideoHandle
import com.harmony.qwen4.video.AudioVisualVideoAnalyzer
import com.harmony.qwen4.video.VideoZoomToolset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Comprehensive JVM regression unit tests covering Gate-Zero Android issues:
 * `#200` (WakeLock grace re-entry, stop-fence, LKG historical exit, ApprovalTicket pruning/IDs,
 * 4K/8K burst OOM, AV/Incognito cache sweep, AvVideoSession close wait, VideoZoom URI confinement,
 * HardwareLeaseScheduler concurrency/thermal clock),
 * `#205` (`MemoryPressureController` UI_HIDDEN race),
 * `#206` (Base64 OOM cap, Incognito collateral Office preservation, pure-Kotlin IPv6 / zero DNS),
 * `#208` (`forkConversationFrom` compaction seq remap, LSC cold-start delete/streaming, Arabic
 * `MemoryExtractor` question false-save prevention, Notes crash recovery & fallback sync,
 * `CancellationException` propagation),
 * `#209` (Illustrated artifact ViT fail-closed, SAF `.q4sc.json` ELF rejection & pre-publish
 * validation, `yunet_q8.q4aud` / `q4ac_v7_gsp.bin` / `.q4qr.manifest.json`, `.q4img` min size,
 * OkHttp `followRedirects(false)`, SSE error & line cap, ViT empty-attachment fail-closed,
 * `self_heal_regen` original reference, Arabic override precedence, `prepareSerialTeam` DEMO_REPLAY).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class V42SecChatLeaseHardeningUnitTest {

    // ---- #200 P1-1: WakeLock grace -> busy re-entry renewal ----

    @Test
    fun wakeLockGraceReEntryToBusyTriggersRenewalToFullTimeout() {
        val policy = BoundedWakeLockGracePolicy(graceWindowMs = 6_000L, activeTimeoutMs = 600_000L)
        // Busy at t=1000
        val d1 = policy.evaluate(engineRunning = true, baseShouldHold = true, explicitStop = false, nowElapsedMs = 1_000L)
        assertTrue(d1.shouldHold && !d1.inGraceWindow)
        // Idle at t=2000 -> enters 6s grace
        val d2 = policy.evaluate(engineRunning = true, baseShouldHold = false, explicitStop = false, nowElapsedMs = 2_000L)
        assertTrue(d2.shouldHold && d2.inGraceWindow)
        assertTrue(
            BoundedWakeLockGracePolicy.shouldRenewWakeLock(
                isHeld = true,
                inGraceWindow = d2.inGraceWindow,
                wasInGraceWindow = false,
                nowElapsedMs = 2_000L,
                lastAcquireElapsedMs = 1_000L,
                renewIntervalMs = 300_000L,
            ),
        )
        // Busy again at t=4000 (within 6s grace, well below 5 min renew interval!) -> MUST renew back to 600s!
        val d3 = policy.evaluate(engineRunning = true, baseShouldHold = true, explicitStop = false, nowElapsedMs = 4_000L)
        assertTrue(d3.shouldHold && !d3.inGraceWindow && d3.acquireTimeoutMs == 600_000L)
        assertTrue(
            "grace -> busy re-entry must renew WakeLock back to 10 min timeout",
            BoundedWakeLockGracePolicy.shouldRenewWakeLock(
                isHeld = true,
                inGraceWindow = d3.inGraceWindow,
                wasInGraceWindow = true,
                nowElapsedMs = 4_000L,
                lastAcquireElapsedMs = 2_000L,
                renewIntervalMs = 300_000L,
            ),
        )
    }

    // ---- #200 P1-2: KeepAliveLifecycleCoordinator generation-fenced stop ----

    @Test
    fun keepAliveReleaseFencedIgnoresStaleStopAfterConcurrentAcquire() {
        val coord = KeepAliveLifecycleCoordinator()
        assertTrue(coord.acquire { true })
        val gen1 = coord.currentGenerationId
        assertTrue(coord.onServiceStartCommand(false, gen1, promoteForeground = { true }, stopAndRemoveSelf = {}))

        var capturedStopGen = -1L
        coord.releaseFenced { g -> capturedStopGen = g }
        assertEquals(gen1, capturedStopGen)

        // New stream acquires concurrently before ACTION_STOP(gen1) executes
        assertTrue(coord.acquire { true })
        val gen2 = coord.currentGenerationId
        assertTrue(gen2 > gen1)

        var stopped = false
        val stayedActive = coord.onServiceStartCommand(
            forceStopAction = true,
            expectedGeneration = capturedStopGen,
            promoteForeground = { true },
            stopAndRemoveSelf = { stopped = true },
        )
        assertTrue("Stale ACTION_STOP(gen1) must NOT kill gen2", stayedActive)
        assertFalse(stopped)
    }

    // ---- #200 P2-3: LKG Process-2 historical exit reconciliation & ApprovalTicketRegistry ----

    @Test
    fun lkgCrossProcessHistoricalExitRespectsPersistedHealthyBoot() {
        val tmpDir = Files.createTempDirectory("harmony_lkg_p2_test").toFile()
        try {
            val clock = AtomicLong(1_000L)
            val wall = AtomicLong(1_700_000_000_000L)
            val cfg = HarmonyEngineService.StartConfig(
                modelPath = "/models/trunk.q4rm",
                engramPath = "/models/engram.q4e",
                tokenizerPath = "/models/tokenizer.json",
                dflash2Path = "",
                visionPath = "",
                bindHost = "127.0.0.1",
                port = 8080,
                apiKey = "",
                maxContext = 4096,
                ramBudgetMb = 4096,
                enableShortlist = true,
                moeTier2Mode = "auto",
            )

            // Process 1: boots and reaches healthy uptime (> 2 min)
            val store1 = EngineLkgConfigStore(
                storageDir = tmpDir,
                clockMs = { clock.get() },
                wallClockMs = { wall.get() },
            )
            val hook1 = EngineLkgSessionHook(store1)
            hook1.beginLaunch(cfg)
            clock.addAndGet(130_000L)
            wall.addAndGet(130_000L)
            assertTrue(hook1.onHealthyHeartbeat(true))

            // Process 1 crashes hours later; Process 2 opens fresh EngineLkgConfigStore and reconciles
            val crashWall = wall.addAndGet(3_600_000L)
            val store2 = EngineLkgConfigStore(
                storageDir = tmpDir,
                clockMs = { 500L }, // Fresh process monotonic clock
                wallClockMs = { crashWall + 5_000L },
            )
            val hook2 = EngineLkgSessionHook(store2)
            hook2.reconcileHistoricalExits(
                exits = listOf(
                    HistoricalEngineExit(
                        processName = "com.harmony.qwen4:engine",
                        reason = ApplicationExitInfo.REASON_CRASH_NATIVE,
                        timestampMs = crashWall,
                    ),
                ),
                engineProcessName = "com.harmony.qwen4:engine",
                lastHandledTimestampMs = 0L,
            )
            assertEquals(
                "Late crash after healthy uptime must NOT increment startup crash strikes",
                0,
                store2.readState().consecutiveStartupCrashes,
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun approvalTicketRegistryPrunesExpiredAndAllocatesNonCollidingNotificationIds() {
        val clock = AtomicLong(10_000L)
        val reg = ApprovalTicketRegistry(clockMs = { clock.get() }, ticketTtlMs = 5_000L)
        val req1 = McpToolApprovalRequest(
            requestId = "req_old",
            serverId = "srv",
            serverName = "srv",
            toolName = "tool",
            riskTier = McpRiskTier.STANDARD_WRITE,
            policyProfile = McpPolicyProfile.BALANCED,
            redactedArgsJson = "{}",
        )
        val req2 = McpToolApprovalRequest(
            requestId = "req_new",
            serverId = "srv",
            serverName = "srv",
            toolName = "tool",
            riskTier = McpRiskTier.STANDARD_WRITE,
            policyProfile = McpPolicyProfile.BALANCED,
            redactedArgsJson = "{}",
        )
        reg.registerTicket(req1, isArabic = false) {}
        assertEquals(1, reg.peekAllActiveTickets().size)

        clock.addAndGet(10_000L) // req1 is now expired
        reg.registerTicket(req2, isArabic = false) {}
        assertNull("Expired ticket must be pruned on next registerTicket", reg.peekTicket("req_old"))
        assertEquals(1, reg.peekAllActiveTickets().size)

        // Verify > 300 distinct requestIds receive strictly unique notification IDs (no 300-bucket collision)
        val ids = (1..350).map { HarmonyNotificationCenter.approvalNotificationId("v42_unique_req_$it") }.toSet()
        assertEquals(350, ids.size)
    }

    // ---- #200 P1-4: 4K / 8K burst allocation OOM & Int32 overflow prevention ----

    @Test
    fun burstDimensionPlannerClamps4kAnd8kWithin32MiBBudgetWithoutIntOverflow() {
        val d4k = AudioVisualVideoAnalyzer.computeBoundedBurstDimensions(
            rawWidth = 3840,
            rawHeight = 2160,
            targetWidth = 320,
            targetHeight = 240,
            nFrames = 30,
        )
        assertNotNull(d4k)
        assertTrue(d4k!!.first <= 320 && d4k.second <= 240)
        assertTrue(d4k.first.toLong() * d4k.second.toLong() * 3L * 30L <= 32L * 1024L * 1024L)

        // Even if caller asks for huge target dims on 8K x 30 frames (would overflow Int32!), budget caps it safely!
        val d8k = AudioVisualVideoAnalyzer.computeBoundedBurstDimensions(
            rawWidth = 7680,
            rawHeight = 4320,
            targetWidth = 7680,
            targetHeight = 4320,
            nFrames = 30,
        )
        assertNotNull(d8k)
        val totalBytes = d8k!!.first.toLong() * d8k.second.toLong() * 3L * 30L
        assertTrue("8K x 30 frames must stay <= 32 MiB (got $totalBytes)", totalBytes in 1L..(32L * 1024L * 1024L))
    }

    // ---- #200 P1-5 & #206 P0-2: Incognito cache sweep & Office collateral preservation ----

    @Test
    fun incognitoSweepRemovesAvTmpDocTmpOfflineAudioWhilePreservingNormalOfficeExports() {
        val cacheDir = Files.createTempDirectory("harmony_incog_sweep").toFile()
        try {
            val avTmp = File(cacheDir, "${MediaCache.AV_TMP_DIR}/harmony_av_1.wav").apply {
                parentFile?.mkdirs(); writeText("wav")
            }
            val strayWav = File(cacheDir, "harmony_av_stray.wav").apply { writeText("wav") }
            val arClean = File(cacheDir, "ar_clean_123.png").apply { writeText("png") }
            val docTmp = File(cacheDir, "${MediaCache.DOC_TMP_DIR}/secret.pdf").apply {
                parentFile?.mkdirs(); writeText("pdf")
            }
            val offlineAudio = File(cacheDir, "${MediaCache.OFFLINE_AUDIO_DIR}/voice.m4a").apply {
                parentFile?.mkdirs(); writeText("m4a")
            }
            val incogOffice = File(cacheDir, "exports/incognito_office/temp.docx").apply {
                parentFile?.mkdirs(); writeText("incog")
            }
            val normalOffice = File(cacheDir, "exports/office/saved_report.docx").apply {
                parentFile?.mkdirs(); writeText("saved_normal_chat_doc")
            }

            MediaCache.clearIncognitoImageCacheInDir(cacheDir)
            MediaCache.clearIncognitoExportsInDir(cacheDir)

            assertFalse(avTmp.exists())
            assertFalse(strayWav.exists())
            assertFalse(arClean.exists())
            assertFalse(docTmp.exists())
            assertFalse(offlineAudio.exists())
            assertFalse(incogOffice.exists())
            assertTrue("Normal chats' exports/office/ must NEVER be deleted on Incognito exit", normalOffice.isFile)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    // ---- #200 P2-6: HarmonyAvVideoSession.close() concurrent wait & VideoZoom URI confinement ----

    @Test
    fun avVideoSessionSecondCloseWaitsUntilFirstBackendCloseCompletes() {
        val enteredClose = CountDownLatch(1)
        val allowFinishClose = CountDownLatch(1)
        val backendCloseFinished = AtomicBoolean(false)
        val closeCount = AtomicInteger(0)

        val fakeBackend = object : HarmonyAvVideoBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(cedPath: String?, camppPath: String?, yunetPath: String?, lrasdPath: String?, nThreads: Int): Long = 42L
            override fun close(handle: Long) {
                closeCount.incrementAndGet()
                enteredClose.countDown()
                allowFinishClose.await(3, TimeUnit.SECONDS)
                backendCloseFinished.set(true)
            }
            override fun getCapabilities(handle: Long): String = "{}"
            override fun analyzeWavJson(handle: Long, wavPath: String, maxSpeakers: Int): String = "{}"
            override fun attributeBurstJson(
                handle: Long, framesBytes: ByteArray, nFrames: Int, width: Int, height: Int,
                channels: Int, isBgr: Boolean, pcm16: ShortArray, sampleRate: Int, speakerId: Int,
            ): String = "{}"
        }

        val session = HarmonyAvVideoSession.openOrNull(backend = fakeBackend)!!
        val t1 = Thread { session.close() }.apply { start() }
        assertTrue(enteredClose.await(2, TimeUnit.SECONDS))

        val secondReturned = CountDownLatch(1)
        val t2 = Thread {
            session.close()
            secondReturned.countDown()
        }.apply { start() }

        // Caller #2 must STILL be waiting while backend.close() has not completed
        assertFalse("Second close() returned before backend.close finished!", secondReturned.await(120, TimeUnit.MILLISECONDS))
        allowFinishClose.countDown()
        assertTrue(secondReturned.await(2, TimeUnit.SECONDS))
        assertTrue(backendCloseFinished.get())
        assertEquals(1, closeCount.get())
        t1.join(1_000L)
        t2.join(1_000L)
    }

    @Test
    fun videoZoomRejectsFileSchemeEncodedTraversalAndOwnFileProviderUris() {
        val badFile = ActiveVideoHandle("video_1", "v", 5_000L, "file:///data/data/com.harmony.qwen4/files/secret.mp4")
        val badEncoded = ActiveVideoHandle("video_2", "v", 5_000L, "content://media/external/%2e%2e/secret.mp4")
        val badOwnFp = ActiveVideoHandle("video_3", "v", 5_000L, "content://com.harmony.qwen4.fileprovider/exports/x.mp4")
        val goodContent = ActiveVideoHandle("video_4", "v", 5_000L, "content://media/external/video/media/42")

        assertTrue(VideoZoomToolset.resolveActiveVideoHandle(listOf(badFile), "video_1").isFailure)
        assertTrue(VideoZoomToolset.resolveActiveVideoHandle(listOf(badEncoded), "video_2").isFailure)
        assertTrue(VideoZoomToolset.resolveActiveVideoHandle(listOf(badOwnFp), "video_3", ownPackageName = "com.harmony.qwen4").isFailure)
        assertTrue(VideoZoomToolset.resolveActiveVideoHandle(listOf(goodContent), "video_4", ownPackageName = "com.harmony.qwen4").isSuccess)

        val msgWithFileUri = ChatMessage(
            role = "user",
            content = "check",
            attachments = listOf(
                MediaAttachment(
                    kind = MediaAttachment.Kind.VIDEO,
                    label = "clip.mp4",
                    dataUris = listOf("data:image/jpeg;base64,AA=="),
                    durationMs = 5_000L,
                    sourceUri = "file:///sdcard/secret.mp4",
                ),
            ),
        )
        assertTrue(
            "collectActiveVideoHandles must reject file:// URIs",
            HarmonyViewModel.collectActiveVideoHandles(listOf(msgWithFileUri)).isEmpty(),
        )
    }

    // ---- #200 P1-7: HardwareLeaseScheduler cancelRun race, thermal clock & recovery gap ----

    @Test
    fun thermalGateResetsEarnedRecoveryOnUnmonitoredGapAndAcceptsBinderLatency() {
        val gate = EarnedRecoveryThermalGate(clockMs = { 0L })
        // Trip block at t=1000
        assertFalse(
            gate.evaluate(
                ThermalGateSample(PowerManager.THERMAL_STATUS_SEVERE, 1.05f, sampledAtMs = 1_000L),
                nowMs = 1_000L,
            ).allowHeavyStage,
        )
        // Cool sample starts recovery at t=2000
        val d1 = gate.evaluate(
            ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.50f, sampledAtMs = 2_000L),
            nowMs = 2_000L,
        )
        assertFalse(d1.allowHeavyStage)
        assertEquals("earned_recovery_pending", d1.blockedReason)

        // Unmonitored 6-second gap (t=2000 -> t=8000): MUST reset recoveryStartMs to 8000 instead of immediately reopening!
        val dGap = gate.evaluate(
            ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.50f, sampledAtMs = 8_000L),
            nowMs = 8_000L,
        )
        assertFalse("Unmonitored 6s gap must NOT satisfy 5s continuous earned recovery", dGap.allowHeavyStage)
        assertEquals(0L, dGap.recoveryElapsedMs)

        // Continuous fresh samples every 1000 ms for 5 seconds -> reopens cleanly!
        var lastDecision = dGap
        for (t in 9_000L..13_000L step 1_000L) {
            lastDecision = gate.evaluate(
                ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, 0.50f, sampledAtMs = t),
                nowMs = t,
            )
        }
        assertTrue("Continuous fresh cool samples for 5s must reopen gate", lastDecision.allowHeavyStage)
    }

    @Test
    fun leaseSchedulerPreLockCancelRunIsHonoredAndThermalReadLatencyDoesNotTripClockFault() = runBlocking {
        val monoNs = AtomicLong(10_000_000_000L) // 10,000 ms
        val exec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery(): ThermalAndBatterySnapshot {
                // Simulate 80 ms Binder IPC latency inside readThermalAndBattery()!
                val t = monoNs.addAndGet(80_000_000L) / 1_000_000L
                return ThermalAndBatterySnapshot(
                    thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                    thermalHeadroom30s = 0.2f,
                    batteryPercent = 90,
                    isCharging = false,
                    sampledAtMs = t,
                )
            }
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String = "ok"
            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = jobs.map { ImageRenderSlotResult(it.slotId, success = true) }
        }

        val scheduler = HardwareLeaseScheduler(exec, clockNs = { monoNs.get() })
        // 1. Pre-lock cancelRun(runId) MUST prevent run() from executing
        val cancelledId = scheduler.nextRunId()
        scheduler.cancelRun(cancelledId)
        val cancelRes = scheduler.run(
            stages = listOf(
                AgentStage.ImageT2iStage(
                    stageId = "img_1",
                    stepTitleEn = "Img",
                    stepTitleAr = "صورة",
                    slotsProvider = { listOf(ImageRenderJob("slot_1", "cat")) },
                ),
            ),
            blackboard = PipelineBlackboard(
                runId = cancelledId,
                userPrompt = "cat",
                isIncognito = false,
                isArabicUi = false,
            ),
        )
        assertTrue(cancelRes.cancelled)
        assertTrue(cancelRes.executedStageIds.isEmpty())

        // 2. Subsequent run with 80ms Binder latency in readThermalAndBattery must succeed (no clock fault!)
        val nextId = scheduler.nextRunId()
        val okRes = scheduler.run(
            stages = listOf(
                AgentStage.ImageT2iStage(
                    stageId = "img_2",
                    stepTitleEn = "Img",
                    stepTitleAr = "صورة",
                    slotsProvider = { listOf(ImageRenderJob("slot_1", "cat")) },
                ),
            ),
            blackboard = PipelineBlackboard(
                runId = nextId,
                userPrompt = "cat",
                isIncognito = false,
                isArabicUi = false,
            ),
        )
        assertTrue("80ms thermal Binder latency must not trip clock skew fault: ${okRes.errorMessage}", okRes.success)
        assertFalse(okRes.deferredThermal)
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)
    }

    // ---- #205 P1-5: MemoryPressureController UI_HIDDEN race ----

    @Test
    fun memoryPressureUiHiddenTrimNeverFiresAfterForegroundResume() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val executed = mutableListOf<String>()
        val ctrl = MemoryPressureController(
            scope = scope,
            uiHiddenDebounceMs = 5_000L,
            onExecuteElasticTrim = { _, reason -> executed += reason },
        )
        assertEquals(TrimDispatchOutcome.SCHEDULED_DEBOUNCED, ctrl.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertEquals(TrimDispatchOutcome.SCHEDULED_DEBOUNCED, ctrl.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        ctrl.onForegroundResumed()
        advanceTimeBy(10_000L)
        runCurrent()
        assertTrue("UI_HIDDEN trim must NOT fire after onForegroundResumed", executed.isEmpty())
    }

    // ---- #206 P0-3 & P1-4: Base64 OOM cap & pure-Kotlin IPv6 redaction (zero DNS) ----

    @Test
    fun phoneOcrBase64DecoderRejectsOversizedPayloadAndAcceptsSmallPayload() {
        val tiny = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))
        assertNotNull(HarmonyViewModel.decodeBoundedBase64ImageBytes("data:image/png;base64,$tiny"))
        val huge = "A".repeat(1_000)
        assertNull(
            HarmonyViewModel.decodeBoundedBase64ImageBytes(
                raw = huge,
                maxBase64Chars = 128,
                maxDecodedBytes = 64,
            ),
        )
    }

    @Test
    fun diagnosticsRedactsIpv6AndMacWithoutDnsAndPreservesNonIpv6ColonHex() {
        val sample = "peer=2001:db8::42 lo=::1 mac=aa:bb:cc:dd:ee:ff tag=aa:bb:cc quad=12:34:56:78 ts=14:25:09"
        val redacted = DiagnosticReportBuilder.redactSensitiveText(sample)
        assertFalse(redacted.contains("2001:db8::42"))
        assertTrue(redacted.contains("peer=[REDACTED_IP]"))
        assertTrue("Loopback ::1 preserved in DiagnosticReportBuilder", redacted.contains("lo=::1"))
        assertFalse(redacted.contains("aa:bb:cc:dd:ee:ff"))
        assertTrue(redacted.contains("mac=[REDACTED_MAC]"))
        assertTrue("Non-IPv6 colon-hex preserved without DNS lookup", redacted.contains("tag=aa:bb:cc"))
        assertTrue("Non-IPv6 4-group colon-hex preserved", redacted.contains("quad=12:34:56:78"))
        assertTrue("Timestamp preserved", redacted.contains("ts=14:25:09"))

        val scrubbed = DiagnosticsReportBuilder.scrubPii(sample)
        assertFalse(scrubbed.contains("2001:db8::42"))
        assertFalse(scrubbed.contains("aa:bb:cc:dd:ee:ff"))
        assertTrue(scrubbed.contains("tag=aa:bb:cc"))
    }

    // ---- #208 P1-1, P1-4, P1-5, P1-6 ----

    @Test
    fun forkCompactedUpToSeqRemapsSparseSeqsToDenseIndices() {
        // Original seqs had gaps from prior edits/regens: [0, 2, 5, 8, 9], compactedUpToSeq = 5
        assertEquals(2, HarmonyViewModel.remapCompactedUpToSeqForFork(listOf(0, 2, 5, 8, 9), 5))
        // If compactedUpToSeq was between 5 and 8 (e.g. deleted seq 6): last <= 6 is index 2
        assertEquals(2, HarmonyViewModel.remapCompactedUpToSeqForFork(listOf(0, 2, 5, 8, 9), 6))
        // No compaction -> -1
        assertEquals(-1, HarmonyViewModel.remapCompactedUpToSeqForFork(listOf(0, 2, 5), -1))
    }

    @Test
    fun lscDeleteBeforeLoadOrRecoverPreventsChatResurrection() {
        val logFile = Files.createTempFile("harmony_lsc_v42_", ".log").toFile()
        try {
            val writer = LocalLscFusedSearch(logFile)
            assertTrue(writer.append("m1", LscSourceKind.CHAT_TURN, "conv_delete_me", "Quantum cryptography Riyadh"))
            assertTrue(writer.append("m2", LscSourceKind.CHAT_TURN, "conv_keep", "Diriyah heritage architecture"))

            // Simulate cold start: brand new instance calls delete BEFORE loadOrRecover()
            val coldReader = LocalLscFusedSearch(logFile)
            val removed = coldReader.deleteByConversationId("conv_delete_me")
            assertEquals(1, removed)

            // Re-loading from disk must NEVER resurrect conv_delete_me!
            val reloaded = LocalLscFusedSearch(logFile)
            reloaded.loadOrRecover()
            assertEquals(1, reloaded.recordCount)
            assertTrue(reloaded.search("Quantum cryptography").isEmpty())
            assertEquals(1, reloaded.search("Diriyah heritage").size)
        } finally {
            logFile.delete()
        }
    }

    @Test
    fun arabicMemoryExtractorDoesNotAutoSaveSuperlativeBestQuestionsAsPreferences() {
        assertTrue(MemoryExtractor.extractTier1("أفضل لغة برمجة لتطوير أندرويد؟").isEmpty())
        assertTrue(MemoryExtractor.extractTier1("أفضل مطعم في الرياض").isEmpty())
        assertTrue(MemoryExtractor.extractTier1("ما أفضل كتاب لتعلم الذكاء الاصطناعي").isEmpty())

        val pref1 = MemoryExtractor.extractTier1("أفضّل الإجابات المختصرة باللغة العربية الفصحى")
        assertEquals(1, pref1.size)
        assertEquals(MemoryCategory.PREFERENCE, (pref1.first() as MemoryExtractor.Tier1Action.Save).category)

        val pref2 = MemoryExtractor.extractTier1("أنا أفضل الرد المختصر والواضح")
        assertEquals(1, pref2.size)
        assertEquals(MemoryCategory.PREFERENCE, (pref2.first() as MemoryExtractor.Tier1Action.Save).category)
    }

    @Test
    fun localNotesRecoversTmpAfterCrashAndClientMigratesFallbackWhenEngineReturns() = runBlocking {
        val tmpDir = Files.createTempDirectory("harmony_notes_v42").toFile()
        try {
            val backing = File(tmpDir, "harmony_notes_fallback.json")
            val tmpFile = File(tmpDir, "harmony_notes_fallback.json.tmp")
            // Simulate crash where backing file was zeroed/deleted but .tmp holds valid JSON
            backing.writeBytes(ByteArray(32))
            tmpFile.writeText("""{"notes":[{"id":7,"subject":"Offline","body":"Saved offline","tags":"test","updated_at_ms":1000}]}""")

            val store = LocalScrubbingNotesStore(backing)
            val recovered = store.listAll()
            assertEquals(1, recovered.size)
            assertEquals("Offline", recovered.first().subject)

            // Now engine comes online: UserNotesClient.listNotes() must migrate fallback note and scrub fallback store
            val postedPayloads = mutableListOf<String>()
            val fakeTransport = object : UserNotesHttpTransport {
                override suspend fun request(method: String, url: String, apiKey: String, jsonBody: String?): Pair<Int, String>? {
                    return when (method) {
                        "POST" -> {
                            postedPayloads += jsonBody.orEmpty()
                            200 to """{"id":101}"""
                        }
                        "GET" -> {
                            val notesJson = if (postedPayloads.isNotEmpty()) {
                                """{"notes":[{"id":101,"subject":"Offline","body":"Saved offline","tags":"test","updated_at_ms":1000}]}"""
                            } else {
                                """{"notes":[]}"""
                            }
                            200 to notesJson
                        }
                        else -> 200 to "{}"
                    }
                }
            }
            val client = UserNotesClient(transport = fakeTransport, fallbackStore = store)
            val listed = client.listNotes(port = 8080)
            assertTrue(listed.fromEngine)
            assertEquals(1, postedPayloads.size)
            assertEquals(1, listed.notes.size)
            assertTrue("Fallback store must be scrubbed after migration to engine", store.listAll().isEmpty())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun quranQuoteGuardRethrowsCancellationExceptionInsteadOfEmittingUnverifiedTag() = runBlocking {
        var threwCancel = false
        try {
            QuranQuoteGuard.verifyAndGuardAssistantOutput("قال الله تعالى ﴿قُلْ هُوَ اللَّهُ أَحَدٌ﴾") {
                throw CancellationException("turn cancelled")
            }
        } catch (_: CancellationException) {
            threwCancel = true
        }
        assertTrue("CancellationException must propagate instead of producing false unverified badge", threwCancel)
    }

    // ---- #209 P0-1, P0-2, P1-3, P1-4, P1-5, P1-6 ----

    @Test
    fun illustratedArtifactPipelineFailsClosedWhenVitRejectsOrSlotAttachmentMissing() = runBlocking {
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4)
        // Unsafe ViT verdict: even if custom resolveSlotBytes returns disk bytes by slotId, binder MUST NOT embed!
        val exec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery(): ThermalAndBatterySnapshot =
                ThermalAndBatterySnapshot(PowerManager.THERMAL_STATUS_NONE, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String =
                when (stage.stageId) {
                    "artifact_planner" -> "topic query"
                    "artifact_html_drafter" -> """
                        ```html
                        <!DOCTYPE html><html><body><img data-harmony-slot="slot_1"><img data-harmony-slot="slot_2"></body></html>
                        ```
                        ```json
                        {"image_slots":[
                          {"slot_id":"slot_1","prompt":"sunset skyline","aspect_ratio":"16:9"},
                          {"slot_id":"slot_2","prompt":"desert dunes","aspect_ratio":"1:1"}
                        ]}
                        ```
                    """.trimIndent()
                    "artifact_vit_safety" -> """{"safety_ok":false,"defect_summary":"unsafe content"}"""
                    else -> ""
                }
            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = jobs.map { ImageRenderSlotResult(it.slotId, success = true, pngBytes = fakePng) }
        }
        val scheduler = HardwareLeaseScheduler(exec)
        val bb = PipelineBlackboard(
            runId = scheduler.nextRunId(),
            userPrompt = "Build a page",
            isIncognito = false,
            isArabicUi = false,
        )
        val stages = SerialAgentRunner.buildIllustratedArtifactPipeline(
            searchQueries = { emptyList() },
            // Simulate a caller that resolves bytes from disk by slotId even after bb.renderedSlots is cleared!
            resolveSlotBytes = { _, _ -> fakePng },
        )
        scheduler.run(stages, bb)
        assertEquals(false, bb.extras["artifactVitSafetyPassed"])
        assertTrue(bb.plannedImageSlots.isEmpty())
        assertFalse(
            "Unsafe image MUST NOT be embedded into final HTML",
            bb.finalHtmlWithInlineImages.contains("data:image/png;base64,"),
        )
    }

    @Test
    fun safValidationRejectsElfDisguisedAsQ4scJsonAndAcceptsYunetQ4acAndManifests() {
        val tmpDir = Files.createTempDirectory("harmony_saf_v42").toFile()
        try {
            // 1. \x7fELF disguised as evil.q4sc.json MUST fail closed!
            val elfJson = File(tmpDir, "evil.q4sc.json.import.tmp").apply {
                writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0))
            }
            val resElf = ModelRepository.validateStagedCustomFile(elfJson, "evil.q4sc.json", ModelRole.OVERLAY)
            assertFalse(resElf.valid)
            assertTrue(resElf.isBlockedEngineBinary)

            // 2. Truncated .q4img (< 4096 B) MUST fail closed!
            val shortQ4Img = File(tmpDir, "tiny.q4img").apply {
                val hdr = ByteArray(512)
                ByteBuffer.wrap(hdr, 0, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(HarmonyBinaryValidator.MAGIC_Q4IM)
                writeBytes(hdr)
            }
            assertFalse(HarmonyBinaryValidator.validateQ4ImgFile(shortQ4Img, requireCommercialLicense = false).valid)

            // 3. Official yunet_q8.q4aud (sampleRate == 0, kind = YUNET) MUST pass SAF validation!
            val yunetHdr = ByteArray(64)
            val bb = ByteBuffer.wrap(yunetHdr).order(ByteOrder.LITTLE_ENDIAN)
            bb.put(AudioModelCatalog.Q4AU_MAGIC.toByteArray(Charsets.US_ASCII)) // 0..3
            bb.putInt(AudioModelCatalog.Q4AU_VERSION_1) // 4..7
            bb.putInt(AudioModelKind.AV_YUNET.headerCode) // 8..11
            bb.putInt(0) // 12..15 flags
            bb.putInt(64) // 16..19 nTensors > 0
            bb.putInt(0) // 20..23 sampleRate == 0 for visual YuNet detector!
            assertTrue(ModelRepository.validateSafImportBytes(yunetHdr, "yunet_q8.q4aud").valid)

            // 4. q4ac_v7_gsp.bin (MAGIC_Q4AC) & manifest JSONs (.q4aud.manifest.json, .q4qr.manifest.json)
            val q4ac = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(HarmonyBinaryValidator.MAGIC_Q4AC).array()
            assertTrue(ModelRepository.validateSafImportBytes(q4ac, "q4ac_v7_gsp.bin").valid)
            assertTrue(ModelRepository.validateSafImportBytes("""{"files":[]}""".toByteArray(), "voice.q4aud.manifest.json").valid)
            assertTrue(ModelRepository.validateSafImportBytes("""{"verses":6236}""".toByteArray(), "hqur_v1.q4qr.manifest.json").valid)

            val quranManifest = File(tmpDir, "hqur_v1.q4qr.manifest.json").apply { writeText("""{"verses":6236}""") }
            assertTrue(HarmonyBinaryValidator.validateFile(quranManifest, ModelRole.QURAN_DB).valid)
            // Stream-prefix peek under ModelRole.QURAN_DB must also accept .q4qr.manifest.json and reject ELF (#209 / #3317)
            assertTrue(
                HarmonyBinaryValidator.validateStreamPrefix(
                    ByteArrayInputStream("""{"verses":6236}""".toByteArray()),
                    "hqur_v1.q4qr.manifest.json",
                    ModelRole.QURAN_DB,
                ).valid,
            )
            assertFalse(
                HarmonyBinaryValidator.validateStreamPrefix(
                    ByteArrayInputStream(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1)),
                    "hqur_v1.q4qr.manifest.json",
                    ModelRole.QURAN_DB,
                ).valid,
            )

            // Localized Arabic notification channel labels (#208 item 9.4)
            val arCenter = HarmonyNotificationCenter.channelCopyForLocale(isArabic = true)
            assertTrue(arCenter.replyName.any { it in '\u0600'..'\u06FF' })
            assertTrue(arCenter.approvalName.any { it in '\u0600'..'\u06FF' })
            val (arStreamName, arStreamDesc) = HarmonyStreamKeepAliveService.channelCopyForLocale(isArabic = true)
            assertTrue(arStreamName.any { it in '\u0600'..'\u06FF' })
            assertTrue(arStreamDesc.any { it in '\u0600'..'\u06FF' })
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun apiClientDisablesRedirectsSurfacesSseErrorsAndBoundsLineLength() = runBlocking {
        val client = HarmonyApiClient()
        assertFalse("streamClient must disable HTTP redirects", client.streamClient.followRedirects)
        assertFalse("streamClient must disable SSL redirects", client.streamClient.followSslRedirects)

        // Mid-stream SSE {"error": ...} followed by [DONE] must emit Error and stop (never Done!)
        val sse = """
            data: {"choices":[{"delta":{"content":"Partial "}}]}
            data: {"error":{"message":"context overflow","code":"ctx_limit"}}
            data: [DONE]
        """.trimIndent()
        val emitted = mutableListOf<ChatStreamEvent>()
        HarmonyApiClient.readSseStream(
            reader = BufferedReader(StringReader(sse)),
            port = 8080,
            emitEvent = { emitted += it },
        )
        assertTrue(emitted.any { it is ChatStreamEvent.Error && it.message.contains("context overflow") })
        assertFalse("Error stream must NOT emit Done", emitted.any { it is ChatStreamEvent.Done })

        // Oversized SSE line must throw IOException instead of OOM
        var threwTooLong = false
        try {
            HarmonyApiClient.readBoundedLine(BufferedReader(StringReader("A".repeat(256))), maxChars = 64)
        } catch (_: IOException) {
            threwTooLong = true
        }
        assertTrue(threwTooLong)
    }

    @Test
    fun imageOrchestratorVitFailsClosedOnEmptyAttachmentUsesOriginalRefOnRegenAndPreservesExpectedArabic() = runBlocking {
        // 1. Deterministic expectedArabicText overrides ViT JSON hallucination
        val outcome = ImageOrchestrator.decideVitCritiqueOutcome(
            critique = VitCritiqueResult(
                safetyOk = true,
                promptMatch = 0.90f,
                defectSummary = "garbled",
                retryPrompt = "",
                arabicTextOk = false,
                expectedArabicText = "هلاوس خاطئة",
            ),
            thermalPolicy = ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY,
            retriesUsed = 0,
            expectedArabicText = "أهلاً بكم في الرياض",
        )
        assertTrue(outcome is VitCritiqueOutcome.CompositeArabicText)
        assertEquals("أهلاً بكم في الرياض", (outcome as VitCritiqueOutcome.CompositeArabicText).expectedArabicText)

        // 2. ViT safety fails closed when resolveCritiqueAttachment returns emptyList()
        val tinyPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2)
        val exec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery(): ThermalAndBatterySnapshot =
                ThermalAndBatterySnapshot(PowerManager.THERMAL_STATUS_NONE, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String =
                """{"safety_ok":true,"anatomy_ok":true,"identity_match":1.0,"prompt_match":0.95}"""
            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> = jobs.map { ImageRenderSlotResult(it.slotId, success = true, pngBytes = tinyPng, savedMediaRef = "x.png") }
        }
        val scheduler = HardwareLeaseScheduler(exec)
        val bbEmpty = PipelineBlackboard(
            runId = scheduler.nextRunId(),
            userPrompt = "a cat",
            isIncognito = false,
            isArabicUi = false,
        )
        val emptyAttStages = ImageOrchestrator.buildImageStudioPipeline(
            includePromptDrafting = false,
            resolveCritiqueAttachment = { emptyList() },
        )
        val resEmpty = scheduler.run(emptyAttStages, bbEmpty)
        assertFalse("ViT safety MUST fail closed when attachment list is empty", resEmpty.success)
        assertEquals(ImageGenPhase.BLOCKED_SAFETY, resEmpty.abortedPhase)

        // 3. Photo-edit self_heal_regen must use original referenceImagePath, NOT failed render outPngPath!
        val seenRefPaths = mutableListOf<String>()
        val regenExec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery(): ThermalAndBatterySnapshot =
                ThermalAndBatterySnapshot(PowerManager.THERMAL_STATUS_NONE, 0.1f, 95, false)
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun runLlmStage(stage: AgentStage.LlmStage, messages: List<WireChatMessage>, blackboard: PipelineBlackboard): String =
                when (stage.stageId) {
                    "vit_anatomy_critic" -> """{"safety_ok":true,"anatomy_ok":true,"identity_match":0.40,"prompt_match":0.90,"fix_mode":"regen","defect_summary":"identity drift","retry_prompt":"keep original face"}"""
                    else -> """{"safety_ok":true,"anatomy_ok":true,"identity_match":0.95,"prompt_match":0.95}"""
                }
            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> {
                jobs.forEach { seenRefPaths += it.refImagePath }
                return jobs.map {
                    ImageRenderSlotResult(
                        slotId = it.slotId,
                        success = true,
                        outPngPath = "/cache/bad_render_${seenRefPaths.size}.png",
                        savedMediaRef = "r_${seenRefPaths.size}.png",
                        pngBytes = tinyPng,
                    )
                }
            }
        }
        val regenScheduler = HardwareLeaseScheduler(regenExec)
        val bbRegen = PipelineBlackboard(
            runId = regenScheduler.nextRunId(),
            userPrompt = "change jacket",
            isIncognito = false,
            isArabicUi = false,
            isPhotoEdit = true,
            referenceImagePath = "/cache/original_user_photo.jpg",
        )
        val regenRes = regenScheduler.run(
            ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false),
            bbRegen,
        )
        assertTrue(regenRes.success)
        assertEquals(listOf("/cache/original_user_photo.jpg", "/cache/original_user_photo.jpg"), seenRefPaths)
    }

    @Test
    fun prepareSerialTeamShortCircuitsDemoReplayAndPropagatesCancellation() = runBlocking {
        var searchCalls = 0
        val api = HarmonyApiClient()
        val demoTurn = SerialAgentRunner.prepareSerialTeam(
            userPrompt = "Build a compiler",
            api = api,
            endpoint = EndpointConfig(mode = EndpointMode.DEMO_REPLAY),
            model = "demo",
            baseDirective = "",
            webSearchAllowed = true,
            searchExecutor = { _, _, _ ->
                searchCalls++
                error("must not execute search in DEMO_REPLAY")
            },
            onStepsUpdate = { _, _ -> },
        )
        assertEquals(0, searchCalls)
        assertTrue(demoTurn.summaryLabel.contains("Guided Preview"))

        var cancelled = false
        try {
            SerialAgentRunner.prepareSerialTeam(
                userPrompt = "Research Kotlin",
                api = api,
                endpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU),
                model = "qwen4",
                baseDirective = "",
                webSearchAllowed = true,
                searchExecutor = { _, _, _ -> throw CancellationException("cancelled") },
                onStepsUpdate = { _, _ -> },
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("prepareSerialTeam must propagate CancellationException", cancelled)
    }
}
