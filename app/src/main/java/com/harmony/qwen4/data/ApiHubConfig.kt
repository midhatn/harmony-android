// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.harmony.qwen4.engine.EngineTelemetry
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

enum class ApiHubBindMode {
    /** Default zero-exposure loopback mode (`127.0.0.1:<port>`) over USB-C `adb forward`. */
    USB_LOOPBACK,

    /** Opt-in Local Wi-Fi / LAN mode (`0.0.0.0:<port>`) requiring a 128-bit Bearer token. */
    LOCAL_LAN,
}

enum class ApiHubEngineStatus {
    RUNNING,
    SUSPENDED_IMAGE_HANDOFF,
    STOPPED,
}

enum class AgentPresetKind(val id: String) {
    PI("pi"),
    OPENCODE("opencode"),
    HERMES("hermes"),
    CURL("curl"),
}

data class ApiHubEndpoint(
    val mode: ApiHubBindMode,
    val bindHost: String,
    val advertiseHost: String,
    val port: Int,
    val baseUrl: String,
    val adbForwardCommand: String,
    val bearerToken: String,
    val modelId: String,
    val authRequired: Boolean,
    val lanReady: Boolean,
    val mcpPort: Int = ApiHubConfig.defaultMcpPortFor(port),
    val mcpEndpointUrl: String = "http://$advertiseHost:${ApiHubConfig.defaultMcpPortFor(port)}/mcp",
)

/**
 * Pure JVM-testable API Hub configuration, ephemeral 128-bit Bearer token generator,
 * zero-location-permission LAN IPv4 discovery, 1-tap agent config snippets (`pi`, `OpenCode`,
 * `Hermes`, `curl`), QR pairing payload formatter, and screen-off `PARTIAL_WAKE_LOCK` policy.
 */
object ApiHubConfig {

    const val DEFAULT_PORT: Int = HarmonyPreferences.DEFAULT_PORT
    const val DEFAULT_MCP_PORT: Int = HarmonyPreferences.DEFAULT_MCP_SERVER_PORT
    const val LOCAL_MCP_HANDLE: String = "@me"
    const val DEFAULT_MODEL_ID: String = "qwen4-35b-a3b"
    const val BEARER_TOKEN_PREFIX: String = "hrm_"
    const val EPHEMERAL_TOKEN_BYTES: Int = 16 // 128 bits -> 32 hex chars (+ 4-char prefix = 36 chars >= 24 min)
    const val MIN_BEARER_TOKEN_LENGTH: Int = HarmonyPreferences.MIN_LAN_KEY_LENGTH
    const val PERMISSION_ACCESS_LOCAL_NETWORK: String = "android.permission.ACCESS_LOCAL_NETWORK"
    const val ANDROID_17_API_LEVEL: Int = 37

    /**
     * Derives a non-colliding default local MCP port from [apiPort] (`port + 1`, or `65534` when
     * `apiPort == 65535` so HTTP API and MCP servers never collide on port `65535`, #241.8).
     */
    fun defaultMcpPortFor(apiPort: Int): Int {
        val safe = apiPort.coerceIn(1024, 65535)
        return if (safe < 65535) safe + 1 else safe - 1
    }

    /**
     * Pure JVM-testable Android 17 (`API 37+`) Local Network permission check policy:
     * - On API 31–36: always permitted (no `ACCESS_LOCAL_NETWORK` runtime permission exists).
     * - On API 37+: requires `ACCESS_LOCAL_NETWORK` grant whenever the app targets API 37+
     *   or explicitly declares `ACCESS_LOCAL_NETWORK` in its manifest, preserving compatibility
     *   for `targetSdk = 36` Play builds (`PLAY_PERMS = 12`).
     */
    fun isLocalNetworkAccessPermitted(
        sdkInt: Int,
        appTargetSdk: Int,
        declaresLocalNetworkPermission: Boolean,
        permissionGranted: Boolean,
    ): Boolean {
        if (sdkInt < ANDROID_17_API_LEVEL) return true
        val requiresGrant = appTargetSdk >= ANDROID_17_API_LEVEL || declaresLocalNetworkPermission
        return if (requiresGrant) permissionGranted else true
    }

    /**
     * Runtime Android 17 (`API 37+`) `ACCESS_LOCAL_NETWORK` guard before binding LAN sockets
     * or starting mDNS LAN discovery.
     */
    fun hasLocalNetworkPermission(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): Boolean {
        if (sdkInt < ANDROID_17_API_LEVEL) return true
        val targetSdk = runCatching { context.applicationInfo.targetSdkVersion }.getOrDefault(36)
        val declaresPerm = runCatching {
            val info = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_PERMISSIONS,
            )
            info.requestedPermissions?.any { it == PERMISSION_ACCESS_LOCAL_NETWORK } == true
        }.getOrDefault(false)
        val granted = runCatching {
            ContextCompat.checkSelfPermission(context, PERMISSION_ACCESS_LOCAL_NETWORK) ==
                PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        return isLocalNetworkAccessPermitted(
            sdkInt = sdkInt,
            appTargetSdk = targetSdk,
            declaresLocalNetworkPermission = declaresPerm,
            permissionGranted = granted,
        )
    }

    /**
     * Generates a cryptographically strong 128-bit ephemeral Bearer token (`hrm_<32 hex chars>`).
     */
    fun generateEphemeralBearerToken(random: SecureRandom = SecureRandom()): String {
        val bytes = ByteArray(EPHEMERAL_TOKEN_BYTES)
        random.nextBytes(bytes)
        val sb = StringBuilder(BEARER_TOKEN_PREFIX.length + EPHEMERAL_TOKEN_BYTES * 2)
        sb.append(BEARER_TOKEN_PREFIX)
        for (b in bytes) {
            sb.append(String.format("%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    /**
     * Enforces mandatory Bearer token strength and RFC 7230 HTTP header safety for opt-in Local
     * LAN exposure: rejects raw CR/LF/NUL injection, control chars, whitespace, and non-ASCII
     * codepoints (#241.8).
     */
    fun isValidLanBearerToken(token: String): Boolean {
        if (token.any { it == '\r' || it == '\n' || it == '\u0000' }) return false
        val clean = token.trim()
        if (clean.length < MIN_BEARER_TOKEN_LENGTH) return false
        return clean.all { ch -> ch.code in 0x21..0x7E }
    }

    /**
     * Resolves live API Hub engine state, surfacing HTTP `503 not-dispatched` suspension during
     * exclusive `:image` hardware-lease handoffs distinctly from stopped state.
     */
    fun resolveEngineStatus(
        telemetry: EngineTelemetry,
        imageHandoffActive: Boolean = false,
    ): ApiHubEngineStatus = when {
        imageHandoffActive || telemetry.leaseActive -> ApiHubEngineStatus.SUSPENDED_IMAGE_HANDOFF
        telemetry.running -> ApiHubEngineStatus.RUNNING
        else -> ApiHubEngineStatus.STOPPED
    }

    /**
     * Strict Play March 1, 2026 Excessive Partial Wake Locks policy:
     * held inside `HarmonyEngineService` ONLY while the engine is running AND either:
     *  - actively executing inference / image handoff (`isBusy == true`), OR
     *  - the user explicitly opted into API Hub keep-awake AND the device is plugged in (`isCharging == true`).
     *
     * NEVER holds an indefinite screen-off `PARTIAL_WAKE_LOCK` while idle on battery!
     * Immediately released when idle on battery, toggled off, or engine stopped.
     */
    fun shouldHoldPartialWakeLock(
        engineRunning: Boolean,
        apiHubKeepAwakeEnabled: Boolean,
        isBusy: Boolean,
        isCharging: Boolean = false,
    ): Boolean = engineRunning && (isBusy || (apiHubKeepAwakeEnabled && isCharging))

    private val EXCLUDED_LAN_INTERFACE_PREFIXES = listOf(
        "lo",
        "rmnet",
        "v4-rmnet",
        "ccmni",
        "wwan",
        "pdp",
        "radio",
        "clat",
        "tun",
        "tap",
        "ppp",
        "wg",
        "ipsec",
        "utun",
        "tailscale",
        "dummy",
    )

    internal fun isExcludedLanInterface(ifName: String): Boolean {
        val lower = ifName.trim().lowercase()
        if (lower.isEmpty()) return false
        return EXCLUDED_LAN_INTERFACE_PREFIXES.any { prefix -> lower == prefix || lower.startsWith(prefix) }
    }

    /**
     * Pure deterministic selector for LAN IPv4 addresses from `(interfaceName, hostAddress)` pairs,
     * preferring Wi-Fi (`wlan*`) and Ethernet (`eth*`) RFC1918 private LAN addresses while rejecting
     * cellular (`rmnet*`/`ccmni*`), VPN (`tun*`/`ppp*`), non-RFC1918 public IPs, loopback (`127.*`),
     * link-local (`169.254.*`), multicast, and broadcast (#241.8).
     */
    fun selectPreferredLanIpv4(candidates: List<Pair<String, String>>): String {
        val valid = candidates.filter { (ifName, ip) ->
            !isExcludedLanInterface(ifName) && isUsableLanIpv4(ip) && isRfc1918Ipv4(ip)
        }
        if (valid.isEmpty()) return ""
        val ranked = valid.sortedBy { (ifName, ip) ->
            val lower = ifName.lowercase()
            val ifScore = when {
                lower.startsWith("wlan") || lower.startsWith("wi") -> 0
                lower.startsWith("eth") || lower.startsWith("en") -> 1
                lower.startsWith("ap") || lower.startsWith("swlan") -> 2
                else -> 3
            }
            val rfc1918Score = if (isRfc1918Ipv4(ip)) 0 else 1
            ifScore * 10 + rfc1918Score
        }
        return ranked.first().second
    }

    private fun parseStrictCanonicalIpv4Octets(ip: String): IntArray? {
        val clean = ip.trim()
        if (clean.isEmpty()) return null
        val parts = clean.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null // reject octal/leading-zero octets
            var value = 0
            for (ch in part) {
                if (ch !in '0'..'9') return null // reject '+', '-', spaces, non-ASCII digits
                value = value * 10 + (ch - '0')
            }
            if (value !in 0..255) return null
            out[i] = value
        }
        return out
    }

    fun isUsableLanIpv4(ip: String): Boolean {
        val octets = parseStrictCanonicalIpv4Octets(ip) ?: return false
        val o0 = octets[0]
        val o1 = octets[1]
        val o3 = octets[3]
        if (o0 == 0 || o0 == 127) return false // unspecified / loopback
        if (o0 == 169 && o1 == 254) return false // link-local
        if (o0 >= 224) return false // multicast (224..239), reserved & broadcast (240..255)
        if (o3 == 255) return false // subnet/limited broadcast
        return true
    }

    private fun isRfc1918Octets(octets: IntArray): Boolean =
        octets[0] == 10 ||
            (octets[0] == 172 && octets[1] in 16..31) ||
            (octets[0] == 192 && octets[1] == 168)

    private fun isRfc1918Ipv4(ip: String): Boolean {
        val octets = parseStrictCanonicalIpv4Octets(ip) ?: return false
        return isRfc1918Octets(octets)
    }

    /**
     * Enumerates local LAN IPv4 via standard Java `NetworkInterface` (ZERO Android location permissions!),
     * excluding cellular, VPN, loopback, virtual, and non-RFC1918 public interfaces (#241.8).
     */
    fun discoverLocalLanIpv4(): String = runCatching {
        val found = mutableListOf<Pair<String, String>>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching ""
        while (ifaces.hasMoreElements()) {
            val nif = ifaces.nextElement()
            if (!nif.isUp || nif.isLoopback || nif.isVirtual || nif.isPointToPoint) continue
            val ifName = nif.name.orEmpty()
            if (isExcludedLanInterface(ifName)) continue
            val addrs = nif.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address &&
                    !addr.isLoopbackAddress &&
                    !addr.isLinkLocalAddress &&
                    !addr.isMulticastAddress &&
                    addr.isSiteLocalAddress
                ) {
                    val host = addr.hostAddress?.trim().orEmpty()
                    if (host.isNotBlank()) {
                        found += ifName to host
                    }
                }
            }
        }
        selectPreferredLanIpv4(found)
    }.getOrDefault("")

    fun buildEndpoint(
        mode: ApiHubBindMode,
        port: Int,
        lanIpv4: String,
        bearerToken: String,
        modelProfile: String,
    ): ApiHubEndpoint {
        val safePort = port.coerceIn(1024, 65535)
        val safeModel = modelProfile.trim().ifBlank { DEFAULT_MODEL_ID }
        val cleanToken = bearerToken.trim()
        return when (mode) {
            ApiHubBindMode.USB_LOOPBACK -> ApiHubEndpoint(
                mode = ApiHubBindMode.USB_LOOPBACK,
                bindHost = "127.0.0.1",
                advertiseHost = "127.0.0.1",
                port = safePort,
                baseUrl = "http://127.0.0.1:$safePort/v1",
                adbForwardCommand = "adb forward tcp:$safePort tcp:$safePort",
                bearerToken = cleanToken,
                modelId = safeModel,
                authRequired = cleanToken.isNotBlank(),
                lanReady = true,
            )
            ApiHubBindMode.LOCAL_LAN -> {
                val validIp = lanIpv4.trim().takeIf { isUsableLanIpv4(it) }.orEmpty()
                val host = validIp.ifBlank { "127.0.0.1" }
                val ready = validIp.isNotBlank() && isValidLanBearerToken(cleanToken)
                ApiHubEndpoint(
                    mode = ApiHubBindMode.LOCAL_LAN,
                    bindHost = "0.0.0.0",
                    advertiseHost = host,
                    port = safePort,
                    baseUrl = "http://$host:$safePort/v1",
                    adbForwardCommand = "adb forward tcp:$safePort tcp:$safePort",
                    bearerToken = cleanToken,
                    modelId = safeModel,
                    authRequired = true,
                    lanReady = ready,
                )
            }
        }
    }

    /**
     * Generates copy-ready agent configuration snippets for `pi`, `OpenCode`, `Hermes`, and `curl`.
     */
    fun buildPresetSnippet(preset: AgentPresetKind, endpoint: ApiHubEndpoint): String {
        val effectiveKey = endpoint.bearerToken.ifBlank { "harmony-local" }
        return when (preset) {
            AgentPresetKind.PI -> JSONObject().apply {
                put(
                    "providers",
                    JSONObject().apply {
                        put(
                            "harmony",
                            JSONObject().apply {
                                put("baseUrl", endpoint.baseUrl)
                                put("apiKey", effectiveKey)
                                put("api", "openai-completions")
                                put(
                                    "models",
                                    JSONArray().put(
                                        JSONObject().apply {
                                            put("id", endpoint.modelId)
                                            put("name", "Harmony On-Device (${endpoint.modelId})")
                                        },
                                    ),
                                )
                            },
                        )
                    },
                )
            }.toString(2)

            AgentPresetKind.OPENCODE -> JSONObject().apply {
                put(
                    "provider",
                    JSONObject().apply {
                        put(
                            "harmony",
                            JSONObject().apply {
                                put("npm", "@ai-sdk/openai-compatible")
                                put("name", "Harmony Local")
                                put(
                                    "options",
                                    JSONObject().apply {
                                        put("baseURL", endpoint.baseUrl)
                                        put("apiKey", effectiveKey)
                                    },
                                )
                                put(
                                    "models",
                                    JSONObject().apply {
                                        put(
                                            endpoint.modelId,
                                            JSONObject().apply {
                                                put("name", endpoint.modelId)
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    },
                )
            }.toString(2)

            AgentPresetKind.HERMES -> JSONObject().apply {
                put("provider", "openai_compatible")
                put("name", "Harmony On-Device")
                put("base_url", endpoint.baseUrl)
                put("api_key", effectiveKey)
                put("model", endpoint.modelId)
            }.toString(2)

            AgentPresetKind.CURL -> {
                val authLine = if (endpoint.authRequired || endpoint.bearerToken.isNotBlank()) {
                    " \\\n  -H ${posixSingleQuote("Authorization: Bearer $effectiveKey")}"
                } else {
                    ""
                }
                val reqJson = JSONObject().apply {
                    put("model", endpoint.modelId)
                    put(
                        "messages",
                        JSONArray().put(
                            JSONObject().apply {
                                put("role", "user")
                                put("content", "Hello from Harmony API Hub!")
                            },
                        ),
                    )
                }.toString()
                "curl -sS ${posixSingleQuote("${endpoint.baseUrl}/chat/completions")} \\\n" +
                    "  -H 'Content-Type: application/json'$authLine \\\n" +
                    "  -d ${posixSingleQuote(reqJson)}"
            }
        }
    }

    private fun posixSingleQuote(raw: String): String =
        "'" + raw.replace("\u0000", "").replace("'", "'\\''") + "'"

    /**
     * Compact JSON pairing payload encoded into the high-contrast QR matrix (`< 240 B`, fits QR <= v10).
     */
    fun buildPairingPayloadJson(endpoint: ApiHubEndpoint): String = JSONObject().apply {
        put("type", "harmony-api-v1")
        put("mode", if (endpoint.mode == ApiHubBindMode.LOCAL_LAN) "lan" else "usb")
        put("base_url", endpoint.baseUrl)
        put("mcp_url", endpoint.mcpEndpointUrl)
        put("mcp_handle", LOCAL_MCP_HANDLE)
        put("model", endpoint.modelId)
        if (endpoint.authRequired && endpoint.bearerToken.isNotBlank()) {
            put("api_key", endpoint.bearerToken)
        }
    }.toString()

    /**
     * Copy-ready Streamable-HTTP MCP client config JSON exposing Harmony's local `/mcp` server
     * (`harmony_chat`, `harmony_ocr_arabic`, `harmony_generate_image`, `harmony_status`).
     */
    fun buildMcpClientSnippet(endpoint: ApiHubEndpoint, mcpPortOverride: Int? = null): String {
        val mPort = (mcpPortOverride ?: endpoint.mcpPort).coerceIn(1024, 65535)
        val url = "http://${endpoint.advertiseHost}:$mPort/mcp"
        val headers = JSONObject()
        if (endpoint.authRequired || endpoint.bearerToken.isNotBlank()) {
            val tok = endpoint.bearerToken.ifBlank { "harmony-local" }
            headers.put("Authorization", "Bearer $tok")
        }
        return JSONObject().apply {
            put(
                "mcpServers",
                JSONObject().put(
                    "me",
                    JSONObject().apply {
                        put("handle", LOCAL_MCP_HANDLE)
                        put("type", "streamable-http")
                        put("url", url)
                        if (headers.length() > 0) put("headers", headers)
                    },
                ),
            )
        }.toString(2)
    }
}
