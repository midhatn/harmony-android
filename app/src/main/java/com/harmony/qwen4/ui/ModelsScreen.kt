// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.ClipData
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.WifiOff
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.rememberLiveNetworkStatus
import com.harmony.qwen4.engine.HardwareCompatibilityReport
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.HarmonyPackCatalog
import com.harmony.qwen4.models.HarmonyPackId
import com.harmony.qwen4.models.HarmonyPackProgress
import com.harmony.qwen4.models.HarmonyPackStatus
import com.harmony.qwen4.models.HarmonyPackTransferSnapshot
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.LocalModelFile
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
import com.harmony.qwen4.models.SafZeroCopyByomMount
import com.harmony.qwen4.models.StorageSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private data class PendingModelDeletion(
    val title: String,
    val sizeLabel: String,
    val onConfirm: () -> Unit,
)

internal enum class PackDownloadBlockReason {
    INSUFFICIENT_RAM,
    INSUFFICIENT_STORAGE,
}

internal data class PackDownloadGate(
    val reason: PackDownloadBlockReason,
    val badge: String,
    val notice: String,
)

internal fun storageSafetyFloorBytesForPack(packId: HarmonyPackId): Long = when (packId) {
    HarmonyPackId.CORE_AI -> ModelRepository.STORAGE_SAFETY_FLOOR_BYTES
    HarmonyPackId.IMAGE_GENERATION -> 512L * 1024L * 1024L
    HarmonyPackId.VOICE -> 256L * 1024L * 1024L
}

private fun defaultDescriptorForPack(packId: HarmonyPackId) = when (packId) {
    HarmonyPackId.CORE_AI -> HarmonyPackCatalog.CORE_AI_DESCRIPTOR
    HarmonyPackId.IMAGE_GENERATION -> HarmonyPackCatalog.IMAGE_GENERATION_DESCRIPTOR
    HarmonyPackId.VOICE -> HarmonyPackCatalog.VOICE_DESCRIPTOR
}

/**
 * Evaluates pre-download hardware RAM and free-disk gates for any of the 3 consumer packs.
 * Installed or actively downloading packs are never gated so Pause / Remove remain accessible.
 */
internal fun resolvePackDownloadGate(
    packId: HarmonyPackId,
    progress: HarmonyPackProgress,
    hardwareCompatibility: HardwareCompatibilityReport,
    storageSummary: StorageSummary,
    strings: AppStrings,
): PackDownloadGate? {
    if (progress.status == HarmonyPackStatus.INSTALLED ||
        progress.status == HarmonyPackStatus.DOWNLOADING ||
        progress.status == HarmonyPackStatus.QUEUED
    ) {
        return null
    }
    if (packId == HarmonyPackId.CORE_AI && hardwareCompatibility.blocksOfficial35bDownload) {
        return PackDownloadGate(
            reason = PackDownloadBlockReason.INSUFFICIENT_RAM,
            badge = strings.packImageLowRamBadge,
            notice = strings.packCoreLowRamNotice(hardwareCompatibility.detectedRamGbLabel),
        )
    }
    if (packId == HarmonyPackId.IMAGE_GENERATION &&
        !HarmonyPackCatalog.isImageGenerationSupportedForRam(hardwareCompatibility.totalRamBytes)
    ) {
        return PackDownloadGate(
            reason = PackDownloadBlockReason.INSUFFICIENT_RAM,
            badge = strings.packImageLowRamBadge,
            notice = strings.packImageLowRamNotice(hardwareCompatibility.detectedRamGbLabel),
        )
    }
    val requiredBytes = progress.remainingBytes.takeIf { it > 0L }
        ?: progress.totalBytes.takeIf { it > 0L }
        ?: defaultDescriptorForPack(packId).defaultSizeBytes
    val safetyFloor = storageSafetyFloorBytesForPack(packId)
    if (!storageSummary.hasRoomFor(requiredBytes, safetyFloorBytes = safetyFloor)) {
        return PackDownloadGate(
            reason = PackDownloadBlockReason.INSUFFICIENT_STORAGE,
            badge = strings.packLowStorageBadge,
            notice = strings.packInsufficientStorageNotice(
                requiredBytes = requiredBytes,
                freeBytes = storageSummary.freeBytes,
            ),
        )
    }
    return null
}

/**
 * Simplified 3-Pack Downloads & Storage screen:
 * exposes ONLY 3 clean 1-click download cards —
 * 1. **Core AI (Required)** — 1 click downloads LLM + Engram + Vision/ViT + Arabic OCR + DFlash2 + tokenizer/companions.
 * 2. **Image Generation (Optional)** — 1 click downloads or removes the complete offline Image Generation pack.
 * 3. **Voice (Optional)** — 1 click downloads or removes the complete Full-Duplex Voice pack (ASR + TTS + native VAD).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelsScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
    onBack: () -> Unit = {},
    backContentDescription: String? = null,
) {
    var showCellularConfirm by rememberSaveable { mutableStateOf(false) }
    var meteredWifiNoticeShown by rememberSaveable { mutableStateOf(false) }
    var pendingMobileDataPackWire by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingMobileDataSizeLabel by rememberSaveable {
        mutableStateOf("~${HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.CORE_AI_DESCRIPTOR.defaultSizeBytes)}")
    }
    var pendingDeletion by remember { mutableStateOf<PendingModelDeletion?>(null) }

    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    val networkStatus = rememberLiveNetworkStatus()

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

    val packArtifactsMap = remember(state.catalog, state.activeCorePackSpec) {
        HarmonyPackCatalog.USER_VISIBLE_PACKS.associate { desc ->
            desc.id to HarmonyPackCatalog.resolvePackArtifacts(
                desc.id,
                state.catalog,
                v7CorePackOverride = state.activeCorePackSpec,
            )
        }
    }
    val packProgressMap = remember(
        packArtifactsMap,
        installedSizesByName,
        partialSizesByName,
        activeTransfersByName,
        state.installedImagePackIds,
        state.audioAsrPackInstalled,
        state.audioTtsPackInstalled,
        state.audioSmartTurnInstalled,
        state.audioTilawaPackInstalled,
    ) {
        HarmonyPackCatalog.USER_VISIBLE_PACKS.associate { desc ->
            val arts = packArtifactsMap[desc.id].orEmpty()
            val hasActivePackTransfer = arts.any { art ->
                val tr = activeTransfersByName[art.filename]
                val compTr = art.companionFilename.takeIf { it.isNotBlank() }?.let { activeTransfersByName[it] }
                (tr != null && (tr.state == "RUNNING" || tr.state == "ENQUEUED")) ||
                    (compTr != null && (compTr.state == "RUNNING" || compTr.state == "ENQUEUED"))
            }
            val installedOverride = if (hasActivePackTransfer) {
                false
            } else {
                when (desc.id) {
                    HarmonyPackId.CORE_AI -> false
                    HarmonyPackId.IMAGE_GENERATION -> ImageModelCatalog.defaultOfficialPack().id in state.installedImagePackIds
                    HarmonyPackId.VOICE -> state.audioAsrPackInstalled &&
                        state.audioSmartTurnInstalled &&
                        state.audioTilawaPackInstalled
                }
            }
            desc.id to HarmonyPackCatalog.computePackProgress(
                packId = desc.id,
                artifacts = arts,
                installedSizesByFilename = installedSizesByName,
                partialSizesByFilename = partialSizesByName,
                activeTransfersByFilename = activeTransfersByName,
                installedOverride = installedOverride,
            )
        }
    }

    val coreProgress = packProgressMap[HarmonyPackId.CORE_AI]
    val hasTrunk = remember(state.localFiles, state.activeCustomProfileId, state.customProfiles, state.persistedSafReadUris, coreProgress) {
        val hasCustom = state.activeCustomProfileId.isNotBlank() &&
            state.customProfiles.any { it.id == state.activeCustomProfileId && it.isTrunkAvailable(state.persistedSafReadUris) }
        hasCustom ||
            coreProgress?.status == HarmonyPackStatus.INSTALLED ||
            state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
    }

    val requestPackDownload: (HarmonyPackId) -> Unit = { packId ->
        val descriptor = defaultDescriptorForPack(packId)
        val progress = packProgressMap[packId] ?: HarmonyPackProgress(
            packId = packId,
            status = HarmonyPackStatus.NOT_INSTALLED,
            totalBytes = descriptor.defaultSizeBytes,
            downloadedBytes = 0L,
            remainingBytes = descriptor.defaultSizeBytes,
            fraction = 0f,
            percent = 0,
            speedBps = 0L,
            etaSeconds = -1L,
            installedCount = 0,
            totalCount = descriptor.artifactCount,
        )
        val gate = resolvePackDownloadGate(
            packId = packId,
            progress = progress,
            hardwareCompatibility = state.hardwareCompatibility,
            storageSummary = state.storageSummary,
            strings = strings,
        )
        val neededBytes = progress.remainingBytes.takeIf { it > 0L }
            ?: progress.totalBytes.takeIf { it > 0L }
            ?: descriptor.defaultSizeBytes
        if (gate != null) {
            onToast(gate.notice)
        } else if (networkStatus == NetworkStatus.OFFLINE) {
            onToast(strings.offlineDownloadBlockedToast)
        } else if (
            state.wifiOnlyDownloads &&
            (NetworkMonitor.shouldConfirmMobileDataDownload(networkStatus, neededBytes) ||
                (packId == HarmonyPackId.CORE_AI && networkStatus == NetworkStatus.CELLULAR_OR_METERED))
        ) {
            pendingMobileDataPackWire = packId.wire
            pendingMobileDataSizeLabel = "~${HarmonyPackCatalog.formatPackGib(neededBytes)}"
        } else {
            onRequestNotifications()
            val startMsg = vm.startPackDownload(packId)
            if (networkStatus == NetworkStatus.WIFI_METERED && !meteredWifiNoticeShown) {
                meteredWifiNoticeShown = true
                onToast(strings.meteredWifiDownloadNotice)
            } else {
                onToast(startMsg)
            }
        }
    }

    val liveUsedBytes = remember(state.storageSummary.usedBytes, state.localFiles, state.downloads) {
        computeLiveStorageUsedBytes(
            summaryUsedBytes = state.storageSummary.usedBytes,
            localFiles = state.localFiles,
            downloads = state.downloads,
        )
    }
    val usedGb = liveUsedBytes / (1024.0 * 1024.0 * 1024.0)
    val freeGb = state.storageSummary.freeBytes / (1024.0 * 1024.0 * 1024.0)

    Column(modifier = Modifier.fillMaxSize()) {
        // Clean Top Bar (Back | Models & Storage | Refresh)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(48.dp)) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = backContentDescription ?: strings.backToChatDesc,
                )
            }
            Text(
                text = strings.modelsAndStorageTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp)
                    .semantics { heading() },
            )
            IconButton(
                onClick = {
                    vm.refreshRemoteManifest()
                    vm.refreshLocalModels()
                    onToast(if (strings.isArabic) "جارٍ تحديث التخزين والكتالوج…" else "Refreshing storage & catalog…")
                },
                modifier = Modifier.size(48.dp),
            ) {
                Icon(Icons.Default.Refresh, contentDescription = strings.refreshDesc)
            }
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Compact Storage & Wi-Fi Summary Card (zero duplicate download button!)
            item(key = "storage_header") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (hasTrunk) Icons.Default.CheckCircle else Icons.Default.CloudDownload,
                                contentDescription = null,
                                tint = if (hasTrunk) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp),
                            )
                            Text(
                                text = if (hasTrunk) strings.modelsReadyHeadline else strings.modelsSetupHeadline,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                        }
                        Text(
                            text = formatModelsStorageSummary(usedGb, freeGb, strings.isArabic),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = strings.packsOverviewCaption,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (networkStatus != NetworkStatus.WIFI_UNMETERED) {
                            Surface(
                                color = if (networkStatus == NetworkStatus.OFFLINE) {
                                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
                                } else {
                                    Color(0xFFF59E0B).copy(alpha = 0.14f)
                                },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                ) {
                                    Icon(
                                        imageVector = if (networkStatus == NetworkStatus.OFFLINE) Icons.Default.WifiOff else Icons.Default.Warning,
                                        contentDescription = null,
                                        tint = if (networkStatus == NetworkStatus.OFFLINE) {
                                            MaterialTheme.colorScheme.error
                                        } else if (isDark) {
                                            Color(0xFFFBBF24)
                                        } else {
                                            Color(0xFFB45309)
                                        },
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = strings.imageGen.onboardingNetworkNotice(
                                            isArabic = strings.isArabic,
                                            status = networkStatus,
                                            totalSizeLabel = "~${HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.CORE_PACK.totalBytes)}",
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .toggleable(
                                    value = state.wifiOnlyDownloads,
                                    role = Role.Switch,
                                    onValueChange = { checked ->
                                        if (!checked) {
                                            showCellularConfirm = true
                                        } else {
                                            vm.setWifiOnlyDownloads(true)
                                        }
                                    },
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(strings.wifiOnlyLabel, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = if (strings.isArabic) {
                                        "يوفر بيانات الجوال عند تنزيل الحزم الكبيرة"
                                    } else {
                                        "Saves mobile data on large packs"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.wifiOnlyDownloads,
                                onCheckedChange = null,
                            )
                        }

                        state.manifestNotice?.let { notice ->
                            Text(
                                text = sanitizeManifestNotice(notice, strings.isArabic),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                        state.importBanner?.let { banner ->
                            Text(
                                text = banner,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                        state.verifyBanner?.let { banner ->
                            Text(
                                text = banner,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }
            }

            // 2. THE ONLY 3 USER-FACING DOWNLOAD CARDS (1-Click Each: Core AI, Voice Pack, Image Generation)
            items(
                items = HarmonyPackCatalog.USER_VISIBLE_PACKS,
                key = { it.id.wire },
            ) { descriptor ->
                val progress = packProgressMap[descriptor.id] ?: HarmonyPackProgress(
                    packId = descriptor.id,
                    status = HarmonyPackStatus.NOT_INSTALLED,
                    totalBytes = descriptor.defaultSizeBytes,
                    downloadedBytes = 0L,
                    remainingBytes = descriptor.defaultSizeBytes,
                    fraction = 0f,
                    percent = 0,
                    speedBps = 0L,
                    etaSeconds = -1L,
                    installedCount = 0,
                    totalCount = descriptor.artifactCount,
                )
                val (icon, title, subtitle) = when (descriptor.id) {
                    HarmonyPackId.CORE_AI -> Triple(Icons.Default.Psychology, strings.packCoreTitle, strings.packCoreSubtitle)
                    HarmonyPackId.IMAGE_GENERATION -> Triple(Icons.Default.AutoAwesome, strings.packImageTitle, strings.packImageSubtitle)
                    HarmonyPackId.VOICE -> Triple(Icons.Default.GraphicEq, strings.packVoiceTitle, strings.packVoiceSubtitle)
                }
                val sizeLabel = "~${HarmonyPackCatalog.formatPackGib(progress.totalBytes.takeIf { it > 0L } ?: descriptor.defaultSizeBytes)}"
                val gate = resolvePackDownloadGate(
                    packId = descriptor.id,
                    progress = progress,
                    hardwareCompatibility = state.hardwareCompatibility,
                    storageSummary = state.storageSummary,
                    strings = strings,
                )
                val unavailableNotice = gate?.notice
                val unavailableBadge = gate?.badge

                HarmonyThreePackCard(
                    packId = descriptor.id,
                    icon = icon,
                    title = title,
                    subtitle = subtitle,
                    required = descriptor.required,
                    sizeLabel = sizeLabel,
                    progress = progress,
                    unavailableBadge = unavailableBadge,
                    unavailableNotice = unavailableNotice,
                    onDownloadOrResume = { requestPackDownload(descriptor.id) },
                    onPause = {
                        vm.pausePackDownload(descriptor.id)
                        onToast(
                            if (strings.isArabic) "تم إيقاف تنزيل $title مؤقتاً" else "Paused $title download",
                        )
                    },
                    onRemove = {
                        pendingDeletion = PendingModelDeletion(
                            title = title,
                            sizeLabel = sizeLabel,
                            onConfirm = {
                                vm.removePack(descriptor.id)
                                onToast(
                                    if (strings.isArabic) "تمت إزالة $title" else "Removed $title",
                                )
                            },
                        )
                    },
                )
            }

            // Bottom breathing room above navigation bar (BYOM & storage tools live strictly in Developer Options!)
            item(key = "models_bottom_spacer") {
                Spacer(Modifier.height(14.dp))
            }
        }
    }

    pendingMobileDataPackWire?.let { wire ->
        MobileDataDownloadDialog(
            sizeLabel = pendingMobileDataSizeLabel,
            onWaitForWifi = { pendingMobileDataPackWire = null },
            onDownloadOnMobileData = {
                val chosenPack = HarmonyPackId.fromWire(wire)
                pendingMobileDataPackWire = null
                vm.setWifiOnlyDownloads(false)
                onRequestNotifications()
                if (chosenPack != null) {
                    onToast(vm.startPackDownload(chosenPack))
                }
            },
        )
    }

    pendingDeletion?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeletion = null },
            title = {
                Text(
                    text = if (strings.isArabic) "حذف ملف النموذج؟" else "Delete Downloaded Model?",
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = if (strings.isArabic) {
                            "سيؤدي هذا إلى حذف \"${target.title}\" (${isolateLtr(target.sizeLabel)}) نهائياً من جهازك، وستحتاج إلى إعادة تنزيله لاستخدامه مجدداً."
                        } else {
                            "Permanently delete \"${target.title}\" (${target.sizeLabel}) from this device? You will need to re-download it to use it again."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val action = target.onConfirm
                        pendingDeletion = null
                        action()
                    },
                ) {
                    Text(strings.deleteLabel, color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeletion = null }) {
                    Text(strings.cancelLabel)
                }
            },
        )
    }

    if (showCellularConfirm) {
        val coreSize = HarmonyPackCatalog.formatPackGib(
            packProgressMap[HarmonyPackId.CORE_AI]?.totalBytes?.takeIf { it > 0L }
                ?: HarmonyPackCatalog.CORE_AI_DESCRIPTOR.defaultSizeBytes,
        )
        val voiceSize = HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.VOICE_DESCRIPTOR.defaultSizeBytes)
        val imageSize = HarmonyPackCatalog.formatPackGib(HarmonyPackCatalog.IMAGE_GENERATION_DESCRIPTOR.defaultSizeBytes)
        AlertDialog(
            onDismissRequest = { showCellularConfirm = false },
            title = {
                Text(
                    if (strings.isArabic) "السماح بالتنزيل عبر بيانات الجوال؟" else "Allow Mobile Data Downloads?",
                )
            },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        if (strings.isArabic) {
                            "أحجام الحزم المحلية هي \u2066~$coreSize\u2069 لحزمة الذكاء الأساسي، و\u2066~$voiceSize\u2069 لحزمة الصوت، و\u2066~$imageSize\u2069 لحزمة توليد الصور. هل تسمح بالتنزيل عبر بيانات الجوال؟"
                        } else {
                            "Offline packs are ~$coreSize for Harmony V8 Core, ~$voiceSize for Voice Pack, and ~$imageSize for Image Generation. Allow downloads on metered cellular networks?"
                        },
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showCellularConfirm = false
                    vm.setWifiOnlyDownloads(false)
                }) {
                    Text(if (strings.isArabic) "السماح ببيانات الجوال" else "Allow Mobile Data")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCellularConfirm = false }) {
                    Text(if (strings.isArabic) "إبقاء Wi-Fi فقط" else "Keep Wi-Fi Only")
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DeveloperByomStorageCard(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
    onLaunchSafImport: (() -> Unit)? = null,
    onLaunchByomImagePackImport: (() -> Unit)? = null,
) {
    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    val clipboard = LocalClipboard.current
    var showCustomModelDialog by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }

    val safPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importModelFromSaf(uri)
        }
    }

    val byomImagePackPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importByomImagePackFromSaf(uri = uri, isArabic = strings.isArabic) { _, msg ->
                onToast(msg)
            }
        }
    }

    val totalSessionFiles = state.prefixCacheSummary.fileCount + state.stateCacheSummary.fileCount
    val totalSessionBytes = state.prefixCacheSummary.totalBytes + state.stateCacheSummary.totalBytes

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .semantics {
                        stateDescription = if (showAdvanced) strings.expandedStateDesc else strings.collapsedStateDesc
                    }
                    .clickable { showAdvanced = !showAdvanced },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.advancedByomTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = strings.advancedByomSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    if (showAdvanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (showAdvanced) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Text(
                    text = "${state.socProfile.badgeLabel} · ${ModelCatalog.HF_REPO_ID}",
                    style = MaterialTheme.typography.labelSmall,
                    color = socTierColor(state.socProfile.tier, isDark = isDark),
                )

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OutlinedButton(
                        onClick = {
                            if (onLaunchSafImport != null) {
                                onLaunchSafImport()
                            } else {
                                safPicker.launch(arrayOf("*/*"))
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(if (strings.isArabic) "استيراد ملف" else "Import File")
                    }
                    OutlinedButton(
                        onClick = {
                            if (onLaunchByomImagePackImport != null) {
                                onLaunchByomImagePackImport()
                            } else {
                                runCatching { byomImagePackPicker.launch(arrayOf("*/*")) }
                                    .onFailure {
                                        onToast(
                                            if (strings.isArabic) "تعذر فتح منتقي الملفات" else "File picker unavailable",
                                        )
                                    }
                            }
                        },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(strings.imageGen.importByomImagePackBtn)
                    }
                    if (state.storageSummary.orphanTempCount > 0) {
                        OutlinedButton(
                            onClick = {
                                vm.cleanOrphanTempFiles()
                                onToast(strings.cleaningTempFilesToast)
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(strings.cleanTempFilesBtn(state.storageSummary.orphanTempCount))
                        }
                    }
                }

                if (totalSessionFiles > 0) {
                    OutlinedButton(
                        onClick = {
                            vm.clearSessionCache()
                            onToast(
                                if (strings.isArabic) {
                                    "جارٍ مسح ذاكرة الجلسات المحفوظة…"
                                } else {
                                    "Clearing saved session caches…"
                                },
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        val sizeText = formatBytes(totalSessionBytes, isArabic = strings.isArabic)
                        Text(
                            if (strings.isArabic) {
                                "مسح ذاكرة الجلسات (${isolateLtr("$totalSessionFiles")} ملفات · $sizeText)"
                            } else {
                                "Clear Session Cache ($totalSessionFiles files · $sizeText)"
                            },
                        )
                    }
                }

                CustomModelsSectionCard(
                    profiles = state.customProfiles,
                    activeCustomProfileId = state.activeCustomProfileId,
                    engineRunning = state.telemetry.running,
                    onOpenLoadDialog = { showCustomModelDialog = true },
                    onActivateProfile = { profile ->
                        vm.activateCustomProfile(profile.id)
                        onToast(strings.byomSelectedToast(profile.displayName, state.telemetry.running))
                    },
                    onSwitchToOfficial = {
                        vm.switchToOfficialHarmonyModel()
                        onToast(strings.byomSwitchedOfficialToast(state.telemetry.running))
                    },
                    onDeleteProfile = { profile ->
                        vm.deleteCustomProfile(profile.id)
                        onToast(strings.byomDeletedToast(profile.displayName))
                    },
                )

                if (BuildConfig.ALLOW_SIDELOAD_EXTERNAL_STORAGE) {
                    var extPath by remember(state.customExternalModelDir) {
                        mutableStateOf(state.customExternalModelDir)
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = strings.sideloadExternalFolderTitle,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            OutlinedTextField(
                                value = extPath,
                                onValueChange = { extPath = it },
                                label = { Text(strings.sideloadExternalFolderLabel) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(onClick = {
                                vm.setCustomExternalDir(extPath)
                                onToast(strings.sideloadUpdatedExternalToast)
                            }) {
                                Text(strings.sideloadScanExternalBtn)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCustomModelDialog) {
        LoadCustomModelDialog(
            state = state,
            vm = vm,
            onRequestNotifications = onRequestNotifications,
            onCopyText = { label, text ->
                clipboard.nativeClipboard.setPrimaryClip(ClipData.newPlainText(label, text))
                onToast(strings.copiedItemToast(label))
            },
            onToast = onToast,
            onDismiss = { showCustomModelDialog = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HarmonyThreePackCard(
    packId: HarmonyPackId,
    icon: ImageVector,
    title: String,
    subtitle: String,
    required: Boolean,
    sizeLabel: String,
    progress: HarmonyPackProgress,
    unavailableBadge: String? = null,
    unavailableNotice: String? = null,
    onDownloadOrResume: () -> Unit,
    onPause: () -> Unit,
    onRemove: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val isPackDownloading = progress.status == HarmonyPackStatus.DOWNLOADING
    val isPackQueued = progress.status == HarmonyPackStatus.QUEUED
    val isInstalled = progress.status == HarmonyPackStatus.INSTALLED
    val isPartial = progress.status == HarmonyPackStatus.PAUSED_PARTIAL

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(
            width = if (isInstalled) 1.5.dp else 1.dp,
            color = when {
                isInstalled -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.65f)
                isPackDownloading || isPackQueued -> MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                else -> MaterialTheme.colorScheme.outlineVariant
            },
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (isInstalled) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Surface(
                            color = if (required) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Text(
                                text = if (required) strings.packBadgeRequired else strings.packBadgeOptional,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = if (required) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Text(
                                text = isolateLtr(sizeLabel),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                        if (unavailableBadge != null) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Text(
                                    text = unavailableBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (isInstalled) {
                            Surface(
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Text(
                                    text = strings.packBadgeInstalled,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
            }

            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (isPackDownloading) {
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                )
                val speedMb = progress.speedBps / (1024.0 * 1024.0)
                val etaText = formatDownloadEta(progress.etaSeconds, isArabic = strings.isArabic)
                val etaSuffix = if (etaText.isNotEmpty()) " · $etaText" else ""
                Text(
                    text = if (strings.isArabic) {
                        "جارٍ التنزيل… \u2066${progress.percent}% · ${String.format(Locale.US, "%.1f MB/s", speedMb)}\u2069$etaSuffix"
                    } else {
                        String.format(Locale.US, "Downloading… %d%% · %.1f MB/s%s", progress.percent, speedMb, etaSuffix)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                OutlinedButton(
                    onClick = onPause,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(strings.packActionPause)
                }
            } else if (isPackQueued) {
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                )
                Text(
                    text = if (progress.percent > 0) {
                        if (strings.isArabic) {
                            "${strings.packStatusQueuedLabel} · \u2066${progress.percent}%\u2069"
                        } else {
                            "${strings.packStatusQueuedLabel} · ${progress.percent}%"
                        }
                    } else {
                        strings.packStatusQueuedLabel
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = onPause,
                    shape = RoundedCornerShape(24.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(strings.packActionPause)
                }
            } else if (isInstalled) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = onRemove,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(strings.packActionRemove, color = MaterialTheme.colorScheme.error)
                    }
                }
            } else if (unavailableNotice != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = unavailableNotice,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
            } else {
                if (isPartial && progress.remainingBytes > 0L) {
                    val remLabel = HarmonyPackCatalog.formatPackGib(progress.remainingBytes)
                    Text(
                        text = if (strings.isArabic) {
                            "متوقف مؤقتاً · المتبقي ${isolateLtr(remLabel)}"
                        } else {
                            "Paused · $remLabel remaining"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                val actionText = if (isPartial) strings.packActionResume else strings.packActionDownload
                val displaySize = if (isPartial && progress.remainingBytes > 0L) {
                    "~${HarmonyPackCatalog.formatPackGib(progress.remainingBytes)}"
                } else {
                    sizeLabel
                }
                if (packId == HarmonyPackId.CORE_AI) {
                    Button(
                        onClick = onDownloadOrResume,
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("$actionText (${isolateLtr(displaySize)})")
                    }
                } else {
                    OutlinedButton(
                        onClick = onDownloadOrResume,
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("$actionText (${isolateLtr(displaySize)})")
                    }
                }
            }
        }
    }
}

internal fun computeLiveStorageUsedBytes(
    summaryUsedBytes: Long,
    localFiles: List<LocalModelFile>,
    downloads: Map<String, DownloadUiState>,
): Long {
    val active = downloads.values.filter { it.state == "RUNNING" || it.state == "ENQUEUED" }
    if (active.isEmpty()) return summaryUsedBytes.coerceAtLeast(0L)
    val partialSizesByName = localFiles
        .filter { it.isPartial }
        .associate { it.file.name.removeSuffix(".part") to it.sizeBytes.coerceAtLeast(0L) }
    val completeNames = localFiles
        .filter { !it.isPartial }
        .map { it.file.name }
        .toSet()
    var liveDelta = 0L
    for (dl in active) {
        if (dl.filename in completeNames) continue
        val recordedPartial = partialSizesByName[dl.filename] ?: 0L
        val currentDone = dl.bytesDone.coerceAtLeast(0L)
        if (currentDone > recordedPartial) {
            liveDelta += (currentDone - recordedPartial)
        }
    }
    return (summaryUsedBytes.coerceAtLeast(0L) + liveDelta).coerceAtLeast(0L)
}

internal fun sanitizeManifestNotice(raw: String, isArabic: Boolean): String {
    val t = raw.trim()
    val isNetException = t.contains("UnknownHostException", ignoreCase = true) ||
        t.contains("Unable to resolve host", ignoreCase = true) ||
        t.contains("ConnectException", ignoreCase = true) ||
        t.contains("SocketTimeoutException", ignoreCase = true) ||
        t.contains("No address associated with hostname", ignoreCase = true) ||
        t.contains("IOException", ignoreCase = true) ||
        t.contains("Offline or unreachable", ignoreCase = true)
    if (isNetException) {
        return if (isArabic) {
            "وضع عدم الاتصال — يتم استخدام قائمة الحزم المدمجة الموثّقة."
        } else {
            "Offline — using verified built-in catalog."
        }
    }
    if (t.contains("using built-in catalog", ignoreCase = true)) {
        val httpCode = Regex("""HTTP\s+(\d{3})""", RegexOption.IGNORE_CASE).find(t)?.groupValues?.getOrNull(1)
        return if (isArabic) {
            if (httpCode != null) {
                "تعذّر تحديث الفهرس (\u2066HTTP $httpCode\u2069) — يتم استخدام القائمة المدمجة الموثّقة."
            } else {
                "يتم استخدام قائمة الحزم المدمجة الموثّقة."
            }
        } else {
            if (httpCode != null) {
                "Manifest sync unavailable (HTTP $httpCode) — using verified built-in catalog."
            } else {
                "Using verified built-in catalog."
            }
        }
    }
    return t
}

internal fun formatModelsStorageSummary(usedGb: Double, freeGb: Double, isArabic: Boolean): String {
    val usedStr = isolateLtr(String.format(Locale.US, "%.1f\u00A0GB", usedGb))
    val freeStr = isolateLtr(String.format(Locale.US, "%.0f\u00A0GB", freeGb))
    return if (isArabic) {
        "$usedStr مستخدم · $freeStr متاح"
    } else {
        "$usedStr used · $freeStr free"
    }
}

internal fun friendlyArtifactTitle(artifact: ModelArtifact, isArabic: Boolean = false): String = when (artifact.role) {
    ModelRole.TRUNK -> when (artifact.generation) {
        ModelGeneration.V8 -> if (isArabic) "نواة الذكاء الاصطناعي \u2066Qwen4 (V8)\u2069" else "Qwen4 AI Core (Harmony V8)"
        ModelGeneration.V7 -> if (isArabic) "نواة الذكاء الاصطناعي \u2066Qwen4 (V7 · 11.21 GiB)\u2069" else "Qwen4 AI Core (V7 FITQ2 · 11.21 GiB)"
        ModelGeneration.V6B -> if (isArabic) "نواة الذكاء الاصطناعي \u2066Qwen4 (V6-B · 11.33 GiB)\u2069" else "Qwen4 AI Core (V6-B · 11.33 GiB)"
        ModelGeneration.V5A -> if (isArabic) "نواة الذكاء الاصطناعي \u2066Qwen4 (V5-A)\u2069" else "Qwen4 AI Core (V5-A)"
        else -> if (isArabic) "نواة الذكاء الاصطناعي \u2066Qwen4\u2069" else "Qwen4 AI Core"
    }
    ModelRole.ENGRAM -> if (artifact.filename.substringBeforeLast('.').contains("q4", ignoreCase = true)) {
        if (isArabic) "الذاكرة المعرفية · \u206610 GB\u2069 (موصى به)" else "Knowledge Memory · 10 GB (Recommended)"
    } else {
        if (isArabic) "الذاكرة المعرفية · \u206620 GB\u2069 (أعلى دقة)" else "Knowledge Memory · 20 GB (Max Quality)"
    }
    ModelRole.VISION -> if (isArabic) "رؤية الكاميرا والصور" else "Camera & Photo Vision"
    ModelRole.DFLASH2 -> {
        val fn = artifact.filename.lowercase()
        when {
            fn.contains("dfly2") && fn.contains("aktor") -> if (isArabic) "مسرّع الاستجابة · \u2066DFly2 Aktor 5L\u2069" else "Speed Booster · DFly2 Aktor 5L"
            fn.contains("dfly2") -> if (isArabic) "مسرّع الاستجابة · \u2066DFly2 Primary (32K–128K)\u2069" else "Speed Booster · DFly2 Primary (32K–128K)"
            fn.contains("hmx") || fn.contains("fitq_t4") -> if (isArabic) "مسرّع الاستجابة · \u2066DFlash2 HMX\u2069" else "Speed Booster · DFlash2 HMX"
            artifact.generation == ModelGeneration.V8 -> if (isArabic) "مسرّع الاستجابة · \u2066DFlash2 V8\u2069" else "Speed Booster · DFlash2 V8 (EN+AR)"
            artifact.generation == ModelGeneration.V7 -> if (isArabic) "مسرّع الاستجابة · \u2066DFlash2 V7\u2069 (عربي+إنجليزي)" else "Speed Booster · DFlash2 V7 (EN+AR)"
            artifact.generation == ModelGeneration.V6B -> if (isArabic) "مسرّع الاستجابة · \u2066DFlash2 Swift\u2069" else "Speed Booster · DFlash2 Swift"
            artifact.generation == ModelGeneration.V5A -> if (isArabic) "مسرّع الاستجابة · \u2066DFlash2 (V5-A)\u2069" else "Speed Booster · DFlash2 (V5-A)"
            artifact.generation == ModelGeneration.V4 -> if (isArabic) "مسرّع الاستجابة · \u2066DFlash2 (V4)\u2069" else "Speed Booster · DFlash2 (V4)"
            else -> if (isArabic) "مسرّع الاستجابة · ${artifact.name}" else "Speed Booster · ${artifact.name}"
        }
    }
    ModelRole.OVERLAY -> when {
        artifact.filename.contains("lm_head", ignoreCase = true) ->
            if (isArabic) "طبقة تسريع \u20662-Bit FWHT-128 LM-Head\u2069" else "2-Bit FWHT-128 LM-Head Overlay"
        artifact.generation == ModelGeneration.V6B -> if (isArabic) "الوضع السريع \u2066(V6-B)\u2069" else "Swift Reasoning Mode (V6-B)"
        else -> if (isArabic) "الوضع السريع" else "Swift Reasoning Mode"
    }
    ModelRole.TOKENIZER -> if (isArabic) "محلّل اللغة (\u2066Tokenizer\u2069)" else "Language Tokenizer"
    ModelRole.OCR_PACK -> if (isArabic) "حزمة ورقة التراثية \u2066H=96\u2069 للقراءة العربية" else "Waraqa Turath H=96 Classical Arabic OCR"
    ModelRole.QURAN_DB -> if (isArabic) "قاعدة التحقق القرآني العثماني (\u2066HQUR\u2069)" else "Canonical Hafs Uthmani Quran Verifier DB"
    ModelRole.WARMSEED -> if (isArabic) "بذرة تسريع الذاكرة (\u2066PLE Warm-Seed\u2069)" else "Engram PLE Warm-Seed"
    ModelRole.PROFILE -> if (artifact.filename.endsWith(".q4vp", ignoreCase = true)) {
        if (isArabic) "جدول المفردات السريع (\u2066FR-Spec 64K\u2069)" else "FR-Spec Stratified Vocab Permutation (64K)"
    } else {
        artifact.name
    }
    else -> artifact.name
}

internal fun formatDownloadEta(etaSeconds: Long, isArabic: Boolean = false): String {
    if (etaSeconds < 0L) return ""
    val totalMinutes = etaSeconds / 60L
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    val seconds = etaSeconds % 60L
    if (isArabic) {
        // Keep Arabic unit letters (س / د / ث) outside Unicode LRI so UAX #9 BiDi never scrambles
        // "7س 40د" into "س 40د7" on Android (#210).
        return when {
            hours > 0L -> "متبقي $hours س $minutes د"
            totalMinutes > 0L -> "متبقي $totalMinutes د $seconds ث"
            else -> "متبقي $seconds ث"
        }
    }
    return when {
        hours > 0L -> "${hours}h ${minutes}m left"
        totalMinutes > 0L -> "${totalMinutes}m ${seconds}s left"
        else -> "${seconds}s left"
    }
}

private fun formatBytes(bytes: Long, isArabic: Boolean = false): String {
    if (bytes <= 0L) return if (isArabic) "قيد التحديد" else "pending"
    val gib = bytes / (1024.0 * 1024.0 * 1024.0)
    if (gib >= 1.0) return isolateLtr(String.format(Locale.US, "%.1f GB", gib))
    val mib = bytes / (1024.0 * 1024.0)
    if (mib >= 1.0) return isolateLtr(String.format(Locale.US, "%.0f MB", mib))
    return isolateLtr("${bytes / 1024L} KB")
}

@OptIn(ExperimentalLayoutApi::class)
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
    val strings = LocalAppStrings.current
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
                        text = strings.byomCardTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = strings.byomCardSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = Icons.Default.Lock,
                    contentDescription = strings.lockedEngineDesc,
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
                    text = strings.byomBannerText(activeCustom?.displayName),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (activeCustom != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Button(onClick = onOpenLoadDialog) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(strings.byomLoadCustomBtn)
                }
                if (activeCustom != null) {
                    OutlinedButton(onClick = onSwitchToOfficial) {
                        Text(strings.byomUseOfficialBtn)
                    }
                }
            }

            if (profiles.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outline)
                profiles.forEach { profile ->
                    val isActive = profile.id == activeCustomProfileId
                    val engramSummary = when {
                        profile.useOfficialEngram -> strings.byomOfficialEngram
                        profile.engramBadge.isNotBlank() -> profile.engramBadge
                        profile.engramPath.isNotBlank() -> SafZeroCopyByomMount.displayNameForPath(profile.engramPath)
                        else -> strings.byomNoEngram
                    }
                    val tokSummary = if (profile.useOfficialTokenizer) {
                        strings.byomOfficialTokenizer
                    } else {
                        SafZeroCopyByomMount.displayNameForPath(profile.tokenizerPath)
                    }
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
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.weight(1f, fill = false)) {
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
                                        text = if (profile.hasZeroCopySafMount) {
                                            "${profile.effectiveTrunkLabel()} · ${strings.byomZeroCopyBadge}"
                                        } else {
                                            profile.effectiveTrunkLabel()
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (isActive) {
                                        OutlinedButton(onClick = {}, enabled = false) {
                                            Text(strings.byomActiveBtn)
                                        }
                                    } else {
                                        Button(onClick = { onActivateProfile(profile) }) {
                                            Text(strings.byomUseBtn)
                                        }
                                    }
                                    IconButton(
                                        onClick = { onDeleteProfile(profile) },
                                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = strings.deleteCustomProfileDesc,
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                            }
                            if (isActive && engineRunning) {
                                Text(
                                    text = strings.byomRestartHint,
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
    val strings = LocalAppStrings.current
    val dialogScope = rememberCoroutineScope()
    val draftProfileId = rememberSaveable { CustomModelProfile.newProfileId() }
    var profileName by rememberSaveable { mutableStateOf("") }
    // Strictly opt-in (default OFF) so standard Copy Import stays the safe universal Play default.
    var mountZeroCopySaf by rememberSaveable { mutableStateOf(false) }
    var newlyTakenDraftUris by rememberSaveable { mutableStateOf(listOf<String>()) }

    var trunkPath by rememberSaveable { mutableStateOf("") }
    var trunkDisplayName by rememberSaveable { mutableStateOf("") }
    var trunkUrl by rememberSaveable { mutableStateOf("") }
    var trunkValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var useOfficialEngram by rememberSaveable { mutableStateOf(true) }
    var engramPath by rememberSaveable { mutableStateOf("") }
    var engramUrl by rememberSaveable { mutableStateOf("") }
    var engramValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var useOfficialTokenizer by rememberSaveable { mutableStateOf(true) }
    var tokenizerPath by rememberSaveable { mutableStateOf("") }
    var tokenizerValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var drafterPath by rememberSaveable { mutableStateOf("") }
    var drafterValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var overlayPath by rememberSaveable { mutableStateOf("") }
    var overlayValidation by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }

    var pendingPickRoleName by rememberSaveable { mutableStateOf(ModelRole.TRUNK.name) }
    var ggufAlert by remember { mutableStateOf<HarmonyBinaryValidator.ValidationResult?>(null) }
    var engineLockError by remember { mutableStateOf<String?>(null) }
    var validatingSave by remember { mutableStateOf(false) }

    fun activeDraftContentUris(
        nextTrunk: String = trunkPath,
        nextUseOfficialEngram: Boolean = useOfficialEngram,
        nextEngram: String = engramPath,
        nextUseOfficialTokenizer: Boolean = useOfficialTokenizer,
        nextTokenizer: String = tokenizerPath,
        nextDrafter: String = drafterPath,
    ): Set<String> = buildSet {
        if (SafZeroCopyByomMount.isContentUri(nextTrunk)) add(nextTrunk.trim())
        if (!nextUseOfficialEngram && SafZeroCopyByomMount.isContentUri(nextEngram)) add(nextEngram.trim())
        if (!nextUseOfficialTokenizer && SafZeroCopyByomMount.isContentUri(nextTokenizer)) add(nextTokenizer.trim())
        if (SafZeroCopyByomMount.isContentUri(nextDrafter)) add(nextDrafter.trim())
    }

    fun pruneUnusedDraftGrants(kept: Set<String>) {
        if (newlyTakenDraftUris.isEmpty()) return
        val unused = newlyTakenDraftUris.filter { it !in kept }.toSet()
        if (unused.isNotEmpty()) {
            vm.releaseUnreferencedDraftSafGrants(candidateUris = unused, keptUris = kept)
            newlyTakenDraftUris = newlyTakenDraftUris.filter { it in kept }
        }
    }

    fun dismissAndReleaseDraftGrants() {
        if (newlyTakenDraftUris.isNotEmpty()) {
            vm.releaseUnreferencedDraftSafGrants(
                candidateUris = newlyTakenDraftUris.toSet(),
                keptUris = emptySet(),
            )
            newlyTakenDraftUris = emptyList()
        }
        onDismiss()
    }

    fun applyValidation(
        role: ModelRole,
        resolvedPath: String?,
        displayLabel: String?,
        res: HarmonyBinaryValidator.ValidationResult,
        newlyPersistedGrant: Boolean = false,
    ) {
        engineLockError = if (res.isBlockedEngineBinary) res.errorMessage else null
        if (res.isRawGguf) {
            ggufAlert = res
        } else if (res.valid) {
            ggufAlert = null
        }
        if (newlyPersistedGrant && !resolvedPath.isNullOrBlank() && res.valid && SafZeroCopyByomMount.isContentUri(resolvedPath)) {
            val normalized = resolvedPath.trim()
            if (normalized !in newlyTakenDraftUris) {
                newlyTakenDraftUris = newlyTakenDraftUris + normalized
            }
        }
        var nextTrunk = trunkPath
        var nextEngram = engramPath
        var nextTok = tokenizerPath
        var nextDraft = drafterPath
        when (role) {
            ModelRole.TRUNK -> {
                trunkValidation = res
                if (!resolvedPath.isNullOrBlank() && res.valid) {
                    trunkPath = resolvedPath
                    nextTrunk = resolvedPath
                    val cleanLabel = displayLabel?.takeIf { it.isNotBlank() }
                        ?: SafZeroCopyByomMount.displayNameForPath(resolvedPath)
                    trunkDisplayName = cleanLabel
                    if (profileName.isBlank()) {
                        profileName = cleanLabel.substringBeforeLast('.')
                    }
                }
            }
            ModelRole.ENGRAM -> {
                engramValidation = res
                if (!resolvedPath.isNullOrBlank() && res.valid) {
                    engramPath = resolvedPath
                    nextEngram = resolvedPath
                }
            }
            ModelRole.TOKENIZER -> {
                tokenizerValidation = res
                if (!resolvedPath.isNullOrBlank() && res.valid) {
                    tokenizerPath = resolvedPath
                    nextTok = resolvedPath
                }
            }
            ModelRole.DFLASH2 -> {
                drafterValidation = res
                if (!resolvedPath.isNullOrBlank() && res.valid) {
                    drafterPath = resolvedPath
                    nextDraft = resolvedPath
                }
            }
            ModelRole.OVERLAY -> {
                overlayValidation = res
                if (!resolvedPath.isNullOrBlank()) {
                    overlayPath = resolvedPath
                }
            }
            else -> Unit
        }
        pruneUnusedDraftGrants(
            activeDraftContentUris(
                nextTrunk = nextTrunk,
                nextEngram = nextEngram,
                nextTokenizer = nextTok,
                nextDrafter = nextDraft,
            ),
        )
    }

    val customSafPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val role = ModelRole.entries.firstOrNull { it.name == pendingPickRoleName } ?: ModelRole.TRUNK
            if (mountZeroCopySaf && SafZeroCopyByomMount.supportsZeroCopyMount(role)) {
                vm.mountCustomFileZeroCopyForDraft(uri, role) { mountedUri, displayName, newlyPersisted, res ->
                    applyValidation(role, mountedUri, displayName, res, newlyPersistedGrant = newlyPersisted)
                }
            } else {
                vm.importCustomFileForDraft(uri, draftProfileId, role) { file, res ->
                    applyValidation(role, file?.absolutePath, file?.name, res)
                }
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
        onDismissRequest = { dismissAndReleaseDraftGrants() },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(strings.byomDialogTitle, fontWeight = FontWeight.Bold)
                Text(
                    text = strings.byomDialogSubtitle,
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
                    Text(
                        text = prog,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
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
                                    text = strings.byomRawGgufTitle,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                            }
                            Text(
                                text = strings.byomRawGgufBody,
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
                                        strings.byomCopyRepackBtn,
                                        "${gguf.repackTrunkCommand}\n${gguf.repackEngramCommand}",
                                    )
                                },
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(strings.byomCopyRepackBtn, fontSize = 12.sp)
                            }
                        }
                    }
                }

                DynamicBidiInputScope(profileName) { inputDir ->
                    OutlinedTextField(
                        value = profileName,
                        onValueChange = { profileName = it },
                        textStyle = dynamicInputTextStyle(inputDir),
                        label = { Text(strings.byomProfileNameLabel) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(
                                value = mountZeroCopySaf,
                                role = Role.Switch,
                                onValueChange = { mountZeroCopySaf = it },
                            )
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = strings.byomZeroCopyMountTitle,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = strings.byomZeroCopyMountSubtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = mountZeroCopySaf, onCheckedChange = null)
                    }
                }

                CustomSlotSection(
                    title = strings.byomSlot1Title,
                    path = trunkPath,
                    onPathChange = {
                        trunkPath = it
                        trunkDisplayName = ""
                        trunkValidation = null
                        pruneUnusedDraftGrants(activeDraftContentUris(nextTrunk = it))
                    },
                    url = trunkUrl,
                    onUrlChange = { trunkUrl = it },
                    validation = trunkValidation,
                    onPickSaf = {
                        pendingPickRoleName = ModelRole.TRUNK.name
                        customSafPicker.launch(arrayOf("*/*"))
                    },
                    onValidatePath = {
                        val candidate = trunkPath.trim()
                        dialogScope.launch {
                            val res = withContext(Dispatchers.IO) {
                                vm.validateLocalCustomPath(candidate, ModelRole.TRUNK)
                            }
                            applyValidation(
                                ModelRole.TRUNK,
                                if (res.valid) candidate else null,
                                trunkDisplayName.ifBlank { SafZeroCopyByomMount.displayNameForPath(candidate) },
                                res,
                            )
                        }
                    },
                    onDownloadUrl = {
                        onRequestNotifications()
                        val dl = vm.enqueueCustomUrlDownload(trunkUrl, draftProfileId, ModelRole.TRUNK)
                        dl.onSuccess { dest ->
                            trunkPath = dest.absolutePath
                            trunkDisplayName = dest.name
                            trunkValidation = null
                            pruneUnusedDraftGrants(activeDraftContentUris(nextTrunk = dest.absolutePath))
                            onToast(strings.byomDownloadingToast(dest.name))
                        }.onFailure { err ->
                            trunkValidation = HarmonyBinaryValidator.ValidationResult(
                                valid = false,
                                errorMessage = strings.localizeByomUrlValidationError(err.message),
                            )
                        }
                    },
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = useOfficialEngram,
                            role = Role.Switch,
                            onValueChange = { enabled ->
                                useOfficialEngram = enabled
                                pruneUnusedDraftGrants(activeDraftContentUris(nextUseOfficialEngram = enabled))
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(strings.byomSlot2Title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = strings.byomSlot2Subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = useOfficialEngram, onCheckedChange = null)
                }
                if (!useOfficialEngram) {
                    CustomSlotSection(
                        title = strings.byomSlot2CustomTitle,
                        path = engramPath,
                        onPathChange = {
                            engramPath = it
                            engramValidation = null
                            pruneUnusedDraftGrants(activeDraftContentUris(nextEngram = it))
                        },
                        url = engramUrl,
                        onUrlChange = { engramUrl = it },
                        validation = engramValidation,
                        onPickSaf = {
                            pendingPickRoleName = ModelRole.ENGRAM.name
                            customSafPicker.launch(arrayOf("*/*"))
                        },
                        onValidatePath = {
                            val candidate = engramPath.trim()
                            dialogScope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    vm.validateLocalCustomPath(candidate, ModelRole.ENGRAM)
                                }
                                applyValidation(
                                    ModelRole.ENGRAM,
                                    if (res.valid) candidate else null,
                                    SafZeroCopyByomMount.displayNameForPath(candidate),
                                    res,
                                )
                            }
                        },
                        onDownloadUrl = {
                            onRequestNotifications()
                            val dl = vm.enqueueCustomUrlDownload(engramUrl, draftProfileId, ModelRole.ENGRAM)
                            dl.onSuccess { dest ->
                                engramPath = dest.absolutePath
                                engramValidation = null
                                pruneUnusedDraftGrants(activeDraftContentUris(nextEngram = dest.absolutePath))
                                onToast(strings.byomDownloadingToast(dest.name))
                            }.onFailure { err ->
                                engramValidation = HarmonyBinaryValidator.ValidationResult(
                                    valid = false,
                                    errorMessage = strings.localizeByomUrlValidationError(err.message),
                                )
                            }
                        },
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = useOfficialTokenizer,
                            role = Role.Switch,
                            onValueChange = { enabled ->
                                useOfficialTokenizer = enabled
                                pruneUnusedDraftGrants(activeDraftContentUris(nextUseOfficialTokenizer = enabled))
                            },
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(strings.byomSlot3Title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = strings.byomSlot3Subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = useOfficialTokenizer, onCheckedChange = null)
                }
                if (!useOfficialTokenizer) {
                    CustomSlotSection(
                        title = strings.byomSlot3CustomTitle,
                        path = tokenizerPath,
                        onPathChange = {
                            tokenizerPath = it
                            tokenizerValidation = null
                            pruneUnusedDraftGrants(activeDraftContentUris(nextTokenizer = it))
                        },
                        url = "",
                        onUrlChange = null,
                        validation = tokenizerValidation,
                        onPickSaf = {
                            pendingPickRoleName = ModelRole.TOKENIZER.name
                            customSafPicker.launch(arrayOf("*/*"))
                        },
                        onValidatePath = {
                            val candidate = tokenizerPath.trim()
                            dialogScope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    vm.validateLocalCustomPath(candidate, ModelRole.TOKENIZER)
                                }
                                applyValidation(
                                    ModelRole.TOKENIZER,
                                    if (res.valid) candidate else null,
                                    SafZeroCopyByomMount.displayNameForPath(candidate),
                                    res,
                                )
                            }
                        },
                        onDownloadUrl = null,
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outline)

                CustomSlotSection(
                    title = strings.byomSlot4Title,
                    path = drafterPath,
                    onPathChange = {
                        drafterPath = it
                        drafterValidation = null
                        pruneUnusedDraftGrants(activeDraftContentUris(nextDrafter = it))
                    },
                    url = "",
                    onUrlChange = null,
                    validation = drafterValidation,
                    onPickSaf = {
                        pendingPickRoleName = ModelRole.DFLASH2.name
                        customSafPicker.launch(arrayOf("*/*"))
                    },
                    onValidatePath = {
                        val candidate = drafterPath.trim()
                        dialogScope.launch {
                            val res = withContext(Dispatchers.IO) {
                                vm.validateLocalCustomPath(candidate, ModelRole.DFLASH2)
                            }
                            applyValidation(
                                ModelRole.DFLASH2,
                                if (res.valid) candidate else null,
                                SafZeroCopyByomMount.displayNameForPath(candidate),
                                res,
                            )
                        }
                    },
                    onDownloadUrl = null,
                )

                CustomSlotSection(
                    title = strings.byomSlot5Title,
                    path = overlayPath,
                    onPathChange = {
                        overlayPath = it
                        overlayValidation = null
                    },
                    url = "",
                    onUrlChange = null,
                    validation = overlayValidation,
                    onPickSaf = {
                        pendingPickRoleName = ModelRole.OVERLAY.name
                        customSafPicker.launch(arrayOf("*/*"))
                    },
                    onValidatePath = {
                        val candidate = overlayPath.trim()
                        dialogScope.launch {
                            val res = withContext(Dispatchers.IO) {
                                vm.validateLocalCustomPath(candidate, ModelRole.OVERLAY)
                            }
                            applyValidation(
                                ModelRole.OVERLAY,
                                if (res.valid) candidate else null,
                                SafZeroCopyByomMount.displayNameForPath(candidate),
                                res,
                            )
                        }
                    },
                    onDownloadUrl = null,
                )
                if (mountZeroCopySaf) {
                    Text(
                        text = strings.byomZeroCopyOverlayCopyNote,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canSave && !validatingSave,
                onClick = {
                    val trimmedTrunk = trunkPath.trim()
                    val trimmedEngram = engramPath.trim()
                    val trimmedTok = tokenizerPath.trim()
                    val trimmedDraft = drafterPath.trim()
                    val trimmedOverlay = overlayPath.trim()
                    validatingSave = true
                    dialogScope.launch {
                        try {
                            val recheckTrunk = withContext(Dispatchers.IO) {
                                vm.validateLocalCustomPath(trimmedTrunk, ModelRole.TRUNK)
                            }
                            applyValidation(
                                ModelRole.TRUNK,
                                if (recheckTrunk.valid) trimmedTrunk else null,
                                trunkDisplayName.ifBlank { SafZeroCopyByomMount.displayNameForPath(trimmedTrunk) },
                                recheckTrunk,
                            )
                            if (!recheckTrunk.valid) return@launch

                            if (!useOfficialEngram && trimmedEngram.isNotBlank()) {
                                val recheckEngram = withContext(Dispatchers.IO) {
                                    vm.validateLocalCustomPath(trimmedEngram, ModelRole.ENGRAM)
                                }
                                applyValidation(
                                    ModelRole.ENGRAM,
                                    if (recheckEngram.valid) trimmedEngram else null,
                                    SafZeroCopyByomMount.displayNameForPath(trimmedEngram),
                                    recheckEngram,
                                )
                                if (!recheckEngram.valid) return@launch
                            }
                            if (!useOfficialTokenizer && trimmedTok.isNotBlank()) {
                                val recheckTok = withContext(Dispatchers.IO) {
                                    vm.validateLocalCustomPath(trimmedTok, ModelRole.TOKENIZER)
                                }
                                applyValidation(
                                    ModelRole.TOKENIZER,
                                    if (recheckTok.valid) trimmedTok else null,
                                    SafZeroCopyByomMount.displayNameForPath(trimmedTok),
                                    recheckTok,
                                )
                                if (!recheckTok.valid) return@launch
                            }
                            if (trimmedDraft.isNotBlank()) {
                                val recheckDraft = withContext(Dispatchers.IO) {
                                    vm.validateLocalCustomPath(trimmedDraft, ModelRole.DFLASH2)
                                }
                                applyValidation(
                                    ModelRole.DFLASH2,
                                    if (recheckDraft.valid) trimmedDraft else null,
                                    SafZeroCopyByomMount.displayNameForPath(trimmedDraft),
                                    recheckDraft,
                                )
                                if (!recheckDraft.valid) return@launch
                            }
                            if (trimmedOverlay.isNotBlank()) {
                                val recheckOverlay = withContext(Dispatchers.IO) {
                                    vm.validateLocalCustomPath(trimmedOverlay, ModelRole.OVERLAY)
                                }
                                applyValidation(
                                    ModelRole.OVERLAY,
                                    if (recheckOverlay.valid) trimmedOverlay else null,
                                    SafZeroCopyByomMount.displayNameForPath(trimmedOverlay),
                                    recheckOverlay,
                                )
                                if (!recheckOverlay.valid) return@launch
                            }

                            val resolvedLabel = trunkDisplayName.ifBlank {
                                SafZeroCopyByomMount.displayNameForPath(trimmedTrunk)
                            }
                            val cleanName = profileName.trim().ifBlank {
                                resolvedLabel.substringBeforeLast('.').ifBlank { "Custom Model" }
                            }
                            val profile = CustomModelProfile(
                                id = draftProfileId,
                                displayName = cleanName,
                                trunkPath = trimmedTrunk,
                                engramPath = if (useOfficialEngram) "" else trimmedEngram,
                                useOfficialEngram = useOfficialEngram,
                                tokenizerPath = if (useOfficialTokenizer) "" else trimmedTok,
                                useOfficialTokenizer = useOfficialTokenizer,
                                drafterPath = trimmedDraft,
                                overlayPath = trimmedOverlay,
                                trunkBadge = recheckTrunk.badgeLabel.ifBlank { strings.byomDefaultTrunkBadge },
                                engramBadge = engramValidation?.badgeLabel.orEmpty(),
                                trunkDisplayName = resolvedLabel,
                            )
                            vm.saveCustomProfile(profile, activate = true)
                            if (newlyTakenDraftUris.isNotEmpty()) {
                                val keptOnSave = profile.allSlotPaths()
                                    .filter { SafZeroCopyByomMount.isContentUri(it) }
                                    .map { it.trim() }
                                    .toSet()
                                vm.releaseUnreferencedDraftSafGrants(
                                    candidateUris = newlyTakenDraftUris.toSet(),
                                    keptUris = keptOnSave,
                                )
                                newlyTakenDraftUris = emptyList()
                            }
                            onToast(strings.byomActivatedToast(profile.displayName))
                            onDismiss()
                        } finally {
                            validatingSave = false
                        }
                    }
                },
            ) {
                Text(strings.byomSaveActivateBtn)
            }
        },
        dismissButton = {
            TextButton(onClick = { dismissAndReleaseDraftGrants() }) {
                Text(strings.cancelLabel)
            }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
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
    val strings = LocalAppStrings.current
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedButton(onClick = onPickSaf) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(strings.byomPickFileBtn, fontSize = 12.sp)
            }
            if (path.isNotBlank()) {
                OutlinedButton(onClick = onValidatePath) {
                    Icon(Icons.Default.VerifiedUser, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(strings.byomVerifyPathBtn, fontSize = 12.sp)
                }
            }
        }
        OutlinedTextField(
            value = path,
            onValueChange = onPathChange,
            label = { Text(strings.byomLocalPathLabel) },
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
                    label = { Text(strings.byomDirectUrlLabel) },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = onDownloadUrl,
                    enabled = url.isNotBlank(),
                ) {
                    Icon(
                        Icons.Default.CloudDownload,
                        contentDescription = strings.byomDownloadUrlDesc,
                        modifier = Modifier.size(16.dp),
                    )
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
