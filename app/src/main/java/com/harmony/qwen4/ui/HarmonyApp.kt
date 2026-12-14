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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.PermanentNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.harmony.qwen4.data.ConversationSummary
import com.harmony.qwen4.data.FeatureConsent
import com.harmony.qwen4.models.ModelRole
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

enum class AppDestination {
    CHAT,
    MODELS,
    SETTINGS,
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
