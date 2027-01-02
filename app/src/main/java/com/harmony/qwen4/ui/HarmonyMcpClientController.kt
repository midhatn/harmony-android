// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import androidx.lifecycle.viewModelScope
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.mcp.DiscoveredMcpLanService
import com.harmony.qwen4.mcp.McpApprovalChoice
import com.harmony.qwen4.mcp.McpAuthMode
import com.harmony.qwen4.mcp.McpCimdClientMetadata
import com.harmony.qwen4.mcp.McpConfigImportResult
import com.harmony.qwen4.mcp.McpConfigImporter
import com.harmony.qwen4.mcp.McpCustomTabsLauncher
import com.harmony.qwen4.mcp.McpDevicePresetKind
import com.harmony.qwen4.mcp.McpElicitationAction
import com.harmony.qwen4.mcp.McpElicitationRequest
import com.harmony.qwen4.mcp.McpElicitationResponse
import com.harmony.qwen4.mcp.McpNetworkSecurityGuard
import com.harmony.qwen4.mcp.McpOAuthPkceClient
import com.harmony.qwen4.mcp.McpPairUriParser
import com.harmony.qwen4.mcp.McpPcControlClient
import com.harmony.qwen4.mcp.McpPolicyProfile
import com.harmony.qwen4.mcp.McpServerConfig
import com.harmony.qwen4.mcp.McpServerStore
import com.harmony.qwen4.mcp.McpTofuTlsMismatchException
import com.harmony.qwen4.mcp.McpTofuVerificationResult
import com.harmony.qwen4.mcp.McpToolApprovalRequest
import com.harmony.qwen4.mcp.McpToolBridge
import com.harmony.qwen4.mcp.PcControlLiveState
import com.harmony.qwen4.service.HarmonyApprovalNotificationBus
import com.harmony.qwen4.service.HarmonyNotificationCenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

internal data class PendingOAuthPkceSession(
    val authorizationEndpoint: String,
    val clientIdUrl: String,
    val codeVerifier: String,
    val stateNonce: String,
    val resource: String,
    val redirectUri: String,
    val createdAtMs: Long,
)

/**
 * Streamable-HTTP MCP client store, OAuth PKCE/PIN pairing, LAN mDNS discovery, PC-control supervisor, and tool approvals.
 */
internal class HarmonyMcpClientController(private val vm: HarmonyViewModel) {

    private val pendingOAuthPkceSessions = ConcurrentHashMap<String, PendingOAuthPkceSession>()

    internal fun recordPendingOAuthPkceSession(
        session: PendingOAuthPkceSession,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        pruneExpiredOAuthSessions(nowMs)
        while (pendingOAuthPkceSessions.size >= MAX_PENDING_OAUTH_SESSIONS) {
            val oldestKey = pendingOAuthPkceSessions.entries.minByOrNull { it.value.createdAtMs }?.key ?: break
            pendingOAuthPkceSessions.remove(oldestKey)
        }
        pendingOAuthPkceSessions[session.stateNonce] = session
    }

    internal fun consumePendingOAuthPkceSession(
        returnedState: String,
        nowMs: Long = System.currentTimeMillis(),
    ): PendingOAuthPkceSession? {
        pruneExpiredOAuthSessions(nowMs)
        val cleanState = returnedState.trim()
        if (cleanState.isEmpty()) return null
        val targetBytes = cleanState.toByteArray(Charsets.UTF_8)
        val matchedKey = pendingOAuthPkceSessions.keys.firstOrNull { key ->
            MessageDigest.isEqual(key.toByteArray(Charsets.UTF_8), targetBytes)
        } ?: return null
        val session = pendingOAuthPkceSessions.remove(matchedKey) ?: return null
        if (nowMs - session.createdAtMs > PENDING_OAUTH_SESSION_TTL_MS) return null
        return session
    }

    private fun pruneExpiredOAuthSessions(nowMs: Long) {
        val it = pendingOAuthPkceSessions.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (nowMs - entry.value.createdAtMs > PENDING_OAUTH_SESSION_TTL_MS) {
                it.remove()
            }
        }
    }

    companion object {
        internal const val MAX_PENDING_OAUTH_SESSIONS = 8
        internal const val PENDING_OAUTH_SESSION_TTL_MS = 10 * 60_000L
    }

    internal fun addMcpDevicePreset(
        kind: McpDevicePresetKind,
        host: String = "127.0.0.1",
        port: Int = kind.defaultPort,
        useHttps: Boolean = false,
    ): McpServerConfig {
        return with(vm) {
            userMutatedMcpServers.set(true)
            val preset = McpServerStore.createDevicePreset(
                kind = kind,
                host = host,
                port = port,
                useHttps = useHttps,
            )
            val updated = mcpServerStore.upsertServer(preset)
            _ui.update { it.copy(mcpServers = updated) }
            return preset
        }
    }

    internal fun addWindowsPcGeminiMcpPreset(
        host: String = "127.0.0.1",
        port: Int = McpServerStore.WINDOWS_PC_DEFAULT_PORT,
        useHttps: Boolean = false,
    ): McpServerConfig = with(vm) {
        addMcpDevicePreset(
        kind = McpDevicePresetKind.PC,
        host = host,
        port = port,
        useHttps = useHttps,
        )
    }

    internal fun upsertMcpServer(
        config: McpServerConfig,
        bearerToken: String? = null,
        customHeaders: Map<String, String> = emptyMap(),
    ) {
        with(vm) {
            userMutatedMcpServers.set(true)
            val updated = mcpServerStore.upsertServer(config)
            if (!bearerToken.isNullOrBlank()) {
                mcpServerStore.saveBearerToken(config.id, bearerToken)
            }
            if (customHeaders.isNotEmpty()) {
                mcpServerStore.saveCustomHeaders(config.id, customHeaders)
            }
            _ui.update { it.copy(mcpServers = mcpServerStore.loadServers().ifEmpty { updated }) }
        }
    }

    internal fun importMcpServersJson(rawJson: String): McpConfigImportResult {
        return with(vm) {
            userMutatedMcpServers.set(true)
            val result = McpConfigImporter.applyImportToStore(mcpServerStore, rawJson)
            _ui.update { it.copy(mcpServers = mcpServerStore.loadServers()) }
            return result
        }
    }

    internal fun removeMcpServer(serverId: String) {
        with(vm) {
            userMutatedMcpServers.set(true)
            stopPcControlEvents(serverId)
            val existing = mcpServerStore.getServer(serverId)
            val updated = mcpServerStore.removeServer(serverId)
            _ui.update { it.copy(mcpServers = updated) }
            if (existing != null) {
                viewModelScope.launch(Dispatchers.IO) {
                    mcpHttpClient.closeSession(existing.endpointUrl)
                    for (fb in existing.fallbackEndpointUrls) {
                        mcpHttpClient.closeSession(fb)
                    }
                }
            }
        }
    }

    internal fun setMcpServerEnabled(serverId: String, enabled: Boolean) {
        with(vm) {
            userMutatedMcpServers.set(true)
            if (!enabled) {
                stopPcControlEvents(serverId)
            }
            val updated = mcpServerStore.setServerEnabled(serverId, enabled)
            _ui.update { it.copy(mcpServers = updated) }
        }
    }

    internal fun setMcpServerPolicyProfile(serverId: String, profile: McpPolicyProfile) {
        with(vm) {
            userMutatedMcpServers.set(true)
            val updated = mcpServerStore.setPolicyProfile(serverId, profile)
            _ui.update { it.copy(mcpServers = updated) }
        }
    }

    internal fun saveMcpBearerToken(serverId: String, token: String) {
        with(vm) {
            userMutatedMcpServers.set(true)
            mcpServerStore.saveBearerToken(serverId, token)
            _ui.update { it.copy(mcpServers = mcpServerStore.loadServers()) }
        }
    }

    internal fun saveMcpCustomHeaders(serverId: String, headers: Map<String, String>) {
        with(vm) {
            userMutatedMcpServers.set(true)
            mcpServerStore.saveCustomHeaders(serverId, headers)
            _ui.update { it.copy(mcpServers = mcpServerStore.loadServers()) }
        }
    }

    /**
     * Stages an incoming `harmony-mcp://pair` deep link for explicit user confirmation (`#73`):
     * NEVER silently adds/overwrites an MCP server, pre-pins a TLS fingerprint, or initiates OAuth!
     */
    internal fun requestMcpPairDeepLinkConfirmation(
        rawUri: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        with(vm) {
            val parsed = McpPairUriParser.parse(rawUri)
            if (parsed == null) {
                onResult(false, "Invalid harmony-mcp://pair URI")
                return
            }
            val id = McpServerStore.sanitizeServerId(parsed.handle)
            val exists = mcpServerStore.getServer(id) != null
            val fpNote = if (parsed.tlsFingerprintSha256.isNotBlank()) {
                " · TLS SHA-256 ${parsed.tlsFingerprintSha256.take(16)}…"
            } else {
                ""
            }
            val overwriteNote = if (exists) " (will replace existing ${parsed.handle})" else ""
            val notice = "Confirm MCP pairing for ${parsed.handle} (${parsed.endpointUrl}$fpNote)$overwriteNote before connecting."
            _ui.update {
                it.copy(
                    pendingMcpPairDeepLink = PendingMcpPairDeepLink(
                        rawUri = rawUri,
                        parsed = parsed,
                        willOverwriteExisting = exists,
                    ),
                    manifestNotice = notice,
                )
            }
            onResult(true, notice)
        }
    }

    /**
     * Executes a previously staged [PendingMcpPairDeepLink] ONLY after explicit user confirmation (`#73`).
     */
    internal fun confirmMcpPairDeepLink(
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        with(vm) {
            val staged = _ui.value.pendingMcpPairDeepLink ?: run {
                onResult(false, "No pending MCP pairing request")
                return
            }
            _ui.update { it.copy(pendingMcpPairDeepLink = null) }
            val parsed = staged.parsed
            val id = McpServerStore.sanitizeServerId(parsed.handle)
            val existing = mcpServerStore.getServer(id)
            val fallbackUrls = McpServerConfig.sanitizeFallbackUrls(
                primaryEndpointUrl = parsed.endpointUrl,
                candidates = listOfNotNull(parsed.tailscaleUrl.takeIf { it.isNotBlank() }),
            )
            val serviceName = parsed.serviceName.ifBlank { existing?.discoveredServiceName.orEmpty() }
            val cfg = McpServerConfig(
                id = id,
                handle = parsed.handle,
                name = parsed.displayName,
                endpointUrl = parsed.endpointUrl,
                enabled = true,
                presetKind = McpServerConfig.PRESET_GEMINI_PC_MCP,
                authMode = McpAuthMode.OAUTH_PKCE_PIN,
                policyProfile = McpPolicyProfile.BALANCED,
                fallbackEndpointUrls = fallbackUrls,
                discoveredServiceName = serviceName,
            )
            if (parsed.tlsFingerprintSha256.isNotBlank() &&
                McpNetworkSecurityGuard.isEligibleForSelfSignedLanTofuUrl(parsed.endpointUrl)
            ) {
                mcpTofuPinStore.prePinFromPairing(parsed.endpointUrl, parsed.tlsFingerprintSha256)
            }
            upsertMcpServer(cfg)
            if (parsed.pin.length == 6) {
                pairMcpServerWithPin(cfg.id, parsed.pin) { ok, msg ->
                    _ui.update { it.copy(manifestNotice = "${cfg.handle}: $msg") }
                    onResult(ok, "${cfg.handle}: $msg")
                }
            } else {
                val msg = "Added ${cfg.handle} (${cfg.endpointUrl}) — enter 6-digit Pairing PIN to finish pairing"
                _ui.update { it.copy(manifestNotice = msg) }
                onResult(true, msg)
            }
        }
    }

    internal fun dismissMcpPairDeepLink() {
        with(vm) {
            _ui.update { it.copy(pendingMcpPairDeepLink = null) }
        }
    }

    /**
     * Safe alias preserving signature while enforcing explicit confirmation (`#73`).
     */
    internal fun handleMcpPairDeepLink(
        rawUri: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        with(vm) {
            requestMcpPairDeepLinkConfirmation(rawUri, onResult)
        }
    }

    internal fun startMcpLanMdnsScan() {
        with(vm) {
            if (!ApiHubConfig.hasLocalNetworkPermission(appContext)) {
                _ui.update {
                    it.copy(
                        mcpLanScanning = false,
                        mcpLanStatusMessage = "Local Network permission required for LAN mDNS discovery.",
                    )
                }
                return
            }
            mcpLanDiscovery.start(
                onServicesChanged = { list ->
                    _ui.update { it.copy(mcpLanDiscoveredServices = list) }
                },
                onStatusChanged = { scanning, status ->
                    _ui.update { it.copy(mcpLanScanning = scanning, mcpLanStatusMessage = status) }
                },
            )
        }
    }

    internal fun stopMcpLanMdnsScan() {
        with(vm) {
            mcpLanDiscovery.stop()
            _ui.update { it.copy(mcpLanScanning = false) }
        }
    }

    internal fun addDiscoveredLanMcpService(svc: DiscoveredMcpLanService): McpServerConfig {
        return with(vm) {
            val baseId = McpServerStore.sanitizeServerId(svc.handle)
            var id = baseId
            val existingByBase = mcpServerStore.getServer(id)
            val sameOrigin = existingByBase != null &&
                McpNetworkSecurityGuard.isSameOriginUrl(existingByBase.endpointUrl, svc.endpointUrl)
            var existing = if (sameOrigin) existingByBase else null
            if (existingByBase != null && !sameOrigin) {
                val suffix = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(svc.endpointUrl.lowercase(java.util.Locale.ROOT).toByteArray(Charsets.UTF_8))
                    .take(4)
                    .joinToString("") { "%02x".format(it) }
                id = McpServerStore.sanitizeServerId("${baseId}_$suffix")
                existing = mcpServerStore.getServer(id)?.takeIf {
                    McpNetworkSecurityGuard.isSameOriginUrl(it.endpointUrl, svc.endpointUrl)
                }
            }
            val fallbackUrls = McpServerConfig.sanitizeFallbackUrls(
                primaryEndpointUrl = svc.endpointUrl,
                candidates = listOfNotNull(svc.tailscaleUrl.takeIf { it.isNotBlank() }) +
                    existing?.fallbackEndpointUrls.orEmpty(),
            )
            val cfg = McpServerConfig(
                id = id,
                handle = if (existingByBase != null && !sameOrigin) "@$id" else svc.handle,
                name = svc.displayName,
                endpointUrl = svc.endpointUrl,
                enabled = existing?.enabled ?: true,
                presetKind = existing?.presetKind ?: McpServerConfig.PRESET_GEMINI_PC_MCP,
                authMode = existing?.authMode ?: McpAuthMode.OAUTH_PKCE_PIN,
                policyProfile = existing?.policyProfile ?: McpPolicyProfile.BALANCED,
                alwaysAllowedTools = existing?.alwaysAllowedTools ?: emptySet(),
                discoveredTools = existing?.discoveredTools ?: emptyList(),
                pinnedToolHashes = existing?.pinnedToolHashes ?: emptyMap(),
                quarantinedTools = existing?.quarantinedTools ?: emptySet(),
                customHeaderKeys = existing?.customHeaderKeys ?: emptySet(),
                lastConnectedAtMs = existing?.lastConnectedAtMs ?: 0L,
                poisonedOnDiscovery = existing?.poisonedOnDiscovery ?: false,
                fallbackEndpointUrls = fallbackUrls,
                discoveredServiceName = svc.serviceName,
            )
            // Never overwrite an already-established TOFU pin from an unauthenticated mDNS TXT record;
            // only establish an initial LAN-eligible pin when no pin exists yet for this endpoint.
            if (svc.tlsFingerprintSha256.isNotBlank() &&
                McpNetworkSecurityGuard.isEligibleForSelfSignedLanTofuUrl(svc.endpointUrl) &&
                mcpTofuPinStore.getPinnedSha256(svc.endpointUrl) == null
            ) {
                mcpTofuPinStore.prePinFromPairing(svc.endpointUrl, svc.tlsFingerprintSha256)
            }
            upsertMcpServer(cfg)
            return cfg
        }
    }

    internal fun startPcControlEvents(serverId: String) {
        with(vm) {
            val srv = mcpServerStore.getServer(serverId) ?: return
            if (!srv.enabled) return
            pcControlCalls.remove(serverId)?.cancel()
            val initialJobs = _ui.value.pcControlStates[serverId]?.activeJobs ?: 0
            pcControlSupervisor.start(
                serverId = serverId,
                routeProvider = {
                    mcpServerStore.getServer(serverId)
                        ?.takeIf { it.enabled }
                        ?.toEndpointRouteConfig()
                },
                authProvider = { forceRefresh ->
                    val fresh = mcpServerStore.getServer(serverId) ?: return@start null
                    mcpToolBridge.authorizationProviderFor(fresh).authorizationHeader(forceRefresh = forceRefresh)
                },
                customHeadersProvider = { mcpServerStore.getCustomHeaders(serverId) },
                initialActiveJobs = initialJobs,
                callbacks = com.harmony.qwen4.mcp.PcControlSupervisorCallbacks(
                    onConnected = { activeUrl ->
                        _ui.update { st ->
                            val cur = st.pcControlStates[serverId] ?: PcControlLiveState(serverId)
                            st.copy(
                                pcControlStates = st.pcControlStates + (
                                    serverId to cur.copy(
                                        connected = true,
                                        lastError = "",
                                        activeEndpointUrl = activeUrl,
                                    )
                                ),
                            )
                        }
                    },
                    onEvent = { ev, activeUrl ->
                        _ui.update { st ->
                            val cur = st.pcControlStates[serverId] ?: PcControlLiveState(serverId, connected = true)
                            val next = cur.copy(
                                connected = true,
                                paused = ev.paused ?: cur.paused,
                                activeJobs = ev.activeJobs ?: if (ev.type == "cancelled_all") 0 else cur.activeJobs,
                                lastTool = ev.tool.ifBlank { cur.lastTool },
                                lastLabel = ev.label.ifBlank {
                                    if (ev.type == "cancelled_all") "Emergency stop (${ev.cancelled ?: 0} cancelled)" else cur.lastLabel
                                },
                                serverVersion = ev.version.ifBlank { cur.serverVersion },
                                lastError = "",
                                activeEndpointUrl = activeUrl,
                            )
                            st.copy(pcControlStates = st.pcControlStates + (serverId to next))
                        }
                    },
                    onDisconnected = { err, _, pausedForBg ->
                        _ui.update { st ->
                            val cur = st.pcControlStates[serverId] ?: PcControlLiveState(serverId)
                            st.copy(
                                pcControlStates = st.pcControlStates + (
                                    serverId to cur.copy(
                                        connected = false,
                                        lastError = if (pausedForBg) "" else err.orEmpty(),
                                    )
                                ),
                            )
                        }
                    },
                ),
            )
        }
    }

    internal fun stopPcControlEvents(serverId: String) {
        with(vm) {
            pcControlCalls.remove(serverId)?.cancel()
            if (pcControlSupervisorLazy.isInitialized()) {
                pcControlSupervisorLazy.value.stop(serverId)
            }
            _ui.update { st ->
                val cur = st.pcControlStates[serverId] ?: return@update st
                st.copy(pcControlStates = st.pcControlStates + (serverId to cur.copy(connected = false)))
            }
        }
    }

    internal fun sendPcControlEmergencyStop(
        serverId: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        with(vm) {
            dispatchPcControlAction(serverId, McpPcControlClient.ACTION_CANCEL_ALL, onResult)
        }
    }

    internal fun togglePcControlPause(
        serverId: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        with(vm) {
            val currentlyPaused = _ui.value.pcControlStates[serverId]?.paused == true
            if (currentlyPaused) {
                // harmony_mcp intentionally blocks remote resume (HTTP 403) so Bearer clients can
                // never disarm the host Emergency Kill-Switch; instruct user to resume locally.
                val msg = if (resolveIsArabic(_ui.value.appLanguage)) {
                    "مفتاح الإيقاف نشط على الحاسوب — استأنف من شريط مهام الحاسوب أو لوحة /ui المحلية."
                } else {
                    "Host kill-switch is paused — resume from the PC tray or local /ui dashboard."
                }
                onResult(false, msg)
                return
            }
            dispatchPcControlAction(serverId, McpPcControlClient.ACTION_PAUSE, onResult)
        }
    }

    internal fun dispatchPcControlAction(
        serverId: String,
        action: String,
        onResult: (Boolean, String) -> Unit,
    ) {
        with(vm) {
            val srv = mcpServerStore.getServer(serverId) ?: run {
                onResult(false, "Unknown MCP server")
                return
            }
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val auth = mcpToolBridge.authorizationProviderFor(srv)
                    val headers = mcpServerStore.getCustomHeaders(serverId)
                    val res = mcpPcControlClient.sendControlAction(
                        mcpEndpointUrl = srv.endpointUrl,
                        action = action,
                        auth = auth,
                        customHeaders = headers,
                        fallbackEndpointUrls = srv.fallbackEndpointUrls,
                        lastReachableEndpointUrl = srv.lastReachableEndpointUrl,
                        onEndpointPromoted = { winnerUrl ->
                            val updated = mcpServerStore.recordReachableEndpoint(serverId, winnerUrl)
                            _ui.update { it.copy(mcpServers = updated) }
                        },
                    )
                    if (action == McpPcControlClient.ACTION_CANCEL_ALL && pcControlSupervisorLazy.isInitialized()) {
                        pcControlSupervisorLazy.value.updateActiveJobs(serverId, 0)
                    }
                    _ui.update { st ->
                        val cur = st.pcControlStates[serverId] ?: PcControlLiveState(serverId)
                        val next = cur.copy(
                            paused = res.paused ?: cur.paused,
                            activeJobs = if (action == McpPcControlClient.ACTION_CANCEL_ALL) 0 else cur.activeJobs,
                            lastLabel = res.message,
                            lastError = "",
                        )
                        st.copy(pcControlStates = st.pcControlStates + (serverId to next))
                    }
                    withContext(Dispatchers.Main) { onResult(res.ok, res.message) }
                } catch (t: Throwable) {
                    val msg = t.message ?: t.javaClass.simpleName
                    withContext(Dispatchers.Main) { onResult(false, msg) }
                }
            }
        }
    }

    internal fun pairMcpServerWithPin(
        serverId: String,
        pin: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                _ui.update { it.copy(mcpBusyServerId = serverId) }
                try {
                    val srv = mcpServerStore.getServer(serverId)
                        ?: throw IllegalArgumentException("Unknown MCP server: $serverId")
                    if (srv.fallbackEndpointUrls.isNotEmpty() || srv.discoveredServiceName.isNotBlank()) {
                        // Strictly sequential single-use 6-digit PIN pairing: LAN first (fast 3 s
                        // connect timeout) -> optional mDNS re-resolve -> Tailscale fallback ONLY on
                        // unreachable error (never racing a single-use PIN in parallel!).
                        val paired = mcpEndpointRoamer.executePairingSequentially(
                            route = srv.toEndpointRouteConfig(),
                        ) { candidateUrl ->
                            fastConnectOAuthClient.pairWithPinAndExchangeToken(
                                mcpEndpointUrl = candidateUrl,
                                pairingPin = pin,
                            )
                        }
                        mcpServerStore.saveOAuthTokens(serverId, paired.value)
                    } else {
                        mcpToolBridge.pairServerWithPin(serverId, pin)
                    }
                    val activeConvId = _ui.value.activeConversationId.ifBlank { McpToolBridge.DEFAULT_SPILL_CONV_ID }
                    val tools = mcpToolBridge.discoverToolsForServer(serverId, convId = activeConvId)
                    _ui.update { it.copy(mcpServers = mcpServerStore.loadServers(), mcpBusyServerId = null) }
                    withContext(Dispatchers.Main) {
                        onResult(true, "Paired & discovered ${tools.size} tools")
                    }
                } catch (t: Throwable) {
                    val tofuMismatch = findTofuMismatch(t)
                    val msg = tofuMismatch?.messageEn ?: (t.message ?: t.javaClass.simpleName)
                    _ui.update {
                        it.copy(
                            mcpServers = mcpServerStore.loadServers(),
                            mcpBusyServerId = null,
                            pendingMcpTofuMismatch = tofuMismatch ?: it.pendingMcpTofuMismatch,
                        )
                    }
                    withContext(Dispatchers.Main) {
                        onResult(false, msg)
                    }
                }
            }
        }
    }

    internal fun discoverMcpServerTools(
        serverId: String,
        onResult: (Boolean, String) -> Unit = { _, _ -> },
    ) {
        with(vm) {
            viewModelScope.launch(Dispatchers.IO) {
                _ui.update { it.copy(mcpBusyServerId = serverId) }
                try {
                    val activeConvId = _ui.value.activeConversationId.ifBlank { McpToolBridge.DEFAULT_SPILL_CONV_ID }
                    val tools = mcpToolBridge.discoverToolsForServer(serverId, convId = activeConvId)
                    _ui.update { it.copy(mcpServers = mcpServerStore.loadServers(), mcpBusyServerId = null) }
                    withContext(Dispatchers.Main) {
                        onResult(true, "Discovered ${tools.size} tools")
                    }
                } catch (t: Throwable) {
                    val tofuMismatch = findTofuMismatch(t)
                    val msg = tofuMismatch?.messageEn ?: (t.message ?: t.javaClass.simpleName)
                    _ui.update {
                        it.copy(
                            mcpServers = mcpServerStore.loadServers(),
                            mcpBusyServerId = null,
                            pendingMcpTofuMismatch = tofuMismatch ?: it.pendingMcpTofuMismatch,
                        )
                    }
                    withContext(Dispatchers.Main) {
                        onResult(false, msg)
                    }
                }
            }
        }
    }

    internal fun findTofuMismatch(t: Throwable?): McpTofuVerificationResult? {
        return with(vm) {
            var cur: Throwable? = t
            var depth = 0
            while (cur != null && depth < 8) {
                if (cur is McpTofuTlsMismatchException) return cur.verification
                cur = cur.cause
                depth++
            }
            return null
        }
    }

    internal fun resolveMcpApproval(
        choice: McpApprovalChoice,
        expectedRequestId: String? = null,
    ) {
        with(vm) {
            val (resolvedEntry, nextRequest) = synchronized(mcpApprovalQueueLock) {
                val entry = if (expectedRequestId == null) {
                    pendingMcpApprovals.removeFirstOrNull() ?: return
                } else {
                    val idx = pendingMcpApprovals.indexOfFirst { it.request.requestId == expectedRequestId }
                    if (idx < 0) return
                    pendingMcpApprovals.removeAt(idx)
                }
                entry to pendingMcpApprovals.firstOrNull()?.request
            }
            HarmonyApprovalNotificationBus.cancelTicket(resolvedEntry.request.requestId)
            HarmonyNotificationCenter.cancelToolApprovalNotification(appContext, resolvedEntry.request.requestId)
            _ui.update { cur ->
                val updatedGrants = if (choice == McpApprovalChoice.ALWAYS_ALLOW) {
                    SessionAutoApproveReducer.recordGrant(
                        grants = cur.sessionAutoApprovedTools,
                        serverId = resolvedEntry.request.serverId,
                        serverName = resolvedEntry.request.serverName,
                        toolName = resolvedEntry.request.toolName,
                    )
                } else {
                    cur.sessionAutoApprovedTools
                }
                val clearedAttention = if (nextRequest == null) {
                    val targetId = cur.generatingConversationId ?: cur.activeConversationId
                    cur.needsActionConversationIds - targetId
                } else {
                    cur.needsActionConversationIds
                }
                cur.copy(
                    pendingMcpApproval = nextRequest,
                    sessionAutoApprovedTools = updatedGrants,
                    needsActionConversationIds = clearedAttention,
                )
            }
            if (!uiForeground.value && nextRequest != null) {
                HarmonyApprovalNotificationBus.peekTicket(nextRequest.requestId)?.let { nextTicket ->
                    HarmonyNotificationCenter.postToolApprovalRequired(
                        context = appContext,
                        ticket = nextTicket,
                    )
                }
            }
            resolvedEntry.deferred.complete(choice)
        }
    }

    internal fun revokeSessionAutoApprove() {
        with(vm) {
            val grants = _ui.value.sessionAutoApprovedTools
            _ui.update { it.copy(sessionAutoApprovedTools = SessionAutoApproveReducer.revokeAll()) }
            if (grants.isEmpty()) return
            val serverIds = grants.mapTo(LinkedHashSet()) { it.serverId }
            viewModelScope.launch(Dispatchers.IO) {
                var latestServers = _ui.value.mcpServers
                for (sid in serverIds) {
                    latestServers = mcpServerStore.clearAlwaysAllowedTools(sid)
                }
                _ui.update { it.copy(mcpServers = latestServers) }
            }
        }
    }

    internal fun resolveMcpElicitation(
        response: McpElicitationResponse,
        expectedRequestId: String? = null,
    ) {
        with(vm) {
            val (resolvedEntry, nextRequest) = synchronized(mcpElicitationQueueLock) {
                val head = pendingMcpElicitations.firstOrNull() ?: return
                if (expectedRequestId != null && head.request.requestId != expectedRequestId) {
                    return
                }
                pendingMcpElicitations.removeFirst()
                head to pendingMcpElicitations.firstOrNull()?.request
            }
            _ui.update { it.copy(pendingMcpElicitation = nextRequest) }
            resolvedEntry.deferred.complete(response)
        }
    }

    internal suspend fun requestMcpElicitation(request: McpElicitationRequest): McpElicitationResponse {
        return with(vm) {
            val entry = PendingMcpElicitationEntry(request, CompletableDeferred())
            val shouldDisplayNow = synchronized(mcpElicitationQueueLock) {
                pendingMcpElicitations.addLast(entry)
                pendingMcpElicitations.size == 1
            }
            if (shouldDisplayNow) {
                _ui.update { it.copy(pendingMcpElicitation = request) }
            }
            return try {
                entry.deferred.await()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                McpElicitationResponse(McpElicitationAction.CANCEL)
            } finally {
                val nextRequest = synchronized(mcpElicitationQueueLock) {
                    pendingMcpElicitations.remove(entry)
                    pendingMcpElicitations.firstOrNull()?.request
                }
                _ui.update { it.copy(pendingMcpElicitation = nextRequest) }
            }
        }
    }

    internal fun reportMcpTofuMismatch(mismatch: McpTofuVerificationResult) {
        with(vm) {
            _ui.update { it.copy(pendingMcpTofuMismatch = mismatch) }
        }
    }

    internal fun retrustMcpTofuPin(mismatch: McpTofuVerificationResult) {
        with(vm) {
            mcpTofuPinStore.retrustPin(mismatch.hostPort, mismatch.observedSha256)
            _ui.update {
                it.copy(
                    pendingMcpTofuMismatch = null,
                    manifestNotice = "Re-trusted LAN TLS certificate for ${mismatch.hostPort}",
                )
            }
        }
    }

    internal fun dismissMcpTofuMismatch() {
        with(vm) {
            _ui.update { it.copy(pendingMcpTofuMismatch = null) }
        }
    }

    internal fun launchMcpOAuthCustomTabs(
        authorizationEndpoint: String,
        cimdClientIdUrl: String = McpCimdClientMetadata.DEFAULT_CIMD_CLIENT_ID_URL,
        resource: String = "",
        scope: String = "",
    ): Boolean {
        return with(vm) {
            val cimd = McpCimdClientMetadata(clientIdUrl = cimdClientIdUrl)
            if (!cimd.isValid()) return false
            val pkce = McpOAuthPkceClient.generatePkcePair()
            val stateNonce = McpOAuthPkceClient.generateStateNonce()
            val redirectUri = cimd.redirectUris.firstOrNull().orEmpty().ifBlank { McpCimdClientMetadata.DEFAULT_APP_REDIRECT_URI }
            val url = runCatching {
                cimd.buildAuthorizationUrl(
                    authorizationEndpoint = authorizationEndpoint,
                    pkce = pkce,
                    stateNonce = stateNonce,
                    resource = resource,
                    scope = scope,
                    redirectUri = redirectUri,
                )
            }.getOrNull() ?: return false
            recordPendingOAuthPkceSession(
                PendingOAuthPkceSession(
                    authorizationEndpoint = authorizationEndpoint.trim(),
                    clientIdUrl = cimdClientIdUrl.trim(),
                    codeVerifier = pkce.codeVerifier,
                    stateNonce = stateNonce,
                    resource = resource.trim(),
                    redirectUri = redirectUri,
                    createdAtMs = System.currentTimeMillis(),
                ),
            )
            val launched = McpCustomTabsLauncher.launch(appContext, url)
            if (!launched) {
                pendingOAuthPkceSessions.remove(stateNonce)
            }
            return launched
        }
    }

    internal suspend fun requestMcpToolApproval(request: McpToolApprovalRequest): McpApprovalChoice {
        return with(vm) {
            val entry = PendingMcpApprovalEntry(request, CompletableDeferred())
            val isArabic = resolveIsArabic(_ui.value.appLanguage)
            val ticket = HarmonyApprovalNotificationBus.registerTicket(
                request = request,
                isArabic = isArabic,
            ) { shadeChoice ->
                resolveMcpApproval(choice = shadeChoice, expectedRequestId = request.requestId)
            }
            val shouldDisplayNow = synchronized(mcpApprovalQueueLock) {
                pendingMcpApprovals.addLast(entry)
                pendingMcpApprovals.size == 1
            }
            if (shouldDisplayNow) {
                _ui.update { cur ->
                    val targetConvId = cur.generatingConversationId ?: cur.activeConversationId
                    cur.copy(
                        pendingMcpApproval = request,
                        needsActionConversationIds = if (targetConvId.isNotBlank()) {
                            cur.needsActionConversationIds + targetConvId
                        } else {
                            cur.needsActionConversationIds
                        },
                    )
                }
            }
            if (!uiForeground.value) {
                HarmonyNotificationCenter.postToolApprovalRequired(
                    context = appContext,
                    ticket = ticket,
                )
            }
            return try {
                entry.deferred.await()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                McpApprovalChoice.DENY
            } finally {
                HarmonyApprovalNotificationBus.cancelTicket(request.requestId)
                HarmonyNotificationCenter.cancelToolApprovalNotification(appContext, request.requestId)
                val nextRequest = synchronized(mcpApprovalQueueLock) {
                    pendingMcpApprovals.remove(entry)
                    pendingMcpApprovals.firstOrNull()?.request
                }
                _ui.update { it.copy(pendingMcpApproval = nextRequest) }
            }
        }
    }
}
