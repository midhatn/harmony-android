// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.engine

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import com.harmony.qwen4.service.HarmonyNotificationPrivacy
import kotlin.math.roundToInt

/**
 * Pure JVM-testable progress model for [HarmonyEngineService]'s existing foreground notification.
 */
data class AgentNotificationProgress(
    val currentStep: Int,
    val totalSteps: Int,
    val stageLabel: String = "",
    val indeterminate: Boolean = false,
) {
    val isActive: Boolean
        get() = indeterminate || totalSteps > 0
}

/**
 * Deterministic progress segment specification used to construct Android 16 (`SDK >= 36`)
 * `Notification.ProgressStyle.Segment` entries (total length sums cleanly to `100`).
 */
data class ProgressSegmentSpec(
    val length: Int,
    val colorArgb: Int,
)

/**
 * Android 16 (`SDK >= 36`) `Notification.ProgressStyle` compatibility helper for Harmony's
 * existing engine & agent foreground notification.
 *
 * Strictly Play-Safe (`0` new manifest permissions):
 * - Uses standard `Notification.ProgressStyle` segmented progress styling when running on
 *   Android 16 (`Build.VERSION.SDK_INT >= 36`) via safe reflection with graceful fallback.
 * - NEVER requests promoted live-update privileges (`POST_PROMOTED_NOTIFICATIONS` is NOT
 *   declared and `setRequestPromotedOngoing` is NEVER invoked).
 * - Falls back cleanly to `NotificationCompat.Builder.setProgress(...)` on Android 12–15
 *   (API 31–35) or if an OEM omits `ProgressStyle`.
 */
object Android16NotificationProgressCompat {

    const val ANDROID_16_SDK_INT: Int = 36
    const val PROGRESS_SCALE_MAX: Int = 100

    const val COLOR_COMPLETED_ARGB: Int = 0xFF2563EB.toInt() // Harmony cobalt blue
    const val COLOR_ACTIVE_ARGB: Int = 0xFF0EA5E9.toInt() // Cyan active segment
    const val COLOR_REMAINING_ARGB: Int = 0xFFCBD5E1.toInt() // Neutral slate track

    /**
     * Maps `(currentStep, totalSteps)` deterministically into `[0..100]`.
     */
    fun computeScaledProgress(
        currentStep: Int,
        totalSteps: Int,
        scaleMax: Int = PROGRESS_SCALE_MAX,
    ): Int {
        val safeMax = scaleMax.coerceAtLeast(1)
        if (totalSteps <= 0) return 0
        val clampedStep = currentStep.coerceIn(0, totalSteps)
        return ((clampedStep.toDouble() / totalSteps.toDouble()) * safeMax.toDouble())
            .roundToInt()
            .coerceIn(0, safeMax)
    }

    /**
     * Builds up to 3 positive-length segments summing to [PROGRESS_SCALE_MAX] (`100`)
     * representing completed, active, and remaining steps.
     */
    fun buildSegments(
        currentStep: Int,
        totalSteps: Int,
    ): List<ProgressSegmentSpec> {
        if (totalSteps <= 0) {
            return listOf(ProgressSegmentSpec(PROGRESS_SCALE_MAX, COLOR_ACTIVE_ARGB))
        }
        val clamped = currentStep.coerceIn(0, totalSteps)
        val completedLen = computeScaledProgress(clamped, totalSteps)
        val remainingTotal = (PROGRESS_SCALE_MAX - completedLen).coerceAtLeast(0)
        val out = mutableListOf<ProgressSegmentSpec>()
        if (completedLen > 0) {
            out += ProgressSegmentSpec(completedLen, COLOR_COMPLETED_ARGB)
        }
        if (remainingTotal > 0) {
            val oneStepLen = (PROGRESS_SCALE_MAX / totalSteps.coerceAtLeast(1))
                .coerceIn(1, remainingTotal)
            out += ProgressSegmentSpec(oneStepLen, COLOR_ACTIVE_ARGB)
            val tailLen = remainingTotal - oneStepLen
            if (tailLen > 0) {
                out += ProgressSegmentSpec(tailLen, COLOR_REMAINING_ARGB)
            }
        }
        return if (out.isEmpty()) {
            listOf(ProgressSegmentSpec(PROGRESS_SCALE_MAX, COLOR_COMPLETED_ARGB))
        } else {
            out
        }
    }

    /**
     * Applies Android 16 `Notification.ProgressStyle` to a framework [Notification.Builder]
     * strictly when `sdkInt >= 36`. Returns `true` if `ProgressStyle` was applied, or `false`
     * so callers fall back cleanly to `NotificationCompat.Builder`.
     */
    fun applyProgressStyleIfSupported(
        builder: Notification.Builder,
        progress: AgentNotificationProgress,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (sdkInt < ANDROID_16_SDK_INT || !progress.isActive) return false
        return runCatching {
            val styleClass = Class.forName("android.app.Notification\$ProgressStyle")
            val segmentClass = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
            val styleInstance = styleClass.getDeclaredConstructor().newInstance()
            val segCtor = segmentClass.getDeclaredConstructor(Int::class.javaPrimitiveType)
            val segSetColor = segmentClass.getMethod("setColor", Int::class.javaPrimitiveType)

            if (progress.indeterminate) {
                styleClass.getMethod("setProgressIndeterminate", Boolean::class.javaPrimitiveType)
                    .invoke(styleInstance, true)
            } else {
                val segments = buildSegments(progress.currentStep, progress.totalSteps).map { spec ->
                    val seg = segCtor.newInstance(spec.length)
                    segSetColor.invoke(seg, spec.colorArgb)
                    seg
                }
                styleClass.getMethod("setProgressSegments", List::class.java).invoke(styleInstance, segments)
                val scaled = computeScaledProgress(progress.currentStep, progress.totalSteps)
                // When currentStep == 0 (scaled == 0), disable setStyledByProgress so the active cyan
                // step-0 segment is not grayed out by Android 16's progress tracker.
                val styleByProgress = scaled > 0
                styleClass.getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType)
                    .invoke(styleInstance, styleByProgress)
                styleClass.getMethod("setProgress", Int::class.javaPrimitiveType).invoke(styleInstance, scaled)
            }
            val styleObj = styleInstance as? Notification.Style ?: return@runCatching false
            builder.setStyle(styleObj)
            true
        }.getOrDefault(false)
    }

    /**
     * Builds Harmony's ongoing foreground notification using Android 16 `Notification.ProgressStyle`
     * when `Build.VERSION.SDK_INT >= 36` and progress is active, falling back seamlessly to
     * `NotificationCompat.Builder` on Android 12–15 or when idle.
     */
    fun buildEngineNotification(
        context: Context,
        channelId: String,
        smallIconRes: Int,
        title: String,
        text: String,
        openIntent: PendingIntent,
        stopActionLabel: String,
        stopIntent: PendingIntent,
        progress: AgentNotificationProgress? = null,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Notification {
        if (sdkInt >= ANDROID_16_SDK_INT && progress != null && progress.isActive) {
            val publicFrameworkNotif = HarmonyNotificationPrivacy.buildRedactedFrameworkPublicVersion(
                context = context,
                channelId = channelId,
                smallIconRes = smallIconRes,
                title = HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_EN,
                text = HarmonyNotificationPrivacy.PUBLIC_ENGINE_TEXT_EN,
                ongoing = true,
                category = Notification.CATEGORY_SERVICE,
            )
            val frameworkBuilder = Notification.Builder(context, channelId)
                .setSmallIcon(smallIconRes)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setPublicVersion(publicFrameworkNotif)
                .setContentIntent(openIntent)
                .addAction(Notification.Action.Builder(null, stopActionLabel, stopIntent).build())
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            if (applyProgressStyleIfSupported(frameworkBuilder, progress, sdkInt)) {
                return frameworkBuilder.build()
            }
        }

        val publicCompatNotif = HarmonyNotificationPrivacy.buildRedactedCompatPublicVersion(
            context = context,
            channelId = channelId,
            smallIconRes = smallIconRes,
            title = HarmonyNotificationPrivacy.PUBLIC_APP_TITLE_EN,
            text = HarmonyNotificationPrivacy.PUBLIC_ENGINE_TEXT_EN,
            ongoing = true,
            category = NotificationCompat.CATEGORY_SERVICE,
        )
        val compat = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(smallIconRes)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicCompatNotif)
            .setContentIntent(openIntent)
            .addAction(0, stopActionLabel, stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (progress != null && progress.isActive) {
            if (progress.indeterminate) {
                compat.setProgress(0, 0, true)
            } else {
                val scaled = computeScaledProgress(progress.currentStep, progress.totalSteps)
                compat.setProgress(PROGRESS_SCALE_MAX, scaled, false)
            }
        }
        return compat.build()
    }
}
