// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.harmony.qwen4.arabic.LocalTashkeelRenderState
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FeatureConsent
import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.rememberLiveNetworkStatus
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.HarmonyPackStatus
import com.harmony.qwen4.models.HarmonyPackTransferSnapshot
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRole
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

enum class AppDestination {
    CHAT,
    MODELS,
    API_HUB,
    SETTINGS,
    DEVELOPER_OPTIONS,
}

/**
 * Pure JVM-testable parent-back resolver so pressing Back from Developer Options,
 * Settings -> AI Models, or Developer Options -> API Hub returns to the exact caller screen.
 */
internal fun resolveBackDestination(
    current: AppDestination,
    modelsReturnDest: AppDestination = AppDestination.CHAT,
    apiHubReturnDest: AppDestination = AppDestination.CHAT,
): AppDestination = when (current) {
    AppDestination.CHAT -> AppDestination.CHAT
    AppDestination.DEVELOPER_OPTIONS -> AppDestination.SETTINGS
    AppDestination.SETTINGS -> AppDestination.CHAT
    AppDestination.MODELS -> if (modelsReturnDest == AppDestination.SETTINGS) AppDestination.SETTINGS else AppDestination.CHAT
    AppDestination.API_HUB -> when (apiHubReturnDest) {
        AppDestination.DEVELOPER_OPTIONS -> AppDestination.DEVELOPER_OPTIONS
        AppDestination.SETTINGS -> AppDestination.SETTINGS
        else -> AppDestination.CHAT
    }
}

/**
 * Pure JVM-testable first-time model download gate:
 * shows the welcoming 10 GB vs 20 GB setup screen immediately on fresh install when no required
 * offline model files exist and onboarding has not been dismissed.
 */
fun shouldShowFirstTimeModelSetup(
    hasRequiredModelFiles: Boolean,
    onboardingDismissed: Boolean,
    endpointMode: EndpointMode,
    engineRunning: Boolean,
    localFilesLoaded: Boolean,
    disclaimerAccepted: Boolean,
    onboardingDownloadActive: Boolean = false,
    currentDestination: AppDestination = AppDestination.CHAT,
): Boolean {
    if (currentDestination != AppDestination.CHAT) return false
    if (onboardingDownloadActive && !onboardingDismissed) return true
    if (hasRequiredModelFiles || onboardingDismissed || engineRunning) return false
    if (endpointMode != EndpointMode.LOCAL_NPU) return false
    if (disclaimerAccepted && !localFilesLoaded) return false
    return true
}

@Composable
fun HarmonyApp(
    vm: HarmonyViewModel,
    isArabic: Boolean? = null,
) {
    // Root collects cold/discrete UI state only; hot 41.6 Hz streaming tokens live in
    // vm.activeStreamingMessage collected strictly inside the active streaming ChatMessageCard ([P0-7]).
    val state by vm.ui.collectAsStateWithLifecycle()
    val tashkeelState by vm.tashkeelRenderState.collectAsStateWithLifecycle()
    val effectiveDarkTheme = LocalHarmonyDarkTheme.current
    LaunchedEffect(effectiveDarkTheme) {
        vm.setEffectiveDarkThemeForTashkeel(effectiveDarkTheme)
    }
    val context = LocalContext.current
    val adaptive = LocalHarmonyAdaptiveSpec.current
    var dest by rememberSaveable { mutableStateOf(AppDestination.CHAT) }
    var modelsReturnDest by rememberSaveable { mutableStateOf(AppDestination.CHAT) }
    var apiHubReturnDest by rememberSaveable { mutableStateOf(AppDestination.CHAT) }
    var sidebarVisible by rememberSaveable { mutableStateOf(true) }
    var renamingConversation by remember { mutableStateOf<ConversationSummary?>(null) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // Observe external entrypoint chat navigation requests (ShareSheet, PROCESS_TEXT, ACTION_ASSIST,
    // Widgets, QS tile, notification tap — #207 item 3).
    LaunchedEffect(state.navigateToChatNonce) {
        if (state.navigateToChatNonce > 0L) {
            dest = AppDestination.CHAT
            if (!adaptive.usePermanentDrawer && drawerState.isOpen) {
                drawerState.close()
            }
        }
    }

    val effectiveArabic = isArabic ?: resolveIsArabic(state.appLanguage, Locale.getDefault())
    val strings = stringsForLanguage(effectiveArabic)
    val layoutDir = if (effectiveArabic) LayoutDirection.Rtl else LayoutDirection.Ltr

    val hasTrunk = remember(state.localFiles, state.activeCustomProfileId, state.customProfiles, state.persistedSafReadUris) {
        val hasCustom = state.activeCustomProfileId.isNotBlank() &&
            state.customProfiles.any { it.id == state.activeCustomProfileId && it.isTrunkAvailable(state.persistedSafReadUris) }
        hasCustom || state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
    }
    val hasRequiredModelFiles = remember(state.localFiles, state.activeCustomProfileId, state.customProfiles, state.persistedSafReadUris) {
        val hasCustom = state.activeCustomProfileId.isNotBlank() &&
            state.customProfiles.any { it.id == state.activeCustomProfileId && it.isTrunkAvailable(state.persistedSafReadUris) }
        val hasTrunkFile = state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
        val hasTokFile = state.localFiles.any { !it.isPartial && it.role == ModelRole.TOKENIZER }
        hasCustom || (hasTrunkFile && hasTokFile)
    }
    val onboardingDownloadActive = state.onboardingAutoStartPending &&
        state.downloads.values.any { it.state == "RUNNING" || it.state == "ENQUEUED" }
    val showFirstTimeSetup = shouldShowFirstTimeModelSetup(
        hasRequiredModelFiles = hasRequiredModelFiles,
        onboardingDismissed = state.onboardingDismissed,
        endpointMode = state.endpointMode,
        engineRunning = state.telemetry.running,
        localFilesLoaded = state.localFilesLoaded,
        disclaimerAccepted = state.disclaimerAccepted,
        onboardingDownloadActive = onboardingDownloadActive,
        currentDestination = dest,
    )

    CompositionLocalProvider(
        LocalAppStrings provides strings,
        LocalIsArabic provides effectiveArabic,
        LocalLayoutDirection provides layoutDir,
        LocalTashkeelRenderState provides tashkeelState,
    ) {
        // Predictive-back for secondary destinations and modal drawer.
        // Compose BackHandler uses LIFO precedence: later handler runs first, so closing
        // an open navigation drawer ALWAYS takes priority over returning dest to parent/CHAT.
        BackHandler(enabled = dest != AppDestination.CHAT && (adaptive.usePermanentDrawer || !drawerState.isOpen)) {
            dest = resolveBackDestination(dest, modelsReturnDest, apiHubReturnDest)
        }
        BackHandler(enabled = !adaptive.usePermanentDrawer && drawerState.isOpen) {
            scope.launch { drawerState.close() }
        }

        // Contextual POST_NOTIFICATIONS launcher (triggered ONLY on user Download / Start tap, never on frame 1!)
        var showNotifSettingsDialog by rememberSaveable { mutableStateOf(false) }
        val hostActivity = remember(context) { context.findHostActivity() }
        val shouldShowNotifRationale: () -> Boolean = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                hostActivity?.let {
                    ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.POST_NOTIFICATIONS)
                } ?: false
            } else {
                false
            }
        }
        val notifLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { granted ->
            vm.markPostNotificationsPermissionRequested()
            if (!granted && RuntimePermissionPolicy.isPermanentlyDeniedAfterResult(
                    granted = false,
                    shouldShowRationale = shouldShowNotifRationale(),
                )
            ) {
                showNotifSettingsDialog = true
            }
        }

        val requestNotifIfNeeded: () -> Unit = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                when (
                    RuntimePermissionPolicy.resolveAction(
                        isGranted = granted,
                        wasRequestedBefore = state.postNotificationsPermissionRequested,
                        shouldShowRationale = shouldShowNotifRationale(),
                    )
                ) {
                    PermissionRequestAction.ALREADY_GRANTED -> Unit
                    PermissionRequestAction.SHOW_PERMANENT_DENIAL_SETTINGS_DIALOG -> {
                        showNotifSettingsDialog = true
                    }
                    PermissionRequestAction.REQUEST_SYSTEM_PROMPT -> {
                        vm.markPostNotificationsPermissionRequested()
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
            }
        }

        val showToast: (String) -> Unit = { msg ->
            scope.launch { snackbarHostState.showSnackbar(msg) }
        }

        if (showNotifSettingsDialog) {
            AlertDialog(
                onDismissRequest = { showNotifSettingsDialog = false },
                title = { Text(strings.permNotifDeniedDialogTitle) },
                text = {
                    Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                        Text(strings.permNotifDeniedDialogBody)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showNotifSettingsDialog = false }) {
                        Text(strings.permContinueWithoutNotifBtn)
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            showNotifSettingsDialog = false
                            runCatching {
                                context.startActivity(RuntimePermissionPolicy.createAppSettingsIntent(context))
                            }.onFailure {
                                showToast(strings.openAppSettingsFailedToast)
                            }
                        },
                    ) {
                        Text(strings.openAppSettingsBtn)
                    }
                },
            )
        }

        LaunchedEffect(state.memoryFeedback?.nonce) {
            val ev = state.memoryFeedback ?: return@LaunchedEffect
            val msg = strings.memoryFeedbackMessage(ev.kind, ev.summary)
            if (msg.isNotBlank()) {
                val res = snackbarHostState.showSnackbar(
                    message = msg,
                    actionLabel = if (ev.canUndo) strings.undoLabel else null,
                    withDismissAction = true,
                    duration = SnackbarDuration.Short,
                )
                if (res == SnackbarResult.ActionPerformed && ev.canUndo) {
                    vm.undoLastMemoryMutation()
                } else {
                    vm.dismissMemoryFeedback()
                }
            } else {
                vm.dismissMemoryFeedback()
            }
        }

        val toggleHistoryDrawer: () -> Unit = {
            if (adaptive.usePermanentDrawer) {
                sidebarVisible = !sidebarVisible
            } else {
                scope.launch { drawerState.open() }
            }
        }

        @Composable
        fun DrawerContent(permanent: Boolean) {
            ChatHistoryDrawerSheet(
                state = state,
                modelsReady = hasTrunk,
                permanent = permanent,
                onNewChat = {
                    vm.newChat()
                    dest = AppDestination.CHAT
                    if (!permanent) scope.launch { drawerState.close() }
                },
                onSelectConversation = { id ->
                    vm.selectConversation(id)
                    dest = AppDestination.CHAT
                    if (!permanent) scope.launch { drawerState.close() }
                },
                onTogglePin = { id -> vm.togglePinConversation(id) },
                onRenameConversation = { conv -> renamingConversation = conv },
                onDeleteConversation = { id -> vm.deleteConversation(id) },
                onUndoDelete = { vm.undoDeleteConversation() },
                onDismissUndoDelete = { vm.dismissUndoDelete() },
                onSearchChange = { vm.setHistorySearchQuery(it) },
                onOpenUserNotes = {
                    if (!permanent) scope.launch { drawerState.close() }
                    vm.openUserNotesSheet()
                },
                onOpenModels = {
                    if (!permanent) scope.launch { drawerState.close() }
                    modelsReturnDest = AppDestination.CHAT
                    dest = AppDestination.MODELS
                },
                onOpenApiHub = {
                    if (!permanent) scope.launch { drawerState.close() }
                    apiHubReturnDest = AppDestination.CHAT
                    dest = AppDestination.API_HUB
                },
                onOpenSettings = {
                    if (!permanent) scope.launch { drawerState.close() }
                    dest = AppDestination.SETTINGS
                },
            )
        }

        @Composable
        fun MainScaffoldContent() {
            val useFullWidthSplit = dest == AppDestination.CHAT &&
                adaptive.useSplitPreview &&
                state.activeArtifact != null
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets.safeDrawing,
                snackbarHost = {
                    SnackbarHost(
                        hostState = snackbarHostState,
                        // Anchor snackbars cleanly above the bottom composer bar in Chat so they never obscure +, Camera, Mic, or Send!
                        modifier = Modifier.padding(bottom = if (dest == AppDestination.CHAT) 96.dp else 0.dp),
                    )
                },
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .consumeWindowInsets(innerPadding),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    Box(
                        modifier = if (useFullWidthSplit) {
                            Modifier.fillMaxSize()
                        } else {
                            Modifier
                                .fillMaxSize()
                                .widthIn(max = 840.dp)
                        },
                    ) {
                        when (dest) {
                            AppDestination.CHAT -> ChatScreen(
                                state = state,
                                vm = vm,
                                onRequestNotifications = requestNotifIfNeeded,
                                onToast = showToast,
                                showHistoryButton = !adaptive.usePermanentDrawer || !sidebarVisible,
                                onOpenHistory = toggleHistoryDrawer,
                                onOpenModels = {
                                    modelsReturnDest = AppDestination.CHAT
                                    dest = AppDestination.MODELS
                                },
                                onOpenCustomModels = { dest = AppDestination.DEVELOPER_OPTIONS },
                                onOpenSettings = { dest = AppDestination.SETTINGS },
                            )
                            AppDestination.MODELS -> ModelsScreen(
                                state = state,
                                vm = vm,
                                onRequestNotifications = requestNotifIfNeeded,
                                onToast = showToast,
                                onBack = { dest = resolveBackDestination(AppDestination.MODELS, modelsReturnDest, apiHubReturnDest) },
                                backContentDescription = if (modelsReturnDest == AppDestination.SETTINGS) {
                                    strings.backToSettingsDesc
                                } else {
                                    strings.backToChatDesc
                                },
                            )
                            AppDestination.API_HUB -> ApiHubScreen(
                                state = state,
                                vm = vm,
                                onRequestNotifications = requestNotifIfNeeded,
                                onToast = showToast,
                                onBack = { dest = resolveBackDestination(AppDestination.API_HUB, modelsReturnDest, apiHubReturnDest) },
                                backContentDescription = when (apiHubReturnDest) {
                                    AppDestination.DEVELOPER_OPTIONS -> strings.backToDeveloperOptionsDesc
                                    AppDestination.SETTINGS -> strings.settingsTitle
                                    else -> null
                                },
                            )
                            AppDestination.SETTINGS -> ApiIntegrationsScreen(
                                state = state,
                                vm = vm,
                                onRequestNotifications = requestNotifIfNeeded,
                                onToast = showToast,
                                onBack = { dest = AppDestination.CHAT },
                                onOpenModels = {
                                    modelsReturnDest = AppDestination.SETTINGS
                                    dest = AppDestination.MODELS
                                },
                                onOpenDeveloperOptions = { dest = AppDestination.DEVELOPER_OPTIONS },
                                onOpenApiHub = {
                                    apiHubReturnDest = AppDestination.SETTINGS
                                    dest = AppDestination.API_HUB
                                },
                            )
                            AppDestination.DEVELOPER_OPTIONS -> DeveloperOptionsScreen(
                                state = state,
                                vm = vm,
                                onRequestNotifications = requestNotifIfNeeded,
                                onToast = showToast,
                                onBack = { dest = AppDestination.SETTINGS },
                                onOpenApiHub = {
                                    apiHubReturnDest = AppDestination.DEVELOPER_OPTIONS
                                    dest = AppDestination.API_HUB
                                },
                            )
                        }
                    }
                }
            }
        }

        if (showFirstTimeSetup) {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                snackbarHost = {
                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier.safeDrawingPadding(),
                    )
                },
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .safeDrawingPadding()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    contentAlignment = Alignment.TopCenter,
                ) {
                    FirstTimeModelSetupContent(
                        state = state,
                        vm = vm,
                        onRequestNotifications = requestNotifIfNeeded,
                        onPreviewDemo = {
                            vm.dismissOnboarding()
                            vm.enterPreviewDemoMode()
                        },
                        onOpenCustomModels = {
                            vm.dismissOnboarding()
                            dest = AppDestination.DEVELOPER_OPTIONS
                        },
                        onOpenPrivacyPolicy = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(FeatureConsent.PRIVACY_POLICY_URL)),
                                )
                            }.onFailure {
                                showToast(
                                    if (effectiveArabic) "تعذّر فتح سياسة الخصوصية" else "Unable to open Privacy Policy",
                                )
                            }
                        },
                        onToast = showToast,
                        showComplianceFooter = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 560.dp),
                    )
                }
            }
        } else {
            if (!state.disclaimerAccepted) {
                AlertDialog(
                    onDismissRequest = { (context as? Activity)?.finish() },
                    title = { Text(strings.welcomeTitle) },
                    text = {
                        Column(
                            modifier = Modifier.verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(strings.disclosureOffline)
                            Text(strings.disclosureConsents)
                            Text(strings.disclosureAccuracy)
                            Text(
                                text = strings.disclosureNonAffiliation,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(FeatureConsent.PRIVACY_POLICY_URL)),
                                    )
                                }.onFailure {
                                    showToast(
                                        if (effectiveArabic) "تعذّر فتح سياسة الخصوصية" else "Unable to open Privacy Policy",
                                    )
                                }
                            },
                        ) {
                            Text(strings.privacyPolicyLabel)
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { vm.acceptDisclaimer() }) {
                            Text(strings.continueLabel)
                        }
                    },
                )
            }
            val pendingPair = state.pendingMcpPairDeepLink
            if (pendingPair != null) {
                val p = pendingPair.parsed
                val fpPreview = if (p.tlsFingerprintSha256.isNotBlank()) {
                    "\nTLS SHA-256: ${p.tlsFingerprintSha256.take(24)}…"
                } else {
                    ""
                }
                val overwriteWarn = if (pendingPair.willOverwriteExisting) {
                    if (effectiveArabic) "\nسيؤدي هذا إلى استبدال الخادم المقترن حالياً بهذا الاسم."
                    else "\nWarning: This will overwrite your existing paired server with the same handle."
                } else {
                    ""
                }
                AlertDialog(
                    onDismissRequest = { vm.dismissMcpPairDeepLink() },
                    title = {
                        Text(
                            if (effectiveArabic) "تأكيد اقتران خادم MCP؟" else "Confirm MCP Server Pairing?",
                        )
                    },
                    text = {
                        Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                            Text(
                                if (effectiveArabic) {
                                    "طلب رابط خارجي إضافة أو تحديث خادم MCP:\n" +
                                        "الاسم: \u2066${p.handle}\u2069\n" +
                                        "الرابط: \u2066${p.endpointUrl}\u2069$fpPreview$overwriteWarn\n\n" +
                                        "لا تقبل إلا إذا كنت أنت من أنشأ هذا الرابط على جهازك."
                                } else {
                                    "An external link requested adding or updating an MCP server:\n" +
                                        "Handle: ${p.handle}\n" +
                                        "Endpoint: ${p.endpointUrl}$fpPreview$overwriteWarn\n\n" +
                                        "Only confirm if you initiated this pairing from your own computer."
                                },
                            )
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = { vm.dismissMcpPairDeepLink() }) {
                            Text(if (effectiveArabic) "إلغاء" else "Cancel")
                        }
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                vm.confirmMcpPairDeepLink { _, msg -> showToast(msg) }
                            },
                        ) {
                            Text(if (effectiveArabic) "تأكيد الاقتران" else "Confirm Pair")
                        }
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

            if (state.showUserNotesSheet) {
                UserNotesSheet(
                    notes = state.userNotes,
                    searchQuery = state.userNotesSearchQuery,
                    fromEngine = state.userNotesFromEngine,
                    isLoading = state.userNotesLoading,
                    errorMessage = state.userNotesError,
                    onDismissError = { vm.clearUserNotesError() },
                    onSearchQueryChange = { vm.setUserNotesSearchQuery(it) },
                    onRefresh = { vm.refreshUserNotes() },
                    onAddNote = { subject, body, tags -> vm.addUserNote(subject, body, tags) },
                    onEditNote = { id, subject, body, tags -> vm.editUserNote(id, subject, body, tags) },
                    onScrubEraseNote = { id ->
                        vm.eraseUserNotePermanently(id) { ok ->
                            if (ok) showToast(strings.userNotesScrubbedToast)
                        }
                    },
                    onDismiss = { vm.dismissUserNotesSheet() },
                )
            }

            if (adaptive.usePermanentDrawer) {
                if (sidebarVisible) {
                    PermanentNavigationDrawer(
                        drawerContent = { DrawerContent(permanent = true) },
                    ) {
                        MainScaffoldContent()
                    }
                } else {
                    MainScaffoldContent()
                }
            } else {
                ModalNavigationDrawer(
                    drawerState = drawerState,
                    drawerContent = { DrawerContent(permanent = false) },
                ) {
                    MainScaffoldContent()
                }
            }
        }
    }
}

/**
 * Clean, zero-decision, font-scale-safe (`200%` safe) 1-tap All-In-One Harmony Setup screen (`#1707`):
 * - All 5 native engines + Waraqa v1 OCR are built directly into the APK/AAB from Day 1.
 * - Provisions the complete built-in offline All-In-One suite in 1 tap with ZERO model/pack hunting:
 *   Brain (`Qwen4-35B V6-B` + `W2 LM-Head` + `DFlash2` + `10 GB Engram` + `Vision` + `Reflex 0.8B`),
 *   Full-Duplex Bilingual Voice (`Cohere Nano` + `Audar Q8`), Image Generation & Editing Studio
 *   (`Ming-Image-0.2-Design FP8`), and Arabic OCR Pro (`Waraqa v1` + `Turath H=96`).
 * - Legacy fallbacks (`V5-A`/`V4`/`SILMA`/`FireRed`) and power-user overrides stay tucked cleanly in Models.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FirstTimeModelSetupContent(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onPreviewDemo: () -> Unit,
    onOpenCustomModels: () -> Unit = {},
    onOpenPrivacyPolicy: () -> Unit = {},
    onToast: (String) -> Unit = {},
    showComplianceFooter: Boolean = true,
    modifier: Modifier = Modifier,
) {
    var showCellularConfirm by rememberSaveable { mutableStateOf(false) }
    var pendingDownloadAfterCellular by rememberSaveable { mutableStateOf(false) }
    var showCpuSlowConfirm by rememberSaveable { mutableStateOf(false) }
    val strings = LocalAppStrings.current
    val networkStatus = rememberLiveNetworkStatus()
    val hwCompat = state.hardwareCompatibility
    val isInsufficientRam = hwCompat.blocksOfficial35bDownload
    val isCpuOnlySlow = hwCompat.requiresSlowCpuConfirmation

    val mergedCatalog = remember(state.catalog) {
        ModelCatalog.mergeBuiltInDayOneDefaults(state.catalog)
    }
    // Pack #1 — Core AI (Mandatory, 1 click): LLM + Engram + Vision/ViT + Arabic OCR + DFlash2 + tokenizer/companions.
    // Pack #2 (Image Generation) and Pack #3 (Voice) are optional 1-click packs in Models & Storage.
    val dayOneCoreBundle = remember(mergedCatalog) {
        HarmonyPackCatalog.resolvePackArtifacts(HarmonyPackId.CORE_AI, mergedCatalog)
    }
    val installedSizesByName = remember(state.localFiles) {
        state.localFiles.filter { !it.isPartial }.associate { it.file.name to it.sizeBytes }
    }
    val partialSizesByName = remember(state.localFiles) {
        state.localFiles.filter { it.isPartial }.associate { it.file.name.removeSuffix(".part") to it.sizeBytes }
    }
    val activeTransfersByName = remember(state.downloads) {
        state.downloads.mapValues { (fn, dl) ->
            HarmonyPackTransferSnapshot(
                filename = fn,
                state = dl.state,
                bytesDone = dl.bytesDone,
                bytesTotal = dl.bytesTotal,
                speedBps = dl.speedBps,
            )
        }
    }
    val coreProgress = remember(dayOneCoreBundle, installedSizesByName, partialSizesByName, activeTransfersByName) {
        HarmonyPackCatalog.computePackProgress(
            packId = HarmonyPackId.CORE_AI,
            artifacts = dayOneCoreBundle,
            installedSizesByFilename = installedSizesByName,
            partialSizesByFilename = partialSizesByName,
            activeTransfersByFilename = activeTransfersByName,
        )
    }
    val totalCoreBytes = coreProgress.totalBytes.coerceAtLeast(1L)
    val requiredBytes = coreProgress.remainingBytes
    val totalSizeLabel = remember(requiredBytes, totalCoreBytes, strings.isArabic) {
        formatOnboardingRemainingOrTotalSizeLabel(
            remainingBytes = requiredBytes,
            totalBytes = totalCoreBytes,
            isArabic = strings.isArabic,
        )
    }
    val ctaSizeLabel = remember(requiredBytes, totalCoreBytes) {
        val displayBytes = if (requiredBytes > 0L) requiredBytes else totalCoreBytes
        "~${HarmonyPackCatalog.formatPackGib(displayBytes.coerceAtLeast(1L))}"
    }
    val requiresWifiWarningOnCellular = requiredBytes >= ImageModelCatalog.WIFI_WARNING_THRESHOLD_BYTES
    val freeBytes = state.storageSummary.freeBytes
    val enoughSpace = state.storageSummary.hasRoomFor(requiredBytes)
    val isDark = LocalHarmonyDarkTheme.current
    val adaptive = LocalHarmonyAdaptiveSpec.current
    val warningColor = if (isDark) Color(0xFFFBBF24) else Color(0xFFB45309)

    val isDownloading = coreProgress.status == HarmonyPackStatus.DOWNLOADING ||
        coreProgress.status == HarmonyPackStatus.QUEUED
    val aggFraction = coreProgress.fraction
    val aggSpeedBps = coreProgress.speedBps
    val aggEtaSec = coreProgress.etaSeconds

    val freeGib = freeBytes / (1024.0 * 1024.0 * 1024.0)
    val reqGib = requiredBytes / (1024.0 * 1024.0 * 1024.0)
    val reqDecimalGb = requiredBytes / 1_000_000_000.0

    val triggerRecommendedDownload: () -> Unit = {
        if (networkStatus == NetworkStatus.OFFLINE) {
            onToast(strings.offlineDownloadBlockedToast)
        } else if (
            state.wifiOnlyDownloads &&
            requiresWifiWarningOnCellular &&
            networkStatus == NetworkStatus.CELLULAR_OR_METERED
        ) {
            pendingDownloadAfterCellular = true
            showCellularConfirm = true
        } else {
            onRequestNotifications()
            if (networkStatus == NetworkStatus.WIFI_METERED) {
                onToast(strings.meteredWifiDownloadNotice)
            }
            vm.startRecommendedDownload(preferMaxQuality = false)
        }
    }

    val compactLayout = adaptive.isCompactHeight || !showComplianceFooter

    Column(
        modifier = modifier
            .navigationBarsPadding()
            .padding(top = if (compactLayout) 4.dp else 10.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(if (compactLayout) 10.dp else 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Header: compact so primary Download / Preview Demo CTAs always stay visible above the fold!
        if (!adaptive.isCompactHeight) {
            Spacer(Modifier.height(if (compactLayout) 2.dp else 8.dp))
            HarmonyEmblem(modifier = Modifier.size(if (compactLayout) 44.dp else 56.dp))
        }
        Text(
            text = strings.onboardingTitle,
            style = if (compactLayout) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .semantics { heading() },
        )
        if (!(isInsufficientRam && !isDownloading)) {
            Text(
                text = strings.onboardingSubtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        // Pre-download hardware compatibility notice (zero friction on TIER1_READY!)
        if (isInsufficientRam && !isDownloading) {
            HardwareCompatibilityNoticeCard(
                icon = Icons.Default.Memory,
                iconTint = MaterialTheme.colorScheme.error,
                containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                title = strings.hwRamRequiredTitle,
                body = strings.hwRamRequiredBody(hwCompat.detectedRamGbLabel),
            )
        } else if (isCpuOnlySlow) {
            HardwareCompatibilityNoticeCard(
                icon = Icons.Default.Speed,
                iconTint = warningColor,
                containerColor = Color(0xFFF59E0B).copy(alpha = 0.14f),
                borderColor = Color(0xFFF59E0B).copy(alpha = 0.55f),
                title = strings.hwCpuSlowNoticeTitle,
                body = strings.hwCpuSlowNoticeBody,
            )
        }

        // Primary CTA buttons placed prominently ABOVE secondary details so Download & Preview Demo are NEVER clipped below the fold!
        if (isDownloading) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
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
                        text = if (strings.isArabic) {
                            "${strings.packCoreTitle} · ${isolateLtr("${coreProgress.percent}%")} · ${isolateLtr(String.format(Locale.US, "%.1f MB/s", speedMb))} · ${formatOnboardingEta(aggEtaSec, isArabic = true)}"
                        } else {
                            String.format(
                                Locale.US,
                                "%s · %d%% · %.1f MB/s · %s left",
                                strings.packCoreTitle,
                                coreProgress.percent,
                                speedMb,
                                formatOnboardingEta(aggEtaSec, isArabic = false),
                            )
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    OutlinedButton(
                        onClick = { vm.pauseOnboardingDownloads() },
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.Pause, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(strings.packActionPause)
                    }
                }
            }
        } else if (isInsufficientRam) {
            Button(
                onClick = onPreviewDemo,
                shape = RoundedCornerShape(26.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp),
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = strings.hwTryInteractiveDemoCta,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            TextButton(
                onClick = onOpenCustomModels,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = strings.hwLoadSmallerCustomModelLink,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        } else {
            if (isCpuOnlySlow) {
                Button(
                    onClick = onPreviewDemo,
                    shape = RoundedCornerShape(26.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = strings.tryPreviewFirstCta,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                OutlinedButton(
                    onClick = { showCpuSlowConfirm = true },
                    enabled = enoughSpace,
                    shape = RoundedCornerShape(26.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    val primaryCtaLabel = strings.packCoreDownloadCta(ctaSizeLabel)
                    Icon(Icons.Default.CloudDownload, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = primaryCtaLabel,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            } else {
                Button(
                    onClick = triggerRecommendedDownload,
                    enabled = enoughSpace,
                    shape = RoundedCornerShape(26.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                ) {
                    val primaryCtaLabel = strings.packCoreDownloadCta(ctaSizeLabel)
                    Icon(Icons.Default.CloudDownload, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = primaryCtaLabel,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (hwCompat.allowsDirectDownload) {
                    TextButton(
                        onClick = onPreviewDemo,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = strings.tryPreviewFirstCta,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        if (!isInsufficientRam || isDownloading) {
            // Always-visible live dynamic Wi-Fi / Mobile Data / Offline awareness banner (matching exact remaining/total Day-1 Core size!)
            val dynamicNetText = strings.imageGen.onboardingNetworkNotice(
                isArabic = strings.isArabic,
                status = networkStatus,
                totalSizeLabel = totalSizeLabel,
            )
            val (netBg, netBorder, netIcon, netTint, netText) = when (networkStatus) {
                NetworkStatus.WIFI_UNMETERED -> Quintuple(
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f),
                    Icons.Default.Wifi,
                    MaterialTheme.colorScheme.secondary,
                    dynamicNetText,
                )
                NetworkStatus.WIFI_METERED -> Quintuple(
                    Color(0xFFF59E0B).copy(alpha = 0.12f),
                    Color(0xFFF59E0B).copy(alpha = 0.45f),
                    Icons.Default.Wifi,
                    warningColor,
                    dynamicNetText,
                )
                NetworkStatus.CELLULAR_OR_METERED -> Quintuple(
                    Color(0xFFF59E0B).copy(alpha = 0.14f),
                    Color(0xFFF59E0B).copy(alpha = 0.55f),
                    Icons.Default.Warning,
                    warningColor,
                    dynamicNetText,
                )
                NetworkStatus.OFFLINE -> Quintuple(
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
                    MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                    Icons.Default.WifiOff,
                    MaterialTheme.colorScheme.error,
                    dynamicNetText,
                )
            }
            Surface(
                color = netBg,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, netBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Icon(
                        imageVector = netIcon,
                        contentDescription = null,
                        tint = netTint,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        text = netText,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            // Plain storage check (localized in Arabic with strict LTR BiDi isolation!) + compact Wi-Fi toggle
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
            ) {
                Icon(
                    imageVector = if (enoughSpace) Icons.Default.CheckCircle else Icons.Default.Warning,
                    contentDescription = null,
                    tint = if (enoughSpace) MaterialTheme.colorScheme.secondary else warningColor,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = formatOnboardingStorageLine(
                        freeGib = freeGib,
                        reqGib = reqGib.coerceAtLeast(0.1),
                        reqDecimalGb = reqDecimalGb.coerceAtLeast(0.1),
                        enoughSpace = enoughSpace,
                        isArabic = strings.isArabic,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (enoughSpace) MaterialTheme.colorScheme.onSurfaceVariant else warningColor,
                    modifier = Modifier.weight(1f),
                )
            }

            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = state.wifiOnlyDownloads,
                            role = Role.Switch,
                            onValueChange = { checked ->
                                if (!checked) {
                                    pendingDownloadAfterCellular = false
                                    showCellularConfirm = true
                                } else {
                                    vm.setWifiOnlyDownloads(true)
                                }
                            },
                        )
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = strings.wifiOnlyLabel,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = state.wifiOnlyDownloads,
                        onCheckedChange = null,
                    )
                }
            }
        }

        // Clean 3-Pack Overview Card: 1. Core AI (Required), 2. Image Generation (Optional), 3. Voice (Optional)
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = strings.packsOverviewCaption,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    IncludedFeatureBadge(
                        icon = Icons.Default.Psychology,
                        label = "${strings.packCoreTitle} (${strings.packBadgeRequired})",
                    )
                    IncludedFeatureBadge(
                        icon = Icons.Default.AutoAwesome,
                        label = if (HarmonyPackCatalog.isImageGenerationSupportedForRam(hwCompat.totalRamBytes)) {
                            "${strings.packImageTitle} (${strings.onboardingOptionalLaterBadge})"
                        } else {
                            "${strings.packImageTitle} (${strings.packImageLowRamBadge})"
                        },
                    )
                    IncludedFeatureBadge(
                        icon = Icons.Default.GraphicEq,
                        label = "${strings.packVoiceTitle} (${strings.onboardingOptionalLaterBadge})",
                    )
                }
            }
        }

        // Subtle Play Store Compliance Footer (Privacy Policy + Non-Affiliation)
        if (showComplianceFooter) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                TextButton(
                    onClick = onOpenPrivacyPolicy,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = strings.privacyPolicyLabel,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = strings.disclosureNonAffiliation,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
        }
    }

    if (showCpuSlowConfirm) {
        CpuSlowDownloadConfirmDialog(
            onPreviewDemo = {
                showCpuSlowConfirm = false
                onPreviewDemo()
            },
            onConfirmDownload = {
                showCpuSlowConfirm = false
                triggerRecommendedDownload()
            },
            onDismiss = { showCpuSlowConfirm = false },
        )
    }

    if (showCellularConfirm) {
        val approxLabel = totalSizeLabel
        MobileDataDownloadDialog(
            sizeLabel = approxLabel,
            onWaitForWifi = {
                showCellularConfirm = false
                pendingDownloadAfterCellular = false
            },
            onDownloadOnMobileData = {
                showCellularConfirm = false
                vm.setWifiOnlyDownloads(false)
                if (pendingDownloadAfterCellular) {
                    pendingDownloadAfterCellular = false
                    onRequestNotifications()
                    vm.startRecommendedDownload(preferMaxQuality = false)
                }
            },
        )
    }
}

private data class Quintuple<A, B, C, D, E>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
    val fifth: E,
)

@Composable
private fun HardwareCompatibilityNoticeCard(
    icon: ImageVector,
    iconTint: Color,
    containerColor: Color,
    borderColor: Color,
    title: String,
    body: String,
) {
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {},
    ) {
        Row(
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(16.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(22.dp),
            )
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}

@Composable
private fun CpuSlowDownloadConfirmDialog(
    onPreviewDemo: () -> Unit,
    onConfirmDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    val strings = LocalAppStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Default.Speed,
                contentDescription = null,
                tint = Color(0xFFD97706),
            )
        },
        title = {
            Text(
                text = strings.hwCpuSlowDialogTitle,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = strings.hwCpuSlowDialogBody,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onPreviewDemo,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(strings.tryPreviewFirstCta)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onConfirmDownload,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(strings.hwCpuSlowProceedAnywayBtn)
            }
        },
    )
}

@Composable
fun MobileDataDownloadDialog(
    sizeLabel: String,
    onWaitForWifi: () -> Unit,
    onDownloadOnMobileData: () -> Unit,
) {
    val strings = LocalAppStrings.current
    AlertDialog(
        onDismissRequest = onWaitForWifi,
        icon = {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = Color(0xFFD97706),
            )
        },
        title = {
            Text(
                text = strings.mobileDataDialogTitle(sizeLabel),
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = strings.mobileDataDialogBody,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            Button(onClick = onWaitForWifi) {
                Text(strings.mobileDataWaitForWifiBtn)
            }
        },
        dismissButton = {
            TextButton(onClick = onDownloadOnMobileData) {
                Text(strings.mobileDataProceedAnywayBtn)
            }
        },
    )
}

@Composable
private fun IncludedFeatureBadge(
    icon: ImageVector,
    label: String,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.semantics(mergeDescendants = true) {},
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(15.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

internal fun formatOnboardingDualSizeLabel(bytes: Long): String {
    val safe = bytes.coerceAtLeast(1L)
    val gib = safe / (1024.0 * 1024.0 * 1024.0)
    val decimalGb = safe / 1_000_000_000.0
    return String.format(Locale.US, "~%.1f GiB (%.1f GB)", gib, decimalGb)
}

internal fun formatOnboardingRemainingOrTotalSizeLabel(
    remainingBytes: Long,
    totalBytes: Long,
    isArabic: Boolean,
): String {
    val safeTotal = totalBytes.coerceAtLeast(1L)
    if (remainingBytes in 1L until safeTotal) {
        val rem = isolateLtr(formatOnboardingDualSizeLabel(remainingBytes))
        val tot = isolateLtr(formatOnboardingDualSizeLabel(safeTotal))
        return if (isArabic) {
            "المتبقي $rem من أصل $tot"
        } else {
            "${formatOnboardingDualSizeLabel(remainingBytes)} remaining of ${formatOnboardingDualSizeLabel(safeTotal)}"
        }
    }
    val label = formatOnboardingDualSizeLabel(safeTotal)
    return if (isArabic) isolateLtr(label) else label
}

internal fun formatOnboardingStorageLine(
    freeGib: Double,
    reqGib: Double,
    reqDecimalGb: Double,
    enoughSpace: Boolean,
    isArabic: Boolean,
): String {
    val freeStr = String.format(Locale.US, "%.1f GiB", freeGib)
    val reqStr = String.format(Locale.US, "%.1f GiB (%.1f GB)", reqGib, reqDecimalGb)
    return if (isArabic) {
        if (enoughSpace) {
            "متاح ${isolateLtr(freeStr)} · المطلوب ${isolateLtr(reqStr)}"
        } else {
            "المساحة محدودة: متاح ${isolateLtr(freeStr)} · المطلوب ${isolateLtr(reqStr)}"
        }
    } else {
        if (enoughSpace) {
            "$freeStr available · $reqStr needed"
        } else {
            "Storage is tight: $freeStr available · $reqStr needed"
        }
    }
}

internal fun formatOnboardingEta(seconds: Long, isArabic: Boolean = false): String {
    if (seconds < 0L) return if (isArabic) "جارٍ الحساب…" else "calculating…"
    val mins = seconds / 60L
    val remSec = seconds % 60L
    val raw = if (mins >= 60L) {
        String.format(Locale.US, "%dh %02dm", mins / 60L, mins % 60L)
    } else if (mins > 0L) {
        String.format(Locale.US, "%dm %02ds", mins, remSec)
    } else {
        "${remSec}s"
    }
    return if (isArabic) isolateLtr(raw) else raw
}
