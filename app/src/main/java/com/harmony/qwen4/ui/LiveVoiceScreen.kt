// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.OfflineAudioOrchestrator
import com.harmony.qwen4.data.OfflineSpeechPolicy
import com.harmony.qwen4.data.TtsVoiceQualityMode
import com.harmony.qwen4.models.LocalModelFile
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private enum class LiveOrbState {
    IDLE_PAUSED,
    LISTENING,
    THINKING,
    SPEAKING,
}

/**
 * Full-screen calm AMOLED "Harmony Live" offline voice conversation overlay.
 *
 * - Zero `RECORD_AUDIO` permission (delegates cleanly to Android's native `RecognizerIntent`)
 * - Zero `CAMERA` permission (reuses scoped `FileProvider` + `TakePicture()` for in-call snaps)
 * - Zero continuous 120 Hz redraws during `THINKING` so Hexagon v81 NPU decode runs at 100% speed
 * - 1-tap barge-in interrupt & hands-free auto-loop after final streamed TTS sentence finishes
 */
@Composable
fun LiveVoiceDialog(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onToast: (String) -> Unit,
    onDismiss: () -> Unit,
    onOpenModels: () -> Unit = {},
) {
    val context = LocalContext.current
    val view = LocalView.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val strings = LocalAppStrings.current
    val aw = strings.audioWorkflow
    val isArabic = LocalIsArabic.current
    val adaptive = LocalHarmonyAdaptiveSpec.current

    var isListening by remember { mutableStateOf(false) }
    var hifzMode by rememberSaveable(state.liveVoiceInitialHifzMode) { mutableStateOf(state.liveVoiceInitialHifzMode) }
    var isSwitchingFromHifz by remember { mutableStateOf(false) }
    var isClosingLiveVoice by remember { mutableStateOf(false) }
    val hifzTeardownHandle = remember { mutableStateOf<(suspend () -> Unit)?>(null) }
    var autoListen by rememberSaveable { mutableStateOf(true) }
    var fullDuplexPaused by rememberSaveable { mutableStateOf(false) }
    var showCaptions by rememberSaveable { mutableStateOf(true) }
    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var showCameraConsentDialog by rememberSaveable { mutableStateOf(false) }
    var showFullDuplexMicConsentDialog by rememberSaveable { mutableStateOf(false) }
    var showMicPermanentDenialDialog by rememberSaveable { mutableStateOf(false) }
    var pendingMicSettingsReturn by rememberSaveable { mutableStateOf(false) }
    var showVoiceFlagDialog by rememberSaveable { mutableStateOf(false) }
    var pendingFlagVoiceText by rememberSaveable { mutableStateOf("") }
    var lastHandledSpeechNonce by remember { mutableIntStateOf(state.liveSpeechDoneNonce) }
    var lastHandledCaptureErrNonce by remember { mutableIntStateOf(state.fullDuplexSnapshot.captureErrorNonce) }

    // Internal SnackbarHost inside LiveVoiceDialog so permission/fallback/camera notices render
    // visibly above the opaque full-screen AMOLED Dialog instead of behind it ([P1-2]).
    val dialogSnackbarHostState = remember { SnackbarHostState() }
    val dialogScope = rememberCoroutineScope()
    val showDialogNotice: (String) -> Unit = { msg ->
        if (msg.isNotBlank()) {
            dialogScope.launch {
                dialogSnackbarHostState.currentSnackbarData?.dismiss()
                dialogSnackbarHostState.showSnackbar(
                    message = msg,
                    duration = SnackbarDuration.Short,
                )
            }
        }
    }

    val fdSnap = state.fullDuplexSnapshot
    val hostActivity = remember(context) { context.findHostActivity() }
    val hasRecordAudioPermission: () -> Boolean = {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    val shouldShowRecordAudioRationale: () -> Boolean = {
        hostActivity?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.RECORD_AUDIO)
        } ?: false
    }

    val recordAudioPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        vm.markRecordAudioPermissionRequested()
        if (granted) {
            showMicPermanentDenialDialog = false
            pendingMicSettingsReturn = false
            if (!hifzMode) {
                vm.startFullDuplexLiveVoice()
            }
        } else {
            // Zero-friction fallback to zero-permission RecognizerIntent + SAF audio import
            vm.markFullDuplexPermissionDeclined()
            if (RuntimePermissionPolicy.isPermanentlyDeniedAfterResult(
                    granted = false,
                    shouldShowRationale = shouldShowRecordAudioRationale(),
                )
            ) {
                showMicPermanentDenialDialog = true
            }
            showDialogNotice(aw.fullDuplexFallbackNotice)
        }
    }

    val launchRecordAudioPromptOrSettings: () -> Unit = {
        when (
            RuntimePermissionPolicy.resolveAction(
                isGranted = hasRecordAudioPermission(),
                wasRequestedBefore = state.recordAudioPermissionRequested,
                shouldShowRationale = shouldShowRecordAudioRationale(),
            )
        ) {
            PermissionRequestAction.ALREADY_GRANTED -> {
                showMicPermanentDenialDialog = false
                pendingMicSettingsReturn = false
                if (!hifzMode) {
                    vm.startFullDuplexLiveVoice()
                }
            }
            PermissionRequestAction.SHOW_PERMANENT_DENIAL_SETTINGS_DIALOG -> {
                vm.markFullDuplexPermissionDeclined()
                showMicPermanentDenialDialog = true
            }
            PermissionRequestAction.REQUEST_SYSTEM_PROMPT -> {
                vm.markRecordAudioPermissionRequested()
                recordAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    val requestOrStartFullDuplex: () -> Unit = {
        when {
            hasRecordAudioPermission() -> {
                showMicPermanentDenialDialog = false
                pendingMicSettingsReturn = false
                vm.startFullDuplexLiveVoice()
            }
            state.fullDuplexMicConsentAccepted -> {
                launchRecordAudioPromptOrSettings()
            }
            else -> {
                showFullDuplexMicConsentDialog = true
            }
        }
    }

    // Strict Google Play foreground-only mic & 12 GB RAM coexistence boundary:
    // release AudioRecord + AEC + AudioTrack AND munmap audio .q4aud weights immediately on ON_STOP!
    // On ON_RESUME, read live ViewModel snapshot + pendingMicSettingsReturn (never stale initial `state`)
    // so returning from Android App Settings after granting RECORD_AUDIO cleanly upgrades into Full-Duplex.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                vm.stopFullDuplexLiveVoice()
                vm.releaseAudioNativeSession()
            } else if (event == Lifecycle.Event.ON_RESUME) {
                val returningFromSettings = pendingMicSettingsReturn
                pendingMicSettingsReturn = false
                val liveSnap = vm.ui.value.fullDuplexSnapshot
                if (!hifzMode && RuntimePermissionPolicy.shouldAutoUpgradeFullDuplexOnResume(
                        hasRecordAudioPermission = hasRecordAudioPermission(),
                        usingFullDuplex = liveSnap.usingFullDuplex,
                        fullDuplexPaused = fullDuplexPaused,
                        pendingMicSettingsReturn = returningFromSettings,
                        showMicPermanentDenialDialog = showMicPermanentDenialDialog,
                        permissionDeclinedFallback = liveSnap.permissionDeclinedFallback,
                    )
                ) {
                    showMicPermanentDenialDialog = false
                    vm.startFullDuplexLiveVoice()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            vm.stopFullDuplexLiveVoice()
            vm.releaseAudioNativeSession()
        }
    }

    LaunchedEffect(fdSnap.captureErrorNonce) {
        if (fdSnap.captureErrorNonce > lastHandledCaptureErrNonce) {
            lastHandledCaptureErrNonce = fdSnap.captureErrorNonce
            showDialogNotice(strings.fullDuplexMicInterruptedNotice)
        }
    }

    LaunchedEffect(Unit) {
        if (!hifzMode) {
            if (hasRecordAudioPermission()) {
                vm.startFullDuplexLiveVoice()
            } else if (!state.fullDuplexMicConsentAccepted) {
                showFullDuplexMicConsentDialog = true
            }
        }
    }

    val voiceAvailable = remember(context) {
        val probe = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        runCatching { probe.resolveActivity(context.packageManager) != null }.getOrDefault(false)
    }

    var liveVoiceGateRef by remember { mutableStateOf<OfflineSpeechGateController?>(null) }

    val speechLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        isListening = false
        if (res.resultCode == Activity.RESULT_OK) {
            val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val spoken = matches?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                vm.sendVoiceMessage(spoken)
            }
        } else if (OfflineSpeechPolicy.isOfflinePackErrorResultCode(res.resultCode)) {
            // Pause auto-loop cleanly on speech/offline-pack errors and offer friendly pack recovery
            autoListen = false
            liveVoiceGateRef?.handleRecognizerError(res.resultCode)
        } else {
            // User dismissed the mic prompt -> pause auto-loop cleanly instead of re-prompting aggressively
            autoListen = false
        }
    }

    val liveVoiceGate = rememberOfflineSpeechGate(
        isArabic = isArabic,
        isIncognito = state.isIncognito,
        voiceOnlineFallbackConsented = state.voiceOnlineFallbackConsented,
        onPersistSystemFallbackConsent = { vm.setVoiceOnlineFallbackConsented(it) },
        onLaunchVoice = { languageTag, preferOffline ->
            vm.stopSpeaking()
            if (state.isGenerating) vm.abortGeneration()
            isListening = true
            val intent = OfflineSpeechPolicy.buildRecognizerIntent(
                languageTag = languageTag,
                prompt = strings.liveStatusListening,
                preferOffline = preferOffline,
            )
            runCatching {
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                speechLauncher.launch(intent)
            }.onFailure {
                isListening = false
                autoListen = false
                showDialogNotice(if (isArabic) "تعذّر بدء الإدخال الصوتي" else "Could not start voice input")
            }
        },
        onToast = showDialogNotice,
    )
    liveVoiceGateRef = liveVoiceGate

    val launchListening: () -> Unit = {
        if (!voiceAvailable) {
            showDialogNotice(
                if (isArabic) {
                    "التعرف على الكلام على الجهاز غير متاح على هذا الجهاز"
                } else {
                    "On-device speech recognition is unavailable on this device"
                },
            )
        } else {
            liveVoiceGate.requestVoiceLaunch()
        }
    }

    // Zero-CAMERA-permission full-res in-call photo snap via FileProvider
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { captured ->
        val path = pendingCameraPath
        pendingCameraPath = null
        val file = path?.let { File(it) }
        if (captured && file != null) {
            vm.sendVoicePhotoMessage(file)
        } else if (file != null) {
            runCatching { file.delete() }
        }
    }

    // Zero-RECORD_AUDIO-permission SAF audio note import (offline Cohere Transcribe 2.0 Nano EN/AR)
    val liveAudioNotePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.stopSpeaking()
            if (state.isGenerating) vm.abortGeneration()
            vm.importAudioNoteUri(uri, autoSend = true) { msg -> showDialogNotice(msg) }
        }
    }

    val launchLiveCameraNow: () -> Unit = {
        vm.stopSpeaking()
        if (state.isGenerating) vm.abortGeneration()
        runCatching {
            val tmpFile = MediaEncoder.createTempCameraFile(context)
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, tmpFile)
            pendingCameraPath = tmpFile.absolutePath
            cameraLauncher.launch(uri)
        }.onFailure {
            pendingCameraPath?.let { p -> runCatching { File(p).delete() } }
            pendingCameraPath = null
            showDialogNotice(strings.cameraUnavailableToast)
        }
    }

    val launchLiveCamera: () -> Unit = {
        if (state.cameraConsentAccepted) {
            launchLiveCameraNow()
        } else {
            showCameraConsentDialog = true
        }
    }

    DisposableEffect(Unit) {
        vm.setLiveVoiceActive(true)
        onDispose {
            vm.stopFullDuplexLiveVoice()
            vm.releaseAudioNativeSession()
            vm.setLiveVoiceActive(false)
            vm.stopSpeaking()
        }
    }

    // Hands-free auto-loop (half-duplex RecognizerIntent fallback only; Full-Duplex stays continuously live)
    LaunchedEffect(state.liveSpeechDoneNonce, autoListen, fdSnap.usingFullDuplex, hifzMode) {
        if (!hifzMode && !fdSnap.usingFullDuplex && state.liveSpeechDoneNonce > lastHandledSpeechNonce) {
            lastHandledSpeechNonce = state.liveSpeechDoneNonce
            if (autoListen && !isListening && !state.isGenerating && voiceAvailable) {
                delay(350L)
                if (!hifzMode && autoListen && !isListening && !state.isGenerating) {
                    launchListening()
                }
            }
        }
    }

    val isSpeakingNow = state.speakingMessageId != null ||
        fdSnap.state == FullDuplexState.THINKING_AND_SPEAKING ||
        fdSnap.state == FullDuplexState.TENTATIVE_BARGE_IN
    val orbState = when {
        isListening || fdSnap.state == FullDuplexState.USER_SPEAKING -> LiveOrbState.LISTENING
        isSpeakingNow -> LiveOrbState.SPEAKING
        state.isGenerating || fdSnap.state == FullDuplexState.TRANSCRIBING -> LiveOrbState.THINKING
        else -> LiveOrbState.IDLE_PAUSED
    }

    // Calm state-driven breathing (1.0x <-> 1.05x every 1.4s ONLY when not decoding, ZERO 120Hz NPU contention!)
    var breatheExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(orbState) {
        if (orbState == LiveOrbState.THINKING) {
            breatheExpanded = false
            return@LaunchedEffect
        }
        while (true) {
            breatheExpanded = !breatheExpanded
            delay(if (orbState == LiveOrbState.SPEAKING) 900L else 1400L)
        }
    }

    val orbColor by animateColorAsState(
        targetValue = when (orbState) {
            LiveOrbState.IDLE_PAUSED -> Color(0xFF64748B)
            LiveOrbState.LISTENING -> Color(0xFF38BDF8)
            LiveOrbState.THINKING -> Color(0xFF6366F1)
            LiveOrbState.SPEAKING -> Color(0xFF10B981)
        },
        animationSpec = tween(durationMillis = 420),
        label = "liveOrbColor",
    )

    val orbScale by animateFloatAsState(
        targetValue = when {
            orbState == LiveOrbState.THINKING -> 1.02f
            breatheExpanded && orbState == LiveOrbState.SPEAKING -> 1.07f
            breatheExpanded -> 1.04f
            else -> 0.98f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessVeryLow,
        ),
        label = "liveOrbScale",
    )

    val isActiveSession = if (fdSnap.usingFullDuplex || fullDuplexPaused) !fullDuplexPaused else autoListen
    val statusText = when (orbState) {
        LiveOrbState.IDLE_PAUSED -> if (isActiveSession) strings.liveStatusTapToTalk else strings.liveStatusPaused
        LiveOrbState.LISTENING -> strings.liveStatusListening
        LiveOrbState.THINKING -> strings.liveStatusThinking
        LiveOrbState.SPEAKING -> strings.liveStatusSpeaking
    }

    val closeLiveVoiceNow: () -> Unit = {
        if (!isClosingLiveVoice) {
            isClosingLiveVoice = true
            vm.stopFullDuplexLiveVoice()
            vm.releaseAudioNativeSession()
            vm.stopSpeaking()
            if (state.isGenerating) vm.abortGeneration()
            val hifzTeardown = if (hifzMode) hifzTeardownHandle.value else null
            if (hifzTeardown != null) {
                dialogScope.launch {
                    try {
                        runCatching { hifzTeardown() }
                    } finally {
                        onDismiss()
                    }
                }
            } else {
                onDismiss()
            }
        }
    }
    val density = LocalDensity.current
    val fontScale = density.fontScale
    // Capture host Activity system bar insets outside Dialog as fallback when OEM / Android 17
    // Dialog windows report zero navigationBars/statusBars insets (#158, #164 [LIVE-VOICE-1]).
    val hostStatusTopPx = WindowInsets.statusBars.getTop(density)
    val hostNavBottomPx = WindowInsets.navigationBars.getBottom(density)
    val showLegacyOdePill = remember(state.localFiles) {
        shouldShowLegacyOdeStepChip(state.localFiles)
    }

    Dialog(
        onDismissRequest = closeLiveVoiceNow,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
            dismissOnBackPress = true,
        ),
    ) {
        // Explicit BackHandler guarantees Android system Back stops FullDuplexVoiceSession & dismisses cleanly even in Landscape!
        BackHandler(enabled = true) {
            closeLiveVoiceNow()
        }

        // Capture IME & Focus controllers strictly INSIDE Dialog so clearFocus/hide targets the Dialog window (#406).
        val dialogKeyboardController = LocalSoftwareKeyboardController.current
        val dialogFocusManager = LocalFocusManager.current
        LaunchedEffect(Unit) {
            dialogFocusManager.clearFocus(force = true)
            dialogKeyboardController?.hide()
        }

        // Enforce true edge-to-edge full-screen Dialog window & crisp light system bar icons
        // over AMOLED #000000 even when the app theme is Light Mode or on 3-button nav (#158, #164).
        val dialogView = LocalView.current
        DisposableEffect(dialogView) {
            val window = (dialogView.parent as? DialogWindowProvider)?.window
            if (window != null) {
                window.setLayout(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                )
                window.setDimAmount(0f)
                window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
                WindowCompat.setDecorFitsSystemWindows(window, false)
                val insetsController = WindowCompat.getInsetsController(window, window.decorView)
                insetsController.isAppearanceLightStatusBars = false
                insetsController.isAppearanceLightNavigationBars = false
                ViewCompat.requestApplyInsets(window.decorView)
            }
            onDispose {}
        }

        val dialogStatusTopPx = WindowInsets.statusBars.getTop(density)
        val dialogNavBottomPx = WindowInsets.navigationBars.getBottom(density)
        val extraTopInsetDp = with(density) { (hostStatusTopPx - dialogStatusTopPx).coerceAtLeast(0).toDp() }
        val extraBottomInsetDp = with(density) { (hostNavBottomPx - dialogNavBottomPx).coerceAtLeast(0).toDp() }

        Surface(
            color = Color(0xFF000000),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(top = extraTopInsetDp, bottom = extraBottomInsetDp)
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Top Bar: Row 1 = Harmony Live + Offline badge (hidden inline at >=1.5x font scale) + 48dp CC button;
                // Row 2 = horizontally scrollable secondary pills so title NEVER crushes at 100%-200% scale in EN or AR!
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                imageVector = Icons.Default.GraphicEq,
                                contentDescription = null,
                                tint = orbColor,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = strings.liveVoiceTitle,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFF8FAFC),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f, fill = false)
                                    .semantics { heading() },
                            )
                            if (fontScale < 1.45f && (!liveVoiceGate.usingSystemFallback || state.isIncognito)) {
                                Surface(
                                    color = Color(0xFF14171F),
                                    shape = RoundedCornerShape(50),
                                    border = BorderStroke(1.dp, Color(0xFF242834)),
                                ) {
                                    Text(
                                        text = strings.offlineBadge,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFFCBD5E1),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }

                        // Play 2026 mandatory offline AI-content flag button stays reachable even when captions (CC) are hidden!
                        if (!hifzMode && !showCaptions && state.liveVoiceCaptionAssistant.isNotBlank()) {
                            Surface(
                                color = Color(0xFF14171F),
                                shape = CircleShape,
                                border = BorderStroke(1.dp, Color(0xFF3B4254)),
                                onClick = {
                                    pendingFlagVoiceText = state.liveVoiceCaptionAssistant
                                    vm.stopSpeaking()
                                    showVoiceFlagDialog = true
                                },
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Flag,
                                        contentDescription = strings.reportVoiceDesc,
                                        tint = Color(0xFFCBD5E1),
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }

                        // Live Captions toggle (CC) in Voice Chat, or Close (X) in Quran Hifz — >= 48dp WCAG 2.2 touch target
                        if (hifzMode) {
                            Surface(
                                color = Color(0xFF14171F),
                                shape = CircleShape,
                                border = BorderStroke(1.dp, Color(0xFF3B4254)),
                                onClick = closeLiveVoiceNow,
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = strings.endLiveVoiceDesc,
                                        tint = Color(0xFFF8FAFC),
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        } else {
                            Surface(
                                color = if (showCaptions) Color(0xFF1E293B) else Color(0xFF14171F),
                                shape = CircleShape,
                                border = BorderStroke(
                                    1.dp,
                                    if (showCaptions) Color(0xFF38BDF8).copy(alpha = 0.65f) else Color(0xFF3B4254),
                                ),
                                onClick = { showCaptions = !showCaptions },
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ClosedCaption,
                                        contentDescription = if (showCaptions) strings.hideCaptionsDesc else strings.showCaptionsDesc,
                                        tint = if (showCaptions) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }

                    // Row 2: Mode toggle pill (Voice Chat | Quran Hifz) + secondary controls in a clean scrollable strip
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // Segmented mode switch: Voice Chat | Quran Hifz (0 new Settings items / 0 new top-level tabs)
                        Surface(
                            color = Color(0xFF14171F),
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, Color(0xFF3B4254)),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(2.dp),
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .sizeIn(minHeight = 40.dp)
                                        .clip(RoundedCornerShape(50))
                                        .background(if (!hifzMode) Color(0xFF1E293B) else Color.Transparent)
                                        .clickable(role = Role.Button, enabled = !isSwitchingFromHifz) {
                                            if (hifzMode && !isSwitchingFromHifz) {
                                                // Await full Tilawa AudioRecord stop + LiteRT 0-MiB teardown BEFORE
                                                // starting Full-Duplex Voice Chat so mic & RAM never collide (#224 P1-5).
                                                isSwitchingFromHifz = true
                                                dialogScope.launch {
                                                    try {
                                                        hifzTeardownHandle.value?.invoke()
                                                    } finally {
                                                        hifzMode = false
                                                        isSwitchingFromHifz = false
                                                    }
                                                    if (hasRecordAudioPermission()) {
                                                        vm.startFullDuplexLiveVoice()
                                                    }
                                                }
                                            }
                                        }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = if (isArabic) "صوت مباشر" else "Voice Chat",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (!hifzMode) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (!hifzMode) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .sizeIn(minHeight = 40.dp)
                                        .clip(RoundedCornerShape(50))
                                        .background(if (hifzMode) Color(0xFF0F2922) else Color.Transparent)
                                        .clickable(role = Role.Button) {
                                            if (!hifzMode) {
                                                vm.stopFullDuplexLiveVoice()
                                                vm.releaseAudioNativeSession()
                                                vm.stopSpeaking()
                                                hifzMode = true
                                            }
                                        }
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = if (isArabic) "تسميع القرآن" else "Quran Hifz",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (hifzMode) FontWeight.SemiBold else FontWeight.Medium,
                                        color = if (hifzMode) Color(0xFF6EE7B7) else Color(0xFF94A3B8),
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        }
                        if (!hifzMode && fontScale >= 1.45f && (!liveVoiceGate.usingSystemFallback || state.isIncognito)) {
                            Surface(
                                color = Color(0xFF14171F),
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, Color(0xFF3B4254)),
                            ) {
                                Text(
                                    text = strings.offlineBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFCBD5E1),
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }
                        if (!hifzMode) {
                        // Import Audio / Voice Note (SAF audio/* — zero RECORD_AUDIO permission!)
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(RoundedCornerShape(50))
                                .semantics {
                                    role = Role.Button
                                    contentDescription = strings.importAudioNoteDesc
                                }
                                .clickable(role = Role.Button) {
                                    runCatching {
                                        liveAudioNotePicker.launch(OfflineAudioOrchestrator.buildSafAudioPickerMimeTypes())
                                    }.onFailure {
                                        showDialogNotice(
                                            if (isArabic) "منتقي الملفات الصوتية غير متاح على هذا الجهاز" else "Audio picker unavailable on this device",
                                        )
                                    }
                                },
                        ) {
                            Surface(
                                color = Color(0xFF14171F),
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, Color(0xFF3B4254)),
                            ) {
                                Text(
                                    text = if (isArabic) "ملف صوتي" else "Audio Note",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFF38BDF8),
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            }
                        }

                        // Voice persona preference cycler (shown only when a custom neural TTS pack is installed;
                        // hidden under Android native TextToSpeech where NeuralVoicePreset has no effect)
                        if (state.audioTtsPackInstalled) {
                            val personaDesc = strings.voicePersonaDesc(state.neuralVoicePreset.displayLabel(isArabic))
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(RoundedCornerShape(50))
                                    .semantics {
                                        role = Role.Button
                                        contentDescription = personaDesc
                                    }
                                    .clickable(role = Role.Button) {
                                        val next = vm.cycleNeuralVoicePreset()
                                        showDialogNotice("${next.displayLabel(isArabic)} · ${next.displayPersona(isArabic)}")
                                    },
                            ) {
                                Surface(
                                    color = Color(0xFF14171F),
                                    shape = RoundedCornerShape(50),
                                    border = BorderStroke(1.dp, Color(0xFF3B4254)),
                                ) {
                                    Text(
                                        text = isolateLtr(state.neuralVoicePreset.shortPill),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF6EE7B7),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }

                        // Optional cadence preset pill when Developer HUD is active
                        if (state.showPerformanceStats && showLegacyOdePill) {
                            val isStudioMode = state.ttsVoiceQualityMode == TtsVoiceQualityMode.STUDIO_16
                            val stepDesc = strings.voiceQualityStepDesc(
                                if (isStudioMode) aw.voiceQualityStudio else aw.voiceQualityConversational,
                            )
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(RoundedCornerShape(50))
                                    .semantics {
                                        role = Role.Button
                                        contentDescription = stepDesc
                                    }
                                    .clickable(role = Role.Button) {
                                        val next = if (isStudioMode) {
                                            TtsVoiceQualityMode.CONVERSATIONAL_10
                                        } else {
                                            TtsVoiceQualityMode.STUDIO_16
                                        }
                                        vm.setTtsVoiceQualityMode(next)
                                        showDialogNotice(
                                            if (next == TtsVoiceQualityMode.STUDIO_16) aw.voiceQualityStudio
                                            else aw.voiceQualityConversational,
                                        )
                                    },
                            ) {
                                Surface(
                                    color = if (isStudioMode) Color(0xFF1E293B) else Color(0xFF14171F),
                                    shape = RoundedCornerShape(50),
                                    border = BorderStroke(
                                        1.dp,
                                        if (isStudioMode) Color(0xFF818CF8).copy(alpha = 0.65f) else Color(0xFF3B4254),
                                    ),
                                ) {
                                    Text(
                                        text = isolateLtr(if (isStudioMode) "16-step" else "10-step"),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = if (isStudioMode) Color(0xFFA5B4FC) else Color(0xFFCBD5E1),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }

                        // Speech speed fine-tuning cycler lives in Developer Options -> Voice & Audio Tuning (inline pill shown when Developer HUD is active)
                        if (state.showPerformanceStats) {
                            val formattedRate = HarmonyPreferences.formatSpeechRate(state.ttsSpeechRate)
                            val speedDesc = strings.speechSpeedDesc(formattedRate)
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(RoundedCornerShape(50))
                                    .semantics {
                                        role = Role.Button
                                        contentDescription = speedDesc
                                    }
                                    .clickable(role = Role.Button) { vm.cycleTtsSpeechRate() },
                            ) {
                                Surface(
                                    color = Color(0xFF14171F),
                                    shape = RoundedCornerShape(50),
                                    border = BorderStroke(1.dp, Color(0xFF3B4254)),
                                ) {
                                    Text(
                                        text = isolateLtr(formattedRate),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = Color(0xFFE2E8F0),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                        }
                    }
                }

                if (hifzMode) {
                    Spacer(Modifier.height(8.dp))
                    QuranHifzModeContent(
                        state = state,
                        vm = vm,
                        initialPassage = state.hifzInitialPassage,
                        onRequestMicPermission = {
                            if (state.fullDuplexMicConsentAccepted) {
                                launchRecordAudioPromptOrSettings()
                            } else {
                                showFullDuplexMicConsentDialog = true
                            }
                        },
                        onAskHarmonyRule = { prompt ->
                            closeLiveVoiceNow()
                            vm.sendMessageWithPrompt(prompt)
                        },
                        onOpenVoicePackModels = {
                            closeLiveVoiceNow()
                            onOpenModels()
                        },
                        onNotice = showDialogNotice,
                        onRegisterTeardown = { action -> hifzTeardownHandle.value = action },
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    )
                } else {
                // Live Full-Duplex Barge-In + Hardware AEC status strip (or half-duplex fallback)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (fdSnap.usingFullDuplex) {
                        Surface(
                            color = Color(0xFF0F2922),
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.55f)),
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        ) {
                            val rateStr = isolateLtr("${fdSnap.playbackSampleRateHz / 1000}kHz")
                            val aecLabel = if (!state.showPerformanceStats) {
                                ""
                            } else if (fdSnap.aecActive) {
                                " · ${aw.hardwareAecBadge} $rateStr"
                            } else {
                                " · $rateStr"
                            }
                            Text(
                                text = "${aw.fullDuplexBadge}$aecLabel",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF6EE7B7),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                            )
                        }
                    } else if (fdSnap.permissionDeclinedFallback) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .sizeIn(minHeight = 48.dp)
                                .clip(RoundedCornerShape(50))
                                .semantics {
                                    role = Role.Button
                                    liveRegion = LiveRegionMode.Polite
                                }
                                .clickable(role = Role.Button) { requestOrStartFullDuplex() },
                        ) {
                            Surface(
                                color = Color(0xFF14171F),
                                shape = RoundedCornerShape(50),
                                border = BorderStroke(1.dp, Color(0xFF242834)),
                            ) {
                                Text(
                                    text = aw.fullDuplexFallbackNotice,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }

                if (liveVoiceGate.usingSystemFallback && !state.isIncognito) {
                    Surface(
                        color = Color(0xFF14171F),
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.dp, Color(0xFF242834)),
                        modifier = Modifier
                            .padding(top = 8.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        Text(
                            text = strings.voicePrivacy.systemSpeechBanner,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF94A3B8),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                        )
                    }
                }

                // Adaptive body: 2-pane landscape/tabletop Row (strictly when wide enough & not huge font scale) vs scrollable portrait Column
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    val useTwoPane = (maxHeight < 460.dp && maxWidth >= 560.dp && fontScale < 1.5f) || adaptive.isTabletop
                    val orbDiameter = when {
                        useTwoPane -> minOf(128.dp, (maxHeight * 0.42f).coerceAtLeast(80.dp))
                        fontScale >= 1.5f || maxHeight < 520.dp -> 124.dp
                        else -> 210.dp
                    }

                    @Composable
                    fun OrbAndStatusBlock(modifier: Modifier = Modifier) {
                        Column(
                            modifier = modifier,
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            val orbLabel = if (fdSnap.usingFullDuplex && orbState == LiveOrbState.IDLE_PAUSED) {
                                aw.liveTapToInterruptOrSend
                            } else {
                                statusText
                            }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(orbDiameter)
                                    .clip(CircleShape)
                                    .semantics {
                                        role = Role.Button
                                        contentDescription = orbLabel
                                    }
                                    .clickable(role = Role.Button) {
                                        when {
                                            fdSnap.usingFullDuplex -> {
                                                vm.triggerFullDuplexManualOverride()
                                            }
                                            fullDuplexPaused -> {
                                                fullDuplexPaused = false
                                                autoListen = true
                                                requestOrStartFullDuplex()
                                            }
                                            else -> {
                                                autoListen = true
                                                launchListening()
                                            }
                                        }
                                    },
                            ) {
                                Canvas(modifier = Modifier.fillMaxSize()) {
                                    val center = Offset(size.width / 2f, size.height / 2f)
                                    val baseRadius = (size.minDimension / 2f) * 0.72f * orbScale

                                    drawCircle(
                                        brush = Brush.radialGradient(
                                            colors = listOf(
                                                orbColor.copy(alpha = 0.34f),
                                                orbColor.copy(alpha = 0.12f),
                                                Color.Transparent,
                                            ),
                                            center = center,
                                            radius = (size.minDimension / 2f) * orbScale,
                                        ),
                                        radius = (size.minDimension / 2f) * orbScale,
                                        center = center,
                                    )
                                    drawCircle(
                                        brush = Brush.radialGradient(
                                            colors = listOf(
                                                orbColor.copy(alpha = 0.92f),
                                                orbColor.copy(alpha = 0.42f),
                                                Color(0xFF0A0C12),
                                            ),
                                            center = Offset(center.x - baseRadius * 0.18f, center.y - baseRadius * 0.18f),
                                            radius = baseRadius * 1.15f,
                                        ),
                                        radius = baseRadius * 0.78f,
                                        center = center,
                                    )
                                    drawCircle(
                                        color = orbColor.copy(alpha = 0.55f),
                                        radius = baseRadius * 0.92f,
                                        center = center,
                                        style = Stroke(width = 2.dp.toPx()),
                                    )
                                }
                            }
                            Spacer(Modifier.height(if (useTwoPane) 8.dp else 14.dp))
                            Text(
                                text = if (fdSnap.usingFullDuplex && orbState == LiveOrbState.IDLE_PAUSED) {
                                    aw.liveTapToInterruptOrSend
                                } else {
                                    statusText
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                                color = Color(0xFFE2E8F0),
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }

                    @Composable
                    fun CaptionsBlock(modifier: Modifier = Modifier) {
                        if (showCaptions) {
                            Column(
                                modifier = modifier
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (state.liveVoiceCaptionUser.isNotBlank()) {
                                    Text(
                                        text = state.liveVoiceCaptionUser,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Color(0xFF94A3B8),
                                        textAlign = TextAlign.Center,
                                        maxLines = 3,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (state.liveVoiceCaptionAssistant.isNotBlank()) {
                                    Text(
                                        text = state.liveVoiceCaptionAssistant,
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = Color(0xFFF8FAFC),
                                        textAlign = TextAlign.Center,
                                    )
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                            .clip(RoundedCornerShape(50))
                                            .semantics {
                                                role = Role.Button
                                                contentDescription = strings.reportVoiceDesc
                                            }
                                            .clickable(role = Role.Button) {
                                                pendingFlagVoiceText = state.liveVoiceCaptionAssistant
                                                vm.stopSpeaking()
                                                showVoiceFlagDialog = true
                                            },
                                    ) {
                                        Surface(
                                            color = Color(0xFF14171F),
                                            shape = RoundedCornerShape(50),
                                            border = BorderStroke(1.dp, Color(0xFF3B4254)),
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Flag,
                                                    contentDescription = null,
                                                    tint = Color(0xFF94A3B8),
                                                    modifier = Modifier.size(14.dp),
                                                )
                                                Text(
                                                    text = strings.reportVoiceLabel,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = Color(0xFFCBD5E1),
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                            }
                                        }
                                    }
                                } else if (state.liveVoiceCaptionUser.isBlank()) {
                                    Text(
                                        text = strings.liveEmptyHint,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color(0xFF94A3B8),
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        } else {
                            Spacer(modifier)
                        }
                    }

                    @Composable
                    fun ControlThumbBar(buttonSizeDp: Int, modifier: Modifier = Modifier) {
                        Row(
                            modifier = modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                color = Color(0xFF171A22),
                                shape = CircleShape,
                                border = BorderStroke(1.dp, Color(0xFF3B4254)),
                                onClick = launchLiveCamera,
                                modifier = Modifier.size(buttonSizeDp.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Outlined.PhotoCamera,
                                        contentDescription = strings.snapPhotoAndAskDesc,
                                        tint = Color(0xFFF1F5F9),
                                        modifier = Modifier.size(24.dp),
                                    )
                                }
                            }
                            Surface(
                                color = Color(0xFF171A22),
                                shape = CircleShape,
                                border = BorderStroke(1.dp, Color(0xFF3B4254)),
                                onClick = {
                                    if (fdSnap.usingFullDuplex) {
                                        // Cleanly pause active Full-Duplex session without firing half-duplex RecognizerIntent
                                        fullDuplexPaused = true
                                        autoListen = false
                                        vm.stopFullDuplexLiveVoice()
                                        vm.stopSpeaking()
                                    } else if (fullDuplexPaused || (hasRecordAudioPermission() && !autoListen)) {
                                        // Cleanly resume paused Full-Duplex session without ever calling Google SpeechRecognizer
                                        fullDuplexPaused = false
                                        autoListen = true
                                        requestOrStartFullDuplex()
                                    } else if (autoListen) {
                                        autoListen = false
                                        vm.stopSpeaking()
                                    } else {
                                        autoListen = true
                                        launchListening()
                                    }
                                },
                                modifier = Modifier.size(buttonSizeDp.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = if (isActiveSession) Icons.Default.Pause else Icons.Default.PlayArrow,
                                        contentDescription = if (isActiveSession) strings.pauseListeningDesc else strings.resumeListeningDesc,
                                        tint = Color(0xFFF1F5F9),
                                        modifier = Modifier.size(26.dp),
                                    )
                                }
                            }
                            Surface(
                                color = Color(0xFF3A1519),
                                shape = CircleShape,
                                border = BorderStroke(1.dp, Color(0xFF7F1D1D)),
                                onClick = closeLiveVoiceNow,
                                modifier = Modifier.size(buttonSizeDp.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = strings.endLiveVoiceDesc,
                                        tint = Color(0xFFFCA5A5),
                                        modifier = Modifier.size(26.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (useTwoPane) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.SpaceBetween,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(top = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                OrbAndStatusBlock(
                                    modifier = Modifier
                                        .weight(0.45f)
                                        .fillMaxHeight(),
                                )
                                CaptionsBlock(
                                    modifier = Modifier
                                        .weight(0.55f)
                                        .fillMaxHeight(),
                                )
                            }
                            ControlThumbBar(
                                buttonSizeDp = 52,
                                modifier = Modifier.padding(top = 8.dp, bottom = 16.dp),
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .verticalScroll(rememberScrollState()),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                            ) {
                                OrbAndStatusBlock(modifier = Modifier.padding(vertical = 8.dp))
                                Spacer(Modifier.height(12.dp))
                                if (showCaptions) {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 8.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        if (state.liveVoiceCaptionUser.isNotBlank()) {
                                            Text(
                                                text = state.liveVoiceCaptionUser,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = Color(0xFF94A3B8),
                                                textAlign = TextAlign.Center,
                                                maxLines = 3,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (state.liveVoiceCaptionAssistant.isNotBlank()) {
                                            Text(
                                                text = state.liveVoiceCaptionAssistant,
                                                style = MaterialTheme.typography.bodyLarge,
                                                color = Color(0xFFF8FAFC),
                                                textAlign = TextAlign.Center,
                                            )
                                            Box(
                                                contentAlignment = Alignment.Center,
                                                modifier = Modifier
                                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                                    .clip(RoundedCornerShape(50))
                                                    .semantics {
                                                        role = Role.Button
                                                        contentDescription = strings.reportVoiceDesc
                                                    }
                                                    .clickable(role = Role.Button) {
                                                        pendingFlagVoiceText = state.liveVoiceCaptionAssistant
                                                        vm.stopSpeaking()
                                                        showVoiceFlagDialog = true
                                                    },
                                            ) {
                                                Surface(
                                                    color = Color(0xFF14171F),
                                                    shape = RoundedCornerShape(50),
                                                    border = BorderStroke(1.dp, Color(0xFF3B4254)),
                                                ) {
                                                    Row(
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Default.Flag,
                                                            contentDescription = null,
                                                            tint = Color(0xFF94A3B8),
                                                            modifier = Modifier.size(14.dp),
                                                        )
                                                        Text(
                                                            text = strings.reportVoiceLabel,
                                                            style = MaterialTheme.typography.labelSmall,
                                                            color = Color(0xFFCBD5E1),
                                                            maxLines = 1,
                                                            softWrap = false,
                                                        )
                                                    }
                                                }
                                            }
                                        } else if (state.liveVoiceCaptionUser.isBlank()) {
                                            Text(
                                                text = strings.liveEmptyHint,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = Color(0xFF94A3B8),
                                                textAlign = TextAlign.Center,
                                            )
                                        }
                                    }
                                }
                            }
                            ControlThumbBar(
                                buttonSizeDp = 58,
                                modifier = Modifier.padding(top = 10.dp, bottom = 18.dp),
                            )
                        }
                    }
                }
                }
            }
            SnackbarHost(
                hostState = dialogSnackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, bottom = extraBottomInsetDp + 86.dp),
            ) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = Color(0xFF1E293B),
                    contentColor = Color(0xFFF8FAFC),
                    actionColor = Color(0xFF38BDF8),
                    shape = RoundedCornerShape(14.dp),
                )
            }
            }
        }
    }

    OfflineSpeechGateDialogs(controller = liveVoiceGate)

    if (showFullDuplexMicConsentDialog) {
        val (title, body, confirm, cancel) = strings.consentCopy(FeatureConsentType.FULL_DUPLEX_MIC)
        val resolvedBody = remember(body, cancel) { reconcileFullDuplexConsentBody(body, cancel) }
        AlertDialog(
            onDismissRequest = {
                showFullDuplexMicConsentDialog = false
                vm.markFullDuplexPermissionDeclined()
            },
            title = { Text(title) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(resolvedBody)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        showFullDuplexMicConsentDialog = false
                        vm.markFullDuplexPermissionDeclined()
                    },
                ) {
                    Text(cancel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showFullDuplexMicConsentDialog = false
                        vm.acceptFullDuplexMicConsent()
                        launchRecordAudioPromptOrSettings()
                    },
                ) {
                    Text(confirm)
                }
            },
        )
    }

    if (showMicPermanentDenialDialog) {
        val (_, _, _, fallbackCancel) = strings.consentCopy(FeatureConsentType.FULL_DUPLEX_MIC)
        AlertDialog(
            onDismissRequest = { showMicPermanentDenialDialog = false },
            title = { Text(strings.permMicDeniedDialogTitle) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(strings.permMicDeniedDialogBody)
                }
            },
            dismissButton = {
                TextButton(onClick = { showMicPermanentDenialDialog = false }) {
                    Text(fallbackCancel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showMicPermanentDenialDialog = false
                        pendingMicSettingsReturn = true
                        runCatching {
                            context.startActivity(RuntimePermissionPolicy.createAppSettingsIntent(context))
                        }.onFailure {
                            pendingMicSettingsReturn = false
                            showDialogNotice(strings.openAppSettingsFailedToast)
                        }
                    },
                ) {
                    Text(strings.openAppSettingsBtn)
                }
            },
        )
    }

    if (showVoiceFlagDialog && pendingFlagVoiceText.isNotBlank()) {
        FlagOutputDialog(
            modality = FlagReportStore.Modality.VOICE,
            isIncognito = state.isIncognito,
            onDismiss = {
                showVoiceFlagDialog = false
                pendingFlagVoiceText = ""
            },
            onSubmit = { category, note, redact ->
                val targetText = pendingFlagVoiceText
                showVoiceFlagDialog = false
                pendingFlagVoiceText = ""
                vm.flagVoiceReply(targetText, category, note, redact)
                showDialogNotice(
                    when {
                        state.isIncognito && redact -> strings.reportIncognitoHiddenToast
                        state.isIncognito -> strings.reportIncognitoNotedToast
                        redact -> strings.reportVoiceHiddenToast
                        else -> strings.flagSavedToast
                    },
                )
            },
        )
    }

    if (showCameraConsentDialog) {
        val (title, body, confirm, cancel) = strings.consentCopy(FeatureConsentType.CAMERA)
        AlertDialog(
            onDismissRequest = { showCameraConsentDialog = false },
            title = { Text(title) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(body)
                }
            },
            dismissButton = {
                TextButton(onClick = { showCameraConsentDialog = false }) {
                    Text(cancel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showCameraConsentDialog = false
                        vm.acceptFeatureConsent(FeatureConsentType.CAMERA)
                        launchLiveCameraNow()
                    },
                ) {
                    Text(confirm)
                }
            },
        )
    }
}

internal fun reconcileFullDuplexConsentBody(body: String, cancelLabel: String): String =
    body.replace("If you choose Not now", "If you choose $cancelLabel")

/**
 * Harmony v5.0 uses Android native offline `TextToSpeech` exclusively (all legacy neural `.q4aud`
 * TTS packs purged), so the legacy ODE step-count pill is always hidden.
 */
internal fun shouldShowLegacyOdeStepChip(localFiles: List<LocalModelFile>): Boolean = false
