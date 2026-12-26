// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/**
 * Pure JVM-testable decision state for Android runtime permission recovery (`RECORD_AUDIO`,
 * `POST_NOTIFICATIONS`) so permanently denied (`USER_FIXED`) permissions ALWAYS offer a clear
 * 1-tap App Settings deep-link instead of silently dead-ending.
 */
enum class PermissionRequestAction {
    ALREADY_GRANTED,
    REQUEST_SYSTEM_PROMPT,
    SHOW_PERMANENT_DENIAL_SETTINGS_DIALOG,
}

object RuntimePermissionPolicy {

    /**
     * Resolves the next action before launching an Android runtime permission prompt:
     * - If already granted -> [PermissionRequestAction.ALREADY_GRANTED].
     * - If requested previously AND `shouldShowRequestPermissionRationale` is `false` ->
     *   Android marked the permission `USER_FIXED` (permanently denied) and will silently drop
     *   subsequent prompts -> [PermissionRequestAction.SHOW_PERMANENT_DENIAL_SETTINGS_DIALOG].
     * - Otherwise -> [PermissionRequestAction.REQUEST_SYSTEM_PROMPT].
     */
    fun resolveAction(
        isGranted: Boolean,
        wasRequestedBefore: Boolean,
        shouldShowRationale: Boolean,
    ): PermissionRequestAction = when {
        isGranted -> PermissionRequestAction.ALREADY_GRANTED
        wasRequestedBefore && !shouldShowRationale -> PermissionRequestAction.SHOW_PERMANENT_DENIAL_SETTINGS_DIALOG
        else -> PermissionRequestAction.REQUEST_SYSTEM_PROMPT
    }

    /**
     * Evaluates an `ActivityResultContracts.RequestPermission` denial callback:
     * when `granted == false` and Android reports `shouldShowRequestPermissionRationale == false`,
     * the permission is permanently denied (`USER_FIXED`) and requires an App Settings deep-link.
     */
    fun isPermanentlyDeniedAfterResult(
        granted: Boolean,
        shouldShowRationale: Boolean,
    ): Boolean = !granted && !shouldShowRationale

    /**
     * Determines whether `LiveVoiceDialog`'s `ON_RESUME` lifecycle observer should auto-upgrade
     * into Full-Duplex live voice after returning to foreground (e.g., once the user enables
     * `RECORD_AUDIO` in Android App Settings).
     */
    fun shouldAutoUpgradeFullDuplexOnResume(
        hasRecordAudioPermission: Boolean,
        usingFullDuplex: Boolean,
        fullDuplexPaused: Boolean,
        pendingMicSettingsReturn: Boolean,
        showMicPermanentDenialDialog: Boolean,
        permissionDeclinedFallback: Boolean,
    ): Boolean =
        hasRecordAudioPermission &&
            !usingFullDuplex &&
            !fullDuplexPaused &&
            (pendingMicSettingsReturn || showMicPermanentDenialDialog || permissionDeclinedFallback)

    fun buildAppSettingsUriString(packageName: String): String =
        "package:${packageName.trim()}"

    fun createAppSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
}

internal tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext?.findHostActivity()
    else -> null
}
