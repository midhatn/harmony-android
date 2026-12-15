// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

/**
 * Pure, JVM-testable Single-Accelerator Lease state machine & `MemAvailable` guard governing
 * mutual-exclusion handoff between `:engine` (Qwen4) and ephemeral `:image` (`HarmonyImageService`).
 */
enum class ImageHandoffPhase(val wire: String) {
    IDLE("IDLE"),
    SUSPENDING_ENGINE("SUSPENDING_ENGINE"),
    PHASE_SUSPENDED("PHASE_SUSPENDED"),
    CHECKING_MEMORY("CHECKING_MEMORY"),
    RUNNING_IMAGE("RUNNING_IMAGE"),
    AWAITING_IMAGE_DEATH("AWAITING_IMAGE_DEATH"),
    RESUMING_ENGINE("RESUMING_ENGINE"),
    COMPLETED("COMPLETED"),
    FAILED("FAILED"),
}

data class ImageHandoffMemDecision(
    val allowed: Boolean,
    val memAvailMb: Long,
    val requiredImageMb: Long,
    val requiredWithHeadroomMb: Long,
    val reason: String = "",
)

object ImageHandoffLeasePolicy {
    /** Mandatory OS headroom margin above peak `:image` stage RAM (`#1001` / `#1055`). */
    const val HEADROOM_MARGIN_MB: Long = 768L

    /** Default peak stage RAM requirement for `FLUX.2-klein-4B` `Q-Max` (`4.85 GB` ≈ `4966 MiB`). */
    const val DEFAULT_FLUX2_REQUIRED_MB: Long = 4_966L

    /**
     * Verifies via `/proc/meminfo` `MemAvailable` (immune to OEM virtual RAM) that the device has
     * at least `requiredImageMb + 768 MiB` free BEFORE binding ephemeral `:image`.
     */
    fun evaluateMemAvailable(
        memAvailMb: Long,
        requiredImageMb: Long = DEFAULT_FLUX2_REQUIRED_MB,
    ): ImageHandoffMemDecision {
        val safeReq = requiredImageMb.coerceAtLeast(512L)
        val threshold = safeReq + HEADROOM_MARGIN_MB
        return if (memAvailMb >= threshold) {
            ImageHandoffMemDecision(
                allowed = true,
                memAvailMb = memAvailMb,
                requiredImageMb = safeReq,
                requiredWithHeadroomMb = threshold,
            )
        } else {
            ImageHandoffMemDecision(
                allowed = false,
                memAvailMb = memAvailMb,
                requiredImageMb = safeReq,
                requiredWithHeadroomMb = threshold,
                reason = "Not enough free memory for local image generation " +
                    "(${memAvailMb} MiB available, need >= ${threshold} MiB). Close background apps and try again.",
            )
        }
    }

    /**
     * Enforces valid deterministic transitions of the Single-Accelerator Lease.
     */
    fun isValidTransition(from: ImageHandoffPhase, to: ImageHandoffPhase): Boolean = when (from) {
        ImageHandoffPhase.IDLE -> to == ImageHandoffPhase.SUSPENDING_ENGINE || to == ImageHandoffPhase.CHECKING_MEMORY
        ImageHandoffPhase.SUSPENDING_ENGINE -> to == ImageHandoffPhase.PHASE_SUSPENDED || to == ImageHandoffPhase.FAILED
        ImageHandoffPhase.PHASE_SUSPENDED -> to == ImageHandoffPhase.CHECKING_MEMORY || to == ImageHandoffPhase.RESUMING_ENGINE
        ImageHandoffPhase.CHECKING_MEMORY -> to == ImageHandoffPhase.RUNNING_IMAGE || to == ImageHandoffPhase.RESUMING_ENGINE || to == ImageHandoffPhase.FAILED
        ImageHandoffPhase.RUNNING_IMAGE -> to == ImageHandoffPhase.AWAITING_IMAGE_DEATH || to == ImageHandoffPhase.FAILED
        ImageHandoffPhase.AWAITING_IMAGE_DEATH -> to == ImageHandoffPhase.RESUMING_ENGINE || to == ImageHandoffPhase.COMPLETED || to == ImageHandoffPhase.FAILED
        ImageHandoffPhase.RESUMING_ENGINE -> to == ImageHandoffPhase.COMPLETED || to == ImageHandoffPhase.FAILED
        ImageHandoffPhase.COMPLETED, ImageHandoffPhase.FAILED -> to == ImageHandoffPhase.IDLE
    }
}

/**
 * Stateful tracker recording exact Single-Accelerator Lease transitions for diagnostics & unit testing.
 */
class ImageHandoffLeaseMachine {
    var phase: ImageHandoffPhase = ImageHandoffPhase.IDLE
        private set

    private val _history = mutableListOf(ImageHandoffPhase.IDLE)
    val history: List<ImageHandoffPhase> get() = _history.toList()

    fun transitionTo(next: ImageHandoffPhase): Boolean {
        if (!ImageHandoffLeasePolicy.isValidTransition(phase, next)) return false
        phase = next
        _history += next
        return true
    }

    fun reset() {
        phase = ImageHandoffPhase.IDLE
        _history.clear()
        _history += ImageHandoffPhase.IDLE
    }
}
