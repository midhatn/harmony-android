// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.speech.RecognizerIntent
import android.view.HapticFeedbackConstants
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.AltRoute
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Lightbulb
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AgentStepStatus
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.FollowUpSuggester
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.SlashCommand
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.ToolCallFormatter
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
    onOpenModels: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val listState = rememberLazyListState()
    val composerFocusRequester = remember { FocusRequester() }

    var flaggingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var editingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var renamingConversation by remember { mutableStateOf<ConversationSummary?>(null) }
    var lightboxMediaRef by remember { mutableStateOf<String?>(null) }
    var activeArtifact by remember { mutableStateOf<WebArtifact?>(null) }
    var previewSource by remember { mutableStateOf<WebSource?>(null) }
    var showCompactedSummaryDialog by remember { mutableStateOf(false) }
    var showLiveVoice by remember { mutableStateOf(false) }
    var showAnswerStyleSheet by remember { mutableStateOf(false) }
    var showAttachSheet by remember { mutableStateOf(false) }
    var pendingCameraFile by remember { mutableStateOf<File?>(null) }
    var stickToBottom by remember { mutableStateOf(true) }
    var prevGenerating by remember { mutableStateOf(false) }

    // Auto-dismiss delete Undo banner cleanly after 6 seconds and prune unreferenced disk media
    LaunchedEffect(state.pendingUndoDeleteTitle) {
        if (state.pendingUndoDeleteTitle != null) {
            delay(6_000L)
            vm.dismissUndoDelete()
        }
    }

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

    // Full-resolution zero-CAMERA-permission capture via FileProvider -> cacheDir/camera_captures/
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { captured ->
        val file = pendingCameraFile
        pendingCameraFile = null
        if (captured && file != null) {
            vm.attachCameraFile(file)
        } else if (file != null) {
            runCatching { file.delete() }
        }
    }

    val launchFullResCamera: () -> Unit = {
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

    // Native on-device speech-to-text via RecognizerIntent (ZERO RECORD_AUDIO manifest permission!)
    val voiceIntent = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak to Harmony")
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

    // Trigger full-res Camera or Photo Picker when launched via "Photo Q&A" App Shortcut
    LaunchedEffect(state.pendingPhotoQaShortcut) {
        if (state.pendingPhotoQaShortcut) {
            vm.consumePendingPhotoQaShortcut()
            launchFullResCamera()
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

    val hasTrunk = remember(state.localFiles, state.activeCustomProfileId, state.customProfiles) {
        val hasCustom = state.activeCustomProfileId.isNotBlank() &&
            state.customProfiles.any { it.id == state.activeCustomProfileId && File(it.trunkPath).isFile }
        hasCustom || state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
    }
    val pairedLocal = remember(state.localFiles, state.selectedModelFile) {
        ModelRepository.resolvePairedLocalArtifacts(state.localFiles, state.selectedModelFile)
    }
    val overlayReady = remember(pairedLocal) {
        pairedLocal.overlay?.file?.let { ModelRepository.isOverlayReady(it) } == true
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ChatHistoryDrawerSheet(
                state = state,
                modelsReady = hasTrunk,
                onNewChat = {
                    vm.newChat()
                    scope.launch { drawerState.close() }
                },
                onSelectConversation = { id ->
                    vm.selectConversation(id)
                    scope.launch { drawerState.close() }
                },
                onTogglePin = { id -> vm.togglePinConversation(id) },
                onRenameConversation = { conv -> renamingConversation = conv },
                onDeleteConversation = { id -> vm.deleteConversation(id) },
                onUndoDelete = { vm.undoDeleteConversation() },
                onDismissUndoDelete = { vm.dismissUndoDelete() },
                onSearchChange = { vm.setHistorySearchQuery(it) },
                onOpenModels = {
                    scope.launch { drawerState.close() }
                    onOpenModels()
                },
                onOpenSettings = {
                    scope.launch { drawerState.close() }
                    onOpenSettings()
                },
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .padding(horizontal = 14.dp, vertical = 6.dp),
        ) {
            // Minimal 3-element top bar (Menu | Calm Model Pill | New Chat)
            MinimalChatTopBar(
                state = state,
                swiftActive = state.swiftOverlayEnabled && overlayReady,
                onOpenHistory = { scope.launch { drawerState.open() } },
                onOpenStyleSheet = { showAnswerStyleSheet = true },
                onNewChat = { vm.newChat() },
            )

            // Opt-in live performance HUD (STRICTLY hidden by default — toggle in Developer & Engine Settings)
            if (state.showPerformanceStats) {
                OptInPerformanceHudPill(state = state)
            }

            // Friendly context window reminder (>= 85%)
            if (state.showContextWarning) {
                Surface(
                    color = Color(0xFF231A09),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.35f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = "This chat is getting long",
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFFDE68A),
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { vm.compactConversationInPlace() },
                            enabled = !state.isCompacting && !state.isGenerating,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(if (state.isCompacting) "Compacting…" else "Compact Memory", fontSize = 12.sp)
                        }
                        TextButton(
                            onClick = { vm.newChat() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("New chat", fontSize = 12.sp)
                        }
                    }
                }
            }

            // Self-heal notice if previous session recovered from OS memory pressure
            if (state.selfHealBanner.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = state.selfHealBanner,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { vm.dismissSelfHealBanner() }) {
                            Text("Got it")
                        }
                    }
                }
            }

            // Gentle cold-start pill ONLY while actively warming up (never raw 1/4..4/4 spam!)
            val showWarmingPill = state.engineStatusBanner.isNotBlank() &&
                !(state.telemetry.running && state.engineStatusBanner.startsWith("4/4")) &&
                !state.engineStatusBanner.startsWith("Stopping")
            if (showWarmingPill) {
                GentleStatusPill(banner = state.engineStatusBanner)
            }

            // Main Canvas: Onboarding | Spacious Starter Grid | Editorial Conversation Feed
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
                        EmptyChatStarterView(
                            endpointMode = state.endpointMode,
                            onSnapAndAsk = { launchFullResCamera() },
                            onPickPhoto = {
                                imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            },
                            onPrefillPrompt = { prefix ->
                                vm.updateComposerText(prefix)
                                runCatching { composerFocusRequester.requestFocus() }
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 8.dp, bottom = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        if (state.hasEarlierMessages) {
                            item(key = "load_earlier_header", contentType = "pager") {
                                Box(
                                    modifier = Modifier.fillMaxWidth(),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(50),
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                        onClick = { vm.loadEarlierMessages() },
                                    ) {
                                        Text(
                                            text = "Load earlier messages",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                                        )
                                    }
                                }
                            }
                        }

                        itemsIndexed(
                            items = state.messages,
                            key = { _, m -> m.id },
                            contentType = { _, m -> m.role },
                        ) { idx, msg ->
                            val isLast = idx == state.messages.lastIndex
                            val isStreamingMsg = state.isGenerating && isLast && msg.role == "assistant"
                            val prevUserHadMedia = idx > 0 && state.messages[idx - 1].let { prev ->
                                prev.role == "user" && (prev.attachments.isNotEmpty() || prev.mediaRefs.isNotEmpty() || prev.attachmentLabels.isNotEmpty())
                            }
                            val showCompactedDividerAfter = state.compactedSummary.isNotBlank() &&
                                state.compactedUpToSeq >= 0 &&
                                msg.seq == state.compactedUpToSeq

                            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                ChatMessageCard(
                                    msg = msg,
                                    isStreaming = isStreamingMsg,
                                    isGeneratingAny = state.isGenerating,
                                    isLatestAssistant = isLast && msg.role == "assistant",
                                    prevUserHadMedia = prevUserHadMedia,
                                    isSpeaking = state.speakingMessageId == msg.id,
                                    showPerformanceStats = state.showPerformanceStats,
                                    onCopy = { text ->
                                        clipboard.setText(AnnotatedString(text))
                                        onToast("Copied to clipboard")
                                    },
                                    onRegenerate = { vm.regenerateFrom(msg.id) },
                                    onFork = {
                                        vm.forkConversationFrom(msg.id)
                                        onToast("Branched conversation")
                                    },
                                    onEditUser = { editingMessage = msg },
                                    onShare = { text -> sharePlainText("Harmony Reply", text) },
                                    onFlag = { flaggingMessage = msg },
                                    onToggleSpeak = { vm.toggleSpeakMessage(msg.id, msg.content) },
                                    onOpenPhoto = { ref -> lightboxMediaRef = ref },
                                    onPreviewArtifact = { art -> activeArtifact = art },
                                    onOpenSource = { src -> previewSource = src },
                                    onFollowUpClick = { prompt ->
                                        stickToBottom = true
                                        vm.sendMessageWithPrompt(prompt)
                                    },
                                )
                                if (showCompactedDividerAfter) {
                                    CompactedMemoryDividerPill(
                                        onClick = { showCompactedSummaryDialog = true },
                                    )
                                }
                            }
                        }
                    }

                    // Floating scroll-to-bottom pill when user scrolls up during long/streaming chats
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
                            shape = CircleShape,
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp),
                        ) {
                            Icon(Icons.Default.ArrowDownward, contentDescription = "Scroll to bottom")
                        }
                    }
                }
            }

            // Ultra-clean 4-icon flagship composer bar
            UnifiedComposerBar(
                state = state,
                focusRequester = composerFocusRequester,
                voiceAvailable = voiceAvailable,
                onTextChange = { vm.updateComposerText(it) },
                onOpenAttachSheet = { showAttachSheet = true },
                onTakePhoto = { launchFullResCamera() },
                onRemoveAttachment = { idx -> vm.removeAttachment(idx) },
                onOpenAttachment = { ref -> lightboxMediaRef = ref },
                onQuickPhotoPrompt = { prompt ->
                    stickToBottom = true
                    vm.sendMessageWithPrompt(prompt)
                },
                onVoiceInput = {
                    runCatching { voiceLauncher.launch(voiceIntent) }
                        .onFailure { onToast("Voice input unavailable on this device") }
                },
                onOpenLiveVoice = { showLiveVoice = true },
                onClearAgentMode = { vm.setAgentMode(AgentMode.OFF) },
                onToggleReadLink = { url -> vm.toggleReadLinkUrl(url) },
                onSlashCommand = { cmd ->
                    when (cmd) {
                        SlashCommand.LIVE -> {
                            vm.updateComposerText("")
                            showLiveVoice = true
                        }
                        SlashCommand.SNAP -> {
                            vm.updateComposerText("")
                            launchFullResCamera()
                        }
                        SlashCommand.SEARCH -> {
                            vm.updateComposerText("")
                            vm.setAgentMode(AgentMode.WEB_SEARCH)
                            runCatching { composerFocusRequester.requestFocus() }
                        }
                        SlashCommand.RESEARCH -> {
                            vm.updateComposerText("")
                            vm.setAgentMode(AgentMode.DEEP_RESEARCH)
                            runCatching { composerFocusRequester.requestFocus() }
                        }
                        SlashCommand.TEAM -> {
                            vm.updateComposerText("")
                            vm.setAgentMode(AgentMode.SERIAL_TEAM)
                            runCatching { composerFocusRequester.requestFocus() }
                        }
                        SlashCommand.COMPACT -> {
                            vm.updateComposerText("")
                            vm.compactConversationInPlace()
                            onToast("Compacting conversation memory in place…")
                        }
                        SlashCommand.WEBSITE -> {
                            vm.updateComposerText("Build a clean, interactive single-file HTML/CSS/JS webpage for: ")
                            runCatching { composerFocusRequester.requestFocus() }
                        }
                        SlashCommand.TRANSLATE -> {
                            if (state.pendingAttachments.isNotEmpty()) {
                                vm.updateComposerText("")
                                stickToBottom = true
                                vm.sendMessageWithPrompt(HarmonyViewModel.QUICK_PHOTO_TRANSLATE_PROMPT)
                            } else {
                                vm.updateComposerText("Translate clearly to English:\n")
                                runCatching { composerFocusRequester.requestFocus() }
                            }
                        }
                        SlashCommand.NEW -> {
                            vm.newChat()
                        }
                    }
                },
                onSend = {
                    stickToBottom = true
                    vm.sendMessage()
                },
                onAbort = { vm.abortGeneration() },
            )
        }
    }

    // Answer Style Bottom Sheet (tapping centered "Qwen4 v" pill)
    if (showAnswerStyleSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAnswerStyleSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            AnswerStyleSheetContent(
                thinkingMode = state.thinkingMode,
                overlayReady = overlayReady,
                swiftOverlayEnabled = state.swiftOverlayEnabled,
                canCompactMemory = state.messages.size >= 8 && !state.isGenerating,
                isCompacting = state.isCompacting,
                onSelectMode = { mode ->
                    vm.setThinkingMode(mode)
                    showAnswerStyleSheet = false
                },
                onToggleSwift = { enabled ->
                    vm.setSwiftOverlayEnabled(enabled)
                    onToast(
                        if (state.telemetry.running) {
                            "Swift Mode updated — takes effect on next engine start"
                        } else {
                            "Swift Mode ${if (enabled) "enabled" else "disabled"}"
                        },
                    )
                },
                onDownloadSwift = {
                    showAnswerStyleSheet = false
                    onRequestNotifications()
                    onToast(vm.downloadMatchingSwiftOverlay())
                },
                onCompactMemory = {
                    showAnswerStyleSheet = false
                    vm.compactConversationInPlace()
                    onToast("Compacting earlier messages in place…")
                },
                onOpenEngineSettings = {
                    showAnswerStyleSheet = false
                    onOpenSettings()
                },
            )
        }
    }

    // Attach Media Bottom Sheet (tapping "+" in composer — zero technical numbers!)
    if (showAttachSheet) {
        val attachSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAttachSheet = false },
            sheetState = attachSheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            AttachMediaSheetContent(
                onTakePhoto = {
                    showAttachSheet = false
                    launchFullResCamera()
                },
                onPickPhoto = {
                    showAttachSheet = false
                    imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onPickVideo = {
                    showAttachSheet = false
                    videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                },
                onSelectAgentMode = { mode ->
                    showAttachSheet = false
                    vm.setAgentMode(mode)
                    runCatching { composerFocusRequester.requestFocus() }
                },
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

    renamingConversation?.let { target ->
        RenameConversationDialog(
            initialTitle = target.title,
            onDismiss = { renamingConversation = null },
            onConfirm = { newTitle ->
                renamingConversation = null
                vm.renameConversation(target.id, newTitle)
            },
        )
    }

    if (showCompactedSummaryDialog && state.compactedSummary.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { showCompactedSummaryDialog = false },
            title = { Text("Compacted Memory") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = state.compactedSummary,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showCompactedSummaryDialog = false }) {
                    Text("Close")
                }
            },
        )
    }

    lightboxMediaRef?.let { ref ->
        PhotoLightboxDialog(
            refOrDataUri = ref,
            onDismiss = { lightboxMediaRef = null },
            onToast = onToast,
        )
    }

    activeArtifact?.let { artifact ->
        LiveArtifactDialog(
            artifact = artifact,
            onDismiss = { activeArtifact = null },
            onAskQwenToFix = { art, err ->
                stickToBottom = true
                vm.askQwenToFixArtifact(art, err)
            },
        )
    }

    if (showLiveVoice) {
        LiveVoiceDialog(
            state = state,
            vm = vm,
            onToast = onToast,
            onDismiss = { showLiveVoice = false },
        )
    }

    previewSource?.let { src ->
        val srcSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { previewSource = null },
            sheetState = srcSheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            SourcePreviewSheetContent(
                source = src,
                onOpenBrowser = {
                    previewSource = null
                    if (WebResearchEngine.isSafePublicHttpsUrl(src.url)) {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(src.url)))
                        }.onFailure {
                            onToast("Could not open browser")
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun MinimalChatTopBar(
    state: HarmonyUiState,
    swiftActive: Boolean,
    onOpenHistory: () -> Unit,
    onOpenStyleSheet: () -> Unit,
    onNewChat: () -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val tel = state.telemetry
    val isStarting = !tel.running && (
        state.engineStatusBanner.startsWith("1/4") ||
            state.engineStatusBanner.startsWith("2/4") ||
            state.engineStatusBanner.startsWith("3/4")
        )
    val dotColor = when {
        state.endpointMode == EndpointMode.DEMO_REPLAY -> MaterialTheme.colorScheme.tertiary
        tel.running -> Color(0xFF34D399)
        isStarting -> Color(0xFFFBBF24)
        else -> Color(0xFF64748B)
    }
    val modelLabel = when {
        state.endpointMode == EndpointMode.DEMO_REPLAY -> "Preview"
        state.endpointMode == EndpointMode.CUSTOM_URL -> "Remote"
        swiftActive -> "Qwen4 · Swift"
        else -> "Qwen4"
    }
    val pillBg = if (isDark) Color(0xFF121419) else MaterialTheme.colorScheme.surfaceVariant

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onOpenHistory,
            modifier = Modifier.size(44.dp),
        ) {
            Icon(
                imageVector = Icons.Default.Menu,
                contentDescription = "Open menu",
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }

        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                color = pillBg,
                shape = RoundedCornerShape(50),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(onClick = onOpenStyleSheet),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = modelLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = "Answer style",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        IconButton(
            onClick = onNewChat,
            modifier = Modifier.size(44.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.EditNote,
                contentDescription = "New chat",
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}

@Composable
private fun OptInPerformanceHudPill(state: HarmonyUiState) {
    val tel = state.telemetry
    val isNpu = tel.backend.contains("dsp", ignoreCase = true) || tel.backend.contains("hexagon", ignoreCase = true)
    val backendLabel = when {
        state.endpointMode == EndpointMode.DEMO_REPLAY -> "Preview"
        state.endpointMode == EndpointMode.CUSTOM_URL -> "HTTPS"
        !tel.running -> "Standby"
        isNpu -> "NPU"
        else -> "CPU"
    }
    val tpsStr = if (tel.lastWriteTps > 0.05) String.format("%.1f tok/s", tel.lastWriteTps) else "-- tok/s"
    val ttftStr = state.lastTtftMs?.let { "${it}ms" } ?: "--"
    val ctxStr = "${ContextMeter.formatCompact(state.contextUsedTokens)}/${ContextMeter.formatCompact(state.contextMaxTokens)}"
    val specSuffix = tel.formatSpecTelemetryCompact().let { if (it.isNotEmpty()) " • $it" else "" }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
    ) {
        Text(
            text = "$backendLabel • $tpsStr • TTFT $ttftStr • Ctx $ctxStr • :${state.port}$specSuffix",
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun GentleStatusPill(banner: String) {
    val stageNum = remember(banner) {
        when {
            banner.startsWith("1/4") -> 1
            banner.startsWith("2/4") -> 2
            banner.startsWith("3/4") -> 3
            banner.startsWith("4/4") -> 4
            else -> 0
        }
    }
    val friendlyText = when {
        stageNum in 1..3 -> "Waking up Qwen4…"
        else -> banner
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = friendlyText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (stageNum in 1..3) {
                LinearProgressIndicator(
                    progress = { stageNum / 4f },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(2.dp)),
                )
            }
        }
    }
}

@Composable
private fun EmptyChatStarterView(
    endpointMode: EndpointMode,
    onSnapAndAsk: () -> Unit,
    onPickPhoto: () -> Unit,
    onPrefillPrompt: (String) -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val cardBg = if (isDark) Color(0xFF111318) else MaterialTheme.colorScheme.surface
    val cardBorder = if (isDark) Color(0xFF222630) else MaterialTheme.colorScheme.outlineVariant
    val subtitle = when (endpointMode) {
        EndpointMode.DEMO_REPLAY -> "Preview mode · Try a sample question"
        EndpointMode.CUSTOM_URL -> "Connected to remote assistant"
        EndpointMode.LOCAL_NPU -> "Private AI · Runs completely offline"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Surface(
            color = cardBg,
            shape = CircleShape,
            border = BorderStroke(1.dp, cardBorder),
            modifier = Modifier.size(48.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = "What can I help with?",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(28.dp))

        // Clean 2x2 M3 Expressive Starter Grid
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                StarterActionTile(
                    icon = Icons.Outlined.PhotoCamera,
                    title = "Snap & Ask",
                    subtitle = "Read a sign, menu, or label",
                    containerColor = cardBg,
                    borderColor = cardBorder,
                    onClick = onSnapAndAsk,
                    modifier = Modifier.weight(1f),
                )
                StarterActionTile(
                    icon = Icons.Outlined.Image,
                    title = "Ask about a photo",
                    subtitle = "Pick an image from gallery",
                    containerColor = cardBg,
                    borderColor = cardBorder,
                    onClick = onPickPhoto,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                StarterActionTile(
                    icon = Icons.Outlined.Edit,
                    title = "Help me write",
                    subtitle = "Draft an email or message",
                    containerColor = cardBg,
                    borderColor = cardBorder,
                    onClick = { onPrefillPrompt("Help me write a short, polite message about ") },
                    modifier = Modifier.weight(1f),
                )
                StarterActionTile(
                    icon = Icons.Outlined.Lightbulb,
                    title = "Explain simply",
                    subtitle = "Break down any topic",
                    containerColor = cardBg,
                    borderColor = cardBorder,
                    onClick = { onPrefillPrompt("Explain this simply: ") },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun StarterActionTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    containerColor: Color,
    borderColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AnswerStyleSheetContent(
    thinkingMode: ThinkingMode,
    overlayReady: Boolean,
    swiftOverlayEnabled: Boolean,
    canCompactMemory: Boolean,
    isCompacting: Boolean,
    onSelectMode: (ThinkingMode) -> Unit,
    onToggleSwift: (Boolean) -> Unit,
    onDownloadSwift: () -> Unit,
    onCompactMemory: () -> Unit,
    onOpenEngineSettings: () -> Unit,
) {
    val options = listOf(
        Triple(ThinkingMode.FAST, "Instant", "Quick, direct answers"),
        Triple(ThinkingMode.THINK, "Balanced", "Thinks through your question"),
        Triple(ThinkingMode.DEEP, "Deep Think", "Best for complex math, code & reasoning"),
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Answer Style",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )

        options.forEach { (mode, title, subtitle) ->
            val selected = thinkingMode == mode
            Surface(
                color = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(
                    width = 1.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .clickable { onSelectMode(mode) },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (selected) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Selected",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        // Clean Swift Mode row (zero .q4sc / +0 B RAM jargon)
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Bolt,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Swift Mode",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Faster, sharper replies",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (overlayReady) {
                    Switch(
                        checked = swiftOverlayEnabled,
                        onCheckedChange = onToggleSwift,
                    )
                } else {
                    TextButton(onClick = onDownloadSwift) {
                        Text("Add (1 GB)")
                    }
                }
            }
        }

        if (canCompactMemory) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .clickable(enabled = !isCompacting, onClick = onCompactMemory),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Compress,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isCompacting) "Compacting memory…" else "Compact Conversation Memory",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "Summarize earlier turns in place without erasing chat",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = Icons.Default.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "100% private · Runs offline on your device",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onOpenEngineSettings,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text("Engine & Developer Settings ›", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun AttachMediaSheetContent(
    onTakePhoto: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickVideo: () -> Unit,
    onSelectAgentMode: (AgentMode) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = "Add to message",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        AttachOptionTile(
            icon = Icons.Outlined.PhotoCamera,
            title = "Take Photo",
            subtitle = "Snap a sign, menu, or object",
            onClick = onTakePhoto,
        )
        AttachOptionTile(
            icon = Icons.Outlined.Image,
            title = "Photo Library",
            subtitle = "Pick an image",
            onClick = onPickPhoto,
        )
        AttachOptionTile(
            icon = Icons.Default.Videocam,
            title = "Video",
            subtitle = "Analyze a short clip",
            onClick = onPickVideo,
        )

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 4.dp),
            color = MaterialTheme.colorScheme.outlineVariant,
        )

        Text(
            text = "Research & Agent Modes",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        AttachOptionTile(
            icon = Icons.Default.Language,
            title = "Web Search",
            subtitle = "Search the live web with citations",
            onClick = { onSelectAgentMode(AgentMode.WEB_SEARCH) },
        )
        AttachOptionTile(
            icon = Icons.Default.Science,
            title = "Deep Research",
            subtitle = "Multi-step research report with sources",
            onClick = { onSelectAgentMode(AgentMode.DEEP_RESEARCH) },
        )
        AttachOptionTile(
            icon = Icons.Default.Psychology,
            title = "Agent Team (Offline)",
            subtitle = "Planner → Builder → Critic serial review",
            onClick = { onSelectAgentMode(AgentMode.SERIAL_TEAM) },
        )
    }
}

@Composable
private fun AttachOptionTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = CircleShape,
                modifier = Modifier.size(40.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun UnifiedComposerBar(
    state: HarmonyUiState,
    focusRequester: FocusRequester,
    voiceAvailable: Boolean,
    onTextChange: (String) -> Unit,
    onOpenAttachSheet: () -> Unit,
    onTakePhoto: () -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    onOpenAttachment: (String) -> Unit,
    onQuickPhotoPrompt: (String) -> Unit,
    onVoiceInput: () -> Unit,
    onOpenLiveVoice: () -> Unit,
    onClearAgentMode: () -> Unit,
    onToggleReadLink: (String) -> Unit,
    onSlashCommand: (SlashCommand) -> Unit,
    onSend: () -> Unit,
    onAbort: () -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val composerBg = if (isDark) Color(0xFF14171E) else MaterialTheme.colorScheme.surface
    val composerBorder = if (isDark) Color(0xFF252A36) else MaterialTheme.colorScheme.outline
    val mutedCircleBg = if (isDark) Color(0xFF232732) else MaterialTheme.colorScheme.surfaceVariant
    val hasAttachments = state.pendingAttachments.isNotEmpty()
    val hasInput = state.composerText.isNotBlank() || hasAttachments
    val matchingSlash = remember(state.composerText) { SlashCommand.matching(state.composerText) }
    val detectedUrl = remember(state.composerText, state.agentMode) {
        if (state.agentMode == AgentMode.OFF) {
            WebResearchEngine.extractUrlsFromText(state.composerText).firstOrNull()
        } else {
            null
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Subtle 1-tap "Read link" pill when a safe https:// URL is pasted into the composer
        if (detectedUrl != null && !state.isGenerating && matchingSlash.isEmpty()) {
            val activeLink = state.singleLinkUrlToRead == detectedUrl
            val domain = remember(detectedUrl) { WebResearchEngine.domainFromUrl(detectedUrl) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 5.dp),
                horizontalArrangement = Arrangement.Start,
            ) {
                Surface(
                    color = if (activeLink) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    shape = RoundedCornerShape(50),
                    border = BorderStroke(
                        1.dp,
                        if (activeLink) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                    ),
                    onClick = { onToggleReadLink(detectedUrl) },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Link,
                            contentDescription = null,
                            tint = if (activeLink) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                        Text(
                            text = if (activeLink) "Reading $domain ✓" else "Read link ($domain)",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = if (activeLink) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        // Antigravity-inspired compact "/" slash actions popup right above the composer
        if (matchingSlash.isNotEmpty() && !state.isGenerating) {
            Surface(
                color = composerBg,
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, composerBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp),
            ) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    matchingSlash.forEach { cmd ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSlashCommand(cmd) }
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                        ) {
                            Text(
                                text = cmd.command,
                                style = MaterialTheme.typography.labelLarge,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = cmd.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = cmd.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }

        Surface(
            color = composerBg,
            shape = RoundedCornerShape(26.dp),
            border = BorderStroke(1.dp, composerBorder),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 2.dp),
        ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Opt-in dismissible Agent Mode pill (ONLY shown when user explicitly picks Web Search / Deep Research / Agent Team)
            if (state.agentMode != AgentMode.OFF) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val modeIcon = when (state.agentMode) {
                        AgentMode.WEB_SEARCH -> Icons.Default.Language
                        AgentMode.DEEP_RESEARCH -> Icons.Default.Science
                        AgentMode.SERIAL_TEAM -> Icons.Default.Psychology
                        AgentMode.OFF -> Icons.Default.Language
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
                        onClick = onClearAgentMode,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = modeIcon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = state.agentMode.shortLabel,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Turn off ${state.agentMode.shortLabel}",
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }

            // Crisp 64dp photo thumbnail preview + 1-tap street-sign Quick Action Chips when text is empty
            if (hasAttachments) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    state.pendingAttachments.forEachIndexed { idx, att ->
                        val firstUri = att.dataUris.firstOrNull()
                        Box(modifier = Modifier.size(64.dp)) {
                            if (firstUri != null) {
                                AsyncMediaThumbnail(
                                    refOrDataUri = firstUri,
                                    contentDescription = att.label,
                                    maxDim = 256,
                                    fallbackLabel = att.label,
                                    fallbackBg = mutedCircleBg,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .clip(RoundedCornerShape(14.dp))
                                        .border(1.dp, composerBorder, RoundedCornerShape(14.dp))
                                        .clickable { onOpenAttachment(firstUri) },
                                )
                            } else {
                                Surface(
                                    color = mutedCircleBg,
                                    shape = RoundedCornerShape(14.dp),
                                    modifier = Modifier.fillMaxSize(),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = att.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(3.dp)
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xCC0A0C10))
                                    .clickable { onRemoveAttachment(idx) },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Remove photo",
                                    tint = Color.White,
                                    modifier = Modifier.size(13.dp),
                                )
                            }
                        }
                    }
                }

                if (state.composerText.isBlank() && !state.isGenerating) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QuickPhotoChip(
                            label = "What is this?",
                            onClick = { onQuickPhotoPrompt(HarmonyViewModel.DEFAULT_PHOTO_PROMPT) },
                        )
                        QuickPhotoChip(
                            label = "Read & translate",
                            onClick = { onQuickPhotoPrompt(HarmonyViewModel.QUICK_PHOTO_TRANSLATE_PROMPT) },
                        )
                        QuickPhotoChip(
                            label = "Explain",
                            onClick = { onQuickPhotoPrompt(HarmonyViewModel.QUICK_PHOTO_EXPLAIN_PROMPT) },
                        )
                    }
                }
            }

            // Borderless full-width input
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                if (state.composerText.isEmpty()) {
                    Text(
                        text = if (hasAttachments) "Ask about this photo…" else "Ask anything…",
                        style = TextStyle(
                            fontSize = 16.sp,
                            lineHeight = 22.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                    )
                }
                BasicTextField(
                    value = state.composerText,
                    onValueChange = onTextChange,
                    textStyle = TextStyle(
                        fontSize = 16.sp,
                        lineHeight = 22.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    maxLines = 6,
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )
            }

            // Single uncluttered 4-icon action row: (+, Camera) ... (Mic, Send/Stop)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(mutedCircleBg)
                            .clickable(onClick = onOpenAttachSheet),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = "Add attachment",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(20.dp),
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(mutedCircleBg)
                            .clickable(onClick = onTakePhoto),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PhotoCamera,
                            contentDescription = "Take photo",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }

                Spacer(Modifier.weight(1f))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (voiceAvailable && !state.isGenerating) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onVoiceInput),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Mic,
                                contentDescription = "Voice input",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    when {
                        state.isGenerating -> {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFF4F4F6))
                                    .clickable(onClick = onAbort),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Stop,
                                    contentDescription = "Stop generating",
                                    tint = Color(0xFF0A0C10),
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                        }
                        hasInput -> {
                            val activeBg = if (isDark) Color(0xFFF4F4F6) else Color(0xFF0F172A)
                            val activeIcon = if (isDark) Color(0xFF0A0C10) else Color.White
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(activeBg)
                                    .clickable(onClick = onSend),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ArrowUpward,
                                    contentDescription = "Send",
                                    tint = activeIcon,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        else -> {
                            // Zero-clutter ChatGPT / Gemini style Live Voice entry when composer is empty
                            val liveBg = if (isDark) Color(0xFFF4F4F6) else Color(0xFF0F172A)
                            val liveIcon = if (isDark) Color(0xFF0A0C10) else Color.White
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(liveBg)
                                    .clickable(onClick = onOpenLiveVoice),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Default.GraphicEq,
                                    contentDescription = "Start Harmony Live voice",
                                    tint = liveIcon,
                                    modifier = Modifier.size(20.dp),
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

@Composable
private fun QuickPhotoChip(
    label: String,
    onClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(50),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}

@Composable
private fun ChatHistoryDrawerSheet(
    state: HarmonyUiState,
    modelsReady: Boolean,
    onNewChat: () -> Unit,
    onSelectConversation: (String) -> Unit,
    onTogglePin: (String) -> Unit,
    onRenameConversation: (ConversationSummary) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onUndoDelete: () -> Unit,
    onDismissUndoDelete: () -> Unit,
    onSearchChange: (String) -> Unit,
    onOpenModels: () -> Unit,
    onOpenSettings: () -> Unit,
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
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Harmony",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable(onClick = onNewChat),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "New Chat",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            OutlinedTextField(
                value = state.historySearchQuery,
                onValueChange = onSearchChange,
                placeholder = { Text("Search chats…", fontSize = 13.sp) },
                leadingIcon = {
                    Icon(
                        Icons.Default.Search,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(50),
            )

            if (grouped.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "No saved conversations yet.\nAll chats stay private on your phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    grouped.forEach { (bucket, convs) ->
                        item(key = "hdr_$bucket") {
                            Text(
                                text = bucket,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(start = 10.dp, top = 10.dp, bottom = 4.dp),
                            )
                        }
                        itemsIndexed(convs, key = { _, c -> c.id }) { _, conv ->
                            val isActive = conv.id == state.activeConversationId
                            var menuExpanded by remember(conv.id) { mutableStateOf(false) }
                            Surface(
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.surfaceVariant
                                } else {
                                    Color.Transparent
                                },
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable { onSelectConversation(conv.id) },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                                ) {
                                    if (conv.pinned) {
                                        Icon(
                                            imageVector = Icons.Default.PushPin,
                                            contentDescription = "Pinned",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .size(14.dp)
                                                .padding(end = 2.dp),
                                        )
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(
                                        text = conv.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Box {
                                        IconButton(
                                            onClick = { menuExpanded = true },
                                            modifier = Modifier.size(30.dp),
                                        ) {
                                            Icon(
                                                Icons.Default.MoreVert,
                                                contentDescription = "Chat options",
                                                modifier = Modifier.size(16.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = menuExpanded,
                                            onDismissRequest = { menuExpanded = false },
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text(if (conv.pinned) "Unpin" else "Pin") },
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.Default.PushPin,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                },
                                                onClick = {
                                                    menuExpanded = false
                                                    onTogglePin(conv.id)
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text("Rename") },
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.Default.Edit,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                },
                                                onClick = {
                                                    menuExpanded = false
                                                    onRenameConversation(conv)
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        "Delete",
                                                        color = MaterialTheme.colorScheme.error,
                                                    )
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.Default.DeleteOutline,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.error,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                },
                                                onClick = {
                                                    menuExpanded = false
                                                    onDeleteConversation(conv.id)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (state.pendingUndoDeleteTitle != null) {
                Surface(
                    color = MaterialTheme.colorScheme.inverseSurface,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(
                            text = "Deleted \"${state.pendingUndoDeleteTitle}\"",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.inverseOnSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = onUndoDelete,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text(
                                text = "Undo",
                                color = MaterialTheme.colorScheme.inversePrimary,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        IconButton(
                            onClick = onDismissUndoDelete,
                            modifier = Modifier.size(26.dp),
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "Dismiss",
                                tint = MaterialTheme.colorScheme.inverseOnSurface,
                                modifier = Modifier.size(15.dp),
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Clean bottom navigation footer (replaces permanent bottom tab bar)
            DrawerFooterNavRow(
                icon = Icons.Default.Storage,
                title = "Models & Storage",
                subtitle = if (modelsReady) "Ready · Offline" else "Download needed",
                onClick = onOpenModels,
            )
            DrawerFooterNavRow(
                icon = Icons.Default.Settings,
                title = "Settings",
                subtitle = "Answer style, advanced & local API",
                onClick = onOpenSettings,
            )
        }
    }
}

@Composable
private fun DrawerFooterNavRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        color = Color.Transparent,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@Composable
private fun ChatMessageCard(
    msg: ChatMessage,
    isStreaming: Boolean,
    isGeneratingAny: Boolean,
    isLatestAssistant: Boolean,
    prevUserHadMedia: Boolean,
    isSpeaking: Boolean,
    showPerformanceStats: Boolean,
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit,
    onFork: () -> Unit,
    onEditUser: () -> Unit,
    onShare: (String) -> Unit,
    onFlag: () -> Unit,
    onToggleSpeak: () -> Unit,
    onOpenPhoto: (String) -> Unit,
    onPreviewArtifact: (WebArtifact) -> Unit,
    onOpenSource: (WebSource) -> Unit,
    onFollowUpClick: (String) -> Unit,
) {
    val isDark = isSystemInDarkTheme()
    val isUser = msg.role == "user"
    var userPinnedReasoning by remember(msg.id) { mutableStateOf<Boolean?>(null) }
    val showReasoning = userPinnedReasoning ?: (isStreaming && !msg.hasAnswerStarted && msg.reasoning.isNotBlank())
    var showTools by remember(msg.id) { mutableStateOf(true) }

    if (isUser) {
        // Right-aligned sleek rounded user bubble with real rendered photo thumbnails
        val bubbleBg = if (isDark) Color(0xFF1A2230) else MaterialTheme.colorScheme.primaryContainer
        val bubbleBorder = if (isDark) Color(0xFF283347) else MaterialTheme.colorScheme.primary.copy(alpha = 0.2f)
        val bubbleShape = RoundedCornerShape(
            topStart = 22.dp,
            topEnd = 22.dp,
            bottomEnd = 6.dp,
            bottomStart = 22.dp,
        )

        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.End,
        ) {
            Surface(
                color = bubbleBg,
                shape = bubbleShape,
                border = BorderStroke(1.dp, bubbleBorder),
                modifier = Modifier.widthIn(max = 310.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val renderableMediaSources: List<Pair<String, String>> = remember(msg.attachments, msg.mediaRefs, msg.attachmentLabels) {
                        when {
                            msg.attachments.isNotEmpty() -> msg.attachments.mapNotNull { att ->
                                val uri = att.dataUris.firstOrNull() ?: return@mapNotNull null
                                uri to att.label
                            }
                            msg.mediaRefs.isNotEmpty() -> msg.mediaRefs.mapIndexed { idx, ref ->
                                ref to (msg.attachmentLabels.getOrNull(idx) ?: "Photo")
                            }
                            else -> emptyList()
                        }
                    }
                    if (renderableMediaSources.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            renderableMediaSources.forEach { (source, label) ->
                                AsyncMediaThumbnail(
                                    refOrDataUri = source,
                                    contentDescription = label,
                                    maxDim = 360,
                                    fallbackLabel = label,
                                    fallbackBg = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier
                                        .size(160.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable { onOpenPhoto(source) },
                                )
                            }
                        }
                    } else if (msg.attachmentLabels.isNotEmpty()) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            msg.attachmentLabels.forEach { lbl ->
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.45f),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(
                                        text = lbl,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (msg.content.isNotBlank()) {
                        Text(
                            text = msg.content,
                            style = TextStyle(
                                fontSize = 15.5.sp,
                                lineHeight = 22.sp,
                                color = if (isDark) Color(0xFFF4F4F6) else MaterialTheme.colorScheme.onPrimaryContainer,
                            ),
                        )
                    }
                }
            }

            if (!isStreaming && !isGeneratingAny && msg.content.isNotBlank()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.padding(top = 2.dp, end = 2.dp),
                ) {
                    IconButton(onClick = { onCopy(msg.content) }, modifier = Modifier.size(28.dp)) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = "Copy",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    IconButton(onClick = onEditUser, modifier = Modifier.size(28.dp)) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = "Edit & resend",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
        return
    }

    // Assistant message: full-width clean editorial prose directly on background (no noisy outer card!)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Collapsible live Research / Serial Agent Steps accordion (auto-expands while running, auto-collapses when answer starts)
        if ((msg.agentSteps.isNotEmpty() || msg.agentSummaryLabel.isNotBlank()) && !msg.redacted) {
            ResearchStepsCard(
                messageId = msg.id,
                steps = msg.agentSteps,
                summaryLabel = msg.agentSummaryLabel,
                isRunningBeforeAnswer = isStreaming && !msg.hasAnswerStarted,
            )
        }

        // Collapsible subtle thinking pill (only when reasoning exists)
        if (msg.reasoning.isNotBlank() && !msg.redacted) {
            val secs = String.format("%.1fs", (msg.thinkingMs / 1000.0).coerceAtLeast(0.1))
            val stillThinking = isStreaming && !msg.hasAnswerStarted
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { userPinnedReasoning = !showReasoning },
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Psychology,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            text = if (stillThinking) "Thinking… ($secs)" else "Thought for $secs",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (stillThinking) {
                            SlowBlinkCursorDot(modifier = Modifier.padding(end = 6.dp))
                        }
                        Icon(
                            if (showReasoning) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                    if (showReasoning) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = msg.reasoning,
                            style = TextStyle(
                                fontSize = 13.5.sp,
                                lineHeight = 20.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            ),
                        )
                    }
                }
            }
        }

        // Collapsible tool calls block
        if (msg.toolCalls.isNotEmpty() && !msg.redacted) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { showTools = !showTools },
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Build,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Tool Calls (${msg.toolCalls.size})",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Icon(
                            if (showTools) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(17.dp),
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

        if (msg.redacted) {
            Text(
                text = "[Response hidden locally: ${msg.flagCategory}]",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else if (msg.content.isBlank() && isStreaming && msg.reasoning.isBlank() && msg.agentSteps.isEmpty()) {
            SlowBlinkCursorDot(modifier = Modifier.padding(vertical = 4.dp))
        } else if (msg.content.isNotBlank()) {
            if (isStreaming) {
                MarkdownMessageBody(
                    text = msg.content,
                    isStreaming = true,
                    onCopyCode = onCopy,
                    onPreviewArtifact = onPreviewArtifact,
                )
            } else {
                // Partial text selection cleanly enabled for completed replies (disabled during live streaming so handles never jump)
                SelectionContainer {
                    MarkdownMessageBody(
                        text = msg.content,
                        isStreaming = false,
                        onCopyCode = onCopy,
                        onPreviewArtifact = onPreviewArtifact,
                    )
                }
            }
            if (!isStreaming && msg.sources.isNotEmpty()) {
                SourceCardsRow(
                    sources = msg.sources,
                    onOpenSource = onOpenSource,
                )
            }
            if (!isStreaming) {
                val detectedArtifact = remember(msg.content) {
                    ArtifactExtractor.extractFromMarkdown(msg.content)
                }
                if (detectedArtifact != null) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { onPreviewArtifact(detectedArtifact) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.primary,
                                shape = CircleShape,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.PlayArrow,
                                        contentDescription = "Run preview",
                                        tint = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = detectedArtifact.title,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "Live Web Preview · Tap to run offline",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                Icons.Default.ChevronRight,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }

        // Low-opacity clean action row (Copy / Listen / Retry / Share / Flag + opt-in tok/s)
        if (!isStreaming && !msg.redacted) {
            val actionTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (msg.content.isNotBlank()) {
                    IconButton(onClick = { onCopy(msg.content) }, modifier = Modifier.size(30.dp)) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = "Copy",
                            tint = actionTint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    IconButton(onClick = onToggleSpeak, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = if (isSpeaking) Icons.Default.StopCircle else Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = if (isSpeaking) "Stop reading aloud" else "Read aloud",
                            tint = if (isSpeaking) MaterialTheme.colorScheme.primary else actionTint,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
                if (!isGeneratingAny) {
                    IconButton(onClick = onRegenerate, modifier = Modifier.size(30.dp)) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = "Retry",
                            tint = actionTint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    IconButton(onClick = onFork, modifier = Modifier.size(30.dp)) {
                        Icon(
                            Icons.AutoMirrored.Filled.AltRoute,
                            contentDescription = "Branch conversation here",
                            tint = actionTint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                if (msg.content.isNotBlank()) {
                    IconButton(onClick = { onShare(msg.content) }, modifier = Modifier.size(30.dp)) {
                        Icon(
                            Icons.Default.Share,
                            contentDescription = "Share",
                            tint = actionTint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
                IconButton(onClick = onFlag, modifier = Modifier.size(30.dp)) {
                    Icon(
                        Icons.Default.Flag,
                        contentDescription = "Flag output",
                        tint = if (msg.flagged) MaterialTheme.colorScheme.error else actionTint,
                        modifier = Modifier.size(16.dp),
                    )
                }
                if (showPerformanceStats && msg.tokPerSec != null) {
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = String.format("%.1f tok/s", msg.tokPerSec),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }
            }

            // Smart zero-cost follow-up pills shown strictly beneath the latest completed assistant reply
            if (isLatestAssistant && !isGeneratingAny && msg.content.isNotBlank()) {
                val followUps = remember(msg.content, prevUserHadMedia) {
                    val hasArt = ArtifactExtractor.extractFromMarkdown(msg.content) != null
                    FollowUpSuggester.suggest(
                        assistantContent = msg.content,
                        previousUserHadMedia = prevUserHadMedia,
                        hasWebArtifact = hasArt,
                    )
                }
                if (followUps.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(top = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        followUps.forEach { label ->
                            QuickPhotoChip(
                                label = label,
                                onClick = { onFollowUpClick(label) },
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
        title = { Text("Edit message") },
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
                Text("Send")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun AsyncMediaThumbnail(
    refOrDataUri: String,
    contentDescription: String,
    maxDim: Int,
    fallbackLabel: String,
    fallbackBg: Color,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val imageBitmap by produceState<ImageBitmap?>(initialValue = null, key1 = refOrDataUri, key2 = maxDim) {
        value = MediaCache.loadThumbnailAsync(context, refOrDataUri, maxDim = maxDim)?.asImageBitmap()
    }
    val bmp = imageBitmap
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Surface(
            color = fallbackBg,
            modifier = modifier,
        ) {
            Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                Text(
                    text = fallbackLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun ResearchStepsCard(
    messageId: String,
    steps: List<AgentStep>,
    summaryLabel: String,
    isRunningBeforeAnswer: Boolean,
) {
    var userToggled by remember(messageId) { mutableStateOf<Boolean?>(null) }
    val expanded = userToggled ?: (isRunningBeforeAnswer && steps.isNotEmpty())
    val activeStep = steps.firstOrNull { it.status == AgentStepStatus.RUNNING }
    val headerText = when {
        isRunningBeforeAnswer && activeStep != null -> activeStep.title
        summaryLabel.isNotBlank() -> summaryLabel
        steps.isNotEmpty() -> "${steps.count { it.status == AgentStepStatus.DONE }}/${steps.size} steps completed"
        else -> "Research summary"
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(enabled = steps.isNotEmpty()) { userToggled = !expanded },
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Science,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(15.dp),
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = headerText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (isRunningBeforeAnswer) {
                    SlowBlinkCursorDot(modifier = Modifier.padding(end = 6.dp))
                }
                if (steps.isNotEmpty()) {
                    Icon(
                        imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }

            if (expanded && steps.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    steps.forEach { step ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            when (step.status) {
                                AgentStepStatus.DONE -> Icon(
                                    Icons.Default.Check,
                                    contentDescription = "Done",
                                    tint = Color(0xFF10B981),
                                    modifier = Modifier.size(14.dp),
                                )
                                AgentStepStatus.RUNNING -> SlowBlinkCursorDot(
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                AgentStepStatus.FAILED -> Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Unavailable",
                                    tint = Color(0xFFF59E0B),
                                    modifier = Modifier.size(14.dp),
                                )
                                AgentStepStatus.PENDING -> Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.outline),
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = step.title,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (step.detail.isNotBlank()) {
                                    Text(
                                        text = step.detail,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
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

@Composable
private fun SourceCardsRow(
    sources: List<WebSource>,
    onOpenSource: (WebSource) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        sources.forEach { src ->
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier
                    .width(205.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onOpenSource(src) },
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 9.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(6.dp),
                        ) {
                            Text(
                                text = "[${src.index}]",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                            )
                        }
                        Text(
                            text = src.domain,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        text = src.title.ifBlank { src.domain },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val excerpt = src.snippet.ifBlank { src.extractedText }
                    if (excerpt.isNotBlank()) {
                        Text(
                            text = excerpt,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            lineHeight = 15.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SourcePreviewSheetContent(
    source: WebSource,
    onOpenBrowser: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    text = "[${source.index}]",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
            Text(
                text = source.domain,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = source.title.ifBlank { source.domain },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = source.url,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val body = source.extractedText.ifBlank { source.snippet }
        if (body.isNotBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    lineHeight = 19.sp,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
        Button(
            onClick = onOpenBrowser,
            shape = RoundedCornerShape(50),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Open in Browser")
        }
    }
}

@Composable
private fun CompactedMemoryDividerPill(
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.outlineVariant,
        )
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(50),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            onClick = onClick,
        ) {
            Text(
                text = "Earlier messages compacted · Tap to view summary",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            )
        }
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.outlineVariant,
        )
    }
}

@Composable
private fun RenameConversationDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var draft by remember(initialTitle) { mutableStateOf(initialTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename chat") },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                singleLine = true,
                placeholder = { Text("Chat title") },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(draft) },
                enabled = draft.trim().isNotEmpty(),
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun PhotoLightboxDialog(
    refOrDataUri: String,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fullImage by produceState<ImageBitmap?>(initialValue = null, key1 = refOrDataUri) {
        value = MediaCache.loadFullBitmapAsync(context, refOrDataUri)?.asImageBitmap()
    }
    var scale by remember(refOrDataUri) { mutableFloatStateOf(1f) }
    var offset by remember(refOrDataUri) { mutableStateOf(Offset.Zero) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF5000000))
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            val bmp = fullImage
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = "Full photo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(refOrDataUri) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val nextScale = (scale * zoom).coerceIn(1f, 4f)
                                scale = nextScale
                                offset = if (nextScale > 1.01f) {
                                    Offset(offset.x + pan.x, offset.y + pan.y)
                                } else {
                                    Offset.Zero
                                }
                            }
                        }
                        .pointerInput(refOrDataUri) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.2f) {
                                        scale = 1f
                                        offset = Offset.Zero
                                    } else {
                                        scale = 2.5f
                                        offset = Offset.Zero
                                    }
                                },
                            )
                        }
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
            } else {
                Text(
                    text = "Loading photo…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    color = Color(0xAA0E1015),
                    shape = CircleShape,
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
                    }
                }
                Spacer(Modifier.weight(1f))
                Surface(
                    color = Color(0xAA0E1015),
                    shape = CircleShape,
                ) {
                    IconButton(
                        onClick = {
                            scope.launch {
                                val file = MediaCache.copyToShareableTempFile(context, refOrDataUri)
                                if (file != null) {
                                    runCatching {
                                        val authority = "${context.packageName}.fileprovider"
                                        val uri = FileProvider.getUriForFile(context, authority, file)
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "image/jpeg"
                                            putExtra(Intent.EXTRA_STREAM, uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(share, "Share Photo"))
                                    }.onFailure {
                                        onToast("Unable to share photo")
                                    }
                                } else {
                                    onToast("Photo unavailable to share")
                                }
                            }
                        },
                    ) {
                        Icon(Icons.Default.Share, contentDescription = "Share photo", tint = Color.White)
                    }
                }
            }
        }
    }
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
        title = { Text("Report AI Response") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Flags are saved privately on your device with zero uploads.",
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
                    Text("Hide this response locally", style = MaterialTheme.typography.bodySmall)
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
    var showAdvanced by remember { mutableStateOf(false) }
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
    val aggEtaSec = if (aggSpeedBps > 0L && totalBundleBytes > doneBundleBytes) {
        (totalBundleBytes - doneBundleBytes) / aggSpeedBps
    } else {
        -1L
    }

    val freeGb = freeBytes / (1024.0 * 1024.0 * 1024.0)
    val reqGb = requiredBytes / (1024.0 * 1024.0 * 1024.0)

    Column(
        modifier = modifier.padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Welcome to Harmony",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Text(
            text = "Private AI powered by Qwen4 — works completely offline on your phone with zero tracking.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 2 clean selectable quality cards (zero technical jargon!)
        OnboardingQualityCard(
            title = "Recommended (~21 GB)",
            subtitle = "Fast download · Great everyday answers & photos",
            selected = state.onboardingEngram == EngramChoice.Q4_FAST,
            onClick = { vm.setOnboardingOptions(engram = EngramChoice.Q4_FAST) },
        )
        OnboardingQualityCard(
            title = "Studio Quality (~32 GB)",
            subtitle = "Extra knowledge · Best for deep research",
            selected = state.onboardingEngram == EngramChoice.I8_MAX,
            onClick = { vm.setOnboardingOptions(engram = EngramChoice.I8_MAX) },
        )

        // Plain English Storage check line
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 2.dp),
        ) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                tint = if (enoughSpace) Color(0xFF34D399) else Color(0xFFF59E0B),
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = if (enoughSpace) {
                    String.format("%.0f GB available · %.0f GB needed", freeGb, reqGb.coerceAtLeast(1.0))
                } else {
                    String.format("Storage is tight: %.1f GB available · %.1f GB needed", freeGb, reqGb)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (enoughSpace) MaterialTheme.colorScheme.onSurfaceVariant else Color(0xFFFBBF24),
            )
        }

        // Wi-Fi only switch
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Download on Wi-Fi only",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "Recommended for large offline downloads",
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
        }

        if (isDownloading) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    LinearProgressIndicator(
                        progress = { aggFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                    )
                    val speedMb = aggSpeedBps / (1024.0 * 1024.0)
                    Text(
                        text = String.format(
                            "Downloading… %.0f%% · %.1f MB/s · %s left",
                            aggFraction * 100f,
                            speedMb,
                            formatEta(aggEtaSec),
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    OutlinedButton(
                        onClick = { vm.pauseOnboardingDownloads() },
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Icon(Icons.Default.Pause, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Pause Download")
                    }
                }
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
                shape = RoundedCornerShape(26.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
            ) {
                Icon(Icons.Default.CloudDownload, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Download & Get Started",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            OutlinedButton(
                onClick = { vm.enterPreviewDemoMode() },
                shape = RoundedCornerShape(26.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text("Try Preview First")
            }
        }

        // Collapsible Advanced setup section (tucks all technical hardware/bundle details away!)
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showAdvanced = !showAdvanced },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Advanced setup",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        if (showAdvanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (showAdvanced) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        text = "Hardware: ${state.socProfile.badgeLabel}",
                        style = MaterialTheme.typography.labelMedium,
                        color = socTierColor(state.socProfile.tier),
                    )
                    if (state.memTotalMb > 0L) {
                        Text(
                            text = String.format(
                                "Physical RAM: %.1f GiB (Swap %d GiB excluded)",
                                state.memTotalMb / 1024.0,
                                state.swapTotalMb / 1024L,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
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
                        Text(if (state.isProbingNpu) "Checking compatibility…" else "Run 1s NPU Compatibility Check")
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
                        Text("Include Speed Booster (~263 MB)", style = MaterialTheme.typography.bodySmall)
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
                        Text("Include Camera & Photo Vision (~430 MB)", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }

    if (showCellularConfirm) {
        AlertDialog(
            onDismissRequest = { showCellularConfirm = false },
            title = { Text("Download on Mobile Data?") },
            text = {
                Text(
                    String.format(
                        "This download is approximately %.1f GB. Downloading over cellular data may incur carrier charges. Continue?",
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

@Composable
private fun OnboardingQualityCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (selected) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = "Selected",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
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
