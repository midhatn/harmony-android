// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ContextPreset
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.RsiPreset
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.ToolCallFormatter
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import kotlinx.coroutines.launch

@Composable
fun ChatScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val listState = rememberLazyListState()

    var flaggingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var editingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var stickToBottom by remember { mutableStateOf(true) }
    var prevGenerating by remember { mutableStateOf(false) }

    // Restrained transition-only haptics (start/finish ONLY, NEVER per token!)
    LaunchedEffect(state.isGenerating) {
        if (state.isGenerating != prevGenerating) {
            runCatching { view.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
            prevGenerating = state.isGenerating
        }
    }

    // Predictive-back support for history drawer
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    val imagePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) vm.attachImageUri(uri)
    }

    val videoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) vm.attachVideoUri(uri)
    }

    // Zero-permission camera thumbnail capture (no CAMERA manifest permission needed)
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicturePreview(),
    ) { bmp ->
        if (bmp != null) vm.attachCameraBitmap(bmp)
    }

    // Native on-device speech-to-text via RecognizerIntent (ZERO RECORD_AUDIO manifest permission!)
    val voiceIntent = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to Harmony (on-device voice)")
        }
    }
    val voiceAvailable = remember(context) {
        runCatching { voiceIntent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
    }
    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val best = matches?.firstOrNull().orEmpty()
            if (best.isNotBlank()) vm.appendVoiceTranscript(best)
        }
    }

    // Trigger Photo Picker automatically when launched via "Photo Q&A" App Shortcut
    LaunchedEffect(state.pendingPhotoQaShortcut) {
        if (state.pendingPhotoQaShortcut) {
            vm.consumePendingPhotoQaShortcut()
            imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }

    // Intent-aware auto-scroll: yields immediately if user scrolls upward during streaming
    val canScrollForward by remember { derivedStateOf { listState.canScrollForward } }
    LaunchedEffect(listState.isScrollInProgress, canScrollForward) {
        if (listState.isScrollInProgress && canScrollForward) {
            stickToBottom = false
        } else if (!canScrollForward) {
            stickToBottom = true
        }
    }
    LaunchedEffect(
        state.messages.size,
        state.messages.lastOrNull()?.content?.length,
        state.messages.lastOrNull()?.reasoning?.length,
    ) {
        if (stickToBottom && state.messages.isNotEmpty()) {
            listState.scrollToItem(state.messages.lastIndex)
        }
    }

    val sharePlainText: (String, String) -> Unit = { title, body ->
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, body)
            }
            context.startActivity(Intent.createChooser(send, title))
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ChatHistoryDrawerSheet(
                state = state,
                onNewChat = {
                    vm.newChat()
                    scope.launch { drawerState.close() }
                },
                onSelectConversation = { id ->
                    vm.selectConversation(id)
                    scope.launch { drawerState.close() }
                },
                onDeleteConversation = { id -> vm.deleteConversation(id) },
                onSearchChange = { vm.setHistorySearchQuery(it) },
                onExportMarkdown = {
                    val md = vm.exportActiveConversationMarkdown()
                    if (md.isBlank()) {
                        onToast("No messages to export yet")
                    } else {
                        runCatching {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/markdown"
                                putExtra(Intent.EXTRA_SUBJECT, "${state.activeConversationTitle}.md")
                                putExtra(Intent.EXTRA_TEXT, md)
                            }
                            context.startActivity(Intent.createChooser(send, "Export Conversation (.md)"))
                        }
                    }
                },
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            // Top live telemetry, history drawer, context meter & engine control bar
            TelemetryHeaderBar(
                state = state,
                onOpenHistory = { scope.launch { drawerState.open() } },
                onToggleEngine = {
                    if (state.telemetry.running) {
                        vm.stopEngine()
                    } else {
                        onRequestNotifications()
                        vm.startEngine()
                    }
                },
                onNewChat = { vm.newChat() },
            )

            // 85% Context Window soft warning with 1-tap Summarize & Continue or New Chat
            if (state.showContextWarning) {
                Surface(
                    color = Color(0xFF2D1F08),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                        .border(1.dp, Color(0xFFF59E0B).copy(alpha = 0.5f), RoundedCornerShape(10.dp)),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = "Context ${ContextMeter.formatCompact(state.contextUsedTokens)} / ${ContextMeter.formatCompact(state.contextMaxTokens)} (>=85%)",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFDE68A),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { vm.summarizeAndContinue() }) {
                            Text("Summarize & Continue", fontSize = 11.sp)
                        }
                        TextButton(onClick = { vm.newChat() }) {
                            Text("New Chat", fontSize = 11.sp)
                        }
                    }
                }
            }

            // lmkd / probe self-heal banner if previous :engine process was killed by OS
            if (state.selfHealBanner.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = state.selfHealBanner,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { vm.dismissSelfHealBanner() }) {
                            Text("OK")
                        }
                    }
                }
            }

            // Subtle non-blocking SoC verification / Beta community-tested note
            if (state.socProfile.betaNote.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                ) {
                    Text(
                        text = state.socProfile.betaNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }

            // 4-stage cold-start progress or engine status banner (auto-hidden once 4/4 Ready is live)
            if (state.engineStatusBanner.isNotBlank() &&
                !(state.telemetry.running && state.engineStatusBanner.startsWith("4/4"))
            ) {
                ColdStartStatusBanner(banner = state.engineStatusBanner)
            }

            // Conversation list or Welcome to Harmony 1-tap onboarding
            val hasTrunk = remember(state.localFiles) {
                state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(top = 4.dp),
            ) {
                if (state.messages.isEmpty()) {
                    if (state.endpointMode == EndpointMode.LOCAL_NPU && !hasTrunk && !state.telemetry.running) {
                        WelcomeOnboardingCard(
                            state = state,
                            vm = vm,
                            onRequestNotifications = onRequestNotifications,
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                        )
                    } else {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            ) {
                                Text(
                                    text = "Harmony: Chat with Qwen4",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = when {
                                        state.endpointMode == EndpointMode.DEMO_REPLAY ->
                                            "Interactive Preview Demo active — send any message or attach an image to test streaming, <think>, and Flag Output."
                                        state.endpointMode == EndpointMode.CUSTOM_URL ->
                                            "Connected to Custom HTTPS endpoint (${state.customEndpointUrl.ifBlank { "configure in API & Tools" }})."
                                        state.telemetry.running ->
                                            "Local engine active (${state.telemetry.backend}) at 127.0.0.1:${state.port}/v1"
                                        else ->
                                            "Models ready in native F2FS storage. Send a message or tap Play above to start."
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        itemsIndexed(state.messages, key = { _, m -> m.id }) { idx, msg ->
                            val isLast = idx == state.messages.lastIndex
                            val isStreamingMsg = state.isGenerating && isLast && msg.role == "assistant"
                            ChatMessageCard(
                                msg = msg,
                                isStreaming = isStreamingMsg,
                                isGeneratingAny = state.isGenerating,
                                onCopy = { text ->
                                    clipboard.setText(AnnotatedString(text))
                                    onToast("Copied to clipboard")
                                },
                                onRegenerate = { vm.regenerateFrom(msg.id) },
                                onEditUser = { editingMessage = msg },
                                onShare = { text -> sharePlainText("Harmony Qwen4 Reply", text) },
                                onFlag = { flaggingMessage = msg },
                            )
                        }
                    }

                    // Floating scroll-to-bottom FAB when user scrolls up during long/streaming chats
                    if (!stickToBottom) {
                        SmallFloatingActionButton(
                            onClick = {
                                stickToBottom = true
                                scope.launch {
                                    if (state.messages.isNotEmpty()) {
                                        listState.animateScrollToItem(state.messages.lastIndex)
                                    }
                                }
                            },
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp),
                        ) {
                            Icon(Icons.Default.ArrowDownward, contentDescription = "Scroll to bottom")
                        }
                    }
                }
            }

            // Unified sleek 2-row dark rounded composer bar (Antigravity / ChatGPT-grade UX)
            UnifiedComposerBar(
                state = state,
                voiceAvailable = voiceAvailable,
                onTextChange = { vm.updateComposerText(it) },
                onPickGallery = {
                    imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onTakePhoto = { cameraLauncher.launch(null) },
                onPickVideo = {
                    videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                },
                onRemoveAttachment = { idx -> vm.removeAttachment(idx) },
                onSelectThinkingMode = { mode -> vm.setThinkingMode(mode) },
                onToggleSwiftOverlay = { enabled ->
                    vm.setSwiftOverlayEnabled(enabled)
                    onToast(
                        if (state.telemetry.running) {
                            "Swift Reasoning Overlay ${if (enabled) "enabled" else "disabled"} — restart engine to apply"
                        } else {
                            "Swift Reasoning Overlay ${if (enabled) "enabled (+0 B RAM)" else "disabled"}"
                        },
                    )
                },
                onDownloadSwiftOverlay = {
                    onRequestNotifications()
                    onToast(vm.downloadMatchingSwiftOverlay())
                },
                onSelectRsiPreset = { preset ->
                    vm.setRsiPreset(preset)
                    onToast("Verifiable RSI: ${preset.menuTitle}")
                },
                onSelectMaxContext = { tokens ->
                    val label = ContextMeter.formatCompact(tokens)
                    vm.setMaxContext(tokens)
                    if (state.telemetry.running) {
                        onToast("Context set to $label — tap Apply & Restart Engine to activate")
                    } else {
                        onToast("Context window set to $label")
                    }
                },
                onApplyMaxContextRestart = {
                    onRequestNotifications()
                    vm.applyMaxContextAndRestart(state.contextMaxTokens)
                    onToast("Restarting engine with ${ContextMeter.formatCompact(state.contextMaxTokens)} context…")
                },
                onCycleVisionPreset = {
                    vm.cycleVisionPreset()
                    onToast("Vision preset: ${state.visionPreset.next().label}")
                },
                onVoiceInput = {
                    runCatching { voiceLauncher.launch(voiceIntent) }
                        .onFailure { onToast("Voice input unavailable on this device") }
                },
                onSend = {
                    stickToBottom = true
                    vm.sendMessage()
                },
                onAbort = { vm.abortGeneration() },
            )
        }
    }

    flaggingMessage?.let { target ->
        FlagOutputDialog(
            onDismiss = { flaggingMessage = null },
            onSubmit = { category, note, redact ->
                vm.flagAssistantMessage(target.id, category, note, redact)
                flaggingMessage = null
                onToast("Flag saved locally (zero data uploaded)")
            },
        )
    }

    editingMessage?.let { target ->
        EditPromptDialog(
            initialText = target.content,
            onDismiss = { editingMessage = null },
            onConfirm = { newText ->
                editingMessage = null
                stickToBottom = true
                vm.editAndResend(target.id, newText)
            },
        )
    }
}

@Composable
private fun UnifiedComposerBar(
    state: HarmonyUiState,
    voiceAvailable: Boolean,
    onTextChange: (String) -> Unit,
    onPickGallery: () -> Unit,
    onTakePhoto: () -> Unit,
    onPickVideo: () -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    onSelectThinkingMode: (ThinkingMode) -> Unit,
    onToggleSwiftOverlay: (Boolean) -> Unit,
    onDownloadSwiftOverlay: () -> Unit,
    onSelectRsiPreset: (RsiPreset) -> Unit,
    onSelectMaxContext: (Int) -> Unit,
    onApplyMaxContextRestart: () -> Unit,
    onCycleVisionPreset: () -> Unit,
    onVoiceInput: () -> Unit,
    onSend: () -> Unit,
    onAbort: () -> Unit,
) {
    var showAttachMenu by remember { mutableStateOf(false) }
    var showThinkMenu by remember { mutableStateOf(false) }
    var showModeMenu by remember { mutableStateOf(false) }
    var showContextMenu by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }

    val hasInput = state.composerText.isNotBlank() || state.pendingAttachments.isNotEmpty()
    val contextFillFraction = (
        state.contextUsedTokens.toFloat() / state.contextMaxTokens.coerceAtLeast(1).toFloat()
    ).coerceIn(0f, 1f)
    val ringArcColor = when {
        contextFillFraction >= 0.90f -> Color(0xFFF87171)
        contextFillFraction >= 0.75f -> Color(0xFFF59E0B)
        else -> Color(0xFFCBD5E1)
    }

    val isNpuLive = state.telemetry.backend.contains("dsp", ignoreCase = true) ||
        state.telemetry.backend.contains("hexagon", ignoreCase = true)
    val shortModeLabel = when {
        state.endpointMode == EndpointMode.DEMO_REPLAY -> "Demo"
        state.endpointMode == EndpointMode.CUSTOM_URL -> "HTTPS"
        isNpuLive || (!state.telemetry.running && state.socProfile.targetArch != null) -> "NPU"
        else -> "CPU"
    }
    val runtimeDetailLabel = when {
        state.endpointMode == EndpointMode.DEMO_REPLAY -> "Preview Demo (Offline)"
        state.endpointMode == EndpointMode.CUSTOM_URL -> "Custom HTTPS Endpoint"
        isNpuLive -> "Hexagon ${state.socProfile.targetArch ?: "v81"} NPU"
        state.socProfile.targetArch != null -> "Hexagon ${state.socProfile.targetArch} NPU (Standby)"
        else -> "ARM64 CPU Fallback"
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
    ) {
        if (state.visionFreedNotice && !state.telemetry.visionLoaded) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.padding(bottom = 6.dp),
            ) {
                Text(
                    text = "Vision unloaded · RAM freed",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }

        Surface(
            color = Color(0xFF121418),
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(1.dp, Color(0xFF2A2E38)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                // Attached photo / 4-frame video thumbnails neatly inside top of card
                if (state.pendingAttachments.isNotEmpty()) {
                    AttachmentThumbnailStrip(
                        attachments = state.pendingAttachments,
                        onRemove = onRemoveAttachment,
                    )
                    Spacer(Modifier.height(6.dp))
                }

                // Top Row: Full-width borderless input
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (state.composerText.isEmpty()) {
                        Text(
                            text = "Ask Qwen4 anything…",
                            color = Color(0xFF8B92A0),
                            fontSize = 16.sp,
                            lineHeight = 22.sp,
                        )
                    }
                    BasicTextField(
                        value = state.composerText,
                        onValueChange = onTextChange,
                        textStyle = TextStyle(
                            color = Color(0xFFF3F4F6),
                            fontSize = 16.sp,
                            lineHeight = 22.sp,
                        ),
                        cursorBrush = SolidColor(Color(0xFFF3F4F6)),
                        maxLines = 5,
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester),
                    )
                }

                // Bottom Action Row inside the same rounded card
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Left: '+' attachment & vision menu
                    Box {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .clickable { showAttachMenu = true },
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Attach media or configure vision",
                                tint = Color(0xFFC9D1D9),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = showAttachMenu,
                            onDismissRequest = { showAttachMenu = false },
                            containerColor = Color(0xFF1A1D24),
                        ) {
                            DropdownMenuItem(
                                text = { Text("Photo from Gallery", color = Color(0xFFF3F4F6), fontSize = 14.sp) },
                                leadingIcon = {
                                    Icon(Icons.Default.Image, contentDescription = null, tint = Color(0xFFC9D1D9), modifier = Modifier.size(18.dp))
                                },
                                onClick = {
                                    showAttachMenu = false
                                    onPickGallery()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Take Photo", color = Color(0xFFF3F4F6), fontSize = 14.sp) },
                                leadingIcon = {
                                    Icon(Icons.Default.CameraAlt, contentDescription = null, tint = Color(0xFFC9D1D9), modifier = Modifier.size(18.dp))
                                },
                                onClick = {
                                    showAttachMenu = false
                                    onTakePhoto()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Attach Video (4 frames)", color = Color(0xFFF3F4F6), fontSize = 14.sp) },
                                leadingIcon = {
                                    Icon(Icons.Default.Videocam, contentDescription = null, tint = Color(0xFFC9D1D9), modifier = Modifier.size(18.dp))
                                },
                                onClick = {
                                    showAttachMenu = false
                                    onPickVideo()
                                },
                            )
                            HorizontalDivider(color = Color(0xFF2A2E38))
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = "Vision Budget: ${state.visionPreset.shortLabel}",
                                        color = Color(0xFF38BDF8),
                                        fontSize = 13.sp,
                                    )
                                },
                                leadingIcon = {
                                    Icon(Icons.Default.Visibility, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(18.dp))
                                },
                                onClick = {
                                    showAttachMenu = false
                                    onCycleVisionPreset()
                                },
                            )
                        }
                    }

                    Spacer(Modifier.width(2.dp))

                    // Left: Two-tone 'Qwen4' + Thinking Mode, Swift Overlay & Verifiable RSI dropdown
                    Box {
                        val pairedLocal = remember(state.localFiles, state.selectedModelFile) {
                            ModelRepository.resolvePairedLocalArtifacts(state.localFiles, state.selectedModelFile)
                        }
                        val swiftOverlayReady = remember(pairedLocal) {
                            pairedLocal.overlay?.file?.let { ModelRepository.isOverlayReady(it) } == true
                        }
                        val matchingOverlayArtifact = remember(state.catalog, pairedLocal, state.selectedModelFile) {
                            ModelCatalog.resolveOverlayForTrunk(
                                trunkFilename = pairedLocal.trunk?.file?.name ?: state.selectedModelFile,
                                catalog = state.catalog,
                            )
                        }
                        val overlayDownload = matchingOverlayArtifact?.let { state.downloads[it.filename] }
                        val modeSubtitle = if (state.rsiPreset != RsiPreset.OFF) {
                            "${state.thinkingMode.label} · RSI"
                        } else {
                            state.thinkingMode.label
                        }
                        val thinkDesc = "Qwen4 $modeSubtitle (${state.thinkingMode.budgetTokens} token budget)"
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showThinkMenu = true }
                                .semantics { contentDescription = thinkDesc }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        ) {
                            Text(
                                text = "Qwen4",
                                color = Color(0xFFE5E7EB),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                text = modeSubtitle,
                                color = Color(0xFF8B92A0),
                                fontSize = 13.sp,
                                maxLines = 1,
                                softWrap = false,
                            )
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = null,
                                tint = Color(0xFF8B92A0),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = showThinkMenu,
                            onDismissRequest = { showThinkMenu = false },
                            containerColor = Color(0xFF1A1D24),
                        ) {
                            ThinkingMode.entries.forEach { mode ->
                                val itemLabel = when (mode) {
                                    ThinkingMode.FAST -> "Fast · Instant"
                                    ThinkingMode.THINK -> "Think · 1536 tok"
                                    ThinkingMode.DEEP -> "Deep · 4096 tok"
                                }
                                DropdownMenuItem(
                                    text = { Text(itemLabel, color = Color(0xFFF3F4F6), fontSize = 14.sp) },
                                    trailingIcon = if (state.thinkingMode == mode) {
                                        {
                                            Icon(
                                                Icons.Default.Check,
                                                contentDescription = "Selected",
                                                tint = Color(0xFF38BDF8),
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onClick = {
                                        showThinkMenu = false
                                        onSelectThinkingMode(mode)
                                    },
                                )
                            }
                            HorizontalDivider(color = Color(0xFF2A2E38))
                            if (swiftOverlayReady) {
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = "Swift Reasoning (+0 B RAM)",
                                                color = Color(0xFFF3F4F6),
                                                fontSize = 13.5.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Text(
                                                text = if (state.swiftOverlayEnabled) {
                                                    "Active · shorter <think> chains"
                                                } else {
                                                    "Installed · tap to enable .q4sc"
                                                },
                                                color = Color(0xFF8B92A0),
                                                fontSize = 11.sp,
                                            )
                                        }
                                    },
                                    trailingIcon = if (state.swiftOverlayEnabled) {
                                        {
                                            Icon(
                                                Icons.Default.Check,
                                                contentDescription = "Swift enabled",
                                                tint = Color(0xFF34D399),
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onClick = {
                                        showThinkMenu = false
                                        onToggleSwiftOverlay(!state.swiftOverlayEnabled)
                                    },
                                )
                            } else if (overlayDownload != null && (overlayDownload.state == "RUNNING" || overlayDownload.state == "ENQUEUED")) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = "Swift Overlay · ${overlayDownload.percent}%",
                                            color = Color(0xFF38BDF8),
                                            fontSize = 13.sp,
                                        )
                                    },
                                    onClick = { showThinkMenu = false },
                                )
                            } else {
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = "Download Swift Overlay (+0 B RAM)",
                                                color = Color(0xFF38BDF8),
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Text(
                                                text = "Optional 1.01 GiB .q4sc · faster reasoning",
                                                color = Color(0xFF8B92A0),
                                                fontSize = 11.sp,
                                            )
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.CloudDownload,
                                            contentDescription = null,
                                            tint = Color(0xFF38BDF8),
                                            modifier = Modifier.size(17.dp),
                                        )
                                    },
                                    onClick = {
                                        showThinkMenu = false
                                        onDownloadSwiftOverlay()
                                    },
                                )
                            }
                            HorizontalDivider(color = Color(0xFF2A2E38))
                            RsiPreset.entries.forEach { preset ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = preset.menuTitle,
                                                color = Color(0xFFF3F4F6),
                                                fontSize = 13.5.sp,
                                            )
                                            Text(
                                                text = preset.menuSubtitle,
                                                color = Color(0xFF8B92A0),
                                                fontSize = 11.sp,
                                            )
                                        }
                                    },
                                    trailingIcon = if (state.rsiPreset == preset) {
                                        {
                                            Icon(
                                                Icons.Default.Check,
                                                contentDescription = "Selected RSI preset",
                                                tint = Color(0xFF34D399),
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                    onClick = {
                                        showThinkMenu = false
                                        onSelectRsiPreset(preset)
                                    },
                                )
                            }
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    // Right side: Compact mode pill, static context ring, voice mic, white circular action button
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        // Compact Mode Pill ("NPU" / "CPU" / "Demo" / "HTTPS")
                        Box {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { showModeMenu = true }
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Bolt,
                                    contentDescription = null,
                                    tint = Color(0xFFC9D1D9),
                                    modifier = Modifier.size(14.dp),
                                )
                                Spacer(Modifier.width(2.dp))
                                Text(
                                    text = shortModeLabel,
                                    color = Color(0xFFC9D1D9),
                                    fontSize = 12.5.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = Color(0xFF8B92A0),
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            DropdownMenu(
                                expanded = showModeMenu,
                                onDismissRequest = { showModeMenu = false },
                                containerColor = Color(0xFF1A1D24),
                            ) {
                                DropdownMenuItem(
                                    text = { Text(runtimeDetailLabel, color = Color(0xFF34D399), fontSize = 13.sp, fontWeight = FontWeight.Medium) },
                                    onClick = { showModeMenu = false },
                                )
                                DropdownMenuItem(
                                    text = { Text("Vision: ${state.visionPreset.label} (tap to cycle)", color = Color(0xFFF3F4F6), fontSize = 13.sp) },
                                    onClick = {
                                        showModeMenu = false
                                        onCycleVisionPreset()
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Loop Guard: O(1) Active", color = Color(0xFF8B92A0), fontSize = 12.sp) },
                                    onClick = { showModeMenu = false },
                                )
                            }
                        }

                        // Interactive Static 18.dp Context Usage Ring -> opens 8K / 32K / 128K / 256K / 1M menu (ZERO animation)
                        Box {
                            val ctxUsedStr = ContextMeter.formatCompact(state.contextUsedTokens)
                            val ctxMaxStr = ContextMeter.formatCompact(state.contextMaxTokens)
                            val ctxRingDesc = "Context $ctxUsedStr of $ctxMaxStr tokens — tap to change window"
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .clickable { showContextMenu = true }
                                    .semantics { contentDescription = ctxRingDesc },
                            ) {
                                Canvas(modifier = Modifier.size(18.dp)) {
                                    val strokePx = 2.dp.toPx()
                                    val strokeStyle = Stroke(width = strokePx, cap = StrokeCap.Round)
                                    drawCircle(
                                        color = Color(0xFF2F3542),
                                        style = strokeStyle,
                                    )
                                    val sweep = (contextFillFraction * 360f).coerceAtLeast(if (state.contextUsedTokens > 0) 12f else 0f)
                                    if (sweep > 0f) {
                                        drawArc(
                                            color = ringArcColor,
                                            startAngle = -90f,
                                            sweepAngle = sweep,
                                            useCenter = false,
                                            style = strokeStyle,
                                        )
                                    }
                                }
                            }
                            DropdownMenu(
                                expanded = showContextMenu,
                                onDismissRequest = { showContextMenu = false },
                                containerColor = Color(0xFF1A1D24),
                            ) {
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = "Ctx $ctxUsedStr / $ctxMaxStr",
                                                color = Color(0xFFF3F4F6),
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Text(
                                                text = "16K hot RAM (~138 MiB) + lazy 4K UFS spill above 16K",
                                                color = Color(0xFF8B92A0),
                                                fontSize = 11.sp,
                                            )
                                        }
                                    },
                                    onClick = { showContextMenu = false },
                                )
                                HorizontalDivider(color = Color(0xFF2A2E38))
                                ContextPreset.entries.forEach { preset ->
                                    val selected = state.contextMaxTokens == preset.tokens
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = preset.menuLabel,
                                                color = Color(0xFFF3F4F6),
                                                fontSize = 14.sp,
                                            )
                                        },
                                        trailingIcon = if (selected) {
                                            {
                                                Icon(
                                                    Icons.Default.Check,
                                                    contentDescription = "Active context window",
                                                    tint = Color(0xFF34D399),
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        } else {
                                            null
                                        },
                                        onClick = {
                                            onSelectMaxContext(preset.tokens)
                                            if (!state.telemetry.running) {
                                                showContextMenu = false
                                            }
                                        },
                                    )
                                }
                                if (state.telemetry.running) {
                                    HorizontalDivider(color = Color(0xFF2A2E38))
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                text = "Apply & Restart Engine",
                                                color = Color(0xFF38BDF8),
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.Medium,
                                            )
                                        },
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.Refresh,
                                                contentDescription = null,
                                                tint = Color(0xFF38BDF8),
                                                modifier = Modifier.size(17.dp),
                                            )
                                        },
                                        onClick = {
                                            showContextMenu = false
                                            onApplyMaxContextRestart()
                                        },
                                    )
                                }
                            }
                        }

                        // Voice Mic Icon (zero RECORD_AUDIO permission via RecognizerIntent)
                        if (voiceAvailable && !state.isGenerating) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .clickable { onVoiceInput() },
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Mic,
                                    contentDescription = "Voice input",
                                    tint = Color(0xFFC9D1D9),
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }

                        // High-Contrast 34.dp White Circular Action Button (Stop / Send / GraphicEq)
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFF3F4F6))
                                .clickable {
                                    when {
                                        state.isGenerating -> onAbort()
                                        hasInput -> onSend()
                                        voiceAvailable -> onVoiceInput()
                                        else -> runCatching { focusRequester.requestFocus() }
                                    }
                                },
                        ) {
                            when {
                                state.isGenerating -> Icon(
                                    imageVector = Icons.Default.Stop,
                                    contentDescription = "Stop generating",
                                    tint = Color(0xFF0B0D11),
                                    modifier = Modifier.size(18.dp),
                                )
                                hasInput -> Icon(
                                    imageVector = Icons.Default.ArrowUpward,
                                    contentDescription = "Send",
                                    tint = Color(0xFF0B0D11),
                                    modifier = Modifier.size(19.dp),
                                )
                                else -> Icon(
                                    imageVector = Icons.Default.GraphicEq,
                                    contentDescription = "Voice chat",
                                    tint = Color(0xFF0B0D11),
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatHistoryDrawerSheet(
    state: HarmonyUiState,
    onNewChat: () -> Unit,
    onSelectConversation: (String) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onSearchChange: (String) -> Unit,
    onExportMarkdown: () -> Unit,
) {
    val grouped = remember(state.conversations) {
        ChatHistoryStore.groupByDateBucket(state.conversations)
    }
    ModalDrawerSheet(
        drawerContainerColor = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Local Chats",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onExportMarkdown) {
                    Icon(Icons.Default.IosShare, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Export .md", fontSize = 12.sp)
                }
            }
            Button(
                onClick = onNewChat,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.AddComment, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("New Chat")
            }
            OutlinedTextField(
                value = state.historySearchQuery,
                onValueChange = onSearchChange,
                placeholder = { Text("Search chats…", fontSize = 13.sp) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            if (grouped.isEmpty()) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No saved conversations yet.\nAll chats stay 100% private on-device.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    grouped.forEach { (bucket, convs) ->
                        item(key = "hdr_$bucket") {
                            Text(
                                text = bucket,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(top = 6.dp, bottom = 2.dp),
                            )
                        }
                        itemsIndexed(convs, key = { _, c -> c.id }) { _, conv ->
                            val isActive = conv.id == state.activeConversationId
                            Surface(
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    Color.Transparent
                                },
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectConversation(conv.id) },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        text = conv.title,
                                        style = MaterialTheme.typography.bodySmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    IconButton(
                                        onClick = { onDeleteConversation(conv.id) },
                                        modifier = Modifier.size(28.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.DeleteOutline,
                                            contentDescription = "Delete chat",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ColdStartStatusBanner(banner: String) {
    val stageNum = remember(banner) {
        when {
            banner.startsWith("1/4") -> 1
            banner.startsWith("2/4") -> 2
            banner.startsWith("3/4") -> 3
            banner.startsWith("4/4") -> 4
            else -> 0
        }
    }
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Text(
                text = banner,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (stageNum in 1..4) {
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    for (step in 1..4) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(3.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(
                                    if (step <= stageNum) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.outline,
                                ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentThumbnailStrip(
    attachments: List<MediaAttachment>,
    onRemove: (Int) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        attachments.forEachIndexed { idx, att ->
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(10.dp)),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    att.dataUris.take(4).forEach { uri ->
                        val bmp = remember(uri) { MediaEncoder.decodeDataUriThumbnail(uri) }
                        if (bmp != null) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = att.label,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(RoundedCornerShape(6.dp)),
                            )
                        }
                    }
                    Text(
                        text = att.label,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                    IconButton(
                        onClick = { onRemove(idx) },
                        modifier = Modifier.size(22.dp),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Remove attachment", modifier = Modifier.size(14.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun TelemetryHeaderBar(
    state: HarmonyUiState,
    onOpenHistory: () -> Unit,
    onToggleEngine: () -> Unit,
    onNewChat: () -> Unit,
) {
    val tel = state.telemetry
    val isNpu = tel.backend.contains("dsp", ignoreCase = true) || tel.backend.contains("hexagon", ignoreCase = true)
    val badgeColor = when {
        state.endpointMode == EndpointMode.DEMO_REPLAY -> MaterialTheme.colorScheme.tertiary
        !tel.running -> MaterialTheme.colorScheme.outline
        isNpu -> Color(0xFF34D399)
        else -> Color(0xFF38BDF8)
    }
    val backendLabel = when {
        state.endpointMode == EndpointMode.DEMO_REPLAY -> "Preview"
        state.endpointMode == EndpointMode.CUSTOM_URL -> "HTTPS"
        !tel.running -> "Stopped"
        isNpu -> "NPU"
        else -> "CPU"
    }
    val tpsStr = if (tel.lastWriteTps > 0.05) String.format("%.1f t/s", tel.lastWriteTps) else "-- t/s"
    val ttftStr = state.lastTtftMs?.let { "${it}ms" } ?: "--"
    val memGb = (if (tel.memAvailMb > 0.0) tel.memAvailMb else state.memAvailMb.toDouble()) / 1024.0
    val ctxStr = "${ContextMeter.formatCompact(state.contextUsedTokens)} / ${ContextMeter.formatCompact(state.contextMaxTokens)}"
    val specBadge = tel.formatSpecTelemetryCompact().let { if (it.isNotEmpty()) " • $it" else "" }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(14.dp)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onOpenHistory, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.Menu, contentDescription = "Chat history")
            }
            Box(
                modifier = Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(badgeColor),
            )
            Spacer(Modifier.width(7.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "$backendLabel • $tpsStr • TTFT $ttftStr",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = String.format("Ctx %s • %.1f GiB free • :%d%s", ctxStr, memGb, state.port, specBadge),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (state.showContextWarning) Color(0xFFFBBF24) else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onToggleEngine, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = if (tel.running) Icons.Default.Stop else Icons.Default.PlayArrow,
                    contentDescription = if (tel.running) "Stop engine" else "Start engine",
                    tint = if (tel.running) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                )
            }
            IconButton(onClick = onNewChat, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.AddComment, contentDescription = "New chat")
            }
        }
    }
}

@Composable
private fun ChatMessageCard(
    msg: ChatMessage,
    isStreaming: Boolean,
    isGeneratingAny: Boolean,
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit,
    onEditUser: () -> Unit,
    onShare: (String) -> Unit,
    onFlag: () -> Unit,
) {
    val isUser = msg.role == "user"
    // Auto-expand while actively thinking, then auto-collapse on first answer token unless user toggled manually
    var userPinnedReasoning by remember(msg.id) { mutableStateOf<Boolean?>(null) }
    val showReasoning = userPinnedReasoning ?: (isStreaming && !msg.hasAnswerStarted && msg.reasoning.isNotBlank())
    var showTools by remember(msg.id) { mutableStateOf(true) }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isUser) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = if (isUser) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else MaterialTheme.colorScheme.outlineVariant,
                shape = RoundedCornerShape(16.dp),
            ),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (isUser) "You" else "Qwen4",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (isUser) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
                Spacer(Modifier.weight(1f))
                if (!isUser && msg.tokPerSec != null) {
                    Text(
                        text = String.format("%.1f tok/s", msg.tokPerSec),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            val attLabels = msg.attachmentLabels.ifEmpty { msg.attachments.map { it.label } }
            if (attLabels.isNotEmpty()) {
                Text(
                    text = attLabels.joinToString(" • ") { "[$it]" },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }

            // Live collapsible Thinking… (3.2s) -> auto-collapses into Thought for 3.2s ▾ on first answer token
            if (msg.reasoning.isNotBlank() && !msg.redacted) {
                val secs = String.format("%.1fs", (msg.thinkingMs / 1000.0).coerceAtLeast(0.1))
                val stillThinking = isStreaming && !msg.hasAnswerStarted
                Spacer(Modifier.height(6.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { userPinnedReasoning = !showReasoning },
                ) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Psychology,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = if (stillThinking) "Thinking… ($secs)" else "Thought for $secs",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.weight(1f),
                            )
                            if (stillThinking) {
                                SlowBlinkCursorDot(modifier = Modifier.padding(end = 6.dp))
                            }
                            Icon(
                                if (showReasoning) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        if (showReasoning) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = msg.reasoning,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            // Collapsible tool_calls work block with safe malformed-JSON fallback
            if (msg.toolCalls.isNotEmpty() && !msg.redacted) {
                Spacer(Modifier.height(6.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showTools = !showTools },
                ) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Tool Calls (${msg.toolCalls.size})",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                if (showTools) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        if (showTools) {
                            msg.toolCalls.forEach { tc ->
                                val formatted = remember(tc.arguments) { ToolCallFormatter.formatSafe(tc.arguments) }
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = if (formatted.isValidJson) tc.name else "${tc.name} (raw view)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                                Text(
                                    text = formatted.text,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))
            if (msg.redacted) {
                Text(
                    text = "[Output flagged & hidden locally: ${msg.flagCategory}]",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (msg.content.isBlank() && isStreaming && msg.reasoning.isBlank()) {
                SlowBlinkCursorDot()
            } else if (msg.content.isNotBlank()) {
                MarkdownMessageBody(
                    text = msg.content,
                    isStreaming = isStreaming,
                    onCopyCode = onCopy,
                )
            }

            // Compact message action row (Copy / Regenerate / Edit & Resend / Share / Flag Output)
            if (!isStreaming && !msg.redacted && (msg.content.isNotBlank() || !isUser)) {
                Spacer(Modifier.height(6.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (msg.content.isNotBlank()) {
                        IconButton(onClick = { onCopy(msg.content) }, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "Copy", modifier = Modifier.size(15.dp))
                        }
                    }
                    if (isUser && !isGeneratingAny) {
                        IconButton(onClick = onEditUser, modifier = Modifier.size(28.dp)) {
                            Icon(Icons.Default.Edit, contentDescription = "Edit & Resend", modifier = Modifier.size(15.dp))
                        }
                    }
                    if (!isUser) {
                        if (!isGeneratingAny) {
                            IconButton(onClick = onRegenerate, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.Refresh, contentDescription = "Regenerate", modifier = Modifier.size(15.dp))
                            }
                        }
                        if (msg.content.isNotBlank()) {
                            IconButton(onClick = { onShare(msg.content) }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.Share, contentDescription = "Share", modifier = Modifier.size(15.dp))
                            }
                        }
                        IconButton(onClick = onFlag, modifier = Modifier.size(28.dp)) {
                            Icon(
                                Icons.Default.Flag,
                                contentDescription = "Report / Flag output",
                                tint = if (msg.flagged) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EditPromptDialog(
    initialText: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var draft by remember(initialText) { mutableStateOf(initialText) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit & Resend") },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                maxLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(draft) },
                enabled = draft.isNotBlank(),
            ) {
                Text("Resend")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun FlagOutputDialog(
    onDismiss: () -> Unit,
    onSubmit: (category: String, note: String, redactLocally: Boolean) -> Unit,
) {
    var selectedCategory by remember { mutableStateOf(FlagReportStore.CATEGORIES.first()) }
    var note by remember { mutableStateOf("") }
    var redactLocally by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Report / Flag AI Output") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Flags are recorded privately on-device with zero silent uploads.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                FlagReportStore.CATEGORIES.forEach { cat ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedCategory = cat },
                    ) {
                        RadioButton(
                            selected = selectedCategory == cat,
                            onClick = { selectedCategory = cat },
                        )
                        Text(cat, style = MaterialTheme.typography.bodySmall)
                    }
                }
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("Optional note") },
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { redactLocally = !redactLocally },
                ) {
                    Checkbox(checked = redactLocally, onCheckedChange = { redactLocally = it })
                    Text("Hide & redact this response locally", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(selectedCategory, note, redactLocally) }) {
                Text("Save Flag")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun WelcomeOnboardingCard(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showCustomize by remember { mutableStateOf(false) }
    var showCellularConfirm by remember { mutableStateOf(false) }
    var pendingDownloadAfterCellular by remember { mutableStateOf(false) }
    val bundle = remember(
        state.catalog,
        state.onboardingEngram,
        state.onboardingIncludeDflash2,
        state.onboardingIncludeVision,
    ) {
        ModelCatalog.resolveOnboardingBundle(
            catalog = state.catalog,
            engramChoice = state.onboardingEngram,
            includeDflash2 = state.onboardingIncludeDflash2,
            includeVision = state.onboardingIncludeVision,
        )
    }
    val installedByName = remember(state.localFiles) {
        state.localFiles.filter { !it.isPartial }.associateBy { it.file.name }
    }
    val requiredBytes = bundle.filter { it.filename !in installedByName }.sumOf { it.sizeBytes }
    val freeBytes = state.storageSummary.freeBytes
    val enoughSpace = state.storageSummary.hasRoomFor(requiredBytes)

    val activeDownloads = state.downloads.values.filter { it.state == "RUNNING" || it.state == "ENQUEUED" }
    val isDownloading = activeDownloads.isNotEmpty()
    val totalBundleBytes = bundle.sumOf { it.sizeBytes }.coerceAtLeast(1L)
    val doneBundleBytes = bundle.sumOf { art ->
        val inst = installedByName[art.filename]
        val dl = state.downloads[art.filename]
        when {
            inst != null -> art.sizeBytes
            dl != null -> dl.bytesDone
            else -> 0L
        }
    }
    val aggFraction = (doneBundleBytes.toDouble() / totalBundleBytes.toDouble()).toFloat().coerceIn(0f, 1f)
    val aggSpeedBps = activeDownloads.sumOf { it.speedBps }
    val maxActiveStreams = activeDownloads.maxOfOrNull { it.activeStreams } ?: 0
    val maxLimitStreams = activeDownloads.maxOfOrNull { it.maxStreams } ?: 8
    val aggEtaSec = if (aggSpeedBps > 0L && totalBundleBytes > doneBundleBytes) {
        (totalBundleBytes - doneBundleBytes) / aggSpeedBps
    } else {
        -1L
    }

    Column(
        modifier = modifier.padding(vertical = 8.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Welcome to Harmony",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "Run Qwen4-35B-A3B 100% offline on-device with anonymous 8-stream parallel downloads from ${ModelCatalog.HF_REPO_ID}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Device NPU: ${state.socProfile.badgeLabel}",
                            style = MaterialTheme.typography.labelMedium,
                            color = socTierColor(state.socProfile.tier),
                            fontWeight = FontWeight.SemiBold,
                        )
                        val freeGb = freeBytes / (1024.0 * 1024.0 * 1024.0)
                        val reqGb = requiredBytes / (1024.0 * 1024.0 * 1024.0)
                        val physGb = state.memTotalMb / 1024.0
                        if (state.memTotalMb > 0L) {
                            Text(
                                text = String.format(
                                    "Physical DRAM: %.1f GiB (Swap %d GiB excluded from NPU DMA)",
                                    physGb,
                                    state.swapTotalMb / 1024L,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = String.format(
                                "Storage Check: %.1f GB free • %.1f GB required (+2 GB floor)",
                                freeGb,
                                reqGb,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (enoughSpace) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                        state.fastRpcProbe?.let { p ->
                            Text(
                                text = p.humanDiagnosis,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (p.ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                            )
                        }
                        OutlinedButton(
                            onClick = { vm.runFastRpcSelfTest() },
                            enabled = !state.isProbingNpu,
                        ) {
                            Text(if (state.isProbingNpu) "Probing Hexagon NPU…" else "Run 1s NPU Compatibility Check")
                        }
                    }
                }

                // Wi-Fi Only toggle with explicit metered-cellular confirmation
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Download on Wi-Fi only", style = MaterialTheme.typography.bodySmall)
                        Text(
                            "Recommended for multi-GB model packs",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.wifiOnlyDownloads,
                        onCheckedChange = { checked ->
                            if (!checked) {
                                pendingDownloadAfterCellular = false
                                showCellularConfirm = true
                            } else {
                                vm.setWifiOnlyDownloads(true)
                            }
                        },
                    )
                }

                // 1-tap Engram Quality vs Download Size selector (Compact ~21 GB default vs Max Intelligence ~32 GB)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(EngramChoice.Q4_FAST, EngramChoice.I8_MAX).forEach { choice ->
                            FilterChip(
                                selected = state.onboardingEngram == choice,
                                onClick = { vm.setOnboardingOptions(engram = choice) },
                                label = {
                                    Text(
                                        text = choice.chipLabel,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                },
                            )
                        }
                    }
                    Text(
                        text = state.onboardingEngram.subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // Expandable Customize Bundle section (Q4 10.57 GB vs INT8 21.14 GB Engram + Vision/DFlash2)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showCustomize = !showCustomize }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Customize Bundle (${bundle.size} files)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        if (showCustomize) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                    )
                }

                if (showCustomize) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        EngramChoice.entries.forEach { choice ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { vm.setOnboardingOptions(engram = choice) },
                            ) {
                                RadioButton(
                                    selected = state.onboardingEngram == choice,
                                    onClick = { vm.setOnboardingOptions(engram = choice) },
                                )
                                Column {
                                    Text(choice.label, style = MaterialTheme.typography.bodySmall)
                                    Text(
                                        choice.subtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable {
                                vm.setOnboardingOptions(includeDflash2 = !state.onboardingIncludeDflash2)
                            },
                        ) {
                            Checkbox(
                                checked = state.onboardingIncludeDflash2,
                                onCheckedChange = { vm.setOnboardingOptions(includeDflash2 = it) },
                            )
                            Text("Include DFlash2 Speculative Drafter (~263 MiB)", style = MaterialTheme.typography.bodySmall)
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.clickable {
                                vm.setOnboardingOptions(includeVision = !state.onboardingIncludeVision)
                            },
                        ) {
                            Checkbox(
                                checked = state.onboardingIncludeVision,
                                onCheckedChange = { vm.setOnboardingOptions(includeVision = it) },
                            )
                            Text("Include 27L Vision Encoder for images/video (~430 MiB)", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }

                if (isDownloading) {
                    LinearProgressIndicator(
                        progress = { aggFraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val speedMb = aggSpeedBps / (1024.0 * 1024.0)
                    val etaTxt = formatEta(aggEtaSec)
                    Text(
                        text = String.format(
                            "%.1f%% • %.1f MB/s • %d/%d streams • ETA %s",
                            aggFraction * 100f,
                            speedMb,
                            maxActiveStreams,
                            maxLimitStreams,
                            etaTxt,
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    OutlinedButton(
                        onClick = { vm.pauseOnboardingDownloads() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Pause, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Pause Download (Saves 32 MiB Chunks)")
                    }
                } else {
                    Button(
                        onClick = {
                            onRequestNotifications()
                            if (!state.wifiOnlyDownloads && vm.isActiveNetworkMetered()) {
                                pendingDownloadAfterCellular = true
                                showCellularConfirm = true
                            } else {
                                vm.startOneTapOnboardingDownload()
                            }
                        },
                        enabled = enoughSpace,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Download Qwen4 & Start Chatting")
                    }
                    OutlinedButton(
                        onClick = { vm.enterPreviewDemoMode() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Try Interactive Preview (No Download)")
                    }
                }
            }
        }
    }

    if (showCellularConfirm) {
        val reqGb = requiredBytes / (1024.0 * 1024.0 * 1024.0)
        AlertDialog(
            onDismissRequest = { showCellularConfirm = false },
            title = { Text("Download on Mobile Data?") },
            text = {
                Text(
                    String.format(
                        "This bundle requires approximately %.1f GB. Downloading over cellular data may incur carrier charges. Continue?",
                        reqGb,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showCellularConfirm = false
                    vm.setWifiOnlyDownloads(false)
                    if (pendingDownloadAfterCellular) {
                        vm.startOneTapOnboardingDownload()
                    }
                }) {
                    Text("Allow Mobile Data")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCellularConfirm = false }) {
                    Text("Keep Wi-Fi Only")
                }
            },
        )
    }
}

private fun formatEta(seconds: Long): String {
    if (seconds < 0L) return "calculating…"
    val mins = seconds / 60L
    val remSec = seconds % 60L
    return if (mins >= 60L) {
        String.format("%dh %02dm", mins / 60L, mins % 60L)
    } else if (mins > 0L) {
        String.format("%dm %02ds", mins, remSec)
    } else {
        "${remSec}s"
    }
}
