// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.content.ClipData
import android.content.ClipDescription
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.harmony.qwen4.R
import com.harmony.qwen4.data.AgentPresetKind
import com.harmony.qwen4.data.ApiHubBindMode
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.ApiHubEndpoint
import com.harmony.qwen4.data.ApiHubEngineStatus
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.QrCodeEncoder
import com.harmony.qwen4.data.QrMatrix
import com.harmony.qwen4.engine.EngineTelemetry

/**
 * Play-compliant Dedicated API Hub Screen for Harmony's embedded OpenAI-compatible HTTP server.
 *
 * Security & Compliance:
 * - Defaults to zero-exposure USB-C loopback (`127.0.0.1:<port>`).
 * - Opt-in Local Wi-Fi / LAN mode enforces a mandatory 128-bit ephemeral Bearer token.
 * - Zero forbidden Play permissions (uses standard `NetworkInterface` IPv4 discovery and explicit
 *   `PARTIAL_WAKE_LOCK` held solely inside `HarmonyEngineService` while active).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApiHubScreen(
    state: HarmonyUiState,
    vm: HarmonyViewModel,
    onRequestNotifications: () -> Unit,
    onToast: (String) -> Unit,
    onBack: () -> Unit = {},
    backContentDescription: String? = null,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val adaptive = LocalHarmonyAdaptiveSpec.current

    var selectedPresetId by rememberSaveable { mutableStateOf(AgentPresetKind.PI.id) }
    var revealToken by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(state.lanEnabled) {
        vm.refreshLanIpAddress()
    }

    val bindMode = if (state.lanEnabled) ApiHubBindMode.LOCAL_LAN else ApiHubBindMode.USB_LOOPBACK
    val endpoint = remember(bindMode, state.port, state.mcpLocalServerPort, state.localLanIpv4, state.apiKey, state.telemetry.modelProfile) {
        val base = ApiHubConfig.buildEndpoint(
            mode = bindMode,
            port = state.port,
            lanIpv4 = state.localLanIpv4,
            bearerToken = state.apiKey,
            modelProfile = state.telemetry.modelProfile,
        )
        val effectiveMcpPort = resolveEffectiveMcpPort(httpPort = base.port, configuredMcpPort = state.mcpLocalServerPort)
        base.copy(
            mcpPort = effectiveMcpPort,
            mcpEndpointUrl = "http://${base.advertiseHost}:$effectiveMcpPort/mcp",
        )
    }
    val isPreviewDemo = remember(state.endpointMode, state.telemetry) {
        isApiHubPreviewDemo(state.endpointMode, state.telemetry)
    }
    val engineStatus = remember(state.endpointMode, state.telemetry, state.isImageHandoffActive) {
        resolveEffectiveApiHubStatus(
            endpointMode = state.endpointMode,
            telemetry = state.telemetry,
            imageHandoffActive = state.isImageHandoffActive,
        )
    }
    val selectedPreset = remember(selectedPresetId) {
        AgentPresetKind.entries.firstOrNull { it.id == selectedPresetId } ?: AgentPresetKind.PI
    }
    val rawPresetSnippet = remember(selectedPreset, endpoint) {
        ApiHubConfig.buildPresetSnippet(selectedPreset, endpoint)
    }
    val displayPresetSnippet = remember(rawPresetSnippet, selectedPreset, endpoint.bearerToken, revealToken) {
        formatApiHubPresetSnippet(
            rawSnippet = rawPresetSnippet,
            preset = selectedPreset,
            bearerToken = endpoint.bearerToken,
            revealToken = revealToken,
        )
    }
    // Respect the user's revealToken toggle when copying snippets so masked secrets are never
    // silently copied onto the clipboard unmasked (#204).
    val copyablePresetSnippet = displayPresetSnippet
    val pairingPayload = remember(endpoint) {
        unescapeJsonSlashes(ApiHubConfig.buildPairingPayloadJson(endpoint))
    }
    val qrMatrix: QrMatrix? = remember(pairingPayload, endpoint.lanReady) {
        if (!endpoint.lanReady) {
            null
        } else {
            runCatching { QrCodeEncoder.encode(pairingPayload) }.getOrNull()
        }
    }
    val qrPayloadTooLarge = endpoint.lanReady && qrMatrix == null

    val copyWithFeedback: (String, String, Boolean) -> Unit = { label, text, sensitive ->
        clipboard.nativeClipboard.setPrimaryClip(createSensitiveClipData(label, text, sensitive = sensitive))
        onToast(context.getString(R.string.api_hub_copied_toast, label))
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = backContentDescription ?: stringResource(R.string.api_hub_back_cd),
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 4.dp),
            ) {
                Text(
                    text = stringResource(R.string.api_hub_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    text = stringResource(R.string.api_hub_subtitle),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        val scrollState = rememberScrollState()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Live Server Status Card
            ApiHubStatusCard(
                engineStatus = engineStatus,
                isPreviewDemo = isPreviewDemo,
                endpoint = endpoint,
                activeBindHost = state.telemetry.bindHost,
                onStart = {
                    onRequestNotifications()
                    vm.startEngine()
                },
                onStop = { vm.stopEngine() },
                onCopyBaseUrl = {
                    copyWithFeedback(context.getString(R.string.api_hub_base_url_label), endpoint.baseUrl, false)
                },
            )

            if (adaptive.widthClass == HarmonyWidthClass.EXPANDED) {
                // Tablet / Foldable 2-column adaptive layout
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ApiHubConnectionModeCard(
                            bindMode = bindMode,
                            endpoint = endpoint,
                            lanIpv4 = state.localLanIpv4,
                            revealToken = revealToken,
                            onSelectMode = { mode ->
                                vm.setLanEnabled(mode == ApiHubBindMode.LOCAL_LAN)
                                if (mode == ApiHubBindMode.LOCAL_LAN) {
                                    vm.refreshLanIpAddress()
                                }
                            },
                            onRefreshIp = { vm.refreshLanIpAddress() },
                            onToggleRevealToken = { revealToken = !revealToken },
                            onRegenerateToken = {
                                vm.regenerateEphemeralLanToken()
                                onToast(context.getString(R.string.api_hub_token_regenerated))
                            },
                            onCopyAdbForward = {
                                copyWithFeedback(
                                    context.getString(R.string.api_hub_adb_forward_label),
                                    endpoint.adbForwardCommand,
                                    false,
                                )
                            },
                            onCopyToken = {
                                copyWithFeedback(
                                    context.getString(R.string.api_hub_token_label),
                                    endpoint.bearerToken,
                                    true,
                                )
                            },
                        )
                        ApiHubKeepAwakeCard(
                            enabled = state.apiHubKeepAwake,
                            onToggle = { vm.setApiHubKeepAwake(it) },
                        )
                        ApiHubLocalMcpCard(
                            running = state.mcpLocalServerRunning,
                            endpoint = endpoint,
                            mcpPort = endpoint.mcpPort,
                            onToggleRunning = { next ->
                                vm.setMcpLocalServerRunning(next) { _, msg -> onToast(msg) }
                            },
                            onCopyEndpoint = { url ->
                                copyWithFeedback(context.getString(R.string.api_hub_mcp_endpoint_label), url, false)
                            },
                            onCopyConfig = { json ->
                                copyWithFeedback(context.getString(R.string.api_hub_mcp_copy_config), json, true)
                            },
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ApiHubQrPairingCard(
                            endpoint = endpoint,
                            qrMatrix = qrMatrix,
                            qrPayloadTooLarge = qrPayloadTooLarge,
                            onCopyPayload = {
                                copyWithFeedback(
                                    context.getString(R.string.api_hub_qr_copy_payload),
                                    pairingPayload,
                                    true,
                                )
                            },
                        )
                        ApiHubPresetsCard(
                            selectedPreset = selectedPreset,
                            snippet = displayPresetSnippet,
                            onSelectPreset = { selectedPresetId = it.id },
                            onCopySnippet = { label -> copyWithFeedback(label, copyablePresetSnippet, true) },
                        )
                    }
                }
            } else {
                // Compact / Medium phone single-column adaptive layout
                ApiHubConnectionModeCard(
                    bindMode = bindMode,
                    endpoint = endpoint,
                    lanIpv4 = state.localLanIpv4,
                    revealToken = revealToken,
                    onSelectMode = { mode ->
                        vm.setLanEnabled(mode == ApiHubBindMode.LOCAL_LAN)
                        if (mode == ApiHubBindMode.LOCAL_LAN) {
                            vm.refreshLanIpAddress()
                        }
                    },
                    onRefreshIp = { vm.refreshLanIpAddress() },
                    onToggleRevealToken = { revealToken = !revealToken },
                    onRegenerateToken = {
                        vm.regenerateEphemeralLanToken()
                        onToast(context.getString(R.string.api_hub_token_regenerated))
                    },
                    onCopyAdbForward = {
                        copyWithFeedback(
                            context.getString(R.string.api_hub_adb_forward_label),
                            endpoint.adbForwardCommand,
                            false,
                        )
                    },
                    onCopyToken = {
                        copyWithFeedback(
                            context.getString(R.string.api_hub_token_label),
                            endpoint.bearerToken,
                            true,
                        )
                    },
                )
                ApiHubKeepAwakeCard(
                    enabled = state.apiHubKeepAwake,
                    onToggle = { vm.setApiHubKeepAwake(it) },
                )
                ApiHubLocalMcpCard(
                    running = state.mcpLocalServerRunning,
                    endpoint = endpoint,
                    mcpPort = endpoint.mcpPort,
                    onToggleRunning = { next ->
                        vm.setMcpLocalServerRunning(next) { _, msg -> onToast(msg) }
                    },
                    onCopyEndpoint = { url ->
                        copyWithFeedback(context.getString(R.string.api_hub_mcp_endpoint_label), url, false)
                    },
                    onCopyConfig = { json ->
                        copyWithFeedback(context.getString(R.string.api_hub_mcp_copy_config), json, true)
                    },
                )
                ApiHubQrPairingCard(
                    endpoint = endpoint,
                    qrMatrix = qrMatrix,
                    qrPayloadTooLarge = qrPayloadTooLarge,
                    onCopyPayload = {
                        copyWithFeedback(
                            context.getString(R.string.api_hub_qr_copy_payload),
                            pairingPayload,
                            true,
                        )
                    },
                )
                ApiHubPresetsCard(
                    selectedPreset = selectedPreset,
                    snippet = displayPresetSnippet,
                    onSelectPreset = { selectedPresetId = it.id },
                    onCopySnippet = { label -> copyWithFeedback(label, copyablePresetSnippet, true) },
                )
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

internal fun isApiHubPreviewDemo(endpointMode: EndpointMode, telemetry: EngineTelemetry): Boolean =
    endpointMode == EndpointMode.DEMO_REPLAY ||
        telemetry.backend.contains("demo", ignoreCase = true) ||
        telemetry.backend.contains("preview", ignoreCase = true) ||
        telemetry.modelProfile.contains("preview-demo", ignoreCase = true)

internal fun resolveEffectiveApiHubStatus(
    endpointMode: EndpointMode,
    telemetry: EngineTelemetry,
    imageHandoffActive: Boolean,
): ApiHubEngineStatus = if (isApiHubPreviewDemo(endpointMode, telemetry)) {
    ApiHubEngineStatus.STOPPED
} else {
    ApiHubConfig.resolveEngineStatus(
        telemetry = telemetry,
        imageHandoffActive = imageHandoffActive,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApiHubStatusCard(
    engineStatus: ApiHubEngineStatus,
    isPreviewDemo: Boolean,
    endpoint: ApiHubEndpoint,
    activeBindHost: String,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onCopyBaseUrl: () -> Unit,
) {
    val isDark = LocalHarmonyDarkTheme.current
    val isArabic = LocalIsArabic.current
    val fontScale = LocalDensity.current.fontScale
    val statusText = when {
        isPreviewDemo -> if (isArabic) "معاينة تجريبية (الخادم متوقف)" else "Preview Demo (Server Stopped)"
        engineStatus == ApiHubEngineStatus.RUNNING -> stringResource(R.string.api_hub_status_running)
        engineStatus == ApiHubEngineStatus.SUSPENDED_IMAGE_HANDOFF -> stringResource(R.string.api_hub_status_suspended)
        else -> stringResource(R.string.api_hub_status_stopped)
    }
    val statusColor = when {
        isPreviewDemo -> if (isDark) Color(0xFFFBBF24) else Color(0xFFB45309)
        engineStatus == ApiHubEngineStatus.RUNNING -> if (isDark) Color(0xFF34D399) else Color(0xFF047857)
        engineStatus == ApiHubEngineStatus.SUSPENDED_IMAGE_HANDOFF -> if (isDark) Color(0xFFFBBF24) else Color(0xFFB45309)
        else -> MaterialTheme.colorScheme.outline
    }
    val needsRestartNotice = !isPreviewDemo &&
        engineStatus == ApiHubEngineStatus.RUNNING &&
        activeBindHost.isNotBlank() &&
        activeBindHost != endpoint.bindHost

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
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Surface(
                    color = statusColor.copy(alpha = if (isDark) 0.16f else 0.10f),
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Surface(
                            color = statusColor,
                            shape = CircleShape,
                            modifier = Modifier.size(8.dp),
                        ) {}
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (engineStatus == ApiHubEngineStatus.STOPPED) {
                    Button(
                        onClick = onStart,
                        shape = RoundedCornerShape(20.dp),
                        modifier = if (fontScale >= 1.5f) Modifier.fillMaxWidth() else Modifier,
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            stringResource(R.string.api_hub_start_engine),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = onStop,
                        shape = RoundedCornerShape(20.dp),
                        modifier = if (fontScale >= 1.5f) Modifier.fillMaxWidth() else Modifier,
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            stringResource(R.string.api_hub_stop_engine),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.api_hub_base_url_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(
                                text = endpoint.baseUrl,
                                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Ltr),
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    IconButton(
                        onClick = onCopyBaseUrl,
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = stringResource(R.string.api_hub_copy_base_url_cd),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Text(
                text = stringResource(
                    R.string.api_hub_endpoint_meta,
                    endpoint.bindHost,
                    endpoint.port,
                    endpoint.modelId,
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (needsRestartNotice) {
                Text(
                    text = stringResource(R.string.api_hub_restart_to_apply),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApiHubConnectionModeCard(
    bindMode: ApiHubBindMode,
    endpoint: ApiHubEndpoint,
    lanIpv4: String,
    revealToken: Boolean,
    onSelectMode: (ApiHubBindMode) -> Unit,
    onRefreshIp: () -> Unit,
    onToggleRevealToken: () -> Unit,
    onRegenerateToken: () -> Unit,
    onCopyAdbForward: () -> Unit,
    onCopyToken: () -> Unit,
) {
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
                    imageVector = Icons.Default.Wifi,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.api_hub_mode_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = bindMode == ApiHubBindMode.USB_LOOPBACK,
                    onClick = { onSelectMode(ApiHubBindMode.USB_LOOPBACK) },
                    label = { Text(stringResource(R.string.api_hub_mode_usb)) },
                )
                FilterChip(
                    selected = bindMode == ApiHubBindMode.LOCAL_LAN,
                    onClick = { onSelectMode(ApiHubBindMode.LOCAL_LAN) },
                    label = { Text(stringResource(R.string.api_hub_mode_lan)) },
                )
            }

            if (bindMode == ApiHubBindMode.USB_LOOPBACK) {
                Text(
                    text = stringResource(R.string.api_hub_usb_secure_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(
                                text = endpoint.adbForwardCommand,
                                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        IconButton(
                            onClick = onCopyAdbForward,
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = stringResource(R.string.api_hub_copy_adb_cd),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            } else {
                Text(
                    text = stringResource(R.string.api_hub_lan_opt_in_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.weight(1f, fill = false)) {
                        Text(
                            text = stringResource(R.string.api_hub_lan_ip_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = lanIpv4.ifBlank { stringResource(R.string.api_hub_lan_ip_unavailable) },
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    OutlinedButton(
                        onClick = onRefreshIp,
                        shape = RoundedCornerShape(18.dp),
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.api_hub_refresh_ip), style = MaterialTheme.typography.labelSmall)
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                val rawTokenLabel = stringResource(R.string.api_hub_token_label)
                val accurateTokenLabel = remember(rawTokenLabel, endpoint.bearerToken) {
                    formatBearerTokenBitLengthLabel(rawTokenLabel, endpoint.bearerToken)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Key,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = accurateTokenLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }

                val shownToken = if (revealToken) {
                    endpoint.bearerToken
                } else {
                    maskBearerTokenForDisplay(endpoint.bearerToken)
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Text(
                                text = shownToken,
                                style = MaterialTheme.typography.bodySmall.copy(textDirection = TextDirection.Ltr),
                                fontFamily = FontFamily.Monospace,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        IconButton(
                            onClick = onCopyToken,
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.ContentCopy,
                                contentDescription = stringResource(R.string.api_hub_copy_token_cd),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TextButton(onClick = onToggleRevealToken) {
                        Text(
                            text = stringResource(
                                if (revealToken) R.string.api_hub_token_hide else R.string.api_hub_token_show,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    OutlinedButton(
                        onClick = onRegenerateToken,
                        shape = RoundedCornerShape(18.dp),
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.api_hub_token_regenerate), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun ApiHubKeepAwakeCard(
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .toggleable(
                    value = enabled,
                    role = Role.Switch,
                    onValueChange = onToggle,
                )
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(R.string.api_hub_keep_awake_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.api_hub_keep_awake_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = enabled,
                onCheckedChange = null,
            )
        }
    }
}

@Composable
private fun ApiHubQrPairingCard(
    endpoint: ApiHubEndpoint,
    qrMatrix: QrMatrix?,
    qrPayloadTooLarge: Boolean,
    onCopyPayload: () -> Unit,
) {
    val qrContentDesc = stringResource(R.string.api_hub_qr_title)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Default.QrCode2,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.api_hub_qr_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Text(
                text = stringResource(R.string.api_hub_qr_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth(),
            )

            if (qrMatrix != null) {
                // Always render QR on a crisp pure-white quiet-zone container for Light & Dark theme scanning
                Surface(
                    color = Color.White,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    QrMatrixCanvas(
                        matrix = qrMatrix,
                        modifier = Modifier
                            .padding(12.dp)
                            .size(188.dp)
                            .semantics { contentDescription = qrContentDesc },
                    )
                }
            } else if (qrPayloadTooLarge) {
                Text(
                    text = stringResource(R.string.api_hub_qr_payload_too_large),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                )
            } else {
                Text(
                    text = stringResource(R.string.api_hub_qr_lan_wait),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                )
            }

            // Always keep Copy Pairing JSON available whenever LAN/endpoint is ready (even if QR > 271 B!)
            if (endpoint.lanReady) {
                OutlinedButton(
                    onClick = onCopyPayload,
                    shape = RoundedCornerShape(18.dp),
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.api_hub_qr_copy_payload), style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun QrMatrixCanvas(
    matrix: QrMatrix,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val quiet = 2
        val totalModules = matrix.size + quiet * 2
        val modulePx = minOf(size.width, size.height) / totalModules.toFloat()
        val offsetX = (size.width - modulePx * totalModules) * 0.5f
        val offsetY = (size.height - modulePx * totalModules) * 0.5f

        drawRect(color = Color.White, topLeft = Offset.Zero, size = size)
        for (y in 0 until matrix.size) {
            for (x in 0 until matrix.size) {
                if (matrix[x, y]) {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(
                            offsetX + (x + quiet) * modulePx,
                            offsetY + (y + quiet) * modulePx,
                        ),
                        size = Size(modulePx + 0.35f, modulePx + 0.35f),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApiHubPresetsCard(
    selectedPreset: AgentPresetKind,
    snippet: String,
    onSelectPreset: (AgentPresetKind) -> Unit,
    onCopySnippet: (String) -> Unit,
) {
    val presetLabel: @Composable (AgentPresetKind) -> String = { kind ->
        when (kind) {
            AgentPresetKind.PI -> stringResource(R.string.api_hub_preset_pi)
            AgentPresetKind.OPENCODE -> stringResource(R.string.api_hub_preset_opencode)
            AgentPresetKind.HERMES -> stringResource(R.string.api_hub_preset_hermes)
            AgentPresetKind.CURL -> stringResource(R.string.api_hub_preset_curl)
        }
    }
    val activeLabel = presetLabel(selectedPreset)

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
                    imageVector = Icons.Default.Terminal,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = stringResource(R.string.api_hub_presets_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Text(
                text = stringResource(R.string.api_hub_presets_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                AgentPresetKind.entries.forEach { preset ->
                    FilterChip(
                        selected = preset == selectedPreset,
                        onClick = { onSelectPreset(preset) },
                        label = { Text(presetLabel(preset)) },
                    )
                }
            }

            // Force strict LTR layout & text direction on JSON/curl snippets so Arabic RTL never mirrors brackets or clips keys!
            val snippetBg = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
            val snippetScroll = rememberScrollState()
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Surface(
                    color = snippetBg,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(snippetScroll)
                                .padding(12.dp),
                        ) {
                            Text(
                                text = snippet,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.sp,
                                    textDirection = TextDirection.Ltr,
                                ),
                                softWrap = false,
                            )
                        }
                        if (snippetScroll.canScrollForward) {
                            val fadeBg = MaterialTheme.colorScheme.surfaceVariant
                            Box(
                                modifier = Modifier
                                    .matchParentSize()
                                    .drawBehind {
                                        val fadeW = 24.dp.toPx().coerceAtMost(size.width)
                                        val startX = size.width - fadeW
                                        drawRect(
                                            brush = Brush.horizontalGradient(
                                                colors = listOf(Color.Transparent, fadeBg),
                                                startX = startX,
                                                endX = size.width,
                                            ),
                                            topLeft = Offset(startX, 0f),
                                            size = Size(fadeW, size.height),
                                        )
                                    },
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                Button(
                    onClick = { onCopySnippet(activeLabel) },
                    shape = RoundedCornerShape(20.dp),
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.api_hub_copy), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApiHubLocalMcpCard(
    running: Boolean,
    endpoint: ApiHubEndpoint,
    mcpPort: Int,
    onToggleRunning: (Boolean) -> Unit,
    onCopyEndpoint: (String) -> Unit,
    onCopyConfig: (String) -> Unit,
) {
    val mcpUrl = "http://${endpoint.advertiseHost}:$mcpPort/mcp"
    val mcpSnippet = remember(endpoint, mcpPort) {
        unescapeJsonSlashes(ApiHubConfig.buildMcpClientSnippet(endpoint, mcpPort))
    }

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
            val isDark = LocalHarmonyDarkTheme.current
            val mcpRunningAccent = if (isDark) Color(0xFF34D399) else Color(0xFF047857)
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.api_hub_mcp_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics { heading() },
                    )
                    Surface(
                        color = if (running) {
                            mcpRunningAccent.copy(alpha = if (isDark) 0.16f else 0.10f)
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    ) {
                        Text(
                            text = stringResource(if (running) R.string.api_hub_mcp_running else R.string.api_hub_mcp_stopped),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (running) mcpRunningAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.api_hub_mcp_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Text(
                            text = mcpUrl,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                textDirection = TextDirection.Ltr,
                            ),
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = { onCopyEndpoint(mcpUrl) },
                        modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    ) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = stringResource(R.string.api_hub_copy_mcp_url_cd),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Text(
                text = stringResource(R.string.api_hub_mcp_tools_label),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { onToggleRunning(!running) },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(
                        imageVector = if (running) Icons.Default.Stop else Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(if (running) R.string.api_hub_mcp_stop else R.string.api_hub_mcp_start),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                OutlinedButton(
                    onClick = { onCopyConfig(mcpSnippet) },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.api_hub_mcp_copy_config),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

internal fun resolveEffectiveMcpPort(httpPort: Int, configuredMcpPort: Int): Int {
    val safeHttp = httpPort.coerceIn(1024, 65535)
    val safeMcp = configuredMcpPort.coerceIn(1024, 65535)
    if (safeMcp != safeHttp) return safeMcp
    return if (safeHttp == 65535) 65534 else safeHttp + 1
}

internal fun unescapeJsonSlashes(raw: String): String = raw.replace("\\/", "/")

internal fun maskBearerTokenForDisplay(token: String): String {
    val t = token.trim()
    return if (t.length >= 10) "${t.take(6)}••••••••••••${t.takeLast(4)}" else "••••••••"
}

internal fun computeBearerTokenEntropyBits(token: String): Int {
    val clean = token.trim()
    val payload = clean.removePrefix(ApiHubConfig.BEARER_TOKEN_PREFIX)
    val isHex = payload.isNotEmpty() && payload.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
    if (isHex && payload.length >= 32) return payload.length * 4
    val isBase64Url = payload.length == 43 && payload.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    if (isBase64Url) return 256
    return 128
}

internal fun createSensitiveClipData(
    label: String,
    text: String,
    sensitive: Boolean = true,
): ClipData {
    val clip = ClipData.newPlainText(label, text)
    if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    return clip
}

internal fun formatBearerTokenBitLengthLabel(baseLabel: String, token: String): String {
    val bits = computeBearerTokenEntropyBits(token)
    if (bits == 128) return baseLabel
    return baseLabel.replace("128", bits.toString())
}

private fun posixSingleQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

internal fun formatApiHubPresetSnippet(
    rawSnippet: String,
    preset: AgentPresetKind,
    bearerToken: String,
    revealToken: Boolean,
): String {
    var out = unescapeJsonSlashes(rawSnippet)
    if (preset == AgentPresetKind.CURL) {
        // Replace double-quoted Authorization header with POSIX single-quoted form so $, `, ", \ never expand in shells!
        val authDoubleRe = Regex("""-H\s+"Authorization:\s*Bearer\s+([^"]*)"""")
        out = authDoubleRe.replace(out) { m ->
            val tok = m.groupValues[1]
            "-H ${posixSingleQuote("Authorization: Bearer $tok")}"
        }
    }
    if (!revealToken && bearerToken.isNotBlank()) {
        out = out.replace(bearerToken, maskBearerTokenForDisplay(bearerToken))
    }
    return out
}
