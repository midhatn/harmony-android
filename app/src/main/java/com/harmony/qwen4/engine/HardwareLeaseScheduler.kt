// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.os.Bundle
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AgentStepStatus
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.data.WireChatMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Hardware exclusivity requirement for any sequential [AgentStage].
 */
enum class LeaseRequirement {
    /** `:app` CPU/network work only; `:engine` stays warm in idle-DCVS unless MemAvail is critically low. */
    NONE,

    /** `:engine` owns Hexagon VTCM+HMX + Vulkan and preserves `.q4state` v2 + sticky L0 `Q4PC` prefix. */
    ENGINE_RESIDENT,

    /** `:engine` MUST suspend -> release VTCM/Vulkan/DMA-BUF -> ephemeral worker executes -> PID killed -> resume. */
    EXCLUSIVE_EPHEMERAL,
}

enum class LlmRole {
    PLANNER,
    PROMPT_ARCHITECT,
    BUILDER,
    CRITIC_TEXT,
    VIT_ANATOMY_CRITIC,
    HTML_DRAFTER,
}

/**
 * Deterministic 7-state Single-Accelerator Lease FSM (`#1074`) plus terminal cleanup states.
 *
 * Core operational cycle:
 *   `IDLE -> RUNNING_STAGE -> SUSPENDING -> VERIFYING_MEM_AVAIL -> RUNNING_EPHEMERAL
 *    -> AWAITING_PID_DEATH -> RESUMING -> RUNNING_STAGE | IDLE`
 */
enum class HardwareLeaseState(val wire: String) {
    IDLE("IDLE"),
    RUNNING_STAGE("RUNNING_STAGE"),
    SUSPENDING("SUSPENDING"),
    VERIFYING_MEM_AVAIL("VERIFYING_MEM_AVAIL"),
    RUNNING_EPHEMERAL("RUNNING_EPHEMERAL"),
    AWAITING_PID_DEATH("AWAITING_PID_DEATH"),
    RESUMING("RESUMING"),
    CANCELLED("CANCELLED"),
    FAILED("FAILED"),
}

object HardwareLeaseMachinePolicy {
    fun isValidTransition(from: HardwareLeaseState, to: HardwareLeaseState): Boolean = when (from) {
        HardwareLeaseState.IDLE -> to == HardwareLeaseState.RUNNING_STAGE
        HardwareLeaseState.RUNNING_STAGE -> to in setOf(
            HardwareLeaseState.SUSPENDING,
            HardwareLeaseState.VERIFYING_MEM_AVAIL,
            HardwareLeaseState.RESUMING,
            HardwareLeaseState.IDLE,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
        )
        HardwareLeaseState.SUSPENDING -> to in setOf(
            HardwareLeaseState.VERIFYING_MEM_AVAIL,
            HardwareLeaseState.RUNNING_STAGE,
            HardwareLeaseState.RESUMING,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
        )
        HardwareLeaseState.VERIFYING_MEM_AVAIL -> to in setOf(
            HardwareLeaseState.RUNNING_EPHEMERAL,
            HardwareLeaseState.RESUMING,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
        )
        HardwareLeaseState.RUNNING_EPHEMERAL -> to in setOf(
            HardwareLeaseState.AWAITING_PID_DEATH,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
        )
        HardwareLeaseState.AWAITING_PID_DEATH -> to in setOf(
            HardwareLeaseState.RESUMING,
            HardwareLeaseState.IDLE,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
        )
        HardwareLeaseState.RESUMING -> to in setOf(
            HardwareLeaseState.RUNNING_STAGE,
            HardwareLeaseState.IDLE,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
        )
        HardwareLeaseState.CANCELLED, HardwareLeaseState.FAILED -> to == HardwareLeaseState.IDLE
    }
}

class HardwareLeaseMachine {
    @Volatile
    var state: HardwareLeaseState = HardwareLeaseState.IDLE
        private set

    private val _history = mutableListOf(HardwareLeaseState.IDLE)
    val history: List<HardwareLeaseState> get() = _history.toList()

    @Synchronized
    fun transitionTo(next: HardwareLeaseState): Boolean {
        if (!HardwareLeaseMachinePolicy.isValidTransition(state, next)) return false
        state = next
        _history += next
        return true
    }

    @Synchronized
    fun resetToIdle() {
        if (state != HardwareLeaseState.IDLE) {
            state = HardwareLeaseState.IDLE
            _history += HardwareLeaseState.IDLE
        }
    }
}

/**
 * Single image generation or surgical edit job executed inside ephemeral `:image`.
 * Up to 2 slots may be batched inside ONE `:image` process lifetime (e.g., Illustrated HTML artifacts).
 */
data class ImageRenderJob(
    val slotId: String = "slot_1",
    val prompt: String,
    val aspectRatio: String = "1:1",
    val refImagePath: String = "",
    val isPhotoEdit: Boolean = false,
    val width: Int = 1024,
    val height: Int = 1024,
    val steps: Int = 4,
    val seed: Long = 0L,
    val outPngPath: String = "",
)

data class ImageRenderSlotResult(
    val slotId: String,
    val success: Boolean,
    val outPngPath: String = "",
    val savedMediaRef: String = "",
    val pngBytes: ByteArray? = null,
    val errorMsg: String = "",
    val cancelled: Boolean = false,
)

fun interface StepProgressSink {
    fun onProgress(detail: String, progressFraction: Float?, previewBytes: ByteArray?)
}

sealed interface StageDirective {
    data object Continue : StageDirective
    data class SkipTo(val stageId: String) : StageDirective
    data class InsertNext(val stage: AgentStage) : StageDirective
    data class InsertAllNext(val stages: List<AgentStage>) : StageDirective
    data class Abort(val reason: String, val phase: ImageGenPhase = ImageGenPhase.FAILED) : StageDirective
}

/**
 * Strictly in-RAM per-turn pipeline blackboard shared across sequential [AgentStage]s.
 * Cleared immediately when the turn finishes or cancels (`0 B` persistent Incognito leak).
 */
class PipelineBlackboard(
    val runId: Long,
    val userPrompt: String,
    val isIncognito: Boolean,
    val isArabicUi: Boolean,
    var stickySystemPrompt: String = "",
    var aspectRatio: String = "1:1",
    var isPhotoEdit: Boolean = false,
    var referenceMediaRef: String? = null,
    var referenceImagePath: String = "",
) {
    var sources: List<WebSource> = emptyList()
    var planText: String = ""
    var builderDraft: String = ""
    var scenePrompt: String = userPrompt
    var expectedArabicText: String = ""
    var draftedHtml: String = ""
    var finalHtmlWithInlineImages: String = ""
    var plannedImageSlots: MutableList<ImageRenderJob> = mutableListOf()
    var renderedSlots: MutableMap<String, ImageRenderSlotResult> = linkedMapOf()
    var generatedImageRefs: MutableList<String> = mutableListOf()
    /**
     * Append-only ledger of ALL media refs and on-disk PNG paths created during this turn
     * (including superseded self-heal drafts and safety-blocked outputs) so cleanup NEVER
     * misses an orphaned file even after `generatedImageRefs.clear()`.
     */
    val allTrackedMediaRefs: MutableSet<String> = linkedSetOf()
    val allTrackedFilePaths: MutableSet<String> = linkedSetOf()
    var retriesUsed: Int = 0
    var lastCritiqueDefect: String = ""
    var finalReplyContent: String = ""
    var abortedReason: String = ""
    var abortedPhase: ImageGenPhase? = null
    val extras: MutableMap<String, Any> = linkedMapOf()

    fun recordRenderedSlot(result: ImageRenderSlotResult, replaceActiveRefs: Boolean = false) {
        if (result.savedMediaRef.isNotBlank()) allTrackedMediaRefs += result.savedMediaRef
        if (result.outPngPath.isNotBlank()) allTrackedFilePaths += result.outPngPath
        renderedSlots[result.slotId] = result
        if (result.savedMediaRef.isNotBlank()) {
            if (replaceActiveRefs) {
                generatedImageRefs.clear()
            }
            if (result.savedMediaRef !in generatedImageRefs) {
                generatedImageRefs += result.savedMediaRef
            }
        }
    }

    /**
     * Collects all tracked media refs and file paths eligible for deletion, excluding any explicitly kept active outputs.
     */
    fun collectCleanupTargets(
        keepActiveRefs: Set<String> = emptySet(),
        keepActivePaths: Set<String> = emptySet(),
    ): Pair<Set<String>, Set<String>> {
        val refs = linkedSetOf<String>()
        refs += allTrackedMediaRefs
        refs += generatedImageRefs
        renderedSlots.values.forEach { if (it.savedMediaRef.isNotBlank()) refs += it.savedMediaRef }
        refs.removeAll { it.isBlank() || it in keepActiveRefs }

        val paths = linkedSetOf<String>()
        paths += allTrackedFilePaths
        renderedSlots.values.forEach { if (it.outPngPath.isNotBlank()) paths += it.outPngPath }
        paths.removeAll { it.isBlank() || it in keepActivePaths }

        return refs to paths
    }

    /**
     * Purges all tracked generated files & media refs except [keepActiveRefs]/[keepActivePaths].
     * Guarantees `0` orphaned PNG files on disk after `BlockUnsafe`, abort, cancel, or superseded retry passes.
     */
    fun purgeTrackedFiles(
        deleteMediaRef: (String) -> Unit = {},
        keepActiveRefs: Set<String> = emptySet(),
        keepActivePaths: Set<String> = emptySet(),
    ): Int {
        val (refs, paths) = collectCleanupTargets(keepActiveRefs, keepActivePaths)
        var deleted = 0
        refs.forEach { ref ->
            runCatching { deleteMediaRef(ref) }
            deleted++
        }
        paths.forEach { path ->
            val f = File(path)
            if (f.isFile && runCatching { f.delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        allTrackedMediaRefs.retainAll(keepActiveRefs)
        allTrackedFilePaths.retainAll(keepActivePaths)
        return deleted
    }

    fun clearSensitiveData() {
        stickySystemPrompt = ""
        sources = emptyList()
        planText = ""
        builderDraft = ""
        scenePrompt = ""
        expectedArabicText = ""
        draftedHtml = ""
        finalHtmlWithInlineImages = ""
        plannedImageSlots.clear()
        renderedSlots.clear()
        generatedImageRefs.clear()
        allTrackedMediaRefs.clear()
        allTrackedFilePaths.clear()
        lastCritiqueDefect = ""
        finalReplyContent = ""
        extras.clear()
    }
}

/**
 * Unified pluggable stage abstraction for ALL Harmony multi-step capabilities.
 */
sealed interface AgentStage {
    val stageId: String
    val stepTitleEn: String
    val stepTitleAr: String
    val leaseReq: LeaseRequirement
    val requiredMemMb: Long
    val optionalSkippable: Boolean
    val timeoutMs: Long

    fun localizedTitle(isArabic: Boolean): String = if (isArabic) stepTitleAr else stepTitleEn

    data class LlmStage(
        override val stageId: String,
        override val stepTitleEn: String,
        override val stepTitleAr: String,
        val role: LlmRole,
        val requiresVision: Boolean = false,
        val preserveStickyPrefix: Boolean = true,
        override val optionalSkippable: Boolean = false,
        override val timeoutMs: Long = 45_000L,
        val buildMessages: (PipelineBlackboard) -> List<WireChatMessage>,
        val onComplete: (PipelineBlackboard, String) -> StageDirective,
    ) : AgentStage {
        override val leaseReq: LeaseRequirement = LeaseRequirement.ENGINE_RESIDENT
        override val requiredMemMb: Long = 0L
    }

    data class NetworkCpuStage(
        override val stageId: String,
        override val stepTitleEn: String,
        override val stepTitleAr: String,
        val suspendEngineIfLowMemMb: Long = 1_024L,
        override val optionalSkippable: Boolean = false,
        override val timeoutMs: Long = 35_000L,
        val execute: suspend (PipelineBlackboard, StepProgressSink) -> StageDirective,
    ) : AgentStage {
        override val leaseReq: LeaseRequirement = LeaseRequirement.NONE
        override val requiredMemMb: Long = 0L
    }

    data class ImageT2iStage(
        override val stageId: String,
        override val stepTitleEn: String,
        override val stepTitleAr: String,
        val slotsProvider: (PipelineBlackboard) -> List<ImageRenderJob>,
        override val requiredMemMb: Long = ImageHandoffLeasePolicy.DEFAULT_FLUX2_REQUIRED_MB,
        override val optionalSkippable: Boolean = false,
        override val timeoutMs: Long = 180_000L,
        val onBatchComplete: (PipelineBlackboard, List<ImageRenderSlotResult>) -> StageDirective = { bb, results ->
            val ok = results.filter { it.success }
            if (ok.isEmpty()) {
                val err = results.firstOrNull()?.errorMsg?.ifBlank { "Image generation failed" } ?: "Image generation failed"
                StageDirective.Abort(err, ImageGenPhase.FAILED)
            } else {
                val replaceRefs = bb.retriesUsed > 0 && ok.size == 1
                ok.forEach { res ->
                    bb.recordRenderedSlot(res, replaceActiveRefs = replaceRefs)
                }
                StageDirective.Continue
            }
        },
    ) : AgentStage {
        override val leaseReq: LeaseRequirement = LeaseRequirement.EXCLUSIVE_EPHEMERAL
    }

    data class ImageEditStage(
        override val stageId: String,
        override val stepTitleEn: String,
        override val stepTitleAr: String,
        val jobProvider: (PipelineBlackboard) -> ImageRenderJob,
        override val requiredMemMb: Long = ImageHandoffLeasePolicy.DEFAULT_FLUX2_REQUIRED_MB,
        override val optionalSkippable: Boolean = false,
        override val timeoutMs: Long = 180_000L,
        val onEditComplete: (PipelineBlackboard, ImageRenderSlotResult) -> StageDirective = { bb, res ->
            if (!res.success) {
                StageDirective.Abort(res.errorMsg.ifBlank { "Image edit failed" }, ImageGenPhase.FAILED)
            } else {
                bb.recordRenderedSlot(res, replaceActiveRefs = true)
                StageDirective.Continue
            }
        },
    ) : AgentStage {
        override val leaseReq: LeaseRequirement = LeaseRequirement.EXCLUSIVE_EPHEMERAL
    }

    /**
     * Future-proof pluggable ephemeral native worker slot (Neural Audio/TTS, Specialist Code/Math, BYOM worker).
     */
    data class ExtensibleNativeStage(
        override val stageId: String,
        override val stepTitleEn: String,
        override val stepTitleAr: String,
        val serviceClassName: String,
        val workerProcessSuffix: String,
        val msgRunWhat: Int,
        val msgCancelWhat: Int,
        val requiresVtcm: Boolean = true,
        val requiresVulkan: Boolean = false,
        override val requiredMemMb: Long,
        override val optionalSkippable: Boolean = false,
        override val timeoutMs: Long = 180_000L,
        val buildArgs: (PipelineBlackboard) -> Bundle,
        val onResult: (PipelineBlackboard, Bundle) -> StageDirective,
    ) : AgentStage {
        override val leaseReq: LeaseRequirement =
            if (requiresVtcm || requiresVulkan || requiredMemMb >= 1_536L) {
                LeaseRequirement.EXCLUSIVE_EPHEMERAL
            } else {
                LeaseRequirement.NONE
            }
    }
}

/**
 * Execution backend abstraction decoupled from Android framework singletons for deterministic JVM tests.
 */
interface HardwareLeaseExecutor {
    /**
     * When `true`, `:engine` suspend + authoritative post-suspend `/proc/meminfo` check + `:image`
     * PID-death wait + `:engine` resume are executed atomically inside `HarmonyEngineService` during
     * the ephemeral batch call itself. Setting `true` prevents aborting on stale pre-suspend
     * `MemAvailable` while Qwen4 (`~10 GB`) is still resident in RAM.
     */
    val defersSuspendAndMemCheckToService: Boolean get() = false

    fun readThermalAndBattery(): ThermalAndBatterySnapshot
    fun readMemAvailableMb(): Long

    /**
     * Suspends `:engine`. MUST pass `statePath = ""` (0-byte disk spill) when `isIncognito == true`.
     */
    suspend fun suspendEngine(isIncognito: Boolean): Boolean

    /**
     * Waits for ephemeral worker PID exit (`Binder.linkToDeath` + process check) before resuming `:engine`.
     */
    suspend fun awaitEphemeralWorkerDeath(workerProcessSuffix: String): Boolean

    /**
     * Resumes `:engine` (`statePath = ""` when `isIncognito == true`) with VTCM-busy backoff recovery.
     */
    suspend fun resumeEngine(isIncognito: Boolean): Boolean

    suspend fun runLlmStage(
        stage: AgentStage.LlmStage,
        messages: List<WireChatMessage>,
        blackboard: PipelineBlackboard,
    ): String

    suspend fun runEphemeralImageBatch(
        jobs: List<ImageRenderJob>,
        blackboard: PipelineBlackboard,
        onSlotProgress: (slotIdx: Int, step: Int, totalSteps: Int, previewRgb: ByteArray?, w: Int, h: Int) -> Unit,
    ): List<ImageRenderSlotResult>

    suspend fun runExtensibleNativeStage(
        stage: AgentStage.ExtensibleNativeStage,
        args: Bundle,
        blackboard: PipelineBlackboard,
    ): Bundle = Bundle.EMPTY

    fun cancelActiveNativeWork(runId: Long) {}

    /** Deletes a persisted/incognito generated media ref when safety-blocked, aborted, cancelled, or superseded. */
    fun deleteMediaRef(mediaRef: String) {}
}

data class PipelineRunResult(
    val runId: Long,
    val success: Boolean,
    val cancelled: Boolean = false,
    val deferredThermal: Boolean = false,
    val abortedPhase: ImageGenPhase? = null,
    val errorMessage: String = "",
    val steps: List<AgentStep> = emptyList(),
    val leaseHistory: List<HardwareLeaseState> = emptyList(),
    val executedStageIds: List<String> = emptyList(),
    val skippedStageIds: List<String> = emptyList(),
)

/**
 * Unified Sequential-Agent Hardware-Lease Scheduler (`#1074`).
 *
 * Guarantees:
 * - Single exclusive hardware lease (`Mutex`) across ALL sequential LLM, Research, Image T2I/Edit,
 *   and future native worker stages.
 * - Pre-transition thermal & battery governance between every stage (skipping `optionalSkippable`
 *   retries on `MODERATE` / `headroom >= 0.85f` / battery `< 15%`, deferring heavy NPU renders on `SEVERE`).
 * - Monotonic `runId` cancellation safe at every stage boundary, always cleaning up & restoring `:engine` to `IDLE`.
 * - Strict zero-disk Incognito discipline (`statePath = ""` suspend/resume + blackboard wipe).
 */
class HardwareLeaseScheduler(
    private val executor: HardwareLeaseExecutor,
) {
    private val leaseMutex = Mutex()
    private val runIdCounter = AtomicLong(0L)
    private val activeRunId = AtomicLong(0L)
    private val activeCancelled = AtomicBoolean(false)
    val leaseMachine = HardwareLeaseMachine()

    fun nextRunId(): Long = runIdCounter.incrementAndGet()

    fun cancelRun(runId: Long) {
        if (activeRunId.get() == runId) {
            activeCancelled.set(true)
            executor.cancelActiveNativeWork(runId)
        }
    }

    fun cancelActiveRun() {
        val id = activeRunId.get()
        if (id != 0L) {
            activeCancelled.set(true)
            executor.cancelActiveNativeWork(id)
        }
    }

    suspend fun run(
        stages: List<AgentStage>,
        blackboard: PipelineBlackboard,
        onStepsUpdated: (List<AgentStep>) -> Unit = {},
    ): PipelineRunResult = leaseMutex.withLock {
        val runId = blackboard.runId
        activeRunId.set(runId)
        activeCancelled.set(false)
        leaseMachine.resetToIdle()

        val queue = ArrayDeque<AgentStage>(stages)
        val steps = stages.map { st ->
            AgentStep(
                id = st.stageId,
                title = st.localizedTitle(blackboard.isArabicUi),
                status = AgentStepStatus.PENDING,
                leaseBadge = badgeFor(st.leaseReq),
            )
        }.toMutableList()
        val executedIds = mutableListOf<String>()
        val skippedIds = mutableListOf<String>()
        var engineSuspended = false
        var deferredThermal = false
        var abortedPhase: ImageGenPhase? = null
        var errorMessage = ""

        fun publishSteps() {
            onStepsUpdated(steps.toList())
        }

        fun upsertStep(
            stage: AgentStage,
            status: AgentStepStatus,
            detail: String = "",
            progressFraction: Float? = null,
            previewBytes: ByteArray? = null,
        ) {
            val idx = steps.indexOfFirst { it.id == stage.stageId }
            val updated = AgentStep(
                id = stage.stageId,
                title = stage.localizedTitle(blackboard.isArabicUi),
                detail = detail,
                status = status,
                progressFraction = progressFraction,
                previewBytes = previewBytes,
                leaseBadge = badgeFor(stage.leaseReq),
            )
            if (idx >= 0) {
                steps[idx] = updated
            } else {
                steps += updated
            }
            publishSteps()
        }

        publishSteps()
        leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)

        try {
            while (queue.isNotEmpty()) {
                if (activeCancelled.get()) {
                    leaseMachine.transitionTo(HardwareLeaseState.CANCELLED)
                    break
                }

                val stage = queue.removeFirst()

                // Mandatory inter-stage Thermal & Battery Governor check BEFORE every stage transition.
                // Evaluate pure hardware thermal/battery headroom (retriesUsed = 0) so authorized
                // retry stages aren't falsely shed on a cool device; MAX_AUTO_RETRIES is enforced by the critic.
                val thermalSnap = executor.readThermalAndBattery()
                val thermalPolicy = ImageOrchestrator.evaluateThermalAndBatteryPolicy(
                    snapshot = thermalSnap,
                    retriesUsed = 0,
                )

                if (thermalPolicy == ThermalRetryPolicy.DEFER_OVERHEATED) {
                    if (stage.optionalSkippable) {
                        skippedIds += stage.stageId
                        upsertStep(stage, AgentStepStatus.DONE, detail = "Skipped (device warm)")
                        continue
                    }
                    if (stage.leaseReq == LeaseRequirement.EXCLUSIVE_EPHEMERAL) {
                        deferredThermal = true
                        abortedPhase = ImageGenPhase.DEFERRED_THERMAL
                        errorMessage = if (blackboard.isArabicUi) {
                            "جهازك دافئ حالياً — اتركه يبرد قليلاً قبل إنشاء صورة أخرى."
                        } else {
                            "Your phone is warm right now — let it cool down briefly before creating another image."
                        }
                        upsertStep(stage, AgentStepStatus.FAILED, detail = errorMessage)
                        leaseMachine.transitionTo(HardwareLeaseState.FAILED)
                        break
                    }
                } else if (thermalPolicy == ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY && stage.optionalSkippable) {
                    skippedIds += stage.stageId
                    upsertStep(stage, AgentStepStatus.DONE, detail = "Skipped (thermal/battery guard)")
                    continue
                }

                upsertStep(stage, AgentStepStatus.RUNNING, progressFraction = 0.05f)
                executedIds += stage.stageId

                val directive: StageDirective = when (stage) {
                    is AgentStage.NetworkCpuStage -> {
                        val lowMemSuspend = !executor.defersSuspendAndMemCheckToService &&
                            stage.suspendEngineIfLowMemMb > 0L &&
                            executor.readMemAvailableMb() < stage.suspendEngineIfLowMemMb
                        if (lowMemSuspend && !engineSuspended) {
                            leaseMachine.transitionTo(HardwareLeaseState.SUSPENDING)
                            if (executor.suspendEngine(blackboard.isIncognito)) {
                                engineSuspended = true
                            }
                            leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
                        }
                        val sink = StepProgressSink { detail, frac, preview ->
                            upsertStep(stage, AgentStepStatus.RUNNING, detail, frac, preview)
                        }
                        withTimeout(stage.timeoutMs) { stage.execute(blackboard, sink) }
                    }

                    is AgentStage.LlmStage -> {
                        if (engineSuspended) {
                            leaseMachine.transitionTo(HardwareLeaseState.RESUMING)
                            executor.resumeEngine(blackboard.isIncognito)
                            engineSuspended = false
                            leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
                        }
                        val msgs = stage.buildMessages(blackboard)
                        val out = withTimeout(stage.timeoutMs) {
                            executor.runLlmStage(stage, msgs, blackboard)
                        }
                        stage.onComplete(blackboard, out)
                    }

                    is AgentStage.ImageT2iStage -> {
                        val jobs = stage.slotsProvider(blackboard).take(MAX_BATCHED_IMAGE_SLOTS)
                        if (jobs.isEmpty()) {
                            StageDirective.Continue
                        } else {
                            runExclusiveEphemeral(
                                stage = stage,
                                workerProcessSuffix = IMAGE_WORKER_SUFFIX,
                                isIncognito = blackboard.isIncognito,
                                alreadySuspended = engineSuspended,
                                markSuspended = { engineSuspended = it },
                                onError = { msg -> StageDirective.Abort(msg, ImageGenPhase.FAILED) },
                            ) {
                                val results = withTimeout(stage.timeoutMs) {
                                    executor.runEphemeralImageBatch(jobs, blackboard) { slotIdx, step, total, rgb, _, _ ->
                                        val frac = ((slotIdx.toFloat() + (step.toFloat() / total.coerceAtLeast(1))) / jobs.size.coerceAtLeast(1))
                                            .coerceIn(0.05f, 0.95f)
                                        upsertStep(
                                            stage = stage,
                                            status = AgentStepStatus.RUNNING,
                                            detail = "Step $step/$total",
                                            progressFraction = frac,
                                            previewBytes = rgb,
                                        )
                                    }
                                }
                                stage.onBatchComplete(blackboard, results)
                            }
                        }
                    }

                    is AgentStage.ImageEditStage -> {
                        val job = stage.jobProvider(blackboard)
                        runExclusiveEphemeral(
                            stage = stage,
                            workerProcessSuffix = IMAGE_WORKER_SUFFIX,
                            isIncognito = blackboard.isIncognito,
                            alreadySuspended = engineSuspended,
                            markSuspended = { engineSuspended = it },
                            onError = { msg -> StageDirective.Abort(msg, ImageGenPhase.FAILED) },
                        ) {
                            val results = withTimeout(stage.timeoutMs) {
                                executor.runEphemeralImageBatch(listOf(job), blackboard) { _, step, total, rgb, _, _ ->
                                    val frac = (step.toFloat() / total.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                                    upsertStep(
                                        stage = stage,
                                        status = AgentStepStatus.RUNNING,
                                        detail = "Step $step/$total",
                                        progressFraction = frac,
                                        previewBytes = rgb,
                                    )
                                }
                            }
                            val first = results.firstOrNull()
                                ?: ImageRenderSlotResult(job.slotId, success = false, errorMsg = "Empty edit result")
                            stage.onEditComplete(blackboard, first)
                        }
                    }

                    is AgentStage.ExtensibleNativeStage -> {
                        val args = stage.buildArgs(blackboard)
                        if (stage.leaseReq == LeaseRequirement.EXCLUSIVE_EPHEMERAL) {
                            runExclusiveEphemeral(
                                stage = stage,
                                workerProcessSuffix = stage.workerProcessSuffix,
                                isIncognito = blackboard.isIncognito,
                                alreadySuspended = engineSuspended,
                                markSuspended = { engineSuspended = it },
                                onError = { msg -> StageDirective.Abort(msg, ImageGenPhase.FAILED) },
                            ) {
                                val res = withTimeout(stage.timeoutMs) {
                                    executor.runExtensibleNativeStage(stage, args, blackboard)
                                }
                                stage.onResult(blackboard, res)
                            }
                        } else {
                            val res = withTimeout(stage.timeoutMs) {
                                executor.runExtensibleNativeStage(stage, args, blackboard)
                            }
                            stage.onResult(blackboard, res)
                        }
                    }
                }

                if (activeCancelled.get()) {
                    upsertStep(stage, AgentStepStatus.FAILED, detail = "Cancelled")
                    leaseMachine.transitionTo(HardwareLeaseState.CANCELLED)
                    break
                }

                when (directive) {
                    StageDirective.Continue -> {
                        upsertStep(stage, AgentStepStatus.DONE, progressFraction = 1.0f)
                    }
                    is StageDirective.SkipTo -> {
                        upsertStep(stage, AgentStepStatus.DONE, progressFraction = 1.0f)
                        while (queue.isNotEmpty() && queue.first().stageId != directive.stageId) {
                            val dropped = queue.removeFirst()
                            skippedIds += dropped.stageId
                        }
                    }
                    is StageDirective.InsertNext -> {
                        upsertStep(stage, AgentStepStatus.DONE, progressFraction = 1.0f)
                        queue.addFirst(directive.stage)
                    }
                    is StageDirective.InsertAllNext -> {
                        upsertStep(stage, AgentStepStatus.DONE, progressFraction = 1.0f)
                        for (s in directive.stages.asReversed()) {
                            queue.addFirst(s)
                        }
                    }
                    is StageDirective.Abort -> {
                        errorMessage = directive.reason
                        abortedPhase = directive.phase
                        blackboard.abortedReason = directive.reason
                        blackboard.abortedPhase = directive.phase
                        upsertStep(stage, AgentStepStatus.FAILED, detail = directive.reason)
                        leaseMachine.transitionTo(HardwareLeaseState.FAILED)
                        break
                    }
                }
            }
        } catch (ce: CancellationException) {
            activeCancelled.set(true)
            leaseMachine.transitionTo(HardwareLeaseState.CANCELLED)
        } catch (t: Throwable) {
            errorMessage = t.message ?: "Pipeline stage failed"
            abortedPhase = ImageGenPhase.FAILED
            blackboard.abortedReason = errorMessage
            leaseMachine.transitionTo(HardwareLeaseState.FAILED)
        } finally {
            // Mandatory cleanup: guarantee `:engine` resumes cleanly and lease returns to IDLE
            if (engineSuspended) {
                runCatching {
                    if (leaseMachine.state == HardwareLeaseState.RUNNING_EPHEMERAL) {
                        leaseMachine.transitionTo(HardwareLeaseState.AWAITING_PID_DEATH)
                    }
                    executor.awaitEphemeralWorkerDeath(IMAGE_WORKER_SUFFIX)
                    leaseMachine.transitionTo(HardwareLeaseState.RESUMING)
                    executor.resumeEngine(blackboard.isIncognito)
                }
                engineSuspended = false
            }
            leaseMachine.resetToIdle()
            activeRunId.compareAndSet(runId, 0L)
        }

        val wasCancelled = activeCancelled.get()
        val ok = !wasCancelled && !deferredThermal && errorMessage.isBlank()
        // Fail-closed disk hygiene: purge ALL tracked PNGs on abort/BlockUnsafe/cancel,
        // and purge any superseded self-heal draft PNGs on success (keeping only accepted outputs).
        if (!ok) {
            blackboard.purgeTrackedFiles(deleteMediaRef = executor::deleteMediaRef)
        } else {
            val activeRefs = blackboard.generatedImageRefs.toSet()
            val activePaths = blackboard.renderedSlots.values
                .filter { it.savedMediaRef.isBlank() || it.savedMediaRef in activeRefs }
                .mapNotNull { it.outPngPath.takeIf { p -> p.isNotBlank() } }
                .toSet()
            blackboard.purgeTrackedFiles(
                deleteMediaRef = executor::deleteMediaRef,
                keepActiveRefs = activeRefs,
                keepActivePaths = activePaths,
            )
        }
        PipelineRunResult(
            runId = runId,
            success = ok,
            cancelled = wasCancelled,
            deferredThermal = deferredThermal,
            abortedPhase = abortedPhase,
            errorMessage = errorMessage,
            steps = steps.toList(),
            leaseHistory = leaseMachine.history,
            executedStageIds = executedIds.toList(),
            skippedStageIds = skippedIds.toList(),
        )
    }

    private suspend fun runExclusiveEphemeral(
        stage: AgentStage,
        workerProcessSuffix: String,
        isIncognito: Boolean,
        alreadySuspended: Boolean,
        markSuspended: (Boolean) -> Unit,
        onError: (String) -> StageDirective,
        block: suspend () -> StageDirective,
    ): StageDirective {
        if (!alreadySuspended) {
            leaseMachine.transitionTo(HardwareLeaseState.SUSPENDING)
            val suspended = executor.suspendEngine(isIncognito)
            if (!suspended) {
                return onError("Could not suspend Qwen4 engine cleanly before ephemeral stage")
            }
            markSuspended(true)
        }

        leaseMachine.transitionTo(HardwareLeaseState.VERIFYING_MEM_AVAIL)
        if (!executor.defersSuspendAndMemCheckToService) {
            val memAvail = executor.readMemAvailableMb()
            val memCheck = ImageHandoffLeasePolicy.evaluateMemAvailable(
                memAvailMb = memAvail,
                requiredImageMb = stage.requiredMemMb,
            )
            if (!memCheck.allowed) {
                leaseMachine.transitionTo(HardwareLeaseState.RESUMING)
                executor.resumeEngine(isIncognito)
                markSuspended(false)
                leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
                return onError(memCheck.reason)
            }
        }

        leaseMachine.transitionTo(HardwareLeaseState.RUNNING_EPHEMERAL)
        return try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            onError(t.message ?: "Ephemeral worker crashed unexpectedly")
        } finally {
            // Unconditionally wait for ephemeral PID death and resume `:engine` so lease never wedges!
            leaseMachine.transitionTo(HardwareLeaseState.AWAITING_PID_DEATH)
            runCatching { executor.awaitEphemeralWorkerDeath(workerProcessSuffix) }
            leaseMachine.transitionTo(HardwareLeaseState.RESUMING)
            runCatching { executor.resumeEngine(isIncognito) }
            markSuspended(false)
            leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
        }
    }

    companion object {
        const val MAX_BATCHED_IMAGE_SLOTS: Int = 2
        const val IMAGE_WORKER_SUFFIX: String = ":image"

        private fun badgeFor(req: LeaseRequirement): String = when (req) {
            LeaseRequirement.NONE -> "CPU/Web"
            LeaseRequirement.ENGINE_RESIDENT -> "NPU · Qwen4"
            LeaseRequirement.EXCLUSIVE_EPHEMERAL -> "Exclusive NPU Lease"
        }
    }
}
