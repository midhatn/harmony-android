// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.HtmlToMarkdown
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.HtpLifecycleGuardController
import com.harmony.qwen4.engine.HtpTeardownHooks
import com.harmony.qwen4.engine.HtpTeardownTrigger
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.NpuTenant
import com.harmony.qwen4.engine.VoiceNpuStatusResolver
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.DownloadProgressBus
import com.harmony.qwen4.models.DownloadTransferStatus
import com.harmony.qwen4.models.InstalledAudioPacksStatus
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.ModelTransferJobService
import com.harmony.qwen4.ocr.OcrScriptPolicy
import com.harmony.qwen4.ocr.OrdinaryArabicScriptConverter
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.ui.StudioWebViewSandbox
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Comprehensive regression suite covering all 10 verified bugs (`1 P0, 7 P1, 2 P2`)
 * in `midhatn/harmony-android` Issue `#223`.
 */
class V42Issue223HardeningUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        NdGuardNpuLease.shared.resetForTest()
        ModelTransferJobService.resetQueueForTest()
        DownloadProgressBus.clearAll()
    }

    @After
    fun tearDown() {
        NdGuardNpuLease.shared.resetForTest()
        ModelTransferJobService.resetQueueForTest()
        DownloadProgressBus.clearAll()
    }

    private fun resolveAppFile(relPath: String): File {
        val candidates = listOf(File(relPath), File("app", relPath))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate app file '$relPath' from ${File(".").absolutePath}")
    }

    // =========================================================================
    // Item 1 [P0]: Durable UIDT Queue, WorkManager Background Fallback, Batch Priority
    // =========================================================================

    @Test
    fun item1_p0_batchPrioritySortsSmallCompanionsBeforeMultiGbBlobs() {
        val trunk = ModelArtifact(
            id = "trunk",
            name = "Trunk",
            filename = "harmony_trunk.q4rm",
            role = ModelRole.TRUNK,
            sizeBytes = 9_680_000_000L,
            sha256 = "a".repeat(64),
            description = "Core trunk",
            required = true,
        )
        val engram = ModelArtifact(
            id = "engram",
            name = "Engram",
            filename = "engram_q4.q4e",
            role = ModelRole.ENGRAM,
            sizeBytes = 10_400_000_000L,
            sha256 = "b".repeat(64),
            description = "Core engram",
            required = true,
        )
        val tokenizer = ModelArtifact(
            id = "tok",
            name = "Tokenizer",
            filename = "tokenizer.q4t",
            role = ModelRole.TOKENIZER,
            sizeBytes = 11_000_000L,
            sha256 = "c".repeat(64),
            description = "Tokenizer",
            required = true,
        )
        val companionJson = ModelArtifact(
            id = "comp_json",
            name = "Overlay Manifest",
            filename = "overlay.q4sc.json",
            role = ModelRole.OVERLAY,
            sizeBytes = 4_096L,
            sha256 = "d".repeat(64),
            description = "Overlay companion manifest",
            required = true,
        )
        val optionalImage = ModelArtifact(
            id = "img_dit",
            name = "Image DiT",
            filename = "flux2_dit.q4img",
            role = ModelRole.IMAGE_PACK,
            sizeBytes = 2_553_000_000L,
            sha256 = "e".repeat(64),
            description = "Optional image DiT",
            required = false,
        )

        // Input order intentionally puts huge 9 GB / 10 GB blobs first + duplicates!
        val ordered = ModelRepository.prioritizeArtifactsForBatch(
            listOf(trunk, engram, optionalImage, tokenizer, companionJson, tokenizer),
        )
        assertEquals(
            "Small companions MUST sort before Core large blobs, and Core before Optional",
            listOf("overlay.q4sc.json", "tokenizer.q4t", "harmony_trunk.q4rm", "engram_q4.q4e", "flux2_dit.q4img"),
            ordered.map { it.filename },
        )

        // Verify all 4 pack loops in HarmonyViewModel route through enqueueDownloadBatch
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(
            "HarmonyViewModel pack downloads must route through repo.enqueueDownloadBatch",
            Regex("""repo\.enqueueDownloadBatch\(""").findAll(vmSrc).count() >= 4,
        )
    }

    @Test
    fun item1_p0_pendingUidtQueuePersistsAcrossProcessDeathAndFallsBackToWorkManagerNeverDropping() {
        val queueFile = File(tempFolder.newFolder("uidt_queue_223"), ModelTransferJobService.PENDING_QUEUE_FILENAME)
        val itemA = ModelTransferJobService.PendingUidtTransfer(
            jobId = 8101,
            url = "https://huggingface.co/MidhatN/Harmony-v4/resolve/main/tokenizer.q4t",
            mirrors = listOf("https://hf-mirror.com/MidhatN/Harmony-v4/resolve/main/tokenizer.q4t"),
            filename = "tokenizer.q4t",
            sizeBytes = 11_000_000L,
            sha256 = "a".repeat(64),
            destSubdir = "",
            expectedRole = ModelRole.TOKENIZER,
            wifiOnly = true,
            isCorePack = true,
            enqueuedSeq = 1L,
        )
        val itemB = ModelTransferJobService.PendingUidtTransfer(
            jobId = 8102,
            url = "https://huggingface.co/MidhatN/Harmony-v4/resolve/main/harmony_trunk.q4rm",
            mirrors = emptyList(),
            filename = "harmony_trunk.q4rm",
            sizeBytes = 9_680_000_000L,
            sha256 = "b".repeat(64),
            destSubdir = "",
            expectedRole = ModelRole.TRUNK,
            wifiOnly = false,
            isCorePack = true,
            enqueuedSeq = 2L,
        )

        // 1. Persist both transfers to disk, then simulate full :app process death (wipe RAM state!)
        ModelTransferJobService.persistPendingTransferForTest(queueFile, itemB)
        ModelTransferJobService.persistPendingTransferForTest(queueFile, itemA)
        assertTrue("Queue file must exist on disk", queueFile.isFile && queueFile.length() > 0L)

        ModelTransferJobService.resetQueueForTest()
        assertTrue("RAM queue is empty right after simulated process death", ModelTransferJobService.pendingTransferQueue.isEmpty())

        // 2. Simulate background pump where Android 14–16 rejects setUserInitiated(true) (submitUidt == false)
        //    -> MUST reload persisted queue from disk AND hand off BOTH items to WorkManager in priority order!
        val wmFallbackOrder = mutableListOf<String>()
        val summary = ModelTransferJobService.pumpTransferQueueWithHooks(
            queueFile = queueFile,
            submitUidt = { false },
            fallbackWorkManager = { req ->
                wmFallbackOrder += req.filename
                true
            },
        )
        assertEquals(0, summary.promotedUidt)
        assertEquals("Both disk-persisted items must fall back to WorkManager (ZERO silent drops)", 2, summary.fellBackWorkManager)
        assertEquals(0, summary.failedPermanent)
        assertEquals(listOf("tokenizer.q4t", "harmony_trunk.q4rm"), wmFallbackOrder)
        assertFalse("Empty drained queue cleans up disk file", queueFile.exists())

        // 3. If BOTH UIDT and WorkManager fail, item MUST transition to explicit FAILED (never stuck ENQUEUED!)
        ModelTransferJobService.resetQueueForTest()
        DownloadProgressBus.update(
            DownloadTransferStatus(filename = itemA.filename, state = "ENQUEUED", bytesTotal = itemA.sizeBytes),
        )
        ModelTransferJobService.persistPendingTransferForTest(queueFile, itemA)
        ModelTransferJobService.resetQueueForTest()

        val failSummary = ModelTransferJobService.pumpTransferQueueWithHooks(
            queueFile = queueFile,
            submitUidt = { false },
            fallbackWorkManager = { false },
        )
        assertEquals(1, failSummary.failedPermanent)
        assertEquals("FAILED", DownloadProgressBus.transfers.value[itemA.filename]?.state)
    }

    // =========================================================================
    // Item 2 [P1]: WaraqaOcrSessionManager acquires NpuTenant.OCR_HMX lease
    // =========================================================================

    @Test
    fun item2_p1_waraqaOcrAcquiresOcrHmxLeaseBlocksVoiceRevokesOnEngineAndTriggersHtpGuard() {
        val lease = NdGuardNpuLease()
        val initExCount = AtomicInteger(0)
        val initCpuCount = AtomicInteger(0)
        val destroyCount = AtomicInteger(0)
        val fakeBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = initCpuCount.incrementAndGet().toLong() + 100L
            override fun initEx(q4ocrPath: String, numThreads: Int, dspLibDir: String?): Long =
                initExCount.incrementAndGet().toLong() + 200L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String =
                """{"text":"اختبار","elapsed_ms":12.0}"""
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun destroy(handle: Long) { destroyCount.incrementAndGet() }
        }

        val ocr = WaraqaOcrSessionManager(
            backend = fakeBackend,
            isNpuIdleProvider = { true },
            npuLease = lease,
        )
        val rgba = ByteArray(16 * 16 * 4) { 0xFF.toByte() }
        val res = ocr.recognizePageRgba(
            modelPath = "fake_waraqa.q4ocr",
            rgbaBytes = rgba,
            width = 16,
            height = 16,
            dspLibDir = "/vendor/dsp",
        )
        assertTrue(res.isSuccess)
        assertEquals(1, initExCount.get())
        assertTrue("OCR HMX must be active", ocr.isHybridHmxActive)
        assertTrue("WaraqaOcrSessionManager MUST hold NpuTenant.OCR_HMX lease", lease.isOwnedBy(NpuTenant.OCR_HMX))
        assertTrue(ocr.isOcrHmxLeaseHeld)
        assertFalse("NdGuardNpuLease must NOT appear idle while OCR_HMX is active", lease.isIdle())

        // 1. Concurrent VOICE_NPU cannot co-reside while OCR_HMX owns Hexagon HMX!
        val voiceAttempt = lease.tryAcquire(NpuTenant.VOICE_NPU)
        assertFalse("VOICE_NPU must be blocked while OCR_HMX holds lease", voiceAttempt.granted)

        // 2. HtpLifecycleGuardController sees active OCR_HMX lease even when :engine is idle!
        val triggers = mutableListOf<HtpTeardownTrigger>()
        val guard = HtpLifecycleGuardController(
            hooks = object : HtpTeardownHooks {
                override fun onHtpIfaceStop(trigger: HtpTeardownTrigger) { triggers += trigger }
                override fun onFastRpcMunmap(trigger: HtpTeardownTrigger) {}
                override fun onRpcMemFree(trigger: HtpTeardownTrigger) {}
            },
            npuLease = lease,
        )
        val teardown = guard.onTaskRemoved()
        assertTrue("Swipe-away MUST execute ordered teardown when OCR_HMX is live", teardown.executed)
        assertEquals(listOf(HtpTeardownTrigger.TASK_REMOVED), triggers)
        assertFalse("onRevoke callback must immediately tear down OCR HMX handle", ocr.isHybridHmxActive)
        assertFalse(ocr.isOcrHmxLeaseHeld)
        assertEquals("Native HMX handle must be destroyed on revoke", 1, destroyCount.get())
        assertTrue(lease.isIdle())

        // 3. :engine acquiring LLM_ENGINE via remote mirror also revokes live OCR_HMX immediately!
        val res2 = ocr.recognizePageRgba("fake_waraqa.q4ocr", rgba, 16, 16, dspLibDir = "/vendor/dsp")
        assertTrue(res2.isSuccess && ocr.isHybridHmxActive && lease.isOwnedBy(NpuTenant.OCR_HMX))
        lease.syncFromRemoteProcess(remoteOwner = NpuTenant.LLM_ENGINE, remoteEpoch = 1L)
        assertFalse("Remote :engine LLM_ENGINE must revoke OCR HMX handle", ocr.isHybridHmxActive)
        assertEquals(2, destroyCount.get())

        // 4. Failed initEx releases OCR_HMX lease cleanly and falls back to CPU
        lease.resetForTest()
        val failHmxBackend = object : WaraqaOcrBackend by fakeBackend {
            override fun initEx(q4ocrPath: String, numThreads: Int, dspLibDir: String?): Long = 0L
        }
        val fallbackOcr = WaraqaOcrSessionManager(
            backend = failHmxBackend,
            isNpuIdleProvider = { true },
            npuLease = lease,
        )
        val res3 = fallbackOcr.recognizePageRgba("fake_waraqa.q4ocr", rgba, 16, 16, dspLibDir = "/vendor/dsp")
        assertTrue(res3.isSuccess)
        assertFalse(fallbackOcr.isHybridHmxActive)
        assertTrue("Failed initEx must NOT leak OCR_HMX lease", lease.isIdle())
        fallbackOcr.close()
    }

    // =========================================================================
    // Item 3 [P1]: OfflineAudioOrchestrator onRevoke retires warm CDSP handles + TOCTOU
    // =========================================================================

    @Test
    fun item3_p1_voiceNpuRevokeAndToggleOffImmediatelyRetireWarmNativeAudioAndSmartTurnHandles() {
        val lease = NdGuardNpuLease()
        val env = LinkedHashMap<String, String>()
        val audioCloses = AtomicInteger(0)
        val stUnloads = AtomicInteger(0)
        var nextHandle = 500L

        val backend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = ++nextHandle
            override fun close(handle: Long) { audioCloses.incrementAndGet() }
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun smartTurnLoad(modelPath: String, nThreads: Int): Long = ++nextHandle
            override fun smartTurnUnload(handle: Long) { stUnloads.incrementAndGet() }
        }

        val packDir = tempFolder.newFolder("voice_223_item3")
        val asrFile = File(packDir, "cohere_asr.q4aud").apply { writeBytes(ByteArray(16)) }
        val ttsFile = File(packDir, "supertonic3_q8.q4aud").apply { writeBytes(ByteArray(16)) }
        val stFile = File(packDir, "smart_turn_v32_i8.q4st").apply { writeBytes(ByteArray(16)) }
        val packs = InstalledAudioPacksStatus(
            asrPackFile = asrFile,
            ttsPackFile = ttsFile,
            asrValid = true,
            ttsValid = true,
            asrModelKind = AudioModelKind.COHERE_ASR2,
            ttsModelKind = AudioModelKind.SUPERTONIC3_TTS,
            smartTurnModelFile = stFile,
            smartTurnValid = true,
        )

        val orch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("m223"),
            scratchDir = tempFolder.newFolder("s223"),
            backend = backend,
            packInspector = { packs },
            npuLease = lease,
            envSetter = { k, v -> env[k] = v },
        )
        orch.setVoiceHexagonNpuOffloadEnabled(enabled = true, forceCpuFallback = false)

        // Open BOTH warm native audio AND SmartTurn handles under VOICE_NPU
        orch.withTtsHandle { h -> assertTrue(h > 0L) }
        orch.withSmartTurnHandle { h -> assertTrue(h > 0L) }
        assertTrue(orch.isVoiceNpuLeaseHeld())
        assertEquals(0, audioCloses.get())
        assertEquals(0, stUnloads.get())

        // 1. :engine acquires LLM_ENGINE -> onRevoke MUST close BOTH warm native handles immediately!
        lease.syncFromRemoteProcess(remoteOwner = NpuTenant.LLM_ENGINE, remoteEpoch = 1L)
        assertFalse(orch.isVoiceNpuLeaseHeld())
        assertEquals(VoiceNpuStatusResolver.ENV_CPU_ONLY, env[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])
        assertEquals("Warm audio CDSP handle MUST close immediately on NPU revoke", 1, audioCloses.get())
        assertEquals("Warm SmartTurn CDSP handle MUST unload immediately on NPU revoke", 1, stUnloads.get())

        // 2. Re-open on NPU after :engine releases, then user disables offload -> MUST also retire warm handles!
        lease.clearRemoteProcessMirror("engine_idle")
        orch.withTtsHandle { h -> assertTrue(h > 0L) }
        orch.withSmartTurnHandle { h -> assertTrue(h > 0L) }
        assertTrue(orch.isVoiceNpuLeaseHeld())

        orch.setVoiceHexagonNpuOffloadEnabled(enabled = false, forceCpuFallback = false)
        assertFalse(orch.isVoiceNpuLeaseHeld())
        assertEquals(VoiceNpuStatusResolver.ENV_CPU_ONLY, env[HarmonyEngineService.ENV_VOICE_NPU_OFFLOAD])
        assertEquals("Disabling Voice NPU offload must retire warm audio handle", 2, audioCloses.get())
        assertEquals("Disabling Voice NPU offload must retire warm SmartTurn handle", 2, stUnloads.get())
        orch.close()
    }

    @Test
    fun item3_p1_revokeMidBorrowRetiresHandleUponReturnWithoutDeadlock() {
        val lease = NdGuardNpuLease()
        val env = LinkedHashMap<String, String>()
        val closedLatch = CountDownLatch(1)
        val audioCloses = AtomicInteger(0)

        val backend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 901L
            override fun close(handle: Long) {
                audioCloses.incrementAndGet()
                closedLatch.countDown()
            }
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun smartTurnLoad(modelPath: String, nThreads: Int): Long = 0L
            override fun smartTurnUnload(handle: Long) {}
        }

        val packDir = tempFolder.newFolder("voice_223_borrow")
        val asr = File(packDir, "cohere_asr.q4aud").apply { writeBytes(ByteArray(16)) }
        val tts = File(packDir, "supertonic3_q8.q4aud").apply { writeBytes(ByteArray(16)) }
        val packs = InstalledAudioPacksStatus(
            asrPackFile = asr,
            ttsPackFile = tts,
            asrValid = true,
            ttsValid = true,
            asrModelKind = AudioModelKind.COHERE_ASR2,
            ttsModelKind = AudioModelKind.SUPERTONIC3_TTS,
        )

        val orch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("mb223"),
            scratchDir = tempFolder.newFolder("sb223"),
            backend = backend,
            packInspector = { packs },
            npuLease = lease,
            envSetter = { k, v -> env[k] = v },
        )
        orch.setVoiceHexagonNpuOffloadEnabled(enabled = true, forceCpuFallback = false)

        // Revoke arrives WHILE inside withTtsHandle borrow -> defers close safely until borrow exits, then closes!
        orch.withTtsHandle { h ->
            assertEquals(901L, h)
            lease.syncFromRemoteProcess(remoteOwner = NpuTenant.IMAGE_DIT, remoteEpoch = 3L)
            assertEquals("Must not destroy handle mid-JNI borrow", 0, audioCloses.get())
        }
        assertTrue("Handle MUST close immediately when borrow returns after revoke", closedLatch.await(2, TimeUnit.SECONDS))
        assertEquals(1, audioCloses.get())
        orch.close()
    }

    @Test
    fun item3_p1_tokenFencedIdleReleaseNeverWipesConcurrentFreshVoiceNpuLease() {
        val lease = NdGuardNpuLease()
        val env = LinkedHashMap<String, String>()
        val backend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 902L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun smartTurnLoad(modelPath: String, nThreads: Int): Long = 0L
            override fun smartTurnUnload(handle: Long) {}
        }

        val packDir = tempFolder.newFolder("voice_223_fenced")
        val asr = File(packDir, "cohere_asr.q4aud").apply { writeBytes(ByteArray(16)) }
        val tts = File(packDir, "supertonic3_q8.q4aud").apply { writeBytes(ByteArray(16)) }
        val packs = InstalledAudioPacksStatus(
            asrPackFile = asr,
            ttsPackFile = tts,
            asrValid = true,
            ttsValid = true,
            asrModelKind = AudioModelKind.COHERE_ASR2,
            ttsModelKind = AudioModelKind.SUPERTONIC3_TTS,
        )

        val orch = OfflineAudioOrchestrator(
            audioModelsDir = tempFolder.newFolder("mf223"),
            scratchDir = tempFolder.newFolder("sf223"),
            backend = backend,
            packInspector = { packs },
            npuLease = lease,
            envSetter = { k, v -> env[k] = v },
        )

        // Simulate a concurrent/fresh VOICE_NPU lease held on the shared NdGuardNpuLease while
        // orch has voiceNpuLeaseToken == null (idle) and runs release paths (#3583 P1).
        val freshRevoked = AtomicInteger(0)
        val freshAcq = lease.tryAcquire(
            tenant = NpuTenant.VOICE_NPU,
            onRevoke = { freshRevoked.incrementAndGet() },
        )
        assertTrue(freshAcq.granted && freshAcq.token != null)

        // Toggling offload off / releasing idle weights / closing an idle orchestrator whose
        // own token is null MUST NOT wipe the newer concurrent VOICE_NPU lease or its onRevoke!
        orch.setVoiceHexagonNpuOffloadEnabled(enabled = false, forceCpuFallback = false)
        orch.releaseNativeSession()
        orch.close()

        assertTrue(
            "Token-fenced release MUST NOT drop a freshly acquired concurrent VOICE_NPU lease",
            lease.isTokenActive(freshAcq.token),
        )
        assertTrue(lease.isOwnedBy(NpuTenant.VOICE_NPU))
        assertEquals(0, freshRevoked.get())

        // Verify the fresh lease's onRevoke callback is still intact (not silently erased!)
        lease.preemptAndRevoke("verify_callback_preserved")
        assertEquals("Fresh VOICE_NPU onRevoke callback must remain intact", 1, freshRevoked.get())

        // Structural guard: zero un-fenced releaseIfOwnedBy(VOICE_NPU) calls remain in OfflineAudioOrchestrator
        val orchSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/OfflineAudioOrchestrator.kt").readText()
        assertFalse(
            "OfflineAudioOrchestrator must NOT call un-fenced releaseIfOwnedBy(NpuTenant.VOICE_NPU)",
            orchSrc.contains("releaseIfOwnedBy(NpuTenant.VOICE_NPU)"),
        )
    }

    // =========================================================================
    // Item 4 [P1]: HtpLifecycleGuard 60 s runtime state + intentional unload recovery
    // =========================================================================

    @Test
    fun item4_p1_htpGuardRuntimeStateAndIntentionalStopWiring() {
        var scheduledAction: (() -> Unit)? = null
        val triggers = mutableListOf<HtpTeardownTrigger>()
        val controller = HtpLifecycleGuardController(
            hooks = object : HtpTeardownHooks {
                override fun onHtpIfaceStop(trigger: HtpTeardownTrigger) { triggers += trigger }
                override fun onFastRpcMunmap(trigger: HtpTeardownTrigger) {}
                override fun onRpcMemFree(trigger: HtpTeardownTrigger) {}
            },
            npuLease = NdGuardNpuLease(),
            scheduleDelay = { _, action ->
                scheduledAction = action
                return@HtpLifecycleGuardController { if (scheduledAction === action) scheduledAction = null }
            },
        )
        controller.markSessionActive()
        assertFalse(controller.onUiBackground(inferenceBusy = true, keepLoaded = false))
        assertNull("60 s timer must stay unarmed while generating", scheduledAction)

        // Runtime state notification when background generation completes MUST arm the 60 s timer!
        assertTrue(controller.updateRuntimeState(inferenceBusy = false))
        assertNotNull("Finishing generation in background MUST arm 60 s idle unload timer", scheduledAction)
        scheduledAction?.invoke()
        assertEquals(listOf(HtpTeardownTrigger.BACKGROUND_IDLE_60S), triggers)

        // Verify live production wiring across HtpLifecycleGuardService, HarmonyEngineService & HarmonyViewModel
        val guardSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HtpLifecycleGuardService.kt").readText()
        assertTrue(guardSrc.contains("fun notifyRuntimeState("))
        assertTrue(guardSrc.contains("live.updateRuntimeState("))

        val engSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        val onDestroyBlock = engSrc.substringAfter("override fun onDestroy()").substringBefore("super.onDestroy()")
        assertTrue(
            "HarmonyEngineService.onDestroy() MUST broadcast running=false so :app never treats STOP_SERVICE_DIRECT as a crash",
            onDestroyBlock.contains("broadcastState(running = false"),
        )

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("HtpLifecycleGuardService.notifyRuntimeState("))
        val unbindCbBlock = vmSrc.substringAfter("HtpLifecycleGuardService.registerEngineUnbindCallback {")
            .substringBefore("registerBatteryShutdownReceiver()")
        assertTrue(unbindCbBlock.contains("userRequestedEngineStop.set(true)"))
        assertTrue(unbindCbBlock.contains("engineStartOrRunning.set(false)"))
        assertTrue(unbindCbBlock.contains("unbindEngineServiceSafely()"))
    }

    // =========================================================================
    // Item 5 [P1]: ORDINARY_BOOK_IMLAI + 4 OrdinaryArabicScriptConverter Fixes
    // =========================================================================

    @Test
    fun item5_p1_ordinaryBookPolicyActuallyConvertsAndFourArabicCorruptionRulesAreFixed() {
        // 1. Word-final genitive hamza + kasra MUST NOT become ئِ
        val genitives = "ٱلْمَاءِ وَٱلسَّمَاءِ وَٱلشَّيْءِ"
        val outGen = OrdinaryArabicScriptConverter.toOrdinaryScript(genitives)
        assertTrue("الْمَاءِ must stay الْمَاءِ, got: $outGen", outGen.contains("الْمَاءِ"))
        assertTrue("السَّمَاءِ must stay السَّمَاءِ, got: $outGen", outGen.contains("السَّمَاءِ"))
        assertTrue("الشَّيْءِ must stay الشَّيْءِ, got: $outGen", outGen.contains("الشَّيْءِ"))
        assertFalse("Must NOT corrupt final ءِ into ئِ: $outGen", outGen.contains("ئِ"))

        // 2. Medial hamza + kasra with a following Arabic letter STILL seats properly (أَءِلَٰهٌ -> أَئِلَٰهٌ)
        assertTrue(OrdinaryArabicScriptConverter.toOrdinaryScript("أَءِلَٰهٌ").contains("أَئِلَٰهٌ"))

        // 3. Preceding alef before hamza+alef MUST NOT turn feminine plurals/duals into آ
        val plurals = "ٱ إجراءات قراءات لقاءات سماءان"
        val outPlurals = OrdinaryArabicScriptConverter.toOrdinaryScript(plurals)
        assertTrue("إجراءات must stay verbatim, got: $outPlurals", outPlurals.contains("إجراءات"))
        assertTrue("قراءات must stay verbatim, got: $outPlurals", outPlurals.contains("قراءات"))
        assertTrue("لقاءات must stay verbatim, got: $outPlurals", outPlurals.contains("لقاءات"))
        assertTrue("سماءان must stay verbatim, got: $outPlurals", outPlurals.contains("سماءان"))

        // 4. seatTatweelHamza MUST NOT collapse accusative tanween or kasra-preceded tatweel-hamza into آ
        fun stripHarakat(s: String): String = s.replace(Regex("[\\u064B-\\u065F\\u0670\\u0640\\u06D6-\\u06ED]"), "")
        val khata = OrdinaryArabicScriptConverter.toOrdinaryScript("خَطَـًٔا مُتَّكَـًٔا مِـَٔات")
        assertFalse("خَطَـًٔا / مُتَّكَـًٔا must NEVER become آً, got: $khata", khata.contains("آ"))
        assertEquals("خطأا متكأا مئات", stripHarakat(khata))
        // Golden case بِـَٔايَٰتِ MUST still produce بِآيَاتِ!
        assertEquals("بآيات", stripHarakat(OrdinaryArabicScriptConverter.toOrdinaryScript("بِـَٔايَٰتِ")))

        // 5. Medial small-waw U+06E5 converts to و while word-final small-waw drops cleanly
        val smallWaw = OrdinaryArabicScriptConverter.toOrdinaryScript("ٱلْمَوْءُۥدَةُ يَسْتَوُۥنَ رَبُّهُۥ")
        assertEquals("الموءودة يستوون ربه", stripHarakat(smallWaw))

        // 6. WaraqaOcrSessionManager ORDINARY_BOOK_IMLAI converts ordinary printed books with stray
        //    Uthmani marks instead of self-defeating via containsUthmaniQuranMarkers(), while
        //    isVerifiedSacredQuran=true and SACRED_QURAN_UTHMANI_VERBATIM remain 100% verbatim!
        val dir = tempFolder.newFolder("ocr_223_item5")
        val vlocrFile = File(dir, "book_test.q4vlocr").apply {
            writeBytes("Q4VO\u0001\u0000\u0000\u0000ordinary_book_pack".toByteArray(Charsets.US_ASCII))
        }
        val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
            .digest(vlocrFile.readBytes())
            .joinToString("") { "%02x".format(it) }
        val strayUthmaniBookPage = "ٱلْكِتَٰبُ فِى ٱلْمَاءِ يَسْتَوُۥنَ"
        val backend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 0L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String = "{}"
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun destroy(handle: Long) {}
            override fun vlocrOpen(q4vlocrPath: String, numThreads: Int, verifyCrc32: Boolean): Long = 777L
            override fun vlocrRecognizeRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, maxTokens: Int): String =
                JSONObject().put("text", strayUthmaniBookPage).put("elapsed_ms", 42.0).toString()
            override fun vlocrClose(handle: Long) {}
        }
        val session = WaraqaOcrSessionManager(backend = backend, vlocrIdleTtlMs = 0L)
        val rgba = ByteArray(16 * 16 * 4)

        val ordinaryRes = session.recognizeAutoFormatRgba(
            modelPath = vlocrFile.absolutePath,
            rgbaBytes = rgba,
            width = 16,
            height = 16,
            expectedSha256 = expectedSha,
            scriptPolicy = OcrScriptPolicy.ORDINARY_BOOK_IMLAI,
            isVerifiedSacredQuran = false,
        )
        assertTrue(ordinaryRes.isSuccess)
        assertEquals(
            "ORDINARY_BOOK_IMLAI must actually convert ordinary pages with >=2 Uthmani marks",
            "الكتاب في الماء يستوون",
            stripHarakat(ordinaryRes.text),
        )

        val verifiedQuranRes = session.recognizeAutoFormatRgba(
            modelPath = vlocrFile.absolutePath,
            rgbaBytes = rgba,
            width = 16,
            height = 16,
            expectedSha256 = expectedSha,
            scriptPolicy = OcrScriptPolicy.ORDINARY_BOOK_IMLAI,
            isVerifiedSacredQuran = true,
        )
        assertEquals(
            "Verified Sacred Quran MUST remain 100% verbatim even under ORDINARY_BOOK_IMLAI",
            strayUthmaniBookPage,
            verifiedQuranRes.text,
        )

        val sacredPolicyRes = session.recognizeAutoFormatRgba(
            modelPath = vlocrFile.absolutePath,
            rgbaBytes = rgba,
            width = 16,
            height = 16,
            expectedSha256 = expectedSha,
            scriptPolicy = OcrScriptPolicy.SACRED_QURAN_UTHMANI_VERBATIM,
            isVerifiedSacredQuran = false,
        )
        assertEquals(strayUthmaniBookPage, sacredPolicyRes.text)
        session.close()
    }

    // =========================================================================
    // Item 6 [P1]: HtmlToMarkdown Unicode length-expanding uppercase letters (Turkish İ)
    // =========================================================================

    @Test
    fun item6_p1_htmlToMarkdownHandlesTurkishDottedCapitalIWithoutIndexCrashOrCorruption() {
        val boldTurkish = HtmlToMarkdown.convert("<b>\u0130\u0130\u0130\u0130\u0130</b>")
        assertEquals("**\u0130\u0130\u0130\u0130\u0130**", boldTurkish)

        val mixedHtml = "<H1>\u0130stanbul</H1><P><em>\u0130\u0130</em> and <a href=\"https://example.com\">\u0130Link</a></P>"
        val md = HtmlToMarkdown.convert(mixedHtml)
        assertTrue("Heading must preserve exact İ: $md", md.contains("# \u0130stanbul"))
        assertTrue("Italic must preserve exact İİ: $md", md.contains("*\u0130\u0130*"))
        assertTrue("Link must preserve exact text & URL: $md", md.contains("[\u0130Link](https://example.com)"))

        val tableHtml = "<table><tr><th>\u01301</th><th>\u01302</th></tr><tr><td>\u0130\u0130</td><td>ok</td></tr></table>"
        val tableMd = HtmlToMarkdown.convert(tableHtml)
        assertTrue(tableMd.contains("| \u01301 | \u01302 |"))
        assertTrue(tableMd.contains("| \u0130\u0130 | ok |"))
    }

    // =========================================================================
    // Item 7 [P1]: Profile-scoped BYOM cancel isolation
    // =========================================================================

    @Test
    fun item7_p1_profileScopedByomCancelNeverKillsOfficialOrSiblingProfile() {
        val fname = "custom_model.q4rm"
        val officialId = ModelTransferJobService.jobIdFor(fname)
        val profAId = ModelTransferJobService.jobIdFor("byom_alpha_$fname")
        val profBId = ModelTransferJobService.jobIdFor("byom_beta_$fname")
        assertNotEquals(officialId, profAId)
        assertNotEquals(profAId, profBId)

        // 1. Scoped cancel for byom_alpha cancels ONLY byom_alpha, leaving official + byom_beta intact
        val plan = ModelTransferJobService.computeCancelPlan(
            filename = fname,
            profileId = "byom_alpha",
            trackedByomProfiles = setOf("byom_alpha", "byom_beta"),
        )
        assertEquals(setOf(profAId), plan.jobIdsToCancel)
        assertFalse("Official jobId MUST NOT be cancelled", officialId in plan.jobIdsToCancel)
        assertFalse("Sibling BYOM profile jobId MUST NOT be cancelled", profBId in plan.jobIdsToCancel)
        assertEquals(setOf("byom_beta"), plan.remainingTrackedProfiles)
        assertEquals("byom_alpha", plan.scopedProfileId)

        // 2. DownloadProgressBus.removeForProfile preserves official & sibling entries
        DownloadProgressBus.update(
            DownloadTransferStatus(filename = fname, state = "RUNNING", profileId = "", backend = "uidt"),
        )
        DownloadProgressBus.removeForProfile(fname, "byom_alpha")
        assertNotNull("Cancelling BYOM profile MUST NOT clear official progress entry", DownloadProgressBus.transfers.value[fname])

        DownloadProgressBus.update(
            DownloadTransferStatus(filename = fname, state = "RUNNING", profileId = "byom_beta", backend = "uidt"),
        )
        DownloadProgressBus.removeForProfile(fname, "byom_alpha")
        assertEquals("byom_beta", DownloadProgressBus.transfers.value[fname]?.profileId)
        DownloadProgressBus.removeForProfile(fname, "byom_beta")
        assertNull("Matching BYOM profile entry MUST be removed", DownloadProgressBus.transfers.value[fname])
    }

    // =========================================================================
    // Item 8 [P1]: Source check (live concurrency test runs in testSideload)
    // =========================================================================

    @Test
    fun item8_p1_sideloadCuaControllerRechecksGenerationAndPhaseBeforeDispatchAction() {
        val src = resolveAppFile("src/sideload/java/com/harmony/app/cua/SideloadCuaController.kt").readText()
        val afterReady = src.substringAfter("val ready = runCatching { driver.isBackendReady() }.getOrDefault(false)")
        val beforeDispatch = afterReady.substringBefore("driver.dispatchAction(safeSummary, cx, cy)")
        assertTrue(
            "Must re-check stepGeneration before driver.dispatchAction()",
            beforeDispatch.contains("stepGeneration != myStepGen"),
        )
        assertTrue(
            "Must re-check PearlCursorPhase.ACTING before driver.dispatchAction()",
            beforeDispatch.contains("PearlCursorPhase.ACTING"),
        )
    }

    // =========================================================================
    // Item 9 [P1]: CreativeStudioSheet HTTP-header CSP, comment-safe <head>, cookies
    // =========================================================================

    @Test
    fun item9_p1_creativeStudioSandboxUsesHttpHeaderCspCommentSafeHeadAndBlocksFirstPartyCookies() {
        val hostile = """
            <!doctype html>
            <!-- <head> fake comment head </head> -->
            <html><head>
            <meta http-equiv="refresh" content="0;url=https://evil.example/">
            <title>Studio</title>
            </head><body><h1>OK</h1></body></html>
        """.trimIndent()
        val hardened = StudioWebViewSandbox.hardenPreviewHtml(hostile)
        assertFalse("Meta refresh must be stripped by LiveCanvasSandboxPolicy", hardened.contains("http-equiv=\"refresh\"", ignoreCase = true))
        val commentEnd = hardened.indexOf("-->")
        val cspPos = hardened.indexOf("Content-Security-Policy")
        assertTrue("CSP meta must be injected into the REAL <head>, never inside an HTML comment", cspPos > commentEnd)

        val src = resolveAppFile("src/main/java/com/harmony/qwen4/ui/CreativeStudioSheet.kt").readText()
        assertTrue("Must delegate HTTP CSP response via LiveCanvasSandboxPolicy", src.contains("LiveCanvasSandboxPolicy.buildCspDocumentResponse("))
        assertTrue("Must intercept STUDIO_BASE_URL to serve HTTP CSP headers", src.contains("StudioWebViewSandbox.buildStudioDocumentResponse("))
        assertTrue("Must load STUDIO_BASE_URL via loadUrl instead of loadDataWithBaseURL", src.contains("loadUrl(StudioWebViewSandbox.STUDIO_BASE_URL)"))
        assertFalse("Must NOT use meta-only loadDataWithBaseURL in CreativeStudioSheet", src.contains("loadDataWithBaseURL("))
        assertTrue("Must disable first-party cookies", src.contains("setAcceptCookie(false)"))
        assertTrue("Must disable third-party cookies", src.contains("setAcceptThirdPartyCookies(this, false)"))
        assertTrue("Must clear cookies & WebStorage on dispose", src.contains("WebStorage.getInstance().deleteAllData()"))
    }

    // =========================================================================
    // Item 10 [P2]: Post-handoff NPU resume order + AlphaWhiteCompositor + MediaEncoder
    // =========================================================================

    @Test
    fun item10_p2_postHandoffResumeLeaseOrderAndBitmapSafetyHardening() {
        val lease = NdGuardNpuLease()

        // 1. CPU-only session before suspend -> resumes without spuriously acquiring LLM_ENGINE
        val cpuDecision = HarmonyEngineService.decidePostHandoffResumeLease(
            hadNpuLeaseBeforeSuspend = false,
            forceCpuFallback = false,
            npuLease = lease,
        )
        assertTrue(cpuDecision.allowNativeResume)
        assertNull(cpuDecision.token)
        assertTrue("CPU-only resume must leave NPU lease idle", lease.isIdle())

        // 2. NPU session before suspend -> re-acquires LLM_ENGINE strictly before safeResumeEngine
        val npuDecision = HarmonyEngineService.decidePostHandoffResumeLease(
            hadNpuLeaseBeforeSuspend = true,
            forceCpuFallback = false,
            npuLease = lease,
        )
        assertTrue(npuDecision.allowNativeResume)
        assertNotNull(npuDecision.token)
        assertTrue(lease.isOwnedBy(NpuTenant.LLM_ENGINE))

        // 3. If thermal escalated to CRITICAL while suspended -> fail closed (allowNativeResume = false)
        lease.release(npuDecision.token)
        lease.onThermalStatusChanged(PowerManager.THERMAL_STATUS_CRITICAL)
        val blockedDecision = HarmonyEngineService.decidePostHandoffResumeLease(
            hadNpuLeaseBeforeSuspend = true,
            forceCpuFallback = false,
            npuLease = lease,
        )
        assertFalse("Must fail closed without resuming HTP when thermal is CRITICAL", blockedDecision.allowNativeResume)
        assertNull(blockedDecision.token)

        // 4. Verify live HarmonyEngineService re-acquires BEFORE safeResumeEngine,
        //    AlphaWhiteCompositor handles recycled/HARDWARE/non-premultiplied bitmaps,
        //    WaraqaOcrService wraps PDF export compositing in runCatching,
        //    and MediaEncoder recycles scaled bitmap in finally.
        val engSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        val handoffBlock = engSrc.substringAfter("val hadNpuLeaseBeforeSuspend =")
        val decisionIdx = handoffBlock.indexOf("decidePostHandoffResumeLease(")
        val resumeIdx = handoffBlock.indexOf("HarmonyNative.safeResumeEngine(")
        assertTrue("decidePostHandoffResumeLease MUST run strictly BEFORE safeResumeEngine()", decisionIdx in 0 until resumeIdx)

        val alphaSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ocr/AlphaWhiteCompositor.kt").readText()
        assertTrue(alphaSrc.contains("if (src.isRecycled"))
        assertTrue(alphaSrc.contains("Bitmap.Config.HARDWARE"))
        assertTrue(alphaSrc.contains("!readable.isPremultiplied"))

        val ocrSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ocr/WaraqaOcrService.kt").readText()
        val pdfBlock = ocrSrc.substringAfter("fun exportBitmapToSearchablePdf(").substringBefore("fun onTrimMemory(")
        assertTrue(pdfBlock.contains("if (bitmap.isRecycled)"))
        assertTrue(pdfBlock.contains("runCatching {") && pdfBlock.contains("AlphaWhiteCompositor.compositeBitmapOnWhiteIfAlpha(bitmap)"))

        val mediaSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/MediaEncoder.kt").readText()
        val encodeBlock = mediaSrc.substringAfter("fun encodeBitmap(").substringBefore("fun decodeDataUriThumbnail(")
        assertTrue("MediaEncoder.encodeBitmap must recycle scaled bitmap in finally", encodeBlock.contains("} finally {") && encodeBlock.contains("s.recycle()"))
    }
}
