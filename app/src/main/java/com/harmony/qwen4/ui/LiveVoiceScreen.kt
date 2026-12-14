// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import android.view.HapticFeedbackConstants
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ClosedCaption
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.MediaEncoder
import kotlinx.coroutines.delay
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
) {
    val context = LocalContext.current
    val view = LocalView.current

    var isListening by remember { mutableStateOf(false) }
    var autoListen by remember { mutableStateOf(true) }
    var showCaptions by remember { mutableStateOf(true) }
    var pendingCameraFile by remember { mutableStateOf<File?>(null) }
    var lastHandledSpeechNonce by remember { mutableIntStateOf(state.liveSpeechDoneNonce) }

    val voiceIntent = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Listening… speak to Qwen4")
        }
    }
    val voiceAvailable = remember(context) {
        runCatching { voiceIntent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
    }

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
        } else {
            // User dismissed the mic prompt -> pause auto-loop cleanly instead of re-prompting aggressively
            autoListen = false
        }
    }

    val launchListening: () -> Unit = {
        if (!voiceAvailable) {
            onToast("On-device speech recognition is unavailable on this device")
        } else {
            vm.stopSpeaking()
            if (state.isGenerating) vm.abortGeneration()
            isListening = true
            runCatching {
                view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                speechLauncher.launch(voiceIntent)
            }.onFailure {
                isListening = false
                onToast("Could not start voice input")
            }
        }
    }

    // Zero-CAMERA-permission full-res in-call photo snap via FileProvider
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { captured ->
        val file = pendingCameraFile
        pendingCameraFile = null
        if (captured && file != null) {
            vm.sendVoicePhotoMessage(file)
        } else if (file != null) {
            runCatching { file.delete() }
        }
    }

    val launchLiveCamera: () -> Unit = {
        vm.stopSpeaking()
        if (state.isGenerating) vm.abortGeneration()
        runCatching {
            val tmpFile = MediaEncoder.createTempCameraFile(context)
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, tmpFile)
            pendingCameraFile = tmpFile
            cameraLauncher.launch(uri)
        }.onFailure {
            pendingCameraFile?.let { f -> runCatching { f.delete() } }
            pendingCameraFile = null
            onToast("Camera unavailable on this device")
        }
    }

    DisposableEffect(Unit) {
        vm.setLiveVoiceActive(true)
        onDispose {
            vm.setLiveVoiceActive(false)
            vm.stopSpeaking()
            pendingCameraFile?.let { f -> runCatching { f.delete() } }
            pendingCameraFile = null
        }
    }

    // Hands-free auto-loop: once the last streamed sentence finishes speaking, breathe 350 ms then listen again
    LaunchedEffect(state.liveSpeechDoneNonce, autoListen) {
        if (state.liveSpeechDoneNonce > lastHandledSpeechNonce) {
            lastHandledSpeechNonce = state.liveSpeechDoneNonce
            if (autoListen && !isListening && !state.isGenerating && voiceAvailable) {
                delay(350L)
                if (autoListen && !isListening && !state.isGenerating) {
                    launchListening()
                }
            }
        }
    }

    val isSpeakingNow = state.speakingMessageId != null
    val orbState = when {
        isListening -> LiveOrbState.LISTENING
        isSpeakingNow -> LiveOrbState.SPEAKING
        state.isGenerating -> LiveOrbState.THINKING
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

    val statusText = when (orbState) {
        LiveOrbState.IDLE_PAUSED -> if (autoListen) "Tap orb to talk" else "Paused · Tap orb to talk"
        LiveOrbState.LISTENING -> "Listening…"
        LiveOrbState.THINKING -> "Thinking…"
        LiveOrbState.SPEAKING -> "Speaking… · Tap to interrupt"
    }

    Dialog(
        onDismissRequest = {
            vm.stopSpeaking()
            if (state.isGenerating) vm.abortGeneration()
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = Color(0xFF000000),
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // Top Bar: Harmony Live + Offline pill | Speed | Captions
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
                            text = "Harmony Live",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFF8FAFC),
                        )
                        Surface(
                            color = Color(0xFF14171F),
                            shape = RoundedCornerShape(50),
                            border = BorderStroke(1.dp, Color(0xFF242834)),
                        ) {
                            Text(
                                text = "Offline",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF94A3B8),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }

                    // Speech speed cycler (1.0x -> 1.25x -> 1.5x -> 0.85x)
                    Surface(
                        color = Color(0xFF14171F),
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.dp, Color(0xFF242834)),
                        onClick = { vm.cycleTtsSpeechRate() },
                    ) {
                        Text(
                            text = HarmonyPreferences.formatSpeechRate(state.ttsSpeechRate),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFFE2E8F0),
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                        )
                    }

                    // Live Captions toggle (CC)
                    Surface(
                        color = if (showCaptions) Color(0xFF1E293B) else Color(0xFF14171F),
                        shape = CircleShape,
                        border = BorderStroke(
                            1.dp,
                            if (showCaptions) Color(0xFF38BDF8).copy(alpha = 0.55f) else Color(0xFF242834),
                        ),
                        onClick = { showCaptions = !showCaptions },
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.ClosedCaption,
                                contentDescription = if (showCaptions) "Hide captions" else "Show captions",
                                tint = if (showCaptions) Color(0xFF38BDF8) else Color(0xFF64748B),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                // Center State-Reactive Ambient Orb (1-tap start or barge-in interrupt)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(230.dp)
                        .clip(CircleShape)
                        .clickable {
                            autoListen = true
                            launchListening()
                        },
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val center = Offset(size.width / 2f, size.height / 2f)
                        val baseRadius = (size.minDimension / 2f) * 0.72f * orbScale

                        // Soft radial ambient glow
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
                        // Core calm orb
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
                        // Crisp thin outer halo ring
                        drawCircle(
                            color = orbColor.copy(alpha = 0.55f),
                            radius = baseRadius * 0.92f,
                            center = center,
                            style = Stroke(width = 2.dp.toPx()),
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFFE2E8F0),
                    textAlign = TextAlign.Center,
                )

                // Optional calm live captions
                if (showCaptions) {
                    Spacer(Modifier.height(18.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp)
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
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (state.liveVoiceCaptionAssistant.isNotBlank()) {
                            Text(
                                text = state.liveVoiceCaptionAssistant,
                                style = MaterialTheme.typography.bodyLarge,
                                color = Color(0xFFF8FAFC),
                                textAlign = TextAlign.Center,
                                lineHeight = 23.sp,
                            )
                        } else if (state.liveVoiceCaptionUser.isBlank()) {
                            Text(
                                text = "Ask anything hands-free, or tap the camera to ask about what you see.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF64748B),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.height(140.dp))
                }

                Spacer(Modifier.weight(1f))

                // Bottom 3-Circle Thumb Bar: Camera | Pause/Resume | End Call
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 14.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // 1. In-Call Camera Snap ("Gemini Live Camera")
                    Surface(
                        color = Color(0xFF171A22),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, Color(0xFF262B38)),
                        onClick = launchLiveCamera,
                        modifier = Modifier.size(60.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Outlined.PhotoCamera,
                                contentDescription = "Snap photo and ask",
                                tint = Color(0xFFF1F5F9),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }

                    // 2. Pause / Resume Auto-Listen
                    Surface(
                        color = Color(0xFF171A22),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, Color(0xFF262B38)),
                        onClick = {
                            if (autoListen) {
                                autoListen = false
                                vm.stopSpeaking()
                            } else {
                                autoListen = true
                                launchListening()
                            }
                        },
                        modifier = Modifier.size(60.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (autoListen) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = if (autoListen) "Pause auto-listen" else "Resume listening",
                                tint = Color(0xFFF1F5F9),
                                modifier = Modifier.size(26.dp),
                            )
                        }
                    }

                    // 3. End Live Session
                    Surface(
                        color = Color(0xFF3A1519),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, Color(0xFF7F1D1D)),
                        onClick = {
                            vm.stopSpeaking()
                            if (state.isGenerating) vm.abortGeneration()
                            onDismiss()
                        },
                        modifier = Modifier.size(60.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "End live voice",
                                tint = Color(0xFFFCA5A5),
                                modifier = Modifier.size(26.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
