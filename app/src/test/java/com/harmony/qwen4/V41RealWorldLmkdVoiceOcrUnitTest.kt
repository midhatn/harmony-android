// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.ComponentCallbacks2
import android.os.PowerManager
import com.harmony.qwen4.data.ClauseStreamSplitter
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.ElasticRegrowChurnGuard
import com.harmony.qwen4.engine.ElasticTrimLevel
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.LeaseRequirement
import com.harmony.qwen4.engine.LiveMemorySnapshot
import com.harmony.qwen4.engine.MemoryPressureController
import com.harmony.qwen4.engine.OcrLeasePolicy
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.models.InstalledAudioPacksStatus
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.ocr.VlocrPackVerifyCache
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyAudioNative
import com.harmony.qwen4.service.PcmChunkCallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive verification suite for Harmony v4.1 real-world bottleneck fixes:
 * - `[P0-3]` Lock-free single-flight conflated background Smart Turn v3.2 worker off the 20 ms mic thread.
 * - `[P0-4]` Fail-closed `Nuqta-0.8B` `.q4vo_verify_cache` stamp cache, warm handle + 30 s idle-TTL timer,
 *   `HardwareLeaseScheduler.prepareForOcrTurn()` coordination, and single-buffer RGBA extraction.
 * - `[P0-6]` Proportional Android 16 `lmkd` `SwapFree` watermarks (`>= 15%` critical / `>= 22%` constrained).
 * - `[P2-1]` Removal of redundant pre-suspend loopback HTTP shrink/trim + async Q4PC cache maintenance.
 * - `[P2-2]` Directory-fingerprinted `OfflineAudioOrchestrator.inspectPacks()` caching & invalidation.
 * - `[P1-1]` Fast clause #0 first-spoken-clause splitting (`<= 60` chars at `,`/`;`/`:`/`،`/`؛`).
 */
class V41RealWorldLmkdVoiceOcrUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun buildSyntheticQ4auBytes(modelKind: Int, sampleRate: Int): ByteArray {
        val bb = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("Q4AU".toByteArray(Charsets.US_ASCII))
        bb.putInt(1)
        bb.putInt(modelKind)
        bb.putInt(0)
        bb.putInt(16)
        bb.putInt(sampleRate)
        bb.putInt(128)
        bb.putInt(512)
        bb.putInt(160)
        return bb.array()
    }

    private class ControllableClock(var nowMs: Long = 100_000L) {
        val clockMs: () -> Long = { nowMs }
        val clockNs: () -> Long = { nowMs * 1_000_000L }
        fun advanceMs(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    private class OcrLeaseFakeExecutor(
        var memTotalMb: Long,
        var memAvailMb: Long,
        var swapTotalMb: Long = 5_959L,
        var swapFreeMb: Long = 4_500L,
        var lowMemoryFlag: Boolean = false,
    ) : HardwareLeaseExecutor {
        val events = mutableListOf<String>()
        var shrinkCalls = 0
        var lastTargetReclaimMb = 0L
        var reclaimCalls = 0
        var ocrReleaseForHandoffCalls = 0

        override fun readThermalAndBattery(): ThermalAndBatterySnapshot = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = 0.2f,
            batteryPercent = 85,
            isCharging = false,
        )

        override fun readMemAvailableMb(): Long = memAvailMb
        override fun readTotalPhysicalRamMb(): Long = memTotalMb
        override fun readSwapInfoMb(): Pair<Long, Long> = swapTotalMb to swapFreeMb
        override fun readLowMemoryFlag(): Boolean = lowMemoryFlag

        override suspend fun shrinkEngineForLease(reason: String, targetReclaimMb: Long): Boolean {
            shrinkCalls++
            lastTargetReclaimMb = targetReclaimMb
            events += "shrink:$reason:$targetReclaimMb"
            return true
        }

        override suspend fun reclaimEngineAfterLease(reason: String): Boolean {
            reclaimCalls++
            events += "reclaim:$reason"
            return true
        }

        override suspend fun releaseOcrWeightsForHandoff(reason: String) {
            ocrReleaseForHandoffCalls++
            events += "release_ocr:$reason"
        }

        override suspend fun suspendEngine(isIncognito: Boolean): Boolean {
            events += "suspend"
            memAvailMb = maxOf(memAvailMb, 7_200L)
            return true
        }

        override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true

        override suspend fun resumeEngine(isIncognito: Boolean): Boolean {
            events += "resume"
            return true
        }

        override suspend fun runLlmStage(
            stage: AgentStage.LlmStage,
            messages: List<WireChatMessage>,
            blackboard: PipelineBlackboard,
        ): String = "ok"

        override suspend fun runEphemeralImageBatch(
            jobs: List<ImageRenderJob>,
            blackboard: PipelineBlackboard,
            onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
        ): List<ImageRenderSlotResult> = jobs.map { j ->
            ImageRenderSlotResult(slotId = j.slotId, success = true, savedMediaRef = "${j.slotId}.png")
        }
    }

    // =========================================================================
    // [P0-3] Smart Turn v3.2 Single-Flight Conflated Background Worker
    // =========================================================================

    @Test
    fun p03_smartTurnRunsOffMicThreadSingleFlightConflatedAndSkipsRedundantSnapshots() {
        val micThread = Thread.currentThread()
        val predictThreads = CopyOnWriteArrayList<Thread>()
        val scoredLengths = CopyOnWriteArrayList<Int>()
        val activeConcurrency = AtomicInteger(0)
        val peakConcurrency = AtomicInteger(0)
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val predictCallCount = AtomicInteger(0)
        val nextProb = AtomicReference(0.20f)
        val transcribed = AtomicReference("")

        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 77L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float =
                if (pcm16.firstOrNull()?.toInt() == 8000) 0.90f else 0.05f
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String =
                """{"ok":true,"text":"off-mic smart turn ok","language":"en"}"""
            override fun smartTurnPredict(handle: Long, pcm16: ShortArray, sampleRate: Int, threshold: Float): Float {
                val cur = activeConcurrency.incrementAndGet()
                peakConcurrency.accumulateAndGet(cur) { prev, next -> maxOf(prev, next) }
                try {
                    predictThreads += Thread.currentThread()
                    scoredLengths += pcm16.size
                    val idx = predictCallCount.incrementAndGet()
                    if (idx == 1) {
                        firstEntered.countDown()
                        releaseFirst.await(2, TimeUnit.SECONDS)
                    }
                    return nextProb.get()
                } finally {
                    activeConcurrency.decrementAndGet()
                }
            }
        }
        val sink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }

        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = sink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                    transcribed.set(transcript)
                }
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 77L },
            smartTurnHandleProvider = { 88L },
            normalSilenceEndpointFrames = 80,
            briefSpeechSilenceEndpointFrames = 90,
            ttsDispatcher = Dispatchers.Default,
            smartTurnDispatcher = Dispatchers.Default,
        )
        try {
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
            val voiced = ShortArray(320) { 8000 }
            val silent = ShortArray(320) { 0 }

            // Enter USER_SPEAKING with 10 voiced frames
            repeat(10) { session.processMicFrame(voiced) }
            assertEquals(FullDuplexState.USER_SPEAKING, session.snapshot.value.state)

            // Feed 10 silent frames -> triggers Smart Turn snapshot #1 on background worker without blocking mic thread
            var maxFrameNs = 0L
            repeat(10) {
                val t0 = System.nanoTime()
                session.processMicFrame(silent)
                maxFrameNs = maxOf(maxFrameNs, System.nanoTime() - t0)
            }
            assertTrue("Smart Turn worker must start off-thread promptly", firstEntered.await(2, TimeUnit.SECONDS))
            assertTrue(
                "Mic thread must NEVER stall waiting for Smart Turn (max=${maxFrameNs / 1_000_000.0}ms)",
                maxFrameNs < 20_000_000L,
            )

            // While Smart Turn #1 is blocked inside slow inference, push 20 more silent frames (4 strides: 15, 20, 25, 30!)
            var maxBlockedFrameNs = 0L
            repeat(20) {
                val t0 = System.nanoTime()
                session.processMicFrame(silent)
                maxBlockedFrameNs = maxOf(maxBlockedFrameNs, System.nanoTime() - t0)
            }
            assertTrue(
                "20 ms AudioRecord capture frames must remain non-blocking during slow Smart Turn (max=${maxBlockedFrameNs / 1_000_000.0}ms)",
                maxBlockedFrameNs < 20_000_000L,
            )
            assertEquals("Single-flight worker must still be on call #1 while blocked", 1, predictCallCount.get())

            // Release #1 -> worker must coalesce intermediate strides (15, 20, 25) and run ONLY newest snapshot (30) next!
            releaseFirst.countDown()
            assertTrue("Smart Turn worker must finish conflated snapshot promptly", session.awaitPendingSmartTurnIdle(2_000L))
            assertEquals("Single-flight max concurrency must be strictly 1", 1, peakConcurrency.get())
            assertEquals("4 intermediate strides must conflate into exactly 2 total inferences (#1 + latest)", 2, predictCallCount.get())
            assertTrue("Latest conflated snapshot must be larger than snapshot #1", scoredLengths[1] > scoredLengths[0])
            assertTrue(
                "Smart Turn MUST NEVER execute on the mic capture thread",
                predictThreads.all { it !== micThread },
            )

            // Redundant inference skip when audio snapshot has NOT advanced
            val beforeRedundant = predictCallCount.get()
            assertFalse(
                "Duplicate request without new mic frames must be skipped",
                session.requestSmartTurnEvalIfAdvanced(),
            )
            assertTrue(session.awaitPendingSmartTurnIdle(1_000L))
            assertEquals("No redundant Smart Turn inference may run when audio did not advance", beforeRedundant, predictCallCount.get())
            assertTrue(session.skippedRedundantSmartTurnCount >= 1)

            // Stale epoch guard: commit high probability on fresh stride -> endpoints cleanly off-mic
            nextProb.set(0.95f)
            repeat(5) { session.processMicFrame(silent) }
            assertTrue(session.awaitPendingSmartTurnIdle(2_000L))
            assertEquals("off-mic smart turn ok", transcribed.get())
        } finally {
            releaseFirst.countDown()
            session.stop()
        }
    }

    @Test
    fun p03_staleSmartTurnPredictionAfterInterruptIsSafelyIgnored() {
        val entered = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val transcribed = AtomicInteger(0)

        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 1L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float =
                if (pcm16.firstOrNull()?.toInt() == 8000) 0.90f else 0.05f
            override fun vadReset(handle: Long) {}
            override fun transcribePcm16(handle: Long, pcm16: ShortArray, sampleRate: Int, langHint: String): String =
                """{"ok":true,"text":"should not fire","language":"en"}"""
            override fun smartTurnPredict(handle: Long, pcm16: ShortArray, sampleRate: Int, threshold: Float): Float {
                entered.countDown()
                allowFinish.await(2, TimeUnit.SECONDS)
                return 0.99f
            }
        }
        val sink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() {}
            override fun resumeSoft() {}
            override fun flushImmediately() {}
            override fun release() {}
        }
        val session = FullDuplexVoiceSession(
            backend = fakeBackend,
            playbackSink = sink,
            callbacks = object : FullDuplexTurnCallbacks {
                override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {}
                override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                    transcribed.incrementAndGet()
                }
                override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
            },
            audioEngineHandleProvider = { 1L },
            smartTurnHandleProvider = { 2L },
            ttsDispatcher = Dispatchers.Default,
            smartTurnDispatcher = Dispatchers.Default,
        )
        try {
            session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
            repeat(6) { session.processMicFrame(ShortArray(320) { 8000 }) }
            repeat(10) { session.processMicFrame(ShortArray(320) { 0 }) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            // Supersede turn epoch while Smart Turn is mid-flight
            session.beginAssistantTurn()
            allowFinish.countDown()
            assertTrue(session.awaitPendingSmartTurnIdle(2_000L))
            assertEquals("Stale Smart Turn prediction MUST NOT trigger transcription", 0, transcribed.get())
            assertEquals(FullDuplexState.THINKING_AND_SPEAKING, session.snapshot.value.state)
        } finally {
            allowFinish.countDown()
            session.stop()
        }
    }

    // =========================================================================
    // [P0-4] Nuqta-0.8B Stamp Cache, Warm Handle + 30s Idle TTL, Lease & RGBA
    // =========================================================================

    @Test
    fun p04_vlocrStampCacheSkipsSubsequentSha256AndFailsClosedOnAnyTamper() {
        val dir = tempFolder.newFolder("vlocr_stamp_cache")
        val modelFile = File(dir, "nuqta_test.q4vo").apply {
            writeBytes(("Q4VO\u0001\u0000\u0000\u0000" + "A".repeat(4096)).toByteArray(Charsets.US_ASCII))
        }
        val expectedDigest = VlocrPackVerifyCache.computeFileSha256(modelFile)

        // 1. First-ever scan: full SHA-256 computed once and stamp file persisted
        val cache1 = VlocrPackVerifyCache()
        val r1 = cache1.verifyPackFailClosed(modelFile, expectedSha256Override = expectedDigest)
        assertTrue(r1.ok)
        assertFalse("First-ever scan must compute full SHA-256", r1.fromStampCache)
        assertEquals(expectedDigest, r1.sha256)
        assertEquals(1, cache1.totalSha256Computations())
        assertTrue("Persistent .q4vo_verify_cache stamp must be written", cache1.stampFileFor(modelFile).isFile)

        // 2. Second scan (in-memory stamp hit -> 0 re-hashes!)
        val r2 = cache1.verifyPackFailClosed(modelFile, expectedSha256Override = expectedDigest)
        assertTrue(r2.ok)
        assertTrue("Second scan must hit stamp cache", r2.fromStampCache)
        assertEquals(1, cache1.totalSha256Computations())

        // 3. Cold restart (fresh VlocrPackVerifyCache instance reading persistent stamp -> 0 re-hashes!)
        val cache2 = VlocrPackVerifyCache()
        val r3 = cache2.verifyPackFailClosed(modelFile, expectedSha256Override = expectedDigest)
        assertTrue(r3.ok)
        assertTrue("Cold restart must hit persisted .q4vo_verify_cache stamp", r3.fromStampCache)
        assertEquals(0, cache2.totalSha256Computations())

        // 4. Fail-closed on 1-byte tamper + updated mtime: MUST detect mismatch against pinned SHA-256!
        val tampered = modelFile.readBytes()
        tampered[tampered.lastIndex] = 'B'.code.toByte()
        val prevMtime = modelFile.lastModified()
        modelFile.writeBytes(tampered)
        modelFile.setLastModified(prevMtime + 2_000L)
        val rTamper = cache2.verifyPackFailClosed(modelFile, expectedSha256Override = expectedDigest)
        assertFalse("1-byte tamper MUST fail closed against expected SHA-256", rTamper.ok)
        assertEquals(1, cache2.totalSha256Computations())
        assertFalse("Stale stamp must be deleted on mismatch", cache2.stampFileFor(modelFile).exists())

        // 5. Fail-closed on file size change (even without pinned digest -> forces re-hash!)
        val cache3 = VlocrPackVerifyCache()
        assertTrue(cache3.verifyPackFailClosed(modelFile).ok)
        assertEquals(1, cache3.totalSha256Computations())
        modelFile.appendBytes("EXTRA_BYTES".toByteArray(Charsets.US_ASCII))
        val rResized = cache3.verifyPackFailClosed(modelFile)
        assertTrue(rResized.ok)
        assertFalse("Size change must invalidate stamp and recompute SHA-256", rResized.fromStampCache)
        assertEquals(2, cache3.totalSha256Computations())

        // 6. Corrupt stamp file fails closed and recomputes SHA-256 cleanly
        val cache4 = VlocrPackVerifyCache()
        cache4.stampFileFor(modelFile).writeText("v=1\npath=wrong\nsize=1\nmtime=1\nsha256=nothex\n")
        val rCorruptStamp = cache4.verifyPackFailClosed(modelFile)
        assertTrue(rCorruptStamp.ok)
        assertFalse("Corrupt stamp must trigger full SHA-256 recomputation", rCorruptStamp.fromStampCache)
        assertEquals(1, cache4.totalSha256Computations())

        // 7. Official Nuqta filename automatically enforces pinned ModelCatalog.V8_NUQTA_OCR_SHA256!
        val fakeOfficial = File(dir, ModelCatalog.V8_NUQTA_OCR_FILENAME).apply {
            writeBytes("Q4VO\u0001\u0000\u0000\u0000not_real_nuqta".toByteArray(Charsets.US_ASCII))
        }
        val rOfficialFail = cache4.verifyPackFailClosed(fakeOfficial)
        assertFalse("Official Nuqta filename with mismatched content MUST fail closed", rOfficialFail.ok)
        assertTrue(rOfficialFail.error.contains("SHA-256 mismatch"))
    }

    @Suppress("DEPRECATION")
    @Test
    fun p04_warmVlocrHandleReusesAcrossScansExpiresAt30sIdleTtlAndReleasesOnTrimAndHandoff() {
        val dir = tempFolder.newFolder("vlocr_warm_ttl")
        val modelFile = File(dir, "nuqta_warm.q4vo").apply {
            writeBytes(("Q4VO\u0001\u0000\u0000\u0000" + "X".repeat(2048)).toByteArray(Charsets.US_ASCII))
        }
        val legacyFile = File(dir, "waraqa_v1.q4ocr").apply {
            writeBytes("Q4OCR001legacy".toByteArray(Charsets.US_ASCII))
        }

        val clock = ControllableClock(10_000L)
        val openCount = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val legacyDestroyCount = AtomicInteger(0)
        val scheduledActions = mutableListOf<Pair<Long, () -> Unit>>()
        val nextHandle = AtomicLong(500L)

        val fakeBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 100L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String =
                """{"text":"نص حديث","lines":[{"text":"نص حديث","conf":0.98}],"elapsed_ms":35.0,"backend":"arm64_i8mm"}"""
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun destroy(handle: Long) {
                legacyDestroyCount.incrementAndGet()
            }
            override fun vlocrOpen(q4vlocrPath: String, numThreads: Int, verifyCrc32: Boolean): Long {
                openCount.incrementAndGet()
                return nextHandle.incrementAndGet()
            }
            override fun vlocrRecognizeRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, maxTokens: Int): String =
                """{"text":"بِسْمِ اللَّهِ","lines":[{"text":"بِسْمِ اللَّهِ","conf":0.99}],"elapsed_ms":42.0,"backend":"q4vlocr","family":"nuqta"}"""
            override fun vlocrClose(handle: Long) {
                closeCount.incrementAndGet()
            }
        }

        val verifyCache = VlocrPackVerifyCache()
        val mgr = WaraqaOcrSessionManager(
            backend = fakeBackend,
            vlocrIdleTtlMs = WaraqaOcrSessionManager.DEFAULT_VLOCR_IDLE_TTL_MS,
            clockMs = clock.clockMs,
            vlocrVerifyCache = verifyCache,
            idleTimerScheduler = { delayMs, action ->
                val entry = delayMs to action
                scheduledActions += entry
                { /* cancelled via generation check */ }
            },
        )
        assertEquals(30_000L, WaraqaOcrSessionManager.DEFAULT_VLOCR_IDLE_TTL_MS)

        val rgba = ByteArray(16 * 16 * 4)

        // 5 consecutive scans -> ONE vlocrOpen, ZERO vlocrClose, ONE SHA-256!
        repeat(5) { idx ->
            clock.advanceMs(2_000L)
            val res = mgr.recognizeAutoFormatRgba(modelFile.absolutePath, rgba, 16, 16)
            assertTrue("Scan #$idx must succeed", res.isSuccess)
        }
        assertEquals("Warm Nuqta-0.8B handle must open ONCE across 5 scans", 1, openCount.get())
        assertEquals("Warm handle must stay open across rapid scans", 0, closeCount.get())
        assertEquals("Stamp cache must compute SHA-256 ONCE across 5 scans", 1, verifyCache.totalSha256Computations())
        assertTrue(mgr.isVlocrInitialized)
        assertTrue(mgr.isVlocrWarmFor(modelFile.absolutePath))

        // Prior timer callbacks (superseded generation) must NOT close the active handle!
        clock.advanceMs(29_999L)
        scheduledActions.first().second.invoke()
        assertTrue("Superseded timer must NOT close warm handle", mgr.isVlocrInitialized)
        assertEquals(0, closeCount.get())

        // Latest timer before 30 s TTL (at 29,999 ms) must keep handle warm
        scheduledActions.last().second.invoke()
        assertTrue("Handle must remain warm before 30 s idle TTL", mgr.isVlocrInitialized)
        assertEquals(0, closeCount.get())

        // At exact 30,000 ms idle TTL -> releases warm handle cleanly!
        clock.advanceMs(1L)
        scheduledActions.last().second.invoke()
        assertFalse("Warm Nuqta handle must release at 30 s idle TTL", mgr.isVlocrInitialized)
        assertEquals(1, closeCount.get())

        // Reopen on next scan (stamp hit -> still 1 total SHA-256!), then release immediately on onTrimMemory!
        assertTrue(mgr.recognizeAutoFormatRgba(modelFile.absolutePath, rgba, 16, 16).isSuccess)
        assertEquals(2, openCount.get())
        assertEquals("Reopen after TTL must hit stamp cache (0 extra SHA-256)", 1, verifyCache.totalSha256Computations())
        mgr.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
        assertFalse("onTrimMemory must immediately release heavy Nuqta handle", mgr.isVlocrInitialized)
        assertEquals(2, closeCount.get())

        // Reopen BOTH CPU-only legacy .q4ocr + heavy Nuqta, then image handoff releases Nuqta while keeping <40 MB CPU legacy!
        assertTrue(mgr.recognizePageRgba(legacyFile.absolutePath, rgba, 16, 16).isSuccess)
        assertTrue(mgr.recognizeAutoFormatRgba(modelFile.absolutePath, rgba, 16, 16).isSuccess)
        assertTrue(mgr.isInitialized)
        assertTrue(mgr.isVlocrInitialized)
        assertTrue(mgr.releaseForImageHandoff())
        assertFalse("Image handoff must immediately release 1.01 GiB Nuqta handle", mgr.isVlocrInitialized)
        assertTrue("Lightweight <40 MB CPU-only legacy handle stays preserved on releaseHmxIfActive", mgr.isInitialized)
        assertEquals(3, closeCount.get())
        assertEquals(0, legacyDestroyCount.get())

        // release() releases everything immediately
        assertTrue(mgr.recognizeAutoFormatRgba(modelFile.absolutePath, rgba, 16, 16).isSuccess)
        mgr.release()
        assertFalse(mgr.isVlocrInitialized)
        assertFalse(mgr.isInitialized)
        assertEquals(4, closeCount.get())
        assertEquals(1, legacyDestroyCount.get())
    }

    @Test
    fun p04_prepareForOcrTurnShrinksEngineOn8GbAnd12GbAndReleasesOcrBeforeImageHandoff() = runBlocking {
        // 1. 8 GB device -> MUST shrink :engine by OCR_VLOCR_ESTIMATED_RAM_MB before Nuqta-0.8B opens!
        val exec8 = OcrLeaseFakeExecutor(memTotalMb = 7_945L, memAvailMb = 1_800L)
        val sched8 = HardwareLeaseScheduler(
            executor = exec8,
            regrowChurnGuard = ElasticRegrowChurnGuard(oemManufacturer = "Samsung", oemBrand = "samsung"),
        )
        val lease8 = sched8.prepareForOcrTurn("nuqta_scan_8gb")
        assertEquals(OcrLeasePolicy.SHRINK_LLM_BEFORE_LOAD, lease8.policy)
        assertEquals(LeaseRequirement.SHRINK_LLM_BEFORE_LOAD, lease8.leaseRequirement)
        assertEquals(DeviceRamTier.TIER_8GB, lease8.ramTier)
        assertTrue(lease8.shrunkEngineBeforeLoad)
        assertEquals(DeviceMemoryTierPolicy.OCR_VLOCR_ESTIMATED_RAM_MB, lease8.targetReclaimMb)
        assertEquals(1, exec8.shrinkCalls)
        assertEquals(DeviceMemoryTierPolicy.OCR_VLOCR_ESTIMATED_RAM_MB, exec8.lastTargetReclaimMb)
        assertTrue("Standard OEM regrows after OCR when MemAvailable rebounds", sched8.completeOcrTurn(lease8))
        assertEquals(1, exec8.reclaimCalls)

        // 2. 12 GB Xiaomi/Redmi device -> shrinks before Nuqta and safely regrows when headroom is healthy (telemetry-driven, zero brand lockout!)
        val exec12Xiaomi = OcrLeaseFakeExecutor(memTotalMb = 11_965L, memAvailMb = 4_200L)
        val sched12Xiaomi = HardwareLeaseScheduler(
            executor = exec12Xiaomi,
            regrowChurnGuard = ElasticRegrowChurnGuard(oemManufacturer = "Xiaomi", oemBrand = "Redmi"),
        )
        val lease12 = sched12Xiaomi.prepareForOcrTurn("nuqta_scan_12gb")
        assertEquals(OcrLeasePolicy.SHRINK_LLM_BEFORE_LOAD, lease12.policy)
        assertTrue(lease12.shrunkEngineBeforeLoad)
        assertTrue("12 GB Xiaomi/Redmi with healthy 4,200 MiB RAM must regrow after OCR shrink", sched12Xiaomi.completeOcrTurn(lease12))
        assertEquals(1, exec12Xiaomi.reclaimCalls)

        // When live SwapFree is exhausted, regrow stays blocked on ANY OEM until headroom recovers
        val exec12Tight = OcrLeaseFakeExecutor(memTotalMb = 11_965L, memAvailMb = 4_200L, swapTotalMb = 4_096L, swapFreeMb = 128L)
        val sched12Tight = HardwareLeaseScheduler(
            executor = exec12Tight,
            regrowChurnGuard = ElasticRegrowChurnGuard(oemManufacturer = "Xiaomi", oemBrand = "Redmi"),
        )
        val lease12Tight = sched12Tight.prepareForOcrTurn("nuqta_scan_12gb_tight_swap")
        assertTrue(lease12Tight.shrunkEngineBeforeLoad)
        assertFalse("Exhausted SwapFree must block regrow until memory headroom recovers", sched12Tight.completeOcrTurn(lease12Tight))
        assertEquals(0, exec12Tight.reclaimCalls)

        // 3. Healthy 16 GB+ -> CO_RESIDENT (0 shrinks); pressured 16 GB+ -> SHRINK_LLM_BEFORE_LOAD!
        val exec16Healthy = OcrLeaseFakeExecutor(memTotalMb = 15_872L, memAvailMb = 7_500L, swapTotalMb = 8_974L, swapFreeMb = 7_000L)
        val lease16Ok = HardwareLeaseScheduler(exec16Healthy).prepareForOcrTurn("nuqta_16gb_ok")
        assertEquals(OcrLeasePolicy.CO_RESIDENT, lease16Ok.policy)
        assertFalse(lease16Ok.shrunkEngineBeforeLoad)
        assertEquals(0, exec16Healthy.shrinkCalls)

        val exec16Pressured = OcrLeaseFakeExecutor(memTotalMb = 15_872L, memAvailMb = 1_900L, swapTotalMb = 8_974L, swapFreeMb = 1_100L)
        val lease16Pressured = HardwareLeaseScheduler(exec16Pressured).prepareForOcrTurn("nuqta_16gb_pressured")
        assertEquals(OcrLeasePolicy.SHRINK_LLM_BEFORE_LOAD, lease16Pressured.policy)
        assertTrue(lease16Pressured.shrunkEngineBeforeLoad)
        assertEquals(1, exec16Pressured.shrinkCalls)

        // 4. Image handoff via HardwareLeaseScheduler invokes releaseOcrWeightsForHandoff before suspend/:image!
        val execImg = OcrLeaseFakeExecutor(memTotalMb = 11_965L, memAvailMb = 3_500L)
        val schedImg = HardwareLeaseScheduler(execImg)
        val imgStage = AgentStage.ImageT2iStage(
            stageId = "t2i_ocr_handoff",
            stepTitleEn = "Render",
            stepTitleAr = "رسم",
            slotsProvider = { listOf(ImageRenderJob(prompt = "Calligraphy")) },
        )
        val runRes = schedImg.run(listOf(imgStage), PipelineBlackboard(schedImg.nextRunId(), "Calligraphy", false, false))
        assertTrue(runRes.success)
        assertEquals(1, execImg.ocrReleaseForHandoffCalls)
        assertTrue(
            "OCR weights must be released BEFORE engine suspend",
            execImg.events.indexOf("release_ocr:exclusive_ephemeral:t2i_ocr_handoff") <
                execImg.events.indexOf("suspend"),
        )
    }

    @Test
    fun p04_singleBufferInPlaceRgbaCompositingMatchesArgbBaselineWithoutDoubleCopy() {
        // 4 pixels: opaque red, 50% black, 50% dark gray (100,60,20), fully transparent
        val argbPixels = intArrayOf(
            0xFFFF2010.toInt(),
            0x80000000.toInt(),
            0x80643C14.toInt(),
            0x00123456,
        )
        val expectedStraight = WaraqaOcrSessionManager.argbPixelsToRgbaBytes(argbPixels, width = 4, height = 1, compositeAlphaOnWhite = true)

        // Straight-alpha RGBA buffer -> in-place composite MUST match bit-for-bit!
        val straightBuf = byteArrayOf(
            0xFF.toByte(), 0x20, 0x10, 0xFF.toByte(),
            0x00, 0x00, 0x00, 0x80.toByte(),
            0x64, 0x3C, 0x14, 0x80.toByte(),
            0x12, 0x34, 0x56, 0x00,
        )
        val resStraight = WaraqaOcrSessionManager.compositeRgbaBytesInPlaceOnWhite(straightBuf, premultiplied = false)
        assertArrayEquals("Straight-alpha in-place composite must match exact RGBA baseline", expectedStraight, resStraight)

        // Premultiplied-alpha RGBA buffer (matching Android ARGB_8888 copyPixelsToBuffer)
        val premulBuf = byteArrayOf(
            0xFF.toByte(), 0x20, 0x10, 0xFF.toByte(),
            0x00, 0x00, 0x00, 0x80.toByte(),
            50, 30, 10, 0x80.toByte(),
            0x00, 0x00, 0x00, 0x00,
        )
        val resPremul = WaraqaOcrSessionManager.compositeRgbaBytesInPlaceOnWhite(premulBuf, premultiplied = true)
        assertArrayEquals("Premultiplied in-place composite must match exact white-paper compositing", expectedStraight, resPremul)

        // Verify WaraqaOcrService.bitmapToRgbaBytes no longer allocates a full-frame IntArray copy
        val ocrSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ocr/WaraqaOcrService.kt").readText()
        val fnStart = ocrSrc.indexOf("private fun bitmapToRgbaBytes(")
        assertTrue(fnStart > 0)
        val fnBody = ocrSrc.substring(fnStart)
        assertTrue("bitmapToRgbaBytes must use single-buffer copyPixelsToBuffer", fnBody.contains("copyPixelsToBuffer("))
        assertFalse("bitmapToRgbaBytes must NOT allocate double-copy IntArray", fnBody.contains("IntArray("))
    }

    // =========================================================================
    // [P0-6] Android 16 lmkd Proportional SwapFree Watermarks
    // =========================================================================

    @Test
    fun p06_proportionalZramWatermarksFireStrictlyAboveAndroid16Lmkd10PercentFloor() {
        // 6 GB ZRAM (live 8 GB Android 16 AVD: SwapTotal = 5,959 / 5,960 MiB; lmkd kills at 10% = 596 MiB)
        assertEquals(893L, DeviceMemoryTierPolicy.criticalSwapFreeWatermarkMb(5_959L))
        assertEquals(894L, DeviceMemoryTierPolicy.criticalSwapFreeWatermarkMb(5_960L))
        assertEquals(1_310L, DeviceMemoryTierPolicy.constrainedSwapFreeWatermarkMb(5_959L))
        assertEquals(1_311L, DeviceMemoryTierPolicy.constrainedSwapFreeWatermarkMb(5_960L))

        // 9 GB ZRAM (live 12 GB Android 16 AVD: SwapTotal = 8,974 MiB; lmkd kills at 10% = 897 MiB)
        assertEquals(1_346L, DeviceMemoryTierPolicy.criticalSwapFreeWatermarkMb(8_974L))
        assertEquals(1_974L, DeviceMemoryTierPolicy.constrainedSwapFreeWatermarkMb(8_974L))

        // Small 2 GB ZRAM uses minimum floors (512 MiB critical / 768 MiB constrained)
        assertEquals(512L, DeviceMemoryTierPolicy.criticalSwapFreeWatermarkMb(2_048L))
        assertEquals(768L, DeviceMemoryTierPolicy.constrainedSwapFreeWatermarkMb(2_048L))

        // Absent/sub-1 GiB swap or unknown swapFreeMb (-1L) never falsely triggers
        assertEquals(0L, DeviceMemoryTierPolicy.criticalSwapFreeWatermarkMb(0L))
        assertEquals(0L, DeviceMemoryTierPolicy.criticalSwapFreeWatermarkMb(512L))
        assertFalse(DeviceMemoryTierPolicy.isSwapExhausted(5_959L, -1L))
        assertFalse(DeviceMemoryTierPolicy.isSwapConstrained(5_959L, -1L))

        // Live Android 16 8 GB audit replay: lmkd killed at SwapFree=582 MiB (as.oss) & 336 MiB (:app) < 596 MiB!
        // With proportional watermarks, CRITICAL_RELEASE triggers at SwapFree <= 893 MiB (~300 MiB BEFORE lmkd!)
        assertTrue(DeviceMemoryTierPolicy.isSwapExhausted(swapTotalMb = 5_959L, swapFreeMb = 893L))
        assertTrue(DeviceMemoryTierPolicy.isSwapExhausted(swapTotalMb = 5_959L, swapFreeMb = 582L))
        assertTrue(DeviceMemoryTierPolicy.isSwapExhausted(swapTotalMb = 5_959L, swapFreeMb = 336L))
        assertFalse(DeviceMemoryTierPolicy.isSwapExhausted(swapTotalMb = 5_959L, swapFreeMb = 894L))
        assertTrue(DeviceMemoryTierPolicy.isSwapConstrained(swapTotalMb = 5_959L, swapFreeMb = 1_310L))
        assertFalse(DeviceMemoryTierPolicy.isSwapConstrained(swapTotalMb = 5_959L, swapFreeMb = 1_311L))

        val firedTrims = mutableListOf<Pair<ElasticTrimLevel, String>>()
        val ctrl = MemoryPressureController(
            onExecuteElasticTrim = { lvl, r -> firedTrims += lvl to r },
        )
        val snapPreLmkd = ctrl.evaluateLiveSnapshot(
            LiveMemorySnapshot.fromMb(
                memTotalMb = 7_945L,
                memAvailMb = 1_200L, // Above 650 MiB MemAvail watermark, but ZRAM is approaching lmkd 10%!
                swapTotalMb = 5_959L,
                swapFreeMb = 700L, // Strictly ABOVE lmkd's 596 MiB kill line, strictly BELOW 893 MiB critical!
            ),
        )
        assertTrue("Must fire CRITICAL_RELEASE before lmkd's 596 MiB kill floor", snapPreLmkd.swapExhausted)
        assertTrue(snapPreLmkd.underWatermarkPressure)
        assertEquals(ElasticTrimLevel.CRITICAL_RELEASE, firedTrims.single().first)
    }

    // =========================================================================
    // [P2-1] HarmonyEngineService Drops Pre-Suspend HTTP Shrink/Trim + Async Q4PC
    // =========================================================================

    @Test
    fun p21_engineServiceRemovesRedundantPreSuspendHttpTrimAndRunsQ4pcMaintenanceAsync() {
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        val fnStart = svcSrc.indexOf("private fun runEphemeralStageJob(intent: Intent)")
        assertTrue(fnStart > 0)
        val fnEnd = svcSrc.indexOf("private suspend fun awaitWorkerProcessExit(", startIndex = fnStart)
        assertTrue(fnEnd > fnStart)
        val ephemeralBody = svcSrc.substring(fnStart, fnEnd)

        assertFalse(
            "runEphemeralStageJob must NOT execute redundant loopback HTTP shrinkEngineElastic right before nativeSuspendEngine",
            ephemeralBody.contains("localTrimClient.shrinkEngineElastic("),
        )
        assertFalse(
            "runEphemeralStageJob must NOT execute redundant loopback HTTP trimEngineMemory right before nativeSuspendEngine",
            ephemeralBody.contains("localTrimClient.trimEngineMemory("),
        )
        assertTrue(
            "Q4pcCacheManager.maintainCacheDir must be dispatched off the critical suspend path via scope.launch(Dispatchers.IO)",
            ephemeralBody.contains("q4pcMaintenanceInFlight.compareAndSet(false, true)") &&
                ephemeralBody.contains("scope.launch(Dispatchers.IO)"),
        )
        // Confirm real onTrimMemory handler outside runEphemeralStageJob still retains localTrimClient!
        assertTrue(svcSrc.contains("localTrimClient.shrinkEngineElastic(port = port, apiKey = key)"))
    }

    // =========================================================================
    // [P2-2] OfflineAudioOrchestrator.inspectPacks() Directory-Fingerprinted Cache
    // =========================================================================

    @Test
    fun p22_offlineAudioOrchestratorCachesInspectPacksAndInvalidatesOnInstallModifyDelete() {
        val audioDir = tempFolder.newFolder("audio_pack_cache")
        val scratchDir = tempFolder.newFolder("audio_pack_scratch")
        val asrFile = File(audioDir, AudioModelCatalog.BYOM_COHERE_CUSTOM_FILENAME).apply {
            writeBytes(buildSyntheticQ4auBytes(AudioModelKind.COHERE_ASR2.headerCode, 16_000))
        }
        val ttsFile = File(audioDir, AudioModelCatalog.BYOM_SUPERTONIC3_Q4_FILENAME).apply {
            writeBytes(buildSyntheticQ4auBytes(AudioModelKind.SUPERTONIC3_TTS.headerCode, 44_100))
        }

        val inspectInvocations = AtomicInteger(0)
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 42L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun synthesizePcm16Streaming(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
                callback: PcmChunkCallback,
            ): Int = HarmonyAudioNative.RC_OK
        }

        val orch = OfflineAudioOrchestrator(
            audioModelsDir = audioDir,
            scratchDir = scratchDir,
            backend = fakeBackend,
            packInspector = { dir ->
                inspectInvocations.incrementAndGet()
                AudioModelCatalog.inspectInstalledPacks(dir)
            },
        )

        // 50 inspectPacks() calls + 10 per-clause withTtsHandle borrows -> EXACTLY 1 disk inspection!
        var lastStatus: InstalledAudioPacksStatus? = null
        repeat(50) {
            lastStatus = orch.inspectPacks()
        }
        repeat(10) {
            orch.withTtsHandle { h -> assertEquals(42L, h) }
        }
        val status = lastStatus!!
        assertTrue(status.asrValid && status.ttsValid)
        assertEquals("Warm voice turns must reuse cached inspectPacks() (1 scan total)", 1, inspectInvocations.get())

        // Installing a new pack (.q4st Smart Turn) automatically invalidates cache via file count + size!
        val stFile = File(audioDir, AudioModelCatalog.SMART_TURN_V3_FILENAME).apply {
            writeBytes("Q4ST\u0001\u0000\u0000\u0000smartturn".toByteArray(Charsets.US_ASCII))
        }
        val afterInstall = orch.inspectPacks()
        assertTrue(afterInstall.smartTurnValid)
        assertEquals(2, inspectInvocations.get())

        // Modifying pack file size automatically invalidates cache
        ttsFile.appendBytes(ByteArray(64))
        orch.inspectPacks()
        assertEquals(3, inspectInvocations.get())

        // Deleting a pack automatically invalidates cache
        assertTrue(stFile.delete())
        val afterDelete = orch.inspectPacks()
        assertFalse(afterDelete.smartTurnValid)
        assertEquals(4, inspectInvocations.get())

        // Explicit instance & global invalidation hooks force clean re-inspection
        orch.invalidatePackCache()
        orch.inspectPacks()
        assertEquals(5, inspectInvocations.get())

        OfflineAudioOrchestrator.invalidateAllPackCaches()
        orch.inspectPacks()
        assertEquals(6, inspectInvocations.get())

        // Verify asrFile stayed valid throughout
        assertTrue(asrFile.isFile)
        orch.releaseNativeSession()
    }

    // =========================================================================
    // [P1-1] Fast First-Clause TTFA Split (<= 60 chars at , / ; / : / ، / ؛)
    // =========================================================================

    @Test
    fun p11_clauseStreamSplitterEmitsFasterFirstClauseAtPausePunctuationWhileKeepingLaterClausesNatural() {
        // 1. English comma on clause #0 (<= 60 chars, even below softClauseMinChars=28), later clause stays natural!
        val enComma = ClauseStreamSplitter()
        val c1 = enComma.pushDelta("Sure, here is the full plan for your app. And next, we verify it.") + enComma.flush()
        assertEquals("Clause #0 must emit immediately at comma for fast TTFA", "Sure,", c1[0])
        assertEquals("here is the full plan for your app.", c1[1])
        assertEquals("Later clause must NOT chop short comma below softClauseMinChars", "And next, we verify it.", c1[2])

        // 2. English colon on clause #0 (<= 60 chars), later colon stays natural!
        val enColon = ClauseStreamSplitter()
        val c2 = enColon.pushDelta("Here is the summary: latency dropped cleanly. Note: tests pass.") + enColon.flush()
        assertEquals("Here is the summary:", c2[0])
        assertEquals("latency dropped cleanly.", c2[1])
        assertEquals("Note: tests pass.", c2[2])

        // 3. English semicolon on clause #0 (<= 60 chars)
        val enSemi = ClauseStreamSplitter()
        val c3 = enSemi.pushDelta("Step one is ready; step two starts now.") + enSemi.flush()
        assertEquals("Step one is ready;", c3[0])
        assertEquals("step two starts now.", c3[1])

        // 4. Arabic comma `،` and semicolon `؛` on clause #0 (< 14 chars where old rule waited!), later clause natural!
        val arComma = ClauseStreamSplitter()
        val c4 = arComma.pushDelta("أَهْلاً، إِلَيْكَ الشَّرْحُ الكَامِلُ الآنَ. وَبَعْدَها، نَبْدَأُ التَّنْفِيذَ.") + arComma.flush()
        assertEquals("أَهْلاً،", c4[0])
        assertEquals("إِلَيْكَ الشَّرْحُ الكَامِلُ الآنَ.", c4[1])
        assertEquals("وَبَعْدَها، نَبْدَأُ التَّنْفِيذَ.", c4[2])

        val arSemi = ClauseStreamSplitter()
        val c5 = arSemi.pushDelta("حَسَناً؛ سَأُجِيبُكَ بِاخْتِصَارٍ الآنَ.") + arSemi.flush()
        assertEquals("حَسَناً؛", c5[0])
        assertEquals("سَأُجِيبُكَ بِاخْتِصَارٍ الآنَ.", c5[1])

        // 5. reset() restores fast first-clause TTFA on the next assistant turn
        enComma.reset()
        val nextTurn = enComma.pushDelta("Of course, let us begin right away.") + enComma.flush()
        assertEquals("Of course,", nextTurn[0])
        assertEquals("let us begin right away.", nextTurn[1])

        // 6. Numbers (1,000), timestamps (12:30), and URLs are NEVER falsely split
        val safeSplitter = ClauseStreamSplitter()
        val safeClauses = safeSplitter.pushDelta("At 12:30, total reached 1,000 units from https://example.com today.") + safeSplitter.flush()
        assertEquals("At 12:30,", safeClauses[0])
        assertEquals("total reached 1,000 units from https://example.com today.", safeClauses[1])
        assertNotEquals("At 12:", safeClauses[0])
    }
}
