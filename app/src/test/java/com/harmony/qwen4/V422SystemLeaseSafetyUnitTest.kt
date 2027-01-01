// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.ComponentCallbacks2
import com.harmony.qwen4.engine.ElasticTrimLevel
import com.harmony.qwen4.engine.EngineExitKind
import com.harmony.qwen4.engine.EngineLkgConfigStore
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.MemoryPressureController
import com.harmony.qwen4.engine.NdGuardNpuLease
import com.harmony.qwen4.engine.NpuTenant
import com.harmony.qwen4.engine.TrimDispatchOutcome
import com.harmony.qwen4.reflex.ReflexBackend
import com.harmony.qwen4.reflex.ReflexNativeEngine
import com.harmony.qwen4.service.HarmonyImageNative
import com.harmony.qwen4.service.HarmonyImageService
import com.harmony.qwen4.service.HarmonyStreamKeepAliveService
import com.harmony.qwen4.service.StreamWakeLockRenewer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Batch A-1 regression test suite covering Harmony v4.2.2 P0/P1 Native JNI, NPU Leases,
 * Engine Lifecycle, Stream Keep-Alive, Image Service, Memory Pressure, and LKG Store fixes:
 * - `#242.1` (P0): `ReflexNativeEngine` handle borrow refcount prevents UAF on concurrent `close()`
 * - `#242.2`, `#316` (closes `#317`), `#326`, `#333`: `HarmonyEngineService` lifecycle, leases,
 *   exception handling, and power-lock synchronization
 * - `#243.1`: `MemoryPressureController` explicit `TRIM_MEMORY_BACKGROUND (40)` mapping
 * - `#328`, `#329`: `NdGuardNpuLease` callback chaining & unfenced `remoteEpoch == 0L` rejection
 * - `#311`, `#315`: `EngineLkgConfigStore` fsync + atomic rename + error logging + schema version gate
 * - `#240.3`: `HarmonyImageNative` / `HarmonyImageService` close/generate concurrency, stale error
 *   clearing, raw slot cleanup, cleanup-aware self-kill, and heterogeneous batch progress math
 * - `#330`: `HarmonyStreamKeepAliveService` bounded wake-lock renewal for streams > 5 minutes
 */
class V422SystemLeaseSafetyUnitTest {

    @get:Rule
    val tempFolder: TemporaryFolder = TemporaryFolder.builder()
        .parentFolder(File("build/tmp").apply { mkdirs() })
        .build()

    @Before
    fun setUp() {
        NdGuardNpuLease.shared.resetForTest()
        HarmonyImageNative.resetForTest()
        HarmonyStreamKeepAliveService.activeWakeLockRenewHook.set(null)
        HarmonyStreamKeepAliveService.lifecycleCoordinator.resetForTest()
    }

    @After
    fun tearDown() {
        NdGuardNpuLease.shared.resetForTest()
        HarmonyImageNative.resetForTest()
        HarmonyStreamKeepAliveService.activeWakeLockRenewHook.set(null)
        HarmonyStreamKeepAliveService.lifecycleCoordinator.resetForTest()
    }

    private fun resolveAppFile(relativePath: String): File {
        val candidates = listOf(File(relativePath), File("app", relativePath))
        return candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    // =========================================================================
    // #242.1 (P0): ReflexNativeEngine native handle borrow refcount safety
    // =========================================================================

    @Test
    fun issue242_1_p0_reflexCloseWaitsForInFlightApplyTpsCapCancelAndClearCancel() {
        val inTpsCap = CountDownLatch(1)
        val allowTpsCapExit = CountDownLatch(1)
        val inCancel = CountDownLatch(1)
        val allowCancelExit = CountDownLatch(1)
        val inClearCancel = CountDownLatch(1)
        val allowClearCancelExit = CountDownLatch(1)

        val closeCount = AtomicInteger(0)
        val closedHandle = AtomicBoolean(false)
        val uafDetected = AtomicBoolean(false)
        val blockNextCancel = AtomicBoolean(false)
        val blockNextClearCancel = AtomicBoolean(false)
        val nextHandle = AtomicInteger(100)

        val fakeBackend = object : ReflexBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(
                q4rfPath: String,
                numThreads: Int,
                maxCtx: Int,
                coreMask: Long,
                busPaceMaxTokS: Float,
                verifySha256: Boolean,
            ): Long {
                closedHandle.set(false)
                return nextHandle.incrementAndGet().toLong()
            }

            override fun reset(handle: Long) = Unit
            override fun setBusPace(handle: Long, maxTokS: Float): Int = 0
            override fun setCoreAffinity(handle: Long, coreMask: Long): Long = 0L
            override fun cancel(handle: Long) {
                if (closedHandle.get()) uafDetected.set(true)
                if (blockNextCancel.compareAndSet(true, false)) {
                    inCancel.countDown()
                    allowCancelExit.await(3, TimeUnit.SECONDS)
                    if (closedHandle.get()) uafDetected.set(true)
                }
            }

            override fun clearCancel(handle: Long) {
                if (closedHandle.get()) uafDetected.set(true)
                if (blockNextClearCancel.compareAndSet(true, false)) {
                    inClearCancel.countDown()
                    allowClearCancelExit.await(3, TimeUnit.SECONDS)
                    if (closedHandle.get()) uafDetected.set(true)
                }
            }

            override fun prefill(handle: Long, tokenIds: IntArray): Int = 0
            override fun step(handle: Long, tokenId: Int, temperature: Float, topK: Int, topP: Float, seed: Long): Int = 0
            override fun generate(
                handle: Long,
                promptIds: IntArray,
                maxNewTokens: Int,
                temperature: Float,
                topK: Int,
                topP: Float,
                seed: Long,
            ): IntArray = intArrayOf(1)

            override fun getStatsJson(handle: Long): String = "{}"
            override fun close(handle: Long) {
                closedHandle.set(true)
                closeCount.incrementAndGet()
            }

            override fun slotCreate(handle: Long): Int = 0
            override fun slotReset(handle: Long, slotId: Int): Int = 0
            override fun slotSelect(handle: Long, slotId: Int): Int = 0
            override fun slotDestroy(handle: Long, slotId: Int): Int = 0
            override fun setTpsCap(handle: Long, maxTps: Float): Int {
                if (closedHandle.get()) uafDetected.set(true)
                inTpsCap.countDown()
                allowTpsCapExit.await(3, TimeUnit.SECONDS)
                if (closedHandle.get()) uafDetected.set(true)
                return 0
            }

            override fun routeIntentJson(
                handle: Long,
                promptIds: IntArray,
                routeTokenIds: IntArray,
                handleTokenIds: IntArray,
                enforceNoneForLocal: Boolean,
            ): String? = null
        }

        val engine = ReflexNativeEngine(backend = fakeBackend)
        val modelA = tempFolder.newFile("reflex_a.q4rf").apply { writeBytes(ByteArray(32)) }
        val modelB = tempFolder.newFile("reflex_b.q4rf").apply { writeBytes(ByteArray(32)) }
        assertTrue(engine.openIfAvailable(modelA))

        // 1. Concurrent applyTpsCap vs close(): backend.close(h) MUST wait until setTpsCap exits!
        val tpsThread = Thread { assertTrue(engine.applyTpsCap(12.0f)) }
        tpsThread.start()
        assertTrue(inTpsCap.await(2, TimeUnit.SECONDS))

        val closeDone = CountDownLatch(1)
        val closeThread = Thread {
            engine.close()
            closeDone.countDown()
        }
        closeThread.start()

        assertFalse(
            "backend.close(h) must NEVER execute while applyTpsCap() holds a handle borrow",
            closeDone.await(150, TimeUnit.MILLISECONDS),
        )
        assertEquals(0, closeCount.get())
        assertFalse(closedHandle.get())

        allowTpsCapExit.countDown()
        assertTrue(closeDone.await(2, TimeUnit.SECONDS))
        tpsThread.join(2_000L)
        closeThread.join(2_000L)
        assertEquals("backend.close(h) must run exactly once after borrow drains", 1, closeCount.get())
        assertFalse("Zero native handle UAF allowed", uafDetected.get())
        assertFalse(engine.isReady)

        // 2. Concurrent cancel() vs openIfAvailable(modelB) (which calls closeLocked()):
        assertTrue(engine.openIfAvailable(modelA))
        blockNextCancel.set(true)
        val cancelThread = Thread { engine.cancel() }
        cancelThread.start()
        assertTrue(inCancel.await(2, TimeUnit.SECONDS))

        val reopenDone = CountDownLatch(1)
        val reopenThread = Thread {
            assertTrue(engine.openIfAvailable(modelB))
            reopenDone.countDown()
        }
        reopenThread.start()
        assertFalse(
            "openIfAvailable() closeLocked() must wait for in-flight cancel() borrow",
            reopenDone.await(150, TimeUnit.MILLISECONDS),
        )
        assertEquals(1, closeCount.get())

        allowCancelExit.countDown()
        assertTrue(reopenDone.await(2, TimeUnit.SECONDS))
        cancelThread.join(2_000L)
        reopenThread.join(2_000L)
        assertEquals(2, closeCount.get())
        assertFalse(uafDetected.get())

        // 3. Concurrent clearCancel() vs close():
        blockNextClearCancel.set(true)
        val clearThread = Thread { engine.clearCancel() }
        clearThread.start()
        assertTrue(inClearCancel.await(2, TimeUnit.SECONDS))

        val close2Done = CountDownLatch(1)
        val close2Thread = Thread {
            engine.close()
            close2Done.countDown()
        }
        close2Thread.start()
        assertFalse(
            "close() must wait for in-flight clearCancel() borrow",
            close2Done.await(150, TimeUnit.MILLISECONDS),
        )
        assertEquals(2, closeCount.get())

        allowClearCancelExit.countDown()
        assertTrue(close2Done.await(2, TimeUnit.SECONDS))
        clearThread.join(2_000L)
        close2Thread.join(2_000L)
        assertEquals(3, closeCount.get())
        assertFalse(uafDetected.get())
    }

    // =========================================================================
    // #243.1: MemoryPressureController explicit TRIM_MEMORY_BACKGROUND (40)
    // =========================================================================

    @Test
    @Suppress("DEPRECATION")
    fun issue243_1_trimMemoryBackgroundMapsToModerateKvNotCriticalRelease() {
        assertEquals(
            ElasticTrimLevel.MODERATE_KV,
            MemoryPressureController.mapAndroidTrimLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND),
        )
        assertEquals(
            ElasticTrimLevel.MODERATE_KV,
            MemoryPressureController.mapAndroidTrimLevel(ComponentCallbacks2.TRIM_MEMORY_MODERATE),
        )
        assertEquals(
            ElasticTrimLevel.MODERATE_KV,
            MemoryPressureController.mapAndroidTrimLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN),
        )
        assertEquals(
            ElasticTrimLevel.CRITICAL_RELEASE,
            MemoryPressureController.mapAndroidTrimLevel(ComponentCallbacks2.TRIM_MEMORY_COMPLETE),
        )
        assertEquals(
            ElasticTrimLevel.CRITICAL_RELEASE,
            MemoryPressureController.mapAndroidTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL),
        )
        assertEquals(
            ElasticTrimLevel.MODERATE_KV,
            MemoryPressureController.mapAndroidTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW),
        )
        assertEquals(
            ElasticTrimLevel.LIGHT_UI,
            MemoryPressureController.mapAndroidTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE),
        )
        assertEquals(
            ElasticTrimLevel.NONE,
            MemoryPressureController.mapAndroidTrimLevel(0),
        )

        val dispatched = mutableListOf<Pair<ElasticTrimLevel, String>>()
        val ctrl = MemoryPressureController(
            scope = null,
            onExecuteElasticTrim = { lvl, reason -> dispatched += (lvl to reason) },
        )
        val outcome = ctrl.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
        assertEquals(TrimDispatchOutcome.EXECUTED, outcome)
        assertEquals(1, dispatched.size)
        assertEquals(
            "Routine Android 14-16 TRIM_MEMORY_BACKGROUND (40) must NOT evict via CRITICAL_RELEASE",
            ElasticTrimLevel.MODERATE_KV,
            dispatched.single().first,
        )
    }

    // =========================================================================
    // #328 & #329: NdGuardNpuLease callback chaining & remoteEpoch fencing
    // =========================================================================

    @Test
    fun issue328_sameTenantReacquireChainsPriorOnRevokeCallbacksWithoutLoss() {
        val lease = NdGuardNpuLease()
        val calls = mutableListOf<String>()

        val firstCb: () -> Unit = {
            calls += "cb1"
            throw IllegalStateException("cb1 failure must not prevent cb2")
        }
        val secondCb: () -> Unit = { calls += "cb2" }

        val acq1 = lease.tryAcquire(
            tenant = NpuTenant.VOICE_NPU,
            onRevoke = firstCb,
            allowSameTenantReacquire = true,
        )
        assertTrue(acq1.granted)

        val acq2 = lease.tryAcquire(
            tenant = NpuTenant.VOICE_NPU,
            onRevoke = secondCb,
            allowSameTenantReacquire = true,
        )
        assertTrue(acq2.granted)
        assertEquals("Same-tenant reacquire preserves active token", acq1.token, acq2.token)

        // Identical lambda reference re-registered -> deduplicated (invoked once)
        val acq3 = lease.tryAcquire(
            tenant = NpuTenant.VOICE_NPU,
            onRevoke = secondCb,
            allowSameTenantReacquire = true,
        )
        assertTrue(acq3.granted)

        lease.preemptAndRevoke("test_preempt")
        assertEquals(
            "Both chained onRevoke callbacks must execute on preemption (with identical refs deduped)",
            listOf("cb1", "cb2"),
            calls,
        )

        // Also verify remote primary preemption invokes all chained secondary callbacks
        val remoteCalls = mutableListOf<String>()
        assertTrue(
            lease.tryAcquire(NpuTenant.OCR_HMX, onRevoke = { remoteCalls += "ocr_a" }, allowSameTenantReacquire = true).granted,
        )
        assertTrue(
            lease.tryAcquire(NpuTenant.OCR_HMX, onRevoke = { remoteCalls += "ocr_b" }, allowSameTenantReacquire = true).granted,
        )
        lease.syncFromRemoteProcess(remoteOwner = NpuTenant.LLM_ENGINE, remoteEpoch = 1L)
        assertEquals(listOf("ocr_a", "ocr_b"), remoteCalls)

        // Normal release clears chained callbacks so a later preempt is a no-op
        lease.clearRemoteProcessMirror("done")
        val afterReleaseCalls = AtomicInteger(0)
        val tok = lease.tryAcquire(NpuTenant.VOICE_NPU, onRevoke = { afterReleaseCalls.incrementAndGet() }).token
        assertTrue(lease.release(tok))
        lease.preemptAndRevoke("idle_preempt")
        assertEquals(0, afterReleaseCalls.get())
    }

    @Test
    fun issue329_unfencedRemoteEpochZeroIsRejectedWhenRemotePrimaryEpochIsPositive() {
        val lease = NdGuardNpuLease()

        // 1. Authoritative fenced :engine broadcast establishes LLM_ENGINE @ epoch 5
        val s1 = lease.syncFromRemoteProcess(remoteOwner = NpuTenant.LLM_ENGINE, remoteEpoch = 5L)
        assertEquals(NpuTenant.LLM_ENGINE, s1.owner)
        assertEquals(5L, s1.epoch)

        // 2. Delayed unfenced broadcast (remoteEpoch == 0L, e.g. IMAGE_GEN_PROGRESS) MUST NOT clobber LLM_ENGINE!
        val sDelayedImg = lease.syncFromRemoteProcess(remoteOwner = NpuTenant.IMAGE_DIT, remoteEpoch = 0L)
        assertEquals(NpuTenant.LLM_ENGINE, sDelayedImg.owner)
        assertEquals(5L, sDelayedImg.epoch)

        // 3. Delayed unfenced clear (remoteOwner = null, remoteEpoch = 0L) MUST NOT wipe LLM_ENGINE!
        val sDelayedClear = lease.syncFromRemoteProcess(remoteOwner = null, remoteEpoch = 0L)
        assertEquals(NpuTenant.LLM_ENGINE, sDelayedClear.owner)
        assertEquals(5L, sDelayedClear.epoch)

        // 4. Lower fenced epoch (4L < 5L) MUST also be rejected
        val sStaleEpoch = lease.syncFromRemoteProcess(remoteOwner = NpuTenant.IMAGE_DIT, remoteEpoch = 4L)
        assertEquals(NpuTenant.LLM_ENGINE, sStaleEpoch.owner)
        assertEquals(5L, sStaleEpoch.epoch)

        // 5. Monotonically advancing fenced clear (epoch 6L) clears owner while keeping epoch fence >= 6L
        val sCleared = lease.syncFromRemoteProcess(remoteOwner = null, remoteEpoch = 6L)
        assertNull(sCleared.owner)
        assertTrue(lease.isIdle())
        assertEquals(6L, sCleared.epoch)

        // 6. Delayed unfenced remoteEpoch == 0L after fenced clear STILL cannot resurrect stale IMAGE_DIT!
        val sPostClearDelayed = lease.syncFromRemoteProcess(remoteOwner = NpuTenant.IMAGE_DIT, remoteEpoch = 0L)
        assertNull("Delayed epoch=0 broadcast must not resurrect stale owner after fenced clear", sPostClearDelayed.owner)
        assertTrue(lease.isIdle())

        // 7. Fresh :engine restart with fenced epoch = 1L while mirror is idle IS accepted
        val sRestarted = lease.syncFromRemoteProcess(remoteOwner = NpuTenant.LLM_ENGINE, remoteEpoch = 1L)
        assertEquals(NpuTenant.LLM_ENGINE, sRestarted.owner)

        // 8. After explicit clearRemoteProcessMirror() (remotePrimaryEpoch == 0L), unfenced sync works again
        lease.clearRemoteProcessMirror("binder_died")
        val sUnfencedFresh = lease.syncFromRemoteProcess(remoteOwner = NpuTenant.IMAGE_DIT, remoteEpoch = 0L)
        assertEquals(NpuTenant.IMAGE_DIT, sUnfencedFresh.owner)
    }

    // =========================================================================
    // #311 & #315: EngineLkgConfigStore atomic fsync, error logging, schema version
    // =========================================================================

    @Test
    fun issue315_engineLkgStoreValidatesSchemaVersionOnLoadAndRejectsMismatches() {
        val cfg = HarmonyEngineService.StartConfig(
            modelPath = "/models/qwen4.q4rm",
            engramPath = "",
            tokenizerPath = "/models/tok.q4t",
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 16_384,
            ramBudgetMb = 4096,
            enableShortlist = true,
            moeTier2Mode = "dma40",
        )

        // Missing version, wrong int version, and wrong string version must ALL fail closed to defaults
        val invalidPayloads = listOf(
            """{"consecutiveStartupCrashes":2,"safeModeActive":true}""",
            """{"version":2,"consecutiveStartupCrashes":2,"safeModeActive":true}""",
            """{"version":0,"consecutiveStartupCrashes":2,"safeModeActive":true}""",
            """{"version":"1","consecutiveStartupCrashes":2,"safeModeActive":true}""",
        )
        for ((idx, payload) in invalidPayloads.withIndex()) {
            val dir = tempFolder.newFolder("lkg_bad_ver_$idx")
            File(dir, EngineLkgConfigStore.STATE_FILENAME).writeText(payload, Charsets.UTF_8)
            val store = EngineLkgConfigStore(storageDir = dir)
            val state = store.readState()
            assertEquals("Invalid schema payload #$idx must reset strikes", 0, state.consecutiveStartupCrashes)
            assertFalse("Invalid schema payload #$idx must not activate safeMode", state.safeModeActive)
        }

        // Valid SCHEMA_VERSION persists and reloads accurately
        val okDir = tempFolder.newFolder("lkg_ok_ver")
        var nowMs = 1_000L
        val store1 = EngineLkgConfigStore(storageDir = okDir, clockMs = { nowMs })
        store1.prepareLaunch(cfg)
        nowMs += 1_000L
        store1.recordEngineExit(EngineExitKind.STARTUP_CRASH)

        val reloaded = EngineLkgConfigStore(storageDir = okDir, clockMs = { nowMs })
        assertEquals(1, reloaded.readState().consecutiveStartupCrashes)
        assertFalse(
            "Temp file must not be left behind after atomic rename",
            File(okDir, "${EngineLkgConfigStore.STATE_FILENAME}.tmp").exists(),
        )
    }

    @Test
    fun issue311_engineLkgStoreUsesFsyncAtomicMoveLogsFailureAndHasNoInPlaceFallback() {
        val dir = tempFolder.newFolder("lkg_persist_err")
        // Block stateFile with a non-empty directory so atomic move fails
        val blockingDir = File(dir, EngineLkgConfigStore.STATE_FILENAME).apply { mkdirs() }
        val sentinel = File(blockingDir, "keep.txt").apply { writeText("intact") }

        val recordedErrors = mutableListOf<String>()
        val store = EngineLkgConfigStore(
            storageDir = dir,
            onPersistError = { msg, _ -> recordedErrors += msg },
        )
        val cfg = HarmonyEngineService.StartConfig(
            modelPath = "/models/qwen4.q4rm",
            engramPath = "",
            tokenizerPath = "/models/tok.q4t",
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 16_384,
            ramBudgetMb = 4096,
            enableShortlist = true,
            moeTier2Mode = "dma40",
        )
        store.prepareLaunch(cfg)

        assertTrue("Persistence failure must be reported/logged, not silently swallowed", recordedErrors.isNotEmpty())
        assertTrue("Existing target must not be destructively wiped on rename failure", sentinel.isFile)
        assertFalse(
            "Orphaned .tmp file must be cleaned up when atomic rename fails",
            File(dir, "${EngineLkgConfigStore.STATE_FILENAME}.tmp").exists(),
        )

        val src = resolveAppFile("src/main/java/com/harmony/qwen4/engine/EngineLkgConfigStore.kt").readText()
        assertTrue("persistLocked must call fos.fd.sync()", src.contains("fos.fd.sync()"))
        assertTrue("persistLocked must use StandardCopyOption.ATOMIC_MOVE", src.contains("StandardCopyOption.ATOMIC_MOVE"))
        assertFalse(
            "persistLocked must NOT fall back to destructive stateFile.writeText(...)",
            src.contains("stateFile.writeText("),
        )
    }

    // =========================================================================
    // #240.3: HarmonyImageNative & HarmonyImageService concurrency + cleanup + math
    // =========================================================================

    @Test
    fun issue240_3_safeImageCloseDefersUntilInFlightGenerateReturnsAndClearsStaleLoadError() {
        val genEntered = CountDownLatch(1)
        val allowGenExit = CountDownLatch(1)
        val cancelCalled = AtomicBoolean(false)
        val closeCalls = AtomicInteger(0)
        val closeDuringGenerate = AtomicBoolean(false)
        val inGenerate = AtomicBoolean(false)

        HarmonyImageNative.opsOverrideForTest = object : HarmonyImageNative.NativeImageOps {
            override fun open(ditPath: String, tePath: String, vaePath: String, dspLibDir: String): Int = 0
            override fun generate(
                prompt: String,
                refImagePath: String,
                width: Int,
                height: Int,
                steps: Int,
                seed: Long,
                outPngPath: String,
                callback: HarmonyImageNative.ImageProgressCallback?,
            ): Int {
                if (prompt == "fallback_fail") return -7
                inGenerate.set(true)
                genEntered.countDown()
                allowGenExit.await(3, TimeUnit.SECONDS)
                inGenerate.set(false)
                return 0
            }

            override fun generateLayered(
                prompt: String,
                refImagePath: String,
                width: Int,
                height: Int,
                steps: Int,
                seed: Long,
                layerCount: Int,
                outputRgba: Boolean,
                outPngPath: String,
                callback: HarmonyImageNative.ImageProgressCallback?,
            ): Int {
                throw UnsatisfiedLinkError("nativeImageGenerateLayered missing on legacy .so")
            }

            override fun cancel() {
                cancelCalled.set(true)
            }

            override fun close() {
                if (inGenerate.get()) closeDuringGenerate.set(true)
                closeCalls.incrementAndGet()
            }
        }

        // 1. Stale nativeLoadError from layered UnsatisfiedLinkError MUST clear on regular fallback!
        val layeredRc = HarmonyImageNative.safeImageGenerateLayered(
            prompt = "test",
            refImagePath = "",
            width = 512,
            height = 512,
            steps = 4,
            seed = 1L,
            layerCount = 1,
            outputRgba = true,
            outPngPath = "out_layered.png",
            callback = null,
        )
        assertEquals(HarmonyImageNative.RC_UNSUPPORTED_SYMBOL, layeredRc)
        assertNotNull(HarmonyImageNative.nativeLoadError)

        val fallbackRc = HarmonyImageNative.safeImageGenerate(
            prompt = "fallback_fail",
            refImagePath = "",
            width = 512,
            height = 512,
            steps = 4,
            seed = 1L,
            outPngPath = "out_fallback.png",
            callback = null,
        )
        assertEquals(-7, fallbackRc)
        assertNull(
            "Fallback safeImageGenerate() must clear stale layered UnsatisfiedLinkError",
            HarmonyImageNative.nativeLoadError,
        )

        // 2. Concurrent safeImageClose() during in-flight safeImageGenerate() MUST defer close()!
        assertEquals(0, HarmonyImageNative.safeImageOpen("d", "t", "v", ""))
        val genDone = CountDownLatch(1)
        val genThread = Thread {
            assertEquals(
                0,
                HarmonyImageNative.safeImageGenerate(
                    prompt = "slow_gen",
                    refImagePath = "",
                    width = 512,
                    height = 512,
                    steps = 4,
                    seed = 2L,
                    outPngPath = "out_slow.png",
                    callback = null,
                ),
            )
            genDone.countDown()
        }
        genThread.start()
        assertTrue(genEntered.await(2, TimeUnit.SECONDS))
        assertTrue(HarmonyImageNative.hasInFlightNativeCall())

        HarmonyImageNative.safeImageClose()
        assertTrue("safeImageClose() must signal cooperative cancel immediately", cancelCalled.get())
        assertEquals("nativeImageClose() must NOT execute while generate is still in-flight", 0, closeCalls.get())
        assertFalse(closeDuringGenerate.get())

        allowGenExit.countDown()
        assertTrue(genDone.await(2, TimeUnit.SECONDS))
        genThread.join(2_000L)
        assertEquals("Deferred nativeImageClose() must run exactly once after generate exits", 1, closeCalls.get())
        assertFalse(closeDuringGenerate.get())
        assertFalse(HarmonyImageNative.hasInFlightNativeCall())
    }

    @Test
    fun issue240_3_heterogeneousBatchProgressMathAndRawSlotCleanup() {
        // Heterogeneous [4, 8] -> strictly monotonic across total 12 steps
        assertEquals(1 to 12, HarmonyImageService.computeBatchProgress(listOf(4, 8), 0, 1, 4))
        assertEquals(4 to 12, HarmonyImageService.computeBatchProgress(listOf(4, 8), 0, 4, 4))
        assertEquals(5 to 12, HarmonyImageService.computeBatchProgress(listOf(4, 8), 1, 1, 8))
        assertEquals(12 to 12, HarmonyImageService.computeBatchProgress(listOf(4, 8), 1, 8, 8))

        // Heterogeneous [8, 4] -> strictly monotonic across total 12 steps (never jumps backwards!)
        assertEquals(8 to 12, HarmonyImageService.computeBatchProgress(listOf(8, 4), 0, 8, 8))
        assertEquals(9 to 12, HarmonyImageService.computeBatchProgress(listOf(8, 4), 1, 1, 4))
        assertEquals(12 to 12, HarmonyImageService.computeBatchProgress(listOf(8, 4), 1, 4, 4))

        // Homogeneous [4, 4] -> exact parity (1..8 / 8)
        assertEquals(2 to 8, HarmonyImageService.computeBatchProgress(listOf(4, 4), 0, 2, 4))
        assertEquals(6 to 8, HarmonyImageService.computeBatchProgress(listOf(4, 4), 1, 2, 4))

        // cleanupAllSlotFiles removes both unpromoted rawSlotOutcomes PNGs AND writtenSlotFiles
        val imgDir = tempFolder.newFolder("img_cleanup")
        val rawSlot1 = File(imgDir, "slot_1_raw.png").apply { writeBytes(ByteArray(32)) }
        val rawSlot2 = File(imgDir, "slot_2_raw.png").apply { writeBytes(ByteArray(32)) }
        val finalized = File(imgDir, "slot_0_done.png").apply { writeBytes(ByteArray(32)) }
        HarmonyImageService.cleanupAllSlotFiles(listOf(rawSlot1, rawSlot2), listOf(finalized))
        assertFalse(rawSlot1.exists())
        assertFalse(rawSlot2.exists())
        assertFalse(finalized.exists())

        // Verify HarmonyImageService awaits active cleanup before self-kill on onUnbind
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyImageService.kt").readText()
        assertTrue(svcSrc.contains("awaitActiveCleanup = hasActiveGen"))
        assertTrue(svcSrc.contains("cleanupAllSlotFiles(candidateSlotFiles, writtenSlotFiles)"))
        assertTrue(svcSrc.contains("computeBatchProgress("))
    }

    // =========================================================================
    // #330: HarmonyStreamKeepAliveService bounded wake-lock renewal (> 5 min)
    // =========================================================================

    @Test
    fun issue330_streamKeepAliveRenewsBoundedWakeLockAcrossLongStreamsExceedingFiveMinutes() {
        var nowMs = 10_000L
        val acquiredTimeouts = mutableListOf<Long>()
        val renewer = StreamWakeLockRenewer(
            clockMs = { nowMs },
            timeoutMs = HarmonyStreamKeepAliveService.WAKELOCK_TIMEOUT_MS,
            renewIntervalMs = HarmonyStreamKeepAliveService.WAKELOCK_RENEW_INTERVAL_MS,
        )

        // Initial acquire on stream start
        assertTrue(
            renewer.renewIfNeeded(activeRefCount = 1, isHeld = false, force = true) { acquiredTimeouts += it },
        )
        assertEquals(listOf(300_000L), acquiredTimeouts)

        // Stream piece at +60s -> throttled (no unnecessary PowerManager IPC)
        nowMs += 60_000L
        assertFalse(
            renewer.renewIfNeeded(activeRefCount = 1, isHeld = true, force = false) { acquiredTimeouts += it },
        )
        assertEquals(1, acquiredTimeouts.size)

        // Stream piece at +120s (2 min) -> renews bounded 5-min wake lock
        nowMs += 60_000L
        assertTrue(
            renewer.renewIfNeeded(activeRefCount = 1, isHeld = true, force = false) { acquiredTimeouts += it },
        )
        assertEquals(2, acquiredTimeouts.size)

        // Periodic tick at +240s (4 min) and +360s (6 min > 5 min!) -> keeps stream protected!
        nowMs += 120_000L
        assertTrue(
            renewer.renewIfNeeded(activeRefCount = 1, isHeld = true, force = false) { acquiredTimeouts += it },
        )
        nowMs += 120_000L
        assertTrue(
            renewer.renewIfNeeded(activeRefCount = 1, isHeld = true, force = false) { acquiredTimeouts += it },
        )
        assertEquals(listOf(300_000L, 300_000L, 300_000L, 300_000L), acquiredTimeouts)

        // If OS dropped wake lock early (isHeld == false), renews immediately even before interval
        nowMs += 5_000L
        assertTrue(
            renewer.renewIfNeeded(activeRefCount = 1, isHeld = false, force = false) { acquiredTimeouts += it },
        )
        assertEquals(5, acquiredTimeouts.size)

        // Overlapping stream join (force = true) refreshes window immediately
        assertTrue(
            renewer.renewIfNeeded(activeRefCount = 2, isHeld = true, force = true) { acquiredTimeouts += it },
        )
        assertEquals(6, acquiredTimeouts.size)

        // When activeRefCount == 0, NEVER acquires or renews!
        nowMs += 200_000L
        assertFalse(
            renewer.renewIfNeeded(activeRefCount = 0, isHeld = false, force = true) { acquiredTimeouts += it },
        )
        assertEquals(6, acquiredTimeouts.size)

        // Verify recordStreamPiece() invokes activeWakeLockRenewHook ONLY while refCount > 0
        val hookHits = AtomicInteger(0)
        HarmonyStreamKeepAliveService.activeWakeLockRenewHook.set { hookHits.incrementAndGet() }
        HarmonyStreamKeepAliveService.recordStreamPiece(1L)
        assertEquals("Idle refcount=0 must not trigger wake lock renewal", 0, hookHits.get())

        assertTrue(HarmonyStreamKeepAliveService.lifecycleCoordinator.acquire { true })
        HarmonyStreamKeepAliveService.recordStreamPiece(1L)
        assertEquals("Active refcount>0 recordStreamPiece must trigger wake lock renewal hook", 1, hookHits.get())
    }

    // =========================================================================
    // #242.2, #316 (closes #317), #326, #333: HarmonyEngineService safety invariants
    // =========================================================================

    @Test
    fun issues242_2_316_317_326_333_harmonyEngineServiceLifecycleLeaseExceptionAndPowerLockSafety() {
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()

        // 1. #242.2: runEngineStartup stops any live native server BEFORE closeActiveSafMountSession()
        val startupStart = svcSrc.indexOf("private suspend fun runEngineStartup(")
        val startupEnd = svcSrc.indexOf("private fun reconcileHistoricalEngineExitsForLkg(")
        assertTrue(startupStart > 0 && startupEnd > startupStart)
        val startupBody = svcSrc.substring(startupStart, startupEnd)
        val stopBeforeSafIdx = startupBody.indexOf("if (HarmonyNative.safeIsRunning())")
        val firstCloseSafIdx = startupBody.indexOf("closeActiveSafMountSession()")
        assertTrue(
            "runEngineStartup must stop live native server before closing active SAF mount session",
            stopBeforeSafIdx in 1 until firstCloseSafIdx,
        )

        // 2. #242.2 / #317: runEngineStartup catch (t: Throwable) releases activeNpuLeaseToken via releaseLlmNpuLease()
        val startupCatchBlock = startupBody.substringAfter("} catch (t: Throwable) {").substringBefore("throw t")
        assertTrue(
            "runEngineStartup catch block must release LLM_ENGINE NPU lease before rethrowing (#242.2/#317)",
            startupCatchBlock.contains("releaseLlmNpuLease()"),
        )

        // 3. #242.2: stopEngineAndSelf calls cancelActiveImageHandoff() and cancels imageHandoffJob
        val stopStart = svcSrc.indexOf("private fun stopEngineAndSelf(")
        val stopEnd = svcSrc.indexOf("override fun onTaskRemoved(")
        assertTrue(stopStart > 0 && stopEnd > stopStart)
        val stopBody = svcSrc.substring(stopStart, stopEnd)
        assertTrue("stopEngineAndSelf must cancel imageHandoffJob", stopBody.contains("imageHandoffJob?.cancel()"))
        assertTrue("stopEngineAndSelf must invoke cancelActiveImageHandoff()", stopBody.contains("cancelActiveImageHandoff()"))

        // 4. #242.2: runEphemeralStageJob synchronizes admission under lifecycleLock + advances generationFence
        val handoffStart = svcSrc.indexOf("private fun runEphemeralStageJob(")
        val handoffEnd = svcSrc.indexOf("private suspend fun awaitWorkerProcessExit(")
        assertTrue(handoffStart > 0 && handoffEnd > handoffStart)
        val handoffBody = svcSrc.substring(handoffStart, handoffEnd)
        val admitBlock = handoffBody.substringAfter("val admitted = synchronized(lifecycleLock) {")
            .substringBefore("if (!admitted)")
        assertTrue("runEphemeralStageJob admission must advance generationFence", admitBlock.contains("generationFence.nextGeneration()"))
        assertTrue("runEphemeralStageJob admission must guard imageHandoffInProgress", admitBlock.contains("imageHandoffInProgress = true"))

        // 5. #316: safeSuspendEngine unexpected failure stops server, closes SAF FDs, and releases LLM_ENGINE lease
        val suspendBlock = handoffBody.substringAfter("val sRc = HarmonyNative.safeSuspendEngine(")
            .substringBefore("recordProcessBreadcrumb(\"phase=PHASE_SUSPENDED\")")
        assertTrue(
            "safeSuspendEngine failure path must release LLM_ENGINE NPU lease (#316)",
            suspendBlock.contains("} catch (t: Throwable) {") && suspendBlock.contains("releaseLlmNpuLease()"),
        )
        assertTrue(
            "safeSuspendEngine failure path must stop native server and close SAF session (#316)",
            suspendBlock.contains("HarmonyNative.safeStopServer()") && suspendBlock.contains("closeActiveSafMountSession()"),
        )

        // 6. #326: CoroutineExceptionHandler installed on scope AND launchEngine/handleReconfigureLocalApi catch non-CE
        assertTrue(svcSrc.contains("CoroutineExceptionHandler { _, throwable ->"))
        assertTrue(svcSrc.contains("CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineExceptionHandler)"))
        val launchBody = svcSrc.substringAfter("private fun launchEngine(cfg: StartConfig)")
            .substringBefore("private suspend fun runEngineStartup(")
        assertTrue(
            "launchEngine must rethrow CancellationException and route non-CE Throwable to handleUnexpectedStartupFailure",
            launchBody.contains("catch (ce: CancellationException)") &&
                launchBody.contains("handleUnexpectedStartupFailure(t)"),
        )
        val reconfigBody = svcSrc.substringAfter("private fun handleReconfigureLocalApi(")
            .substringBefore("private fun runIsolatedFastRpcProbe(")
        assertTrue(
            "handleReconfigureLocalApi must rethrow CancellationException and route non-CE Throwable to handleUnexpectedStartupFailure",
            reconfigBody.contains("catch (ce: CancellationException)") &&
                reconfigBody.contains("handleUnexpectedStartupFailure(t)"),
        )
        val failHandlerBody = svcSrc.substringAfter("private fun handleUnexpectedStartupFailure(")
            .substringBefore("private var activePort:")
        assertTrue(failHandlerBody.contains("lkgHook.finishActiveBoot(EngineExitKind.STARTUP_CRASH)"))
        assertTrue(failHandlerBody.contains("failAndStop("))

        // 7. #333: wakeLock / wifiLock mutations synchronized under powerLockMutex with zero unbounded acquire()
        assertTrue(svcSrc.contains("private val powerLockMutex = Any()"))
        val syncPowerBody = svcSrc.substringAfter("private fun syncPowerLocks(")
            .substringBefore("private fun forwardSerenoEffectiveThermalStatus(")
        assertTrue(syncPowerBody.contains("synchronized(powerLockMutex)"))
        assertFalse("HarmonyEngineService must never call unbounded wakeLock?.acquire()", svcSrc.contains("wakeLock?.acquire()"))
    }
}
