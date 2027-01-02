// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.engine.AgentStage
import com.harmony.qwen4.engine.EarnedRecoveryThermalGate
import com.harmony.qwen4.engine.HardwareLeaseExecutor
import com.harmony.qwen4.engine.HardwareLeaseScheduler
import com.harmony.qwen4.engine.ImageRenderJob
import com.harmony.qwen4.engine.ImageRenderSlotResult
import com.harmony.qwen4.engine.PipelineBlackboard
import com.harmony.qwen4.engine.ThermalGateSample
import com.harmony.qwen4.engine.ThermalTelemetryCache
import com.harmony.qwen4.ocr.WaraqaLineBox
import com.harmony.qwen4.ocr.WaraqaLineResult
import com.harmony.qwen4.ocr.WaraqaPageResult
import com.harmony.qwen4.ocr.WaraqaVisionGrounder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class V50LifecycleOcrThermalHardeningUnitTest {

    private fun repoRoot(): File {
        val direct = File("app/src/main/java")
        if (direct.isDirectory) return File(".")
        val parent = File("../app/src/main/java")
        if (parent.isDirectory) return File("..")
        throw AssertionError("Could not locate repo root from ${File(".").absolutePath}")
    }

    @Test
    fun thermalStatusCacheTtlStrictlyBelowEarnedRecoveryMaxSampleAge() {
        assertTrue(
            "STATUS_CACHE_TTL_MS (${ThermalTelemetryCache.STATUS_CACHE_TTL_MS}) must stay strictly below MAX_SAMPLE_AGE_MS (${EarnedRecoveryThermalGate.MAX_SAMPLE_AGE_MS}) to prevent cold-phone stale-sample false trips",
            ThermalTelemetryCache.STATUS_CACHE_TTL_MS < EarnedRecoveryThermalGate.MAX_SAMPLE_AGE_MS,
        )
        assertTrue(
            "Leave >= 500 ms Binder IPC margin below MAX_SAMPLE_AGE_MS",
            EarnedRecoveryThermalGate.MAX_SAMPLE_AGE_MS - ThermalTelemetryCache.STATUS_CACHE_TTL_MS >= 500L,
        )
    }

    @Test
    fun waraqaVisionGrounderRejectsDegenerateOcrOutputFailClosed() {
        val degenerate = WaraqaPageResult(
            text = "بسم الله الرحمن الرحيم بسم الله الرحمن الرحيم بسم الله الرحمن الرحيم",
            lines = listOf(
                WaraqaLineResult(
                    text = "بسم الله الرحمن الرحيم بسم الله الرحمن الرحيم بسم الله الرحمن الرحيم",
                    confidence = 0.92f,
                    box = WaraqaLineBox(0f, 0f, 200f, 40f),
                ),
            ),
            elapsedMs = 45.0,
            degenerateWarnings = listOf("repeated_output"),
        )
        assertTrue(degenerate.hasDegenerateOutput)
        val decision = WaraqaVisionGrounder.evaluate(degenerate, enabled = true)
        assertFalse("Degenerate OCR loops must NOT be injected as Verified Offline Arabic OCR", decision.triggered)
        assertTrue(decision.skipReason.startsWith("degenerate_ocr_output:"))
    }

    @Test
    fun sourceHardening_verifiesEngineLifecycleOcrPreferencesAndKeepAliveFixes() {
        val root = repoRoot()

        val engineSvc = File(root, "app/src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(engineSvc.contains("imageHandoffInProgress || startJob?.isActive == true"))
        assertTrue(engineSvc.contains("var engineSuspendedOrTornDown = false"))
        assertTrue(engineSvc.contains("if (!engineSuspendedOrTornDown && !needsRebindAfterHandoff)"))
        assertTrue(engineSvc.contains("stopEngineAndSelf(expectedGeneration = generationFence.currentGeneration())"))

        val vm = File(root, "app/src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vm.contains("npuStateSyncExecutor.execute"))
        assertTrue(vm.contains("HarmonyStreamKeepAliveService.onUiBackgrounded()"))
        assertTrue(vm.contains("HarmonyStreamKeepAliveService\n                .onUiForegrounded") || vm.contains(".onUiForegrounded(isArabic = isAr)"))

        val ocrSvc = File(root, "app/src/main/java/com/harmony/qwen4/ocr/WaraqaOcrService.kt").readText()
        assertTrue(ocrSvc.contains("harmony-ocr-hmx-revoke"))

        val chatCtrl = File(root, "app/src/main/java/com/harmony/qwen4/ui/HarmonyChatGenerationController.kt").readText()
        assertTrue(chatCtrl.contains("val state = _ui.value"))
        assertTrue(chatCtrl.contains("HarmonyStreamKeepAliveService.recordStreamPiece()"))

        val lifecycleCtrl = File(root, "app/src/main/java/com/harmony/qwen4/ui/HarmonyEngineLifecycleController.kt").readText()
        assertTrue(lifecycleCtrl.contains("engineStartSeq.incrementAndGet()"))
        assertTrue(lifecycleCtrl.contains("engineStartLaunchJob?.cancel()"))

        val creativeCtrl = File(root, "app/src/main/java/com/harmony/qwen4/ui/HarmonyCreativeMediaController.kt").readText()
        assertTrue(creativeCtrl.contains("MediaCache.isIncognitoMediaRef(mediaRef)"))
        assertTrue(creativeCtrl.contains("val launchEpoch = chatSessionEpoch.get()"))
        assertTrue(creativeCtrl.contains("snap.isGenerating ||"))

        val prefs = File(root, "app/src/main/java/com/harmony/qwen4/data/HarmonyPreferences.kt").readText()
        assertTrue(prefs.contains("inMemoryFallbackSecrets"))
        assertFalse(prefs.contains("prefs.edit().putString(legacyPrefKey, clean).apply()"))
        assertTrue(Regex("""@Synchronized\s+fun resetFeatureConsents\(\)""").containsMatchIn(prefs))

        val mushaf = File(root, "app/src/main/java/com/harmony/qwen4/ocr/QuranMushafPipeline.kt").readText()
        assertTrue(mushaf.contains("catch (ce: kotlinx.coroutines.CancellationException)"))

        val webResearch = File(root, "app/src/main/java/com/harmony/qwen4/data/WebResearchEngine.kt").readText()
        assertTrue(webResearch.contains("private suspend fun <T> executeCancellable("))
    }

    @Test
    fun hardwareLeaseSchedulerCooperativelyCompletesEarnedRecoveryWindow() = runBlocking {
        val fakeNowMs = AtomicLong(10_000L)
        val imageBatchRuns = AtomicInteger(0)
        val exec = object : HardwareLeaseExecutor {
            override fun readThermalAndBattery(): ThermalAndBatterySnapshot {
                fakeNowMs.addAndGet(1_100L)
                return ThermalAndBatterySnapshot(
                    thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                    thermalHeadroom30s = 0.25f,
                    batteryPercent = 80,
                    isCharging = false,
                    headroomAvailable = true,
                )
            }

            override val hasCustomThermalGateSample: Boolean = true

            override fun readThermalGateSample(nowMs: Long): ThermalGateSample =
                ThermalGateSample(
                    thermalStatus = PowerManager.THERMAL_STATUS_NONE,
                    headroom30s = 0.25f,
                    sampledAtMs = nowMs,
                )

            override fun readMemAvailableMb(): Long = 6_000L
            override suspend fun suspendEngine(isIncognito: Boolean): Boolean = true
            override suspend fun verifyEngineReleased(): Boolean = true
            override suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean = true
            override suspend fun resumeEngine(isIncognito: Boolean): Boolean = true
            override suspend fun probeEngineHealthForReconcile(): Pair<Boolean, Long> = true to 1L
            override suspend fun runLlmStage(
                stage: AgentStage.LlmStage,
                messages: List<WireChatMessage>,
                blackboard: PipelineBlackboard,
            ): String = """{"safety_ok":true,"anatomy_ok":true,"prompt_match":0.95}"""

            override suspend fun runEphemeralImageBatch(
                jobs: List<ImageRenderJob>,
                blackboard: PipelineBlackboard,
                onSlotProgress: (Int, Int, Int, ByteArray?, Int, Int) -> Unit,
            ): List<ImageRenderSlotResult> {
                imageBatchRuns.incrementAndGet()
                return jobs.map {
                    ImageRenderSlotResult(
                        slotId = it.slotId,
                        success = true,
                        savedMediaRef = "${it.slotId}.png",
                        pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
                    )
                }
            }
        }
        val scheduler = HardwareLeaseScheduler(
            executor = exec,
            clockNs = { fakeNowMs.get() * 1_000_000L },
        )

        // Trip the gate once on severe thermal so isBlocked = true
        val trip = scheduler.thermalGate.evaluate(
            ThermalGateSample(
                thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
                headroom30s = 1.05f,
                sampledAtMs = fakeNowMs.get(),
            ),
            nowMs = fakeNowMs.get(),
        )
        assertFalse(trip.allowHeavyStage)

        val stages = ImageOrchestrator.buildImageStudioPipeline(includePromptDrafting = false)
        val bb = PipelineBlackboard(scheduler.nextRunId(), "A calm mountain lake", false, false)
        val outcome = scheduler.run(
            stages = stages,
            blackboard = bb,
            totalBudgetMs = HardwareLeaseScheduler.DEFAULT_IMAGE_PIPELINE_BUDGET_MS,
        )
        assertTrue(
            "Cool device must recover cooperatively within single run instead of permanent lockout (err=${outcome.errorMessage})",
            outcome.success,
        )
        assertEquals(1, imageBatchRuns.get())
    }
}
