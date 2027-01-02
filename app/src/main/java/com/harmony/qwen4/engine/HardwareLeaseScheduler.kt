// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import com.harmony.qwen4.agent.CuaExecutionMode
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AgentStepStatus
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.ImageOrchestrator
import com.harmony.qwen4.data.ThermalAndBatterySnapshot
import com.harmony.qwen4.data.ThermalRetryPolicy
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.data.WireChatMessage
import com.harmony.qwen4.ocr.WaraqaOcrService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max

/**
 * Hardware exclusivity requirement for any sequential [AgentStage] or multimodal pillar.
 */
enum class LeaseRequirement {
    /** `:app` CPU/network work only; `:engine` stays warm in idle-DCVS unless MemAvail is critically low. */
    NONE,

    /** `:engine` owns Hexagon VTCM+HMX + Vulkan and preserves `.q4state` v2 + sticky L0 `Q4PC` prefix. */
    ENGINE_RESIDENT,

    /**
     * `:engine` triggers an elastic shrink (`POST /v1/harmony/shrink` + `POST /api/trim`) BEFORE
     * the stage maps memory (e.g., Vision `27L ViT` on `<= 12 GB` or Voice on `12 GB`), without
     * requiring full `:engine` suspend/teardown.
     */
    SHRINK_LLM_BEFORE_LOAD,

    /**
     * Strict 8 GB sequential turn-taking lease (e.g., Voice ASR/TTS phases): shrink/pause LLM
     * elastic chunks, map ONLY one sibling component at a time, and unload it before LLM resumes.
     */
    TURN_TAKING_EXCLUSIVE,

    /** `:engine` MUST suspend -> release VTCM/Vulkan/DMA-BUF -> ephemeral worker executes -> PID killed -> resume. */
    EXCLUSIVE_EPHEMERAL,
}

/**
 * Voice session telemetry registered with [HardwareLeaseScheduler].
 * On 16 GB+ devices with healthy headroom (`GAP-A02`), voice remains [LeaseRequirement.NONE]
 * (zero Qwen4 NPU eviction). On 12 GB and 8 GB devices, records the active RAM-tier lease mode
 * ([LeaseRequirement.SHRINK_LLM_BEFORE_LOAD] / [LeaseRequirement.TURN_TAKING_EXCLUSIVE]).
 */
data class CpuVoiceLeaseSnapshot(
    val active: Boolean = false,
    val threads: Int = 0,
    val leaseRequirement: LeaseRequirement = LeaseRequirement.NONE,
    val updatedAtMs: Long = 0L,
    val ramTier: DeviceRamTier = DeviceRamTier.TIER_16GB_PLUS,
    val voicePhase: VoiceTurnPhase = VoiceTurnPhase.IDLE,
)

enum class LlmRole {
    PLANNER,
    PROMPT_ARCHITECT,
    BUILDER,
    CRITIC_TEXT,
    VIT_ANATOMY_CRITIC,
    HTML_DRAFTER,
    CUA_PLANNER,
    CUA_VISUAL_GROUNDER,
}

/**
 * Deterministic Single-Accelerator Lease FSM with fail-closed `FAULT_RECONCILE` latch.
 *
 * Core operational cycle:
 *   `IDLE -> RUNNING_STAGE -> SUSPENDING -> VERIFYING_MEM_AVAIL -> RUNNING_EPHEMERAL
 *    -> AWAITING_PID_DEATH -> RESUMING -> RUNNING_STAGE | IDLE`
 *
 * Any uncertain teardown, mid-suspend failure, unconfirmed `:image` PID death, or unverified
 * `:engine` release proof transitions to `FAULT_RECONCILE`, blocking all new dispatches until an
 * explicit reconciliation probe confirms healthy hardware state.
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
    FAULT_RECONCILE("FAULT_RECONCILE"),
}

/**
 * Authoritative probe evidence required to unlock a latched `FAULT_RECONCILE` state back to `IDLE`.
 */
data class FaultReconcileProbe(
    val workerPidGone: Boolean,
    val memAvailMb: Long,
    val minReboundMemMb: Long,
    val engineHealthOk: Boolean,
    val observedOwnerEpoch: Long = 0L,
    val releaseProofComplete: Boolean = true,
) {
    val memRebounded: Boolean
        get() = memAvailMb >= minReboundMemMb.coerceAtLeast(0L)

    val isReconciled: Boolean
        get() = workerPidGone && memRebounded && engineHealthOk && releaseProofComplete
}

data class FaultReconcileResult(
    val unlockedToIdle: Boolean,
    val probe: FaultReconcileProbe,
    val reason: String = "",
)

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
            HardwareLeaseState.FAULT_RECONCILE,
        )
        HardwareLeaseState.SUSPENDING -> to in setOf(
            HardwareLeaseState.VERIFYING_MEM_AVAIL,
            HardwareLeaseState.RUNNING_STAGE,
            HardwareLeaseState.RESUMING,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
            HardwareLeaseState.FAULT_RECONCILE,
        )
        HardwareLeaseState.VERIFYING_MEM_AVAIL -> to in setOf(
            HardwareLeaseState.RUNNING_EPHEMERAL,
            HardwareLeaseState.RESUMING,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
            HardwareLeaseState.FAULT_RECONCILE,
        )
        HardwareLeaseState.RUNNING_EPHEMERAL -> to in setOf(
            HardwareLeaseState.AWAITING_PID_DEATH,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
            HardwareLeaseState.FAULT_RECONCILE,
        )
        HardwareLeaseState.AWAITING_PID_DEATH -> to in setOf(
            HardwareLeaseState.RESUMING,
            HardwareLeaseState.IDLE,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
            HardwareLeaseState.FAULT_RECONCILE,
        )
        HardwareLeaseState.RESUMING -> to in setOf(
            HardwareLeaseState.RUNNING_STAGE,
            HardwareLeaseState.IDLE,
            HardwareLeaseState.CANCELLED,
            HardwareLeaseState.FAILED,
            HardwareLeaseState.FAULT_RECONCILE,
        )
        HardwareLeaseState.CANCELLED, HardwareLeaseState.FAILED -> to in setOf(
            HardwareLeaseState.IDLE,
            HardwareLeaseState.FAULT_RECONCILE,
        )
        // Latch-closed: NEVER unlocks via normal transitionTo() — requires explicit reconcile probe!
        HardwareLeaseState.FAULT_RECONCILE -> false
    }
}

class HardwareLeaseMachine {
    @Volatile
    var state: HardwareLeaseState = HardwareLeaseState.IDLE
        private set

    @Volatile
    var lastFaultReason: String = ""
        private set

    val isFaultLatched: Boolean
        get() = state == HardwareLeaseState.FAULT_RECONCILE

    private val _history = mutableListOf(HardwareLeaseState.IDLE)
    val history: List<HardwareLeaseState>
        @Synchronized get() = _history.toList()

    @Synchronized
    fun transitionTo(next: HardwareLeaseState): Boolean {
        if (!HardwareLeaseMachinePolicy.isValidTransition(state, next)) return false
        state = next
        _history += next
        return true
    }

    /**
     * Latches the lease machine closed into `FAULT_RECONCILE`. Once latched, `resetToIdle()`
     * and `transitionTo(...)` refuse all transitions until [unlockFromFaultReconcile] passes.
     */
    @Synchronized
    fun latchFaultReconcile(reason: String) {
        lastFaultReason = reason.trim().ifBlank { "Uncertain hardware lease teardown" }
        if (state != HardwareLeaseState.FAULT_RECONCILE) {
            state = HardwareLeaseState.FAULT_RECONCILE
            _history += HardwareLeaseState.FAULT_RECONCILE
        }
    }

    /**
     * Explicitly unlocks `FAULT_RECONCILE -> IDLE` ONLY when [probe] proves worker PID death,
     * `/proc/meminfo` `MemAvailable` rebound, and `:engine` health/release proof.
     */
    @Synchronized
    fun unlockFromFaultReconcile(probe: FaultReconcileProbe): Boolean {
        if (state != HardwareLeaseState.FAULT_RECONCILE) return true
        if (!probe.isReconciled) return false
        state = HardwareLeaseState.IDLE
        lastFaultReason = ""
        _history += HardwareLeaseState.IDLE
        return true
    }

    @Synchronized
    fun resetToIdle(): Boolean {
        // Fail-closed invariant (#327): strictly honor HardwareLeaseMachinePolicy.
        // NEVER silently clear FAULT_RECONCILE or bypass valid transition edges from active
        // non-terminal states (SUSPENDING / VERIFYING_MEM_AVAIL / RUNNING_EPHEMERAL).
        if (state == HardwareLeaseState.IDLE) return true
        return transitionTo(HardwareLeaseState.IDLE)
    }
}

internal fun defaultMonotonicClockNs(): Long =
    runCatching { SystemClock.elapsedRealtimeNanos() }.getOrElse { System.nanoTime() }

internal fun defaultMonotonicClockMs(): Long = defaultMonotonicClockNs() / 1_000_000L

/**
 * Non-refundable monotonic cross-stage execution budget (`SystemClock.elapsedRealtimeNanos()` on
 * Android, injectable clock for deterministic JVM unit tests).
 *
 * A single monotonic deadline spans ALL stages + retries: retries, thermal pauses, and suspend/resume
 * handoffs NEVER refund elapsed wall time.
 */
class NonRefundableExecutionBudget(
    val totalBudgetMs: Long,
    private val clockNs: () -> Long = ::defaultMonotonicClockNs,
) {
    private val safeTotalMs: Long = totalBudgetMs.coerceAtLeast(0L)
    private val startNs: Long = clockNs()
    private var maxObservedElapsedNs: Long = 0L

    @Synchronized
    fun elapsedMs(): Long {
        val rawDelta = (clockNs() - startNs).coerceAtLeast(0L)
        if (rawDelta > maxObservedElapsedNs) {
            maxObservedElapsedNs = rawDelta
        }
        return maxObservedElapsedNs / 1_000_000L
    }

    fun remainingMs(): Long = (safeTotalMs - elapsedMs()).coerceAtLeast(0L)

    fun isExhausted(): Boolean = remainingMs() <= 0L

    fun clampedStageTimeoutMs(stageCapMs: Long): Long =
        remainingMs().coerceAtMost(stageCapMs.coerceAtLeast(0L))
}

data class ThermalGateSample(
    val thermalStatus: Int,
    val headroom30s: Float,
    val sampledAtMs: Long,
    val severeThreshold: Float = EarnedRecoveryThermalGate.BLOCK_HEADROOM_THRESHOLD,
    val reopenThreshold: Float = EarnedRecoveryThermalGate.REOPEN_HEADROOM_THRESHOLD,
    val batteryTempC: Float = Float.NaN,
)

data class ThermalGateDecision(
    val allowHeavyStage: Boolean,
    val blockedReason: String = "",
    val recoveryElapsedMs: Long = 0L,
    val recoveryRequiredMs: Long = EarnedRecoveryThermalGate.EARNED_RECOVERY_WINDOW_MS,
)

/**
 * Asymmetric 5 s Earned-Recovery Thermal Hysteresis Gate:
 * - Immediately blocks heavy `EXCLUSIVE_EPHEMERAL` stages on thermal pressure (`headroom >= 1.0f`
 *   or `SEVERE`+), stale samples (`ageMs > 1,500 ms`), or conflicting/decreasing clocks.
 * - Requires earned reopening: `headroom <= 0.80f` sustained continuously for `>= 5,000 ms` of
 *   fresh (`<= 1,500 ms`), monotonic samples before reopening.
 */
class EarnedRecoveryThermalGate(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
) {
    @Volatile
    var isBlocked: Boolean = false
        private set

    private var lastAcceptedSampleMs: Long = Long.MIN_VALUE
    private var recoveryStartMs: Long? = null
    private var lastRecoverySampleMs: Long = Long.MIN_VALUE

    @Synchronized
    fun evaluate(
        sample: ThermalGateSample,
        nowMs: Long = clockMs(),
    ): ThermalGateDecision {
        // 1. Reject decreasing or future-skewed conflicting clocks immediately
        if (sample.sampledAtMs < lastAcceptedSampleMs || sample.sampledAtMs > nowMs + MAX_FUTURE_SKEW_MS) {
            isBlocked = true
            recoveryStartMs = null
            lastRecoverySampleMs = Long.MIN_VALUE
            return ThermalGateDecision(
                allowHeavyStage = false,
                blockedReason = "conflicting_or_non_monotonic_clock",
            )
        }

        // 2. Reject stale thermal telemetry (> 1,500 ms old) immediately
        val ageMs = nowMs - sample.sampledAtMs
        if (ageMs > MAX_SAMPLE_AGE_MS) {
            isBlocked = true
            recoveryStartMs = null
            lastRecoverySampleMs = Long.MIN_VALUE
            return ThermalGateDecision(
                allowHeavyStage = false,
                blockedReason = "stale_thermal_sample",
            )
        }

        val prevAcceptedMs = lastAcceptedSampleMs
        lastAcceptedSampleMs = sample.sampledAtMs

        // 3. Immediate block on invalid/negative headroom or thermal pressure (API 35+ calibrated thresholds).
        // When `PowerManager.getThermalHeadroom(30)` returns `Float.NaN` (sensor unavailable / cold boot /
        // unsupported HAL), fall back conservatively to `thermalStatus >= THERMAL_STATUS_MODERATE` and
        // optional `batteryTempC` instead of permanently locking out image generation on cold devices.
        val severeThreshold = sample.severeThreshold
            .takeIf { it.isFinite() && it > 0.1f } ?: BLOCK_HEADROOM_THRESHOLD
        val reopenThreshold = sample.reopenThreshold
            .takeIf { it.isFinite() && it > 0.05f && it < severeThreshold } ?: REOPEN_HEADROOM_THRESHOLD
        val headroomUnavailable = sample.headroom30s.isNaN()
        val invalidHeadroom = !headroomUnavailable && !ThermalTelemetryCache.isValidHeadroom(sample.headroom30s)
        val highBatteryTemp = sample.batteryTempC.isFinite() && sample.batteryTempC >= BLOCK_BATTERY_TEMP_C
        val highPressure = invalidHeadroom ||
            highBatteryTemp ||
            if (headroomUnavailable) {
                sample.thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
            } else {
                sample.headroom30s >= severeThreshold ||
                    sample.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
            }
        if (highPressure) {
            isBlocked = true
            recoveryStartMs = null
            lastRecoverySampleMs = Long.MIN_VALUE
            return ThermalGateDecision(
                allowHeavyStage = false,
                blockedReason = "thermal_pressure",
            )
        }

        // 4. Asymmetric earned recovery when previously blocked
        if (isBlocked) {
            val batteryCooled = !sample.batteryTempC.isFinite() || sample.batteryTempC <= REOPEN_BATTERY_TEMP_C
            val cooledEnough = batteryCooled && if (headroomUnavailable) {
                sample.thermalStatus < PowerManager.THERMAL_STATUS_MODERATE
            } else {
                sample.headroom30s <= reopenThreshold &&
                    sample.thermalStatus < PowerManager.THERMAL_STATUS_SEVERE
            }
            if (!cooledEnough) {
                recoveryStartMs = null
                lastRecoverySampleMs = Long.MIN_VALUE
                return ThermalGateDecision(
                    allowHeavyStage = false,
                    blockedReason = "hysteresis_deadband",
                )
            }
            // Enforce continuous fresh monitoring during earned recovery: a single unmonitored gap
            // (>= MAX_RECOVERY_GAP_MS) resets the 5 s sustained-cool window (#200).
            if (recoveryStartMs != null &&
                lastRecoverySampleMs != Long.MIN_VALUE &&
                (sample.sampledAtMs - lastRecoverySampleMs) >= MAX_RECOVERY_GAP_MS
            ) {
                recoveryStartMs = sample.sampledAtMs
            } else if (recoveryStartMs == null && prevAcceptedMs != Long.MIN_VALUE) {
                recoveryStartMs = sample.sampledAtMs
            }
            val start = recoveryStartMs ?: sample.sampledAtMs.also { recoveryStartMs = it }
            lastRecoverySampleMs = sample.sampledAtMs
            val sustained = (sample.sampledAtMs - start).coerceAtLeast(0L)
            if (sustained >= EARNED_RECOVERY_WINDOW_MS) {
                isBlocked = false
                recoveryStartMs = null
                lastRecoverySampleMs = Long.MIN_VALUE
                return ThermalGateDecision(
                    allowHeavyStage = true,
                    recoveryElapsedMs = sustained,
                )
            }
            return ThermalGateDecision(
                allowHeavyStage = false,
                blockedReason = "earned_recovery_pending",
                recoveryElapsedMs = sustained,
            )
        }

        return ThermalGateDecision(allowHeavyStage = true)
    }

    companion object {
        const val BLOCK_HEADROOM_THRESHOLD: Float = 1.0f
        const val REOPEN_HEADROOM_THRESHOLD: Float = 0.80f
        const val BLOCK_BATTERY_TEMP_C: Float = 43.0f
        const val REOPEN_BATTERY_TEMP_C: Float = 40.0f
        const val MAX_SAMPLE_AGE_MS: Long = 1_500L
        const val EARNED_RECOVERY_WINDOW_MS: Long = 5_000L
        const val MAX_RECOVERY_GAP_MS: Long = EARNED_RECOVERY_WINDOW_MS
        const val MAX_FUTURE_SKEW_MS: Long = 50L
    }
}

/**
 * Context-separated ETA key (`stageKind`, `modelId`, `resBucket` in `{512, 768, 1024}`)
 * containing ZERO prompt text or user PII.
 */
data class StageEtaKey(
    val stageKind: String,
    val modelId: String,
    val resBucket: Int,
) {
    companion object {
        fun bucketResolution(width: Int, height: Int): Int {
            val dim = max(width, height)
            return when {
                dim <= 640 -> 512
                dim <= 896 -> 768
                else -> 1024
            }
        }
    }
}

/**
 * In-RAM cold-start Peak-EWMA + empirical `p90` stage duration estimator (`0` prompt PII, `0` disk):
 * - Keyed by `(stageKind, modelId, resBucket)` (`512`, `768`, `1024`).
 * - Requires `minSamples = 3` non-expired (`ttlMs = 30 min`) successful observations before emitting an ETA.
 * - Critical invariant: failures and cancellations **invalidate** the sample group rather than recording
 *   a fast error duration (never reward fast failures with artificially short ETAs!).
 */
class StageEtaEstimator(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val minSamples: Int = DEFAULT_MIN_SAMPLES,
    val ttlMs: Long = DEFAULT_TTL_MS,
    val maxWindowSamples: Int = 32,
    val ewmaDecayMs: Long = 60_000L,
) {
    private data class TimedSample(val durationMs: Long, val recordedAtMs: Long)

    private class BucketState {
        val samples = ArrayDeque<TimedSample>()
        var peakEwmaMs: Double = 0.0
        var lastUpdateMs: Long = Long.MIN_VALUE
    }

    private val buckets = HashMap<StageEtaKey, BucketState>()

    @Synchronized
    fun recordSuccess(
        key: StageEtaKey,
        durationMs: Long,
        nowMs: Long = clockMs(),
    ) {
        val safeDur = durationMs.coerceAtLeast(1L)
        val b = buckets.getOrPut(key) { BucketState() }
        pruneExpired(b, nowMs)
        if (b.samples.isEmpty() || b.lastUpdateMs == Long.MIN_VALUE) {
            b.peakEwmaMs = safeDur.toDouble()
        } else {
            val dt = (nowMs - b.lastUpdateMs).coerceAtLeast(0L).toDouble()
            if (safeDur.toDouble() > b.peakEwmaMs) {
                // Finagle Peak-EWMA: immediately jump upward on latency spikes
                b.peakEwmaMs = safeDur.toDouble()
            } else {
                val weight = exp(-dt / ewmaDecayMs.coerceAtLeast(1L).toDouble())
                b.peakEwmaMs = b.peakEwmaMs * weight + safeDur.toDouble() * (1.0 - weight)
            }
        }
        b.lastUpdateMs = nowMs
        b.samples.addLast(TimedSample(safeDur, nowMs))
        while (b.samples.size > maxWindowSamples) {
            b.samples.removeFirst()
        }
    }

    /**
     * Invalidates the sample group on failure or cancellation so fast errors NEVER pollute ETA.
     */
    @Synchronized
    fun recordFailureOrCancel(key: StageEtaKey) {
        buckets.remove(key)
    }

    @Synchronized
    fun sampleCount(key: StageEtaKey, nowMs: Long = clockMs()): Int {
        val b = buckets[key] ?: return 0
        pruneExpired(b, nowMs)
        return b.samples.size
    }

    @Synchronized
    fun estimateTotalDurationMs(key: StageEtaKey, nowMs: Long = clockMs()): Long? {
        val b = buckets[key] ?: return null
        pruneExpired(b, nowMs)
        val requiredSamples = minSamples.coerceAtLeast(1)
        if (b.samples.isEmpty() || b.samples.size < requiredSamples) return null
        val sorted = b.samples.map { it.durationMs }.sorted()
        if (sorted.isEmpty()) return null
        val p90Idx = (ceil(0.90 * sorted.size).toInt() - 1).coerceIn(0, sorted.lastIndex)
        val p90Ms = sorted[p90Idx]
        return max(b.peakEwmaMs.toLong(), p90Ms)
    }

    fun estimateRemainingMs(
        key: StageEtaKey,
        elapsedMs: Long,
        nowMs: Long = clockMs(),
    ): Long? {
        val total = estimateTotalDurationMs(key, nowMs) ?: return null
        return (total - elapsedMs.coerceAtLeast(0L)).coerceAtLeast(0L)
    }

    private fun pruneExpired(b: BucketState, nowMs: Long) {
        while (b.samples.isNotEmpty() && (nowMs - b.samples.first().recordedAtMs) > ttlMs) {
            b.samples.removeFirst()
        }
        if (b.samples.isEmpty()) {
            b.peakEwmaMs = 0.0
            b.lastUpdateMs = Long.MIN_VALUE
        }
    }

    companion object {
        const val DEFAULT_MIN_SAMPLES: Int = 3
        const val DEFAULT_TTL_MS: Long = 30L * 60_000L

        fun formatEtaLabel(remainingMs: Long?, isArabic: Boolean = false): String {
            if (remainingMs == null || remainingMs <= 0L) return ""
            val secs = ((remainingMs + 999L) / 1_000L).coerceAtLeast(1L)
            return if (isArabic) "~$secs ث متبقية" else "~$secs s left"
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
    val flux2StudioConfig: com.harmony.qwen4.image.Flux2StudioConfig? = null,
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

    /**
     * Explicit Play-safe WebView CUA execution stage (autonomous approved or Teach / Guide Mode)
     * with real low-memory engine suspend guard (`suspendEngineIfLowMemMb = 1_024L` default) so
     * sandboxed WebView tabs never trigger LMKD kills when physical `MemAvailable` dips below 1 GiB.
     */
    data class CuaStepStage(
        override val stageId: String,
        override val stepTitleEn: String,
        override val stepTitleAr: String,
        val targetUrl: String,
        val executionMode: CuaExecutionMode = CuaExecutionMode.AUTONOMOUS_APPROVED,
        val suspendEngineIfLowMemMb: Long = HardwareLeaseScheduler.DEFAULT_CUA_LOW_MEM_SUSPEND_MB,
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
     * Total physical DRAM in MiB (`ActivityManager.MemoryInfo.totalMem` / `/proc/meminfo` `MemTotal`).
     * Defaults to `0L` (`TIER_16GB_PLUS` fallback) for legacy unit-test fakes that do not simulate RAM tiers.
     */
    fun readTotalPhysicalRamMb(): Long = 0L

    /**
     * Returns `(swapTotalMb, swapFreeMb)` from `/proc/meminfo` (`swapFreeMb = -1L` when unavailable).
     */
    fun readSwapInfoMb(): Pair<Long, Long> = 0L to -1L

    /** Returns `ActivityManager.MemoryInfo.lowMemory` when available. */
    fun readLowMemoryFlag(): Boolean = false

    /**
     * Live combined memory snapshot (`totalMem` + `availMem` + `/proc/meminfo` `SwapFree`) used for
     * RAM-tier-aware Vision, Voice, and Image Generation leasing (P0-3).
     */
    fun readLiveMemorySnapshot(): LiveMemorySnapshot {
        val (swapTotal, swapFree) = readSwapInfoMb()
        return LiveMemorySnapshot.fromMb(
            memTotalMb = readTotalPhysicalRamMb(),
            memAvailMb = readMemAvailableMb(),
            swapTotalMb = swapTotal,
            swapFreeMb = swapFree,
            lowMemoryFlag = readLowMemoryFlag(),
        )
    }

    /**
     * Proactively shrinks `:engine` elastic DMA-BUF growth chunks / caches (`POST /v1/harmony/shrink`
     * + `POST /api/trim`) BEFORE a `<= 12 GB` Vision ViT encode or 8 GB/12 GB Voice phase loads weights.
     */
    suspend fun shrinkEngineForLease(reason: String, targetReclaimMb: Long = 0L): Boolean = true

    /**
     * Requests `:engine` elastic regrow (`POST /v1/harmony/reclaim`) after a temporary lease ends.
     * Invoked ONLY when [ElasticRegrowChurnGuard.canRegrow] permits regrow (never on HyperOS after shrink).
     */
    suspend fun reclaimEngineAfterLease(reason: String): Boolean = true

    /**
     * Releases native ASR/TTS `.q4aud` weight mappings (`0 MiB` idle voice RSS) during 8 GB sequential
     * turn-taking before LLM generation runs.
     */
    suspend fun releaseVoiceWeightsForTurnTaking(reason: String) {}

    /**
     * Releases warm heavy OCR (`Nuqta-0.8B` `~1.01 GiB`) / HMX weights right before an exclusive
     * `:image` handoff so `:app` does not hold `1.01 GiB` while `:image` allocates VRAM/RAM.
     */
    suspend fun releaseOcrWeightsForHandoff(reason: String) {
        runCatching { WaraqaOcrService.releaseForImageHandoff() }
    }

    /**
     * Timestamped thermal sample hook for [EarnedRecoveryThermalGate] freshness & monotonicity checks.
     */
    fun readThermalGateSample(nowMs: Long): ThermalGateSample {
        val snap = readThermalAndBattery()
        return thermalGateSampleFromSnapshot(snap, nowMs)
    }

    /**
     * Set to `true` only by test fakes that override [readThermalGateSample] with synthetic samples.
     * Production executors keep `false` so [HardwareLeaseScheduler.run] reuses a single
     * [ThermalAndBatterySnapshot] across both policy and gate checks (zero duplicate thermal reads!).
     */
    val hasCustomThermalGateSample: Boolean get() = false

    fun resolveThermalGateSample(
        nowMs: Long,
        preReadSnapshot: ThermalAndBatterySnapshot,
    ): ThermalGateSample = if (hasCustomThermalGateSample) {
        readThermalGateSample(nowMs)
    } else {
        thermalGateSampleFromSnapshot(preReadSnapshot, nowMs)
    }

    private fun thermalGateSampleFromSnapshot(
        snap: ThermalAndBatterySnapshot,
        nowMs: Long,
    ): ThermalGateSample = ThermalGateSample(
        thermalStatus = snap.thermalStatus,
        headroom30s = snap.thermalHeadroom30s,
        sampledAtMs = if (snap.sampledAtMs > 0L) snap.sampledAtMs else nowMs,
        severeThreshold = snap.severeHeadroomThreshold,
        reopenThreshold = snap.reopenHeadroomThreshold,
    )

    /**
     * Verifies native `:engine` `owner_epoch` / `q4_release_proof_t` after `suspendEngine`.
     * Implementations wired to `/v1/health` can validate `releaseProof.isComplete`.
     */
    suspend fun verifyEngineReleased(): Boolean = true

    /**
     * Health / FastRPC / `owner_epoch` probe executed during explicit `reconcileFault()`.
     */
    suspend fun probeEngineHealthForReconcile(): Pair<Boolean, Long> = true to 0L

    /**
     * Full reconciliation probe checking worker PID death, `/proc/meminfo` rebound, and engine health.
     */
    suspend fun probeFaultReconciliation(
        workerProcessSuffix: String,
        minReboundMemMb: Long,
    ): FaultReconcileProbe {
        val pidGone = runCatching { awaitEphemeralWorkerDeath(workerProcessSuffix) }.getOrDefault(false)
        val memAvail = runCatching { readMemAvailableMb() }.getOrDefault(0L)
        val (healthOk, epoch) = runCatching { probeEngineHealthForReconcile() }.getOrDefault(false to 0L)
        val proofOk = runCatching { verifyEngineReleased() }.getOrDefault(false)
        return FaultReconcileProbe(
            workerPidGone = pidGone,
            memAvailMb = memAvail,
            minReboundMemMb = minReboundMemMb,
            engineHealthOk = healthOk,
            observedOwnerEpoch = epoch,
            releaseProofComplete = proofOk,
        )
    }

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
    val budgetExhausted: Boolean = false,
    val faultReconcileLatched: Boolean = false,
    val abortedPhase: ImageGenPhase? = null,
    val errorMessage: String = "",
    val steps: List<AgentStep> = emptyList(),
    val leaseHistory: List<HardwareLeaseState> = emptyList(),
    val executedStageIds: List<String> = emptyList(),
    val skippedStageIds: List<String> = emptyList(),
    val imageCapabilityBlocked: Boolean = false,
    val imageBlockReason: ImageCapabilityBlockReason = ImageCapabilityBlockReason.NONE,
    val visionShrinkTriggeredCount: Int = 0,
    val imagePathAStrictApplied: Boolean = false,
    val imageDitCacheMb: Int = 0,
)

/**
 * Unified Sequential-Agent Hardware-Lease Scheduler with fail-closed hardening & P0-3 RAM-tier leasing:
 * - Single exclusive hardware lease (`Mutex`) + `FAULT_RECONCILE` latch on uncertain teardown.
 * - RAM-tier-aware leasing (`8 GB` / `12 GB` / `16 GB+`):
 *   - Vision (`ViT`): automatic shrink-LLM-before-load on `<= 12 GB` (or live pressure on `16 GB+`).
 *   - Voice (`ASR + TTS`): turn-taking sequential lease on `8 GB`, elastic shrink on `12 GB`, non-evicting `NONE` on healthy `16 GB+`.
 *   - Image Generation (`~5.2 GiB`): exclusive LLM unload before `:image`, plus clean `< 10 GB` typed capability guard.
 * - HyperOS / LMKD No-Regrow-Churn Guard ([ElasticRegrowChurnGuard]) blocking shrink→regrow→OOM oscillation.
 * - Non-refundable monotonic cross-stage execution budget (`120 s` Image+Critique+Retry, `180 s` Research+HTML).
 * - Asymmetric 5 s earned-recovery thermal hysteresis + post-suspend `/proc/meminfo` freshness re-check.
 * - Context-separated in-RAM Peak-EWMA + empirical `p90` stage ETA (`0` prompt PII, invalidates on error).
 * - Strict zero-disk Incognito discipline (`statePath = ""` suspend/resume + blackboard wipe).
 */
class HardwareLeaseScheduler(
    private val executor: HardwareLeaseExecutor,
    private val clockNs: () -> Long = ::defaultMonotonicClockNs,
    val thermalGate: EarnedRecoveryThermalGate = EarnedRecoveryThermalGate(clockMs = { clockNs() / 1_000_000L }),
    val stageEtaEstimator: StageEtaEstimator = StageEtaEstimator(clockMs = { clockNs() / 1_000_000L }),
    val regrowChurnGuard: ElasticRegrowChurnGuard = ElasticRegrowChurnGuard(clockMs = { clockNs() / 1_000_000L }),
    val serenoPacer: SerenoThermalPacingController = SerenoThermalPacingController.shared,
    val adpfController: AdpfWorkDurationController = AdpfWorkDurationController.pipelineShared,
    private val fastRpcRttTracker: FastRpcRttTracker = FastRpcRttTracker.shared,
    private val cooperativeYield: suspend (Long) -> Unit = { delay(it) },
) {
    private val leaseMutex = Mutex()
    private val cancelLock = Any()
    private val cancelledRunIds = LinkedHashSet<Long>()
    private val runIdCounter = AtomicLong(0L)
    private val activeRunId = AtomicLong(0L)
    private val activeCancelled = AtomicBoolean(false)
    val leaseMachine = HardwareLeaseMachine()

    private inline fun <T> runCatchingCancellable(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private fun recordCancelledRunIdLocked(runId: Long) {
        if (runId <= 0L) return
        cancelledRunIds.add(runId)
        while (cancelledRunIds.size > 64) {
            val oldest = cancelledRunIds.iterator().next()
            cancelledRunIds.remove(oldest)
        }
    }

    @Volatile
    var lastPostSuspendMemAvailMb: Long = -1L
        private set

    /**
     * `true` when no leased pipeline is running and the accelerator lease FSM is strictly `IDLE`
     * (used by Hybrid Hexagon HMX Waraqa OCR to check whether cDSP is uncontested).
     */
    val isIdle: Boolean
        get() = leaseMachine.state == HardwareLeaseState.IDLE && activeRunId.get() == 0L

    fun nextRunId(): Long = runIdCounter.incrementAndGet()

    /**
     * Explicitly reconciles a latched `FAULT_RECONCILE` state by probing worker PID death,
     * `/proc/meminfo` `MemAvailable` rebound, and `:engine` health/FastRPC status.
     */
    suspend fun reconcileFault(
        minReboundMemMb: Long = DEFAULT_RECONCILE_MIN_MEM_MB,
        workerProcessSuffix: String = IMAGE_WORKER_SUFFIX,
    ): FaultReconcileResult = leaseMutex.withLock {
        val probe = executor.probeFaultReconciliation(workerProcessSuffix, minReboundMemMb)
        if (!leaseMachine.isFaultLatched) {
            return@withLock FaultReconcileResult(unlockedToIdle = true, probe = probe)
        }
        val unlocked = leaseMachine.unlockFromFaultReconcile(probe)
        val reason = if (unlocked) {
            ""
        } else {
            buildString {
                if (!probe.workerPidGone) append("worker_pid_alive ")
                if (!probe.memRebounded) append("mem_below_rebound(${probe.memAvailMb}<${probe.minReboundMemMb}) ")
                if (!probe.engineHealthOk) append("engine_health_failed ")
                if (!probe.releaseProofComplete) append("release_proof_incomplete ")
            }.trim()
        }
        FaultReconcileResult(unlockedToIdle = unlocked, probe = probe, reason = reason)
    }

    fun cancelRun(runId: Long) {
        if (runId <= 0L) return
        val shouldNotifyExecutor = synchronized(cancelLock) {
            recordCancelledRunIdLocked(runId)
            if (activeRunId.get() == runId) {
                activeCancelled.set(true)
                true
            } else {
                false
            }
        }
        if (shouldNotifyExecutor) {
            executor.cancelActiveNativeWork(runId)
        }
    }

    fun cancelActiveRun() {
        val targetId = synchronized(cancelLock) {
            val id = activeRunId.get()
            if (id != 0L) {
                recordCancelledRunIdLocked(id)
                activeCancelled.set(true)
            }
            id
        }
        if (targetId != 0L) {
            executor.cancelActiveNativeWork(targetId)
        }
    }

    /**
     * Evaluates local Image Generation capability on the current device physical RAM tier
     * (`>= 8 GB` unlocked automatically; `< 8 GB` guarded cleanly with typed reason & bilingual message).
     */
    fun checkImageGenerationCapability(): ImageCapabilityDecision =
        DeviceMemoryTierPolicy.evaluateImageGenerationCapability(executor.readLiveMemorySnapshot())

    /**
     * Resolves the automatic zero-button Image Generation execution profile (`< 8 GB` blocked,
     * `8 GB..10 GB` Path-A-strict `ditCacheMb = -1` + OpenCL `WanVAE` + proactive `:engine` shrink/unload,
     * `>= 10 GB` auto-cache `ditCacheMb = 0`).
     */
    fun resolveImageGenExecutionProfile(): ImageGenExecutionProfile =
        DeviceMemoryTierPolicy.resolveImageGenExecutionProfile(executor.readLiveMemorySnapshot())

    /**
     * Standalone P0-3 Vision (`27L ViT`) pre-load lease handoff for direct Chat multimodal turns:
     * enforces shrink-LLM-before-load on `<= 12 GB` devices (and pressured `16 GB+` devices) before
     * ViT maps `~458–520 MiB` of memory.
     */
    suspend fun prepareForVisionTurn(reason: String = "chat_vision_turn"): VisionLeaseResult =
        leaseMutex.withLock { prepareForVisionTurnLocked(reason) }

    private suspend fun prepareForVisionTurnLocked(reason: String): VisionLeaseResult {
        val snapshot = executor.readLiveMemorySnapshot()
        val policy = DeviceMemoryTierPolicy.resolveVisionLeasePolicy(snapshot)
        if (policy == VisionLeasePolicy.SHRINK_LLM_BEFORE_LOAD) {
            val nowMs = clockNs() / 1_000_000L
            regrowChurnGuard.recordProactiveLeaseShrink(reason = reason, nowMs = nowMs)
            val shrunk = runCatchingCancellable {
                executor.shrinkEngineForLease(
                    reason = reason,
                    targetReclaimMb = DeviceMemoryTierPolicy.VISION_VIT_ESTIMATED_RAM_MB,
                )
            }.getOrDefault(false)
            return VisionLeaseResult(
                policy = policy,
                leaseRequirement = LeaseRequirement.SHRINK_LLM_BEFORE_LOAD,
                ramTier = snapshot.ramTier,
                shrunkEngineBeforeLoad = shrunk,
                snapshot = snapshot,
                reason = "${snapshot.ramTier.wire}:$reason",
            )
        }
        return VisionLeaseResult(
            policy = policy,
            leaseRequirement = LeaseRequirement.ENGINE_RESIDENT,
            ramTier = snapshot.ramTier,
            shrunkEngineBeforeLoad = false,
            snapshot = snapshot,
            reason = "16gb_co_resident",
        )
    }

    /**
     * Completes a Vision (`ViT`) turn, triggering elastic regrow ONLY if the turn previously shrank
     * the LLM AND [regrowChurnGuard] confirms regrow is safe (never regrows on Xiaomi HyperOS or
     * during an active LMKD pressure cooldown!).
     */
    suspend fun completeVisionTurn(
        leaseResult: VisionLeaseResult,
        reason: String = "chat_vision_post_encode",
    ): Boolean = leaseMutex.withLock { completeVisionTurnLocked(leaseResult, reason) }

    private suspend fun completeVisionTurnLocked(
        leaseResult: VisionLeaseResult,
        reason: String,
    ): Boolean {
        if (!leaseResult.shrunkEngineBeforeLoad) return false
        val fresh = executor.readLiveMemorySnapshot()
        val decision = regrowChurnGuard.canRegrow(
            nowMs = clockNs() / 1_000_000L,
            memAvailMb = fresh.effectiveAvailMb,
            swapTotalMb = fresh.swapTotalMb,
            swapFreeMb = fresh.swapFreeMb,
            ramTier = fresh.ramTier,
        )
        if (!decision.allowed) return false
        return runCatchingCancellable { executor.reclaimEngineAfterLease(reason) }.getOrDefault(false)
    }

    /**
     * `[P0-4]` RAM-tier-aware OCR (`Nuqta-0.8B` `Q4VLOCR`, `~1.01 GiB` peak RSS) pre-load lease
     * coordination hook: shrinks `:engine` elastic pools BEFORE `Nuqta-0.8B` maps `1.01 GiB` in
     * `:app` on `<= 12 GB` devices (especially `8 GB` phones) and pressured `16 GB+` devices.
     */
    suspend fun prepareForOcrTurn(
        reason: String = "vlocr_nuqta_turn",
        isVlocrHeavyPack: Boolean = true,
    ): OcrLeaseResult = leaseMutex.withLock {
        val snapshot = executor.readLiveMemorySnapshot()
        val policy = DeviceMemoryTierPolicy.resolveOcrLeasePolicy(
            snapshot = snapshot,
            isVlocrHeavyPack = isVlocrHeavyPack,
        )
        if (policy == OcrLeasePolicy.SHRINK_LLM_BEFORE_LOAD) {
            val nowMs = clockNs() / 1_000_000L
            val targetMb = if (isVlocrHeavyPack) {
                DeviceMemoryTierPolicy.OCR_VLOCR_ESTIMATED_RAM_MB
            } else {
                DeviceMemoryTierPolicy.VISION_VIT_ESTIMATED_RAM_MB
            }
            regrowChurnGuard.recordProactiveLeaseShrink(reason = reason, nowMs = nowMs)
            val shrunk = runCatchingCancellable {
                executor.shrinkEngineForLease(
                    reason = reason,
                    targetReclaimMb = targetMb,
                )
            }.getOrDefault(false)
            return@withLock OcrLeaseResult(
                policy = policy,
                leaseRequirement = LeaseRequirement.SHRINK_LLM_BEFORE_LOAD,
                ramTier = snapshot.ramTier,
                shrunkEngineBeforeLoad = shrunk,
                targetReclaimMb = targetMb,
                snapshot = snapshot,
                reason = "${snapshot.ramTier.wire}:$reason",
            )
        }
        OcrLeaseResult(
            policy = policy,
            leaseRequirement = LeaseRequirement.ENGINE_RESIDENT,
            ramTier = snapshot.ramTier,
            shrunkEngineBeforeLoad = false,
            targetReclaimMb = 0L,
            snapshot = snapshot,
            reason = "16gb_co_resident",
        )
    }

    /**
     * Completes an OCR (`Nuqta-0.8B`) turn, requesting `:engine` elastic regrow ONLY if the turn
     * previously shrank `:engine` AND [regrowChurnGuard] permits regrow safely.
     */
    suspend fun completeOcrTurn(
        leaseResult: OcrLeaseResult,
        reason: String = "vlocr_nuqta_post_scan",
    ): Boolean = leaseMutex.withLock {
        if (!leaseResult.shrunkEngineBeforeLoad) return@withLock false
        val fresh = executor.readLiveMemorySnapshot()
        val decision = regrowChurnGuard.canRegrow(
            nowMs = clockNs() / 1_000_000L,
            memAvailMb = fresh.effectiveAvailMb,
            swapTotalMb = fresh.swapTotalMb,
            swapFreeMb = fresh.swapFreeMb,
            ramTier = fresh.ramTier,
        )
        if (!decision.allowed) return@withLock false
        runCatchingCancellable { executor.reclaimEngineAfterLease(reason) }.getOrDefault(false)
    }

    /**
     * P0-3 RAM-tier-aware Voice lease coordination:
     * - `8 GB`: enforces strict turn-taking sequential lease (shrink LLM -> load ONLY ASR or ONLY TTS ->
     *   unload voice weights before LLM turn so Voice never collides with full LLM RSS!).
     * - `12 GB`: shrinks LLM growth chunks before Voice opens while allowing elastic coexistence.
     * - `16 GB+` (healthy): keeps `LeaseRequirement.NONE` (`GAP-A02`), escalating automatically under live pressure.
     */
    suspend fun prepareForVoicePhase(
        phase: VoiceTurnPhase,
        threads: Int = 0,
    ): VoiceLeaseDecision = leaseMutex.withLock {
        val snapshot = executor.readLiveMemorySnapshot()
        val decision = DeviceMemoryTierPolicy.resolveVoiceLeaseDecision(snapshot, phase)
        val nowMs = clockNs() / 1_000_000L
        if (decision.unloadVoiceBeforeLlm) {
            runCatchingCancellable { executor.releaseVoiceWeightsForTurnTaking(decision.reason) }
        }
        if (decision.shrinkLlmBeforeLoad) {
            regrowChurnGuard.recordProactiveLeaseShrink(reason = decision.reason, nowMs = nowMs)
            runCatchingCancellable {
                executor.shrinkEngineForLease(
                    reason = decision.reason,
                    targetReclaimMb = decision.targetReclaimMb,
                )
            }
        }
        val voiceActive = phase == VoiceTurnPhase.ASR_LISTENING || phase == VoiceTurnPhase.TTS_SPEAKING
        recordCpuVoiceSessionActive(
            active = voiceActive,
            threads = if (voiceActive) threads.coerceAtLeast(1) else 0,
            clockMs = nowMs,
            memTotalMb = snapshot.memTotalMb,
            memAvailMb = snapshot.effectiveAvailMb,
            swapTotalMb = snapshot.swapTotalMb,
            swapFreeMb = snapshot.swapFreeMb,
            voicePhase = phase,
        )
        decision
    }

    /**
     * Completes a Voice phase: unconditionally clears active voice lease telemetry, releases voice
     * weights on 8 GB turn-taking (or IDLE), and optionally requests elastic regrow on `>= 12 GB`
     * ONLY when [regrowChurnGuard] permits.
     */
    suspend fun completeVoicePhase(decision: VoiceLeaseDecision): Boolean = leaseMutex.withLock {
        val nowMs = clockNs() / 1_000_000L
        if (decision.releaseVoiceAfterPhase || decision.phase == VoiceTurnPhase.IDLE) {
            runCatchingCancellable { executor.releaseVoiceWeightsForTurnTaking("complete_${decision.phase.wire}") }
        }
        recordCpuVoiceSessionActive(
            active = false,
            threads = 0,
            clockMs = nowMs,
            voicePhase = VoiceTurnPhase.IDLE,
        )
        if (!decision.shrinkLlmBeforeLoad) return@withLock false
        val fresh = executor.readLiveMemorySnapshot()
        val canRegrow = regrowChurnGuard.canRegrow(
            nowMs = nowMs,
            memAvailMb = fresh.effectiveAvailMb,
            swapTotalMb = fresh.swapTotalMb,
            swapFreeMb = fresh.swapFreeMb,
            ramTier = fresh.ramTier,
        )
        if (!canRegrow.allowed) return@withLock false
        runCatchingCancellable { executor.reclaimEngineAfterLease("voice_phase_complete") }.getOrDefault(false)
    }

    /**
     * Handles an Android LMKD / `onTrimMemory` / `MemAvailable` / `SwapFree` pressure shrink,
     * engaging [regrowChurnGuard] (session lock on Xiaomi HyperOS or cooldown on standard OEMs)
     * and forwarding the shrink cleanly to `:engine`.
     */
    suspend fun onMemoryPressureShrink(
        reason: String,
        targetReclaimMb: Long = 0L,
    ): Boolean = leaseMutex.withLock {
        val nowMs = clockNs() / 1_000_000L
        regrowChurnGuard.recordPressureShrink(reason = reason, nowMs = nowMs)
        runCatchingCancellable {
            executor.shrinkEngineForLease(reason = reason, targetReclaimMb = targetReclaimMb)
        }.getOrDefault(false)
    }

    suspend fun run(
        stages: List<AgentStage>,
        blackboard: PipelineBlackboard,
        onStepsUpdated: (List<AgentStep>) -> Unit = {},
        totalBudgetMs: Long = DEFAULT_RESEARCH_ARTIFACT_BUDGET_MS,
    ): PipelineRunResult = leaseMutex.withLock {
        val runId = blackboard.runId
        // Fail-closed: NEVER dispatch new stages while latched in FAULT_RECONCILE!
        if (leaseMachine.isFaultLatched) {
            return@withLock PipelineRunResult(
                runId = runId,
                success = false,
                faultReconcileLatched = true,
                abortedPhase = ImageGenPhase.FAILED,
                errorMessage = "Hardware lease latched in FAULT_RECONCILE (${leaseMachine.lastFaultReason.ifBlank { "reconcile required" }})",
                leaseHistory = leaseMachine.history,
            )
        }
        val preCancelled = synchronized(cancelLock) {
            activeRunId.set(runId)
            val alreadyCancelled = cancelledRunIds.remove(runId)
            activeCancelled.set(alreadyCancelled)
            alreadyCancelled
        }
        leaseMachine.resetToIdle()
        if (preCancelled) {
            synchronized(cancelLock) {
                activeRunId.compareAndSet(runId, 0L)
            }
            return@withLock PipelineRunResult(
                runId = runId,
                success = false,
                cancelled = true,
                leaseHistory = leaseMachine.history,
            )
        }

        val budget = NonRefundableExecutionBudget(totalBudgetMs = totalBudgetMs, clockNs = clockNs)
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
        var budgetExhausted = false
        var activeWorkerSuffix = IMAGE_WORKER_SUFFIX
        var abortedPhase: ImageGenPhase? = null
        var errorMessage = ""
        var activeStageEtaKey: StageEtaKey? = null
        var imageCapabilityBlocked = false
        var imageBlockReason = ImageCapabilityBlockReason.NONE
        var visionShrinkTriggeredCount = 0
        var imagePathAStrictApplied = false
        var imageDitCacheMb = 0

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
                if (leaseMachine.isFaultLatched) {
                    errorMessage = errorMessage.ifBlank {
                        "Hardware lease latched in FAULT_RECONCILE (${leaseMachine.lastFaultReason})"
                    }
                    abortedPhase = ImageGenPhase.FAILED
                    break
                }
                if (budget.isExhausted()) {
                    budgetExhausted = true
                    abortedPhase = ImageGenPhase.FAILED
                    errorMessage = if (blackboard.isArabicUi) {
                        "انتهت مهلة التنفيذ (\u2066${totalBudgetMs / 1000L}s\u2069)"
                    } else {
                        "Execution budget exhausted (${totalBudgetMs / 1000L} s limit reached)"
                    }
                    leaseMachine.transitionTo(HardwareLeaseState.FAILED)
                    break
                }

                val stage = queue.removeFirst()

                // Mandatory inter-stage Thermal & Battery Governor + Asymmetric 5 s Earned-Recovery Hysteresis Gate.
                // Capture nowMs AFTER readThermalAndBattery() so Binder IPC latency (> 50 ms) never makes
                // sample.sampledAtMs appear in the future relative to nowMs (#200).
                val thermalSnap = executor.readThermalAndBattery()
                val nowMs = clockNs() / 1_000_000L
                val thermalPolicy = ImageOrchestrator.evaluateThermalAndBatteryPolicy(
                    snapshot = thermalSnap,
                    retriesUsed = 0,
                )
                val fastRpcSnap = fastRpcRttTracker.snapshot(nowMs = nowMs)
                val serenoDecision = serenoPacer.evaluate(
                    thermalSnapshot = thermalSnap,
                    fastRpcSnapshot = fastRpcSnap,
                )
                blackboard.extras[EXTRA_SERENO_PACING_DECISION] = serenoDecision
                blackboard.extras[EXTRA_SERENO_BATCH_SCALE] = serenoDecision.recommendedBatchScale
                blackboard.extras[EXTRA_SERENO_SPEC_MAX_K] = serenoDecision.recommendedSpeculativeMaxK
                blackboard.extras[EXTRA_SERENO_MAX_IMAGE_DIM] = serenoDecision.recommendedMaxImageDim
                blackboard.extras[EXTRA_SERENO_PREFER_EFFICIENCY] = serenoDecision.preferPowerEfficiency
                adpfController.setPreferPowerEfficiency(serenoDecision.preferPowerEfficiency)
                if (adpfController !== AdpfWorkDurationController.shared) {
                    AdpfWorkDurationController.shared.setPreferPowerEfficiency(serenoDecision.preferPowerEfficiency)
                }

                var gateDecision = if (stage.leaseReq == LeaseRequirement.EXCLUSIVE_EPHEMERAL) {
                    val sample = executor.resolveThermalGateSample(nowMs, thermalSnap)
                    thermalGate.evaluate(sample, nowMs = nowMs)
                } else {
                    ThermalGateDecision(allowHeavyStage = true)
                }
                // Cooperatively complete the 5 s earned-recovery verification window when the device is
                // already cool instead of aborting immediately and resetting on every retry gap.
                if (stage.leaseReq == LeaseRequirement.EXCLUSIVE_EPHEMERAL &&
                    !gateDecision.allowHeavyStage &&
                    gateDecision.blockedReason == "earned_recovery_pending" &&
                    thermalPolicy != ThermalRetryPolicy.DEFER_OVERHEATED &&
                    !serenoDecision.deferHeavyStage
                ) {
                    val maxRecoveryPolls = 6
                    for (pollIdx in 0 until maxRecoveryPolls) {
                        if (activeCancelled.get() || budget.isExhausted()) break
                        kotlinx.coroutines.delay(1_000L)
                        if (activeCancelled.get() || budget.isExhausted()) break
                        val freshSnap = executor.readThermalAndBattery()
                        val freshNowMs = clockNs() / 1_000_000L
                        val freshSample = executor.resolveThermalGateSample(freshNowMs, freshSnap)
                        gateDecision = thermalGate.evaluate(freshSample, nowMs = freshNowMs)
                        if (gateDecision.allowHeavyStage || gateDecision.blockedReason != "earned_recovery_pending") {
                            break
                        }
                    }
                }

                if (thermalPolicy == ThermalRetryPolicy.DEFER_OVERHEATED ||
                    !gateDecision.allowHeavyStage ||
                    serenoDecision.deferHeavyStage
                ) {
                    if (stage.optionalSkippable) {
                        skippedIds += stage.stageId
                        upsertStep(
                            stage,
                            AgentStepStatus.DONE,
                            detail = if (blackboard.isArabicUi) "تم التخطي (الجهاز دافئ)" else "Skipped (device warm)",
                        )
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
                } else if ((thermalPolicy == ThermalRetryPolicy.ALLOW_RENDER_NO_RETRY || !serenoDecision.allowAutoRetry) &&
                    stage.optionalSkippable
                ) {
                    skippedIds += stage.stageId
                    upsertStep(
                        stage,
                        AgentStepStatus.DONE,
                        detail = if (blackboard.isArabicUi) "تم التخطي (حماية الحرارة/البطارية)" else "Skipped (thermal/battery guard)",
                    )
                    continue
                }

                val stageTimeoutMs = budget.clampedStageTimeoutMs(stage.timeoutMs)
                if (stageTimeoutMs <= 0L) {
                    budgetExhausted = true
                    abortedPhase = ImageGenPhase.FAILED
                    errorMessage = if (blackboard.isArabicUi) {
                        "انتهت مهلة التنفيذ (\u2066${totalBudgetMs / 1000L}s\u2069)"
                    } else {
                        "Execution budget exhausted (${totalBudgetMs / 1000L} s limit reached)"
                    }
                    upsertStep(stage, AgentStepStatus.FAILED, detail = errorMessage)
                    leaseMachine.transitionTo(HardwareLeaseState.FAILED)
                    break
                }

                val stageStartNs = clockNs()
                val stageAdpfStartNs = adpfController.readClockNs()
                val stageStartMs = stageStartNs / 1_000_000L
                val stageEtaKey = etaKeyFor(stage, blackboard)
                activeStageEtaKey = stageEtaKey
                val initialEta = StageEtaEstimator.formatEtaLabel(
                    stageEtaEstimator.estimateRemainingMs(stageEtaKey, 0L, stageStartMs),
                    isArabic = blackboard.isArabicUi,
                )
                upsertStep(stage, AgentStepStatus.RUNNING, detail = initialEta, progressFraction = 0.05f)
                executedIds += stage.stageId

                var stageTimedOutSkipped = false
                val directive: StageDirective = try {
                    when (stage) {
                    is AgentStage.NetworkCpuStage -> {
                        val lowMemSuspend = !executor.defersSuspendAndMemCheckToService &&
                            stage.suspendEngineIfLowMemMb > 0L &&
                            executor.readMemAvailableMb() < stage.suspendEngineIfLowMemMb
                        if (lowMemSuspend && !engineSuspended) {
                            leaseMachine.transitionTo(HardwareLeaseState.SUSPENDING)
                            val suspended = runCatchingCancellable { executor.suspendEngine(blackboard.isIncognito) }.getOrDefault(false)
                            if (suspended) {
                                engineSuspended = true
                                leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
                            } else {
                                leaseMachine.latchFaultReconcile("Low-memory suspend failed before ${stage.stageId}")
                            }
                        }
                        if (leaseMachine.isFaultLatched) {
                            StageDirective.Abort(leaseMachine.lastFaultReason, ImageGenPhase.FAILED)
                        } else {
                            val sink = StepProgressSink { detail, frac, preview ->
                                upsertStep(stage, AgentStepStatus.RUNNING, detail, frac, preview)
                            }
                            withTimeout(budget.clampedStageTimeoutMs(stage.timeoutMs).coerceAtLeast(1L)) {
                                stage.execute(blackboard, sink)
                            }
                        }
                    }

                    is AgentStage.CuaStepStage -> {
                        val lowMemSuspend = !executor.defersSuspendAndMemCheckToService &&
                            stage.suspendEngineIfLowMemMb > 0L &&
                            executor.readMemAvailableMb() < stage.suspendEngineIfLowMemMb
                        if (lowMemSuspend && !engineSuspended) {
                            leaseMachine.transitionTo(HardwareLeaseState.SUSPENDING)
                            val suspended = runCatchingCancellable { executor.suspendEngine(blackboard.isIncognito) }.getOrDefault(false)
                            if (suspended) {
                                engineSuspended = true
                                leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
                            } else {
                                leaseMachine.latchFaultReconcile("Low-memory suspend failed before CUA stage ${stage.stageId}")
                            }
                        }
                        if (leaseMachine.isFaultLatched) {
                            StageDirective.Abort(leaseMachine.lastFaultReason, ImageGenPhase.FAILED)
                        } else {
                            val sink = StepProgressSink { detail, frac, preview ->
                                upsertStep(stage, AgentStepStatus.RUNNING, detail, frac, preview)
                            }
                            withTimeout(budget.clampedStageTimeoutMs(stage.timeoutMs).coerceAtLeast(1L)) {
                                stage.execute(blackboard, sink)
                            }
                        }
                    }

                    is AgentStage.LlmStage -> {
                        if (engineSuspended) {
                            leaseMachine.transitionTo(HardwareLeaseState.RESUMING)
                            val resumed = runCatchingCancellable { executor.resumeEngine(blackboard.isIncognito) }.getOrDefault(false)
                            if (!resumed) {
                                leaseMachine.latchFaultReconcile("Engine resume failed before ${stage.stageId}")
                                StageDirective.Abort("Could not resume engine before ${stage.stageId}", ImageGenPhase.FAILED)
                            } else {
                                engineSuspended = false
                                leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
                                val visionLease = if (stage.requiresVision) {
                                    prepareForVisionTurnLocked("stage:${stage.stageId}").also {
                                        if (it.shrunkEngineBeforeLoad) visionShrinkTriggeredCount++
                                    }
                                } else {
                                    null
                                }
                                try {
                                    val msgs = stage.buildMessages(blackboard)
                                    val out = withTimeout(budget.clampedStageTimeoutMs(stage.timeoutMs).coerceAtLeast(1L)) {
                                        executor.runLlmStage(stage, msgs, blackboard)
                                    }
                                    stage.onComplete(blackboard, out)
                                } finally {
                                    if (visionLease != null) {
                                        withContext(NonCancellable) {
                                            completeVisionTurnLocked(visionLease, "stage_done:${stage.stageId}")
                                        }
                                    }
                                }
                            }
                        } else {
                            val visionLease = if (stage.requiresVision) {
                                prepareForVisionTurnLocked("stage:${stage.stageId}").also {
                                    if (it.shrunkEngineBeforeLoad) visionShrinkTriggeredCount++
                                }
                            } else {
                                null
                            }
                            try {
                                val msgs = stage.buildMessages(blackboard)
                                val out = withTimeout(budget.clampedStageTimeoutMs(stage.timeoutMs).coerceAtLeast(1L)) {
                                    executor.runLlmStage(stage, msgs, blackboard)
                                }
                                stage.onComplete(blackboard, out)
                            } finally {
                                if (visionLease != null) {
                                    withContext(NonCancellable) {
                                        completeVisionTurnLocked(visionLease, "stage_done:${stage.stageId}")
                                    }
                                }
                            }
                        }
                    }

                    is AgentStage.ImageT2iStage -> {
                        val imgSnap = executor.readLiveMemorySnapshot()
                        val imgCap = DeviceMemoryTierPolicy.evaluateImageGenerationCapability(imgSnap)
                        val imgProfile = DeviceMemoryTierPolicy.resolveImageGenExecutionProfile(imgSnap)
                        if (!imgCap.supported) {
                            imageCapabilityBlocked = true
                            imageBlockReason = imgCap.reasonCode
                            StageDirective.Abort(imgCap.localizedMessage(blackboard.isArabicUi), ImageGenPhase.FAILED)
                        } else {
                            val isPathAStrict = imgProfile.ditCacheMode == ImageDitCacheMode.PATH_A_STRICT
                            if (isPathAStrict) {
                                imagePathAStrictApplied = true
                            }
                            imageDitCacheMb = imgProfile.ditCacheMb
                            blackboard.extras[EXTRA_IMAGE_DIT_CACHE_MB] = imgProfile.ditCacheMb
                            blackboard.extras[EXTRA_IMAGE_ENABLE_GPU_VAE] = imgProfile.enableGpuVae
                            blackboard.extras[EXTRA_IMAGE_PATH_A_STRICT] = isPathAStrict
                            val rawJobs = stage.slotsProvider(blackboard).take(MAX_BATCHED_IMAGE_SLOTS)
                            val tierClampedJobs = if (isPathAStrict) {
                                rawJobs.map { j -> clampJobFor8GbPathAStrict(j, imgProfile.recommendedBaseResolution) }
                            } else {
                                rawJobs
                            }
                            val jobs = if (serenoDecision.tier == SerenoPacingTier.THERMAL_STEP_DOWN &&
                                serenoDecision.recommendedMaxImageDim >= 256
                            ) {
                                tierClampedJobs.map { j -> clampJobForSerenoMaxDim(j, serenoDecision.recommendedMaxImageDim) }
                            } else {
                                tierClampedJobs
                            }
                            if (jobs.isEmpty()) {
                                StageDirective.Continue
                            } else {
                                activeWorkerSuffix = IMAGE_WORKER_SUFFIX
                                val jobKey = etaKeyFor(stage, blackboard, jobs.first())
                                activeStageEtaKey = jobKey
                                val effectiveReqMemMb = if (isPathAStrict) {
                                    minOf(stage.requiredMemMb, imgProfile.requiredMemMb)
                                } else {
                                    stage.requiredMemMb
                                }
                                runExclusiveEphemeral(
                                    stage = stage,
                                    workerProcessSuffix = IMAGE_WORKER_SUFFIX,
                                    isIncognito = blackboard.isIncognito,
                                    alreadySuspended = engineSuspended,
                                    markSuspended = { engineSuspended = it },
                                    budget = budget,
                                    requiredMemMbOverride = effectiveReqMemMb,
                                    preShrinkBeforeSuspend = imgProfile.shrinkAndUnloadEngineBeforeImage,
                                    preShrinkTargetMb = imgProfile.requiredMemMb,
                                    onError = { msg -> StageDirective.Abort(msg, ImageGenPhase.FAILED) },
                                ) { remTimeoutMs ->
                                    val results = withTimeout(remTimeoutMs) {
                                        executor.runEphemeralImageBatch(jobs, blackboard) { slotIdx, step, total, rgb, _, _ ->
                                            val frac = ((slotIdx.toFloat() + (step.toFloat() / total.coerceAtLeast(1))) / jobs.size.coerceAtLeast(1))
                                                .coerceIn(0.05f, 0.95f)
                                            val curMs = clockNs() / 1_000_000L
                                            val etaTxt = StageEtaEstimator.formatEtaLabel(
                                                stageEtaEstimator.estimateRemainingMs(jobKey, curMs - stageStartMs, curMs),
                                                isArabic = blackboard.isArabicUi,
                                            )
                                            val stepPrefix = if (blackboard.isArabicUi) {
                                                "خطوة \u2066$step/$total\u2069"
                                            } else {
                                                "Step $step/$total"
                                            }
                                            val detail = if (etaTxt.isNotBlank()) "$stepPrefix · $etaTxt" else stepPrefix
                                            upsertStep(
                                                stage = stage,
                                                status = AgentStepStatus.RUNNING,
                                                detail = detail,
                                                progressFraction = frac,
                                                previewBytes = rgb,
                                            )
                                        }
                                    }
                                    stage.onBatchComplete(blackboard, results)
                                }
                            }
                        }
                    }

                    is AgentStage.ImageEditStage -> {
                        val imgSnap = executor.readLiveMemorySnapshot()
                        val imgCap = DeviceMemoryTierPolicy.evaluateImageGenerationCapability(imgSnap)
                        val imgProfile = DeviceMemoryTierPolicy.resolveImageGenExecutionProfile(imgSnap)
                        if (!imgCap.supported) {
                            imageCapabilityBlocked = true
                            imageBlockReason = imgCap.reasonCode
                            StageDirective.Abort(imgCap.localizedMessage(blackboard.isArabicUi), ImageGenPhase.FAILED)
                        } else {
                            val isPathAStrict = imgProfile.ditCacheMode == ImageDitCacheMode.PATH_A_STRICT
                            if (isPathAStrict) {
                                imagePathAStrictApplied = true
                            }
                            imageDitCacheMb = imgProfile.ditCacheMb
                            blackboard.extras[EXTRA_IMAGE_DIT_CACHE_MB] = imgProfile.ditCacheMb
                            blackboard.extras[EXTRA_IMAGE_ENABLE_GPU_VAE] = imgProfile.enableGpuVae
                            blackboard.extras[EXTRA_IMAGE_PATH_A_STRICT] = isPathAStrict
                            val rawJob = stage.jobProvider(blackboard)
                            val tierClampedJob = if (isPathAStrict) {
                                clampJobFor8GbPathAStrict(rawJob, imgProfile.recommendedBaseResolution)
                            } else {
                                rawJob
                            }
                            val job = if (serenoDecision.tier == SerenoPacingTier.THERMAL_STEP_DOWN &&
                                serenoDecision.recommendedMaxImageDim >= 256
                            ) {
                                clampJobForSerenoMaxDim(tierClampedJob, serenoDecision.recommendedMaxImageDim)
                            } else {
                                tierClampedJob
                            }
                            activeWorkerSuffix = IMAGE_WORKER_SUFFIX
                            val jobKey = etaKeyFor(stage, blackboard, job)
                            activeStageEtaKey = jobKey
                            val effectiveReqMemMb = if (isPathAStrict) {
                                minOf(stage.requiredMemMb, imgProfile.requiredMemMb)
                            } else {
                                stage.requiredMemMb
                            }
                            runExclusiveEphemeral(
                                stage = stage,
                                workerProcessSuffix = IMAGE_WORKER_SUFFIX,
                                isIncognito = blackboard.isIncognito,
                                alreadySuspended = engineSuspended,
                                markSuspended = { engineSuspended = it },
                                budget = budget,
                                requiredMemMbOverride = effectiveReqMemMb,
                                preShrinkBeforeSuspend = imgProfile.shrinkAndUnloadEngineBeforeImage,
                                preShrinkTargetMb = imgProfile.requiredMemMb,
                                onError = { msg -> StageDirective.Abort(msg, ImageGenPhase.FAILED) },
                            ) { remTimeoutMs ->
                                val results = withTimeout(remTimeoutMs) {
                                    executor.runEphemeralImageBatch(listOf(job), blackboard) { _, step, total, rgb, _, _ ->
                                        val frac = (step.toFloat() / total.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                                        val curMs = clockNs() / 1_000_000L
                                        val etaTxt = StageEtaEstimator.formatEtaLabel(
                                            stageEtaEstimator.estimateRemainingMs(jobKey, curMs - stageStartMs, curMs),
                                            isArabic = blackboard.isArabicUi,
                                        )
                                        val stepPrefix = if (blackboard.isArabicUi) {
                                            "خطوة \u2066$step/$total\u2069"
                                        } else {
                                            "Step $step/$total"
                                        }
                                        val detail = if (etaTxt.isNotBlank()) "$stepPrefix · $etaTxt" else stepPrefix
                                        upsertStep(
                                            stage = stage,
                                            status = AgentStepStatus.RUNNING,
                                            detail = detail,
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
                    }

                    is AgentStage.ExtensibleNativeStage -> {
                        val args = stage.buildArgs(blackboard)
                        if (stage.leaseReq == LeaseRequirement.EXCLUSIVE_EPHEMERAL) {
                            activeWorkerSuffix = stage.workerProcessSuffix
                            runExclusiveEphemeral(
                                stage = stage,
                                workerProcessSuffix = stage.workerProcessSuffix,
                                isIncognito = blackboard.isIncognito,
                                alreadySuspended = engineSuspended,
                                markSuspended = { engineSuspended = it },
                                budget = budget,
                                onError = { msg -> StageDirective.Abort(msg, ImageGenPhase.FAILED) },
                            ) { remTimeoutMs ->
                                val res = withTimeout(remTimeoutMs) {
                                    executor.runExtensibleNativeStage(stage, args, blackboard)
                                }
                                stage.onResult(blackboard, res)
                            }
                        } else {
                            val res = withTimeout(budget.clampedStageTimeoutMs(stage.timeoutMs).coerceAtLeast(1L)) {
                                executor.runExtensibleNativeStage(stage, args, blackboard)
                            }
                            stage.onResult(blackboard, res)
                        }
                    }
                    }
                } catch (te: TimeoutCancellationException) {
                    if (stage.optionalSkippable && !activeCancelled.get() && !budget.isExhausted() && !leaseMachine.isFaultLatched) {
                        activeStageEtaKey?.let { stageEtaEstimator.recordFailureOrCancel(it) }
                        skippedIds += stage.stageId
                        upsertStep(
                            stage,
                            AgentStepStatus.DONE,
                            detail = if (blackboard.isArabicUi) {
                                "تم التخطي (انتهت المهلة)"
                            } else {
                                "Skipped (timed out — continuing)"
                            },
                            progressFraction = 1.0f,
                        )
                        stageTimedOutSkipped = true
                        StageDirective.Continue
                    } else {
                        throw te
                    }
                }
                if (stageTimedOutSkipped) continue

                if (activeCancelled.get()) {
                    activeStageEtaKey?.let { stageEtaEstimator.recordFailureOrCancel(it) }
                    upsertStep(
                        stage,
                        AgentStepStatus.FAILED,
                        detail = if (blackboard.isArabicUi) "تم الإلغاء" else "Cancelled",
                    )
                    if (!leaseMachine.isFaultLatched) {
                        leaseMachine.transitionTo(HardwareLeaseState.CANCELLED)
                    }
                    break
                }

                val stageEndNs = clockNs()
                val stageAdpfEndNs = adpfController.readClockNs()
                val stageEndMs = stageEndNs / 1_000_000L
                val stageDurMs = (stageEndMs - stageStartMs).coerceAtLeast(1L)
                val stageAdpfDurNs = (stageAdpfEndNs - stageAdpfStartNs).coerceAtLeast(1L)
                val isGpuHeavyStage = stage is AgentStage.ImageT2iStage || stage is AgentStage.ImageEditStage
                adpfController.reportStageDurationNs(
                    stageStartNs = stageAdpfStartNs,
                    stageEndNs = stageAdpfEndNs,
                    cpuDurationNs = if (isGpuHeavyStage) (stageAdpfDurNs / 4L).coerceAtLeast(1L) else stageAdpfDurNs,
                    gpuDurationNs = if (isGpuHeavyStage) stageAdpfDurNs else 0L,
                )
                when (directive) {
                    StageDirective.Continue -> {
                        activeStageEtaKey?.let { stageEtaEstimator.recordSuccess(it, stageDurMs, stageEndMs) }
                        upsertStep(stage, AgentStepStatus.DONE, progressFraction = 1.0f)
                    }
                    is StageDirective.SkipTo -> {
                        activeStageEtaKey?.let { stageEtaEstimator.recordSuccess(it, stageDurMs, stageEndMs) }
                        upsertStep(stage, AgentStepStatus.DONE, progressFraction = 1.0f)
                        while (queue.isNotEmpty() && queue.first().stageId != directive.stageId) {
                            val dropped = queue.removeFirst()
                            skippedIds += dropped.stageId
                        }
                    }
                    is StageDirective.InsertNext -> {
                        activeStageEtaKey?.let { stageEtaEstimator.recordSuccess(it, stageDurMs, stageEndMs) }
                        upsertStep(stage, AgentStepStatus.DONE, progressFraction = 1.0f)
                        queue.addFirst(directive.stage)
                    }
                    is StageDirective.InsertAllNext -> {
                        activeStageEtaKey?.let { stageEtaEstimator.recordSuccess(it, stageDurMs, stageEndMs) }
                        upsertStep(stage, AgentStepStatus.DONE, progressFraction = 1.0f)
                        for (s in directive.stages.asReversed()) {
                            queue.addFirst(s)
                        }
                    }
                    is StageDirective.Abort -> {
                        // Invalidate ETA bucket on failure so fast errors never corrupt ETA!
                        activeStageEtaKey?.let { stageEtaEstimator.recordFailureOrCancel(it) }
                        errorMessage = directive.reason
                        abortedPhase = directive.phase
                        blackboard.abortedReason = directive.reason
                        blackboard.abortedPhase = directive.phase
                        upsertStep(stage, AgentStepStatus.FAILED, detail = directive.reason)
                        if (!leaseMachine.isFaultLatched) {
                            leaseMachine.transitionTo(HardwareLeaseState.FAILED)
                        }
                        break
                    }
                }
                if (queue.isNotEmpty() &&
                    !activeCancelled.get() &&
                    !leaseMachine.isFaultLatched &&
                    !budget.isExhausted() &&
                    serenoDecision.yieldGapMs > 0L
                ) {
                    cooperativeYield(serenoDecision.yieldGapMs)
                }
            }
        } catch (te: TimeoutCancellationException) {
            activeStageEtaKey?.let { stageEtaEstimator.recordFailureOrCancel(it) }
            errorMessage = te.message?.takeIf { it.isNotBlank() } ?: "Pipeline stage timed out before completing"
            abortedPhase = ImageGenPhase.FAILED
            blackboard.abortedReason = errorMessage
            blackboard.abortedPhase = abortedPhase
            if (!leaseMachine.isFaultLatched) {
                leaseMachine.transitionTo(HardwareLeaseState.FAILED)
            }
        } catch (ce: CancellationException) {
            activeStageEtaKey?.let { stageEtaEstimator.recordFailureOrCancel(it) }
            activeCancelled.set(true)
            if (!leaseMachine.isFaultLatched) {
                leaseMachine.transitionTo(HardwareLeaseState.CANCELLED)
            }
        } catch (t: Throwable) {
            activeStageEtaKey?.let { stageEtaEstimator.recordFailureOrCancel(it) }
            errorMessage = t.message ?: "Pipeline stage failed"
            abortedPhase = ImageGenPhase.FAILED
            blackboard.abortedReason = errorMessage
            if (!leaseMachine.isFaultLatched) {
                leaseMachine.transitionTo(HardwareLeaseState.FAILED)
            }
        } finally {
            // Mandatory fail-closed teardown under NonCancellable: if the pipeline was cancelled or
            // timed out, awaitEphemeralWorkerDeath() and resumeEngine() MUST still run to completion
            // instead of throwing CancellationException and falsely latching FAULT_RECONCILE!
            withContext(NonCancellable) {
                if (engineSuspended) {
                    if (leaseMachine.state == HardwareLeaseState.RUNNING_EPHEMERAL) {
                        leaseMachine.transitionTo(HardwareLeaseState.AWAITING_PID_DEATH)
                    }
                    val pidGone = runCatching { executor.awaitEphemeralWorkerDeath(activeWorkerSuffix) }.getOrDefault(false)
                    val resumed = if (pidGone) {
                        leaseMachine.transitionTo(HardwareLeaseState.RESUMING)
                        runCatching { executor.resumeEngine(blackboard.isIncognito) }.getOrDefault(false)
                    } else {
                        false
                    }
                    if (!pidGone || !resumed) {
                        val reason = if (!pidGone) {
                            "Ephemeral worker ($activeWorkerSuffix) PID death unconfirmed"
                        } else {
                            "Engine resume failed during teardown"
                        }
                        leaseMachine.latchFaultReconcile(reason)
                    }
                    engineSuspended = false
                }
                // resetToIdle() is a strict no-op when latched in FAULT_RECONCILE!
                leaseMachine.resetToIdle()
                synchronized(cancelLock) {
                    activeRunId.compareAndSet(runId, 0L)
                    cancelledRunIds.remove(runId)
                }
            }
        }

        val wasCancelled = activeCancelled.get()
        val faultLatched = leaseMachine.isFaultLatched
        val ok = !wasCancelled && !deferredThermal && !budgetExhausted && !faultLatched && errorMessage.isBlank()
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
            budgetExhausted = budgetExhausted,
            faultReconcileLatched = faultLatched,
            abortedPhase = abortedPhase,
            errorMessage = errorMessage.ifBlank { if (faultLatched) leaseMachine.lastFaultReason else "" },
            steps = steps.toList(),
            leaseHistory = leaseMachine.history,
            executedStageIds = executedIds.toList(),
            skippedStageIds = skippedIds.toList(),
            imageCapabilityBlocked = imageCapabilityBlocked,
            imageBlockReason = imageBlockReason,
            visionShrinkTriggeredCount = visionShrinkTriggeredCount,
            imagePathAStrictApplied = imagePathAStrictApplied,
            imageDitCacheMb = imageDitCacheMb,
        )
    }

    private fun clampJobFor8GbPathAStrict(
        job: ImageRenderJob,
        baseRes: Int = DeviceMemoryTierPolicy.IMAGE_GEN_8GB_BASE_RESOLUTION,
    ): ImageRenderJob {
        if (max(job.width, job.height) <= 672) return job
        val (w, h) = ImageOrchestrator.dimensionsForAspectRatio(job.aspectRatio, baseRes = baseRes)
        return job.copy(width = w, height = h)
    }

    internal fun clampJobForSerenoMaxDim(
        job: ImageRenderJob,
        maxDim: Int,
    ): ImageRenderJob {
        if (maxDim < 256) return job
        if (max(job.width, job.height) <= maxDim) return job
        val (bucketW, bucketH) = ImageOrchestrator.dimensionsForAspectRatio(job.aspectRatio, baseRes = maxDim)
        return if (max(bucketW, bucketH) < max(job.width, job.height)) {
            job.copy(width = bucketW, height = bucketH)
        } else {
            job
        }
    }

    private suspend fun runExclusiveEphemeral(
        stage: AgentStage,
        workerProcessSuffix: String,
        isIncognito: Boolean,
        alreadySuspended: Boolean,
        markSuspended: (Boolean) -> Unit,
        budget: NonRefundableExecutionBudget,
        requiredMemMbOverride: Long = stage.requiredMemMb,
        preShrinkBeforeSuspend: Boolean = false,
        preShrinkTargetMb: Long = 0L,
        onError: (String) -> StageDirective,
        block: suspend (remTimeoutMs: Long) -> StageDirective,
    ): StageDirective {
        if (!alreadySuspended) {
            runCatchingCancellable { executor.releaseOcrWeightsForHandoff("exclusive_ephemeral:${stage.stageId}") }
            if (preShrinkBeforeSuspend && !executor.defersSuspendAndMemCheckToService) {
                regrowChurnGuard.recordProactiveLeaseShrink(
                    reason = "image_gen_8gb_pre_unload",
                    nowMs = clockNs() / 1_000_000L,
                )
                runCatchingCancellable {
                    executor.shrinkEngineForLease(
                        reason = "image_gen_8gb_pre_unload",
                        targetReclaimMb = preShrinkTargetMb,
                    )
                }
            }
            leaseMachine.transitionTo(HardwareLeaseState.SUSPENDING)
            val suspended = runCatchingCancellable { executor.suspendEngine(isIncognito) }.getOrDefault(false)
            if (!suspended) {
                leaseMachine.latchFaultReconcile("Mid-suspend error before ${stage.stageId}")
                return onError("Could not suspend Qwen4 engine cleanly before ephemeral stage")
            }
            val released = runCatchingCancellable { executor.verifyEngineReleased() }.getOrDefault(false)
            if (!released) {
                leaseMachine.latchFaultReconcile("Engine release proof unconfirmed after suspend")
                return onError("Engine hardware release proof not confirmed")
            }
            markSuspended(true)
        }

        // Post-await freshness re-check: ALWAYS re-read fresh /proc/meminfo AFTER SUSPENDING completes!
        leaseMachine.transitionTo(HardwareLeaseState.VERIFYING_MEM_AVAIL)
        if (!executor.defersSuspendAndMemCheckToService) {
            val freshPostSuspendMemAvail = executor.readMemAvailableMb()
            lastPostSuspendMemAvailMb = freshPostSuspendMemAvail
            val memCheck = ImageHandoffLeasePolicy.evaluateMemAvailable(
                memAvailMb = freshPostSuspendMemAvail,
                requiredImageMb = requiredMemMbOverride,
            )
            if (!memCheck.allowed) {
                val resumed = withContext(NonCancellable) {
                    leaseMachine.transitionTo(HardwareLeaseState.RESUMING)
                    val ok = runCatching { executor.resumeEngine(isIncognito) }.getOrDefault(false)
                    markSuspended(false)
                    ok
                }
                if (!resumed) {
                    leaseMachine.latchFaultReconcile("Engine resume failed after low post-suspend memory abort")
                    return onError("Engine resume failed after low-memory abort")
                }
                leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
                return onError(memCheck.reason)
            }
        }

        val remTimeoutMs = budget.clampedStageTimeoutMs(stage.timeoutMs)
        if (remTimeoutMs <= 0L) {
            val resumed = withContext(NonCancellable) {
                leaseMachine.transitionTo(HardwareLeaseState.RESUMING)
                val ok = runCatching { executor.resumeEngine(isIncognito) }.getOrDefault(false)
                markSuspended(false)
                ok
            }
            if (!resumed) {
                leaseMachine.latchFaultReconcile("Engine resume failed after budget exhaustion")
            } else {
                leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
            }
            return onError("Execution budget exhausted before ${stage.stageId}")
        }

        leaseMachine.transitionTo(HardwareLeaseState.RUNNING_EPHEMERAL)
        return try {
            block(remTimeoutMs)
        } catch (te: TimeoutCancellationException) {
            runCatching { executor.cancelActiveNativeWork(activeRunId.get()) }
            val secs = (remTimeoutMs / 1000L).coerceAtLeast(1L)
            onError("Stage ${stage.stageId} timed out after ${secs}s")
        } catch (ce: CancellationException) {
            runCatching { executor.cancelActiveNativeWork(activeRunId.get()) }
            throw ce
        } catch (t: Throwable) {
            onError(t.message ?: "Ephemeral worker crashed unexpectedly")
        } finally {
            // Fail-closed teardown under NonCancellable: confirm BOTH worker PID death AND engine
            // resume even on coroutine cancellation, else latch FAULT_RECONCILE!
            withContext(NonCancellable) {
                leaseMachine.transitionTo(HardwareLeaseState.AWAITING_PID_DEATH)
                val pidGone = runCatching { executor.awaitEphemeralWorkerDeath(workerProcessSuffix) }.getOrDefault(false)
                if (!pidGone) {
                    markSuspended(false)
                    leaseMachine.latchFaultReconcile("Ephemeral worker ($workerProcessSuffix) PID death unconfirmed")
                } else {
                    leaseMachine.transitionTo(HardwareLeaseState.RESUMING)
                    val resumed = runCatching { executor.resumeEngine(isIncognito) }.getOrDefault(false)
                    markSuspended(false)
                    if (!resumed) {
                        leaseMachine.latchFaultReconcile("Engine resume failed after $workerProcessSuffix teardown")
                    } else {
                        leaseMachine.transitionTo(HardwareLeaseState.RUNNING_STAGE)
                    }
                }
            }
        }
    }

    private fun etaKeyFor(
        stage: AgentStage,
        blackboard: PipelineBlackboard,
        job: ImageRenderJob? = null,
    ): StageEtaKey {
        val modelId = (blackboard.extras["preferredImagePackId"] as? String)
            ?.takeIf { it.isNotBlank() }
            ?: (blackboard.extras["activeModelId"] as? String)?.takeIf { it.isNotBlank() }
            ?: "default"
        val resBucket = if (job != null) {
            StageEtaKey.bucketResolution(job.width, job.height)
        } else {
            val (w, h) = ImageOrchestrator.dimensionsForAspectRatio(blackboard.aspectRatio)
            StageEtaKey.bucketResolution(w, h)
        }
        val kind = when (stage) {
            is AgentStage.LlmStage -> "llm:${stage.role.name.lowercase()}"
            is AgentStage.NetworkCpuStage -> "cpu:${stage.stageId}"
            is AgentStage.CuaStepStage -> "cua:${stage.stageId}"
            is AgentStage.ImageT2iStage -> "image:t2i"
            is AgentStage.ImageEditStage -> "image:edit"
            is AgentStage.ExtensibleNativeStage -> "ext:${stage.workerProcessSuffix}"
        }
        return StageEtaKey(stageKind = kind, modelId = modelId, resBucket = resBucket)
    }

    companion object {
        const val MAX_BATCHED_IMAGE_SLOTS: Int = 2
        const val IMAGE_WORKER_SUFFIX: String = ":image"
        const val EXTRA_IMAGE_DIT_CACHE_MB: String = "imageDitCacheMb"
        const val EXTRA_IMAGE_ENABLE_GPU_VAE: String = "imageEnableGpuVae"
        const val EXTRA_IMAGE_PATH_A_STRICT: String = "imagePathAStrict"
        const val EXTRA_SERENO_PACING_DECISION: String = "serenoPacingDecision"
        const val EXTRA_SERENO_BATCH_SCALE: String = "serenoBatchScale"
        const val EXTRA_SERENO_SPEC_MAX_K: String = "serenoSpeculativeMaxK"
        const val EXTRA_SERENO_MAX_IMAGE_DIM: String = "serenoMaxImageDim"
        const val EXTRA_SERENO_PREFER_EFFICIENCY: String = "serenoPreferPowerEfficiency"
        const val DEFAULT_IMAGE_PIPELINE_BUDGET_MS: Long = 240_000L
        const val MING_IMAGE_STAGE_TIMEOUT_MS: Long = 300_000L
        const val MING_IMAGE_PIPELINE_BUDGET_MS: Long = 360_000L
        const val DEFAULT_RESEARCH_ARTIFACT_BUDGET_MS: Long = 180_000L
        const val DEFAULT_RECONCILE_MIN_MEM_MB: Long = 2_048L
        const val DEFAULT_CUA_LOW_MEM_SUSPEND_MB: Long = 1_024L

        /**
         * Resolves pipeline budget cleanly: grants `240 s` for fast 4-step `FLUX.2` packs (enough
         * for suspend + render + resume even under thermal load) and `360 s` for 8–12 step legacy
         * packs so `render_initial` never prematurely times out.
         */
        fun recommendedImagePipelineBudgetMs(
            steps: Int,
            @Suppress("UNUSED_PARAMETER") memTotalMb: Long = 0L,
        ): Long = if (steps >= 8) MING_IMAGE_PIPELINE_BUDGET_MS else DEFAULT_IMAGE_PIPELINE_BUDGET_MS

        private val _cpuVoiceLease = MutableStateFlow(CpuVoiceLeaseSnapshot())
        val cpuVoiceLeaseSnapshot: StateFlow<CpuVoiceLeaseSnapshot> = _cpuVoiceLease.asStateFlow()

        /**
         * Registers or releases CPU voice activity telemetry for `libharmony_audio_engine.so`
         * (`Audar-TTS` / `Cohere ASR`) with RAM-tier-aware [LeaseRequirement]:
         * - `16 GB+` healthy (or unspecified default `memTotalMb == 0L`): [LeaseRequirement.NONE] (`GAP-A02`).
         * - `12 GB` (or pressured `16 GB+`): [LeaseRequirement.SHRINK_LLM_BEFORE_LOAD].
         * - `8 GB`: [LeaseRequirement.TURN_TAKING_EXCLUSIVE].
         */
        fun recordCpuVoiceSessionActive(
            active: Boolean,
            threads: Int = 0,
            clockMs: Long = defaultMonotonicClockMs(),
            memTotalMb: Long = 0L,
            memAvailMb: Long = 0L,
            swapTotalMb: Long = 0L,
            swapFreeMb: Long = -1L,
            voicePhase: VoiceTurnPhase = if (active) VoiceTurnPhase.ASR_LISTENING else VoiceTurnPhase.IDLE,
        ) {
            val safeThreads = if (active) threads.coerceIn(1, 8) else 0
            val snap = LiveMemorySnapshot.fromMb(
                memTotalMb = memTotalMb,
                memAvailMb = memAvailMb,
                swapTotalMb = swapTotalMb,
                swapFreeMb = swapFreeMb,
            )
            val effectiveReq = if (!active) {
                LeaseRequirement.NONE
            } else {
                when (DeviceMemoryTierPolicy.resolveVoiceLeasePolicy(snap)) {
                    VoiceLeasePolicy.CO_RESIDENT_NONE -> LeaseRequirement.NONE
                    VoiceLeasePolicy.ELASTIC_SHRINK_COEXIST -> LeaseRequirement.SHRINK_LLM_BEFORE_LOAD
                    VoiceLeasePolicy.TURN_TAKING_SEQUENTIAL -> LeaseRequirement.TURN_TAKING_EXCLUSIVE
                }
            }
            _cpuVoiceLease.value = CpuVoiceLeaseSnapshot(
                active = active,
                threads = safeThreads,
                leaseRequirement = effectiveReq,
                updatedAtMs = clockMs,
                ramTier = snap.ramTier,
                voicePhase = if (active) voicePhase else VoiceTurnPhase.IDLE,
            )
        }

        private fun badgeFor(req: LeaseRequirement): String = when (req) {
            LeaseRequirement.NONE -> "CPU/Web"
            LeaseRequirement.ENGINE_RESIDENT -> "NPU · Qwen4"
            LeaseRequirement.SHRINK_LLM_BEFORE_LOAD -> "Elastic NPU Shrink"
            LeaseRequirement.TURN_TAKING_EXCLUSIVE -> "Turn-Taking Voice Lease"
            LeaseRequirement.EXCLUSIVE_EPHEMERAL -> "Exclusive NPU Lease"
        }
    }
}
