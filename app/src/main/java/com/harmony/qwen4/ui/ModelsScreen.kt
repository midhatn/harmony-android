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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole

@Composable
fun ModelsScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
) {
    var showCellularConfirm by remember { mutableStateOf(false) }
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
            val isSelectedTrunk = artifact.role == ModelRole.TRUNK && state.selectedModelFile == artifact.filename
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
