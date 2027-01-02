// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.view.FrameMetrics
import android.view.HapticFeedbackConstants
import android.view.Window
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.AltRoute
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.FormatQuote
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Compress
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Slideshow
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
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
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PermanentDrawerSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.AbsoluteAlignment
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.harmony.qwen4.R
import com.harmony.qwen4.agent.AgentTaskStatus
import com.harmony.qwen4.arabic.LocalTashkeelRenderState
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.AgentStep
import com.harmony.qwen4.data.AgentStepStatus
import com.harmony.qwen4.data.AsrHotwordPolicy
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ConversationCompactor
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.FlagReportStore
import com.harmony.qwen4.data.FollowUpSuggester
import com.harmony.qwen4.data.ImageGenPhase
import com.harmony.qwen4.data.MediaAttachment
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MediaEncoder
import com.harmony.qwen4.data.OfflineSpeechPolicy
import com.harmony.qwen4.data.SlashCommand
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.ToolCallFormatter
import com.harmony.qwen4.data.VoiceNoteSegmentSearch
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.engine.AdpfWorkDurationController
import com.harmony.qwen4.image.ArabicTypographyPreset
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.office.OfficeFormat
import com.harmony.qwen4.quran.QuranWordSpanMapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private const val NARROW_SCREEN_WIDTH_DP: Int = 360

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
    showHistoryButton: Boolean = true,
    onOpenHistory: () -> Unit = {},
    onOpenModels: () -> Unit = {},
    onOpenCustomModels: () -> Unit = onOpenModels,
    onOpenSettings: () -> Unit = {},
) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val view = LocalView.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val strings = LocalAppStrings.current
    val isArabic = LocalIsArabic.current
    val isDark = LocalHarmonyDarkTheme.current
    val adaptive = LocalHarmonyAdaptiveSpec.current
    val scope = rememberCoroutineScope()
    // [P2-7] dp-bounded LazyLayoutCacheWindow pairs with Compose 1.10+ default PausableComposition
    // for jank-free 120 Hz flings across flattened Markdown slices without excessive 8 GB RAM buffering.
    val chatCacheWindow = remember { LazyLayoutCacheWindow(ahead = 240.dp, behind = 160.dp) }
    val listState = rememberLazyListState(cacheWindow = chatCacheWindow)
    val composerFocusRequester = remember { FocusRequester() }

    var flaggingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var flaggingOcrPreview by remember { mutableStateOf(false) }
    var editingMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var lightboxMediaRef by remember { mutableStateOf<String?>(null) }
    var lightboxMessageId by remember { mutableStateOf<String?>(null) }
    var lightboxIsGenerated by remember { mutableStateOf(false) }
    var inpaintCanvasRef by remember { mutableStateOf<String?>(null) }
    var previewSource by remember { mutableStateOf<WebSource?>(null) }
    var showCompactedSummaryDialog by rememberSaveable { mutableStateOf(false) }
    var pendingConsentRequest by remember { mutableStateOf<Pair<FeatureConsentType, () -> Unit>?>(null) }
    var showAnswerStyleSheet by rememberSaveable { mutableStateOf(false) }
    var showAttachSheet by rememberSaveable { mutableStateOf(false) }
    var showCreativeStudioSheet by rememberSaveable { mutableStateOf(false) }
    var pendingCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var dismissedStatusBanner by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedTopBannerKindName by rememberSaveable { mutableStateOf<String?>(null) }
    var lastAttachCount by remember { mutableIntStateOf(state.pendingDocuments.size + state.pendingAttachments.size) }
    var pendingIncognitoWipeAction by rememberSaveable { mutableStateOf<String?>(null) }
    val scrollLock = remember { StreamingScrollLockController(STREAMING_SCROLL_THROTTLE_MS) }
    var stickToBottom by remember { mutableStateOf(true) }
    var hasUnreadStreamWhileDetached by remember { mutableStateOf(false) }
    val snapStickToBottom: () -> Unit = {
        scrollLock.snapToBottom()
        stickToBottom = true
        hasUnreadStreamWhileDetached = false
    }
    var prevGenerating by remember { mutableStateOf(false) }

    // Auto-dismiss stale file/image/video error banner whenever user attaches a new file or photo
    LaunchedEffect(state.pendingDocuments.size, state.pendingAttachments.size) {
        val total = state.pendingDocuments.size + state.pendingAttachments.size
        if (total > lastAttachCount &&
            HarmonyViewModel.isAttachmentErrorBanner(state.engineStatusBanner)
        ) {
            dismissedStatusBanner = state.engineStatusBanner
        }
        lastAttachCount = total
    }
    LaunchedEffect(state.engineStatusBanner) {
        if (state.engineStatusBanner != dismissedStatusBanner) {
            dismissedStatusBanner = null
        }
    }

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

    // Zero-storage-permission SAF OpenDocument picker for PDF, Markdown, HTML, Office, EPUB & code
    val filePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) vm.attachDocumentUri(uri)
    }

    // Zero-permission SAF OpenDocument picker for offline EN/AR voice notes & audio files (Cohere Transcribe 2.0 Nano)
    val audioNotePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importAudioNoteUri(uri, autoSend = false) { msg -> onToast(msg) }
        }
    }

    // Full-resolution zero-CAMERA-permission capture via FileProvider -> cacheDir/camera_captures/
    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture(),
    ) { captured ->
        val path = pendingCameraPath
        pendingCameraPath = null
        val file = path?.let { File(it) }
        if (captured && file != null) {
            vm.attachCameraFile(file)
        } else if (file != null) {
            runCatching { file.delete() }
        }
    }

    val launchFullResCameraNow: () -> Unit = {
        runCatching {
            val tmpFile = MediaEncoder.createTempCameraFile(context)
            val authority = "${context.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(context, authority, tmpFile)
            pendingCameraPath = tmpFile.absolutePath
            cameraLauncher.launch(uri)
        }.onFailure {
            pendingCameraPath?.let { p -> runCatching { File(p).delete() } }
            pendingCameraPath = null
            onToast(strings.cameraUnavailableToast)
        }
    }

    val launchFullResCamera: () -> Unit = {
        if (state.cameraConsentAccepted) {
            launchFullResCameraNow()
        } else {
            pendingConsentRequest = FeatureConsentType.CAMERA to launchFullResCameraNow
        }
    }

    val requireVoiceConsent: (() -> Unit) -> Unit = { action ->
        if (state.voiceConsentAccepted) {
            action()
        } else {
            pendingConsentRequest = FeatureConsentType.VOICE to action
        }
    }

    val requireWebResearchConsent: (() -> Unit) -> Unit = { action ->
        if (state.webResearchConsentAccepted) {
            action()
        } else {
            pendingConsentRequest = FeatureConsentType.WEB_RESEARCH to action
        }
    }

    // Native speech-to-text via RecognizerIntent (ZERO RECORD_AUDIO manifest permission!)
    // Offline-first gate checks on-device speech packs (API 33+), enforces exact BCP-47 tags,
    // hard-locks Temporary / Incognito chats offline, and requires explicit opt-in consent before fallback.
    val voiceAvailable = remember(context) {
        val probe = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        runCatching { probe.resolveActivity(context.packageManager) != null }.getOrDefault(false)
    }
    var voiceGateRef by remember { mutableStateOf<OfflineSpeechGateController?>(null) }
    val voiceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val best = matches?.firstOrNull().orEmpty()
            if (best.isNotBlank()) vm.appendVoiceTranscript(best)
        } else if (OfflineSpeechPolicy.isOfflinePackErrorResultCode(res.resultCode)) {
            voiceGateRef?.handleRecognizerError(res.resultCode)
        }
    }
    val chatVoiceGate = rememberOfflineSpeechGate(
        isArabic = isArabic,
        isIncognito = state.isIncognito,
        voiceOnlineFallbackConsented = state.voiceOnlineFallbackConsented,
        onPersistSystemFallbackConsent = { vm.setVoiceOnlineFallbackConsented(it) },
        onLaunchVoice = { languageTag, preferOffline ->
            val intent = OfflineSpeechPolicy.buildRecognizerIntent(
                languageTag = languageTag,
                prompt = strings.liveStatusListening,
                preferOffline = preferOffline,
            )
            runCatching { voiceLauncher.launch(intent) }
                .onFailure { onToast(strings.voiceInputUnavailableToast) }
        },
        onToast = onToast,
    )
    voiceGateRef = chatVoiceGate

    // Trigger full-res Camera or Photo Picker when launched via "Photo Q&A" App Shortcut
    LaunchedEffect(state.pendingPhotoQaShortcut) {
        if (state.pendingPhotoQaShortcut) {
            vm.consumePendingPhotoQaShortcut()
            launchFullResCamera()
        }
    }

    // Predictive-back for tablet/foldable split-pane artifact preview
    BackHandler(enabled = adaptive.useSplitPreview && state.activeArtifact != null) {
        vm.closeArtifact()
    }

    // [P1-1] Flatten huge pre-parsed completed assistant messages (>= 2 KB) into 4-block LazyColumn
    // items so opening a 128K 48-turn thread only measures the 1-2 slices visible at the bottom!
    val feedItems = remember(state.messages, state.isGenerating) {
        buildChatFeedItems(
            messages = state.messages,
            isGenerating = state.isGenerating,
        )
    }

    // Intent-aware user-scroll-lock: synchronously detects first-pixel upward user drag via
    // NestedScrollConnection BEFORE any coroutine auto-scroll can yank the viewport back, and
    // paces streaming follow smoothly at 30 Hz (33 ms).
    val canScrollForward = listState.canScrollForward
    val scrollLockNestedConnection = remember(scrollLock, listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    val nextStick = scrollLock.onUserScrollDelta(
                        deltaY = available.y,
                        canScrollForward = listState.canScrollForward,
                        canScrollBackward = listState.canScrollBackward,
                    )
                    if (stickToBottom != nextStick) {
                        stickToBottom = nextStick
                    }
                    if (nextStick && hasUnreadStreamWhileDetached) {
                        hasUnreadStreamWhileDetached = false
                    }
                }
                return Offset.Zero
            }
        }
    }
    val lastMessageId = state.messages.lastOrNull()?.id
    val hasMessages = state.messages.isNotEmpty()
    LaunchedEffect(listState.isScrollInProgress, canScrollForward) {
        val nextStick = scrollLock.onScrollStateChanged(
            isScrollInProgress = listState.isScrollInProgress,
            canScrollForward = canScrollForward,
        )
        if (stickToBottom != nextStick) {
            stickToBottom = nextStick
        }
        if (nextStick && hasUnreadStreamWhileDetached) {
            hasUnreadStreamWhileDetached = false
        }
    }
    // 1a. Cold launch / conversation open or switch ([P1-1]): ALWAYS anchor cleanly at the bottom
    //     (latest turn) once LazyColumn attaches and measures its items instead of landing on Section 0!
    LaunchedEffect(state.activeConversationId, hasMessages) {
        if (!hasMessages) return@LaunchedEffect
        scrollLock.snapToBottom()
        stickToBottom = true
        hasUnreadStreamWhileDetached = false
        val measuredCount = listState.layoutInfo.totalItemsCount.takeIf { it > 0 }
            ?: snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
        val targetIdx = (measuredCount - 1).coerceAtLeast(0)
        scrollLock.beginProgrammaticScroll(rearmStick = true)
        try {
            listState.scrollToItem(targetIdx, scrollOffset = Int.MAX_VALUE)
        } finally {
            scrollLock.endProgrammaticScroll()
        }
        // Confirm once after layout settles in case tall bottom slices expanded on Frame 1
        kotlinx.coroutines.yield()
        val settledCount = listState.layoutInfo.totalItemsCount
        if (scrollLock.stickToBottom && settledCount > 0 && listState.canScrollForward) {
            scrollLock.beginProgrammaticScroll(rearmStick = false)
            try {
                listState.scrollToItem((settledCount - 1).coerceAtLeast(0), scrollOffset = Int.MAX_VALUE)
            } finally {
                scrollLock.endProgrammaticScroll()
            }
        }
    }
    // 1b. Structural message additions at the bottom (new user/assistant turn) -> scroll immediately
    //     (keyed on lastMessageId so prepending older pages via loadEarlierMessages never yanks scroll!).
    LaunchedEffect(lastMessageId) {
        if (scrollLock.stickToBottom && lastMessageId != null) {
            val measuredCount = listState.layoutInfo.totalItemsCount.takeIf { it > 0 }
                ?: snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
            if (scrollLock.stickToBottom) {
                scrollLock.beginProgrammaticScroll(rearmStick = false)
                try {
                    listState.scrollToItem((measuredCount - 1).coerceAtLeast(0), scrollOffset = Int.MAX_VALUE)
                } finally {
                    scrollLock.endProgrammaticScroll()
                }
            }
        }
    }
    // 2. Live streaming auto-scroll ([P0-7] + v4.2.1 33 ms paced follow): collects hot stream
    //    INSIDE coroutine (ZERO ChatScreen recomposition!) and paces scrollToItem at <= 30 Hz
    //    (33 ms) while guarding programmatic scroll against mid-stream self-detach!
    LaunchedEffect(state.isGenerating) {
        if (!state.isGenerating) {
            scrollLock.resetStreamCursor()
            hasUnreadStreamWhileDetached = false
            return@LaunchedEffect
        }
        scrollLock.resetStreamCursor()
        vm.activeStreamingMessage.collect { live ->
            if (!live.isActive) return@collect
            val totalLen = live.content.length + live.reasoning.length
            when (val decision = scrollLock.evaluateStreamingAdvance(totalLen, SystemClock.elapsedRealtime())) {
                StreamingScrollLockController.ScrollAdvanceDecision.SkipUnchanged -> return@collect
                StreamingScrollLockController.ScrollAdvanceDecision.SkipDetached -> {
                    if (!hasUnreadStreamWhileDetached) hasUnreadStreamWhileDetached = true
                    return@collect
                }
                is StreamingScrollLockController.ScrollAdvanceDecision.WaitMs -> {
                    delay(decision.remainingMs)
                }
                StreamingScrollLockController.ScrollAdvanceDecision.ScrollNow -> Unit
            }
            val latest = vm.activeStreamingMessage.value
            val latestLen = latest.content.length + latest.reasoning.length
            val totalItems = listState.layoutInfo.totalItemsCount
            if (scrollLock.stickToBottom && totalItems > 0) {
                scrollLock.recordScrollExecuted(latestLen, SystemClock.elapsedRealtime())
                scrollLock.beginProgrammaticScroll(rearmStick = false)
                try {
                    listState.scrollToItem((totalItems - 1).coerceAtLeast(0), scrollOffset = Int.MAX_VALUE)
                } finally {
                    scrollLock.endProgrammaticScroll()
                }
            } else if (!scrollLock.stickToBottom) {
                if (!hasUnreadStreamWhileDetached) hasUnreadStreamWhileDetached = true
            }
        }
    }

    // 2b. [D2-8] Real FrameMetrics ADPF reporting strictly during active streaming:
    //     Window.OnFrameMetricsAvailableListener fires ONLY when Android actually renders a frame
    //     (0 idle 120 Hz Choreographer wakeups during prefill/tool calls/collapsed <think>!),
    //     delivers true TOTAL_DURATION & GPU_DURATION on a background HandlerThread, and rate-limits
    //     PowerHAL Binder IPC to <= 10 Hz off the Main Thread.
    DisposableEffect(state.isGenerating, context) {
        if (!state.isGenerating) {
            onDispose { }
        } else {
            val activityWindow = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
                .filterIsInstance<Activity>()
                .firstOrNull()
                ?.window
            if (activityWindow == null) {
                onDispose { }
            } else {
                val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
                    if (metrics != null) {
                        val totalNs = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
                        val gpuNs = metrics.getMetric(FrameMetrics.GPU_DURATION)
                        val startNs = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
                        AdpfWorkDurationController.shared.reportUiFrameMetricsAsync(
                            totalDurationNs = totalNs,
                            gpuDurationNs = gpuNs,
                            workPeriodStartNs = startNs,
                        )
                    }
                }
                runCatching {
                    activityWindow.addOnFrameMetricsAvailableListener(
                        listener,
                        AdpfWorkDurationController.frameMetricsHandler,
                    )
                }
                onDispose {
                    runCatching { activityWindow.removeOnFrameMetricsAvailableListener(listener) }
                }
            }
        }
    }

    // [P1-2] Single completion haptic strictly when a new generated image finishes (never on LazyColumn
    // scroll or Settings -> Back re-entry!)
    val chatHapticView = LocalView.current
    var seenImageGenNonce by remember { mutableLongStateOf(state.lastCompletedImageGenNonce) }
    LaunchedEffect(state.lastCompletedImageGenNonce) {
        if (state.lastCompletedImageGenNonce > seenImageGenNonce) {
            seenImageGenNonce = state.lastCompletedImageGenNonce
            runCatching { chatHapticView.performHapticFeedback(HapticFeedbackConstants.CONFIRM) }
        }
    }

    val shareScope = rememberCoroutineScope()
    val copyToClipboardSensitiveAware: (String, String) -> Unit = { label, text ->
        val clip = ClipData.newPlainText(label, text).apply {
            if (state.isIncognito && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        clipboard.nativeClipboard.setPrimaryClip(clip)
    }

    val sharePlainText: (String, String) -> Unit = { title, body ->
        if (body.length > MediaCache.INLINE_SHARE_CHAR_LIMIT) {
            shareScope.launch {
                val outFile = withContext(Dispatchers.IO) {
                    runCatching {
                        MediaCache.writeShareableExportFile(
                            context = context,
                            prefix = title,
                            extension = "txt",
                            content = body,
                        )
                    }.getOrNull()
                } ?: return@launch
                runCatching {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, title)
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(send, title))
                }
            }
        } else {
            runCatching {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, title)
                    putExtra(Intent.EXTRA_TEXT, body)
                }
                context.startActivity(Intent.createChooser(send, title))
            }
        }
    }

    val hasTrunk = remember(state.localFiles, state.activeCustomProfileId, state.customProfiles, state.persistedSafReadUris) {
        val hasCustom = state.activeCustomProfileId.isNotBlank() &&
            state.customProfiles.any { it.id == state.activeCustomProfileId && it.isTrunkAvailable(state.persistedSafReadUris) }
        hasCustom || state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
    }
    val pairedLocal = remember(state.localFiles, state.selectedModelFile, state.selectedEngramFile) {
        ModelRepository.resolvePairedLocalArtifacts(
            files = state.localFiles,
            selectedTrunkFilename = state.selectedModelFile,
            selectedEngramFilename = state.selectedEngramFile,
        )
    }
    val overlayReady = remember(pairedLocal) {
        pairedLocal.overlay?.file?.let { ModelRepository.isOverlayReady(it) } == true
    }

    val verticalPad = if (adaptive.isCompactHeight) 2.dp else 6.dp

    Row(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .imePadding()
                .padding(horizontal = 14.dp, vertical = verticalPad),
        ) {
            // Minimal top bar (Menu | Calm Model Pill | Temporary Chat + New Chat)
            MinimalChatTopBar(
                state = state,
                swiftActive = state.swiftOverlayEnabled && overlayReady,
                showHistoryButton = showHistoryButton,
                onOpenHistory = onOpenHistory,
                onOpenStyleSheet = { showAnswerStyleSheet = true },
                onToggleIncognito = {
                    if (state.isIncognito && state.messages.isNotEmpty()) {
                        pendingIncognitoWipeAction = "exit"
                    } else {
                        vm.toggleIncognitoChat()
                    }
                },
                onNewChat = {
                    if (state.isIncognito && state.messages.isNotEmpty()) {
                        pendingIncognitoWipeAction = "new"
                    } else {
                        vm.newChat()
                    }
                },
            )

            // Opt-in live performance HUD (STRICTLY hidden by default — toggle in Developer & Engine Settings)
            if (state.showPerformanceStats) {
                OptInPerformanceHudPill(
                    state = state,
                    streamingContextUsedTokensFlow = vm.streamingContextUsedTokens,
                )
            }

            // Gentle cold-start pill ONLY while actively warming up (never raw 1/4..4/4 spam!)
            val showWarmingPill = state.engineStatusBanner.isNotBlank() &&
                state.engineStatusBanner != dismissedStatusBanner &&
                !(state.telemetry.running && state.engineStatusBanner.startsWith("4/4")) &&
                !state.engineStatusBanner.startsWith("Stopping")

            // Wave-D2 UX #8A: Priority-collapsed top banner slot (max 1 visible banner + compact +N switcher)
            // so stacked status banners never crush the chat canvas on narrow phones or at 200% font scale!
            val bannerCandidates = buildList {
                if (state.multiAgentSnapshot.hasAnyVisibleWork) {
                    val visibleAgentCards = state.multiAgentSnapshot.cards.filter {
                        it.task.status.isActiveOrPaused || it.task.status == AgentTaskStatus.RECONCILE_REQUIRED
                    }
                    add(
                        TopBannerEntry(
                            kind = TopBannerKind.MULTI_AGENT_ACTIVE,
                            summaryLabel = formatMultiAgentStripLabel(
                                cards = visibleAgentCards,
                                strings = strings.multiAgent,
                                screenLockedPaused = state.multiAgentSnapshot.screenLockedPaused,
                            ),
                        ),
                    )
                }
                if (state.siliconSanityBanner.isNotBlank()) {
                    add(TopBannerEntry(TopBannerKind.SILICON_SANITY, state.siliconSanityBanner))
                }
                if (state.historyLoadErrorBanner.isNotBlank()) {
                    add(TopBannerEntry(TopBannerKind.HISTORY_LOAD_ERROR, state.historyLoadErrorBanner))
                }
                if (state.showContextWarning || state.trimmedOlderTurnsCount > 0) {
                    val ctxLabel = if (state.trimmedOlderTurnsCount > 0) {
                        strings.contextWindowTrimmedBanner(
                            maxCtxLabel = ContextMeter.formatCompact(state.contextMaxTokens),
                            droppedTurns = state.trimmedOlderTurnsCount,
                        )
                    } else {
                        strings.longChatWarning
                    }
                    add(TopBannerEntry(TopBannerKind.CONTEXT_WARNING, ctxLabel))
                }
                if (state.selfHealBanner.isNotBlank()) {
                    add(TopBannerEntry(TopBannerKind.SELF_HEAL, formatSelfHealBanner(state.selfHealBanner, strings.isArabic)))
                }
                if (chatVoiceGate.usingSystemFallback && !state.isIncognito) {
                    add(TopBannerEntry(TopBannerKind.SYSTEM_SPEECH_FALLBACK, strings.voiceInputDesc))
                }
                if (showWarmingPill) {
                    add(TopBannerEntry(TopBannerKind.ENGINE_WARMING, formatGentleStatusBanner(state.engineStatusBanner, strings.isArabic)))
                }
                if (state.isIncognito) {
                    add(TopBannerEntry(TopBannerKind.INCOGNITO_ACTIVE, strings.tempChatActiveBanner))
                }
            }
            val selectedTopKind = selectedTopBannerKindName?.let { name ->
                TopBannerKind.entries.firstOrNull { it.name == name }
            }
            val bannerResolution = remember(bannerCandidates, selectedTopKind) {
                TopBannerPriorityResolver.resolve(bannerCandidates, selectedKind = selectedTopKind)
            }
            PriorityCollapsedTopBannerHost(
                resolution = bannerResolution,
                onSelectKind = { kind -> selectedTopBannerKindName = kind.name },
                renderBanner = { kind ->
                    when (kind) {
                        TopBannerKind.MULTI_AGENT_ACTIVE -> {
                            MultiAgentActiveStrip(
                                snapshot = state.multiAgentSnapshot,
                                onCancelTask = { tid -> vm.cancelAgentTask(tid) },
                                onStopAllBackground = { vm.cancelAllBackgroundAgents() },
                                onResolveUncertain = { tid, confirmed -> vm.resolveUncertainAgentTask(tid, confirmed) },
                                onResumePausedAgents = { vm.resumePausedAgents() },
                                onSetCuaExecutionMode = { mode -> vm.setCuaExecutionMode(mode) },
                                onDismissTeachGuide = { vm.dismissTeachGuideStep() },
                            )
                        }
                        TopBannerKind.SILICON_SANITY -> {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = if (adaptive.isCompactHeight) 2.dp else 4.dp),
                            ) {
                                Row(
                                    modifier = Modifier.padding(
                                        horizontal = 12.dp,
                                        vertical = if (adaptive.isCompactHeight) 4.dp else 8.dp,
                                    ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = state.siliconSanityBanner,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier
                                            .weight(1f)
                                            .semantics { liveRegion = LiveRegionMode.Polite },
                                    )
                                    TextButton(onClick = { vm.dismissSiliconSanityBanner() }) {
                                        Text(strings.gotItLabel)
                                    }
                                }
                            }
                        }
                        TopBannerKind.HISTORY_LOAD_ERROR -> {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = if (adaptive.isCompactHeight) 3.dp else 6.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(
                                        horizontal = 12.dp,
                                        vertical = if (adaptive.isCompactHeight) 4.dp else 6.dp,
                                    ),
                                ) {
                                    Text(
                                        text = state.historyLoadErrorBanner,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { vm.dismissHistoryLoadErrorBanner() }) {
                                        Text(strings.gotItLabel, color = MaterialTheme.colorScheme.onErrorContainer)
                                    }
                                }
                            }
                        }
                        TopBannerKind.CONTEXT_WARNING -> {
                            val warnBg = if (isDark) Color(0xFF231A09) else Color(0xFFFEF3C7)
                            val warnFg = if (isDark) Color(0xFFFDE68A) else Color(0xFF78350F)
                            val warnBorder = if (isDark) Color(0xFFF59E0B).copy(alpha = 0.35f) else Color(0xFFD97706).copy(alpha = 0.45f)
                            val bannerText = if (state.trimmedOlderTurnsCount > 0) {
                                strings.contextWindowTrimmedBanner(
                                    maxCtxLabel = ContextMeter.formatCompact(state.contextMaxTokens),
                                    droppedTurns = state.trimmedOlderTurnsCount,
                                )
                            } else {
                                strings.longChatWarning
                            }
                            Surface(
                                color = warnBg,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, warnBorder),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 6.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            ) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = bannerText,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = warnFg,
                                        modifier = Modifier
                                            .weight(1f, fill = false)
                                            .align(Alignment.CenterVertically),
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        TextButton(
                                            onClick = { vm.compactConversationInPlace() },
                                            enabled = !state.isCompacting && !state.isGenerating,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        ) {
                                            Text(if (state.isCompacting) strings.compactingLabel else strings.compactMemoryAction, fontSize = 12.sp)
                                        }
                                        if (state.trimmedOlderTurnsCount > 0 && !state.showContextWarning) {
                                            TextButton(
                                                onClick = { vm.dismissContextTrimmedNotice() },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            ) {
                                                Text(strings.gotItLabel, fontSize = 12.sp)
                                            }
                                        } else {
                                            TextButton(
                                                onClick = { vm.newChat() },
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                            ) {
                                                Text(strings.newChatShort, fontSize = 12.sp)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        TopBannerKind.SELF_HEAL -> {
                            val localizedSelfHeal = remember(state.selfHealBanner, strings.isArabic) {
                                formatSelfHealBanner(state.selfHealBanner, strings.isArabic)
                            }
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = if (adaptive.isCompactHeight) 3.dp else 6.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(
                                        horizontal = 12.dp,
                                        vertical = if (adaptive.isCompactHeight) 4.dp else 6.dp,
                                    ),
                                ) {
                                    Text(
                                        text = localizedSelfHeal,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { vm.dismissSelfHealBanner() }) {
                                        Text(strings.gotItLabel)
                                    }
                                }
                            }
                        }
                        TopBannerKind.SYSTEM_SPEECH_FALLBACK -> {
                            SystemSpeechNoticeBanner(
                                onDismiss = { chatVoiceGate.dismissSystemFallbackBanner() },
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        }
                        TopBannerKind.ENGINE_WARMING -> {
                            GentleStatusPill(
                                banner = state.engineStatusBanner,
                                onDismiss = { dismissedStatusBanner = state.engineStatusBanner },
                            )
                        }
                        TopBannerKind.INCOGNITO_ACTIVE -> {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.VisibilityOff,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = strings.tempChatActiveBanner,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                },
            )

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
                            onOpenCustomModels = onOpenCustomModels,
                            onToast = onToast,
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                        )
                    } else {
                        EmptyChatStarterView(
                            endpointMode = state.endpointMode,
                            hasStatusBanner = !state.engineStatusBanner.isNullOrBlank() || state.isIncognito,
                            onOpenQuranHifz = { vm.openQuranHifz(state.lastMushafPassage) },
                            onPrefillPrompt = { prefix ->
                                vm.updateComposerText(prefix)
                                runCatching { composerFocusRequester.requestFocus() }
                            },
                        )
                    }
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(scrollLockNestedConnection),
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
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                        ) {
                                            Text(
                                                text = strings.loadEarlierMessages,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        items(
                            items = feedItems,
                            key = { item -> item.key },
                            contentType = { item -> item.contentType },
                        ) { feedItem ->
                            when (feedItem) {
                                is ChatFeedItem.AssistantMarkdownSlice -> {
                                    SelectionContainer {
                                        MarkdownBlocksSliceBody(
                                            blocks = feedItem.blocks,
                                            blockIndexOffset = feedItem.blockOffset,
                                            totalBlockCount = feedItem.totalBlocks,
                                            blockArtifacts = feedItem.blockArtifacts,
                                            isStreaming = false,
                                            onCopyCode = { text ->
                                                copyToClipboardSensitiveAware("message", text)
                                                onToast(if (isArabic) "تم النسخ إلى الحافظة" else "Copied to clipboard")
                                            },
                                            onPreviewArtifact = { art -> vm.openArtifact(art) },
                                            onShareArtifact = { art ->
                                                shareArtifactExternally(
                                                    context = context,
                                                    artifact = art,
                                                    isIncognito = state.isIncognito,
                                                    onToast = onToast,
                                                )
                                            },
                                            modifier = Modifier.padding(horizontal = 2.dp),
                                        )
                                    }
                                }
                                is ChatFeedItem.MessagePart -> {
                                    val msg = feedItem.msg
                                    val idx = feedItem.msgIndex
                                    val isLast = idx == state.messages.lastIndex
                                    val isStreamingMsg = state.isGenerating && isLast && msg.role == "assistant"
                                    val prevUserMsg = if (idx > 0) state.messages.getOrNull(idx - 1)?.takeIf { it.role == "user" } else null
                                    val prevUserHadMedia = prevUserMsg?.let { prev ->
                                        prev.attachments.isNotEmpty() || prev.mediaRefs.isNotEmpty() || prev.attachmentLabels.isNotEmpty()
                                    } == true
                                    val prevUserContent = prevUserMsg?.content.orEmpty()
                                    val showCompactedDividerAfter = feedItem.renderMode != AssistantRenderMode.HEADER_ONLY &&
                                        state.compactedSummary.isNotBlank() &&
                                        state.compactedUpToSeq >= 0 &&
                                        msg.seq == state.compactedUpToSeq

                                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                                        ChatMessageCard(
                                            msg = msg,
                                            isStreaming = isStreamingMsg,
                                            assistantRenderMode = feedItem.renderMode,
                                            activeStreamingFlow = if (isStreamingMsg) vm.activeStreamingMessage else null,
                                            isGeneratingAny = state.isGenerating,
                                            isLatestAssistant = isLast && msg.role == "assistant",
                                            prevUserHadMedia = prevUserHadMedia,
                                            prevUserContent = prevUserContent,
                                            isSpeaking = state.speakingMessageId == msg.id,
                                            showPerformanceStats = state.showPerformanceStats,
                                            onCopy = { text ->
                                                copyToClipboardSensitiveAware("message", text)
                                                onToast(if (isArabic) "تم النسخ إلى الحافظة" else "Copied to clipboard")
                                            },
                                            onRegenerate = { vm.regenerateFrom(msg.id) },
                                            onContinueInterrupted = { vm.continueInterruptedMessage(msg.id) },
                                            onFork = {
                                                vm.forkConversationFrom(msg.id)
                                                onToast(if (isArabic) "تم تفريع المحادثة" else "Branched conversation")
                                            },
                                            onEditUser = { editingMessage = msg },
                                            onShare = { text -> sharePlainText("Harmony Reply", text) },
                                            onFlag = { flaggingMessage = msg },
                                            onToggleSpeak = { vm.toggleSpeakMessage(msg.id, msg.content) },
                                            onOpenPhoto = { ref ->
                                                lightboxMediaRef = ref
                                                lightboxMessageId = msg.id
                                                lightboxIsGenerated = false
                                            },
                                            onOpenGeneratedImage = { ref ->
                                                lightboxMediaRef = ref
                                                lightboxMessageId = msg.id
                                                lightboxIsGenerated = true
                                            },
                                            onCancelImageGen = { vm.cancelImageGeneration() },
                                            onOpenModelsForImagePack = onOpenModels,
                                            imageGenLowRamNotice = if (
                                                HarmonyPackCatalog.isImageGenerationSupportedForRam(
                                                    state.hardwareCompatibility.totalRamBytes,
                                                )
                                            ) {
                                                null
                                            } else {
                                                strings.packImageLowRamNotice(state.hardwareCompatibility.detectedRamGbLabel)
                                            },
                                            onSaveGeneratedImage = { ref ->
                                                scope.launch {
                                                    val ok = MediaCache.saveImageToGallery(context, ref, isAiGenerated = true)
                                                    onToast(
                                                        if (ok) strings.imageGen.savedToGalleryToast else strings.imageGen.saveGalleryFailedToast,
                                                    )
                                                }
                                            },
                                            onShareGeneratedImage = { ref ->
                                                scope.launch {
                                                    val file = MediaCache.copyToShareableTempFile(context, ref)
                                                    if (file != null) {
                                                        runCatching {
                                                            val authority = "${context.packageName}.fileprovider"
                                                            val uri = FileProvider.getUriForFile(context, authority, file)
                                                            val share = Intent(Intent.ACTION_SEND).apply {
                                                                type = MediaCache.mimeTypeForFile(file)
                                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                            }
                                                            context.startActivity(Intent.createChooser(share, strings.artifactShareLabel))
                                                        }.onFailure { onToast(strings.unableToShareImageToast) }
                                                    } else {
                                                        onToast(strings.imageUnavailableToShareToast)
                                                    }
                                                }
                                            },
                                            onEditGeneratedImage = { ref ->
                                                vm.pinGeneratedImageForEdit(ref)
                                                onToast(strings.imageGen.editPinnedToast)
                                                runCatching { composerFocusRequester.requestFocus() }
                                            },
                                            onBrushInpaintGeneratedImage = { ref ->
                                                inpaintCanvasRef = ref
                                            },
                                            upscalingImageRef = state.upscalingImageRef,
                                            onUpscaleGeneratedImage = { ref ->
                                                vm.upscaleGeneratedImage4x(msg.id, ref) { _, toastMsg ->
                                                    onToast(toastMsg)
                                                }
                                            },
                                            onAdjustArabicTypography = { ref, arText, preset, dx, dy ->
                                                vm.reharmonizeArabicImage(
                                                    messageId = msg.id,
                                                    mediaRef = ref,
                                                    arabicText = arText,
                                                    preset = preset,
                                                    offsetNormX = dx,
                                                    offsetNormY = dy,
                                                )
                                                onToast(strings.imageGen.arabicTypographyAppliedToast)
                                            },
                                            onPreviewArtifact = { art -> vm.openArtifact(art) },
                                            onShareArtifact = { art ->
                                                shareArtifactExternally(
                                                    context = context,
                                                    artifact = art,
                                                    isIncognito = state.isIncognito,
                                                    onToast = onToast,
                                                )
                                            },
                                            hasSafWorkspace = state.safWorkspace.isConfigured,
                                            onOpenOfficeFile = { path ->
                                                val file = File(path)
                                                val fmt = OfficeFormat.fromFileName(file.name)
                                                if (file.isFile && fmt != null) {
                                                    runCatching {
                                                        val uri = FileProvider.getUriForFile(
                                                            context,
                                                            "${context.packageName}.fileprovider",
                                                            file,
                                                        )
                                                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                                            setDataAndType(uri, fmt.mimeType)
                                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                        }
                                                        context.startActivity(viewIntent)
                                                    }.onFailure {
                                                        onToast(strings.files.officeDocOpenFailedToast)
                                                    }
                                                } else {
                                                    onToast(strings.files.officeDocOpenFailedToast)
                                                }
                                            },
                                            onShareOfficeFile = { path ->
                                                val file = File(path)
                                                val fmt = OfficeFormat.fromFileName(file.name)
                                                if (file.isFile && fmt != null) {
                                                    runCatching {
                                                        val uri = FileProvider.getUriForFile(
                                                            context,
                                                            "${context.packageName}.fileprovider",
                                                            file,
                                                        )
                                                        val send = Intent(Intent.ACTION_SEND).apply {
                                                            type = fmt.mimeType
                                                            putExtra(Intent.EXTRA_STREAM, uri)
                                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                        }
                                                        context.startActivity(Intent.createChooser(send, file.name))
                                                    }.onFailure {
                                                        onToast(strings.files.officeDocShareFailedToast)
                                                    }
                                                } else {
                                                    onToast(strings.files.officeDocShareFailedToast)
                                                }
                                            },
                                            onSaveOfficeFileToWorkspace = { path ->
                                                val file = File(path)
                                                val fmt = OfficeFormat.fromFileName(file.name)
                                                if (file.isFile && fmt != null) {
                                                    vm.saveStudioFileToSafWorkspace(file, fmt.mimeType) { _, message ->
                                                        onToast(message)
                                                    }
                                                } else {
                                                    onToast(strings.files.officeDocShareFailedToast)
                                                }
                                            },
                                            onOpenSource = { src -> previewSource = src },
                                            onCycleAutoTashkeel = {
                                                val next = vm.cycleAutoTashkeelMode()
                                                onToast(strings.autoTashkeelModeLabel(next))
                                            },
                                            onFollowUpClick = { prompt ->
                                                scrollLock.snapToBottom()
                                                stickToBottom = true
                                                hasUnreadStreamWhileDetached = false
                                                vm.sendMessageWithPrompt(prompt)
                                            },
                                            onQuote = { targetMsg ->
                                                vm.setQuotedReply(targetMsg)
                                                runCatching { composerFocusRequester.requestFocus() }
                                            },
                                            onExpandProcessAnchorHold = {
                                                scrollLock.detachForAnchorHold()
                                                stickToBottom = false
                                            },
                                            onOpenQuranHifz = if (
                                                msg.role == "user" &&
                                                (
                                                    msg.visionGroundingBadge.contains("Mushaf", ignoreCase = true) ||
                                                        msg.visionGroundingBadge.contains("مصحف")
                                                    )
                                            ) {
                                                val msgPassage = QuranWordSpanMapper
                                                    .parseHifzPassageArg(msg.mushafPassageRef)
                                                    ?: state.lastMushafPassage
                                                { vm.openQuranHifz(msgPassage) }
                                            } else {
                                                null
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
                        }
                        item(key = "chat_bottom_sentinel", contentType = "sentinel") {
                            Spacer(Modifier.height(1.dp))
                        }
                    }

                    // Floating scroll-to-bottom pill when user scrolls up during long/streaming chats
                    if (!stickToBottom) {
                        val jumpAction: () -> Unit = {
                            scrollLock.beginProgrammaticScroll()
                            stickToBottom = true
                            hasUnreadStreamWhileDetached = false
                            scope.launch {
                                try {
                                    val totalItems = listState.layoutInfo.totalItemsCount
                                    if (totalItems > 0) {
                                        listState.animateScrollToItem(totalItems - 1)
                                    } else if (state.messages.isNotEmpty()) {
                                        listState.scrollToItem(state.messages.lastIndex, scrollOffset = Int.MAX_VALUE)
                                    }
                                } finally {
                                    scrollLock.endProgrammaticScroll()
                                }
                            }
                        }
                        if (state.isGenerating) {
                            Surface(
                                onClick = jumpAction,
                                shape = RoundedCornerShape(24.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                tonalElevation = 3.dp,
                                shadowElevation = 4.dp,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(8.dp)
                                    .heightIn(min = 48.dp)
                                    .semantics {
                                        contentDescription = strings.streamingNewOutputDesc
                                    },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ArrowDownward,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = strings.jumpToLatestLabel,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                    )
                                    if (hasUnreadStreamWhileDetached) {
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.primary),
                                        )
                                    }
                                }
                            }
                        } else {
                            SmallFloatingActionButton(
                                onClick = jumpAction,
                                shape = CircleShape,
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ArrowDownward,
                                    contentDescription = strings.scrollToBottomDesc,
                                )
                            }
                        }
                    }
                }
            }

            // Wave-D2 UX #3: Single calm live activity pill during generation (isolated streaming flow -> 0 ChatScreen recompositions)
            if (state.isGenerating || state.isCompacting || state.waraqaOcrRunning || state.readingDocumentName != null) {
                ActiveLiveActivityPillHost(
                    state = state,
                    activeStreamingFlow = vm.activeStreamingMessage,
                    onClick = {
                        scrollLock.beginProgrammaticScroll()
                        stickToBottom = true
                        hasUnreadStreamWhileDetached = false
                        scope.launch {
                            try {
                                val totalItems = listState.layoutInfo.totalItemsCount
                                if (totalItems > 0) listState.animateScrollToItem(totalItems - 1)
                            } finally {
                                scrollLock.endProgrammaticScroll()
                            }
                        }
                    },
                )
            }

            // Wave-D2 UX #6: Non-blocking contextual approval bottom cards anchored above composer so users can still read the conversation above!
            state.pendingMcpApproval?.let { req ->
                McpToolApprovalBottomCard(
                    request = req,
                    onChoose = { choice -> vm.resolveMcpApproval(choice, expectedRequestId = req.requestId) },
                )
            }
            state.pendingMcpElicitation?.let { req ->
                McpElicitationBottomCard(
                    request = req,
                    onRespond = { response -> vm.resolveMcpElicitation(response, expectedRequestId = req.requestId) },
                )
            }
            state.multiAgentSnapshot.pendingWebApproval?.let { approval ->
                AgentWebActionApprovalBottomCard(
                    approval = approval,
                    onResolve = { ok -> vm.resolvePendingWebApproval(ok) },
                )
            }

            // Ultra-clean 4-icon flagship composer bar
            UnifiedComposerBar(
                state = state,
                streamingContextUsedTokensFlow = vm.streamingContextUsedTokens,
                focusRequester = composerFocusRequester,
                voiceAvailable = voiceAvailable,
                onTextChange = { vm.updateComposerTextFromIme(it) },
                onAttachImageUri = { uri -> vm.attachImageUri(uri) },
                onOpenAttachSheet = { showAttachSheet = true },
                onTakePhoto = { launchFullResCamera() },
                onRemoveAttachment = { idx -> vm.removeAttachment(idx) },
                onRemoveDocument = { idx -> vm.removePendingDocument(idx) },
                onOpenAttachment = { ref -> lightboxMediaRef = ref },
                onQuickPhotoPrompt = { prompt ->
                    snapStickToBottom()
                    vm.sendMessageWithPrompt(prompt)
                },
                onExtractArabicOcr = {
                    vm.extractArabicTextFromPendingImages()
                },
                onVoiceInput = {
                    requireVoiceConsent {
                        if (!voiceAvailable) {
                            onToast(strings.voiceInputUnavailableToast)
                        } else {
                            chatVoiceGate.requestVoiceLaunch()
                        }
                    }
                },
                onOpenLiveVoice = {
                    requireVoiceConsent { vm.openLiveVoice() }
                },
                onClearAgentMode = { vm.setAgentMode(AgentMode.OFF) },
                onToggleReadLink = { url ->
                    if (state.singleLinkUrlToRead == url) {
                        vm.toggleReadLinkUrl(url)
                    } else {
                        requireWebResearchConsent { vm.toggleReadLinkUrl(url) }
                    }
                },
                onSlashCommand = { cmd ->
                    when (cmd) {
                        SlashCommand.LIVE -> {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            vm.updateComposerText("")
                            requireVoiceConsent { vm.openLiveVoice() }
                        }
                        SlashCommand.HIFZ -> {
                            focusManager.clearFocus(force = true)
                            keyboardController?.hide()
                            vm.updateComposerText("")
                            vm.openQuranHifz(state.lastMushafPassage)
                        }
                        SlashCommand.SNAP -> {
                            vm.updateComposerText("")
                            launchFullResCamera()
                        }
                        SlashCommand.SEARCH -> {
                            vm.updateComposerText("")
                            requireWebResearchConsent {
                                vm.setAgentMode(AgentMode.WEB_SEARCH)
                                runCatching { composerFocusRequester.requestFocus() }
                            }
                        }
                        SlashCommand.RESEARCH -> {
                            vm.updateComposerText("")
                            requireWebResearchConsent {
                                vm.setAgentMode(AgentMode.DEEP_RESEARCH)
                                runCatching { composerFocusRequester.requestFocus() }
                            }
                        }
                        SlashCommand.TEAM -> {
                            vm.updateComposerText("")
                            vm.setAgentMode(AgentMode.SERIAL_TEAM)
                            runCatching { composerFocusRequester.requestFocus() }
                        }
                        SlashCommand.COMPACT -> {
                            vm.updateComposerText("")
                            if (state.messages.size < ConversationCompactor.DEFAULT_KEEP_RECENT_COUNT + 2) {
                                onToast(strings.alreadyCompactToast)
                            } else {
                                vm.compactConversationInPlace()
                                onToast(strings.compactingToast)
                            }
                        }
                        SlashCommand.WEBSITE -> {
                            vm.updateComposerText(strings.websiteSlashPrefix)
                            runCatching { composerFocusRequester.requestFocus() }
                        }
                        SlashCommand.TRANSLATE -> {
                            if (state.pendingAttachments.isNotEmpty()) {
                                vm.updateComposerText("")
                                snapStickToBottom()
                                vm.sendMessageWithPrompt(HarmonyViewModel.QUICK_PHOTO_TRANSLATE_PROMPT)
                            } else {
                                vm.updateComposerText(strings.translateSlashPrefix)
                                runCatching { composerFocusRequester.requestFocus() }
                            }
                        }
                        SlashCommand.NEW -> {
                            vm.newChat()
                        }
                    }
                },
                onNewChat = {
                    if (state.isIncognito && state.messages.isNotEmpty()) {
                        pendingIncognitoWipeAction = "new"
                    } else {
                        vm.newChat()
                    }
                },
                onSelectImagePackMode = { packId -> vm.selectImagePackMode(packId) },
                onSend = {
                    val parsedSlash = parseTypedSlashCommand(state.composerText)
                    if (parsedSlash != null && state.pendingDocuments.isEmpty()) {
                        val (cmd, arg) = parsedSlash
                        when (cmd) {
                            SlashCommand.LIVE -> {
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                vm.updateComposerText("")
                                requireVoiceConsent { vm.openLiveVoice() }
                            }
                            SlashCommand.HIFZ -> {
                                focusManager.clearFocus(force = true)
                                keyboardController?.hide()
                                vm.updateComposerText("")
                                val parsedPassage = QuranWordSpanMapper.parseHifzPassageArg(arg) ?: state.lastMushafPassage
                                vm.openQuranHifz(parsedPassage)
                            }
                            SlashCommand.SNAP -> {
                                vm.updateComposerText("")
                                launchFullResCamera()
                            }
                            SlashCommand.NEW -> {
                                vm.updateComposerText("")
                                if (state.isIncognito && state.messages.isNotEmpty()) {
                                    pendingIncognitoWipeAction = "new"
                                } else {
                                    vm.newChat()
                                }
                            }
                            SlashCommand.COMPACT -> {
                                vm.updateComposerText("")
                                if (state.messages.size < ConversationCompactor.DEFAULT_KEEP_RECENT_COUNT + 2) {
                                    onToast(strings.alreadyCompactToast)
                                } else {
                                    vm.compactConversationInPlace()
                                    onToast(strings.compactingToast)
                                }
                            }
                            SlashCommand.SEARCH -> {
                                vm.updateComposerText("")
                                requireWebResearchConsent {
                                    vm.setAgentMode(AgentMode.WEB_SEARCH)
                                    if (arg.isNotBlank()) {
                                        snapStickToBottom()
                                        vm.sendMessageWithPrompt(arg)
                                    } else {
                                        runCatching { composerFocusRequester.requestFocus() }
                                    }
                                }
                            }
                            SlashCommand.RESEARCH -> {
                                vm.updateComposerText("")
                                requireWebResearchConsent {
                                    vm.setAgentMode(AgentMode.DEEP_RESEARCH)
                                    if (arg.isNotBlank()) {
                                        snapStickToBottom()
                                        vm.sendMessageWithPrompt(arg)
                                    } else {
                                        runCatching { composerFocusRequester.requestFocus() }
                                    }
                                }
                            }
                            SlashCommand.TEAM -> {
                                vm.updateComposerText("")
                                vm.setAgentMode(AgentMode.SERIAL_TEAM)
                                if (arg.isNotBlank()) {
                                    snapStickToBottom()
                                    vm.sendMessageWithPrompt(arg)
                                } else {
                                    runCatching { composerFocusRequester.requestFocus() }
                                }
                            }
                            SlashCommand.WEBSITE -> {
                                if (arg.isNotBlank()) {
                                    vm.updateComposerText("")
                                    snapStickToBottom()
                                    vm.sendMessageWithPrompt("${strings.websiteSlashPrefix}$arg")
                                } else {
                                    vm.updateComposerText(strings.websiteSlashPrefix)
                                    runCatching { composerFocusRequester.requestFocus() }
                                }
                            }
                            SlashCommand.TRANSLATE -> {
                                if (arg.isNotBlank()) {
                                    vm.updateComposerText("")
                                    snapStickToBottom()
                                    vm.sendMessageWithPrompt("${strings.translateSlashPrefix}$arg")
                                } else if (state.pendingAttachments.isNotEmpty()) {
                                    vm.updateComposerText("")
                                    snapStickToBottom()
                                    vm.sendMessageWithPrompt(HarmonyViewModel.QUICK_PHOTO_TRANSLATE_PROMPT)
                                } else {
                                    vm.updateComposerText(strings.translateSlashPrefix)
                                    runCatching { composerFocusRequester.requestFocus() }
                                }
                            }
                        }
                    } else {
                        snapStickToBottom()
                        vm.sendMessage()
                    }
                },
                onQueueNext = { vm.queueFollowUpPrompt() },
                onSteerNow = {
                    snapStickToBottom()
                    vm.steerWithPrompt()
                },
                onSteerQueued = { id ->
                    snapStickToBottom()
                    vm.steerQueuedPrompt(id)
                },
                onEditQueued = { id -> vm.editQueuedPrompt(id) },
                onRemoveQueued = { id -> vm.removeQueuedPrompt(id) },
                onRevokeAutoApprove = {
                    vm.revokeSessionAutoApprove()
                    onToast(strings.autoApprovingRevokedToast)
                },
                onClearQuote = { vm.clearQuotedReply() },
                onAbort = { vm.abortGeneration() },
            )
        }

        // Expanded (>= 840dp) 50/50 split-pane Live HTML Preview alongside Chat
        val splitArtifact = state.activeArtifact
        if (adaptive.useSplitPreview && splitArtifact != null) {
            VerticalDivider(
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outlineVariant,
            )
            LiveArtifactPaneContent(
                artifact = splitArtifact,
                onDismiss = { vm.closeArtifact() },
                onAskQwenToFix = { art, err ->
                    snapStickToBottom()
                    vm.askQwenToFixArtifact(art, err)
                },
                isIncognito = state.isIncognito,
                onToast = onToast,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight(),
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
                showDeveloperControls = state.showPerformanceStats,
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
                onCompactMemory = {
                    showAnswerStyleSheet = false
                    vm.compactConversationInPlace()
                    onToast(strings.compactingToast)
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
                onPickFile = {
                    showAttachSheet = false
                    runCatching { filePicker.launch(arrayOf("*/*")) }
                        .onFailure {
                            onToast(if (isArabic) "منتقي الملفات غير متاح على هذا الجهاز" else "File picker unavailable on this device")
                        }
                },
                onImportAudioNote = {
                    showAttachSheet = false
                    runCatching {
                        audioNotePicker.launch(com.harmony.qwen4.data.OfflineAudioOrchestrator.buildSafAudioPickerMimeTypes())
                    }.onFailure {
                        onToast(if (isArabic) "منتقي الملفات الصوتية غير متاح على هذا الجهاز" else "Audio picker unavailable on this device")
                    }
                },
                onSelectAgentMode = { mode ->
                    showAttachSheet = false
                    if (mode == AgentMode.WEB_SEARCH || mode == AgentMode.DEEP_RESEARCH) {
                        requireWebResearchConsent {
                            vm.setAgentMode(mode)
                            runCatching { composerFocusRequester.requestFocus() }
                        }
                    } else {
                        vm.setAgentMode(mode)
                        runCatching { composerFocusRequester.requestFocus() }
                    }
                },
                onOpenCreativeStudio = {
                    showAttachSheet = false
                    showCreativeStudioSheet = true
                },
                onOpenLiveBrowserCua = {
                    showAttachSheet = false
                    if (state.isIncognito) {
                        onToast(strings.liveBrowserIncognitoBlockedToast)
                    } else {
                        requireWebResearchConsent {
                            vm.openLiveBrowserCua(
                                initialGoal = state.composerText,
                                autoStartVoice = false,
                            )
                        }
                    }
                },
            )
        }
    }

    // Visible In-App Live Browser CUA powered by local Qwen4-35B + @page-agent/page-controller (MIT)
    if (state.showLiveBrowserCua) {
        LiveBrowserCuaDialog(
            initialGoal = state.liveBrowserInitialGoal,
            autoStartVoice = state.liveBrowserAutoStartVoice,
            vm = vm,
            onToast = onToast,
            onDismiss = { vm.closeLiveBrowserCua() },
        )
    }

    // Day-One Offline Creative Studio Modal Sheet (Slide -> Editable PPTX & Picture -> Live Code)
    if (showCreativeStudioSheet) {
        val studioSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showCreativeStudioSheet = false },
            sheetState = studioSheetState,
            containerColor = MaterialTheme.colorScheme.surface,
            modifier = Modifier.statusBarsPadding(),
        ) {
            CreativeStudioSheetContent(
                state = state,
                vm = vm,
                onToast = onToast,
                onDismiss = { showCreativeStudioSheet = false },
            )
        }
    }

    flaggingMessage?.let { target ->
        FlagOutputDialog(
            modality = if (target.generatedImageRefs.isNotEmpty()) {
                FlagReportStore.Modality.IMAGE
            } else {
                FlagReportStore.Modality.CHAT
            },
            isIncognito = state.isIncognito,
            onDismiss = { flaggingMessage = null },
            onSubmit = { category, note, redact ->
                vm.flagAssistantMessage(target.id, category, note, redact)
                flaggingMessage = null
                onToast(
                    when {
                        state.isIncognito && redact -> strings.reportIncognitoHiddenToast
                        state.isIncognito -> strings.reportIncognitoNotedToast
                        else -> strings.flagSavedToast
                    },
                )
            },
        )
    }

    if (flaggingOcrPreview && state.waraqaOcrPreview != null) {
        FlagOutputDialog(
            modality = FlagReportStore.Modality.OCR,
            isIncognito = state.isIncognito,
            onDismiss = { flaggingOcrPreview = false },
            onSubmit = { category, note, redact ->
                vm.flagWaraqaOcrPreview(category, note, redact)
                flaggingOcrPreview = false
                onToast(
                    when {
                        state.isIncognito && redact -> strings.reportIncognitoHiddenToast
                        state.isIncognito -> strings.reportIncognitoNotedToast
                        redact -> strings.reportOcrHiddenToast
                        else -> strings.flagSavedToast
                    },
                )
            },
        )
    }

    editingMessage?.let { target ->
        EditPromptDialog(
            initialText = target.content,
            isIncognito = state.isIncognito,
            onDismiss = { editingMessage = null },
            onConfirm = { newText ->
                editingMessage = null
                snapStickToBottom()
                vm.editAndResend(target.id, newText)
            },
        )
    }

    if (showCompactedSummaryDialog && state.compactedSummary.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { showCompactedSummaryDialog = false },
            title = { Text(strings.compactedMemoryDialogTitle) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = state.compactedSummary,
                        style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showCompactedSummaryDialog = false }) {
                    Text(strings.closeLabel)
                }
            },
        )
    }

    lightboxMediaRef?.let { ref ->
        val targetMsg = lightboxMessageId?.let { id -> state.messages.firstOrNull { it.id == id } }
        PhotoLightboxDialog(
            refOrDataUri = ref,
            isAiGenerated = lightboxIsGenerated,
            onDismiss = {
                lightboxMediaRef = null
                lightboxMessageId = null
                lightboxIsGenerated = false
            },
            onEditFix = if (lightboxIsGenerated) {
                {
                    lightboxMediaRef = null
                    lightboxMessageId = null
                    lightboxIsGenerated = false
                    vm.pinGeneratedImageForEdit(ref)
                    onToast(strings.imageGen.editPinnedToast)
                    runCatching { composerFocusRequester.requestFocus() }
                }
            } else {
                null
            },
            onBrushInpaint = {
                lightboxMediaRef = null
                lightboxMessageId = null
                lightboxIsGenerated = false
                inpaintCanvasRef = ref
            },
            onReportImage = if (lightboxIsGenerated && targetMsg != null) {
                {
                    lightboxMediaRef = null
                    lightboxMessageId = null
                    lightboxIsGenerated = false
                    flaggingMessage = targetMsg
                }
            } else {
                null
            },
            onToast = onToast,
        )
    }

    inpaintCanvasRef?.let { canvasRef ->
        Flux2InpaintEditorDialog(
            canvasMediaRef = canvasRef,
            initialSnapbackLock = state.flux2SnapbackLockEnabled,
            initialFacefix = state.flux2FacefixEnabled,
            initialDiffDiffusion = state.flux2DiffDiffusionEnabled,
            onDismiss = { inpaintCanvasRef = null },
            onApplyInpaint = { promptText, strokes, w, h, denoise, featherPx, snapback, diffDiff, facefix ->
                inpaintCanvasRef = null
                snapStickToBottom()
                vm.startFlux2BrushInpaint(
                    canvasMediaRef = canvasRef,
                    prompt = promptText,
                    strokes = strokes,
                    canvasWidth = w,
                    canvasHeight = h,
                    denoiseStrength = denoise,
                    maskFeatherPx = featherPx,
                    snapbackLock = snapback,
                    diffDiffusion = diffDiff,
                    facefixEnabled = facefix,
                )
                onToast(strings.imageGen.flux2InpaintStartedToast)
            },
        )
    }

    if (!adaptive.useSplitPreview) {
        state.activeArtifact?.let { artifact ->
            val canvasBlock = remember(artifact) { LiveCanvasSandboxPolicy.fromWebArtifact(artifact) }
            if (canvasBlock != null) {
                LiveCanvasSheet(
                    block = canvasBlock,
                    onDismiss = { vm.closeArtifact() },
                    sourceArtifact = artifact,
                    onAskQwenToFix = { art, err ->
                        snapStickToBottom()
                        vm.askQwenToFixArtifact(art, err)
                    },
                    isIncognito = state.isIncognito,
                    onToast = onToast,
                )
            } else {
                LiveArtifactDialog(
                    artifact = artifact,
                    onDismiss = { vm.closeArtifact() },
                    onAskQwenToFix = { art, err ->
                        snapStickToBottom()
                        vm.askQwenToFixArtifact(art, err)
                    },
                    isIncognito = state.isIncognito,
                    onToast = onToast,
                )
            }
        }
    }

    if (state.showLiveVoice) {
        LiveVoiceDialog(
            state = state,
            vm = vm,
            onToast = onToast,
            onDismiss = { vm.closeLiveVoice() },
            onOpenModels = {
                vm.closeLiveVoice()
                onOpenModels()
            },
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
                            onToast(strings.couldNotOpenBrowserToast)
                        }
                    }
                },
            )
        }
    }

    state.waraqaOcrPreview?.let { ocrPreview ->
        val ocrSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { vm.dismissWaraqaOcrPreview() },
            sheetState = ocrSheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Description,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = strings.waraqaOcrResultTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = ocrPreview.badgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(
                        onClick = { vm.dismissWaraqaOcrPreview() },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = strings.closeLabel)
                    }
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .sizeIn(maxHeight = 280.dp),
                ) {
                    SelectionContainer {
                        Text(
                            text = ocrPreview.extractedText,
                            style = MaterialTheme.typography.bodyMedium.copy(
                                textDirection = TextDirection.Content,
                            ),
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(14.dp),
                        )
                    }
                }
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            copyToClipboardSensitiveAware("ocr", ocrPreview.extractedText)
                            onToast(strings.waraqaOcrCopiedToast)
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(strings.waraqaOcrCopyBtn, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = {
                            sharePlainText(strings.waraqaOcrResultTitle, ocrPreview.extractedText)
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Default.Share,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(strings.waraqaOcrShareBtn, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = {
                            vm.attachWaraqaOcrPreviewToChat()
                            onToast(strings.waraqaOcrAttachedToast)
                        },
                    ) {
                        Text(strings.waraqaOcrAttachBtn, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = { flaggingOcrPreview = true },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .semantics { contentDescription = strings.reportOcrDesc },
                    ) {
                        Icon(
                            imageVector = Icons.Default.Flag,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(strings.reportOcrLabel, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (ocrPreview.sourceImageRef.isNotBlank()) {
                    OutlinedButton(
                        enabled = !ocrPreview.exportingPdf,
                        onClick = {
                            vm.exportWaraqaOcrPreviewToSearchablePdf { res ->
                                if (res.ok && res.pdfFile != null) {
                                    val pdfUri = runCatching {
                                        FileProvider.getUriForFile(
                                            context,
                                            "${context.packageName}.fileprovider",
                                            res.pdfFile,
                                        )
                                    }.getOrNull()
                                    if (pdfUri != null) {
                                        val sharePdf = Intent(Intent.ACTION_SEND).apply {
                                            type = "application/pdf"
                                            putExtra(Intent.EXTRA_STREAM, pdfUri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        runCatching {
                                            context.startActivity(
                                                Intent.createChooser(
                                                    sharePdf,
                                                    if (strings.isArabic) "تصدير PDF عربي قابل للبحث" else "Export Searchable Arabic PDF",
                                                ),
                                            )
                                        }
                                    }
                                    val pdfKb = (res.byteSize / 1024L).coerceAtLeast(1L)
                                    onToast(
                                        if (strings.isArabic) {
                                            "تم تصدير \u2066PDF\u2069 قابل للبحث (${strings.formatKbSize(pdfKb)})"
                                        } else {
                                            "Exported Searchable Arabic PDF (${strings.formatKbSize(pdfKb)})"
                                        },
                                    )
                                } else {
                                    onToast(
                                        res.error.ifBlank {
                                            if (strings.isArabic) "تصدير \u2066PDF\u2069 العربي غير متاح" else "Searchable Arabic PDF export unavailable"
                                        },
                                    )
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Download,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (ocrPreview.exportingPdf) {
                                if (strings.isArabic) "جاري تصدير PDF عربي…" else "Exporting Searchable Arabic PDF…"
                            } else {
                                if (strings.isArabic) "تصدير PDF عربي قابل للبحث" else "Export Searchable Arabic PDF"
                            },
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }

    state.activeVoiceNoteTranscript?.let { note ->
        val isArabic = strings.isArabic
        val subSecondTimestamps = remember(note.segments) {
            AsrHotwordPolicy.hasSubSecondWordTimestamps(note.segments)
        }
        val searchHits = remember(note.segments, state.voiceNoteSearchQuery) {
            VoiceNoteSegmentSearch.search(note.segments, state.voiceNoteSearchQuery)
        }
        val hitByIndex = remember(searchHits) { searchHits.associateBy { it.segmentIndex } }
        ModalBottomSheet(
            onDismissRequest = { vm.dismissActiveVoiceNote() },
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isArabic) "بحث الملاحظة الصوتية بالوقت" else "Timestamped Voice Note Search",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = "${note.displayName} · ${note.segments.size} ${if (isArabic) "مقطع" else "segments"}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = { vm.dismissActiveVoiceNote() },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = strings.closeLabel)
                    }
                }
                DynamicBidiInputScope(state.voiceNoteSearchQuery) { inputDir ->
                    OutlinedTextField(
                        value = state.voiceNoteSearchQuery,
                        onValueChange = { vm.updateVoiceNoteSearchQuery(it) },
                        label = { Text(if (isArabic) "ابحث داخل النص الصوتي…" else "Search transcript segments…") },
                        textStyle = dynamicInputTextStyle(inputDir),
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                val visibleIndices = remember(note.segments, state.voiceNoteSearchQuery, searchHits) {
                    if (state.voiceNoteSearchQuery.isBlank()) {
                        note.segments.indices.toList()
                    } else {
                        searchHits.map { it.segmentIndex }
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .sizeIn(maxHeight = 280.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (visibleIndices.isEmpty()) {
                        Text(
                            text = if (isArabic) "لا توجد مقاطع مطابقة." else "No matching timestamped segments.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        visibleIndices.forEach { segIdx ->
                            val seg = note.segments[segIdx]
                            val hit = hitByIndex[segIdx]
                            val selected = state.voiceNoteSelectedTimestampMs == seg.startMs
                            val highlightBg = MaterialTheme.colorScheme.primaryContainer
                            val highlightFg = MaterialTheme.colorScheme.onPrimaryContainer
                            Surface(
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                                },
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .semantics(mergeDescendants = true) {
                                        role = Role.Button
                                        this.selected = selected
                                    }
                                    .clickable {
                                        vm.jumpVoiceNoteToTimestamp(seg.startMs)
                                        onToast(
                                            "${AsrHotwordPolicy.formatTimestampMs(seg.startMs, subSecond = subSecondTimestamps)} · ${seg.text.take(48)}",
                                        )
                                    },
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                                        shape = RoundedCornerShape(8.dp),
                                    ) {
                                        Text(
                                            text = AsrHotwordPolicy.formatTimestampMs(seg.startMs, subSecond = subSecondTimestamps),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                                fontWeight = FontWeight.SemiBold,
                                            ),
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                    }
                                    val annotated = remember(seg.text, hit, highlightBg, highlightFg) {
                                        buildAnnotatedString {
                                            if (hit != null && hit.matchStartChar in 0 until hit.matchEndChar && hit.matchEndChar <= seg.text.length) {
                                                append(seg.text.substring(0, hit.matchStartChar))
                                                withStyle(
                                                    SpanStyle(
                                                        background = highlightBg,
                                                        color = highlightFg,
                                                        fontWeight = FontWeight.Bold,
                                                    ),
                                                ) {
                                                    append(seg.text.substring(hit.matchStartChar, hit.matchEndChar))
                                                }
                                                append(seg.text.substring(hit.matchEndChar))
                                            } else {
                                                append(seg.text)
                                            }
                                        }
                                    }
                                    Text(
                                        text = annotated,
                                        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                                        modifier = Modifier.weight(1f),
                                    )
                                    Icon(
                                        imageVector = Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { vm.stopVoiceNotePreviewPlayback() },
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isArabic) "إيقاف" else "Stop", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(
                        onClick = {
                            val tsText = AsrHotwordPolicy.exportTimestampedTranscript(
                                segments = note.segments,
                                includeSubSecond = subSecondTimestamps,
                            ).ifBlank { note.transcript }
                            copyToClipboardSensitiveAware("timestamped_transcript", tsText)
                            onToast(if (isArabic) "تم نسخ النص مع التوقيت" else "Timestamped transcript copied")
                        },
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(strings.voiceNoteCopyWithTimestampsBtn, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    Button(
                        onClick = {
                            copyToClipboardSensitiveAware("transcript", note.transcript)
                            onToast(if (isArabic) "تم نسخ النص" else "Transcript copied")
                        },
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (isArabic) "نسخ الكل" else "Copy All", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    OfflineSpeechGateDialogs(controller = chatVoiceGate)

    state.pendingMcpTofuMismatch?.let { mismatch ->
        McpTofuRetrustDialog(
            mismatch = mismatch,
            onRetrust = { vm.retrustMcpTofuPin(mismatch) },
            onBlock = { vm.dismissMcpTofuMismatch() },
        )
    }

    pendingIncognitoWipeAction?.let { action ->
        AlertDialog(
            onDismissRequest = { pendingIncognitoWipeAction = null },
            title = {
                Text(
                    if (isArabic) "مسح المحادثة المؤقتة؟" else "Clear Temporary Chat?",
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        if (isArabic) {
                            "المحادثات المؤقتة لا تُحفظ على الجهاز. هل تريد مسح هذه المحادثة والمتابعة؟"
                        } else {
                            "Temporary chats are never saved to history. Clear this conversation and continue?"
                        },
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingIncognitoWipeAction = null }) {
                    Text(strings.cancelLabel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingIncognitoWipeAction = null
                        if (action == "exit") vm.toggleIncognitoChat() else vm.newChat()
                    },
                ) {
                    Text(strings.continueLabel, color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }

    pendingConsentRequest?.let { (consentType, onAccepted) ->
        val (title, body, confirm, cancel) = strings.consentCopy(consentType)
        AlertDialog(
            onDismissRequest = { pendingConsentRequest = null },
            title = { Text(title) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(body)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConsentRequest = null }) {
                    Text(cancel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingConsentRequest = null
                        vm.acceptFeatureConsent(consentType)
                        onAccepted()
                    },
                ) {
                    Text(confirm)
                }
            },
        )
    }
}

@Composable
private fun MinimalChatTopBar(
    state: HarmonyUiState,
    swiftActive: Boolean,
    showHistoryButton: Boolean = true,
    onOpenHistory: () -> Unit,
    onOpenStyleSheet: () -> Unit,
    onToggleIncognito: () -> Unit,
    onNewChat: () -> Unit,
) {
    val isDark = LocalHarmonyDarkTheme.current
    val strings = LocalAppStrings.current
    val isByom = state.activeCustomProfileId.isNotBlank()
    val emblemColor = when {
        state.isIncognito -> MaterialTheme.colorScheme.secondary
        state.endpointMode == EndpointMode.DEMO_REPLAY -> MaterialTheme.colorScheme.tertiary
        isByom -> MaterialTheme.colorScheme.tertiary
        swiftActive -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.primary
    }
    val modelLabel = when {
        state.isIncognito -> strings.tempChatTag
        state.endpointMode == EndpointMode.DEMO_REPLAY -> strings.previewTag
        state.endpointMode == EndpointMode.CUSTOM_URL -> strings.remoteTag
        swiftActive && state.showPerformanceStats -> "Qwen4 · Swift"
        else -> "Qwen4"
    }
    val pillBg = if (isDark) Color(0xFF121419) else MaterialTheme.colorScheme.surface

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showHistoryButton) {
            IconButton(
                onClick = onOpenHistory,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Menu,
                    contentDescription = strings.menuDesc,
                    tint = MaterialTheme.colorScheme.onBackground,
                )
            }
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
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(50))
                    .semantics(mergeDescendants = true) {
                        role = Role.Button
                        contentDescription = "$modelLabel, ${strings.answerStyleTitle}"
                    }
                    .clickable(onClick = onOpenStyleSheet),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    HarmonyEmblem(
                        modifier = Modifier.size(16.dp),
                        accentColor = emblemColor,
                    )
                    Text(
                        text = modelLabel,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        IconButton(
            onClick = onToggleIncognito,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = if (state.isIncognito) Icons.Filled.VisibilityOff else Icons.Outlined.VisibilityOff,
                contentDescription = strings.tempChatToggleDesc,
                tint = if (state.isIncognito) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.width(4.dp))

        IconButton(
            onClick = onNewChat,
            modifier = Modifier.size(48.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.EditNote,
                contentDescription = strings.newChatDesc,
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}

/**
 * Formats the endpoint address suffix for the opt-in Live Performance HUD pill:
 * - [EndpointMode.LOCAL_NPU]: local engine port (`":8080"`).
 * - [EndpointMode.CUSTOM_URL]: sanitized active `host:port` (or `host` when default port),
 *   stripping credentials/query/path and hiding unused local `:8080` when blank/unparseable.
 * - [EndpointMode.DEMO_REPLAY]: empty (no local port active).
 */
internal fun formatPerformanceHudEndpointTag(
    endpointMode: EndpointMode,
    localPort: Int,
    customEndpointUrl: String,
): String = when (endpointMode) {
    EndpointMode.LOCAL_NPU -> ":$localPort"
    EndpointMode.DEMO_REPLAY -> ""
    EndpointMode.CUSTOM_URL -> {
        val trimmed = customEndpointUrl.trim()
        if (trimmed.isEmpty()) {
            ""
        } else {
            val candidate = if ("://" in trimmed) trimmed else "https://$trimmed"
            val parsed = runCatching { java.net.URI(candidate) }.getOrNull()
            val host = parsed?.host?.trim().orEmpty()
            val port = parsed?.port ?: -1
            when {
                host.isEmpty() -> ""
                port > 0 -> "$host:$port"
                else -> host
            }
        }
    }
}

internal fun formatPerformanceHudMetricsLine(
    endpointMode: EndpointMode,
    localPort: Int,
    customEndpointUrl: String,
    tpsStr: String,
    ttftStr: String,
    ctxStr: String,
    specSuffix: String,
): String {
    val endpointTag = formatPerformanceHudEndpointTag(
        endpointMode = endpointMode,
        localPort = localPort,
        customEndpointUrl = customEndpointUrl,
    )
    val endpointSuffix = if (endpointTag.isNotEmpty()) " • $endpointTag" else ""
    return isolateLtr("$tpsStr • TTFT $ttftStr • Ctx $ctxStr$endpointSuffix$specSuffix")
}

@Composable
private fun OptInPerformanceHudPill(
    state: HarmonyUiState,
    streamingContextUsedTokensFlow: StateFlow<Int?>? = null,
) {
    val strings = LocalAppStrings.current
    val liveContextUsed = if (streamingContextUsedTokensFlow != null) {
        streamingContextUsedTokensFlow.collectAsStateWithLifecycle().value
    } else {
        null
    }
    val effectiveContextUsed = liveContextUsed ?: state.contextUsedTokens
    val tel = state.telemetry
    val isNpu = tel.backend.contains("dsp", ignoreCase = true) || tel.backend.contains("hexagon", ignoreCase = true)
    val backendLabel = when {
        state.endpointMode == EndpointMode.DEMO_REPLAY -> if (strings.isArabic) "معاينة" else "Preview"
        state.endpointMode == EndpointMode.CUSTOM_URL -> {
            if (state.customEndpointUrl.trim().startsWith("http://", ignoreCase = true)) "HTTP" else "HTTPS"
        }
        !tel.running -> if (strings.isArabic) "استعداد" else "Standby"
        isNpu -> "NPU"
        else -> "CPU"
    }
    val tpsStr = if (tel.lastWriteTps > 0.05) String.format(Locale.US, "%.1f tok/s", tel.lastWriteTps) else "-- tok/s"
    val ttftStr = state.lastTtftMs?.let { "${it}ms" } ?: "--"
    val ctxStr = "${ContextMeter.formatCompact(effectiveContextUsed)}/${ContextMeter.formatCompact(state.contextMaxTokens)}"
    val specSuffix = tel.formatSpecTelemetryCompact().let { if (it.isNotEmpty()) " • $it" else "" }
    val metricsPart = formatPerformanceHudMetricsLine(
        endpointMode = state.endpointMode,
        localPort = state.port,
        customEndpointUrl = state.customEndpointUrl,
        tpsStr = tpsStr,
        ttftStr = ttftStr,
        ctxStr = ctxStr,
        specSuffix = specSuffix,
    )

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
    ) {
        Text(
            text = "$backendLabel • $metricsPart",
            style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Content),
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun GentleStatusPill(
    banner: String,
    onDismiss: () -> Unit = {},
) {
    val strings = LocalAppStrings.current
    val stageNum = remember(banner) {
        when {
            banner.startsWith("1/4") -> 1
            banner.startsWith("2/4") -> 2
            banner.startsWith("3/4") -> 3
            banner.startsWith("4/4") -> 4
            else -> 0
        }
    }
    val friendlyText = remember(banner, stageNum, strings.isArabic) {
        if (stageNum in 1..3) {
            if (strings.isArabic) "جارٍ تهيئة Qwen4…" else "Waking up Qwen4…"
        } else {
            formatGentleStatusBanner(banner, strings.isArabic)
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(
            modifier = Modifier.padding(start = 12.dp, end = if (stageNum in 1..3) 12.dp else 4.dp, top = 6.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = friendlyText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (stageNum !in 1..3) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = strings.closeLabel,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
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

/**
 * Switches empty-state starter cards to a compact horizontal row layout whenever vertical space is
 * constrained (landscape / split-screen) or large accessibility font scaling (`>= 1.5x`) is active,
 * keeping quick-action cards readable and `>= 48.dp` without vertical sliver clipping.
 */
internal fun shouldUseCompactEmptyStarterLayout(
    isCompactHeight: Boolean,
    fontScale: Float,
): Boolean = isCompactHeight || fontScale >= 1.5f

internal fun shouldUseHorizontalStarterChipStrip(
    isCompactHeight: Boolean,
    @Suppress("UNUSED_PARAMETER") hasStatusBanner: Boolean = false,
): Boolean = isCompactHeight

@Composable
private fun EmptyChatStarterView(
    endpointMode: EndpointMode,
    hasStatusBanner: Boolean = false,
    onOpenQuranHifz: () -> Unit,
    onPrefillPrompt: (String) -> Unit,
) {
    val isDark = LocalHarmonyDarkTheme.current
    val strings = LocalAppStrings.current
    val adaptive = LocalHarmonyAdaptiveSpec.current
    val fontScale = LocalDensity.current.fontScale
    val compactTileRow = shouldUseCompactEmptyStarterLayout(adaptive.isCompactHeight, fontScale)
    val useHorizontalChipStrip = shouldUseHorizontalStarterChipStrip(adaptive.isCompactHeight, hasStatusBanner)
    val cardBg = if (isDark) Color(0xFF111318) else MaterialTheme.colorScheme.surface
    val cardBorder = if (isDark) Color(0xFF222630) else MaterialTheme.colorScheme.outlineVariant
    val subtitle = when (endpointMode) {
        EndpointMode.DEMO_REPLAY -> strings.emptyHeroSubtitlePreview
        EndpointMode.CUSTOM_URL -> strings.emptyHeroSubtitleRemote
        EndpointMode.LOCAL_NPU -> strings.emptyHeroSubtitleOffline
    }

    data class StarterItem(
        val icon: ImageVector,
        val title: String,
        val subtitle: String,
        val onClick: () -> Unit,
    )

    val tiles = listOf(
        StarterItem(Icons.Outlined.Slideshow, strings.starterPptxTitle, strings.starterPptxSubtitle) {
            onPrefillPrompt(strings.starterPptxPrefix)
        },
        StarterItem(Icons.Outlined.Description, strings.starterDocsTitle, strings.starterDocsSubtitle) {
            onPrefillPrompt(strings.starterDocsPrefix)
        },
        StarterItem(Icons.AutoMirrored.Outlined.MenuBook, strings.starterQuranTitle, strings.starterQuranSubtitle, onOpenQuranHifz),
        StarterItem(Icons.Outlined.AutoAwesome, strings.starterImageTitle, strings.starterImageSubtitle) {
            onPrefillPrompt(strings.starterImagePrefix)
        },
    )
    val cols = adaptive.starterColumns.coerceIn(1, 4)
    val isNarrowScreen = LocalConfiguration.current.screenWidthDp < NARROW_SCREEN_WIDTH_DP

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(
                vertical = when {
                    adaptive.isCompactHeight -> 4.dp
                    isNarrowScreen -> 10.dp
                    else -> 24.dp
                },
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = if (adaptive.isCompactHeight || isNarrowScreen || fontScale >= 1.5f) {
            Arrangement.Top
        } else {
            Arrangement.Center
        },
    ) {
        if (!adaptive.isCompactHeight) {
            Surface(
                color = cardBg,
                shape = CircleShape,
                border = BorderStroke(1.dp, cardBorder),
                modifier = Modifier.size(54.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    HarmonyEmblem(
                        modifier = Modifier.size(26.dp),
                        accentColor = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }
        Text(
            text = strings.emptyHeroTitle,
            style = when {
                adaptive.isCompactHeight && fontScale >= 1.3f -> MaterialTheme.typography.titleMedium
                adaptive.isCompactHeight -> MaterialTheme.typography.titleMedium
                else -> MaterialTheme.typography.headlineSmall
            },
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
            maxLines = if (adaptive.isCompactHeight) 1 else Int.MAX_VALUE,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.semantics { heading() },
        )
        if (!(adaptive.isCompactHeight && hasStatusBanner)) {
            Spacer(Modifier.height(if (adaptive.isCompactHeight) 2.dp else 6.dp))
            Text(
                text = subtitle,
                style = if (adaptive.isCompactHeight && fontScale >= 1.3f) {
                    MaterialTheme.typography.labelSmall
                } else {
                    MaterialTheme.typography.bodyMedium
                },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = if (adaptive.isCompactHeight) 1 else Int.MAX_VALUE,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(
            Modifier.height(
                when {
                    adaptive.isCompactHeight -> 6.dp
                    isNarrowScreen -> 14.dp
                    else -> 28.dp
                },
            ),
        )

        if (useHorizontalChipStrip) {
            // Compact landscape single-row horizontal chip strip (#211 item 4): guarantees all
            // quick-action starters remain cleanly visible and >= 48.dp tappable above the composer.
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
            ) {
                tiles.forEach { item ->
                    Surface(
                        onClick = item.onClick,
                        color = cardBg,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, cardBorder),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        } else {
            // Adaptive 1-col (<360dp / 200% font), 2x2 (phones/medium), or 4-col (Expanded >=840dp) starter grid
            Column(
                verticalArrangement = Arrangement.spacedBy(if (adaptive.isCompactHeight) 8.dp else 10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                tiles.chunked(cols).forEach { rowItems ->
                    if (rowItems.size == 1) {
                        val item = rowItems.first()
                        StarterActionTile(
                            icon = item.icon,
                            title = item.title,
                            subtitle = item.subtitle,
                            containerColor = cardBg,
                            borderColor = cardBorder,
                            compactRowLayout = compactTileRow,
                            onClick = item.onClick,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(IntrinsicSize.Max),
                        ) {
                            rowItems.forEach { item ->
                                StarterActionTile(
                                    icon = item.icon,
                                    title = item.title,
                                    subtitle = item.subtitle,
                                    containerColor = cardBg,
                                    borderColor = cardBorder,
                                    compactRowLayout = compactTileRow,
                                    onClick = item.onClick,
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight(),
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
private fun StarterActionTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    containerColor: Color,
    borderColor: Color,
    compactRowLayout: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(if (compactRowLayout) 18.dp else 22.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(if (compactRowLayout) 18.dp else 22.dp))
            .semantics(mergeDescendants = true) { role = Role.Button }
            .clickable(onClick = onClick),
    ) {
        if (compactRowLayout) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp),
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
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
        } else {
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
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AnswerStyleSheetContent(
    thinkingMode: ThinkingMode,
    overlayReady: Boolean,
    swiftOverlayEnabled: Boolean,
    showDeveloperControls: Boolean = false,
    canCompactMemory: Boolean,
    isCompacting: Boolean,
    onSelectMode: (ThinkingMode) -> Unit,
    onToggleSwift: (Boolean) -> Unit,
    onCompactMemory: () -> Unit,
    onOpenEngineSettings: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val options = listOf(
        Triple(ThinkingMode.FAST, strings.styleInstantTitle, strings.styleInstantSubtitle),
        Triple(ThinkingMode.THINK, strings.styleBalancedTitle, strings.styleBalancedSubtitle),
        Triple(ThinkingMode.DEEP, strings.styleDeepTitle, strings.styleDeepSubtitle),
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = strings.answerStyleTitle,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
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
                    .selectable(
                        selected = selected,
                        role = Role.RadioButton,
                        onClick = { onSelectMode(mode) },
                    ),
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
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        // Swift Mode engine toggle stays tucked in Developer Options (shown inline only when Developer HUD is enabled)
        if (overlayReady && showDeveloperControls) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = swiftOverlayEnabled,
                            role = Role.Switch,
                            onValueChange = onToggleSwift,
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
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
                            text = strings.swiftModeTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = strings.swiftModeSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = swiftOverlayEnabled,
                        onCheckedChange = null,
                    )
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
                            text = if (isCompacting) strings.compactingLabel else strings.compactMemoryTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = strings.compactMemorySubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = strings.privateOfflineFooter,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .align(Alignment.CenterVertically),
            )
            TextButton(
                onClick = onOpenEngineSettings,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(strings.settingsTitle, fontSize = 12.sp)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AttachMediaSheetContent(
    onTakePhoto: () -> Unit,
    onPickPhoto: () -> Unit,
    onPickVideo: () -> Unit,
    onPickFile: () -> Unit,
    onImportAudioNote: () -> Unit,
    onSelectAgentMode: (AgentMode) -> Unit,
    onOpenCreativeStudio: () -> Unit,
    onOpenLiveBrowserCua: () -> Unit,
) {
    val strings = LocalAppStrings.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = strings.addToMessageTitle,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
        )
        // Compact quick-attach action grid (zero bloated 5-row vertical stack!)
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AttachQuickPill(
                icon = Icons.Default.Description,
                label = strings.attachFileTitle,
                onClick = onPickFile,
            )
            AttachQuickPill(
                icon = Icons.Outlined.PhotoCamera,
                label = strings.attachCameraTitle,
                onClick = onTakePhoto,
            )
            AttachQuickPill(
                icon = Icons.Outlined.Image,
                label = strings.attachLibraryTitle,
                onClick = onPickPhoto,
            )
            AttachQuickPill(
                icon = Icons.Default.Videocam,
                label = strings.attachVideoTitle,
                onClick = onPickVideo,
            )
            AttachQuickPill(
                icon = Icons.Default.GraphicEq,
                label = if (strings.isArabic) "ملف صوتي" else "Audio",
                onClick = onImportAudioNote,
            )
        }

        HorizontalDivider(
            modifier = Modifier.padding(vertical = 2.dp),
            color = MaterialTheme.colorScheme.outlineVariant,
        )

        Text(
            text = strings.researchModesHeader,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { heading() },
        )
        AttachOptionTile(
            icon = Icons.Default.Language,
            title = strings.modeWebSearchTitle,
            subtitle = strings.modeWebSearchSubtitle,
            onClick = { onSelectAgentMode(AgentMode.WEB_SEARCH) },
        )
        AttachOptionTile(
            icon = Icons.Default.Science,
            title = strings.modeDeepResearchTitle,
            subtitle = strings.modeDeepResearchSubtitle,
            onClick = { onSelectAgentMode(AgentMode.DEEP_RESEARCH) },
        )
        AttachOptionTile(
            icon = Icons.Default.Psychology,
            title = strings.modeAgentTeamTitle,
            subtitle = strings.modeAgentTeamSubtitle,
            onClick = { onSelectAgentMode(AgentMode.SERIAL_TEAM) },
        )
        AttachOptionTile(
            icon = Icons.Default.OpenInBrowser,
            title = strings.liveBrowserEntryTitle,
            subtitle = strings.liveBrowserEntrySubtitle,
            onClick = onOpenLiveBrowserCua,
        )
        AttachOptionTile(
            icon = Icons.Default.AutoAwesome,
            title = strings.studio.entryTitle,
            subtitle = strings.studio.entrySubtitle,
            onClick = onOpenCreativeStudio,
        )
    }
}

@Composable
private fun AttachQuickPill(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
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
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(18.dp))
            .semantics(mergeDescendants = true) { role = Role.Button }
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
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ActiveLiveActivityPillHost(
    state: HarmonyUiState,
    activeStreamingFlow: StateFlow<ActiveStreamingMessageState>,
    onClick: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val liveStream = activeStreamingFlow.collectAsStateWithLifecycle().value
    val activeAssistant = state.messages.lastOrNull { it.role == "assistant" }
    val activity = remember(
        state.isGenerating,
        state.isCompacting,
        state.waraqaOcrRunning,
        state.readingDocumentName,
        activeAssistant?.agentSteps,
        liveStream.toolCalls,
        liveStream.reasoning.isNotBlank(),
        liveStream.hasAnswerStarted,
        liveStream.thinkingMs / 1000L,
        strings.isArabic,
    ) {
        TurnProcessSummarizer.resolveLiveActivity(
            isGenerating = state.isGenerating,
            isCompacting = state.isCompacting,
            waraqaOcrRunning = state.waraqaOcrRunning,
            readingDocumentName = state.readingDocumentName,
            agentSteps = activeAssistant?.agentSteps.orEmpty(),
            toolCalls = liveStream.toolCalls.ifEmpty { activeAssistant?.toolCalls.orEmpty() },
            hasReasoning = liveStream.reasoning.isNotBlank() || activeAssistant?.reasoning?.isNotBlank() == true,
            hasAnswerStarted = liveStream.hasAnswerStarted || activeAssistant?.hasAnswerStarted == true,
            thinkingMs = liveStream.thinkingMs,
            isArabic = strings.isArabic,
        )
    }
    if (activity != null) {
        SingleLiveActivityPill(
            activity = activity,
            onClick = onClick,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun UnifiedComposerBar(
    state: HarmonyUiState,
    streamingContextUsedTokensFlow: StateFlow<Int?>? = null,
    focusRequester: FocusRequester,
    voiceAvailable: Boolean,
    onTextChange: (String) -> Unit,
    onAttachImageUri: (Uri) -> Unit,
    onOpenAttachSheet: () -> Unit,
    onTakePhoto: () -> Unit,
    onRemoveAttachment: (Int) -> Unit,
    onRemoveDocument: (Int) -> Unit,
    onOpenAttachment: (String) -> Unit,
    onQuickPhotoPrompt: (String) -> Unit,
    onExtractArabicOcr: () -> Unit,
    onVoiceInput: () -> Unit,
    onOpenLiveVoice: () -> Unit,
    onClearAgentMode: () -> Unit,
    onToggleReadLink: (String) -> Unit,
    onSlashCommand: (SlashCommand) -> Unit,
    onNewChat: () -> Unit,
    onSelectImagePackMode: (String) -> Unit,
    onSend: () -> Unit,
    onQueueNext: () -> Unit = {},
    onSteerNow: () -> Unit = {},
    onSteerQueued: (String) -> Unit = {},
    onEditQueued: (String) -> Unit = {},
    onRemoveQueued: (String) -> Unit = {},
    onRevokeAutoApprove: () -> Unit = {},
    onClearQuote: () -> Unit = {},
    onAbort: () -> Unit,
) {
    val isDark = LocalHarmonyDarkTheme.current
    val strings = LocalAppStrings.current
    val isArabic = LocalIsArabic.current
    val adaptive = LocalHarmonyAdaptiveSpec.current
    val composerBg = if (isDark) Color(0xFF14171E) else MaterialTheme.colorScheme.surface
    val composerBorder = if (isDark) Color(0xFF252A36) else MaterialTheme.colorScheme.outlineVariant
    val mutedCircleBg = if (isDark) Color(0xFF232732) else MaterialTheme.colorScheme.surfaceVariant

    // Compose 1.7+ TextFieldState keeps IME composing spans intact across recompositions so
    // Gboard, Samsung Keyboard, and SwiftKey surface personalized predictions & Arabic cursive
    // shaping natively, while staying bidirectionally synced with HarmonyViewModel state.
    val composerFieldState = rememberTextFieldState(initialText = state.composerText)
    val latestComposerText by rememberUpdatedState(state.composerText)
    val latestOnTextChange by rememberUpdatedState(onTextChange)
    val latestOnAttachImageUri by rememberUpdatedState(onAttachImageUri)
    LaunchedEffect(composerFieldState) {
        snapshotFlow { composerFieldState.text.toString() }.collect { latest ->
            if (latest != latestComposerText) {
                latestOnTextChange(latest)
            }
        }
    }
    LaunchedEffect(state.composerExternalVersion) {
        if (state.composerText != composerFieldState.text.toString()) {
            composerFieldState.setTextAndPlaceCursorAtEnd(state.composerText)
        }
    }
    val receiveImageListener = remember {
        ReceiveContentListener { transferableContent ->
            if (!transferableContent.hasMediaType(MediaType.Image)) {
                transferableContent
            } else {
                transferableContent.consume { item ->
                    val uri = item.uri
                    if (uri != null) {
                        latestOnAttachImageUri(uri)
                        true
                    } else {
                        false
                    }
                }
            }
        }
    }
    val composerKeyboardOptions = remember(state.isIncognito, isArabic) {
        ChatComposerImePolicy.buildComposerKeyboardOptions(
            isIncognito = state.isIncognito,
            isArabicUi = isArabic,
        )
    }
    val sendWithLatestText: () -> Unit = {
        val latest = composerFieldState.text.toString()
        if (latest != latestComposerText) {
            latestOnTextChange(latest)
        }
        onSend()
    }
    val queueWithLatestText: () -> Unit = {
        val latest = composerFieldState.text.toString()
        if (latest != latestComposerText) {
            latestOnTextChange(latest)
        }
        onQueueNext()
    }
    val steerWithLatestText: () -> Unit = {
        val latest = composerFieldState.text.toString()
        if (latest != latestComposerText) {
            latestOnTextChange(latest)
        }
        onSteerNow()
    }
    var showFullScreenDraftSheet by rememberSaveable { mutableStateOf(false) }
    var composerVisualLines by remember { mutableIntStateOf(1) }
    var lastEscPressMs by remember { mutableLongStateOf(0L) }
    val activeConvKey = state.activeConversationId.ifBlank { "active_draft" }
    val queuedForActiveChat = remember(state.queuedPrompts, activeConvKey) {
        PromptQueueReducer.forConversation(state.queuedPrompts, activeConvKey)
    }

    val hasAttachments = state.pendingAttachments.isNotEmpty()
    val hasDocuments = state.pendingDocuments.isNotEmpty()
    val hasDraftText = composerFieldState.text.isNotBlank() || state.composerText.isNotBlank()
    val hasInput = hasDraftText || hasAttachments || hasDocuments
    val showExpandDraftButton = remember(composerFieldState.text.toString(), composerVisualLines) {
        ComposerDraftMetrics.shouldShowExpandButton(
            text = composerFieldState.text.toString(),
            visualLineCount = composerVisualLines,
        )
    }
    val matchingSlash = remember(state.composerText) { SlashCommand.matching(state.composerText) }
    val detectedUrl = remember(state.composerText, state.agentMode) {
        if (state.agentMode == AgentMode.OFF) {
            WebResearchEngine.extractUrlsFromText(state.composerText).firstOrNull()
        } else {
            null
        }
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // Wave-D2 UX #6: Dismissible session auto-approve status chip (revokes session grants on tap)
        if (state.sessionAutoApprovedTools.isNotEmpty()) {
            SessionAutoApproveChip(
                grants = state.sessionAutoApprovedTools,
                onRevoke = onRevokeAutoApprove,
            )
        }

        // Wave-D2 UX #2: Queued follow-up prompts tray + Mid-generation Send Next / Steer Now pills
        if (queuedForActiveChat.isNotEmpty()) {
            QueuedPromptsTray(
                items = queuedForActiveChat,
                onSteerItem = onSteerQueued,
                onEditItem = onEditQueued,
                onRemoveItem = onRemoveQueued,
            )
        }
        if (state.isGenerating && hasDraftText) {
            MidStreamQueueAndSteerBar(
                onSendNext = queueWithLatestText,
                onSteerNow = steerWithLatestText,
            )
        }

        // Legacy dual-pack switcher pill — hidden for 100% of default single-model users (shown ONLY if both legacy FLUX.2 & Ming are installed!)
        if (ImageModelCatalog.hasDualImagePacksInstalled(state.installedImagePackIds) &&
            !state.isGenerating &&
            matchingSlash.isEmpty()
        ) {
            val isFastSelected = state.selectedImagePackId == ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 5.dp),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(999.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        modifier = Modifier.padding(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Surface(
                            color = if (isFastSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                            shape = RoundedCornerShape(999.dp),
                            onClick = { onSelectImagePackMode(ImageModelCatalog.FLUX2_KLEIN_4B_PACK.id) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .semantics {
                                    role = Role.Tab
                                    selected = isFastSelected
                                },
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = strings.imageGen.composerModeFast,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (isFastSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isFastSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Surface(
                            color = if (!isFastSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                            shape = RoundedCornerShape(999.dp),
                            onClick = { onSelectImagePackMode(ImageModelCatalog.MING_IMAGE_02_PACK.id) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .semantics {
                                    role = Role.Tab
                                    selected = !isFastSelected
                                },
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = strings.imageGen.composerModeStudioMax,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (!isFastSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (!isFastSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }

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
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .semantics {
                            role = Role.Button
                            selected = activeLink
                        },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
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
                            text = if (activeLink) "${strings.readingLinkLabel} $domain ✓" else "${strings.readLinkLabel} ($domain)",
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
                    .heightIn(max = 220.dp)
                    .padding(bottom = 6.dp),
            ) {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 4.dp),
                ) {
                    matchingSlash.forEach { cmd ->
                        val (cmdTitle, cmdSub) = strings.localizeSlashCommand(cmd)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .semantics(mergeDescendants = true) { role = Role.Button }
                                .clickable { onSlashCommand(cmd) }
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                        ) {
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = isolateLtr(cmd.command),
                                    style = MaterialTheme.typography.labelLarge.copy(textDirection = TextDirection.Ltr),
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = cmdTitle,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = cmdSub,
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
                    val localizedAgentMode = strings.localizeAgentMode(state.agentMode)
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(50),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
                        onClick = onClearAgentMode,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .semantics {
                                role = Role.Button
                                contentDescription = strings.turnOffModeDesc(localizedAgentMode)
                            },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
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
                                text = localizedAgentMode,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }

            // Inline "Reading <name>…" or Waraqa OCR progress indicator
            val activeReadLabel = when {
                state.waraqaOcrRunning -> state.waraqaOcrProgressLabel.ifBlank { strings.waraqaOcrRunningLabel }
                state.readingDocumentName != null -> state.waraqaOcrProgressLabel.ifBlank {
                    "${strings.readingFilePrefix} ${state.readingDocumentName}…"
                }
                else -> null
            }
            activeReadLabel?.let { progressLabel ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Description,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = progressLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .clip(RoundedCornerShape(2.dp)),
                )
            }

            // Crisp document attachment chips (PDF, Markdown, HTML, DOCX/XLSX/PPTX/ODT/EPUB, Code)
            if (hasDocuments) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    state.pendingDocuments.forEachIndexed { idx, doc ->
                        Surface(
                            color = mutedCircleBg,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, composerBorder),
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 10.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Description,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Column(modifier = Modifier.widthIn(max = 180.dp)) {
                                    Text(
                                        text = doc.displayName,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = doc.badgeText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                        .clip(CircleShape)
                                        .clickable(role = Role.Button) { onRemoveDocument(idx) },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f)),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = strings.removeFileDesc,
                                            tint = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.size(13.dp),
                                        )
                                    }
                                }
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
                            label = strings.quickChipSummarize,
                            onClick = { onQuickPhotoPrompt(HarmonyViewModel.QUICK_DOC_SUMMARIZE_PROMPT) },
                        )
                        QuickPhotoChip(
                            label = strings.quickChipKeyPoints,
                            onClick = { onQuickPhotoPrompt(HarmonyViewModel.QUICK_DOC_KEY_POINTS_PROMPT) },
                        )
                        QuickPhotoChip(
                            label = strings.quickChipTranslate,
                            onClick = { onQuickPhotoPrompt(HarmonyViewModel.QUICK_DOC_TRANSLATE_PROMPT) },
                        )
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
                        Box(modifier = Modifier.size(76.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .align(Alignment.BottomStart),
                            ) {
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
                                            .clickable(onClickLabel = strings.openFullPhotoLabel) { onOpenAttachment(firstUri) },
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
                            }
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(CircleShape)
                                    .clickable(role = Role.Button) { onRemoveAttachment(idx) },
                                contentAlignment = Alignment.TopEnd,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .padding(2.dp)
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xCC0A0C10)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = strings.removePhotoDesc,
                                        tint = Color.White,
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                if (!hasDocuments && state.composerText.isBlank() && !state.isGenerating && !state.waraqaOcrRunning) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QuickPhotoChip(
                            label = strings.quickChipExtractArabicOcr,
                            onClick = onExtractArabicOcr,
                        )
                        QuickPhotoChip(
                            label = strings.quickChipWhatIsThis,
                            onClick = { onQuickPhotoPrompt(HarmonyViewModel.DEFAULT_PHOTO_PROMPT) },
                        )
                        QuickPhotoChip(
                            label = strings.quickChipReadTranslate,
                            onClick = { onQuickPhotoPrompt(HarmonyViewModel.QUICK_PHOTO_TRANSLATE_PROMPT) },
                        )
                        QuickPhotoChip(
                            label = strings.quickChipExplain,
                            onClick = { onQuickPhotoPrompt(HarmonyViewModel.QUICK_PHOTO_EXPLAIN_PROMPT) },
                        )
                    }
                } else if (hasAttachments && !state.isGenerating && !state.waraqaOcrRunning) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        QuickPhotoChip(
                            label = strings.quickChipExtractArabicOcr,
                            onClick = onExtractArabicOcr,
                        )
                    }
                }
            }

            // Wave-D2 UX #7: Dismissible Quote-to-Composer chip pinned right above input
            state.pendingQuotedReply?.let { quoted ->
                QuotedReplyComposerChip(
                    quote = quoted,
                    onRemove = onClearQuote,
                )
            }

            // Borderless full-width input (BiDi content-aligned for mixed Arabic & English,
            // WhatsApp-parity native keyboard suggestions in Normal Chat, private IME in Incognito)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                val isNarrowComposer = LocalConfiguration.current.screenWidthDp < NARROW_SCREEN_WIDTH_DP
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) {
                Box(modifier = Modifier.weight(1f)) {
                IncognitoKeyboardScope(enabled = state.isIncognito) {
                    DynamicBidiInputScope(composerFieldState.text) { inputDir ->
                        BasicTextField(
                            state = composerFieldState,
                            textStyle = dynamicTextStyleForDirection(
                                MaterialTheme.typography.bodyLarge.copy(
                                    color = MaterialTheme.colorScheme.onSurface,
                                ),
                                inputDir,
                            ),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            keyboardOptions = composerKeyboardOptions,
                            lineLimits = TextFieldLineLimits.MultiLine(
                                minHeightInLines = 1,
                                maxHeightInLines = if (adaptive.isCompactHeight || isNarrowComposer) 3 else 6,
                            ),
                            onTextLayout = { getResult ->
                                composerVisualLines = getResult()?.lineCount ?: 1
                            },
                            decorator = { innerTextField ->
                                Box(modifier = Modifier.fillMaxWidth()) {
                                    if (composerFieldState.text.isEmpty()) {
                                        Text(
                                            text = when {
                                                hasDocuments -> strings.composerFilePlaceholder
                                                hasAttachments -> strings.composerPhotoPlaceholder
                                                else -> strings.composerPlaceholder
                                            },
                                            style = MaterialTheme.typography.bodyLarge.copy(
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            ),
                                        )
                                    }
                                    innerTextField()
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(focusRequester)
                                .contentReceiver(receiveImageListener)
                                .onPreviewKeyEvent { keyEvent ->
                                if (keyEvent.type != KeyEventType.KeyDown) {
                                    false
                                } else if (
                                    (keyEvent.key == Key.Enter || keyEvent.key == Key.NumPadEnter) &&
                                    !keyEvent.isShiftPressed &&
                                    !keyEvent.isCtrlPressed &&
                                    !keyEvent.isAltPressed
                                ) {
                                    if (hasInput && !state.isGenerating) {
                                        sendWithLatestText()
                                        true
                                    } else if (hasDraftText && state.isGenerating) {
                                        queueWithLatestText()
                                        true
                                    } else {
                                        false
                                    }
                                } else if (keyEvent.key == Key.Escape && state.isGenerating) {
                                    val nowMs = SystemClock.elapsedRealtime()
                                    if (nowMs - lastEscPressMs <= 500L) {
                                        lastEscPressMs = 0L
                                        onAbort()
                                    } else {
                                        lastEscPressMs = nowMs
                                    }
                                    true
                                } else if (keyEvent.key == Key.N && keyEvent.isCtrlPressed) {
                                    onNewChat()
                                    true
                                } else {
                                    false
                                }
                            },
                        )
                    }
                }
                }
                if (showExpandDraftButton) {
                    IconButton(
                        onClick = { showFullScreenDraftSheet = true },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.OpenInFull,
                            contentDescription = strings.expandDraftDesc,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                }
            }

            if (showFullScreenDraftSheet) {
                FullScreenDraftSheetDialog(
                    textFieldState = composerFieldState,
                    isIncognito = state.isIncognito,
                    keyboardOptions = composerKeyboardOptions,
                    onDismiss = { showFullScreenDraftSheet = false },
                )
            }

            // Single uncluttered 4-icon action row with WCAG 48dp minimum touch targets
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AmbientContextAttachButton(
                        baseUsedTokens = state.contextUsedTokens,
                        maxContextTokens = state.contextMaxTokens,
                        streamingContextUsedTokensFlow = streamingContextUsedTokensFlow,
                        mutedCircleBg = mutedCircleBg,
                        onClick = onOpenAttachSheet,
                    )

                    Box(
                        modifier = Modifier
                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                            .clip(CircleShape)
                            .clickable(onClick = onTakePhoto),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(mutedCircleBg),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.PhotoCamera,
                                contentDescription = strings.takePhotoDesc,
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(19.dp),
                            )
                        }
                    }
                }

                Spacer(Modifier.weight(1f))

                Row(
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (voiceAvailable && !state.isGenerating) {
                        Box(
                            modifier = Modifier
                                .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                .clip(CircleShape)
                                .clickable(onClick = onVoiceInput),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Default.Mic,
                                contentDescription = strings.voiceInputDesc,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }

                    when {
                        state.isGenerating -> {
                            val stopBg = if (isDark) Color(0xFFF4F4F6) else Color(0xFF0F172A)
                            val stopIcon = if (isDark) Color(0xFF0A0C10) else Color.White
                            Box(
                                modifier = Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onAbort),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(stopBg),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Stop,
                                        contentDescription = strings.stopGeneratingDesc,
                                        tint = stopIcon,
                                        modifier = Modifier.size(19.dp),
                                    )
                                }
                            }
                        }
                        hasInput -> {
                            val activeBg = if (isDark) Color(0xFFF4F4F6) else Color(0xFF0F172A)
                            val activeIcon = if (isDark) Color(0xFF0A0C10) else Color.White
                            Box(
                                modifier = Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = sendWithLatestText),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(activeBg),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ArrowUpward,
                                        contentDescription = strings.sendLabel,
                                        tint = activeIcon,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                        else -> {
                            // Zero-clutter ChatGPT / Gemini style Live Voice entry when composer is empty
                            val liveBg = if (isDark) Color(0xFFF4F4F6) else Color(0xFF0F172A)
                            val liveIcon = if (isDark) Color(0xFF0A0C10) else Color.White
                            Box(
                                modifier = Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .clip(CircleShape)
                                    .clickable(onClick = onOpenLiveVoice),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(CircleShape)
                                        .background(liveBg),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.GraphicEq,
                                        contentDescription = strings.startLiveVoiceDesc,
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
}

@Composable
private fun QuickPhotoChip(
    label: String,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(50),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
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
}

/**
 * Stacks the Navigation Drawer header (`strings.drawerTitle` above `+ New Chat`) whenever
 * large font scales (`>= 1.4x`, e.g. `200%` + `540 dpi`) or narrow drawers would otherwise crush
 * the title and split words mid-word (`المحاد / ثات`, `Harmon / y`) (`[P1-4]`).
 */
internal fun shouldStackDrawerHeader(fontScale: Float, drawerWidthDp: Float = 300f): Boolean =
    fontScale >= 1.4f || drawerWidthDp < 240f

/**
 * Scrolls the entire Navigation Drawer body (header, search, Personal Notes, chat history, and
 * bottom navigation items) inside one unified `LazyColumn` whenever height is constrained
 * (landscape / split-screen) or large font scaling (`>= 1.3x`, including `200%`) would otherwise
 * crush the conversation list and hide `AI Models`, `API Hub`, and `Settings`.
 */
internal fun shouldScrollFullDrawerBody(
    isCompactHeight: Boolean,
    fontScale: Float,
): Boolean = isCompactHeight || fontScale >= 1.3f

@Composable
internal fun ChatHistoryDrawerSheet(
    state: HarmonyUiState,
    modelsReady: Boolean,
    permanent: Boolean = false,
    onNewChat: () -> Unit,
    onSelectConversation: (String) -> Unit,
    onTogglePin: (String) -> Unit,
    onRenameConversation: (ConversationSummary) -> Unit,
    onDeleteConversation: (String) -> Unit,
    onUndoDelete: () -> Unit,
    onDismissUndoDelete: () -> Unit,
    onSearchChange: (String) -> Unit,
    onOpenModels: () -> Unit,
    onOpenApiHub: () -> Unit = {},
    onOpenSettings: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val adaptive = LocalHarmonyAdaptiveSpec.current
    val fontScale = LocalDensity.current.fontScale
    val scrollFullDrawerBody = shouldScrollFullDrawerBody(adaptive.isCompactHeight, fontScale)
    val scrollFooterWithHistory = scrollFullDrawerBody
    val drawerListState = rememberLazyListState()
    val drawerScope = rememberCoroutineScope()
    var selectedFilterMode by rememberSaveable { mutableStateOf(DrawerFilterMode.ALL) }
    val showStatusFilterBar = remember(
        state.conversations,
        state.generatingConversationId,
        state.unreadConversationIds,
        state.needsActionConversationIds,
    ) {
        DrawerStatusBadgeResolver.shouldShowFilterChips(
            conversations = state.conversations,
            generatingConversationId = state.generatingConversationId,
            unreadConversationIds = state.unreadConversationIds,
            needsActionConversationIds = state.needsActionConversationIds,
        )
    }
    val effectiveFilterMode = if (showStatusFilterBar) selectedFilterMode else DrawerFilterMode.ALL
    val filteredConversations = remember(
        state.conversations,
        effectiveFilterMode,
        state.generatingConversationId,
        state.unreadConversationIds,
        state.needsActionConversationIds,
    ) {
        DrawerStatusBadgeResolver.filterConversations(
            conversations = state.conversations.filter { it.id.isNotBlank() && it.title.isNotBlank() },
            filterMode = effectiveFilterMode,
            generatingConversationId = state.generatingConversationId,
            unreadConversationIds = state.unreadConversationIds,
            needsActionConversationIds = state.needsActionConversationIds,
        )
    }
    val grouped = remember(filteredConversations) {
        ChatHistoryStore.groupByDateBucket(filteredConversations)
    }

    val stackHeader = shouldStackDrawerHeader(fontScale)

    @Composable
    fun DrawerNewChatButton() {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = RoundedCornerShape(50),
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(50))
                .semantics(mergeDescendants = true) { role = Role.Button }
                .clickable(onClick = onNewChat),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Text(
                    text = strings.drawerNewChat,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }

    @Composable
    fun DrawerHeaderSection() {
        if (stackHeader) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = strings.drawerTitle,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { heading() },
                )
                DrawerNewChatButton()
            }
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = strings.drawerTitle,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() },
                )
                DrawerNewChatButton()
            }
        }
    }

    @Composable
    fun DrawerSearchField() {
        DynamicBidiInputScope(state.historySearchQuery) { inputDir ->
            OutlinedTextField(
                value = state.historySearchQuery,
                onValueChange = onSearchChange,
                placeholder = { Text(strings.searchChatsPlaceholder, fontSize = 13.sp) },
                textStyle = dynamicTextStyleForDirection(MaterialTheme.typography.bodyMedium, inputDir),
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
        }
    }

    @Composable
    fun DrawerSheetBody() {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = if (scrollFullDrawerBody) 8.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (scrollFullDrawerBody) 6.dp else 10.dp),
        ) {
            if (!scrollFullDrawerBody) {
                DrawerHeaderSection()
                DrawerSearchField()
                // Wave-D2 UX #5: On-demand status filter chips (auto-hidden when no chats are generating/unread/pending)
                if (showStatusFilterBar) {
                    DrawerStatusFilterBar(
                        selectedMode = effectiveFilterMode,
                        onSelectMode = { selectedFilterMode = it },
                    )
                }
            }

            val hasLscHits = state.historySearchQuery.isNotBlank() && state.lscSearchHits.isNotEmpty()
            if (grouped.isEmpty() && !hasLscHits && !scrollFooterWithHistory) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = strings.noSavedChats,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                LazyColumn(
                    state = drawerListState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(bottom = if (scrollFullDrawerBody) 12.dp else 0.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (scrollFullDrawerBody) {
                        item(key = "drawer_header_scrollable") {
                            Box(modifier = Modifier.padding(top = 4.dp, bottom = 8.dp)) {
                                DrawerHeaderSection()
                            }
                        }
                        item(key = "drawer_search_scrollable") {
                            Box(modifier = Modifier.padding(bottom = 8.dp)) {
                                DrawerSearchField()
                            }
                        }
                        if (showStatusFilterBar) {
                            item(key = "drawer_status_filter_scrollable") {
                                Box(modifier = Modifier.padding(bottom = 8.dp)) {
                                    DrawerStatusFilterBar(
                                        selectedMode = effectiveFilterMode,
                                        onSelectMode = { selectedFilterMode = it },
                                    )
                                }
                            }
                        }
                    }
                    if (grouped.isEmpty() && !hasLscHits) {
                        item(key = "empty_saved_chats_compact") {
                            Text(
                                text = strings.noSavedChats,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 18.dp),
                            )
                        }
                    }
                    if (hasLscHits) {
                        item(key = "hdr_lsc_fused_hits") {
                            Text(
                                text = if (strings.isArabic) {
                                    "نتائج البحث المحلي (المحادثات · ورقة · الصوت)"
                                } else {
                                    "Offline Memory, OCR & Voice Matches"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .padding(start = 10.dp, top = 8.dp, bottom = 4.dp)
                                    .semantics { heading() },
                            )
                        }
                        itemsIndexed(
                            state.lscSearchHits,
                            key = { idx, hit -> "lsc_${hit.record.id}_$idx" },
                        ) { _, hit ->
                            val sourceBadge = when (hit.record.source) {
                                com.harmony.qwen4.data.LscSourceKind.WARAQA_OCR ->
                                    if (strings.isArabic) "ورقة OCR" else "Waraqa OCR"
                                com.harmony.qwen4.data.LscSourceKind.AUDIO_TRANSCRIPT ->
                                    if (strings.isArabic) "صوت" else "Voice"
                                com.harmony.qwen4.data.LscSourceKind.WORKFLOW_NOTE ->
                                    if (strings.isArabic) "مسار عمل" else "Workflow"
                                com.harmony.qwen4.data.LscSourceKind.CHAT_TURN ->
                                    if (strings.isArabic) "محادثة" else "Chat"
                            }
                            val snippet = stripMarkdownPreview(hit.record.text)
                            val canOpenConv = hit.record.conversationId.isNotBlank()
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .padding(vertical = 2.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .semantics(mergeDescendants = true) {}
                                    .then(
                                        if (canOpenConv) {
                                            Modifier.clickable { onSelectConversation(hit.record.conversationId) }
                                        } else {
                                            Modifier
                                        },
                                    ),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = sourceBadge,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = snippet,
                                        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    grouped.forEach { (bucket, convs) ->
                        item(key = "hdr_$bucket") {
                            Text(
                                text = strings.localizeBucket(bucket),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier
                                    .padding(start = 10.dp, top = 10.dp, bottom = 4.dp)
                                    .semantics { heading() },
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
                                    .semantics { selected = isActive }
                                    .clickable { onSelectConversation(conv.id) },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(start = 12.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                                ) {
                                    if (conv.pinned) {
                                        Icon(
                                            imageVector = Icons.Default.PushPin,
                                            contentDescription = strings.bucketPinned,
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier
                                                .size(14.dp)
                                                .padding(end = 2.dp),
                                        )
                                        Spacer(Modifier.width(4.dp))
                                    }
                                    Text(
                                        text = conv.title,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            textDirection = TextDirection.Content,
                                            textAlign = TextAlign.Start,
                                        ),
                                        fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    val badgeKind = DrawerStatusBadgeResolver.resolveBadge(
                                        conversationId = conv.id,
                                        activeConversationId = state.activeConversationId,
                                        generatingConversationId = state.generatingConversationId,
                                        unreadConversationIds = state.unreadConversationIds,
                                        needsActionConversationIds = state.needsActionConversationIds,
                                        hasDraft = conv.draftText.isNotBlank(),
                                    )
                                    DrawerConversationStatusBadge(kind = badgeKind)
                                    Box {
                                        IconButton(
                                            onClick = { menuExpanded = true },
                                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                        ) {
                                            Icon(
                                                Icons.Default.MoreVert,
                                                contentDescription = strings.chatOptionsDesc,
                                                modifier = Modifier.size(18.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        DropdownMenu(
                                            expanded = menuExpanded,
                                            onDismissRequest = { menuExpanded = false },
                                        ) {
                                            DropdownMenuItem(
                                                text = { Text(if (conv.pinned) strings.unpinLabel else strings.pinLabel) },
                                                leadingIcon = {
                                                    Icon(
                                                        Icons.Default.PushPin,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                },
                                                onClick = {
                                                    val willPin = !conv.pinned
                                                    menuExpanded = false
                                                    onTogglePin(conv.id)
                                                    if (willPin) {
                                                        drawerScope.launch { drawerListState.animateScrollToItem(0) }
                                                    }
                                                },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(strings.renameLabel) },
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
                                                        strings.deleteLabel,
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

                    if (scrollFooterWithHistory) {
                        item(key = "drawer_footer_scrollable") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                DrawerFooterNavRow(
                                    icon = Icons.Default.Storage,
                                    title = strings.settingsAiModelsTitle,
                                    subtitle = if (modelsReady) strings.modelsReadySubtitle else strings.modelsNeededSubtitle,
                                    onClick = onOpenModels,
                                )
                                if (state.showPerformanceStats) {
                                    DrawerFooterNavRow(
                                        icon = Icons.Default.Terminal,
                                        title = stringResource(R.string.api_hub_title),
                                        subtitle = stringResource(R.string.api_hub_subtitle),
                                        onClick = onOpenApiHub,
                                    )
                                }
                                DrawerFooterNavRow(
                                    icon = Icons.Default.Settings,
                                    title = strings.settingsTitle,
                                    subtitle = strings.settingsSimpleSubtitle,
                                    onClick = onOpenSettings,
                                )
                            }
                        }
                    }
                }
            }

            if (state.pendingUndoDeleteTitle != null) {
                Surface(
                    color = MaterialTheme.colorScheme.inverseSurface,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    ) {
                        Text(
                            text = "${strings.deletedPrefix} \"${state.pendingUndoDeleteTitle}\"",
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
                                text = strings.undoLabel,
                                color = MaterialTheme.colorScheme.inversePrimary,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        IconButton(
                            onClick = onDismissUndoDelete,
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = strings.closeLabel,
                                tint = MaterialTheme.colorScheme.inverseOnSurface,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            if (!scrollFooterWithHistory) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Ultra-clean 2-item consumer footer (API Hub appears in drawer only when Developer HUD is active, and always inside Developer Options)
                DrawerFooterNavRow(
                    icon = Icons.Default.Storage,
                    title = strings.settingsAiModelsTitle,
                    subtitle = if (modelsReady) strings.modelsReadySubtitle else strings.modelsNeededSubtitle,
                    onClick = onOpenModels,
                )
                if (state.showPerformanceStats) {
                    DrawerFooterNavRow(
                        icon = Icons.Default.Terminal,
                        title = stringResource(R.string.api_hub_title),
                        subtitle = stringResource(R.string.api_hub_subtitle),
                        onClick = onOpenApiHub,
                    )
                }
                DrawerFooterNavRow(
                    icon = Icons.Default.Settings,
                    title = strings.settingsTitle,
                    subtitle = strings.settingsSimpleSubtitle,
                    onClick = onOpenSettings,
                )
            }
        }
    }

    if (permanent) {
        PermanentDrawerSheet(
            modifier = Modifier.width(280.dp),
            drawerContainerColor = MaterialTheme.colorScheme.surface,
        ) {
            DrawerSheetBody()
        }
    } else {
        ModalDrawerSheet(
            drawerContainerColor = MaterialTheme.colorScheme.surface,
        ) {
            DrawerSheetBody()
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
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .semantics(mergeDescendants = true) { role = Role.Button }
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
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

private const val STREAMING_SCROLL_THROTTLE_MS: Long = StreamingScrollLockController.PACED_STREAMING_SCROLL_MS

internal enum class AssistantRenderMode {
    FULL,
    HEADER_ONLY,
    FOOTER_ONLY,
}

@Immutable
internal sealed interface ChatFeedItem {
    val key: String
    val contentType: String

    @Immutable
    data class MessagePart(
        val msg: ChatMessage,
        val msgIndex: Int,
        val renderMode: AssistantRenderMode,
    ) : ChatFeedItem {
        override val key: String = when (renderMode) {
            AssistantRenderMode.FULL -> msg.id
            AssistantRenderMode.HEADER_ONLY -> "${msg.id}_hdr"
            AssistantRenderMode.FOOTER_ONLY -> "${msg.id}_ftr"
        }
        override val contentType: String = when (renderMode) {
            AssistantRenderMode.FULL -> msg.role
            AssistantRenderMode.HEADER_ONLY -> "assistant_hdr"
            AssistantRenderMode.FOOTER_ONLY -> "assistant_ftr"
        }
    }

    @Immutable
    data class AssistantMarkdownSlice(
        val msgId: String,
        val sliceIndex: Int,
        val blockOffset: Int,
        val totalBlocks: Int,
        val blocks: List<MdBlock>,
        val blockArtifacts: Map<Int, WebArtifact>,
    ) : ChatFeedItem {
        override val key: String = "${msgId}_md_$sliceIndex"
        override val contentType: String = "assistant_md_slice"
    }
}

/**
 * Pure JVM-testable feed flattener (`[P1-1]`): splits large completed pre-parsed assistant replies
 * (`>= 2 KB`) into `4`-block `LazyColumn` items so cold-launching a `128K` 48-turn thread only
 * composes and lays out the bottommost visible blocks instead of stalling Main thread for seconds.
 */
internal fun buildChatFeedItems(
    messages: List<ChatMessage>,
    isGenerating: Boolean,
): List<ChatFeedItem> {
    if (messages.isEmpty()) return emptyList()
    val out = ArrayList<ChatFeedItem>(messages.size)
    messages.forEachIndexed { idx, msg ->
        val isStreamingMsg = isGenerating && idx == messages.lastIndex && msg.role == "assistant"
        if (
            !isStreamingMsg &&
            msg.role == "assistant" &&
            !msg.redacted &&
            MarkdownBlockWindowing.shouldFlattenInLazyFeed(msg.content, isStreaming = false)
        ) {
            val cachedBlocks = MarkdownParser.getCachedOrNull(msg.content)
            if (cachedBlocks != null && cachedBlocks.size > MarkdownBlockWindowing.LAZY_FEED_BLOCKS_PER_SLICE) {
                val hasHeaderContent = msg.agentSteps.isNotEmpty() ||
                    msg.agentSummaryLabel.isNotBlank() ||
                    msg.reasoning.isNotBlank() ||
                    msg.toolCalls.isNotEmpty() ||
                    msg.imageGenState != null ||
                    msg.generatedImageRefs.isNotEmpty() ||
                    msg.officeArtifactPaths.isNotEmpty()
                if (hasHeaderContent) {
                    out += ChatFeedItem.MessagePart(msg, idx, AssistantRenderMode.HEADER_ONLY)
                }
                val artifacts = ArtifactExtractor.mapBlocksToArtifacts(cachedBlocks)
                val slices = MarkdownBlockWindowing.sliceBlocks(
                    cachedBlocks,
                    MarkdownBlockWindowing.LAZY_FEED_BLOCKS_PER_SLICE,
                )
                var offset = 0
                slices.forEachIndexed { sliceIdx, blockSlice ->
                    out += ChatFeedItem.AssistantMarkdownSlice(
                        msgId = msg.id,
                        sliceIndex = sliceIdx,
                        blockOffset = offset,
                        totalBlocks = cachedBlocks.size,
                        blocks = blockSlice,
                        blockArtifacts = artifacts,
                    )
                    offset += blockSlice.size
                }
                out += ChatFeedItem.MessagePart(msg, idx, AssistantRenderMode.FOOTER_ONLY)
                return@forEachIndexed
            }
        }
        out += ChatFeedItem.MessagePart(msg, idx, AssistantRenderMode.FULL)
    }
    return out
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatMessageCard(
    msg: ChatMessage,
    isStreaming: Boolean,
    assistantRenderMode: AssistantRenderMode = AssistantRenderMode.FULL,
    activeStreamingFlow: StateFlow<ActiveStreamingMessageState>? = null,
    isGeneratingAny: Boolean,
    isLatestAssistant: Boolean,
    prevUserHadMedia: Boolean,
    prevUserContent: String = "",
    isSpeaking: Boolean,
    showPerformanceStats: Boolean,
    onCopy: (String) -> Unit,
    onRegenerate: () -> Unit,
    onContinueInterrupted: () -> Unit = {},
    onFork: () -> Unit,
    onEditUser: () -> Unit,
    onShare: (String) -> Unit,
    onFlag: () -> Unit,
    onToggleSpeak: () -> Unit,
    onOpenPhoto: (String) -> Unit,
    onOpenGeneratedImage: (String) -> Unit = {},
    onCancelImageGen: () -> Unit = {},
    onOpenModelsForImagePack: () -> Unit = {},
    imageGenLowRamNotice: String? = null,
    onSaveGeneratedImage: (String) -> Unit = {},
    onShareGeneratedImage: (String) -> Unit = {},
    onEditGeneratedImage: (String) -> Unit = {},
    onBrushInpaintGeneratedImage: (String) -> Unit = {},
    upscalingImageRef: String? = null,
    onUpscaleGeneratedImage: (String) -> Unit = {},
    onAdjustArabicTypography: (ref: String, text: String, preset: ArabicTypographyPreset, dxNorm: Float, dyNorm: Float) -> Unit = { _, _, _, _, _ -> },
    onPreviewArtifact: (WebArtifact) -> Unit,
    onShareArtifact: (WebArtifact) -> Unit,
    hasSafWorkspace: Boolean = false,
    onOpenOfficeFile: (String) -> Unit = {},
    onShareOfficeFile: (String) -> Unit = {},
    onSaveOfficeFileToWorkspace: (String) -> Unit = {},
    onOpenSource: (WebSource) -> Unit,
    onCycleAutoTashkeel: (() -> Unit)? = null,
    onFollowUpClick: (String) -> Unit,
    onQuote: (ChatMessage) -> Unit = {},
    onExpandProcessAnchorHold: () -> Unit = {},
    onOpenQuranHifz: (() -> Unit)? = null,
) {
    val isDark = LocalHarmonyDarkTheme.current
    val strings = LocalAppStrings.current
    val tashkeelState = LocalTashkeelRenderState.current
    val isUser = msg.role == "user"
    // [P0-7] Subscribe to hot streaming StateFlow ONLY inside the single active streaming assistant card!
    val liveStream = if (!isUser && isStreaming && activeStreamingFlow != null) {
        activeStreamingFlow.collectAsStateWithLifecycle().value.takeIf { it.messageId == msg.id }
    } else {
        null
    }
    val displayContent = liveStream?.content ?: msg.content
    val displayReasoning = liveStream?.reasoning ?: msg.reasoning
    val displayThinkingMs = liveStream?.thinkingMs ?: msg.thinkingMs
    val displayHasAnswerStarted = liveStream?.hasAnswerStarted ?: msg.hasAnswerStarted
    val displayToolCalls = liveStream?.toolCalls ?: msg.toolCalls
    var userPinnedReasoning by remember(msg.id) { mutableStateOf<Boolean?>(null) }
    var unifiedProcessExpanded by remember(msg.id) { mutableStateOf(false) }
    var showTools by remember(msg.id) { mutableStateOf(false) }

    if (isUser) {
        // Right-aligned sleek rounded user bubble with real rendered photo thumbnails (Light & Dark contrast verified)
        val bubbleBg = if (isDark) Color(0xFF1A2230) else Color(0xFFE0F2FE)
        val bubbleFg = if (isDark) Color(0xFFF4F4F6) else Color(0xFF0C4A6E)
        val bubbleBorder = if (isDark) Color(0xFF283347) else Color(0xFFBAE6FD)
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
                                    maxDim = 512,
                                    fallbackLabel = label,
                                    fallbackBg = MaterialTheme.colorScheme.surfaceVariant,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .widthIn(min = 120.dp, max = 260.dp)
                                        .heightIn(min = 96.dp, max = 220.dp)
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable { onOpenPhoto(source) },
                                )
                            }
                        }
                    }
                    if (showPerformanceStats && msg.visionGroundingBadge.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Description,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(12.dp),
                                )
                                Text(
                                    text = msg.visionGroundingBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = bubbleFg.copy(alpha = 0.85f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (onOpenQuranHifz != null) {
                        val isAr = LocalIsArabic.current
                        Surface(
                            color = Color(0xFF10B981).copy(alpha = if (isDark) 0.22f else 0.14f),
                            shape = RoundedCornerShape(999.dp),
                            border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.55f)),
                            onClick = onOpenQuranHifz,
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Mic,
                                    contentDescription = null,
                                    tint = if (isDark) Color(0xFF6EE7B7) else Color(0xFF047857),
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    text = if (isAr) "تسميع المقطع" else "Recite & Check Passage",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (isDark) Color(0xFFECFDF5) else Color(0xFF065F46),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    val nonMediaLabels = remember(msg.attachmentLabels, renderableMediaSources) {
                        if (renderableMediaSources.isEmpty()) {
                            msg.attachmentLabels
                        } else {
                            msg.attachmentLabels.drop(renderableMediaSources.size)
                        }
                    }
                    if (nonMediaLabels.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            nonMediaLabels.forEach { lbl ->
                                Surface(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.45f),
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Description,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(13.dp),
                                        )
                                        Text(
                                            text = lbl,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (msg.content.isNotBlank()) {
                        val userTextDir = remember(msg.content) {
                            if (containsFirstStrongRtl(msg.content)) LayoutDirection.Rtl else LayoutDirection.Ltr
                        }
                        val baseUserStyle = dynamicTextStyleForDirection(
                            MaterialTheme.typography.bodyLarge.copy(color = bubbleFg),
                            userTextDir,
                        )
                        val userTextStyle = remember(baseUserStyle, msg.content, tashkeelState) {
                            TashkeelKitabEngine.resolveTextStyle(baseUserStyle, msg.content, tashkeelState)
                        }
                        CompositionLocalProvider(LocalLayoutDirection provides userTextDir) {
                            Text(
                                text = msg.content,
                                style = userTextStyle,
                                modifier = Modifier.align(
                                    if (userTextDir == LayoutDirection.Rtl) AbsoluteAlignment.Right else AbsoluteAlignment.Left,
                                ),
                            )
                        }
                    }
                }
            }

            if (!isStreaming && !isGeneratingAny && msg.content.isNotBlank()) {
                val userActionTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.92f)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(0.dp),
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    IconButton(
                        onClick = { onCopy(msg.content) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = strings.copyLabel,
                            tint = userActionTint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    IconButton(
                        onClick = { onQuote(msg) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.FormatQuote,
                            contentDescription = strings.quoteMessageDesc,
                            tint = userActionTint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    IconButton(
                        onClick = onEditUser,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.Edit,
                            contentDescription = strings.editAndResendDesc,
                            tint = userActionTint,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
        return
    }

    val renderHeader = assistantRenderMode != AssistantRenderMode.FOOTER_ONLY
    val renderBody = assistantRenderMode == AssistantRenderMode.FULL
    val renderFooter = assistantRenderMode != AssistantRenderMode.HEADER_ONLY

    // Assistant message: full-width clean editorial prose directly on background (no noisy outer card!)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (renderHeader && !msg.redacted) {
            if (isStreaming) {
                // Wave-D2 UX #1 + UX #3 (live): fixed-height 3-line rolling thinking viewport (zero scroll jitter!)
                // while reasoning streams; avoid stacking redundant cards alongside the single live activity pill.
                if (displayReasoning.isNotBlank()) {
                    val stillThinking = !displayHasAnswerStarted
                    RollingThinkingViewportCard(
                        reasoning = displayReasoning,
                        thinkingMs = displayThinkingMs,
                        stillThinking = stillThinking,
                        expandedFull = userPinnedReasoning == true,
                        stepCount = msg.agentSteps.size + displayToolCalls.size,
                        onToggleExpand = { willExpand ->
                            userPinnedReasoning = willExpand
                            if (willExpand) onExpandProcessAnchorHold()
                        },
                    )
                } else if (msg.agentSteps.isNotEmpty() || msg.agentSummaryLabel.isNotBlank()) {
                    ResearchStepsCard(
                        messageId = msg.id,
                        steps = msg.agentSteps,
                        summaryLabel = msg.agentSummaryLabel,
                        isRunningBeforeAnswer = !displayHasAnswerStarted,
                    )
                }
            } else {
                // Wave-D2 UX #3 (post-turn): fold thinking + research steps + tool calls into ONE calm collapsible 1-line summary row!
                val postTurnSummary = remember(
                    displayThinkingMs,
                    displayReasoning,
                    msg.agentSteps,
                    msg.agentSummaryLabel,
                    displayToolCalls,
                    msg.sources.size,
                    strings.isArabic,
                ) {
                    TurnProcessSummarizer.summarizeCompletedTurn(
                        thinkingMs = displayThinkingMs,
                        reasoning = displayReasoning,
                        agentSteps = msg.agentSteps,
                        agentSummaryLabel = msg.agentSummaryLabel,
                        toolCalls = displayToolCalls,
                        sourceCount = msg.sources.size,
                        isArabic = strings.isArabic,
                    )
                }
                if (postTurnSummary.hasAnyProcess) {
                    UnifiedTurnProcessSummaryCard(
                        summary = postTurnSummary,
                        reasoning = displayReasoning,
                        agentSteps = msg.agentSteps,
                        toolCalls = displayToolCalls,
                        expanded = unifiedProcessExpanded,
                        showRawTools = showTools,
                        onToggleExpanded = { willExpand ->
                            unifiedProcessExpanded = willExpand
                            if (willExpand) onExpandProcessAnchorHold()
                        },
                        onToggleRawTools = { showTools = !showTools },
                    )
                }
            }
        }

        if (msg.redacted) {
            if (renderBody) {
                Text(
                    text = "[${strings.responseHiddenPrefix}: ${strings.localizeFlagCategory(msg.flagCategory)}]",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        } else {
            if (renderHeader) {
                // Inline local image generation states (Shimmer progress card / Just-in-Time Pack prompt / Result cards)
                val imgGen = msg.imageGenState
                if (imgGen != null) {
                    if (imgGen.phase == ImageGenPhase.NEEDS_PACK) {
                        ImagePackInstallPromptCard(
                            onOpenModels = onOpenModelsForImagePack,
                            lowRamNotice = imageGenLowRamNotice,
                        )
                    } else {
                        ImageGeneratingShimmerCard(
                            genState = imgGen,
                            onCancel = onCancelImageGen,
                        )
                    }
                }

                if (msg.generatedImageRefs.isNotEmpty()) {
                    msg.generatedImageRefs.forEach { ref ->
                        GeneratedImageResultCard(
                            mediaRef = ref,
                            aspectRatio = msg.generatedImageAspect,
                            harmonizedArabicText = msg.harmonizedArabicText,
                            harmonizedArabicPresetWire = msg.harmonizedArabicPresetWire,
                            revisionKey = msg.harmonizedImageRevision,
                            onOpenLightbox = { onOpenGeneratedImage(ref) },
                            onSaveToGallery = { onSaveGeneratedImage(ref) },
                            onShareImage = { onShareGeneratedImage(ref) },
                            onEditFix = { onEditGeneratedImage(ref) },
                            onBrushInpaint = { onBrushInpaintGeneratedImage(ref) },
                            isUpscaling = upscalingImageRef == ref,
                            onUpscale4x = { onUpscaleGeneratedImage(ref) },
                            onAdjustArabicTypography = { newText, newPreset, dx, dy ->
                                onAdjustArabicTypography(ref, newText, newPreset, dx, dy)
                            },
                            onReportImage = onFlag,
                        )
                    }
                }

                if (msg.officeArtifactPaths.isNotEmpty()) {
                    msg.officeArtifactPaths.forEach { filePath ->
                        OfficeDocumentArtifactCard(
                            filePath = filePath,
                            hasSafWorkspace = hasSafWorkspace,
                            onOpen = { onOpenOfficeFile(filePath) },
                            onShare = { onShareOfficeFile(filePath) },
                            onSaveToWorkspace = { onSaveOfficeFileToWorkspace(filePath) },
                        )
                    }
                }
            }

            if (renderBody) {
                val imgGen = msg.imageGenState
                if (displayContent.isBlank() && isStreaming && displayReasoning.isBlank() && msg.agentSteps.isEmpty() && imgGen == null && msg.generatedImageRefs.isEmpty()) {
                    SlowBlinkCursorDot(modifier = Modifier.padding(vertical = 4.dp))
                } else if (displayContent.isNotBlank()) {
                    if (isStreaming) {
                        MarkdownMessageBody(
                            text = displayContent,
                            isStreaming = true,
                            onCopyCode = onCopy,
                            onPreviewArtifact = onPreviewArtifact,
                            onShareArtifact = onShareArtifact,
                        )
                    } else {
                        // Partial text selection cleanly enabled for completed replies (disabled during live streaming so handles never jump)
                        SelectionContainer {
                            MarkdownMessageBody(
                                text = displayContent,
                                isStreaming = false,
                                onCopyCode = onCopy,
                                onPreviewArtifact = onPreviewArtifact,
                                onShareArtifact = onShareArtifact,
                            )
                        }
                    }
                }
            }

            if (renderFooter && !isStreaming && msg.sources.isNotEmpty() && displayContent.isNotBlank()) {
                SourceCardsRow(
                    sources = msg.sources,
                    onOpenSource = onOpenSource,
                )
            }
        }

        // [P1-2] / [P1-3] + Wave-D2 UX #4: Honest inline Continue / Retry failure recovery row
        // for interrupted turns, context compaction, loop stops, or mid-stream errors (with plain cause + collapsible Details).
        val isOrphanEmpty = !isStreaming && HarmonyViewModel.isOrphanEmptyAssistantRow(msg)
        val failurePresentation = remember(
            isStreaming,
            msg.redacted,
            msg.interrupted,
            isOrphanEmpty,
            msg.loopStopped,
            msg.failureDetail,
            msg.hitContextCompaction,
            msg.content.isNotBlank(),
            strings.isArabic,
        ) {
            if (!isStreaming && !msg.redacted) {
                TurnFailureClassifier.classify(
                    interrupted = msg.interrupted || isOrphanEmpty,
                    loopStopped = msg.loopStopped,
                    errorDetail = msg.failureDetail,
                    hitContextCompaction = msg.hitContextCompaction,
                    hasPartialContent = msg.content.isNotBlank(),
                    isArabic = strings.isArabic,
                )
            } else {
                null
            }
        }
        if (renderFooter && failurePresentation != null) {
            InterruptedResponseRecoveryChip(
                hasPartialContent = msg.content.isNotBlank(),
                enabled = !isGeneratingAny,
                failurePresentation = failurePresentation,
                onContinue = onContinueInterrupted,
                onRetry = onRegenerate,
            )
        }

        // Accessible high-contrast action row (Copy / Listen / Retry / Branch / Share / Flag + opt-in tok/s)
        // Each IconButton enforces >= 48dp touch target for WCAG 2.2 / Material 3 accessibility.
        if (renderFooter && !isStreaming && !msg.redacted && !isOrphanEmpty) {
            val actionTint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.92f)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(0.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                if (msg.content.isNotBlank()) {
                    IconButton(
                        onClick = { onCopy(msg.content) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = strings.copyLabel,
                            tint = actionTint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(
                        onClick = { onQuote(msg) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.FormatQuote,
                            contentDescription = strings.quoteMessageDesc,
                            tint = actionTint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(
                        onClick = onToggleSpeak,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = if (isSpeaking) Icons.Default.StopCircle else Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = if (isSpeaking) strings.stopReadingAloudDesc else strings.readAloudDesc,
                            tint = if (isSpeaking) MaterialTheme.colorScheme.primary else actionTint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                if (!isGeneratingAny) {
                    IconButton(
                        onClick = onRegenerate,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = strings.retryDesc,
                            tint = actionTint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(
                        onClick = onFork,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.AltRoute,
                            contentDescription = strings.branchHereDesc,
                            tint = actionTint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                if (msg.content.isNotBlank()) {
                    IconButton(
                        onClick = { onShare(msg.content) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.Share,
                            contentDescription = strings.artifactShareLabel,
                            tint = actionTint,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                IconButton(
                    onClick = onFlag,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        Icons.Default.Flag,
                        contentDescription = strings.flagOutputDesc,
                        tint = if (msg.flagged) MaterialTheme.colorScheme.error else actionTint,
                        modifier = Modifier.size(18.dp),
                    )
                }
                val showArabicTashkeelToggle = remember(msg.content, tashkeelState.ttfInstalled) {
                    onCycleAutoTashkeel != null &&
                        tashkeelState.ttfInstalled &&
                        msg.content.isNotBlank() &&
                        TashkeelKitabEngine.containsArabicScript(msg.content) &&
                        !TashkeelKitabEngine.isSacredQuranOrTajweedText(msg.content)
                }
                if (showArabicTashkeelToggle && onCycleAutoTashkeel != null) {
                    Surface(
                        color = if (tashkeelState.mode.isEnabled) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.82f)
                        } else {
                            Color.Transparent
                        },
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(
                            1.dp,
                            if (tashkeelState.mode.isEnabled) {
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                        ),
                        onClick = onCycleAutoTashkeel,
                        modifier = Modifier
                            .padding(start = 4.dp)
                            .heightIn(min = 48.dp)
                            .semantics {
                                contentDescription = strings.autoTashkeelToggleDesc
                            },
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = strings.autoTashkeelModeShortLabel(tashkeelState.mode),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = if (tashkeelState.mode.isEnabled) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    actionTint
                                },
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (showPerformanceStats) {
                    val displayTtftMs = liveStream?.ttftMs ?: msg.ttftMs
                    val displayTokPerSec = liveStream?.tokPerSec ?: msg.tokPerSec
                    val displayCompletionTokens = liveStream?.completionTokens?.takeIf { it > 0 } ?: msg.completionTokens
                    val telemetryChip = remember(displayTtftMs, displayTokPerSec, displayCompletionTokens) {
                        BubbleTelemetryFormatter.format(
                            ttftMs = displayTtftMs,
                            tokPerSec = displayTokPerSec,
                            completionTokens = displayCompletionTokens,
                        )
                    }
                    if (telemetryChip != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .align(Alignment.CenterVertically)
                                .padding(start = 6.dp)
                                .semantics {
                                    contentDescription = telemetryChip.accessibilityDescription(strings.isArabic)
                                },
                        ) {
                            Text(
                                text = isolateLtr(telemetryChip.displayText),
                                style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Ltr),
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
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
                    val preferArabicFollowUps = remember(strings.isArabic, msg.content, prevUserContent) {
                        resolveFollowUpPreferArabic(
                            isArabicUi = strings.isArabic,
                            assistantContent = msg.content,
                            previousUserContent = prevUserContent,
                        )
                    }
                    val followUpDir = if (preferArabicFollowUps) LayoutDirection.Rtl else LocalLayoutDirection.current
                    CompositionLocalProvider(LocalLayoutDirection provides followUpDir) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(top = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            followUps.forEach { label ->
                                val localizedLabel = strings.localizeFollowUp(
                                    raw = label,
                                    forceArabic = preferArabicFollowUps,
                                )
                                QuickPhotoChip(
                                    label = localizedLabel,
                                    onClick = { onFollowUpClick(localizedLabel) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun InterruptedResponseRecoveryChip(
    hasPartialContent: Boolean,
    enabled: Boolean,
    failurePresentation: TurnFailurePresentation? = null,
    onContinue: () -> Unit,
    onRetry: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    var showDetails by remember(failurePresentation?.technicalDetails) { mutableStateOf(false) }
    val bg = if (isDark) Color(0xFF231A09) else Color(0xFFFEF3C7)
    val fg = if (isDark) Color(0xFFFDE68A) else Color(0xFF78350F)
    val border = if (isDark) Color(0xFFF59E0B).copy(alpha = 0.35f) else Color(0xFFD97706).copy(alpha = 0.45f)
    val headlineText = failurePresentation?.headline
        ?: if (hasPartialContent) strings.interruptedResponseLabel else strings.interruptedEmptyLabel
    val guidanceText = failurePresentation?.guidance.orEmpty()
    val technicalDetails = failurePresentation?.technicalDetails.orEmpty()

    Surface(
        color = bg,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, border),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .align(Alignment.CenterVertically),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = headlineText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = fg,
                    )
                    if (guidanceText.isNotBlank()) {
                        Text(
                            text = guidanceText,
                            style = MaterialTheme.typography.labelSmall,
                            color = fg.copy(alpha = 0.88f),
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (hasPartialContent) {
                        TextButton(
                            onClick = onContinue,
                            enabled = enabled,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(strings.continueActionLabel, color = fg, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    TextButton(
                        onClick = onRetry,
                        enabled = enabled,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(strings.retryDesc, color = fg, fontWeight = FontWeight.SemiBold)
                    }
                    if (technicalDetails.isNotBlank()) {
                        TextButton(
                            onClick = { showDetails = !showDetails },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = if (showDetails) strings.failureDetailsHideLabel else strings.failureDetailsShowLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = fg.copy(alpha = 0.85f),
                            )
                        }
                    }
                }
            }
            if (showDetails && technicalDetails.isNotBlank()) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Surface(
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = technicalDetails,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            style = TextStyle(textDirection = TextDirection.Ltr),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EditPromptDialog(
    initialText: String,
    isIncognito: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val strings = LocalAppStrings.current
    val isArabic = LocalIsArabic.current
    var draft by rememberSaveable(initialText) { mutableStateOf(initialText) }
    val keyboardOptions = remember(isIncognito, isArabic) {
        ChatComposerImePolicy.buildComposerKeyboardOptions(
            isIncognito = isIncognito,
            isArabicUi = isArabic,
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.editMessageTitle) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                IncognitoKeyboardScope(enabled = isIncognito) {
                    DynamicBidiInputScope(draft) { inputDir ->
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            textStyle = dynamicInputTextStyle(inputDir),
                            keyboardOptions = keyboardOptions,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(draft) },
                enabled = draft.isNotBlank(),
            ) {
                Text(strings.sendLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(strings.cancelLabel) }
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
    contentScale: ContentScale = ContentScale.Crop,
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
            contentScale = contentScale,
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
    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    var userToggled by remember(messageId) { mutableStateOf<Boolean?>(null) }
    val expanded = userToggled ?: (isRunningBeforeAnswer && steps.isNotEmpty())
    val activeStep = steps.firstOrNull { it.status == AgentStepStatus.RUNNING }
    val headerText = when {
        isRunningBeforeAnswer && activeStep != null -> activeStep.title
        summaryLabel.isNotBlank() -> summaryLabel
        steps.isNotEmpty() -> if (strings.isArabic) {
            "اكتملت ${steps.count { it.status == AgentStepStatus.DONE }}/${steps.size} خطوات"
        } else {
            "${steps.count { it.status == AgentStepStatus.DONE }}/${steps.size} steps completed"
        }
        else -> if (strings.isArabic) "ملخص البحث" else "Research summary"
    }
    val doneTint = if (isDark) Color(0xFF34D399) else Color(0xFF047857)
    val failTint = if (isDark) Color(0xFFFBBF24) else Color(0xFFB45309)

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(14.dp))
            .semantics {
                if (steps.isNotEmpty()) {
                    stateDescription = if (expanded) strings.expandedStateDesc else strings.collapsedStateDesc
                }
                if (isRunningBeforeAnswer) {
                    liveRegion = LiveRegionMode.Polite
                }
            }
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
                                    contentDescription = if (strings.isArabic) "مكتمل" else "Done",
                                    tint = doneTint,
                                    modifier = Modifier.size(14.dp),
                                )
                                AgentStepStatus.RUNNING -> SlowBlinkCursorDot(
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                AgentStepStatus.FAILED -> Icon(
                                    Icons.Default.Close,
                                    contentDescription = if (strings.isArabic) "غير متاح" else "Unavailable",
                                    tint = failTint,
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
                                        text = stripMarkdownPreview(step.detail),
                                        style = MaterialTheme.typography.labelSmall.copy(textDirection = TextDirection.Content),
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
                    .widthIn(min = 205.dp, max = 280.dp)
                    .heightIn(min = 48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .semantics(mergeDescendants = true) { role = Role.Button }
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
                        if (src.provider.isNotBlank()) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(6.dp),
                            ) {
                                Text(
                                    text = src.provider,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                )
                            }
                        }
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
            .navigationBarsPadding()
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
                modifier = Modifier.weight(1f, fill = false),
            )
            if (source.provider.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = source.provider,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }
        }
        Text(
            text = source.title.ifBlank { source.domain },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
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
            Text(LocalAppStrings.current.openInBrowserLabel)
        }
    }
}

@Composable
private fun CompactedMemoryDividerPill(
    onClick: () -> Unit,
) {
    val strings = LocalAppStrings.current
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
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    text = strings.earlierCompactedDivider,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier.weight(1f),
            color = MaterialTheme.colorScheme.outlineVariant,
        )
    }
}

@Composable
internal fun RenameConversationDialog(
    initialTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val strings = LocalAppStrings.current
    var draft by rememberSaveable(initialTitle) { mutableStateOf(initialTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.renameDialogTitle) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                DynamicBidiInputScope(draft) { inputDir ->
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        textStyle = dynamicInputTextStyle(inputDir),
                        singleLine = true,
                        placeholder = { Text(strings.renameDialogTitle) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(draft) },
                enabled = draft.trim().isNotEmpty(),
            ) {
                Text(strings.saveLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(strings.cancelLabel) }
        },
    )
}

internal fun clampLightboxPanOffset(
    offsetX: Float,
    offsetY: Float,
    scale: Float,
    containerWidthPx: Int,
    containerHeightPx: Int,
): Offset {
    if (scale <= 1.01f || containerWidthPx <= 0 || containerHeightPx <= 0) return Offset.Zero
    val maxX = (containerWidthPx * (scale - 1f)) / 2f
    val maxY = (containerHeightPx * (scale - 1f)) / 2f
    return Offset(
        x = offsetX.coerceIn(-maxX, maxX),
        y = offsetY.coerceIn(-maxY, maxY),
    )
}

@Composable
private fun PhotoLightboxDialog(
    refOrDataUri: String,
    isAiGenerated: Boolean = false,
    onDismiss: () -> Unit,
    onEditFix: (() -> Unit)? = null,
    onBrushInpaint: (() -> Unit)? = null,
    onReportImage: (() -> Unit)? = null,
    onToast: (String) -> Unit,
) {
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    var isLoading by remember(refOrDataUri) { mutableStateOf(true) }
    var fullImage by remember(refOrDataUri) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(refOrDataUri) {
        isLoading = true
        fullImage = null
        fullImage = runCatching {
            MediaCache.loadFullBitmapAsync(context, refOrDataUri)?.asImageBitmap()
        }.getOrNull()
        isLoading = false
    }
    var scale by remember(refOrDataUri) { mutableFloatStateOf(1f) }
    var offset by remember(refOrDataUri) { mutableStateOf(Offset.Zero) }
    var containerSize by remember(refOrDataUri) { mutableStateOf(IntSize.Zero) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        val dialogView = LocalView.current
        SideEffect {
            dialogWindow?.let { win ->
                val ctrl = WindowCompat.getInsetsController(win, dialogView)
                ctrl.isAppearanceLightStatusBars = false
                ctrl.isAppearanceLightNavigationBars = false
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF5000000))
                .safeDrawingPadding()
                .onSizeChanged { containerSize = it },
        ) {
            val bmp = fullImage
            if (bmp != null) {
                Image(
                    bitmap = bmp,
                    contentDescription = strings.fullPhotoDesc,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(refOrDataUri) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val nextScale = (scale * zoom).coerceIn(1f, 4f)
                                scale = nextScale
                                offset = clampLightboxPanOffset(
                                    offsetX = offset.x + pan.x,
                                    offsetY = offset.y + pan.y,
                                    scale = nextScale,
                                    containerWidthPx = containerSize.width,
                                    containerHeightPx = containerSize.height,
                                )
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
            } else if (isLoading) {
                Text(
                    text = if (strings.isArabic) "جارٍ تحميل الصورة…" else "Loading photo…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.BrokenImage,
                        contentDescription = null,
                        tint = Color(0xFF94A3B8),
                        modifier = Modifier.size(40.dp),
                    )
                    Text(
                        text = if (strings.isArabic) "تعذر تحميل الصورة" else "Unable to load photo",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFE2E8F0),
                        textAlign = TextAlign.Center,
                    )
                    OutlinedButton(onClick = onDismiss) {
                        Text(strings.closeLabel, color = Color.White)
                    }
                }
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
                        Icon(Icons.Default.Close, contentDescription = strings.closeLabel, tint = Color.White)
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // 1-Tap Save to Gallery (MediaStore Pictures/Harmony, 0 storage permissions!)
                    Surface(
                        color = Color(0xAA0E1015),
                        shape = CircleShape,
                    ) {
                        IconButton(
                            onClick = {
                                scope.launch {
                                    val ok = MediaCache.saveImageToGallery(
                                        context = context,
                                        refOrDataUri = refOrDataUri,
                                        isAiGenerated = isAiGenerated,
                                    )
                                    onToast(
                                        if (ok) strings.imageGen.savedToGalleryToast else strings.imageGen.saveGalleryFailedToast,
                                    )
                                }
                            },
                        ) {
                            Icon(Icons.Default.Download, contentDescription = strings.imageGen.saveToGalleryLabel, tint = Color.White)
                        }
                    }

                    if (onEditFix != null) {
                        Surface(
                            color = Color(0xAA0E1015),
                            shape = CircleShape,
                        ) {
                            IconButton(onClick = onEditFix) {
                                Icon(Icons.Default.Edit, contentDescription = strings.imageGen.editFixLabel, tint = Color.White)
                            }
                        }
                    }

                    if (onBrushInpaint != null) {
                        Surface(
                            color = Color(0xAA0E1015),
                            shape = CircleShape,
                        ) {
                            IconButton(onClick = onBrushInpaint) {
                                Icon(
                                    imageVector = Icons.Default.Brush,
                                    contentDescription = strings.imageGen.flux2InpaintActionLabel,
                                    tint = Color.White,
                                )
                            }
                        }
                    }

                    if (onReportImage != null) {
                        Surface(
                            color = Color(0xAA0E1015),
                            shape = CircleShape,
                        ) {
                            IconButton(onClick = onReportImage) {
                                Icon(Icons.Default.Flag, contentDescription = strings.imageGen.reportImageLabel, tint = Color.White)
                            }
                        }
                    }

                    // 1-Tap Share via FileProvider preserving lossless image/png or image/jpeg MIME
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
                                                type = MediaCache.mimeTypeForFile(file)
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(Intent.createChooser(share, strings.sharePhotoChooserTitle))
                                        }.onFailure {
                                            onToast(strings.unableToSharePhotoToast)
                                        }
                                    } else {
                                        onToast(strings.photoUnavailableToShareToast)
                                    }
                                }
                            },
                        ) {
                            Icon(Icons.Default.Share, contentDescription = strings.sharePhotoDesc, tint = Color.White)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun FlagOutputDialog(
    modality: FlagReportStore.Modality = FlagReportStore.Modality.CHAT,
    isIncognito: Boolean = false,
    onDismiss: () -> Unit,
    onSubmit: (category: String, note: String, redactLocally: Boolean) -> Unit,
) {
    val strings = LocalAppStrings.current
    val categories = FlagReportStore.categoriesFor(modality)
    var selectedCategory by rememberSaveable(modality.wire) { mutableStateOf(categories.first()) }
    var note by rememberSaveable(modality.wire) { mutableStateOf("") }
    var redactLocally by rememberSaveable(modality.wire) { mutableStateOf(true) }

    val dialogTitle = when (modality) {
        FlagReportStore.Modality.CHAT -> strings.reportResponseTitle
        FlagReportStore.Modality.IMAGE -> strings.imageGen.reportImageDialogTitle
        FlagReportStore.Modality.VOICE -> strings.reportVoiceDialogTitle
        FlagReportStore.Modality.OCR -> strings.reportOcrDialogTitle
    }
    val hideLocallyLabel = when (modality) {
        FlagReportStore.Modality.CHAT -> strings.hideResponseLocallyLabel
        FlagReportStore.Modality.IMAGE -> strings.hideImageLocallyLabel
        FlagReportStore.Modality.VOICE -> strings.hideVoiceLocallyLabel
        FlagReportStore.Modality.OCR -> strings.hideOcrLocallyLabel
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(dialogTitle)
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = if (isIncognito) strings.reportIncognitoPrivacySubtitle else strings.reportPrivacySubtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                categories.forEach { cat ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .selectable(
                                selected = selectedCategory == cat,
                                role = Role.RadioButton,
                                onClick = { selectedCategory = cat },
                            ),
                    ) {
                        RadioButton(
                            selected = selectedCategory == cat,
                            onClick = null,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(strings.localizeFlagCategory(cat), style = MaterialTheme.typography.bodySmall)
                    }
                }
                DynamicBidiInputScope(note) { inputDir ->
                    OutlinedTextField(
                        value = note,
                        onValueChange = { note = it },
                        textStyle = dynamicInputTextStyle(inputDir),
                        label = { Text(strings.optionalNoteLabel) },
                        maxLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = redactLocally,
                            role = Role.Checkbox,
                            onValueChange = { redactLocally = it },
                        ),
                ) {
                    Checkbox(checked = redactLocally, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    Text(hideLocallyLabel, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(selectedCategory, note, redactLocally) }) {
                Text(strings.saveFlagBtn)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(strings.cancelLabel)
            }
        },
    )
}

internal fun parseTypedSlashCommand(raw: String): Pair<SlashCommand, String>? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("/")) return null
    val splitIdx = trimmed.indexOfFirst { it.isWhitespace() }
    val token = (if (splitIdx == -1) trimmed else trimmed.substring(0, splitIdx)).lowercase(Locale.ROOT)
    val arg = if (splitIdx == -1) "" else trimmed.substring(splitIdx + 1).trim()
    val cmd = SlashCommand.entries.firstOrNull { it.command.equals(token, ignoreCase = true) } ?: return null
    return cmd to arg
}

internal fun stripMarkdownPreview(raw: String): String = raw
    .replace(Regex("```[a-zA-Z0-9_+-]*"), " ")
    .replace("```", " ")
    .replace(Regex("(?m)^#{1,6}\\s+"), "")
    .replace(Regex("\\*\\*([^*]+)\\*\\*"), "$1")
    .replace(Regex("__([^_]+)__"), "$1")
    .replace(Regex("`([^`]+)`"), "$1")
    .replace(Regex("\\[([^\\]]+)]\\([^)]+\\)"), "$1")
    .replace(Regex("\\s+"), " ")
    .trim()

internal fun formatGentleStatusBanner(banner: String, isArabic: Boolean): String {
    val trimmed = banner.trim()
    HarmonyViewModel.sanitizeAttachmentErrorBanner(trimmed, isArabic)?.let { return it }
    if (isArabic) {
        if (trimmed.startsWith("Engine failed to start", ignoreCase = true)) {
            val detail = trimmed.substringAfter(":", "").trim()
            return if (detail.isBlank()) {
                "تعذّر تشغيل المحرك المحلي."
            } else {
                "تعذّر تشغيل المحرك المحلي: ${isolateLtr(detail)}"
            }
        }
        if (trimmed.startsWith("Not enough free memory", ignoreCase = true)) {
            val detail = trimmed.substringAfter("—", "").trim()
            return if (detail.isBlank()) {
                "لا توجد ذاكرة كافية متاحة لتشغيل النموذج."
            } else {
                "لا توجد ذاكرة كافية متاحة: ${isolateLtr(detail)}"
            }
        }
        if (trimmed.startsWith("Stopping engine", ignoreCase = true)) {
            return "جارٍ إيقاف المحرك وتحرير الذاكرة…"
        }
    }
    return trimmed
}

internal fun formatSelfHealBanner(banner: String, isArabic: Boolean): String {
    val trimmed = banner.trim()
    if (!isArabic || trimmed.isBlank()) return trimmed
    return when {
        trimmed.contains("CPU fallback", ignoreCase = true) ->
            "تم اكتشاف ضغط في ذاكرة الجهاز خلال الجلسة السابقة — تم التبديل تلقائياً إلى وضع المعالج الموفّر للذاكرة."
        trimmed.contains("RAM budget", ignoreCase = true) ||
            trimmed.contains("memory pressure", ignoreCase = true) ||
            trimmed.contains("low-memory", ignoreCase = true) ||
            trimmed.contains("LMK", ignoreCase = true) ->
            "تعافت الجلسة من ضغط ذاكرة النظام وتم تقليل استهلاك الذاكرة تلقائياً للاستقرار."
        else -> trimmed
    }
}

@Composable
private fun WelcomeOnboardingCard(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onOpenCustomModels: () -> Unit,
    onToast: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.padding(horizontal = 4.dp, vertical = 8.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        FirstTimeModelSetupContent(
            state = state,
            vm = vm,
            onRequestNotifications = onRequestNotifications,
            onPreviewDemo = {
                vm.dismissOnboarding()
                vm.enterPreviewDemoMode()
            },
            onOpenCustomModels = onOpenCustomModels,
            onToast = onToast,
            showComplianceFooter = false,
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 560.dp),
        )
    }
}

@Composable
private fun OfficeDocumentArtifactCard(
    filePath: String,
    hasSafWorkspace: Boolean,
    onOpen: () -> Unit,
    onShare: () -> Unit,
    onSaveToWorkspace: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val file = remember(filePath) { File(filePath) }
    val fmt = remember(filePath) { OfficeFormat.fromFileName(file.name) }
    val sizeKb = remember(filePath) { (file.length().coerceAtLeast(1L) + 1023L) / 1024L }
    val docIcon = if (fmt == OfficeFormat.PDF) Icons.Default.PictureAsPdf else Icons.Default.Description

    Surface(
        onClick = onOpen,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = docIcon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = file.name,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${isolateLtr(fmt?.label ?: "OFFICE")} · ${strings.formatKbSize(sizeKb)} · ${strings.files.officeDocReadyLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onOpen,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.OpenInNew,
                    contentDescription = strings.files.officeDocOpenBtn,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
            if (hasSafWorkspace) {
                IconButton(
                    onClick = onSaveToWorkspace,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.FolderOpen,
                        contentDescription = strings.files.officeDocSaveFolderBtn,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            IconButton(
                onClick = onShare,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Share,
                    contentDescription = strings.files.officeDocShareBtn,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}
