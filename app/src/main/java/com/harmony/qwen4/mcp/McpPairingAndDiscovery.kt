// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Parsed payload from a `harmony-mcp://pair?...` QR code or deep link.
 * Matches both `harmony_mcp/internal/lan/qr.go` (`url`, `pin`, `fp`, `handle`, `ts`, `name`)
 * and shorthand `harmony-mcp://pair?host=...&port=...&scheme=...&pin=...`.
 */
data class McpPairUri(
    val endpointUrl: String,
    val pin: String = "",
    val handle: String = "@pc",
    val displayName: String = "",
    val tlsFingerprintSha256: String = "",
    val tailscaleUrl: String = "",
)

object McpPairUriParser {
    const val SCHEME = "harmony-mcp"
    const val HOST_PAIR = "pair"

    fun parse(rawInput: String): McpPairUri? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!SCHEME.equals(uri.scheme, ignoreCase = true)) return null
        val hostPart = uri.host.orEmpty().lowercase(Locale.ROOT)
        if (hostPart.isNotEmpty() && hostPart != HOST_PAIR) return null

        val params = parseQueryParams(uri.rawQuery.orEmpty())
        val rawUrl = params["url"].orEmpty().trim()
        val rawHost = params["host"].orEmpty().trim()
        val baseEndpoint = when {
            rawUrl.isNotEmpty() -> normalizeMcpEndpointUrl(rawUrl)
            rawHost.isNotEmpty() -> {
                val scheme = params["scheme"]?.trim()?.lowercase(Locale.ROOT)
                    ?.takeIf { it == "http" || it == "https" } ?: "https"
                val port = params["port"]?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 8765
                val path = params["path"]?.trim()?.ifBlank { "/mcp" } ?: "/mcp"
                val cleanHost = rawHost.removePrefix("http://").removePrefix("https://").substringBefore('/').trim()
                if (cleanHost.isEmpty()) return null
                val hostWithPort = formatHostWithPort(cleanHost, port) ?: return null
                val normPath = if (path.startsWith("/")) path else "/$path"
                "$scheme://$hostWithPort$normPath"
            }
            else -> return null
        }

        // Fail-closed URL validation (rejects javascript:, file:, malformed hosts)
        if (McpPolicyFirewall.validateEndpointUrl(baseEndpoint) != null) return null

        val rawPin = (params["pin"] ?: params["code"]).orEmpty()
        val digitsOnlyPin = rawPin.filter { it.isDigit() }
        val cleanPin = if (digitsOnlyPin.length == 6) digitsOnlyPin else ""

        val handleRaw = params["handle"].orEmpty().trim().ifBlank { "pc" }
        val handle = McpServerStore.normalizeHandle(handleRaw)
        val name = params["name"].orEmpty().trim().ifBlank {
            when (handle.lowercase(Locale.ROOT)) {
                "@mac" -> "Mac (harmony-mcp)"
                "@server" -> "Linux Server (harmony-mcp)"
                else -> "Desktop $handle (harmony-mcp)"
            }
        }
        val fp = (params["cert_sha256"] ?: params["fp"]).orEmpty().trim()
        val tsRaw = params["ts"].orEmpty().trim()
        val tsEndpoint = if (tsRaw.isNotEmpty()) {
            normalizeMcpEndpointUrl(tsRaw).takeIf { McpPolicyFirewall.validateEndpointUrl(it) == null }.orEmpty()
        } else {
            ""
        }

        return McpPairUri(
            endpointUrl = baseEndpoint,
            pin = cleanPin,
            handle = handle,
            displayName = name,
            tlsFingerprintSha256 = fp,
            tailscaleUrl = tsEndpoint,
        )
    }

    internal fun formatHostWithPort(rawHost: String, defaultPort: Int): String? {
        val clean = rawHost.trim()
        if (clean.isEmpty()) return null
        val safePort = defaultPort.coerceIn(1, 65535)
        if (clean.startsWith("[")) {
            val closeIdx = clean.indexOf(']')
            if (closeIdx <= 1) return null
            val ipv6Literal = clean.substring(1, closeIdx).trim()
            if (ipv6Literal.isEmpty()) return null
            val remainder = clean.substring(closeIdx + 1).trim()
            return when {
                remainder.isEmpty() -> "[$ipv6Literal]:$safePort"
                remainder.startsWith(":") -> {
                    val explicitPort = remainder.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                    "[$ipv6Literal]:$explicitPort"
                }
                else -> null
            }
        }
        val colonCount = clean.count { it == ':' }
        return when {
            colonCount == 0 -> "$clean:$safePort"
            colonCount == 1 -> {
                val hostPart = clean.substringBefore(':').trim()
                val portPart = clean.substringAfter(':').trim().toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
                if (hostPart.isEmpty()) return null
                "$hostPart:$portPart"
            }
            else -> {
                // Bare IPv6 literal without brackets (e.g., "::1" or "fd7a:115c:a1e0::1")
                "[$clean]:$safePort"
            }
        }
    }

    internal fun normalizeMcpEndpointUrl(rawUrl: String): String {
        val clean = rawUrl.trim().trimEnd('/')
        val parsed = clean.toHttpUrlOrNull() ?: return clean
        val path = parsed.encodedPath.trimEnd('/')
        return if (path.isEmpty() || path == "/") "$clean/mcp" else clean
    }

    private fun parseQueryParams(rawQuery: String): Map<String, String> {
        if (rawQuery.isBlank()) return emptyMap()
        val out = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            val rawK = if (eq >= 0) pair.substring(0, eq) else pair
            val rawV = if (eq >= 0) pair.substring(eq + 1) else ""
            val k = runCatching { URLDecoder.decode(rawK, "UTF-8") }.getOrDefault(rawK).trim().lowercase(Locale.ROOT)
            val v = runCatching { URLDecoder.decode(rawV, "UTF-8") }.getOrDefault(rawV).trim()
            if (k.isNotEmpty()) out[k] = v
        }
        return out
    }
}

/**
 * Zero-`CAMERA`-permission QR scanner bridge.
 * - `play` flavor delegates to Google Play Services Code Scanner (`play-services-code-scanner`, IPC-only,
 *   zero `CAMERA` permission in Harmony's manifest).
 * - `sideload` flavor omits Google Play Services / ML Kit / DataTransport completely (`0` GMS/Firebase
 *   modules) and falls back cleanly to manual URI paste / LAN mDNS pairing.
 */
object McpQrScannerBridge {
    fun scanPairingQrZeroCamera(
        context: Context,
        onScanned: (String) -> Unit,
        onCancelled: () -> Unit = {},
        onFallbackRequired: (String) -> Unit,
    ) {
        McpQrScannerPlatform.scanPairingQrZeroCamera(
            context = context,
            onScanned = onScanned,
            onCancelled = onCancelled,
            onFallbackRequired = onFallbackRequired,
        )
    }
}

/**
 * Discovered LAN `harmony-mcp` desktop advertised via DNS-SD `_mcp._tcp` (`Android NsdManager` —
 * requires ZERO extra Android permissions beyond existing `INTERNET` / `ACCESS_NETWORK_STATE`).
 */
@Immutable
data class DiscoveredMcpLanService(
    val serviceName: String,
    val host: String,
    val port: Int,
    val handle: String,
    val displayName: String,
    val useHttps: Boolean,
    val endpointUrl: String,
    val tlsFingerprintSha256: String = "",
    val tailscaleUrl: String = "",
)

class McpLanMdnsDiscovery(context: Context) {
    private val nsdManager: NsdManager? =
        runCatching { context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()
    private val discovering = AtomicBoolean(false)
    private val resolving = AtomicBoolean(false)
    private val scanGeneration = AtomicLong(0L)
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    private val foundServices = ConcurrentHashMap<String, DiscoveredMcpLanService>()
    private var activeListener: NsdManager.DiscoveryListener? = null

    fun start(
        onServicesChanged: (List<DiscoveredMcpLanService>) -> Unit,
        onStatusChanged: (Boolean, String) -> Unit = { _, _ -> },
    ): Boolean {
        val mgr = nsdManager ?: run {
            onStatusChanged(false, "LAN mDNS discovery unavailable on this device")
            return false
        }
        if (!discovering.compareAndSet(false, true)) return true
        val gen = scanGeneration.incrementAndGet()
        resolving.set(false)
        foundServices.clear()
        resolveQueue.clear()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String?) {
                if (scanGeneration.get() != gen) return
                onStatusChanged(true, "Scanning local Wi-Fi for _mcp._tcp…")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                if (scanGeneration.get() != gen || serviceInfo == null) return
                val type = serviceInfo.serviceType.orEmpty()
                if (!type.contains("_mcp._tcp", ignoreCase = true)) return
                resolveQueue.offer(serviceInfo)
                drainResolveQueue(mgr, gen, onServicesChanged)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                if (scanGeneration.get() != gen) return
                val name = serviceInfo?.serviceName ?: return
                if (foundServices.remove(name) != null) {
                    onServicesChanged(sortedSnapshot())
                }
            }

            override fun onDiscoveryStopped(serviceType: String?) {
                if (scanGeneration.get() != gen) return
                discovering.set(false)
                resolving.set(false)
                onStatusChanged(false, "LAN scan stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                if (scanGeneration.get() != gen) return
                discovering.set(false)
                resolving.set(false)
                runCatching { mgr.stopServiceDiscovery(this) }
                onStatusChanged(false, "LAN mDNS start failed (code $errorCode)")
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                if (scanGeneration.get() != gen) return
                discovering.set(false)
                resolving.set(false)
            }
        }
        activeListener = listener
        return runCatching {
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            true
        }.getOrElse { err ->
            discovering.set(false)
            resolving.set(false)
            activeListener = null
            onStatusChanged(false, err.message ?: "Failed to start LAN discovery")
            false
        }
    }

    @Suppress("DEPRECATION")
    private fun drainResolveQueue(
        mgr: NsdManager,
        gen: Long,
        onServicesChanged: (List<DiscoveredMcpLanService>) -> Unit,
    ) {
        if (scanGeneration.get() != gen || !discovering.get() || !resolving.compareAndSet(false, true)) return
        val next = resolveQueue.poll()
        if (next == null) {
            resolving.set(false)
            return
        }
        runCatching {
            mgr.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                        if (scanGeneration.get() != gen) return
                        resolving.set(false)
                        drainResolveQueue(mgr, gen, onServicesChanged)
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo?) {
                        if (scanGeneration.get() != gen) return
                        try {
                            if (serviceInfo != null) {
                                val hostAddr = serviceInfo.host?.hostAddress.orEmpty()
                                val attrs = linkedMapOf<String, String>()
                                serviceInfo.attributes?.forEach { (k, bytes) ->
                                    if (!k.isNullOrBlank() && bytes != null) {
                                        attrs[k.lowercase(Locale.ROOT)] = bytes.toString(Charsets.UTF_8).trim()
                                    }
                                }
                                parseMdnsRecord(
                                    serviceName = serviceInfo.serviceName.orEmpty(),
                                    hostAddress = hostAddr,
                                    port = serviceInfo.port,
                                    attributes = attrs,
                                )?.let { parsed ->
                                    foundServices[parsed.serviceName] = parsed
                                    onServicesChanged(sortedSnapshot())
                                }
                            }
                        } finally {
                            if (scanGeneration.get() == gen) {
                                resolving.set(false)
                                drainResolveQueue(mgr, gen, onServicesChanged)
                            }
                        }
                    }
                },
            )
        }.onFailure {
            if (scanGeneration.get() == gen) {
                resolving.set(false)
                drainResolveQueue(mgr, gen, onServicesChanged)
            }
        }
    }

    fun stop() {
        scanGeneration.incrementAndGet()
        val listener = activeListener
        activeListener = null
        resolveQueue.clear()
        resolving.set(false)
        if (discovering.compareAndSet(true, false) && listener != null) {
            runCatching { nsdManager?.stopServiceDiscovery(listener) }
        }
    }

    internal fun isResolvingForTest(): Boolean = resolving.get()

    internal fun forceResolvingForTest(value: Boolean) {
        resolving.set(value)
    }

    private fun sortedSnapshot(): List<DiscoveredMcpLanService> =
        foundServices.values.sortedBy { it.displayName.lowercase(Locale.ROOT) }

    companion object {
        const val SERVICE_TYPE = "_mcp._tcp."

        /**
         * Pure JVM-testable parser converting `_mcp._tcp` DNS-SD service & TXT attributes
         * (matching `harmony_mcp/internal/lan/mdns.go`) into a validated [DiscoveredMcpLanService].
         */
        fun parseMdnsRecord(
            serviceName: String,
            hostAddress: String,
            port: Int,
            attributes: Map<String, String> = emptyMap(),
        ): DiscoveredMcpLanService? {
            val cleanHost = hostAddress.trim().removeSurrounding("[", "]")
            if (cleanHost.isEmpty() || port !in 1..65535) return null
            val normAttrs = attributes.entries.associate { (k, v) -> k.trim().lowercase(Locale.ROOT) to v.trim() }
            val schemeAttr = normAttrs["scheme"]?.lowercase(Locale.ROOT).orEmpty()
            val tlsAttr = normAttrs["tls"]?.lowercase(Locale.ROOT).orEmpty()
            val fp = (normAttrs["cert_sha256"] ?: normAttrs["fp"]).orEmpty()
            val useHttps = when {
                schemeAttr == "http" -> false
                schemeAttr == "https" -> true
                tlsAttr == "0" || tlsAttr == "false" -> false
                tlsAttr == "1" || tlsAttr == "true" -> true
                fp.isNotEmpty() -> true
                else -> true
            }
            val path = normAttrs["path"]?.takeIf { it.isNotBlank() }?.let {
                if (it.startsWith("/")) it else "/$it"
            } ?: "/mcp"
            val hostFormatted = if (cleanHost.contains(':')) "[$cleanHost]" else cleanHost
            val scheme = if (useHttps) "https" else "http"
            val endpoint = "$scheme://$hostFormatted:$port$path"
            if (McpPolicyFirewall.validateEndpointUrl(endpoint) != null) return null

            val cleanService = serviceName.trim().ifBlank { "harmony-mcp-$cleanHost" }
            val handleRaw = normAttrs["handle"]?.takeIf { it.isNotBlank() }
                ?: cleanService.removePrefix("harmony-").takeIf { it.isNotBlank() }
                ?: "pc"
            val handle = McpServerStore.normalizeHandle(handleRaw)
            val displayName = normAttrs["name"]?.takeIf { it.isNotBlank() } ?: cleanService
            val tsUrl = normAttrs["ts"]?.takeIf { it.isNotBlank() }
                ?.let { McpPairUriParser.normalizeMcpEndpointUrl(it) }
                ?.takeIf { McpPolicyFirewall.validateEndpointUrl(it) == null }
                .orEmpty()

            return DiscoveredMcpLanService(
                serviceName = cleanService,
                host = cleanHost,
                port = port,
                handle = handle,
                displayName = displayName,
                useHttps = useHttps,
                endpointUrl = endpoint,
                tlsFingerprintSha256 = fp,
                tailscaleUrl = tsUrl,
            )
        }
    }
}

/**
 * Real-time `harmony_mcp` PC-Control SSE event parsed from `GET /api/v1/events`
 * (`harmony_mcp/internal/server/events.go:ControlEvent`).
 */
data class PcControlEvent(
    val type: String,
    val paused: Boolean? = null,
    val tool: String = "",
    val label: String = "",
    val activeJobs: Int? = null,
    val cancelled: Int? = null,
    val version: String = "",
    val timestamp: String = "",
)

data class PcControlActionResult(
    val ok: Boolean,
    val action: String,
    val cancelledJobs: Int = 0,
    val paused: Boolean? = null,
    val message: String = "",
)

@Immutable
data class PcControlLiveState(
    val serverId: String,
    val connected: Boolean = false,
    val paused: Boolean = false,
    val activeJobs: Int = 0,
    val lastTool: String = "",
    val lastLabel: String = "",
    val serverVersion: String = "",
    val lastError: String = "",
)

/**
 * Live Bearer-authenticated client for `harmony_mcp` `/api/v1/events` (SSE) and
 * `/api/v1/control` (`cancel_all`, `pause`, `resume`).
 */
class McpPcControlClient(
    httpClient: OkHttpClient? = null,
    private val tofuPinStore: McpTofuTlsPinStore? = null,
) {
    private val baseHttpClient: OkHttpClient by lazy {
        httpClient ?: McpNetworkSecurityGuard.buildSecureOkHttpClient(
            tier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
            connectTimeoutSec = 8L,
            readTimeoutSec = 15L,
            writeTimeoutSec = 10L,
            callTimeoutSec = 20L,
        )
    }

    private val publicHttpsClient: OkHttpClient by lazy {
        val publicDns = McpTieredDns(tier = McpNetworkTier.PUBLIC_HTTPS, delegate = baseHttpClient.dns)
        baseHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(publicDns)
            .addInterceptor(McpTransportSecurityInterceptor(tier = McpNetworkTier.PUBLIC_HTTPS, dns = publicDns))
            .build()
    }

    internal fun resolveClientForEndpoint(
        targetUrl: String,
        tlsFingerprintSha256: String? = null,
    ): OkHttpClient {
        val tier = McpNetworkSecurityGuard.inferNetworkTierForEndpoint(targetUrl)
        if (tier == McpNetworkTier.PUBLIC_HTTPS) return publicHttpsClient
        val parsed = targetUrl.trim().toHttpUrlOrNull() ?: return baseHttpClient
        if (parsed.scheme != "https" || !McpNetworkSecurityGuard.isPrivateOrTailscaleHostname(parsed.host)) {
            return baseHttpClient
        }
        val cleanFp = tlsFingerprintSha256?.trim().orEmpty()
        val activePinStore = when {
            tofuPinStore != null -> {
                if (cleanFp.isNotEmpty() && tofuPinStore.getPinnedSha256(targetUrl) == null) {
                    tofuPinStore.prePinFromPairing(targetUrl, cleanFp)
                }
                tofuPinStore
            }
            cleanFp.isNotEmpty() -> {
                val ephemeral = McpTofuTlsPinStore(InMemoryMcpSecretStorage())
                if (ephemeral.prePinFromPairing(targetUrl, cleanFp)) ephemeral else null
            }
            else -> null
        } ?: return baseHttpClient
        return activePinStore.buildTofuOkHttpClient(
            endpointUrl = targetUrl,
            tier = tier,
            connectTimeoutSec = 8L,
            readTimeoutSec = 15L,
            writeTimeoutSec = 10L,
            callTimeoutSec = 20L,
        )
    }

    /**
     * Opens a streaming OkHttp `BufferedSource` SSE subscription to `GET <base>/api/v1/events`.
     * Returns the live [Call] handle so the caller can cancel cleanly on screen exit or toggle off.
     */
    fun openEventsStream(
        mcpEndpointUrl: String,
        authHeader: String?,
        customHeaders: Map<String, String> = emptyMap(),
        onEvent: (PcControlEvent) -> Unit,
        onConnected: () -> Unit = {},
        onClosed: (String?) -> Unit = {},
        tlsFingerprintSha256: String? = null,
    ): Call {
        val eventsUrl = "${deriveControlBaseUrl(mcpEndpointUrl)}/api/v1/events"
        val sseClient = resolveClientForEndpoint(eventsUrl, tlsFingerprintSha256).newBuilder()
            .readTimeout(0, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
        val reqBuilder = Request.Builder()
            .url(eventsUrl)
            .header("Accept", McpProtocolConstants.CONTENT_TYPE_SSE)
            .get()
        applySafeCustomHeaders(reqBuilder, customHeaders)
        if (!authHeader.isNullOrBlank()) {
            reqBuilder.header("Authorization", authHeader)
        }
        val call = sseClient.newCall(reqBuilder.build())
        val thread = Thread {
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful || resp.body == null) {
                        onClosed("HTTP ${resp.code} from /api/v1/events")
                        return@use
                    }
                    onConnected()
                    val source = resp.body!!.source()
                    var currentEvent = ""
                    val dataLines = mutableListOf<String>()
                    var bufferedChars = 0

                    fun flush() {
                        if (dataLines.isEmpty()) {
                            currentEvent = ""
                            bufferedChars = 0
                            return
                        }
                        val payload = dataLines.joinToString("\n").trim()
                        val evType = currentEvent
                        dataLines.clear()
                        currentEvent = ""
                        bufferedChars = 0
                        parseControlEventJson(evType, payload)?.let(onEvent)
                    }

                    while (!call.isCanceled()) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.isEmpty() -> flush()
                            line.startsWith(":") -> Unit
                            line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                            line.startsWith("data:") -> {
                                val v = line.removePrefix("data:").let { if (it.startsWith(" ")) it.substring(1) else it }
                                bufferedChars += v.length + 1
                                if (bufferedChars > MAX_CONTROL_SSE_EVENT_BYTES) {
                                    throw IOException("PC control SSE event exceeded $MAX_CONTROL_SSE_EVENT_BYTES byte cap")
                                }
                                dataLines += v
                            }
                        }
                    }
                    flush()
                    onClosed(null)
                }
            } catch (t: Throwable) {
                onClosed(if (call.isCanceled()) null else (t.message ?: t.javaClass.simpleName))
            }
        }
        thread.isDaemon = true
        thread.name = "harmony-pc-ctrl-sse"
        thread.start()
        return call
    }

    /**
     * Dispatches `POST <base>/api/v1/control` (`{"action": "cancel_all" | "pause" | "resume"}`)
     * with single-shot reactive 401 OAuth token refresh and optional LAN TLS TOFU pinning.
     */
    suspend fun sendControlAction(
        mcpEndpointUrl: String,
        action: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
        tlsFingerprintSha256: String? = null,
    ): PcControlActionResult = withContext(Dispatchers.IO) {
        val cleanAction = action.trim().lowercase(Locale.ROOT)
        require(cleanAction in ALLOWED_ACTIONS) { "Unsupported control action: $action" }
        val controlUrl = "${deriveControlBaseUrl(mcpEndpointUrl)}/api/v1/control"
        val payload = JSONObject().put("action", cleanAction).toString()
        val activeClient = resolveClientForEndpoint(controlUrl, tlsFingerprintSha256)

        var attempt = 0
        var authHeader = auth.authorizationHeader(forceRefresh = false)
        while (true) {
            val reqBuilder = Request.Builder()
                .url(controlUrl)
                .header("Accept", "application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            applySafeCustomHeaders(reqBuilder, customHeaders)
            if (!authHeader.isNullOrBlank()) {
                reqBuilder.header("Authorization", authHeader)
            }
            activeClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = readBoundedBody(resp.body)
                if (resp.code == 401 && attempt == 0) {
                    val refreshed = auth.authorizationHeader(forceRefresh = true)
                    if (!refreshed.isNullOrBlank() && refreshed != authHeader) {
                        authHeader = refreshed
                        attempt++
                        return@use
                    }
                }
                if (!resp.isSuccessful) {
                    throw IOException("PC control '$cleanAction' failed (HTTP ${resp.code}): ${raw.take(200)}")
                }
                val obj = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
                return@withContext PcControlActionResult(
                    ok = obj.optString("status", "ok").equals("ok", ignoreCase = true),
                    action = obj.optString("action", cleanAction),
                    cancelledJobs = obj.optInt("cancelled_jobs", 0),
                    paused = if (obj.has("paused") && !obj.isNull("paused")) obj.optBoolean("paused") else null,
                    message = when (cleanAction) {
                        ACTION_CANCEL_ALL -> "Emergency stop sent (cancelled ${obj.optInt("cancelled_jobs", 0)} active jobs)"
                        ACTION_PAUSE -> "PC paused"
                        ACTION_RESUME -> "PC resumed"
                        else -> "OK"
                    },
                )
            }
        }
        @Suppress("UNREACHABLE_CODE")
        PcControlActionResult(ok = false, action = cleanAction, message = "Control action aborted")
    }

    private fun applySafeCustomHeaders(builder: Request.Builder, customHeaders: Map<String, String>) {
        for ((k, v) in customHeaders) {
            val ck = k.trim()
            val cv = v.trim()
            if (ck.isEmpty() || cv.isEmpty()) continue
            if (ck.lowercase(Locale.ROOT) in FORBIDDEN_CONTROL_HEADERS) continue
            if (ck.any { it == '\r' || it == '\n' || it == '\u0000' } ||
                cv.any { it == '\r' || it == '\n' || it == '\u0000' }
            ) {
                continue
            }
            builder.header(ck, cv)
        }
    }

    private fun readBoundedBody(body: okhttp3.ResponseBody?): String {
        if (body == null) return ""
        val input = body.byteStream()
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > MAX_CONTROL_RESPONSE_BYTES) {
                throw IOException("PC control response body exceeded $MAX_CONTROL_RESPONSE_BYTES byte cap")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        const val ACTION_CANCEL_ALL = "cancel_all"
        const val ACTION_PAUSE = "pause"
        const val ACTION_RESUME = "resume"
        private const val MAX_CONTROL_RESPONSE_BYTES = 1_048_576 // 1 MiB
        private const val MAX_CONTROL_SSE_EVENT_BYTES = 262_144 // 256 KiB
        private val ALLOWED_ACTIONS = setOf(ACTION_CANCEL_ALL, ACTION_PAUSE, ACTION_RESUME)
        private val FORBIDDEN_CONTROL_HEADERS = setOf("host", "content-length", "transfer-encoding", "connection")
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun deriveControlBaseUrl(mcpEndpointUrl: String): String {
            val trimmed = mcpEndpointUrl.trim().trimEnd('/')
            val parsed = trimmed.toHttpUrlOrNull() ?: return trimmed.removeSuffix("/mcp")
            val scheme = parsed.scheme
            val host = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host
            val defaultPort = (scheme == "http" && parsed.port == 80) || (scheme == "https" && parsed.port == 443)
            val origin = if (defaultPort) "$scheme://$host" else "$scheme://$host:${parsed.port}"
            val cleanPath = parsed.encodedPath.trimEnd('/')
            val strippedPath = when {
                cleanPath == "/mcp" || cleanPath == "/sse" -> ""
                cleanPath.endsWith("/mcp") -> cleanPath.removeSuffix("/mcp")
                cleanPath.contains("/mcp/s/") -> cleanPath.substringBefore("/mcp/s/")
                else -> cleanPath
            }
            return "$origin$strippedPath".trimEnd('/')
        }

        fun parseControlEventJson(eventType: String, rawJson: String): PcControlEvent? {
            if (rawJson.isBlank()) return null
            val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            val type = obj.optString("type", eventType).trim().ifBlank { eventType.trim() }
            if (type.isEmpty()) return null
            return PcControlEvent(
                type = type,
                paused = if (obj.has("paused") && !obj.isNull("paused")) obj.optBoolean("paused") else null,
                tool = obj.optString("tool", "").trim(),
                label = obj.optString("label", "").trim(),
                activeJobs = if (obj.has("active_jobs") && !obj.isNull("active_jobs")) obj.optInt("active_jobs") else null,
                cancelled = if (obj.has("cancelled") && !obj.isNull("cancelled")) obj.optInt("cancelled") else null,
                version = obj.optString("version", "").trim(),
                timestamp = obj.optString("ts", "").trim(),
            )
        }
    }
}
