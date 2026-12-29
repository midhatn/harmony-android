// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import java.util.Locale

/**
 * Immutable snapshot of [SustainedHeadroomGuard] state for diagnostics, SERENO pacing,
 * HTP lifecycle teardown decisions, and pure-JVM unit testing.
 */
data class SustainedHeadroomState(
    val sustainedCritical: Boolean = false,
    val transientSpikeSuppressed: Boolean = false,
    val latchedByOsCritical: Boolean = false,
    val rearmPending: Boolean = false,
    val consecutiveHighReadings: Int = 0,
    val highStreakDurationMs: Long = 0L,
    val lastHeadroom: Float? = null,
    val lastThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val cutoffHeadroom: Float = SustainedHeadroomGuard.DEFAULT_CUTOFF_HEADROOM,
    val rearmHeadroomThreshold: Float = SustainedHeadroomGuard.DEFAULT_CUTOFF_HEADROOM - SustainedHeadroomGuard.DEFAULT_REARM_HYSTERESIS,
)

/**
 * Start-or-refuse gate result returned by [SustainedHeadroomGuard.evaluateStartOrRefuse].
 */
data class ThermalStartGateDecision(
    val allowed: Boolean,
    val reason: String,
    val state: SustainedHeadroomState,
)

/**
 * Clean-room HyperOS / Android 16 sustained-headroom thermal hysteresis guard (`[B4]`).
 *
 * Mobile OEM thermal HALs (notably Xiaomi HyperOS and selected Android 15/16 builds) can emit
 * brief single-sample `PowerManager.getThermalHeadroom(30)` spikes `>= 1.0f` during app cold-start
 * or momentary bursts while silicon skin status remains `NONE`/`LIGHT`/`MODERATE`. Aborting or
 * tearing down Hexagon CDSP immediately on a single transient reading causes false cutoffs.
 *
 * This guard enforces three deterministic invariants:
 * 1. **Immediate OS critical escalation (`0 ms` delay):** Android `THERMAL_STATUS_CRITICAL` (`>= 4`)
 *    latches [SustainedHeadroomState.sustainedCritical] immediately without waiting.
 * 2. **Sustained headroom confirmation:** A `headroom30s >= cutoffHeadroom` reading (`>= 1.0f` by
 *    default) only latches [SustainedHeadroomState.sustainedCritical] after BOTH
 *    `consecutiveHighReadings >= minConsecutiveReadings` (default `3`) AND uninterrupted
 *    `highStreakDurationMs >= minSustainedMs` (default `20_000 ms`). Any single cool or unavailable
 *    (`NaN`/null) sample resets the streak.
 * 3. **Re-arm hysteresis:** Once latched, the guard refuses restarts via [evaluateStartOrRefuse]
 *    and stays latched until thermal status drops below `THERMAL_STATUS_SEVERE` AND headroom cools
 *    strictly below `cutoffHeadroom - rearmHysteresis` (default `0.92f`), preventing thermal flapping.
 */
class SustainedHeadroomGuard(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val defaultCutoffHeadroom: Float = DEFAULT_CUTOFF_HEADROOM,
    val rearmHysteresis: Float = DEFAULT_REARM_HYSTERESIS,
    val minSustainedMs: Long = DEFAULT_MIN_SUSTAINED_MS,
    val minConsecutiveReadings: Int = DEFAULT_MIN_CONSECUTIVE_READINGS,
) {
    private val lock = Any()

    private var firstHighAtMs: Long = Long.MIN_VALUE
    private var consecutiveHigh: Int = 0
    private var lastStreakDurationMs: Long = 0L
    private var latchedSustained: Boolean = false
    private var latchedOsCritical: Boolean = false
    private var lastHeadroom: Float? = null
    private var lastThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var lastState: SustainedHeadroomState = SustainedHeadroomState(
        cutoffHeadroom = defaultCutoffHeadroom,
        rearmHeadroomThreshold = computeRearmThreshold(defaultCutoffHeadroom, rearmHysteresis),
    )

    fun snapshot(): SustainedHeadroomState = synchronized(lock) { lastState }

    fun recordSample(
        headroom30s: Float?,
        thermalStatus: Int,
        cutoffHeadroom: Float = defaultCutoffHeadroom,
        nowMs: Long = clockMs(),
    ): SustainedHeadroomState = synchronized(lock) {
        val effectiveCutoff = cutoffHeadroom
            .takeIf { it.isFinite() && it > 0.1f } ?: defaultCutoffHeadroom
        val effectiveRearm = computeRearmThreshold(effectiveCutoff, rearmHysteresis)
        val validHeadroom = headroom30s?.takeIf { it.isFinite() && it >= 0.0f }
        val knownStatus = ThermalCoolingHysteresis.isKnownAndroidThermalStatus(thermalStatus)
        val normalizedStatus = if (knownStatus) thermalStatus else lastThermalStatus

        lastHeadroom = validHeadroom
        lastThermalStatus = normalizedStatus

        // 1. OS THERMAL_STATUS_CRITICAL (4..6) ALWAYS latches immediately (0 ms delay).
        if (knownStatus && thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) {
            if (validHeadroom != null && validHeadroom >= effectiveCutoff) {
                if (firstHighAtMs == Long.MIN_VALUE) {
                    firstHighAtMs = nowMs
                    consecutiveHigh = 1
                    lastStreakDurationMs = 0L
                } else {
                    consecutiveHigh++
                    lastStreakDurationMs = (nowMs - firstHighAtMs).coerceAtLeast(0L)
                }
            }
            latchedSustained = true
            latchedOsCritical = true
            val state = SustainedHeadroomState(
                sustainedCritical = true,
                transientSpikeSuppressed = false,
                latchedByOsCritical = true,
                rearmPending = true,
                consecutiveHighReadings = consecutiveHigh,
                highStreakDurationMs = lastStreakDurationMs,
                lastHeadroom = validHeadroom,
                lastThermalStatus = normalizedStatus,
                cutoffHeadroom = effectiveCutoff,
                rearmHeadroomThreshold = effectiveRearm,
            )
            lastState = state
            return@synchronized state
        }

        // 2. Non-critical OS status: evaluate headroom against sustained cutoff and re-arm hysteresis.
        val isHighHeadroom = validHeadroom != null && validHeadroom >= effectiveCutoff
        var transientSuppressed = false

        if (isHighHeadroom) {
            if (firstHighAtMs == Long.MIN_VALUE) {
                firstHighAtMs = nowMs
                consecutiveHigh = 1
                lastStreakDurationMs = 0L
            } else {
                consecutiveHigh++
                lastStreakDurationMs = (nowMs - firstHighAtMs).coerceAtLeast(0L)
            }
            val reachedSustained = consecutiveHigh >= minConsecutiveReadings.coerceAtLeast(1) &&
                lastStreakDurationMs >= minSustainedMs.coerceAtLeast(0L)
            if (reachedSustained) {
                latchedSustained = true
                latchedOsCritical = false
            } else if (!latchedSustained) {
                transientSuppressed = true
            }
        } else {
            // Any cool or unavailable reading resets an unlatched high-headroom streak.
            firstHighAtMs = Long.MIN_VALUE
            consecutiveHigh = 0
            lastStreakDurationMs = 0L

            if (latchedSustained) {
                val statusCooled = normalizedStatus < PowerManager.THERMAL_STATUS_SEVERE
                // When latched via sustained headroom (!latchedOsCritical), require a genuine
                // finite cool headroom reading (< effectiveRearm) to clear — rate-limited NaN/null
                // polls MUST NOT defeat re-arm hysteresis! Only allow null headroom to clear an
                // OS-CRITICAL latch (for devices without headroom sensors once OS status cools).
                val headroomCooled = if (latchedOsCritical) {
                    validHeadroom == null || validHeadroom < effectiveRearm
                } else {
                    validHeadroom != null && validHeadroom < effectiveRearm
                }
                if (statusCooled && headroomCooled) {
                    latchedSustained = false
                    latchedOsCritical = false
                }
            }
        }

        val state = SustainedHeadroomState(
            sustainedCritical = latchedSustained,
            transientSpikeSuppressed = transientSuppressed,
            latchedByOsCritical = latchedOsCritical,
            rearmPending = latchedSustained,
            consecutiveHighReadings = consecutiveHigh,
            highStreakDurationMs = lastStreakDurationMs,
            lastHeadroom = validHeadroom,
            lastThermalStatus = normalizedStatus,
            cutoffHeadroom = effectiveCutoff,
            rearmHeadroomThreshold = effectiveRearm,
        )
        lastState = state
        state
    }

    /**
     * Records an OS `PowerManager.OnThermalStatusChangedListener` status transition WITHOUT
     * supplying a headroom sample.
     *
     * Unlike [recordSample], status-only callbacks NEVER wipe an in-progress high-headroom streak
     * and NEVER clear a sustained-headroom latch (`!latchedOsCritical`). OS `THERMAL_STATUS_CRITICAL`
     * still latches immediately (`0 ms`), and an OS-CRITICAL latch on devices without headroom
     * telemetry clears cleanly once status cools below `THERMAL_STATUS_SEVERE` (provided the last
     * known headroom, if any, is also below the re-arm threshold).
     */
    fun recordThermalStatusOnly(
        thermalStatus: Int,
        nowMs: Long = clockMs(),
    ): SustainedHeadroomState = synchronized(lock) {
        val knownStatus = ThermalCoolingHysteresis.isKnownAndroidThermalStatus(thermalStatus)
        val normalizedStatus = if (knownStatus) thermalStatus else lastThermalStatus
        val effectiveCutoff = lastState.cutoffHeadroom
        val effectiveRearm = lastState.rearmHeadroomThreshold
        lastThermalStatus = normalizedStatus

        if (knownStatus && thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) {
            latchedSustained = true
            latchedOsCritical = true
        } else if (latchedSustained && latchedOsCritical && normalizedStatus < PowerManager.THERMAL_STATUS_SEVERE) {
            val knownHr = lastHeadroom
            if (knownHr == null || knownHr < effectiveRearm) {
                latchedSustained = false
                latchedOsCritical = false
            }
        }

        val streakDuration = if (firstHighAtMs != Long.MIN_VALUE) {
            (nowMs - firstHighAtMs).coerceAtLeast(lastStreakDurationMs)
        } else {
            lastStreakDurationMs
        }
        val state = SustainedHeadroomState(
            sustainedCritical = latchedSustained,
            transientSpikeSuppressed = !latchedSustained && consecutiveHigh > 0,
            latchedByOsCritical = latchedOsCritical,
            rearmPending = latchedSustained,
            consecutiveHighReadings = consecutiveHigh,
            highStreakDurationMs = streakDuration,
            lastHeadroom = lastHeadroom,
            lastThermalStatus = normalizedStatus,
            cutoffHeadroom = effectiveCutoff,
            rearmHeadroomThreshold = effectiveRearm,
        )
        lastState = state
        state
    }

    /**
     * Evaluates whether starting or restarting heavy local inference is safe (`startOrRefuse`).
     * Refuses when OS thermal status is `CRITICAL` or sustained headroom cutoff is latched (including
     * during re-arm hysteresis cooldown), while allowing starts through transient single-sample spikes.
     */
    fun evaluateStartOrRefuse(
        headroom30s: Float?,
        thermalStatus: Int,
        cutoffHeadroom: Float = defaultCutoffHeadroom,
        nowMs: Long = clockMs(),
    ): ThermalStartGateDecision {
        val state = recordSample(
            headroom30s = headroom30s,
            thermalStatus = thermalStatus,
            cutoffHeadroom = cutoffHeadroom,
            nowMs = nowMs,
        )
        return when {
            state.latchedByOsCritical -> ThermalStartGateDecision(
                allowed = false,
                reason = "thermal_critical_os",
                state = state,
            )
            state.sustainedCritical && state.consecutiveHighReadings == 0 -> ThermalStartGateDecision(
                allowed = false,
                reason = "thermal_rearm_hysteresis_cooldown",
                state = state,
            )
            state.sustainedCritical -> ThermalStartGateDecision(
                allowed = false,
                reason = "thermal_sustained_headroom",
                state = state,
            )
            state.transientSpikeSuppressed -> ThermalStartGateDecision(
                allowed = true,
                reason = "transient_headroom_spike_suppressed",
                state = state,
            )
            else -> ThermalStartGateDecision(
                allowed = true,
                reason = "nominal",
                state = state,
            )
        }
    }

    /**
     * Explicitly re-arms the guard (e.g. after user-initiated cooldown or manual reset).
     */
    fun rearm() = synchronized(lock) {
        firstHighAtMs = Long.MIN_VALUE
        consecutiveHigh = 0
        lastStreakDurationMs = 0L
        latchedSustained = false
        latchedOsCritical = false
        lastState = lastState.copy(
            sustainedCritical = false,
            transientSpikeSuppressed = false,
            latchedByOsCritical = false,
            rearmPending = false,
            consecutiveHighReadings = 0,
            highStreakDurationMs = 0L,
        )
    }

    fun resetForTest() = synchronized(lock) {
        firstHighAtMs = Long.MIN_VALUE
        consecutiveHigh = 0
        lastStreakDurationMs = 0L
        latchedSustained = false
        latchedOsCritical = false
        lastHeadroom = null
        lastThermalStatus = PowerManager.THERMAL_STATUS_NONE
        lastState = SustainedHeadroomState(
            cutoffHeadroom = defaultCutoffHeadroom,
            rearmHeadroomThreshold = computeRearmThreshold(defaultCutoffHeadroom, rearmHysteresis),
        )
    }

    companion object {
        const val DEFAULT_CUTOFF_HEADROOM: Float = 1.0f
        const val DEFAULT_REARM_HYSTERESIS: Float = 0.08f
        const val DEFAULT_MIN_SUSTAINED_MS: Long = 20_000L
        const val DEFAULT_MIN_CONSECUTIVE_READINGS: Int = 3

        private fun computeRearmThreshold(cutoff: Float, hysteresis: Float): Float =
            (cutoff - hysteresis.coerceIn(0.01f, 0.5f)).coerceAtLeast(0.1f)
    }
}

/**
 * Assessment emitted when the UI returns to foreground while a background generation stream was active.
 */
data class BackgroundFreezeAssessment(
    val likelyFrozen: Boolean,
    val awayDurationMs: Long,
    val piecesWhileAway: Long,
    val streamStillRunning: Boolean,
    val guidanceMessage: String = "",
)

/**
 * Clean-room silent OEM background foreground-service freeze detector (`[B4]`).
 *
 * Certain OEM Android skins (such as HyperOS / MIUI / aggressive battery managers) can silently
 * pause CPU/network progress of a valid Foreground Service after the user backgrounds the app
 * without throwing an exception or killing the process. This detector tracks elapsed background
 * time and emitted stream pieces and flags a likely OEM freeze when:
 * `streamStillRunning && awayMs >= 20_000 ms && piecesWhileAway <= 2`.
 *
 * When a user chooses to adjust battery policy, [buildAppBatterySettingsIntent] strictly opens the
 * standard Play-safe `Settings.ACTION_APPLICATION_DETAILS_SETTINGS` screen (`+0` permissions;
 * never requests Play-restricted battery-optimization bypass permissions).
 */
class BackgroundFreezeDetector(
    private val clockMs: () -> Long = ::defaultMonotonicClockMs,
    val minBackgroundAwayMs: Long = MIN_BACKGROUND_AWAY_MS,
    val maxPiecesForStall: Long = MAX_PIECES_FOR_STALL,
) {
    private val lock = Any()
    private var streamRunning: Boolean = false
    private var uiBackgrounded: Boolean = false
    private var backgroundedAtMs: Long = Long.MIN_VALUE
    private var piecesWhileAway: Long = 0L
    private var lastResult: BackgroundFreezeAssessment? = null

    val isStreamRunning: Boolean
        get() = synchronized(lock) { streamRunning }

    val isUiBackgrounded: Boolean
        get() = synchronized(lock) { uiBackgrounded }

    fun lastAssessment(): BackgroundFreezeAssessment? = synchronized(lock) { lastResult }

    fun onStreamStarted(nowMs: Long = clockMs()) = synchronized(lock) {
        streamRunning = true
        piecesWhileAway = 0L
        if (uiBackgrounded) {
            backgroundedAtMs = nowMs
        }
    }

    fun onStreamPiece(pieceCount: Long = 1L) = synchronized(lock) {
        if (streamRunning && uiBackgrounded) {
            piecesWhileAway += pieceCount.coerceAtLeast(1L)
        }
    }

    fun onStreamEnded() = synchronized(lock) {
        streamRunning = false
        piecesWhileAway = 0L
    }

    fun onUiBackgrounded(nowMs: Long = clockMs()) = synchronized(lock) {
        uiBackgrounded = true
        backgroundedAtMs = nowMs
        piecesWhileAway = 0L
    }

    fun onUiForegrounded(
        isArabic: Boolean = Locale.getDefault().language.equals("ar", ignoreCase = true),
        nowMs: Long = clockMs(),
    ): BackgroundFreezeAssessment = synchronized(lock) {
        val awayMs = if (uiBackgrounded && backgroundedAtMs != Long.MIN_VALUE) {
            (nowMs - backgroundedAtMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val pieces = piecesWhileAway
        val running = streamRunning
        uiBackgrounded = false
        backgroundedAtMs = Long.MIN_VALUE
        piecesWhileAway = 0L

        val frozen = isLikelyBackgroundFrozen(
            awayMs = awayMs,
            piecesWhileAway = pieces,
            stillRunning = running,
            minAwayMs = minBackgroundAwayMs,
            maxPieces = maxPiecesForStall,
        )
        val assessment = BackgroundFreezeAssessment(
            likelyFrozen = frozen,
            awayDurationMs = awayMs,
            piecesWhileAway = pieces,
            streamStillRunning = running,
            guidanceMessage = if (frozen) guidanceForLocale(isArabic) else "",
        )
        lastResult = assessment
        assessment
    }

    fun resetForTest() = synchronized(lock) {
        streamRunning = false
        uiBackgrounded = false
        backgroundedAtMs = Long.MIN_VALUE
        piecesWhileAway = 0L
        lastResult = null
    }

    companion object {
        const val MIN_BACKGROUND_AWAY_MS: Long = 20_000L
        const val MAX_PIECES_FOR_STALL: Long = 2L

        /**
         * Pure predicate detecting silent OEM background pausing of an active generation stream.
         */
        fun isLikelyBackgroundFrozen(
            awayMs: Long,
            piecesWhileAway: Long,
            stillRunning: Boolean,
            minAwayMs: Long = MIN_BACKGROUND_AWAY_MS,
            maxPieces: Long = MAX_PIECES_FOR_STALL,
        ): Boolean = stillRunning && awayMs >= minAwayMs && piecesWhileAway <= maxPieces

        fun guidanceForLocale(isArabic: Boolean): String = if (isArabic) {
            "توقّف التوليد مؤقتًا في الخلفية. افتح معلومات التطبيق ← البطارية واختر «غير مقيّد» حتى لا يوقف النظام الردود المحلية أثناء تبديل التطبيقات."
        } else {
            "Generation paused while in the background. Open App info → Battery and choose Unrestricted so Android does not pause offline replies."
        }

        /**
         * Play-compliant zero-extra-permission Intent routing directly to Android's standard
         * App Details settings page (`Settings.ACTION_APPLICATION_DETAILS_SETTINGS`), with zero
         * battery-optimization bypass permissions.
         */
        fun buildAppBatterySettingsIntent(context: Context): Intent =
            buildAppBatterySettingsIntentForPackage(context.packageName)

        internal fun buildAppBatterySettingsIntentForPackage(packageName: String): Intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
    }
}
