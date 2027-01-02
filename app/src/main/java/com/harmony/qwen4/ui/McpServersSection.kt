// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.agent.CrossDeviceWorkflowTemplate
import com.harmony.qwen4.agent.HarmonyMcpQuickSetupGuide
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpAuthMode
import com.harmony.qwen4.mcp.McpConfigImportResult
import com.harmony.qwen4.mcp.McpDevicePresetKind
import com.harmony.qwen4.mcp.McpElicitationAction
import com.harmony.qwen4.mcp.McpElicitationRequest
import com.harmony.qwen4.mcp.McpElicitationResponse
import com.harmony.qwen4.mcp.McpHumanReadableFormatter
import com.harmony.qwen4.mcp.McpPolicyFirewall
import com.harmony.qwen4.mcp.McpPolicyProfile
import com.harmony.qwen4.mcp.McpQrScannerBridge
import com.harmony.qwen4.mcp.McpRiskTier
import com.harmony.qwen4.mcp.McpServerConfig
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpTofuVerificationResult
import com.harmony.qwen4.mcp.McpToolApprovalRequest
import com.harmony.qwen4.mcp.PcControlLiveState
import org.json.JSONObject

/**
 * Settings section for Bidirectional Streamable-HTTP MCP Servers (PC Control & Tools),
 * featuring the 1-click `Windows PC (harmony_mcp)` preset, Policy Profile picker
 * (`Read-Only` / `Balanced` / `Full`), OAuth 2.1 PKCE + 6-digit PIN / Bearer controls,
 * and discovered tool count badges.
 */
internal fun normalizeMcpDisplayCopy(raw: String): String = raw
    .replace("harmony_mcp v1.0.0", "harmony_mcp v1.2.2")
    .replace("harmony_mcp v1.1.0", "harmony_mcp v1.2.2")
    .replace("gemini-pc-mcp", "harmony_mcp")

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun McpServersSettingsSection(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onToast: (String) -> Unit,
) {
    val strings = LocalAppStrings.current
    val context = LocalContext.current
    val mcp = strings.mcp
    val aw = strings.audioWorkflow
    val clipboard = LocalClipboard.current
    var selectedPresetKind by remember { mutableStateOf(McpDevicePresetKind.PC) }
    var pcHostInput by rememberSaveable { mutableStateOf("127.0.0.1") }
    var pcUseHttps by rememberSaveable { mutableStateOf(false) }
    var showAddCustomDialog by rememberSaveable { mutableStateOf(false) }
    var showImportJsonDialog by rememberSaveable { mutableStateOf(false) }
    var showPastePairUriDialog by rememberSaveable { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { vm.stopMcpLanMdnsScan() }
    }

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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = mcp.sectionTitle,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = normalizeMcpDisplayCopy(mcp.sectionSubtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // 1-Click Windows PC (harmony_mcp) Preset Card
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Computer,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            text = normalizeMcpDisplayCopy(mcp.pcPresetTitle),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    Text(
                        text = normalizeMcpDisplayCopy(mcp.pcPresetSubtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        McpDevicePresetKind.entries.forEach { kind ->
                            FilterChip(
                                selected = selectedPresetKind == kind,
                                onClick = { selectedPresetKind = kind },
                                label = {
                                    Text(
                                        "${isolateLtr(kind.defaultHandle)} · ${kind.displayName}",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = pcHostInput,
                        onValueChange = { pcHostInput = it },
                        label = { Text(if (strings.isArabic) "عنوان الجهاز أو IP" else "Host / LAN IP") },
                        supportingText = {
                            Text(
                                text = if (strings.isArabic) {
                                    "عنوان LAN أو Tailscale أو \u2066127.0.0.1\u2069"
                                } else {
                                    "LAN IP, Tailscale hostname, or 127.0.0.1"
                                },
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = pcUseHttps,
                            onClick = { pcUseHttps = !pcUseHttps },
                            label = {
                                Text(
                                    isolateLtr(if (pcUseHttps) "HTTPS 8765" else "HTTP 8765"),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            },
                        )
                        Button(
                            onClick = {
                                val candidate = McpServerStore.createDevicePreset(
                                    kind = selectedPresetKind,
                                    host = pcHostInput,
                                    port = selectedPresetKind.defaultPort,
                                    useHttps = pcUseHttps,
                                )
                                val urlErr = McpPolicyFirewall.validateEndpointUrl(candidate.endpointUrl)
                                if (urlErr != null) {
                                    onToast(urlErr)
                                } else {
                                    val added = vm.addMcpDevicePreset(
                                        kind = selectedPresetKind,
                                        host = pcHostInput,
                                        port = selectedPresetKind.defaultPort,
                                        useHttps = pcUseHttps,
                                    )
                                    onToast("${isolateLtr(added.handle)} (${added.name}) -> ${isolateLtr(added.endpointUrl)}")
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                        ) {
                            Text(
                                "${mcp.pcPresetConnectBtn} ${isolateLtr(selectedPresetKind.defaultHandle)}",
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    // MCP-02 Zero-CAMERA QR Pairing + Deep-Link Fallback + LAN mDNS (_mcp._tcp) Discovery
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                McpQrScannerBridge.scanPairingQrZeroCamera(
                                    context = context,
                                    onScanned = { raw ->
                                        vm.handleMcpPairDeepLink(raw) { _, msg -> onToast(msg) }
                                    },
                                    onFallbackRequired = { reason ->
                                        onToast(reason)
                                        showPastePairUriDialog = true
                                    },
                                )
                            },
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.QrCodeScanner, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (strings.isArabic) "مسح QR" else "Scan QR", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = { showPastePairUriDialog = true },
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text(if (strings.isArabic) "لصق رابط الاقتران" else "Paste Pair URI", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = {
                                if (state.mcpLanScanning) vm.stopMcpLanMdnsScan() else vm.startMcpLanMdnsScan()
                            },
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (state.mcpLanScanning) {
                                    if (strings.isArabic) "إيقاف المسح" else "Stop LAN Scan"
                                } else {
                                    if (strings.isArabic) "اكتشاف LAN" else "Scan LAN (_mcp._tcp)"
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (state.mcpLanStatusMessage.isNotBlank() && (state.mcpLanScanning || state.mcpLanDiscoveredServices.isNotEmpty())) {
                        Text(
                            text = state.mcpLanStatusMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    state.mcpLanDiscoveredServices.forEach { svc ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            FlowRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .semantics(mergeDescendants = true) {},
                                ) {
                                    Text(
                                        text = "${isolateLtr(svc.handle)} · ${svc.displayName}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Text(
                                            text = svc.endpointUrl,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                                textDirection = TextDirection.Ltr,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Button(
                                    onClick = {
                                        val added = vm.addDiscoveredLanMcpService(svc)
                                        onToast(
                                            if (strings.isArabic) {
                                                "تمت إضافة ${isolateLtr(added.handle)} (${isolateLtr(added.endpointUrl)})"
                                            } else {
                                                "Added ${added.handle} (${added.endpointUrl})"
                                            },
                                        )
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                ) {
                                    Text(if (strings.isArabic) "إضافة" else "Add", maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }

            // Configured MCP Servers List
            if (state.mcpServers.isEmpty()) {
                Text(
                    text = mcp.noServersHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                state.mcpServers.forEach { server ->
                    McpServerEntryCard(
                        server = server,
                        isBusy = state.mcpBusyServerId == server.id,
                        liveControl = state.pcControlStates[server.id],
                        strings = mcp,
                        isArabic = strings.isArabic,
                        onToggleEnabled = { vm.setMcpServerEnabled(server.id, it) },
                        onSelectProfile = { vm.setMcpServerPolicyProfile(server.id, it) },
                        onSaveBearer = { tok ->
                            vm.saveMcpBearerToken(server.id, tok)
                            onToast(
                                if (strings.isArabic) {
                                    "تم حفظ رمز Bearer المشفّر لـ ${server.name}"
                                } else {
                                    "Saved encrypted Bearer token for ${server.name}"
                                },
                            )
                        },
                        onSaveCustomHeaders = { headers ->
                            vm.saveMcpCustomHeaders(server.id, headers)
                            onToast(
                                if (strings.isArabic) {
                                    "تم حفظ ${headers.size} ترويسات مشفّرة لـ ${server.name}"
                                } else {
                                    "Saved ${headers.size} encrypted custom header(s) for ${server.name}"
                                },
                            )
                        },
                        onPairPin = { pin, onPairedSuccess ->
                            vm.pairMcpServerWithPin(server.id, pin) { ok, msg ->
                                if (ok) onPairedSuccess()
                                onToast(msg)
                            }
                        },
                        onDiscover = {
                            vm.discoverMcpServerTools(server.id) { _, msg -> onToast(msg) }
                        },
                        onToggleLiveEvents = {
                            val live = state.pcControlStates[server.id]?.connected == true
                            if (live) vm.stopPcControlEvents(server.id) else vm.startPcControlEvents(server.id)
                        },
                        onTogglePcPause = {
                            vm.togglePcControlPause(server.id) { _, msg -> onToast(msg) }
                        },
                        onEmergencyStop = {
                            vm.sendPcControlEmergencyStop(server.id) { _, msg -> onToast(msg) }
                        },
                        onRemove = {
                            vm.stopPcControlEvents(server.id)
                            vm.removeMcpServer(server.id)
                            onToast(if (strings.isArabic) "تمت إزالة ${server.name}" else "Removed ${server.name}")
                        },
                    )
                }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { showAddCustomDialog = true },
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(mcp.addCustomBtn, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = { showImportJsonDialog = true },
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text(
                        if (strings.isArabic) "استيراد \u2066JSON\u2069" else "Import JSON",
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Companion harmony_mcp v1.2.2 One-Line Quick Setup (Windows / macOS / Linux)
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Terminal,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = normalizeMcpDisplayCopy(aw.mcpQuickSetupTitle),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    Text(
                        text = normalizeMcpDisplayCopy(aw.mcpQuickSetupSubtitle),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HarmonyMcpQuickSetupGuide.PLATFORM_COMMANDS.forEach { cmd ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .semantics(mergeDescendants = true) {},
                                ) {
                                    Text(
                                        text = "${cmd.osLabel} · ${isolateLtr(cmd.binaryName)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                        Text(
                                            text = cmd.oneLineCommand,
                                            style = dynamicTextStyleForDirection(
                                                MaterialTheme.typography.labelSmall.copy(
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                ),
                                                LayoutDirection.Ltr,
                                            ),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        clipboard.nativeClipboard.setPrimaryClip(ClipData.newPlainText("mcp_command", cmd.oneLineCommand))
                                        onToast("${aw.mcpCopyCmdToastPrefix} ${cmd.osLabel}")
                                    },
                                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ContentCopy,
                                        contentDescription = if (strings.isArabic) "نسخ أمر ${cmd.osLabel}" else "Copy ${cmd.osLabel} command",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Harmony v3 Cross-Device Agent Workflows (Phone <-> Paired PC/Mac/Linux)
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.25f),
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.35f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = aw.workflowsCardTitle,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.semantics { heading() },
                        )
                    }
                    Text(
                        text = aw.workflowsCardSubtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val workflowItems = listOf(
                        Triple(CrossDeviceWorkflowTemplate.SCAN_AND_SEND_TO_PC, aw.wfScanToPcTitle, aw.wfScanToPcDesc),
                        Triple(CrossDeviceWorkflowTemplate.VOICE_NOTE_TO_ACTION_PLAN, aw.wfVoiceToActionsTitle, aw.wfVoiceToActionsDesc),
                        Triple(CrossDeviceWorkflowTemplate.DEEP_LOCAL_RESEARCH_TO_DESKTOP, aw.wfResearchToDesktopTitle, aw.wfResearchToDesktopDesc),
                    )
                    workflowItems.forEach { (template, title, desc) ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            FlowRow(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .weight(1f, fill = false)
                                        .semantics(mergeDescendants = true) {},
                                ) {
                                    Text(
                                        text = title,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = desc,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                OutlinedButton(
                                    onClick = {
                                        vm.launchCrossDeviceWorkflow(
                                            template = template,
                                            targetHandle = selectedPresetKind.defaultHandle,
                                            onFeedback = onToast,
                                        )
                                    },
                                    shape = RoundedCornerShape(12.dp),
                                ) {
                                    Text(aw.wfRunBtn, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    state.pendingCrossDeviceConfirmation?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.resolveCrossDeviceConfirmation(pending.taskId, approved = false) },
            title = { Text(aw.wfConfirmPushTitle) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "${aw.wfConfirmPushBodyPrefix} ${isolateLtr(pending.targetHandle)} (${isolateLtr(pending.toolName)}):",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = pending.contentPreview,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.padding(10.dp),
                            maxLines = 8,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { vm.resolveCrossDeviceConfirmation(pending.taskId, approved = false) },
                ) {
                    Text(aw.wfKeepLocalBtn)
                }
            },
            confirmButton = {
                Button(
                    onClick = { vm.resolveCrossDeviceConfirmation(pending.taskId, approved = true) },
                ) {
                    Text(aw.wfConfirmPushBtn)
                }
            },
        )
    }

    if (showImportJsonDialog) {
        ImportMcpJsonDialog(
            cancelLabel = strings.cancelLabel,
            onDismiss = { showImportJsonDialog = false },
            onImport = { raw ->
                val res = vm.importMcpServersJson(raw)
                if (res.importedServers.isNotEmpty() && res.stdioSuggestions.isEmpty() && res.errors.isEmpty()) {
                    onToast(
                        if (strings.isArabic) {
                            "تم استيراد ${isolateLtr(res.importedServers.size.toString())} خادم \u2066MCP\u2069"
                        } else {
                            "Imported ${res.importedServers.size} MCP server(s)"
                        },
                    )
                    showImportJsonDialog = false
                }
                res
            },
        )
    }

    if (showPastePairUriDialog) {
        var pairUriInput by rememberSaveable { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showPastePairUriDialog = false },
            title = { Text(if (strings.isArabic) "اقتران عبر رابط harmony-mcp://pair" else "Pair via harmony-mcp://pair URI") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (strings.isArabic) {
                            "الصق رابط الاقتران المنسوخ من harmony-mcp على الحاسوب (يعمل دون صلاحية الكاميرا)."
                        } else {
                            "Paste the pairing URI copied from harmony-mcp on your desktop (zero CAMERA permission fallback)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = pairUriInput,
                        onValueChange = { pairUriInput = it },
                        label = { Text("harmony-mcp://pair?...") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pairUriInput.isNotBlank(),
                    onClick = {
                        val raw = pairUriInput.trim()
                        showPastePairUriDialog = false
                        vm.handleMcpPairDeepLink(raw) { _, msg -> onToast(msg) }
                    },
                ) {
                    Text(mcp.pairWithPinBtn)
                }
            },
            dismissButton = {
                TextButton(onClick = { showPastePairUriDialog = false }) {
                    Text(strings.cancelLabel)
                }
            },
        )
    }

    if (showAddCustomDialog) {
        AddCustomMcpServerDialog(
            strings = mcp,
            cancelLabel = strings.cancelLabel,
            saveLabel = strings.saveLabel,
            onDismiss = { showAddCustomDialog = false },
            onSave = { handle, name, url, authMode, profile, bearer, customHeadersRaw ->
                val urlErr = McpPolicyFirewall.validateEndpointUrl(url)
                if (urlErr != null) {
                    onToast(urlErr)
                } else {
                    val normHandle = McpServerStore.normalizeHandle(handle.ifBlank { name.ifBlank { "mcp" } })
                    val id = McpServerStore.sanitizeServerId(normHandle)
                    val parsedHeaders = if (authMode == McpAuthMode.CUSTOM_HEADERS) {
                        McpServerStore.parseCustomHeadersText(customHeadersRaw)
                    } else {
                        emptyMap()
                    }
                    vm.upsertMcpServer(
                        config = McpServerConfig(
                            id = id,
                            handle = normHandle,
                            name = name.trim().ifBlank { normHandle },
                            endpointUrl = url.trim(),
                            enabled = true,
                            presetKind = McpServerConfig.PRESET_CUSTOM,
                            authMode = authMode,
                            policyProfile = profile,
                        ),
                        bearerToken = bearer.takeIf { authMode == McpAuthMode.BEARER && it.isNotBlank() },
                        customHeaders = parsedHeaders,
                    )
                    showAddCustomDialog = false
                    onToast(
                        if (strings.isArabic) {
                            "تم حفظ خادم \u2066MCP\u2069 ${isolateLtr(normHandle)}"
                        } else {
                            "Saved MCP server $normHandle"
                        },
                    )
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpServerEntryCard(
    server: McpServerConfig,
    isBusy: Boolean,
    liveControl: PcControlLiveState?,
    strings: McpStrings,
    isArabic: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onSelectProfile: (McpPolicyProfile) -> Unit,
    onSaveBearer: (String) -> Unit,
    onSaveCustomHeaders: (Map<String, String>) -> Unit,
    onPairPin: (String, () -> Unit) -> Unit,
    onDiscover: () -> Unit,
    onToggleLiveEvents: () -> Unit,
    onTogglePcPause: () -> Unit,
    onEmergencyStop: () -> Unit,
    onRemove: () -> Unit,
) {
    var pinInput by remember(server.id) { mutableStateOf("") }
    var bearerInput by remember(server.id) { mutableStateOf("") }
    var customHeadersInput by remember(server.id) { mutableStateOf("") }
    var showRemoveConfirmDialog by remember(server.id) { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.40f),
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Text(
                                text = isolateLtr(server.handle),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            )
                        }
                        Text(
                            text = server.name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = RoundedCornerShape(999.dp),
                        ) {
                            Text(
                                text = "${server.discoveredTools.size} ${strings.toolsBadgeSuffix}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            )
                        }
                        if (server.hasStoredCredentials) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(999.dp),
                            ) {
                                Text(
                                    text = strings.pairedBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = server.endpointUrl,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                textDirection = TextDirection.Ltr,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
                val toggleServerDesc = if (isArabic) "تفعيل خادم ${server.name}" else "Enable ${server.name}"
                Switch(
                    checked = server.enabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.semantics { contentDescription = toggleServerDesc },
                )
                Spacer(Modifier.width(8.dp))
                IconButton(
                    onClick = { showRemoveConfirmDialog = true },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = if (isArabic) "إزالة خادم ${server.name}" else "Remove ${server.name}",
                        tint = MaterialTheme.colorScheme.error,
                    )
                }
            }

            // Policy Profile Picker (Read-Only / Balanced / Full)
            Text(
                text = strings.policyProfileLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val profiles = listOf(
                    McpPolicyProfile.READONLY to strings.policyReadOnlyLabel,
                    McpPolicyProfile.BALANCED to strings.policyBalancedLabel,
                    McpPolicyProfile.FULL to strings.policyFullLabel,
                )
                profiles.forEach { (prof, label) ->
                    FilterChip(
                        selected = server.policyProfile == prof,
                        onClick = { onSelectProfile(prof) },
                        label = { Text(label, maxLines = 1, softWrap = false) },
                    )
                }
            }

            // Auth controls (6-Digit Pairing PIN for OAuth 2.1 PKCE, or Bearer Token)
            when (server.authMode) {
                McpAuthMode.OAUTH_PKCE_PIN -> {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = pinInput,
                            onValueChange = { next -> pinInput = next.filter { it.isDigit() }.take(6) },
                            label = { Text(strings.pairingPinLabel) },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier
                                .weight(1f)
                                .widthIn(min = 160.dp),
                        )
                        Button(
                            onClick = {
                                val submittedPin = pinInput
                                onPairPin(submittedPin) {
                                    pinInput = ""
                                }
                            },
                            enabled = !isBusy && pinInput.length == 6,
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Icon(Icons.Default.Key, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(strings.pairWithPinBtn, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                McpAuthMode.BEARER -> {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = bearerInput,
                            onValueChange = { bearerInput = it },
                            label = { Text(strings.bearerTokenLabel) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier
                                .weight(1f)
                                .widthIn(min = 160.dp),
                        )
                        OutlinedButton(
                            onClick = {
                                onSaveBearer(bearerInput)
                                bearerInput = ""
                            },
                            enabled = bearerInput.isNotBlank(),
                        ) {
                            Text(if (isArabic) "حفظ" else "Save", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                McpAuthMode.CUSTOM_HEADERS -> {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (server.customHeaderKeys.isNotEmpty()) {
                            Text(
                                text = if (isArabic) {
                                    "الترويسات المشفّرة: ${server.customHeaderKeys.sorted().joinToString(", ")}"
                                } else {
                                    "Encrypted headers: ${server.customHeaderKeys.sorted().joinToString(", ")}"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        OutlinedTextField(
                            value = customHeadersInput,
                            onValueChange = { customHeadersInput = it },
                            label = {
                                Text(
                                    if (isArabic) "Header-Name: value (سطر لكل ترويسة)" else "Header-Name: value (one per line)",
                                )
                            },
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            OutlinedButton(
                                enabled = customHeadersInput.isNotBlank(),
                                onClick = {
                                    val parsed = McpServerStore.parseCustomHeadersText(customHeadersInput)
                                    if (parsed.isNotEmpty()) {
                                        onSaveCustomHeaders(parsed)
                                        customHeadersInput = ""
                                    }
                                },
                            ) {
                                Text(
                                    if (isArabic) "حفظ الترويسات" else "Save Headers",
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                McpAuthMode.NONE -> Unit
            }

            // Live harmony_mcp PC-Control SSE status (/api/v1/events) & 1-Tap Emergency Stop (/api/v1/control cancel_all)
            if (server.hasStoredCredentials || liveControl != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val isLive = liveControl?.connected == true
                        val isPaused = liveControl?.paused == true
                        val statusSummary = when {
                            liveControl == null -> if (isArabic) "التحكم المباشر بالحاسوب (غير متصل)" else "Live PC Control (idle)"
                            isPaused -> if (isArabic) "الحاسوب متوقف مؤقتاً" else "PC Paused (${liveControl.activeJobs} active)"
                            isLive -> if (isArabic) {
                                "متصل مباشر · ${liveControl.activeJobs} مهام نشطة"
                            } else {
                                "Live SSE · ${liveControl.activeJobs} active job(s)"
                            }
                            liveControl.lastError.isNotBlank() -> liveControl.lastError
                            else -> if (isArabic) "غير متصل" else "Disconnected"
                        }
                        Text(
                            text = statusSummary,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (isPaused) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                        if (!liveControl?.lastLabel.isNullOrBlank()) {
                            Text(
                                text = "${liveControl.lastTool.takeIf { it.isNotBlank() }?.let { "$it: " }.orEmpty()}${liveControl.lastLabel}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = onToggleLiveEvents,
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(
                                    if (isLive) {
                                        if (isArabic) "إيقاف البث" else "Disconnect SSE"
                                    } else {
                                        if (isArabic) "بث الأحداث" else "Live Events"
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            OutlinedButton(
                                onClick = onTogglePcPause,
                                enabled = !isPaused,
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Pause,
                                    contentDescription = null,
                                    modifier = Modifier.size(15.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    if (isPaused) {
                                        if (isArabic) "متوقف (من الحاسوب)" else "Paused (Host)"
                                    } else {
                                        if (isArabic) "إيقاف مؤقت" else "Pause"
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (isPaused) {
                            Text(
                                text = if (isArabic) {
                                    "مفتاح الإيقاف نشط — استأنف التشغيل من شريط مهام الحاسوب أو لوحة /ui المحلية."
                                } else {
                                    "Host kill-switch active — resume from the PC tray or local /ui dashboard."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Button(
                            onClick = onEmergencyStop,
                            shape = RoundedCornerShape(10.dp),
                            colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Icon(Icons.Default.StopCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (isArabic) "إيقاف طارئ (قطع فوري)" else "Emergency Stop (Kill-Switch)",
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                OutlinedButton(
                    onClick = onDiscover,
                    enabled = !isBusy,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (isBusy) "…" else strings.discoverToolsBtn)
                }
            }

            if (server.quarantinedTools.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    Text(
                        text = if (isArabic) {
                            "تم الحجر (تغيّر المخطط): ${isolateLtr(server.quarantinedTools.sorted().joinToString(", "))}"
                        } else {
                            "Quarantined (schema changed): ${server.quarantinedTools.sorted().joinToString(", ")}"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            if (server.lastError.isNotBlank()) {
                Text(
                    text = server.lastError,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }

    if (showRemoveConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showRemoveConfirmDialog = false },
            title = {
                Text(
                    text = if (isArabic) "إزالة خادم MCP؟" else "Remove MCP Server?",
                    fontWeight = FontWeight.Bold,
                )
            },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        text = if (isArabic) {
                            "هل تريد إزالة ${server.name} (${isolateLtr(server.handle)}) وحذف جميع بيانات الاعتماد والرموز المشفّرة المحفوظة له نهائياً؟"
                        } else {
                            "Remove ${server.name} (${server.handle}) and permanently delete its stored encrypted credentials?"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRemoveConfirmDialog = false
                        onRemove()
                    },
                ) {
                    Text(
                        text = if (isArabic) "إزالة" else "Remove",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showRemoveConfirmDialog = false }) {
                    Text(if (isArabic) "إلغاء" else "Cancel")
                }
            },
        )
    }
}

@Composable
private fun AddCustomMcpServerDialog(
    strings: McpStrings,
    cancelLabel: String,
    saveLabel: String,
    onDismiss: () -> Unit,
    onSave: (String, String, String, McpAuthMode, McpPolicyProfile, String, String) -> Unit,
) {
    var handle by rememberSaveable { mutableStateOf("@notes") }
    var name by rememberSaveable { mutableStateOf("") }
    var url by rememberSaveable { mutableStateOf("http://127.0.0.1:8765/mcp") }
    var authModeName by rememberSaveable { mutableStateOf(McpAuthMode.BEARER.name) }
    var profileName by rememberSaveable { mutableStateOf(McpPolicyProfile.BALANCED.name) }
    var bearer by rememberSaveable { mutableStateOf("") }
    var customHeadersRaw by rememberSaveable { mutableStateOf("") }
    val authMode = McpAuthMode.entries.firstOrNull { it.name == authModeName } ?: McpAuthMode.BEARER
    val profile = McpPolicyProfile.entries.firstOrNull { it.name == profileName } ?: McpPolicyProfile.BALANCED
    val isArabic = LocalAppStrings.current.isArabic

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.addCustomDialogTitle) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = handle,
                    onValueChange = { handle = it },
                    label = { Text(strings.serverHandleLabel) },
                    placeholder = { Text(strings.serverHandleHint) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(strings.serverNameLabel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(strings.endpointUrlLabel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(strings.authModeLabel, style = MaterialTheme.typography.labelSmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(
                        selected = authMode == McpAuthMode.NONE,
                        onClick = { authModeName = McpAuthMode.NONE.name },
                        label = { Text(strings.authNoneLabel) },
                    )
                    FilterChip(
                        selected = authMode == McpAuthMode.BEARER,
                        onClick = { authModeName = McpAuthMode.BEARER.name },
                        label = { Text(strings.authBearerLabel) },
                    )
                    FilterChip(
                        selected = authMode == McpAuthMode.OAUTH_PKCE_PIN,
                        onClick = { authModeName = McpAuthMode.OAUTH_PKCE_PIN.name },
                        label = { Text(strings.authOauthPinLabel) },
                    )
                    FilterChip(
                        selected = authMode == McpAuthMode.CUSTOM_HEADERS,
                        onClick = { authModeName = McpAuthMode.CUSTOM_HEADERS.name },
                        label = { Text(if (isArabic) "ترويسات مخصصة" else "Custom Headers") },
                    )
                }
                if (authMode == McpAuthMode.BEARER) {
                    OutlinedTextField(
                        value = bearer,
                        onValueChange = { bearer = it },
                        label = { Text(strings.bearerTokenLabel) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (authMode == McpAuthMode.CUSTOM_HEADERS) {
                    OutlinedTextField(
                        value = customHeadersRaw,
                        onValueChange = { customHeadersRaw = it },
                        label = {
                            Text(
                                if (isArabic) {
                                    "اسم الترويسة: القيمة (مشفّرة)"
                                } else {
                                    "Header-Name: value (encrypted)"
                                },
                            )
                        },
                        placeholder = {
                            Text(
                                text = "X-API-Key: your-secret",
                                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                            )
                        },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Text(strings.policyProfileLabel, style = MaterialTheme.typography.labelSmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(
                        selected = profile == McpPolicyProfile.READONLY,
                        onClick = { profileName = McpPolicyProfile.READONLY.name },
                        label = { Text(strings.policyReadOnlyLabel) },
                    )
                    FilterChip(
                        selected = profile == McpPolicyProfile.BALANCED,
                        onClick = { profileName = McpPolicyProfile.BALANCED.name },
                        label = { Text(strings.policyBalancedLabel) },
                    )
                    FilterChip(
                        selected = profile == McpPolicyProfile.FULL,
                        onClick = { profileName = McpPolicyProfile.FULL.name },
                        label = { Text(strings.policyFullLabel) },
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(handle, name, url, authMode, profile, bearer, customHeadersRaw) }) {
                Text(saveLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(cancelLabel)
            }
        },
    )
}

/**
 * Non-blocking contextual bottom card (`Deny / Allow Once / Always Allow`) anchored above the
 * chat composer so users can continue scrolling and reading the conversation behind it while
 * preserving tapjacking protection (`filterTouchesWhenObscured = true`) and demoting `Always Allow`
 * to a quiet text action to prevent accidental over-granting.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun McpToolApprovalBottomCard(
    request: McpToolApprovalRequest,
    onChoose: (McpApprovalChoice) -> Unit,
    modifier: Modifier = Modifier,
) {
    val appStrings = LocalAppStrings.current
    val strings = appStrings.mcp
    val isArabic = appStrings.isArabic
    val isDestructive = request.riskTier == McpRiskTier.DESTRUCTIVE ||
        request.isRugPullQuarantined ||
        request.isTaintEscalated
    val riskLabel = when (request.riskTier) {
        McpRiskTier.DESTRUCTIVE -> strings.riskDestructiveLabel
        McpRiskTier.STANDARD_WRITE -> strings.riskWriteLabel
        McpRiskTier.READ_ONLY -> strings.riskReadOnlyLabel
    }
    val summary = remember(request) {
        McpHumanReadableFormatter.formatMcpApproval(
            serverName = request.serverName,
            toolName = request.toolName,
            redactedArgsJson = request.redactedArgsJson,
            riskTier = request.riskTier,
            isRugPullQuarantined = request.isRugPullQuarantined,
        )
    }
    var showRawJson by remember(request.requestId) { mutableStateOf(false) }

    ScopedTapjackingGuard()

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(20.dp),
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(
            width = if (isDestructive) 1.5.dp else 1.dp,
            color = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
        ),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = null,
                    tint = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isArabic) summary.headlineAr else summary.headlineEn,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = "${strings.approvalServerLabel}: ${request.serverName} · ${request.toolName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Surface(
                color = if (isDestructive) {
                    MaterialTheme.colorScheme.errorContainer
                } else {
                    MaterialTheme.colorScheme.secondaryContainer
                },
                shape = RoundedCornerShape(8.dp),
            ) {
                Text(
                    text = buildString {
                        append("${strings.approvalRiskLabel}: $riskLabel")
                        if (request.isTaintEscalated) {
                            append(
                                if (isArabic) {
                                    " · تصعيد أمان (${request.taintLevel.wire})"
                                } else {
                                    " · Taint Escalated (${request.taintLevel.wire})"
                                },
                            )
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isDestructive) {
                        MaterialTheme.colorScheme.onErrorContainer
                    } else {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    },
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            val bullets = if (isArabic) summary.detailBulletsAr else summary.detailBulletsEn
            if (bullets.isNotEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        bullets.forEach { line ->
                            Text(
                                text = "• $line",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
            TextButton(
                onClick = { showRawJson = !showRawJson },
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(
                    text = if (showRawJson) {
                        if (isArabic) "إخفاء التفاصيل التقنية" else "Hide technical details"
                    } else {
                        if (isArabic) "عرض التفاصيل التقنية (JSON)" else "Show technical details (JSON)"
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            if (showRawJson) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 120.dp),
                    ) {
                        Text(
                            text = summary.rawTechnicalJson.ifBlank { request.redactedArgsJson },
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                textDirection = TextDirection.Ltr,
                            ),
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(8.dp),
                        )
                    }
                }
            }
            // Paired primary actions (Decline | Allow Once) + quiet demoted Always Allow link
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { onChoose(McpApprovalChoice.DENY) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(strings.approvalDenyBtn, color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = { onChoose(McpApprovalChoice.ALLOW_ONCE) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(strings.approvalAllowOnceBtn)
                }
                if (request.isRugPullQuarantined && !request.isTaintEscalated) {
                    OutlinedButton(
                        onClick = { onChoose(McpApprovalChoice.REAPPROVE_SCHEMA_ONCE) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = if (isArabic) "اعتماد التحديث لمرة واحدة" else "Trust updated schema",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
                if (!isDestructive) {
                    TextButton(
                        onClick = { onChoose(McpApprovalChoice.ALWAYS_ALLOW) },
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text(
                            text = strings.approvalAlwaysAllowBtn,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Non-blocking contextual bottom card for MCP `elicitation/create` input requests.
 * Persists user draft field inputs across recomposition via `rememberSaveable`.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun McpElicitationBottomCard(
    request: McpElicitationRequest,
    onRespond: (McpElicitationResponse) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isArabic = LocalAppStrings.current.isArabic
    val fieldKeys = remember(request.requestId, request.requestedSchemaJson) {
        val props = request.requestedSchemaObject().optJSONObject("properties")
        buildList {
            if (props != null) {
                val it = props.keys()
                while (it.hasNext()) add(it.next())
            }
        }.sorted()
    }
    var serializedDraft by rememberSaveable(request.requestId) { mutableStateOf("{}") }
    val fieldValues = remember(serializedDraft, fieldKeys) {
        val obj = runCatching { JSONObject(serializedDraft) }.getOrNull() ?: JSONObject()
        fieldKeys.associateWith { key -> obj.optString(key, "") }
    }
    ScopedTapjackingGuard()

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(20.dp),
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 360.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isArabic) "طلب تأكيد من خادم MCP" else "MCP Server Input Request",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (request.serverName.isNotBlank()) {
                        Text(
                            text = request.serverName,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Text(
                text = request.message.ifBlank {
                    if (isArabic) "يطلب الخادم تأكيدك قبل المتابعة." else "The MCP server requests your confirmation to continue."
                },
                style = MaterialTheme.typography.bodySmall,
            )
            val propsObj = remember(request.requestedSchemaJson) {
                request.requestedSchemaObject().optJSONObject("properties")
            }
            fieldKeys.forEach { key ->
                val propDesc = propsObj?.optJSONObject(key)?.optString("description", "").orEmpty()
                OutlinedTextField(
                    value = fieldValues[key].orEmpty(),
                    onValueChange = { next ->
                        val updated = JSONObject().apply {
                            for ((k, v) in fieldValues) put(k, if (k == key) next else v)
                        }
                        serializedDraft = updated.toString()
                    },
                    label = { Text(key) },
                    supportingText = if (propDesc.isNotBlank()) {
                        { Text(propDesc, style = MaterialTheme.typography.labelSmall) }
                    } else {
                        null
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = { onRespond(McpElicitationResponse(McpElicitationAction.DECLINE)) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(if (isArabic) "رفض" else "Decline", color = MaterialTheme.colorScheme.error)
                }
                Button(
                    onClick = {
                        val content = JSONObject().apply {
                            for ((k, v) in fieldValues) put(k, v)
                        }
                        onRespond(McpElicitationResponse(McpElicitationAction.ACCEPT, content))
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(if (isArabic) "موافقة" else "Accept")
                }
                TextButton(
                    onClick = { onRespond(McpElicitationResponse(McpElicitationAction.CANCEL)) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(if (isArabic) "إلغاء" else "Cancel")
                }
            }
        }
    }
}

/**
 * Inline ChatScreen risk-tier approval dialog (`Allow Once / Always Allow / Deny`) shown
 * whenever Qwen4 invokes a guarded/destructive MCP tool under `balanced` or `full` policy.
 */
@Composable
fun McpToolApprovalDialog(
    request: McpToolApprovalRequest,
    onChoose: (McpApprovalChoice) -> Unit,
) {
    val appStrings = LocalAppStrings.current
    val strings = appStrings.mcp
    val isArabic = appStrings.isArabic
    val isDestructive = request.riskTier == McpRiskTier.DESTRUCTIVE ||
        request.isRugPullQuarantined ||
        request.isTaintEscalated
    val riskLabel = when (request.riskTier) {
        McpRiskTier.DESTRUCTIVE -> strings.riskDestructiveLabel
        McpRiskTier.STANDARD_WRITE -> strings.riskWriteLabel
        McpRiskTier.READ_ONLY -> strings.riskReadOnlyLabel
    }
    val summary = remember(request) {
        McpHumanReadableFormatter.formatMcpApproval(
            serverName = request.serverName,
            toolName = request.toolName,
            redactedArgsJson = request.redactedArgsJson,
            riskTier = request.riskTier,
            isRugPullQuarantined = request.isRugPullQuarantined,
        )
    }
    var showRawJson by remember(request.requestId) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { onChoose(McpApprovalChoice.DENY) },
        icon = {
            Icon(
                imageVector = Icons.Default.Security,
                contentDescription = null,
                tint = if (isDestructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text(strings.approvalTitle) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (isArabic) summary.headlineAr else summary.headlineEn,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "${strings.approvalServerLabel}: ${request.serverName} · ${request.toolName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    color = if (isDestructive) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = buildString {
                            append("${strings.approvalRiskLabel}: $riskLabel")
                            if (request.isTaintEscalated) {
                                append(
                                    if (isArabic) {
                                        " · تصعيد أمان (${request.taintLevel.wire})"
                                    } else {
                                        " · Taint Escalated (${request.taintLevel.wire})"
                                    },
                                )
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isDestructive) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
                if (request.description.isNotBlank()) {
                    Text(
                        text = request.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.52f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        val bullets = if (isArabic) summary.detailBulletsAr else summary.detailBulletsEn
                        bullets.forEach { line ->
                            Text(
                                text = "• $line",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
                TextButton(
                    onClick = { showRawJson = !showRawJson },
                ) {
                    Text(
                        text = if (showRawJson) {
                            if (isArabic) "إخفاء التفاصيل التقنية" else "Hide technical details"
                        } else {
                            if (isArabic) "عرض التفاصيل التقنية (JSON)" else "Show technical details (JSON)"
                        },
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
                if (showRawJson) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 160.dp),
                        ) {
                            Text(
                                text = summary.rawTechnicalJson.ifBlank { request.redactedArgsJson },
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    textDirection = TextDirection.Ltr,
                                ),
                                modifier = Modifier
                                    .verticalScroll(rememberScrollState())
                                    .padding(10.dp),
                            )
                        }
                    }
                }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Button(
                        onClick = { onChoose(McpApprovalChoice.ALLOW_ONCE) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Text(strings.approvalAllowOnceBtn, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (request.isRugPullQuarantined && !request.isTaintEscalated) {
                        OutlinedButton(
                            onClick = { onChoose(McpApprovalChoice.REAPPROVE_SCHEMA_ONCE) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text(
                                text = if (isArabic) "اعتماد التحديث لمرة واحدة" else "Trust updated schema",
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (!isDestructive) {
                        OutlinedButton(
                            onClick = { onChoose(McpApprovalChoice.ALWAYS_ALLOW) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp),
                        ) {
                            Text(strings.approvalAlwaysAllowBtn, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = { onChoose(McpApprovalChoice.DENY) }) {
                Text(strings.approvalDenyBtn, color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@Composable
private fun ImportMcpJsonDialog(
    cancelLabel: String,
    onDismiss: () -> Unit,
    onImport: (String) -> McpConfigImportResult,
) {
    val isArabic = LocalAppStrings.current.isArabic
    var jsonInput by rememberSaveable { mutableStateOf("") }
    var lastResult by remember { mutableStateOf<McpConfigImportResult?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (isArabic) "استيراد ملف \u2066mcpServers JSON\u2069" else "Import mcpServers / servers JSON",
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (isArabic) {
                        "الصق إعداد \u2066mcpServers JSON\u2069 من \u2066Claude Desktop\u2069 أو \u2066Cursor\u2069 أو \u2066VS Code\u2069 أو \u2066Gemini CLI\u2069. تُولَّد أوامر جسر \u2066supergateway / mcp-proxy\u2069 تلقائياً لإدخالات \u2066stdio\u2069."
                    } else {
                        "Paste Claude Desktop, Cursor, VS Code, or Gemini CLI mcpServers JSON. Desktop stdio entries automatically generate supergateway / mcp-proxy bridge commands."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = jsonInput,
                    onValueChange = { jsonInput = it },
                    label = { Text(if (isArabic) "إعداد \u2066JSON\u2069" else "JSON config") },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth(),
                )
                lastResult?.let { res ->
                    if (res.importedServers.isNotEmpty()) {
                        Text(
                            text = if (isArabic) {
                                "تم الاستيراد: ${res.importedServers.joinToString { isolateLtr(it.config.handle) }}"
                            } else {
                                "Imported: ${res.importedServers.joinToString { it.config.handle }}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    res.stdioSuggestions.forEach { s ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = if (isArabic) {
                                        "${isolateLtr(s.suggestedHandle)} يستخدم \u2066stdio\u2069 لسطح المكتب — اربطه عبر \u2066HTTP\u2069 باستخدام:"
                                    } else {
                                        "${s.suggestedHandle} uses desktop stdio — bridge over HTTP with:"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = s.supergatewayCommand,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 10.5.sp,
                                                textDirection = TextDirection.Ltr,
                                            ),
                                        )
                                        Text(
                                            text = s.mcpProxyCommand,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 10.5.sp,
                                                textDirection = TextDirection.Ltr,
                                            ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                    res.errors.forEach { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { lastResult = onImport(jsonInput) },
                enabled = jsonInput.isNotBlank(),
            ) {
                Text(if (isArabic) "استيراد" else "Import")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(cancelLabel)
            }
        },
    )
}

/**
 * Explicit in-app user confirmation & input dialog for MCP `2026-07-28` `elicitation/create`
 * requests (`Accept` / `Decline` / `Cancel`), rendering requested JSON schema fields safely.
 */
@Composable
fun McpElicitationDialog(
    request: McpElicitationRequest,
    onRespond: (McpElicitationResponse) -> Unit,
) {
    val isArabic = LocalAppStrings.current.isArabic
    val fieldKeys = remember(request.requestId, request.requestedSchemaJson) {
        val props = request.requestedSchemaObject().optJSONObject("properties")
        buildList {
            if (props != null) {
                val it = props.keys()
                while (it.hasNext()) add(it.next())
            }
        }.sorted()
    }
    var fieldValues by remember(request.requestId) {
        mutableStateOf(fieldKeys.associateWith { "" })
    }

    AlertDialog(
        onDismissRequest = { onRespond(McpElicitationResponse(McpElicitationAction.CANCEL)) },
        icon = {
            Icon(
                imageVector = Icons.Default.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = {
            Text(
                text = if (isArabic) "طلب تأكيد من خادم MCP" else "MCP Server Input Request",
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (request.serverName.isNotBlank()) {
                    Text(
                        text = request.serverName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = request.message.ifBlank {
                        if (isArabic) "يطلب الخادم تأكيدك قبل المتابعة." else "The MCP server requests your confirmation to continue."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                val propsObj = remember(request.requestedSchemaJson) {
                    request.requestedSchemaObject().optJSONObject("properties")
                }
                fieldKeys.forEach { key ->
                    val propDesc = propsObj?.optJSONObject(key)?.optString("description", "").orEmpty()
                    OutlinedTextField(
                        value = fieldValues[key].orEmpty(),
                        onValueChange = { next -> fieldValues = fieldValues + (key to next) },
                        label = { Text(key) },
                        supportingText = if (propDesc.isNotBlank()) {
                            { Text(propDesc, style = MaterialTheme.typography.labelSmall) }
                        } else {
                            null
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val content = JSONObject().apply {
                        for ((k, v) in fieldValues) put(k, v)
                    }
                    onRespond(McpElicitationResponse(McpElicitationAction.ACCEPT, content))
                },
            ) {
                Text(if (isArabic) "موافقة" else "Accept")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = { onRespond(McpElicitationResponse(McpElicitationAction.CANCEL)) }) {
                    Text(if (isArabic) "إلغاء" else "Cancel")
                }
                TextButton(onClick = { onRespond(McpElicitationResponse(McpElicitationAction.DECLINE)) }) {
                    Text(if (isArabic) "رفض" else "Decline", color = MaterialTheme.colorScheme.error)
                }
            }
        },
    )
}

/**
 * Explicit Trust-On-First-Use (TOFU) LAN TLS certificate mismatch warning dialog: blocks the
 * connection by default until the user explicitly inspects and re-trusts the new SHA-256 digest.
 */
@Composable
fun McpTofuRetrustDialog(
    mismatch: McpTofuVerificationResult,
    onRetrust: () -> Unit,
    onBlock: () -> Unit,
) {
    val isArabic = LocalAppStrings.current.isArabic
    AlertDialog(
        onDismissRequest = onBlock,
        icon = {
            Icon(
                imageVector = Icons.Default.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = {
            Text(
                text = if (isArabic) "تغيّرت بصمة شهادة TLS المحلية" else "LAN TLS Certificate Changed",
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (isArabic) mismatch.messageAr else mismatch.messageEn,
                    style = MaterialTheme.typography.bodySmall,
                )
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (isArabic) {
                                "المضيف: ${isolateLtr(mismatch.hostPort)}"
                            } else {
                                "Host: ${mismatch.hostPort}"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                textDirection = if (isArabic) TextDirection.Content else TextDirection.Ltr,
                            ),
                        )
                        Text(
                            text = if (isArabic) {
                                "المثبّتة: ${isolateLtr("${mismatch.expectedSha256.take(24)}…")}"
                            } else {
                                "Pinned: ${mismatch.expectedSha256.take(24)}…"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                textDirection = if (isArabic) TextDirection.Content else TextDirection.Ltr,
                            ),
                        )
                        Text(
                            text = if (isArabic) {
                                "المرصودة: ${isolateLtr("${mismatch.observedSha256.take(24)}…")}"
                            } else {
                                "Observed: ${mismatch.observedSha256.take(24)}…"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                textDirection = if (isArabic) TextDirection.Content else TextDirection.Ltr,
                            ),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        confirmButton = {
            OutlinedButton(onClick = onRetrust) {
                Text(if (isArabic) "الوثوق بالشهادة الجديدة" else "Trust New Certificate")
            }
        },
        dismissButton = {
            Button(onClick = onBlock) {
                Text(if (isArabic) "حظر (آمن)" else "Block (Safe)")
            }
        },
    )
}
