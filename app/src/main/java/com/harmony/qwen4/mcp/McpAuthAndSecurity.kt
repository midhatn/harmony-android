// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.mcp

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.runtime.Immutable
import com.harmony.qwen4.data.SecureKeyVault
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.URI
import javax.security.auth.x500.X500Principal
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class McpAuthMode(val wire: String) {
    NONE("none"),
    BEARER("bearer"),
    OAUTH_PKCE_PIN("oauth_pkce_pin"),
    CUSTOM_HEADERS("custom_headers");

    companion object {
        fun fromWire(raw: String?): McpAuthMode =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: NONE
    }
}

enum class McpPolicyProfile(val wire: String) {
    READONLY("readonly"),
    BALANCED("balanced"),
    FULL("full");

    companion object {
        fun fromWire(raw: String?): McpPolicyProfile =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: BALANCED
    }
}

enum class McpRiskTier(val wire: String) {
    READ_ONLY("read_only"),
    STANDARD_WRITE("standard_write"),
    DESTRUCTIVE("destructive"),
}

enum class McpFirewallAction(val wire: String) {
    AUTO_ALLOW("auto_allow"),
    REQUIRE_CONFIRMATION("require_confirmation"),
    HARD_BLOCK("hard_block"),
}

enum class McpApprovalChoice(val wire: String) {
    ALLOW_ONCE("allow_once"),
    ALWAYS_ALLOW("always_allow"),
    REAPPROVE_SCHEMA_ONCE("reapprove_schema_once"),
    DENY("deny"),
}

data class McpPolicyDecision(
    val action: McpFirewallAction,
    val riskTier: McpRiskTier,
    val reason: String,
)

/**
 * Abstract secret storage for MCP Bearer tokens and OAuth 2.1 PKCE credentials.
 * Production uses Harmony's hardware-backed `SecureKeyVault` (`AndroidKeyStore` AES-256-GCM);
 * unit tests inject [InMemoryMcpSecretStorage].
 */
interface McpSecretStorage {
    fun putSecret(key: String, value: String): Boolean
    fun getSecret(key: String): String
    fun clearSecret(key: String)
}

class KeyVaultMcpSecretStorage(private val vault: SecureKeyVault) : McpSecretStorage {
    override fun putSecret(key: String, value: String): Boolean = vault.putSecret(KEY_PREFIX + key, value)
    override fun getSecret(key: String): String = vault.getSecret(KEY_PREFIX + key)
    override fun clearSecret(key: String) = vault.clearSecret(KEY_PREFIX + key)

    companion object {
        private const val KEY_PREFIX = "mcp_sec_"
    }
}

class InMemoryMcpSecretStorage : McpSecretStorage {
    private val map = ConcurrentHashMap<String, String>()
    override fun putSecret(key: String, value: String): Boolean {
        val clean = value.trim()
        if (clean.isEmpty()) map.remove(key) else map[key] = clean
        return true
    }

    override fun getSecret(key: String): String = map[key].orEmpty()
    override fun clearSecret(key: String) {
        map.remove(key)
    }
}

data class McpPkcePair(
    val codeVerifier: String,
    val codeChallenge: String,
    val challengeMethod: String = "S256",
)

data class McpProtectedResourceMetadata(
    val resource: String,
    val authorizationServers: List<String>,
    val scopesSupported: List<String>,
)

data class McpAuthServerMetadata(
    val issuer: String,
    val authorizationEndpoint: String,
    val tokenEndpoint: String,
    val registrationEndpoint: String,
    val pairingEndpoint: String,
    val codeChallengeMethodsSupported: List<String>,
    val clientIdMetadataDocumentSupported: Boolean = false,
)

data class McpOAuthTokenBundle(
    val accessToken: String,
    val refreshToken: String = "",
    val tokenType: String = "Bearer",
    val expiresAtMs: Long = 0L,
    val clientId: String = "",
    val tokenEndpoint: String = "",
    val scope: String = "",
) {
    fun isExpiredOrExpiringSoon(nowMs: Long = System.currentTimeMillis(), skewMs: Long = 30_000L): Boolean {
        if (expiresAtMs <= 0L) return false
        return nowMs + skewMs >= expiresAtMs
    }

    fun toJsonString(): String = JSONObject().apply {
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("token_type", tokenType)
        put("expires_at_ms", expiresAtMs)
        put("client_id", clientId)
        put("token_endpoint", tokenEndpoint)
        put("scope", scope)
    }.toString()

    companion object {
        fun fromJsonString(raw: String): McpOAuthTokenBundle? = runCatching {
            if (raw.isBlank()) return@runCatching null
            val obj = JSONObject(raw)
            val access = obj.optString("access_token", "").trim()
            if (access.isEmpty()) return@runCatching null
            McpOAuthTokenBundle(
                accessToken = access,
                refreshToken = obj.optString("refresh_token", "").trim(),
                tokenType = obj.optString("token_type", "Bearer").ifBlank { "Bearer" },
                expiresAtMs = obj.optLong("expires_at_ms", 0L),
                clientId = obj.optString("client_id", "").trim(),
                tokenEndpoint = obj.optString("token_endpoint", "").trim(),
                scope = obj.optString("scope", "").trim(),
            )
        }.getOrNull()
    }
}

/**
 * `gemini-pc-mcp`-compatible OAuth 2.1 PKCE (S256) + 6-digit Pairing PIN discovery,
 * RFC 7591 dynamic client registration, token exchange, and automatic refresh client.
 */
enum class McpNetworkTier(val wire: String) {
    /** Public internet endpoints: hard-blocks cleartext HTTP AND private/loopback DNS targets. */
    PUBLIC_HTTPS("public_https"),

    /** Private LAN / Tailscale / loopback MCP endpoints: allows cleartext strictly to RFC1918, Tailscale CGNAT, .local, .ts.net, and loopback; hard-blocks cleartext to ANY public IP. */
    PRIVATE_LAN_OR_TAILSCALE("private_lan_or_tailscale"),

    /** Strict loopback-only sockets (`127.0.0.1`, `::1`, `localhost`). */
    EXPLICIT_LOOPBACK("explicit_loopback"),
}

/**
 * Mandatory 3-tier DNS + OkHttp Interceptor guard enforcing safe cleartext boundaries and
 * anti-SSRF / anti-redirect protections alongside `<base-config cleartextTrafficPermitted="false" />`
 * (loopback-only cleartext in `network_security_config.xml`).
 */
object McpNetworkSecurityGuard {

    /**
     * Unconditionally blocked addresses across ALL schemes (`http`, `https`, `ws`, `wss`) and
     * ALL [McpNetworkTier]s: link-local / cloud metadata (`169.254.0.0/16`, `fe80::/10`,
     * `::ffff:169.254.0.0/112`), unspecified (`0.0.0.0/8`, `::`, `::ffff:0.0.0.0/104`),
     * multicast (`224.0.0.0/4`, `ff00::/8`), and IPv6 transition/embedded-IPv4 bypass ranges
     * (NAT64 `64:ff9b::/96` & `64:ff9b:1::/48`, 6to4 `2002::/16`, Teredo `2001:0::/32`,
     * IPv4-translated `::ffff:0:0:0/96`, and IPv4-compatible `::/96` except loopback `::1`).
     */
    fun isAlwaysBlockedMetadataOrInvalidAddress(addr: InetAddress): Boolean {
        if (addr.isLinkLocalAddress || addr.isAnyLocalAddress || addr.isMulticastAddress) return true
        if (addr is Inet4Address) {
            val b = addr.address
            val o0 = b[0].toInt() and 0xFF
            val o1 = b[1].toInt() and 0xFF
            return o0 == 0 || (o0 == 169 && o1 == 254) || o0 >= 224
        }
        if (addr is Inet6Address) {
            val b = addr.address
            if (b.size != 16) return true
            val b0 = b[0].toInt() and 0xFF
            val b1 = b[1].toInt() and 0xFF
            val b2 = b[2].toInt() and 0xFF
            val b3 = b[3].toInt() and 0xFF
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 link-local
            if (b0 == 0xFF) return true // ff00::/8 multicast
            // NAT64 well-known 64:ff9b::/96 and local-use 64:ff9b:1::/48
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) return true
            // 6to4 2002::/16
            if (b0 == 0x20 && b1 == 0x02) return true
            // Teredo 2001:0000::/32
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true
            // IPv4-mapped ::ffff:0:0/96 -> re-validate embedded IPv4 bytes
            if ((0 until 10).all { b[it] == 0.toByte() } &&
                b[10] == 0xFF.toByte() &&
                b[11] == 0xFF.toByte()
            ) {
                val o0 = b[12].toInt() and 0xFF
                val o1 = b[13].toInt() and 0xFF
                return o0 == 0 || (o0 == 169 && o1 == 254) || o0 >= 224
            }
            // IPv4-translated ::ffff:0:0:0/96
            if ((0 until 8).all { b[it] == 0.toByte() } &&
                b[8] == 0xFF.toByte() &&
                b[9] == 0xFF.toByte() &&
                b[10] == 0.toByte() &&
                b[11] == 0.toByte()
            ) {
                return true
            }
            // IPv4-compatible ::/96 (permit only ::1 loopback; block ::0 and all ::a.b.c.d)
            if ((0 until 12).all { b[it] == 0.toByte() }) {
                val isLoopbackV6 = b[12] == 0.toByte() && b[13] == 0.toByte() && b[14] == 0.toByte() && b[15] == 1.toByte()
                if (!isLoopbackV6) return true
            }
        }
        return false
    }

    /**
     * Synchronous pre-DNS check for literal link-local/cloud-metadata/unspecified/multicast IPs,
     * obfuscated octal/hex/decimal numeric IP literals, and well-known cloud metadata hostnames.
     */
    fun isAlwaysBlockedMetadataOrInvalidHost(host: String): Boolean {
        val h = host.trim().lowercase(Locale.ROOT).trimEnd('.').removeSurrounding("[", "]")
        if (h.isEmpty()) return true
        if (
            h == "metadata.google.internal" ||
            h == "metadata.goog" ||
            h.endsWith(".metadata.google.internal") ||
            h == "0.0.0.0" ||
            h == "::" ||
            h.startsWith("169.254.") ||
            h.startsWith("0.") ||
            h.startsWith("fe80:")
        ) {
            return true
        }
        // Check obfuscated numeric/octal/hex IPv4 forms BEFORE isLiteralIpv4 so leading-zero
        // dotted quads like "012.0.0.1" or "0177.0.0.1" are never silently accepted as decimal!
        val parts = h.split('.')
        val isAllNumericLabels = parts.isNotEmpty() && parts.all { lbl ->
            lbl.isNotEmpty() && (
                lbl.all { it in '0'..'9' } ||
                    (lbl.startsWith("0x") && lbl.length > 2 && lbl.substring(2).all { it in '0'..'9' || it in 'a'..'f' })
                )
        }
        if (isAllNumericLabels) {
            if (parts.size != 4) return true
            if (parts.any { it.startsWith("0x") || (it.length > 1 && it.startsWith("0")) }) return true
            val octets = parts.map { it.toIntOrNull() ?: return true }
            if (octets.any { it !in 0..255 }) return true
            val a = octets[0]
            val b = octets[1]
            if (a == 0 || (a == 169 && b == 254) || a >= 224) return true
        }
        val isLiteralIpv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(h)
        val isLiteralIpv6 = h.contains(':') && Regex("^[0-9a-f:.]+$").matches(h)
        if (isLiteralIpv4 || isLiteralIpv6) {
            val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return true
            return isAlwaysBlockedMetadataOrInvalidAddress(addr)
        }
        return false
    }

    fun isLoopbackAddress(addr: InetAddress): Boolean = addr.isLoopbackAddress

    fun isPrivateLanOrTailscaleAddress(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress) return true
        if (addr is Inet4Address) {
            return isPrivateLanOrTailscaleIpv4Bytes(addr.address, 0)
        }
        if (addr is Inet6Address) {
            val b = addr.address
            // IPv4-mapped IPv6 ::ffff:a.b.c.d
            if (b.size == 16 &&
                (0 until 10).all { b[it] == 0.toByte() } &&
                b[10] == 0xFF.toByte() &&
                b[11] == 0xFF.toByte()
            ) {
                return isPrivateLanOrTailscaleIpv4Bytes(b, 12)
            }
            val first = b[0].toInt() and 0xFF
            // IPv6 ULA fc00::/7 (includes Tailscale fd7a:115c:a1e0::/48)
            return (first and 0xFE) == 0xFC
        }
        return false
    }

    internal var tailscaleVpnDetectorForTest: (() -> Boolean)? = null

    /**
     * Checks whether a local VPN tunnel interface (`tun*`/`utun*`/`tailscale*`) currently carries
     * a Tailscale CGNAT (`100.64.0.0/10`) or Tailscale ULA (`fd7a:115c:a1e0::/48`) address so
     * carrier/ISP CGNAT networks are NEVER misclassified as trusted Tailscale peers (#199 P0).
     */
    fun isTailscaleVpnInterfaceActive(): Boolean {
        tailscaleVpnDetectorForTest?.let { return it() }
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching false
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val n = iface.name.lowercase(Locale.ROOT)
                if (!(n.startsWith("tun") || n.startsWith("utun") || n.contains("tailscale"))) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    val raw = addr.address
                    if (raw.size == 4 && (raw[0].toInt() and 0xFF) == 100 && (raw[1].toInt() and 0xC0) == 64) {
                        return@runCatching true
                    }
                    if (raw.size == 16 &&
                        (raw[0].toInt() and 0xFF) == 0xFD &&
                        (raw[1].toInt() and 0xFF) == 0x7A &&
                        (raw[2].toInt() and 0xFF) == 0x11 &&
                        (raw[3].toInt() and 0xFF) == 0x5C
                    ) {
                        return@runCatching true
                    }
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun isCgnat10064Ipv4Bytes(b: ByteArray, offset: Int): Boolean {
        val o0 = b[offset].toInt() and 0xFF
        val o1 = b[offset + 1].toInt() and 0xFF
        return o0 == 100 && o1 in 64..127
    }

    private fun isPrivateRfc1918OrLoopbackIpv4Bytes(b: ByteArray, offset: Int): Boolean {
        val o0 = b[offset].toInt() and 0xFF
        val o1 = b[offset + 1].toInt() and 0xFF
        return o0 == 127 ||
            o0 == 10 ||
            (o0 == 172 && o1 in 16..31) ||
            (o0 == 192 && o1 == 168)
    }

    private fun isPrivateLanOrTailscaleIpv4Bytes(b: ByteArray, offset: Int): Boolean =
        isPrivateRfc1918OrLoopbackIpv4Bytes(b, offset) || isCgnat10064Ipv4Bytes(b, offset)

    fun isNonPublicAddress(addr: InetAddress): Boolean {
        if (isAlwaysBlockedMetadataOrInvalidAddress(addr) || isPrivateLanOrTailscaleAddress(addr)) return true
        if (addr is Inet6Address) {
            val raw = addr.address
            if (raw.size == 16) {
                val b0 = raw[0].toInt() and 0xFF
                val b1 = raw[1].toInt() and 0xFF
                val b2 = raw[2].toInt() and 0xFF
                val b3 = raw[3].toInt() and 0xFF
                // Discard-only 100::/64
                if (b0 == 0x01 && b1 == 0x00 && (2..7).all { raw[it].toInt() == 0 }) return true
                // Documentation 2001:db8::/32
                if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return true
                // Benchmarking 2001:2::/48
                if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 &&
                    raw[4].toInt() == 0 && raw[5].toInt() == 0
                ) return true
            }
        }
        return false
    }

    /**
     * Canonical hostname normalizer stripping surrounding brackets and ANY trailing DNS root dots
     * (CVE-2026-129482 / trailing-`.` hostname guard so `localhost.`, `127.0.0.1.`, `foo.ts.net.`,
     * or `foo.local.` NEVER bypass host/origin/SSRF/redirect checks).
     */
    fun normalizeHostname(host: String): String {
        val cleaned = host.trim().lowercase(Locale.ROOT).removeSurrounding("[", "]")
        val noTrailingDot = cleaned.trimEnd('.').removeSurrounding("[", "]")
        return noTrailingDot.trim()
    }

    /**
     * Enforces strict same-origin matching (`scheme`, canonicalized host without trailing `.`,
     * and effective port) for MCP client redirect & OAuth callback guards.
     */
    fun isSameOriginUrl(originUrl: String, candidateUrl: String): Boolean {
        val a = originUrl.trim().toHttpUrlOrNull() ?: return false
        val b = candidateUrl.trim().toHttpUrlOrNull() ?: return false
        if (!a.scheme.equals(b.scheme, ignoreCase = true)) return false
        if (a.port != b.port) return false
        val hostA = normalizeHostname(a.host)
        val hostB = normalizeHostname(b.host)
        return hostA.isNotEmpty() && hostA == hostB
    }

    /**
     * Validates an HTTP 3xx `Location` header for MCP client calls: resolves relative targets
     * against [requestUrl], hard-blocks embedded userinfo, rejects trailing-`.` spoofing and
     * cross-origin redirects (`scheme`, canonical host, and port MUST match), and enforces [tier].
     */
    fun validateSameOriginRedirect(
        requestUrl: String,
        locationHeader: String,
        tier: McpNetworkTier,
    ): String {
        val base = requestUrl.trim().toHttpUrlOrNull()
            ?: throw IOException("Invalid base URL for redirect validation")
        val loc = locationHeader.trim()
        if (loc.isEmpty()) {
            throw IOException("Empty HTTP redirect Location header")
        }
        val resolved = base.resolve(loc)
            ?: throw IOException("Malformed HTTP redirect Location '$loc'")
        if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) {
            throw IOException("Blocked redirect containing embedded credentials (userinfo)")
        }
        if (!isSameOriginUrl(base.toString(), resolved.toString())) {
            throw IOException(
                "Blocked cross-origin MCP redirect from ${base.scheme}://${normalizeHostname(base.host)}:${base.port} " +
                    "to ${resolved.scheme}://${normalizeHostname(resolved.host)}:${resolved.port}",
            )
        }
        validateUrlForNetworkTier(resolved.toString(), tier)
        return resolved.toString()
    }

    fun isLoopbackHostname(host: String): Boolean {
        val h = normalizeHostname(host)
        return h == "localhost" || h == "127.0.0.1" || h == "::1"
    }

    fun isPrivateOrTailscaleHostname(host: String): Boolean {
        val h = normalizeHostname(host)
        if (isLoopbackHostname(h) || h.endsWith(".local") || h.endsWith(".ts.net")) return true
        return McpPolicyFirewall.isLoopbackOrPrivateHost(h)
    }

    /**
     * Hosts eligible for local self-signed LAN TOFU pinning (#199 P0):
     * - STRICTLY excludes `*.ts.net` (Tailscale Serve uses Let's Encrypt CA-signed certificates
     *   and MUST always use Android's standard platform CA trust manager + hostname verifier!).
     * - STRICTLY excludes `100.64.0.0/10` (shared with ISP/carrier CGNAT!).
     * - Permits ONLY loopback, RFC1918 LAN IPs, IPv6 ULA (`fc00::/7`), or `.local`/`.lan` names.
     */
    fun isEligibleForSelfSignedLanTofu(host: String): Boolean {
        val h = host.trim().lowercase(Locale.ROOT).trimEnd('.').removeSurrounding("[", "]")
        if (h.isEmpty() || h.endsWith(".ts.net") || h == "ts.net") return false
        if (isAlwaysBlockedMetadataOrInvalidHost(h)) return false
        if (isLoopbackHostname(h)) return true
        if (h.endsWith(".local") || h.endsWith(".lan")) return true
        val isLiteralIpv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(h)
        val isLiteralIpv6 = h.contains(':') && Regex("^[0-9a-f:.]+$").matches(h)
        if (!isLiteralIpv4 && !isLiteralIpv6) return false
        val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false
        if (addr is Inet4Address) {
            return isPrivateRfc1918OrLoopbackIpv4Bytes(addr.address, 0)
        }
        if (addr is Inet6Address) {
            val b = addr.address
            if (b.size != 16) return false
            if (addr.isLoopbackAddress) return true
            if ((0 until 10).all { b[it] == 0.toByte() } && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()) {
                return isPrivateRfc1918OrLoopbackIpv4Bytes(b, 12)
            }
            return ((b[0].toInt() and 0xFF) and 0xFE) == 0xFC // IPv6 ULA fc00::/7
        }
        return false
    }

    /**
     * URL wrapper around [isEligibleForSelfSignedLanTofu] for QR/deep-link & mDNS pairing (#199 P0):
     * parses [rawUrl] cleanly (supporting `https://` / `wss://`) and tests the extracted host so
     * local LAN `https://<rfc1918|ula|loopback|.local|.lan>` endpoints CAN pre-pin their TOFU cert
     * while `*.ts.net`, `100.64.0.0/10`, public hosts, and cleartext `http://` are strictly excluded.
     */
    fun isEligibleForSelfSignedLanTofuUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        val parsed = trimmed
            .replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
            .replaceFirst(Regex("^ws://", RegexOption.IGNORE_CASE), "http://")
            .toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "https") return false
        return isEligibleForSelfSignedLanTofu(parsed.host)
    }

    /**
     * Validates `ts=` and `fallbackEndpointUrls` candidates (#199 P1-1):
     * restricts fallback/roaming URLs strictly to `*.ts.net` HTTPS or private LAN / verified
     * Tailscale endpoints, rejecting arbitrary public `https://` hosts that could exfiltrate
     * Bearer tokens or custom headers during Happy-Eyeballs failover.
     */
    fun isAllowedTailscaleOrLanFallbackUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        if (McpPolicyFirewall.validateEndpointUrl(trimmed) != null) return false
        val parsed = trimmed
            .replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
            .replaceFirst(Regex("^ws://", RegexOption.IGNORE_CASE), "http://")
            .toHttpUrlOrNull() ?: return false
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return false
        val host = parsed.host.trim().lowercase(Locale.ROOT).trimEnd('.').removeSurrounding("[", "]")
        if (host.isEmpty() || isAlwaysBlockedMetadataOrInvalidHost(host)) return false
        if (host.length > ".ts.net".length && host.endsWith(".ts.net")) {
            return parsed.scheme == "https"
        }
        if (isEligibleForSelfSignedLanTofu(host)) {
            return parsed.scheme == "https" || (parsed.scheme == "http" && isLoopbackHostname(host))
        }
        val isLiteralIpv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)
        if (isLiteralIpv4 && parsed.scheme == "https") {
            val addr = runCatching { InetAddress.getByName(host) }.getOrNull()
            if (addr is Inet4Address && isCgnat10064Ipv4Bytes(addr.address, 0) && isTailscaleVpnInterfaceActive()) {
                return true
            }
        }
        return false
    }

    /**
     * Checks whether [host] is a literal IP address (IPv4 or IPv6, zero DNS lookups) whose
     * address falls in loopback, RFC1918, Tailscale CGNAT, link-local, unspecified, or multicast space.
     */
    fun isLiteralNonPublicIp(host: String): Boolean {
        val h = normalizeHostname(host)
        if (h.isEmpty()) return false
        val isLiteralIpv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(h)
        val isLiteralIpv6 = h.contains(':') && Regex("^[0-9a-f:.]+$").matches(h)
        if (!isLiteralIpv4 && !isLiteralIpv6) return false
        val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return true
        return isNonPublicAddress(addr)
    }

    /**
     * Strict browser `Origin` / local-server `Host` private-LAN matcher: permits loopback,
     * literal RFC1918/ULA IP addresses, `*.ts.net`, and `100.64.0.0/10` ONLY when an active
     * Tailscale VPN interface is present (blocking carrier CGNAT Origin/CORS spoofing — #199 P0),
     * while explicitly REJECTING wildcard `*.local` origins.
     */
    fun isPrivateLanOrTailscaleOriginHost(host: String): Boolean {
        val h = normalizeHostname(host)
        if (h.isEmpty()) return false
        if (isLoopbackHostname(h)) return true
        if (h.endsWith(".local") || h == "local") return false
        if (h.length > ".ts.net".length && h.endsWith(".ts.net")) return true
        val isLiteralIpv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(h)
        val isLiteralIpv6 = h.contains(':') && Regex("^[0-9a-f:.]+$").matches(h)
        if (isLiteralIpv4 || isLiteralIpv6) {
            val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false
            if (addr is Inet4Address) {
                if (isPrivateRfc1918OrLoopbackIpv4Bytes(addr.address, 0)) return true
                if (isCgnat10064Ipv4Bytes(addr.address, 0)) return isTailscaleVpnInterfaceActive()
                return false
            }
            if (addr is Inet6Address) {
                val b = addr.address
                if (b.size != 16) return false
                if ((0 until 10).all { b[it] == 0.toByte() } && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()) {
                    if (isPrivateRfc1918OrLoopbackIpv4Bytes(b, 12)) return true
                    if (isCgnat10064Ipv4Bytes(b, 12)) return isTailscaleVpnInterfaceActive()
                    return false
                }
                return ((b[0].toInt() and 0xFF) and 0xFE) == 0xFC
            }
        }
        return false
    }

    /**
     * Validates an HTTP `Origin` header for local MCP server CORS / DNS-rebinding defense.
     * Wildcard `*.local` origins are NEVER trusted (even when [allowPrivateLan] is enabled).
     */
    fun isAllowedOrigin(
        originHeader: String,
        allowPrivateLan: Boolean,
        explicitAllowedOrigins: Set<String> = emptySet(),
    ): Boolean {
        val clean = originHeader.trim()
        if (clean.isEmpty() || clean.equals("null", ignoreCase = true)) return false
        if (explicitAllowedOrigins.any { it.trim().equals(clean, ignoreCase = true) }) return true
        val uri = runCatching { URI(clean) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.let { normalizeHostname(it) }.orEmpty()
        if (host.isEmpty()) return false
        if (isLoopbackHostname(host)) return true
        if (allowPrivateLan && isPrivateLanOrTailscaleOriginHost(host)) return true
        return false
    }

    /**
     * Infers the required [McpNetworkTier] from an MCP server URL so public internet servers
     * are strictly isolated in [McpNetworkTier.PUBLIC_HTTPS] and can never pivot into loopback
     * or private LAN targets via OAuth metadata or redirects.
     * Cloud-metadata / link-local / unspecified / multicast hosts are NEVER promoted into
     * [McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE].
     */
    fun inferNetworkTierForEndpoint(rawUrl: String): McpNetworkTier {
        val parsed = rawUrl.trim().toHttpUrlOrNull() ?: return McpNetworkTier.PUBLIC_HTTPS
        val host = parsed.host
        if (isAlwaysBlockedMetadataOrInvalidHost(host)) {
            return McpNetworkTier.PUBLIC_HTTPS
        }
        return if (isPrivateOrTailscaleHostname(host)) {
            McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE
        } else {
            McpNetworkTier.PUBLIC_HTTPS
        }
    }

    /**
     * Synchronous pre-flight URL validator enforcing [tier] isolation before any HTTP request
     * is issued (unconditionally rejects link-local/cloud-metadata/unspecified/multicast across
     * ALL tiers & schemes, userinfo, cleartext HTTP on `PUBLIC_HTTPS`, and loopback/private/LAN/
     * `.local`/`.ts.net` targets when operating in [McpNetworkTier.PUBLIC_HTTPS]).
     */
    fun validateUrlForNetworkTier(rawUrl: String, tier: McpNetworkTier) {
        val parsed = rawUrl.trim().toHttpUrlOrNull()
            ?: throw IOException("Invalid MCP/OAuth URL: $rawUrl")
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            throw IOException("Rejected URL containing embedded credentials (userinfo): ${parsed.host}")
        }
        val scheme = parsed.scheme.lowercase(Locale.ROOT)
        val host = parsed.host
        if (isAlwaysBlockedMetadataOrInvalidHost(host)) {
            throw IOException("Blocked cloud metadata, link-local, unspecified, or multicast host '$host'")
        }
        when (tier) {
            McpNetworkTier.PUBLIC_HTTPS -> {
                if (scheme != "https") {
                    throw IOException("PUBLIC_HTTPS tier blocked cleartext '$scheme://' endpoint '$rawUrl'")
                }
                if (isPrivateOrTailscaleHostname(host) || isLiteralNonPublicIp(host)) {
                    throw IOException("PUBLIC_HTTPS tier blocked private/loopback/LAN target '$host' ($rawUrl)")
                }
            }
            McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE -> {
                if (scheme == "http" && !isPrivateOrTailscaleHostname(host)) {
                    throw IOException("Cleartext HTTP blocked to public host '$host'; use HTTPS for remote endpoints.")
                }
            }
            McpNetworkTier.EXPLICIT_LOOPBACK -> {
                if (!isLoopbackHostname(host)) {
                    throw IOException("EXPLICIT_LOOPBACK tier blocked non-loopback host '$host'")
                }
            }
        }
    }

    fun validateResolvedAddresses(
        tier: McpNetworkTier,
        scheme: String,
        hostname: String,
        addresses: List<InetAddress>,
    ) {
        if (addresses.isEmpty()) {
            throw IOException("DNS returned no addresses for '$hostname'")
        }
        for (a in addresses) {
            if (isAlwaysBlockedMetadataOrInvalidAddress(a)) {
                throw IOException(
                    "Blocked resolution of '$hostname' to cloud-metadata/link-local/unspecified/multicast IP ${a.hostAddress}",
                )
            }
        }
        val isCleartext = scheme.equals("http", ignoreCase = true)
        when (tier) {
            McpNetworkTier.PUBLIC_HTTPS -> {
                if (isCleartext) {
                    throw IOException("Cleartext HTTP is blocked in PUBLIC_HTTPS tier for '$hostname'")
                }
                for (a in addresses) {
                    if (isNonPublicAddress(a)) {
                        throw IOException("PUBLIC_HTTPS tier blocked resolution of '$hostname' to private/loopback IP ${a.hostAddress}")
                    }
                }
            }
            McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE -> {
                if (isCleartext) {
                    for (a in addresses) {
                        if (!isPrivateLanOrTailscaleAddress(a)) {
                            throw IOException(
                                "Cleartext HTTP blocked to public IP ${a.hostAddress} ('$hostname'); use HTTPS for non-LAN MCP endpoints.",
                            )
                        }
                    }
                }
            }
            McpNetworkTier.EXPLICIT_LOOPBACK -> {
                for (a in addresses) {
                    if (!isLoopbackAddress(a)) {
                        throw IOException("EXPLICIT_LOOPBACK tier blocked non-loopback IP ${a.hostAddress} ('$hostname')")
                    }
                }
            }
        }
    }

    private val sharedBaseOkHttpClient: OkHttpClient by lazy { OkHttpClient() }

    fun buildSecureOkHttpClient(
        tier: McpNetworkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
        connectTimeoutSec: Long = 8L,
        readTimeoutSec: Long = 45L,
        writeTimeoutSec: Long = 15L,
        callTimeoutSec: Long = 60L,
        delegateDns: Dns = Dns.SYSTEM,
        baseClient: OkHttpClient? = null,
    ): OkHttpClient {
        val resolvedDelegateDns = when {
            delegateDns !== Dns.SYSTEM -> if (delegateDns is McpTieredDns) delegateDns.delegate else delegateDns
            baseClient != null -> {
                val existing = baseClient.dns
                if (existing is McpTieredDns) existing.delegate else existing
            }
            else -> Dns.SYSTEM
        }
        val tieredDns = McpTieredDns(tier = tier, delegate = resolvedDelegateDns)
        val builder = (baseClient ?: sharedBaseOkHttpClient).newBuilder()
        builder.interceptors().removeAll { it is McpTransportSecurityInterceptor }
        return builder
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
            .writeTimeout(writeTimeoutSec, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSec.coerceAtLeast(0L), TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(tieredDns)
            .addInterceptor(McpTransportSecurityInterceptor(tier = tier, dns = tieredDns))
            .build()
    }
}

class McpTieredDns(
    private val tier: McpNetworkTier,
    internal val delegate: Dns = Dns.SYSTEM,
) : Dns {
    // Call-thread pinned DNS resolution eliminates double-DNS-lookup TOCTOU rebinding windows:
    // McpTransportSecurityInterceptor validates the resolved IPs once and pins them for the exact
    // OkHttp Socket.connect() call on the same thread.
    private val pinnedByThread = ThreadLocal<MutableMap<String, List<InetAddress>>>()

    internal fun pinValidatedAddresses(hostname: String, addresses: List<InetAddress>) {
        val key = McpNetworkSecurityGuard.normalizeHostname(hostname)
        var map = pinnedByThread.get()
        if (map == null) {
            map = HashMap(2)
            pinnedByThread.set(map)
        }
        map[key] = addresses
    }

    internal fun clearPinnedAddresses(hostname: String) {
        val map = pinnedByThread.get() ?: return
        map.remove(McpNetworkSecurityGuard.normalizeHostname(hostname))
        if (map.isEmpty()) {
            pinnedByThread.remove()
        }
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val key = McpNetworkSecurityGuard.normalizeHostname(hostname)
        pinnedByThread.get()?.get(key)?.let { pinned ->
            if (pinned.isNotEmpty()) return pinned
        }
        val addrs = delegate.lookup(hostname)
        for (a in addrs) {
            if (McpNetworkSecurityGuard.isAlwaysBlockedMetadataOrInvalidAddress(a)) {
                throw IOException("Blocked cloud-metadata/link-local/unspecified/multicast IP ${a.hostAddress} for '$hostname'")
            }
        }
        when (tier) {
            McpNetworkTier.PUBLIC_HTTPS -> {
                for (a in addrs) {
                    if (McpNetworkSecurityGuard.isNonPublicAddress(a)) {
                        throw IOException("PUBLIC_HTTPS DNS blocked private/loopback IP ${a.hostAddress} for '$hostname'")
                    }
                }
            }
            McpNetworkTier.EXPLICIT_LOOPBACK -> {
                for (a in addrs) {
                    if (!McpNetworkSecurityGuard.isLoopbackAddress(a)) {
                        throw IOException("EXPLICIT_LOOPBACK DNS blocked non-loopback IP ${a.hostAddress} for '$hostname'")
                    }
                }
            }
            McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE -> Unit // Scheme-aware enforcement & pinning happens in McpTransportSecurityInterceptor
        }
        return addrs
    }

    fun lookupForScheme(scheme: String, hostname: String): List<InetAddress> {
        val addrs = delegate.lookup(hostname)
        McpNetworkSecurityGuard.validateResolvedAddresses(tier, scheme, hostname, addrs)
        return addrs
    }
}

class McpTransportSecurityInterceptor(
    private val tier: McpNetworkTier,
    private val dns: McpTieredDns,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val url = req.url
        val scheme = url.scheme.lowercase(Locale.ROOT)
        val rawHost = url.host
        if (rawHost.trim().endsWith('.')) {
            throw IOException("Blocked MCP host with trailing DNS root dot '$rawHost'")
        }
        val host = McpNetworkSecurityGuard.normalizeHostname(rawHost)
        if (scheme != "http" && scheme != "https") {
            throw IOException("Unsupported MCP URI scheme '$scheme'")
        }
        if (McpNetworkSecurityGuard.isAlwaysBlockedMetadataOrInvalidHost(host)) {
            throw IOException("Blocked cloud metadata, link-local, unspecified, or multicast host '$host'")
        }
        if (tier == McpNetworkTier.PUBLIC_HTTPS && scheme == "http") {
            throw IOException("Cleartext HTTP blocked in PUBLIC_HTTPS tier for '$host'")
        }
        if (tier == McpNetworkTier.EXPLICIT_LOOPBACK && !McpNetworkSecurityGuard.isLoopbackHostname(host)) {
            throw IOException("Non-loopback host '$host' blocked in EXPLICIT_LOOPBACK tier")
        }
        if (tier == McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE && scheme == "http") {
            // Fast fail on literal public IPv4 or IPv6 before DNS lookup
            val cleanHost = host
            val isLiteralIp = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(cleanHost) ||
                (cleanHost.contains(':') && Regex("^[0-9a-f:.]+$").matches(cleanHost))
            if (isLiteralIp && !McpNetworkSecurityGuard.isPrivateOrTailscaleHostname(cleanHost)) {
                throw IOException("Cleartext HTTP blocked to public IP '$host'; use HTTPS for remote MCP endpoints.")
            }
        }
        // Validate resolved DNS addresses once and pin them onto McpTieredDns for the duration of
        // chain.proceed(req) so OkHttp connects strictly to the exact validated IP list (zero DNS rebinding gap!).
        val validatedAddrs = dns.lookupForScheme(scheme, host)
        dns.pinValidatedAddresses(host, validatedAddrs)
        return try {
            chain.proceed(req)
        } finally {
            dns.clearPinnedAddresses(host)
        }
    }
}

class McpOAuthPkceClient(
    httpClient: OkHttpClient? = null,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val tofuPinStore: McpTofuTlsPinStore? = null,
) {
    private val baseHttpClient: OkHttpClient by lazy {
        httpClient ?: McpNetworkSecurityGuard.buildSecureOkHttpClient(
            tier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
            connectTimeoutSec = 8L,
            readTimeoutSec = 20L,
            writeTimeoutSec = 15L,
            callTimeoutSec = 25L,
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

    internal fun clientFor(url: String, tier: McpNetworkTier): OkHttpClient {
        if (tier == McpNetworkTier.PUBLIC_HTTPS) return publicHttpsClient
        val pinStore = tofuPinStore ?: return baseHttpClient
        val parsed = url.trim().toHttpUrlOrNull() ?: return baseHttpClient
        return if (parsed.scheme == "https" && McpNetworkSecurityGuard.isPrivateOrTailscaleHostname(parsed.host)) {
            pinStore.buildTofuOkHttpClient(
                endpointUrl = url,
                tier = tier,
                connectTimeoutSec = 8L,
                readTimeoutSec = 20L,
                writeTimeoutSec = 15L,
                callTimeoutSec = 25L,
                baseClient = baseHttpClient,
            )
        } else {
            baseHttpClient
        }
    }

    private fun findTofuMismatchThrowable(t: Throwable?): McpTofuTlsMismatchException? {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 10) {
            if (cur is McpTofuTlsMismatchException) return cur
            cur = cur.cause
            depth++
        }
        return null
    }

    private fun formatOrigin(parsed: okhttp3.HttpUrl): String {
        val host = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host
        return "${parsed.scheme}://$host:${parsed.port}"
    }

    private fun readBoundedBody(resp: Response): String {
        val body = resp.body ?: return ""
        val input = body.byteStream()
        val buf = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            total += n
            if (total > MAX_OAUTH_RESPONSE_BYTES) {
                throw IOException("OAuth response body exceeded $MAX_OAUTH_RESPONSE_BYTES byte cap")
            }
            buf.write(chunk, 0, n)
        }
        return buf.toString(Charsets.UTF_8.name())
    }

    /**
     * Validates an OAuth endpoint URL advertised via `.well-known` metadata or used for PIN/token
     * exchange: enforces network-tier SSRF rules, rejects non-loopback cleartext `http://`
     * (including RFC1918, `.local`, `.ts.net`, and carrier CGNAT), prevents spoofed LAN/Tailscale
     * servers from exfiltrating Pairing PINs or refresh tokens to arbitrary public internet hosts,
     * and enforces strict same-origin matching when [requireSameOrigin] is true (e.g. `pairing_endpoint`).
     */
    internal fun validateAdvertisedOAuthEndpoint(
        originUrl: String,
        candidateUrl: String,
        networkTier: McpNetworkTier,
        requireSameOrigin: Boolean = false,
    ) {
        McpNetworkSecurityGuard.validateUrlForNetworkTier(candidateUrl, networkTier)
        McpPolicyFirewall.validateEndpointUrl(candidateUrl)?.let { err ->
            throw IOException("Blocked unsafe OAuth endpoint: $err")
        }
        val parsed = candidateUrl.trim().toHttpUrlOrNull()
            ?: throw IOException("Invalid OAuth endpoint URL: $candidateUrl")
        val originParsed = originUrl.trim().toHttpUrlOrNull()
        if (originParsed != null) {
            val originHost = McpNetworkSecurityGuard.normalizeHostname(originParsed.host)
            val candHost = McpNetworkSecurityGuard.normalizeHostname(parsed.host)
            if (!McpNetworkSecurityGuard.isLoopbackHostname(originHost) &&
                McpNetworkSecurityGuard.isLoopbackHostname(candHost)
            ) {
                throw IOException(
                    "Blocked cross-boundary OAuth pivot from non-loopback origin '$originHost' to loopback endpoint '$candHost'",
                )
            }
        }
        if (requireSameOrigin && !McpNetworkSecurityGuard.isSameOriginUrl(originUrl, candidateUrl)) {
            throw IOException(
                "Blocked cross-origin OAuth endpoint '${parsed.host}' (must match origin of '$originUrl')",
            )
        }
        if (networkTier == McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE) {
            val host = McpNetworkSecurityGuard.normalizeHostname(parsed.host)
            if (!McpNetworkSecurityGuard.isPrivateOrTailscaleHostname(host)) {
                throw IOException(
                    "PRIVATE_LAN_OR_TAILSCALE OAuth discovery blocked public internet endpoint '$host'",
                )
            }
            val isLiteralIpv4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)
            if (isLiteralIpv4) {
                val parts = host.split('.').mapNotNull { it.toIntOrNull() }
                if (parts.size == 4 && parts[0] == 100 && parts[1] in 64..127 &&
                    !McpNetworkSecurityGuard.isTailscaleVpnInterfaceActive()
                ) {
                    throw IOException(
                        "Blocked OAuth endpoint on carrier CGNAT IP '$host' without active Tailscale VPN",
                    )
                }
            }
        }
    }

    suspend fun discoverProtectedResource(
        mcpEndpointUrl: String,
        networkTier: McpNetworkTier = McpNetworkSecurityGuard.inferNetworkTierForEndpoint(mcpEndpointUrl),
    ): McpProtectedResourceMetadata = withContext(Dispatchers.IO) {
        McpNetworkSecurityGuard.validateUrlForNetworkTier(mcpEndpointUrl, networkTier)
        val parsed = mcpEndpointUrl.trim().toHttpUrlOrNull()
            ?: throw IOException("Invalid MCP endpoint URL: $mcpEndpointUrl")
        val origin = formatOrigin(parsed)
        val cleanPath = parsed.encodedPath.trimEnd('/')
        val candidates = buildList {
            if (cleanPath.isNotEmpty() && cleanPath != "/") {
                add("$origin/.well-known/oauth-protected-resource$cleanPath")
            }
            add("$origin/.well-known/oauth-protected-resource")
        }

        val activeClient = clientFor(mcpEndpointUrl, networkTier)
        var lastError = "Protected resource metadata not found"
        var lastThrowable: Throwable? = null
        for (url in candidates) {
            McpNetworkSecurityGuard.validateUrlForNetworkTier(url, networkTier)
            val req = Request.Builder().url(url).header("Accept", "application/json").get().build()
            val body = runCatching {
                activeClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) readBoundedBody(resp) else {
                        lastError = "HTTP ${resp.code} from $url"
                        null
                    }
                }
            }.getOrElse {
                findTofuMismatchThrowable(it)?.let { tofuErr -> throw tofuErr }
                lastThrowable = it
                lastError = it.message ?: it.javaClass.simpleName
                null
            }
            if (!body.isNullOrBlank()) {
                val obj = JSONObject(body)
                val servers = mutableListOf<String>()
                val arr = obj.optJSONArray("authorization_servers")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i, "").trim()
                        if (s.isNotEmpty()) {
                            validateAdvertisedOAuthEndpoint(
                                originUrl = mcpEndpointUrl,
                                candidateUrl = s,
                                networkTier = networkTier,
                                requireSameOrigin = false,
                            )
                            servers += s
                        }
                    }
                }
                val scopes = mutableListOf<String>()
                val sArr = obj.optJSONArray("scopes_supported")
                if (sArr != null) {
                    for (i in 0 until sArr.length()) {
                        val s = sArr.optString(i, "").trim()
                        if (s.isNotEmpty()) scopes += s
                    }
                }
                return@withContext McpProtectedResourceMetadata(
                    resource = obj.optString("resource", mcpEndpointUrl).ifBlank { mcpEndpointUrl },
                    authorizationServers = servers.ifEmpty { listOf(origin) },
                    scopesSupported = scopes,
                )
            }
        }
        throw IOException("OAuth protected-resource discovery failed: $lastError", lastThrowable)
    }

    suspend fun discoverAuthorizationServer(
        authServerBaseUrl: String,
        networkTier: McpNetworkTier = McpNetworkSecurityGuard.inferNetworkTierForEndpoint(authServerBaseUrl),
    ): McpAuthServerMetadata = withContext(Dispatchers.IO) {
        McpNetworkSecurityGuard.validateUrlForNetworkTier(authServerBaseUrl, networkTier)
        val parsed = authServerBaseUrl.trim().toHttpUrlOrNull()
            ?: throw IOException("Invalid OAuth authorization server URL: $authServerBaseUrl")
        val origin = formatOrigin(parsed)
        val cleanPath = parsed.encodedPath.trimEnd('/')
        val candidates = buildList {
            if (cleanPath.isNotEmpty() && cleanPath != "/") {
                add("$origin/.well-known/oauth-authorization-server$cleanPath")
                add("$origin$cleanPath/.well-known/oauth-authorization-server")
            }
            add("$origin/.well-known/oauth-authorization-server")
        }

        val activeClient = clientFor(authServerBaseUrl, networkTier)
        var lastError = "Authorization server metadata not found"
        var lastThrowable: Throwable? = null
        for (url in candidates) {
            McpNetworkSecurityGuard.validateUrlForNetworkTier(url, networkTier)
            val req = Request.Builder().url(url).header("Accept", "application/json").get().build()
            val body = runCatching {
                activeClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) readBoundedBody(resp) else {
                        lastError = "HTTP ${resp.code} from $url"
                        null
                    }
                }
            }.getOrElse {
                findTofuMismatchThrowable(it)?.let { tofuErr -> throw tofuErr }
                lastThrowable = it
                lastError = it.message ?: it.javaClass.simpleName
                null
            }
            if (!body.isNullOrBlank()) {
                val obj = JSONObject(body)
                val methods = mutableListOf<String>()
                val mArr = obj.optJSONArray("code_challenge_methods_supported")
                if (mArr != null) {
                    for (i in 0 until mArr.length()) {
                        val m = mArr.optString(i, "").trim()
                        if (m.isNotEmpty()) methods += m
                    }
                }
                val tokenEp = obj.optString("token_endpoint", "").trim()
                if (tokenEp.isEmpty()) {
                    throw IOException("Authorization server metadata missing token_endpoint")
                }
                val authEp = obj.optString("authorization_endpoint", "").trim()
                val regEp = obj.optString("registration_endpoint", "").trim()
                val pairEp = obj.optString("pairing_endpoint", "").trim()
                val issuer = obj.optString("issuer", authServerBaseUrl).ifBlank { authServerBaseUrl }

                // Enforce network tier isolation, HTTPS-only non-loopback & same-origin PIN rules (anti-SSRF/exfil!)
                validateAdvertisedOAuthEndpoint(
                    originUrl = authServerBaseUrl,
                    candidateUrl = tokenEp,
                    networkTier = networkTier,
                    requireSameOrigin = false,
                )
                if (authEp.isNotEmpty()) {
                    validateAdvertisedOAuthEndpoint(
                        originUrl = authServerBaseUrl,
                        candidateUrl = authEp,
                        networkTier = networkTier,
                        requireSameOrigin = false,
                    )
                }
                if (regEp.isNotEmpty()) {
                    validateAdvertisedOAuthEndpoint(
                        originUrl = authServerBaseUrl,
                        candidateUrl = regEp,
                        networkTier = networkTier,
                        requireSameOrigin = false,
                    )
                }
                if (pairEp.isNotEmpty()) {
                    validateAdvertisedOAuthEndpoint(
                        originUrl = authServerBaseUrl,
                        candidateUrl = pairEp,
                        networkTier = networkTier,
                        requireSameOrigin = true,
                    )
                }

                return@withContext McpAuthServerMetadata(
                    issuer = issuer,
                    authorizationEndpoint = authEp,
                    tokenEndpoint = tokenEp,
                    registrationEndpoint = regEp,
                    pairingEndpoint = pairEp,
                    codeChallengeMethodsSupported = methods.ifEmpty { listOf("S256") },
                    clientIdMetadataDocumentSupported = obj.optBoolean("client_id_metadata_document_supported", false),
                )
            }
        }
        throw IOException("OAuth authorization-server discovery failed: $lastError", lastThrowable)
    }

    suspend fun registerDynamicClient(
        registrationEndpoint: String,
        clientName: String = "Harmony Android",
        redirectUri: String = DEFAULT_REDIRECT_URI,
        networkTier: McpNetworkTier = McpNetworkSecurityGuard.inferNetworkTierForEndpoint(registrationEndpoint),
    ): String = withContext(Dispatchers.IO) {
        validateAdvertisedOAuthEndpoint(
            originUrl = registrationEndpoint,
            candidateUrl = registrationEndpoint,
            networkTier = networkTier,
            requireSameOrigin = false,
        )
        val bodyJson = JSONObject().apply {
            put("client_name", clientName)
            put("redirect_uris", JSONArray().put(redirectUri))
            put("grant_types", JSONArray().put("authorization_code").put("refresh_token"))
            put("response_types", JSONArray().put("code"))
            put("token_endpoint_auth_method", "none")
        }
        val req = Request.Builder()
            .url(registrationEndpoint)
            .header("Accept", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        clientFor(registrationEndpoint, networkTier).newCall(req).execute().use { resp ->
            val raw = readBoundedBody(resp)
            if (!resp.isSuccessful) {
                throw IOException("Dynamic client registration failed (HTTP ${resp.code}): ${raw.take(200)}")
            }
            val obj = JSONObject(raw)
            val cid = obj.optString("client_id", "").trim()
            if (cid.isEmpty()) {
                throw IOException("Dynamic client registration returned empty client_id")
            }
            cid
        }
    }

    /**
     * Executes full `harmony_mcp` (`v1.0.0`) & `gemini-pc-mcp`-compatible OAuth 2.1 + 6-digit Pairing PIN flow:
     * 1. Discover `/.well-known/oauth-protected-resource`
     * 2. Discover `/.well-known/oauth-authorization-server`
     * 3. Attempt `harmony_mcp` direct JSON `POST /oauth/pair` (`{"pin","client_name","device_id"}` ->
     *    direct `{access_token, refresh_token, client_id, ...}` with zero redirect; fails closed on
     *    `401`/`403`/`429` PIN rejection or lockout)
     * 4. If server does not expose `/oauth/pair` (`404`/`405`/`415`, e.g., legacy `gemini-pc-mcp`),
     *    seamlessly fall back to RFC 7591 DCR + PKCE S256 FormBody (`/oauth/authorize`) + `/oauth/token`
     */
    suspend fun pairWithPinAndExchangeToken(
        mcpEndpointUrl: String,
        pairingPin: String,
        clientName: String = "Harmony Android",
        redirectUri: String = DEFAULT_REDIRECT_URI,
        deviceId: String = "",
        networkTier: McpNetworkTier = McpNetworkSecurityGuard.inferNetworkTierForEndpoint(mcpEndpointUrl),
    ): McpOAuthTokenBundle = withContext(Dispatchers.IO) {
        val cleanPin = normalizePairingPin(pairingPin)
        require(isValidPairingPin(cleanPin)) { "Pairing PIN must be exactly 6 digits." }

        val prm = discoverProtectedResource(mcpEndpointUrl, networkTier = networkTier)
        val authServerUrl = prm.authorizationServers.firstOrNull()
            ?: throw IOException("No authorization_servers advertised by $mcpEndpointUrl")
        val asm = discoverAuthorizationServer(authServerUrl, networkTier = networkTier)

        val directPairUrl = asm.pairingEndpoint.ifBlank {
            "${asm.issuer.ifBlank { authServerUrl }.trimEnd('/')}/oauth/pair"
        }
        val directBundle = tryDirectJsonPairExchange(
            originUrl = authServerUrl,
            pairEndpoint = directPairUrl,
            pin = cleanPin,
            clientName = clientName,
            deviceId = deviceId,
            tokenEndpoint = asm.tokenEndpoint,
            explicitPairingEndpointAdvertised = asm.pairingEndpoint.isNotBlank(),
            networkTier = networkTier,
        )
        if (directBundle != null) {
            return@withContext directBundle
        }

        val clientId = if (asm.registrationEndpoint.isNotBlank()) {
            registerDynamicClient(asm.registrationEndpoint, clientName, redirectUri, networkTier = networkTier)
        } else {
            "harmony-android-mcp"
        }

        val pkce = generatePkcePair()
        val stateNonce = generateUrlSafeRandom(16)
        val requestedScope = prm.scopesSupported.joinToString(" ").trim()

        val authTarget = asm.pairingEndpoint.ifBlank { asm.authorizationEndpoint }
        if (authTarget.isBlank()) {
            throw IOException("Authorization server missing authorization_endpoint / pairing_endpoint")
        }
        validateAdvertisedOAuthEndpoint(
            originUrl = authServerUrl,
            candidateUrl = authTarget,
            networkTier = networkTier,
            requireSameOrigin = true,
        )

        val authCode = requestAuthorizationCodeWithPin(
            authEndpoint = authTarget,
            clientId = clientId,
            redirectUri = redirectUri,
            pkce = pkce,
            stateNonce = stateNonce,
            pin = cleanPin,
            resource = prm.resource,
            scope = requestedScope,
            networkTier = networkTier,
        )

        McpNetworkSecurityGuard.validateUrlForNetworkTier(asm.tokenEndpoint, networkTier)
        val tokenForm = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", authCode)
            .add("code_verifier", pkce.codeVerifier)
            .add("client_id", clientId)
            .add("redirect_uri", redirectUri)
            .apply {
                if (prm.resource.isNotBlank()) add("resource", prm.resource)
            }
            .build()

        val tokenReq = Request.Builder()
            .url(asm.tokenEndpoint)
            .header("Accept", "application/json")
            .post(tokenForm)
            .build()

        clientFor(asm.tokenEndpoint, networkTier).newCall(tokenReq).execute().use { resp ->
            val raw = readBoundedBody(resp)
            if (!resp.isSuccessful) {
                throw IOException("OAuth token exchange failed (HTTP ${resp.code}): ${raw.take(240)}")
            }
            parseTokenResponse(
                rawBody = raw,
                clientId = clientId,
                tokenEndpoint = asm.tokenEndpoint,
                fallbackRefreshToken = "",
            )
        }
    }

    /**
     * Direct JSON pairing exchange matching `harmony_mcp/internal/auth/server.go:handlePair`
     * (`POST /oauth/pair` with `{"pin", "client_name", "device_id"}` — intentionally omitting
     * `resource` so Harmony Android can roam seamlessly between LAN HTTPS and Tailscale Serve).
     *
     * Returns a populated [McpOAuthTokenBundle] when the server issues tokens directly, throws
     * immediately (fail-closed) on `401`/`403`/`429` PIN rejection or lockout, or returns `null`
     * on `404`/`405`/`415` so legacy PKCE FormBody servers fall back cleanly.
     */
    private fun tryDirectJsonPairExchange(
        originUrl: String,
        pairEndpoint: String,
        pin: String,
        clientName: String,
        deviceId: String,
        tokenEndpoint: String,
        explicitPairingEndpointAdvertised: Boolean,
        networkTier: McpNetworkTier,
    ): McpOAuthTokenBundle? {
        if (pairEndpoint.isBlank()) return null
        validateAdvertisedOAuthEndpoint(
            originUrl = originUrl,
            candidateUrl = pairEndpoint,
            networkTier = networkTier,
            requireSameOrigin = true,
        )
        val bodyJson = JSONObject().apply {
            put("pin", pin)
            put("client_name", clientName.ifBlank { "Harmony Android" })
            if (deviceId.isNotBlank()) put("device_id", deviceId)
        }
        val req = Request.Builder()
            .url(pairEndpoint)
            .header("Accept", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return clientFor(pairEndpoint, networkTier).newCall(req).execute().use { resp ->
            val raw = readBoundedBody(resp)
            when {
                resp.isSuccessful -> {
                    val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return@use null
                    val access = obj.optString("access_token", "").trim()
                    if (access.isEmpty()) return@use null
                    val issuedClientId = obj.optString("client_id", "").trim().ifBlank { "harmony-android-mcp" }
                    parseTokenResponse(
                        rawBody = raw,
                        clientId = issuedClientId,
                        tokenEndpoint = tokenEndpoint,
                        fallbackRefreshToken = "",
                    )
                }
                resp.code == 401 || resp.code == 403 || resp.code == 429 -> {
                    throw IOException("Pairing PIN rejected (HTTP ${resp.code}): ${raw.take(200)}")
                }
                resp.code == 404 || resp.code == 405 || resp.code == 415 -> null
                resp.code == 400 && explicitPairingEndpointAdvertised -> null
                else -> null
            }
        }
    }

    suspend fun refreshAccessToken(
        current: McpOAuthTokenBundle,
        networkTier: McpNetworkTier = McpNetworkSecurityGuard.inferNetworkTierForEndpoint(current.tokenEndpoint),
    ): McpOAuthTokenBundle = withContext(Dispatchers.IO) {
        if (current.refreshToken.isBlank() || current.tokenEndpoint.isBlank()) {
            throw IOException("Cannot refresh OAuth token: missing refresh_token or token_endpoint")
        }
        validateAdvertisedOAuthEndpoint(
            originUrl = current.tokenEndpoint,
            candidateUrl = current.tokenEndpoint,
            networkTier = networkTier,
            requireSameOrigin = false,
        )
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", current.refreshToken)
            .apply {
                if (current.clientId.isNotBlank()) add("client_id", current.clientId)
            }
            .build()

        val req = Request.Builder()
            .url(current.tokenEndpoint)
            .header("Accept", "application/json")
            .post(form)
            .build()

        val call = clientFor(current.tokenEndpoint, networkTier).newCall(req)
        val resp = suspendCancellableCoroutine<Response> { cont ->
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
                            cont.resume(response) { _, discarded, _ ->
                                runCatching { discarded.close() }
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
        resp.use { r ->
            if (!currentCoroutineContext().isActive) {
                runCatching { call.cancel() }
                throw CancellationException("OAuth token refresh cancelled")
            }
            val raw = readBoundedBody(r)
            if (!r.isSuccessful) {
                throw McpProtocolException(
                    message = "OAuth token refresh failed (HTTP ${r.code}): ${raw.take(240)}",
                    httpStatus = r.code,
                )
            }
            parseTokenResponse(
                rawBody = raw,
                clientId = current.clientId,
                tokenEndpoint = current.tokenEndpoint,
                fallbackRefreshToken = current.refreshToken,
            )
        }
    }

    private fun isRoamingFailoverEligible(t: Throwable): Boolean {
        if (McpEndpointRoamer.isDefinitivePairingHostError(t) ||
            McpEndpointRoamer.isDefinitiveAbortError(t)
        ) {
            return false
        }
        if (McpEndpointRoamer.isTransientReachabilityFailure(t)) {
            return true
        }
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is SocketException) return true
            if (cur is IOException &&
                cur.message.orEmpty().contains("without active Tailscale VPN", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    /**
     * Refreshes an OAuth 2.1 token bundle with seamless LAN↔Tailscale roaming failover:
     * tries [current.tokenEndpoint] first; ONLY on transient reachability errors (including
     * Tailscale-VPN-down CGNAT rejection and `SocketException`, never on HTTP `400`/`401`/`403`/`429`
     * or TLS TOFU mismatch, so rotating refresh tokens are never burned across hosts), sequentially
     * attempts `<base>/oauth/...` derived from [candidateEndpointUrls] and returns the updated
     * [McpOAuthTokenBundle] carrying the reachable `tokenEndpoint`.
     */
    suspend fun refreshAccessTokenWithFallback(
        current: McpOAuthTokenBundle,
        candidateEndpointUrls: List<String>,
    ): McpOAuthTokenBundle {
        val tried = LinkedHashSet<String>()
        val initialEndpoint = current.tokenEndpoint.trim()
        if (initialEndpoint.isNotEmpty()) {
            tried += initialEndpoint.trimEnd('/').lowercase(Locale.ROOT)
        }
        val firstError: Throwable = try {
            return refreshAccessToken(current)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!isRoamingFailoverEligible(t)) {
                throw t
            }
            t
        }

        val initialTier = McpNetworkSecurityGuard.inferNetworkTierForEndpoint(initialEndpoint)
        if (initialTier != McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE) {
            throw firstError
        }

        val rawTokenPath = initialEndpoint.toHttpUrlOrNull()?.encodedPath?.trimEnd('/').orEmpty()
        val oauthIdx = rawTokenPath.lowercase(Locale.ROOT).indexOf("/oauth/")
        val tokenPath = if (oauthIdx >= 0) rawTokenPath.substring(oauthIdx) else "/oauth/token"

        var lastErr: Throwable = firstError
        for (rawCandidate in candidateEndpointUrls) {
            val cleanCand = rawCandidate.trim()
            if (cleanCand.isEmpty()) continue
            if (McpPolicyFirewall.validateEndpointUrl(cleanCand) != null) continue
            if (!McpNetworkSecurityGuard.isAllowedTailscaleOrLanFallbackUrl(cleanCand)) continue
            val altTokenUrl = "${McpPcControlClient.deriveControlBaseUrl(cleanCand)}$tokenPath"
            val normKey = altTokenUrl.trimEnd('/').lowercase(Locale.ROOT)
            if (!tried.add(normKey)) continue
            try {
                return refreshAccessToken(
                    current = current.copy(tokenEndpoint = altTokenUrl),
                    networkTier = initialTier,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (McpEndpointRoamer.isDefinitivePairingHostError(t) ||
                    McpEndpointRoamer.isDefinitiveAbortError(t)
                ) {
                    throw t
                }
                lastErr = t
            }
        }
        throw lastErr
    }

    private fun requestAuthorizationCodeWithPin(
        authEndpoint: String,
        clientId: String,
        redirectUri: String,
        pkce: McpPkcePair,
        stateNonce: String,
        pin: String,
        resource: String,
        scope: String,
        networkTier: McpNetworkTier,
    ): String {
        McpNetworkSecurityGuard.validateUrlForNetworkTier(authEndpoint, networkTier)
        val form = FormBody.Builder()
            .add("response_type", "code")
            .add("client_id", clientId)
            .add("redirect_uri", redirectUri)
            .add("code_challenge", pkce.codeChallenge)
            .add("code_challenge_method", pkce.challengeMethod)
            .add("state", stateNonce)
            .add("pin", pin)
            .apply {
                if (resource.isNotBlank()) add("resource", resource)
                if (scope.isNotBlank()) add("scope", scope)
            }
            .build()

        val req = Request.Builder()
            .url(authEndpoint)
            .header("Accept", "application/json")
            .post(form)
            .build()

        clientFor(authEndpoint, networkTier).newCall(req).execute().use { resp ->
            if (resp.code in 300..399) {
                val loc = resp.header("Location").orEmpty().trim()
                val parsed = loc.toHttpUrlOrNull()
                    ?: throw IOException("OAuth redirect Location is missing or malformed")
                val expectedRedirect = redirectUri.trim().toHttpUrlOrNull()
                if (expectedRedirect != null) {
                    val sameOrigin = McpNetworkSecurityGuard.isSameOriginUrl(expectedRedirect.toString(), parsed.toString())
                    val samePath = parsed.encodedPath.trimEnd('/') == expectedRedirect.encodedPath.trimEnd('/')
                    if (!sameOrigin || !samePath) {
                        throw IOException("Blocked OAuth redirect outside expected callback origin/path")
                    }
                } else if (!McpNetworkSecurityGuard.isSameOriginUrl(authEndpoint, parsed.toString())) {
                    throw IOException("Blocked cross-origin OAuth redirect")
                }
                val code = parsed.queryParameter("code")?.trim().orEmpty()
                val returnedState = parsed.queryParameter("state")?.trim().orEmpty()
                if (returnedState.isNotEmpty() && returnedState != stateNonce) {
                    throw IOException("OAuth state mismatch during PIN pairing")
                }
                if (code.isNotEmpty()) return code
                throw IOException("OAuth redirect missing authorization code")
            }
            val raw = readBoundedBody(resp)
            if (!resp.isSuccessful) {
                throw IOException("PIN authorization rejected (HTTP ${resp.code}): ${raw.take(200)}")
            }
            val obj = JSONObject(raw)
            val returnedState = obj.optString("state", "").trim()
            if (returnedState.isNotEmpty() && returnedState != stateNonce) {
                throw IOException("OAuth state mismatch in JSON response")
            }
            val code = obj.optString("code", "").trim()
            if (code.isEmpty()) {
                throw IOException("PIN authorization response missing 'code'")
            }
            return code
        }
    }

    private fun parseTokenResponse(
        rawBody: String,
        clientId: String,
        tokenEndpoint: String,
        fallbackRefreshToken: String,
    ): McpOAuthTokenBundle {
        val obj = JSONObject(rawBody)
        val access = obj.optString("access_token", "").trim()
        if (access.isEmpty()) {
            throw IOException("OAuth token response missing access_token")
        }
        val refresh = obj.optString("refresh_token", "").trim().ifBlank { fallbackRefreshToken }
        val expiresInSec = obj.optLong("expires_in", 0L)
        val expiresAt = if (expiresInSec > 0L) clockMs() + expiresInSec * 1000L else 0L
        val resolvedClientId = obj.optString("client_id", "").trim().ifBlank { clientId }
        return McpOAuthTokenBundle(
            accessToken = access,
            refreshToken = refresh,
            tokenType = obj.optString("token_type", "Bearer").ifBlank { "Bearer" },
            expiresAtMs = expiresAt,
            clientId = resolvedClientId,
            tokenEndpoint = tokenEndpoint,
            scope = obj.optString("scope", "").trim(),
        )
    }

    companion object {
        const val DEFAULT_REDIRECT_URI = "http://127.0.0.1/harmony-mcp-callback"
        private const val MAX_OAUTH_RESPONSE_BYTES = 1_048_576 // 1 MiB cap
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun normalizePairingPin(pin: String): String =
            pin.trim().replace("-", "").replace(" ", "")

        fun isValidPairingPin(pin: String): Boolean = Regex("^\\d{6}$").matches(normalizePairingPin(pin))

        fun generatePkcePair(random: SecureRandom = SecureRandom()): McpPkcePair {
            val verifier = generateUrlSafeRandom(32, random) // 43 Base64URL chars (>= 43 RFC 7636)
            val challenge = computeS256Challenge(verifier)
            return McpPkcePair(codeVerifier = verifier, codeChallenge = challenge, challengeMethod = "S256")
        }

        fun computeS256Challenge(codeVerifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(codeVerifier.toByteArray(Charsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        fun verifyPkceS256(codeVerifier: String, expectedChallenge: String): Boolean {
            if (codeVerifier.length !in 43..128 || expectedChallenge.isBlank()) return false
            val computed = computeS256Challenge(codeVerifier).toByteArray(Charsets.US_ASCII)
            val expected = expectedChallenge.trim().toByteArray(Charsets.US_ASCII)
            return MessageDigest.isEqual(computed, expected)
        }

        fun generateStateNonce(random: SecureRandom = SecureRandom()): String =
            generateUrlSafeRandom(16, random)

        private fun generateUrlSafeRandom(byteCount: Int, random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(byteCount)
            random.nextBytes(bytes)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}

/**
 * MCP `SEP-991` Client ID Metadata Document (CIMD) configuration and OAuth 2.1 PKCE `S256`
 * authorization URL builder. Uses a strict HTTPS URL with a non-root path as `client_id`
 * (e.g. `https://harmony.local/oauth/client-metadata.json` or any configurable HTTPS CIMD URL).
 */
data class McpCimdClientMetadata(
    val clientIdUrl: String = DEFAULT_CIMD_CLIENT_ID_URL,
    val clientName: String = "Harmony Android",
    val clientUri: String = "https://harmony.local",
    val redirectUris: List<String> = listOf(DEFAULT_APP_REDIRECT_URI, McpOAuthPkceClient.DEFAULT_REDIRECT_URI),
    val grantTypes: List<String> = listOf("authorization_code", "refresh_token"),
    val responseTypes: List<String> = listOf("code"),
    val tokenEndpointAuthMethod: String = "none",
) {
    fun isValid(): Boolean = isValidCimdClientIdUrl(clientIdUrl) && redirectUris.isNotEmpty()

    fun toJson(): JSONObject = JSONObject().apply {
        put("client_id", clientIdUrl.trim())
        put("client_name", clientName.trim().ifBlank { "Harmony Android" })
        put("client_uri", clientUri.trim().ifBlank { "https://harmony.local" })
        put("redirect_uris", JSONArray(redirectUris))
        put("grant_types", JSONArray(grantTypes))
        put("response_types", JSONArray(responseTypes))
        put("token_endpoint_auth_method", tokenEndpointAuthMethod)
    }

    fun buildAuthorizationUrl(
        authorizationEndpoint: String,
        pkce: McpPkcePair,
        stateNonce: String,
        resource: String = "",
        scope: String = "",
        redirectUri: String = redirectUris.firstOrNull().orEmpty().ifBlank { DEFAULT_APP_REDIRECT_URI },
    ): String {
        require(isValidCimdClientIdUrl(clientIdUrl)) {
            "SEP-991 CIMD client_id must be a valid HTTPS URL with a non-root path: $clientIdUrl"
        }
        val parsed = authorizationEndpoint.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid OAuth authorization endpoint: $authorizationEndpoint")
        val urlErr = McpPolicyFirewall.validateEndpointUrl(parsed.toString())
        if (urlErr != null) {
            throw IllegalArgumentException(urlErr)
        }
        require(pkce.challengeMethod == "S256" && pkce.codeChallenge.isNotBlank()) {
            "OAuth 2.1 requires PKCE S256 code_challenge"
        }
        return parsed.newBuilder()
            .addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", clientIdUrl.trim())
            .addQueryParameter("redirect_uri", redirectUri.trim())
            .addQueryParameter("code_challenge", pkce.codeChallenge)
            .addQueryParameter("code_challenge_method", pkce.challengeMethod)
            .addQueryParameter("state", stateNonce)
            .apply {
                if (resource.isNotBlank()) addQueryParameter("resource", resource.trim())
                if (scope.isNotBlank()) addQueryParameter("scope", scope.trim())
            }
            .build()
            .toString()
    }

    companion object {
        const val DEFAULT_CIMD_CLIENT_ID_URL = "https://harmony.local/oauth/client-metadata.json"
        const val DEFAULT_APP_REDIRECT_URI = "harmony-mcp://oauth/callback"

        /**
         * Validates `SEP-991` Client ID Metadata Document URL rules:
         * - Strict `https` scheme
         * - Non-empty host, zero userinfo, zero fragment
         * - Non-empty, non-root path (e.g., `/oauth/client-metadata.json`), no path traversal (`..`)
         */
        fun isValidCimdClientIdUrl(rawUrl: String): Boolean {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return false
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
            if (!"https".equals(uri.scheme, ignoreCase = true)) return false
            if (!uri.rawUserInfo.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) return false
            val host = uri.host?.trim().orEmpty()
            if (host.isEmpty()) return false
            val path = uri.rawPath?.trim().orEmpty()
            if (path.isEmpty() || path == "/" || path.contains("..")) return false
            return true
        }
    }
}

/**
 * Zero-dependency Chrome Custom Tabs launcher (`ACTION_VIEW` + `android.support.customtabs.extra.SESSION`)
 * so OAuth 2.1 authorization launches natively in Custom Tabs with ZERO extra Gradle dependencies
 * and ZERO additional Android permissions!
 */
object McpCustomTabsLauncher {
    const val EXTRA_CUSTOM_TABS_SESSION = "android.support.customtabs.extra.SESSION"
    const val EXTRA_CUSTOM_TABS_SHARE_STATE = "android.support.customtabs.extra.SHARE_STATE"
    const val EXTRA_CUSTOM_TABS_TOOLBAR_COLOR = "android.support.customtabs.extra.TOOLBAR_COLOR"
    const val SHARE_STATE_OFF = 2

    fun buildCustomTabsAuthIntent(
        authUrl: String,
        toolbarColorArgb: Int? = null,
    ): Intent {
        val clean = authUrl.trim()
        val urlErr = McpPolicyFirewall.validateEndpointUrl(clean)
        require(urlErr == null) { urlErr ?: "Unsafe OAuth authorization URL" }
        val parsed = clean.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("OAuth authorization URL must use http:// (LAN/loopback) or https://")
        require(parsed.scheme == "https" || McpPolicyFirewall.isLoopbackOrPrivateHost(parsed.host)) {
            "OAuth browser authorization requires HTTPS on public hosts"
        }
        val sessionExtras = Bundle().apply {
            putBinder(EXTRA_CUSTOM_TABS_SESSION, null)
        }
        return Intent(Intent.ACTION_VIEW, Uri.parse(clean)).apply {
            putExtras(sessionExtras)
            putExtra(EXTRA_CUSTOM_TABS_SHARE_STATE, SHARE_STATE_OFF)
            if (toolbarColorArgb != null) {
                putExtra(EXTRA_CUSTOM_TABS_TOOLBAR_COLOR, toolbarColorArgb)
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun launch(
        context: Context,
        authUrl: String,
        toolbarColorArgb: Int? = null,
    ): Boolean = runCatching {
        val intent = buildCustomTabsAuthIntent(authUrl, toolbarColorArgb)
        context.startActivity(intent)
        true
    }.getOrDefault(false)
}

enum class McpTofuPinStatus(val wire: String) {
    MATCHED("matched"),
    PINNED_FIRST_USE("pinned_first_use"),
    UNPINNED_CONFIRMATION_REQUIRED("unpinned_confirmation_required"),
    MISMATCH_BLOCKED("mismatch_blocked"),
    INVALID_FINGERPRINT("invalid_fingerprint"),
}

@Immutable
data class McpTofuVerificationResult(
    val status: McpTofuPinStatus,
    val hostPort: String,
    val expectedSha256: String,
    val observedSha256: String,
    val messageEn: String,
    val messageAr: String,
) {
    val allowed: Boolean
        get() = status == McpTofuPinStatus.MATCHED || status == McpTofuPinStatus.PINNED_FIRST_USE
}

class McpTofuTlsMismatchException(
    val verification: McpTofuVerificationResult,
) : SSLPeerUnverifiedException(verification.messageEn)

/**
 * Trust-On-First-Use (TOFU) LAN TLS certificate SHA-256 pin verifier and encrypted store.
 *
 * - Persists normalized 64-hex SHA-256 leaf certificate pins keyed by `host:port` inside
 *   [McpSecretStorage] (hardware-backed `SecureKeyVault` in production).
 * - Accepts pre-pinned `cert_sha256` / `fp` parameters from `harmony-mcp://pair?...` QR codes
 *   and `_mcp._tcp` mDNS TXT records.
 * - First connection to an unpinned LAN host pins its leaf certificate SHA-256.
 * - Any subsequent certificate rotation/MITM mismatch **hard-blocks** the connection with a
 *   clear bilingual [McpTofuVerificationResult] until the user explicitly calls [retrustPin].
 */
class McpTofuTlsPinStore(
    private val storage: McpSecretStorage,
) {
    private val lock = Any()

    fun getPinnedSha256(hostPort: String): String? = synchronized(lock) {
        val normKey = normalizeHostPortKey(hostPort) ?: return@synchronized null
        val stored = storage.getSecret(secretKeyFor(normKey))
        normalizeSha256Hex(stored)
    }

    fun prePinFromPairing(endpointOrHostPort: String, rawFingerprint: String): Boolean = synchronized(lock) {
        val normKey = normalizeHostPortKey(endpointOrHostPort) ?: return@synchronized false
        val normFp = normalizeSha256Hex(rawFingerprint) ?: return@synchronized false
        storage.putSecret(secretKeyFor(normKey), normFp)
    }

    fun retrustPin(endpointOrHostPort: String, newSha256: String): Boolean = synchronized(lock) {
        val normKey = normalizeHostPortKey(endpointOrHostPort) ?: return@synchronized false
        val normFp = normalizeSha256Hex(newSha256) ?: return@synchronized false
        storage.putSecret(secretKeyFor(normKey), normFp)
    }

    fun clearPin(endpointOrHostPort: String) = synchronized(lock) {
        val normKey = normalizeHostPortKey(endpointOrHostPort) ?: return@synchronized
        storage.clearSecret(secretKeyFor(normKey))
    }

    fun verifyOrPinSha256(endpointOrHostPort: String, observedRawSha256: String): McpTofuVerificationResult = synchronized(lock) {
        val normKey = normalizeHostPortKey(endpointOrHostPort).orEmpty()
        val observed = normalizeSha256Hex(observedRawSha256)
        if (normKey.isEmpty() || observed == null) {
            return@synchronized McpTofuVerificationResult(
                status = McpTofuPinStatus.INVALID_FINGERPRINT,
                hostPort = normKey.ifBlank { endpointOrHostPort },
                expectedSha256 = "",
                observedSha256 = observedRawSha256.trim(),
                messageEn = "Invalid LAN TLS host or SHA-256 certificate fingerprint.",
                messageAr = "بصمة شهادة TLS أو عنوان الشبكة المحلية غير صالح.",
            )
        }
        val existing = getPinnedSha256(normKey)
        if (existing == null) {
            storage.putSecret(secretKeyFor(normKey), observed)
            return@synchronized McpTofuVerificationResult(
                status = McpTofuPinStatus.PINNED_FIRST_USE,
                hostPort = normKey,
                expectedSha256 = observed,
                observedSha256 = observed,
                messageEn = "Pinned LAN TLS certificate for $normKey (${observed.take(12)}…).",
                messageAr = "تم تثبيت شهادة TLS المحلية لـ $normKey (${observed.take(12)}…).",
            )
        }
        if (MessageDigest.isEqual(existing.toByteArray(Charsets.US_ASCII), observed.toByteArray(Charsets.US_ASCII))) {
            return@synchronized McpTofuVerificationResult(
                status = McpTofuPinStatus.MATCHED,
                hostPort = normKey,
                expectedSha256 = existing,
                observedSha256 = observed,
                messageEn = "LAN TLS certificate fingerprint matched pin for $normKey.",
                messageAr = "تطابقت بصمة شهادة TLS المحلية لـ $normKey.",
            )
        }
        return@synchronized McpTofuVerificationResult(
            status = McpTofuPinStatus.MISMATCH_BLOCKED,
            hostPort = normKey,
            expectedSha256 = existing,
            observedSha256 = observed,
            messageEn = "Blocked connection to $normKey: TLS certificate SHA-256 changed from ${existing.take(12)}… to ${observed.take(12)}…. Re-trust only if you rotated this server's certificate.",
            messageAr = "تم حظر الاتصال بـ $normKey: تغيّرت بصمة شهادة TLS من ${existing.take(12)}… إلى ${observed.take(12)}…. أعد الوثوق فقط إذا قمت بتجديد شهادة الخادم بنفسك.",
        )
    }

    fun verifyPeerCertificate(host: String, port: Int, leafCertEncoded: ByteArray): McpTofuVerificationResult {
        val observed = computeEncodedSha256Hex(leafCertEncoded)
        return verifyOrPinSha256(normalizeHostPort(host, port), observed)
    }

    fun verifyPeerCertificate(host: String, port: Int, cert: X509Certificate): McpTofuVerificationResult =
        verifyPeerCertificate(host, port, cert.encoded)

    /**
     * Builds an [OkHttpClient] enforcing TOFU LAN TLS certificate SHA-256 pinning alongside
     * [McpNetworkSecurityGuard] DNS/SSRF protections. Public internet hosts strictly use the
     * platform default PKI trust manager (never weakened); private LAN/Tailscale hosts verify
     * certificate validity + leaf SHA-256 against this pin store and throw [McpTofuTlsMismatchException]
     * on pin mismatch.
     */
    fun buildTofuOkHttpClient(
        endpointUrl: String,
        tier: McpNetworkTier = McpNetworkTier.PRIVATE_LAN_OR_TAILSCALE,
        connectTimeoutSec: Long = 8L,
        readTimeoutSec: Long = 45L,
        writeTimeoutSec: Long = 15L,
        callTimeoutSec: Long = 60L,
        baseClient: OkHttpClient? = null,
    ): OkHttpClient {
        val base = McpNetworkSecurityGuard.buildSecureOkHttpClient(
            tier = tier,
            connectTimeoutSec = connectTimeoutSec,
            readTimeoutSec = readTimeoutSec,
            writeTimeoutSec = writeTimeoutSec,
            callTimeoutSec = callTimeoutSec,
            baseClient = baseClient,
        )
        val parsed = endpointUrl.trim()
            .replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
            .replaceFirst(Regex("^ws://", RegexOption.IGNORE_CASE), "http://")
            .toHttpUrlOrNull() ?: return base
        // Strictly restrict self-signed TOFU pinning to RFC1918/ULA/loopback/.local/.lan (#199 P0).
        // Tailscale Serve (*.ts.net) and 100.64.0.0/10 MUST always use Android's standard platform
        // CA X509TrustManager and standard TLS hostname verification (zero MITM blind pinning and
        // zero Let's Encrypt 60-90 day renewal lockouts).
        if (parsed.scheme != "https" || !McpNetworkSecurityGuard.isEligibleForSelfSignedLanTofu(parsed.host)) {
            return base
        }
        val hostPort = normalizeHostPort(parsed.host, parsed.port)
        val defaultTm = defaultPlatformTrustManager() ?: return base
        val tofuTm = McpTofuX509TrustManager(
            expectedHost = parsed.host,
            hostPort = hostPort,
            pinStore = this,
            platformDelegate = defaultTm,
        )
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(tofuTm), SecureRandom())
        }
        return base.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, tofuTm)
            .hostnameVerifier(
                McpTofuHostnameVerifier(
                    expectedHost = parsed.host,
                    expectedPort = parsed.port,
                    pinStore = this,
                    platformDelegate = defaultTm,
                ),
            )
            .build()
    }

    /**
     * Verifies a self-signed certificate against an ALREADY-PINNED digest without blindly trusting
     * an unknown certificate on first contact (requires explicit QR `fp=` pre-pin or user re-trust).
     */
    fun verifyStrictPinnedSha256(endpointOrHostPort: String, observedRawSha256: String): McpTofuVerificationResult =
        synchronized(lock) {
            val normKey = normalizeHostPortKey(endpointOrHostPort).orEmpty()
            val observed = normalizeSha256Hex(observedRawSha256)
            if (normKey.isEmpty() || observed == null) {
                return@synchronized McpTofuVerificationResult(
                    status = McpTofuPinStatus.INVALID_FINGERPRINT,
                    hostPort = normKey.ifBlank { endpointOrHostPort },
                    expectedSha256 = "",
                    observedSha256 = observedRawSha256.trim(),
                    messageEn = "Invalid LAN TLS host or SHA-256 certificate fingerprint.",
                    messageAr = "بصمة شهادة TLS أو عنوان الشبكة المحلية غير صالح.",
                )
            }
            val existing = getPinnedSha256(normKey)
                ?: return@synchronized McpTofuVerificationResult(
                    status = McpTofuPinStatus.UNPINNED_CONFIRMATION_REQUIRED,
                    hostPort = normKey,
                    expectedSha256 = "",
                    observedSha256 = observed,
                    messageEn = "Unpinned self-signed LAN certificate for $normKey (${observed.take(12)}…). Pair via QR fingerprint or explicitly confirm this certificate before trusting.",
                    messageAr = "شهادة TLS محلية غير مثبتة لـ $normKey (${observed.take(12)}…). قم بالاقتران عبر رمز QR أو أكد البصمة صراحة قبل الوثوق بها.",
                )
            if (MessageDigest.isEqual(existing.toByteArray(Charsets.US_ASCII), observed.toByteArray(Charsets.US_ASCII))) {
                return@synchronized McpTofuVerificationResult(
                    status = McpTofuPinStatus.MATCHED,
                    hostPort = normKey,
                    expectedSha256 = existing,
                    observedSha256 = observed,
                    messageEn = "LAN TLS certificate fingerprint matched pin for $normKey.",
                    messageAr = "تطابقت بصمة شهادة TLS المحلية لـ $normKey.",
                )
            }
            McpTofuVerificationResult(
                status = McpTofuPinStatus.MISMATCH_BLOCKED,
                hostPort = normKey,
                expectedSha256 = existing,
                observedSha256 = observed,
                messageEn = "Blocked connection to $normKey: TLS certificate SHA-256 changed from ${existing.take(12)}… to ${observed.take(12)}…. Re-trust only if you rotated this server's certificate.",
                messageAr = "تم حظر الاتصال بـ $normKey: تغيّرت بصمة شهادة TLS من ${existing.take(12)}… إلى ${observed.take(12)}…. أعد الوثوق فقط إذا قمت بتجديد شهادة الخادم بنفسك.",
            )
        }

    companion object {
        private const val PIN_KEY_PREFIX = "tls_tofu_pin_"
        private val HEX_64_RE = Regex("^[0-9a-f]{64}$")
        private val BASE64URL_SHA256_RE = Regex("^[A-Za-z0-9_-]{43}={0,2}$")

        fun normalizeSha256Hex(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            val cleaned = trimmed
                .lowercase(Locale.ROOT)
                .removePrefix("sha256:")
                .removePrefix("sha-256:")
                .removePrefix("sha256_")
                .replace(":", "")
                .replace(" ", "")
                .replace("-", "")
            if (HEX_64_RE.matches(cleaned)) return cleaned
            // Backward-compatible Base64URL 32-byte SHA-256 decoding (harmony_mcp `fp=` format)
            val b64Candidate = when {
                trimmed.startsWith("sha256:", ignoreCase = true) -> trimmed.substring(7).trim()
                trimmed.startsWith("sha-256:", ignoreCase = true) -> trimmed.substring(8).trim()
                trimmed.startsWith("sha256_", ignoreCase = true) -> trimmed.substring(7).trim()
                else -> trimmed
            }
            if (!BASE64URL_SHA256_RE.matches(b64Candidate)) return null
            val decoded = runCatching { Base64.getUrlDecoder().decode(b64Candidate) }.getOrNull() ?: return null
            if (decoded.size != 32) return null
            return decoded.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
        }

        fun normalizeHostPort(host: String, port: Int): String =
            "${host.trim().lowercase(Locale.ROOT).removeSurrounding("[", "]")}:$port"

        fun normalizeHostPortKey(endpointOrHostPort: String): String? {
            val raw = endpointOrHostPort.trim()
            if (raw.isEmpty()) return null
            val normalizedForUrl = raw
                .replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")
                .replaceFirst(Regex("^ws://", RegexOption.IGNORE_CASE), "http://")
            normalizedForUrl.toHttpUrlOrNull()?.let { parsed ->
                return normalizeHostPort(parsed.host, parsed.port)
            }
            if (raw.startsWith("[")) {
                val close = raw.indexOf(']')
                if (close > 1 && close + 2 < raw.length && raw[close + 1] == ':') {
                    val h = raw.substring(1, close).trim().lowercase(Locale.ROOT)
                    val p = raw.substring(close + 2).trim().toIntOrNull()
                    if (h.isNotEmpty() && p != null && p in 1..65535) {
                        return "$h:$p"
                    }
                }
                return null
            }
            if (raw.count { it == ':' } > 1) return null
            val colon = raw.lastIndexOf(':')
            if (colon > 0 && colon + 1 < raw.length) {
                val h = raw.substring(0, colon).trim().lowercase(Locale.ROOT)
                val p = raw.substring(colon + 1).trim().toIntOrNull()
                if (h.isNotEmpty() && p != null && p in 1..65535) {
                    return "$h:$p"
                }
            }
            return null
        }

        fun computeEncodedSha256Hex(encoded: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(encoded)
            return digest.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
        }

        fun computeCertSha256Hex(cert: X509Certificate): String = computeEncodedSha256Hex(cert.encoded)

        /**
         * Validates that [cert] carries a matching Subject Alternative Name (SAN IP/DNS) — or,
         * only when SAN is absent, a matching Subject CN — for [expectedHost] (#199 P0).
         */
        fun certificateMatchesHost(cert: X509Certificate, expectedHost: String): Boolean {
            val target = expectedHost.trim().lowercase(Locale.ROOT).trimEnd('.').removeSurrounding("[", "]")
            if (target.isEmpty()) return false
            val targetAddr = if (target.contains(':') || Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(target)) {
                runCatching { InetAddress.getByName(target) }.getOrNull()
            } else {
                null
            }
            val sans = runCatching { cert.subjectAlternativeNames }.getOrNull()
            if (!sans.isNullOrEmpty()) {
                for (entry in sans) {
                    val type = (entry?.getOrNull(0) as? Number)?.toInt() ?: continue
                    val value = (entry.getOrNull(1) as? String)?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: continue
                    if (targetAddr != null && type == 7) { // iPAddress SAN
                        val sanAddr = runCatching { InetAddress.getByName(value.removeSurrounding("[", "]")) }.getOrNull()
                        if (sanAddr != null && sanAddr.address.contentEquals(targetAddr.address)) return true
                    } else if (targetAddr == null && type == 2) { // dNSName SAN
                        if (matchesDnsPattern(target, value)) return true
                    }
                }
                return false
            }
            // RFC 6125 fallback to Subject CN only when no SAN extension exists
            val dn = runCatching { cert.subjectX500Principal.getName(X500Principal.RFC2253) }.getOrDefault("")
            val cn = extractCommonName(dn)?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
            return if (targetAddr != null) {
                val cnAddr = runCatching { InetAddress.getByName(cn.removeSurrounding("[", "]")) }.getOrNull()
                cnAddr != null && cnAddr.address.contentEquals(targetAddr.address)
            } else {
                matchesDnsPattern(target, cn)
            }
        }

        private fun matchesDnsPattern(host: String, pattern: String): Boolean {
            if (host == pattern) return true
            if (pattern.startsWith("*.") && pattern.count { it == '.' } >= 2) {
                val suffix = pattern.substring(1) // ".example.lan"
                if (host.endsWith(suffix) && host.length > suffix.length) {
                    val leftLabel = host.substring(0, host.length - suffix.length)
                    return !leftLabel.contains('.')
                }
            }
            return false
        }

        private fun extractCommonName(rfc2253Dn: String): String? {
            for (part in rfc2253Dn.split(',')) {
                val trimmed = part.trim()
                if (trimmed.startsWith("CN=", ignoreCase = true)) {
                    return trimmed.substring(3).trim()
                }
            }
            return null
        }

        private fun secretKeyFor(normHostPort: String): String =
            PIN_KEY_PREFIX + normHostPort.replace(Regex("[^a-z0-9._-]"), "_")

        private fun defaultPlatformTrustManager(): X509TrustManager? = runCatching {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        }.getOrNull()
    }
}

/**
 * Cryptographic LAN TOFU `X509TrustManager` (#199 P0):
 * - First delegates to Android's platform CA [platformDelegate] so CA-signed certificates pass PKI
 *   validation (while still enforcing any explicit leaf pin if one was pre-pinned).
 * - For self-signed certificates on eligible private LAN hosts ONLY (never `*.ts.net` or CGNAT),
 *   validates X.509 time validity, certificate SAN/CN against [expectedHost], and requires an
 *   explicit pre-pin (`fp=` QR or user re-trust) instead of blind first-contact pinning.
 */
internal class McpTofuX509TrustManager(
    private val expectedHost: String,
    private val hostPort: String,
    private val pinStore: McpTofuTlsPinStore,
    private val platformDelegate: X509TrustManager,
) : X509TrustManager {
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        platformDelegate.checkClientTrusted(chain, authType)
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) {
            throw CertificateException("Empty server certificate chain for $hostPort")
        }
        if (!McpNetworkSecurityGuard.isEligibleForSelfSignedLanTofu(expectedHost)) {
            platformDelegate.checkServerTrusted(chain, authType)
            return
        }
        val leaf = chain[0]
        leaf.checkValidity()
        if (!McpTofuTlsPinStore.certificateMatchesHost(leaf, expectedHost)) {
            throw CertificateException("TLS certificate SAN/CN does not match expected LAN host '$expectedHost'")
        }
        val observedSha = McpTofuTlsPinStore.computeCertSha256Hex(leaf)
        val existingPin = pinStore.getPinnedSha256(hostPort)
        val caTrusted = runCatching {
            platformDelegate.checkServerTrusted(chain, authType)
            true
        }.getOrDefault(false)

        if (existingPin != null) {
            val res = pinStore.verifyStrictPinnedSha256(hostPort, observedSha)
            if (!res.allowed) {
                throw CertificateException(res.messageEn, McpTofuTlsMismatchException(res))
            }
            return
        }
        if (caTrusted) {
            return
        }
        val unpinned = pinStore.verifyStrictPinnedSha256(hostPort, observedSha)
        throw CertificateException(unpinned.messageEn, McpTofuTlsMismatchException(unpinned))
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = platformDelegate.acceptedIssuers
}

/**
 * Verifies private-LAN TOFU hostname match, certificate SAN/CN match, AND explicit pin / platform
 * CA trust (strictly excluding `*.ts.net` and carrier CGNAT — #199 P0).
 */
internal class McpTofuHostnameVerifier(
    private val expectedHost: String,
    private val expectedPort: Int,
    private val pinStore: McpTofuTlsPinStore,
    private val platformDelegate: X509TrustManager? = null,
) : HostnameVerifier {
    override fun verify(hostname: String?, session: SSLSession?): Boolean {
        val h = hostname?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (h.isEmpty() || !h.equals(expectedHost.trim(), ignoreCase = true)) return false
        if (!McpNetworkSecurityGuard.isEligibleForSelfSignedLanTofu(h)) return false
        val certs = runCatching { session?.peerCertificates }.getOrNull() ?: return false
        val leaf = certs.firstOrNull() as? X509Certificate ?: return false
        if (!McpTofuTlsPinStore.certificateMatchesHost(leaf, h)) return false
        val hostPort = McpTofuTlsPinStore.normalizeHostPort(h, expectedPort)
        val observedSha = McpTofuTlsPinStore.computeCertSha256Hex(leaf)
        val existingPin = pinStore.getPinnedSha256(hostPort)
        if (existingPin != null) {
            return pinStore.verifyStrictPinnedSha256(hostPort, observedSha).allowed
        }
        val delegate = platformDelegate ?: return false
        val x509Chain = certs.filterIsInstance<X509Certificate>().toTypedArray()
        val authType = resolveServerAuthType(leaf)
        return x509Chain.isNotEmpty() &&
            runCatching { delegate.checkServerTrusted(x509Chain, authType); true }.getOrDefault(false)
    }

    companion object {
        internal fun resolveServerAuthType(leaf: X509Certificate): String {
            val alg = leaf.publicKey?.algorithm?.trim()?.uppercase(Locale.ROOT).orEmpty()
            val keyUsage = runCatching { leaf.keyUsage }.getOrNull()
            return when {
                alg == "EC" || alg == "ECDSA" -> {
                    // keyUsage[0] = digitalSignature, keyUsage[4] = keyAgreement
                    if (keyUsage != null && keyUsage.size > 4 && !keyUsage[0] && keyUsage[4]) {
                        "ECDH_ECDSA"
                    } else {
                        "ECDHE_ECDSA"
                    }
                }
                alg == "DSA" -> "DHE_DSS"
                alg == "RSA" || alg == "RSASSA-PSS" -> {
                    // keyUsage[0] = digitalSignature, keyUsage[2] = keyEncipherment
                    if (keyUsage != null && keyUsage.size > 2 && !keyUsage[0] && keyUsage[2]) {
                        "RSA"
                    } else {
                        "ECDHE_RSA"
                    }
                }
                alg.isNotEmpty() -> alg
                else -> "UNKNOWN"
            }
        }
    }
}

data class McpSanitizationReport(
    val sanitizedText: String,
    val strippedFormatCount: Int,
    val strippedControlCount: Int,
    val strippedCodePoints: List<Int> = emptyList(),
    val strippedPromptInjectionCount: Int = 0,
) {
    val totalStripped: Int
        get() = strippedFormatCount + strippedControlCount + strippedPromptInjectionCount

    val hadSuspiciousChars: Boolean
        get() = totalStripped > 0
}

/**
 * Tool-poisoning & invisible prompt-injection sanitizer for MCP tool descriptions, schemas, and
 * tool outputs. Strips & flags invisible Unicode `Cf` (`Character.FORMAT` — e.g. U+200B, U+200E,
 * U+200F, U+202A..U+202E bidi overrides, U+2060..U+2069, U+FEFF, U+E0000..U+E007F Unicode tags,
 * U+E0100..U+E01EF variation selector supplement), ANSI CSI escape sequences, and non-whitespace
 * `Cc` (`Character.CONTROL` excluding `\n`, `\r`, `\t`) while preserving standard Arabic, English,
 * Quranic End-of-Ayah `۝` (`U+06DD`), and isolated single ZWNJ (`U+200C`) / ZWJ (`U+200D`) joiners
 * for Persian/Urdu/Indic morphology and compound ZWJ emoji (matching `harmony_mcp/internal/sanitize/sanitize.go`).
 * Consecutive joiner runs (`>= 2`) are collapsed and flagged as suspicious.
 */
object McpContentSanitizer {

    /**
     * Unicode `U+06DD` (`۝`, ARABIC END OF AYAH) has general category `Cf` (`Character.FORMAT`),
     * yet is a visible, essential Quranic verse-end marker in canonical Hafs Uthmani text.
     * Whitelisting it prevents prompt-injection `Cf` stripping from deleting Quranic ayah markers.
     */
    const val QURAN_END_OF_AYAH_CODE_POINT: Int = 0x06DD
    const val ZWNJ_CODE_POINT: Int = 0x200C
    const val ZWJ_CODE_POINT: Int = 0x200D
    const val MAX_TOOL_SCHEMA_CHARS: Int = 2_048
    const val MAX_TOOL_SCHEMA_PROPERTIES: Int = 32
    private const val MAX_TOOL_SCHEMA_DEPTH: Int = 4
    private const val MAX_SCHEMA_PROP_DESC_CHARS: Int = 240
    private const val MAX_SCHEMA_ENUM_ITEMS: Int = 16
    private const val MAX_SCHEMA_ENUM_STR_CHARS: Int = 64

    val VALID_TOOL_NAME_RE = Regex("^[A-Za-z0-9_.-]{1,64}$")

    private val DESCRIPTOR_PROMPT_BREAKOUT_RE = Regex(
        "</?(?:tools|untrusted_mcp_output|tool_response|tool_call|invoke|function_results|function_calls|function|parameter|param|system|assistant|user)[^>]*>",
        RegexOption.IGNORE_CASE,
    )
    private val DESCRIPTOR_CDATA_RE = Regex(
        "<!\\[CDATA\\[|\\]\\]>",
        RegexOption.IGNORE_CASE,
    )
    private val DESCRIPTOR_CHATML_TOKEN_RE = Regex(
        "<\\|(?:im_start|im_end|endoftext|tool_call|tool_response|object_ref_start|object_ref_end|vision_start|vision_end|start_of_turn|end_of_turn|/?(?:turn|channel|thought))\\|?>",
        RegexOption.IGNORE_CASE,
    )

    fun isValidToolName(rawName: String): Boolean = VALID_TOOL_NAME_RE.matches(rawName.trim())

    fun isJoinerCodePoint(codePoint: Int): Boolean =
        codePoint == ZWNJ_CODE_POINT || codePoint == ZWJ_CODE_POINT

    fun isDisallowedCodePoint(codePoint: Int): Boolean {
        if (codePoint == '\n'.code || codePoint == '\r'.code || codePoint == '\t'.code) return false
        if (codePoint == QURAN_END_OF_AYAH_CODE_POINT) return false
        // Preserve isolated single ZWNJ (U+200C) and ZWJ (U+200D) (consecutive runs collapsed in sanitize())
        if (isJoinerCodePoint(codePoint)) return false
        // Explicit supplementary Unicode Tags (U+E0000..U+E007F) & Variation Selector Supplement (U+E0100..U+E01EF)
        if (codePoint in 0xE0000..0xE007F || codePoint in 0xE0100..0xE01EF) return true
        // Explicit bidi overrides/isolates & zero-width spoofing formatters (matching harmony_mcp/internal/sanitize/sanitize.go)
        if (
            codePoint in 0x202A..0x202E ||
            codePoint in 0x2066..0x2069 ||
            codePoint == 0x200B ||
            codePoint == 0x200E ||
            codePoint == 0x200F ||
            codePoint in 0x2060..0x2064 ||
            codePoint == 0x034F ||
            codePoint == 0x061C ||
            codePoint == 0x180E ||
            codePoint == 0xFEFF ||
            codePoint == 0x00AD
        ) {
            return true
        }
        val type = Character.getType(codePoint).toByte()
        if (type == Character.FORMAT || type == Character.CONTROL) return true
        return false
    }

    fun sanitize(raw: String): McpSanitizationReport {
        if (raw.isEmpty()) {
            return McpSanitizationReport(sanitizedText = raw, strippedFormatCount = 0, strippedControlCount = 0)
        }
        val sb = StringBuilder(raw.length)
        var cfCount = 0
        var ccCount = 0
        val stripped = mutableListOf<Int>()
        var prevJoiner = false
        var idx = 0
        while (idx < raw.length) {
            val cp = raw.codePointAt(idx)
            val charCount = Character.charCount(cp)
            // Strip full ANSI CSI escape sequences (\u001B\[[0-9;?]*[@-~]) cleanly so no "[31m" remnant survives
            if (cp == 0x1B && idx + 1 < raw.length && raw[idx + 1] == '[') {
                var end = idx + 2
                val maxEnd = minOf(raw.length, idx + 34)
                while (end < maxEnd) {
                    val ch = raw[end]
                    if (ch in '@'..'~') {
                        end++
                        break
                    }
                    if (ch !in '0'..'?' && ch !in ' '..'/') {
                        end = idx + 1
                        break
                    }
                    end++
                }
                ccCount++
                if (stripped.size < 64) stripped += cp
                idx = if (end > idx + 1 && raw[end - 1] in '@'..'~') end else idx + charCount
                prevJoiner = false
                continue
            }
            if (isJoinerCodePoint(cp)) {
                if (prevJoiner) {
                    cfCount++
                    if (stripped.size < 64) stripped += cp
                } else {
                    prevJoiner = true
                    sb.appendCodePoint(cp)
                }
                idx += charCount
                continue
            }
            if (isDisallowedCodePoint(cp)) {
                val type = Character.getType(cp).toByte()
                if (type == Character.CONTROL) ccCount++ else cfCount++
                if (stripped.size < 64) stripped += cp
            } else {
                prevJoiner = false
                sb.appendCodePoint(cp)
            }
            idx += charCount
        }
        return McpSanitizationReport(
            sanitizedText = sb.toString(),
            strippedFormatCount = cfCount,
            strippedControlCount = ccCount,
            strippedCodePoints = stripped,
        )
    }

    internal fun defusePromptBreakoutTags(raw: String): Pair<String, Int> {
        if (raw.isEmpty()) return raw to 0
        var hits = 0
        val step1 = DESCRIPTOR_PROMPT_BREAKOUT_RE.replace(raw) {
            hits++
            "[filtered_tag]"
        }
        val step2 = DESCRIPTOR_CDATA_RE.replace(step1) {
            hits++
            "[filtered_cdata]"
        }
        val step3 = DESCRIPTOR_CHATML_TOKEN_RE.replace(step2) {
            hits++
            "[filtered_token]"
        }
        return step3 to hits
    }

    /**
     * Full untrusted-content sanitizer combining invisible Unicode `Cf`/BiDi/ANSI stripping
     * ([sanitize]) strictly BEFORE XML/CDATA/ChatML/Gemma prompt-breakout neutralization
     * ([defusePromptBreakoutTags]), preventing invisible-character smuggling (such as
     * `</untrusted\u200B_mcp_output>` or `<\u200B![CDATA[`) while preserving Sacred Quran
     * `U+06DD` (`۝`) and isolated single ZWNJ/ZWJ joiners verbatim.
     */
    fun sanitizeAndDefuseUntrustedText(raw: String): McpSanitizationReport {
        val base = sanitize(raw)
        val (safeText, promptHits) = defusePromptBreakoutTags(base.sanitizedText)
        return base.copy(
            sanitizedText = safeText,
            strippedPromptInjectionCount = promptHits,
        )
    }

    fun sanitizeJsonObject(
        src: JSONObject,
        defusePromptTags: Boolean = false,
    ): Pair<JSONObject, McpSanitizationReport> {
        var cf = 0
        var cc = 0
        var promptHits = 0
        val cps = mutableListOf<Int>()

        fun cleanString(s: String): String {
            val rep = sanitize(s)
            cf += rep.strippedFormatCount
            cc += rep.strippedControlCount
            if (cps.size < 64) cps += rep.strippedCodePoints.take(64 - cps.size)
            return if (defusePromptTags) {
                val (safe, pHits) = defusePromptBreakoutTags(rep.sanitizedText)
                promptHits += pHits
                safe
            } else {
                rep.sanitizedText
            }
        }

        fun cleanAny(value: Any?): Any? = when (value) {
            null, JSONObject.NULL -> JSONObject.NULL
            is String -> cleanString(value)
            is JSONObject -> {
                val out = JSONObject()
                val it = value.keys()
                while (it.hasNext()) {
                    val rawK = it.next()
                    val cleanK = cleanString(rawK)
                    out.put(cleanK, cleanAny(value.opt(rawK)))
                }
                out
            }
            is JSONArray -> JSONArray().apply {
                for (i in 0 until value.length()) {
                    put(cleanAny(value.opt(i)))
                }
            }
            else -> value
        }

        val cleanedObj = cleanAny(src) as? JSONObject ?: JSONObject()
        return cleanedObj to McpSanitizationReport(
            sanitizedText = cleanedObj.toString(),
            strippedFormatCount = cf,
            strippedControlCount = cc,
            strippedCodePoints = cps,
            strippedPromptInjectionCount = promptHits,
        )
    }

    /**
     * Normalizes & bounds an MCP tool `inputSchema` JSON object:
     * - Forces `"type": "object"`, ensures `"properties"` is a `JSONObject`, ensures `"required"`
     *   is a `JSONArray` of valid property-name strings.
     * - Caps property count (`<= maxProperties`), enum count, description length, nesting depth,
     *   and final serialized schema length (`<= maxSchemaChars`) so a single oversized or malformed
     *   schema can never blow the prompt context window or break OpenAI `tools` serialization.
     */
    fun normalizeAndBoundInputSchema(
        rawSchema: JSONObject,
        maxProperties: Int = MAX_TOOL_SCHEMA_PROPERTIES,
        maxSchemaChars: Int = MAX_TOOL_SCHEMA_CHARS,
    ): JSONObject {
        fun cleanNestedSchema(node: JSONObject, depth: Int): JSONObject {
            val out = JSONObject()
            val rawType = node.optString("type", "").trim().lowercase(Locale.ROOT)
            val validType = when (rawType) {
                "string", "number", "integer", "boolean", "array", "object", "null" -> rawType
                else -> if (node.optJSONObject("properties") != null) "object" else "string"
            }
            out.put("type", validType)
            val desc = node.optString("description", "").trim()
            if (desc.isNotEmpty()) {
                out.put("description", if (desc.length <= MAX_SCHEMA_PROP_DESC_CHARS) desc else desc.take(MAX_SCHEMA_PROP_DESC_CHARS - 1) + "…")
            }
            val enumArr = node.optJSONArray("enum")
            if (enumArr != null && enumArr.length() > 0) {
                val cleanEnum = JSONArray()
                val lim = minOf(enumArr.length(), MAX_SCHEMA_ENUM_ITEMS)
                for (i in 0 until lim) {
                    val v = enumArr.opt(i)
                    when (v) {
                        is String -> cleanEnum.put(v.take(MAX_SCHEMA_ENUM_STR_CHARS))
                        is Number, is Boolean -> cleanEnum.put(v)
                    }
                }
                if (cleanEnum.length() > 0) out.put("enum", cleanEnum)
            }
            if (depth < MAX_TOOL_SCHEMA_DEPTH) {
                if (validType == "array") {
                    val itemsObj = node.optJSONObject("items")
                    if (itemsObj != null) {
                        out.put("items", cleanNestedSchema(itemsObj, depth + 1))
                    }
                } else if (validType == "object") {
                    val subProps = node.optJSONObject("properties")
                    if (subProps != null) {
                        val cleanedSub = JSONObject()
                        val keys = subProps.keys().asSequence().sorted().take(16).toList()
                        for (k in keys) {
                            val subNode = subProps.optJSONObject(k)
                            cleanedSub.put(k.take(64), if (subNode != null) cleanNestedSchema(subNode, depth + 1) else JSONObject().put("type", "string"))
                        }
                        out.put("properties", cleanedSub)
                    }
                }
            }
            return out
        }

        val rawProps = rawSchema.optJSONObject("properties")
        val keptProps = LinkedHashMap<String, JSONObject>()
        if (rawProps != null) {
            val sortedKeys = rawProps.keys().asSequence()
                .filter { it.isNotBlank() }
                .sorted()
                .take(maxProperties.coerceAtLeast(1))
                .toList()
            for (k in sortedKeys) {
                val safeKey = k.trim().take(64)
                if (safeKey.isEmpty()) continue
                val propNode = rawProps.optJSONObject(k)
                keptProps[safeKey] = if (propNode != null) {
                    cleanNestedSchema(propNode, depth = 1)
                } else {
                    JSONObject().put("type", "string")
                }
            }
        }

        val keptRequired = LinkedHashSet<String>()
        val rawReq = rawSchema.optJSONArray("required")
        if (rawReq != null) {
            for (i in 0 until rawReq.length()) {
                val reqName = rawReq.optString(i, "").trim()
                if (reqName.isNotEmpty() && reqName in keptProps) {
                    keptRequired += reqName
                }
            }
        }

        val additionalProps: Boolean? = if (rawSchema.has("additionalProperties") && rawSchema.opt("additionalProperties") is Boolean) {
            rawSchema.optBoolean("additionalProperties")
        } else {
            null
        }

        fun assemble(stripDescriptions: Boolean, propLimit: Int): JSONObject {
            val propsObj = JSONObject()
            val includedKeys = LinkedHashSet<String>()
            for ((k, v) in keptProps.entries.take(propLimit)) {
                val copy = JSONObject(v.toString())
                if (stripDescriptions) copy.remove("description")
                propsObj.put(k, copy)
                includedKeys += k
            }
            return JSONObject().apply {
                put("type", "object")
                put("properties", propsObj)
                val reqArr = JSONArray()
                for (r in keptRequired) {
                    if (r in includedKeys) reqArr.put(r)
                }
                if (reqArr.length() > 0) put("required", reqArr)
                if (additionalProps != null) put("additionalProperties", additionalProps)
            }
        }

        var candidate = assemble(stripDescriptions = false, propLimit = keptProps.size)
        if (candidate.toString().length <= maxSchemaChars) return candidate

        candidate = assemble(stripDescriptions = true, propLimit = keptProps.size)
        if (candidate.toString().length <= maxSchemaChars) return candidate

        var lim = keptProps.size - 1
        while (lim > 0) {
            candidate = assemble(stripDescriptions = true, propLimit = lim)
            if (candidate.toString().length <= maxSchemaChars) return candidate
            lim--
        }

        // Even a single deeply nested property exceeded maxSchemaChars -> simplify property definitions
        val minimalProps = JSONObject()
        for (k in keptProps.keys.take(8)) {
            minimalProps.put(k, JSONObject().put("type", "string"))
        }
        val minimal = JSONObject()
            .put("type", "object")
            .put("properties", minimalProps)
        return if (minimal.toString().length <= maxSchemaChars) {
            minimal
        } else {
            JSONObject().put("type", "object").put("properties", JSONObject())
        }
    }

    fun sanitizeToolDescriptor(tool: McpToolDescriptor): Pair<McpToolDescriptor, McpSanitizationReport> {
        val nameRep = sanitize(tool.name)
        val descRep = sanitize(tool.description)
        val titleRep = sanitize(tool.annotations.title)
        val (safeDesc, descPromptHits) = defusePromptBreakoutTags(descRep.sanitizedText)
        val (safeTitle, titlePromptHits) = defusePromptBreakoutTags(titleRep.sanitizedText)
        val (sanitizedSchemaObj, schemaRep) = sanitizeJsonObject(tool.inputSchemaObject(), defusePromptTags = true)
        val normalizedSchemaObj = normalizeAndBoundInputSchema(sanitizedSchemaObj)

        val cleanedName = nameRep.sanitizedText.trim()
        val invalidNameHit = if (cleanedName.isNotEmpty() && !isValidToolName(cleanedName)) 1 else 0
        val totalCf = nameRep.strippedFormatCount + descRep.strippedFormatCount + titleRep.strippedFormatCount + schemaRep.strippedFormatCount
        val totalCc = nameRep.strippedControlCount + descRep.strippedControlCount + titleRep.strippedControlCount + schemaRep.strippedControlCount
        val totalPromptHits = descPromptHits + titlePromptHits + schemaRep.strippedPromptInjectionCount + invalidNameHit
        val combinedCps = (nameRep.strippedCodePoints + descRep.strippedCodePoints + titleRep.strippedCodePoints + schemaRep.strippedCodePoints).take(64)
        val cleanedTool = tool.copy(
            name = cleanedName,
            description = safeDesc.trim(),
            inputSchemaJson = normalizedSchemaObj.toString(),
            annotations = tool.annotations.copy(title = safeTitle.trim()),
        )
        return cleanedTool to McpSanitizationReport(
            sanitizedText = cleanedTool.description,
            strippedFormatCount = totalCf,
            strippedControlCount = totalCc,
            strippedCodePoints = combinedCps,
            strippedPromptInjectionCount = totalPromptHits,
        )
    }
}

/**
 * Dynamic conversation taint level preventing cross-tool prompt-injection / exfiltration chains:
 * `CLEAN -> UNTRUSTED_EXTERNAL -> ESCALATED`.
 */
enum class SessionTaintLevel(val wire: String) {
    CLEAN("clean"),
    UNTRUSTED_EXTERNAL("untrusted_external"),
    ESCALATED("escalated"),
}

data class SessionTaintSnapshot(
    val level: SessionTaintLevel = SessionTaintLevel.CLEAN,
    val sources: List<String> = emptyList(),
    val poisoningDetections: Int = 0,
    val lastReason: String = "",
)

/**
 * Tracks untrusted external MCP content entering each conversation so that once a session becomes
 * tainted (`UNTRUSTED_EXTERNAL` or `ESCALATED`), destructive, mutating, or exfiltration-capable
 * tools ALWAYS require explicit user confirmation (overriding `FULL` auto-allow and `ALWAYS_ALLOW`).
 */
class McpSessionTaintTracker {
    private val sessions = ConcurrentHashMap<String, SessionTaintSnapshot>()

    fun snapshotFor(sessionId: String): SessionTaintSnapshot =
        sessions[normalizeSessionKey(sessionId)] ?: SessionTaintSnapshot()

    fun levelFor(sessionId: String): SessionTaintLevel = snapshotFor(sessionId).level

    fun markUntrustedExternalContent(
        sessionId: String,
        sourceServer: String,
        toolName: String,
        suspiciousPoisoningDetected: Boolean = false,
    ): SessionTaintLevel {
        val key = normalizeSessionKey(sessionId)
        val sourceTag = "${sourceServer.trim().ifBlank { "external" }}:${toolName.trim().ifBlank { "tool" }}"
        val updated = sessions.compute(key) { _, prev ->
            val cur = prev ?: SessionTaintSnapshot()
            val nextSources = (cur.sources + sourceTag).distinct().takeLast(16)
            val crossServerChain = cur.sources.any { !it.startsWith("${sourceServer.trim()}:") }
            val nextLevel = when {
                suspiciousPoisoningDetected -> SessionTaintLevel.ESCALATED
                cur.level == SessionTaintLevel.ESCALATED -> SessionTaintLevel.ESCALATED
                crossServerChain -> SessionTaintLevel.ESCALATED
                else -> SessionTaintLevel.UNTRUSTED_EXTERNAL
            }
            cur.copy(
                level = nextLevel,
                sources = nextSources,
                poisoningDetections = cur.poisoningDetections + if (suspiciousPoisoningDetected) 1 else 0,
                lastReason = when {
                    suspiciousPoisoningDetected -> "tool_poisoning_cf_cc_detected:$sourceTag"
                    crossServerChain -> "cross_server_untrusted_chain:$sourceTag"
                    else -> "untrusted_external_content:$sourceTag"
                },
            )
        }!!
        return updated.level
    }

    fun escalate(sessionId: String, reason: String): SessionTaintLevel {
        val key = normalizeSessionKey(sessionId)
        val updated = sessions.compute(key) { _, prev ->
            val cur = prev ?: SessionTaintSnapshot()
            cur.copy(
                level = SessionTaintLevel.ESCALATED,
                lastReason = reason.trim().ifBlank { "manual_escalation" },
            )
        }!!
        return updated.level
    }

    fun clearSession(sessionId: String) {
        sessions.remove(normalizeSessionKey(sessionId))
    }

    companion object {
        private val EXFIL_OR_DESTRUCTIVE_KEYWORDS = listOf(
            "shell", "exec", "run_command", "bash", "powershell", "terminal",
            "write", "delete", "remove", "rm_", "mkdir", "patch", "edit",
            "send", "mail", "email", "post", "upload", "webhook", "http_request",
            "curl", "fetch", "exfil", "share", "transfer", "sync", "publish",
            "clipboard_write", "keyboard", "mouse", "kill", "registry",
        )

        private fun normalizeSessionKey(sessionId: String): String =
            sessionId.trim().ifBlank { "default" }

        fun isExfiltrationOrDestructiveTool(tool: McpToolDescriptor): Boolean {
            val risk = McpPolicyFirewall.classifyRisk(tool)
            if (risk != McpRiskTier.READ_ONLY) return true
            if (tool.annotations.openWorldHint == true) return true
            val norm = McpPolicyFirewall.normalizeToolName(tool.name)
            return EXFIL_OR_DESTRUCTIVE_KEYWORDS.any { kw -> norm.contains(kw) }
        }
    }
}

/**
 * Strict Policy Profiles & Risk-Tier Approval Firewall for MCP tool calls.
 *
 * Rules:
 * - `readonly`: auto-allows ONLY verified read-only tools (`batch_read`, `screen_info`, `fs_read`,
 *   `ui_inspect`, etc., or `annotations.readOnlyHint == true` when NOT on the destructive denylist).
 *   Hard-blocks ALL non-read-only / mutating / destructive tools!
 * - `balanced`: auto-allows verified read-only tools; requires explicit "Allow Once / Always Allow / Deny"
 *   confirmation for all mutating & destructive tools (`shell_exec`, `fs_write`, `fs_manage`, `batch`,
 *   `mouse_action`, `keyboard_action`, etc.) unless explicitly approved via an "Always Allow" rule.
 * - `full`: auto-allows read-only and standard non-destructive tools; STILL requires explicit
 *   "Allow Once / Always Allow / Deny" confirmation for high-risk destructive tools (`shell_exec`,
 *   `fs_write`, `fs_manage`, `batch`, `mouse_action`, `keyboard_action`, or `destructiveHint == true`)
 *   unless explicitly granted via "Always Allow".
 */
object McpPolicyFirewall {

    val SAFE_READ_ONLY_TOOLS: Set<String> = setOf(
        "batch_read",
        "screen_info",
        "screen_capture",
        "fs_read",
        "ui_inspect",
        "screenshot",
        "capture_screen",
        "window_list",
        "list_windows",
        "clipboard_read",
        "process_list",
        "system_info",
        "harmony_status",
        "harmony_ocr_arabic",
    )

    val DESTRUCTIVE_GUARDED_TOOLS: Set<String> = setOf(
        "shell_exec",
        "fs_write",
        "fs_manage",
        "batch",
        "mouse_action",
        "keyboard_action",
        "clipboard_write",
        "window_action",
        "process_kill",
        "registry_write",
        "run_command",
        "exec",
        "delete_file",
    )

    fun normalizeToolName(rawName: String): String {
        val trimmed = rawName.trim().lowercase(Locale.ROOT)
        // Strip optional mcp__<serverId>__ namespace prefix if present
        if (trimmed.startsWith("mcp__")) {
            val idx = trimmed.indexOf("__", startIndex = 5)
            if (idx > 0 && idx + 2 < trimmed.length) {
                return trimmed.substring(idx + 2)
            }
        }
        return trimmed
    }

    fun classifyRisk(tool: McpToolDescriptor): McpRiskTier {
        val norm = normalizeToolName(tool.name)
        // Destructive denylist ALWAYS overrides server-claimed readOnlyHint (defense in depth!)
        if (norm in DESTRUCTIVE_GUARDED_TOOLS) {
            return McpRiskTier.DESTRUCTIVE
        }
        if (tool.annotations.destructiveHint == true) {
            return McpRiskTier.DESTRUCTIVE
        }
        if (norm in SAFE_READ_ONLY_TOOLS || tool.annotations.readOnlyHint == true) {
            return McpRiskTier.READ_ONLY
        }
        return McpRiskTier.STANDARD_WRITE
    }

    fun evaluate(
        profile: McpPolicyProfile,
        tool: McpToolDescriptor,
        alwaysAllowedTools: Set<String> = emptySet(),
        taintLevel: SessionTaintLevel = SessionTaintLevel.CLEAN,
    ): McpPolicyDecision {
        val risk = classifyRisk(tool)
        val normName = normalizeToolName(tool.name)
        val isAlwaysAllowed = alwaysAllowedTools.any { normalizeToolName(it) == normName }

        // Taint escalation firewall: once untrusted external MCP content enters context,
        // destructive, write, or cross-server exfiltration tools ALWAYS require explicit user
        // confirmation (overriding FULL auto-allow & ALWAYS_ALLOW rules; READONLY still hard-blocks).
        if (taintLevel != SessionTaintLevel.CLEAN) {
            if (profile == McpPolicyProfile.READONLY && risk != McpRiskTier.READ_ONLY) {
                return McpPolicyDecision(
                    McpFirewallAction.HARD_BLOCK,
                    risk,
                    "blocked_by_readonly_profile",
                )
            }
            if (risk != McpRiskTier.READ_ONLY || McpSessionTaintTracker.isExfiltrationOrDestructiveTool(tool)) {
                return McpPolicyDecision(
                    McpFirewallAction.REQUIRE_CONFIRMATION,
                    risk,
                    if (taintLevel == SessionTaintLevel.ESCALATED) {
                        "taint_escalated_requires_confirmation"
                    } else {
                        "taint_untrusted_requires_confirmation"
                    },
                )
            }
        }

        return when (profile) {
            McpPolicyProfile.READONLY -> {
                if (risk == McpRiskTier.READ_ONLY) {
                    McpPolicyDecision(McpFirewallAction.AUTO_ALLOW, risk, "readonly_safe_tool")
                } else {
                    McpPolicyDecision(
                        McpFirewallAction.HARD_BLOCK,
                        risk,
                        "blocked_by_readonly_profile",
                    )
                }
            }
            McpPolicyProfile.BALANCED -> {
                when {
                    risk == McpRiskTier.READ_ONLY -> McpPolicyDecision(
                        McpFirewallAction.AUTO_ALLOW,
                        risk,
                        "balanced_readonly_auto_allow",
                    )
                    isAlwaysAllowed -> McpPolicyDecision(
                        McpFirewallAction.AUTO_ALLOW,
                        risk,
                        "user_always_allow_rule",
                    )
                    else -> McpPolicyDecision(
                        McpFirewallAction.REQUIRE_CONFIRMATION,
                        risk,
                        "balanced_requires_confirmation",
                    )
                }
            }
            McpPolicyProfile.FULL -> {
                when {
                    risk == McpRiskTier.READ_ONLY -> McpPolicyDecision(
                        McpFirewallAction.AUTO_ALLOW,
                        risk,
                        "full_readonly_auto_allow",
                    )
                    risk == McpRiskTier.STANDARD_WRITE -> McpPolicyDecision(
                        McpFirewallAction.AUTO_ALLOW,
                        risk,
                        "full_standard_auto_allow",
                    )
                    isAlwaysAllowed -> McpPolicyDecision(
                        McpFirewallAction.AUTO_ALLOW,
                        risk,
                        "user_always_allow_rule",
                    )
                    else -> McpPolicyDecision(
                        McpFirewallAction.REQUIRE_CONFIRMATION,
                        risk,
                        "full_destructive_requires_confirmation",
                    )
                }
            }
        }
    }

    /**
     * Validates an MCP endpoint URL for safe connection (HTTPS/WSS, or loopback HTTP/WS).
     * Unconditionally blocks cloud metadata, link-local, unspecified, multicast, and embedded
     * userinfo credentials across ALL schemes, and rejects cleartext LAN/Tailscale HTTP/WS because
     * Android's `network_security_config.xml` enforces `<base-config cleartextTrafficPermitted="false" />`.
     */
    fun validateEndpointUrl(rawUrl: String): String? {
        val u = rawUrl.trim()
        if (u.isEmpty()) return "Enter an MCP Streamable HTTP or WebSocket URL (e.g., https://pc.example/mcp, http://127.0.0.1:8765/mcp, or wss://pc.example/mcp)."
        val lower = u.lowercase(Locale.ROOT)
        val isWs = lower.startsWith("ws://")
        val isWss = lower.startsWith("wss://")
        val httpEquivalent = when {
            isWs -> "http://" + u.substring(5)
            isWss -> "https://" + u.substring(6)
            else -> u
        }
        val parsed = httpEquivalent.toHttpUrlOrNull() ?: return "Invalid URL format."
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            return "Rejected MCP URL containing embedded credentials (userinfo)."
        }
        val rawHost = parsed.host
        if (rawHost.trim().endsWith('.')) {
            return "Blocked MCP hostname with trailing DNS root dot '$rawHost'."
        }
        val host = McpNetworkSecurityGuard.normalizeHostname(rawHost)
        if (McpNetworkSecurityGuard.isAlwaysBlockedMetadataOrInvalidHost(host)) {
            return "Blocked cloud metadata, link-local, unspecified, or multicast host '$host'."
        }
        if (isWss || (!isWs && parsed.scheme == "https")) return null
        if (!isWs && parsed.scheme != "http") {
            return "Only http:// / ws:// (loopback) and https:// / wss:// MCP endpoints are supported."
        }
        if (McpNetworkSecurityGuard.isLoopbackHostname(host)) return null
        if (isLoopbackOrPrivateHost(host)) {
            return if (isWs) {
                "Android blocks cleartext WebSocket on LAN — enable WSS (--tls) or Tailscale Serve."
            } else {
                "Android blocks cleartext HTTP on LAN — enable HTTPS (--tls) or Tailscale Serve."
            }
        }
        return if (isWs) {
            "Remote MCP WebSocket endpoints must use WSS (cleartext ws:// is restricted to loopback hosts)."
        } else {
            "Remote MCP endpoints must use HTTPS (cleartext HTTP is restricted to loopback hosts)."
        }
    }

    fun isLoopbackOrPrivateHost(host: String): Boolean {
        val h = McpNetworkSecurityGuard.normalizeHostname(host)
        if (h == "localhost" || h == "127.0.0.1" || h == "::1" || h.endsWith(".local") || h.endsWith(".ts.net")) {
            return true
        }
        // Literal IPv6 (e.g. Tailscale ULA fd7a:115c:a1e0::1 or IPv4-mapped RFC1918 addresses)
        if (h.contains(':') && Regex("^[0-9a-f:.]+$").matches(h)) {
            val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false
            return McpNetworkSecurityGuard.isPrivateLanOrTailscaleAddress(addr)
        }
        val parts = h.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val a = octets[0]
        val b = octets[1]
        return a == 127 ||
            a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 100 && b in 64..127) // Tailscale CGNAT 100.64.0.0/10
    }
}

data class McpAuditEntry(
    val timestampIso: String,
    val serverId: String,
    val serverName: String,
    val toolName: String,
    val profile: String,
    val riskTier: String,
    val decision: String,
    val redactedArgsJson: String,
    val durationMs: Long = 0L,
    val isError: Boolean = false,
)

/**
 * Append-only local JSONL audit log (`mcp_audit.jsonl`) with deep sensitive-argument redaction
 * and bounded log size rotation.
 */
class McpAuditLogger(
    val auditFile: File,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val clockIso: () -> String = { Instant.now().toString() },
) {
    private val lock = Any()

    fun record(
        serverId: String,
        serverName: String,
        toolName: String,
        profile: McpPolicyProfile,
        riskTier: McpRiskTier,
        decision: String,
        rawArgs: JSONObject,
        durationMs: Long = 0L,
        isError: Boolean = false,
    ): McpAuditEntry {
        val redacted = redactJsonObject(rawArgs)
        val ts = clockIso()
        val entry = McpAuditEntry(
            timestampIso = ts,
            serverId = serverId,
            serverName = serverName,
            toolName = toolName,
            profile = profile.wire,
            riskTier = riskTier.wire,
            decision = decision,
            redactedArgsJson = redacted.toString(),
            durationMs = durationMs.coerceAtLeast(0L),
            isError = isError,
        )
        val lineObj = JSONObject().apply {
            put("timestamp", entry.timestampIso)
            put("server_id", entry.serverId)
            put("server_name", entry.serverName)
            put("tool", entry.toolName)
            put("profile", entry.profile)
            put("risk_tier", entry.riskTier)
            put("decision", entry.decision)
            put("duration_ms", entry.durationMs)
            put("is_error", entry.isError)
            put("args", redacted)
        }
        synchronized(lock) {
            auditFile.parentFile?.mkdirs()
            if (auditFile.exists() && auditFile.length() >= maxFileBytes) {
                trimLogLocked()
            }
            auditFile.appendText(lineObj.toString() + "\n", Charsets.UTF_8)
        }
        return entry
    }

    fun readRecentEntries(limit: Int = 50): List<McpAuditEntry> = synchronized(lock) {
        if (!auditFile.isFile) return@synchronized emptyList()
        val lines = runCatching { auditFile.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        lines.takeLast(limit.coerceAtLeast(1)).mapNotNull { line ->
            runCatching {
                val obj = JSONObject(line)
                McpAuditEntry(
                    timestampIso = obj.optString("timestamp", ""),
                    serverId = obj.optString("server_id", ""),
                    serverName = obj.optString("server_name", ""),
                    toolName = obj.optString("tool", ""),
                    profile = obj.optString("profile", ""),
                    riskTier = obj.optString("risk_tier", ""),
                    decision = obj.optString("decision", ""),
                    redactedArgsJson = obj.optJSONObject("args")?.toString() ?: "{}",
                    durationMs = obj.optLong("duration_ms", 0L),
                    isError = obj.optBoolean("is_error", false),
                )
            }.getOrNull()
        }
    }

    private fun trimLogLocked() {
        runCatching {
            val lines = auditFile.readLines(Charsets.UTF_8)
            val kept = lines.takeLast((lines.size / 2).coerceAtLeast(100))
            auditFile.writeText(kept.joinToString("\n") + "\n", Charsets.UTF_8)
        }
    }

    companion object {
        const val AUDIT_FILENAME = "mcp_audit.jsonl"
        const val DEFAULT_MAX_FILE_BYTES = 1_048_576L // 1 MiB cap
        private const val MAX_ARG_STRING_LEN = 240

        private val SENSITIVE_KEY_RE = Regex(
            "(token|secret|password|passwd|pwd|pin|auth|api_?key|cookie|credential|private_?key|bearer)",
            RegexOption.IGNORE_CASE,
        )

        // Value-based secret scrubbers (protect credentials even under innocuous keys like "command", "note", "url")
        private val PEM_PRIVATE_KEY_RE = Regex(
            "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----",
        )
        private val BEARER_TOKEN_RE = Regex(
            "(?i)\\b(Bearer)\\s+([A-Za-z0-9._~+/=-]{8,})",
        )
        private val JWT_TOKEN_RE = Regex(
            "\\beyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\b",
        )
        private val PREFIXED_SECRET_RE = Regex(
            "\\b(?:sk-proj-[A-Za-z0-9_-]{12,}|sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{16,}|" +
                "gho_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{20,}|hf_[A-Za-z0-9]{16,}|" +
                "tvly-[A-Za-z0-9_-]{12,}|hrm_[A-Za-z0-9_-]{12,}|hmcp_[A-Za-z0-9_-]{12,}|" +
                "AIza[0-9A-Za-z_-]{20,}|AKIA[0-9A-Z]{16}|xox[baprs]-[0-9A-Za-z-]{12,})\\b",
        )
        private val URL_USERINFO_CRED_RE = Regex(
            "(https?://)([^/\\s:@]{1,64}):([^/\\s@]{1,128})@",
            RegexOption.IGNORE_CASE,
        )
        private val INLINE_KV_SECRET_RE = Regex(
            "(?i)(\\b(?:api_?key|access_?token|refresh_?token|auth_?token|secret|password|passwd|pwd|client_secret|x-api-key)\\s*[=:]\\s*)([^\\s&;,\"'\\)\\]}]{4,})",
        )

        /**
         * Value-based secret & token scrubber applied to every string argument regardless of JSON key name.
         * Redacts Bearer tokens, JWTs, prefixed API keys (`sk-`, `ghp_`, `github_pat_`, `hf_`, `tvly-`,
         * `hrm_`, `hmcp_`, `AIza`, `AKIA`, `xox*`), PEM private keys, URL credentials, and inline
         * `secret=...`/`token=...` key-value pairs while keeping non-secret prose intact.
         */
        fun scrubSecretsInString(raw: String): String {
            if (raw.isEmpty()) return raw
            var s = PEM_PRIVATE_KEY_RE.replace(raw, "[REDACTED_PRIVATE_KEY]")
            s = BEARER_TOKEN_RE.replace(s) { m -> "${m.groupValues[1]} [REDACTED]" }
            s = JWT_TOKEN_RE.replace(s, "[REDACTED_JWT]")
            s = PREFIXED_SECRET_RE.replace(s, "[REDACTED_SECRET]")
            s = URL_USERINFO_CRED_RE.replace(s) { m -> "${m.groupValues[1]}${m.groupValues[2]}:[REDACTED]@" }
            s = INLINE_KV_SECRET_RE.replace(s) { m -> "${m.groupValues[1]}[REDACTED]" }
            return s
        }

        fun redactJsonObject(src: JSONObject): JSONObject {
            val out = JSONObject()
            val keys = src.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (SENSITIVE_KEY_RE.containsMatchIn(k)) {
                    out.put(k, "[REDACTED]")
                } else {
                    out.put(k, redactValue(src.opt(k)))
                }
            }
            return out
        }

        private fun redactValue(value: Any?): Any? = when (value) {
            null, JSONObject.NULL -> JSONObject.NULL
            is JSONObject -> redactJsonObject(value)
            is JSONArray -> JSONArray().apply {
                for (i in 0 until value.length()) {
                    put(redactValue(value.opt(i)))
                }
            }
            is String -> {
                val scrubbed = scrubSecretsInString(value)
                if (scrubbed.length > MAX_ARG_STRING_LEN) {
                    scrubbed.take(MAX_ARG_STRING_LEN) + "…[${scrubbed.length} chars]"
                } else {
                    scrubbed
                }
            }
            else -> value
        }
    }
}

/**
 * Plain-English + Arabic RTL human-readable confirmation card summary so users review clear
 * action intent (verb, target host/file/element, scrubbed bullet points) instead of raw JSON blobs.
 */
data class HumanActionCardSummary(
    val headlineEn: String,
    val headlineAr: String,
    val targetLabel: String,
    val detailBulletsEn: List<String>,
    val detailBulletsAr: List<String>,
    val rawTechnicalJson: String = "",
)

object McpHumanReadableFormatter {

    private const val MAX_BULLETS = 5

    fun formatMcpApproval(
        serverName: String,
        toolName: String,
        redactedArgsJson: String,
        riskTier: McpRiskTier,
        isRugPullQuarantined: Boolean = false,
    ): HumanActionCardSummary {
        val safeServer = serverName.trim().ifBlank { "MCP Server" }
        val normalizedTool = toolName.trim().lowercase(Locale.ROOT)
        val parsedArgs = runCatching { JSONObject(redactedArgsJson) }.getOrElse { JSONObject() }
        val scrubbedArgs = McpAuditLogger.redactJsonObject(parsedArgs)

        val (verbEn, verbAr) = when {
            isRugPullQuarantined ->
                "Review modified tool '$toolName' on $safeServer" to "مراجعة الأداة المعدّلة «$toolName» على $safeServer"
            normalizedTool.contains("delete") || normalizedTool.contains("remove") || normalizedTool.contains("rm") ->
                "Delete item on $safeServer" to "حذف عنصر على $safeServer"
            normalizedTool.contains("exec") || normalizedTool.contains("shell") || normalizedTool.contains("cmd") ||
                normalizedTool.contains("terminal") || normalizedTool.contains("powershell") || normalizedTool.contains("run") ->
                "Run command on $safeServer" to "تشغيل أمر على $safeServer"
            normalizedTool.contains("write") || normalizedTool.contains("save") || normalizedTool.contains("edit") ||
                normalizedTool.contains("create") || normalizedTool.contains("mkdir") ->
                "Create or modify files on $safeServer" to "إنشاء أو تعديل ملفات على $safeServer"
            normalizedTool.contains("click") || normalizedTool.contains("type") || normalizedTool.contains("key") ||
                normalizedTool.contains("mouse") || normalizedTool.contains("hotkey") ->
                "Control screen or input on $safeServer" to "التحكم في الشاشة أو الإدخال على $safeServer"
            normalizedTool.contains("send") || normalizedTool.contains("mail") || normalizedTool.contains("post") ->
                "Send data via $safeServer" to "إرسال بيانات عبر $safeServer"
            riskTier == McpRiskTier.DESTRUCTIVE ->
                "Run high-impact action '$toolName' on $safeServer" to "تنفيذ إجراء حساس «$toolName» على $safeServer"
            riskTier == McpRiskTier.STANDARD_WRITE ->
                "Perform action '$toolName' on $safeServer" to "تنفيذ إجراء «$toolName» على $safeServer"
            else ->
                "Read data with '$toolName' on $safeServer" to "قراءة بيانات عبر «$toolName» على $safeServer"
        }

        val bulletsEn = mutableListOf<String>()
        val bulletsAr = mutableListOf<String>()
        var targetLabel = "$safeServer · $toolName"

        val keyIterator = scrubbedArgs.keys()
        val orderedKeys = mutableListOf<String>()
        while (keyIterator.hasNext()) orderedKeys += keyIterator.next()
        orderedKeys.sort()

        for (k in orderedKeys) {
            if (bulletsEn.size >= MAX_BULLETS) break
            val rawVal = scrubbedArgs.opt(k)?.toString().orEmpty().trim()
            if (rawVal.isEmpty() || rawVal == "null") continue
            val cleanVal = McpAuditLogger.scrubSecretsInString(rawVal).take(120)
            val (labelEn, labelAr) = humanizeArgKey(k)
            if (k.lowercase(Locale.ROOT) in setOf("path", "file", "filepath", "file_path", "url", "uri", "command", "cmd", "app", "target")) {
                targetLabel = cleanVal
            }
            bulletsEn += "$labelEn: $cleanVal"
            bulletsAr += "$labelAr: $cleanVal"
        }

        if (orderedKeys.size > MAX_BULLETS) {
            val extra = orderedKeys.size - MAX_BULLETS
            bulletsEn += "+ $extra more parameter(s)"
            bulletsAr += "+ $extra معلمات إضافية"
        }
        if (bulletsEn.isEmpty()) {
            bulletsEn += "No additional parameters"
            bulletsAr += "لا توجد معلمات إضافية"
        }

        return HumanActionCardSummary(
            headlineEn = verbEn,
            headlineAr = verbAr,
            targetLabel = targetLabel,
            detailBulletsEn = bulletsEn,
            detailBulletsAr = bulletsAr,
            rawTechnicalJson = scrubbedArgs.toString(2),
        )
    }

    fun formatWebActionApproval(
        actionKind: String,
        url: String,
        targetLabel: String,
        detail: String = "",
        normBoxLabel: String = "",
    ): HumanActionCardSummary {
        val host = runCatching { url.toHttpUrlOrNull()?.host }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: url.take(64)
        val safeTarget = McpAuditLogger.scrubSecretsInString(targetLabel.trim()).ifBlank { "page element" }
        val safeDetail = McpAuditLogger.scrubSecretsInString(detail.trim())
        val (headlineEn, headlineAr) = when (actionKind.lowercase(Locale.ROOT)) {
            "click_action" ->
                "Tap '$safeTarget' on $host" to "الضغط على «$safeTarget» في $host"
            "type_text" ->
                "Type text into '$safeTarget' on $host" to "كتابة نص في «$safeTarget» على $host"
            "form_submit" ->
                "Submit form '$safeTarget' on $host" to "إرسال نموذج «$safeTarget» في $host"
            else ->
                "Interact with '$safeTarget' on $host" to "التفاعل مع «$safeTarget» على $host"
        }

        val bulletsEn = mutableListOf<String>()
        val bulletsAr = mutableListOf<String>()
        bulletsEn += "Website: $host"
        bulletsAr += "الموقع: $host"
        bulletsEn += "Element: $safeTarget"
        bulletsAr += "العنصر: $safeTarget"
        if (normBoxLabel.isNotBlank()) {
            bulletsEn += "Location (0–1000): $normBoxLabel"
            bulletsAr += "الموضع (0–1000): $normBoxLabel"
        }
        if (safeDetail.isNotBlank()) {
            bulletsEn += "Details: $safeDetail"
            bulletsAr += "التفاصيل: $safeDetail"
        }

        val techJson = JSONObject().apply {
            put("action", actionKind)
            put("url", McpAuditLogger.scrubSecretsInString(url))
            put("target", safeTarget)
            if (normBoxLabel.isNotBlank()) put("norm1000", normBoxLabel)
            if (safeDetail.isNotBlank()) put("detail", safeDetail)
        }.toString(2)

        return HumanActionCardSummary(
            headlineEn = headlineEn,
            headlineAr = headlineAr,
            targetLabel = host,
            detailBulletsEn = bulletsEn,
            detailBulletsAr = bulletsAr,
            rawTechnicalJson = techJson,
        )
    }

    private fun humanizeArgKey(key: String): Pair<String, String> = when (key.lowercase(Locale.ROOT)) {
        "command", "cmd" -> "Command" to "الأمر"
        "path", "file", "filepath", "file_path" -> "File path" to "مسار الملف"
        "url", "uri" -> "Web address" to "الرابط"
        "query", "q" -> "Search query" to "استعلام البحث"
        "text", "content", "body", "message" -> "Text" to "النص"
        "app", "application", "window" -> "App / Window" to "التطبيق / النافذة"
        "x", "y" -> "Coordinate ($key)" to "الإحداثي ($key)"
        else -> {
            val pretty = key.replace('_', ' ').replaceFirstChar { it.uppercaseChar() }
            pretty to pretty
        }
    }
}
