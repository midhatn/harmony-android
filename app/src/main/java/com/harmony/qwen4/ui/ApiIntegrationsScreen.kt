// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.StatusBarManager
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon as AndroidIcon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DashboardCustomize
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import com.harmony.app.cua.SideloadCuaBackend
import com.harmony.app.cua.SideloadCuaController
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.R
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.TashkeelPaletteChoice
import com.harmony.qwen4.ocr.WaraqaOcrPackChoice
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.DiagnosticsReportBuilder
import com.harmony.qwen4.data.MarkdownShareDeliveryMode
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ContextPreset
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.FeatureConsent
import com.harmony.qwen4.data.FeatureConsentType
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.LocalApiServerConfig
import com.harmony.qwen4.data.LocalApiSnippetBuilder
import com.harmony.qwen4.data.MediaCache
import com.harmony.qwen4.data.MemoryCategory
import com.harmony.qwen4.data.MemoryItem
import com.harmony.qwen4.data.OfflineSpeechController
import com.harmony.qwen4.data.ResponseStyle
import com.harmony.qwen4.data.RsiPreset
import com.harmony.qwen4.data.ThemeMode
import com.harmony.qwen4.data.ThinkingMode
import com.harmony.qwen4.data.NeuralVoicePreset
import com.harmony.qwen4.data.TtsVoiceQualityMode
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.data.VisionPreset
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.engine.DeviceMemoryTierPolicy
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.engine.HarmonyApiTileService
import com.harmony.qwen4.engine.HarmonyQuickTileService
import com.harmony.qwen4.engine.HorizonKvRefreshMode
import com.harmony.qwen4.engine.MoeCacheMode
import com.harmony.qwen4.engine.VoiceNpuStatus
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * The exact 5 bare-minimum sections exposed to normal users in Settings.
 * Every technical, engine, API, MCP, voice fine-tuning, memory, search-provider, BYOM, and
 * diagnostic control lives strictly inside [DeveloperOptionsScreen] (zero lost functionality).
 */
enum class NormalSettingsSection {
    AI_MODELS,
    LANGUAGE,
    APPEARANCE,
    ABOUT_AND_STORAGE,
    DEVELOPER_OPTIONS,
}

object SettingsSurfaceSpec {
    val NORMAL_USER_SECTIONS: List<NormalSettingsSection> = NormalSettingsSection.entries
    const val NORMAL_USER_SECTION_COUNT: Int = 5
}

/**
 * Ultra-simple normal-user Settings screen containing ONLY the 5 bare-minimum essentials:
 * 1. **AI Models** (direct link to the clean 3-pack 1-click screen)
 * 2. **Language** (System / English / العربية)
 * 3. **Appearance** (System / Dark / Light)
 * 4. **About & Storage** (1-line storage & privacy summary + Clear Chats + Privacy Policy)
 * 5. **Developer Options** (single clean entry row to [DeveloperOptionsScreen])
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApiIntegrationsScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
    onBack: () -> Unit = {},
    onOpenModels: () -> Unit = {},
    onOpenDeveloperOptions: (() -> Unit)? = null,
    onOpenApiHub: () -> Unit = {},
) {
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    var showConfirmDeleteAllDialog by rememberSaveable { mutableStateOf(false) }
    var showInlineDevOptions by rememberSaveable { mutableStateOf(false) }

    if (onOpenDeveloperOptions == null && showInlineDevOptions) {
        DeveloperOptionsScreen(
            state = state,
            vm = vm,
            onRequestNotifications = onRequestNotifications,
            onToast = onToast,
            onBack = { showInlineDevOptions = false },
            onOpenApiHub = onOpenApiHub,
        )
        return
    }

    val hasTrunk = remember(state.localFiles, state.activeCustomProfileId, state.customProfiles, state.persistedSafReadUris) {
        val hasCustom = state.activeCustomProfileId.isNotBlank() &&
            state.customProfiles.any { it.id == state.activeCustomProfileId && it.isTrunkAvailable(state.persistedSafReadUris) }
        hasCustom || state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
    }
    val liveUsedBytes = computeLiveStorageUsedBytes(
        summaryUsedBytes = state.storageSummary.usedBytes,
        localFiles = state.localFiles,
        downloads = state.downloads,
    )
    val usedGb = liveUsedBytes / (1024.0 * 1024.0 * 1024.0)
    val freeGb = state.storageSummary.freeBytes / (1024.0 * 1024.0 * 1024.0)
    val storageLine = formatModelsStorageSummary(usedGb, freeGb, strings.isArabic)
    val openDeveloperOptionsAction: () -> Unit = {
        if (onOpenDeveloperOptions != null) {
            onOpenDeveloperOptions()
        } else {
            showInlineDevOptions = true
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Clean Top Bar (Back | Settings)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = strings.backToChatDesc)
            }
            Text(
                text = strings.settingsTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp)
                    .semantics { heading() },
            )
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. AI Models (direct link to the 3-pack 1-click Models screen)
            item(key = "settings_ai_models") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable(onClick = onOpenModels)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Storage,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(14.dp))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = strings.settingsAiModelsTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = if (hasTrunk) {
                                    "${strings.modelsReadySubtitle} · $storageLine"
                                } else {
                                    strings.modelsNeededSubtitle
                                },
                                style = MaterialTheme.typography.labelSmall,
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

            // 2 & 3. Language & Appearance (General Essentials)
            item(key = "settings_language_appearance") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            text = strings.generalSectionTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )

                        // Language (System / English / العربية — instant reactive RTL flip!)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = strings.languageTitle,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                AppLanguage.entries.forEach { lang ->
                                    FilterChip(
                                        selected = state.appLanguage == lang,
                                        onClick = { vm.setAppLanguage(lang) },
                                        label = {
                                            Text(
                                                strings.localizeAppLanguage(lang),
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Appearance (System / Dark / Light)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = strings.appearanceTitle,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ThemeMode.entries.forEach { mode ->
                                    FilterChip(
                                        selected = state.themeMode == mode,
                                        onClick = { vm.setThemeMode(mode) },
                                        label = {
                                            Text(
                                                strings.localizeThemeMode(mode),
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 4. About & Storage (1-line summary + privacy note + Clear Chats + Privacy Policy)
            item(key = "settings_about_storage") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = strings.settingsAboutStorageTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )
                        Text(
                            text = "${isolateLtr("v${BuildConfig.VERSION_NAME}")} · $storageLine",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = strings.settingsPrivateOnDeviceLine,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { showConfirmDeleteAllDialog = true },
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.65f)),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(strings.settingsClearChatsBtn)
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(FeatureConsent.PRIVACY_POLICY_URL)),
                                        )
                                    }.onFailure {
                                        onToast(
                                            if (strings.isArabic) "تعذّر فتح سياسة الخصوصية" else "Unable to open Privacy Policy",
                                        )
                                    }
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(strings.openPrivacyPolicyBtn)
                            }
                        }
                        Text(
                            text = strings.disclosureNonAffiliation,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // 5. Developer Options (single clean entry row — all technical & power-user settings live here)
            item(key = "settings_developer_options") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 18.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clickable(onClick = openDeveloperOptionsAction)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Default.Tune,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(14.dp))
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = strings.developerOptionsTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = strings.developerOptionsSubtitle,
                                style = MaterialTheme.typography.labelSmall,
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
        }
    }

    if (showConfirmDeleteAllDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmDeleteAllDialog = false },
            title = { Text(strings.clearAllDialogTitle) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(strings.clearAllDialogBody)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showConfirmDeleteAllDialog = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(strings.cancelLabel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirmDeleteAllDialog = false
                        vm.clearAllLocalChatsAndMedia()
                        onToast(strings.clearAllDataBtn)
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(strings.deleteAllConfirm, color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}

/**
 * Dedicated Developer Options sub-screen housing 100% of Harmony's power-user, engine, local API,
 * MCP server, BYOM, voice fine-tuning, personalization/memory, search provider, and diagnostic
 * controls so normal user Settings stays radically clean without losing a single capability.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DeveloperOptionsScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
    onBack: () -> Unit = {},
    onOpenApiHub: () -> Unit = {},
) {
    val clipboard = LocalClipboard.current
    val context = LocalContext.current
    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    val scope = rememberCoroutineScope()
    var portInput by remember(state.port) { mutableStateOf(state.port.toString()) }
    var customUrlInput by remember(state.customEndpointUrl) { mutableStateOf(state.customEndpointUrl) }
    var customKeyInput by remember(state.customEndpointApiKey) { mutableStateOf(state.customEndpointApiKey) }
    // Preserve trailing spaces while user types into Custom Instructions without preference trim fighting cursor
    var customInstrInput by rememberSaveable { mutableStateOf(state.customInstructions) }
    LaunchedEffect(state.customInstructions) {
        if (customInstrInput.trim() != state.customInstructions.trim()) {
            customInstrInput = state.customInstructions
        }
    }
    var searxngUrlInput by remember(state.searxngUrl) { mutableStateOf(state.searxngUrl) }
    var tavilyKeyInput by remember { mutableStateOf("") }
    var showAdvancedSearchProviders by rememberSaveable { mutableStateOf(false) }
    var showWebConsentDialog by rememberSaveable { mutableStateOf(false) }
    var revealDevApiKeyInSnippets by rememberSaveable { mutableStateOf(false) }
    var selectedMemoryCategoryWire by rememberSaveable { mutableStateOf("ALL") }
    var memoryDisplayLimit by rememberSaveable { mutableIntStateOf(25) }
    var showAddMemoryDialog by rememberSaveable { mutableStateOf(false) }
    var editingMemoryId by rememberSaveable { mutableStateOf<String?>(null) }
    var showConfirmClearMemoriesDialog by rememberSaveable { mutableStateOf(false) }
    var showConfirmDeleteAllDialog by rememberSaveable { mutableStateOf(false) }
    var devSearchQuery by rememberSaveable { mutableStateOf("") }
    val matchingDevSections = remember(devSearchQuery) {
        DevOpsSearchRegistry.matchingSections(devSearchQuery)
    }
    fun showDevSection(id: DevOpsSectionId): Boolean = id in matchingDevSections

    val editingMemory = remember(editingMemoryId, state.memories) {
        editingMemoryId?.let { id -> state.memories.firstOrNull { it.id == id } }
    }
    val showLegacyOdeSettings = remember(state.localFiles) {
        shouldShowLegacyOdeStepChip(state.localFiles)
    }

    val copyWithToast: (String, String) -> Unit = { label, text ->
        // Mark copied API keys, Bearer tokens, Hermes/Python/curl snippets as sensitive on API 33+ (#204).
        clipboard.nativeClipboard.setPrimaryClip(createSensitiveClipData(label, text, sensitive = true))
        onToast(strings.copiedItemToast(label))
    }
    val safWorkspaceSavedToast = stringResource(R.string.saf_workspace_saved_toast)
    val safWorkspaceClearedToast = stringResource(R.string.saf_workspace_cleared_toast)
    val safWorkspacePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri != null && vm.setSafWorkspaceUri(treeUri)) {
            onToast(safWorkspaceSavedToast)
        }
    }
    // Hoisted above LazyColumn so scrolling DeveloperOptionsScreen never unregisters launchers (#156 [PR152-1]).
    val devSafModelPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importModelFromSaf(uri)
        }
    }
    val devByomImagePackPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importByomImagePackFromSaf(uri = uri, isArabic = strings.isArabic) { _, msg ->
                onToast(msg)
            }
        }
    }
    val devTashkeelFontPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importTashkeelFontFromUri(uri) { _, msg ->
                onToast(msg)
            }
        }
    }
    val devAceGspPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importAceGspFromUri(uri) { _, msg ->
                onToast(msg)
            }
        }
    }

    val pairedLocal = remember(state.localFiles, state.selectedModelFile) {
        ModelRepository.resolvePairedLocalArtifacts(state.localFiles, state.selectedModelFile)
    }
    val installedOverlay = pairedLocal.overlay
    val overlayReady = remember(installedOverlay) {
        installedOverlay?.file?.let { ModelRepository.isOverlayReady(it) } == true
    }
    val top16Allowed = HarmonyPreferences.isTop16Allowed(state.memTotalMb)
    val pcBytesMb = state.prefixCacheSummary.totalBytes / (1024.0 * 1024.0)
    val stBytesMb = state.stateCacheSummary.totalBytes / (1024.0 * 1024.0)
    val totalSessionFiles = state.prefixCacheSummary.fileCount + state.stateCacheSummary.fileCount
    val totalSessionMb = pcBytesMb + stBytesMb

    Column(modifier = Modifier.fillMaxSize()) {
        // Clean Top Bar (Back | Developer Options)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = strings.backToSettingsDesc)
            }
            Text(
                text = strings.developerOptionsTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp)
                    .semantics { heading() },
            )
        }

        // Bilingual EN/AR instant search strictly inside Developer Options (never in 5-item Consumer Settings)
        OutlinedTextField(
            value = devSearchQuery,
            onValueChange = { devSearchQuery = it },
            placeholder = {
                Text(
                    text = strings.devOpsSearchPlaceholder,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
            },
            trailingIcon = if (devSearchQuery.isNotBlank()) {
                {
                    IconButton(
                        onClick = { devSearchQuery = "" },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = strings.devOpsSearchClearDesc,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            } else {
                null
            },
            singleLine = true,
            shape = RoundedCornerShape(50),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 4.dp),
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (devSearchQuery.isNotBlank() && matchingDevSections.isEmpty()) {
                item(key = "devops_search_empty") {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = strings.devOpsSearchEmptyTitle,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            OutlinedButton(
                                onClick = { devSearchQuery = "" },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(strings.devOpsSearchResetBtn)
                            }
                        }
                    }
                }
            }

            // 1. Dedicated API Hub & Custom Models (BYOM) & Storage Maintenance
            if (showDevSection(DevOpsSectionId.API_HUB_CTA)) item {
                OutlinedButton(
                    onClick = onOpenApiHub,
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Default.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.api_hub_settings_card_cta))
                }
            }

            if (showDevSection(DevOpsSectionId.BYOM_STORAGE)) item {
                DeveloperByomStorageCard(
                    state = state,
                    vm = vm,
                    onRequestNotifications = onRequestNotifications,
                    onToast = onToast,
                    onLaunchSafImport = { devSafModelPicker.launch(arrayOf("*/*")) },
                    onLaunchByomImagePackImport = {
                        runCatching { devByomImagePackPicker.launch(arrayOf("*/*")) }
                            .onFailure {
                                onToast(
                                    if (strings.isArabic) "تعذر فتح منتقي الملفات" else "File picker unavailable",
                                )
                            }
                    },
                )
            }

            // 2. Chat Engine Runtime, Swift Mode & Export Controls
            if (showDevSection(DevOpsSectionId.ANSWER_STYLE_ENGINE)) item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(
                            text = strings.answerStyleTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )

                        // Answer Style pills (Instant / Balanced / Deep Think)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            val styleOptions = listOf(
                                ThinkingMode.FAST to strings.styleInstantTitle,
                                ThinkingMode.THINK to strings.styleBalancedTitle,
                                ThinkingMode.DEEP to strings.styleDeepTitle,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                styleOptions.forEach { (mode, label) ->
                                    FilterChip(
                                        selected = state.thinkingMode == mode,
                                        onClick = {
                                            vm.setThinkingMode(mode)
                                            onToast("${strings.answerStyleTitle}: $label")
                                        },
                                        label = {
                                            Text(
                                                label,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        // Swift Mode toggle shown ONLY when an overlay is already installed on disk (zero extra download buttons!)
                        if (overlayReady) {
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            val onToggleSwiftMode: (Boolean) -> Unit = { enabled ->
                                vm.setSwiftOverlayEnabled(enabled)
                                onToast(
                                    if (state.telemetry.running) {
                                        if (strings.isArabic) {
                                            "تم تحديث الوضع السريع — أعد تشغيل المحرك للتطبيق"
                                        } else {
                                            "Swift Mode updated — restart engine to apply"
                                        }
                                    } else {
                                        if (strings.isArabic) {
                                            if (enabled) "تم تفعيل الوضع السريع" else "تم إيقاف الوضع السريع"
                                        } else {
                                            "Swift Mode ${if (enabled) "enabled" else "disabled"}"
                                        }
                                    },
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.swiftOverlayEnabled,
                                        role = Role.Switch,
                                        onValueChange = onToggleSwiftMode,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strings.swiftModeTitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = strings.swiftModeSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.swiftOverlayEnabled,
                                    onCheckedChange = null,
                                )
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Keep Ready in Background
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.keepEngineLoaded,
                                    role = Role.Switch,
                                    onValueChange = { vm.setKeepEngineLoaded(it) },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = strings.keepReadyBgTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = strings.keepReadyBgSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.keepEngineLoaded,
                                onCheckedChange = null,
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Export Current Chat & Clear Saved Session Cache
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    val export = if (state.messages.isEmpty()) null else vm.exportCurrentConversationMarkdown()
                                    if (export == null || export.markdown.isBlank()) {
                                        onToast(if (strings.isArabic) "لا توجد رسائل في المحادثة الحالية بعد" else "No messages in current chat yet")
                                    } else {
                                        runCatching {
                                            val useFileDelivery = export.deliveryMode == MarkdownShareDeliveryMode.FILE_OR_CLIPBOARD_FALLBACK ||
                                                export.markdown.length > MediaCache.INLINE_SHARE_CHAR_LIMIT
                                            val send = if (useFileDelivery) {
                                                val outFile = MediaCache.writeShareableExportFile(
                                                    context = context,
                                                    prefix = export.suggestedFilename.removeSuffix(".md"),
                                                    extension = "md",
                                                    content = export.markdown,
                                                )
                                                val uri = FileProvider.getUriForFile(
                                                    context,
                                                    "${context.packageName}.fileprovider",
                                                    outFile,
                                                )
                                                Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/markdown"
                                                    putExtra(Intent.EXTRA_SUBJECT, export.suggestedFilename)
                                                    putExtra(Intent.EXTRA_STREAM, uri)
                                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                }
                                            } else {
                                                Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/markdown"
                                                    putExtra(Intent.EXTRA_SUBJECT, export.suggestedFilename)
                                                    putExtra(Intent.EXTRA_TEXT, export.markdown)
                                                }
                                            }
                                            context.startActivity(Intent.createChooser(send, strings.exportCurrentChat))
                                        }
                                    }
                                },
                            ) {
                                Icon(Icons.Default.IosShare, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(strings.exportCurrentChat)
                            }
                            if (totalSessionFiles > 0) {
                                OutlinedButton(
                                    onClick = {
                                        vm.clearSessionCache()
                                        onToast(
                                            if (strings.isArabic) {
                                                "جارٍ مسح ذاكرة الجلسات المحفوظة…"
                                            } else {
                                                "Clearing saved session cache…"
                                            },
                                        )
                                    },
                                ) {
                                    Text(
                                        if (strings.isArabic) {
                                            "مسح ذاكرة الجلسات (${isolateLtr(String.format(java.util.Locale.US, "%.0f MB", totalSessionMb))})"
                                        } else {
                                            String.format(java.util.Locale.US, "Clear Session Cache (%.0f MB)", totalSessionMb)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 1B. Personalize Harmony (Claude Styles + ChatGPT Custom Instructions + Live Voice Speed)
            if (showDevSection(DevOpsSectionId.PERSONALIZATION)) item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = strings.personalizeSectionTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = strings.personalizeSectionSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        // 5 Claude-style Response Style chips (FlowRow prevents Arabic/200% font clipping!)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = strings.responseStyleLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                ResponseStyle.entries.forEach { style ->
                                    FilterChip(
                                        selected = state.responseStyle == style,
                                        onClick = {
                                            vm.setResponseStyle(style)
                                            onToast(strings.localizeResponseStyleLabel(style))
                                        },
                                        label = {
                                            Text(
                                                strings.localizeResponseStyleLabel(style),
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        },
                                    )
                                }
                            }
                            Text(
                                text = strings.localizeResponseStyleSubtitle(state.responseStyle),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Optional "About You & Instructions" (<= 1500 chars)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = strings.customInstructionsTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "${customInstrInput.length}/${HarmonyPreferences.MAX_CUSTOM_INSTRUCTIONS_CHARS}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            OutlinedTextField(
                                value = customInstrInput,
                                onValueChange = { next ->
                                    val bounded = next.take(HarmonyPreferences.MAX_CUSTOM_INSTRUCTIONS_CHARS)
                                    customInstrInput = bounded
                                    vm.setCustomInstructions(bounded)
                                },
                                placeholder = {
                                    Text(
                                        strings.customInstructionsPlaceholder,
                                        fontSize = 13.sp,
                                    )
                                },
                                minLines = 2,
                                maxLines = 5,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(14.dp),
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Voice Speed chips (0.85x / 1.0x / 1.25x / 1.5x)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = strings.voiceSpeedLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                HarmonyPreferences.TTS_SPEECH_RATE_PRESETS.forEach { preset ->
                                    val selected = kotlin.math.abs(state.ttsSpeechRate - preset) < 0.03f
                                    FilterChip(
                                        selected = selected,
                                        onClick = {
                                            vm.setTtsSpeechRate(preset)
                                            onToast("${strings.voiceSpeedLabel}: ${isolateLtr(HarmonyPreferences.formatSpeechRate(preset))}")
                                        },
                                        label = {
                                            Text(
                                                isolateLtr(HarmonyPreferences.formatSpeechRate(preset)),
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Offline Neural Voice (SILMA TTS v1 + Vocos 24 kHz via zero-permission AudioTrack)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.neuralVoiceTtsEnabled,
                                    role = Role.Switch,
                                    onValueChange = { enabled ->
                                        vm.setNeuralVoiceTtsEnabled(enabled)
                                        onToast(
                                            if (enabled) strings.audioWorkflow.neuralVoiceTitle
                                            else strings.audioWorkflow.neuralVoiceFallbackBadge,
                                        )
                                    },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(end = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = strings.audioWorkflow.neuralVoiceTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Surface(
                                    color = if (state.audioTtsPackInstalled && state.audioNativeEngineLoaded) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    shape = RoundedCornerShape(50),
                                ) {
                                    Text(
                                        text = if (state.audioTtsPackInstalled && state.audioNativeEngineLoaded) {
                                            strings.audioWorkflow.neuralVoicePackReadyBadge
                                        } else {
                                            strings.audioWorkflow.neuralVoiceFallbackBadge
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                        softWrap = false,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                    )
                                }
                                Text(
                                    text = strings.audioWorkflow.neuralVoiceSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.neuralVoiceTtsEnabled,
                                onCheckedChange = null,
                            )
                        }

                        // Legacy SILMA ODE step chips shown ONLY when legacy SILMA TTS is active without Audar-TTS
                        if (showLegacyOdeSettings) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = strings.audioWorkflow.voiceQualityLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(
                                        TtsVoiceQualityMode.CONVERSATIONAL_10 to strings.audioWorkflow.voiceQualityConversational,
                                        TtsVoiceQualityMode.STUDIO_16 to strings.audioWorkflow.voiceQualityStudio,
                                    ).forEach { (mode, label) ->
                                        FilterChip(
                                            selected = state.ttsVoiceQualityMode == mode,
                                            onClick = {
                                                vm.setTtsVoiceQualityMode(mode)
                                                onToast(label)
                                            },
                                            label = {
                                            Text(
                                                label,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        )
                                    }
                                }
                            }
                        }

                        // V8 Supertonic-3 Flow-Matching Steps (5 Fast default vs 8 HQ studio)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = strings.devSupertonic3StepsTitle,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = strings.devSupertonic3StepsSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                listOf(
                                    HarmonyPreferences.DEFAULT_SUPERTONIC3_STEPS to strings.devSupertonic3Fast5Label,
                                    HarmonyPreferences.HQ_SUPERTONIC3_STEPS to strings.devSupertonic3Hq8Label,
                                ).forEach { (stepsVal, label) ->
                                    FilterChip(
                                        selected = state.supertonic3Steps == stepsVal,
                                        onClick = {
                                            vm.setSupertonic3Steps(stepsVal)
                                            onToast(label)
                                        },
                                        label = {
                                            Text(
                                                text = label,
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        // 6 Built-In Synthetic Voices (Audar-TTS-V1-Flash: demo_male_1..3, demo_female_1..3)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = strings.audioWorkflow.voicePresetLabel,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = strings.audioWorkflow.voicePresetSyntheticCaption,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                NeuralVoicePreset.entries.forEach { preset ->
                                    val label = "${preset.displayLabel(strings.isArabic)} · ${preset.displayPersona(strings.isArabic)}"
                                    FilterChip(
                                        selected = state.neuralVoicePreset == preset,
                                        onClick = {
                                            vm.setNeuralVoicePreset(preset)
                                            onToast(label)
                                        },
                                        label = {
                                            Text(
                                                text = preset.displayLabel(strings.isArabic),
                                                maxLines = 1,
                                                softWrap = false,
                                            )
                                        },
                                    )
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // AUD-01 Opt-In Media-Friendly Mic Mode (VOICE_RECOGNITION + AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK + pause-mic-during-TTS)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.mediaFriendlyMicMode,
                                    role = Role.Switch,
                                    onValueChange = { enabled ->
                                        vm.setMediaFriendlyMicMode(enabled)
                                        onToast(
                                            if (enabled) {
                                                if (strings.isArabic) "تم تفعيل وضع الميكروفون المتوافق مع الوسائط"
                                                else "Media-Friendly Mic Mode enabled"
                                            } else {
                                                if (strings.isArabic) "الوضع الافتراضي: مقاطعة فورية مع AEC عتادي"
                                                else "Default Full-Duplex Barge-In (HW AEC) active"
                                            },
                                        )
                                    },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (strings.isArabic) {
                                        "وضع الميكروفون المتوافق مع الوسائط"
                                    } else {
                                        "Media-Friendly Mic Mode"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (strings.isArabic) {
                                        "يحافظ على جودة صوت البلوتوث والوسائط (VOICE_RECOGNITION مع خفض مؤقت للصوت وإيقاف الميكروفون أثناء نطق المساعد). اتركه مغلقاً للمقاطعة الفورية الكاملة عبر AEC العتادي."
                                    } else {
                                        "Preserves A2DP media audio (VOICE_RECOGNITION + transient duck focus + pauses mic during TTS). Leave off for default Full-Duplex Barge-In with matched 16 kHz hardware AEC."
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.mediaFriendlyMicMode,
                                onCheckedChange = null,
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Voice-Note Clean vs Verbatim Transcription Toggle (Cohere Transcribe 2.0 Nano)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.audioNoteVerbatimMode,
                                    role = Role.Switch,
                                    onValueChange = { enabled ->
                                        vm.setAudioNoteVerbatimMode(enabled)
                                    },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = strings.audioWorkflow.audioNoteVerbatimTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = strings.audioWorkflow.audioNoteVerbatimSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.audioNoteVerbatimMode,
                                onCheckedChange = null,
                            )
                        }
                    }
                }
            }

            // 1B-1.5. On-Device Self-Improving Memory & Rules (consumer-plain, 100% local, zero jargon)
            if (showDevSection(DevOpsSectionId.MEMORY)) item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = strings.memorySectionTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = strings.memorySectionSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        // Toggle 1: Remember my preferences
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.memoryEnabled,
                                    role = Role.Switch,
                                    onValueChange = { vm.setMemoryEnabled(it) },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = strings.memoryEnabledTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = strings.memoryEnabledSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.memoryEnabled,
                                onCheckedChange = null,
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Toggle 2: Learn from my corrections (idle micro-reflection)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.memoryAutoLearn,
                                    enabled = state.memoryEnabled,
                                    role = Role.Switch,
                                    onValueChange = { vm.setMemoryAutoLearn(it) },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = strings.memoryAutoLearnTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = strings.memoryAutoLearnSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.memoryAutoLearn,
                                enabled = state.memoryEnabled,
                                onCheckedChange = null,
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Category Filter Chips (FlowRow prevents Arabic/200% font clipping!)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val tabs = listOf(
                                "ALL" to strings.memoryTabAll,
                                MemoryCategory.RULE.wire to strings.memoryTabRules,
                                MemoryCategory.PREFERENCE.wire to strings.memoryTabPreferences,
                                MemoryCategory.FACT.wire to strings.memoryTabAboutMe,
                                MemoryCategory.CORRECTION.wire to strings.memoryTabLearned,
                            )
                            tabs.forEach { (wire, label) ->
                                FilterChip(
                                    selected = selectedMemoryCategoryWire == wire,
                                    onClick = {
                                        selectedMemoryCategoryWire = wire
                                        memoryDisplayLimit = 25
                                    },
                                    label = { Text(label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }

                        val visibleMemories = remember(state.memories, selectedMemoryCategoryWire) {
                            if (selectedMemoryCategoryWire == "ALL") {
                                state.memories
                            } else {
                                state.memories.filter { it.category.wire == selectedMemoryCategoryWire }
                            }
                        }

                        if (visibleMemories.isEmpty()) {
                            Text(
                                text = strings.memoryEmptyHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                        } else {
                            val displayedMemories = visibleMemories.take(memoryDisplayLimit)
                            val stackMemoryActions = LocalDensity.current.fontScale >= 1.35f
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                displayedMemories.forEach { mem ->
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                        shape = RoundedCornerShape(14.dp),
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        @Composable
                                        fun MemoryTextBlock(modifier: Modifier = Modifier) {
                                            Column(
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                                modifier = modifier.semantics(mergeDescendants = true) {},
                                            ) {
                                                Text(
                                                    text = strings.localizeMemoryCategory(mem.category),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                                Text(
                                                    text = mem.content,
                                                    style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Content),
                                                    color = MaterialTheme.colorScheme.onSurface,
                                                )
                                            }
                                        }
                                        @Composable
                                        fun MemoryActionIcons() {
                                            IconButton(
                                                onClick = { vm.toggleMemoryPinned(mem.id) },
                                                modifier = Modifier.size(48.dp),
                                            ) {
                                                Icon(
                                                    imageVector = if (mem.pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
                                                    contentDescription = if (mem.pinned) strings.unpinLabel else strings.pinLabel,
                                                    tint = if (mem.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                            IconButton(
                                                onClick = { editingMemoryId = mem.id },
                                                modifier = Modifier.size(48.dp),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.Edit,
                                                    contentDescription = strings.renameLabel,
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                            IconButton(
                                                onClick = { vm.deleteManualMemory(mem.id) },
                                                modifier = Modifier.size(48.dp),
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Filled.DeleteOutline,
                                                    contentDescription = strings.deleteLabel,
                                                    tint = MaterialTheme.colorScheme.error,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                        }
                                        if (stackMemoryActions) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 2.dp),
                                            ) {
                                                MemoryTextBlock(modifier = Modifier.fillMaxWidth())
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.End,
                                                ) {
                                                    MemoryActionIcons()
                                                }
                                            }
                                        } else {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                            ) {
                                                MemoryTextBlock(modifier = Modifier.weight(1f))
                                                MemoryActionIcons()
                                            }
                                        }
                                    }
                                }
                                if (visibleMemories.size > memoryDisplayLimit) {
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = if (strings.isArabic) {
                                                "عرض ${displayedMemories.size} من ${visibleMemories.size}"
                                            } else {
                                                "Showing ${displayedMemories.size} of ${visibleMemories.size}"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier
                                                .weight(1f, fill = false)
                                                .align(Alignment.CenterVertically),
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            TextButton(onClick = { memoryDisplayLimit += 25 }) {
                                                Text(if (strings.isArabic) "عرض المزيد" else "Show more")
                                            }
                                            TextButton(onClick = { memoryDisplayLimit = visibleMemories.size }) {
                                                Text(if (strings.isArabic) "عرض الكل" else "Show all")
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Action Row: + Add | Export JSON (off main thread!) | Clear All Memories (>= 48dp touch targets)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            OutlinedButton(
                                onClick = { showAddMemoryDialog = true },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(strings.memoryAddBtn)
                            }
                            OutlinedButton(
                                onClick = { vm.openUserNotesSheet() },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(strings.userNotesOpenBtn)
                            }
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        val json = withContext(Dispatchers.IO) { vm.exportMemoriesJson() }
                                        clipboard.nativeClipboard.setPrimaryClip(ClipData.newPlainText("memories", json))
                                        onToast(strings.memoryExportedToast)
                                    }
                                },
                                enabled = state.memories.isNotEmpty(),
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(strings.memoryExportJsonBtn)
                            }
                            TextButton(
                                onClick = { showConfirmClearMemoriesDialog = true },
                                enabled = state.memories.isNotEmpty(),
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(strings.memoryClearAllBtn, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            // 1B-2. Consumer-Simple Free-First Web Research (3 plain toggles; Advanced providers tucked away!)
            if (showDevSection(DevOpsSectionId.WEB_RESEARCH)) item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = strings.webResearchSectionTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = strings.webResearchSectionSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        // Toggle 1: Web Research (DuckDuckGo + Wikipedia · Free)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.webResearchConsentAccepted,
                                    role = Role.Switch,
                                    onValueChange = { wantOn ->
                                        if (wantOn) {
                                            showWebConsentDialog = true
                                        } else {
                                            vm.setWebResearchEnabled(false)
                                        }
                                    },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = strings.webResearchToggleTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = strings.webResearchToggleSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.webResearchConsentAccepted,
                                onCheckedChange = null,
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Toggle 2: Smart Page Reader (for modern JS websites · Free via r.jina.ai)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.jsMarkdownReaderEnabled,
                                    role = Role.Switch,
                                    onValueChange = { vm.setJsMarkdownReaderEnabled(it) },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = strings.smartPageReaderTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = strings.smartPageReaderSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.jsMarkdownReaderEnabled,
                                onCheckedChange = null,
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Toggle 3: Allow Serial Agents (/team) to search web (strictly gated on Web Research consent)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.webResearchConsentAccepted && state.serialTeamWebEnabled,
                                    enabled = state.webResearchConsentAccepted,
                                    role = Role.Switch,
                                    onValueChange = { vm.setSerialTeamWebEnabled(it) },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = strings.serialTeamWebTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = if (state.webResearchConsentAccepted) {
                                        strings.serialTeamWebSubtitle
                                    } else {
                                        strings.serialTeamWebNeedsConsent
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.webResearchConsentAccepted && state.serialTeamWebEnabled,
                                enabled = state.webResearchConsentAccepted,
                                onCheckedChange = null,
                            )
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Collapsed Advanced Search Providers (Optional: BYO SearXNG & optional Tavily BYOK)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .semantics {
                                    stateDescription = if (showAdvancedSearchProviders) strings.expandedStateDesc else strings.collapsedStateDesc
                                }
                                .clickable { showAdvancedSearchProviders = !showAdvancedSearchProviders }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = strings.advancedSearchProvidersTitle,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = strings.advancedSearchProvidersSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Icon(
                                imageVector = if (showAdvancedSearchProviders) {
                                    Icons.Default.ExpandLess
                                } else {
                                    Icons.Default.ExpandMore
                                },
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        if (showAdvancedSearchProviders) {
                            // 4-way Provider selector: Auto / DuckDuckGo / SearXNG / Tavily
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = strings.searchProviderLabel,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    WebSearchProvider.entries.forEach { prov ->
                                        FilterChip(
                                            selected = state.webSearchProvider == prov,
                                            onClick = {
                                                vm.setWebSearchProvider(prov)
                                                onToast(strings.localizeSearchProvider(prov))
                                            },
                                            label = {
                                                Text(
                                                    strings.localizeSearchProvider(prov),
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                            },
                                        )
                                    }
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            // 100% Free Self-Hosted BYO SearXNG Instance URL
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = strings.searxngUrlTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = strings.searxngUrlHelper,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                OutlinedTextField(
                                    value = searxngUrlInput,
                                    onValueChange = { searxngUrlInput = it },
                                    placeholder = { Text("https://search.example.org", fontSize = 13.sp) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(14.dp),
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            val clean = searxngUrlInput.trim()
                                            val err = if (clean.isEmpty()) null else WebResearchEngine.validateSearxngBaseUrlError(clean)
                                            if (err == null) {
                                                vm.setSearxngUrl(clean)
                                                onToast(if (clean.isEmpty()) strings.devSearxngClearedToast else strings.devSearxngSavedToast)
                                            } else {
                                                onToast(err.ifBlank { strings.devSearxngInvalidToast })
                                            }
                                        },
                                    ) {
                                        Text(strings.saveLabel)
                                    }
                                    if (state.searxngUrl.isNotBlank()) {
                                        OutlinedButton(
                                            onClick = {
                                                searxngUrlInput = ""
                                                vm.setSearxngUrl("")
                                                onToast(strings.devSearxngClearedToast)
                                            },
                                        ) {
                                            Text(strings.clearLabel)
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            // Optional hardware-encrypted Tavily BYOK API key
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = strings.tavilyApiKeyTitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (state.hasTavilyKey && state.tavilyKeyMasked.isNotBlank()) {
                                        Text(
                                            text = "${strings.tavilyKeySavedPrefix} ${state.tavilyKeyMasked}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontFamily = FontFamily.Monospace,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                Text(
                                    text = strings.tavilyApiKeyHelper,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                IncognitoKeyboardScope(enabled = true) {
                                    OutlinedTextField(
                                        value = tavilyKeyInput,
                                        onValueChange = { tavilyKeyInput = it },
                                        placeholder = {
                                            Text(
                                                if (state.hasTavilyKey) state.tavilyKeyMasked else "tvly-...",
                                                fontSize = 13.sp,
                                            )
                                        },
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = ChatComposerImePolicy.buildSecretFieldKeyboardOptions(),
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(14.dp),
                                    )
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            val trimmed = tavilyKeyInput.trim()
                                            if (trimmed.isNotEmpty()) {
                                                vm.saveTavilyApiKey(trimmed) { ok ->
                                                    if (ok) {
                                                        tavilyKeyInput = ""
                                                        onToast(strings.devTavilySavedToast)
                                                    } else {
                                                        onToast(strings.devTavilySaveFailedToast)
                                                    }
                                                }
                                            }
                                        },
                                        enabled = tavilyKeyInput.trim().isNotEmpty(),
                                    ) {
                                        Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(strings.saveLabel)
                                    }
                                    if (state.hasTavilyKey) {
                                        OutlinedButton(
                                            onClick = {
                                                tavilyKeyInput = ""
                                                vm.clearTavilyApiKey()
                                                onToast(strings.devTavilyClearedToast)
                                            },
                                        ) {
                                            Text(strings.clearLabel)
                                        }
                                    }
                                }
                            }

                            if (state.hasTavilyKey) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = strings.tavilyDepthTitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        FilterChip(
                                            selected = state.tavilySearchDepth == "basic",
                                            onClick = { vm.setTavilySearchDepth("basic") },
                                            label = { Text(strings.tavilyDepthBasic, maxLines = 1, softWrap = false) },
                                        )
                                        FilterChip(
                                            selected = state.tavilySearchDepth == "advanced",
                                            onClick = { vm.setTavilySearchDepth("advanced") },
                                            label = { Text(strings.tavilyDepthAdvanced, maxLines = 1, softWrap = false) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 1C. Privacy, Permissions & Legal (Play Store Transparency & User Data Controls)
            if (showDevSection(DevOpsSectionId.PRIVACY_LEGAL)) item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = strings.privacyLegalTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = strings.privacyLegalSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.agentRestartRecoveryEnabled,
                                    role = Role.Switch,
                                    onValueChange = { enabled ->
                                        vm.setAgentRestartRecoveryEnabled(enabled)
                                        if (!enabled) {
                                            onToast(strings.multiAgent.recoveryDisabledPurgedToast)
                                        }
                                    },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = strings.multiAgent.recoverySettingTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = strings.multiAgent.recoverySettingSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.agentRestartRecoveryEnabled,
                                onCheckedChange = null,
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.voiceOnlineFallbackConsented,
                                    role = Role.Switch,
                                    onValueChange = { vm.setVoiceOnlineFallbackConsented(it) },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = strings.voicePrivacy.settingsAllowSystemFallbackTitle,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = strings.voicePrivacy.settingsAllowSystemFallbackSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.voiceOnlineFallbackConsented,
                                onCheckedChange = null,
                            )
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    if (!OfflineSpeechController.openOfflineSpeechSettings(context)) {
                                        onToast(strings.voicePrivacy.settingsUnavailableToast)
                                    }
                                },
                            ) {
                                Text(strings.voicePrivacy.settingsManageOfflinePacksBtn)
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(FeatureConsent.PRIVACY_POLICY_URL)),
                                        )
                                    }.onFailure {
                                        onToast(strings.devPrivacyPolicyOpenFailedToast)
                                    }
                                },
                            ) {
                                Text(strings.openPrivacyPolicyBtn)
                            }
                            OutlinedButton(
                                onClick = {
                                    vm.resetFeatureConsents()
                                    onToast(strings.resetConsentsBtn)
                                },
                            ) {
                                Text(strings.resetConsentsBtn)
                            }
                            OutlinedButton(
                                onClick = { showConfirmDeleteAllDialog = true },
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.65f)),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                            ) {
                                Text(strings.clearAllDataBtn)
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        // Open-Source & Open-Weight Model Attributions (BigScience Open RAIL-M 1.0 Attachment A, Apache-2.0, BSD-2-Clause, CC BY 3.0, MIT, & legacy AudarAI Open v1.0)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = strings.audioWorkflow.aboutModelLicensesTitle,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = strings.audioWorkflow.aboutVoiceLicensesBody,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Intent.ACTION_VIEW, Uri.parse(AudioModelCatalog.BIGSCIENCE_OPEN_RAIL_M_URL)),
                                            )
                                        }.onFailure {
                                            onToast(AudioModelCatalog.BIGSCIENCE_OPEN_RAIL_M_URL)
                                        }
                                    },
                                ) {
                                    Text(if (strings.isArabic) "رخصة BigScience Open RAIL-M" else "BigScience Open RAIL-M 1.0")
                                }
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Intent.ACTION_VIEW, Uri.parse(AudioModelCatalog.AUDARAI_OPEN_LICENSE_V1_URL)),
                                            )
                                        }.onFailure {
                                            onToast(AudioModelCatalog.AUDARAI_OPEN_LICENSE_V1_URL)
                                        }
                                    },
                                ) {
                                    Text(strings.audioWorkflow.openAudarLicenseBtn)
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                        Text(
                            text = strings.disclosureNonAffiliation,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // Bidirectional MCP Servers, Sideload CUA & Optional Workspace Folder
            if (showDevSection(DevOpsSectionId.MCP_SERVERS)) item {
                McpServersSettingsSection(
                    state = state,
                    vm = vm,
                    onToast = onToast,
                )
            }

            // AND-03 Sideload-Only Dev-Options OS-Wide CUA (strictly compiled out of Google Play AAB!)
            if (SideloadCuaController.isSupported && state.sideloadCuaState.developerOptionsEnabled && showDevSection(DevOpsSectionId.SAF_AND_AGENTS)) {
                item {
                    val cua = state.sideloadCuaState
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
                            Text(
                                text = if (strings.isArabic) {
                                    "التحكم الشامل بالنظام (إصدار Sideload · خيارات المطور)"
                                } else {
                                    "OS-Wide CUA (Sideload · Developer Options)"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = if (strings.isArabic) {
                                    "متاح فقط في إصدار التحميل الجانبي عند تفعيل خيارات المطور. أي لمسة مادية من المستخدم تُلغي الخطوة النشطة فوراً."
                                } else {
                                    "Available only in Sideload builds with Developer Options enabled. Any physical user touch immediately aborts active CUA actions."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = cua.enabledByUser,
                                        role = Role.Switch,
                                        onValueChange = { enable ->
                                            val ok = vm.setSideloadCuaConsentAndEnabled(
                                                enabled = enable,
                                                consentGranted = enable,
                                            )
                                            onToast(
                                                if (ok) strings.devSideloadCuaOnToast else strings.devSideloadCuaOffToast,
                                            )
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (strings.isArabic) "تفعيل التحكم بالموافقة الصريحة" else "Enable with explicit consent",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = if (strings.isArabic) {
                                            "مؤشر Pearl Cursor · حالة: ${cua.pearlCursor.phase.wire}"
                                        } else {
                                            "Pearl Cursor · status: ${cua.pearlCursor.phase.wire}"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = cua.enabledByUser,
                                    onCheckedChange = null,
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SideloadCuaBackend.entries.forEach { backend ->
                                    FilterChip(
                                        selected = cua.selectedBackend == backend,
                                        onClick = {
                                            vm.selectSideloadCuaBackend(backend)
                                            onToast(if (strings.isArabic) backend.labelAr else backend.labelEn)
                                        },
                                        label = {
                                            Text(
                                                text = if (strings.isArabic) backend.labelAr else backend.labelEn,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                    )
                                }
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FilterChip(
                                    selected = cua.pipOverlayActive,
                                    enabled = cua.enabledByUser,
                                    onClick = { vm.setSideloadCuaPipOverlay(!cua.pipOverlayActive) },
                                    label = {
                                        Text(
                                            if (strings.isArabic) "مؤشر PiP العائم" else "PiP Pearl Cursor",
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                                OutlinedButton(
                                    enabled = cua.enabledByUser,
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.62f),
                                    ),
                                    onClick = {
                                        val ok = vm.runSideloadCuaStep("dump_ui", 500, 500)
                                        onToast(if (ok) strings.devCuaStepStartedToast else strings.devCuaStepBlockedToast)
                                    },
                                ) {
                                    Text(
                                        if (strings.isArabic) "فحص الواجهة" else "Probe UI",
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        vm.abortSideloadCuaSession("manual_stop")
                                        onToast(strings.devCuaStoppedToast)
                                    },
                                ) {
                                    Text(
                                        if (strings.isArabic) "إيقاف فوري" else "Abort CUA",
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Optional Local Workspace Folder (Storage Access Framework — zero storage permissions!)
            if (showDevSection(DevOpsSectionId.SAF_AND_AGENTS)) item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.FolderOpen,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp),
                            )
                            Text(
                                text = stringResource(R.string.saf_workspace_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                        }
                        Text(
                            text = stringResource(R.string.saf_workspace_subtitle),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = if (state.safWorkspace.isConfigured) {
                                stringResource(R.string.saf_workspace_selected_prefix, state.safWorkspace.displayName)
                            } else {
                                stringResource(R.string.saf_workspace_empty)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = if (state.safWorkspace.isConfigured) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedButton(
                                onClick = { safWorkspacePicker.launch(null) },
                            ) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    stringResource(
                                        if (state.safWorkspace.isConfigured) {
                                            R.string.saf_workspace_change_btn
                                        } else {
                                            R.string.saf_workspace_pick_btn
                                        },
                                    ),
                                )
                            }
                            if (state.safWorkspace.isConfigured) {
                                TextButton(
                                    onClick = {
                                        vm.clearSafWorkspace()
                                        onToast(safWorkspaceClearedToast)
                                    },
                                ) {
                                    Text(stringResource(R.string.saf_workspace_clear_btn))
                                }
                                if (state.canUndoWorkspaceEdit) {
                                    OutlinedButton(
                                        onClick = {
                                            vm.undoLastSafWorkspaceEdit { _, msg -> onToast(msg) }
                                        },
                                    ) {
                                        Text(stringResource(R.string.saf_workspace_undo_btn))
                                    }
                                }
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            val sbm = context.getSystemService(StatusBarManager::class.java)
                                            sbm?.requestAddTileService(
                                                ComponentName(context, HarmonyQuickTileService::class.java),
                                                context.getString(R.string.tile_harmony_label),
                                                AndroidIcon.createWithResource(context, R.drawable.ic_tile_harmony),
                                                context.mainExecutor,
                                            ) { res ->
                                                val msg = when (res) {
                                                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                                        "Pinned \"${context.getString(R.string.tile_harmony_label)}\" to Quick Settings!"
                                                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                                        "\"${context.getString(R.string.tile_harmony_label)}\" tile is already in Quick Settings."
                                                    else -> "Tile pin dismissed."
                                                }
                                                onToast(msg)
                                            }
                                        }
                                    },
                                ) {
                                    Icon(Icons.Default.DashboardCustomize, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.tile_harmony_pin_btn))
                                }
                            }
                        }
                    }
                }
            }

            // 2a. Display, Telemetry HUD, Photo Detail Level, OCR, Image Studio & Context Memory Length
            if (showDevSection(DevOpsSectionId.DISPLAY_VISION_CONTEXT)) item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = strings.devDisplayVisionContextTitle,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.semantics { heading() },
                        )

                        // Opt-in Live Performance HUD toggle (default OFF!)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.showPerformanceStats,
                                    role = Role.Switch,
                                    onValueChange = { enabled ->
                                        vm.setShowPerformanceStats(enabled)
                                        onToast(strings.devLivePerfToast(enabled))
                                    },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = strings.devShowLivePerfTitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = strings.devDebugOverlaysHint,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.showPerformanceStats,
                                onCheckedChange = null,
                            )
                        }

                            // Photo Detail Level (Fast / Standard / High Detail — tucked away from Chat!)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = strings.devPhotoDetailTitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = strings.devPhotoDetailSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                val detailLabels = listOf(
                                    VisionPreset.FAST to strings.devPhotoDetailFast,
                                    VisionPreset.BALANCED to strings.devPhotoDetailStandard,
                                    VisionPreset.DETAILED to strings.devPhotoDetailHigh,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    detailLabels.forEach { (preset, label) ->
                                        FilterChip(
                                            selected = state.visionPreset == preset,
                                            onClick = {
                                                vm.setVisionPreset(preset)
                                                onToast(strings.devPhotoDetailToast(label))
                                            },
                                            label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        )
                                    }
                                }
                            }

                            // Hybrid Vision + Waraqa Arabic OCR Auto-Grounding (Default ON)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.hybridArabicVisionGrounding,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setHybridArabicVisionGrounding(enabled)
                                            onToast(
                                                if (enabled) {
                                                    "${strings.hybridVisionOcrTitle}: ON"
                                                } else {
                                                    "${strings.hybridVisionOcrTitle}: OFF"
                                                },
                                            )
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = strings.hybridVisionOcrTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = strings.hybridVisionOcrSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.hybridArabicVisionGrounding,
                                    onCheckedChange = null,
                                )
                            }

                            // OCR-02: Waraqa OCR Pack Selector (Day-1 Modern v1 vs Classical/Tashkeel Turath H=96 Pro)
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = if (strings.isArabic) "حزمة القراءة العربية (Waraqa OCR Pack)" else "Arabic OCR Pack (Waraqa)",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                    Text(
                                        text = if (strings.isArabic) {
                                            "اختر بين حزمة ورقة v1 المدمجة أو حزمة Turath H=96 (مشمولة تلقائياً ضمن حزمة الذكاء الأساسي)."
                                        } else {
                                            "Switch between bundled Waraqa v1 and Turath H=96 Pro (automatically included in the Core AI pack)."
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        WaraqaOcrPackChoice.entries.forEach { pack ->
                                            val isInstalled = pack == WaraqaOcrPackChoice.DAY_ONE_V1 || state.turathOcrPackInstalled
                                            FilterChip(
                                                selected = state.selectedWaraqaOcrPack == pack,
                                                onClick = {
                                                    vm.setSelectedWaraqaOcrPack(pack)
                                                    val lbl = if (strings.isArabic) pack.labelAr else pack.labelEn
                                                    if (!isInstalled) {
                                                        onToast("$lbl (uses bundled v1 until Core AI pack is installed)")
                                                    } else {
                                                        onToast(lbl)
                                                    }
                                                },
                                                label = {
                                                    Text(
                                                        text = if (strings.isArabic) pack.labelAr else pack.labelEn,
                                                        maxLines = 1,
                                                        softWrap = false,
                                                    )
                                                },
                                            )
                                        }
                                    }
                                // GAP-A09 (nuqta-ocr#6): Uthmani -> Modern Arabic Imla'i normalization toggle
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .toggleable(
                                            value = state.ocrUthmaniNormalizeEnabled,
                                            role = Role.Switch,
                                            onValueChange = { enabled ->
                                                vm.setOcrUthmaniNormalizeEnabled(enabled)
                                                onToast(
                                                    if (strings.isArabic) {
                                                        if (enabled) "تطبيع الرسم العثماني: مفعّل" else "تطبيع الرسم العثماني: معطّل"
                                                    } else {
                                                        if (enabled) "Uthmani -> Imla'i normalization: ON" else "Uthmani -> Imla'i normalization: OFF"
                                                    },
                                                )
                                            },
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = if (strings.isArabic) {
                                                "تطبيع الرسم العثماني إلى الإملائي الحديث"
                                            } else {
                                                "Normalize Uthmani -> Modern Arabic (Imla'i)"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = if (strings.isArabic) {
                                                "يحول علامات الرسم العثماني التراثي والألف الخنجرية إلى الإملاء الحديث داخل محرك ورقة."
                                            } else {
                                                "Converts classical Uthmani orthography (dagger Alef / Wasla) into standard modern Imla'i inside Waraqa OCR."
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = state.ocrUthmaniNormalizeEnabled,
                                        onCheckedChange = null,
                                    )
                                }
                            }

                            // Tier-0 Reflex 0.8B CPU Companion Status (included automatically in Core AI pack — zero extra download button!)
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = if (strings.isArabic) "مساعد Reflex الفوري (0.8B CPU)" else "Tier-0 Reflex 0.8B (Instant CPU Triage)",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = when {
                                        state.reflexEngineReady ->
                                            if (strings.isArabic) "نشط على المعالج (EG-A6) أثناء تبديل NPU" else "Active on CPU (EG-A6) during NPU lease handoffs"
                                        state.reflexModelInstalled ->
                                            if (strings.isArabic) "مثبّت ضمن الذكاء الأساسي (${state.reflexModelFilename})" else "Installed with Core AI (${state.reflexModelFilename})"
                                        else ->
                                            if (strings.isArabic) "مشمول تلقائياً عند تنزيل حزمة الذكاء الأساسي" else "Included automatically when you download the Core AI pack"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            // Image Generation Preferences (relocated from Downloads so ModelsScreen stays strictly 3 clean packs!)
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            val ig = strings.imageGen
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.mingPromptEnhanceEnabled,
                                        role = Role.Switch,
                                        onValueChange = { vm.setMingPromptEnhanceEnabled(it) },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = ig.mingPromptEnhanceTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = ig.mingPromptEnhanceSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.mingPromptEnhanceEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.imageTransparentRgbaEnabled,
                                        role = Role.Switch,
                                        onValueChange = { vm.setImageTransparentRgbaEnabled(it) },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = ig.transparentRgbaTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = ig.transparentRgbaSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.imageTransparentRgbaEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.arabicTypographyHarmonizerEnabled,
                                        role = Role.Switch,
                                        onValueChange = { vm.setArabicTypographyHarmonizerEnabled(it) },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = ig.arabicTypographyToggleTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = ig.arabicTypographyToggleSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.arabicTypographyHarmonizerEnabled,
                                    onCheckedChange = null,
                                )
                            }

                            // v4.2 FLUX.2 Mobile Image Studio Engine Controls (Snapback, --facefix, --stream-2slot, --vae-tiled-bpb, --diff-diffusion)
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Text(
                                text = ig.flux2DevSectionTitle,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.flux2SnapbackLockEnabled,
                                        role = Role.Switch,
                                        onValueChange = { vm.setFlux2SnapbackLockEnabled(it) },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = ig.flux2SnapbackTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = ig.flux2SnapbackSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.flux2SnapbackLockEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.flux2FacefixEnabled,
                                        role = Role.Switch,
                                        onValueChange = { vm.setFlux2FacefixEnabled(it) },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = ig.flux2FacefixTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = ig.flux2FacefixSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.flux2FacefixEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.flux2Stream2SlotEnabled,
                                        role = Role.Switch,
                                        onValueChange = { vm.setFlux2Stream2SlotEnabled(it) },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = ig.flux2Stream2SlotTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = ig.flux2Stream2SlotSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.flux2Stream2SlotEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.flux2VaeTiledBpbEnabled,
                                        role = Role.Switch,
                                        onValueChange = { vm.setFlux2VaeTiledBpbEnabled(it) },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = ig.flux2VaeTiledBpbTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = ig.flux2VaeTiledBpbSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.flux2VaeTiledBpbEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            if (state.flux2VaeTiledBpbEnabled) {
                                Column(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = ig.flux2VaeTilePxLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        listOf(0, 256, 384, 512).forEach { tilePx ->
                                            val chipLabel = if (tilePx == 0) {
                                                if (strings.isArabic) "تلقائي" else "Auto"
                                            } else {
                                                isolateLtr("$tilePx px")
                                            }
                                            FilterChip(
                                                selected = state.flux2VaeTilePx == tilePx,
                                                onClick = { vm.setFlux2VaeTilePx(tilePx) },
                                                label = { Text(chipLabel, maxLines = 1, softWrap = false) },
                                            )
                                        }
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.flux2DiffDiffusionEnabled,
                                        role = Role.Switch,
                                        onValueChange = { vm.setFlux2DiffDiffusionEnabled(it) },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = ig.flux2DiffDiffusionTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = ig.flux2DiffDiffusionSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.flux2DiffDiffusionEnabled,
                                    onCheckedChange = null,
                                )
                            }

                            // v4.1 Live Arabic Auto-Tashkeel (TashkeelKitab-Harmony · Off / Internal ss01 / Full)
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = strings.devAutoTashkeelTitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = strings.devAutoTashkeelSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    AutoTashkeelMode.entries.forEach { mode ->
                                        FilterChip(
                                            selected = state.autoTashkeelMode == mode,
                                            onClick = {
                                                vm.setAutoTashkeelMode(mode)
                                                onToast(strings.autoTashkeelModeLabel(mode))
                                            },
                                            label = {
                                                Text(
                                                    text = strings.autoTashkeelModeLabel(mode),
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                            },
                                        )
                                    }
                                }
                                Text(
                                    text = strings.devAutoTashkeelPaletteTitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    TashkeelPaletteChoice.entries.forEach { paletteChoice ->
                                        FilterChip(
                                            selected = state.autoTashkeelPalette == paletteChoice,
                                            onClick = {
                                                vm.setAutoTashkeelPalette(paletteChoice)
                                                val surface = com.harmony.qwen4.arabic.TashkeelSurfaceTheme.fromDarkFlag(isDark)
                                                if (com.harmony.qwen4.arabic.TashkeelKitabEngine.isChoiceContrastGuarded(surface, paletteChoice)) {
                                                    onToast(strings.tashkeelContrastGuardedNotice)
                                                } else {
                                                    onToast(strings.autoTashkeelPaletteLabel(paletteChoice))
                                                }
                                            },
                                            label = {
                                                Text(
                                                    text = strings.autoTashkeelPaletteLabel(paletteChoice),
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                            },
                                        )
                                    }
                                }
                                val activeTashkeelSurface = com.harmony.qwen4.arabic.TashkeelSurfaceTheme.fromDarkFlag(isDark)
                                if (com.harmony.qwen4.arabic.TashkeelKitabEngine.isChoiceContrastGuarded(activeTashkeelSurface, state.autoTashkeelPalette)) {
                                    Text(
                                        text = strings.tashkeelContrastGuardedNotice,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                    )
                                }
                                Text(
                                    text = strings.autoTashkeelFontStatusLabel(
                                        ttfInstalled = state.tashkeelTtfInstalled,
                                        woff2Installed = state.tashkeelWoff2Installed,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (state.tashkeelTtfInstalled || state.tashkeelWoff2Installed) {
                                        MaterialTheme.colorScheme.secondary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                                if (state.tashkeelStatusMessage.isNotBlank()) {
                                    Text(
                                        text = state.tashkeelStatusMessage,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    OutlinedButton(
                                        onClick = {
                                            runCatching {
                                                devTashkeelFontPicker.launch(
                                                    arrayOf("font/ttf", "font/woff2", "application/octet-stream", "*/*"),
                                                )
                                            }.onFailure {
                                                onToast(if (strings.isArabic) "تعذّر فتح منتقي الملفات" else "Unable to open file picker")
                                            }
                                        },
                                        enabled = !state.tashkeelBusy,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(strings.devAutoTashkeelImportBtn)
                                    }
                                    if (state.tashkeelTtfInstalled || state.tashkeelWoff2Installed) {
                                        TextButton(
                                            onClick = {
                                                vm.removeInstalledTashkeelFonts { count ->
                                                    onToast(
                                                        if (strings.isArabic) {
                                                            "تمت إزالة $count ملف خط"
                                                        } else {
                                                            "Removed $count TashkeelKitab font file(s)"
                                                        },
                                                    )
                                                }
                                            },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        ) {
                                            Text(strings.devAutoTashkeelRemoveBtn)
                                        }
                                    }
                                }
                            }

                            // Context Memory Length (8K / 32K / 128K / 256K / 1M Native Lazy UFS Spill)
                            val compactContextLabel = ContextMeter.formatCompact(state.contextMaxTokens)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = strings.devContextMemoryTitle(compactContextLabel),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = strings.devContextMemorySubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    ContextPreset.entries.forEach { preset ->
                                        FilterChip(
                                            selected = state.contextMaxTokens == preset.tokens,
                                            onClick = {
                                                vm.setMaxContext(preset.tokens)
                                                onToast(strings.devContextSetToast(preset.shortLabel))
                                            },
                                            label = { Text(preset.shortLabel, maxLines = 1, softWrap = false) },
                                        )
                                    }
                                }
                                if (state.telemetry.running) {
                                    OutlinedButton(
                                        onClick = {
                                            onRequestNotifications()
                                            vm.applyMaxContextAndRestart(state.contextMaxTokens)
                                            onToast(strings.devContextRestartingToast(compactContextLabel))
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(strings.devContextApplyRestartBtn(compactContextLabel))
                                    }
                                }
                            }
                        }
                    }
                }

                // 2b. Engine Accelerators (Waves 12–15: Adaptive K, Spine Tree, Typing Pre-Warm, .q4state, Two-Pass, RSI, Top-K, GPU Share)
                if (showDevSection(DevOpsSectionId.ENGINE_ACCELERATORS) || showDevSection(DevOpsSectionId.V41_CONTROLS)) item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                text = strings.devEngineAcceleratorsTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )

                            // Adaptive Speculative Depth (Wave-14C-1 EMA K in {4,6,8})
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.draftAdaptiveEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setDraftAdaptiveEnabled(enabled)
                                            onToast(strings.devToggleStateToast(strings.devAdaptiveSpecTitle, enabled))
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strings.devAdaptiveSpecTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = if (state.telemetry.hasAdaptiveStats) {
                                            strings.devAdaptiveSpecStatsSubtitle(state.telemetry.formatAdaptiveCompact())
                                        } else {
                                            strings.devAdaptiveSpecSubtitle
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.draftAdaptiveEnabled,
                                    onCheckedChange = null,
                                )
                            }

                            // Spine-Tree Speculation (Wave-14C-2 Confidence-Adaptive 1-2 Fork K=8 Tree, +0 B DDR)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.draftTreeEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setDraftTreeEnabled(enabled)
                                            onToast(strings.devToggleStateToast(strings.devSpineTreeTitle, enabled))
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strings.devSpineTreeTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = if (state.telemetry.hasTreeStats) {
                                            strings.devSpineTreeStatsSubtitle(state.telemetry.formatTreeCompact())
                                        } else {
                                            strings.devSpineTreeSubtitle
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.draftTreeEnabled,
                                    onCheckedChange = null,
                                )
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            // Harmony v4.0.0 (V8) Engine Intelligence & Fastpath Controls
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = strings.devV8SectionTitle,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                )
                                Text(
                                    text = strings.devV8SectionSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.v8ReflexFastpathEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setV8ReflexFastpathEnabled(enabled)
                                            onToast(strings.devToggleStateToast(strings.devV8ReflexFastpathTitle, enabled))
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strings.devV8ReflexFastpathTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = strings.devV8ReflexFastpathSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.v8ReflexFastpathEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.v8AutoEffortEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setV8AutoEffortEnabled(enabled)
                                            onToast(strings.devToggleStateToast(strings.devV8AutoEffortTitle, enabled))
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strings.devV8AutoEffortTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = strings.devV8AutoEffortSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.v8AutoEffortEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.v8NoiseGateEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setV8NoiseGateEnabled(enabled)
                                            onToast(strings.devToggleStateToast(strings.devV8NoiseGateTitle, enabled))
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strings.devV8NoiseGateTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = strings.devV8NoiseGateSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.v8NoiseGateEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.v8NotesDbEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setV8NotesDbEnabled(enabled)
                                            onToast(strings.devToggleStateToast(strings.devV8NotesDbTitle, enabled))
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strings.devV8NotesDbTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = strings.devV8NotesDbSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.v8NotesDbEnabled,
                                    onCheckedChange = null,
                                )
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            // Harmony v4.1 Engine & NPU Controls (8 GB MoE Cache Mode, ACE Eq. 4 Skip, Voice Hexagon NPU Offload)
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = strings.devV41SectionTitle,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.semantics { heading() },
                                )
                                Text(
                                    text = strings.devV41SectionSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }

                            // 1) 8 GB MoE Cache Mode selector (Lossless / Balanced CECAR / Max Speed Primal-Dual LRU)
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = strings.devV41MoeCacheModeTitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = strings.devV41MoeCacheModeSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    MoeCacheMode.entries.forEach { mode ->
                                        FilterChip(
                                            selected = state.moeCacheMode == mode,
                                            onClick = {
                                                vm.setMoeCacheMode(mode)
                                                onToast(strings.moeCacheModeLabel(mode))
                                            },
                                            label = {
                                                Text(
                                                    text = strings.moeCacheModeLabel(mode),
                                                    maxLines = 2,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            },
                                        )
                                    }
                                }
                                Text(
                                    text = strings.moeCacheModeDetail(state.moeCacheMode),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }

                            // 2) ACE Cold-Miss Skip (Watch-Your-Norms Eq. 4) toggle — default OFF, verified q4ac_v7_gsp.bin gate
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .toggleable(
                                            value = state.aceColdMissSkipEnabled,
                                            role = Role.Switch,
                                            onValueChange = { enabled ->
                                                vm.setAceColdMissSkipEnabled(enabled)
                                                val stateTxt = if (strings.isArabic) {
                                                    if (enabled) "مفعّل" else "معطّل"
                                                } else {
                                                    if (enabled) "ON" else "OFF"
                                                }
                                                onToast("${strings.devV41AceSkipTitle}: $stateTxt")
                                            },
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = strings.devV41AceSkipTitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = strings.devV41AceSkipSubtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = state.aceColdMissSkipEnabled,
                                        onCheckedChange = null,
                                    )
                                }
                                Text(
                                    text = strings.aceGspStatusLabel(
                                        enabled = state.aceColdMissSkipEnabled,
                                        verified = state.aceGspVerified,
                                        reason = state.aceGspStatusReason,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = when {
                                        state.aceColdMissSkipEnabled && state.aceGspVerified -> MaterialTheme.colorScheme.secondary
                                        state.aceColdMissSkipEnabled && !state.aceGspVerified -> MaterialTheme.colorScheme.tertiary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                                if (!state.aceGspVerified) {
                                    OutlinedButton(
                                        onClick = {
                                            runCatching {
                                                devAceGspPicker.launch(arrayOf("application/octet-stream", "*/*"))
                                            }.onFailure {
                                                onToast(
                                                    if (strings.isArabic) "تعذّر فتح منتقي الملفات" else "Unable to open file picker",
                                                )
                                            }
                                        },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(strings.devV41AceImportBtn)
                                    }
                                }
                            }

                            // 3) Voice Hexagon NPU Offload (CDSP Hypervisor) toggle — default Auto / CPU Fallback + live status
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .toggleable(
                                            value = state.voiceHexagonNpuOffloadEnabled,
                                            role = Role.Switch,
                                            onValueChange = { enabled ->
                                                vm.setVoiceHexagonNpuOffloadEnabled(enabled)
                                                val stateTxt = if (strings.isArabic) {
                                                    if (enabled) "تلقائي / احتياطي المعالج" else "المعالج فقط"
                                                } else {
                                                    if (enabled) "Auto / CPU Fallback" else "CPU Only"
                                                }
                                                onToast("${strings.devV41VoiceNpuTitle}: $stateTxt")
                                            },
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = strings.devV41VoiceNpuTitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = strings.devV41VoiceNpuSubtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = state.voiceHexagonNpuOffloadEnabled,
                                        onCheckedChange = null,
                                    )
                                }
                                Surface(
                                    color = if (state.voiceNpuStatus == VoiceNpuStatus.HEXAGON_NPU_ACTIVE) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    shape = RoundedCornerShape(50),
                                ) {
                                    Text(
                                        text = strings.voiceNpuStatusLabel(state.voiceNpuStatus),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (state.voiceNpuStatus == VoiceNpuStatus.HEXAGON_NPU_ACTIVE) {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                        modifier = Modifier
                                            .padding(horizontal = 10.dp, vertical = 4.dp)
                                            .semantics { liveRegion = LiveRegionMode.Polite },
                                    )
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            // Harmony v4.2: HorizonKV v0.5.1 Staggered QSA Refresh + Ephemeral AES-256-GCM AEAD + [q4:perf] Strict Gate
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = if (strings.isArabic) {
                                        "سياسة تحديث HorizonKV v0.5.1 (متدرّج مع حارس انحراف cos≥0.55)"
                                    } else {
                                        "HorizonKV v0.5.1 Staggered Refresh (cos>=0.55 drift-guarded)"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = if (strings.isArabic) {
                                        "الافتراضي R=8؛ خيار R=16 المحروس يقلّص ذروة القراءة المتزامنة إلى طبقة واحدة مع الحفاظ على دقة الاسترجاع."
                                    } else {
                                        "Default R=8; opt-in drift-guarded R=16 cuts peak concurrent QSA refreshes to 1/10 layers (-14.7% IOPS)."
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(
                                        HorizonKvRefreshMode.CONSERVATIVE_R8 to (if (strings.isArabic) "R=8 (افتراضي)" else "R=8 (Default)"),
                                        HorizonKvRefreshMode.STAGGERED_R16_DRIFT_GUARDED to (if (strings.isArabic) "R=16 (حارس cos≥0.55)" else "R=16 (cos>=0.55)"),
                                        HorizonKvRefreshMode.STRICT_R1 to (if (strings.isArabic) "R=1 (صارم)" else "R=1 (Strict)"),
                                    ).forEach { (mode, label) ->
                                        FilterChip(
                                            selected = state.horizonKvRefreshMode == mode,
                                            onClick = {
                                                vm.setHorizonKvRefreshMode(mode)
                                                onToast(
                                                    if (strings.isArabic) {
                                                        "سياسة \u2066HorizonKV\u2069: $label"
                                                    } else {
                                                        "HorizonKV: $label"
                                                    },
                                                )
                                            },
                                            label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                            modifier = Modifier.heightIn(min = 48.dp),
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .toggleable(
                                            value = state.kvAeadEncryptionEnabled,
                                            role = Role.Switch,
                                            onValueChange = { enabled ->
                                                vm.setKvAeadEncryptionEnabled(enabled)
                                                onToast(
                                                    if (strings.isArabic) {
                                                        "تشفير KV AEAD (AES-256-GCM): ${if (enabled) "مفعّل" else "معطّل"}"
                                                    } else {
                                                        "Ephemeral KV AEAD (AES-256-GCM): ${if (enabled) "ON" else "OFF"}"
                                                    },
                                                )
                                            },
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = if (strings.isArabic) {
                                                "تشفير KV المؤقت (AES-256-GCM) وتمزيق صفري (0 ms)"
                                            } else {
                                                "Ephemeral KV AEAD (AES-256-GCM) & 0 ms Crypto-Shred"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = if (strings.isArabic) {
                                                "يمسح مفاتيح الجلسة فوراً عند الخروج من المحادثة المؤقتة أو مسح المحادثات."
                                            } else {
                                                "Instant key erasure on Incognito exit and Clear All Chats (zero disk persistence)."
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = state.kvAeadEncryptionEnabled,
                                        onCheckedChange = null,
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .toggleable(
                                            value = state.strictFastPathEnabled,
                                            role = Role.Switch,
                                            onValueChange = { enabled ->
                                                vm.setStrictFastPathEnabled(enabled)
                                                onToast(
                                                    if (strings.isArabic) {
                                                        "بوابة المسار السريع الصارمة: ${if (enabled) "مفعّلة" else "معطّلة"} (\u2066HARMONY_STRICT_FASTPATH=${if (enabled) 1 else 0}\u2069)"
                                                    } else {
                                                        "HARMONY_STRICT_FASTPATH=${if (enabled) 1 else 0}"
                                                    },
                                                )
                                            },
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = if (strings.isArabic) {
                                                "بوابة المسار السريع الصارمة ([q4:perf] Strict)"
                                            } else {
                                                "Strict [q4:perf] Fast-Path Gate"
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = if (strings.isArabic) {
                                                "يرصد أي تراجع غير متوقع إلى المسار القياسي (HARMONY_STRICT_FASTPATH=1)."
                                            } else {
                                                "Flags unexpected scalar/DMA fallback in :engine telemetry (HARMONY_STRICT_FASTPATH=1)."
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = state.strictFastPathEnabled,
                                        onCheckedChange = null,
                                    )
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            // RAM-Only Typing Pre-Warm (Wave-15B POST /api/prewarm, 0 B flash wear)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.typingPrewarmEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setTypingPrewarmEnabled(enabled)
                                            onToast(strings.devToggleStateToast(strings.devTypingPrewarmTitle, enabled))
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strings.devTypingPrewarmTitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = strings.devTypingPrewarmSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.typingPrewarmEnabled,
                                    onCheckedChange = null,
                                )
                            }

                            // Instant Session Resume (.q4state v2 Opt-In SSD Prefix Cache + Clear Session Cache)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .toggleable(
                                            value = state.stateCacheEnabled,
                                            role = Role.Switch,
                                            onValueChange = { enabled ->
                                                vm.setStateCacheEnabled(enabled)
                                                onToast(strings.devToggleStateToast(strings.devStateCacheTitle, enabled))
                                            },
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = strings.devStateCacheTitle,
                                            style = MaterialTheme.typography.bodySmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = strings.devStateCacheSubtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Switch(
                                        checked = state.stateCacheEnabled,
                                        onCheckedChange = null,
                                    )
                                }
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = if (totalSessionFiles > 0) {
                                            strings.devSessionCacheSummary(
                                                totalFiles = totalSessionFiles,
                                                stateCount = state.stateCacheSummary.fileCount,
                                                prefixCount = state.prefixCacheSummary.fileCount,
                                                totalMb = totalSessionMb,
                                            )
                                        } else {
                                            strings.devSessionCacheEmpty
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier
                                            .weight(1f, fill = false)
                                            .align(Alignment.CenterVertically),
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            vm.clearSessionCache()
                                            onToast(strings.devClearingSessionCacheToast)
                                        },
                                        enabled = totalSessionFiles > 0,
                                    ) {
                                        Text(strings.clearLabel)
                                    }
                                }
                            }

                            // Two-Pass Ultra Prefill (Wave-13B Solo-NPU, bound to live HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER)
                            val kSuper = HarmonyPreferences.DEFAULT_TWO_PASS_K_SUPER
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.twoPassPrefillEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setTwoPassPrefillEnabled(enabled)
                                            onToast(strings.devTwoPassToast(kSuper, enabled))
                                        },
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = strings.devTwoPassTitle(kSuper),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = strings.devTwoPassSubtitle(kSuper),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.twoPassPrefillEnabled,
                                    onCheckedChange = null,
                                )
                            }

                            // Verifiable RSI Mode
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = strings.devRsiModeTitle(state.rsiPreset.shortLabel),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = state.rsiPreset.menuSubtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    RsiPreset.entries.forEach { preset ->
                                        FilterChip(
                                            selected = state.rsiPreset == preset,
                                            onClick = {
                                                vm.setRsiPreset(preset)
                                                onToast(strings.devRsiModeTitle(preset.shortLabel))
                                            },
                                            label = { Text(preset.shortLabel, maxLines = 1, softWrap = false) },
                                        )
                                    }
                                }
                            }

                            // Prefix Cache RAM LRU
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = strings.devPrefixCacheLruTitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                val ramSlotChoices = listOf(
                                    HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO to strings.devPrefixAutoLabel,
                                    0 to strings.devPrefixDiskOnlyLabel,
                                    1 to strings.devPrefix1SlotLabel,
                                    2 to strings.devPrefix2SlotsLabel,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    ramSlotChoices.forEach { (slotsVal, label) ->
                                        FilterChip(
                                            selected = state.prefixCacheRamSlots == slotsVal,
                                            onClick = {
                                                vm.setPrefixCacheRamSlots(slotsVal)
                                                onToast("${strings.devPrefixCacheLruTitle}: $label")
                                            },
                                            label = {
                                            Text(
                                                label,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        },
                                        )
                                    }
                                }
                            }

                            // MoE Active Experts (Top-K)
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = strings.devMoeTopKTitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = if (top16Allowed) {
                                        strings.devMoeTopK16Unlocked
                                    } else {
                                        strings.devMoeTopK16Locked
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    FilterChip(
                                        selected = state.moeTopK == HarmonyPreferences.DEFAULT_MOE_TOP_K,
                                        onClick = {
                                            vm.setMoeTopK(HarmonyPreferences.DEFAULT_MOE_TOP_K)
                                            onToast(strings.devMoeTop8Toast)
                                        },
                                        label = { Text(strings.devMoeTop8Chip, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    )
                                    FilterChip(
                                        selected = state.moeTopK == HarmonyPreferences.HIGH_REASONING_MOE_TOP_K && top16Allowed,
                                        enabled = top16Allowed,
                                        onClick = {
                                            vm.setMoeTopK(HarmonyPreferences.HIGH_REASONING_MOE_TOP_K)
                                            onToast(strings.devMoeTop16Toast)
                                        },
                                        label = { Text(strings.devMoeTop16Chip, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    )
                                }
                            }

                            // Vulkan 1.4 Prefill GPU Share
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                val effectiveGpuShare = if (state.twoPassPrefillEnabled) 0 else state.prefillGpuShare
                                Text(
                                    text = strings.devVulkanGpuShareTitle(state.twoPassPrefillEnabled, state.prefillGpuShare),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    HarmonyPreferences.PREFILL_GPU_SHARE_PRESETS.forEach { pct ->
                                        val chipText = if (pct == 0) {
                                            if (strings.isArabic) "\u20660% (NPU)\u2069" else "0% (NPU)"
                                        } else {
                                            isolateLtr("$pct%")
                                        }
                                        FilterChip(
                                            selected = effectiveGpuShare == pct,
                                            enabled = !state.twoPassPrefillEnabled || pct == 0,
                                            onClick = {
                                                vm.setPrefillGpuShare(pct)
                                                onToast(strings.devVulkanGpuShareTitle(false, pct))
                                            },
                                            label = { Text(chipText, maxLines = 1, softWrap = false) },
                                        )
                                    }
                                }
                            }

                            val (realLocalEngineRunning, _) = resolveLocalApiCardStatus(state.endpointMode, state.telemetry, isArabic = strings.isArabic)
                            if (realLocalEngineRunning && !state.telemetry.attachedExternal) {
                                OutlinedButton(
                                    onClick = {
                                        onRequestNotifications()
                                        vm.applyEngineSettingsAndRestart()
                                        onToast(strings.devRestartingEngineToast)
                                    },
                                ) {
                                    Text(strings.devApplyEngineRestartBtn)
                                }
                            }
                        }
                    }
                }

                // 2c. Local OpenAI API (:engine) & Backend Mode
                if (showDevSection(DevOpsSectionId.LOCAL_API_HERMES_NETWORK)) item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = strings.devLocalApiSectionTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = isolateLtr("http://127.0.0.1:${state.port}/v1"),
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            val (localApiRunning, localApiStatusLabel) = remember(state.endpointMode, state.telemetry, strings.isArabic) {
                                resolveLocalApiCardStatus(state.endpointMode, state.telemetry, isArabic = strings.isArabic)
                            }
                            Text(
                                text = localApiStatusLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Button(
                                    onClick = {
                                        if (localApiRunning) {
                                            vm.stopEngine()
                                        } else {
                                            onRequestNotifications()
                                            vm.startEngine()
                                        }
                                    },
                                ) {
                                    Icon(
                                        if (localApiRunning) Icons.Default.Stop else Icons.Default.PlayArrow,
                                        contentDescription = null,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (localApiRunning) strings.devLocalApiStopBtn else strings.devLocalApiStartBtn)
                                }
                                OutlinedButton(
                                    onClick = { copyWithToast(strings.devLocalApiCopyUrlBtn, "http://127.0.0.1:${state.port}/v1") },
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text(strings.devLocalApiCopyUrlBtn)
                                }
                                OutlinedButton(
                                    onClick = {
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            runCatching {
                                                val sbm = context.getSystemService(StatusBarManager::class.java)
                                                sbm?.requestAddTileService(
                                                    ComponentName(context, HarmonyApiTileService::class.java),
                                                    context.getString(R.string.tile_api_label),
                                                    AndroidIcon.createWithResource(context, R.drawable.ic_tile_harmony),
                                                    context.mainExecutor,
                                                ) { res ->
                                                    val msg = when (res) {
                                                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ->
                                                            if (strings.isArabic) "تم تثبيت اختصار واجهة هارموني في الإعدادات السريعة!" else "Pinned \"Harmony API\" to Quick Settings!"
                                                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                                            if (strings.isArabic) "اختصار واجهة هارموني مثبّت بالفعل في الإعدادات السريعة." else "\"Harmony API\" tile is already in Quick Settings."
                                                        else -> if (strings.isArabic) "تم إلغاء تثبيت الاختصار." else "Tile pin dismissed."
                                                    }
                                                    onToast(msg)
                                                }
                                            }.onFailure {
                                                onToast(if (strings.isArabic) "افتح لوحة تعديل الإعدادات السريعة لإضافة اختصار هارموني." else "Open Quick Settings edit panel to add \"Harmony API\".")
                                            }
                                        } else {
                                            onToast(if (strings.isArabic) "اسحب الإعدادات السريعة ← تعديل لتثبيت اختصار هارموني." else "Swipe down Quick Settings -> Edit to pin \"Harmony API\".")
                                        }
                                    },
                                ) {
                                    Icon(Icons.Default.DashboardCustomize, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text(strings.devLocalApiPinTileBtn)
                                }
                            }

                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                            Text(
                                text = strings.devChatBackendModeTitle,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                EndpointMode.entries.forEach { m ->
                                    val chipLabel = if (m == EndpointMode.DEMO_REPLAY) strings.devBackendDemoLabel else m.label
                                    FilterChip(
                                        selected = state.endpointMode == m,
                                        onClick = { vm.setEndpointMode(m) },
                                        label = { Text(chipLabel, maxLines = 1, softWrap = false) },
                                    )
                                }
                            }
                            if (state.endpointMode == EndpointMode.CUSTOM_URL) {
                                OutlinedTextField(
                                    value = customUrlInput,
                                    onValueChange = { customUrlInput = it },
                                    label = { Text(strings.devCustomUrlFieldLabel) },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                IncognitoKeyboardScope(enabled = true) {
                                    OutlinedTextField(
                                        value = customKeyInput,
                                        onValueChange = { customKeyInput = it },
                                        label = { Text(strings.devCustomKeyFieldLabel) },
                                        visualTransformation = PasswordVisualTransformation(),
                                        keyboardOptions = ChatComposerImePolicy.buildSecretFieldKeyboardOptions(),
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                val urlErr = EndpointConfig.validateCustomUrl(customUrlInput)
                                if (urlErr != null && customUrlInput.isNotBlank()) {
                                    Text(urlErr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                }
                                Button(
                                    enabled = urlErr == null && customUrlInput.isNotBlank(),
                                    onClick = {
                                        val err = EndpointConfig.validateCustomUrl(customUrlInput)
                                        if (err != null) {
                                            onToast(err)
                                        } else {
                                            vm.setCustomEndpoint(customUrlInput, customKeyInput)
                                            onToast(strings.devSavedCustomEndpointToast)
                                        }
                                    },
                                ) {
                                    Text(strings.devSaveCustomEndpointBtn)
                                }
                            }
                        }
                    }
                }

                // 2d. Hermes APK & Termux Python Snippets (live Bearer key masked by default; opt-in reveal toggle)
                if (showDevSection(DevOpsSectionId.LOCAL_API_HERMES_NETWORK)) item {
                    val rawHermesSnippet = remember(state.port, state.apiKey, state.telemetry.modelProfile) {
                        vm.buildHermesConfigSnippet()
                    }
                    val rawPythonSnippet = remember(state.port, state.apiKey, state.reasoningEffort, state.telemetry.modelProfile) {
                        vm.buildTermuxPythonSnippet()
                    }
                    val safeHermesSnippet = remember(rawHermesSnippet, state.apiKey, revealDevApiKeyInSnippets) {
                        sanitizeDevSnippetForDisplay(rawHermesSnippet, state.apiKey, revealDevApiKeyInSnippets)
                    }
                    val safePythonSnippet = remember(rawPythonSnippet, state.apiKey, revealDevApiKeyInSnippets) {
                        sanitizeDevSnippetForDisplay(rawPythonSnippet, state.apiKey, revealDevApiKeyInSnippets)
                    }
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = strings.devHermesSdkTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            if (state.apiKey.isNotBlank()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .toggleable(
                                            value = revealDevApiKeyInSnippets,
                                            role = Role.Switch,
                                            onValueChange = { revealDevApiKeyInSnippets = it },
                                        ),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = if (strings.isArabic) {
                                            "تضمين مفتاح API الفعلي في المقتطفات"
                                        } else {
                                            "Include live API key in snippets"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Switch(
                                        checked = revealDevApiKeyInSnippets,
                                        onCheckedChange = null,
                                    )
                                }
                            }
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        text = safeHermesSnippet,
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 11.sp,
                                        style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                                        modifier = Modifier
                                            .horizontalScroll(rememberScrollState())
                                            .padding(10.dp),
                                    )
                                }
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(onClick = { copyWithToast(strings.devCopyHermesBtn, safeHermesSnippet) }) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(strings.devCopyHermesBtn)
                                }
                                OutlinedButton(onClick = { copyWithToast(strings.devCopyPythonBtn, safePythonSnippet) }) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(strings.devCopyPythonBtn)
                                }
                            }
                        }
                    }
                }

                // 2e. API Security, Port & LAN Binding
                if (showDevSection(DevOpsSectionId.LOCAL_API_HERMES_NETWORK)) item {
                    val portNum = portInput.toIntOrNull()
                    val portInvalid = portInput.isNotBlank() && (portNum == null || portNum !in 1024..65535)
                    val localApiCfg = remember(
                        state.localApiServerEnabled,
                        state.lanEnabled,
                        state.port,
                        state.apiKey,
                        state.localLanIpv4,
                        state.telemetry.modelProfile,
                    ) {
                        LocalApiServerConfig(
                            enabled = state.localApiServerEnabled,
                            lanAccessEnabled = state.lanEnabled,
                            port = state.port,
                            bearerToken = state.apiKey,
                            lanIpv4 = state.localLanIpv4,
                            modelId = state.telemetry.modelProfile,
                        )
                    }
                    val curlExample = remember(localApiCfg, revealDevApiKeyInSnippets) {
                        LocalApiServerConfig.buildCurlExample(
                            config = localApiCfg,
                            includeLiveToken = revealDevApiKeyInSnippets,
                        )
                    }
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = strings.devApiNetworkSectionTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.localApiServerEnabled,
                                        role = Role.Switch,
                                        onValueChange = { enabled ->
                                            vm.setLocalApiServerEnabled(enabled)
                                            onToast(strings.devLocalApiToggledToast(enabled, state.port))
                                        },
                                    ),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(strings.devEnableLocalApiTitle, style = MaterialTheme.typography.bodySmall)
                                    Text(
                                        strings.devEnableLocalApiSubtitle(state.port),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.localApiServerEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            OutlinedTextField(
                                value = portInput,
                                onValueChange = {
                                    val digits = it.filter { ch -> ch.isDigit() }.take(5)
                                    portInput = digits
                                    val parsed = digits.toIntOrNull()
                                    if (parsed != null && parsed in 1024..65535) {
                                        vm.setPort(digits)
                                    }
                                },
                                label = { Text(strings.devPortLabel) },
                                isError = portInvalid,
                                singleLine = true,
                                modifier = Modifier.widthIn(min = 120.dp, max = 200.dp),
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.lanEnabled,
                                        role = Role.Switch,
                                        onValueChange = { vm.setLanEnabled(it) },
                                    ),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(strings.devLanAccessTitle, style = MaterialTheme.typography.bodySmall)
                                    Text(
                                        strings.devLanAccessSubtitle,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = state.lanEnabled,
                                    onCheckedChange = null,
                                )
                            }
                            if (state.lanEnabled) {
                                val lanEndpointText = if (state.localLanIpv4.isNotBlank()) {
                                    isolateLtr("http://${state.localLanIpv4}:${state.port}/v1")
                                } else {
                                    strings.devLanWifiUnavailable
                                }
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                                    shape = RoundedCornerShape(10.dp),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = strings.devLanActiveWarning,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                        )
                                        Text(
                                            text = "${strings.devLanEndpointPrefix} $lanEndpointText",
                                            fontFamily = FontFamily.Monospace,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer,
                                        )
                                    }
                                }
                            }
                            if (portInvalid) {
                                Text(
                                    text = strings.devInvalidPortError,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            Text(
                                text = if (state.apiKey.isBlank()) {
                                    strings.devBearerKeyDisabled
                                } else {
                                    strings.devBearerKeyMasked(state.apiKey.take(12))
                                },
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(onClick = {
                                    vm.regenerateApiKey()
                                    onToast(strings.devRotateKeyToast)
                                }) {
                                    Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(strings.devRotateKeyBtn)
                                }
                                if (state.apiKey.isNotBlank()) {
                                    OutlinedButton(onClick = { copyWithToast(strings.devCopyKeyBtn, state.apiKey) }) {
                                        Text(strings.devCopyKeyBtn)
                                    }
                                    if (!state.lanEnabled && !state.localApiServerEnabled) {
                                        OutlinedButton(onClick = { vm.clearApiKey() }) {
                                            Text(strings.clearLabel)
                                        }
                                    }
                                }
                                OutlinedButton(
                                    onClick = { copyWithToast(strings.devCopyCurlBtn, curlExample) },
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(strings.devCopyCurlBtn)
                                }
                            }
                            if (state.localApiServerEnabled || state.lanEnabled) {
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceVariant,
                                        shape = RoundedCornerShape(10.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = curlExample,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                                            modifier = Modifier
                                                .horizontalScroll(rememberScrollState())
                                                .padding(10.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 2f. Hardware Diagnostics, Background Survival & Provenance
                if (showDevSection(DevOpsSectionId.DIAGNOSTICS)) item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 24.dp),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = strings.devDiagnosticsSectionTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = strings.localizeSocBadgeLabel(state.socProfile),
                                style = MaterialTheme.typography.labelMedium,
                                color = socTierColor(state.socProfile.tier, isDark = isDark),
                            )
                            Text(
                                text = strings.localizeDiagnosticsVersionLine(
                                    versionName = BuildConfig.VERSION_NAME,
                                    flavorLabel = BuildConfig.FLAVOR_LABEL,
                                    pageSize = state.deviceProbe.pageSize,
                                    hasCdsprpc = state.deviceProbe.hasCdsprpc,
                                    hasI8mm = state.deviceProbe.hasI8mm,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = strings.devDiagnosticsCapabilitiesHeader(
                                            formatEngineFamilyDiagnostic(state.engineCapabilities.engineFamily),
                                        ),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = strings.localizeDiagnosticsSourceLine(state.engineCapabilities.modelSourceStatus),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                    Text(
                                        text = strings.localizeDiagnosticsKernelLine(
                                            formatKernelDiagnosticStatus(state.engineCapabilities.fitqKernelStatus, state.deviceProbe.hasI8mm),
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = strings.localizeDiagnosticsDflash2Line(state.engineCapabilities.dflash2Status),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = strings.localizeDiagnosticsSwiftOverlayLine(state.engineCapabilities.swiftOverlayStatus),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = strings.localizeDiagnosticsQ4pcLine(state.engineCapabilities.q4pcRamLruStatus),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (state.telemetry.hasAdaptiveStats) {
                                        Text(
                                            text = if (strings.isArabic) {
                                                "المسرّع التكيّفي: ${isolateLtr(state.telemetry.formatAdaptiveDiagnostics())}"
                                            } else {
                                                "Adaptive Spec: ${state.telemetry.formatAdaptiveDiagnostics()}"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.secondary,
                                        )
                                    }
                                    if (state.telemetry.hasTreeStats) {
                                        Text(
                                            text = if (strings.isArabic) {
                                                "شجرة التوقع: ${isolateLtr(state.telemetry.formatTreeDiagnostics())}"
                                            } else {
                                                "Spine Tree: ${state.telemetry.formatTreeDiagnostics()}"
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.secondary,
                                        )
                                    }
                                    Text(
                                        text = "${strings.devDiagnosticsMoeCacheLabel}: ${strings.moeCacheModeLabel(state.moeCacheMode)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "${strings.devDiagnosticsAceSkipLabel}: ${
                                            strings.aceGspStatusLabel(
                                                enabled = state.aceColdMissSkipEnabled,
                                                verified = state.aceGspVerified,
                                                reason = state.aceGspStatusReason,
                                            )
                                        }",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "${strings.devDiagnosticsVoiceNpuLabel}: ${strings.voiceNpuStatusLabel(state.voiceNpuStatus)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "${strings.devDiagnosticsFlashAdapterLabel}: ${
                                            state.telemetry.flashAdapterKv.formatUiSummary(
                                                contextMaxTokens = state.contextMaxTokens,
                                                isArabic = strings.isArabic,
                                            )
                                        }",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                    Text(
                                        text = "${if (strings.isArabic) "HorizonKV و AEAD" else "HorizonKV & AEAD"}: ${
                                            state.kvAeadTelemetry.formatUiSummary(
                                                refreshMode = state.horizonKvRefreshMode,
                                                isArabic = strings.isArabic,
                                            )
                                        }",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = "${if (strings.isArabic) "مسار [q4:perf]" else "[q4:perf] Fast-Path"}: ${
                                            state.telemetry.q4Perf.formatUiSummary(isArabic = strings.isArabic)
                                        }",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (state.telemetry.q4Perf.hasUnexpectedSlowPath) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.secondary
                                        },
                                    )
                                    state.runtimeCompliance?.let { comp ->
                                        Text(
                                            text = comp.formatUiSummary(isArabic = strings.isArabic),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (comp.overallPass) {
                                                MaterialTheme.colorScheme.secondary
                                            } else {
                                                MaterialTheme.colorScheme.error
                                            },
                                        )
                                    }
                                }
                            }
                            state.fastRpcProbe?.let { p ->
                                Text(
                                    text = p.humanDiagnosis,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (p.ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                )
                            }
                            Text(
                                text = strings.localizeRamThermalSiliconLine(
                                    ramTierLabel = DiagnosticsReportBuilder.formatRamTierLabel(DeviceMemoryTierPolicy.classifyRamTier(state.memTotalMb)),
                                    thermalLabel = DiagnosticsReportBuilder.formatThermalStatus(state.currentThermalStatus),
                                    siliconSummary = DiagnosticsReportBuilder.formatSiliconSanitySummary(state.siliconSanityResult),
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (state.siliconSanityResult?.passed == false) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { vm.runSiliconSanityCheck(manual = true) },
                                    enabled = !state.siliconSanityRunning && state.telemetry.running,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(
                                        if (state.siliconSanityRunning) {
                                            strings.devDiagnosticsCheckingSiliconBtn
                                        } else {
                                            strings.devDiagnosticsRunSiliconBtn
                                        },
                                    )
                                }
                                OutlinedButton(
                                    onClick = { vm.runFastRpcSelfTest() },
                                    enabled = !state.isProbingNpu,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(
                                        if (state.isProbingNpu) {
                                            strings.devDiagnosticsProbingNpuBtn
                                        } else {
                                            strings.devDiagnosticsRunNpuProbeBtn
                                        },
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        vm.refreshRuntimeComplianceCheck()
                                        onToast(
                                            if (strings.isArabic) {
                                                "تم تحديث فحص \u206616KB\u2069 والأذونات"
                                            } else {
                                                "Refreshed 16KB & permissions check"
                                            },
                                        )
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(if (strings.isArabic) "فحص \u206616KB\u2069" else "16KB Check")
                                }
                                OutlinedButton(
                                    onClick = {
                                        vm.triggerManualKvCryptoShred()
                                        onToast(
                                            if (strings.isArabic) {
                                                "تم التمزيق الصفري لمفاتيح \u2066KV (0 ms)\u2069"
                                            } else {
                                                "KV AEAD ephemeral key shredded (0 ms)"
                                            },
                                        )
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(if (strings.isArabic) "تمزيق \u2066KV (0 ms)\u2069" else "Shred KV Key")
                                }
                                OutlinedButton(
                                    onClick = { copyWithToast(strings.devDiagnosticsCopyBtn, vm.buildPiiFreeDiagnostics()) },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Icon(Icons.Default.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(strings.devDiagnosticsCopyBtn)
                                }
                                OutlinedButton(
                                    onClick = {
                                        runCatching {
                                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                                data = Uri.fromParts("package", context.packageName, null)
                                            }
                                            context.startActivity(intent)
                                        }
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(strings.devDiagnosticsBatterySettingsBtn)
                                }
                            }
                            Text(
                                text = strings.localizeOemBatteryGuide(
                                    oemName = state.oemGuide.oemName,
                                    stepsEn = state.oemGuide.steps,
                                    unrestricted = state.ignoringBatteryOpt,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = strings.localizeRepoLinksBlock(
                                    appUrl = ModelCatalog.ANDROID_REPO_URL,
                                    engineUrl = ModelCatalog.GITHUB_REPO_URL,
                                    hfRepoId = ModelCatalog.HF_REPO_ID,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
        }
    }

    if (showWebConsentDialog) {
        val (title, body, confirm, cancel) = strings.consentCopy(FeatureConsentType.WEB_RESEARCH)
        AlertDialog(
            onDismissRequest = { showWebConsentDialog = false },
            title = { Text(title) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(body)
                }
            },
            dismissButton = {
                TextButton(onClick = { showWebConsentDialog = false }) {
                    Text(cancel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showWebConsentDialog = false
                        vm.acceptFeatureConsent(FeatureConsentType.WEB_RESEARCH)
                    },
                ) {
                    Text(confirm)
                }
            },
        )
    }

    if (showConfirmDeleteAllDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmDeleteAllDialog = false },
            title = { Text(strings.clearAllDialogTitle) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(strings.clearAllDialogBody)
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDeleteAllDialog = false }) {
                    Text(strings.cancelLabel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirmDeleteAllDialog = false
                        vm.clearAllLocalChatsAndMedia()
                        onToast(strings.clearAllDataBtn)
                    },
                ) {
                    Text(strings.deleteAllConfirm, color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }

    if (showAddMemoryDialog || editingMemory != null) {
        val target = editingMemory
        AddEditMemoryDialog(
            initialCategory = target?.category ?: MemoryCategory.RULE,
            initialContent = target?.content.orEmpty(),
            initialPinned = target?.pinned ?: true,
            isEdit = target != null,
            onDismiss = {
                showAddMemoryDialog = false
                editingMemoryId = null
            },
            onSave = { cat, content, pinned ->
                if (target != null) {
                    vm.editManualMemory(target.id, cat, content, pinned)
                } else {
                    vm.addManualMemory(cat, content, pinned)
                }
                showAddMemoryDialog = false
                editingMemoryId = null
            },
        )
    }

    if (showConfirmClearMemoriesDialog) {
        AlertDialog(
            onDismissRequest = { showConfirmClearMemoriesDialog = false },
            title = { Text(strings.memoryClearAllTitle) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(strings.memoryClearAllBody)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showConfirmClearMemoriesDialog = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(strings.cancelLabel)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirmClearMemoriesDialog = false
                        vm.clearAllMemoriesOnly()
                        onToast(strings.memoryClearAllBtn)
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(strings.deleteAllConfirm, color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddEditMemoryDialog(
    initialCategory: MemoryCategory,
    initialContent: String,
    initialPinned: Boolean,
    isEdit: Boolean,
    onDismiss: () -> Unit,
    onSave: (MemoryCategory, String, Boolean) -> Unit,
) {
    val strings = LocalAppStrings.current
    var categoryWire by rememberSaveable(initialCategory.wire) { mutableStateOf(initialCategory.wire) }
    var content by rememberSaveable(initialContent) { mutableStateOf(initialContent) }
    var pinned by rememberSaveable(initialPinned) { mutableStateOf(initialPinned) }
    val category = MemoryCategory.entries.firstOrNull { it.wire == categoryWire } ?: MemoryCategory.RULE

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isEdit) strings.memoryEditDialogTitle else strings.memoryAddDialogTitle) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    MemoryCategory.entries.forEach { cat ->
                        FilterChip(
                            selected = category == cat,
                            onClick = { categoryWire = cat.wire },
                            label = { Text(strings.localizeMemoryCategory(cat), maxLines = 1, softWrap = false) },
                        )
                    }
                }
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it.take(240) },
                    placeholder = { Text(sanitizeMemoryPlaceholder(strings.memoryContentPlaceholder), fontSize = 13.sp) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = pinned,
                            role = Role.Switch,
                            onValueChange = { pinned = it },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = strings.memoryPinRuleLabel,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = pinned, onCheckedChange = null)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(strings.cancelLabel)
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(category, content.trim(), pinned) },
                enabled = content.trim().length >= 3,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(strings.saveLabel)
            }
        },
    )
}

internal fun resolveLocalApiCardStatus(
    endpointMode: EndpointMode,
    telemetry: EngineTelemetry,
    isArabic: Boolean = false,
): Pair<Boolean, String> {
    val isPreview = isApiHubPreviewDemo(endpointMode, telemetry)
    val hasLocalBackend = telemetry.backend.isNotBlank() &&
        !telemetry.backend.equals("stopped", ignoreCase = true) &&
        !telemetry.backend.contains("demo", ignoreCase = true) &&
        !telemetry.backend.contains("remote", ignoreCase = true)
    val isRealLocalRunning = telemetry.running &&
        !isPreview &&
        hasLocalBackend &&
        (endpointMode == EndpointMode.LOCAL_NPU || telemetry.dspAvailable || telemetry.attachedExternal)
    if (isRealLocalRunning) {
        if (isArabic) {
            val attachedAr = if (telemetry.attachedExternal) " (متصل خارجياً)" else ""
            return true to "يعمل · ${isolateLtr(telemetry.backend)} · ${isolateLtr(telemetry.modelProfile.ifBlank { "loaded" })}$attachedAr"
        }
        val attached = if (telemetry.attachedExternal) " (attached)" else ""
        return true to "RUNNING • ${telemetry.backend} • ${telemetry.modelProfile.ifBlank { "loaded" }}$attached"
    }
    val label = if (isArabic) {
        when {
            endpointMode == EndpointMode.CUSTOM_URL ->
                "خادم \u2066HTTPS\u2069 مخصص (الخادم المحلي متوقف)"
            endpointMode == EndpointMode.DEMO_REPLAY || isPreview ->
                "معاينة تفاعلية (الخادم المحلي متوقف)"
            else ->
                "متوقف · ثبّت اختصار واجهة هارموني في الإعدادات السريعة للتشغيل بنقرة واحدة."
        }
    } else {
        when {
            endpointMode == EndpointMode.CUSTOM_URL ->
                "Custom HTTPS (Local Server Stopped)"
            endpointMode == EndpointMode.DEMO_REPLAY || isPreview ->
                "Preview Demo (Local Server Stopped)"
            else ->
                "STOPPED • Pin the Harmony API Quick Settings tile for 1-tap launch."
        }
    }
    return false to label
}

internal fun sanitizeMemoryPlaceholder(raw: String): String =
    raw.replace(" (\u20C1)", "").replace("(\u20C1)", "").replace("\u20C1", "SAR")

internal fun formatKernelDiagnosticStatus(rawStatus: String, hasI8mm: Boolean): String {
    if (!hasI8mm && rawStatus.contains("i8mm", ignoreCase = true) && rawStatus.contains("CPU Fallback", ignoreCase = true)) {
        return "ARM64 NEON CPU Fallback (no i8mm)"
    }
    return rawStatus
}

internal fun sanitizeDevSnippetForDisplay(
    rawSnippet: String,
    liveApiKey: String,
    revealLiveKey: Boolean,
): String {
    if (revealLiveKey || liveApiKey.isBlank()) return rawSnippet
    return rawSnippet.replace(liveApiKey, LocalApiSnippetBuilder.SAFE_API_KEY_PLACEHOLDER)
}

internal fun formatEngineFamilyDiagnostic(
    raw: String,
    versionName: String = BuildConfig.VERSION_NAME,
): String =
    if (raw.contains("arm30a-ready", ignoreCase = true)) {
        val cleanVersion = versionName.trim().removePrefix("v").removePrefix("V")
            .ifBlank { BuildConfig.VERSION_NAME }
        "v$cleanVersion (V8 · V6-B/V5-A compatible)"
    } else {
        raw
    }
