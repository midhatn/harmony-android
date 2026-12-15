// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.filled.Bolt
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
import androidx.compose.material.icons.outlined.PhotoCamera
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FeatureConsent
import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.rememberLiveNetworkStatus
import com.harmony.qwen4.models.EngramChoice
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRole
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

enum class AppDestination {
    CHAT,
    MODELS,
    SETTINGS,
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
): Boolean {
    if (onboardingDownloadActive) return true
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
    val state by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val adaptive = LocalHarmonyAdaptiveSpec.current
    var dest by rememberSaveable { mutableStateOf(AppDestination.CHAT) }
    var sidebarVisible by rememberSaveable { mutableStateOf(true) }
    var renamingConversation by remember { mutableStateOf<ConversationSummary?>(null) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val effectiveArabic = isArabic ?: resolveIsArabic(state.appLanguage, Locale.getDefault())
    val strings = stringsForLanguage(effectiveArabic)
    val layoutDir = if (effectiveArabic) LayoutDirection.Rtl else LayoutDirection.Ltr

    val hasTrunk = remember(state.localFiles, state.activeCustomProfileId, state.customProfiles) {
        val hasCustom = state.activeCustomProfileId.isNotBlank() &&
            state.customProfiles.any { it.id == state.activeCustomProfileId && File(it.trunkPath).isFile }
        hasCustom || state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
    }
    val hasRequiredModelFiles = remember(state.localFiles, state.activeCustomProfileId, state.customProfiles) {
        val hasCustom = state.activeCustomProfileId.isNotBlank() &&
            state.customProfiles.any { it.id == state.activeCustomProfileId && File(it.trunkPath).isFile }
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
    )

    CompositionLocalProvider(
        LocalAppStrings provides strings,
        LocalIsArabic provides effectiveArabic,
        LocalLayoutDirection provides layoutDir,
    ) {
        // Predictive-back for modal drawer and secondary destinations
        BackHandler(enabled = !adaptive.usePermanentDrawer && drawerState.isOpen) {
            scope.launch { drawerState.close() }
        }
        BackHandler(enabled = dest != AppDestination.CHAT) {
            dest = AppDestination.CHAT
        }

        // Contextual POST_NOTIFICATIONS launcher (triggered ONLY on user Download / Start tap, never on frame 1!)
        val notifLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission(),
        ) { /* Notification permission is optional; FGS & UIDT proceed either way */ }

        val requestNotifIfNeeded: () -> Unit = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) {
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }

        val showToast: (String) -> Unit = { msg ->
            scope.launch { snackbarHostState.showSnackbar(msg) }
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
                onOpenModels = {
                    if (!permanent) scope.launch { drawerState.close() }
                    dest = AppDestination.MODELS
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
                snackbarHost = { SnackbarHost(snackbarHostState) },
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding),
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
                                onOpenHistory = toggleHistoryDrawer,
                                onOpenModels = { dest = AppDestination.MODELS },
                                onOpenSettings = { dest = AppDestination.SETTINGS },
                            )
                            AppDestination.MODELS -> ModelsScreen(
                                state = state,
                                vm = vm,
                                onRequestNotifications = requestNotifIfNeeded,
                                onToast = showToast,
                                onBack = { dest = AppDestination.CHAT },
                            )
                            AppDestination.SETTINGS -> ApiIntegrationsScreen(
                                state = state,
                                vm = vm,
                                onRequestNotifications = requestNotifIfNeeded,
                                onToast = showToast,
                                onBack = { dest = AppDestination.CHAT },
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
                            dest = AppDestination.MODELS
                        },
                        onOpenPrivacyPolicy = {
                            runCatching {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(FeatureConsent.PRIVACY_POLICY_URL)),
                                )
                            }.onFailure {
                                showToast("Unable to open Privacy Policy")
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
                    onDismissRequest = {},
                    title = { Text(strings.welcomeTitle) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
                                    showToast("Unable to open Privacy Policy")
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
 * Clean, zero-decision, font-scale-safe (`200%` safe) 1-tap first-time download screen:
 * - Downloads the complete default `~21 GB` offline bundle automatically in 1 tap:
 *   Core AI (`Qwen4-35B`) + `10 GB` Knowledge Memory (`engram_page4k_q4.q4e2`) +
 *   Vision (`qwen4_vision_q8.q4v`) + Fast Boost (`DFlash2`) + Tokenizer — ZERO choices!
 * - Optional `20 GB` Max-Precision (`+0.53%`) upgrade stays tucked quietly in Models & Storage.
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

    val bundle = remember(state.catalog) {
        ModelCatalog.defaultBundleArtifacts(
            engramChoice = EngramChoice.Q4_FAST,
            catalog = state.catalog,
        )
    }
    val defaultImagePack = remember { ImageModelCatalog.defaultOfficialPack() }
    val installedByName = remember(state.localFiles) {
        state.localFiles.filter { !it.isPartial }.associateBy { it.file.name }
    }
    val requiredCoreBytes = bundle.filter { it.filename !in installedByName }.sumOf { it.sizeBytes }
    val onboardingPlan = remember(requiredCoreBytes, state.onboardingIncludeImagePack, defaultImagePack) {
        ImageModelCatalog.computeOnboardingDownloadPlan(
            qwen4BundleBytes = requiredCoreBytes,
            includeImagePack = state.onboardingIncludeImagePack,
            imagePack = defaultImagePack,
        )
    }
    val requiredBytes = onboardingPlan.totalBytes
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

    val triggerRecommendedDownload: () -> Unit = {
        if (networkStatus == NetworkStatus.OFFLINE) {
            onToast(strings.offlineDownloadBlockedToast)
        } else if (
            onboardingPlan.requiresWifiWarningOnCellular &&
            (networkStatus == NetworkStatus.CELLULAR_OR_METERED || vm.isActiveNetworkMetered())
        ) {
            pendingDownloadAfterCellular = true
            showCellularConfirm = true
        } else {
            onRequestNotifications()
            if (state.onboardingIncludeImagePack) {
                vm.startRecommendedDownload(preferMaxQuality = false, includeImagePack = true)
            } else {
                vm.startRecommendedDownload(preferMaxQuality = false)
            }
        }
    }

    Column(
        modifier = modifier.padding(vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Header: HarmonyEmblem + "Download Harmony AI" + 1-line offline privacy subtitle
        Spacer(Modifier.height(12.dp))
        HarmonyEmblem(modifier = Modifier.size(60.dp))
        Text(
            text = strings.onboardingTitle,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = strings.onboardingSubtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        // Compact "Included Automatically" Strip (non-interactive badges — ZERO user decisions!)
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = strings.includedAutomaticallyLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    IncludedFeatureBadge(icon = Icons.Default.Psychology, label = strings.includedCoreAiChip)
                    IncludedFeatureBadge(icon = Icons.Outlined.PhotoCamera, label = strings.includedVisionChip)
                    IncludedFeatureBadge(icon = Icons.Default.GraphicEq, label = strings.includedVoiceChip)
                    IncludedFeatureBadge(icon = Icons.Default.Bolt, label = strings.includedFastBoostChip)
                }
            }
        }

        // Optional Add-On Card (UNCHECKED by default) — Harmony Image Studio (+X.X GB dynamic from ImageModelCatalog)
        if (!isInsufficientRam && !isDownloading) {
            val ig = strings.imageGen
            Surface(
                color = if (state.onboardingIncludeImagePack) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
                } else {
                    MaterialTheme.colorScheme.surface
                },
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(
                    1.dp,
                    if (state.onboardingIncludeImagePack) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = ig.onboardingImagePackTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Text(
                                    text = "${ig.onboardingImagePackBadge} · ${onboardingPlan.imagePackDeltaLabel}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                        Text(
                            text = if (state.onboardingIncludeImagePack) {
                                ig.onboardingImagePackSelectedHint
                            } else {
                                ig.onboardingImagePackSubtitle
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = state.onboardingIncludeImagePack,
                        onCheckedChange = { vm.setOnboardingIncludeImagePack(it) },
                    )
                }
            }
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
                iconTint = Color(0xFFD97706),
                containerColor = Color(0xFFF59E0B).copy(alpha = 0.14f),
                borderColor = Color(0xFFF59E0B).copy(alpha = 0.55f),
                title = strings.hwCpuSlowNoticeTitle,
                body = strings.hwCpuSlowNoticeBody,
            )
        }

        if (!isInsufficientRam || isDownloading) {
            // Always-visible live dynamic Wi-Fi / Mobile Data / Offline awareness banner (~21 GB or ~21 + X.X GB)
            val dynamicNetText = if (state.onboardingIncludeImagePack) {
                strings.imageGen.onboardingNetworkNotice(
                    isArabic = strings.isArabic,
                    status = networkStatus,
                    totalSizeLabel = onboardingPlan.totalSizeLabel,
                )
            } else {
                when (networkStatus) {
                    NetworkStatus.WIFI_UNMETERED -> strings.networkWifiConnected21Gb
                    NetworkStatus.CELLULAR_OR_METERED -> strings.networkCellularWarning21Gb
                    NetworkStatus.OFFLINE -> strings.networkOfflineNotice21Gb
                }
            }
            val (netBg, netBorder, netIcon, netTint, netText) = when (networkStatus) {
                NetworkStatus.WIFI_UNMETERED -> Quintuple(
                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f),
                    Icons.Default.Wifi,
                    Color(0xFF10B981),
                    dynamicNetText,
                )
                NetworkStatus.CELLULAR_OR_METERED -> Quintuple(
                    Color(0xFFF59E0B).copy(alpha = 0.14f),
                    Color(0xFFF59E0B).copy(alpha = 0.55f),
                    Icons.Default.Warning,
                    Color(0xFFD97706),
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
                modifier = Modifier.fillMaxWidth(),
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

            // Plain storage check + compact Wi-Fi toggle
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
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
        }

        // ONE Primary CTA Button ("Download & Start (~21 GB)" OR "Try Interactive Demo" on < 12 GB RAM)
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
                        text = String.format(
                            "Downloading… %.0f%% · %.1f MB/s · %s left",
                            aggFraction * 100f,
                            speedMb,
                            formatOnboardingEta(aggEtaSec),
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        for (art in bundle) {
                            val done = art.filename in installedByName
                            val dl = state.downloads[art.filename]
                            val roleLabel = when (art.role) {
                                ModelRole.TRUNK -> strings.includedCoreAiChip
                                ModelRole.ENGRAM -> "10 GB Memory"
                                ModelRole.VISION -> strings.includedVisionChip
                                ModelRole.DFLASH2 -> strings.includedFastBoostChip
                                else -> "Tokenizer"
                            }
                            val pctText = when {
                                done -> "✓"
                                dl != null -> "${dl.percent}%"
                                else -> "…"
                            }
                            Surface(
                                color = if (done) {
                                    MaterialTheme.colorScheme.secondaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Text(
                                    text = "$roleLabel · $pctText",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (done) {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = { vm.pauseOnboardingDownloads() },
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.Pause, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Pause Download")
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
                OutlinedButton(
                    onClick = onPreviewDemo,
                    shape = RoundedCornerShape(26.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = strings.tryPreviewFirstCta,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            Button(
                onClick = {
                    if (isCpuOnlySlow) {
                        showCpuSlowConfirm = true
                    } else {
                        triggerRecommendedDownload()
                    }
                },
                enabled = enoughSpace,
                shape = RoundedCornerShape(26.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp),
            ) {
                val primaryCtaLabel = if (state.onboardingIncludeImagePack) {
                    strings.imageGen.onboardingDownloadCta(
                        isArabic = strings.isArabic,
                        includeImagePack = true,
                        totalSizeLabel = onboardingPlan.totalSizeLabel,
                        default21GbCta = strings.downloadAndStart21GbCta,
                    )
                } else {
                    strings.downloadAndStart21GbCta
                }
                Icon(Icons.Default.CloudDownload, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    text = primaryCtaLabel,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        // Subtle Play Store Compliance Footer (Preview Demo + Privacy Policy + Non-Affiliation)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hwCompat.allowsDirectDownload) {
                    TextButton(
                        onClick = onPreviewDemo,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = strings.tryPreviewFirstCta,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
                if (showComplianceFooter) {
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
                }
            }
            if (showComplianceFooter) {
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
        val approxLabel = onboardingPlan.totalSizeLabel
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
                    if (state.onboardingIncludeImagePack) {
                        vm.startRecommendedDownload(preferMaxQuality = false, includeImagePack = true)
                    } else {
                        vm.startRecommendedDownload(preferMaxQuality = false)
                    }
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
        modifier = Modifier.fillMaxWidth(),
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
            Text(
                text = strings.hwCpuSlowDialogBody,
                style = MaterialTheme.typography.bodyMedium,
            )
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
            Text(
                text = strings.mobileDataDialogBody,
                style = MaterialTheme.typography.bodyMedium,
            )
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

private fun formatOnboardingEta(seconds: Long): String {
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
