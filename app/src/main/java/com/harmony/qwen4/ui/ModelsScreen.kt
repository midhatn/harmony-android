// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.data.NetworkMonitor
import com.harmony.qwen4.data.NetworkStatus
import com.harmony.qwen4.data.rememberLiveNetworkStatus
import com.harmony.qwen4.models.AudioModelCatalog
import com.harmony.qwen4.models.CustomModelProfile
import com.harmony.qwen4.models.HarmonyBinaryValidator
import com.harmony.qwen4.models.ImageModelCatalog
import com.harmony.qwen4.models.ImageModelPack
import com.harmony.qwen4.models.ModelArtifact
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelGeneration
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole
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

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ModelsScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
    onBack: () -> Unit = {},
) {
    var showCellularConfirm by rememberSaveable { mutableStateOf(false) }
    var showMobileDataDownloadConfirm by rememberSaveable { mutableStateOf(false) }
    var pendingMobileDataArtifactId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingMobileDataCoreBundle by rememberSaveable { mutableStateOf(false) }
    var pendingMobileDataImageStudio by rememberSaveable { mutableStateOf(false) }
    var pendingMobileDataImagePackId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingMobileDataSizeLabel by rememberSaveable { mutableStateOf("~23.4 GiB (25.1 GB)") }
    var pendingDeletion by remember { mutableStateOf<PendingModelDeletion?>(null) }
    var showCustomModelDialog by rememberSaveable { mutableStateOf(false) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var showMoreImagePacks by rememberSaveable { mutableStateOf(false) }
    val strings = LocalAppStrings.current
    val isDark = LocalHarmonyDarkTheme.current
    val networkStatus = rememberLiveNetworkStatus()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val requestArtifactDownload: (ModelArtifact) -> Unit = { art ->
        if (networkStatus == NetworkStatus.OFFLINE) {
            onToast(strings.offlineDownloadBlockedToast)
        } else if (NetworkMonitor.shouldConfirmMobileDataDownload(networkStatus, art.sizeBytes)) {
            pendingMobileDataArtifactId = art.id
            pendingMobileDataCoreBundle = false
            pendingMobileDataImageStudio = false
            pendingMobileDataImagePackId = null
            pendingMobileDataSizeLabel = NetworkMonitor.formatApproximateDownloadSize(art.sizeBytes)
            showMobileDataDownloadConfirm = true
        } else {
            onRequestNotifications()
            vm.startArtifactDownload(art)
            val label = friendlyArtifactTitle(art, strings.isArabic)
            onToast(if (strings.isArabic) "جارٍ تنزيل $label…" else "Downloading $label…")
        }
    }

    val defaultImagePack = remember { ImageModelCatalog.defaultOfficialPack() }
    val defaultImagePackGb = remember(defaultImagePack) { ImageModelCatalog.formatPackSizeGb(defaultImagePack.totalDiskBytes) }

    val requestImagePackDownload: (ImageModelPack) -> Unit = { pack ->
        val packGb = ImageModelCatalog.formatPackSizeGb(pack.totalDiskBytes)
        if (networkStatus == NetworkStatus.OFFLINE) {
            onToast(strings.offlineDownloadBlockedToast)
        } else if (NetworkMonitor.shouldConfirmMobileDataDownload(networkStatus, pack.totalDiskBytes)) {
            pendingMobileDataArtifactId = null
            pendingMobileDataCoreBundle = false
            pendingMobileDataImageStudio = true
            pendingMobileDataImagePackId = pack.id
            pendingMobileDataSizeLabel = "~$packGb"
            showMobileDataDownloadConfirm = true
        } else {
            onRequestNotifications()
            onToast(vm.startOptionalImagePackDownload(pack))
        }
    }

    val requestImageStudioDownload: () -> Unit = {
        if (networkStatus == NetworkStatus.OFFLINE) {
            onToast(strings.offlineDownloadBlockedToast)
        } else if (NetworkMonitor.shouldConfirmMobileDataDownload(networkStatus, defaultImagePack.totalDiskBytes)) {
            pendingMobileDataArtifactId = null
            pendingMobileDataCoreBundle = false
            pendingMobileDataImageStudio = true
            pendingMobileDataImagePackId = defaultImagePack.id
            pendingMobileDataSizeLabel = "~$defaultImagePackGb"
            showMobileDataDownloadConfirm = true
        } else {
            onRequestNotifications()
            onToast(vm.startOptionalImagePackDownload(defaultImagePack))
        }
    }

    val requestCoreBundleDownload: () -> Unit = {
        if (networkStatus == NetworkStatus.OFFLINE) {
            onToast(strings.offlineDownloadBlockedToast)
        } else if (networkStatus == NetworkStatus.CELLULAR_OR_METERED || vm.isActiveNetworkMetered()) {
            pendingMobileDataArtifactId = null
            pendingMobileDataCoreBundle = true
            pendingMobileDataImageStudio = false
            pendingMobileDataImagePackId = null
            pendingMobileDataSizeLabel = "~23.4 GiB (25.1 GB)"
            showMobileDataDownloadConfirm = true
        } else {
            onRequestNotifications()
            vm.startRecommendedDownload(preferMaxQuality = false)
            onToast(if (strings.isArabic) "جارٍ تنزيل الحزمة الأساسية لـ Qwen4…" else "Downloading Qwen4 offline core suite…")
        }
    }
    val safPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            vm.importModelFromSaf(uri)
        }
    }

    // Dedicated BYOM .q4img SAF importer (validates Q4IM header on Dispatchers.IO; never opens LLM dialog!)
    val byomImagePackPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val (ok, msg) = withContext(Dispatchers.IO) {
                    runCatching {
                        val cr = context.contentResolver
                        var rawName = "custom_byom_${System.currentTimeMillis()}.q4img"
                        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) {
                                val col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (col >= 0) {
                                    val candidate = c.getString(col).orEmpty().trim()
                                    if (candidate.isNotBlank()) rawName = candidate
                                }
                            }
                        }
                        val safeBase = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
                        val finalName = if (safeBase.endsWith(".q4img", ignoreCase = true)) safeBase else "$safeBase.q4img"
                        val dir = ImageModelCatalog.imageModelsDir(context)
                        val tmpFile = File(dir, "$finalName.importing.tmp")
                        val destFile = File(dir, finalName)
                        cr.openInputStream(uri)?.use { input ->
                            tmpFile.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                        } ?: return@runCatching false to (
                            if (strings.isArabic) "تعذر قراءة الملف المحدد" else "Could not open selected .q4img file"
                        )
                        val validation = ImageModelCatalog.validateByomPack(tmpFile)
                        if (!validation.valid) {
                            tmpFile.delete()
                            return@runCatching false to validation.errorMessage.ifBlank {
                                if (strings.isArabic) "ملف .q4img غير صالح" else "Invalid .q4img pack header"
                            }
                        }
                        if (destFile.exists()) destFile.delete()
                        if (!tmpFile.renameTo(destFile)) {
                            tmpFile.copyTo(destFile, overwrite = true)
                            tmpFile.delete()
                        }
                        true to (
                            if (strings.isArabic) {
                                "تم استيراد حزمة الصور \u2066$finalName\u2069 بنجاح"
                            } else {
                                "Imported image pack $finalName"
                            }
                        )
                    }.getOrElse { err ->
                        false to (
                            if (strings.isArabic) {
                                "فشل استيراد ملف .q4img"
                            } else {
                                "Failed to import .q4img: ${err.message ?: "I/O error"}"
                            }
                        )
                    }
                }
                if (ok) vm.refreshLocalModels()
                onToast(msg)
            }
        }
    }

    val installedByName = remember(state.localFiles) {
        state.localFiles.filter { !it.isPartial }.associateBy { it.file.name }
    }
    val catalogByName = remember(state.catalog) {
        state.catalog.associateBy { it.filename }
    }
    val partialByName = remember(state.localFiles) {
        state.localFiles.filter { it.isPartial }.associateBy { it.file.name.removeSuffix(".part") }
    }
    val hasTrunk = remember(state.localFiles, state.activeCustomProfileId, state.customProfiles) {
        val hasCustom = state.activeCustomProfileId.isNotBlank() &&
            state.customProfiles.any { it.id == state.activeCustomProfileId && File(it.trunkPath).isFile }
        hasCustom || state.localFiles.any { !it.isPartial && it.role == ModelRole.TRUNK }
    }
    val pairedLocal = remember(state.localFiles, state.selectedModelFile, state.selectedEngramFile) {
        ModelRepository.resolvePairedLocalArtifacts(
            files = state.localFiles,
            selectedTrunkFilename = state.selectedModelFile,
            selectedEngramFilename = state.selectedEngramFile,
        )
    }
    val activeEngramFilename = pairedLocal.engram?.file?.name.orEmpty()
    val engramQ4Artifact = remember(state.catalog) {
        state.catalog.firstOrNull { it.filename == ModelCatalog.ENGRAM_Q4_FILENAME }
            ?: state.catalog.firstOrNull {
                it.role == ModelRole.ENGRAM &&
                    it.filename.substringBeforeLast('.').contains("q4", ignoreCase = true)
            }
    }
    val engramI8Artifact = remember(state.catalog) {
        state.catalog.firstOrNull { it.filename == ModelCatalog.ENGRAM_I8_FILENAME }
            ?: state.catalog.firstOrNull { it.role == ModelRole.ENGRAM && it.filename.contains("i8", ignoreCase = true) }
    }
    val usedGb = state.storageSummary.usedBytes / (1024.0 * 1024.0 * 1024.0)
    val freeGb = state.storageSummary.freeBytes / (1024.0 * 1024.0 * 1024.0)
    val totalSessionFiles = state.prefixCacheSummary.fileCount + state.stateCacheSummary.fileCount
    val totalSessionBytes = state.prefixCacheSummary.totalBytes + state.stateCacheSummary.totalBytes

    Column(modifier = Modifier.fillMaxSize()) {
        // Clean Top Bar (Back | Models & Storage | Refresh)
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
            // 1. Storage & Status Hero Card (plain English / Arabic with BiDi isolation)
            item {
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
                        if (networkStatus != NetworkStatus.WIFI_UNMETERED) {
                            Surface(
                                color = if (networkStatus == NetworkStatus.OFFLINE) {
                                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
                                } else {
                                    androidx.compose.ui.graphics.Color(0xFFF59E0B).copy(alpha = 0.14f)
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
                                            androidx.compose.ui.graphics.Color(0xFFFBBF24)
                                        } else {
                                            androidx.compose.ui.graphics.Color(0xFFB45309)
                                        },
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = strings.imageGen.onboardingNetworkNotice(
                                            isArabic = strings.isArabic,
                                            status = networkStatus,
                                            totalSizeLabel = "~23.4 GiB (25.1 GB)",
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
                        if (!hasTrunk) {
                            Button(
                                onClick = requestCoreBundleDownload,
                                shape = RoundedCornerShape(24.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Default.CloudDownload, contentDescription = null)
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    if (strings.isArabic) {
                                        "تنزيل الحزمة الأساسية (\u2066~23.4 GiB\u2069)"
                                    } else {
                                        "Download Missing Core Files (~23.4 GiB)"
                                    },
                                )
                            }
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

            // 1B. Knowledge Memory Switcher: shown ONLY when the legacy 20 GB INT8 Engram pack is already installed or actively downloading on disk
            val i8InstalledOrDownloading = engramI8Artifact != null && (
                installedByName[engramI8Artifact.filename] != null ||
                    state.downloads[engramI8Artifact.filename]?.let { it.state == "RUNNING" || it.state == "ENQUEUED" } == true
                )
            if (i8InstalledOrDownloading) {
                item {
                    KnowledgeMemorySwitcherCard(
                        q4Artifact = engramQ4Artifact,
                        i8Artifact = engramI8Artifact,
                        q4Installed = engramQ4Artifact?.let { installedByName[it.filename] },
                        i8Installed = engramI8Artifact?.let { installedByName[it.filename] },
                        q4Download = engramQ4Artifact?.let { state.downloads[it.filename] },
                        i8Download = engramI8Artifact?.let { state.downloads[it.filename] },
                        activeEngramFilename = activeEngramFilename,
                        engineRunning = state.telemetry.running,
                        onDownload = requestArtifactDownload,
                        onCancel = { fname -> vm.cancelArtifactDownload(fname) },
                        onSwitchActive = { fname, label ->
                            vm.selectActiveEngram(fname)
                            onToast(
                                if (state.telemetry.running) {
                                    if (strings.isArabic) {
                                        "تم تعيين الذاكرة إلى $label — أعد تشغيل المحرك من الإعدادات للتطبيق"
                                    } else {
                                        "Active memory set to $label — restart engine in Settings to apply"
                                    }
                                } else {
                                    if (strings.isArabic) "تم تبديل الذاكرة إلى $label" else "Active memory switched to $label"
                                },
                            )
                        },
                        onDeleteInactive = { file, label ->
                            val sizeStr = formatBytes(file.length(), strings.isArabic)
                            pendingDeletion = PendingModelDeletion(
                                title = label,
                                sizeLabel = sizeStr,
                                onConfirm = {
                                    vm.deleteLocalArtifact(file)
                                    onToast(
                                        if (strings.isArabic) "تم حذف $label ($sizeStr)" else "Removed $label ($sizeStr reclaimed)",
                                    )
                                },
                            )
                        },
                    )
                }
            }

            // 1C. Dual-Mode Harmony Image Studio Card (Fast default + Studio Max optional, collapsed More Packs)
            item {
                val ig = strings.imageGen
                val installedIds = state.installedImagePackIds
                val installedName = state.installedImagePackName
                val activePackId = if (state.selectedImagePackId in installedIds) {
                    state.selectedImagePackId
                } else {
                    installedIds.firstOrNull() ?: state.selectedImagePackId
                }
                val activeLicense = state.activeImagePackLicense.ifBlank { defaultImagePack.licenseSpdx }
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
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f, fill = false),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = ig.modelsImageStudioSectionTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.semantics { heading() },
                                )
                            }
                            val defaultPackDownloading = installedName == null && listOf(
                                defaultImagePack.ditFilename,
                                defaultImagePack.teFilename,
                                defaultImagePack.vaeFilename,
                                defaultImagePack.tokenizerFilename,
                            ).any { fn ->
                                fn.isNotBlank() && state.downloads[fn]?.let { it.state == "RUNNING" || it.state == "ENQUEUED" } == true
                            }
                            Surface(
                                color = when {
                                    installedName != null -> MaterialTheme.colorScheme.secondaryContainer
                                    defaultPackDownloading -> MaterialTheme.colorScheme.primaryContainer
                                    else -> MaterialTheme.colorScheme.surfaceVariant
                                },
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Text(
                                    text = when {
                                        installedName != null -> "${ig.modelsImageStudioInstalledBadge} · ${isolateLtr(activeLicense)}"
                                        defaultPackDownloading -> if (strings.isArabic) "جارٍ التنزيل…" else "Downloading…"
                                        else -> if (strings.isArabic) {
                                            "عند الطلب · ${isolateLtr("+$defaultImagePackGb")}"
                                        } else {
                                            "On-Demand · +$defaultImagePackGb"
                                        }
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = when {
                                        installedName != null -> MaterialTheme.colorScheme.onSecondaryContainer
                                        defaultPackDownloading -> MaterialTheme.colorScheme.onPrimaryContainer
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                        Text(
                            text = if (installedName != null) {
                                "$installedName · ${isolateLtr(activeLicense)}"
                            } else if (strings.isArabic) {
                                "حزمة اختيارية عند الطلب (\u2066~$defaultImagePackGb\u2069) — أنشئ وعدّل صوراً واقعية محلياً 100% على جهازك."
                            } else {
                                "Optional on-demand pack (~$defaultImagePackGb) — create & edit photorealistic images 100% locally on your phone."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (installedName == null) {
                            Text(
                                text = ig.installPackWifiHintFor(strings.isArabic, defaultImagePackGb),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }

                        // Single Flagship Image Model Card: Ming-Image-0.2-Design (FP8_E4M3, MIT — zero confusing multi-model picker!)
                        ImageModelCatalog.consumerCatalogPacks.forEach { pack ->
                            val isInstalled = pack.id in installedIds
                            val isActive = isInstalled && pack.id == activePackId
                            val packGb = ImageModelCatalog.formatPackSizeGb(pack.totalDiskBytes)
                            val tileTitle = ig.studioMaxModeTitle
                            val tileSubtitle = ig.studioMaxModeSubtitle
                            val packFilenames = remember(pack) {
                                listOf(
                                    pack.ditFilename,
                                    pack.teFilename,
                                    pack.vaeFilename,
                                    pack.tokenizerFilename,
                                ).filter { it.isNotBlank() }
                            }
                            val activePackDownloads = packFilenames.mapNotNull { fn ->
                                state.downloads[fn]?.takeIf { it.state == "RUNNING" || it.state == "ENQUEUED" }
                            }
                            val isPackDownloading = !isInstalled && activePackDownloads.isNotEmpty()
                            val packTotalBytes = packFilenames.sumOf { fn -> catalogByName[fn]?.sizeBytes ?: 0L }
                                .takeIf { it > 0L } ?: pack.totalDiskBytes.coerceAtLeast(1L)
                            val packDoneBytes = packFilenames.sumOf { fn ->
                                val inst = installedByName[fn]
                                val dl = state.downloads[fn]
                                when {
                                    inst != null -> catalogByName[fn]?.sizeBytes ?: inst.sizeBytes
                                    dl != null -> dl.bytesDone
                                    else -> 0L
                                }
                            }
                            val packFraction = (packDoneBytes.toDouble() / packTotalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
                            val packSpeedBps = activePackDownloads.sumOf { it.speedBps }
                            val packEtaSec = if (packSpeedBps > 0L && packTotalBytes > packDoneBytes) {
                                (packTotalBytes - packDoneBytes) / packSpeedBps
                            } else {
                                -1L
                            }
                            Surface(
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                                },
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(
                                    width = if (isActive) 1.5.dp else 1.dp,
                                    color = if (isActive) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.outlineVariant
                                    },
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = isInstalled && !isActive) {
                                        vm.selectImagePackMode(pack.id)
                                        onToast("$tileTitle · ${ig.packStatusActive}")
                                    },
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.weight(1f, fill = false),
                                        ) {
                                            if (isActive) {
                                                Icon(
                                                    imageVector = Icons.Default.CheckCircle,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.primary,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            }
                                            Column(
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                Text(
                                                    text = "$tileTitle · $packGb",
                                                    style = MaterialTheme.typography.labelLarge,
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                                Text(
                                                    text = tileSubtitle,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                        if (isActive) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.primary,
                                                shape = RoundedCornerShape(999.dp),
                                            ) {
                                                Text(
                                                    text = ig.packStatusActive,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onPrimary,
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                                )
                                            }
                                        } else if (isInstalled) {
                                            OutlinedButton(
                                                onClick = {
                                                    vm.selectImagePackMode(pack.id)
                                                    onToast("$tileTitle · ${ig.packStatusActive}")
                                                },
                                                shape = RoundedCornerShape(20.dp),
                                            ) {
                                                Text(ig.packActionTapToUse, style = MaterialTheme.typography.labelSmall)
                                            }
                                        } else if (isPackDownloading) {
                                            Surface(
                                                color = MaterialTheme.colorScheme.primaryContainer,
                                                shape = RoundedCornerShape(999.dp),
                                            ) {
                                                Text(
                                                    text = if (strings.isArabic) "جارٍ التنزيل…" else "Downloading…",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                                )
                                            }
                                        } else if (pack.isDefault && installedName == null) {
                                            Button(
                                                onClick = requestImageStudioDownload,
                                                shape = RoundedCornerShape(20.dp),
                                            ) {
                                                Icon(
                                                    Icons.Default.CloudDownload,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Text("+$packGb", style = MaterialTheme.typography.labelSmall)
                                            }
                                        } else {
                                            OutlinedButton(
                                                onClick = { requestImagePackDownload(pack) },
                                                shape = RoundedCornerShape(20.dp),
                                            ) {
                                                Text("+$packGb", style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                    if (isPackDownloading) {
                                        LinearProgressIndicator(
                                            progress = { packFraction },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        val speedMb = packSpeedBps / (1024.0 * 1024.0)
                                        val etaText = formatDownloadEta(packEtaSec)
                                        val etaSuffix = if (etaText.isNotEmpty()) " · $etaText" else ""
                                        Text(
                                            text = if (strings.isArabic) {
                                                "جارٍ التنزيل… ${isolateLtr(String.format(Locale.US, "%.0f%% · %.1f MB/s%s", packFraction * 100f, speedMb, etaSuffix))}"
                                            } else {
                                                String.format(
                                                    Locale.US,
                                                    "Downloading… %.0f%% · %.1f MB/s%s",
                                                    packFraction * 100f,
                                                    speedMb,
                                                    etaSuffix,
                                                )
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                        )
                                    }
                                    if (isInstalled) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.End,
                                        ) {
                                            TextButton(
                                                onClick = {
                                                    pendingDeletion = PendingModelDeletion(
                                                        title = pack.displayName,
                                                        sizeLabel = packGb,
                                                        onConfirm = {
                                                            vm.removeImagePack(pack)
                                                            onToast("${ig.packActionRemove}: ${pack.displayName}")
                                                        },
                                                    )
                                                },
                                            ) {
                                                Icon(
                                                    Icons.Default.Delete,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Text(ig.packActionRemove, style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // Honest 12 GB vs 16 GB Quality Transparency Note (same exact FP8 model, zero quality downgrade)
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = ig.ram12Vs16TransparencyNote,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            )
                        }

                        // Image Studio Intelligence Toggles: Prompt Enhance (Qwen4), Transparent PNG (RGBA), True Arabic Typography (HarfBuzz)
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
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

                        // Collapsed "More Packs & Custom Import" expander (FireRed Pro Photo-Edit, already-downloaded legacy compat, BYOM)
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .semantics {
                                    stateDescription = if (showMoreImagePacks) strings.expandedStateDesc else strings.collapsedStateDesc
                                }
                                .clickable { showMoreImagePacks = !showMoreImagePacks }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = ig.morePacksExpanderTitle,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (showMoreImagePacks) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (showMoreImagePacks) {
                            // Surface legacy packs ONLY if already downloaded on disk so existing users can switch/remove cleanly
                            ImageModelCatalog.legacyCompatPacks.filter { it.id in installedIds }.forEach { pack ->
                                val packGb = ImageModelCatalog.formatPackSizeGb(pack.totalDiskBytes)
                                val isLegacyActive = pack.id == activePackId
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f, fill = false),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = pack.displayName,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = "${pack.licenseSpdx} · $packGb · ${pack.tierBadge}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (!isLegacyActive) {
                                        OutlinedButton(
                                            onClick = {
                                                vm.selectImagePackMode(pack.id)
                                                onToast("${pack.displayName} · ${ig.packStatusActive}")
                                            },
                                            shape = RoundedCornerShape(20.dp),
                                        ) {
                                            Text(ig.packActionTapToUse, style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    TextButton(
                                        onClick = {
                                            pendingDeletion = PendingModelDeletion(
                                                title = pack.displayName,
                                                sizeLabel = packGb,
                                                onConfirm = {
                                                    vm.removeImagePack(pack)
                                                    onToast("${ig.packActionRemove}: ${pack.displayName}")
                                                },
                                            )
                                        },
                                    ) {
                                        Text(ig.packActionRemove, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                            ImageModelCatalog.extraPacks.filter { it.availableForDownload || it.id in installedIds }.forEach { pack ->
                                val packGb = ImageModelCatalog.formatPackSizeGb(pack.totalDiskBytes)
                                val isExtraInstalled = pack.id in installedIds
                                val isExtraActive = isExtraInstalled && pack.id == activePackId
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f, fill = false),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = pack.displayName,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = "${pack.licenseSpdx} · +$packGb · ${pack.tierBadge}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (isExtraInstalled) {
                                        if (!isExtraActive) {
                                            OutlinedButton(
                                                onClick = {
                                                    vm.selectImagePackMode(pack.id)
                                                    onToast("${pack.displayName} · ${ig.packStatusActive}")
                                                },
                                                shape = RoundedCornerShape(20.dp),
                                            ) {
                                                Text(ig.packActionTapToUse, style = MaterialTheme.typography.labelSmall)
                                            }
                                        }
                                        TextButton(
                                            onClick = {
                                                pendingDeletion = PendingModelDeletion(
                                                    title = pack.displayName,
                                                    sizeLabel = packGb,
                                                    onConfirm = {
                                                        vm.removeImagePack(pack)
                                                        onToast("${ig.packActionRemove}: ${pack.displayName}")
                                                    },
                                                )
                                            },
                                        ) {
                                            Text(ig.packActionRemove, style = MaterialTheme.typography.labelSmall)
                                        }
                                    } else {
                                        OutlinedButton(
                                            onClick = { requestImagePackDownload(pack) },
                                            shape = RoundedCornerShape(20.dp),
                                        ) {
                                            Text("+$packGb", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                            // Optional Pro Multi-Layer RGBA packs (e.g., Ming-Image-0.2-Design-Layer)
                            ImageModelCatalog.optionalLayerPacks.filter { it.availableForDownload || it.id in installedIds }.forEach { pack ->
                                val deltaGb = if (defaultImagePack.id in installedIds) {
                                    ImageModelCatalog.formatPackSizeGb(ImageModelCatalog.MING_LAYER_DIT_SIZE_BYTES)
                                } else {
                                    ImageModelCatalog.formatPackSizeGb(pack.totalDiskBytes)
                                }
                                val isLayerInstalled = pack.id in installedIds
                                val isLayerActive = isLayerInstalled && pack.id == activePackId
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Column(
                                        modifier = Modifier.weight(1f, fill = false),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Text(
                                            text = pack.displayName,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = "${pack.licenseSpdx} · +$deltaGb · ${pack.tierBadge}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    if (isLayerActive) {
                                        Surface(
                                            color = MaterialTheme.colorScheme.primary,
                                            shape = RoundedCornerShape(999.dp),
                                        ) {
                                            Text(
                                                text = ig.packStatusActive,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimary,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                            )
                                        }
                                    } else if (isLayerInstalled) {
                                        OutlinedButton(
                                            onClick = {
                                                vm.selectImagePackMode(pack.id)
                                                onToast("${pack.displayName} · ${ig.packStatusActive}")
                                            },
                                            shape = RoundedCornerShape(20.dp),
                                        ) {
                                            Text(ig.packActionTapToUse, style = MaterialTheme.typography.labelSmall)
                                        }
                                        TextButton(
                                            onClick = {
                                                pendingDeletion = PendingModelDeletion(
                                                    title = pack.displayName,
                                                    sizeLabel = deltaGb,
                                                    onConfirm = {
                                                        vm.removeImagePack(pack)
                                                        onToast("${ig.packActionRemove}: ${pack.displayName}")
                                                    },
                                                )
                                            },
                                        ) {
                                            Text(ig.packActionRemove, style = MaterialTheme.typography.labelSmall)
                                        }
                                    } else {
                                        OutlinedButton(
                                            onClick = { requestImagePackDownload(pack) },
                                            shape = RoundedCornerShape(20.dp),
                                        ) {
                                            Text("+$deltaGb", style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    runCatching { byomImagePackPicker.launch(arrayOf("*/*")) }
                                        .onFailure {
                                            onToast(
                                                if (strings.isArabic) "تعذر فتح منتقي الملفات" else "File picker unavailable",
                                            )
                                        }
                                },
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(ig.importByomImagePackBtn, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }

            // 1D. Single Clean 2-File Offline Voice Bundle (~1.01 GiB studio flagship, 12 GB-RAM-safe, 0 MB RAM when Voice is closed)
            item {
                val aw = strings.audioWorkflow
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f, fill = false),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.GraphicEq,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = aw.voiceBundleSectionTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.semantics { heading() },
                                )
                            }
                            Surface(
                                color = if (state.audioAsrPackInstalled && state.audioTtsPackInstalled) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                shape = RoundedCornerShape(50),
                            ) {
                                Text(
                                    text = if (state.audioAsrPackInstalled && state.audioTtsPackInstalled) {
                                        aw.voiceBundleInstalledBadge
                                    } else {
                                        aw.voiceBundleOptionalBadge
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Text(
                            text = aw.voiceBundleSectionSubtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        AudioModelCatalog.OFFICIAL_PACKS.forEach { pack ->
                            val installed = if (pack.kind.isAsr) {
                                state.audioAsrPackInstalled
                            } else {
                                state.audioTtsPackInstalled
                            }
                            val title = if (pack.kind.isAsr) aw.voiceEarsLabel else aw.voiceMouthLabel
                            val detail = if (pack.kind.isAsr) aw.voiceEarsDetail else aw.voiceMouthDetail
                            val audioDl = state.downloads[pack.filename]
                            val isAudioDownloading = audioDl != null && (audioDl.state == "RUNNING" || audioDl.state == "ENQUEUED")
                            val matchingArt = catalogByName[pack.filename] ?: ModelArtifact(
                                id = pack.id,
                                name = pack.displayName,
                                filename = pack.filename,
                                role = ModelRole.AUDIO_PACK,
                                sizeBytes = pack.sizeBytes,
                                sha256 = pack.expectedSha256,
                                description = pack.description,
                            )
                            val localAudioFile = installedByName[pack.filename]?.file
                                ?: File(AudioModelCatalog.audioModelsDir(context), pack.filename).takeIf { it.isFile }
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    FlowRow(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f, fill = false),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = title,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Text(
                                                text = detail,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        if (isAudioDownloading) {
                                            OutlinedButton(
                                                onClick = { vm.cancelArtifactDownload(pack.filename) },
                                                shape = RoundedCornerShape(20.dp),
                                            ) {
                                                Text(
                                                    if (strings.isArabic) "إيقاف" else "Pause",
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            }
                                        } else if (installed) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Surface(
                                                    color = MaterialTheme.colorScheme.primaryContainer,
                                                    shape = RoundedCornerShape(50),
                                                ) {
                                                    Text(
                                                        text = aw.voiceBundleInstalledBadge,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                                    )
                                                }
                                                if (localAudioFile != null) {
                                                    IconButton(
                                                        onClick = {
                                                            val sz = formatBytes(localAudioFile.length(), strings.isArabic)
                                                            pendingDeletion = PendingModelDeletion(
                                                                title = title,
                                                                sizeLabel = sz,
                                                                onConfirm = {
                                                                    vm.deleteLocalArtifact(localAudioFile)
                                                                    onToast(
                                                                        if (strings.isArabic) "تمت إزالة $title" else "Removed $title",
                                                                    )
                                                                },
                                                            )
                                                        },
                                                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                                    ) {
                                                        Icon(
                                                            Icons.Default.Delete,
                                                            contentDescription = if (strings.isArabic) "إزالة $title" else "Remove $title",
                                                            tint = MaterialTheme.colorScheme.error,
                                                            modifier = Modifier.size(18.dp),
                                                        )
                                                    }
                                                }
                                            }
                                        } else {
                                            OutlinedButton(
                                                onClick = { requestArtifactDownload(matchingArt) },
                                                shape = RoundedCornerShape(20.dp),
                                            ) {
                                                Icon(
                                                    Icons.Default.CloudDownload,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(14.dp),
                                                )
                                                Spacer(Modifier.width(4.dp))
                                                Text(
                                                    if (strings.isArabic) "تنزيل" else "Download",
                                                    style = MaterialTheme.typography.labelSmall,
                                                )
                                            }
                                        }
                                    }
                                    if (audioDl != null && (audioDl.state == "RUNNING" || audioDl.state == "ENQUEUED")) {
                                        LinearProgressIndicator(
                                            progress = { (audioDl.percent / 100f).coerceIn(0f, 1f) },
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        Text(
                                            text = isolateLtr(
                                                String.format(
                                                    Locale.US,
                                                    "%d%% · %.1f MB/s",
                                                    audioDl.percent,
                                                    audioDl.speedBps / (1024.0 * 1024.0),
                                                ),
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Graceful V4/V5-A -> V6-B Upgrade Banner (shown only when legacy trunk installed without V6-B)
            if (state.v4Migration.showBanner) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (state.v4Migration.v5aLiveDownloadable) {
                                    "New Qwen4 V6-B Upgrade Available"
                                } else {
                                    "Legacy Qwen4 Active · V6-B Ready"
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
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (state.v4Migration.v5aLiveDownloadable) {
                                    Button(
                                        onClick = {
                                            onRequestNotifications()
                                            onToast(vm.startV5aUpgrade())
                                        },
                                    ) {
                                        Icon(Icons.Default.CloudDownload, contentDescription = null)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Upgrade")
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = {
                                            vm.refreshRemoteManifest()
                                            onToast("Checking for V6-B release…")
                                        },
                                    ) {
                                        Text("Check Updates")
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

            // 2. Core Components Header
            item {
                Text(
                    text = strings.coreComponentsTitle,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .padding(start = 4.dp, top = 4.dp)
                        .semantics { heading() },
                )
            }

            val visibleCatalog = state.catalog.filter { art ->
                val isHiddenEngramI8 = art.filename == ModelCatalog.ENGRAM_I8_FILENAME
                val isHiddenUnwiredVit = art.filename == ImageModelCatalog.MING_VIT_STAGE1_FILENAME
                if (!isHiddenEngramI8 && !isHiddenUnwiredVit) {
                    true
                } else {
                    installedByName[art.filename] != null ||
                        partialByName[art.filename] != null ||
                        state.downloads[art.filename]?.let { it.state == "RUNNING" || it.state == "ENQUEUED" } == true
                }
            }

            items(visibleCatalog, key = { it.id }) { artifact ->
                val installed = installedByName[artifact.filename]
                val partial = partialByName[artifact.filename]
                val dl = state.downloads[artifact.filename]
                val isSelectedTrunk = artifact.role == ModelRole.TRUNK &&
                    state.activeCustomProfileId.isBlank() &&
                    state.selectedModelFile == artifact.filename
                val isSelectedEngram = artifact.role == ModelRole.ENGRAM &&
                    state.activeCustomProfileId.isBlank() &&
                    activeEngramFilename == artifact.filename
                val isOverlayReady = artifact.role == ModelRole.OVERLAY &&
                    installed?.file?.let { ModelRepository.isOverlayReady(it) } == true

                ModelArtifactCard(
                    artifact = artifact,
                    installedFile = installed?.file,
                    installedBytes = installed?.sizeBytes,
                    partialBytes = partial?.sizeBytes,
                    downloadState = dl,
                    isSelectedTrunk = isSelectedTrunk,
                    isSelectedEngram = isSelectedEngram,
                    isOverlayReady = isOverlayReady,
                    swiftOverlayEnabled = state.swiftOverlayEnabled,
                    showTechnicalDetails = showAdvanced,
                    onToggleSwiftOverlay = { enabled ->
                        vm.setSwiftOverlayEnabled(enabled)
                        onToast(
                            if (state.telemetry.running) {
                                "Swift Mode ${if (enabled) "enabled" else "disabled"} — restart engine to apply"
                            } else {
                                "Swift Mode ${if (enabled) "enabled" else "disabled"}"
                            },
                        )
                    },
                    onDownload = {
                        requestArtifactDownload(artifact)
                    },
                    onCancel = { vm.cancelArtifactDownload(artifact.filename) },
                    onSelectTrunk = {
                        vm.selectActiveTrunk(artifact.filename)
                        onToast("Selected ${friendlyArtifactTitle(artifact)}")
                    },
                    onSelectEngram = {
                        vm.selectActiveEngram(artifact.filename)
                        onToast(
                            if (state.telemetry.running) {
                                "Selected ${friendlyArtifactTitle(artifact)} — restart engine to apply"
                            } else {
                                "Selected ${friendlyArtifactTitle(artifact)}"
                            },
                        )
                    },
                    onVerify = {
                        installed?.file?.let { vm.verifyLocalArtifact(it, artifact.sha256) }
                    },
                    onDelete = {
                        installed?.file?.let { file ->
                            val title = friendlyArtifactTitle(artifact)
                            pendingDeletion = PendingModelDeletion(
                                title = title,
                                sizeLabel = formatBytes(file.length()),
                                onConfirm = {
                                    vm.deleteLocalArtifact(file)
                                    onToast("Removed $title")
                                },
                            )
                        }
                    },
                )
            }

            // 3. Collapsible Advanced & Custom Models (BYOM) card at bottom (100% intact!)
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 18.dp),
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
                                    onClick = { safPicker.launch(arrayOf("*/*")) },
                                ) {
                                    Icon(Icons.Default.FolderOpen, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text("Import File")
                                }
                                if (state.storageSummary.orphanTempCount > 0) {
                                    OutlinedButton(
                                        onClick = {
                                            vm.cleanOrphanTempFiles()
                                            onToast("Cleaning temporary files…")
                                        },
                                    ) {
                                        Text("Clean ${state.storageSummary.orphanTempCount} Temp")
                                    }
                                }
                            }

                            if (totalSessionFiles > 0) {
                                OutlinedButton(
                                    onClick = {
                                        vm.clearSessionCache()
                                        onToast("Clearing saved session caches…")
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("Clear Session Cache ($totalSessionFiles files · ${formatBytes(totalSessionBytes)})")
                                }
                            }

                            CustomModelsSectionCard(
                                profiles = state.customProfiles,
                                activeCustomProfileId = state.activeCustomProfileId,
                                engineRunning = state.telemetry.running,
                                onOpenLoadDialog = { showCustomModelDialog = true },
                                onActivateProfile = { profile ->
                                    vm.activateCustomProfile(profile.id)
                                    onToast(
                                        if (state.telemetry.running) {
                                            "Selected BYOM '${profile.displayName}' — restart engine in Settings to apply"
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
                clipboard.setText(AnnotatedString(text))
                onToast("Copied $label")
            },
            onToast = onToast,
            onDismiss = { showCustomModelDialog = false },
        )
    }

    if (showMobileDataDownloadConfirm) {
        MobileDataDownloadDialog(
            sizeLabel = pendingMobileDataSizeLabel,
            onWaitForWifi = {
                showMobileDataDownloadConfirm = false
                pendingMobileDataArtifactId = null
                pendingMobileDataCoreBundle = false
                pendingMobileDataImageStudio = false
                pendingMobileDataImagePackId = null
            },
            onDownloadOnMobileData = {
                val artId = pendingMobileDataArtifactId
                val runCore = pendingMobileDataCoreBundle
                val runImgStudio = pendingMobileDataImageStudio
                val targetPackId = pendingMobileDataImagePackId
                showMobileDataDownloadConfirm = false
                pendingMobileDataArtifactId = null
                pendingMobileDataCoreBundle = false
                pendingMobileDataImageStudio = false
                pendingMobileDataImagePackId = null
                vm.setWifiOnlyDownloads(false)
                onRequestNotifications()
                if (runCore) {
                    vm.startRecommendedDownload(preferMaxQuality = false)
                    onToast(if (strings.isArabic) "جارٍ تنزيل الحزمة الأساسية لـ Qwen4…" else "Downloading Qwen4 offline core suite…")
                } else if (runImgStudio) {
                    val chosenPack = targetPackId?.let { ImageModelCatalog.packById(it) }
                        ?: defaultImagePack
                    onToast(vm.startOptionalImagePackDownload(chosenPack))
                } else if (artId != null) {
                    state.catalog.firstOrNull { it.id == artId }?.let { art ->
                        vm.startArtifactDownload(art)
                        val title = friendlyArtifactTitle(art, strings.isArabic)
                        onToast(if (strings.isArabic) "جارٍ تنزيل $title…" else "Downloading $title…")
                    }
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
                            "سيؤدي هذا إلى حذف \"${target.title}\" (${target.sizeLabel}) نهائياً من جهازك، وستحتاج إلى إعادة تنزيله لاستخدامه مجدداً."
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
                            "تبلغ الحزمة الأساسية لـ Qwen4 نحو \u2066~23.4 GiB (25.1 GB)\u2069 (وتصل الحزمة الكاملة مع استوديو الصور عند الطلب إلى \u2066~39.4 GiB\u2069). هل تسمح بالتنزيل عبر بيانات الجوال؟"
                        } else {
                            "Offline Day-1 Core packs are ~23.4 GiB (25.1 GB) (up to ~39.4 GiB with optional Image Studio). Allow downloads on metered cellular networks?"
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

internal fun sanitizeManifestNotice(raw: String, isArabic: Boolean): String {
    val t = raw.trim()
    val isNetException = t.contains("UnknownHostException", ignoreCase = true) ||
        t.contains("Unable to resolve host", ignoreCase = true) ||
        t.contains("ConnectException", ignoreCase = true) ||
        t.contains("SocketTimeoutException", ignoreCase = true) ||
        t.contains("No address associated with hostname", ignoreCase = true) ||
        t.contains("IOException", ignoreCase = true)
    if (!isNetException) return t
    return if (isArabic) {
        "وضع عدم الاتصال — يتم استخدام قائمة الحزم المدمجة الموثّقة."
    } else {
        "Offline — using verified built-in catalog."
    }
}

internal fun formatModelsStorageSummary(usedGb: Double, freeGb: Double, isArabic: Boolean): String {
    val usedStr = isolateLtr(String.format(Locale.US, "%.1f GB", usedGb))
    val freeStr = isolateLtr(String.format(Locale.US, "%.0f GB", freeGb))
    return if (isArabic) {
        "$usedStr مستخدم · $freeStr متاح"
    } else {
        "$usedStr used · $freeStr free"
    }
}

internal fun friendlyArtifactTitle(artifact: ModelArtifact, isArabic: Boolean = false): String = when (artifact.role) {
    ModelRole.TRUNK -> when (artifact.generation) {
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
            artifact.generation == ModelGeneration.V6B -> if (isArabic) "مسرّع الاستجابة · \u2066DFlash2 Swift\u2069" else "Speed Booster · DFlash2 Swift"
            artifact.generation == ModelGeneration.V5A -> if (isArabic) "مسرّع الاستجابة · \u2066DFlash2 (V5-A)\u2069" else "Speed Booster · DFlash2 (V5-A)"
            artifact.generation == ModelGeneration.V4 -> if (isArabic) "مسرّع الاستجابة · \u2066DFlash2 (V4)\u2069" else "Speed Booster · DFlash2 (V4)"
            else -> if (isArabic) "مسرّع الاستجابة · ${artifact.name}" else "Speed Booster · ${artifact.name}"
        }
    }
    ModelRole.OVERLAY -> when {
        artifact.filename.contains("lm_head", ignoreCase = true) ->
            if (isArabic) "طبقة تسريع \u20662-Bit FWHT-128 LM-Head (V6-B)\u2069" else "2-Bit FWHT-128 LM-Head Overlay (V6-B)"
        artifact.generation == ModelGeneration.V6B -> if (isArabic) "الوضع السريع \u2066(V6-B)\u2069" else "Swift Reasoning Mode (V6-B)"
        else -> if (isArabic) "الوضع السريع" else "Swift Reasoning Mode"
    }
    ModelRole.TOKENIZER -> if (isArabic) "محلّل اللغة (\u2066Tokenizer\u2069)" else "Language Tokenizer"
    ModelRole.REFLEX -> if (isArabic) "مساعد \u2066Reflex 0.8B\u2069 الفوري على المعالج" else "Tier-0 Reflex 0.8B (Instant CPU Triage)"
    ModelRole.OCR_PACK -> if (isArabic) "حزمة ورقة التراثية \u2066H=96\u2069 للقراءة العربية" else "Waraqa Turath H=96 Classical Arabic OCR"
    else -> artifact.name
}

private fun friendlyArtifactSubtitle(artifact: ModelArtifact, isArabic: Boolean = false): String = when (artifact.role) {
    ModelRole.TRUNK -> if (isArabic) {
        "الذكاء الأساسي بدون إنترنت للمحادثة والاستدلال"
    } else {
        "Core offline intelligence powering chat and reasoning"
    }
    ModelRole.ENGRAM -> if (artifact.filename.substringBeforeLast('.').contains("q4", ignoreCase = true)) {
        if (isArabic) {
            "تطابق \u206695.49%\u2069 مع النموذج الكامل · تنزيل أسرع بمرتين ويوفر \u206610.6 GB\u2069"
        } else {
            "95.49% full-model match · Downloads ~2× faster & saves 10.6 GB"
        }
    } else {
        if (isArabic) {
            "تطابق \u206696.02%\u2069 مع النموذج الكامل (\u2066+0.53%\u2069 مقابل \u2066+10.6 GB\u2069 مساحة إضافية)"
        } else {
            "96.02% full-model match (+0.53% higher for +10.6 GB storage)"
        }
    }
    ModelRole.VISION -> if (isArabic) {
        "مشمول افتراضياً · قراءة اللوحات والقوائم والمستندات ومقاطع الفيديو القصيرة"
    } else {
        "Included by default · Read signs, menus, documents & short video clips"
    }
    ModelRole.DFLASH2 -> {
        val fn = artifact.filename.lowercase()
        when {
            fn.contains("dfly2") -> if (isArabic) "مسرّع اختياري للسياق الطويل (\u206632K–128K\u2069)" else "Optional zero-KV long-context (32K–128K) companion drafter"
            fn.contains("hmx") || fn.contains("fitq_t4") -> if (isArabic) "نسخة مسرّع مدمجة اختيارية لـ \u2066Harmony V6-B\u2069" else "Optional compact FITQ-t4 HMX20 drafter variant for Harmony V6-B"
            else -> if (isArabic) "مشمول افتراضياً · يسرّع توليد الردود محلياً على الجهاز" else "Included by default · Accelerates response generation speed on-device"
        }
    }
    ModelRole.OVERLAY -> if (isArabic) "وضع اختياري لإجابات أسرع وأكثر دقة" else "Optional mode for faster, sharper replies"
    ModelRole.TOKENIZER -> if (isArabic) "مفردات اللغة وتنسيق المحادثة" else "Text vocabulary and chat formatting"
    ModelRole.REFLEX -> if (isArabic) "مرافق اختياري (\u2066Apache-2.0\u2069) يُبقي الواجهة فورية أثناء تبديل \u2066NPU\u2069" else "Optional Apache-2.0 CPU companion keeping UI triage alive during NPU handoffs"
    ModelRole.OCR_PACK -> if (isArabic) "حزمة اختيارية (\u2066~35 MB\u2069) للنصوص التراثية والتشكيل الكامل (\u2066Apache-2.0\u2069)" else "Optional ~35 MB Classical Arabic & full-tashkeel H=96 OCR pack (Apache-2.0)"
    else -> artifact.description
}

@Composable
private fun KnowledgeMemorySwitcherCard(
    q4Artifact: ModelArtifact?,
    i8Artifact: ModelArtifact?,
    q4Installed: com.harmony.qwen4.models.LocalModelFile?,
    i8Installed: com.harmony.qwen4.models.LocalModelFile?,
    q4Download: DownloadUiState?,
    i8Download: DownloadUiState?,
    activeEngramFilename: String,
    engineRunning: Boolean,
    onDownload: (ModelArtifact) -> Unit,
    onCancel: (String) -> Unit,
    onSwitchActive: (String, String) -> Unit,
    onDeleteInactive: (File, String) -> Unit,
) {
    val strings = LocalAppStrings.current
    val q4Active = q4Installed != null && activeEngramFilename == q4Installed.file.name
    val i8Active = i8Installed != null && activeEngramFilename == i8Installed.file.name
    val activeSummary = when {
        i8Active -> "20 GB · ${ModelCatalog.ENGRAM_I8_MATCH_PCT} (${strings.knowledgeMemoryActiveBadge})"
        q4Active -> "10 GB · ${ModelCatalog.ENGRAM_Q4_MATCH_PCT} (${strings.knowledgeMemoryActiveBadge})"
        else -> strings.modelsNeededSubtitle
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = strings.knowledgeMemoryTitle,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = activeSummary,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text(
                    text = strings.onboardingReassuranceNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Tier 1: 10 GB Recommended (95.49%)
            KnowledgeMemoryTierRow(
                title = strings.qualityRecommendedTitle,
                metric = strings.qualityRecommendedMetric,
                installed = q4Installed,
                isActive = q4Active,
                canDeleteSafely = q4Installed != null && i8Installed != null && !q4Active,
                downloadState = q4Download,
                addButtonLabel = strings.knowledgeMemoryAdd10Gb,
                activeBadgeLabel = strings.knowledgeMemoryActiveBadge,
                switchButtonLabel = strings.knowledgeMemorySwitchActive,
                removeButtonLabel = strings.knowledgeMemoryDeleteInactive,
                onDownload = { q4Artifact?.let(onDownload) },
                onCancel = { q4Artifact?.let { onCancel(it.filename) } },
                onSwitchActive = { q4Installed?.let { onSwitchActive(it.file.name, "10 GB (95.49%)") } },
                onDeleteInactive = { q4Installed?.let { onDeleteInactive(it.file, "10 GB Compact Memory") } },
            )

            // Tier 2: 20 GB Max Quality (96.02%, +0.53%)
            KnowledgeMemoryTierRow(
                title = strings.qualityStudioTitle,
                metric = strings.qualityStudioMetric,
                installed = i8Installed,
                isActive = i8Active,
                canDeleteSafely = i8Installed != null && q4Installed != null && !i8Active,
                downloadState = i8Download,
                addButtonLabel = strings.knowledgeMemoryAdd20Gb,
                activeBadgeLabel = strings.knowledgeMemoryActiveBadge,
                switchButtonLabel = strings.knowledgeMemorySwitchActive,
                removeButtonLabel = strings.knowledgeMemoryDeleteInactive,
                onDownload = { i8Artifact?.let(onDownload) },
                onCancel = { i8Artifact?.let { onCancel(it.filename) } },
                onSwitchActive = { i8Installed?.let { onSwitchActive(it.file.name, "20 GB Max Quality (96.02%)") } },
                onDeleteInactive = { i8Installed?.let { onDeleteInactive(it.file, "20 GB Max Quality Memory") } },
            )

            if (engineRunning && q4Installed != null && i8Installed != null) {
                Text(
                    text = "Tip: Restart the engine in Settings after switching to reload the selected memory pack.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KnowledgeMemoryTierRow(
    title: String,
    metric: String,
    installed: com.harmony.qwen4.models.LocalModelFile?,
    isActive: Boolean,
    canDeleteSafely: Boolean,
    downloadState: DownloadUiState?,
    addButtonLabel: String,
    activeBadgeLabel: String,
    switchButtonLabel: String,
    removeButtonLabel: String,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onSwitchActive: () -> Unit,
    onDeleteInactive: () -> Unit,
) {
    Surface(
        color = if (isActive) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        } else {
            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        },
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            width = if (isActive) 1.5.dp else 1.dp,
            color = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = metric,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isActive) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(999.dp),
                    ) {
                        Text(
                            text = activeBadgeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
            }

            if (downloadState != null && (downloadState.state == "RUNNING" || downloadState.state == "ENQUEUED")) {
                LinearProgressIndicator(
                    progress = { (downloadState.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = String.format(Locale.US, "%d%% · %.1f MB/s", downloadState.percent, downloadState.speedBps / (1024.0 * 1024.0)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    OutlinedButton(onClick = onCancel) {
                        Text("Pause")
                    }
                }
            } else if (installed != null) {
                if (!isActive) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(onClick = onSwitchActive) {
                            Text(switchButtonLabel)
                        }
                        if (canDeleteSafely) {
                            OutlinedButton(onClick = onDeleteInactive) {
                                Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("$removeButtonLabel (${formatBytes(installed.sizeBytes)})")
                            }
                        }
                    }
                }
            } else {
                OutlinedButton(
                    onClick = onDownload,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(addButtonLabel)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelArtifactCard(
    artifact: ModelArtifact,
    installedFile: java.io.File?,
    installedBytes: Long?,
    partialBytes: Long?,
    downloadState: DownloadUiState?,
    isSelectedTrunk: Boolean,
    isSelectedEngram: Boolean,
    isOverlayReady: Boolean,
    swiftOverlayEnabled: Boolean,
    showTechnicalDetails: Boolean,
    onToggleSwiftOverlay: (Boolean) -> Unit,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onSelectTrunk: () -> Unit,
    onSelectEngram: () -> Unit,
    onVerify: () -> Unit,
    onDelete: () -> Unit,
) {
    val strings = LocalAppStrings.current
    val isArabic = strings.isArabic
    val displayTitle = friendlyArtifactTitle(artifact, isArabic)
    val displaySub = friendlyArtifactSubtitle(artifact, isArabic)

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (showTechnicalDetails) {
                            "${isolateLtr(artifact.filename)} · ${formatBytes(artifact.sizeBytes, isArabic)}"
                        } else {
                            formatBytes(installedBytes ?: artifact.sizeBytes, isArabic)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (installedFile != null) {
                    Icon(
                        Icons.Default.CheckCircle,
                        contentDescription = if (isArabic) "مثبّت" else "Installed",
                        tint = MaterialTheme.colorScheme.secondary,
                    )
                }
            }

            Text(
                text = displaySub,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (artifact.role == ModelRole.OVERLAY && installedFile != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = swiftOverlayEnabled && isOverlayReady,
                            enabled = isOverlayReady,
                            role = Role.Switch,
                            onValueChange = onToggleSwiftOverlay,
                        ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (isOverlayReady) {
                                if (isArabic) "الوضع السريع نشط" else "Swift Mode Active"
                            } else {
                                if (isArabic) "ملف الإعداد غير مكتمل" else "Setup file incomplete"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isOverlayReady) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.tertiary,
                        )
                        Text(
                            text = if (isOverlayReady) {
                                if (isArabic) "إجابات أسرع وأكثر دقة" else "Faster, sharper replies"
                            } else {
                                if (isArabic) "اضغط إكمال التنزيل بالأسفل لتفعيل الوضع السريع." else "Tap Finish Download below to enable Swift Mode."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = swiftOverlayEnabled && isOverlayReady,
                        enabled = isOverlayReady,
                        onCheckedChange = null,
                    )
                }
            }

            if (downloadState != null && (downloadState.state == "RUNNING" || downloadState.state == "ENQUEUED")) {
                LinearProgressIndicator(
                    progress = { (downloadState.percent / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                val speedMb = downloadState.speedBps / (1024.0 * 1024.0)
                val etaText = formatDownloadEta(downloadState.etaSeconds)
                val etaInfo = if (etaText.isNotEmpty()) " · $etaText" else ""
                Text(
                    text = isolateLtr(String.format(Locale.US, "%d%% · %.1f MB/s%s", downloadState.percent, speedMb, etaInfo)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else if (downloadState != null && downloadState.error.isNotBlank()) {
                Text(
                    text = downloadState.error,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else if (partialBytes != null && installedFile == null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = if (isArabic) {
                            "متوقف مؤقتاً عند ${formatBytes(partialBytes, true)} — جاهز للاستئناف"
                        } else {
                            "Paused at ${formatBytes(partialBytes, false)} — ready to resume"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }

            Spacer(Modifier.height(2.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (downloadState != null && (downloadState.state == "RUNNING" || downloadState.state == "ENQUEUED")) {
                    OutlinedButton(onClick = onCancel) {
                        Text(if (isArabic) "إيقاف مؤقت" else "Pause")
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
                                awaitingV5aRelease -> if (isArabic) "قريباً" else "Coming Soon"
                                partialBytes != null -> if (isArabic) "استئناف" else "Resume"
                                else -> if (isArabic) "تنزيل" else "Download"
                            },
                        )
                    }
                } else {
                    if (artifact.role == ModelRole.TRUNK) {
                        if (isSelectedTrunk) {
                            OutlinedButton(onClick = {}, enabled = false) {
                                Text(if (isArabic) "نشط" else "Active")
                            }
                        } else {
                            Button(onClick = onSelectTrunk) {
                                Text(if (isArabic) "استخدام" else "Use")
                            }
                        }
                    } else if (artifact.role == ModelRole.ENGRAM) {
                        if (isSelectedEngram) {
                            OutlinedButton(onClick = {}, enabled = false) {
                                Text(if (isArabic) "نشط" else "Active")
                            }
                        } else {
                            Button(onClick = onSelectEngram) {
                                Text(if (isArabic) "تفعيل" else "Switch Active")
                            }
                        }
                    } else if (artifact.role == ModelRole.OVERLAY && !isOverlayReady) {
                        Button(onClick = onDownload) {
                            Text(if (isArabic) "إكمال التنزيل" else "Finish Download")
                        }
                    }
                    if (showTechnicalDetails) {
                        OutlinedButton(onClick = onVerify) {
                            Icon(Icons.Default.VerifiedUser, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text(if (isArabic) "تحقق" else "Verify")
                        }
                    }
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = if (isArabic) "حذف المكون" else "Remove component",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

internal fun formatDownloadEta(etaSeconds: Long): String {
    if (etaSeconds < 0L) return ""
    val totalMinutes = etaSeconds / 60L
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    val seconds = etaSeconds % 60L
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
                        text = "Custom Model (BYOM)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = "Bring your own repacked .q4rm / .q4e / .q4d / .q4sc (e.g. GSQ-RCO IQ2_S + IQ4_NL Engram)",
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

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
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
                                        text = File(profile.trunkPath).name,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (isActive) {
                                        OutlinedButton(onClick = {}, enabled = false) {
                                            Text("Active")
                                        }
                                    } else {
                                        Button(onClick = { onActivateProfile(profile) }) {
                                            Text("Use")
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
    val draftProfileId = rememberSaveable { CustomModelProfile.newProfileId() }
    var profileName by rememberSaveable { mutableStateOf("") }

    var trunkPath by rememberSaveable { mutableStateOf("") }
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
            val role = ModelRole.entries.firstOrNull { it.name == pendingPickRoleName } ?: ModelRole.TRUNK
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
                    Text(
                        text = prog,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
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
                    onPathChange = {
                        trunkPath = it
                        trunkValidation = null
                    },
                    url = trunkUrl,
                    onUrlChange = { trunkUrl = it },
                    validation = trunkValidation,
                    onPickSaf = {
                        pendingPickRoleName = ModelRole.TRUNK.name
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
                            trunkValidation = null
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = useOfficialEngram,
                            role = Role.Switch,
                            onValueChange = { useOfficialEngram = it },
                        ),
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
                    Switch(checked = useOfficialEngram, onCheckedChange = null)
                }
                if (!useOfficialEngram) {
                    CustomSlotSection(
                        title = "Custom Engram (.q4e / .q4e2)",
                        path = engramPath,
                        onPathChange = {
                            engramPath = it
                            engramValidation = null
                        },
                        url = engramUrl,
                        onUrlChange = { engramUrl = it },
                        validation = engramValidation,
                        onPickSaf = {
                            pendingPickRoleName = ModelRole.ENGRAM.name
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
                                engramValidation = null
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .toggleable(
                            value = useOfficialTokenizer,
                            role = Role.Switch,
                            onValueChange = { useOfficialTokenizer = it },
                        ),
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
                    Switch(checked = useOfficialTokenizer, onCheckedChange = null)
                }
                if (!useOfficialTokenizer) {
                    CustomSlotSection(
                        title = "Custom Tokenizer (.q4t)",
                        path = tokenizerPath,
                        onPathChange = {
                            tokenizerPath = it
                            tokenizerValidation = null
                        },
                        url = "",
                        onUrlChange = null,
                        validation = tokenizerValidation,
                        onPickSaf = {
                            pendingPickRoleName = ModelRole.TOKENIZER.name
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
                    onPathChange = {
                        drafterPath = it
                        drafterValidation = null
                    },
                    url = "",
                    onUrlChange = null,
                    validation = drafterValidation,
                    onPickSaf = {
                        pendingPickRoleName = ModelRole.DFLASH2.name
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
                    // Fail-closed re-validation on save so manual path edits cannot bypass magic-byte checks
                    val recheckTrunk = vm.validateLocalCustomPath(trunkPath, ModelRole.TRUNK)
                    applyValidation(ModelRole.TRUNK, if (recheckTrunk.valid) File(trunkPath.trim()) else null, recheckTrunk)
                    if (!recheckTrunk.valid) return@Button

                    if (!useOfficialEngram && engramPath.isNotBlank()) {
                        val recheckEngram = vm.validateLocalCustomPath(engramPath, ModelRole.ENGRAM)
                        applyValidation(ModelRole.ENGRAM, if (recheckEngram.valid) File(engramPath.trim()) else null, recheckEngram)
                        if (!recheckEngram.valid) return@Button
                    }
                    if (!useOfficialTokenizer && tokenizerPath.isNotBlank()) {
                        val recheckTok = vm.validateLocalCustomPath(tokenizerPath, ModelRole.TOKENIZER)
                        applyValidation(ModelRole.TOKENIZER, if (recheckTok.valid) File(tokenizerPath.trim()) else null, recheckTok)
                        if (!recheckTok.valid) return@Button
                    }
                    if (drafterPath.isNotBlank()) {
                        val recheckDraft = vm.validateLocalCustomPath(drafterPath, ModelRole.DFLASH2)
                        applyValidation(ModelRole.DFLASH2, if (recheckDraft.valid) File(drafterPath.trim()) else null, recheckDraft)
                        if (!recheckDraft.valid) return@Button
                    }
                    if (overlayPath.isNotBlank()) {
                        val recheckOverlay = vm.validateLocalCustomPath(overlayPath, ModelRole.OVERLAY)
                        applyValidation(ModelRole.OVERLAY, if (recheckOverlay.valid) File(overlayPath.trim()) else null, recheckOverlay)
                        if (!recheckOverlay.valid) return@Button
                    }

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
                        trunkBadge = recheckTrunk.badgeLabel.ifBlank { "Q4RM Trunk" },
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
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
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
                    Icon(
                        Icons.Default.CloudDownload,
                        contentDescription = "Download from URL",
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
