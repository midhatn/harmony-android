// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.content.ComponentCallbacks2
import android.os.PowerManager
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.ElasticRegrowChurnGuard
import com.harmony.qwen4.engine.ElasticTrimLevel
import com.harmony.qwen4.engine.HardwareCompatibility
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.HardwareLeaseState
import com.harmony.qwen4.engine.HarmonyEngineService
import com.harmony.qwen4.engine.ImageCapabilityBlockReason
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.LeaseRequirement
import com.harmony.qwen4.engine.LiveMemorySnapshot
import com.harmony.qwen4.engine.LlmRole
import com.harmony.qwen4.engine.MemoryGuard
import com.harmony.qwen4.engine.MemoryPressureController
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.StageDirective
import com.harmony.qwen4.engine.VisionLeasePolicy
import com.harmony.qwen4.engine.VoiceLeasePolicy
import com.harmony.qwen4.engine.VoiceTurnPhase
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.AudioModelKind
import com.harmony.qwen4.service.HarmonyAudioBackend
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MemoryTierAndLeaseP03UnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class ControllableClock(var nowMs: Long = 10_000L) {
        val clockMs: () -> Long = { nowMs }
        val clockNs: () -> Long = { nowMs * 1_000_000L }
        fun advanceMs(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    private class TieredLeaseFakeExecutor(
        var memTotalMb: Long,
        var memAvailMb: Long,
        var swapTotalMb: Long = 4_096L,
        var swapFreeMb: Long = 3_072L,
        var lowMemoryFlag: Boolean = false,
        var onShrink: (String, Long) -> Unit = { _, _ -> },
        var onReclaim: (String) -> Unit = {},
        var onReleaseVoice: (String) -> Unit = {},
    ) : HardwareLeaseExecutor {
        val events = mutableListOf<String>()
        var suspendCalls = 0
        var resumeCalls = 0
        var imageBatchCalls = 0
        var shrinkCalls = 0
        var reclaimCalls = 0
        var voiceReleaseCalls = 0
        var llmCalls = 0

        override fun readThermalAndBattery(): ThermalAndBatterySnapshot = ThermalAndBatterySnapshot(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            thermalHeadroom30s = 0.20f,
            batteryPercent = 85,
            isCharging = false,
        )

        override fun readMemAvailableMb(): Long = memAvailMb
        override fun readTotalPhysicalRamMb(): Long = memTotalMb
        override fun readSwapInfoMb(): Pair<Long, Long> = swapTotalMb to swapFreeMb
        override fun readLowMemoryFlag(): Boolean = lowMemoryFlag

        override suspend fun shrinkEngineForLease(reason: String, targetReclaimMb: Long): Boolean {
            shrinkCalls++
            events += "shrink:$reason"
            onShrink(reason, targetReclaimMb)
            return true
        }

        override suspend fun reclaimEngineAfterLease(reason: String): Boolean {
            reclaimCalls++
            events += "reclaim:$reason"
            onReclaim(reason)
            return true
        }

        override suspend fun releaseVoiceWeightsForTurnTaking(reason: String) {
            voiceReleaseCalls++
            events += "release_voice:$reason"
            onReleaseVoice(reason)
        }

        override suspend fun suspendEngine(isIncognito: Boolean): Boolean {
            suspendCalls++
            events += "suspend"
            memAvailMb = maxOf(memAvailMb, 7_200L)
            return true
        }

        override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true

        override suspend fun resumeEngine(isIncognito: Boolean): Boolean {
            resumeCalls++
            events += "resume"
            return true
        }

        override suspend fun runLlmStage(
            stage: AgentStage.LlmStage,
            messages: List<WireChatMessage>,
            blackboard: PipelineBlackboard,
        ): String {
            llmCalls++
            events += "llm:${stage.stageId}"
            return "ok"
        }

        override suspend fun runEphemeralImageBatch(
            jobs: List<ImageRenderJob>,
            blackboard: PipelineBlackboard,
            onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
        ): List<ImageRenderSlotResult> {
            imageBatchCalls++
            events += "image_batch:${jobs.size}"
            return jobs.map { j ->
                ImageRenderSlotResult(
                    slotId = j.slotId,
                    success = true,
                    savedMediaRef = "${j.slotId}.png",
                )
            }
        }
    }

    private fun buildSyntheticQ4auBytes(modelKindCode: Int, sampleRate: Int = 16_000): ByteArray {
        val bb = ByteBuffer.allocate(64).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("Q4AU".toByteArray(Charsets.US_ASCII)) // magic
        bb.putInt(1) // version
        bb.putInt(modelKindCode) // model_kind
        bb.putInt(0) // flags
        bb.putInt(16) // nTensors (> 0)
        bb.putInt(sampleRate) // sampleRate (> 0)
        bb.putInt(128) // nMelBins
        bb.putInt(512) // nFft
        bb.putInt(160) // hopLength
        return bb.array()
    }

    private fun buildMinimalPcm16WavBytes(sampleRate: Int = 24_000, samples: Int = 240): ByteArray {
        val dataBytes = samples * 2
        val bb = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataBytes)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(1)
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataBytes)
        return bb.array()
    }

    // ---- 1. RAM Tier Classification (8 GB / 12 GB / 16 GB+ / Sub-8 GB) & /proc/meminfo SwapFree ----

    @Test
    fun ramTierClassificationAndProcMeminfoSwapFreeParsingAreExact() {
        // Sub-8 GB (4 GB / 6 GB phones)
        assertEquals(DeviceRamTier.SUB_8GB, DeviceMemoryTierPolicy.classifyRamTier(3_700L))
        assertEquals(DeviceRamTier.SUB_8GB, DeviceMemoryTierPolicy.classifyRamTier(5_800L))
        assertEquals(DeviceRamTier.SUB_8GB, DeviceMemoryTierPolicy.classifyRamTier(6_143L))

        // 8 GB tier (6,144 MiB .. 9,999 MiB)
        assertEquals(DeviceRamTier.TIER_8GB, DeviceMemoryTierPolicy.classifyRamTier(6_144L))
        assertEquals(DeviceRamTier.TIER_8GB, DeviceMemoryTierPolicy.classifyRamTier(7_550L))
        assertEquals(DeviceRamTier.TIER_8GB, DeviceMemoryTierPolicy.classifyRamTier(9_999L))

        // 12 GB tier (10,000 MiB .. 14,499 MiB)
        assertEquals(DeviceRamTier.TIER_12GB, DeviceMemoryTierPolicy.classifyRamTier(10_000L))
        assertEquals(DeviceRamTier.TIER_12GB, DeviceMemoryTierPolicy.classifyRamTier(11_400L))
        assertEquals(DeviceRamTier.TIER_12GB, DeviceMemoryTierPolicy.classifyRamTier(14_499L))

        // 16 GB+ tier (>= 14,500 MiB or unknown <= 0 defensive fallback)
        assertEquals(DeviceRamTier.TIER_16GB_PLUS, DeviceMemoryTierPolicy.classifyRamTier(14_500L))
        assertEquals(DeviceRamTier.TIER_16GB_PLUS, DeviceMemoryTierPolicy.classifyRamTier(15_872L))
        assertEquals(DeviceRamTier.TIER_16GB_PLUS, DeviceMemoryTierPolicy.classifyRamTier(24_576L))
        assertEquals(DeviceRamTier.TIER_16GB_PLUS, DeviceMemoryTierPolicy.classifyRamTier(0L))

        // HardwareCompatibility byte-level helper & 8 GB elastic profile gate
        val mib = 1024L * 1024L
        assertEquals(DeviceRamTier.TIER_8GB, HardwareCompatibility.classifyRamTier(7_600L * mib))
        assertTrue(HardwareCompatibility.supports8GbElasticCoreProfile(7_600L * mib))
        assertFalse(HardwareCompatibility.supports8GbElasticCoreProfile(5_500L * mib))

        // /proc/meminfo SwapFree parsing + LiveMemorySnapshot conservative minimum & ZRAM exhaustion
        val rawMemInfo = """
            MemTotal:        7864320 kB
            MemFree:          409600 kB
            MemAvailable:    2457600 kB
            SwapTotal:       4194304 kB
            SwapFree:         131072 kB
        """.trimIndent()
        val parsed = MemoryGuard.parseProcMemInfo(rawMemInfo)
        assertEquals(7_680L, parsed.memTotalMb)
        assertEquals(2_400L, parsed.memAvailMb)
        assertEquals(4_096L, parsed.swapTotalMb)
        assertEquals(128L, parsed.swapFreeMb)

        val liveSnap = LiveMemorySnapshot(
            totalMemBytes = 7_680L * mib,
            availMemBytes = 2_800L * mib,
            procMemAvailMb = 2_400L,
            swapTotalMb = 4_096L,
            swapFreeMb = 128L,
        )
        assertEquals(DeviceRamTier.TIER_8GB, liveSnap.ramTier)
        assertEquals("Conservative min(availMem, MemAvailable) expected", 2_400L, liveSnap.effectiveAvailMb)
        assertTrue("128 MiB SwapFree out of 4 GiB must trigger swap exhaustion", liveSnap.isSwapExhausted)
    }

    @Test
    fun eightGbElasticPreflightAndEnvPlanAutoApplyWithoutBlockingEightGbPhones() {
        val trunkBytes = 10L * 1024L * 1024L * 1024L

        // 8 GB phone with allow8GbElasticMode=true (used by HarmonyEngineService) is ALLOWED under <= 3.0 GiB cap
        val ok8Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 3_600L,
            modelBytes = trunkBytes,
            memTotalMb = 7_680L,
            swapTotalMb = 4_096L,
            allow8GbElasticMode = true,
        )
        assertTrue("8 GB phone must be allowed in elastic mode: ${ok8Gb.reason}", ok8Gb.allowed)
        assertTrue("8 GB elastic cap must be <= 3,072 MiB, got ${ok8Gb.recommendedRamBudgetMb}", ok8Gb.recommendedRamBudgetMb <= 3_072)
        assertTrue(ok8Gb.reason.contains("8 GB elastic tier cap"))

        // Sub-8 GB (6 GB phone with +8 GB OEM RAM Plus swap) MUST STILL BE BLOCKED even with allow8GbElasticMode=true
        val blocked6Gb = MemoryGuard.evaluatePreflight(
            memAvailMb = 3_800L,
            modelBytes = trunkBytes,
            memTotalMb = 5_600L,
            swapTotalMb = 8_192L,
            allow8GbElasticMode = true,
        )
        assertFalse("6 GB physical DRAM must remain blocked even with +8 GB swap", blocked6Gb.allowed)
        assertTrue(blocked6Gb.reason.contains("Physical RAM too low"))

        // HarmonyEngineService.buildV11EnvPlan on 8 GB auto-disables RAM prefix slots ("0") & caps k_super <= 512
        val cfg = HarmonyEngineService.StartConfig(
            modelPath = "/tmp/model.q4rm",
            engramPath = "",
            tokenizerPath = "/tmp/tokenizer.q4t",
            dflash2Path = "",
            visionPath = "",
            bindHost = "127.0.0.1",
            port = 8080,
            apiKey = "",
            maxContext = 32_768,
            ramBudgetMb = 0,
            enableShortlist = true,
            moeTier2Mode = "dma40",
            twoPassPrefillEnabled = true,
            twoPassKSuper = 2048,
        )
        val plan8Gb = HarmonyEngineService.buildV11EnvPlan(cfg, memTotalMb = 7_680L)
        assertEquals("0", plan8Gb[HarmonyEngineService.ENV_PREFIX_CACHE_RAM_SLOTS])
        assertEquals("512", plan8Gb[HarmonyEngineService.ENV_K_SUPER])

        // 16 GB flagship plan stays completely untouched
        val plan16Gb = HarmonyEngineService.buildV11EnvPlan(cfg, memTotalMb = 15_872L)
        assertEquals(null, plan16Gb[HarmonyEngineService.ENV_PREFIX_CACHE_RAM_SLOTS])
        assertEquals("2048", plan16Gb[HarmonyEngineService.ENV_K_SUPER])
    }

    // ---- 2. Vision (ViT) Shrink-LLM-Before-Load on <= 12 GB vs Co-Resident on Healthy 16 GB+ ----

    @Test
    fun visionEnforcesShrinkLlmBeforeLoadOn8GbAnd12GbAndStaysCoResidentOnHealthy16Gb() = runBlocking {
        // Case A: 12 GB non-HyperOS device -> shrinks LLM BEFORE ViT stage, then regrows cleanly when MemAvail rebounds
        val clock12 = ControllableClock(10_000L)
        val exec12 = TieredLeaseFakeExecutor(memTotalMb = 11_400L, memAvailMb = 3_400L)
        val sched12 = HardwareLeaseScheduler(
            executor = exec12,
            clockNs = clock12.clockNs,
            regrowChurnGuard = ElasticRegrowChurnGuard(
                clockMs = clock12.clockMs,
                oemManufacturer = "Samsung",
                oemBrand = "samsung",
            ),
        )
        val vitStage = AgentStage.LlmStage(
            stageId = "vit_check",
            stepTitleEn = "Inspecting image…",
            stepTitleAr = "جاري فحص الصورة…",
            role = LlmRole.VIT_ANATOMY_CRITIC,
            requiresVision = true,
            buildMessages = { emptyList() },
            onComplete = { _, _ -> StageDirective.Continue },
        )
        val res12 = sched12.run(listOf(vitStage), PipelineBlackboard(sched12.nextRunId(), "Describe photo", false, false))
        assertTrue(res12.success)
        assertEquals(1, res12.visionShrinkTriggeredCount)
        assertEquals(1, exec12.shrinkCalls)
        assertEquals(1, exec12.reclaimCalls)
        assertEquals(
            listOf("shrink:stage:vit_check", "llm:vit_check", "reclaim:stage_done:vit_check"),
            exec12.events,
        )

        // Case B: 8 GB device -> MUST shrink LLM before Vision turn (standalone Chat path)
        val exec8 = TieredLeaseFakeExecutor(memTotalMb = 7_600L, memAvailMb = 1_400L)
        val sched8 = HardwareLeaseScheduler(
            executor = exec8,
            regrowChurnGuard = ElasticRegrowChurnGuard(oemManufacturer = "Google", oemBrand = "google"),
        )
        val visLease8 = sched8.prepareForVisionTurn("chat_photo_qa")
        assertEquals(VisionLeasePolicy.SHRINK_LLM_BEFORE_LOAD, visLease8.policy)
        assertEquals(LeaseRequirement.SHRINK_LLM_BEFORE_LOAD, visLease8.leaseRequirement)
        assertTrue(visLease8.shrunkEngineBeforeLoad)
        assertEquals(1, exec8.shrinkCalls)

        // Case C: 16 GB+ with healthy RAM -> co-resident (0 shrink calls!)
        val exec16 = TieredLeaseFakeExecutor(memTotalMb = 15_872L, memAvailMb = 7_500L, swapFreeMb = 3_500L)
        val sched16 = HardwareLeaseScheduler(exec16)
        val res16 = sched16.run(listOf(vitStage), PipelineBlackboard(sched16.nextRunId(), "Describe photo", false, false))
        assertTrue(res16.success)
        assertEquals(0, res16.visionShrinkTriggeredCount)
        assertEquals(0, exec16.shrinkCalls)

        // Case D: 16 GB+ under ZRAM swap exhaustion -> dynamically escalates to SHRINK_LLM_BEFORE_LOAD!
        val exec16SwapPressured = TieredLeaseFakeExecutor(
            memTotalMb = 15_872L,
            memAvailMb = 4_000L,
            swapTotalMb = 4_096L,
            swapFreeMb = 128L,
        )
        val sched16Swap = HardwareLeaseScheduler(exec16SwapPressured)
        val visLease16Pressured = sched16Swap.prepareForVisionTurn("swap_pressured_vision")
        assertEquals(VisionLeasePolicy.SHRINK_LLM_BEFORE_LOAD, visLease16Pressured.policy)
        assertTrue(visLease16Pressured.shrunkEngineBeforeLoad)
        assertEquals(1, exec16SwapPressured.shrinkCalls)
    }

    // ---- 3. Voice Turn-Taking Lease on 8 GB vs Elastic Shrink on 12 GB vs NONE on Healthy 16 GB+ ----

    @Test
    fun voiceEnforcesTurnTakingLeaseOn8GbAndNeverCoResidesAsrTtsWithFullLlm() = runBlocking {
        val exec8 = TieredLeaseFakeExecutor(memTotalMb = 7_600L, memAvailMb = 1_600L)
        val sched8 = HardwareLeaseScheduler(exec8)

        // Phase 1: ASR_LISTENING on 8 GB -> shrinks LLM, enforces TURN_TAKING_EXCLUSIVE & single-component-only
        val asrDecision = sched8.prepareForVoicePhase(VoiceTurnPhase.ASR_LISTENING, threads = 4)
        assertEquals(VoiceLeasePolicy.TURN_TAKING_SEQUENTIAL, asrDecision.policy)
        assertEquals(LeaseRequirement.TURN_TAKING_EXCLUSIVE, asrDecision.leaseRequirement)
        assertTrue(asrDecision.shrinkLlmBeforeLoad)
        assertTrue(asrDecision.singleComponentOnly)
        assertTrue(asrDecision.releaseVoiceAfterPhase)
        assertEquals(1, exec8.shrinkCalls)
        assertEquals(LeaseRequirement.TURN_TAKING_EXCLUSIVE, HardwareLeaseScheduler.cpuVoiceLeaseSnapshot.value.leaseRequirement)

        // Phase 2: LLM_THINKING on 8 GB -> unconditionally releases ASR weights before LLM generates!
        val llmDecision = sched8.prepareForVoicePhase(VoiceTurnPhase.LLM_THINKING)
        assertTrue(llmDecision.unloadVoiceBeforeLlm)
        assertFalse(llmDecision.shrinkLlmBeforeLoad)
        assertEquals(1, exec8.voiceReleaseCalls)
        assertFalse(HardwareLeaseScheduler.cpuVoiceLeaseSnapshot.value.active)

        // Phase 3: TTS_SPEAKING on 8 GB -> shrinks LLM again, loads ONLY TTS, releases after turn!
        val ttsDecision = sched8.prepareForVoicePhase(VoiceTurnPhase.TTS_SPEAKING, threads = 4)
        assertEquals(LeaseRequirement.TURN_TAKING_EXCLUSIVE, ttsDecision.leaseRequirement)
        assertTrue(ttsDecision.shrinkLlmBeforeLoad)
        assertTrue(ttsDecision.singleComponentOnly)
        assertEquals(2, exec8.shrinkCalls)
        sched8.completeVoicePhase(ttsDecision)
        assertEquals(2, exec8.voiceReleaseCalls)

        // Verify OfflineAudioOrchestrator on 8 GB NEVER opens ASR + TTS together in a single handle!
        val audioDir = tempFolder.newFolder("audio_8gb_turn_taking")
        val scratchDir = tempFolder.newFolder("scratch_8gb_turn_taking")
        val asrFile = File(audioDir, AudioModelCatalog.BYOM_COHERE_CUSTOM_FILENAME).apply {
            writeBytes(buildSyntheticQ4auBytes(AudioModelKind.COHERE_ASR2.headerCode, sampleRate = 16_000))
        }
        val ttsFile = File(audioDir, AudioModelCatalog.BYOM_AUDAR_CUSTOM_FILENAME).apply {
            writeBytes(buildSyntheticQ4auBytes(AudioModelKind.AUDAR_TTS_NEUCODEC.headerCode, sampleRate = 24_000))
        }
        val openedPairs = mutableListOf<Pair<String, String>>()
        var closeCount = 0
        val fakeBackend = object : HarmonyAudioBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun open(asrModelPath: String, ttsModelPath: String, nThreads: Int): Long {
                openedPairs += (asrModelPath to ttsModelPath)
                return 101L
            }
            override fun close(handle: Long) {
                closeCount++
            }
            override fun transcribeWav(handle: Long, wavPath: String, langHint: String): String =
                """{"ok":true,"text":"Hello from 8GB","language":"en","duration_ms":1200}"""
            override fun synthesizeToWav(handle: Long, text: String, langHint: String, outWavPath: String, speed: Float): Int {
                File(outWavPath).writeBytes(buildMinimalPcm16WavBytes())
                return 0
            }
            override fun getCapabilities(handle: Long): String = "{}"
        }
        var playbackInvoked = false
        val orch8 = OfflineAudioOrchestrator(
            audioModelsDir = audioDir,
            scratchDir = scratchDir,
            backend = fakeBackend,
            pcmPlayer = { _, _ ->
                playbackInvoked = true
                true
            },
            memTotalMbProvider = { 7_600L },
        )
        assertTrue(orch8.isTurnTakingSingleComponentMode)

        val inputWav = File(scratchDir, "in.wav").apply { writeBytes(buildMinimalPcm16WavBytes()) }
        val tr = orch8.transcribeAudioFile(inputWav, releaseAfterTranscribe = false)
        assertTrue(tr.ok)
        assertEquals(asrFile.absolutePath to "", openedPairs.last())
        assertFalse("8 GB turn-taking must auto-release ASR immediately after transcribe", orch8.hasActiveNativeSession)

        val sp = orch8.speakOrFallback("Hello 8 GB world", neuralVoiceEnabled = true) { }
        assertTrue("Neural TTS must succeed on 8 GB turn-taking", sp.usedNeuralEngine)
        assertTrue("Playback must complete cleanly after releasing TTS weights", playbackInvoked)
        assertEquals("" to ttsFile.absolutePath, openedPairs.last())
        assertFalse("8 GB turn-taking must release TTS weights immediately after synthesis", orch8.hasActiveNativeSession)
        assertTrue("Both single-component sessions must have closed cleanly", closeCount >= 2)

        // Phase-aware handle resolver strictly isolates ASR_LISTENING vs LLM_THINKING (0L) vs TTS_SPEAKING on 8 GB
        assertEquals(0L, orch8.getOrOpenSessionHandleForPhase(VoiceTurnPhase.LLM_THINKING))
        assertEquals(101L, orch8.getOrOpenSessionHandleForPhase(VoiceTurnPhase.ASR_LISTENING))
        assertEquals(asrFile.absolutePath to "", openedPairs.last())
        assertEquals(101L, orch8.getOrOpenSessionHandleForPhase(VoiceTurnPhase.TTS_SPEAKING))
        assertEquals("" to ttsFile.absolutePath, openedPairs.last())
        orch8.releaseNativeSession()

        // Contrast: 12 GB uses ELASTIC_SHRINK_COEXIST; healthy 16 GB+ preserves LeaseRequirement.NONE (GAP-A02)
        val exec12 = TieredLeaseFakeExecutor(memTotalMb = 11_400L, memAvailMb = 3_600L)
        val dec12 = HardwareLeaseScheduler(exec12).prepareForVoicePhase(VoiceTurnPhase.ASR_LISTENING, threads = 6)
        assertEquals(VoiceLeasePolicy.ELASTIC_SHRINK_COEXIST, dec12.policy)
        assertEquals(LeaseRequirement.SHRINK_LLM_BEFORE_LOAD, dec12.leaseRequirement)
        assertTrue(dec12.shrinkLlmBeforeLoad)
        assertFalse(dec12.singleComponentOnly)

        val exec16 = TieredLeaseFakeExecutor(memTotalMb = 15_872L, memAvailMb = 7_500L)
        val dec16 = HardwareLeaseScheduler(exec16).prepareForVoicePhase(VoiceTurnPhase.ASR_LISTENING, threads = 6)
        assertEquals(VoiceLeasePolicy.CO_RESIDENT_NONE, dec16.policy)
        assertEquals(LeaseRequirement.NONE, dec16.leaseRequirement)
        assertFalse(dec16.shrinkLlmBeforeLoad)
        assertEquals(0, exec16.shrinkCalls)
        HardwareLeaseScheduler.recordCpuVoiceSessionActive(active = false, threads = 0)
    }

    // ---- 4. Image Generation (< 10 GB) Capability Guard & >= 10 GB Exclusive LLM Unload ----

    @Test
    fun imageGenerationGuardsBelow10GbCleanlyAndEnforcesExclusiveUnloadOn12GbPlus() = runBlocking {
        val mib = 1024L * 1024L
        // Direct HardwareCompatibility capability check
        val cap8Gb = HardwareCompatibility.evaluateImageGenerationCapability(totalRamBytes = 7_600L * mib)
        assertFalse(cap8Gb.supported)
        assertEquals(ImageCapabilityBlockReason.RAM_BELOW_10GB, cap8Gb.reasonCode)
        assertEquals(DeviceRamTier.TIER_8GB, cap8Gb.ramTier)
        assertTrue(cap8Gb.messageEn.contains("10 GB"))
        assertTrue(OfflineTtsController.containsArabicScript(cap8Gb.messageAr))
        assertFalse("Consumer message must not leak kernel jargon", cap8Gb.messageEn.contains("lmkd", ignoreCase = true))

        val capBoundaryBelow = HardwareCompatibility.evaluateImageGenerationCapability(totalRamBytes = 9_999L * mib)
        assertFalse(capBoundaryBelow.supported)
        assertEquals(ImageCapabilityBlockReason.RAM_BELOW_10GB, capBoundaryBelow.reasonCode)

        val capBoundaryAt = HardwareCompatibility.evaluateImageGenerationCapability(totalRamBytes = 10_000L * mib)
        assertTrue(capBoundaryAt.supported)
        assertEquals(ImageCapabilityBlockReason.NONE, capBoundaryAt.reasonCode)

        // Pipeline execution on 8 GB: MUST abort cleanly BEFORE suspending `:engine` or running `:image`!
        val exec8 = TieredLeaseFakeExecutor(memTotalMb = 7_600L, memAvailMb = 3_200L)
        val sched8 = HardwareLeaseScheduler(exec8)
        val t2iStage = AgentStage.ImageT2iStage(
            stageId = "render_1",
            stepTitleEn = "Creating image…",
            stepTitleAr = "جاري إنشاء الصورة…",
            slotsProvider = { listOf(ImageRenderJob(prompt = "Desert dunes at dusk")) },
        )
        val editStage = AgentStage.ImageEditStage(
            stageId = "edit_1",
            stepTitleEn = "Editing image…",
            stepTitleAr = "جاري تعديل الصورة…",
            jobProvider = { ImageRenderJob(prompt = "Warm sunset sky", isPhotoEdit = true) },
        )

        val resT2i8 = sched8.run(listOf(t2iStage), PipelineBlackboard(sched8.nextRunId(), "Desert", false, false))
        assertFalse(resT2i8.success)
        assertTrue(resT2i8.imageCapabilityBlocked)
        assertEquals(ImageCapabilityBlockReason.RAM_BELOW_10GB, resT2i8.imageBlockReason)
        assertFalse("Capability guard must NOT latch FAULT_RECONCILE", resT2i8.faultReconcileLatched)
        assertEquals("Must NOT suspend LLM when blocked by <10 GB guard", 0, exec8.suspendCalls)
        assertEquals("Must NOT bind :image on <10 GB device", 0, exec8.imageBatchCalls)
        assertEquals(HardwareLeaseState.IDLE, sched8.leaseMachine.state)

        val resEdit8Ar = sched8.run(listOf(editStage), PipelineBlackboard(sched8.nextRunId(), "سماء الغروب", false, true))
        assertFalse(resEdit8Ar.success)
        assertTrue(resEdit8Ar.imageCapabilityBlocked)
        assertTrue(OfflineTtsController.containsArabicScript(resEdit8Ar.errorMessage))
        assertEquals(0, exec8.suspendCalls)

        // Contrast: 12 GB device allows Image Generation with strict EXCLUSIVE_EPHEMERAL LLM unload before `:image`!
        val exec12 = TieredLeaseFakeExecutor(memTotalMb = 11_400L, memAvailMb = 2_400L)
        val sched12 = HardwareLeaseScheduler(exec12)
        val res12 = sched12.run(listOf(t2iStage), PipelineBlackboard(sched12.nextRunId(), "Desert", false, false))
        assertTrue(res12.success)
        assertFalse(res12.imageCapabilityBlocked)
        assertEquals(1, exec12.suspendCalls)
        assertEquals(1, exec12.imageBatchCalls)
        assertEquals(1, exec12.resumeCalls)
        assertEquals(listOf("suspend", "image_batch:1", "resume"), exec12.events)
    }

    // ---- 5. Proactive Memory Pressure (onTrimMemory + MemAvailable + SwapFree) & HyperOS Churn Guard ----

    @Suppress("DEPRECATION")
    @Test
    fun proactiveSwapFreePressureAndHyperOsNoRegrowChurnCooldownWorkDeterministically() = runBlocking {
        // 1) 8 GB tier watermarks alongside preserved 12 GB & 16 GB tiers
        val wm8 = MemoryPressureController.watermarksForDevice(memTotalMb = 7_600L, streamingKvActive = false)
        assertEquals(650L, wm8.lowWatermarkMb)
        assertEquals(1_100L, wm8.highWatermarkMb)

        // 2) Xiaomi / Redmi / POCO / BlackShark HyperOS OEM detection
        assertTrue(DeviceMemoryTierPolicy.isXiaomiHyperOsFamily("Xiaomi", "houji"))
        assertTrue(DeviceMemoryTierPolicy.isXiaomiHyperOsFamily("Xiaomi", "Redmi"))
        assertTrue(DeviceMemoryTierPolicy.isXiaomiHyperOsFamily("POCO", "vermeer"))
        assertTrue(DeviceMemoryTierPolicy.isXiaomiHyperOsFamily("BlackShark", "bs"))
        assertFalse(DeviceMemoryTierPolicy.isXiaomiHyperOsFamily("Samsung", "samsung"))
        assertFalse(DeviceMemoryTierPolicy.isXiaomiHyperOsFamily("Google", "google"))

        // 3) HyperOS device: ONE LMKD/onTrimMemory pressure shrink latches session ceiling permanently for the session!
        val hyperClock = ControllableClock(1_000L)
        val hyperTrims = mutableListOf<Pair<ElasticTrimLevel, String>>()
        val hyperGuard = ElasticRegrowChurnGuard(
            clockMs = hyperClock.clockMs,
            oemManufacturer = "Xiaomi",
            oemBrand = "Redmi",
        )
        assertTrue(hyperGuard.isAggressiveOem)
        val hyperCtrl = MemoryPressureController(
            clockMs = hyperClock.clockMs,
            regrowChurnGuard = hyperGuard,
            onExecuteElasticTrim = { lvl, r -> hyperTrims += lvl to r },
        )

        // SwapFree exhaustion (128 MiB free / 4 GiB ZRAM) triggers CRITICAL_RELEASE even if MemAvailable > lowWatermark!
        val swapSnap = hyperCtrl.evaluateLiveSnapshot(
            LiveMemorySnapshot.fromMb(
                memTotalMb = 7_600L,
                memAvailMb = 1_300L, // > 650 MiB watermark, but SwapFree exhausted!
                swapTotalMb = 4_096L,
                swapFreeMb = 128L,
            ),
        )
        assertTrue(swapSnap.underWatermarkPressure)
        assertTrue(swapSnap.swapExhausted)
        assertTrue(swapSnap.regrowBlocked)
        assertEquals("session_ceiling_locked_hyperos", swapSnap.regrowBlockReason)
        assertEquals(ElasticTrimLevel.CRITICAL_RELEASE, hyperTrims.single().first)

        // Even 10 minutes later with 3,500 MiB MemAvailable + 3,500 MiB SwapFree, HyperOS holds shrunken ceiling!
        hyperClock.advanceMs(600_000L)
        val laterDecision = hyperCtrl.canRegrowElasticCache(
            memTotalMb = 7_600L,
            memAvailMb = 3_500L,
            swapTotalMb = 4_096L,
            swapFreeMb = 3_500L,
        )
        assertFalse("HyperOS MUST hold shrunken ceiling for session (zero regrow->OOM churn)", laterDecision.allowed)
        assertTrue(laterDecision.sessionCeilingLocked)
        assertEquals("session_ceiling_locked_hyperos", laterDecision.reason)

        // Scheduler Vision handoff on HyperOS MUST also refuse regrow!
        val execHyper = TieredLeaseFakeExecutor(memTotalMb = 11_400L, memAvailMb = 4_500L)
        val schedHyper = HardwareLeaseScheduler(
            executor = execHyper,
            clockNs = hyperClock.clockNs,
            regrowChurnGuard = ElasticRegrowChurnGuard(
                clockMs = hyperClock.clockMs,
                oemManufacturer = "Xiaomi",
                oemBrand = "POCO",
            ),
        )
        val hyperVis = schedHyper.prepareForVisionTurn("hyperos_vit")
        assertTrue(hyperVis.shrunkEngineBeforeLoad)
        assertFalse("HyperOS proactive shrink must not ping-pong regrow", schedHyper.completeVisionTurn(hyperVis))
        assertEquals(0, execHyper.reclaimCalls)

        // Fresh engine session (advanceEpoch) cleanly unlocks HyperOS latch for the new session
        hyperCtrl.advanceEpoch()
        val freshSessionRegrow = hyperCtrl.canRegrowElasticCache(
            memTotalMb = 7_600L,
            memAvailMb = 3_500L,
            swapTotalMb = 4_096L,
            swapFreeMb = 3_500L,
        )
        assertTrue(freshSessionRegrow.allowed)

        // 4) Standard OEM (e.g., Samsung): enforces cooldown + rebound headroom, then latches on 2nd pressure shrink!
        val stdClock = ControllableClock(10_000L)
        val stdGuard = ElasticRegrowChurnGuard(
            clockMs = stdClock.clockMs,
            standardCooldownMs = 60_000L,
            eightGbCooldownMs = 120_000L,
            oemManufacturer = "Samsung",
            oemBrand = "samsung",
        )
        val stdCtrl = MemoryPressureController(
            clockMs = stdClock.clockMs,
            regrowChurnGuard = stdGuard,
            onExecuteElasticTrim = { _, _ -> },
        )

        // 1st LMKD pressure via Android onTrimMemory(TRIM_MEMORY_RUNNING_CRITICAL)
        stdCtrl.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
        val duringCooldown = stdCtrl.canRegrowElasticCache(memTotalMb = 7_600L, memAvailMb = 2_400L, swapTotalMb = 4_096L, swapFreeMb = 3_000L)
        assertFalse(duringCooldown.allowed)
        assertEquals("cooldown_active", duringCooldown.reason)
        assertEquals(120_000L, duringCooldown.remainingCooldownMs)

        // Advance past 120 s cooldown, but MemAvailable still below 8 GB rebound floor (1,150 MiB) -> still blocked!
        stdClock.advanceMs(125_000L)
        val lowRebound = stdCtrl.canRegrowElasticCache(memTotalMb = 7_600L, memAvailMb = 900L, swapTotalMb = 4_096L, swapFreeMb = 3_000L)
        assertFalse(lowRebound.allowed)
        assertEquals("mem_rebound_insufficient", lowRebound.reason)

        // MemAvailable rebounds above 1,150 MiB -> regrow allowed after cooldown!
        val goodRebound = stdCtrl.canRegrowElasticCache(memTotalMb = 7_600L, memAvailMb = 2_200L, swapTotalMb = 4_096L, swapFreeMb = 3_000L)
        assertTrue(goodRebound.allowed)

        // 2nd LMKD pressure shrink in same session -> latches session ceiling on ANY OEM to stop ping-pong OOM!
        stdCtrl.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
        stdClock.advanceMs(600_000L)
        val repeatedLatch = stdCtrl.canRegrowElasticCache(memTotalMb = 7_600L, memAvailMb = 3_000L, swapTotalMb = 4_096L, swapFreeMb = 3_500L)
        assertFalse(repeatedLatch.allowed)
        assertTrue(repeatedLatch.sessionCeilingLocked)
        assertEquals("session_ceiling_locked_repeated_pressure", repeatedLatch.reason)
    }

    @Test
    fun apiShrinkParserAndEngineServiceLifecycleCallbacksAreWired() {
        val shrinkParsed = HarmonyApiClient.parseElasticShrinkJson(
            """{"ok":true,"action":"shrink","shrunk":true,"bytes_reclaimed":1932735283,"elapsed_ms":9.4}""",
        )
        assertTrue(shrinkParsed.ok)
        assertEquals("shrink", shrinkParsed.action)
        assertTrue(shrinkParsed.shrunk)
        assertEquals(1_932_735_283L, shrinkParsed.bytesReclaimed)

        val badParsed = HarmonyApiClient.parseElasticShrinkJson("not-json", fallbackAction = "trim:critical")
        assertFalse(badParsed.ok)
        assertEquals("trim:critical", badParsed.action)

        // Source-level wiring verification for `:engine` process onTrimMemory & automatic 8 GB mode
        val engineServiceFile = listOf(
            File("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt"),
            File("app/src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt"),
        ).first { it.exists() }
        val src = engineServiceFile.readText()
        assertTrue(src.contains("override fun onTrimMemory(level: Int)"))
        assertTrue(src.contains("allow8GbElasticMode = true"))
        assertTrue(src.contains("DeviceMemoryTierPolicy.evaluateImageGenerationCapability("))
    }
}
