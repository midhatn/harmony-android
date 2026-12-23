// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.agent

import android.content.Intent
import android.os.BatteryManager
import java.util.concurrent.atomic.AtomicReference

enum class BatteryGuardPhase(val wire: String) {
    HEALTHY("healthy"),
    LOW_BATTERY_SAVED("low_battery_saved"),
    CRITICAL_PAUSED("critical_paused"),
    SHUTDOWN_SAVED("shutdown_saved"),
}

data class BatteryGuardStatus(
    val phase: BatteryGuardPhase = BatteryGuardPhase.HEALTHY,
    val batteryPercent: Int = 100,
    val isCharging: Boolean = false,
    val bannerMessageEn: String = "",
    val bannerMessageAr: String = "",
    val lastCheckpointFlushedAtMs: Long = 0L,
    val pausedAgentCount: Int = 0,
) {
    val shouldShowBanner: Boolean
        get() = phase != BatteryGuardPhase.HEALTHY && bannerMessageEn.isNotBlank()
}

/**
 * Zero-permission low-battery (`<= 10%` / `<= 5%`) & `ACTION_SHUTDOWN` graceful checkpoint guard:
 * - Uses strictly standard Android `BatteryManager` + runtime `ACTION_BATTERY_CHANGED` /
 *   `ACTION_BATTERY_LOW` / `ACTION_SHUTDOWN` broadcasts (`0` manifest permissions!).
 * - **Low battery (`<= 10%` and NOT charging):** flushes an atomic checkpoint of all active agent
 *   lanes + partial assistant output + optional KV/session checkpoint callback (when recovery is ON
 *   and NOT Incognito) and exposes a calm banner (`"Low battery — progress safely saved"`).
 * - **Critical battery (`<= 5%` and NOT charging) or `ACTION_SHUTDOWN`:** performs final atomic
 *   checkpoint flush, pauses active lanes cleanly into `PAUSED_RESUMABLE` (`BATTERY_CRITICAL` /
 *   `DEVICE_SHUTDOWN`), and suspends heavy inference before the phone powers off!
 * - **Charging bypass:** never pauses lanes while plugged in / charging, and clears the low-battery
 *   banner immediately when charging resumes!
 */
class BatteryAndShutdownCheckpointGuard(
    private val isRecoveryEnabled: () -> Boolean,
    private val isIncognito: () -> Boolean,
    private val onFlushCheckpoints: (reason: AgentPauseReason) -> Int,
    private val onPauseActiveLanes: (reason: AgentPauseReason) -> Int,
    private val onFlushKvSessionCheckpoint: () -> Unit = {},
    private val onSuspendHeavyInference: () -> Unit = {},
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val statusRef = AtomicReference(BatteryGuardStatus())

    val currentStatus: BatteryGuardStatus
        get() = statusRef.get()

    /**
     * Evaluates a battery reading (`batteryPercent` in `0..100`, `isCharging`) and triggers
     * atomic low-battery flush (`<= 10%`) or critical graceful pause (`<= 5%`) when unplugged.
     */
    fun onBatteryStatusChanged(batteryPercent: Int, isCharging: Boolean): BatteryGuardStatus {
        val pct = batteryPercent.coerceIn(0, 100)
        val prev = statusRef.get()

        // Charging bypass: NEVER pause lanes while charging, and clear any low-battery banner immediately!
        if (isCharging) {
            val next = BatteryGuardStatus(
                phase = BatteryGuardPhase.HEALTHY,
                batteryPercent = pct,
                isCharging = true,
                lastCheckpointFlushedAtMs = prev.lastCheckpointFlushedAtMs,
            )
            statusRef.set(next)
            return next
        }

        val canPersist = AgentRecoverySettings.shouldPersistToDisk(isRecoveryEnabled(), isIncognito())
        val now = clockMs()

        // Critical battery (<= 5% unplugged): final atomic flush + graceful pause + suspend heavy inference!
        if (pct <= CRITICAL_BATTERY_THRESHOLD_PCT) {
            val isTransitionToCritical = prev.phase != BatteryGuardPhase.CRITICAL_PAUSED
            val pausedCount = if (isTransitionToCritical) {
                val paused = if (canPersist) {
                    onFlushKvSessionCheckpoint()
                    onPauseActiveLanes(AgentPauseReason.BATTERY_CRITICAL)
                } else {
                    onPauseActiveLanes(AgentPauseReason.BATTERY_CRITICAL)
                }
                onSuspendHeavyInference()
                paused
            } else {
                prev.pausedAgentCount
            }
            val flushedAt = if (isTransitionToCritical && canPersist) now else prev.lastCheckpointFlushedAtMs
            val next = BatteryGuardStatus(
                phase = BatteryGuardPhase.CRITICAL_PAUSED,
                batteryPercent = pct,
                isCharging = false,
                bannerMessageEn = if (canPersist) {
                    "Critical battery ($pct%) — agents paused & safely saved for resume"
                } else {
                    "Critical battery ($pct%) — heavy inference paused to protect device"
                },
                bannerMessageAr = if (canPersist) {
                    "بطارية حرجة ($pct%) — تم إيقاف الوكلاء مؤقتاً وحفظ التقدم بأمان للاستئناف"
                } else {
                    "بطارية حرجة ($pct%) — تم إيقاف الاستدلال الثقيل مؤقتاً لحماية الجهاز"
                },
                lastCheckpointFlushedAtMs = flushedAt,
                pausedAgentCount = pausedCount,
            )
            statusRef.set(next)
            return next
        }

        // Low battery (<= 10% unplugged): flush atomic checkpoint WITHOUT interrupting active lanes!
        if (pct <= LOW_BATTERY_THRESHOLD_PCT) {
            var flushedAt = prev.lastCheckpointFlushedAtMs
            if (prev.phase == BatteryGuardPhase.HEALTHY && canPersist) {
                onFlushCheckpoints(AgentPauseReason.BATTERY_LOW)
                onFlushKvSessionCheckpoint()
                flushedAt = now
            }
            val next = BatteryGuardStatus(
                phase = BatteryGuardPhase.LOW_BATTERY_SAVED,
                batteryPercent = pct,
                isCharging = false,
                bannerMessageEn = if (canPersist) {
                    "Low battery ($pct%) — progress safely saved"
                } else {
                    "Low battery ($pct%) — plug in to keep running safely"
                },
                bannerMessageAr = if (canPersist) {
                    "البطارية منخفضة ($pct%) — تم حفظ التقدم بأمان"
                } else {
                    "البطارية منخفضة ($pct%) — وصّل الشاحن للاستمرار بأمان"
                },
                lastCheckpointFlushedAtMs = flushedAt,
            )
            statusRef.set(next)
            return next
        }

        // Healthy unplugged (> 10%)
        val next = BatteryGuardStatus(
            phase = BatteryGuardPhase.HEALTHY,
            batteryPercent = pct,
            isCharging = false,
            lastCheckpointFlushedAtMs = prev.lastCheckpointFlushedAtMs,
        )
        statusRef.set(next)
        return next
    }

    /**
     * Emergency `Intent.ACTION_SHUTDOWN` handler: performs final atomic checkpoint flush,
     * transitions active lanes to `PAUSED_RESUMABLE` (`DEVICE_SHUTDOWN`), and suspends inference.
     */
    fun onDeviceShutdown(): BatteryGuardStatus {
        val prev = statusRef.get()
        val canPersist = AgentRecoverySettings.shouldPersistToDisk(isRecoveryEnabled(), isIncognito())
        val now = clockMs()
        if (canPersist) {
            onFlushKvSessionCheckpoint()
        }
        val paused = onPauseActiveLanes(AgentPauseReason.DEVICE_SHUTDOWN)
        onSuspendHeavyInference()
        val next = BatteryGuardStatus(
            phase = BatteryGuardPhase.SHUTDOWN_SAVED,
            batteryPercent = prev.batteryPercent,
            isCharging = prev.isCharging,
            bannerMessageEn = if (canPersist) {
                "Shutting down — progress safely saved for next launch"
            } else {
                "Shutting down — agents stopped cleanly"
            },
            bannerMessageAr = if (canPersist) {
                "جاري إيقاف التشغيل — تم حفظ التقدم بأمان للتشغيل القادم"
            } else {
                "جاري إيقاف التشغيل — تم إيقاف الوكلاء بأمان"
            },
            lastCheckpointFlushedAtMs = if (canPersist) now else prev.lastCheckpointFlushedAtMs,
            pausedAgentCount = paused,
        )
        statusRef.set(next)
        return next
    }

    companion object {
        const val LOW_BATTERY_THRESHOLD_PCT: Int = 10
        const val CRITICAL_BATTERY_THRESHOLD_PCT: Int = 5

        /**
         * Pure helper extracting `(batteryPercent, isCharging)` from an Android `ACTION_BATTERY_CHANGED` Intent.
         */
        fun parseBatteryIntent(intent: Intent?): Pair<Int, Boolean>? {
            if (intent == null) return null
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            if (level < 0 || scale <= 0) return null
            val pct = ((level * 100) / scale).coerceIn(0, 100)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val charging = plugged != 0 ||
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            return pct to charging
        }
    }
}
