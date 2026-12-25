// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.Context
import android.speech.RecognizerIntent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.harmony.qwen4.data.OfflineDownloadHandle
import com.harmony.qwen4.data.OfflinePackCheckResult
import com.harmony.qwen4.data.OfflinePackState
import com.harmony.qwen4.data.OfflineSpeechController
import com.harmony.qwen4.data.OfflineSpeechPolicy
import com.harmony.qwen4.data.VoiceLaunchDecision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

sealed interface OfflineSpeechDialogStep {
    data class PackNeeded(
        val packResult: OfflinePackCheckResult,
        val isIncognito: Boolean,
        val customHint: String? = null,
    ) : OfflineSpeechDialogStep

    data class SystemFallbackConsent(
        val packResult: OfflinePackCheckResult,
    ) : OfflineSpeechDialogStep
}

@Stable
class OfflineSpeechGateController internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val getIsArabic: () -> Boolean,
    private val getIsIncognito: () -> Boolean,
    private val getConsented: () -> Boolean,
    private val getStrings: () -> AppStrings,
    private val onPersistSystemFallbackConsent: (Boolean) -> Unit,
    private val onLaunchVoice: (languageTag: String, preferOffline: Boolean) -> Unit,
    private val onToast: (String) -> Unit,
) {
    var dialogStep by mutableStateOf<OfflineSpeechDialogStep?>(null)
        internal set
    var isChecking by mutableStateOf(false)
        internal set
    var downloadProgressPercent by mutableStateOf<Int?>(null)
        internal set
    var usingSystemFallback by mutableStateOf(false)
        internal set
    internal var awaitingSettingsReturn by mutableStateOf(false)
    private var activeDownloadHandle: OfflineDownloadHandle? = null

    fun dismissDialog() {
        dialogStep = null
        downloadProgressPercent = null
    }

    fun dismissSystemFallbackBanner() {
        usingSystemFallback = false
    }

    internal fun clearSystemFallbackForIncognito() {
        usingSystemFallback = false
        if (dialogStep is OfflineSpeechDialogStep.SystemFallbackConsent) {
            dialogStep = null
        }
    }

    internal fun disposeDownloadHandle() {
        activeDownloadHandle?.dispose()
        activeDownloadHandle = null
    }

    fun requestVoiceLaunch() {
        if (isChecking) return
        isChecking = true
        scope.launch {
            try {
                val packResult = OfflineSpeechController.checkOfflinePack(
                    context = context,
                    isArabicUi = getIsArabic(),
                )
                applyDecision(
                    OfflineSpeechPolicy.resolveVoiceLaunchDecision(
                        packResult = packResult,
                        isIncognito = getIsIncognito(),
                        voiceOnlineFallbackConsented = getConsented(),
                    ),
                )
            } finally {
                isChecking = false
            }
        }
    }

    fun handleRecognizerError(resultCode: Int) {
        if (!OfflineSpeechPolicy.isOfflinePackErrorResultCode(resultCode)) return
        if (isChecking) return
        isChecking = true
        scope.launch {
            try {
                val packResult = OfflineSpeechController.checkOfflinePack(
                    context = context,
                    isArabicUi = getIsArabic(),
                )
                val hint = getStrings().voicePrivacy.speechErrorOfflineHint
                if (packResult.state == OfflinePackState.INSTALLED && resultCode == RecognizerIntent.RESULT_NO_MATCH) {
                    // Offline pack is healthy; user spoke too softly or paused without a match.
                    return@launch
                }
                val displayResult = if (packResult.state == OfflinePackState.INSTALLED) {
                    packResult.copy(state = OfflinePackState.UNVERIFIABLE, errorCode = resultCode)
                } else {
                    packResult.copy(errorCode = resultCode)
                }
                dialogStep = OfflineSpeechDialogStep.PackNeeded(
                    packResult = displayResult,
                    isIncognito = getIsIncognito(),
                    customHint = hint,
                )
            } finally {
                isChecking = false
            }
        }
    }

    internal fun recheckAfterSettingsReturn() {
        if (!awaitingSettingsReturn || isChecking) return
        awaitingSettingsReturn = false
        isChecking = true
        scope.launch {
            try {
                val packResult = OfflineSpeechController.checkOfflinePack(
                    context = context,
                    isArabicUi = getIsArabic(),
                )
                if (packResult.state == OfflinePackState.INSTALLED) {
                    val matched = packResult.matchedLanguageTag ?: packResult.targetLanguageTag
                    dialogStep = null
                    downloadProgressPercent = null
                    usingSystemFallback = false
                    onToast(getStrings().voicePrivacy.downloadCompleteToast)
                    onLaunchVoice(matched, true)
                } else if (dialogStep != null) {
                    dialogStep = OfflineSpeechDialogStep.PackNeeded(
                        packResult = packResult,
                        isIncognito = getIsIncognito(),
                    )
                }
            } finally {
                isChecking = false
            }
        }
    }

    internal fun recheckPackNow() {
        if (isChecking) return
        isChecking = true
        scope.launch {
            try {
                val packResult = OfflineSpeechController.checkOfflinePack(
                    context = context,
                    isArabicUi = getIsArabic(),
                )
                if (packResult.state == OfflinePackState.INSTALLED) {
                    val matched = packResult.matchedLanguageTag ?: packResult.targetLanguageTag
                    dialogStep = null
                    downloadProgressPercent = null
                    usingSystemFallback = false
                    onToast(getStrings().voicePrivacy.downloadCompleteToast)
                    onLaunchVoice(matched, true)
                } else {
                    dialogStep = OfflineSpeechDialogStep.PackNeeded(
                        packResult = packResult,
                        isIncognito = getIsIncognito(),
                    )
                }
            } finally {
                isChecking = false
            }
        }
    }

    internal fun startOfflinePackDownload(packResult: OfflinePackCheckResult) {
        disposeDownloadHandle()
        downloadProgressPercent = 0
        val targetTag = packResult.matchedLanguageTag ?: packResult.targetLanguageTag
        activeDownloadHandle = OfflineSpeechController.triggerOfflinePackDownload(
            context = context,
            languageTag = targetTag,
            onProgress = { pct ->
                downloadProgressPercent = pct
            },
            onScheduled = {
                activeDownloadHandle = null
                downloadProgressPercent = null
                dialogStep = OfflineSpeechDialogStep.PackNeeded(
                    packResult = packResult.copy(state = OfflinePackState.DOWNLOADING),
                    isIncognito = getIsIncognito(),
                )
                onToast(getStrings().voicePrivacy.downloadScheduledToast)
            },
            onSuccess = {
                activeDownloadHandle = null
                downloadProgressPercent = null
                val shouldAutoLaunch = dialogStep != null
                dialogStep = null
                usingSystemFallback = false
                onToast(getStrings().voicePrivacy.downloadCompleteToast)
                if (shouldAutoLaunch) {
                    onLaunchVoice(targetTag, true)
                }
            },
            onFallbackToSettings = {
                activeDownloadHandle = null
                downloadProgressPercent = null
                if (dialogStep != null) {
                    openSettingsForOfflinePack(showFallbackToast = true)
                }
            },
        )
    }

    internal fun openSettingsForOfflinePack(showFallbackToast: Boolean = false) {
        awaitingSettingsReturn = true
        if (showFallbackToast) {
            onToast(getStrings().voicePrivacy.downloadFallbackSettingsToast)
        }
        val opened = OfflineSpeechController.openOfflineSpeechSettings(context)
        if (!opened) {
            awaitingSettingsReturn = false
            onToast(getStrings().voicePrivacy.settingsUnavailableToast)
        }
    }

    internal fun openSystemFallbackStep(packResult: OfflinePackCheckResult) {
        // Defense-in-depth: NEVER allow Step 2 escalation while in Temporary / Incognito mode.
        if (getIsIncognito()) return
        dialogStep = OfflineSpeechDialogStep.SystemFallbackConsent(packResult)
    }

    internal fun confirmSystemFallbackConsent(packResult: OfflinePackCheckResult) {
        // Defense-in-depth: NEVER persist or launch system speech while in Temporary / Incognito mode.
        if (getIsIncognito()) {
            dialogStep = OfflineSpeechDialogStep.PackNeeded(packResult, isIncognito = true)
            return
        }
        onPersistSystemFallbackConsent(true)
        dialogStep = null
        downloadProgressPercent = null
        usingSystemFallback = true
        onLaunchVoice(packResult.targetLanguageTag, false)
    }

    private fun applyDecision(decision: VoiceLaunchDecision) {
        when (decision) {
            is VoiceLaunchDecision.LaunchOffline -> {
                dialogStep = null
                usingSystemFallback = false
                onLaunchVoice(decision.languageTag, true)
            }
            is VoiceLaunchDecision.LaunchSystemFallback -> {
                dialogStep = null
                usingSystemFallback = true
                onLaunchVoice(decision.languageTag, false)
            }
            is VoiceLaunchDecision.PromptOfflinePackOrConsent -> {
                dialogStep = OfflineSpeechDialogStep.PackNeeded(
                    packResult = decision.packResult,
                    isIncognito = false,
                )
            }
            is VoiceLaunchDecision.BlockedInIncognito -> {
                usingSystemFallback = false
                dialogStep = OfflineSpeechDialogStep.PackNeeded(
                    packResult = decision.packResult,
                    isIncognito = true,
                )
            }
        }
    }
}

@Composable
fun rememberOfflineSpeechGate(
    isArabic: Boolean,
    isIncognito: Boolean,
    voiceOnlineFallbackConsented: Boolean,
    onPersistSystemFallbackConsent: (Boolean) -> Unit,
    onLaunchVoice: (languageTag: String, preferOffline: Boolean) -> Unit,
    onToast: (String) -> Unit,
): OfflineSpeechGateController {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val strings = LocalAppStrings.current

    val latestIsArabic by rememberUpdatedState(isArabic)
    val latestIsIncognito by rememberUpdatedState(isIncognito)
    val latestConsented by rememberUpdatedState(voiceOnlineFallbackConsented)
    val latestStrings by rememberUpdatedState(strings)
    val latestPersist by rememberUpdatedState(onPersistSystemFallbackConsent)
    val latestLaunch by rememberUpdatedState(onLaunchVoice)
    val latestToast by rememberUpdatedState(onToast)

    val controller = remember(context, scope) {
        OfflineSpeechGateController(
            context = context,
            scope = scope,
            getIsArabic = { latestIsArabic },
            getIsIncognito = { latestIsIncognito },
            getConsented = { latestConsented },
            getStrings = { latestStrings },
            onPersistSystemFallbackConsent = { latestPersist(it) },
            onLaunchVoice = { tag, offline -> latestLaunch(tag, offline) },
            onToast = { latestToast(it) },
        )
    }

    LaunchedEffect(isIncognito) {
        if (isIncognito) {
            controller.clearSystemFallbackForIncognito()
        }
    }

    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                controller.recheckAfterSettingsReturn()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.disposeDownloadHandle()
        }
    }

    return controller
}

/**
 * Shared two-step Offline-First Speech Pack & Explicit System-Server Fallback Consent dialogs.
 *
 * - Step 1: Offline Speech Pack Needed (Download / Check Again / Open Settings) + secondary
 *   escalation button in Normal chats ONLY.
 * - Step 2 (Normal chats ONLY): Explicit System Speech Servers consent dialog with clear
 *   "I Consent — Allow System Speech" vs "Stay Offline Only" actions.
 * - Incognito Hard-Lock: Offers offline pack download/settings ONLY — zero system fallback option.
 */
@Composable
fun OfflineSpeechGateDialogs(
    controller: OfflineSpeechGateController,
) {
    val strings = LocalAppStrings.current
    val vp = strings.voicePrivacy
    val step = controller.dialogStep ?: return
    val progressPct = controller.downloadProgressPercent

    when (step) {
        is OfflineSpeechDialogStep.PackNeeded -> {
            val pack = step.packResult
            val isIncognito = step.isIncognito
            val title = if (isIncognito) vp.incognitoBlockedTitle else vp.offlinePackNeededTitle
            val body = when {
                isIncognito -> vp.incognitoBlockedBody
                pack.state == OfflinePackState.DOWNLOADING -> vp.offlinePackDownloadingBody
                pack.state == OfflinePackState.UNVERIFIABLE -> vp.offlinePackUnverifiableBody
                else -> vp.offlinePackNeededBody
            }

            AlertDialog(
                onDismissRequest = { controller.dismissDialog() },
                title = { Text(title) },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        step.customHint?.takeIf { it.isNotBlank() }?.let { hint ->
                            Text(
                                text = hint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        Text(
                            text = body,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            Text(
                                text = pack.matchedLanguageTag ?: pack.targetLanguageTag,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }

                        if (progressPct != null) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            ) {
                                Text(
                                    text = "${vp.downloadingProgressPrefix} ($progressPct%)",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                LinearProgressIndicator(
                                    progress = { (progressPct.coerceIn(0, 100)) / 100f },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        // Primary offline-first action column inside dialog so all options remain accessible & unclipped
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            when (pack.state) {
                                OfflinePackState.DOWNLOADABLE -> {
                                    Button(
                                        onClick = { controller.startOfflinePackDownload(pack) },
                                        enabled = progressPct == null,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(vp.downloadOfflinePackBtn)
                                    }
                                    OutlinedButton(
                                        onClick = { controller.openSettingsForOfflinePack() },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(vp.openSpeechSettingsBtn)
                                    }
                                }
                                OfflinePackState.DOWNLOADING -> {
                                    Button(
                                        onClick = { controller.recheckPackNow() },
                                        enabled = !controller.isChecking,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(vp.recheckPackBtn)
                                    }
                                    OutlinedButton(
                                        onClick = { controller.openSettingsForOfflinePack() },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(vp.openSpeechSettingsBtn)
                                    }
                                }
                                else -> {
                                    Button(
                                        onClick = { controller.openSettingsForOfflinePack() },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(vp.openSpeechSettingsBtn)
                                    }
                                }
                            }

                            // Step 2 escalation strictly for Normal chats — NEVER rendered in Temporary / Incognito mode
                            if (!isIncognito) {
                                TextButton(
                                    onClick = { controller.openSystemFallbackStep(pack) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(vp.useSystemSpeechOptionBtn)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { controller.dismissDialog() }) {
                        Text(vp.stayOfflineOnlyBtn)
                    }
                },
            )
        }

        is OfflineSpeechDialogStep.SystemFallbackConsent -> {
            AlertDialog(
                onDismissRequest = { controller.dismissDialog() },
                title = { Text(vp.systemConsentTitle) },
                text = {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        Text(
                            text = vp.systemConsentBody,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { controller.dismissDialog() }) {
                        Text(vp.stayOfflineOnlyBtn)
                    }
                },
                confirmButton = {
                    Button(onClick = { controller.confirmSystemFallbackConsent(step.packResult) }) {
                        Text(vp.systemConsentConfirmBtn)
                    }
                },
            )
        }
    }
}

/**
 * Subtle disclosure pill displayed ONLY when system-server speech fallback was explicitly opted in
 * and used in a Normal chat (never shown when offline pack is active or in Incognito).
 */
@Composable
fun SystemSpeechNoticeBanner(
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val strings = LocalAppStrings.current
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = Icons.Filled.CloudQueue,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = strings.voicePrivacy.systemSpeechBanner,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (onDismiss != null) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Close,
                        contentDescription = strings.closeLabel,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}
