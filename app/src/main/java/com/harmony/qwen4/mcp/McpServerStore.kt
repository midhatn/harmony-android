// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Immutable
import com.harmony.qwen4.data.SecureKeyVault
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

enum class McpDevicePresetKind(
    val id: String,
    val defaultHandle: String,
    val displayName: String,
    val defaultPort: Int,
    val defaultAuthMode: McpAuthMode,
) {
    PC(
        id = "pc",
        defaultHandle = "@pc",
        displayName = "PC (Windows / Linux)",
        defaultPort = 8765,
        defaultAuthMode = McpAuthMode.OAUTH_PKCE_PIN,
    ),
    MAC(
        id = "mac",
        defaultHandle = "@mac",
        displayName = "Mac",
        defaultPort = 8765,
        defaultAuthMode = McpAuthMode.OAUTH_PKCE_PIN,
    ),
    SERVER(
        id = "server",
        defaultHandle = "@server",
        displayName = "Linux / Home Server",
        defaultPort = 8765,
        defaultAuthMode = McpAuthMode.BEARER,
    );
}

@Immutable
data class McpServerConfig(
    val id: String,
    val name: String,
    val endpointUrl: String,
    val handle: String = McpServerStore.normalizeHandle(id),
    val enabled: Boolean = true,
    val presetKind: String = PRESET_CUSTOM,
    val authMode: McpAuthMode = McpAuthMode.NONE,
    val policyProfile: McpPolicyProfile = McpPolicyProfile.BALANCED,
    val alwaysAllowedTools: Set<String> = emptySet(),
    val discoveredTools: List<McpToolDescriptor> = emptyList(),
    val pinnedToolHashes: Map<String, String> = emptyMap(),
    val quarantinedTools: Set<String> = emptySet(),
    val customHeaderKeys: Set<String> = emptySet(),
    val lastConnectedAtMs: Long = 0L,
    val lastError: String = "",
    val hasStoredCredentials: Boolean = false,
    val poisonedOnDiscovery: Boolean = false,
    val fallbackEndpointUrls: List<String> = emptyList(),
    val lastReachableEndpointUrl: String = "",
    val discoveredServiceName: String = "",
) {
    val isGeminiPcPreset: Boolean
        get() = presetKind == PRESET_GEMINI_PC_MCP

    val handleSlug: String
        get() = handle.removePrefix("@").ifBlank { id }

    fun toEndpointRouteConfig(): McpEndpointRouteConfig {
        val cleanPrimary = endpointUrl.trim()
        val cleanFallbacks = sanitizeFallbackUrls(cleanPrimary, fallbackEndpointUrls)
        val cleanReachable = sanitizeReachableEndpointUrl(cleanPrimary, cleanFallbacks, lastReachableEndpointUrl)
        return McpEndpointRouteConfig(
            serverId = id,
            primaryEndpointUrl = cleanPrimary,
            fallbackEndpointUrls = cleanFallbacks,
            lastReachableEndpointUrl = cleanReachable,
            discoveredServiceName = sanitizeDiscoveredServiceName(discoveredServiceName),
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        val cleanPrimary = endpointUrl.trim()
        val cleanFallbacks = sanitizeFallbackUrls(cleanPrimary, fallbackEndpointUrls)
        val cleanReachable = sanitizeReachableEndpointUrl(cleanPrimary, cleanFallbacks, lastReachableEndpointUrl)
        val cleanService = sanitizeDiscoveredServiceName(discoveredServiceName)
        put("id", id)
        put("handle", McpServerStore.normalizeHandle(handle.ifBlank { id }))
        put("name", name)
        put("endpoint_url", cleanPrimary)
        put("enabled", enabled)
        put("preset_kind", presetKind)
        put("auth_mode", authMode.wire)
        put("policy_profile", policyProfile.wire)
        put("always_allowed_tools", JSONArray(alwaysAllowedTools.sorted()))
        put(
            "discovered_tools",
            JSONArray().apply {
                for (t in discoveredTools) put(t.toJson())
            },
        )
        put(
            "pinned_tool_hashes",
            JSONObject().apply {
                for (k in pinnedToolHashes.keys.sorted()) {
                    put(k, pinnedToolHashes[k])
                }
            },
        )
        put("quarantined_tools", JSONArray(quarantinedTools.sorted()))
        put("custom_header_keys", JSONArray(customHeaderKeys.sorted()))
        put("last_connected_at_ms", lastConnectedAtMs)
        put("last_error", lastError)
        put("poisoned_on_discovery", poisonedOnDiscovery)
        put("fallback_endpoint_urls", JSONArray(cleanFallbacks))
        if (cleanReachable.isNotEmpty()) {
            put("last_reachable_endpoint_url", cleanReachable)
        }
        if (cleanService.isNotEmpty()) {
            put("discovered_service_name", cleanService)
        }
    }

    companion object {
        const val PRESET_GEMINI_PC_MCP = "gemini_pc_mcp"
        const val PRESET_MAC = "mac"
        const val PRESET_SERVER = "server"
        const val PRESET_CUSTOM = "custom"
        const val MAX_FALLBACK_ENDPOINT_URLS = 8

        /**
         * Restricts fallback endpoint URLs strictly to validated `*.ts.net` HTTPS or private
         * LAN/Tailscale endpoints (#199 P1-1), removing arbitrary public origins, duplicates of
         * [primaryEndpointUrl], and bounding the list length to [MAX_FALLBACK_ENDPOINT_URLS].
         */
        fun sanitizeFallbackUrls(
            primaryEndpointUrl: String,
            candidates: List<String>,
        ): List<String> {
            val primaryKey = normalizeEndpointKey(primaryEndpointUrl)
            val seen = LinkedHashSet<String>()
            if (primaryKey.isNotEmpty()) seen += primaryKey
            val out = mutableListOf<String>()
            for (raw in candidates) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                if (!McpNetworkSecurityGuard.isAllowedTailscaleOrLanFallbackUrl(trimmed)) continue
                val key = normalizeEndpointKey(trimmed)
                if (key.isEmpty() || !seen.add(key)) continue
                out += trimmed
                if (out.size >= MAX_FALLBACK_ENDPOINT_URLS) break
            }
            return out
        }

        fun sanitizeReachableEndpointUrl(
            primaryEndpointUrl: String,
            fallbackEndpointUrls: List<String>,
            candidate: String,
        ): String {
            val trimmed = candidate.trim()
            if (trimmed.isEmpty()) return ""
            if (McpPolicyFirewall.validateEndpointUrl(trimmed) != null) return ""
            val key = normalizeEndpointKey(trimmed)
            if (key.isEmpty()) return ""
            if (key == normalizeEndpointKey(primaryEndpointUrl)) return primaryEndpointUrl.trim()
            val matchedFallback = fallbackEndpointUrls.firstOrNull { normalizeEndpointKey(it) == key }
            return matchedFallback?.trim().orEmpty()
        }

        fun sanitizeDiscoveredServiceName(raw: String): String =
            raw.trim()
                .filter { ch -> ch >= ' ' && ch != '\u007F' }
                .take(128)

        private fun normalizeEndpointKey(url: String): String =
            url.trim().trimEnd('/').lowercase(Locale.ROOT)

        fun fromJson(obj: JSONObject, hasStoredCredentials: Boolean = false): McpServerConfig? {
            val id = obj.optString("id", "").trim()
            val url = obj.optString("endpoint_url", "").trim()
            if (id.isEmpty() || url.isEmpty()) return null

            val allowed = linkedSetOf<String>()
            val aArr = obj.optJSONArray("always_allowed_tools")
            if (aArr != null) {
                for (i in 0 until aArr.length()) {
                    val v = aArr.optString(i, "").trim()
                    if (v.isNotEmpty()) allowed += v
                }
            }

            val tools = mutableListOf<McpToolDescriptor>()
            val tArr = obj.optJSONArray("discovered_tools")
            if (tArr != null) {
                for (i in 0 until tArr.length()) {
                    val item = tArr.optJSONObject(i) ?: continue
                    val desc = McpToolDescriptor.fromJson(item)
                    if (desc.name.isNotBlank()) tools += desc
                }
            }

            val pinned = linkedMapOf<String, String>()
            val pObj = obj.optJSONObject("pinned_tool_hashes")
            if (pObj != null) {
                val it = pObj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = pObj.optString(k, "").trim()
                    if (k.isNotBlank() && v.isNotEmpty()) pinned[k] = v
                }
            }

            val quarantined = linkedSetOf<String>()
            val qArr = obj.optJSONArray("quarantined_tools")
            if (qArr != null) {
                for (i in 0 until qArr.length()) {
                    val v = qArr.optString(i, "").trim()
                    if (v.isNotEmpty()) quarantined += v
                }
            }

            val hdrKeys = linkedSetOf<String>()
            val hArr = obj.optJSONArray("custom_header_keys")
            if (hArr != null) {
                for (i in 0 until hArr.length()) {
                    val v = hArr.optString(i, "").trim()
                    if (v.isNotEmpty()) hdrKeys += v
                }
            }

            val rawFallbacks = mutableListOf<String>()
            val fbArr = obj.optJSONArray("fallback_endpoint_urls")
            if (fbArr != null) {
                for (i in 0 until fbArr.length()) {
                    val v = fbArr.optString(i, "").trim()
                    if (v.isNotEmpty()) rawFallbacks += v
                }
            }
            val cleanFallbacks = sanitizeFallbackUrls(url, rawFallbacks)
            val cleanReachable = sanitizeReachableEndpointUrl(
                primaryEndpointUrl = url,
                fallbackEndpointUrls = cleanFallbacks,
                candidate = obj.optString("last_reachable_endpoint_url", ""),
            )
            val cleanServiceName = sanitizeDiscoveredServiceName(
                obj.optString("discovered_service_name", ""),
            )

            val rawHandle = obj.optString("handle", "").trim()
            return McpServerConfig(
                id = id,
                handle = McpServerStore.normalizeHandle(rawHandle.ifBlank { id }),
                name = obj.optString("name", id).trim().ifBlank { id },
                endpointUrl = url,
                enabled = obj.optBoolean("enabled", true),
                presetKind = obj.optString("preset_kind", PRESET_CUSTOM).ifBlank { PRESET_CUSTOM },
                authMode = McpAuthMode.fromWire(obj.optString("auth_mode", McpAuthMode.NONE.wire)),
                policyProfile = McpPolicyProfile.fromWire(obj.optString("policy_profile", McpPolicyProfile.BALANCED.wire)),
                alwaysAllowedTools = allowed,
                discoveredTools = tools,
                pinnedToolHashes = pinned,
                quarantinedTools = quarantined,
                customHeaderKeys = hdrKeys,
                lastConnectedAtMs = obj.optLong("last_connected_at_ms", 0L),
                lastError = obj.optString("last_error", ""),
                hasStoredCredentials = hasStoredCredentials,
                poisonedOnDiscovery = obj.optBoolean("poisoned_on_discovery", false),
                fallbackEndpointUrls = cleanFallbacks,
                lastReachableEndpointUrl = cleanReachable,
                discoveredServiceName = cleanServiceName,
            )
        }
    }
}

interface McpConfigPersistence {
    fun readServersJson(): String
    fun writeServersJson(json: String)
}

class SharedPrefsMcpConfigPersistence(private val prefs: SharedPreferences) : McpConfigPersistence {
    override fun readServersJson(): String = prefs.getString(KEY_SERVERS_JSON, "[]") ?: "[]"
    override fun writeServersJson(json: String) {
        prefs.edit().putString(KEY_SERVERS_JSON, json).apply()
    }

    companion object {
        const val PREFS_NAME = "harmony_mcp_servers"
        private const val KEY_SERVERS_JSON = "mcp_servers_v1"
    }
}

class InMemoryMcpConfigPersistence : McpConfigPersistence {
    @Volatile
    private var raw: String = "[]"
    override fun readServersJson(): String = raw
    override fun writeServersJson(json: String) {
        raw = json
    }
}

/**
 * Persists configured MCP servers (with 1-click `"Windows PC (gemini-pc-mcp)"` preset +
 * arbitrary custom MCP servers) while storing Bearer & OAuth 2.1 tokens strictly inside
 * encrypted [McpSecretStorage] (never plaintext JSON).
 */
class McpServerStore(
    private val persistence: McpConfigPersistence,
    private val secrets: McpSecretStorage,
) {
    constructor(context: Context, keyVault: SecureKeyVault) : this(
        persistence = SharedPrefsMcpConfigPersistence(
            context.applicationContext.getSharedPreferences(
                SharedPrefsMcpConfigPersistence.PREFS_NAME,
                Context.MODE_PRIVATE,
            ),
        ),
        secrets = KeyVaultMcpSecretStorage(keyVault),
    )

    private val lock = Any()

    fun loadServers(): List<McpServerConfig> = synchronized(lock) {
        val raw = persistence.readServersJson().trim()
        if (raw.isEmpty() || !raw.startsWith("[")) return@synchronized emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return@synchronized emptyList()
        val list = mutableListOf<McpServerConfig>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            val hasCreds = id.isNotEmpty() && hasCredentialsLocked(id)
            McpServerConfig.fromJson(obj, hasStoredCredentials = hasCreds)?.let { list += it }
        }
        list
    }

    fun getServer(serverId: String): McpServerConfig? =
        loadServers().firstOrNull { it.id == serverId }

    fun upsertServer(config: McpServerConfig): List<McpServerConfig> = synchronized(lock) {
        val cleanId = sanitizeServerId(config.id)
        val cleanHandle = normalizeHandle(config.handle.ifBlank { cleanId })
        val cleanEndpointUrl = config.endpointUrl.trim()
        val cleanFallbacks = McpServerConfig.sanitizeFallbackUrls(cleanEndpointUrl, config.fallbackEndpointUrls)
        val cleanReachable = McpServerConfig.sanitizeReachableEndpointUrl(
            primaryEndpointUrl = cleanEndpointUrl,
            fallbackEndpointUrls = cleanFallbacks,
            candidate = config.lastReachableEndpointUrl,
        )
        val cleanService = McpServerConfig.sanitizeDiscoveredServiceName(config.discoveredServiceName)
        val clean = config.copy(
            id = cleanId,
            handle = cleanHandle,
            name = config.name.trim().ifBlank { cleanHandle },
            endpointUrl = cleanEndpointUrl,
            hasStoredCredentials = hasCredentialsLocked(cleanId),
            fallbackEndpointUrls = cleanFallbacks,
            lastReachableEndpointUrl = cleanReachable,
            discoveredServiceName = cleanService,
        )
        val existing = loadServers().toMutableList()
        val idx = existing.indexOfFirst { it.id == cleanId }
        if (idx >= 0) {
            existing[idx] = clean
        } else {
            existing += clean
        }
        saveServersLocked(existing)
        existing
    }

    /**
     * Records the most recently reachable endpoint URL for [serverId] after Happy-Eyeballs or
     * sequential failover, enforcing [McpPolicyFirewall.validateEndpointUrl] and membership in the
     * server's configured primary or fallback URLs.
     */
    fun recordReachableEndpoint(serverId: String, reachableUrl: String): List<McpServerConfig> = synchronized(lock) {
        val cleanId = sanitizeServerId(serverId)
        val existing = loadServers()
        var changed = false
        val updated = existing.map { s ->
            if (s.id != cleanId) return@map s
            val validReachable = McpServerConfig.sanitizeReachableEndpointUrl(
                primaryEndpointUrl = s.endpointUrl,
                fallbackEndpointUrls = s.fallbackEndpointUrls,
                candidate = reachableUrl,
            )
            if (validReachable.isEmpty() || validReachable == s.lastReachableEndpointUrl) {
                s
            } else {
                changed = true
                s.copy(lastReachableEndpointUrl = validReachable)
            }
        }
        if (changed) saveServersLocked(updated)
        updated
    }

    /**
     * Atomically updates a server's primary LAN [McpServerConfig.endpointUrl] after an mDNS
     * stale-DHCP re-resolution matching [expectedServiceName]. Enforces both
     * [McpPolicyFirewall.validateEndpointUrl] and private LAN/Tailscale tier restrictions so
     * mDNS can never redirect traffic to a public or policy-violating URL.
     */
    fun updatePrimaryEndpointFromMdns(
        serverId: String,
        newPrimaryEndpointUrl: String,
        expectedServiceName: String,
    ): List<McpServerConfig> = synchronized(lock) {
        val cleanId = sanitizeServerId(serverId)
        val trimmedUrl = newPrimaryEndpointUrl.trim()
        val cleanService = McpServerConfig.sanitizeDiscoveredServiceName(expectedServiceName)
        if (trimmedUrl.isEmpty() || cleanService.isEmpty()) return@synchronized loadServers()
        if (McpPolicyFirewall.validateEndpointUrl(trimmedUrl) != null) return@synchronized loadServers()
        if (McpNetworkSecurityGuard.inferNetworkTierForEndpoint(trimmedUrl) == McpNetworkTier.PUBLIC_HTTPS) {
            return@synchronized loadServers()
        }
        val existing = loadServers()
        var changed = false
        val updated = existing.map { s ->
            if (s.id != cleanId) return@map s
            if (!s.discoveredServiceName.equals(cleanService, ignoreCase = true)) return@map s
            val cleanFallbacks = McpServerConfig.sanitizeFallbackUrls(trimmedUrl, s.fallbackEndpointUrls)
            if (s.endpointUrl == trimmedUrl && s.lastReachableEndpointUrl == trimmedUrl && s.fallbackEndpointUrls == cleanFallbacks) {
                s
            } else {
                changed = true
                s.copy(
                    endpointUrl = trimmedUrl,
                    fallbackEndpointUrls = cleanFallbacks,
                    lastReachableEndpointUrl = trimmedUrl,
                )
            }
        }
        if (changed) saveServersLocked(updated)
        updated
    }

    fun removeServer(serverId: String): List<McpServerConfig> = synchronized(lock) {
        clearCredentials(serverId)
        val updated = loadServers().filterNot { it.id == serverId }
        saveServersLocked(updated)
        updated
    }

    fun setServerEnabled(serverId: String, enabled: Boolean): List<McpServerConfig> = synchronized(lock) {
        val updated = loadServers().map { s ->
            if (s.id == serverId) s.copy(enabled = enabled) else s
        }
        saveServersLocked(updated)
        updated
    }

    fun setPolicyProfile(serverId: String, profile: McpPolicyProfile): List<McpServerConfig> = synchronized(lock) {
        val updated = loadServers().map { s ->
            if (s.id == serverId) s.copy(policyProfile = profile) else s
        }
        saveServersLocked(updated)
        updated
    }

    fun addAlwaysAllowedTool(serverId: String, toolName: String): List<McpServerConfig> = synchronized(lock) {
        val norm = McpPolicyFirewall.normalizeToolName(toolName)
        if (norm.isEmpty()) return@synchronized loadServers()
        val updated = loadServers().map { s ->
            if (s.id == serverId) {
                s.copy(alwaysAllowedTools = s.alwaysAllowedTools + norm)
            } else {
                s
            }
        }
        saveServersLocked(updated)
        updated
    }

    fun clearAlwaysAllowedTools(serverId: String): List<McpServerConfig> = synchronized(lock) {
        val updated = loadServers().map { s ->
            if (s.id == serverId) s.copy(alwaysAllowedTools = emptySet()) else s
        }
        saveServersLocked(updated)
        updated
    }

    fun updateDiscoveredTools(
        serverId: String,
        tools: List<McpToolDescriptor>,
        connectedAtMs: Long = System.currentTimeMillis(),
        errorMessage: String = "",
        poisonedOnDiscovery: Boolean = false,
    ): List<McpServerConfig> = synchronized(lock) {
        val updated = loadServers().map { s ->
            if (s.id != serverId) return@map s
            if (errorMessage.isNotBlank()) {
                return@map s.copy(
                    lastError = errorMessage,
                    hasStoredCredentials = hasCredentialsLocked(serverId),
                )
            }
            // Filter invalid tool names and deduplicate by normalized name BEFORE TOFU pin
            // evaluation so duplicate tool entries in a single tools/list reply never self-quarantine.
            val dedupedByName = LinkedHashMap<String, McpToolDescriptor>()
            for (tool in tools) {
                if (!McpContentSanitizer.isValidToolName(tool.name)) continue
                val norm = McpPolicyFirewall.normalizeToolName(tool.name)
                if (norm.isEmpty()) continue
                dedupedByName.putIfAbsent(norm, tool)
            }
            val uniqueTools = dedupedByName.values.sortedBy { it.name.lowercase(Locale.ROOT) }

            // Trust-On-First-Use (TOFU) SHA-256 pinning & rug-pull quarantine
            val nextPinned = s.pinnedToolHashes.toMutableMap()
            val nextQuarantined = s.quarantinedTools.toMutableSet()
            val nextAlwaysAllowed = s.alwaysAllowedTools.toMutableSet()

            for (tool in uniqueTools) {
                val norm = McpPolicyFirewall.normalizeToolName(tool.name)
                if (norm.isEmpty()) continue
                val hash = tool.computePinSha256()
                val prevHash = nextPinned[norm]
                if (prevHash == null) {
                    nextPinned[norm] = hash
                } else if (prevHash != hash) {
                    // Tool schema/description mutated silently after first trust -> QUARANTINE & REVOKE alwaysAllowed!
                    nextQuarantined += norm
                    nextAlwaysAllowed.remove(norm)
                }
            }

            s.copy(
                discoveredTools = uniqueTools,
                pinnedToolHashes = nextPinned,
                quarantinedTools = nextQuarantined,
                alwaysAllowedTools = nextAlwaysAllowed,
                lastConnectedAtMs = connectedAtMs,
                lastError = "",
                hasStoredCredentials = hasCredentialsLocked(serverId),
                poisonedOnDiscovery = poisonedOnDiscovery,
            )
        }
        saveServersLocked(updated)
        updated
    }

    /**
     * Re-pins a quarantined tool's SHA-256 to its latest discovered schema after explicit user
     * confirmation, lifting the rug-pull quarantine.
     */
    fun reapproveQuarantinedTool(serverId: String, toolName: String): List<McpServerConfig> = synchronized(lock) {
        val norm = McpPolicyFirewall.normalizeToolName(toolName)
        val updated = loadServers().map { s ->
            if (s.id != serverId) return@map s
            val tool = s.discoveredTools.firstOrNull { McpPolicyFirewall.normalizeToolName(it.name) == norm }
                ?: return@map s
            val nextPinned = s.pinnedToolHashes.toMutableMap()
            nextPinned[norm] = tool.computePinSha256()
            s.copy(
                pinnedToolHashes = nextPinned,
                quarantinedTools = s.quarantinedTools - norm,
            )
        }
        saveServersLocked(updated)
        updated
    }

    fun saveCustomHeaders(serverId: String, headers: Map<String, String>): Boolean {
        val cleanMap = linkedMapOf<String, String>()
        for ((k, v) in headers) {
            val ck = k.trim()
            val cv = v.trim()
            if (isSafeCustomHeader(ck, cv)) cleanMap[ck] = cv
        }
        val ok = if (cleanMap.isEmpty()) {
            secrets.clearSecret(customHeadersSecretKey(serverId))
            true
        } else {
            val obj = JSONObject()
            for ((k, v) in cleanMap) obj.put(k, v)
            secrets.putSecret(customHeadersSecretKey(serverId), obj.toString())
        }
        synchronized(lock) {
            val updated = loadServers().map { s ->
                if (s.id == serverId) {
                    s.copy(
                        customHeaderKeys = cleanMap.keys.toSet(),
                        hasStoredCredentials = hasCredentialsLocked(serverId),
                    )
                } else {
                    s
                }
            }
            saveServersLocked(updated)
        }
        return ok
    }

    fun getCustomHeaders(serverId: String): Map<String, String> {
        val raw = secrets.getSecret(customHeadersSecretKey(serverId))
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val out = linkedMapOf<String, String>()
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = obj.optString(k, "").trim()
                if (k.isNotBlank() && v.isNotEmpty()) out[k] = v
            }
            out
        }.getOrDefault(emptyMap())
    }

    fun saveBearerToken(serverId: String, rawToken: String): Boolean {
        val ok = secrets.putSecret(bearerSecretKey(serverId), rawToken)
        refreshStoredFlag(serverId)
        return ok
    }

    fun getBearerToken(serverId: String): String = secrets.getSecret(bearerSecretKey(serverId))

    fun saveOAuthTokens(serverId: String, bundle: McpOAuthTokenBundle): Boolean {
        val ok = secrets.putSecret(oauthSecretKey(serverId), bundle.toJsonString())
        refreshStoredFlag(serverId)
        return ok
    }

    fun getOAuthTokens(serverId: String): McpOAuthTokenBundle? =
        McpOAuthTokenBundle.fromJsonString(secrets.getSecret(oauthSecretKey(serverId)))

    fun clearCredentials(serverId: String) {
        secrets.clearSecret(bearerSecretKey(serverId))
        secrets.clearSecret(oauthSecretKey(serverId))
        secrets.clearSecret(customHeadersSecretKey(serverId))
        refreshStoredFlag(serverId)
    }

    private fun refreshStoredFlag(serverId: String) = synchronized(lock) {
        val hasCreds = hasCredentialsLocked(serverId)
        val updated = loadServers().map { s ->
            if (s.id == serverId) s.copy(hasStoredCredentials = hasCreds) else s
        }
        saveServersLocked(updated)
    }

    private fun hasCredentialsLocked(serverId: String): Boolean =
        secrets.getSecret(bearerSecretKey(serverId)).isNotBlank() ||
            secrets.getSecret(oauthSecretKey(serverId)).isNotBlank() ||
            secrets.getSecret(customHeadersSecretKey(serverId)).isNotBlank()

    private fun saveServersLocked(servers: List<McpServerConfig>) {
        val arr = JSONArray()
        for (s in servers) arr.put(s.toJson())
        persistence.writeServersJson(arr.toString())
    }

    private fun bearerSecretKey(serverId: String): String = "bearer_${sanitizeServerId(serverId)}"
    private fun oauthSecretKey(serverId: String): String = "oauth_${sanitizeServerId(serverId)}"
    private fun customHeadersSecretKey(serverId: String): String = "headers_${sanitizeServerId(serverId)}"

    companion object {
        const val LOCAL_PHONE_HANDLE = "@me"

        internal val FORBIDDEN_CUSTOM_HEADER_NAMES = setOf(
            "host",
            "content-length",
            "transfer-encoding",
            "connection",
        )

        private val SAFE_HEADER_NAME_RE = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")

        fun isSafeCustomHeader(name: String, value: String): Boolean {
            val ck = name.trim()
            val cv = value.trim()
            if (ck.isEmpty() || cv.isEmpty()) return false
            if (ck.lowercase(Locale.ROOT) in FORBIDDEN_CUSTOM_HEADER_NAMES) return false
            if (!SAFE_HEADER_NAME_RE.matches(ck)) return false
            if (cv.any { it == '\r' || it == '\n' || it == '\u0000' }) return false
            return true
        }

        /**
         * Parses user-entered custom header lines (`Header-Name: secret-value` or `Header-Name=secret-value`)
         * while rejecting blank/comment lines and forbidden hop-by-hop HTTP headers.
         */
        fun parseCustomHeadersText(raw: String): Map<String, String> {
            val out = linkedMapOf<String, String>()
            for (line in raw.replace("\r\n", "\n").split('\n')) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val sepIdx = trimmed.indexOf(':').let { if (it > 0) it else trimmed.indexOf('=') }
                if (sepIdx <= 0) continue
                val k = trimmed.substring(0, sepIdx).trim()
                val v = trimmed.substring(sepIdx + 1).trim()
                if (!isSafeCustomHeader(k, v)) continue
                out[k] = v
            }
            return out
        }
        const val WINDOWS_PC_PRESET_ID = "pc"
        const val WINDOWS_PC_PRESET_NAME = "PC (Windows / Linux)"
        const val WINDOWS_PC_DEFAULT_PORT = 8765
        const val WINDOWS_PC_DEFAULT_PATH = "/mcp"

        /**
         * Creates a short, memorable device preset (`@pc`, `@mac`, `@server`) pre-filling default
         * LAN/Tailscale `:8765/mcp` and `balanced` risk-tier policy profile. Preserves IPv6 literals
         * (`::1`, `fd7a:115c:a1e0::1`, `[fd7a::1]`) with RFC 3986 brackets.
         */
        fun createDevicePreset(
            kind: McpDevicePresetKind,
            host: String = "127.0.0.1",
            port: Int = kind.defaultPort,
            useHttps: Boolean = false,
            authMode: McpAuthMode = kind.defaultAuthMode,
            policyProfile: McpPolicyProfile = McpPolicyProfile.BALANCED,
        ): McpServerConfig {
            val stripped = host.trim()
                .removePrefix("https://")
                .removePrefix("http://")
                .substringBefore("/")
                .trim()
            val cleanHost = when {
                stripped.isEmpty() -> "127.0.0.1"
                stripped.startsWith("[") -> {
                    val close = stripped.indexOf(']')
                    val inner = if (close > 1) stripped.substring(1, close).trim() else ""
                    if (inner.isNotEmpty()) "[$inner]" else "127.0.0.1"
                }
                stripped.count { it == ':' } > 1 -> "[$stripped]"
                else -> stripped.substringBefore(":").trim().ifBlank { "127.0.0.1" }
            }
            val safePort = port.coerceIn(1, 65535)
            val scheme = if (useHttps) "https" else "http"
            val presetKind = when (kind) {
                McpDevicePresetKind.PC -> McpServerConfig.PRESET_GEMINI_PC_MCP
                McpDevicePresetKind.MAC -> McpServerConfig.PRESET_MAC
                McpDevicePresetKind.SERVER -> McpServerConfig.PRESET_SERVER
            }
            return McpServerConfig(
                id = kind.id,
                handle = kind.defaultHandle,
                name = kind.displayName,
                endpointUrl = "$scheme://$cleanHost:$safePort$WINDOWS_PC_DEFAULT_PATH",
                enabled = true,
                presetKind = presetKind,
                authMode = authMode,
                policyProfile = policyProfile,
            )
        }

        /**
         * 1-click `@pc` (`gemini-pc-mcp`) preset pre-filling default LAN/Tailscale
         * `:8765/mcp` endpoint, `balanced` risk-tier policy profile, and OAuth 2.1 PKCE + 6-digit PIN auth.
         */
        fun createWindowsPcGeminiMcpPreset(
            host: String = "127.0.0.1",
            port: Int = WINDOWS_PC_DEFAULT_PORT,
            useHttps: Boolean = false,
            authMode: McpAuthMode = McpAuthMode.OAUTH_PKCE_PIN,
            policyProfile: McpPolicyProfile = McpPolicyProfile.BALANCED,
        ): McpServerConfig = createDevicePreset(
            kind = McpDevicePresetKind.PC,
            host = host,
            port = port,
            useHttps = useHttps,
            authMode = authMode,
            policyProfile = policyProfile,
        )

        /**
         * Normalizes any short handle (`pc`, `@pc`, `notes`, `@home`, `@git`) into canonical `@slug` form.
         */
        fun normalizeHandle(raw: String): String {
            val cleaned = raw.trim().removePrefix("@").lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9_-]+"), "_")
                .trim('_')
                .take(20)
            return "@" + cleaned.ifBlank { "mcp" }
        }

        fun sanitizeServerId(raw: String): String {
            val cleaned = raw.trim().removePrefix("@").lowercase(Locale.ROOT)
                .replace(Regex("[^a-z0-9_-]+"), "_")
                .trim('_')
            return cleaned.ifBlank { "mcp_server" }.take(40)
        }
    }
}

data class ImportedMcpServerEntry(
    val config: McpServerConfig,
    val bearerToken: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
)

data class McpStdioBridgeSuggestion(
    val serverKey: String,
    val suggestedHandle: String,
    val originalCommand: String,
    val supergatewayCommand: String,
    val mcpProxyCommand: String,
)

data class McpConfigImportResult(
    val importedServers: List<ImportedMcpServerEntry>,
    val stdioSuggestions: List<McpStdioBridgeSuggestion>,
    val errors: List<String>,
)

/**
 * Standard `mcpServers` / `servers` JSON configuration importer compatible with Claude Desktop,
 * Cursor, VS Code, and Gemini CLI JSON snippets.
 *
 * - Imports HTTP / Streamable-HTTP / legacy SSE servers with encrypted Bearer tokens and custom
 *   headers (`X-API-Key`, etc.) under short `@handle` names.
 * - Detects desktop `stdio` (`command` / `args`) entries and emits ready-to-run `supergateway`
 *   and `mcp-proxy` commands so users can bridge any local desktop stdio server over HTTP!
 */
object McpConfigImporter {

    fun parseConfigJson(rawJson: String): McpConfigImportResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return McpConfigImportResult(emptyList(), emptyList(), listOf("Paste a JSON block with \"mcpServers\" or \"servers\"."))
        }
        val root = runCatching { JSONObject(trimmed) }.getOrElse {
            return McpConfigImportResult(emptyList(), emptyList(), listOf("Invalid JSON: ${it.message}"))
        }
        val mapObj = root.optJSONObject("mcpServers")
            ?: root.optJSONObject("servers")
            ?: return McpConfigImportResult(
                emptyList(),
                emptyList(),
                listOf("JSON must contain a top-level \"mcpServers\" or \"servers\" object."),
            )

        val imported = mutableListOf<ImportedMcpServerEntry>()
        val stdio = mutableListOf<McpStdioBridgeSuggestion>()
        val errors = mutableListOf<String>()

        val keys = mutableListOf<String>()
        val it = mapObj.keys()
        while (it.hasNext()) keys += it.next()
        keys.sort()

        var suggestedPort = 8766
        val seenIds = hashSetOf<String>()
        for (key in keys) {
            val entry = mapObj.optJSONObject(key)
            if (entry == null) {
                errors += "Entry '$key' is not a JSON object."
                continue
            }
            val rawHandle = entry.optString("handle", "").trim().ifBlank { key }
            val handle = McpServerStore.normalizeHandle(rawHandle)
            val id = McpServerStore.sanitizeServerId(handle)

            if (handle.equals(McpServerStore.LOCAL_PHONE_HANDLE, ignoreCase = true)) {
                errors += "Entry '$key': handle '${McpServerStore.LOCAL_PHONE_HANDLE}' is reserved for Harmony's local on-device MCP server."
                continue
            }
            if (!seenIds.add(id)) {
                errors += "Entry '$key': duplicate server handle '$handle' (id '$id') collides with an earlier entry."
                continue
            }

            val url = entry.optString("url", "").trim()
                .ifBlank { entry.optString("serverUrl", "").trim() }
                .ifBlank { entry.optString("endpoint", "").trim() }

            if (url.isNotEmpty()) {
                val urlErr = McpPolicyFirewall.validateEndpointUrl(url)
                if (urlErr != null) {
                    errors += "$handle: $urlErr"
                    continue
                }
                val rawFallbackCandidates = mutableListOf<String>()
                val fbArray = entry.optJSONArray("fallbackUrls") ?: entry.optJSONArray("fallback_endpoint_urls")
                if (fbArray != null) {
                    for (i in 0 until fbArray.length()) {
                        val candidate = fbArray.optString(i, "").trim()
                        if (candidate.isNotEmpty()) rawFallbackCandidates += candidate
                    }
                }
                val tsSingle = entry.optString("tailscaleUrl", "").trim()
                    .ifBlank { entry.optString("ts", "").trim() }
                if (tsSingle.isNotEmpty()) {
                    rawFallbackCandidates += McpPairUriParser.normalizeMcpEndpointUrl(tsSingle)
                }
                val validatedFallbacks = mutableListOf<String>()
                for (fb in rawFallbackCandidates) {
                    val fbErr = McpPolicyFirewall.validateEndpointUrl(fb)
                    if (fbErr != null) {
                        errors += "$handle fallback '$fb': $fbErr"
                    } else {
                        validatedFallbacks += fb
                    }
                }
                val cleanFallbacks = McpServerConfig.sanitizeFallbackUrls(url, validatedFallbacks)
                val headersObj = entry.optJSONObject("headers")
                val customHeaders = linkedMapOf<String, String>()
                var bearer = ""
                var invalidHeaderFound = false
                if (headersObj != null) {
                    val hk = headersObj.keys()
                    while (hk.hasNext()) {
                        val hName = hk.next()
                        val hVal = headersObj.optString(hName, "").trim()
                        if (hVal.isEmpty()) continue
                        if (hName.any { it == '\r' || it == '\n' || it == '\u0000' } ||
                            hVal.any { it == '\r' || it == '\n' || it == '\u0000' }
                        ) {
                            errors += "$handle: rejected header '$hName' containing illegal control characters (CR/LF/NUL)."
                            invalidHeaderFound = true
                            continue
                        }
                        if (hName.equals("Authorization", ignoreCase = true) && hVal.startsWith("Bearer ", ignoreCase = true)) {
                            bearer = hVal.substring(7).trim()
                        } else if (McpServerStore.isSafeCustomHeader(hName, hVal)) {
                            customHeaders[hName.trim()] = hVal
                        } else {
                            errors += "$handle: rejected forbidden or malformed HTTP header '$hName'."
                            invalidHeaderFound = true
                        }
                    }
                }
                if (invalidHeaderFound && customHeaders.isEmpty() && bearer.isEmpty()) {
                    continue
                }
                val authMode = when {
                    bearer.isNotEmpty() -> McpAuthMode.BEARER
                    entry.optString("auth", "").equals("oauth", ignoreCase = true) -> McpAuthMode.OAUTH_PKCE_PIN
                    else -> McpAuthMode.NONE
                }
                val profile = McpPolicyProfile.fromWire(entry.optString("policy", McpPolicyProfile.BALANCED.wire))
                imported += ImportedMcpServerEntry(
                    config = McpServerConfig(
                        id = id,
                        handle = handle,
                        name = entry.optString("name", key).trim().ifBlank { key },
                        endpointUrl = url,
                        enabled = !entry.optBoolean("disabled", false),
                        presetKind = McpServerConfig.PRESET_CUSTOM,
                        authMode = authMode,
                        policyProfile = profile,
                        customHeaderKeys = customHeaders.keys.toSet(),
                        fallbackEndpointUrls = cleanFallbacks,
                    ),
                    bearerToken = bearer,
                    customHeaders = customHeaders,
                )
                continue
            }

            val cmd = entry.optString("command", "").trim()
            if (cmd.isNotEmpty()) {
                val rawArgs = buildList {
                    add(cmd)
                    val argsArr = entry.optJSONArray("args")
                    if (argsArr != null) {
                        for (i in 0 until argsArr.length()) {
                            val a = argsArr.optString(i, "").trim()
                            if (a.isNotEmpty()) add(a)
                        }
                    }
                }
                if (rawArgs.any { token -> token.any { it == '\r' || it == '\n' || it == '\u0000' } }) {
                    errors += "$handle: rejected stdio command/args containing control characters (CR/LF/NUL)."
                    continue
                }
                val fullCmd = rawArgs.joinToString(" ") { shellQuoteIfNeeded(it) }
                val port = suggestedPort++
                val sg = "npx -y supergateway --stdio ${posixSingleQuote(fullCmd)} --port $port --outputTransport streamableHttp"
                val mp = "uvx mcp-proxy --host 127.0.0.1 --port $port -- $fullCmd"
                stdio += McpStdioBridgeSuggestion(
                    serverKey = key,
                    suggestedHandle = handle,
                    originalCommand = fullCmd,
                    supergatewayCommand = sg,
                    mcpProxyCommand = mp,
                )
                continue
            }

            errors += "Entry '$key' has neither 'url' nor 'command'."
        }

        return McpConfigImportResult(
            importedServers = imported,
            stdioSuggestions = stdio,
            errors = errors,
        )
    }

    fun applyImportToStore(store: McpServerStore, rawJson: String): McpConfigImportResult {
        val parsed = parseConfigJson(rawJson)
        for (item in parsed.importedServers) {
            store.upsertServer(item.config)
            if (item.bearerToken.isNotBlank()) {
                store.saveBearerToken(item.config.id, item.bearerToken)
            }
            if (item.customHeaders.isNotEmpty()) {
                store.saveCustomHeaders(item.config.id, item.customHeaders)
            }
        }
        return parsed
    }

    private val SAFE_UNQUOTED_SHELL_TOKEN_RE = Regex("^[A-Za-z0-9._/@:+-]+$")

    private fun shellQuoteIfNeeded(token: String): String =
        if (SAFE_UNQUOTED_SHELL_TOKEN_RE.matches(token)) token else posixSingleQuote(token)

    /**
     * Strict POSIX single-quoting prevents ALL shell variable expansion (`$VAR`, `$(...)`),
     * backtick command substitution (`` `...` ``), globbing, and history expansion in bash/zsh/sh.
     */
    private fun posixSingleQuote(s: String): String =
        "'" + s.replace("'", "'\\''") + "'"
}
