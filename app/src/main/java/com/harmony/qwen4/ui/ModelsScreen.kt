// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import java.io.File

@Composable
fun ModelsScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
) {
    var showCellularConfirm by remember { mutableStateOf(false) }
    var showCustomModelDialog by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val safPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importModelFromSaf(uri)
        }
    }

    val installedByName = remember(state.localFiles) {
        state.localFiles.filter { !it.isPartial }.associateBy { it.file.name }
    }
    val partialByName = remember(state.localFiles) {
        state.localFiles.filter { it.isPartial }.associateBy { it.file.name.removeSuffix(".part") }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Official Model Repository",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = ModelCatalog.HF_REPO_ID,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        IconButton(onClick = {
                            vm.refreshRemoteManifest()
                            vm.refreshLocalModels()
                            onToast("Refreshing manifest & storage…")
                        }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh catalog")
                        }
                    }

                    Text(
                        text = state.socProfile.badgeLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = socTierColor(state.socProfile.tier),
                    )
                    if (state.socProfile.betaNote.isNotBlank()) {
                        Text(
                            text = state.socProfile.betaNote,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val usedGb = state.storageSummary.usedBytes / (1024.0 * 1024.0 * 1024.0)
                    val freeGb = state.storageSummary.freeBytes / (1024.0 * 1024.0 * 1024.0)
                    Text(
                        text = String.format(
                            "Native F2FS (no_backup/models): %.2f GiB used • %.1f GiB free",
                            usedGb,
                            freeGb,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Direct F2FS storage delivers full UFS 4.1 O_DIRECT throughput with zero storage permissions.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "Engram Choice: Compact Q4 (10.57 GB · 95.5% Top-1, 0.015 KL, 1.87× RAM cache) or Max Intelligence INT8 (21.14 GB · 96.0% Top-1, 0.010 KL).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Wi-Fi Only (8-Stream Parallel Range)",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = state.wifiOnlyDownloads,
                            onCheckedChange = { checked ->
                                if (!checked) {
                                    showCellularConfirm = true
                                } else {
                                    vm.setWifiOnlyDownloads(true)
                                }
                            },
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { safPicker.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Import (SAF)")
                        }
                        if (state.storageSummary.orphanTempCount > 0) {
                            OutlinedButton(
                                onClick = {
                                    vm.cleanOrphanTempFiles()
                                    onToast("Cleaning orphan temp files…")
                                },
                            ) {
                                Text("Clean ${state.storageSummary.orphanTempCount} Temp")
                            }
                        }
                    }
                    if (state.prefixCacheSummary.fileCount > 0) {
                        OutlinedButton(
                            onClick = {
                                vm.clearPrefixCache()
                                onToast("Clearing Q4PC prefix cache…")
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                "Clear Prefix Cache (${state.prefixCacheSummary.fileCount} files • ${formatBytes(state.prefixCacheSummary.totalBytes)})",
                            )
                        }
                    }

                    state.manifestNotice?.let { notice ->
                        Text(notice, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                    }
                    state.importBanner?.let { banner ->
                        Text(banner, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                    }
                    state.verifyBanner?.let { banner ->
                        Text(banner, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        // Graceful V4 -> V5-A Migration Banner (shown only when user has V4 installed without V5-A)
        if (state.v4Migration.showBanner) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = if (state.v4Migration.v5aLiveDownloadable) {
                                "Harmony V5-A Upgrade Available (V4 Still Supported)"
                            } else {
                                "Harmony V4 Active · V5-A Ready"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        Text(
                            text = state.v4Migration.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (state.v4Migration.v5aLiveDownloadable) {
                                Button(
                                    onClick = {
                                        onRequestNotifications()
                                        onToast(vm.startV5aUpgrade())
                                    },
                                ) {
                                    Icon(Icons.Default.CloudDownload, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Upgrade to V5-A")
                                }
                            } else {
                                OutlinedButton(
                                    onClick = {
                                        vm.refreshRemoteManifest()
                                        onToast("Checking HF manifest.json for V5-A release…")
                                    },
                                ) {
                                    Text("Check Manifest")
                                }
                            }
                            TextButton(onClick = { vm.dismissV4MigrationBanner() }) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }
        }

        // Custom Model (BYOM · Locked Harmony Engine) section
        item {
            CustomModelsSectionCard(
                profiles = state.customProfiles,
                activeCustomProfileId = state.activeCustomProfileId,
                engineRunning = state.telemetry.running,
                onOpenLoadDialog = { showCustomModelDialog = true },
                onActivateProfile = { profile ->
                    vm.activateCustomProfile(profile.id)
                    onToast(
                        if (state.telemetry.running) {
                            "Selected BYOM '${profile.displayName}' — restart engine to apply"
                        } else {
                            "Active BYOM: ${profile.displayName} (Locked Harmony Engine)"
                        },
                    )
                },
                onSwitchToOfficial = {
                    vm.switchToOfficialHarmonyModel()
                    onToast(
                        if (state.telemetry.running) {
                            "Switched to Official Harmony — restart engine to apply"
                        } else {
                            "Switched to Official Harmony Catalog"
                        },
                    )
                },
                onDeleteProfile = { profile ->
                    vm.deleteCustomProfile(profile.id)
                    onToast("Deleted BYOM profile '${profile.displayName}'")
                },
            )
        }

        // Optional sideload-flavor zero-copy external folder picker
        if (BuildConfig.ALLOW_SIDELOAD_EXTERNAL_STORAGE) {
            item {
                var extPath by remember(state.customExternalModelDir) {
                    mutableStateOf(state.customExternalModelDir)
                }
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Sideload Flavor: Zero-Copy External Model Folder",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        OutlinedTextField(
                            value = extPath,
                            onValueChange = { extPath = it },
                            label = { Text("Optional external directory path") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(onClick = {
                            vm.setCustomExternalDir(extPath)
                            onToast("Updated external scan directory")
                        }) {
                            Text("Scan External Folder")
                        }
                    }
                }
            }
        }

        items(state.catalog, key = { it.id }) { artifact ->
            val installed = installedByName[artifact.filename]
            val partial = partialByName[artifact.filename]
            val dl = state.downloads[artifact.filename]
            val isSelectedTrunk = artifact.role == ModelRole.TRUNK &&
                state.activeCustomProfileId.isBlank() &&
                state.selectedModelFile == artifact.filename
            val isOverlayReady = artifact.role == ModelRole.OVERLAY &&
                installed?.file?.let { ModelRepository.isOverlayReady(it) } == true

            ModelArtifactCard(
                artifact = artifact,
                installedFile = installed?.file,
                installedBytes = installed?.sizeBytes,
                partialBytes = partial?.sizeBytes,
                downloadState = dl,
                isSelectedTrunk = isSelectedTrunk,
                isOverlayReady = isOverlayReady,
                swiftOverlayEnabled = state.swiftOverlayEnabled,
                onToggleSwiftOverlay = { enabled ->
                    vm.setSwiftOverlayEnabled(enabled)
                    onToast(
                        if (state.telemetry.running) {
                            "Swift-Qwen4 overlay ${if (enabled) "enabled" else "disabled"} — restart engine to apply"
                        } else {
                            "Swift-Qwen4 overlay ${if (enabled) "enabled (+0 B RAM)" else "disabled"}"
                        },
                    )
                },
                onDownload = {
                    onRequestNotifications()
                    vm.startArtifactDownload(artifact)
                },
                onCancel = { vm.cancelArtifactDownload(artifact.filename) },
                onSelectTrunk = {
                    vm.selectActiveTrunk(artifact.filename)
                    onToast("Selected ${artifact.filename}")
                },
                onVerify = {
                    installed?.file?.let { vm.verifyLocalArtifact(it, artifact.sha256) }
                },
                onDelete = {
                    installed?.file?.let {
                        vm.deleteLocalArtifact(it)
                        onToast("Deleted ${artifact.filename}")
                    }
                },
            )
        }
    }

    if (showCustomModelDialog) {
        LoadCustomModelDialog(
            state = state,
            vm = vm,
            onRequestNotifications = onRequestNotifications,
            onCopyText = { label, text ->
                clipboard.setText(AnnotatedString(text))
                onToast("Copied $label")
            },
            onToast = onToast,
            onDismiss = { showCustomModelDialog = false },
        )
    }

    if (showCellularConfirm) {
        AlertDialog(
            onDismissRequest = { showCellularConfirm = false },
            title = { Text("Allow Mobile Data Downloads?") },
            text = { Text("Model files can be 10–21 GB. Allow downloads on metered cellular networks?") },
            confirmButton = {
                TextButton(onClick = {
                    showCellularConfirm = false
                    vm.setWifiOnlyDownloads(false)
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
private fun ModelArtifactCard(
    artifact: ModelArtifact,
    installedFile: java.io.File?,
    installedBytes: Long?,
    partialBytes: Long?,
    downloadState: DownloadUiState?,
    isSelectedTrunk: Boolean,
    isOverlayReady: Boolean,
    swiftOverlayEnabled: Boolean,
    onToggleSwiftOverlay: (Boolean) -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onSelectTrunk: () -> Unit,
    onVerify: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = artifact.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${artifact.filename} • ${formatBytes(artifact.sizeBytes)} • ${artifact.role.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (installedFile != null) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = "Installed",
                        tint = MaterialTheme.colorScheme.secondary,
                    )
                }
            }

            Text(
                text = artifact.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (artifact.role == ModelRole.OVERLAY && installedFile != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isOverlayReady) {
                                "Use Swift-Qwen4 Reasoning Overlay"
                            } else {
                                "Companion .q4sc.json manifest missing"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isOverlayReady) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.tertiary,
                        )
                        Text(
                            text = if (isOverlayReady) {
                                "+0 B RAM · Shorter <think> chains · Higher DFlash2 acceptance"
                            } else {
                                "Tap Fetch .json below (fail-closed Base fallback until manifest is present)."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = swiftOverlayEnabled && isOverlayReady,
                        enabled = isOverlayReady,
                        onCheckedChange = onToggleSwiftOverlay,
                    )
                }
            }

            if (downloadState != null && (downloadState.state == "RUNNING" || downloadState.state == "ENQUEUED")) {
                LinearProgressIndicator(
                    progress = { (downloadState.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                val speedMb = downloadState.speedBps / (1024.0 * 1024.0)
                val streamInfo = if (downloadState.maxStreams > 1) {
                    " • ${downloadState.activeStreams}/${downloadState.maxStreams} streams"
                } else {
                    ""
                }
                val etaInfo = if (downloadState.etaSeconds >= 0L) {
                    val m = downloadState.etaSeconds / 60L
                    val s = downloadState.etaSeconds % 60L
                    if (m > 0L) " • ETA ${m}m${s}s" else " • ETA ${s}s"
                } else {
                    ""
                }
                Text(
                    text = String.format(
                        "%s • %d%% (%.1f MB/s%s%s)",
                        downloadState.state,
                        downloadState.percent,
                        speedMb,
                        streamInfo,
                        etaInfo,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            } else if (downloadState != null && downloadState.error.isNotBlank()) {
                Text(
                    text = downloadState.error,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            } else if (partialBytes != null && installedFile == null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = "Paused partial file: ${formatBytes(partialBytes)} (HTTP Range resume ready)",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Spacer(Modifier.height(2.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (downloadState != null && (downloadState.state == "RUNNING" || downloadState.state == "ENQUEUED")) {
                    OutlinedButton(onClick = onCancel) {
                        Text("Pause")
                    }
                } else if (installedFile == null) {
                    val awaitingV5aRelease = artifact.generation == ModelGeneration.V5A && artifact.sha256.length != 64
                    Button(
                        onClick = onDownload,
                        enabled = !awaitingV5aRelease,
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            when {
                                awaitingV5aRelease -> "Pending V5-A Release"
                                partialBytes != null -> "Resume"
                                else -> "Download"
                            },
                        )
                    }
                } else {
                    if (artifact.role == ModelRole.TRUNK) {
                        if (isSelectedTrunk) {
                            OutlinedButton(onClick = {}, enabled = false) {
                                Text("Active Trunk")
                            }
                        } else {
                            Button(onClick = onSelectTrunk) {
                                Text("Use Trunk")
                            }
                        }
                    } else if (artifact.role == ModelRole.OVERLAY && !isOverlayReady) {
                        Button(onClick = onDownload) {
                            Text("Fetch .json")
                        }
                    }
                    OutlinedButton(onClick = onVerify) {
                        Icon(Icons.Default.VerifiedUser, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Verify")
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = formatBytes(installedBytes ?: 0L),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Delete file",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "size TBD"
    val gib = bytes / (1024.0 * 1024.0 * 1024.0)
    if (gib >= 1.0) return String.format("%.2f GiB", gib)
    val mib = bytes / (1024.0 * 1024.0)
    if (mib >= 1.0) return String.format("%.1f MiB", mib)
    return "${bytes / 1024L} KiB"
}

@Composable
private fun CustomModelsSectionCard(
    profiles: List<CustomModelProfile>,
    activeCustomProfileId: String,
    engineRunning: Boolean,
    onOpenLoadDialog: () -> Unit,
    onActivateProfile: (CustomModelProfile) -> Unit,
    onSwitchToOfficial: () -> Unit,
    onDeleteProfile: (CustomModelProfile) -> Unit,
) {
    val activeCustom = profiles.firstOrNull { it.id == activeCustomProfileId }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Custom Model (BYOM)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Bring your own repacked .q4rm / .q4e / .q4d / .q4sc (e.g. GSQ-RCO IQ2_S + IQ4_NL Engram)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = "Locked Harmony Engine",
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp),
                )
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = if (activeCustom != null) {
                        "Active: Custom Model (BYOM: ${activeCustom.displayName}) · Locked Harmony Engine"
                    } else {
                        "Locked Harmony Engine · Engine binaries cannot be replaced; only verified model weights load."
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (activeCustom != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onOpenLoadDialog) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Load Custom Model")
                }
                if (activeCustom != null) {
                    OutlinedButton(onClick = onSwitchToOfficial) {
                        Text("Use Official")
                    }
                }
            }

            if (profiles.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                profiles.forEach { profile ->
                    val isActive = profile.id == activeCustomProfileId
                    val engramSummary = when {
                        profile.useOfficialEngram -> "Official Engram"
                        profile.engramBadge.isNotBlank() -> profile.engramBadge
                        profile.engramPath.isNotBlank() -> File(profile.engramPath).name
                        else -> "No Engram"
                    }
                    val tokSummary = if (profile.useOfficialTokenizer) "Official Tokenizer" else File(profile.tokenizerPath).name
                    Surface(
                        color = if (isActive) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = profile.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "${profile.trunkBadge} • $engramSummary • $tokSummary",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = File(profile.trunkPath).name,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                if (isActive) {
                                    OutlinedButton(onClick = {}, enabled = false) {
                                        Text("Active")
                                    }
                                } else {
                                    Button(onClick = { onActivateProfile(profile) }) {
                                        Text("Use")
                                    }
                                }
                                IconButton(onClick = { onDeleteProfile(profile) }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "Delete custom profile",
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                            if (isActive && engineRunning) {
                                Text(
                                    text = "Restart :engine in API & Tools if switching models while running.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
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
private fun LoadCustomModelDialog(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onCopyText: (String, String) -> Unit,
    onToast: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val draftProfileId = remember { CustomModelProfile.newProfileId() }
    var profileName by remember { mutableStateOf("") }

    var trunkPath by remember { mutableStateOf("") }
    var trunkUrl by remember { mutableStateOf("") }
    var trunkValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var useOfficialEngram by remember { mutableStateOf(true) }
    var engramPath by remember { mutableStateOf("") }
    var engramUrl by remember { mutableStateOf("") }
    var engramValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var useOfficialTokenizer by remember { mutableStateOf(true) }
    var tokenizerPath by remember { mutableStateOf("") }
    var tokenizerValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var drafterPath by remember { mutableStateOf("") }
    var drafterValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var overlayPath by remember { mutableStateOf("") }
    var overlayValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var pendingPickRole by remember { mutableStateOf(ModelRole.TRUNK) }
    var ggufAlert by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }
    var engineLockError by remember { mutableStateOf<String?>(null) }

    fun applyValidation(role: ModelRole, file: File?, res: HarmonyBinaryValidator.ValidationResult) {
        if (res.isBlockedEngineBinary) {
            engineLockError = res.errorMessage
        } else {
            engineLockError = null
        }
        if (res.isRawGguf) {
            ggufAlert = res
        } else if (res.valid) {
            ggufAlert = null
        }
        when (role) {
            ModelRole.TRUNK -> {
                trunkValidation = res
                if (file != null && res.valid) {
                    trunkPath = file.absolutePath
                    if (profileName.isBlank()) {
                        profileName = file.nameWithoutExtension
                    }
                }
            }
            ModelRole.ENGRAM -> {
                engramValidation = res
                if (file != null && res.valid) {
                    engramPath = file.absolutePath
                }
            }
            ModelRole.TOKENIZER -> {
                tokenizerValidation = res
                if (file != null && res.valid) {
                    tokenizerPath = file.absolutePath
                }
            }
            ModelRole.DFLASH2 -> {
                drafterValidation = res
                if (file != null && res.valid) {
                    drafterPath = file.absolutePath
                }
            }
            ModelRole.OVERLAY -> {
                overlayValidation = res
                if (file != null) {
                    overlayPath = file.absolutePath
                }
            }
            else -> Unit
        }
    }

    val customSafPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val role = pendingPickRole
            vm.importCustomFileForDraft(uri, draftProfileId, role) { file, res ->
                applyValidation(role, file, res)
            }
        }
    }

    val canSave = trunkPath.isNotBlank() &&
        trunkValidation?.valid == true &&
        (useOfficialEngram || engramPath.isBlank() || engramValidation?.valid == true) &&
        (useOfficialTokenizer || tokenizerPath.isBlank() || tokenizerValidation?.valid == true) &&
        (drafterPath.isBlank() || drafterValidation?.valid == true) &&
        (overlayPath.isBlank() || overlayValidation?.valid == true)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Load Custom Model (BYOM)", fontWeight = FontWeight.Bold)
                Text(
                    text = "Locked Harmony Engine · Fail-closed magic-byte check",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                state.customImportProgress?.let { prog ->
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(prog, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }

                engineLockError?.let { err ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Default.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(err, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onErrorContainer)
                        }
                    }
                }

                ggufAlert?.let { gguf ->
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(
                                    Icons.Default.Warning,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = "Raw GGUF Detected — Repack Required",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            }
                            Text(
                                text = "Harmony's locked Hexagon engine runs lossless repacked containers (natively preserving GSQ-RCO IQ2_S & IQ4_NL):",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            Text(
                                text = "${gguf.repackTrunkCommand}\n${gguf.repackEngramCommand}",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            OutlinedButton(
                                onClick = {
                                    onCopyText(
                                        "GGUF repack commands",
                                        "${gguf.repackTrunkCommand}\n${gguf.repackEngramCommand}",
                                    )
                                },
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Copy Repack Commands", fontSize = 12.sp)
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = profileName,
                    onValueChange = { profileName = it },
                    label = { Text("Profile Name (e.g. GSQ-RCO IQ2_S + IQ4_NL)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                // 1. Trunk (.q4rm, Required)
                CustomSlotSection(
                    title = "1. Model Trunk (.q4rm · Required)",
                    path = trunkPath,
                    onPathChange = { trunkPath = it },
                    url = trunkUrl,
                    onUrlChange = { trunkUrl = it },
                    validation = trunkValidation,
                    onPickSaf = {
                        pendingPickRole = ModelRole.TRUNK
                        customSafPicker.launch(arrayOf("*/*"))
                    },
                    onValidatePath = {
                        val res = vm.validateLocalCustomPath(trunkPath, ModelRole.TRUNK)
                        applyValidation(ModelRole.TRUNK, if (res.valid) File(trunkPath.trim()) else null, res)
                    },
                    onDownloadUrl = {
                        onRequestNotifications()
                        val dl = vm.enqueueCustomUrlDownload(trunkUrl, draftProfileId, ModelRole.TRUNK)
                        dl.onSuccess { dest ->
                            trunkPath = dest.absolutePath
                            onToast("Downloading ${dest.name} via 8-stream HTTPS… tap Verify Path when complete.")
                        }.onFailure { err ->
                            trunkValidation = HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = err.message ?: "Invalid URL",
                            )
                        }
                    },
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                // 2. Engram (.q4e / .q4e2)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("2. Use Official Harmony Engram", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "Turn OFF to load custom .q4e (IQ4_NL / Q8_0 / BF16) or .q4e2",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = useOfficialEngram, onCheckedChange = { useOfficialEngram = it })
                }
                if (!useOfficialEngram) {
                    CustomSlotSection(
                        title = "Custom Engram (.q4e / .q4e2)",
                        path = engramPath,
                        onPathChange = { engramPath = it },
                        url = engramUrl,
                        onUrlChange = { engramUrl = it },
                        validation = engramValidation,
                        onPickSaf = {
                            pendingPickRole = ModelRole.ENGRAM
                            customSafPicker.launch(arrayOf("*/*"))
                        },
                        onValidatePath = {
                            val res = vm.validateLocalCustomPath(engramPath, ModelRole.ENGRAM)
                            applyValidation(ModelRole.ENGRAM, if (res.valid) File(engramPath.trim()) else null, res)
                        },
                        onDownloadUrl = {
                            onRequestNotifications()
                            val dl = vm.enqueueCustomUrlDownload(engramUrl, draftProfileId, ModelRole.ENGRAM)
                            dl.onSuccess { dest ->
                                engramPath = dest.absolutePath
                                onToast("Downloading ${dest.name} via 8-stream HTTPS… tap Verify Path when complete.")
                            }.onFailure { err ->
                                engramValidation = HarmonyBinaryValidator.ValidationResult(
                                    valid = false,
                                    errorMessage = err.message ?: "Invalid URL",
                                )
                            }
                        },
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                // 3. Tokenizer (.q4t)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("3. Use Official Harmony Tokenizer", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "Recommended (reuses Harmony tokenizer.q4t)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = useOfficialTokenizer, onCheckedChange = { useOfficialTokenizer = it })
                }
                if (!useOfficialTokenizer) {
                    CustomSlotSection(
                        title = "Custom Tokenizer (.q4t)",
                        path = tokenizerPath,
                        onPathChange = { tokenizerPath = it },
                        url = "",
                        onUrlChange = null,
                        validation = tokenizerValidation,
                        onPickSaf = {
                            pendingPickRole = ModelRole.TOKENIZER
                            customSafPicker.launch(arrayOf("*/*"))
                        },
                        onValidatePath = {
                            val res = vm.validateLocalCustomPath(tokenizerPath, ModelRole.TOKENIZER)
                            applyValidation(ModelRole.TOKENIZER, if (res.valid) File(tokenizerPath.trim()) else null, res)
                        },
                        onDownloadUrl = null,
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                // 4. Optional Drafter (.q4d) & Dense Overlay (.q4sc)
                CustomSlotSection(
                    title = "4. Optional DFlash2 Drafter (.q4d)",
                    path = drafterPath,
                    onPathChange = { drafterPath = it },
                    url = "",
                    onUrlChange = null,
                    validation = drafterValidation,
                    onPickSaf = {
                        pendingPickRole = ModelRole.DFLASH2
                        customSafPicker.launch(arrayOf("*/*"))
                    },
                    onValidatePath = {
                        val res = vm.validateLocalCustomPath(drafterPath, ModelRole.DFLASH2)
                        applyValidation(ModelRole.DFLASH2, if (res.valid) File(drafterPath.trim()) else null, res)
                    },
                    onDownloadUrl = null,
                )

                CustomSlotSection(
                    title = "5. Optional Dense Overlay (.q4sc + .q4sc.json)",
                    path = overlayPath,
                    onPathChange = { overlayPath = it },
                    url = "",
                    onUrlChange = null,
                    validation = overlayValidation,
                    onPickSaf = {
                        pendingPickRole = ModelRole.OVERLAY
                        customSafPicker.launch(arrayOf("*/*"))
                    },
                    onValidatePath = {
                        val res = vm.validateLocalCustomPath(overlayPath, ModelRole.OVERLAY)
                        applyValidation(ModelRole.OVERLAY, if (res.valid) File(overlayPath.trim()) else null, res)
                    },
                    onDownloadUrl = null,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = canSave,
                onClick = {
                    val cleanName = profileName.trim().ifBlank { File(trunkPath.trim()).nameWithoutExtension }
                    val profile = CustomModelProfile(
                        id = draftProfileId,
                        displayName = cleanName,
                        trunkPath = trunkPath.trim(),
                        engramPath = if (useOfficialEngram) "" else engramPath.trim(),
                        useOfficialEngram = useOfficialEngram,
                        tokenizerPath = if (useOfficialTokenizer) "" else tokenizerPath.trim(),
                        useOfficialTokenizer = useOfficialTokenizer,
                        drafterPath = drafterPath.trim(),
                        overlayPath = overlayPath.trim(),
                        trunkBadge = trunkValidation?.badgeLabel.orEmpty().ifBlank { "Q4RM Trunk" },
                        engramBadge = engramValidation?.badgeLabel.orEmpty(),
                    )
                    vm.saveCustomProfile(profile, activate = true)
                    onToast("Activated BYOM '${profile.displayName}' (Locked Harmony Engine)")
                    onDismiss()
                },
            ) {
                Text("Save & Activate")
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
private fun CustomSlotSection(
    title: String,
    path: String,
    onPathChange: (String) -> Unit,
    url: String,
    onUrlChange: ((String) -> Unit)?,
    validation: HarmonyBinaryValidator.ValidationResult?,
    onPickSaf: () -> Unit,
    onValidatePath: () -> Unit,
    onDownloadUrl: (() -> Unit)?,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = onPickSaf) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Pick File", fontSize = 12.sp)
            }
            if (path.isNotBlank()) {
                OutlinedButton(onClick = onValidatePath) {
                    Icon(Icons.Default.VerifiedUser, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Verify Path", fontSize = 12.sp)
                }
            }
        }
        OutlinedTextField(
            value = path,
            onValueChange = onPathChange,
            label = { Text("Local file path (auto-filled after Pick)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (onUrlChange != null && onDownloadUrl != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = url,
                    onValueChange = onUrlChange,
                    label = { Text("Or direct HTTPS / HF URL") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onDownloadUrl,
                    enabled = url.isNotBlank(),
                ) {
                    Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                }
            }
        }
        validation?.let { res ->
            if (res.valid) {
                Text(
                    text = "✓ ${res.badgeLabel}",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.secondary,
                )
            } else if (res.errorMessage.isNotBlank()) {
                Text(
                    text = res.errorMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
