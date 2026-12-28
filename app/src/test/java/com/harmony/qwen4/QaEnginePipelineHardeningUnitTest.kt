// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.agent.AgentPriority
import com.harmony.qwen4.agent.Qwen4PriorityArbiter
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.AndroidFullDuplexAudioDriver
import com.harmony.qwen4.data.BoundedEpochPcmQueue
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.EarnedRecoveryThermalGate
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.ThermalGateSample
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.ui.HarmonyViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class QaEnginePipelineHardeningUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. Qwen4PriorityArbiter: cancellation never deadlocks or double-releases ----

    @Test
    fun qwen4PriorityArbiterCancelledWaiterDoesNotDoubleReleaseSlotOrLeakForegroundCount() = runBlocking {
        val arbiter = Qwen4PriorityArbiter()
        val holderEntered = CompletableDeferred<Unit>()
        val releaseHolder = CompletableDeferred<Unit>()
        val activeHolders = AtomicInteger(0)
        val overlapDetected = AtomicBoolean(false)

        val holderJob = launch(Dispatchers.Default) {
            arbiter.withSlot(AgentPriority.P2_BACKGROUND) {
                if (activeHolders.incrementAndGet() > 1) overlapDetected.set(true)
                holderEntered.complete(Unit)
                releaseHolder.await()
                activeHolders.decrementAndGet()
            }
        }
        holderEntered.await()

        // Launch a P0 waiter and a P1 waiter behind the active holder
        val cancelledWaiter = launch(Dispatchers.Default) {
            arbiter.withSlot(AgentPriority.P0_FOREGROUND) {
                if (activeHolders.incrementAndGet() > 1) overlapDetected.set(true)
                activeHolders.decrementAndGet()
            }
        }
        // Wait briefly for P0 waiter to register on queue
        withTimeout(2_000L) {
            while (!arbiter.isForegroundPreempting) delay(2L)
        }

        val secondWaiterRan = CompletableDeferred<Boolean>()
        val secondWaiter = launch(Dispatchers.Default) {
            arbiter.withSlot(AgentPriority.P1_INTERACTIVE_CUA) {
                if (activeHolders.incrementAndGet() > 1) overlapDetected.set(true)
                secondWaiterRan.complete(releaseHolder.isCompleted)
                activeHolders.decrementAndGet()
            }
        }
        delay(20L)

        // Cancel the queued P0 waiter while holder still holds the slot!
        cancelledWaiter.cancelAndJoin()
        assertFalse(
            "Cancelling P0 waiter must decrement foregroundWaiters back to 0",
            arbiter.isForegroundPreempting,
        )
        // Crucial S3-3 invariant: cancelling waiter MUST NOT double-release and wake secondWaiter early!
        delay(30L)
        assertFalse(
            "Second waiter must NOT enter slot while original holder still owns it",
            secondWaiterRan.isCompleted,
        )

        // Now release holder -> second waiter acquires cleanly
        releaseHolder.complete(Unit)
        holderJob.join()
        val sawHolderReleasedFirst = withTimeout(2_000L) { secondWaiterRan.await() }
        secondWaiter.join()

        assertTrue("Second waiter must only run after original holder releases", sawHolderReleasedFirst)
        assertFalse("Mutual exclusion must never be violated", overlapDetected.get())
        assertEquals(0, activeHolders.get())
        assertFalse(arbiter.isForegroundPreempting)
    }

    @Test
    fun qwen4PriorityArbiterCancelledHolderStillReleasesSlotViaNonCancellable() = runBlocking {
        val arbiter = Qwen4PriorityArbiter()
        val holderEntered = CompletableDeferred<Unit>()

        val holderJob = launch(Dispatchers.Default) {
            arbiter.withSlot(AgentPriority.P0_FOREGROUND) {
                holderEntered.complete(Unit)
                delay(60_000L) // cancelled while holding slot
            }
        }
        holderEntered.await()

        val waiterDeferred = async(Dispatchers.Default) {
            arbiter.withSlot(AgentPriority.P2_BACKGROUND) { header -> "acquired:$header" }
        }
        delay(20L)

        // Cancel the active holder — NonCancellable finally must transfer the slot cleanly!
        holderJob.cancelAndJoin()

        val result = withTimeout(2_000L) { waiterDeferred.await() }
        assertEquals("acquired:${AgentPriority.P2_BACKGROUND.headerValue}", result)
        assertFalse(arbiter.isForegroundPreempting)

        // Subsequent acquisition succeeds with zero deadlock
        val followUp = withTimeout(2_000L) {
            arbiter.withSlot(AgentPriority.P1_INTERACTIVE_CUA) { "ok" }
        }
        assertEquals("ok", followUp)
    }

    @Test
    fun qwen4PriorityArbiterConcurrentCancelDuringHandoffNeverDeadlocks() = runBlocking {
        val arbiter = Qwen4PriorityArbiter()
        repeat(40) { iter ->
            val gate = CompletableDeferred<Unit>()
            val entered = CompletableDeferred<Unit>()
            val holder = launch(Dispatchers.Default) {
                arbiter.withSlot(AgentPriority.P2_BACKGROUND) {
                    entered.complete(Unit)
                    gate.await()
                }
            }
            entered.await()

            val doomed = launch(Dispatchers.Default) {
                arbiter.withSlot(AgentPriority.P0_FOREGROUND) {
                    delay(1L)
                }
            }
            val survivor = async(Dispatchers.Default) {
                arbiter.withSlot(AgentPriority.P1_INTERACTIVE_CUA) { "survived_$iter" }
            }

            // Race release and cancellation concurrently
            gate.complete(Unit)
            doomed.cancel()
            holder.join()
            doomed.join()

            val res = withTimeout(3_000L) { survivor.await() }
            assertEquals("survived_$iter", res)
        }
        assertFalse(arbiter.isForegroundPreempting)
    }

    // ---- 2. EarnedRecoveryThermalGate: Float.NaN headroom fallback ----

    @Test
    fun earnedRecoveryThermalGateTreatsNanHeadroomAsSensorUnavailableAndFallsBackToThermalStatusAndBatteryTemp() {
        var nowMs = 10_000L
        val gate = EarnedRecoveryThermalGate(clockMs = { nowMs })

        // Cold device with unsupported/rate-limited headroom (Float.NaN) + NONE -> ALLOWED!
        val coldNone = gate.evaluate(
            ThermalGateSample(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                headroom30s = Float.NaN,
                sampledAtMs = nowMs,
            ),
            nowMs = nowMs,
        )
        assertTrue("Cold device with NaN headroom must NOT lock out image generation", coldNone.allowHeavyStage)
        assertFalse(gate.isBlocked)

        // Cold device with LIGHT thermal status + Float.NaN -> ALLOWED!
        nowMs += 500L
        val coldLight = gate.evaluate(
            ThermalGateSample(
                thermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
                headroom30s = Float.NaN,
                sampledAtMs = nowMs,
            ),
            nowMs = nowMs,
        )
        assertTrue("LIGHT status with NaN headroom must still allow heavy stage", coldLight.allowHeavyStage)

        // Elevated battery temp (>= 43C) even with NONE + NaN -> BLOCKS!
        nowMs += 500L
        val hotBattery = gate.evaluate(
            ThermalGateSample(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                headroom30s = Float.NaN,
                sampledAtMs = nowMs,
                batteryTempC = 43.5f,
            ),
            nowMs = nowMs,
        )
        assertFalse("High battery temperature must block under NaN fallback", hotBattery.allowHeavyStage)
        assertEquals("thermal_pressure", hotBattery.blockedReason)
        assertTrue(gate.isBlocked)

        // Battery temp in deadband (41.5C > 40C reopen) -> stays in hysteresis_deadband
        nowMs += 1_000L
        val batDeadband = gate.evaluate(
            ThermalGateSample(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                headroom30s = Float.NaN,
                sampledAtMs = nowMs,
                batteryTempC = 41.5f,
            ),
            nowMs = nowMs,
        )
        assertFalse(batDeadband.allowHeavyStage)
        assertEquals("hysteresis_deadband", batDeadband.blockedReason)

        // Sustained cool (< MODERATE & batteryTemp <= 40C) for 5 s with NaN headroom -> REOPENS!
        repeat(6) { step ->
            nowMs += 1_000L
            val dec = gate.evaluate(
                ThermalGateSample(
                    thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                    headroom30s = Float.NaN,
                    sampledAtMs = nowMs,
                    batteryTempC = 38.0f,
                ),
                nowMs = nowMs,
            )
            if (step < 5) {
                assertFalse(dec.allowHeavyStage)
                assertEquals("earned_recovery_pending", dec.blockedReason)
            } else {
                assertTrue("Sustained cool under NaN fallback must earn reopen after 5 s", dec.allowHeavyStage)
                assertFalse(gate.isBlocked)
            }
        }

        // MODERATE status + NaN -> BLOCKS immediately!
        nowMs += 500L
        val warmMod = gate.evaluate(
            ThermalGateSample(
                thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
                headroom30s = Float.NaN,
                sampledAtMs = nowMs,
            ),
            nowMs = nowMs,
        )
        assertFalse(warmMod.allowHeavyStage)
        assertEquals("thermal_pressure", warmMod.blockedReason)

        // Negative / Infinite headroom remains malformed -> BLOCKS immediately!
        val gateMalformed = EarnedRecoveryThermalGate(clockMs = { nowMs })
        assertFalse(
            gateMalformed.evaluate(
                ThermalGateSample(PowerManager.THERMAL_STATUS_NONE, Float.POSITIVE_INFINITY, nowMs),
                nowMs = nowMs,
            ).allowHeavyStage,
        )
    }

    @Test
    fun hardwareLeaseSchedulerAllowsImageStageOnColdDeviceWhenHeadroomIsNanAndDefersOnModerateNan() = runBlocking {
        fun buildScheduler(status: Int): Pair<HardwareLeaseScheduler, AtomicInteger> {
            val imageCalls = AtomicInteger(0)
            val exec = object : HardwareLeaseExecutor {
                override fun readThermalAndBattery() = ThermalAndBatterySnapshot(
                    thermalStatus = status,
                    thermalHeadroom30s = Float.NaN,
                    batteryPercent = 85,
                    isCharging = false,
                )
                override fun readMemAvailableMb(): Long = 7_500L
                override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
                override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
                override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
                override suspend fun runLlmStage(
                    stage: AgentStage.LlmStage,
                    messages: List<WireChatMessage>,
                    blackboard: PipelineBlackboard,
                ): String = """{"safety_ok":true,"anatomy_ok":true,"identity_match":1.0,"prompt_match":0.95}"""

                override suspend fun runEphemeralImageBatch(
                    jobs: List<ImageRenderJob>,
                    blackboard: PipelineBlackboard,
                    onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
                ): List<ImageRenderSlotResult> {
                    imageCalls.incrementAndGet()
                    return jobs.map { j ->
                        ImageRenderSlotResult(
                            slotId = j.slotId,
                            success = true,
                            savedMediaRef = "${j.slotId}.png",
                            pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                        )
                    }
                }
            }
            return HardwareLeaseScheduler(exec) to imageCalls
        }

        // Cold device (THERMAL_STATUS_NONE + Float.NaN headroom) MUST succeed!
        val (coldSched, coldCalls) = buildScheduler(PowerManager.THERMAL_STATUS_NONE)
        val coldRes = coldSched.run(
            ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false),
            PipelineBlackboard(coldSched.nextRunId(), "Draw a desert sunset", false, false),
        )
        assertTrue("Cold device with NaN headroom must run image pipeline", coldRes.success)
        assertEquals(1, coldCalls.get())
        assertEquals(HardwareLeaseState.IDLE, coldSched.leaseMachine.state)

        // Warm device (THERMAL_STATUS_MODERATE + Float.NaN headroom) MUST defer thermally!
        val (warmSched, warmCalls) = buildScheduler(PowerManager.THERMAL_STATUS_MODERATE)
        val warmRes = warmSched.run(
            ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false),
            PipelineBlackboard(warmSched.nextRunId(), "Draw a desert sunset", false, false),
        )
        assertFalse(warmRes.success)
        assertTrue(warmRes.deferredThermal)
        assertEquals(ImageGenPhase.DEFERRED_THERMAL, warmRes.abortedPhase)
        assertEquals(0, warmCalls.get())
    }

    // ---- 3. McpToolBridge: JSON-string-aware balanced-brace <tool_call> scanner ----

    @Test
    fun mcpToolBridgeParsesToolCallsContainingNestedClosingTagInsideStringArguments() {
        val nestedPayload = """
            Let me write that example file for you.
            <tool_call>{"id":"tc_nested","name":"mcp__pc__write_file","arguments":{"path":"docs/example.md","content":"Use <tool_call>{\"name\":\"ping\",\"arguments\":{}}</tool_call> to test quotes \\\"and\\\" braces }"}}</tool_call>
            Done queuing write.
        """.trimIndent()

        val parsed = McpToolBridge.parseToolCalls(nestedPayload)
        assertEquals(1, parsed.size)
        assertEquals("tc_nested", parsed[0].id)
        assertEquals("mcp__pc__write_file", parsed[0].rawName)
        assertEquals("docs/example.md", parsed[0].arguments.getString("path"))
        assertTrue(parsed[0].arguments.getString("content").contains("}</tool_call>"))
        assertTrue(parsed[0].arguments.getString("content").contains("""\"and\""""))

        val stripped = McpToolBridge.stripInlineToolCallTags(nestedPayload)
        assertFalse("No dangling </tool_call> fragments may remain", stripped.contains("</tool_call>"))
        assertFalse("No dangling JSON tail may remain", stripped.contains("to test quotes"))
        assertTrue(stripped.contains("Let me write that example file for you."))
        assertTrue(stripped.contains("Done queuing write."))
    }

    @Test
    fun mcpToolBridgeParsesMultipleCallsEscapedBackslashesAndRecoversPastMalformedTag() {
        val multi = """
            <tool_call>not-valid-json
            <tool_call>{"name":"mcp__pc__echo","arguments":{"raw":"trailing backslash \\\" and }</tool_call> still inside string \\"}}</tool_call>
            Middle prose
            <TOOL_CALL>
              {"name": "mcp__pc__stat", "arguments": {"nested": {"a": [1, 2, 3]}, "note": "end}</tool_call>"}}
            </TOOL_CALL>
        """.trimIndent()

        val parsed = McpToolBridge.parseToolCalls(multi)
        assertEquals(2, parsed.size)
        assertEquals("mcp__pc__echo", parsed[0].rawName)
        assertTrue(parsed[0].arguments.getString("raw").contains("}</tool_call>"))
        assertTrue(parsed[0].arguments.getString("raw").endsWith("\\"))
        assertEquals("mcp__pc__stat", parsed[1].rawName)
        assertEquals("end}</tool_call>", parsed[1].arguments.getString("note"))
        assertEquals(3, parsed[1].arguments.getJSONObject("nested").getJSONArray("a").length())
    }

    // ---- 4. FullDuplexVoiceSession: bounded blocking playback queue + epoch enforcement ----

    @Test
    fun fullDuplexPlaybackQueueHas256CapacityAppliesBackpressureAndHonorsEpochAndFlush() {
        assertEquals(256, AndroidFullDuplexAudioDriver.PLAYBACK_QUEUE_CAPACITY)

        // Part A: Burst of 128 chunks (> old 32 cap) succeeds with zero drops
        val largeQueue = BoundedEpochPcmQueue(capacity = AndroidFullDuplexAudioDriver.PLAYBACK_QUEUE_CAPACITY)
        val running = AtomicBoolean(true)
        repeat(128) { idx ->
            assertTrue(
                "Chunk $idx must fit cleanly in 256-chunk queue",
                largeQueue.offerBlocking(epoch = 1L, pcm = shortArrayOf(idx.toShort()), isRunning = { running.get() }),
            )
        }
        assertEquals(128, largeQueue.size)

        // Stale epoch (< current active epoch 1) MUST be rejected!
        assertFalse(
            "Stale epoch write must be rejected",
            largeQueue.offerBlocking(epoch = 0L, pcm = shortArrayOf(99), isRunning = { running.get() }),
        )
        // Advancing to epoch 2 invalidates previously queued epoch-1 chunks
        assertTrue(largeQueue.offerBlocking(epoch = 2L, pcm = shortArrayOf(77), isRunning = { running.get() }))
        val oldItem = largeQueue.poll(50L)
        assertNotNull(oldItem)
        assertFalse("Old epoch-1 chunk must fail isChunkCurrent after epoch 2 arrived", largeQueue.isChunkCurrent(oldItem!!))
        assertFalse("Epoch 1 write after epoch 2 must be rejected", largeQueue.offerBlocking(1L, shortArrayOf(1)) { true })

        // Part B: Bounded blocking backpressure wakes and succeeds once consumer drains a slot
        val tinyQueue = BoundedEpochPcmQueue(capacity = 2, maxOfferWaitMs = 1_500L, offerSliceMs = 10L)
        assertTrue(tinyQueue.offerBlocking(1L, shortArrayOf(1)) { running.get() })
        assertTrue(tinyQueue.offerBlocking(1L, shortArrayOf(2)) { running.get() })

        val producerStarted = CountDownLatch(1)
        val producerAccepted = AtomicBoolean(false)
        val producer = Thread {
            producerStarted.countDown()
            val ok = tinyQueue.offerBlocking(1L, shortArrayOf(3)) { running.get() }
            producerAccepted.set(ok)
        }.apply { start() }

        assertTrue(producerStarted.await(500, TimeUnit.MILLISECONDS))
        Thread.sleep(40L) // producer is blocked waiting for queue space instead of dropping chunk 3
        assertFalse(producerAccepted.get())

        val drained = tinyQueue.poll(100L)
        assertNotNull(drained)
        assertEquals(1.toShort(), drained!!.pcm[0])
        producer.join(1_500L)
        assertTrue("Producer must unblock and enqueue chunk 3 once space frees", producerAccepted.get())

        // Part C: flush() immediately aborts a blocked producer without waiting full timeout
        // (`tinyQueue` is currently full at capacity=2 with chunks [2, 3]).
        assertEquals(2, tinyQueue.size)
        val flushProducerStarted = CountDownLatch(1)
        val flushProducerDone = CountDownLatch(1)
        val flushProducerResult = AtomicBoolean(true)
        val flushProducer = Thread {
            flushProducerStarted.countDown()
            val ok = tinyQueue.offerBlocking(1L, shortArrayOf(5)) { running.get() }
            flushProducerResult.set(ok)
            flushProducerDone.countDown()
        }.apply { start() }

        assertTrue(flushProducerStarted.await(2, TimeUnit.SECONDS))
        Thread.sleep(50L)
        tinyQueue.flush()
        assertTrue("Flush must unblock waiting producer promptly", flushProducerDone.await(500, TimeUnit.MILLISECONDS))
        assertFalse("Flushed in-flight write must return false", flushProducerResult.get())
        flushProducer.join(500L)
    }

    // ---- 5. ChatHistoryStore FTS4 detection & compile_options probing ----

    @Test
    fun chatHistoryStoreCompileOptionsAndSqliteMasterFtsDetectionWorkCleanly() {
        // Stock Android framework SQLite compile options (FTS3/FTS4 only, no ENABLE_FTS5)
        val stockAndroidOptions = listOf(
            "COMPILER=clang-17.0.2",
            "ENABLE_FTS3",
            "ENABLE_FTS3_PARENTHESIS",
            "ENABLE_FTS4",
            "THREADSAFE=1",
        )
        assertFalse(ChatHistoryStore.hasFts5CompileOption(stockAndroidOptions))
        assertTrue(ChatHistoryStore.hasFts5CompileOption(stockAndroidOptions + "ENABLE_FTS5"))
        assertTrue(ChatHistoryStore.hasFts5CompileOption(listOf("SQLITE_ENABLE_FTS5")))

        // sqlite_master SQL detection for launch #2+ onOpen(db)
        assertEquals(
            ChatHistoryStore.MEM_FTS_4,
            ChatHistoryStore.detectFtsModeFromTableSql(
                "CREATE VIRTUAL TABLE memories_fts USING fts4(mem_id, category, normalized_text, notindexed=mem_id, notindexed=category, tokenize=unicode61)",
            ),
        )
        assertEquals(
            ChatHistoryStore.MEM_FTS_5,
            ChatHistoryStore.detectFtsModeFromTableSql(
                "CREATE VIRTUAL TABLE memories_fts USING fts5(mem_id UNINDEXED, category UNINDEXED, normalized_text, tokenize='unicode61 remove_diacritics 2')",
            ),
        )
        assertEquals(
            ChatHistoryStore.MEM_FTS_NONE,
            ChatHistoryStore.detectFtsModeFromTableSql("CREATE TABLE memories (id TEXT PRIMARY KEY)"),
        )
        assertEquals(ChatHistoryStore.MEM_FTS_NONE, ChatHistoryStore.detectFtsModeFromTableSql(null))

        // bm25() failure classifier
        assertTrue(ChatHistoryStore.isBm25UnsupportedError(RuntimeException("no such function: bm25")))
        assertTrue(ChatHistoryStore.isBm25UnsupportedError(RuntimeException("unable to use function bm25 in the requested context")))
        assertFalse(ChatHistoryStore.isBm25UnsupportedError(RuntimeException("database is locked")))

        // Source-level verification of single PRAGMA probe, onOpen inspection, and external-content unicode61 on messages_fts FTS4
        val storeSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/ChatHistoryStore.kt").readText()
        assertTrue(storeSrc.contains("PRAGMA compile_options"))
        assertTrue(storeSrc.contains("override fun onOpen(db: SQLiteDatabase)"))
        assertTrue(storeSrc.contains("FROM sqlite_master"))
        assertTrue(storeSrc.contains("""messages_fts USING fts4(content=\"messages\", content, tokenize=unicode61)"""))
    }

    // ---- 6. MCP harmony_generate_image forwarding + wiring invariants ----

    @Test
    fun mcpHarmonyGenerateImageForwardsAspectRatioAndQualityMode() {
        val installedBoth = setOf(
            ImageModelCatalog.MING_IMAGE_02_PACK.id,
            ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id,
        )
        val studioSpec = HarmonyViewModel.resolveMcpImageGenerationSpec(
            rawPrompt = "A quiet desert observatory at dusk",
            aspectRatio = "16:9",
            qualityMode = "studio_max",
            installedPackIds = installedBoth,
            defaultSelectedPackId = ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id,
        )
        assertEquals("16:9", studioSpec.aspectRatio)
        assertEquals("studio_max", studioSpec.qualityMode)
        assertEquals(ImageModelCatalog.MING_IMAGE_02_PACK.id, studioSpec.preferredPackId)
        assertEquals(12, studioSpec.stepsOverride)
        assertEquals(true, studioSpec.enablePromptEnhance)

        val fastSpec = HarmonyViewModel.resolveMcpImageGenerationSpec(
            rawPrompt = "A minimal Arabic calligraphy poster",
            aspectRatio = "9:16",
            qualityMode = "fast",
            installedPackIds = setOf(ImageModelCatalog.MING_IMAGE_02_PACK.id),
            defaultSelectedPackId = ImageModelCatalog.MING_IMAGE_02_PACK.id,
        )
        assertEquals("9:16", fastSpec.aspectRatio)
        assertEquals("fast", fastSpec.qualityMode)
        assertEquals(ImageModelCatalog.MING_IMAGE_02_PACK.id, fastSpec.preferredPackId)
        assertEquals(8, fastSpec.stepsOverride)
        assertEquals(false, fastSpec.enablePromptEnhance)

        // Fallback to prompt-detected aspect ratio when explicit aspectRatio is omitted
        val inferredAspect = HarmonyViewModel.resolveMcpImageGenerationSpec(
            rawPrompt = "Draw a vertical phone wallpaper of Riyadh",
            aspectRatio = null,
            qualityMode = null,
            installedPackIds = setOf(ImageModelCatalog.MING_IMAGE_02_PACK.id),
            defaultSelectedPackId = ImageModelCatalog.MING_IMAGE_02_PACK.id,
        )
        assertEquals("9:16", inferredAspect.aspectRatio)
    }

    @Test
    fun criticalEngineOcrVoiceAndViewModelGuardsAreWired() {
        // S4-2: HarmonyEngineService image-handoff finally wrapped in NonCancellable
        val engineSvcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engineSvcSrc.contains("withContext(NonCancellable)"))
        assertTrue(engineSvcSrc.contains("catch (ce: CancellationException)"))

        // S4-5: DocumentReader duplicates PFD before PdfRenderer/PdfRendererPreV & Waraqa OCR
        val docReaderSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/DocumentReader.kt").readText()
        assertTrue(docReaderSrc.contains("pfd.dup().use { renderFd ->"))
        assertTrue(docReaderSrc.contains("pfd.dup().use { ocrFd ->"))

        // S3-11: FullDuplexVoiceSession joins threads before release and checks null AudioTrack
        val voiceSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/FullDuplexVoiceSession.kt").readText()
        assertTrue(voiceSrc.contains("cap.join(THREAD_JOIN_TIMEOUT_MS)"))
        assertTrue(voiceSrc.contains("play.join(THREAD_JOIN_TIMEOUT_MS)"))
        assertTrue(voiceSrc.contains("if (playbackTrack == null)"))

        // S4-4 / PRIV-02 / S2-6 / UI-S4: HarmonyViewModel guards
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val runLlmSection = vmSrc.substringAfter("override suspend fun runLlmStage(")
            .substringBefore("override suspend fun runEphemeralImageBatch(")
        assertTrue(runLlmSection.contains("ThinkingMode.FAST.wireEffort"))
        assertTrue(runLlmSection.contains("is ChatStreamEvent.Error"))
        assertFalse(runLlmSection.contains("reasoningEffort = \"low\""))

        val clearAllSection = vmSrc.substringAfter("fun clearAllLocalChatsAndMedia()")
            .substringBefore("fun setMemoryEnabled(")
        assertTrue(clearAllSection.contains("agentDb.purgeAllPersistedState()"))
        assertTrue(clearAllSection.contains("flagStoreFile.delete()"))
        assertTrue(clearAllSection.contains("mcpAuditLogger.auditFile.delete()"))

        val loadEarlierSection = vmSrc.substringAfter("fun loadEarlierMessages()")
            .substringBefore("fun togglePinConversation(")
        assertTrue(loadEarlierSection.contains("isLoadingEarlierMessages.compareAndSet(false, true)"))
        assertTrue(loadEarlierSection.contains("distinctBy { it.id }"))

        val selectConvSection = vmSrc.substringAfter("fun selectConversation(")
            .substringBefore("fun loadEarlierMessages()")
        assertTrue(selectConvSection.contains("selectConversationJob?.cancel()"))
        assertTrue(selectConvSection.contains("pendingSelectConversationId != convId"))
        assertTrue(selectConvSection.contains("activeArtifact = null"))
        assertTrue(selectConvSection.contains("pendingAttachments = emptyList()"))

        val toggleIncogSection = vmSrc.substringAfter("fun toggleIncognitoChat()")
            .substringBefore("fun newChat()")
        assertTrue(toggleIncogSection.contains("activeArtifact = null"))
        assertTrue(toggleIncogSection.contains("agentMode = AgentMode.OFF"))
        assertTrue(toggleIncogSection.contains("singleLinkUrlToRead = null"))
    }

    // ---- 7. #26 Emulator Live QA Fixes: Incognito Web Block, Doc Preservation, Stale Banners, MIME Routing, Audio UX ----

    @Test
    fun incognitoHardBlocksOutboundWebResearchModesAndArmingGuardsAreWired() {
        // Effective agent mode helper blocks WEB_SEARCH and DEEP_RESEARCH in Temporary Chat
        assertEquals(
            AgentMode.OFF,
            HarmonyViewModel.resolveEffectiveAgentMode(AgentMode.WEB_SEARCH, isIncognito = true, voiceMode = false),
        )
        assertEquals(
            AgentMode.OFF,
            HarmonyViewModel.resolveEffectiveAgentMode(AgentMode.DEEP_RESEARCH, isIncognito = true, voiceMode = false),
        )
        // Offline SERIAL_TEAM remains allowed (with allowTeamWeb forced false at runtime)
        assertEquals(
            AgentMode.SERIAL_TEAM,
            HarmonyViewModel.resolveEffectiveAgentMode(AgentMode.SERIAL_TEAM, isIncognito = true, voiceMode = false),
        )
        // Non-incognito modes pass through cleanly unless voiceMode is active
        assertEquals(
            AgentMode.WEB_SEARCH,
            HarmonyViewModel.resolveEffectiveAgentMode(AgentMode.WEB_SEARCH, isIncognito = false, voiceMode = false),
        )
        assertEquals(
            AgentMode.DEEP_RESEARCH,
            HarmonyViewModel.resolveEffectiveAgentMode(AgentMode.DEEP_RESEARCH, isIncognito = false, voiceMode = false),
        )
        assertEquals(
            AgentMode.OFF,
            HarmonyViewModel.resolveEffectiveAgentMode(AgentMode.WEB_SEARCH, isIncognito = false, voiceMode = true),
        )

        // Source-level verification of Incognito web-research guards in HarmonyViewModel.kt
        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val setAgentSection = vmSrc.substringAfter("fun setAgentMode(").substringBefore("fun setCustomSearchEndpoint(")
        assertTrue(
            "setAgentMode must block arming WEB_SEARCH/DEEP_RESEARCH while in Incognito",
            setAgentSection.contains("cur.isIncognito") && setAgentSection.contains("Web search is disabled in Temporary Chat"),
        )
        val genSection = vmSrc.substringAfter("private fun launchAssistantGeneration(")
            .substringBefore("fun abortGeneration(")
        assertTrue(genSection.contains("val allowOutboundWeb = !voiceMode && !isIncognitoTurn"))
        assertTrue(
            "Serial team web grounding must be forced false in Incognito",
            genSection.contains("val allowTeamWeb = !isIncognitoTurn && state.webResearchConsentAccepted && state.serialTeamWebEnabled"),
        )
    }

    @Test
    fun attachedLocalDocumentContextIsPreservedUnderArmedAgentModesAndSkipsGenericWebSearch() {
        // Generic local document prompts with WEB_SEARCH armed skip DuckDuckGo
        assertTrue(
            HarmonyViewModel.shouldSkipWebSearchForAttachedDocuments(
                agentMode = AgentMode.WEB_SEARCH,
                hasAttachedDocuments = true,
                rawUserPrompt = HarmonyViewModel.DEFAULT_DOC_PROMPT,
            ),
        )
        assertTrue(
            HarmonyViewModel.shouldSkipWebSearchForAttachedDocuments(
                agentMode = AgentMode.WEB_SEARCH,
                hasAttachedDocuments = true,
                rawUserPrompt = HarmonyViewModel.QUICK_DOC_SUMMARIZE_PROMPT,
            ),
        )
        assertTrue(
            HarmonyViewModel.shouldSkipWebSearchForAttachedDocuments(
                agentMode = AgentMode.WEB_SEARCH,
                hasAttachedDocuments = true,
                rawUserPrompt = "Summarize this document please.",
            ),
        )
        // Explicit web-requiring prompts (or no attached docs) still run web search
        assertFalse(
            HarmonyViewModel.shouldSkipWebSearchForAttachedDocuments(
                agentMode = AgentMode.WEB_SEARCH,
                hasAttachedDocuments = true,
                rawUserPrompt = "Compare these Q3 numbers against latest 2026 Saudi GDP forecast",
            ),
        )
        assertFalse(
            HarmonyViewModel.shouldSkipWebSearchForAttachedDocuments(
                agentMode = AgentMode.WEB_SEARCH,
                hasAttachedDocuments = false,
                rawUserPrompt = HarmonyViewModel.DEFAULT_DOC_PROMPT,
            ),
        )

        // Merging preserves <attached_file> and scanned page images when prepared.wireMessages replaces wire list
        val docBlock = """<attached_file name="report.pdf" type="PDF" pages="3">Revenue rose 18% YoY.</attached_file>"""
        val scannedImg = MediaAttachment(MediaAttachment.Kind.IMAGE, "report.pdf · p.1", listOf("data:image/jpeg;base64,AAAA"))
        val prepared = listOf(
            WireChatMessage(role = "system", content = "System agent directive"),
            WireChatMessage(role = "user", content = "User question:\nCompare revenue\n\nRetrieved Web Sources:\n[1] Market"),
        )
        val merged = HarmonyViewModel.mergeAttachedDocumentContextIntoWireMessages(
            preparedWireMessages = prepared,
            attachedDocContext = docBlock,
            userAttachments = listOf(scannedImg),
        )
        assertEquals(2, merged.size)
        assertTrue("Attached file block MUST survive agent wire replacement", merged[1].content.contains(docBlock))
        assertTrue("Web evidence MUST remain intact", merged[1].content.contains("Retrieved Web Sources:"))
        assertEquals(1, merged[1].attachments.size)
        assertEquals("report.pdf · p.1", merged[1].attachments[0].label)

        // Idempotent: merging again does not duplicate <attached_file>
        val mergedAgain = HarmonyViewModel.mergeAttachedDocumentContextIntoWireMessages(merged, docBlock)
        assertEquals(merged[1].content, mergedAgain[1].content)
    }

    @Test
    fun staleAttachmentErrorBannersClearOnSubsequentSuccessWhileKeepingEngineNotices() {
        assertEquals(
            "",
            HarmonyViewModel.resolveBannerAfterAttachmentSuccess("Could not read file: Unsupported binary file \"photo.png\""),
        )
        assertEquals(
            "",
            HarmonyViewModel.resolveBannerAfterAttachmentSuccess("Image error: decode failed"),
        )
        assertEquals(
            "",
            HarmonyViewModel.resolveBannerAfterAttachmentSuccess("Camera error: missing file"),
        )
        assertEquals(
            "",
            HarmonyViewModel.resolveBannerAfterAttachmentSuccess("Video error: codec unsupported"),
        )
        assertEquals(
            "Truncated at 2 MiB text limit.",
            HarmonyViewModel.resolveBannerAfterAttachmentSuccess(
                currentBanner = "Could not read file: unsupported format",
                warningNote = "Truncated at 2 MiB text limit.",
            ),
        )
        assertEquals(
            "Loading Qwen4 weights…",
            HarmonyViewModel.resolveBannerAfterAttachmentSuccess("Loading Qwen4 weights…"),
        )
    }

    @Test
    fun attachFileMimeAndExtensionClassifierRoutesImagesVideoAudioAndDocumentsCleanly() {
        // Images by MIME or extension
        assertEquals(HarmonyViewModel.AttachmentUriRoute.IMAGE, HarmonyViewModel.classifyAttachmentUriRoute("image/png", "doc_12"))
        assertEquals(HarmonyViewModel.AttachmentUriRoute.IMAGE, HarmonyViewModel.classifyAttachmentUriRoute("application/octet-stream", "receipt.HEIC"))
        assertEquals(HarmonyViewModel.AttachmentUriRoute.IMAGE, HarmonyViewModel.classifyAttachmentUriRoute("", "photo.webp"))

        // Videos by MIME or extension
        assertEquals(HarmonyViewModel.AttachmentUriRoute.VIDEO, HarmonyViewModel.classifyAttachmentUriRoute("video/mp4", "clip"))
        assertEquals(HarmonyViewModel.AttachmentUriRoute.VIDEO, HarmonyViewModel.classifyAttachmentUriRoute(null, "demo.mkv"))

        // Audio by MIME or extension
        assertEquals(HarmonyViewModel.AttachmentUriRoute.AUDIO, HarmonyViewModel.classifyAttachmentUriRoute("audio/wav", "note"))
        assertEquals(HarmonyViewModel.AttachmentUriRoute.AUDIO, HarmonyViewModel.classifyAttachmentUriRoute("audio/mpeg", "memo.mp3"))
        assertEquals(HarmonyViewModel.AttachmentUriRoute.AUDIO, HarmonyViewModel.classifyAttachmentUriRoute("", "voice.m4a"))
        assertEquals(HarmonyViewModel.AttachmentUriRoute.AUDIO, HarmonyViewModel.classifyAttachmentUriRoute("", "recording.opus"))

        // Documents remain on DocumentReader path
        assertEquals(HarmonyViewModel.AttachmentUriRoute.DOCUMENT, HarmonyViewModel.classifyAttachmentUriRoute("application/pdf", "contract.pdf"))
        assertEquals(HarmonyViewModel.AttachmentUriRoute.DOCUMENT, HarmonyViewModel.classifyAttachmentUriRoute("text/plain", "notes.md"))
        assertEquals(HarmonyViewModel.AttachmentUriRoute.DOCUMENT, HarmonyViewModel.classifyAttachmentUriRoute("", "sheet.xlsx"))
    }

    @Test
    fun voiceNoteFriendlyTranscriptionErrorAndAudioPackDownloadRefreshAreWired() {
        // Raw native snake_case errors map to friendly guidance
        val friendlyEn = HarmonyViewModel.formatFriendlyTranscriptionError("transcribe_failed", isArabic = false)
        assertFalse("Must never leak raw snake_case code", friendlyEn.contains("transcribe_failed"))
        assertTrue(friendlyEn.contains("16 kHz WAV"))
        assertTrue(friendlyEn.contains("Models & Storage"))

        val friendlyUnknownCode = HarmonyViewModel.formatFriendlyTranscriptionError("wav_decode_error", isArabic = false)
        assertFalse(friendlyUnknownCode.contains("wav_decode_error"))
        assertTrue(friendlyUnknownCode.contains("16 kHz WAV"))

        val friendlyAr = HarmonyViewModel.formatFriendlyTranscriptionError("transcribe_failed", isArabic = true)
        assertFalse(friendlyAr.contains("transcribe_failed"))
        assertTrue(friendlyAr.contains("WAV"))

        // Already-friendly messages pass through untouched
        val packMissing = "Download the optional Cohere Transcribe 2.0 Nano Voice Ears pack (280.6 MiB, Apache-2.0) to transcribe voice notes offline."
        assertEquals(packMissing, HarmonyViewModel.formatFriendlyTranscriptionError(packMissing, isArabic = false))

        // Audio pack filename detector + ViewModel refresh wiring
        assertTrue(HarmonyViewModel.isAudioPackFilename("audar_tts_v1_flash_neucodec_q8.q4aud"))
        assertTrue(HarmonyViewModel.isAudioPackFilename("cohere_transcribe_2_nano_q4q8.q4aud"))
        assertFalse(HarmonyViewModel.isAudioPackFilename("Qwen4-35B-A3B-Harmony-V6B_fitq_10g_ac.q4rm"))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        val refreshSection = vmSrc.substringAfter("fun refreshLocalModels()").substringBefore("private fun syncReflexEngineWithLocalFiles(")
        assertTrue(refreshSection.contains("offlineAudioOrchestrator.inspectPacks()"))
        assertTrue(refreshSection.contains("audioTtsPackInstalled"))
        assertTrue(refreshSection.contains("audioAsrPackInstalled"))

        val dlCompleteSection = vmSrc.substringAfter("private suspend fun onDownloadCompletedRefresh()")
            .substringBefore("fun isActiveNetworkMetered()")
        assertTrue(dlCompleteSection.contains("refreshAudioPacksStatus()"))
    }

    @Test
    fun hardwareLeaseSchedulerReportsStageTimeoutAsFailureNotUserCancellation() = runBlocking {
        val exec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery() = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                thermalHeadroom30s = 0.9f,
                batteryPercent = 90,
                isCharging = false,
            )
            override fun readMemAvailableMb(): Long = 8_000L
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun runLlmStage(
                stage: AgentStage.LlmStage,
                messages: List<WireChatMessage>,
                blackboard: PipelineBlackboard,
            ): String = "{}"

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> {
                delay(500L)
                return emptyList()
            }
        }
        val scheduler = HardwareLeaseScheduler(exec)
        val stage = AgentStage.ImageT2iStage(
            stageId = "render_timeout_test",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            requiredMemMb = 512L,
            timeoutMs = 50L,
            slotsProvider = {
                listOf(
                    ImageRenderJob(
                        slotId = "slot_1",
                        prompt = "a red apple",
                        aspectRatio = "1:1",
                        width = 512,
                        height = 512,
                        steps = 4,
                    ),
                )
            },
        )
        val res = scheduler.run(
            stages = listOf(stage),
            blackboard = PipelineBlackboard(scheduler.nextRunId(), "a red apple", false, false),
        )
        assertFalse("Timed-out image stage must not succeed", res.success)
        assertFalse("TimeoutCancellationException must NOT be misreported as user cancellation", res.cancelled)
        assertEquals(ImageGenPhase.FAILED, res.abortedPhase)
        assertTrue(
            "Error message must explain the timeout, got: ${res.errorMessage}",
            res.errorMessage.contains("timed out", ignoreCase = true),
        )
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)
    }

    @Test
    fun englishImagePromptsSkipArabicTypographyStagesAndRetryRoutesBackToImagePipeline() {
        assertFalse(
            "Pure English prompt must not schedule Arabic typography reference stages",
            HarmonyViewModel.shouldEnableArabicTypographyHarmonizer(
                settingEnabled = true,
                rawPrompt = "Generate an image of a red apple on a white wooden table",
            ),
        )
        assertTrue(
            "Prompt with Arabic text must keep Arabic typography harmonizer enabled",
            HarmonyViewModel.shouldEnableArabicTypographyHarmonizer(
                settingEnabled = true,
                rawPrompt = "Poster saying \"مرحبا بكم\" in gold calligraphy",
            ),
        )
        assertFalse(
            "Disabled setting must keep Arabic typography harmonizer off even with Arabic text",
            HarmonyViewModel.shouldEnableArabicTypographyHarmonizer(
                settingEnabled = false,
                rawPrompt = "Poster saying \"مرحبا بكم\"",
            ),
        )

        val englishStages = ImageOrchestrator.buildImageStudioPipeline(
            includePromptDrafting = false,
            enableArabicTypographyHarmonizer = false,
            renderArabicReferenceCard = { _, _, _, _ -> "/tmp/ref.png" },
        )
        assertFalse(englishStages.any { it.stageId == "arabic_ref_card_render" })
        assertFalse(englishStages.any { it.stageId == "arabic_f2_ocr_verify" })

        assertTrue(HarmonyViewModel.shouldRouteRegenerateToImagePipeline(targetHadImageState = true, detectedImageIntent = false))
        assertTrue(HarmonyViewModel.shouldRouteRegenerateToImagePipeline(targetHadImageState = false, detectedImageIntent = true))
        assertFalse(HarmonyViewModel.shouldRouteRegenerateToImagePipeline(targetHadImageState = false, detectedImageIntent = false))
    }
}
