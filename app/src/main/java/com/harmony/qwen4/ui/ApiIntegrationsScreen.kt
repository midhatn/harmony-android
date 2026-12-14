// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon as AndroidIcon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material.icons.filled.DashboardCustomize
import com.harmony.qwen4.R
import com.harmony.qwen4.engine.HarmonyApiTileService
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.BuildConfig
import com.harmony.qwen4.data.ContextMeter
import com.harmony.qwen4.data.ContextPreset
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.RsiPreset
import com.harmony.qwen4.models.ModelCatalog
import com.harmony.qwen4.models.ModelRepository
import com.harmony.qwen4.models.ModelRole

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApiIntegrationsScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    var portInput by remember(state.port) { mutableStateOf(state.port.toString()) }
    var customUrlInput by remember(state.customEndpointUrl) { mutableStateOf(state.customEndpointUrl) }
    var customKeyInput by remember(state.customEndpointApiKey) { mutableStateOf(state.customEndpointApiKey) }

    val copyWithToast: (String, String) -> Unit = { label, text ->
        clipboard.setText(AnnotatedString(text))
        onToast("Copied $label")
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. Live Local OpenAI API Server Control
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Shared Local OpenAI API (:engine)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Endpoint: http://127.0.0.1:${state.port}/v1",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = if (state.telemetry.running) {
                            "RUNNING • ${state.telemetry.backend} • ${state.telemetry.modelProfile.ifBlank { "loaded" }}" +
                                if (state.telemetry.attachedExternal) " (attached to external daemon)" else ""
                        } else {
                            "STOPPED • Tip: Add the \"Harmony API\" Quick Settings tile for 1-tap launch."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = {
                                if (state.telemetry.running) {
                                    vm.stopEngine()
                                } else {
                                    onRequestNotifications()
                                    vm.startEngine()
                                }
                            },
                        ) {
                            Icon(
                                if (state.telemetry.running) Icons.Default.Stop else Icons.Default.PlayArrow,
                                contentDescription = null,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (state.telemetry.running) "Stop & Unload" else "Start Local API")
                        }
                        OutlinedButton(
                            onClick = { copyWithToast("Base URL", "http://127.0.0.1:${state.port}/v1") },
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Copy URL")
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
                                                    "Pinned \"Harmony API\" to Quick Settings!"
                                                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                                                    "\"Harmony API\" tile is already in Quick Settings."
                                                else -> "Tile pin dismissed."
                                            }
                                            onToast(msg)
                                        }
                                    }.onFailure {
                                        onToast("Open Quick Settings edit panel to add \"Harmony API\".")
                                    }
                                } else {
                                    onToast("Swipe down Quick Settings -> Edit to pin \"Harmony API\".")
                                }
                            },
                        ) {
                            Icon(Icons.Default.DashboardCustomize, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Pin Quick Settings Tile")
                        }
                    }

                    // 15-minute Idle Auto-Unload vs Keep Loaded for Hermes/Termux
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Keep Engine Loaded (for Hermes / Termux)", style = MaterialTheme.typography.bodySmall)
                            Text(
                                "When OFF, automatically unloads model after 15 min idle to free RAM.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.keepEngineLoaded,
                            onCheckedChange = { vm.setKeepEngineLoaded(it) },
                        )
                    }

                    // Context Window Preset Selector (8K / 32K / 128K / 256K / 1M Native Lazy UFS Spill)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Context Window (${ContextMeter.formatCompact(state.contextMaxTokens)})",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "16K hot RAM (~138 MiB) + lazy 4K UFS spill above 16K (0 B disk until >16K).",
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
                                        if (state.telemetry.running) {
                                            onToast("Context set to ${preset.shortLabel} — tap Apply & Restart Engine")
                                        } else {
                                            onToast("Context window set to ${preset.shortLabel}")
                                        }
                                    },
                                    label = {
                                        Text(
                                            text = preset.shortLabel,
                                            maxLines = 1,
                                            softWrap = false,
                                        )
                                    },
                                )
                            }
                        }
                        if (state.telemetry.running) {
                            OutlinedButton(
                                onClick = {
                                    onRequestNotifications()
                                    vm.applyMaxContextAndRestart(state.contextMaxTokens)
                                    onToast("Restarting engine with ${ContextMeter.formatCompact(state.contextMaxTokens)} context…")
                                },
                            ) {
                                Text("Apply & Restart Engine (${ContextMeter.formatCompact(state.contextMaxTokens)})")
                            }
                        }
                    }
                }
            }
        }

        // 1a. V1.1 / V2 Engine Acceleration, Prefix Cache, Overlay & RSI Controls (0 JNI ABI breaks via Os.setenv)
        item {
            val pairedLocal = remember(state.localFiles, state.selectedModelFile) {
                ModelRepository.resolvePairedLocalArtifacts(state.localFiles, state.selectedModelFile)
            }
            val installedOverlay = pairedLocal.overlay
            val overlayReady = remember(installedOverlay) {
                installedOverlay?.file?.let { ModelRepository.isOverlayReady(it) } == true
            }
            val matchingOverlayArtifact = remember(state.catalog, pairedLocal, state.selectedModelFile) {
                ModelCatalog.resolveOverlayForTrunk(
                    trunkFilename = pairedLocal.trunk?.file?.name ?: state.selectedModelFile,
                    catalog = state.catalog,
                )
            }
            val overlayDownload = matchingOverlayArtifact?.let { state.downloads[it.filename] }
            val top16Allowed = HarmonyPreferences.isTop16Allowed(state.memTotalMb)
            val pcBytesMb = state.prefixCacheSummary.totalBytes / (1024.0 * 1024.0)
            val stBytesMb = state.stateCacheSummary.totalBytes / (1024.0 * 1024.0)
            val totalSessionFiles = state.prefixCacheSummary.fileCount + state.stateCacheSummary.fileCount
            val totalSessionMb = pcBytesMb + stBytesMb

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "V1.1 / V2 Engine Controls (Overlay, RSI, Cache & NPU)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )

                    // Swift-Qwen4 Runtime Dense Overlay (+0 B RAM) + 1-Tap Optional Download
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Swift-Qwen4 Reasoning Overlay",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = when {
                                        overlayReady ->
                                            "+0 B RAM · Shorter <think> chains · Higher DFlash2 acceptance (${installedOverlay?.file?.name.orEmpty()})"
                                        overlayDownload != null && (overlayDownload.state == "RUNNING" || overlayDownload.state == "ENQUEUED") ->
                                            "Downloading ${overlayDownload.filename} · ${overlayDownload.percent}%…"
                                        else ->
                                            "+0 B RAM · Optional ${matchingOverlayArtifact?.filename ?: ModelCatalog.V4_OVERLAY_FILENAME} · Streams in-place on load"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.swiftOverlayEnabled && overlayReady,
                                enabled = overlayReady,
                                onCheckedChange = { enabled ->
                                    vm.setSwiftOverlayEnabled(enabled)
                                    onToast(
                                        if (state.telemetry.running) {
                                            "Overlay updated — tap Apply & Restart Engine"
                                        } else {
                                            "Swift-Qwen4 overlay ${if (enabled) "enabled" else "disabled"}"
                                        },
                                    )
                                },
                            )
                        }
                        if (!overlayReady && (overlayDownload == null || (overlayDownload.state != "RUNNING" && overlayDownload.state != "ENQUEUED"))) {
                            OutlinedButton(
                                onClick = {
                                    onRequestNotifications()
                                    onToast(vm.downloadMatchingSwiftOverlay())
                                },
                            ) {
                                Icon(Icons.Default.CloudDownload, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Download Swift Overlay (+0 B RAM)")
                            }
                        }
                    }

                    // Verifiable RSI Preset (Self-Verification & Optional Logprobs)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Verifiable RSI Mode (${state.rsiPreset.shortLabel})",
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
                                        onToast("Verifiable RSI: ${preset.menuTitle}")
                                    },
                                    label = { Text(preset.shortLabel, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                    }

                    // Q4PC Prefix Cache RAM LRU + Clear Prefix Cache
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Prefix Cache RAM LRU (Sticky L0 System Prompt)",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Auto keeps 2 RAM slots on >=14.5 GiB RAM (>=640 MiB free) for 26–71× faster warm TTFT.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        val ramSlotChoices = listOf(
                            HarmonyPreferences.PREFIX_RAM_SLOTS_AUTO to "Auto (2)",
                            0 to "Disk Only",
                            1 to "1 Slot",
                            2 to "2 Slots",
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
                                        onToast("Prefix Cache RAM LRU set to $label")
                                    },
                                    label = { Text(label, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (state.prefixCacheSummary.fileCount > 0) {
                                    String.format(
                                        "Disk cache: %d .q4pc (%.1f MiB)",
                                        state.prefixCacheSummary.fileCount,
                                        pcBytesMb,
                                    )
                                } else {
                                    "Disk cache: empty"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                onClick = {
                                    vm.clearPrefixCache()
                                    onToast("Clearing Q4PC prefix cache…")
                                },
                                enabled = state.prefixCacheSummary.fileCount > 0,
                            ) {
                                Text("Clear Prefix Cache")
                            }
                        }
                    }

                    // 16 GB High-Reasoning Top-16 Experts (BS-S4)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "MoE Active Experts (Top-K)",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (top16Allowed) {
                                "16 GB+ physical RAM detected: Top-16 High-Reasoning mode unlocked (auto-falls back to Top-8 if UFS-spilled)."
                            } else {
                                "Top-16 requires >= 14.5 GiB physical DRAM (stock Top-8 active)."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = state.moeTopK == HarmonyPreferences.DEFAULT_MOE_TOP_K,
                                onClick = {
                                    vm.setMoeTopK(HarmonyPreferences.DEFAULT_MOE_TOP_K)
                                    onToast("MoE routing set to Top-8 (default)")
                                },
                                label = { Text("Top-8 (Default)", maxLines = 1, softWrap = false) },
                            )
                            FilterChip(
                                selected = state.moeTopK == HarmonyPreferences.HIGH_REASONING_MOE_TOP_K && top16Allowed,
                                enabled = top16Allowed,
                                onClick = {
                                    vm.setMoeTopK(HarmonyPreferences.HIGH_REASONING_MOE_TOP_K)
                                    onToast("High-Reasoning Top-16 enabled — restart engine to apply")
                                },
                                label = { Text("Top-16 (16 GB+)", maxLines = 1, softWrap = false) },
                            )
                        }
                    }

                    // Adaptive Speculative Depth (Wave-14C-1 EMA K in {4,6,8})
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Adaptive Speculative Depth (K=4/6/8)",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = if (state.telemetry.hasAdaptiveStats) {
                                    "EMA-adaptive DFlash2 depth · ${state.telemetry.formatAdaptiveCompact()}"
                                } else {
                                    "Dynamically tunes DFlash2 draft depth K ∈ {4,6,8} from live acceptance EMA (default: Off)."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.draftAdaptiveEnabled,
                            onCheckedChange = { enabled ->
                                vm.setDraftAdaptiveEnabled(enabled)
                                onToast("Adaptive Speculative Depth (K=4/6/8) ${if (enabled) "enabled" else "disabled"}")
                            },
                        )
                    }

                    // Spine-Tree Speculation (Wave-14C-2 Confidence-Adaptive 1-2 Fork K=8 Tree, +0 B DDR)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Spine-Tree Speculation (K=8 Forks)",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = if (state.telemetry.hasTreeStats) {
                                    "1–2 confidence-adaptive forks (+0 B DDR) · ${state.telemetry.formatTreeCompact()}"
                                } else {
                                    "Confidence-adaptive 1–2 fork K=8 spine tree (+0 B DDR); auto-falls back to linear K on older DSP builds (default: Off)."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.draftTreeEnabled,
                            onCheckedChange = { enabled ->
                                vm.setDraftTreeEnabled(enabled)
                                onToast("Spine-Tree Speculation (K=8 Forks) ${if (enabled) "enabled" else "disabled"}")
                            },
                        )
                    }

                    // RAM-Only Typing Pre-Warm (Wave-15B POST /api/prewarm, 0 B flash wear)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Typing Pre-Warm (RAM-Only)",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "0 B flash wear · Prefills idle drafts after 350 ms (>=24 chars) into L1 RAM LRU; cancels immediately on Send.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.typingPrewarmEnabled,
                            onCheckedChange = { enabled ->
                                vm.setTypingPrewarmEnabled(enabled)
                                onToast("Typing Pre-Warm (0 B flash wear) ${if (enabled) "enabled" else "disabled"}")
                            },
                        )
                    }

                    // Instant Session Resume (.q4state v2 Opt-In SSD Prefix Cache + Clear Session Cache)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Instant Session Resume (.q4state Cache)",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "Opt-in 2 GiB SSD prefix tree cache (<cache>/q4state); 0 B disk writes when Off (restart engine to apply).",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = state.stateCacheEnabled,
                                onCheckedChange = { enabled ->
                                    vm.setStateCacheEnabled(enabled)
                                    onToast(
                                        if (state.telemetry.running) {
                                            "Instant Session Resume updated — tap Apply & Restart Engine"
                                        } else {
                                            "Instant Session Resume (.q4state) ${if (enabled) "enabled" else "disabled"}"
                                        },
                                    )
                                },
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (totalSessionFiles > 0) {
                                    String.format(
                                        "Session cache: %d file(s) (%d .q4state, %d .q4pc · %.1f MiB)",
                                        totalSessionFiles,
                                        state.stateCacheSummary.fileCount,
                                        state.prefixCacheSummary.fileCount,
                                        totalSessionMb,
                                    )
                                } else {
                                    "Session cache: empty (0 B on disk)"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedButton(
                                onClick = {
                                    vm.clearSessionCache()
                                    onToast("Clearing session cache (.q4state & .q4pc)…")
                                },
                                enabled = totalSessionFiles > 0,
                            ) {
                                Text("Clear Session Cache")
                            }
                        }
                    }

                    // Two-Pass Ultra Prefill (Wave-13B Experimental Solo-NPU K=512)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Two-Pass Ultra Prefill (K=512)",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Experimental Solo-NPU layer-major super-chunk prefill (K=512, GPU share forced to 0%; restart engine to apply).",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.twoPassPrefillEnabled,
                            onCheckedChange = { enabled ->
                                vm.setTwoPassPrefillEnabled(enabled)
                                onToast(
                                    if (state.telemetry.running) {
                                        "Two-Pass Ultra Prefill updated — tap Apply & Restart Engine"
                                    } else {
                                        "Two-Pass Ultra Prefill (K=512) ${if (enabled) "enabled" else "disabled"}"
                                    },
                                )
                            },
                        )
                    }

                    // Vulkan 1.4 Prefill GPU Share (HARMONY_PREFILL_GPU_SHARE)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = if (state.twoPassPrefillEnabled) {
                                "Vulkan 1.4 Prefill GPU Share (0% · Two-Pass Solo NPU)"
                            } else {
                                "Vulkan 1.4 Prefill GPU Share (${state.prefillGpuShare}%)"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (state.twoPassPrefillEnabled) {
                                "Overridden to 0% (Solo NPU) while Two-Pass Ultra Prefill (K=512) is active."
                            } else {
                                "Splits long-prompt MoE prefill across Adreno 840 Vulkan 1.4 + Hexagon v81 NPU (default: 55%)."
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            HarmonyPreferences.PREFILL_GPU_SHARE_PRESETS.forEach { pct ->
                                val chipText = if (pct == 0) "0% (NPU)" else "$pct%"
                                FilterChip(
                                    selected = state.prefillGpuShare == pct,
                                    onClick = {
                                        vm.setPrefillGpuShare(pct)
                                        onToast("Vulkan prefill share set to $chipText")
                                    },
                                    label = { Text(chipText, maxLines = 1, softWrap = false) },
                                )
                            }
                        }
                    }

                    if (state.telemetry.running && !state.telemetry.attachedExternal) {
                        OutlinedButton(
                            onClick = {
                                onRequestNotifications()
                                vm.applyEngineSettingsAndRestart()
                                onToast("Restarting engine with V1.1 settings…")
                            },
                        ) {
                            Text("Apply V1.1 Settings & Restart Engine")
                        }
                    }
                }
            }
        }

        // 1b. Endpoint Mode Switcher (Local NPU | Custom HTTPS | Preview Demo)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Chat Backend Mode",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        EndpointMode.entries.forEach { m ->
                            val chipLabel = if (m == EndpointMode.DEMO_REPLAY) "Demo" else m.label
                            FilterChip(
                                selected = state.endpointMode == m,
                                onClick = { vm.setEndpointMode(m) },
                                label = {
                                    Text(
                                        text = chipLabel,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                },
                            )
                        }
                    }
                    if (state.endpointMode == EndpointMode.CUSTOM_URL) {
                        OutlinedTextField(
                            value = customUrlInput,
                            onValueChange = { customUrlInput = it },
                            label = { Text("HTTPS OpenAI Base URL (e.g. https://.../v1)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = customKeyInput,
                            onValueChange = { customKeyInput = it },
                            label = { Text("Optional Bearer API Key") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        val urlErr = EndpointConfig.validateCustomUrl(customUrlInput)
                        if (urlErr != null && customUrlInput.isNotBlank()) {
                            Text(urlErr, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                        Button(onClick = {
                            vm.setCustomEndpoint(customUrlInput, customKeyInput)
                            onToast("Saved Custom HTTPS endpoint")
                        }) {
                            Text("Save Custom Endpoint")
                        }
                    }
                }
            }
        }

        // 2. 1-Tap Hermes APK Integration
        item {
            val hermesSnippet = remember(state.port, state.apiKey, state.telemetry.modelProfile) {
                vm.buildHermesConfigSnippet()
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Hermes APK Integration",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Point Hermes APK to Harmony's loopback endpoint so both apps share one loaded model in RAM. " +
                            "/v1/chat/completions automatically caches >=64-tok system prompts in Sticky L0 RAM (26–71× faster warm TTFT) " +
                            "and supports OpenAI \"logprobs\": true / \"top_logprobs\": 0..5 for DeepConf & local RSI loops.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = hermesSnippet,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                    Button(onClick = { copyWithToast("Hermes APK config", hermesSnippet) }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Copy Hermes Config")
                    }
                }
            }
        }

        // 3. 1-Tap Termux / Python OpenAI SDK Snippet
        item {
            val pythonSnippet = remember(state.port, state.apiKey, state.reasoningEffort, state.telemetry.modelProfile) {
                vm.buildTermuxPythonSnippet()
            }
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Termux & Python OpenAI SDK",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Supports Sticky L0 System-Prompt Prefix Caching (26–71× faster warm TTFT) and OpenAI \"logprobs\": true / \"top_logprobs\": 0..5 (0% overhead when false) for DeepConf / local RSI loops.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = pythonSnippet,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                    Button(onClick = { copyWithToast("Termux Python snippet", pythonSnippet) }) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Copy Python Snippet")
                    }
                }
            }
        }

        // 4. Security, API Key & LAN Binding (Mandatory Bearer Key when LAN enabled!)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "API Security & Network Binding",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        OutlinedTextField(
                            value = portInput,
                            onValueChange = {
                                portInput = it.filter { ch -> ch.isDigit() }.take(5)
                                vm.setPort(portInput)
                            },
                            label = { Text("Port") },
                            singleLine = true,
                            modifier = Modifier.width(120.dp),
                        )
                        Spacer(Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Expose on LAN (0.0.0.0)", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "Requires mandatory Bearer API key",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.lanEnabled,
                            onCheckedChange = { vm.setLanEnabled(it) },
                        )
                    }

                    Text(
                        text = if (state.apiKey.isBlank()) {
                            "Bearer Key: disabled (loopback 127.0.0.1 open to local apps)"
                        } else {
                            "Bearer Key: ${state.apiKey.take(12)}••••••••"
                        },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            vm.regenerateApiKey()
                            onToast("Generated new 192-bit Bearer API key")
                        }) {
                            Icon(Icons.Default.Key, contentDescription = null)
                            Spacer(Modifier.width(4.dp))
                            Text("Generate Key")
                        }
                        if (state.apiKey.isNotBlank()) {
                            OutlinedButton(onClick = { copyWithToast("Bearer API key", state.apiKey) }) {
                                Text("Copy Key")
                            }
                            if (!state.lanEnabled) {
                                OutlinedButton(onClick = { vm.clearApiKey() }) {
                                    Text("Clear")
                                }
                            }
                        }
                    }
                }
            }
        }

        // 5. PII-Free Diagnostics & Open-Source Provenance
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Hardware Diagnostics & Open-Source Build",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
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
                    Text(
                        text = "Flavor: ${BuildConfig.FLAVOR_LABEL} (${BuildConfig.APPLICATION_ID}) • " +
                            "PageSize: ${state.deviceProbe.pageSize} B • " +
                            "FastRPC: ${state.deviceProbe.hasCdsprpc} • i8mm: ${state.deviceProbe.hasI8mm}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = "Engine Capabilities • ${state.engineCapabilities.engineFamily}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = "Source: ${state.engineCapabilities.modelSourceStatus}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.secondary,
                            )
                            Text(
                                text = "Kernel: ${state.engineCapabilities.fitqKernelStatus}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "DFlash2: ${state.engineCapabilities.dflash2Status}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "Swift Overlay: ${state.engineCapabilities.swiftOverlayStatus}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "Q4PC Cache: ${state.engineCapabilities.q4pcRamLruStatus}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (state.telemetry.hasAdaptiveStats) {
                                Text(
                                    text = "Adaptive Spec: ${state.telemetry.formatAdaptiveDiagnostics()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                            }
                            if (state.telemetry.hasTreeStats) {
                                Text(
                                    text = "Spine Tree: ${state.telemetry.formatTreeDiagnostics()}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary,
                                )
                            }
                        }
                    }
                    Text(
                        text = "App: ${ModelCatalog.ANDROID_REPO_URL}\nEngine: ${ModelCatalog.GITHUB_REPO_URL}\nWeights: ${ModelCatalog.HF_REPO_ID}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    state.fastRpcProbe?.let { p ->
                        Text(
                            text = p.humanDiagnosis,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (p.ok) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { vm.runFastRpcSelfTest() },
                            enabled = !state.isProbingNpu,
                        ) {
                            Text(if (state.isProbingNpu) "Probing…" else "Run 1s NPU Probe")
                        }
                        OutlinedButton(
                            onClick = { copyWithToast("PII-free diagnostics", vm.buildPiiFreeDiagnostics()) },
                        ) {
                            Icon(Icons.Default.BugReport, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("Copy Diagnostics")
                        }
                    }
                }
            }
        }

        // 6. Per-OEM Background Survival Guidance (Play-Safe: opens standard App Info only)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Background Survival (${state.oemGuide.oemName})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = if (state.ignoringBatteryOpt) {
                            "Battery Optimization: Unrestricted (Recommended)"
                        } else {
                            "Battery Optimization: Optimized — ${state.oemGuide.steps}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(onClick = {
                        runCatching {
                            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                            context.startActivity(intent)
                        }
                    }) {
                        Text("Open App Battery Settings")
                    }
                }
            }
        }
    }
}
