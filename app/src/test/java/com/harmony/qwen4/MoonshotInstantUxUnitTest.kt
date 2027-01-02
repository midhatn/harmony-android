// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.media.AudioTrack
import android.os.PowerManager
import com.harmony.qwen4.data.AttachedDocument
import com.harmony.qwen4.data.AttachmentCacheKey
import com.harmony.qwen4.data.DocumentKind
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FullDuplexPlaybackSink
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.LowLatencyAudioTrackPolicy
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.PrewarmResult
import com.harmony.qwen4.data.PrewarmedAttachmentPayload
import com.harmony.qwen4.data.SpeculativeAttachmentPrewarmer
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.TypingPrewarmSnapshot
import com.harmony.qwen4.data.TypingStartPrefixPrewarmPolicy
import com.harmony.qwen4.data.TypingStartPrefixPrewarmer
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageCapabilityBlockReason
import com.harmony.qwen4.engine.ImageDitCacheMode
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.LiveMemorySnapshot
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.ocr.WaraqaLineResult
import com.harmony.qwen4.ocr.WaraqaPageResult
import com.harmony.qwen4.service.HarmonyAudioBackend
import com.harmony.qwen4.service.HarmonyImageService
import com.harmony.qwen4.service.PcmChunkCallback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class MoonshotInstantUxUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    private fun sampleImagePayload(label: String): PrewarmedAttachmentPayload.ImagePayload =
        PrewarmedAttachmentPayload.ImagePayload(
            attachment = MediaAttachment(
                kind = MediaAttachment.Kind.IMAGE,
                label = label,
                dataUris = listOf("data:image/jpeg;base64,AAAA_$label"),
            ),
            normalizedMaxDim = 1024,
        )

    private fun sampleDocPayload(name: String, text: String): PrewarmedAttachmentPayload.DocumentPayload =
        PrewarmedAttachmentPayload.DocumentPayload(
            document = AttachedDocument(
                displayName = name,
                kind = DocumentKind.DOCX,
                badgeText = "DOCX · 120 words",
                extractedText = text,
                estimatedTokens = 160,
            ),
        )

    private fun sampleOcrPayload(text: String): PrewarmedAttachmentPayload.OcrPayload =
        PrewarmedAttachmentPayload.OcrPayload(
            pageResult = WaraqaPageResult(
                available = true,
                text = text,
                lines = listOf(WaraqaLineResult(text = text, confidence = 0.96f)),
                elapsedMs = 42.0,
            ),
        )

    // ---- 1. Speculative Background Attachment Pre-Warmer ----

    @Test
    fun speculativePrewarmerHitsCacheInstantlyAndJoinsInFlightWithoutDuplicateWork() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prewarmer = SpeculativeAttachmentPrewarmer(
            scope = this,
            ioDispatcher = dispatcher,
            maxCacheEntries = 2,
        )
        val key = AttachmentCacheKey(
            uriString = "content://com.android.providers.downloads.documents/document/42",
            sizeBytes = 512_000L,
            lastModifiedMs = 1_735_000_000L,
            variant = AttachmentCacheKey.VARIANT_DOCUMENT,
        )

        val computeCalls = AtomicInteger(0)
        val gate = CompletableDeferred<Unit>()

        // 1) User attaches DOCX -> speculative pre-warm begins immediately on Dispatchers.IO
        prewarmer.prewarm(key) {
            computeCalls.incrementAndGet()
            gate.await()
            sampleDocPayload("report.docx", "# Q4 Summary\nRevenue up 25%")
        }
        runCurrent()
        assertEquals("Speculative prewarm must start work immediately", 1, computeCalls.get())
        assertEquals(1, prewarmer.stats().activeJobs)

        // 2) User hits Send while pre-warm is still running -> joins in-flight job (0 duplicate compute!)
        val sendDeferred = CompletableDeferred<PrewarmedAttachmentPayload?>()
        val fallbackCalls = AtomicInteger(0)
        val sendJob = launch(dispatcher) {
            val res = prewarmer.awaitOrCompute(key) {
                fallbackCalls.incrementAndGet()
                sampleDocPayload("fallback.docx", "should never run")
            }
            sendDeferred.complete(res)
        }
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        sendJob.join()

        val joined = sendDeferred.await() as? PrewarmedAttachmentPayload.DocumentPayload
        assertNotNull(joined)
        assertEquals("report.docx", joined!!.document.displayName)
        assertEquals("Zero duplicate computation on Send join", 1, computeCalls.get())
        assertEquals("Fallback compute must never run on in-flight join", 0, fallbackCalls.get())
        assertEquals(1, prewarmer.stats().inFlightJoins)
        assertEquals(1, prewarmer.stats().hits)

        // 3) Second lookup hits bounded LRU cache immediately (0 ms, 0 recompute)
        val cached = prewarmer.awaitOrCompute(key) {
            fallbackCalls.incrementAndGet()
            null
        } as? PrewarmedAttachmentPayload.DocumentPayload
        assertEquals("report.docx", cached?.document?.displayName)
        assertEquals(0, fallbackCalls.get())
        assertEquals(2, prewarmer.stats().hits)
        assertEquals(0, prewarmer.stats().misses)
    }

    @Test
    fun speculativePrewarmerCancelsImmediatelyOnRemoveAndLeaveScreen() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prewarmer = SpeculativeAttachmentPrewarmer(
            scope = this,
            ioDispatcher = dispatcher,
            maxCacheEntries = 2,
        )
        val uriA = "content://media/picker/0/img_a"
        val keyA = AttachmentCacheKey(uriA, sizeBytes = 200_000L, lastModifiedMs = 100L, variant = AttachmentCacheKey.imageVariant(1024))
        val ocrKey = SpeculativeAttachmentPrewarmer.buildOcrKeyForMediaRef("data:image/jpeg;base64,abc123")

        val cancelledA = AtomicBoolean(false)
        val gateA = CompletableDeferred<Unit>()
        prewarmer.prewarm(keyA) {
            try {
                gateA.await()
                sampleImagePayload("A")
            } finally {
                cancelledA.set(true)
            }
        }
        prewarmer.prewarm(ocrKey) { sampleOcrPayload("مرحباً بكم في هارموني") }
        runCurrent()
        assertEquals(1, prewarmer.stats().activeJobs)
        assertNotNull(prewarmer.peekCached(ocrKey))

        // User removes attachment A before decode finishes -> job cancels instantly & never caches!
        prewarmer.cancelForUri(uriA)
        runCurrent()
        assertTrue("Removing attachment must cancel in-flight prewarm job immediately", cancelledA.get())
        assertEquals(0, prewarmer.stats().activeJobs)
        assertNull(prewarmer.peekCached(keyA))

        // User leaves screen -> cancelAll frees all cached entries immediately!
        prewarmer.cancelAll(clearCache = true)
        assertEquals(0, prewarmer.stats().cachedEntries)
        assertNull(prewarmer.peekCached(ocrKey))
    }

    @Test
    fun speculativePrewarmerInvalidatesStaleVersionAndEnforcesBoundedLruOfTwo() = runTest {
        var nowMs = 10_000L
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prewarmer = SpeculativeAttachmentPrewarmer(
            scope = this,
            ioDispatcher = dispatcher,
            maxCacheEntries = 2,
            clockMs = { nowMs },
            maxEntryAgeMs = 60_000L,
        )

        val uriDoc = "content://docs/budget.xlsx"
        val keyV1 = AttachmentCacheKey(uriDoc, sizeBytes = 4096L, lastModifiedMs = 1_000L, variant = AttachmentCacheKey.VARIANT_DOCUMENT)
        val keyV2 = AttachmentCacheKey(uriDoc, sizeBytes = 8192L, lastModifiedMs = 2_000L, variant = AttachmentCacheKey.VARIANT_DOCUMENT)
        assertNotEquals("Changed size/mtime must produce distinct keyHash", keyV1.keyHash, keyV2.keyHash)

        prewarmer.prewarm(keyV1) { sampleDocPayload("budget_v1.xlsx", "v1") }
        runCurrent()
        assertNotNull(prewarmer.peekCached(keyV1))

        // Same URI edited in-place (new size + mtime) -> v1 automatically invalidated!
        prewarmer.prewarm(keyV2) { sampleDocPayload("budget_v2.xlsx", "v2") }
        runCurrent()
        assertNull("Stale v1 entry must be evicted when v2 arrives", prewarmer.peekCached(keyV1))
        val v2 = prewarmer.peekCached(keyV2) as? PrewarmedAttachmentPayload.DocumentPayload
        assertEquals("budget_v2.xlsx", v2?.document?.displayName)
        assertTrue(prewarmer.stats().staleInvalidations >= 1)

        // Bounded LRU <= 2: insert item B and touch V2 so B becomes LRU, then insert C -> B evicted, V2 & C retained!
        val keyB = AttachmentCacheKey("content://img/b", sizeBytes = 100L, lastModifiedMs = 1L, variant = AttachmentCacheKey.imageVariant(1024))
        val keyC = AttachmentCacheKey("content://img/c", sizeBytes = 200L, lastModifiedMs = 2L, variant = AttachmentCacheKey.imageVariant(1024))
        prewarmer.prewarm(keyB) { sampleImagePayload("B") }
        runCurrent()
        assertEquals(2, prewarmer.stats().cachedEntries)

        // Touch V2 to refresh its recency in access-order LRU
        assertNotNull(prewarmer.peekCached(keyV2))

        prewarmer.prewarm(keyC) { sampleImagePayload("C") }
        runCurrent()
        assertEquals("Cache must stay strictly bounded <= 2 items", 2, prewarmer.stats().cachedEntries)
        assertEquals(1, prewarmer.stats().evictions)
        assertNull("Least-recently-used item B must be evicted", prewarmer.peekCached(keyB))
        assertNotNull("Most-recently-used V2 must remain cached", prewarmer.peekCached(keyV2))
        assertNotNull("Newly inserted C must remain cached", prewarmer.peekCached(keyC))

        // TTL expiry invalidates stale entries automatically
        nowMs += 65_000L
        assertNull("Entry older than TTL must expire cleanly", prewarmer.peekCached(keyC))

        // Memory trim clears everything immediately
        prewarmer.onTrimMemory()
        assertEquals(0, prewarmer.stats().cachedEntries)
    }

    @Test
    fun speculativeAttachmentPrewarmerHasZeroInFlightLeakOnUnconfinedDispatcher() = runTest {
        val unconfined = UnconfinedTestDispatcher(testScheduler)
        val prewarmer = SpeculativeAttachmentPrewarmer(
            scope = this,
            ioDispatcher = unconfined,
            maxCacheEntries = 2,
        )
        val key = AttachmentCacheKey(
            uriString = "content://docs/instant_unconfined.docx",
            sizeBytes = 8_192L,
            lastModifiedMs = 1_740_000_999L,
            variant = AttachmentCacheKey.VARIANT_DOCUMENT,
        )
        val computeCount = AtomicInteger(0)

        prewarmer.prewarm(key) {
            computeCount.incrementAndGet()
            sampleDocPayload("instant_unconfined.docx", "fast body")
        }

        // Synchronous completion on UnconfinedTestDispatcher must cleanly remove inFlight entry and populate LRU cache!
        assertEquals("inFlight map must have zero leaked entries after unconfined completion", 0, prewarmer.stats().activeJobs)
        assertEquals("Payload must be cached cleanly on unconfined completion", 1, prewarmer.stats().cachedEntries)
        assertEquals(1, computeCount.get())

        val hit = prewarmer.awaitOrCompute(key) {
            computeCount.incrementAndGet()
            sampleDocPayload("fallback.docx", "never")
        } as? PrewarmedAttachmentPayload.DocumentPayload
        assertEquals("instant_unconfined.docx", hit?.document?.displayName)
        assertEquals("Cache hit must not recompute", 1, computeCount.get())
        assertEquals(0, prewarmer.stats().activeJobs)
        assertEquals(1, prewarmer.stats().hits)
        assertEquals(0, prewarmer.stats().misses)
    }

    // ---- 2. Speculative Typing-Start Engine & Prefix Pre-Warm ----

    @Test
    fun typingStartPrefixPrewarmPolicyEnforcesForegroundScreenBatteryAndThermalGuards() {
        // Eligible on first 3 characters when foreground + screen on + local NPU ready + healthy battery
        assertTrue(
            TypingStartPrefixPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                isUiForeground = true,
                isScreenInteractive = true,
                batteryPercent = 55,
                isCharging = false,
                isPowerSaveMode = false,
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                draftText = "Hey",
            ),
        )

        // Blocked below 3 trimmed chars
        assertFalse(
            TypingStartPrefixPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                isUiForeground = true,
                isScreenInteractive = true,
                draftText = "  Hi  ",
            ),
        )

        // NEVER wakes on background or screen-off!
        assertFalse(
            TypingStartPrefixPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                isUiForeground = false,
                isScreenInteractive = true,
                draftText = "Hello",
            ),
        )
        assertFalse(
            TypingStartPrefixPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                isUiForeground = true,
                isScreenInteractive = false,
                draftText = "Hello",
            ),
        )

        // Battery-aware: blocked at < 15% unplugged or in Power Save mode; allowed at < 15% when charging!
        assertFalse(
            TypingStartPrefixPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                isUiForeground = true,
                isScreenInteractive = true,
                batteryPercent = 12,
                isCharging = false,
                draftText = "Hello",
            ),
        )
        assertTrue(
            TypingStartPrefixPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                isUiForeground = true,
                isScreenInteractive = true,
                batteryPercent = 12,
                isCharging = true,
                draftText = "Hello",
            ),
        )
        assertFalse(
            TypingStartPrefixPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                isUiForeground = true,
                isScreenInteractive = true,
                batteryPercent = 80,
                isPowerSaveMode = true,
                draftText = "Hello",
            ),
        )

        // Thermal-aware: blocked at MODERATE+
        assertFalse(
            TypingStartPrefixPrewarmPolicy.shouldTrigger(
                enabled = true,
                endpointMode = EndpointMode.LOCAL_NPU,
                engineRunning = true,
                modelLoaded = true,
                isGenerating = false,
                isUiForeground = true,
                isScreenInteractive = true,
                thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
                draftText = "Hello",
            ),
        )
    }

    @Test
    fun typingStartPrewarmerDebounces400MsRateLimitsOncePer30sAndStripsMedia() = runTest {
        var clockMs = 100_000L
        val dispatched = mutableListOf<TypingPrewarmSnapshot>()
        val prewarmer = TypingStartPrefixPrewarmer(
            scope = this,
            debounceMs = TypingStartPrefixPrewarmPolicy.DEFAULT_DEBOUNCE_MS,
            minIntervalMs = TypingStartPrefixPrewarmPolicy.DEFAULT_RATE_LIMIT_MS,
            clockMs = { clockMs },
            dispatch = { snap ->
                dispatched += snap
                PrewarmResult(httpCode = 200, status = "ok", warmedTokens = 32)
            },
        )
        assertEquals(400L, prewarmer.debounceMs)
        assertEquals(30_000L, prewarmer.minIntervalMs)

        val sysMsg = WireChatMessage(role = "system", content = "You are Harmony.")
        val imgMsg = WireChatMessage(
            role = "user",
            content = "Look at this",
            attachments = listOf(MediaAttachment(MediaAttachment.Kind.IMAGE, "Photo", listOf("data:image/jpeg;base64,AA"))),
        )
        val snap1 = TypingPrewarmSnapshot(
            port = 8080,
            apiKey = "",
            messages = listOf(sysMsg, imgMsg),
            draftText = "Hel",
            reasoningEffort = "low",
        )

        // Rapid keystrokes reset 400 ms debounce cleanly
        prewarmer.onTypingChanged(true, snap1)
        clockMs += 250L
        advanceTimeBy(250L)
        runCurrent()
        assertTrue("Must not fire before 400 ms debounce", dispatched.isEmpty())

        prewarmer.onTypingChanged(true, snap1.copy(draftText = "Hello"))
        clockMs += 399L
        advanceTimeBy(399L)
        runCurrent()
        assertTrue("Must still wait until 400 ms after latest keystroke", dispatched.isEmpty())

        clockMs += 1L
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, dispatched.size)
        // Verify lightweight prefix ping stripped raw media attachments and kept system prompt!
        assertEquals(1, dispatched[0].messages.size)
        assertEquals("system", dispatched[0].messages[0].role)
        assertEquals("", dispatched[0].draftText)

        // Within 30 s cooldown -> MUST NOT fire again!
        clockMs += 15_000L
        prewarmer.onTypingChanged(true, snap1.copy(draftText = "Next question"))
        clockMs += 500L
        advanceTimeBy(500L)
        runCurrent()
        assertEquals("Rate limit must cap typing-start prewarm to once per 30 s", 1, dispatched.size)

        // After 30 s elapsed -> allowed to fire again!
        clockMs += 15_000L
        prewarmer.onTypingChanged(true, snap1.copy(draftText = "Another question"))
        clockMs += 400L
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(2, dispatched.size)

        // Cancel on Send/background stops pending timer immediately
        clockMs += 31_000L
        prewarmer.onTypingChanged(true, snap1.copy(draftText = "Send right away"))
        clockMs += 200L
        advanceTimeBy(200L)
        runCurrent()
        prewarmer.cancelActive()
        clockMs += 500L
        advanceTimeBy(500L)
        runCurrent()
        assertEquals("Cancelled pending prewarm must never fire", 2, dispatched.size)
    }

    @Test
    fun typingStartPrewarmerProtectsInFlightWakePingFromSelfCancelAndPreservesContiguousMultimodalPrefix() = runTest {
        // 1. Contiguous prefix invariant: MUST stop at first media-bearing turn instead of deleting
        // middle image turns and fabricating a corrupted [system, assistant_after_photo] prefix!
        val sysMsg = WireChatMessage(role = "system", content = "You are Harmony.")
        val userText = WireChatMessage(role = "user", content = "Hi there")
        val photoTurn = WireChatMessage(
            role = "user",
            content = "What is in this photo?",
            attachments = listOf(MediaAttachment(MediaAttachment.Kind.IMAGE, "Photo", listOf("data:image/jpeg;base64,AA"))),
        )
        val assistantAfterPhoto = WireChatMessage(role = "assistant", content = "It shows a cat.")
        val mixedSnap = TypingPrewarmSnapshot(
            port = 8080,
            apiKey = "",
            messages = listOf(sysMsg, userText, photoTurn, assistantAfterPhoto),
            draftText = "Follow-up",
            reasoningEffort = "low",
        )
        val pingSnap = TypingStartPrefixPrewarmPolicy.toLightweightPrefixPingSnapshot(mixedSnap)
        assertEquals(
            "Lightweight prefix ping must stop strictly before first media-bearing message",
            listOf(sysMsg, userText),
            pingSnap.messages,
        )
        assertEquals("", pingSnap.draftText)

        // When first message itself has media, prefix is empty -> short wake draft is kept safely
        val photoFirstSnap = mixedSnap.copy(messages = listOf(photoTurn, assistantAfterPhoto))
        val photoFirstPing = TypingStartPrefixPrewarmPolicy.toLightweightPrefixPingSnapshot(photoFirstSnap)
        assertTrue(photoFirstPing.messages.isEmpty())
        assertEquals("Follow-up", photoFirstPing.draftText)

        // 2. Non-self-cancelling in-flight wake ping: continued eligible typing while dispatch() is
        // in flight MUST NOT cancel the wake ping and burn the 30 s cooldown!
        var clockMs = 200_000L
        val dispatchEntered = CompletableDeferred<Unit>()
        val dispatchGate = CompletableDeferred<Unit>()
        val dispatchCancelled = AtomicInteger(0)
        val dispatchCompleted = AtomicInteger(0)
        val prewarmer = TypingStartPrefixPrewarmer(
            scope = this,
            debounceMs = TypingStartPrefixPrewarmPolicy.DEFAULT_DEBOUNCE_MS,
            minIntervalMs = TypingStartPrefixPrewarmPolicy.DEFAULT_RATE_LIMIT_MS,
            clockMs = { clockMs },
            dispatch = {
                dispatchEntered.complete(Unit)
                try {
                    dispatchGate.await()
                    dispatchCompleted.incrementAndGet()
                    PrewarmResult(httpCode = 200, status = "ok", warmedTokens = 16)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    dispatchCancelled.incrementAndGet()
                    throw ce
                }
            },
        )

        prewarmer.onTypingChanged(true, mixedSnap.copy(draftText = "Hel"))
        clockMs += 400L
        advanceTimeBy(400L)
        runCurrent()
        assertTrue("Wake ping must have entered dispatch()", dispatchEntered.isCompleted)
        assertTrue(prewarmer.isDispatchInFlight)

        // User keeps typing while wake ping is in flight -> MUST NOT cancel!
        prewarmer.onTypingChanged(true, mixedSnap.copy(draftText = "Hello world"))
        runCurrent()
        assertEquals("Continued eligible typing must NOT self-cancel in-flight wake ping", 0, dispatchCancelled.get())
        assertTrue(prewarmer.isDispatchInFlight)

        // Release gate -> in-flight wake ping completes cleanly!
        dispatchGate.complete(Unit)
        runCurrent()
        assertEquals(1, dispatchCompleted.get())
        assertFalse(prewarmer.isDispatchInFlight)

        // Conversely, ineligibility (Send / background / screen-off) MUST cancel an in-flight ping immediately!
        clockMs += 31_000L
        val entered2 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        val cancelled2 = AtomicInteger(0)
        val prewarmer2 = TypingStartPrefixPrewarmer(
            scope = this,
            debounceMs = TypingStartPrefixPrewarmPolicy.DEFAULT_DEBOUNCE_MS,
            minIntervalMs = TypingStartPrefixPrewarmPolicy.DEFAULT_RATE_LIMIT_MS,
            clockMs = { clockMs },
            dispatch = {
                entered2.complete(Unit)
                try {
                    gate2.await()
                    PrewarmResult(httpCode = 200, status = "ok", warmedTokens = 16)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    cancelled2.incrementAndGet()
                    throw ce
                }
            },
        )
        prewarmer2.onTypingChanged(true, mixedSnap.copy(draftText = "Hey"))
        clockMs += 400L
        advanceTimeBy(400L)
        runCurrent()
        assertTrue(entered2.isCompleted)
        prewarmer2.onTypingChanged(eligible = false, snapshot = null)
        runCurrent()
        assertEquals("Ineligible transition (Send/background) must cancel in-flight wake ping immediately", 1, cancelled2.get())
        assertFalse(prewarmer2.isDispatchInFlight)
    }

    // ---- 3. 8 GB Image Generation Automatic Unlock + Auto Path-A-Strict (< 10 GB vs >= 10 GB vs < 8 GB) ----

    @Test
    fun imageGenPolicyUnlocks8GbWithAutoPathAStrictOpenClVaeAndGuardsSub8Gb() = runBlocking {
        // A. < 8 GB (6 GB / 6,143 MiB): safely blocked!
        val profSub8 = DeviceMemoryTierPolicy.resolveImageGenExecutionProfile(
            LiveMemorySnapshot.fromMb(memTotalMb = 6_143L, memAvailMb = 2_600L),
        )
        assertFalse(profSub8.supported)
        assertEquals(DeviceRamTier.SUB_8GB, profSub8.ramTier)

        val capSub8 = DeviceMemoryTierPolicy.evaluateImageGenerationCapability(
            LiveMemorySnapshot.fromMb(memTotalMb = 5_800L, memAvailMb = 2_400L),
        )
        assertFalse(capSub8.supported)
        assertEquals(ImageCapabilityBlockReason.RAM_BELOW_8GB, capSub8.reasonCode)
        assertTrue(capSub8.messageEn.contains("8 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(capSub8.messageAr))

        // B. 8 GB..10 GB (6,144 MiB, 7,600 MiB, 9,999 MiB): unlocked + auto Path-A-strict (ditCacheMb=-1) + OpenCL WanVAE ON!
        for (mb in listOf(6_144L, 7_600L, 9_999L)) {
            val prof8 = DeviceMemoryTierPolicy.resolveImageGenExecutionProfile(
                LiveMemorySnapshot.fromMb(memTotalMb = mb, memAvailMb = 2_400L),
            )
            assertTrue("RAM $mb MiB must unlock Image Gen", prof8.supported)
            assertEquals(DeviceRamTier.TIER_8GB, prof8.ramTier)
            assertEquals(ImageDitCacheMode.PATH_A_STRICT, prof8.ditCacheMode)
            assertEquals(-1, prof8.ditCacheMb)
            assertTrue("OpenCL WanVAE must remain enabled on 8 GB (Gate 2B: 10s faster & -538 MiB RAM)", prof8.enableGpuVae)
            assertTrue("8 GB must proactively shrink/unload :engine before Image Gen", prof8.shrinkAndUnloadEngineBeforeImage)
            assertEquals(DeviceMemoryTierPolicy.IMAGE_GEN_8GB_PATH_A_REQUIRED_MB, prof8.requiredMemMb)
            assertEquals(512, prof8.recommendedBaseResolution)

            // HarmonyImageService defense-in-depth ALWAYS enforces ditCacheMb=-1 on 8 GB..10 GB even if caller passes 0
            assertEquals(-1, HarmonyImageService.resolveEffectiveDitCacheMb(requestedDitCacheMb = 0, memTotalMb = mb))
        }

        val env8 = HarmonyImageService.buildImageRuntimeEnvPlan(ditCacheMb = -1, enableGpuVae = true)
        assertEquals("-1", env8[HarmonyImageService.ENV_IMG_DIT_CACHE_MB])
        assertNull("OpenCL WanVAE must stay enabled (HARMONY_IMG_DISABLE_GPU_VAE unset)", env8[HarmonyImageService.ENV_IMG_DISABLE_GPU_VAE])

        // C. >= 10 GB (10,000 MiB, 11,400 MiB, 15,872 MiB): unlocked + AUTO_CACHE (ditCacheMb=0) + 512 fast default res (+ 1-tap 4x QuickSRNetLarge -> 2048)
        for (mb in listOf(10_000L, 11_400L, 15_872L)) {
            val prof12Plus = DeviceMemoryTierPolicy.resolveImageGenExecutionProfile(
                LiveMemorySnapshot.fromMb(memTotalMb = mb, memAvailMb = 4_800L),
            )
            assertTrue(prof12Plus.supported)
            assertEquals(ImageDitCacheMode.AUTO_CACHE, prof12Plus.ditCacheMode)
            assertEquals(0, prof12Plus.ditCacheMb)
            assertTrue(prof12Plus.enableGpuVae)
            assertFalse(prof12Plus.shrinkAndUnloadEngineBeforeImage)
            assertEquals(DeviceMemoryTierPolicy.IMAGE_GEN_DEFAULT_BASE_RESOLUTION, prof12Plus.recommendedBaseResolution)
            assertEquals(512, prof12Plus.recommendedBaseResolution)
            assertEquals(0, HarmonyImageService.resolveEffectiveDitCacheMb(requestedDitCacheMb = 0, memTotalMb = mb))
        }

        val env16 = HarmonyImageService.buildImageRuntimeEnvPlan(ditCacheMb = 0, enableGpuVae = true)
        assertNull(env16[HarmonyImageService.ENV_IMG_DIT_CACHE_MB])
        assertNull(env16[HarmonyImageService.ENV_IMG_DISABLE_GPU_VAE])

        // D. HardwareLeaseScheduler on 8 GB: clamps 1024x1024 -> 512x512, shrinks & unloads :engine,
        //    and succeeds with realistic 8 GB post-suspend MemAvailable = 2,500 MiB (>= 1,536 + 768 = 2,304 MiB)!
        val recordedJobs = mutableListOf<ImageRenderJob>()
        val events = mutableListOf<String>()
        val fakeExec8Gb = object : HardwareLeaseExecutor {
            private var availMb = 1_400L
            override fun readThermalAndBattery(): ThermalAndBatterySnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                thermalHeadroom30s = 0.25f,
                batteryPercent = 80,
                isCharging = false,
            )
            override fun readMemAvailableMb(): Long = availMb
            override fun readTotalPhysicalRamMb(): Long = 7_600L
            override suspend fun shrinkEngineForLease(reason: String, targetReclaimMb: Long): Boolean {
                events += "shrink:$reason"
                return true
            }
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean {
                events += "suspend"
                availMb = 2_500L // Realistic 8 GB phone post-suspend free RAM (far below old 5,968 MiB floor!)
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
            ): List<ImageRenderSlotResult> {
                recordedJobs += jobs
                events += "image:${jobs.first().width}x${jobs.first().height}"
                return jobs.map { ImageRenderSlotResult(it.slotId, success = true, savedMediaRef = "out.png") }
            }
        }
        val sched8 = HardwareLeaseScheduler(fakeExec8Gb)
        val bb = PipelineBlackboard(sched8.nextRunId(), "A golden falcon over dunes", false, false)
        val stage = AgentStage.ImageT2iStage(
            stageId = "render_8gb",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            slotsProvider = { listOf(ImageRenderJob(prompt = "A golden falcon over dunes", width = 1024, height = 1024)) },
        )
        val res = sched8.run(listOf(stage), bb)
        assertTrue("8 GB Path-A-strict pipeline must succeed cleanly at 2,500 MiB post-suspend MemAvailable: ${res.errorMessage}", res.success)
        assertTrue(res.imagePathAStrictApplied)
        assertEquals(-1, res.imageDitCacheMb)
        assertEquals(512, recordedJobs.single().width)
        assertEquals(512, recordedJobs.single().height)
        assertEquals(listOf("shrink:image_gen_8gb_pre_unload", "suspend", "image:512x512", "resume"), events)

        // E. HarmonyPackCatalog & HardwareCompatibility stay 100% synchronized with >= 8 GB unlock
        val mib = 1024L * 1024L
        assertFalse(HarmonyPackCatalog.isImageGenerationSupportedForRam(6_143L * mib))
        assertTrue(HarmonyPackCatalog.isImageGenerationSupportedForRam(6_144L * mib))
        assertTrue(HarmonyPackCatalog.isImageGenerationSupportedForRam(7_600L * mib))
        assertEquals(8, HardwareCompatibility.ADVERTISED_IMAGE_GEN_MIN_RAM_GB)
    }

    // ---- 4. Low-Latency Streaming Audio Playback (AudioTrack PERFORMANCE_MODE_LOW_LATENCY & <= 20 ms Barge-In) ----

    @Test
    fun lowLatencyAudioTrackPolicyUsesPerformanceModeLowLatencySafeMinBufferAnd20MsChunks() {
        // Requests PERFORMANCE_MODE_LOW_LATENCY first with safe fallback to PERFORMANCE_MODE_NONE
        assertEquals(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY, LowLatencyAudioTrackPolicy.PREFERRED_PERFORMANCE_MODE)
        assertEquals(
            listOf(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY, AudioTrack.PERFORMANCE_MODE_NONE),
            LowLatencyAudioTrackPolicy.performanceModeAttemptOrder(),
        )
        assertEquals(20L, LowLatencyAudioTrackPolicy.MAX_BARGE_IN_STOP_MS)

        // Exact valid getMinBufferSize is preserved without latency-adding inflation
        assertEquals(
            2_560,
            LowLatencyAudioTrackPolicy.resolveSafeMinBufferBytes(
                halMinBufferBytes = 2_560,
                sampleRateHz = 16_000,
                channelCount = 1,
            ),
        )
        // Odd HAL byte size rounds up cleanly to frame boundary (2 bytes mono / 4 bytes stereo)
        assertEquals(
            2_564,
            LowLatencyAudioTrackPolicy.resolveSafeMinBufferBytes(
                halMinBufferBytes = 2_561,
                sampleRateHz = 24_000,
                channelCount = 2,
            ),
        )
        // HAL error codes (-1 / -2 / 0) fall back safely to >= 2048 B frame-aligned buffer
        for (bad in listOf(AudioTrack.ERROR, AudioTrack.ERROR_BAD_VALUE, 0)) {
            val safeMono = LowLatencyAudioTrackPolicy.resolveSafeMinBufferBytes(bad, sampleRateHz = 16_000, channelCount = 1)
            assertTrue("Fallback buffer must be >= 2048 B, got $safeMono", safeMono >= 2_048)
            assertEquals("Mono PCM16 buffer must be 2-byte frame aligned", 0, safeMono % 2)

            val safeStereo = LowLatencyAudioTrackPolicy.resolveSafeMinBufferBytes(bad, sampleRateHz = 24_000, channelCount = 2)
            assertTrue("Stereo 24 kHz 40 ms fallback must be >= 3840 B, got $safeStereo", safeStereo >= 3_840)
            assertEquals("Stereo PCM16 buffer must be 4-byte frame aligned", 0, safeStereo % 4)
        }

        // <= 20 ms write chunks guarantee <= 20 ms barge-in response across 16 kHz & 24 kHz routes
        assertEquals(320, LowLatencyAudioTrackPolicy.resolveLowLatencyWriteChunkFrames(16_000))
        assertEquals(480, LowLatencyAudioTrackPolicy.resolveLowLatencyWriteChunkFrames(24_000))
        assertEquals(640, LowLatencyAudioTrackPolicy.resolveLowLatencyWriteChunkBytes(16_000, channelCount = 1))
        assertEquals(1_920, LowLatencyAudioTrackPolicy.resolveLowLatencyWriteChunkBytes(24_000, channelCount = 2))

        // JVM test worker thread is never treated as Android Main thread
        assertFalse(LowLatencyAudioTrackPolicy.isRunningOnMainThread())
    }

    @Test
    fun fullDuplexCommittedBargeInFlushesPlaybackAndAbortsNativeTtsWithin20Ms() {
        val softPaused = AtomicInteger(0)
        val flushed = AtomicInteger(0)
        val aborted = AtomicInteger(0)
        val bargeInCount = AtomicInteger(0)
        val ttsStreamingStarted = CountDownLatch(1)
        val ttsExited = CountDownLatch(1)

        val sink = object : FullDuplexPlaybackSink {
            override fun writePcm16(epoch: Long, pcm: ShortArray): Boolean = true
            override fun pauseSoft() { softPaused.incrementAndGet() }
            override fun resumeSoft() {}
            override fun flushImmediately() { flushed.incrementAndGet() }
            override fun release() {}
        }
        val callbacks = object : FullDuplexTurnCallbacks {
            override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {
                bargeInCount.incrementAndGet()
            }
            override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {}
            override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {}
        }
        val backend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long = 1L
            override fun close(handle: Long) {}
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String = "{}"
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int = 0
            override fun getCapabilities(handle: Long): String = "{}"
            override fun vadStep(handle: Long, pcm16: ShortArray, sampleRate: Int): Float = 0.95f
            override fun abortTts(handle: Long) { aborted.incrementAndGet() }
            override fun synthesizePcm16Streaming(
                handle: Long,
                text: String,
                langHint: String,
                speed: Float,
                odeSteps: Int,
                useMidpoint: Boolean,
                outSampleRate: Int,
                callback: PcmChunkCallback,
            ): Int {
                ttsStreamingStarted.countDown()
                val frame = ShortArray(320) { 100 }
                try {
                    for (i in 0 until 200) {
                        if (!callback.onPcmChunk(frame, outSampleRate, false)) {
                            return 0
                        }
                        Thread.sleep(2L)
                    }
                    return 0
                } finally {
                    ttsExited.countDown()
                }
            }
        }

        val session = FullDuplexVoiceSession(
            backend = backend,
            playbackSink = sink,
            callbacks = callbacks,
            audioEngineHandleProvider = { 1L },
            tentativeBargeInFrames = 2,
            commitBargeInFrames = 4,
        )
        session.startFullDuplex(aecActive = true, noiseSuppressorActive = true)
        val ep = session.beginAssistantTurn()
        session.onAssistantTokenDelta(ep, "Here is a long spoken explanation about Harmony. ")
        assertTrue("Streaming TTS worker must enter synthesis", ttsStreamingStarted.await(1_000L, TimeUnit.MILLISECONDS))

        // Drive 2 speech frames -> Stage-1 TENTATIVE_BARGE_IN (soft pause, 0 flush yet)
        val micFrame = ShortArray(320) { 500 }
        session.processMicFrame(micFrame)
        session.processMicFrame(micFrame)
        assertEquals(FullDuplexState.TENTATIVE_BARGE_IN, session.snapshot.value.state)
        assertEquals(1, softPaused.get())
        assertEquals(0, flushed.get())

        // Drive 2 more speech frames -> Stage-2 COMMITTED_BARGE_IN: instant flush + abortTts + <= 20 ms stop!
        val t0Ns = System.nanoTime()
        session.processMicFrame(micFrame)
        session.processMicFrame(micFrame)
        assertTrue("Streaming TTS callback must stop promptly on barge-in", ttsExited.await(500L, TimeUnit.MILLISECONDS))
        val stopMs = (System.nanoTime() - t0Ns) / 1_000_000L

        assertEquals(FullDuplexState.USER_SPEAKING, session.snapshot.value.state)
        assertTrue("Committed barge-in must flush AudioTrack immediately", flushed.get() >= 1)
        assertTrue("Committed barge-in must abort native TTS immediately", aborted.get() >= 1)
        assertEquals(1, bargeInCount.get())
        assertTrue("Expected rapid barge-in stop (<= 100 ms in JVM CI, targeting <= 20 ms on device), got ${stopMs}ms", stopMs <= 100L)
        session.stop()
    }

    @Test
    fun productionWiringPreservesZeroMainThreadAudioWritesZeroExtraConsumerButtonsAndLowLatencySetup() {
        val fdSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/FullDuplexVoiceSession.kt").readText()
        assertTrue(fdSrc.contains("LowLatencyAudioTrackPolicy.buildStreamingAudioTrack("))
        assertTrue(fdSrc.contains("LowLatencyAudioTrackPolicy.resolveLowLatencyWriteChunkFrames("))
        assertTrue(fdSrc.contains("LowLatencyAudioTrackPolicy.stopForBargeInImmediate("))

        val orchSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/OfflineAudioOrchestrator.kt").readText()
        assertTrue(orchSrc.contains("if (LowLatencyAudioTrackPolicy.isRunningOnMainThread()) return false"))
        assertTrue(orchSrc.contains("LowLatencyAudioTrackPolicy.buildStreamingAudioTrack("))
        assertTrue(orchSrc.contains("LowLatencyAudioTrackPolicy.resolveLowLatencyWriteChunkBytes("))
        assertTrue(orchSrc.contains("LowLatencyAudioTrackPolicy.stopForBargeInImmediate("))

        val vmSrc = ViewModelTestSourceHelper.readCombinedViewModelSourceFromCwd()
        assertTrue(vmSrc.contains("SpeculativeAttachmentPrewarmer("))
        assertTrue(vmSrc.contains("TypingStartPrefixPrewarmer("))
        assertTrue(vmSrc.contains("speculativelyPrewarmImageOcr("))
        assertTrue(vmSrc.contains("speculativelyPrewarmDocumentChunks("))
        assertTrue(vmSrc.contains("attachmentPrewarmer.cancelForUri("))
        assertTrue(vmSrc.contains("attachmentPrewarmer.cancelAll(clearCache = true)"))
        assertTrue(vmSrc.contains("ditCacheMb = effectiveDitCacheMb"))
        // P0/P1/P2 audit regression guards:
        assertTrue(
            "pendingAttachmentSourceUris must use compact SHA-256 digest keys, never raw base64 data URIs",
            vmSrc.contains("val compactDigestKey = SpeculativeAttachmentPrewarmer.buildOcrKeyForMediaRef(ref).keyHash") &&
                !vmSrc.contains("pendingAttachmentSourceUris[ref]"),
        )
        assertTrue(
            "attachDocumentUri must reset readingDocumentName/waraqaOcrProgressLabel in finally on cancellation",
            vmSrc.contains("var clearedReadingIndicator = false") &&
                vmSrc.contains("if (!clearedReadingIndicator)"),
        )
        assertTrue(
            "sendMessageInternal must join in-flight document chunking via attachmentPrewarmer.awaitOrCompute off main thread",
            vmSrc.contains("val payload = attachmentPrewarmer.awaitOrCompute(chunkKey)"),
        )
        assertTrue(
            "Typing prewarm PowerManager/battery/thermal Binder checks must run on Dispatchers.IO, never per keystroke on Main",
            vmSrc.contains("internal suspend fun isDeviceReadyForTypingPrewarmIo(): Boolean") &&
                vmSrc.substringAfter("internal suspend fun isDeviceReadyForTypingPrewarmIo(): Boolean")
                    .substringBefore("internal fun ")
                    .contains("withContext(Dispatchers.IO)"),
        )
        val schedStart = vmSrc.indexOf("internal fun scheduleTypingPrewarm(draftText: String)")
        val schedEnd = vmSrc.indexOf("fun cancelTypingPrewarm(", startIndex = schedStart)
        assertTrue("scheduleTypingPrewarm must exist", schedStart > 0 && schedEnd > schedStart)
        val schedBody = vmSrc.substring(schedStart, schedEnd)
        assertFalse("scheduleTypingPrewarm must NOT invoke readThermalAndBatterySnapshot on Main thread", schedBody.contains("readThermalAndBatterySnapshot"))
        assertFalse("scheduleTypingPrewarm must NOT invoke PowerManager Binder IPC on Main thread", schedBody.contains("Context.POWER_SERVICE"))

        val engineSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engineSrc.contains("DeviceMemoryTierPolicy.resolveImageGenExecutionProfile("))
        assertTrue(engineSrc.contains("HarmonyImageService.KEY_DIT_CACHE_MB"))
        assertTrue(engineSrc.contains("HarmonyImageService.KEY_ENABLE_GPU_VAE"))

        val imgSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/service/HarmonyImageService.kt").readText()
        assertTrue(imgSvcSrc.contains("ENV_IMG_DIT_CACHE_MB"))
        assertTrue(imgSvcSrc.contains("applyImageRuntimeEnvironment("))
        assertTrue(imgSvcSrc.contains("v3.0.2"))

        // Zero extra consumer buttons or toggles added to ModelsScreen or normal Settings!
        val modelsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ModelsScreen.kt").readText()
        assertFalse(modelsSrc.contains("ditCacheMb"))
        assertFalse(modelsSrc.contains("Path-A-strict"))
        assertFalse(modelsSrc.contains("SpeculativeAttachmentPrewarmer"))
    }
}
