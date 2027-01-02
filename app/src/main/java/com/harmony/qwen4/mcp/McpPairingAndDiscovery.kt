// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.compose.runtime.Immutable
import com.harmony.qwen4.data.NetworkStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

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
    val serviceName: String = "",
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
            normalizeMcpEndpointUrl(tsRaw)
                .takeIf { McpNetworkSecurityGuard.isAllowedTailscaleOrLanFallbackUrl(it) }
                .orEmpty()
        } else {
            ""
        }
        val serviceName = McpServerConfig.sanitizeDiscoveredServiceName(
            (params["svc"] ?: params["service"]).orEmpty(),
        )

        return McpPairUri(
            endpointUrl = baseEndpoint,
            pin = cleanPin,
            handle = handle,
            displayName = name,
            tlsFingerprintSha256 = fp,
            tailscaleUrl = tsEndpoint,
            serviceName = serviceName,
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

    /**
     * One-shot bounded `_mcp._tcp` DNS-SD lookup by [serviceName] for stale-DHCP LAN IP recovery.
     * Always stops its temporary `DiscoveryListener` on completion, timeout, or coroutine cancellation.
     */
    @Suppress("DEPRECATION")
    suspend fun resolveServiceByName(
        serviceName: String,
        timeoutMs: Long = McpEndpointRoamer.DEFAULT_MDNS_RESOLVE_TIMEOUT_MS,
    ): DiscoveredMcpLanService? {
        val targetName = McpServerConfig.sanitizeDiscoveredServiceName(serviceName)
        if (targetName.isEmpty()) return null
        val mgr = nsdManager ?: return null
        return withTimeoutOrNull(timeoutMs.coerceAtLeast(100L)) {
            suspendCancellableCoroutine { cont ->
                val done = AtomicBoolean(false)
                val listenerRef = AtomicReference<NsdManager.DiscoveryListener?>(null)

                fun finish(result: DiscoveredMcpLanService?) {
                    if (done.compareAndSet(false, true)) {
                        listenerRef.getAndSet(null)?.let { l ->
                            runCatching { mgr.stopServiceDiscovery(l) }
                        }
                        if (cont.isActive) cont.resume(result)
                    }
                }

                val discoveryListener = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(regType: String?) = Unit

                    override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                        if (done.get() || serviceInfo == null) return
                        val type = serviceInfo.serviceType.orEmpty()
                        if (!type.contains("_mcp._tcp", ignoreCase = true)) return
                        val foundName = serviceInfo.serviceName.orEmpty().trim()
                        if (!foundName.equals(targetName, ignoreCase = true)) return
                        runCatching {
                            mgr.resolveService(
                                serviceInfo,
                                object : NsdManager.ResolveListener {
                                    override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) = Unit

                                    override fun onServiceResolved(info: NsdServiceInfo?) {
                                        if (done.get() || info == null) return
                                        val hostAddr = info.host?.hostAddress.orEmpty()
                                        val attrs = linkedMapOf<String, String>()
                                        info.attributes?.forEach { (k, bytes) ->
                                            if (!k.isNullOrBlank() && bytes != null) {
                                                attrs[k.lowercase(Locale.ROOT)] = bytes.toString(Charsets.UTF_8).trim()
                                            }
                                        }
                                        val parsed = parseMdnsRecord(
                                            serviceName = info.serviceName.orEmpty(),
                                            hostAddress = hostAddr,
                                            port = info.port,
                                            attributes = attrs,
                                        )
                                        if (parsed != null) finish(parsed)
                                    }
                                },
                            )
                        }
                    }

                    override fun onServiceLost(serviceInfo: NsdServiceInfo?) = Unit
                    override fun onDiscoveryStopped(serviceType: String?) = Unit

                    override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                        finish(null)
                    }

                    override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) = Unit
                }

                listenerRef.set(discoveryListener)
                cont.invokeOnCancellation {
                    if (done.compareAndSet(false, true)) {
                        listenerRef.getAndSet(null)?.let { l ->
                            runCatching { mgr.stopServiceDiscovery(l) }
                        }
                    }
                }
                val started = runCatching {
                    mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
                    true
                }.getOrDefault(false)
                if (!started) finish(null)
            }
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
                ?.takeIf { McpNetworkSecurityGuard.isAllowedTailscaleOrLanFallbackUrl(it) }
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
    val activeEndpointUrl: String = "",
)

/**
 * Capped exponential backoff (`0.5 s -> 10 s`) with `50%..100%` uniform jitter for
 * [PcControlEventSupervisor] live SSE reconnects.
 */
object PcControlBackoffPolicy {
    const val BASE_DELAY_MS: Long = 500L
    const val MAX_DELAY_MS: Long = 10_000L

    fun computeDelayMs(
        attempt: Int,
        baseDelayMs: Long = BASE_DELAY_MS,
        maxDelayMs: Long = MAX_DELAY_MS,
        jitterFraction: Double = ThreadLocalRandom.current().nextDouble(),
    ): Long {
        val safeAttempt = attempt.coerceIn(0, 16)
        val safeBase = baseDelayMs.coerceAtLeast(1L)
        val safeMax = maxDelayMs.coerceAtLeast(safeBase)
        val multiplier = 1L shl safeAttempt.coerceAtMost(10)
        val uncapped = if (safeBase > Long.MAX_VALUE / multiplier) safeMax else safeBase * multiplier
        val capped = uncapped.coerceAtMost(safeMax)
        val jitterFactor = 0.5 + 0.5 * jitterFraction.coerceIn(0.0, 1.0)
        return (capped * jitterFactor).toLong().coerceAtLeast(1L)
    }
}

class PcControlAuthRejectedException(
    httpStatus: Int,
    message: String = "Re-pair required (HTTP $httpStatus)",
) : McpProtocolException(message = message, httpStatus = httpStatus)

/**
 * Live Bearer-authenticated client for `harmony_mcp` `/api/v1/events` (SSE) and
 * `/api/v1/control` (`cancel_all`, `pause`, `resume`).
 */
class McpPcControlClient(
    httpClient: OkHttpClient? = null,
    private val tofuPinStore: McpTofuTlsPinStore? = null,
    sseCoroutineScope: CoroutineScope? = null,
) : AutoCloseable {
    private val ownsCoroutineScope: Boolean = sseCoroutineScope == null
    private val sseCoroutineScope: CoroutineScope =
        sseCoroutineScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun close() {
        if (ownsCoroutineScope) {
            sseCoroutineScope.cancel()
        }
    }
    internal data class OpenedSseStream(
        val endpointUrl: String,
        val call: Call,
        val response: Response,
    ) {
        fun closeQuietly() {
            runCatching { response.close() }
            runCatching { call.cancel() }
        }
    }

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
        val rawDelegate = baseHttpClient.dns.let { if (it is McpTieredDns) it.delegate else it }
        val publicDns = McpTieredDns(tier = McpNetworkTier.PUBLIC_HTTPS, delegate = rawDelegate)
        baseHttpClient.newBuilder().apply {
            interceptors().removeAll { it is McpTransportSecurityInterceptor }
        }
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
            baseClient = baseHttpClient,
        )
    }

    internal fun buildSseHttpClient(
        eventsUrl: String,
        tlsFingerprintSha256: String? = null,
        readTimeoutMs: Long = DEFAULT_SSE_KEEPALIVE_WATCHDOG_MS,
    ): OkHttpClient {
        val safeWatchdogMs = readTimeoutMs.coerceAtLeast(100L)
        return resolveClientForEndpoint(eventsUrl, tlsFingerprintSha256).newBuilder()
            .readTimeout(safeWatchdogMs, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    internal fun buildEventsRequest(
        eventsUrl: String,
        authHeader: String?,
        customHeaders: Map<String, String>,
    ): Request {
        val reqBuilder = Request.Builder()
            .url(eventsUrl)
            .header("Accept", McpProtocolConstants.CONTENT_TYPE_SSE)
            .get()
        applySafeCustomHeaders(reqBuilder, customHeaders)
        if (!authHeader.isNullOrBlank()) {
            reqBuilder.header("Authorization", authHeader)
        }
        return reqBuilder.build()
    }

    private suspend fun executeCallCancellable(call: Call): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) {
                            cont.resumeWithException(e)
                        }
                    }

                    override fun onResponse(call: Call, response: Response) {
                        if (cont.isActive) {
                            cont.resume(response) { _, discardedResp, _ ->
                                runCatching { discardedResp.close() }
                                runCatching { call.cancel() }
                            }
                        } else {
                            runCatching { response.close() }
                            runCatching { call.cancel() }
                        }
                    }
                },
            )
        }

    internal suspend fun openEventsStreamWithAuthRetry(
        mcpEndpointUrl: String,
        authProvider: suspend (forceRefresh: Boolean) -> String?,
        customHeaders: Map<String, String> = emptyMap(),
        tlsFingerprintSha256: String? = null,
        readTimeoutMs: Long = DEFAULT_SSE_KEEPALIVE_WATCHDOG_MS,
    ): OpenedSseStream {
        val cleanEndpoint = mcpEndpointUrl.trim()
        McpPolicyFirewall.validateEndpointUrl(cleanEndpoint)?.let { err ->
            throw IllegalArgumentException(err)
        }
        val eventsUrl = "${deriveControlBaseUrl(cleanEndpoint)}/api/v1/events"
        val sseClient = buildSseHttpClient(eventsUrl, tlsFingerprintSha256, readTimeoutMs)

        var attempt = 0
        var authHeader = try {
            authProvider(false)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        while (true) {
            if (!currentCoroutineContext().isActive) {
                throw CancellationException("PC control SSE open cancelled")
            }
            val call = sseClient.newCall(buildEventsRequest(eventsUrl, authHeader, customHeaders))
            val resp = try {
                executeCallCancellable(call)
            } catch (ce: CancellationException) {
                runCatching { call.cancel() }
                throw ce
            } catch (t: Throwable) {
                if (!currentCoroutineContext().isActive) {
                    runCatching { call.cancel() }
                    throw CancellationException("PC control SSE open cancelled", t)
                }
                throw t
            }
            if (!currentCoroutineContext().isActive) {
                runCatching { resp.close() }
                runCatching { call.cancel() }
                throw CancellationException("PC control SSE open cancelled")
            }

            if (resp.code == 401 && attempt == 0) {
                resp.close()
                val refreshed = try {
                    authProvider(true)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    null
                }
                if (!refreshed.isNullOrBlank() && refreshed != authHeader) {
                    authHeader = refreshed
                    attempt++
                    continue
                }
                throw PcControlAuthRejectedException(401, "Re-pair required (HTTP 401)")
            }
            if (resp.code == 401 || resp.code == 403) {
                resp.close()
                throw PcControlAuthRejectedException(resp.code, "Re-pair required (HTTP ${resp.code})")
            }
            if (!resp.isSuccessful || resp.body == null) {
                val code = resp.code
                resp.close()
                throw McpProtocolException("HTTP $code from /api/v1/events", httpStatus = code)
            }
            if (!currentCoroutineContext().isActive) {
                runCatching { resp.close() }
                runCatching { call.cancel() }
                throw CancellationException("PC control SSE open cancelled")
            }
            return OpenedSseStream(
                endpointUrl = cleanEndpoint,
                call = call,
                response = resp,
            )
        }
        @Suppress("UNREACHABLE_CODE")
        throw IOException("PC control SSE connect aborted")
    }

    internal fun readEventsFromSource(
        call: Call,
        source: okio.BufferedSource,
        onLineActivity: () -> Unit = {},
        onEvent: (PcControlEvent) -> Unit,
        shouldStop: () -> Boolean = { false },
    ) {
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

        while (!call.isCanceled() && !shouldStop()) {
            val line = readBoundedControlSseLine(source, MAX_CONTROL_SSE_EVENT_BYTES.toLong()) ?: break
            onLineActivity()
            when {
                line.isEmpty() -> flush()
                line.startsWith(":") -> Unit // `: keepalive` comment resets watchdog via onLineActivity()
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
    }

    private fun readBoundedControlSseLine(source: okio.BufferedSource, maxBytes: Long): String? {
        if (source.exhausted()) return null
        val newlineIdx = source.indexOf('\n'.code.toByte(), 0L, maxBytes + 1L)
        if (newlineIdx != -1L) {
            return if (newlineIdx > 0L && source.buffer[newlineIdx - 1L] == '\r'.code.toByte()) {
                source.readUtf8(newlineIdx - 1L).also { source.skip(2L) }
            } else {
                source.readUtf8(newlineIdx).also { source.skip(1L) }
            }
        }
        if (!source.request(maxBytes + 1L)) {
            val rem = source.buffer.size
            if (rem == 0L) return null
            val tail = source.readUtf8(rem)
            return if (tail.endsWith('\r')) tail.dropLast(1) else tail
        }
        throw IOException("PC control SSE line exceeded $maxBytes byte cap")
    }

    /**
     * Opens a streaming OkHttp `BufferedSource` SSE subscription to `GET <base>/api/v1/events`
     * on a structured IO coroutine (zero raw `Thread`s) with a `45 s` default read/keepalive watchdog.
     * Returns the live [Call] handle so backward-compatible callers can cancel cleanly.
     */
    fun openEventsStream(
        mcpEndpointUrl: String,
        authHeader: String?,
        customHeaders: Map<String, String> = emptyMap(),
        onEvent: (PcControlEvent) -> Unit,
        onConnected: () -> Unit = {},
        onClosed: (String?) -> Unit = {},
        tlsFingerprintSha256: String? = null,
        readTimeoutMs: Long = DEFAULT_SSE_KEEPALIVE_WATCHDOG_MS,
    ): Call {
        val eventsUrl = "${deriveControlBaseUrl(mcpEndpointUrl)}/api/v1/events"
        val safeWatchdogMs = readTimeoutMs.coerceAtLeast(100L)
        val sseClient = buildSseHttpClient(eventsUrl, tlsFingerprintSha256, safeWatchdogMs)
        val call = sseClient.newCall(buildEventsRequest(eventsUrl, authHeader, customHeaders))
        sseCoroutineScope.launch(Dispatchers.IO) {
            val cancelWatcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    runCatching { call.cancel() }
                }
            }
            val lastActivityMs = AtomicLong(System.currentTimeMillis())
            val watchdogTripped = AtomicBoolean(false)
            val watchdogJob = launch {
                val pollMs = (safeWatchdogMs / 4L).coerceIn(25L, 5_000L)
                while (isActive && !call.isCanceled()) {
                    val remaining = safeWatchdogMs - (System.currentTimeMillis() - lastActivityMs.get())
                    if (remaining <= 0L) {
                        watchdogTripped.set(true)
                        runCatching { call.cancel() }
                        break
                    }
                    delay(minOf(remaining, pollMs))
                }
            }
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful || resp.body == null) {
                        onClosed("HTTP ${resp.code} from /api/v1/events")
                        return@use
                    }
                    lastActivityMs.set(System.currentTimeMillis())
                    onConnected()
                    readEventsFromSource(
                        call = call,
                        source = resp.body!!.source(),
                        onLineActivity = { lastActivityMs.set(System.currentTimeMillis()) },
                        onEvent = onEvent,
                    )
                    val err = if (watchdogTripped.get()) {
                        "Keepalive watchdog timed out after ${safeWatchdogMs}ms"
                    } else {
                        null
                    }
                    onClosed(err)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val isReadWatchdog = watchdogTripped.get() ||
                    t is SocketTimeoutException ||
                    t is InterruptedIOException
                val err = when {
                    isReadWatchdog -> "Keepalive watchdog timed out after ${safeWatchdogMs}ms"
                    call.isCanceled() -> null
                    else -> t.message ?: t.javaClass.simpleName
                }
                onClosed(err)
            } finally {
                cancelWatcher.cancel()
                watchdogJob.cancel()
            }
        }
        return call
    }

    /**
     * Dispatches `POST <base>/api/v1/control` (`{"action": "cancel_all" | "pause" | "resume"}`)
     * with single-shot reactive 401 OAuth token refresh, optional LAN TLS TOFU pinning, and
     * automatic sequential failover across validated [fallbackEndpointUrls] when unreachable.
     */
    suspend fun sendControlAction(
        mcpEndpointUrl: String,
        action: String,
        auth: McpAuthorizationProvider = NoAuthMcpProvider,
        customHeaders: Map<String, String> = emptyMap(),
        tlsFingerprintSha256: String? = null,
        fallbackEndpointUrls: List<String> = emptyList(),
        lastReachableEndpointUrl: String = "",
        onEndpointPromoted: (String) -> Unit = {},
    ): PcControlActionResult = withContext(Dispatchers.IO) {
        val cleanAction = action.trim().lowercase(Locale.ROOT)
        require(cleanAction in ALLOWED_ACTIONS) { "Unsupported control action: $action" }

        val cleanPrimary = mcpEndpointUrl.trim()
        val validFallbacks = McpServerConfig.sanitizeFallbackUrls(cleanPrimary, fallbackEndpointUrls)
        val preferred = McpServerConfig.sanitizeReachableEndpointUrl(cleanPrimary, validFallbacks, lastReachableEndpointUrl)
        val candidates = buildList {
            if (preferred.isNotEmpty()) add(preferred)
            if (cleanPrimary.isNotEmpty() && none { it.equals(cleanPrimary, ignoreCase = true) }) add(cleanPrimary)
            for (fb in validFallbacks) {
                if (none { it.equals(fb, ignoreCase = true) }) add(fb)
            }
        }

        var lastError: Throwable? = null
        for (candidateUrl in candidates) {
            try {
                val result = sendControlActionSingle(
                    mcpEndpointUrl = candidateUrl,
                    cleanAction = cleanAction,
                    auth = auth,
                    customHeaders = customHeaders,
                    tlsFingerprintSha256 = if (candidateUrl.equals(cleanPrimary, ignoreCase = true)) tlsFingerprintSha256 else null,
                )
                onEndpointPromoted(candidateUrl)
                return@withContext result
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (McpEndpointRoamer.isDefinitiveAbortError(t)) throw t
                if (candidates.size == 1 || !McpEndpointRoamer.isTransientReachabilityFailure(t)) {
                    throw t
                }
                lastError = t
            }
        }
        throw lastError ?: IOException("PC control '$cleanAction' failed: all endpoints unreachable")
    }

    private suspend fun sendControlActionSingle(
        mcpEndpointUrl: String,
        cleanAction: String,
        auth: McpAuthorizationProvider,
        customHeaders: Map<String, String>,
        tlsFingerprintSha256: String?,
    ): PcControlActionResult {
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
            val call = activeClient.newCall(reqBuilder.build())
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) runCatching { call.cancel() }
            }
            try {
                call.execute().use { resp ->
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
                        throw McpProtocolException(
                            message = "PC control '$cleanAction' failed (HTTP ${resp.code}): ${raw.take(200)}",
                            httpStatus = resp.code,
                        )
                    }
                    val obj = runCatching { JSONObject(raw) }.getOrDefault(JSONObject())
                    return PcControlActionResult(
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
            } finally {
                cancelHandle?.dispose()
            }
        }
        @Suppress("UNREACHABLE_CODE")
        return PcControlActionResult(ok = false, action = cleanAction, message = "Control action aborted")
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
        const val DEFAULT_SSE_KEEPALIVE_WATCHDOG_MS: Long = 45_000L // > 2x harmony_mcp's 20 s `: keepalive`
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

data class PcControlSupervisorCallbacks(
    val onConnected: (endpointUrl: String) -> Unit = {},
    val onEvent: (event: PcControlEvent, endpointUrl: String) -> Unit = { _, _ -> },
    val onDisconnected: (error: String?, willReconnect: Boolean, pausedForBackground: Boolean) -> Unit = { _, _, _ -> },
    val onEndpointPromoted: (winnerUrl: String, usedFallback: Boolean, refreshedViaMdns: Boolean) -> Unit = { _, _, _ -> },
)

/**
 * Structured coroutine supervisor for `harmony_mcp` `/api/v1/events` live SSE streams:
 * - Zero raw `Thread`s (runs strictly inside caller [scope]).
 * - Monotonic generation IDs preventing stale reconnect loops or out-of-order state mutations.
 * - `45 s` read + keepalive watchdog matching `harmony_mcp`'s `20 s` `: keepalive` heartbeat.
 * - `0.5 s -> 10 s` capped exponential backoff with `50%..100%` jitter ([PcControlBackoffPolicy]).
 * - Automatic LAN↔Tailscale failover via [McpEndpointRoamer] Happy-Eyeballs (`800 ms` LAN head start).
 * - Immediate stop on `401` (after 1 reactive refresh) / `403` / TLS TOFU mismatch.
 * - Instant wakeup & backoff reset on network transitions (proactively recycling RFC1918 LAN
 *   sockets on `WIFI_UNMETERED -> CELLULAR_OR_METERED`).
 * - Clean passive background pause when `!isForegroundFlow.value && activeJobs == 0` so there are
 *   **0 idle battery wakeups** while Harmony is backgrounded!
 */
class PcControlEventSupervisor(
    private val client: McpPcControlClient,
    private val scope: CoroutineScope,
    private val isForegroundFlow: StateFlow<Boolean> = MutableStateFlow(true),
    private val networkStatusFlow: Flow<NetworkStatus> = emptyFlow(),
    private val endpointRoamer: McpEndpointRoamer? = null,
    private val keepaliveWatchdogMs: Long = McpPcControlClient.DEFAULT_SSE_KEEPALIVE_WATCHDOG_MS,
    private val backoffBaseDelayMs: Long = PcControlBackoffPolicy.BASE_DELAY_MS,
    private val backoffMaxDelayMs: Long = PcControlBackoffPolicy.MAX_DELAY_MS,
    private val stableConnectionResetMs: Long = DEFAULT_STABLE_CONNECTION_RESET_MS,
    private val jitterProvider: () -> Double = { ThreadLocalRandom.current().nextDouble() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val initialNetworkStatus: NetworkStatus? = null,
) {
    private class ActiveSupervision(
        val generation: Long,
        val activeJobs: AtomicInteger,
        val activeJobsFlow: MutableStateFlow<Int>,
        val activeCall: AtomicReference<Call?> = AtomicReference(null),
        val activeConnectJob: AtomicReference<Job?> = AtomicReference(null),
        val activeEndpoint: AtomicReference<String> = AtomicReference(""),
        val wakeupChannel: Channel<Unit> = Channel(Channel.CONFLATED),
        val networkRecycleFlag: AtomicBoolean = AtomicBoolean(false),
        val backgroundPausedFlag: AtomicBoolean = AtomicBoolean(false),
        val jobRef: AtomicReference<Job?> = AtomicReference(null),
    ) {
        fun cancelInFlightConnection() {
            activeConnectJob.getAndSet(null)?.cancel()
            activeCall.getAndSet(null)?.cancel()
        }

        fun cancelNow() {
            cancelInFlightConnection()
            jobRef.getAndSet(null)?.cancel()
            wakeupChannel.close()
        }
    }

    private val generationSeq = AtomicLong(0L)
    private val activeByServer = ConcurrentHashMap<String, ActiveSupervision>()

    fun currentGeneration(serverId: String): Long = activeByServer[serverId]?.generation ?: 0L

    fun isSupervising(serverId: String): Boolean = activeByServer[serverId] != null

    fun isPausedForBackground(serverId: String): Boolean =
        activeByServer[serverId]?.backgroundPausedFlag?.get() == true

    fun updateActiveJobs(serverId: String, activeJobs: Int) {
        val safeJobs = activeJobs.coerceAtLeast(0)
        val session = activeByServer[serverId] ?: return
        session.activeJobs.set(safeJobs)
        session.activeJobsFlow.value = safeJobs
        if (!isForegroundFlow.value && safeJobs == 0) {
            session.cancelInFlightConnection()
        }
    }

    /**
     * Immediately resets backoff and wakes the specified server (or all supervised servers when
     * [serverId] is null) to reconnect without waiting for the current backoff timer.
     */
    fun triggerNetworkWakeup(serverId: String? = null) {
        if (serverId != null) {
            activeByServer[serverId]?.let { session ->
                session.networkRecycleFlag.set(true)
                session.wakeupChannel.trySend(Unit)
            }
            return
        }
        val it = activeByServer.values.iterator()
        while (it.hasNext()) {
            val session = it.next()
            session.networkRecycleFlag.set(true)
            session.wakeupChannel.trySend(Unit)
        }
    }

    fun start(
        serverId: String,
        routeProvider: () -> McpEndpointRouteConfig?,
        authProvider: suspend (forceRefresh: Boolean) -> String?,
        customHeadersProvider: () -> Map<String, String> = { emptyMap() },
        tlsFingerprintProvider: (endpointUrl: String) -> String? = { null },
        initialActiveJobs: Int = 0,
        callbacks: PcControlSupervisorCallbacks = PcControlSupervisorCallbacks(),
    ): Long {
        val gen = generationSeq.incrementAndGet()
        val safeInitialJobs = initialActiveJobs.coerceAtLeast(0)
        val session = ActiveSupervision(
            generation = gen,
            activeJobs = AtomicInteger(safeInitialJobs),
            activeJobsFlow = MutableStateFlow(safeInitialJobs),
        )
        activeByServer.put(serverId, session)?.cancelNow()

        val job = scope.launch(Dispatchers.IO) {
            runSupervisionLoop(
                serverId = serverId,
                session = session,
                routeProvider = routeProvider,
                authProvider = authProvider,
                customHeadersProvider = customHeadersProvider,
                tlsFingerprintProvider = tlsFingerprintProvider,
                callbacks = callbacks,
            )
        }
        session.jobRef.set(job)
        // Guard against a stop()/restart() racing between activeByServer.put and jobRef.set
        if (activeByServer[serverId] !== session) {
            session.cancelNow()
        }
        return gen
    }

    fun stop(serverId: String) {
        activeByServer.remove(serverId)?.cancelNow()
    }

    fun stopAll() {
        val it = activeByServer.keys.iterator()
        while (it.hasNext()) {
            val k = it.next()
            activeByServer.remove(k)?.cancelNow()
        }
    }

    private fun isCurrentGeneration(serverId: String, session: ActiveSupervision): Boolean =
        activeByServer[serverId] === session

    private suspend fun runSupervisionLoop(
        serverId: String,
        session: ActiveSupervision,
        routeProvider: () -> McpEndpointRouteConfig?,
        authProvider: suspend (forceRefresh: Boolean) -> String?,
        customHeadersProvider: () -> Map<String, String>,
        tlsFingerprintProvider: (endpointUrl: String) -> String?,
        callbacks: PcControlSupervisorCallbacks,
    ) {
        val backoffAttempt = AtomicInteger(0)
        val initialStatus = initialNetworkStatus ?: (networkStatusFlow as? StateFlow<NetworkStatus>)?.value
        val initialOffline = initialStatus == NetworkStatus.OFFLINE
        val isOffline = AtomicBoolean(initialOffline)
        val offlineStateFlow = MutableStateFlow(initialOffline)
        val lastNetStatus = AtomicReference<NetworkStatus?>(initialStatus)
        var everNotifiedConnectedOrAttempt = false

        supervisorScope {
            val lifecycleWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                var prevFg: Boolean? = null
                isForegroundFlow.collect { fg ->
                    val wasFg = prevFg
                    prevFg = fg
                    if (!isCurrentGeneration(serverId, session)) return@collect
                    if (!fg && session.activeJobs.get() <= 0) {
                        session.cancelInFlightConnection()
                    } else if (wasFg == false && fg) {
                        backoffAttempt.set(0)
                        session.wakeupChannel.trySend(Unit)
                    }
                }
            }

            val networkWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                networkStatusFlow.collect { status ->
                    if (!isCurrentGeneration(serverId, session)) return@collect
                    val prev = lastNetStatus.getAndSet(status)
                    val nowOffline = status == NetworkStatus.OFFLINE
                    isOffline.set(nowOffline)
                    offlineStateFlow.value = nowOffline
                    if (nowOffline) {
                        // Offline local Wi-Fi routers, air-gapped studio LANs, and phone-to-PC local
                        // hotspots report NetworkStatus.OFFLINE (!NET_CAPABILITY_VALIDATED) even while
                        // local LAN / loopback endpoints remain reachable. Only kill & park routes with
                        // NO local LAN, loopback, or mDNS endpoint.
                        val currentRoute = runCatching { routeProvider() }.getOrNull()
                        val hasLocalPath = routeHasLocalLanOrLoopback(currentRoute)
                        val activeUrl = session.activeEndpoint.get()
                        if (!hasLocalPath) {
                            session.cancelInFlightConnection()
                            session.wakeupChannel.trySend(Unit)
                        } else if (activeUrl.isNotBlank() && !isLocalLanOrLoopbackUrl(activeUrl)) {
                            // Active socket was on Tailscale/WAN while a local LAN path exists:
                            // recycle immediately so Happy-Eyeballs fails over to local LAN.
                            backoffAttempt.set(0)
                            session.networkRecycleFlag.set(true)
                            session.cancelInFlightConnection()
                            session.wakeupChannel.trySend(Unit)
                        } else if (prev != null && prev != status) {
                            // Keep healthy local LAN/loopback stream alive; if sleeping in backoff,
                            // wake immediately to probe local LAN on the new offline Wi-Fi network.
                            backoffAttempt.set(0)
                            session.wakeupChannel.trySend(Unit)
                        }
                    } else if (prev != null && prev != status) {
                        backoffAttempt.set(0)
                        session.networkRecycleFlag.set(true)
                        if ((prev == NetworkStatus.WIFI_UNMETERED || prev == NetworkStatus.WIFI_METERED) &&
                            status == NetworkStatus.CELLULAR_OR_METERED
                        ) {
                            val activeUrl = session.activeEndpoint.get()
                            if (McpEndpointRoamer.isPrivateLanOnlyHost(activeUrl)) {
                                session.cancelInFlightConnection()
                            }
                        }
                        session.wakeupChannel.trySend(Unit)
                    }
                }
            }

            try {
                while (currentCoroutineContext().isActive && isCurrentGeneration(serverId, session)) {
                    // 1. Background pause gate: ZERO sockets, ZERO timers, ZERO idle battery wakeups!
                    if (!isForegroundFlow.value && session.activeJobs.get() <= 0) {
                        session.backgroundPausedFlag.set(true)
                        if (everNotifiedConnectedOrAttempt && isCurrentGeneration(serverId, session)) {
                            callbacks.onDisconnected(null, true, true)
                        }
                        combine(isForegroundFlow, session.activeJobsFlow) { fg, jobs -> fg || jobs > 0 }
                            .first { it }
                        session.backgroundPausedFlag.set(false)
                        if (!currentCoroutineContext().isActive || !isCurrentGeneration(serverId, session)) break
                        backoffAttempt.set(0)
                        continue
                    }
                    session.backgroundPausedFlag.set(false)

                    // 2. Read fresh route config (stops cleanly if server was removed or disabled)
                    val route = routeProvider()
                    if (route == null || route.primaryEndpointUrl.isBlank()) {
                        activeByServer.remove(serverId, session)
                        break
                    }

                    // 3. Offline pause gate: wait passively ONLY for public / Tailscale-only routes
                    // with no local LAN, loopback, or mDNS path.
                    val hasLocalPath = routeHasLocalLanOrLoopback(route)
                    if (isOffline.get() && !hasLocalPath) {
                        if (everNotifiedConnectedOrAttempt && isCurrentGeneration(serverId, session)) {
                            callbacks.onDisconnected("Offline — waiting for network", true, false)
                        }
                        offlineStateFlow.first { !it }
                        if (!currentCoroutineContext().isActive || !isCurrentGeneration(serverId, session)) break
                        backoffAttempt.set(0)
                        continue
                    }

                    // Drain any prior wakeup before starting a fresh connect attempt
                    session.wakeupChannel.tryReceive()
                    session.networkRecycleFlag.set(false)
                    everNotifiedConnectedOrAttempt = true

                    val customHeaders = runCatching { customHeadersProvider() }.getOrDefault(emptyMap())
                    val opened = try {
                        val connectDeferred = async {
                            openSupervisedStream(
                                serverId = serverId,
                                session = session,
                                route = route,
                                authProvider = authProvider,
                                customHeaders = customHeaders,
                                tlsFingerprintProvider = tlsFingerprintProvider,
                                callbacks = callbacks,
                            )
                        }
                        session.activeConnectJob.set(connectDeferred)
                        if ((!isForegroundFlow.value && session.activeJobs.get() <= 0) ||
                            (isOffline.get() && !hasLocalPath)
                        ) {
                            connectDeferred.cancel()
                        }
                        try {
                            connectDeferred.await()
                        } finally {
                            session.activeConnectJob.compareAndSet(connectDeferred, null)
                        }
                    } catch (ce: CancellationException) {
                        if (!currentCoroutineContext().isActive || !isCurrentGeneration(serverId, session)) throw ce
                        continue
                    } catch (authErr: PcControlAuthRejectedException) {
                        if (isCurrentGeneration(serverId, session)) {
                            callbacks.onDisconnected(authErr.message ?: "Re-pair required", false, false)
                        }
                        activeByServer.remove(serverId, session)
                        break
                    } catch (t: Throwable) {
                        val tofu = McpEndpointRoamer.findCause<McpTofuTlsMismatchException>(t)
                        if (tofu != null) {
                            if (isCurrentGeneration(serverId, session)) {
                                callbacks.onDisconnected(tofu.verification.messageEn, false, false)
                            }
                            activeByServer.remove(serverId, session)
                            break
                        }
                        val authCause = McpEndpointRoamer.findCause<PcControlAuthRejectedException>(t)
                        if (authCause != null) {
                            if (isCurrentGeneration(serverId, session)) {
                                callbacks.onDisconnected(authCause.message ?: "Re-pair required", false, false)
                            }
                            activeByServer.remove(serverId, session)
                            break
                        }
                        if (!isCurrentGeneration(serverId, session)) break
                        if (!isForegroundFlow.value && session.activeJobs.get() <= 0) continue
                        val errMsg = t.message ?: t.javaClass.simpleName
                        callbacks.onDisconnected(errMsg, true, false)
                        sleepBackoffOrWake(session, backoffAttempt)
                        continue
                    }

                    // 4. Stream is live: attach call, start keepalive watchdog, and pump events
                    session.activeCall.set(opened.call)
                    session.activeEndpoint.set(opened.endpointUrl)
                    if (!isCurrentGeneration(serverId, session) ||
                        (!isForegroundFlow.value && session.activeJobs.get() <= 0) ||
                        (isOffline.get() && !hasLocalPath)
                    ) {
                        session.activeCall.compareAndSet(opened.call, null)
                        session.activeEndpoint.compareAndSet(opened.endpointUrl, "")
                        opened.closeQuietly()
                        continue
                    }

                    val connectedAtMs = clockMs()
                    val lastActivityMs = AtomicLong(connectedAtMs)
                    val receivedEvent = AtomicBoolean(false)
                    val watchdogTripped = AtomicBoolean(false)
                    val safeWatchdogMs = keepaliveWatchdogMs.coerceAtLeast(100L)

                    callbacks.onConnected(opened.endpointUrl)

                    val watchdogJob = launch {
                        val pollMs = (safeWatchdogMs / 4L).coerceIn(25L, 5_000L)
                        while (isActive && !opened.call.isCanceled()) {
                            val elapsed = clockMs() - lastActivityMs.get()
                            val remaining = safeWatchdogMs - elapsed
                            if (remaining <= 0L) {
                                watchdogTripped.set(true)
                                runCatching { opened.call.cancel() }
                                break
                            }
                            delay(minOf(remaining, pollMs))
                        }
                    }

                    if (!currentCoroutineContext().isActive) {
                        watchdogJob.cancel()
                        session.activeCall.compareAndSet(opened.call, null)
                        session.activeEndpoint.compareAndSet(opened.endpointUrl, "")
                        opened.closeQuietly()
                        throw CancellationException("PC control SSE supervisor cancelled")
                    }
                    val readCancelWatcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            runCatching { opened.call.cancel() }
                        }
                    }
                    var streamError: String? = null
                    try {
                        val body = opened.response.body
                        if (body != null) {
                            client.readEventsFromSource(
                                call = opened.call,
                                source = body.source(),
                                onLineActivity = { lastActivityMs.set(clockMs()) },
                                onEvent = { ev ->
                                    if (!isCurrentGeneration(serverId, session)) {
                                        runCatching { opened.call.cancel() }
                                        return@readEventsFromSource
                                    }
                                    receivedEvent.set(true)
                                    val nextJobs = when {
                                        ev.activeJobs != null -> ev.activeJobs.coerceAtLeast(0)
                                        ev.type == "cancelled_all" -> 0
                                        else -> null
                                    }
                                    if (nextJobs != null) {
                                        session.activeJobs.set(nextJobs)
                                        session.activeJobsFlow.value = nextJobs
                                    }
                                    callbacks.onEvent(ev, opened.endpointUrl)
                                    if (!isForegroundFlow.value && session.activeJobs.get() <= 0) {
                                        runCatching { opened.call.cancel() }
                                    }
                                },
                                shouldStop = {
                                    !isCurrentGeneration(serverId, session) ||
                                        (!isForegroundFlow.value && session.activeJobs.get() <= 0) ||
                                        (isOffline.get() && !isLocalLanOrLoopbackUrl(opened.endpointUrl))
                                },
                            )
                        }
                    } catch (ce: CancellationException) {
                        if (!currentCoroutineContext().isActive || !isCurrentGeneration(serverId, session)) throw ce
                    } catch (t: Throwable) {
                        if (t is SocketTimeoutException || t is InterruptedIOException) {
                            watchdogTripped.set(true)
                        }
                        if (!opened.call.isCanceled() || watchdogTripped.get()) {
                            streamError = t.message ?: t.javaClass.simpleName
                        }
                    } finally {
                        readCancelWatcher.cancel()
                        watchdogJob.cancel()
                        session.activeCall.compareAndSet(opened.call, null)
                        session.activeEndpoint.compareAndSet(opened.endpointUrl, "")
                        opened.closeQuietly()
                    }

                    if (!currentCoroutineContext().isActive || !isCurrentGeneration(serverId, session)) break

                    // If we stopped cleanly for background pause or offline, loop straight to the gate (0 backoff!)
                    if (!isForegroundFlow.value && session.activeJobs.get() <= 0) continue
                    if (isOffline.get() && !hasLocalPath) continue

                    val sessionDurationMs = (clockMs() - connectedAtMs).coerceAtLeast(0L)
                    if (sessionDurationMs >= stableConnectionResetMs || (receivedEvent.get() && !watchdogTripped.get() && sessionDurationMs >= 500L)) {
                        backoffAttempt.set(0)
                    }

                    val recycledForNetwork = session.networkRecycleFlag.getAndSet(false)
                    val disconnectReason = when {
                        watchdogTripped.get() -> "Keepalive watchdog timed out after ${safeWatchdogMs}ms"
                        recycledForNetwork -> null
                        else -> streamError
                    }
                    callbacks.onDisconnected(disconnectReason, true, false)

                    if (recycledForNetwork) {
                        backoffAttempt.set(0)
                        continue
                    }
                    sleepBackoffOrWake(session, backoffAttempt)
                }
            } finally {
                lifecycleWatcher.cancel()
                networkWatcher.cancel()
                session.activeCall.getAndSet(null)?.cancel()
                session.backgroundPausedFlag.set(false)
                activeByServer.remove(serverId, session)
            }
        }
    }

    private suspend fun openSupervisedStream(
        serverId: String,
        session: ActiveSupervision,
        route: McpEndpointRouteConfig,
        authProvider: suspend (forceRefresh: Boolean) -> String?,
        customHeaders: Map<String, String>,
        tlsFingerprintProvider: (endpointUrl: String) -> String?,
        callbacks: PcControlSupervisorCallbacks,
    ): McpPcControlClient.OpenedSseStream {
        val roamer = endpointRoamer
        val hasMultiPath = route.fallbackEndpointUrls.isNotEmpty() || route.discoveredServiceName.isNotBlank()
        if (roamer != null && hasMultiPath) {
            val result = roamer.executeWithHappyEyeballs(
                route = route,
                onEndpointPromoted = { winnerUrl, usedFallback, refreshedViaMdns ->
                    if (isCurrentGeneration(serverId, session)) {
                        callbacks.onEndpointPromoted(winnerUrl, usedFallback, refreshedViaMdns)
                    }
                },
                onDiscardLoser = { loser -> loser.closeQuietly() },
            ) { candidateUrl ->
                client.openEventsStreamWithAuthRetry(
                    mcpEndpointUrl = candidateUrl,
                    authProvider = authProvider,
                    customHeaders = customHeaders,
                    tlsFingerprintSha256 = tlsFingerprintProvider(candidateUrl),
                    readTimeoutMs = keepaliveWatchdogMs,
                )
            }
            return result.value
        }
        return client.openEventsStreamWithAuthRetry(
            mcpEndpointUrl = route.primaryEndpointUrl,
            authProvider = authProvider,
            customHeaders = customHeaders,
            tlsFingerprintSha256 = tlsFingerprintProvider(route.primaryEndpointUrl),
            readTimeoutMs = keepaliveWatchdogMs,
        )
    }

    private suspend fun sleepBackoffOrWake(
        session: ActiveSupervision,
        backoffAttempt: AtomicInteger,
    ) {
        val attempt = backoffAttempt.getAndIncrement()
        val delayMs = PcControlBackoffPolicy.computeDelayMs(
            attempt = attempt,
            baseDelayMs = backoffBaseDelayMs,
            maxDelayMs = backoffMaxDelayMs,
            jitterFraction = jitterProvider(),
        )
        supervisorScope {
            val timerJob = launch { delay(delayMs) }
            val bgWatcher = launch {
                combine(isForegroundFlow, session.activeJobsFlow) { fg, jobs -> !fg && jobs <= 0 }
                    .first { it }
            }
            val wokenByNetwork = select<Boolean> {
                session.wakeupChannel.onReceiveCatching { it.isSuccess }
                timerJob.onJoin { false }
                bgWatcher.onJoin { false }
            }
            timerJob.cancel()
            bgWatcher.cancel()
            if (wokenByNetwork) {
                backoffAttempt.set(0)
            }
        }
    }

    companion object {
        const val DEFAULT_STABLE_CONNECTION_RESET_MS: Long = 10_000L

        /**
         * Returns true when [endpointUrl] targets a local LAN (RFC1918 / `*.local` / non-Tailscale ULA)
         * or loopback host reachable even on offline Wi-Fi routers without validated upstream WAN.
         */
        fun isLocalLanOrLoopbackUrl(endpointUrl: String): Boolean {
            val clean = endpointUrl.trim()
            if (clean.isEmpty()) return false
            if (McpEndpointRoamer.isPrivateLanOnlyHost(clean)) return true
            val host = clean.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)?.removeSurrounding("[", "]")
                ?: return false
            return McpNetworkSecurityGuard.isLoopbackHostname(host)
        }

        /**
         * Returns true when [route] contains any local LAN, loopback, or mDNS-discoverable endpoint
         * that can still connect when Android reports [NetworkStatus.OFFLINE] (`!NET_CAPABILITY_VALIDATED`).
         */
        fun routeHasLocalLanOrLoopback(route: McpEndpointRouteConfig?): Boolean {
            if (route == null) return false
            if (isLocalLanOrLoopbackUrl(route.primaryEndpointUrl)) return true
            if (route.lastReachableEndpointUrl.isNotBlank() && isLocalLanOrLoopbackUrl(route.lastReachableEndpointUrl)) {
                return true
            }
            if (route.fallbackEndpointUrls.any { isLocalLanOrLoopbackUrl(it) }) return true
            if (route.discoveredServiceName.isNotBlank()) return true
            return false
        }
    }
}
