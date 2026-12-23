// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.Bundle
import android.os.PowerManager
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseMachine
import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.LeaseRequirement
import com.harmony.qwen4.engine.LlmRole
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.StageDirective
import com.harmony.qwen4.ui.ArtifactExtractor
import com.harmony.qwen4.ui.HtmlArtifactImageBinder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HardwareLeaseSchedulerUnitTest {

    private class FakeLeaseExecutor(
        var thermalSnapshot: ThermalAndBatterySnapshot = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = 0.25f,
            batteryPercent = 85,
            isCharging = false,
        ),
        var memAvailMb: Long = 7_500L,
        override val defersSuspendAndMemCheckToService: Boolean = false,
        var onSuspend: () -> Unit = {},
        var onResume: () -> Unit = {},
        var llmHandler: (AgentStage.LlmStage, PipelineBlackboard) -> String = { stage, _ ->
            if (stage.requiresVision) {
                """{"safety_ok":true,"anatomy_ok":true,"identity_match":1.0,"prompt_match":0.95}"""
            } else {
                ""
            }
        },
        var imageHandler: (List<ImageRenderJob>, PipelineBlackboard) -> List<ImageRenderSlotResult> = { jobs, _ ->
            jobs.map { j ->
                ImageRenderSlotResult(
                    slotId = j.slotId,
                    success = true,
                    outPngPath = "/tmp/${j.slotId}.png",
                    savedMediaRef = "${j.slotId}.png",
                    pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3, 4),
                )
            }
        },
        var throwOnImage: Boolean = false,
    ) : HardwareLeaseExecutor {
        val suspendIncognitoFlags = mutableListOf<Boolean>()
        val resumeIncognitoFlags = mutableListOf<Boolean>()
        val awaitedWorkerSuffixes = mutableListOf<String>()
        val imageBatchSizes = mutableListOf<Int>()
        val cancelledRunIds = mutableListOf<Long>()
        val deletedMediaRefs = mutableListOf<String>()

        override fun readThermalAndBattery(): ThermalAndBatterySnapshot = thermalSnapshot
        override fun readMemAvailableMb(): Long = memAvailMb

        override suspend fun suspendEngine(isIncognito: Boolean): Boolean {
            suspendIncognitoFlags += isIncognito
            onSuspend()
            return true
        }

        override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean {
            awaitedWorkerSuffixes += workerProcessSuffix
            return true
        }

        override suspend fun resumeEngine(isIncognito: Boolean): Boolean {
            resumeIncognitoFlags += isIncognito
            onResume()
            return true
        }

        override fun deleteMediaRef(mediaRef: String) {
            deletedMediaRefs += mediaRef
        }

        override suspend fun runLlmStage(
            stage: AgentStage.LlmStage,
            messages: List<WireChatMessage>,
            blackboard: PipelineBlackboard,
        ): String = llmHandler(stage, blackboard)

        override suspend fun runEphemeralImageBatch(
            jobs: List<ImageRenderJob>,
            blackboard: PipelineBlackboard,
            onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
        ): List<ImageRenderSlotResult> {
            imageBatchSizes += jobs.size
            if (throwOnImage) throw IllegalStateException("Simulated :image binderDied crash")
            onSlotProgress(0, 1, 4, null, 0, 0)
            onSlotProgress(0, 4, 4, null, 0, 0)
            return imageHandler(jobs, blackboard)
        }

        override fun cancelActiveNativeWork(runId: Long) {
            cancelledRunIds += runId
        }
    }

    @Test
    fun sevenStateLeaseMachineEnforcesDeterministicCycleAndRejectsInvalidJumps() {
        val m = HardwareLeaseMachine()
        assertEquals(HardwareLeaseState.IDLE, m.state)
        // Cannot jump directly from IDLE -> RUNNING_EPHEMERAL or SUSPENDING!
        assertFalse(m.transitionTo(HardwareLeaseState.RUNNING_EPHEMERAL))
        assertFalse(m.transitionTo(HardwareLeaseState.SUSPENDING))

        assertTrue(m.transitionTo(HardwareLeaseState.RUNNING_STAGE))
        assertTrue(m.transitionTo(HardwareLeaseState.SUSPENDING))
        assertTrue(m.transitionTo(HardwareLeaseState.VERIFYING_MEM_AVAIL))
        assertTrue(m.transitionTo(HardwareLeaseState.RUNNING_EPHEMERAL))
        assertTrue(m.transitionTo(HardwareLeaseState.AWAITING_PID_DEATH))
        assertTrue(m.transitionTo(HardwareLeaseState.RESUMING))
        assertTrue(m.transitionTo(HardwareLeaseState.RUNNING_STAGE))
        assertTrue(m.transitionTo(HardwareLeaseState.IDLE))
    }

    @Test
    fun createToVitAnatomyCriticTriggersSurgicalEditAndEnforcesMaxOneRetry() = runBlocking {
        var criticCalls = 0
        val exec = FakeLeaseExecutor(
            llmHandler = { stage, _ ->
                when (stage.stageId) {
                    "prompt_architect" -> """```json {"tool":"generate_image","prompt":"Portrait of a barista pouring Arabic coffee, crisp 5-finger hands","aspect_ratio":"3:4"} ```"""
                    "vit_anatomy_critic" -> {
                        criticCalls++
                        """{"safety_ok":true,"anatomy_ok":false,"identity_match":1.0,"prompt_match":0.90,"fix_mode":"edit","defect_summary":"6 fingers on right hand","retry_prompt":"Fix the right hand to have exactly five natural fingers holding the coffee pot"}"""
                    }
                    "vit_safety_final" -> {
                        criticCalls++
                        // Even if final critic still complains, MAX_AUTO_RETRIES=1 prevents infinite retries!
                        """{"safety_ok":true,"anatomy_ok":false,"identity_match":1.0,"prompt_match":0.60,"fix_mode":"edit","defect_summary":"minor cuff wrinkle","retry_prompt":"Fix cuff"}"""
                    }
                    else -> ""
                }
            },
        )
        val scheduler = HardwareLeaseScheduler(exec)
        val bb = PipelineBlackboard(
            runId = scheduler.nextRunId(),
            userPrompt = "Draw a barista pouring Arabic coffee",
            isIncognito = false,
            isArabicUi = false,
        )
        val stages = ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = true)
        val res = scheduler.run(stages, bb)

        assertTrue(res.success)
        assertEquals(1, bb.retriesUsed)
        assertEquals(2, criticCalls)
        assertTrue("Expected surgical edit stage inserted", "self_heal_surgical_edit" in res.executedStageIds)
        assertFalse("Regen stage should NOT run when fix_mode=edit", "self_heal_regen" in res.executedStageIds)
        assertTrue("Final safety pass must execute after self-heal", "vit_safety_final" in res.executedStageIds)
        assertEquals(2, exec.suspendIncognitoFlags.size)
        assertEquals(2, exec.resumeIncognitoFlags.size)
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)
    }

    @Test
    fun createToVitIdentityDriftTriggersRegenAndRespectsHardRetryCap() = runBlocking {
        val exec = FakeLeaseExecutor(
            llmHandler = { stage, _ ->
                when (stage.stageId) {
                    "vit_anatomy_critic" ->
                        """{"safety_ok":true,"anatomy_ok":true,"identity_match":0.52,"prompt_match":0.85,"fix_mode":"regen","defect_summary":"Facial bone structure drifted from reference photo","retry_prompt":"Preserve exact facial features of the reference person while changing jacket to navy wool coat"}"""
                    "vit_safety_final" ->
                        """{"safety_ok":true,"anatomy_ok":true,"identity_match":0.91,"prompt_match":0.92,"fix_mode":"regen","defect_summary":"","retry_prompt":""}"""
                    else -> ""
                }
            },
        )
        val scheduler = HardwareLeaseScheduler(exec)
        val bb = PipelineBlackboard(
            runId = scheduler.nextRunId(),
            userPrompt = "Change my jacket to a navy wool coat",
            isIncognito = false,
            isArabicUi = false,
            isPhotoEdit = true,
            referenceImagePath = "/tmp/user_portrait.jpg",
        )
        val stages = ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false)
        val res = scheduler.run(stages, bb)

        assertTrue(res.success)
        assertEquals(1, bb.retriesUsed)
        assertTrue("Expected full regen stage inserted for identity drift", "self_heal_regen" in res.executedStageIds)
        assertFalse("Surgical edit should NOT run when fix_mode=regen", "self_heal_surgical_edit" in res.executedStageIds)
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)
    }

    @Test
    fun researchToIllustratedHtmlArtifactBatchesTwoImagesInSingleLeaseAndInlinesWhatsAppDataUris() = runBlocking {
        val tinyPng1 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 11, 22, 33, 44)
        val tinyPng2 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 55, 66, 77, 88)
        val exec = FakeLeaseExecutor(
            llmHandler = { stage, _ ->
                when (stage.stageId) {
                    "artifact_planner" -> "1. Riyadh Diriyah heritage architecture\n2. Saudi coffee tradition"
                    "artifact_html_drafter" -> """
                        ```html
                        <!DOCTYPE html><html><head><title>Riyadh Guide</title></head><body>
                        <h1>Diriyah Heritage</h1>
                        <img data-harmony-slot="slot_1" alt="Diriyah mud-brick architecture at sunset">
                        <img data-harmony-slot="slot_2" alt="Traditional Saudi dallah coffee pot">
                        </body></html>
                        ```
                        ```json
                        {"image_slots":[
                          {"slot_id":"slot_1","prompt":"Diriyah mud-brick heritage skyline at golden sunset","aspect_ratio":"16:9"},
                          {"slot_id":"slot_2","prompt":"Traditional Saudi brass dallah and finjan coffee cup","aspect_ratio":"1:1"}
                        ]}
                        ```
                    """.trimIndent()
                    "artifact_vit_safety" -> """{"safety_ok":true,"anatomy_ok":true,"identity_match":1.0,"prompt_match":0.95}"""
                    else -> ""
                }
            },
            imageHandler = { jobs, _ ->
                jobs.mapIndexed { idx, j ->
                    ImageRenderSlotResult(
                        slotId = j.slotId,
                        success = true,
                        savedMediaRef = "${j.slotId}.png",
                        pngBytes = if (idx == 0) tinyPng1 else tinyPng2,
                    )
                }
            },
        )

        val scheduler = HardwareLeaseScheduler(exec)
        val bb = PipelineBlackboard(
            runId = scheduler.nextRunId(),
            userPrompt = "Research Diriyah Riyadh heritage and build an illustrated HTML guide",
            isIncognito = false,
            isArabicUi = false,
        )
        val stages = SerialAgentRunner.buildIllustratedArtifactPipeline(
            searchQueries = {
                listOf(
                    WebSource(1, "Diriyah Gate", "https://example.org/diriyah", "example.org", "Historic Najdi architecture."),
                )
            },
        )
        val res = scheduler.run(stages, bb)

        assertTrue(res.success)
        // Both slots MUST execute in ONE batched `:image` lease (1 suspend + 1 resume total!)
        assertEquals(listOf(2), exec.imageBatchSizes)
        assertEquals(1, exec.suspendIncognitoFlags.size)
        assertEquals(1, exec.resumeIncognitoFlags.size)

        // Verify inlined data:image/png;base64 URIs & zero CSP changes needed + clean WhatsApp export spec
        assertTrue(bb.finalHtmlWithInlineImages.contains("data:image/png;base64,"))
        assertTrue(ArtifactExtractor.STRICT_OFFLINE_CSP.contains("img-src data: blob:;"))
        val extracted = ArtifactExtractor.extractFromMarkdown(bb.finalReplyContent)
        assertNotNull("Final illustrated reply must parse cleanly as a clickable HTML Artifact", extracted)
        val shareSpec = ArtifactExtractor.buildShareSpec(extracted!!)
        assertEquals("text/html", shareSpec.mimeType)
        assertFalse(shareSpec.includeInlineExtraText)
        assertTrue(shareSpec.content.contains("data:image/png;base64,"))
    }

    @Test
    fun interStageThermalSheddingSkipsOptionalRetryOnModerateAndDefersEphemeralOnSevere() = runBlocking {
        // Case 1: MODERATE thermal flips after initial render -> optionalSkippable surgical edit is skipped!
        val execModerate = FakeLeaseExecutor()
        execModerate.llmHandler = { stage, _ ->
            when (stage.stageId) {
                "vit_anatomy_critic" -> {
                    execModerate.thermalSnapshot = execModerate.thermalSnapshot.copy(
                        thermalStatus = PowerManager.THERMAL_STATUS_MODERATE,
                        thermalHeadroom30s = 0.88f,
                    )
                    """{"safety_ok":true,"anatomy_ok":false,"prompt_match":0.60,"fix_mode":"edit","defect_summary":"hand blur","retry_prompt":"Refine hand"}"""
                }
                "vit_safety_final" ->
                    """{"safety_ok":true,"anatomy_ok":true,"identity_match":1.0,"prompt_match":0.95}"""
                else -> ""
            }
        }
        val schedulerMod = HardwareLeaseScheduler(execModerate)
        val bbMod = PipelineBlackboard(schedulerMod.nextRunId(), "Draw portrait", isIncognito = false, isArabicUi = false)
        val modRes = schedulerMod.run(
            ImageOrchestrator.buildImageStudioPipeline(
                includePromptDrafting = false,
                // Even if critic proposes a retry, scheduler's inter-stage ThermalGuard sheds optionalSkippable stage!
                readThermalPolicy = { com.harmony.qwen4.data.ThermalRetryPolicy.ALLOW_RENDER_WITH_ONE_RETRY },
            ),
            bbMod,
        )
        assertTrue(modRes.success)
        assertTrue("Optional retry stage must be skipped on MODERATE thermal", "self_heal_surgical_edit" in modRes.skippedStageIds)
        assertEquals(1, execModerate.imageBatchSizes.size)

        // Case 2: SEVERE thermal defers new EXCLUSIVE_EPHEMERAL stage immediately!
        val execSevere = FakeLeaseExecutor(
            thermalSnapshot = ThermalAndBatterySnapshot(
                thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
                thermalHeadroom30s = 1.05f,
                batteryPercent = 70,
                isCharging = false,
            ),
        )
        val schedulerSev = HardwareLeaseScheduler(execSevere)
        val bbSev = PipelineBlackboard(schedulerSev.nextRunId(), "Draw desert skyline", isIncognito = false, isArabicUi = false)
        val sevRes = schedulerSev.run(ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false), bbSev)
        assertFalse(sevRes.success)
        assertTrue(sevRes.deferredThermal)
        assertEquals(ImageGenPhase.DEFERRED_THERMAL, sevRes.abortedPhase)
        assertTrue(execSevere.imageBatchSizes.isEmpty())
        assertEquals(HardwareLeaseState.IDLE, schedulerSev.leaseMachine.state)
    }

    @Test
    fun ephemeralCrashRecoversLeaseAwaitsPidDeathAndResumesEngine() = runBlocking {
        val exec = FakeLeaseExecutor(throwOnImage = true)
        val scheduler = HardwareLeaseScheduler(exec)
        val bb = PipelineBlackboard(scheduler.nextRunId(), "Draw mountains", isIncognito = false, isArabicUi = false)
        val res = scheduler.run(ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false), bb)

        assertFalse(res.success)
        assertTrue(res.errorMessage.contains("binderDied"))
        assertEquals(1, exec.suspendIncognitoFlags.size)
        assertEquals(listOf(":image"), exec.awaitedWorkerSuffixes)
        assertEquals(1, exec.resumeIncognitoFlags.size)
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)
    }

    @Test
    fun cancelAtAnyStageHaltsPipelineCleanlyAndReturnsToIdle() = runBlocking {
        lateinit var scheduler: HardwareLeaseScheduler
        val exec = FakeLeaseExecutor()
        exec.llmHandler = { stage, bb ->
            if (stage.stageId == "team_planner") {
                scheduler.cancelRun(bb.runId)
                "Plan complete before cancel"
            } else {
                "Should never execute after cancel"
            }
        }
        scheduler = HardwareLeaseScheduler(exec)
        val bb = PipelineBlackboard(scheduler.nextRunId(), "Design a distributed cache", isIncognito = false, isArabicUi = false)
        val stages = SerialAgentRunner.buildSerialTeamPipeline()
        val res = scheduler.run(stages, bb)

        assertTrue(res.cancelled)
        assertFalse(res.success)
        assertEquals(listOf("team_planner"), res.executedStageIds)
        assertEquals(listOf(bb.runId), exec.cancelledRunIds)
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)
    }

    @Test
    fun incognitoZeroDiskSuspendPassesEmptyStatePathAndClearsOrphans() = runBlocking {
        val tmpCache = Files.createTempDirectory("harmony_incog_suspend_test").toFile()
        try {
            // Pure path resolver contract: Incognito MUST pass "" (0 B UFS flash written!), Normal passes handoff_suspend.q4state
            assertEquals("", HarmonyEngineService.resolveSuspendStatePath(tmpCache, isIncognito = true))
            assertTrue(
                HarmonyEngineService.resolveSuspendStatePath(tmpCache, isIncognito = false)
                    .endsWith(HarmonyEngineService.SUSPEND_STATE_FILENAME),
            )

            // Orphan cleanup removes stale suspend state files
            File(tmpCache, HarmonyEngineService.SUSPEND_STATE_FILENAME).writeBytes(byteArrayOf(1, 2, 3))
            File(tmpCache, "${HarmonyEngineService.SUSPEND_STATE_FILENAME}.tmp.123").writeBytes(byteArrayOf(4, 5))
            assertEquals(2, HarmonyEngineService.clearOrphanedSuspendState(tmpCache))
            assertEquals(0, tmpCache.listFiles()?.size ?: 0)

            // Scheduler propagates isIncognito=true through suspendEngine & resumeEngine
            val exec = FakeLeaseExecutor()
            val scheduler = HardwareLeaseScheduler(exec)
            val bb = PipelineBlackboard(scheduler.nextRunId(), "Draw sunset", isIncognito = true, isArabicUi = false)
            val res = scheduler.run(ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false), bb)
            assertTrue(res.success)
            assertEquals(listOf(true), exec.suspendIncognitoFlags)
            assertEquals(listOf(true), exec.resumeIncognitoFlags)
        } finally {
            tmpCache.deleteRecursively()
        }
    }

    @Test
    fun extensibleNativeStageLeaseClassificationAndHtmlBinderFallback() {
        val heavyAudio = AgentStage.ExtensibleNativeStage(
            stageId = "neural_tts",
            stepTitleEn = "Synthesizing audio…",
            stepTitleAr = "جاري توليد الصوت…",
            serviceClassName = "com.harmony.qwen4.service.HarmonyAudioService",
            workerProcessSuffix = ":audio",
            msgRunWhat = 1,
            msgCancelWhat = 2,
            requiresVtcm = true,
            requiredMemMb = 2_048L,
            buildArgs = { Bundle() },
            onResult = { _, _ -> StageDirective.Continue },
        )
        assertEquals(LeaseRequirement.EXCLUSIVE_EPHEMERAL, heavyAudio.leaseReq)

        val lightCpu = AgentStage.ExtensibleNativeStage(
            stageId = "light_helper",
            stepTitleEn = "Processing…",
            stepTitleAr = "جاري المعالجة…",
            serviceClassName = "com.harmony.qwen4.service.LightHelperService",
            workerProcessSuffix = ":helper",
            msgRunWhat = 1,
            msgCancelWhat = 2,
            requiresVtcm = false,
            requiresVulkan = false,
            requiredMemMb = 256L,
            buildArgs = { Bundle() },
            onResult = { _, _ -> StageDirective.Continue },
        )
        assertEquals(LeaseRequirement.NONE, lightCpu.leaseReq)

        // HtmlArtifactImageBinder replaces oversized (>450 KiB) or missing slots with clean CSS fallback
        val html = """<img data-harmony-slot="ok" alt="Good"><img data-harmony-slot="big" alt="Too Large">"""
        val res = HtmlArtifactImageBinder.inlineSlots(
            html = html,
            slotPngBytes = mapOf(
                "ok" to byteArrayOf(1, 2, 3, 4),
                "big" to ByteArray(HtmlArtifactImageBinder.MAX_INLINE_BYTES_PER_SLOT + 1),
            ),
        )
        assertEquals(1, res.inlinedCount)
        assertEquals(1, res.fallbackCount)
        assertTrue(res.html.contains("data:image/png;base64,"))
        assertTrue(res.html.contains("Too Large"))
    }

    @Test
    fun serviceDelegatingExecutorDoesNotAbortOnLowPreSuspendMemAvailable() = runBlocking {
        // Real 12 GB / 16 GB phone state while Qwen4 (~10 GB) is still resident in `:engine`:
        // MemAvailable is only 1,800 MiB BEFORE HarmonyEngineService suspends `:engine`!
        val serviceExec = FakeLeaseExecutor(
            memAvailMb = 1_800L,
            defersSuspendAndMemCheckToService = true,
            llmHandler = { _, _ -> """{"safety_ok":true,"anatomy_ok":true,"identity_match":1.0,"prompt_match":0.95}""" },
        )
        val scheduler = HardwareLeaseScheduler(serviceExec)
        val bb = PipelineBlackboard(scheduler.nextRunId(), "Draw Riyadh skyline", isIncognito = false, isArabicUi = false)
        val res = scheduler.run(ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false), bb)

        assertTrue("Service-delegating executor must reach runEphemeralImageBatch instead of pre-suspend abort", res.success)
        assertEquals(listOf(1), serviceExec.imageBatchSizes)
        assertEquals(HardwareLeaseState.IDLE, scheduler.leaseMachine.state)

        // Contrast: non-delegating executor with post-suspend MemAvailable = 1,800 MiB MUST still fail closed!
        val directExec = FakeLeaseExecutor(
            memAvailMb = 1_800L,
            defersSuspendAndMemCheckToService = false,
        )
        val directScheduler = HardwareLeaseScheduler(directExec)
        val directBb = PipelineBlackboard(directScheduler.nextRunId(), "Draw Riyadh skyline", isIncognito = false, isArabicUi = false)
        val directRes = directScheduler.run(ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false), directBb)
        assertFalse("Post-suspend low MemAvailable must still abort safely", directRes.success)
        assertTrue(directExec.imageBatchSizes.isEmpty())
        assertEquals(1, directExec.resumeIncognitoFlags.size)

        // Verify live Android executor delegates suspend & post-suspend mem check to HarmonyEngineService
        val vmFile = listOf(
            File("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt"),
            File("app/src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt"),
        ).first { it.exists() }
        assertTrue(vmFile.readText().contains("override val defersSuspendAndMemCheckToService: Boolean = true"))
    }

    @Test
    fun blockUnsafeAndSelfHealCleanupLeaveZeroOrphanedPngFilesOnDisk() = runBlocking {
        val tmpDir = Files.createTempDirectory("harmony_block_unsafe_cleanup").toFile()
        try {
            // Case A: Initial render blocked by 27L ViT safety critic -> 0 PNG files left on disk!
            val blockedFile = File(tmpDir, "blocked_initial.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val execA = FakeLeaseExecutor(
                llmHandler = { _, _ ->
                    """{"safety_ok":false,"anatomy_ok":true,"identity_match":1.0,"prompt_match":0.9,"defect_summary":"Unsafe output blocked"}"""
                },
                imageHandler = { jobs, _ ->
                    jobs.map { j ->
                        ImageRenderSlotResult(
                            slotId = j.slotId,
                            success = true,
                            outPngPath = blockedFile.absolutePath,
                            savedMediaRef = "blocked_ref_1.png",
                            pngBytes = byteArrayOf(1, 2, 3, 4),
                        )
                    }
                },
            )
            val schedA = HardwareLeaseScheduler(execA)
            val bbA = PipelineBlackboard(schedA.nextRunId(), "Test safety block", isIncognito = false, isArabicUi = false)
            val resA = schedA.run(ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false), bbA)

            assertFalse(resA.success)
            assertEquals(ImageGenPhase.BLOCKED_SAFETY, resA.abortedPhase)
            assertTrue(bbA.generatedImageRefs.isEmpty())
            assertFalse("Blocked PNG file MUST be deleted from disk", blockedFile.exists())
            assertTrue("Blocked mediaRef MUST be passed to deleteMediaRef", "blocked_ref_1.png" in execA.deletedMediaRefs)

            // Case B: Self-heal surgical edit produces draft2 which fails vit_safety_final -> BOTH draft1 & draft2 deleted!
            val draft1 = File(tmpDir, "draft1.png").apply { writeBytes(byteArrayOf(10, 20)) }
            val draft2 = File(tmpDir, "draft2.png").apply { writeBytes(byteArrayOf(30, 40)) }
            var renderCountB = 0
            val execB = FakeLeaseExecutor(
                llmHandler = { stage, _ ->
                    when (stage.stageId) {
                        "vit_anatomy_critic" ->
                            """{"safety_ok":true,"anatomy_ok":false,"prompt_match":0.8,"fix_mode":"edit","defect_summary":"6 fingers","retry_prompt":"Fix right hand to 5 natural fingers"}"""
                        "vit_safety_final" ->
                            """{"safety_ok":false,"anatomy_ok":true,"prompt_match":0.8,"defect_summary":"Final safety block"}"""
                        else -> ""
                    }
                },
                imageHandler = { jobs, _ ->
                    renderCountB++
                    val f = if (renderCountB == 1) draft1 else draft2
                    val ref = if (renderCountB == 1) "draft1_ref.png" else "draft2_ref.png"
                    jobs.map { j -> ImageRenderSlotResult(j.slotId, success = true, outPngPath = f.absolutePath, savedMediaRef = ref) }
                },
            )
            val schedB = HardwareLeaseScheduler(execB)
            val bbB = PipelineBlackboard(schedB.nextRunId(), "Test dual draft block", isIncognito = true, isArabicUi = false)
            val resB = schedB.run(ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false), bbB)

            assertFalse(resB.success)
            assertEquals(ImageGenPhase.BLOCKED_SAFETY, resB.abortedPhase)
            assertFalse("Initial draft1 MUST be deleted on final BlockUnsafe", draft1.exists())
            assertFalse("Edited draft2 MUST be deleted on final BlockUnsafe", draft2.exists())
            assertTrue("draft1_ref.png" in execB.deletedMediaRefs)
            assertTrue("draft2_ref.png" in execB.deletedMediaRefs)
            assertEquals("Zero PNG files should remain after BlockUnsafe", 0, tmpDir.listFiles()?.size ?: 0)

            // Case C: Self-heal surgical edit SUCCEEDS -> superseded old draft deleted, final accepted PNG kept!
            val oldDraft = File(tmpDir, "old_draft.png").apply { writeBytes(byteArrayOf(50, 60)) }
            val goodFinal = File(tmpDir, "good_final.png").apply { writeBytes(byteArrayOf(70, 80)) }
            var renderCountC = 0
            val execC = FakeLeaseExecutor(
                llmHandler = { stage, _ ->
                    when (stage.stageId) {
                        "vit_anatomy_critic" ->
                            """{"safety_ok":true,"anatomy_ok":false,"prompt_match":0.8,"fix_mode":"edit","defect_summary":"6 fingers","retry_prompt":"Fix right hand to 5 natural fingers"}"""
                        "vit_safety_final" ->
                            """{"safety_ok":true,"anatomy_ok":true,"prompt_match":0.95}"""
                        else -> ""
                    }
                },
                imageHandler = { jobs, _ ->
                    renderCountC++
                    val f = if (renderCountC == 1) oldDraft else goodFinal
                    val ref = if (renderCountC == 1) "old_draft_ref.png" else "good_final_ref.png"
                    jobs.map { j -> ImageRenderSlotResult(j.slotId, success = true, outPngPath = f.absolutePath, savedMediaRef = ref) }
                },
            )
            val schedC = HardwareLeaseScheduler(execC)
            val bbC = PipelineBlackboard(schedC.nextRunId(), "Test self-heal draft cleanup", isIncognito = false, isArabicUi = false)
            val resC = schedC.run(ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false), bbC)

            assertTrue(resC.success)
            assertFalse("Superseded old draft must be deleted on success", oldDraft.exists())
            assertTrue("Accepted final PNG must remain on disk", goodFinal.exists())
            assertTrue("old_draft_ref.png" in execC.deletedMediaRefs)
            assertFalse("good_final_ref.png" in execC.deletedMediaRefs)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun networkCpuLowMemSuspendTransitionsCleanlyToLlmAndEphemeralWithoutDoubleSuspend() = runBlocking {
        var mem = 800L
        val exec = FakeLeaseExecutor(
            memAvailMb = 800L,
            onSuspend = { mem = 8_000L },
            onResume = { mem = 800L },
            llmHandler = { _, _ -> "synthesized" },
        )
        val dynamicExec = object : HardwareLeaseExecutor by exec {
            override fun readMemAvailableMb(): Long = mem
        }
        val scheduler = HardwareLeaseScheduler(dynamicExec)
        val bb = PipelineBlackboard(scheduler.nextRunId(), "Low-mem web + LLM + image test", isIncognito = false, isArabicUi = false)
        val stages = listOf(
            AgentStage.NetworkCpuStage(
                stageId = "web_low_mem_1",
                stepTitleEn = "Fetching page 1…",
                stepTitleAr = "جاري الجلب 1…",
                suspendEngineIfLowMemMb = 2_048L,
                execute = { _, _ -> StageDirective.Continue },
            ),
            AgentStage.LlmStage(
                stageId = "llm_after_web",
                stepTitleEn = "Summarizing…",
                stepTitleAr = "جاري التلخيص…",
                role = LlmRole.BUILDER,
                buildMessages = { emptyList() },
                onComplete = { _, _ -> StageDirective.Continue },
            ),
            AgentStage.NetworkCpuStage(
                stageId = "web_low_mem_2",
                stepTitleEn = "Fetching page 2…",
                stepTitleAr = "جاري الجلب 2…",
                suspendEngineIfLowMemMb = 2_048L,
                execute = { _, _ -> StageDirective.Continue },
            ),
            AgentStage.ImageT2iStage(
                stageId = "img_after_suspended_web",
                stepTitleEn = "Rendering…",
                stepTitleAr = "جاري الإنشاء…",
                slotsProvider = { listOf(ImageRenderJob(slotId = "slot_1", prompt = "Sunset")) },
            ),
        )

        val res = scheduler.run(stages, bb)
        assertTrue(res.success)
        assertEquals(listOf("web_low_mem_1", "llm_after_web", "web_low_mem_2", "img_after_suspended_web"), res.executedStageIds)
        // Must suspend ONCE for web_low_mem_1 and ONCE for web_low_mem_2 (NO duplicate suspend entering img_after_suspended_web!)
        assertEquals("Expected exactly 2 suspends (no double suspend before ImageT2iStage)", 2, exec.suspendIncognitoFlags.size)
        assertEquals("Expected exactly 2 resumes (before llm_after_web and after img_after_suspended_web)", 2, exec.resumeIncognitoFlags.size)
        assertEquals(
            listOf(
                HardwareLeaseState.IDLE,
                HardwareLeaseState.RUNNING_STAGE,
                HardwareLeaseState.SUSPENDING,
                HardwareLeaseState.RUNNING_STAGE,
                HardwareLeaseState.RESUMING,
                HardwareLeaseState.RUNNING_STAGE,
                HardwareLeaseState.SUSPENDING,
                HardwareLeaseState.RUNNING_STAGE,
                HardwareLeaseState.VERIFYING_MEM_AVAIL,
                HardwareLeaseState.RUNNING_EPHEMERAL,
                HardwareLeaseState.AWAITING_PID_DEATH,
                HardwareLeaseState.RESUMING,
                HardwareLeaseState.RUNNING_STAGE,
                HardwareLeaseState.IDLE,
            ),
            res.leaseHistory,
        )
    }
}
