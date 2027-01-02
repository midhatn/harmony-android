// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class AgentMode(val label: String, val shortLabel: String) {
    OFF("Off", ""),
    WEB_SEARCH("Web Search", "Web Search"),
    DEEP_RESEARCH("Deep Research", "Deep Research"),
    SERIAL_TEAM("Agent Team", "Agent Team");
}

enum class AgentStepStatus {
    PENDING,
    RUNNING,
    DONE,
    FAILED,
}

@Immutable
data class AgentStep(
    val id: String,
    val title: String,
    val detail: String = "",
    val status: AgentStepStatus = AgentStepStatus.PENDING,
    val progressFraction: Float? = null,
    val previewBytes: ByteArray? = null,
    val leaseBadge: String = "",
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AgentStep) return false
        return id == other.id &&
            title == other.title &&
            detail == other.detail &&
            status == other.status &&
            progressFraction == other.progressFraction &&
            (previewBytes contentEquals other.previewBytes) &&
            leaseBadge == other.leaseBadge
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + detail.hashCode()
        result = 31 * result + status.hashCode()
        result = 31 * result + (progressFraction?.hashCode() ?: 0)
        result = 31 * result + (previewBytes?.contentHashCode() ?: 0)
        result = 31 * result + leaseBadge.hashCode()
        return result
    }
}

@Immutable
data class WebSource(
    val index: Int,
    val title: String,
    val url: String,
    val domain: String,
    val snippet: String,
    val extractedText: String = "",
    val provider: String = "",
)

enum class TavilyStatusAction {
    SUCCESS,
    INVALID_KEY,
    RATE_LIMITED,
    QUOTA_EXCEEDED,
    TRANSIENT_ERROR,
}

data class TavilyHttpClassification(
    val action: TavilyStatusAction,
    val shouldFallbackInAuto: Boolean,
    val userNotice: String,
    val cooldownMs: Long = 0L,
)

data class TavilySearchResponse(
    val sources: List<WebSource>,
    val responseTimeSec: Double? = null,
    val creditsUsed: Int? = null,
    val httpCode: Int = 200,
    val errorNotice: String = "",
)

data class TavilyExtractResponse(
    val extracted: Map<String, String>,
    val failedUrls: Map<String, String>,
    val responseTimeSec: Double? = null,
    val httpCode: Int = 200,
    val errorNotice: String = "",
)

data class HybridSearchOutcome(
    val sources: List<WebSource>,
    val activeProvider: String,
    val notice: String = "",
    val errorMessage: String = "",
)

data class ExtractedPage(
    val title: String,
    val excerpt: String,
    val cleanText: String,
)

/**
 * Clean-room recency window detected from bilingual EN + Arabic queries for backend search
 * date-window injection (`df=d|w|m`, `tbs=qdr:d|w|m`, `time_range=day|week|month`).
 */
enum class WebSearchFreshnessWindow(
    val ddgDfParam: String,
    val googleTbsParam: String,
    val searxngTimeRange: String,
    val tavilyTimeRange: String,
    val labelEn: String,
) {
    NONE("", "", "", "", ""),
    DAY("d", "qdr:d", "day", "day", "past 24 hours"),
    WEEK("w", "qdr:w", "week", "week", "past week"),
    MONTH("m", "qdr:m", "month", "month", "past month"),
}

/**
 * Bilingual EN + Arabic query recency classifier and post-truncation date guardrail builder.
 * Only activates on explicit time-sensitive queries so evergreen knowledge lookups are never
 * over-filtered.
 */
object WebSearchFreshness {
    private val DAY_EN_RE = Regex(
        """(?i)\b(?:today(?:'s)?|tonight|right\s+now|breaking(?:\s+news)?|live\s+(?:score|updates?|results?)|past\s+24\s+hours?|last\s+24\s+hours?|yesterday(?:'s)?)\b""",
    )
    private val DAY_AR_RE = Regex(
        """(?:^|[\s،,.؟!])(?:اليوم|الآن|الان|الليلة|عاجل|أخبار\s+اليوم|اخبار\s+اليوم|آخر\s+الأخبار|اخر\s+الاخبار|أمس|امس|البارحة)(?:$|[\s،,.؟!])""",
    )
    private val WEEK_EN_RE = Regex(
        """(?i)\b(?:this\s+week|past\s+week|last\s+week|latest|recent|recently|newest|current\s+news|news|headlines|trending)\b""",
    )
    private val WEEK_AR_RE = Regex(
        """(?:^|[\s،,.؟!])(?:هذا\s+الأسبوع|هذا\s+الاسبوع|الأسبوع\s+الماضي|الاسبوع\s+الماضي|الأحدث|الاحدث|حديثا|حديثاً|مؤخرا|مؤخراً|أخبار|اخبار|مستجدات|عناوين\s+الأخبار|عناوين\s+الاخبار)(?:$|[\s،,.؟!])""",
    )
    private val MONTH_EN_RE = Regex(
        """(?i)\b(?:this\s+month|past\s+month|last\s+month)\b""",
    )
    private val MONTH_AR_RE = Regex(
        """(?:^|[\s،,.؟!])(?:هذا\s+الشهر|الشهر\s+الماضي)(?:$|[\s،,.؟!])""",
    )
    private val NEWS_INTENT_RE = Regex(
        """(?i)\b(?:news|breaking|headlines|announcement|update|updates)\b|أخبار|اخبار|عاجل|مستجدات""",
    )

    fun detect(query: String): WebSearchFreshnessWindow {
        val clean = query.trim()
        if (clean.isEmpty()) return WebSearchFreshnessWindow.NONE
        if (DAY_EN_RE.containsMatchIn(clean) || DAY_AR_RE.containsMatchIn(clean)) {
            return WebSearchFreshnessWindow.DAY
        }
        if (WEEK_EN_RE.containsMatchIn(clean) || WEEK_AR_RE.containsMatchIn(clean)) {
            return WebSearchFreshnessWindow.WEEK
        }
        if (MONTH_EN_RE.containsMatchIn(clean) || MONTH_AR_RE.containsMatchIn(clean)) {
            return WebSearchFreshnessWindow.MONTH
        }
        return WebSearchFreshnessWindow.NONE
    }

    fun isNewsQuery(query: String): Boolean = NEWS_INTENT_RE.containsMatchIn(query)

    /**
     * Appended strictly AFTER retrieved web source truncation so stale search snippets are never
     * misreported as breaking/today's news.
     */
    fun buildFreshnessGuardrail(
        dateIso: String,
        window: WebSearchFreshnessWindow,
    ): String {
        if (window == WebSearchFreshnessWindow.NONE) return ""
        val cleanDate = dateIso.trim().ifBlank { "today" }
        return "Freshness check: Today is $cleanDate (recency window: ${window.labelEn}). Verify publication dates in the retrieved sources and do not present older hits as today's news."
    }
}

/**
 * Strictly opt-in zero-key open web research engine backed by existing OkHttp (zero new
 * Gradle dependencies, zero new Android manifest permissions, strict SSRF URL guard).
 */
object WebResearchEngine {

    private const val MAX_PAGE_BYTES = 256 * 1024 // 256 KiB hard cap per retained page/API body
    const val MAX_HTML_WIRE_SCAN_BYTES = 6 * 1024 * 1024 // 6 MiB hard decompressed wire cap while stream-skipping <script>/<style>/<svg>
    const val MAX_JINA_READER_BYTES = 128 * 1024 // 128 KiB hard cap per r.jina.ai response
    const val JINA_MIN_INTERVAL_MS = 3_200L // Stays safely under 20 RPM zero-key limit
    const val JINA_MAX_CALLS_PER_RUN = 3
    private const val MAX_REDIRECT_HOPS = 4
    private const val CONNECT_TIMEOUT_SEC = 6L
    private const val READ_TIMEOUT_SEC = 10L
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 16; Mobile) Harmony/0.7"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    const val JINA_READER_PREFIX = "https://r.jina.ai/"
    const val TAVILY_SEARCH_URL = "https://api.tavily.com/search"
    const val TAVILY_EXTRACT_URL = "https://api.tavily.com/extract"
    const val PROVIDER_TAVILY = "Tavily"
    const val PROVIDER_DUCKDUCKGO = "DuckDuckGo"
    const val PROVIDER_WIKIPEDIA = "Wikipedia"
    const val PROVIDER_DIRECT_URL = "Web"
    const val PROVIDER_SEARXNG = "SearXNG"
    const val PROVIDER_WEB_MARKDOWN = "Web · Markdown"
    const val DEFAULT_LOCAL_SEARXNG_PORT = 8888
    const val DEFAULT_LOCAL_SEARXNG_URL = "http://127.0.0.1:8888"
    private const val LOCAL_SEARXNG_CONNECT_TIMEOUT_MS = 250L

    /** Active local `:engine` loopback port (always hard-blocked alongside default `8080`). */
    @Volatile
    var activeEngineLoopbackPort: Int = HarmonyPreferences.DEFAULT_PORT

    @Volatile
    private var tavilyCooldownUntilMs: Long = 0L

    private val jinaRateMutex = Mutex()
    @Volatile
    private var lastJinaRequestMs: Long = Long.MIN_VALUE

    fun resetTavilyCooldown() {
        tavilyCooldownUntilMs = 0L
    }

    fun resetJinaRateLimit() {
        lastJinaRequestMs = Long.MIN_VALUE
    }

    private val safePublicDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = Dns.SYSTEM.lookup(hostname)
            if (resolved.isEmpty() || resolved.any { isBlockedInetAddress(it) }) {
                throw UnknownHostException("Blocked non-public address resolved for $hostname")
            }
            return resolved
        }
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(safePublicDns)
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(12L, TimeUnit.SECONDS)
            // Disable automatic redirects so every hop passes pre-flight SSRF validation
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    // Dedicated DNS guard for user-configured BYO SearXNG base URLs: blocks loopback,
    // unspecified, link-local, and multicast while still allowing LAN/Tailscale self-hosted instances.
    private val nonLoopbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = Dns.SYSTEM.lookup(hostname)
            if (resolved.isEmpty() || resolved.any { isBlockedSearxngInetAddress(it) }) {
                throw UnknownHostException("Blocked loopback/link-local SearXNG host: $hostname")
            }
            return resolved
        }
    }

    // Dedicated client strictly for the user's explicitly configured BYO SearXNG base URL
    // (allows self-hosted LAN/Tailscale SearXNG while ALL returned result URLs still pass strict SSRF!)
    private val searxngClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(nonLoopbackDns)
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(8L, TimeUnit.SECONDS)
            .callTimeout(10L, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    // Strict loopback-only DNS & fast-fail 250 ms connect client strictly for safe local non-engine
    // SearXNG instances (e.g. http://127.0.0.1:8888). Loopback ECONNREFUSED returns in < 2 ms when
    // no local instance is running, enabling instant zero-config DuckDuckGo fallback.
    private val loopbackOnlyDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val h = hostname.trim().lowercase(Locale.ROOT).trimEnd('.')
            if (h != "127.0.0.1" && h != "localhost") {
                throw UnknownHostException("Loopback-only SearXNG DNS blocked non-loopback host: $hostname")
            }
            return listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
        }
    }

    private val localSearxngClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(loopbackOnlyDns)
            .connectTimeout(LOCAL_SEARXNG_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(6L, TimeUnit.SECONDS)
            .callTimeout(8L, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val HEADER_CHARSET_RE = Regex("(?i)\\bcharset\\s*=\\s*[\"']?([A-Za-z0-9._-]+)[\"']?")
    private val META_CHARSET_RE = Regex("(?is)<meta\\b[^>]*\\bcharset\\s*=\\s*[\"']?\\s*([A-Za-z0-9._-]+)")
    private val XML_ENCODING_RE = Regex("(?is)<\\?xml\\b[^>]*\\bencoding\\s*=\\s*[\"']([A-Za-z0-9._-]+)[\"']")

    private val SPA_MARKER_RE = Regex(
        "(?i)(__NEXT_DATA__|id\\s*=\\s*[\"'](root|app|__next|__nuxt)[\"']|" +
            "enable\\s+javascript|javascript\\s+(is\\s+)?required|" +
            "turn\\s+javascript\\s+on|please\\s+enable\\s+cookies|checking\\s+your\\s+browser)",
    )

    private val URL_IN_TEXT_RE = Regex("https://[^\\s<>\"'\\)\\]]+")
    private val IPV4_RE = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val SINGLE_PASS_ENTITY_RE = Regex("&(?:#x([0-9a-fA-F]{1,6})|#(\\d{1,7})|([a-zA-Z][a-zA-Z0-9]{1,10}));")
    private val DDG_DOUBLE_ESCAPED_SAFE_ENTITY_RE = Regex("&amp;(amp|quot|apos|#39|mdash|ndash|hellip|nbsp);", RegexOption.IGNORE_CASE)
    private val JINA_ERROR_WARNING_RE = Regex(
        "(?im)^Warning:\\s*(?:Target\\s+URL\\s+returned\\s+error\\s+[45]\\d\\d|This\\s+page\\s+maybe\\s+not\\s+yet\\s+fully\\s+loaded.*40[134]|.*\\b(?:401|403|404|429|500|502|503)\\b)",
    )

    private val BOILERPLATE_BLOCK_TAGS = listOf(
        "script",
        "style",
        "noscript",
        "svg",
        "nav",
        "header",
        "footer",
        "aside",
    )

    /**
     * Checks IPv6 transition/embedded-IPv4 and special-use ranges (#199 P1-5):
     * NAT64 (`64:ff9b::/96`, `64:ff9b:1::/48`), 6to4 (`2002::/16`), Teredo (`2001:0::/32`),
     * IPv4-compatible (`::/96`), IPv4-translated (`::ffff:0:0:0/96`), discard (`100::/64`),
     * documentation (`2001:db8::/32`), and benchmarking (`2001:2::/48`).
     */
    private fun isBlockedIpv6TransitionOrSpecialUse(raw: ByteArray): Boolean {
        if (raw.size != 16) return true
        val b0 = raw[0].toInt() and 0xFF
        val b1 = raw[1].toInt() and 0xFF
        val b2 = raw[2].toInt() and 0xFF
        val b3 = raw[3].toInt() and 0xFF
        // NAT64 well-known 64:ff9b::/96 and local-use 64:ff9b:1::/48
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B) return true
        // 6to4 2002::/16
        if (b0 == 0x20 && b1 == 0x02) return true
        // Teredo 2001:0000::/32
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true
        // Discard-only 100::/64
        if (b0 == 0x01 && b1 == 0x00 && (2..7).all { raw[it].toInt() == 0 }) return true
        // Documentation 2001:db8::/32
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return true
        // Benchmarking 2001:2::/48
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 &&
            raw[4].toInt() == 0 && raw[5].toInt() == 0
        ) return true
        // IPv4-translated ::ffff:0:0:0/96
        if ((0 until 8).all { raw[it].toInt() == 0 } &&
            (raw[8].toInt() and 0xFF) == 0xFF &&
            (raw[9].toInt() and 0xFF) == 0xFF &&
            raw[10].toInt() == 0 &&
            raw[11].toInt() == 0
        ) return true
        // IPv4-compatible ::/96
        if ((0 until 12).all { raw[it].toInt() == 0 }) return true
        return false
    }

    /**
     * Pure DNS-rebinding SSRF guard rejecting loopback, unspecified (`0.0.0.0`, `::`),
     * RFC-1918 private, link-local (`169.254.0.0/16`, `fe80::/10`), CGNAT (`100.64.0.0/10`),
     * ULA IPv6 (`fc00::/7`), IPv4-mapped private IPv6 (`::ffff:...`), IPv6 transition ranges
     * (NAT64, 6to4, Teredo, IPv4-compatible/translated), special-use prefixes, and multicast/reserved IPs.
     */
    fun isBlockedInetAddress(addr: InetAddress): Boolean {
        if (
            addr.isAnyLocalAddress ||
            addr.isLoopbackAddress ||
            addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val raw = addr.address
        if (raw.size == 4) {
            return isPrivateOrReservedIpv4(
                raw[0].toInt() and 0xFF,
                raw[1].toInt() and 0xFF,
                raw[2].toInt() and 0xFF,
                raw[3].toInt() and 0xFF,
            )
        }
        if (raw.size == 16) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            // Unique Local Address fc00::/7
            if ((b0 and 0xFE) == 0xFC) return true
            // Link-local fe80::/10 and deprecated site-local fec0::/10
            if (b0 == 0xFE && ((b1 and 0xC0) == 0x80 || (b1 and 0xC0) == 0xC0)) return true
            if (b0 == 0xFF) return true
            // IPv4-mapped ::ffff:a.b.c.d
            val isV4Mapped = (0 until 10).all { raw[it].toInt() == 0 } &&
                (raw[10].toInt() and 0xFF) == 0xFF &&
                (raw[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                return isPrivateOrReservedIpv4(
                    raw[12].toInt() and 0xFF,
                    raw[13].toInt() and 0xFF,
                    raw[14].toInt() and 0xFF,
                    raw[15].toInt() and 0xFF,
                )
            }
            if (isBlockedIpv6TransitionOrSpecialUse(raw)) return true
        }
        return false
    }

    private fun isPrivateOrReservedIpv4(a: Int, b: Int, c: Int, d: Int): Boolean {
        if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return true
        return a == 0 ||
            a == 10 ||
            a == 127 ||
            (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 100 && b in 64..127) ||
            (a == 192 && b == 0 && (c == 0 || c == 2)) ||
            (a == 198 && (b == 18 || b == 19)) ||
            (a == 198 && b == 51 && c == 100) ||
            (a == 203 && b == 0 && c == 113) ||
            a >= 224
    }

    /**
     * Strict SSRF security guard: accepts ONLY public `https://` URLs with dotted public
     * hostnames. Rejects `http://`, `file://`, `content://`, `javascript:`, loopback, RFC1918,
     * link-local, CGNAT, IPv6 private/loopback, `.local`, `.internal`, credentials, and bare hosts.
     */
    fun isSafePublicHttpsUrl(rawUrl: String): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > 2048) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrBlank()) return false
        val rawHost = uri.host?.trim()?.lowercase()?.trimEnd('.') ?: return false
        if (rawHost.isEmpty()) return false

        // Reject IPv6 brackets / literals (loopback ::1, ULA fc00::/7, link-local fe80::/10, mapped ::ffff:)
        val hostNoBrackets = rawHost.removePrefix("[").removeSuffix("]")
        if (hostNoBrackets.contains(':')) {
            return false
        }

        // Reject localhost, local domains, and bare non-dotted hostnames
        if (
            hostNoBrackets == "localhost" ||
            hostNoBrackets == "localhost.localdomain" ||
            hostNoBrackets.endsWith(".localhost") ||
            hostNoBrackets.endsWith(".localhost.localdomain") ||
            hostNoBrackets.endsWith(".local") ||
            hostNoBrackets.endsWith(".internal") ||
            hostNoBrackets.endsWith(".lan") ||
            hostNoBrackets.endsWith(".home.arpa") ||
            !hostNoBrackets.contains('.')
        ) {
            return false
        }

        // Reject octal (0177.0.0.1, 012.0.0.1, 0144.0100.0.1), hex (0x7f.0.0.1), shorthand (127.1),
        // out-of-range, and private/reserved IPv4 literals strictly before any outbound SSRF fetch.
        val labels = hostNoBrackets.split('.')
        if (labels.any { it.isEmpty() }) return false
        val isAllNumericLabels = labels.all { lbl ->
            lbl.all { it in '0'..'9' } ||
                (lbl.startsWith("0x") && lbl.length > 2 && lbl.substring(2).all { it in '0'..'9' || it in 'a'..'f' })
        }
        if (isAllNumericLabels) {
            if (labels.size != 4) return false
            val octets = IntArray(4)
            for (i in 0 until 4) {
                val lbl = labels[i]
                if (lbl.startsWith("0x")) return false
                if (lbl.length > 1 && lbl.startsWith("0")) return false
                val v = lbl.toIntOrNull() ?: return false
                if (v !in 0..255) return false
                octets[i] = v
            }
            if (isPrivateOrReservedIpv4(octets[0], octets[1], octets[2], octets[3])) return false
        }
        return true
    }

    /**
     * Extracts unique safe `https://` URLs from free-form text (e.g., pasted into composer).
     */
    fun extractUrlsFromText(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        val seen = LinkedHashSet<String>()
        for (m in URL_IN_TEXT_RE.findAll(text)) {
            val cleaned = m.value.trimEnd('.', ',', ';', ':', '!', '?', ')', ']', '}')
            if (isSafePublicHttpsUrl(cleaned)) {
                seen += cleaned
            }
        }
        return seen.toList()
    }

    fun domainFromUrl(url: String): String {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase().orEmpty()
        return host.removePrefix("www.")
    }

    /**
     * Single-pass HTML entity decoder (`#96`): never decodes `&amp;` before `&lt;`/`&gt;`/numeric
     * entities so escaped markup like `&amp;lt;script&amp;gt;` cannot double-decode into `<script>`.
     */
    fun decodeHtmlEntities(raw: String): String {
        if (raw.isEmpty() || !raw.contains('&')) return raw
        return SINGLE_PASS_ENTITY_RE.replace(raw) { m ->
            val hex = m.groupValues[1]
            val dec = m.groupValues[2]
            val named = m.groupValues[3]
            when {
                hex.isNotEmpty() -> {
                    val cp = hex.toIntOrNull(16)
                    if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else " "
                }
                dec.isNotEmpty() -> {
                    val cp = dec.toIntOrNull()
                    if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else " "
                }
                else -> when (named.lowercase(java.util.Locale.ROOT)) {
                    "nbsp" -> " "
                    "amp" -> "&"
                    "quot" -> "\""
                    "apos" -> "'"
                    "lt" -> "<"
                    "gt" -> ">"
                    "mdash" -> "—"
                    "ndash" -> "–"
                    "hellip" -> "…"
                    "ldquo", "rdquo" -> "\""
                    "lsquo", "rsquo" -> "'"
                    "copy" -> "©"
                    "reg" -> "®"
                    "trade" -> "™"
                    "rarr" -> "→"
                    "larr" -> "←"
                    else -> m.value
                }
            }
        }
    }

    /**
     * Strictly linear-time O(N) boilerplate block & comment stripper replacing multi-line
     * regexes (`STRIP_BLOCKS_RE` / `UNCLOSED_TRAILING_BLOCK_RE`) so adversarial unclosed tags
     * on 256 KiB inputs can never cause quadratic/cubic ReDoS backtracking (#199 P1-5).
     */
    internal fun stripHtmlBoilerplateLinear(html: String): String {
        val len = html.length
        if (len == 0) return ""
        val lower = html.lowercase(Locale.ROOT)
        val out = StringBuilder(len)
        val exhaustedCloseTags = HashSet<String>(BOILERPLATE_BLOCK_TAGS.size)
        var i = 0
        while (i < len) {
            val lt = lower.indexOf('<', i)
            if (lt < 0) {
                out.append(html, i, len)
                break
            }
            if (lt > i) out.append(html, i, lt)
            // HTML comment <!-- ... -->
            if (lt + 3 < len && lower[lt + 1] == '!' && lower[lt + 2] == '-' && lower[lt + 3] == '-') {
                val close = lower.indexOf("-->", lt + 4)
                out.append(' ')
                if (close < 0) break
                i = close + 3
                continue
            }
            val matchedTag = matchOpeningTagName(lower, lt, BOILERPLATE_BLOCK_TAGS)
            if (matchedTag != null) {
                val openEnd = lower.indexOf('>', lt + 1 + matchedTag.length)
                if (openEnd < 0) break
                val closeMarker = "</$matchedTag"
                val closePos = if (matchedTag in exhaustedCloseTags) {
                    -1
                } else {
                    lower.indexOf(closeMarker, openEnd + 1).also { pos ->
                        if (pos < 0) exhaustedCloseTags += matchedTag
                    }
                }
                if (closePos >= 0) {
                    val closeEnd = lower.indexOf('>', closePos + closeMarker.length)
                    out.append(' ')
                    i = if (closeEnd >= 0) closeEnd + 1 else len
                    continue
                } else if (matchedTag in setOf("script", "style", "noscript", "svg")) {
                    // Unclosed trailing raw/active block at 256 KiB boundary -> drop tail
                    out.append(' ')
                    break
                } else {
                    // Unclosed <nav>/<header>/<footer>/<aside>: drop just the opening tag, keep scanning linearly!
                    out.append(' ')
                    i = openEnd + 1
                    continue
                }
            }
            out.append('<')
            i = lt + 1
        }
        return out.toString()
    }

    private fun matchOpeningTagName(lower: String, lt: Int, candidates: List<String>): String? {
        val len = lower.length
        for (tag in candidates) {
            val end = lt + 1 + tag.length
            if (end <= len && lower.regionMatches(lt + 1, tag, 0, tag.length)) {
                if (end == len || !lower[end].isLetterOrDigit() && lower[end] != '-' && lower[end] != '_') {
                    return tag
                }
            }
        }
        return null
    }

    /**
     * Strictly linear-time O(N) extractor for `<title>`, `<article>`, or `<main>` sections
     * (replaces `TITLE_TAG_RE` and `MAIN_OR_ARTICLE_RE`, zero catastrophic backtracking).
     */
    private fun extractTagBodiesLinear(html: String, tags: List<String>, removeFromOutput: Boolean = false): Pair<List<String>, String> {
        val len = html.length
        val lower = html.lowercase(Locale.ROOT)
        val bodies = mutableListOf<String>()
        val cleaned = if (removeFromOutput) StringBuilder(len) else null
        val exhaustedCloseTags = HashSet<String>(tags.size)
        var i = 0
        while (i < len) {
            val lt = lower.indexOf('<', i)
            if (lt < 0) {
                cleaned?.append(html, i, len)
                break
            }
            val tag = matchOpeningTagName(lower, lt, tags)
            if (tag != null) {
                val openEnd = lower.indexOf('>', lt + 1 + tag.length)
                if (openEnd < 0) {
                    cleaned?.append(html, i, len)
                    break
                }
                val closeMarker = "</$tag"
                val closePos = if (tag in exhaustedCloseTags) {
                    -1
                } else {
                    lower.indexOf(closeMarker, openEnd + 1).also { pos ->
                        if (pos < 0) exhaustedCloseTags += tag
                    }
                }
                if (closePos >= 0) {
                    val closeEnd = lower.indexOf('>', closePos + closeMarker.length)
                    cleaned?.append(html, i, lt)?.append(' ')
                    bodies += html.substring(openEnd + 1, closePos)
                    i = if (closeEnd >= 0) closeEnd + 1 else len
                    continue
                }
                if (exhaustedCloseTags.size >= tags.size) {
                    cleaned?.append(html, i, len)
                    break
                }
            }
            cleaned?.append(html, i, lt + 1)
            i = lt + 1
        }
        return bodies to (cleaned?.toString() ?: html)
    }

    /**
     * Strictly linear-time O(N) scrubber for Jina Reader inline `![alt](data:...)` images
     * replacing `JINA_DATA_IMG_RE` (zero quadratic backtracking on repeated unclosed `![`).
     */
    internal fun stripJinaDataImagesLinear(text: String): String {
        val len = text.length
        if (len < 10 || !text.contains("![")) return text
        val out = StringBuilder(len)
        var i = 0
        var nextCloseDataIdx = -2
        var nextBracketIdx = -2
        var nextCloseParenIdx = -2
        while (i < len) {
            val bang = text.indexOf("![", i)
            if (bang < 0) {
                out.append(text, i, len)
                break
            }
            out.append(text, i, bang)
            if (nextCloseDataIdx != -1 && nextCloseDataIdx < bang + 2) {
                nextCloseDataIdx = text.indexOf("](data:", bang + 2)
            }
            if (nextCloseDataIdx < 0) {
                out.append(text, bang, len)
                break
            }
            if (nextBracketIdx != -1 && nextBracketIdx < bang + 2) {
                nextBracketIdx = text.indexOf(']', bang + 2)
            }
            if (nextBracketIdx == nextCloseDataIdx) {
                if (nextCloseParenIdx != -1 && nextCloseParenIdx < nextCloseDataIdx + 7) {
                    nextCloseParenIdx = text.indexOf(')', nextCloseDataIdx + 7)
                }
                if (nextCloseParenIdx < 0) {
                    out.append(text, bang, len)
                    break
                }
                if (nextCloseParenIdx > nextCloseDataIdx + 7) {
                    i = nextCloseParenIdx + 1
                    continue
                }
            }
            out.append("![")
            i = bang + 2
        }
        return out.toString()
    }

    /**
     * Extracts attribute value (double or single quoted) from an opening HTML tag string in O(tagLen).
     */
    private fun extractHtmlAttrValue(tagText: String, attrName: String): String? {
        val lower = tagText.lowercase(Locale.ROOT)
        var pos = 0
        var noMoreDoubleQuote = false
        var noMoreSingleQuote = false
        while (pos < lower.length) {
            val idx = lower.indexOf(attrName, pos)
            if (idx < 0) return null
            val beforeOk = idx == 0 || lower[idx - 1].isWhitespace() || lower[idx - 1] == '<'
            var cur = idx + attrName.length
            if (beforeOk && cur < lower.length) {
                while (cur < lower.length && lower[cur].isWhitespace()) cur++
                if (cur < lower.length && lower[cur] == '=') {
                    cur++
                    while (cur < lower.length && lower[cur].isWhitespace()) cur++
                    if (cur < lower.length && (tagText[cur] == '"' || tagText[cur] == '\'')) {
                        val q = tagText[cur]
                        val exhausted = if (q == '"') noMoreDoubleQuote else noMoreSingleQuote
                        if (!exhausted) {
                            val end = tagText.indexOf(q, cur + 1)
                            if (end > cur) return tagText.substring(cur + 1, end)
                            if (q == '"') noMoreDoubleQuote = true else noMoreSingleQuote = true
                        }
                    }
                }
            }
            pos = idx + attrName.length
        }
        return null
    }

    private fun hasClassToken(classValue: String?, token: String): Boolean {
        if (classValue.isNullOrBlank()) return false
        return classValue.split(Regex("\\s+")).any { it.equals(token, ignoreCase = true) }
    }

    private fun findDdgLinkLinear(chunk: String): Pair<String, String>? {
        val lower = chunk.lowercase(Locale.ROOT)
        var i = 0
        while (i < lower.length) {
            val lt = lower.indexOf("<a", i)
            if (lt < 0) return null
            val after = lt + 2
            if (after < lower.length && !lower[after].isWhitespace() && lower[after] != '>') {
                i = after
                continue
            }
            val gt = lower.indexOf('>', after)
            if (gt < 0) return null
            val openTag = chunk.substring(lt, gt + 1)
            val cls = extractHtmlAttrValue(openTag, "class")
            if (cls != null && cls.contains("result__a", ignoreCase = true)) {
                val href = extractHtmlAttrValue(openTag, "href")
                if (!href.isNullOrEmpty()) {
                    val closeA = lower.indexOf("</a>", gt + 1)
                    return if (closeA >= 0) href to chunk.substring(gt + 1, closeA) else null
                }
            }
            i = gt + 1
        }
        return null
    }

    private fun findDdgSnippetLinear(chunk: String): String {
        val lower = chunk.lowercase(Locale.ROOT)
        val exhaustedCloseTags = HashSet<String>(2)
        var i = 0
        while (i < lower.length) {
            val lt = lower.indexOf('<', i)
            if (lt < 0) return ""
            val tag = matchOpeningTagName(lower, lt, listOf("a", "div"))
            if (tag != null) {
                val gt = lower.indexOf('>', lt + 1 + tag.length)
                if (gt < 0) return ""
                val openTag = chunk.substring(lt, gt + 1)
                val cls = extractHtmlAttrValue(openTag, "class")
                if (cls != null && cls.contains("result__snippet", ignoreCase = true) && tag !in exhaustedCloseTags) {
                    val close = lower.indexOf("</$tag>", gt + 1)
                    if (close >= 0) return chunk.substring(gt + 1, close)
                    exhaustedCloseTags += tag
                    if (exhaustedCloseTags.size >= 2) return ""
                }
                i = gt + 1
                continue
            }
            i = lt + 1
        }
        return ""
    }

    private fun splitDdgResultBlocksLinear(html: String): List<String> {
        val lower = html.lowercase(Locale.ROOT)
        val starts = mutableListOf<Int>()
        var i = 0
        while (i < lower.length) {
            val lt = lower.indexOf("<div", i)
            if (lt < 0) break
            val after = lt + 4
            if (after < lower.length && !lower[after].isWhitespace() && lower[after] != '>') {
                i = after
                continue
            }
            val gt = lower.indexOf('>', after)
            if (gt < 0) break
            val openTag = html.substring(lt, gt + 1)
            val cls = extractHtmlAttrValue(openTag, "class")
            if (hasClassToken(cls, "result")) {
                starts += lt
            }
            i = gt + 1
        }
        if (starts.isEmpty()) return emptyList()
        return starts.mapIndexed { idx, start ->
            val end = if (idx + 1 < starts.size) starts[idx + 1] else html.length
            html.substring(start, end)
        }
    }

    /**
     * Strictly linear-time O(N) HTML tag stripper replacing `HTML_TAG_RE` (`(?s)<[^>]+>`) so
     * pathological inputs with tens of thousands of unclosed `<` tokens (e.g. `"<article".repeat(32_000)`)
     * finish in < 5 ms instead of triggering O(N^2) regex backtracking (#199 P1-5).
     */
    internal fun stripHtmlTagsLinear(raw: String): String {
        val len = raw.length
        if (len == 0 || !raw.contains('<')) return raw
        val out = StringBuilder(len)
        var i = 0
        while (i < len) {
            val lt = raw.indexOf('<', i)
            if (lt < 0) {
                out.append(raw, i, len)
                break
            }
            if (lt > i) out.append(raw, i, lt)
            val gt = raw.indexOf('>', lt + 1)
            if (gt < 0) {
                out.append(raw, lt, len)
                break
            }
            if (gt == lt + 1) {
                out.append("<>")
            } else {
                out.append(' ')
            }
            i = gt + 1
        }
        return out.toString()
    }

    /**
     * Strictly linear-time O(N) removal of a trailing truncated `<...` tag at the end of a
     * 256 KiB page buffer (no `>` or `\n` after the final `<`).
     */
    private fun stripTrailingTruncatedTagLinear(raw: String): String {
        val lastLt = raw.lastIndexOf('<')
        if (lastLt < 0) return raw
        for (idx in (lastLt + 1) until raw.length) {
            val c = raw[idx]
            if (c == '>' || c == '\n') return raw
        }
        return raw.substring(0, lastLt)
    }

    /**
     * Strips scripts, styles, nav/header/footer/aside boilerplate, comments, truncated trailing
     * `<svg>`/`<script>`/`<style>`/`<...` fragments at the 256 KiB boundary (`#96`), and HTML tags,
     * preferring `<article>`/`<main>` content when substantial before falling back to full document.
     */
    fun extractReadableText(html: String, maxChars: Int = 2200): ExtractedPage {
        if (html.isBlank()) return ExtractedPage("", "", "")
        var stripped = stripHtmlBoilerplateLinear(html)
        stripped = stripTrailingTruncatedTagLinear(stripped)

        val (titles, bodySource) = extractTagBodiesLinear(stripped, listOf("title"), removeFromOutput = true)
        val title = titles.firstOrNull()
            ?.let { decodeHtmlEntities(stripHtmlTagsLinear(it)) }
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            .orEmpty()

        fun cleanFragment(frag: String): String =
            decodeHtmlEntities(stripHtmlTagsLinear(frag))
                .replace(Regex("\\s+"), " ")
                .trim()

        // Prefer primary <article>/<main> section when non-trivial so navigation chrome & SVG boilerplate
        // on large sites (e.g. GitHub) do not exhaust the 2,200-char evidence budget (#96).
        val (articleOrMainBodies, _) = extractTagBodiesLinear(bodySource, listOf("article", "main"), removeFromOutput = false)
        val focusedBody = articleOrMainBodies
            .asSequence()
            .map { cleanFragment(it) }
            .filter { it.length >= 200 }
            .maxByOrNull { it.length }

        val plain = focusedBody ?: cleanFragment(bodySource)
        val bounded = if (plain.length <= maxChars) plain else plain.take(maxChars).trimEnd() + "…"
        val excerpt = if (bounded.length <= 220) bounded else bounded.take(217).trimEnd() + "…"
        return ExtractedPage(title = title, excerpt = excerpt, cleanText = bounded)
    }

    /**
     * Parses DuckDuckGo HTML Lite search results per result container (`#96` — never zipping
     * global link & snippet arrays by index) in linear O(N) time (#199 P1-5), unwrapping `uddg=`
     * redirects, decoding DuckDuckGo's double-escaped safe entities, and enforcing [isSafePublicHttpsUrl].
     */
    fun parseDuckDuckGoHtml(html: String, maxResults: Int = 5): List<WebSource> {
        if (html.isBlank()) return emptyList()
        val blocks = splitDdgResultBlocksLinear(html)
        val candidates: List<Triple<String, String, String>> = if (blocks.isNotEmpty()) {
            blocks.mapNotNull { block ->
                val (href, rawTitle) = findDdgLinkLinear(block) ?: return@mapNotNull null
                val rawSnippet = findDdgSnippetLinear(block)
                Triple(href, rawTitle, rawSnippet)
            }
        } else {
            // Linear fallback scan for standalone result__a anchors outside div.result containers
            val foundLinks = mutableListOf<Pair<String, String>>()
            val lower = html.lowercase(Locale.ROOT)
            var scanPos = 0
            while (scanPos < lower.length && foundLinks.size < maxResults * 4) {
                val lt = lower.indexOf("<a", scanPos)
                if (lt < 0) break
                val after = lt + 2
                if (after < lower.length && !lower[after].isWhitespace() && lower[after] != '>') {
                    scanPos = after
                    continue
                }
                val gt = lower.indexOf('>', after)
                if (gt < 0) break
                val openTag = html.substring(lt, gt + 1)
                val cls = extractHtmlAttrValue(openTag, "class")
                if (cls != null && cls.contains("result__a", ignoreCase = true)) {
                    val href = extractHtmlAttrValue(openTag, "href")
                    if (!href.isNullOrEmpty()) {
                        val closeA = lower.indexOf("</a>", gt + 1)
                        if (closeA < 0) break
                        foundLinks += href to html.substring(gt + 1, closeA)
                        scanPos = closeA + 4
                        continue
                    }
                }
                scanPos = gt + 1
            }
            val foundSnippets = mutableListOf<String>()
            val exhaustedSnippetCloseTags = HashSet<String>(2)
            scanPos = 0
            while (scanPos < lower.length && foundSnippets.size < foundLinks.size) {
                val lt = lower.indexOf('<', scanPos)
                if (lt < 0) break
                val tag = matchOpeningTagName(lower, lt, listOf("a", "div"))
                if (tag != null) {
                    val gt = lower.indexOf('>', lt + 1 + tag.length)
                    if (gt < 0) break
                    val openTag = html.substring(lt, gt + 1)
                    val cls = extractHtmlAttrValue(openTag, "class")
                    if (cls != null && cls.contains("result__snippet", ignoreCase = true) && tag !in exhaustedSnippetCloseTags) {
                        val close = lower.indexOf("</$tag>", gt + 1)
                        if (close >= 0) {
                            foundSnippets += html.substring(gt + 1, close)
                            scanPos = close + tag.length + 3
                            continue
                        }
                        exhaustedSnippetCloseTags += tag
                        if (exhaustedSnippetCloseTags.size >= 2) break
                    }
                    scanPos = gt + 1
                    continue
                }
                scanPos = lt + 1
            }
            foundLinks.mapIndexed { idx, (href, rawTitle) ->
                Triple(href, rawTitle, foundSnippets.getOrElse(idx) { "" })
            }
        }

        val out = mutableListOf<WebSource>()
        val seenUrls = HashSet<String>()
        for ((rawHrefVal, rawTitleHtml, rawSnippet) in candidates) {
            val rawHref = decodeHtmlEntities(rawHrefVal).trim()
            val resolvedUrl = unwrapDuckDuckGoHref(rawHref)
            if (!isSafePublicHttpsUrl(resolvedUrl)) continue
            val canon = canonicalizeUrl(resolvedUrl)
            if (!seenUrls.add(canon)) continue
            val titleRaw = DDG_DOUBLE_ESCAPED_SAFE_ENTITY_RE.replace(
                stripHtmlTagsLinear(rawTitleHtml),
                "&$1;",
            )
            val title = decodeHtmlEntities(titleRaw)
                .replace(Regex("\\s+"), " ")
                .trim()
            if (title.isEmpty()) continue
            val snippetRaw = DDG_DOUBLE_ESCAPED_SAFE_ENTITY_RE.replace(
                stripHtmlTagsLinear(rawSnippet),
                "&$1;",
            )
            val snippet = decodeHtmlEntities(snippetRaw)
                .replace(Regex("\\s+"), " ")
                .trim()
            out += WebSource(
                index = out.size + 1,
                title = title,
                url = resolvedUrl,
                domain = domainFromUrl(resolvedUrl),
                snippet = snippet,
                provider = PROVIDER_DUCKDUCKGO,
            )
            if (out.size >= maxResults) break
        }
        return out
    }

    /**
     * Parses Wikipedia OpenSearch JSON `[query, [titles], [descriptions], [urls]]`.
     */
    fun parseWikipediaOpenSearch(json: String, maxResults: Int = 3): List<WebSource> {
        return runCatching {
            val root = JSONArray(json)
            if (root.length() < 4) return emptyList()
            val titles = root.optJSONArray(1) ?: return emptyList()
            val descs = root.optJSONArray(2)
            val urls = root.optJSONArray(3) ?: return emptyList()
            val out = mutableListOf<WebSource>()
            val count = minOf(titles.length(), urls.length())
            for (i in 0 until count) {
                val url = urls.optString(i, "").trim()
                if (!isSafePublicHttpsUrl(url)) continue
                val title = titles.optString(i, "").trim()
                if (title.isEmpty()) continue
                val desc = descs?.optString(i, "")?.trim().orEmpty()
                out += WebSource(
                    index = out.size + 1,
                    title = title,
                    url = url,
                    domain = domainFromUrl(url),
                    snippet = desc.ifBlank { "Wikipedia article on $title" },
                    provider = PROVIDER_WIKIPEDIA,
                )
                if (out.size >= maxResults) break
            }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * Parses a SearXNG JSON search response (`{"results":[{"title","url","content"},...]}`).
     */
    fun parseSearxngJson(json: String, maxResults: Int = 5): List<WebSource> {
        return runCatching {
            val root = JSONObject(json)
            val arr = root.optJSONArray("results") ?: return emptyList()
            val out = mutableListOf<WebSource>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url", "").trim()
                if (!isSafePublicHttpsUrl(url)) continue
                val title = o.optString("title", "").trim()
                if (title.isEmpty()) continue
                val snippet = o.optString("content", "").trim()
                out += WebSource(
                    index = out.size + 1,
                    title = title,
                    url = url,
                    domain = domainFromUrl(url),
                    snippet = snippet,
                    provider = PROVIDER_SEARXNG,
                )
                if (out.size >= maxResults) break
            }
            out
        }.getOrDefault(emptyList())
    }

    /**
     * Strictly linear-time O(N) HTML parser for standard SearXNG `<article class="result ...">`
     * pages so stock local/self-hosted SearXNG instances (where `format=json` is disabled by
     * default) work out of the box with zero `settings.yml` edits, while enforcing
     * [isSafePublicHttpsUrl] on EVERY extracted result URL.
     */
    fun parseSearxngHtml(html: String, maxResults: Int = 5): List<WebSource> {
        if (html.isBlank() || maxResults <= 0) return emptyList()
        val lower = html.lowercase(Locale.ROOT)
        val out = mutableListOf<WebSource>()
        val seenUrls = HashSet<String>()
        var scanPos = 0
        while (scanPos < lower.length && out.size < maxResults) {
            val artStart = lower.indexOf("<article", scanPos)
            if (artStart < 0) break
            val afterName = artStart + 8
            if (afterName < lower.length && !lower[afterName].isWhitespace() && lower[afterName] != '>') {
                scanPos = afterName
                continue
            }
            val openEnd = lower.indexOf('>', afterName)
            if (openEnd < 0) break
            val openTag = html.substring(artStart, openEnd + 1)
            val cls = extractHtmlAttrValue(openTag, "class")
            val artClose = lower.indexOf("</article>", openEnd + 1)
            val blockEnd = if (artClose >= 0) artClose else html.length
            scanPos = if (artClose >= 0) artClose + 10 else html.length
            if (!hasClassToken(cls, "result")) continue

            val block = html.substring(openEnd + 1, blockEnd)
            val blockLower = lower.substring(openEnd + 1, blockEnd)

            // 1. Prefer <h3><a href="...">Title</a></h3> (standard SearXNG Simple theme), else first safe <a href="https://...">
            var rawHref: String? = null
            var rawTitleHtml = ""
            val h3Start = blockLower.indexOf("<h3")
            val h3End = if (h3Start >= 0) blockLower.indexOf("</h3>", h3Start) else -1
            val linkSearchStart = if (h3Start >= 0 && h3End > h3Start) h3Start else 0
            val linkSearchEnd = if (h3Start >= 0 && h3End > h3Start) h3End else blockLower.length
            var aPos = linkSearchStart
            while (aPos < linkSearchEnd) {
                val aLt = blockLower.indexOf("<a", aPos)
                if (aLt < 0 || aLt >= linkSearchEnd) break
                val afterA = aLt + 2
                if (afterA < linkSearchEnd && !blockLower[afterA].isWhitespace() && blockLower[afterA] != '>') {
                    aPos = afterA
                    continue
                }
                val aGt = blockLower.indexOf('>', afterA)
                if (aGt < 0 || aGt >= linkSearchEnd) break
                val aTag = block.substring(aLt, aGt + 1)
                val hrefAttr = extractHtmlAttrValue(aTag, "href")
                val closeA = blockLower.indexOf("</a>", aGt + 1)
                if (!hrefAttr.isNullOrBlank() && closeA > aGt && closeA <= linkSearchEnd) {
                    val decodedHref = decodeHtmlEntities(hrefAttr).trim()
                    if (isSafePublicHttpsUrl(decodedHref)) {
                        rawHref = decodedHref
                        rawTitleHtml = block.substring(aGt + 1, closeA)
                        break
                    }
                }
                aPos = if (closeA > aGt) closeA + 4 else aGt + 1
            }
            val url = rawHref ?: continue
            val canon = canonicalizeUrl(url)
            if (!seenUrls.add(canon)) continue
            val title = decodeHtmlEntities(stripHtmlTagsLinear(rawTitleHtml))
                .replace(Regex("\\s+"), " ")
                .trim()
            if (title.isEmpty()) continue

            // 2. Extract optional <p class="content">...</p> snippet
            var snippet = ""
            var pPos = 0
            while (pPos < blockLower.length) {
                val pLt = blockLower.indexOf("<p", pPos)
                if (pLt < 0) break
                val afterP = pLt + 2
                if (afterP < blockLower.length && !blockLower[afterP].isWhitespace() && blockLower[afterP] != '>') {
                    pPos = afterP
                    continue
                }
                val pGt = blockLower.indexOf('>', afterP)
                if (pGt < 0) break
                val pTag = block.substring(pLt, pGt + 1)
                val pCls = extractHtmlAttrValue(pTag, "class")
                if (hasClassToken(pCls, "content")) {
                    val closeP = blockLower.indexOf("</p>", pGt + 1)
                    if (closeP > pGt) {
                        snippet = decodeHtmlEntities(stripHtmlTagsLinear(block.substring(pGt + 1, closeP)))
                            .replace(Regex("\\s+"), " ")
                            .trim()
                        break
                    }
                }
                pPos = pGt + 1
            }

            out += WebSource(
                index = out.size + 1,
                title = title,
                url = url,
                domain = domainFromUrl(url),
                snippet = snippet,
                provider = PROVIDER_SEARXNG,
            )
        }
        return out
    }

    /**
     * Exact 2026 Tavily REST HTTP status classification & fallback matrix (pure, JVM-testable).
     */
    fun classifyTavilyHttpStatus(code: Int): TavilyHttpClassification = when (code) {
        in 200..299 -> TavilyHttpClassification(
            action = TavilyStatusAction.SUCCESS,
            shouldFallbackInAuto = false,
            userNotice = "",
        )
        401 -> TavilyHttpClassification(
            action = TavilyStatusAction.INVALID_KEY,
            shouldFallbackInAuto = true,
            userNotice = "Invalid Tavily API key — falling back to DuckDuckGo",
            cooldownMs = 0L,
        )
        429 -> TavilyHttpClassification(
            action = TavilyStatusAction.RATE_LIMITED,
            shouldFallbackInAuto = true,
            userNotice = "Tavily rate limit reached — falling back to DuckDuckGo",
            cooldownMs = 5L * 60L * 1000L,
        )
        432 -> TavilyHttpClassification(
            action = TavilyStatusAction.QUOTA_EXCEEDED,
            shouldFallbackInAuto = true,
            userNotice = "Tavily plan quota reached — falling back to DuckDuckGo",
            cooldownMs = 30L * 60L * 1000L,
        )
        433 -> TavilyHttpClassification(
            action = TavilyStatusAction.QUOTA_EXCEEDED,
            shouldFallbackInAuto = true,
            userNotice = "Tavily PayGo cap reached — falling back to DuckDuckGo",
            cooldownMs = 30L * 60L * 1000L,
        )
        434 -> TavilyHttpClassification(
            action = TavilyStatusAction.TRANSIENT_ERROR,
            shouldFallbackInAuto = true,
            userNotice = "Tavily flex capacity busy — falling back to DuckDuckGo",
            cooldownMs = 2L * 60L * 1000L,
        )
        400, 422 -> TavilyHttpClassification(
            action = TavilyStatusAction.TRANSIENT_ERROR,
            shouldFallbackInAuto = true,
            userNotice = "Tavily rejected query (HTTP $code) — falling back to DuckDuckGo",
        )
        else -> TavilyHttpClassification(
            action = TavilyStatusAction.TRANSIENT_ERROR,
            shouldFallbackInAuto = true,
            userNotice = "Tavily unavailable (HTTP $code) — falling back to DuckDuckGo",
        )
    }

    /**
     * Builds the exact 2026 `POST https://api.tavily.com/search` JSON request payload.
     * Deliberately omits `api_key` (sent strictly via `Authorization: Bearer`), `max_age_hours`
     * (prevents `434` under load), and `auto_parameters` (prevents silent 2-credit escalation).
     */
    fun buildTavilySearchRequestJson(
        query: String,
        searchDepth: String = HarmonyPreferences.DEFAULT_TAVILY_SEARCH_DEPTH,
        maxResults: Int = 5,
        chunksPerSource: Int = 3,
        topic: String = "general",
        timeRange: String = "",
    ): String {
        val depth = HarmonyPreferences.clampTavilySearchDepth(searchDepth)
        val safeTopic = when (topic.trim().lowercase()) {
            "news", "finance" -> topic.trim().lowercase()
            else -> "general"
        }
        val safeTimeRange = when (timeRange.trim().lowercase()) {
            "day", "week", "month", "year" -> timeRange.trim().lowercase()
            else -> ""
        }
        return JSONObject().apply {
            put("query", query.trim().take(400))
            put("search_depth", depth)
            put("chunks_per_source", chunksPerSource.coerceIn(1, 3))
            put("max_results", maxResults.coerceIn(1, 10))
            put("topic", safeTopic)
            if (safeTimeRange.isNotEmpty()) {
                put("time_range", safeTimeRange)
            }
            put("include_answer", false)
            put("include_raw_content", false)
        }.toString()
    }

    fun buildTavilySearchHttpRequest(
        query: String,
        apiKey: String,
        searchDepth: String = HarmonyPreferences.DEFAULT_TAVILY_SEARCH_DEPTH,
        maxResults: Int = 5,
        chunksPerSource: Int = 3,
        topic: String = "general",
        timeRange: String = "",
    ): Request {
        val payload = buildTavilySearchRequestJson(
            query = query,
            searchDepth = searchDepth,
            maxResults = maxResults,
            chunksPerSource = chunksPerSource,
            topic = topic,
            timeRange = timeRange,
        )
        return Request.Builder()
            .url(TAVILY_SEARCH_URL)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    /**
     * Builds the exact 2026 `POST https://api.tavily.com/extract` JSON request payload.
     */
    fun buildTavilyExtractRequestJson(
        urls: List<String>,
        query: String = "",
        chunksPerSource: Int = 3,
        extractDepth: String = "basic",
        timeoutSec: Double = 10.0,
    ): String {
        val safeUrls = urls.map { it.trim() }.filter { isSafePublicHttpsUrl(it) }.distinct().take(20)
        val urlArr = JSONArray()
        for (u in safeUrls) urlArr.put(u)
        val depth = if (extractDepth.equals("advanced", ignoreCase = true)) "advanced" else "basic"
        return JSONObject().apply {
            put("urls", urlArr)
            val q = query.trim()
            if (q.isNotEmpty()) {
                put("query", q.take(400))
                put("chunks_per_source", chunksPerSource.coerceIn(1, 5))
            }
            put("extract_depth", depth)
            put("format", "markdown")
            put("timeout", timeoutSec.coerceIn(2.0, 30.0))
            put("include_images", false)
        }.toString()
    }

    fun buildTavilyExtractHttpRequest(
        urls: List<String>,
        query: String,
        apiKey: String,
        chunksPerSource: Int = 3,
    ): Request {
        val payload = buildTavilyExtractRequestJson(
            urls = urls,
            query = query,
            chunksPerSource = chunksPerSource,
        )
        return Request.Builder()
            .url(TAVILY_EXTRACT_URL)
            .header("Authorization", "Bearer ${apiKey.trim()}")
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
    }

    /**
     * Parses `POST /search` JSON response, handling both numeric & string `response_time`,
     * validating every returned URL with [isSafePublicHttpsUrl], and tagging `provider = "Tavily"`.
     */
    fun parseTavilySearchResponse(json: String, maxResults: Int = 5): TavilySearchResponse {
        return runCatching {
            val root = JSONObject(json)
            val responseTime = parseFlexibleDouble(root.opt("response_time"))
            val credits = root.optJSONObject("usage")?.let { u ->
                if (u.has("credits")) u.optInt("credits", -1).takeIf { it >= 0 } else null
            }
            val arr = root.optJSONArray("results") ?: JSONArray()
            val rawSources = mutableListOf<WebSource>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url", "").trim()
                if (!isSafePublicHttpsUrl(url)) continue
                val title = o.optString("title", "").trim().ifBlank { domainFromUrl(url) }
                val content = o.optString("content", "").replace(Regex("\\s+"), " ").trim()
                val rawContent = o.optString("raw_content", "").trim()
                val fullBody = rawContent.ifBlank { content }.take(2200)
                val snippet = content.ifBlank { fullBody }.let {
                    if (it.length <= 320) it else it.take(317).trimEnd() + "…"
                }
                rawSources += WebSource(
                    index = rawSources.size + 1,
                    title = title,
                    url = url,
                    domain = domainFromUrl(url),
                    snippet = snippet,
                    extractedText = fullBody,
                    provider = PROVIDER_TAVILY,
                )
            }
            TavilySearchResponse(
                sources = deduplicateSources(rawSources, maxResults = maxResults),
                responseTimeSec = responseTime,
                creditsUsed = credits,
                httpCode = 200,
            )
        }.getOrElse {
            TavilySearchResponse(sources = emptyList(), httpCode = 500, errorNotice = "Malformed Tavily search response")
        }
    }

    /**
     * Parses `POST /extract` JSON response, filtering every URL through [isSafePublicHttpsUrl].
     */
    fun parseTavilyExtractResponse(json: String, maxCharsPerUrl: Int = 3600): TavilyExtractResponse {
        return runCatching {
            val root = JSONObject(json)
            val responseTime = parseFlexibleDouble(root.opt("response_time"))
            val extracted = LinkedHashMap<String, String>()
            val results = root.optJSONArray("results")
            if (results != null) {
                for (i in 0 until results.length()) {
                    val o = results.optJSONObject(i) ?: continue
                    val url = o.optString("url", "").trim()
                    if (!isSafePublicHttpsUrl(url)) continue
                    val content = o.optString("raw_content", "").trim()
                    if (content.isNotEmpty()) {
                        val bounded = if (content.length <= maxCharsPerUrl) {
                            content
                        } else {
                            content.take(maxCharsPerUrl).trimEnd() + "…"
                        }
                        extracted[canonicalizeUrl(url)] = bounded
                    }
                }
            }
            val failed = LinkedHashMap<String, String>()
            val failedArr = root.optJSONArray("failed_results")
            if (failedArr != null) {
                for (i in 0 until failedArr.length()) {
                    val o = failedArr.optJSONObject(i) ?: continue
                    val url = o.optString("url", "").trim()
                    val err = o.optString("error", "extraction failed").trim()
                    if (url.isNotEmpty()) failed[url] = err
                }
            }
            TavilyExtractResponse(
                extracted = extracted,
                failedUrls = failed,
                responseTimeSec = responseTime,
                httpCode = 200,
            )
        }.getOrElse {
            TavilyExtractResponse(
                extracted = emptyMap(),
                failedUrls = emptyMap(),
                httpCode = 500,
                errorNotice = "Malformed Tavily extract response",
            )
        }
    }

    private fun parseFlexibleDouble(value: Any?): Double? = when (value) {
        is Number -> value.toDouble()
        is String -> value.trim().toDoubleOrNull()
        else -> null
    }

    /**
     * Executes `POST https://api.tavily.com/search` over TLS with `Authorization: Bearer` header,
     * DNS-rebinding protection, and `followRedirects(false)`.
     */
    suspend fun searchTavily(
        query: String,
        apiKey: String,
        searchDepth: String = HarmonyPreferences.DEFAULT_TAVILY_SEARCH_DEPTH,
        maxResults: Int = 5,
        chunksPerSource: Int = 3,
    ): TavilySearchResponse = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        val cleanQuery = query.trim()
        if (cleanKey.isEmpty()) {
            return@withContext TavilySearchResponse(
                sources = emptyList(),
                httpCode = 401,
                errorNotice = "Tavily API key missing",
            )
        }
        if (cleanQuery.isEmpty()) {
            return@withContext TavilySearchResponse(sources = emptyList(), httpCode = 200)
        }
        val freshness = WebSearchFreshness.detect(cleanQuery)
        val effectiveTopic = if (freshness != WebSearchFreshnessWindow.NONE && WebSearchFreshness.isNewsQuery(cleanQuery)) {
            "news"
        } else {
            "general"
        }
        val req = buildTavilySearchHttpRequest(
            query = cleanQuery,
            apiKey = cleanKey,
            searchDepth = searchDepth,
            maxResults = maxResults,
            chunksPerSource = chunksPerSource,
            topic = effectiveTopic,
            timeRange = freshness.tavilyTimeRange,
        )
        try {
            executeCancellable(client, req) { resp ->
                val code = resp.code
                val cls = classifyTavilyHttpStatus(code)
                if (cls.action != TavilyStatusAction.SUCCESS) {
                    return@executeCancellable TavilySearchResponse(
                        sources = emptyList(),
                        httpCode = code,
                        errorNotice = cls.userNotice,
                    )
                }
                val bounded = readBoundedTextFromBodyWithStatus(resp.body, resp.header("Content-Type"), MAX_PAGE_BYTES)
                if (bounded.truncated) {
                    return@executeCancellable TavilySearchResponse(
                        sources = emptyList(),
                        httpCode = code,
                        errorNotice = "Tavily response exceeded ${MAX_PAGE_BYTES / 1024} KiB limit (truncated) — falling back to DuckDuckGo",
                    )
                }
                parseTavilySearchResponse(bounded.text, maxResults = maxResults)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            TavilySearchResponse(
                sources = emptyList(),
                httpCode = 503,
                errorNotice = "Tavily connection failed — falling back to DuckDuckGo",
            )
        }
    }

    /**
     * Executes `POST https://api.tavily.com/extract` for up to 5 public HTTPS URLs to recover
     * clean markdown from JS-heavy SPAs when direct HTML fetch fails or returns empty content.
     */
    suspend fun extractTavilyUrls(
        urls: List<String>,
        query: String,
        apiKey: String,
        chunksPerSource: Int = 3,
        maxCharsPerUrl: Int = 3600,
    ): TavilyExtractResponse = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        val safeUrls = urls.filter { isSafePublicHttpsUrl(it) }.distinct().take(5)
        if (cleanKey.isEmpty() || safeUrls.isEmpty()) {
            return@withContext TavilyExtractResponse(emptyMap(), emptyMap(), httpCode = 400)
        }
        val req = buildTavilyExtractHttpRequest(
            urls = safeUrls,
            query = query,
            apiKey = cleanKey,
            chunksPerSource = chunksPerSource,
        )
        try {
            executeCancellable(client, req) { resp ->
                val code = resp.code
                val cls = classifyTavilyHttpStatus(code)
                if (cls.action != TavilyStatusAction.SUCCESS) {
                    return@executeCancellable TavilyExtractResponse(
                        extracted = emptyMap(),
                        failedUrls = emptyMap(),
                        httpCode = code,
                        errorNotice = cls.userNotice,
                    )
                }
                val bounded = readBoundedTextFromBodyWithStatus(resp.body, resp.header("Content-Type"), MAX_PAGE_BYTES)
                if (bounded.truncated) {
                    return@executeCancellable TavilyExtractResponse(
                        extracted = emptyMap(),
                        failedUrls = emptyMap(),
                        httpCode = code,
                        errorNotice = "Tavily extract response exceeded ${MAX_PAGE_BYTES / 1024} KiB limit (truncated)",
                    )
                }
                parseTavilyExtractResponse(bounded.text, maxCharsPerUrl = maxCharsPerUrl)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            TavilyExtractResponse(
                extracted = emptyMap(),
                failedUrls = emptyMap(),
                httpCode = 503,
                errorNotice = "Tavily extract failed",
            )
        }
    }

    /**
     * DNS-level loopback/link-local guard for BYO self-hosted SearXNG base URLs.
     * Blocks `127.0.0.0/8`, `0.0.0.0/8`, `169.254.0.0/16`, `::1`, `::`, `fe80::/10`,
     * IPv4-mapped loopback/link-local (`::ffff:127.*`), and multicast — preventing SearXNG
     * from targeting Harmony's own local `:engine` (`127.0.0.1:8080`) while still permitting
     * user self-hosted RFC-1918 LAN and Tailscale (`100.64-127.*`) instances.
     */
    fun isBlockedSearxngInetAddress(addr: InetAddress): Boolean {
        if (
            addr.isLoopbackAddress ||
            addr.isAnyLocalAddress ||
            addr.isLinkLocalAddress ||
            addr.isMulticastAddress
        ) {
            return true
        }
        val raw = addr.address
        if (raw.size == 4) {
            return isLoopbackOrLinkLocalIpv4(
                raw[0].toInt() and 0xFF,
                raw[1].toInt() and 0xFF,
            )
        }
        if (raw.size == 16) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true // fe80::/10 link-local
            if (b0 == 0xFF) return true // multicast
            val isV4Mapped = (0 until 10).all { raw[it].toInt() == 0 } &&
                (raw[10].toInt() and 0xFF) == 0xFF &&
                (raw[11].toInt() and 0xFF) == 0xFF
            if (isV4Mapped) {
                return isLoopbackOrLinkLocalIpv4(
                    raw[12].toInt() and 0xFF,
                    raw[13].toInt() and 0xFF,
                )
            }
            if (isBlockedIpv6TransitionOrSpecialUse(raw)) return true
        }
        return false
    }

    private fun isLoopbackOrLinkLocalIpv4(a: Int, b: Int): Boolean =
        a == 0 || a == 127 || (a == 169 && b == 254) || a >= 224

    /**
     * Validates a user-configured BYO SearXNG instance URL and returns a clear actionable error
     * message on rejection (`null` when valid).
     *
     * Because Android's `network_security_config.xml` enforces `<base-config cleartextTrafficPermitted="false" />`
     * for Play Data Safety & OWASP MASVS-NETWORK, non-loopback `http://` LAN/Tailscale SearXNG URLs
     * are rejected upfront with an actionable HTTPS guidance message instead of failing silently
     * at runtime with `UnknownServiceException`. Loopback, unspecified, link-local, `.internal`,
     * and cloud-metadata hosts are strictly blocked so SearXNG can never target `:engine` or metadata.
     */
    /**
     * Returns `true` strictly for safe on-device local loopback SearXNG endpoints
     * (`http://127.0.0.1:<port>` or `http://localhost:<port>` with `port in 1024..65535` and
     * `port != 8080` and `port != blockedEnginePort`), protecting Harmony's `:engine` loopback server
     * while allowing local on-device SearXNG (`http://127.0.0.1:8888`) with zero root.
     */
    fun isSafeLocalLoopbackSearxngUrl(
        rawUrl: String,
        blockedEnginePort: Int = activeEngineLoopbackPort,
    ): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > 512) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.scheme.equals("http", ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrBlank()) return false
        val rawHost = uri.host?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (rawHost != "127.0.0.1" && rawHost != "localhost") return false
        val port = uri.port
        if (port !in 1024..65535) return false
        if (port == HarmonyPreferences.DEFAULT_PORT || port == blockedEnginePort) return false
        return true
    }

    /**
     * Fast loopback TCP reachability probe (`<= 250 ms`) strictly gated by
     * [isSafeLocalLoopbackSearxngUrl] so non-loopback or `:engine` ports are NEVER probed.
     */
    suspend fun probeLocalSearxngReachable(
        url: String = DEFAULT_LOCAL_SEARXNG_URL,
        timeoutMs: Int = LOCAL_SEARXNG_CONNECT_TIMEOUT_MS.toInt(),
    ): Boolean = withContext(Dispatchers.IO) {
        if (!isSafeLocalLoopbackSearxngUrl(url)) return@withContext false
        val port = runCatching { URI(url.trim()).port }.getOrNull() ?: return@withContext false
        if (port !in 1024..65535) return@withContext false
        runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), timeoutMs.coerceIn(50, 1000))
                true
            }
        }.getOrDefault(false)
    }

    fun validateSearxngBaseUrlError(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.length > 512) {
            return "Enter a valid https:// URL or local http://127.0.0.1:8888 SearXNG URL."
        }
        val uri = runCatching { URI(trimmed) }.getOrNull()
            ?: return "Invalid SearXNG URL format."
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
            ?: return "SearXNG URL must use https:// (or local http://127.0.0.1:<port>)."
        if (!uri.userInfo.isNullOrBlank()) {
            return "SearXNG URL must not contain embedded credentials."
        }
        val rawHost = uri.host?.trim()?.lowercase(Locale.ROOT)
        if ((rawHost == "127.0.0.1" || rawHost == "localhost") && scheme == "http") {
            val port = uri.port
            if (port == HarmonyPreferences.DEFAULT_PORT || port == activeEngineLoopbackPort) {
                return "Harmony local engine port ($port) is reserved and cannot be used for SearXNG."
            }
            if (port in 1024..65535) {
                return null
            }
            return "Local SearXNG URL must specify a non-reserved port (e.g., http://127.0.0.1:8888)."
        }
        val host = rawHost?.trimEnd('.')?.removePrefix("[")?.removeSuffix("]")
            ?: return "SearXNG URL is missing a hostname."
        if (host.isEmpty()) return "SearXNG URL is missing a hostname."
        if (
            host == "localhost" ||
            host == "localhost.localdomain" ||
            host.endsWith(".localhost") ||
            host.endsWith(".localhost.localdomain") ||
            host.endsWith(".internal") ||
            host == "metadata.google.internal" ||
            host == "metadata.goog" ||
            host == "0.0.0.0" ||
            host == "::" ||
            host == "::1" ||
            host.startsWith("127.") ||
            host.startsWith("0.") ||
            host.startsWith("169.254.") ||
            host.startsWith("fe80:") ||
            host.startsWith("::ffff:127.") ||
            host.startsWith("::ffff:0.") ||
            host.startsWith("::ffff:169.254.")
        ) {
            return "Loopback, link-local, and internal metadata hosts are not allowed for SearXNG."
        }
        val hostParts = host.split('.')
        val isAllNumericLabels = hostParts.all { part ->
            part.isNotEmpty() && (
                part.all { it.isDigit() } ||
                    (part.startsWith("0x") && part.length > 2 && part.drop(2).all { it.isDigit() || it in 'a'..'f' })
                )
        }
        if (isAllNumericLabels) {
            if (hostParts.size != 4) return "Invalid numeric IP address for SearXNG."
            if (hostParts.any { it.startsWith("0x") || (it.length > 1 && it.startsWith("0")) }) {
                return "Obfuscated numeric IP addresses are not allowed for SearXNG."
            }
        }
        val ipv4 = IPV4_RE.matchEntire(host)
        if (ipv4 != null) {
            val a = ipv4.groupValues[1].toIntOrNull() ?: return "Invalid IPv4 address for SearXNG."
            val b = ipv4.groupValues[2].toIntOrNull() ?: return "Invalid IPv4 address for SearXNG."
            val c = ipv4.groupValues[3].toIntOrNull() ?: return "Invalid IPv4 address for SearXNG."
            val d = ipv4.groupValues[4].toIntOrNull() ?: return "Invalid IPv4 address for SearXNG."
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) {
                return "Invalid IPv4 address for SearXNG."
            }
            if (isLoopbackOrLinkLocalIpv4(a, b)) {
                return "Loopback, link-local, and reserved IPs are not allowed for SearXNG."
            }
        }
        if (host.contains(':')) {
            val literalAddr = runCatching { InetAddress.getByName(host) }.getOrNull()
                ?: return "Invalid IPv6 address for SearXNG."
            if (isBlockedSearxngInetAddress(literalAddr)) {
                return "Loopback, link-local, and multicast IPv6 addresses are not allowed for SearXNG."
            }
        }
        if (scheme == "http") {
            return "Android blocks cleartext HTTP on LAN — enable HTTPS (--tls) or Tailscale Serve for your SearXNG instance."
        }
        if (scheme != "https") {
            return "SearXNG URL must use https://."
        }
        return null
    }

    fun isValidSearxngBaseUrl(rawUrl: String): Boolean = validateSearxngBaseUrlError(rawUrl) == null

    /**
     * Builds the DuckDuckGo HTML Lite query URL, injecting `df=d|w|m` when a time-sensitive
     * freshness window is detected (`[B6]`).
     */
    fun buildDuckDuckGoSearchUrl(
        encodedQuery: String,
        freshness: WebSearchFreshnessWindow = WebSearchFreshnessWindow.NONE,
    ): String {
        val base = "https://html.duckduckgo.com/html/?q=$encodedQuery"
        return if (freshness.ddgDfParam.isNotEmpty()) "$base&df=${freshness.ddgDfParam}" else base
    }

    /**
     * Appends Google-compatible `tbs=qdr:d|w|m` freshness window query parameter when [freshness]
     * is active and `tbs=` is not already specified.
     */
    fun appendGoogleTbsParam(
        url: String,
        freshness: WebSearchFreshnessWindow,
    ): String {
        if (freshness.googleTbsParam.isEmpty() || url.contains("tbs=", ignoreCase = true)) return url
        val sep = if (url.contains('?')) "&" else "?"
        return "$url${sep}tbs=${freshness.googleTbsParam}"
    }

    /**
     * Normalizes a user-configured SearXNG base URL (e.g. `https://searx.example.org` or
     * `https://searx.example.org/search`) into `<base>/search?q=<encoded>&format=json`
     * (plus `&time_range=day|week|month` when [freshness] is active).
     */
    fun normalizeSearxngSearchUrl(
        rawBaseUrl: String,
        encodedQuery: String,
        freshness: WebSearchFreshnessWindow = WebSearchFreshnessWindow.NONE,
    ): String? {
        if (!isValidSearxngBaseUrl(rawBaseUrl)) return null
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        val baseWithPath = if (trimmed.contains("?")) {
            trimmed
        } else if (trimmed.endsWith("/search", ignoreCase = true)) {
            trimmed
        } else {
            "$trimmed/search"
        }
        val sep = if (baseWithPath.contains('?')) "&" else "?"
        val hasFormat = baseWithPath.contains("format=json", ignoreCase = true)
        val withQuery = if (hasFormat) {
            "$baseWithPath${sep}q=$encodedQuery"
        } else {
            "$baseWithPath${sep}q=$encodedQuery&format=json"
        }
        return if (freshness.searxngTimeRange.isNotEmpty() && !withQuery.contains("time_range=", ignoreCase = true)) {
            "$withQuery&time_range=${freshness.searxngTimeRange}"
        } else {
            withQuery
        }
    }

    /**
     * Normalizes a valid SearXNG base URL into `<base>/search?q=<encoded>` (HTML format without
     * `format=json`) for automatic fallback when stock SearXNG disables the JSON API.
     */
    fun normalizeSearxngHtmlSearchUrl(
        rawBaseUrl: String,
        encodedQuery: String,
        freshness: WebSearchFreshnessWindow = WebSearchFreshnessWindow.NONE,
    ): String? {
        if (!isValidSearxngBaseUrl(rawBaseUrl)) return null
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        val withoutFormat = trimmed
            .replace(Regex("([?&])format=json(&|$)", RegexOption.IGNORE_CASE)) { m ->
                if (m.groupValues[1] == "?" && m.groupValues[2] == "&") "?" else m.groupValues[2]
            }
            .trimEnd('?', '&', '/')
        val baseWithPath = if (withoutFormat.contains("?")) {
            withoutFormat
        } else if (withoutFormat.endsWith("/search", ignoreCase = true)) {
            withoutFormat
        } else {
            "$withoutFormat/search"
        }
        val sep = if (baseWithPath.contains('?')) "&" else "?"
        val withQuery = "$baseWithPath${sep}q=$encodedQuery"
        return if (freshness.searxngTimeRange.isNotEmpty() && !withQuery.contains("time_range=", ignoreCase = true)) {
            "$withQuery&time_range=${freshness.searxngTimeRange}"
        } else {
            withQuery
        }
    }

    /**
     * Builds the free zero-key Jina Reader URL (`https://r.jina.ai/<targetUrl>`), strictly
     * validating [targetUrl] with [isSafePublicHttpsUrl] first and rejecting `jina.ai` plus ALL
     * `*.jina.ai` subdomains (`r.jina.ai`, `s.jina.ai`, etc.) to prevent recursion/SSRF.
     */
    fun buildJinaReaderUrl(targetUrl: String): String? {
        val trimmed = targetUrl.trim()
        if (!isSafePublicHttpsUrl(trimmed)) return null
        val host = domainFromUrl(trimmed).trimEnd('.')
        if (host == "jina.ai" || host.endsWith(".jina.ai")) return null
        return "$JINA_READER_PREFIX$trimmed"
    }

    /**
     * Pure heuristic deciding whether direct HTML extraction failed or yielded an empty JS SPA
     * shell and should automatically fall back to the free zero-key Markdown reader (`r.jina.ai`).
     */
    fun shouldFallbackToJsReader(rawHtml: String?, extractedText: String): Boolean {
        if (rawHtml == null) return true
        val clean = extractedText.trim()
        if (clean.length < 350) return true
        if (SPA_MARKER_RE.containsMatchIn(rawHtml)) {
            val density = if (rawHtml.isNotEmpty()) clean.length.toDouble() / rawHtml.length.toDouble() else 0.0
            if (clean.length < 650 || density < 0.025) {
                return true
            }
        }
        return false
    }

    /**
     * Cleans Jina Reader markdown output by stripping preamble boilerplate and embedded data-URI
     * image bloat, returning crisp bounded LLM-ready Markdown. Rejects HTTP 4xx/5xx error warning
     * responses (`#50`: e.g., `Warning: Target URL returned error 403`) so blocked responses are
     * never ingested as valid read pages.
     */
    fun cleanJinaMarkdown(rawMarkdown: String, maxChars: Int = 2200): ExtractedPage {
        if (rawMarkdown.isBlank()) return ExtractedPage("", "", "")
        var title = ""
        val bodyLines = mutableListOf<String>()
        var inHeader = true
        var sawHttpErrorWarning = false
        for (line in rawMarkdown.replace("\r\n", "\n").lines()) {
            val t = line.trim()
            if (JINA_ERROR_WARNING_RE.containsMatchIn(t)) {
                sawHttpErrorWarning = true
                continue
            }
            if (inHeader) {
                when {
                    t.startsWith("Title:", ignoreCase = true) -> {
                        title = t.substringAfter(':').trim()
                        continue
                    }
                    t.startsWith("URL Source:", ignoreCase = true) ||
                        t.startsWith("Published Time:", ignoreCase = true) ||
                        t.startsWith("Markdown Content:", ignoreCase = true) ||
                        t.startsWith("Warning:", ignoreCase = true) -> continue
                    t.isEmpty() -> continue
                    else -> {
                        inHeader = false
                        bodyLines += line
                    }
                }
            } else {
                bodyLines += line
            }
        }
        val cleaned = stripJinaDataImagesLinear(bodyLines.joinToString("\n"))
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
        if (cleaned.isBlank() || (sawHttpErrorWarning && cleaned.length < 300)) {
            return ExtractedPage("", "", "")
        }
        val bounded = if (cleaned.length <= maxChars) cleaned else cleaned.take(maxChars).trimEnd() + "…"
        val excerpt = bounded.replace(Regex("\\s+"), " ").trim().let {
            if (it.length <= 220) it else it.take(217).trimEnd() + "…"
        }
        return ExtractedPage(title = title, excerpt = excerpt, cleanText = bounded)
    }

    private fun monotonicNowMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * Free zero-key JavaScript-capable Markdown page reader via `GET https://r.jina.ai/<url>`.
     * Enforces strict public-HTTPS SSRF validation, `>= 3.2 s` monotonic client-side spacing (< 20 RPM),
     * `<= 128 KiB` response cap, `safePublicDns`, and `followRedirects(false)`.
     */
    suspend fun fetchViaJinaReader(
        targetUrl: String,
        maxChars: Int = 2200,
        nowMs: () -> Long = { monotonicNowMs() },
    ): ExtractedPage? = withContext(Dispatchers.IO) {
        val readerUrl = buildJinaReaderUrl(targetUrl) ?: return@withContext null
        jinaRateMutex.withLock {
            val now = nowMs()
            if (lastJinaRequestMs != Long.MIN_VALUE) {
                val elapsed = now - lastJinaRequestMs
                // Guard against backwards clock step if a caller injects wall-clock time (#353):
                // never skip rate-limit spacing when elapsed < 0.
                val waitMs = when {
                    elapsed < 0L -> JINA_MIN_INTERVAL_MS
                    elapsed < JINA_MIN_INTERVAL_MS -> JINA_MIN_INTERVAL_MS - elapsed
                    else -> 0L
                }
                if (waitMs > 0L) {
                    delay(waitMs)
                }
            }
            lastJinaRequestMs = nowMs()
        }

        val req = Request.Builder()
            .url(readerUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/markdown")
            .header("X-Return-Format", "markdown")
            .get()
            .build()

        try {
            executeCancellable(client, req) { resp ->
                if (!resp.isSuccessful) return@executeCancellable null
                val rawMd = readBoundedTextFromBody(resp.body, resp.header("Content-Type"), MAX_JINA_READER_BYTES)
                val page = cleanJinaMarkdown(rawMd, maxChars = maxChars)
                if (page.cleanText.isBlank()) null else page
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Queries a validated local (`http://127.0.0.1:8888`) or custom HTTPS SearXNG instance:
     * 1. Tries `<base>/search?q=...&format=json` first.
     * 2. If the instance is reachable but returns `403`/`400` or empty JSON (stock `settings.yml`
     *    default without `json` enabled), automatically falls back to standard HTML
     *    `<base>/search?q=...` and parses `<article class="result">` via [parseSearxngHtml].
     * 3. Enforces strict public-HTTPS SSRF filtering on EVERY returned search result URL.
     */
    suspend fun searchSearxng(
        baseUrl: String,
        query: String,
        maxResults: Int = 5,
    ): List<WebSource> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty() || !isValidSearxngBaseUrl(baseUrl)) return@withContext emptyList()
        val encoded = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.name())
        val freshness = WebSearchFreshness.detect(cleanQuery)
        val jsonUrl = normalizeSearxngSearchUrl(baseUrl, encoded, freshness = freshness) ?: return@withContext emptyList()
        val activeClient = if (isSafeLocalLoopbackSearxngUrl(baseUrl)) localSearxngClient else searxngClient
        val jsonReq = Request.Builder()
            .url(jsonUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        var reachedServer = false
        try {
            val jsonHits = executeCancellable(activeClient, jsonReq) { resp ->
                reachedServer = true
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val bounded = readBoundedTextFromBodyWithStatus(resp.body, resp.header("Content-Type"), MAX_PAGE_BYTES)
                if (bounded.truncated) {
                    runCatching { android.util.Log.w("WebResearchEngine", "SearXNG response exceeded ${MAX_PAGE_BYTES / 1024} KiB cap (truncated)") }
                    return@executeCancellable emptyList()
                }
                deduplicateSources(parseSearxngJson(bounded.text, maxResults = maxResults), maxResults = maxResults)
            }
            if (jsonHits.isNotEmpty()) return@withContext jsonHits
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: ConnectException) {
            return@withContext emptyList()
        } catch (_: SocketTimeoutException) {
            return@withContext emptyList()
        } catch (_: UnknownHostException) {
            return@withContext emptyList()
        } catch (_: Throwable) {
            // Fall through only if server was reachable
        }

        if (!reachedServer) return@withContext emptyList()
        val htmlUrl = normalizeSearxngHtmlSearchUrl(baseUrl, encoded, freshness = freshness) ?: return@withContext emptyList()
        val htmlReq = Request.Builder()
            .url(htmlUrl)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
            .get()
            .build()
        try {
            executeCancellable(activeClient, htmlReq) { resp ->
                if (!resp.isSuccessful) return@executeCancellable emptyList()
                val bounded = readBoundedTextFromBodyWithStatus(resp.body, resp.header("Content-Type"), MAX_PAGE_BYTES)
                if (bounded.text.isBlank()) return@executeCancellable emptyList()
                deduplicateSources(parseSearxngHtml(bounded.text, maxResults = maxResults), maxResults = maxResults)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Free-first zero-config hybrid search router:
     * - [WebSearchProvider.AUTO]: tries custom SearXNG (if configured) -> auto-detected local
     *   loopback SearXNG (`http://127.0.0.1:8888`, `< 2 ms` fast-fail when absent) -> optional
     *   Tavily BYOK -> seamless DuckDuckGo + Wikipedia fallback.
     * - [WebSearchProvider.SEARXNG]: tries custom SearXNG (if valid) or auto-detected local
     *   loopback SearXNG (`http://127.0.0.1:8888`), then seamlessly falls back to DuckDuckGo +
     *   Wikipedia whenever unconfigured/unreachable/empty (never dead-ends!). Still rejects
     *   explicitly configured invalid/cleartext-LAN URLs with actionable HTTPS guidance.
     * - [WebSearchProvider.DUCKDUCKGO]: strictly zero-key DuckDuckGo + Wikipedia.
     * - [WebSearchProvider.TAVILY]: strictly Tavily (surfaces exact `401`/`432`/`433` error).
     */
    suspend fun searchHybrid(
        query: String,
        provider: WebSearchProvider = WebSearchProvider.AUTO,
        tavilyApiKey: String = "",
        tavilySearchDepth: String = HarmonyPreferences.DEFAULT_TAVILY_SEARCH_DEPTH,
        maxResults: Int = 5,
        chunksPerSource: Int = 3,
        customSearchEndpoint: String = "",
        nowMs: Long = System.currentTimeMillis(),
        localSearxngUrl: String = DEFAULT_LOCAL_SEARXNG_URL,
        searxngExecutor: suspend (String, String, Int) -> List<WebSource> = { base, q, m ->
            searchSearxng(base, q, maxResults = m)
        },
        tavilyExecutor: suspend (String, String, String, Int, Int) -> TavilySearchResponse = { q, k, d, m, c ->
            searchTavily(q, k, d, m, c)
        },
        ddgExecutor: suspend (String, Int, String) -> List<WebSource> = { q, m, custom ->
            searchWeb(q, maxResults = m, customSearchEndpoint = custom)
        },
    ): HybridSearchOutcome {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return HybridSearchOutcome(emptyList(), PROVIDER_DUCKDUCKGO)
        }
        val cleanKey = tavilyApiKey.trim()
        val cleanSearxng = customSearchEndpoint.trim()

        if (provider == WebSearchProvider.DUCKDUCKGO) {
            val ddg = ddgExecutor(cleanQuery, maxResults, "")
            return HybridSearchOutcome(sources = ddg, activeProvider = PROVIDER_DUCKDUCKGO)
        }

        if (provider == WebSearchProvider.SEARXNG) {
            if (cleanSearxng.isNotEmpty()) {
                val searxErr = validateSearxngBaseUrlError(cleanSearxng)
                if (searxErr != null) {
                    return HybridSearchOutcome(
                        sources = emptyList(),
                        activeProvider = PROVIDER_SEARXNG,
                        errorMessage = searxErr,
                    )
                }
                val srcs = searxngExecutor(cleanSearxng, cleanQuery, maxResults)
                if (srcs.isNotEmpty()) {
                    return HybridSearchOutcome(sources = srcs, activeProvider = PROVIDER_SEARXNG)
                }
            } else if (isSafeLocalLoopbackSearxngUrl(localSearxngUrl)) {
                val localHits = searxngExecutor(localSearxngUrl, cleanQuery, maxResults)
                if (localHits.isNotEmpty()) {
                    return HybridSearchOutcome(sources = localHits, activeProvider = PROVIDER_SEARXNG)
                }
            }
            // Seamless zero-config fallback to DuckDuckGo + Wikipedia whenever SearXNG is blank or unreachable
            val ddg = ddgExecutor(cleanQuery, maxResults, "")
            return HybridSearchOutcome(sources = ddg, activeProvider = PROVIDER_DUCKDUCKGO)
        }

        if (provider == WebSearchProvider.TAVILY) {
            if (cleanKey.isEmpty()) {
                return HybridSearchOutcome(
                    sources = emptyList(),
                    activeProvider = PROVIDER_TAVILY,
                    errorMessage = "Tavily API key not set. Add a key in Settings → Web Research → Advanced or switch to Auto.",
                )
            }
            val resp = tavilyExecutor(cleanQuery, cleanKey, tavilySearchDepth, maxResults, chunksPerSource)
            val cls = classifyTavilyHttpStatus(resp.httpCode)
            if (cls.action != TavilyStatusAction.SUCCESS) {
                return HybridSearchOutcome(
                    sources = emptyList(),
                    activeProvider = PROVIDER_TAVILY,
                    errorMessage = resp.errorNotice.ifBlank { cls.userNotice },
                )
            }
            return HybridSearchOutcome(sources = resp.sources, activeProvider = PROVIDER_TAVILY)
        }

        // AUTO:
        // 1) If user explicitly configured a valid custom SearXNG URL -> try it first
        if (isValidSearxngBaseUrl(cleanSearxng)) {
            val sx = searxngExecutor(cleanSearxng, cleanQuery, maxResults)
            if (sx.isNotEmpty()) {
                return HybridSearchOutcome(sources = sx, activeProvider = PROVIDER_SEARXNG)
            }
        } else if (cleanSearxng.isEmpty() && isSafeLocalLoopbackSearxngUrl(localSearxngUrl)) {
            // 2) Zero-config auto-detection of local on-device SearXNG (http://127.0.0.1:8888)
            val localSx = searxngExecutor(localSearxngUrl, cleanQuery, maxResults)
            if (localSx.isNotEmpty()) {
                return HybridSearchOutcome(sources = localSx, activeProvider = PROVIDER_SEARXNG)
            }
        }

        // 3) If power user explicitly saved Tavily BYOK key & not cooling down -> try Tavily, fallback to DDG
        if (cleanKey.isNotEmpty() && nowMs >= tavilyCooldownUntilMs) {
            val resp = tavilyExecutor(cleanQuery, cleanKey, tavilySearchDepth, maxResults, chunksPerSource)
            val cls = classifyTavilyHttpStatus(resp.httpCode)
            if (cls.action == TavilyStatusAction.SUCCESS && resp.sources.isNotEmpty()) {
                return HybridSearchOutcome(sources = resp.sources, activeProvider = PROVIDER_TAVILY)
            }
            if (cls.cooldownMs > 0L) {
                tavilyCooldownUntilMs = nowMs + cls.cooldownMs
            }
            val notice = if (cls.action != TavilyStatusAction.SUCCESS) {
                resp.errorNotice.ifBlank { cls.userNotice }
            } else {
                ""
            }
            val ddg = ddgExecutor(cleanQuery, maxResults, "")
            return HybridSearchOutcome(
                sources = ddg,
                activeProvider = PROVIDER_DUCKDUCKGO,
                notice = notice,
            )
        }

        // 4) Zero-friction 100% free default: DuckDuckGo + Wikipedia
        val ddg = ddgExecutor(cleanQuery, maxResults, "")
        return HybridSearchOutcome(sources = ddg, activeProvider = PROVIDER_DUCKDUCKGO)
    }

    /**
     * Searches the open web via zero-key DuckDuckGo HTML Lite + Wikipedia OpenSearch (plus
     * optional user-configured SearXNG JSON endpoint), deduplicating across URLs & domains.
     */
    suspend fun searchWeb(
        query: String,
        maxResults: Int = 5,
        customSearchEndpoint: String = "",
        customSearchKey: String = "",
    ): List<WebSource> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@withContext emptyList()
        val encoded = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.name())
        val freshness = WebSearchFreshness.detect(cleanQuery)

        val combined = coroutineScope {
            val jobs = mutableListOf(
                async {
                    val url = buildDuckDuckGoSearchUrl(encoded, freshness)
                    val body = fetchBoundedText(url)?.second.orEmpty()
                    parseDuckDuckGoHtml(body, maxResults = maxResults)
                },
                async {
                    val url = "https://en.wikipedia.org/w/api.php?action=opensearch&format=json&limit=3&search=$encoded"
                    val body = fetchBoundedText(url)?.second.orEmpty()
                    parseWikipediaOpenSearch(body, maxResults = 3)
                },
            )
            val customTrim = customSearchEndpoint.trim()
            if (customTrim.isNotEmpty() && isSafePublicHttpsUrl(customTrim)) {
                jobs += async {
                    val sep = if (customTrim.contains('?')) "&" else "?"
                    val baseUrl = "$customTrim${sep}q=$encoded&format=json"
                    val withTimeRange = if (freshness.searxngTimeRange.isNotEmpty() && !baseUrl.contains("time_range=", ignoreCase = true)) {
                        "$baseUrl&time_range=${freshness.searxngTimeRange}"
                    } else {
                        baseUrl
                    }
                    val url = appendGoogleTbsParam(withTimeRange, freshness)
                    val body = fetchBoundedText(url, bearerKey = customSearchKey)?.second.orEmpty()
                    parseSearxngJson(body, maxResults = maxResults)
                }
            }
            jobs.awaitAll().flatten()
        }

        deduplicateSources(combined, maxResults = maxResults)
    }

    /**
     * Fetches and cleans top `maxPages` web pages concurrently on `Dispatchers.IO` with strict
     * `256 KiB` byte caps and post-redirect SSRF validation. Whenever direct HTML scraping fails
     * or yields an empty JS SPA shell, automatically falls back to the free zero-key Markdown
     * reader (`r.jina.ai`, rate-limited `<= 3` calls/run) when `jsMarkdownReaderEnabled == true`.
     */
    suspend fun fetchPagesParallel(
        sources: List<WebSource>,
        maxPages: Int = 5,
        maxCharsPerPage: Int = 2200,
        tavilyApiKey: String = "",
        query: String = "",
        allowTavilyExtractFallback: Boolean = false,
        jsMarkdownReaderEnabled: Boolean = false,
    ): List<WebSource> = withContext(Dispatchers.IO) {
        val targets = sources.take(maxPages.coerceIn(1, 8))
        val initialPairs = coroutineScope {
            targets.mapIndexed { idx, src ->
                async {
                    // Tavily already returns clean query-ranked semantic chunks; avoid redundant HTML scrape
                    if (src.provider == PROVIDER_TAVILY && src.extractedText.length >= 260) {
                        Pair(src.copy(index = idx + 1), false)
                    } else {
                        val fetched = fetchBoundedText(src.url)
                        if (fetched == null) {
                            Pair(src.copy(index = idx + 1), true)
                        } else {
                            val (finalUrl, html) = fetched
                            val page = extractReadableText(html, maxChars = maxCharsPerPage)
                            val updated = src.copy(
                                index = idx + 1,
                                url = finalUrl,
                                domain = domainFromUrl(finalUrl).ifBlank { src.domain },
                                title = src.title.ifBlank { page.title.ifBlank { src.domain } },
                                snippet = src.snippet.ifBlank { page.excerpt },
                                extractedText = page.cleanText.ifBlank { src.extractedText.ifBlank { src.snippet } },
                            )
                            val needsJs = shouldFallbackToJsReader(html, page.cleanText)
                            Pair(updated, needsJs)
                        }
                    }
                }
            }.awaitAll()
        }

        val mutableResults = initialPairs.map { it.first }.toMutableList()
        if (jsMarkdownReaderEnabled) {
            var jinaCalls = 0
            for (i in initialPairs.indices) {
                if (jinaCalls >= JINA_MAX_CALLS_PER_RUN) break
                val (src, needsJs) = initialPairs[i]
                if (!needsJs) continue
                if (buildJinaReaderUrl(src.url) == null) continue
                jinaCalls++
                val mdPage = fetchViaJinaReader(src.url, maxChars = maxCharsPerPage)
                if (mdPage != null && mdPage.cleanText.length > src.extractedText.length) {
                    mutableResults[i] = src.copy(
                        title = src.title.ifBlank { mdPage.title.ifBlank { src.domain } },
                        snippet = src.snippet.ifBlank { mdPage.excerpt },
                        extractedText = mdPage.cleanText,
                        provider = PROVIDER_WEB_MARKDOWN,
                    )
                }
            }
        }

        if (allowTavilyExtractFallback && tavilyApiKey.isNotBlank()) {
            val sparseUrls = mutableResults.filter { it.extractedText.length < 180 }.map { it.url }.take(3)
            if (sparseUrls.isNotEmpty()) {
                val ext = extractTavilyUrls(
                    urls = sparseUrls,
                    query = query,
                    apiKey = tavilyApiKey,
                    chunksPerSource = 3,
                    maxCharsPerUrl = maxCharsPerPage,
                )
                if (ext.extracted.isNotEmpty()) {
                    return@withContext mutableResults.map { src ->
                        val recovered = ext.extracted[canonicalizeUrl(src.url)]
                        if (!recovered.isNullOrBlank()) {
                            src.copy(
                                extractedText = recovered,
                                snippet = src.snippet.ifBlank { recovered.take(220) },
                                provider = src.provider.ifBlank { PROVIDER_TAVILY },
                            )
                        } else {
                            src
                        }
                    }
                }
            }
        }
        mutableResults.toList()
    }

    /**
     * Fetches a single user-pasted safe `https://` URL and builds a grounded [WebSource],
     * automatically falling back to the free zero-key Markdown reader (`r.jina.ai`) — or optional
     * Tavily Extract — whenever direct HTML fetch fails or returns an empty JS SPA shell.
     */
    suspend fun fetchSingleUrlSource(
        rawUrl: String,
        maxChars: Int = 3600,
        tavilyApiKey: String = "",
        query: String = "",
        allowTavilyExtractFallback: Boolean = false,
        jsMarkdownReaderEnabled: Boolean = false,
    ): WebSource? = withContext(Dispatchers.IO) {
        if (!isSafePublicHttpsUrl(rawUrl)) return@withContext null
        val fetched = fetchBoundedText(rawUrl)
        var fallbackCandidate: WebSource? = null
        if (fetched != null) {
            val (finalUrl, html) = fetched
            val page = extractReadableText(html, maxChars = maxChars)
            val domain = domainFromUrl(finalUrl)
            val directSrc = WebSource(
                index = 1,
                title = page.title.ifBlank { domain },
                url = finalUrl,
                domain = domain,
                snippet = page.excerpt.ifBlank { "Web page from $domain" },
                extractedText = page.cleanText,
                provider = PROVIDER_DIRECT_URL,
            )
            if (!shouldFallbackToJsReader(html, page.cleanText)) {
                return@withContext directSrc
            }
            fallbackCandidate = directSrc
        }
        if (jsMarkdownReaderEnabled) {
            val mdPage = fetchViaJinaReader(rawUrl, maxChars = maxChars)
            if (mdPage != null && mdPage.cleanText.isNotBlank()) {
                val domain = domainFromUrl(rawUrl)
                return@withContext WebSource(
                    index = 1,
                    title = mdPage.title.ifBlank { fallbackCandidate?.title.orEmpty().ifBlank { domain } },
                    url = rawUrl,
                    domain = domain,
                    snippet = mdPage.excerpt.ifBlank { "Web page from $domain" },
                    extractedText = mdPage.cleanText,
                    provider = PROVIDER_WEB_MARKDOWN,
                )
            }
        }
        if (allowTavilyExtractFallback && tavilyApiKey.isNotBlank()) {
            val ext = extractTavilyUrls(
                urls = listOf(rawUrl),
                query = query,
                apiKey = tavilyApiKey,
                chunksPerSource = 3,
                maxCharsPerUrl = maxChars,
            )
            val recovered = ext.extracted[canonicalizeUrl(rawUrl)] ?: ext.extracted.values.firstOrNull()
            if (!recovered.isNullOrBlank()) {
                val domain = domainFromUrl(rawUrl)
                return@withContext WebSource(
                    index = 1,
                    title = fallbackCandidate?.title.orEmpty().ifBlank { domain },
                    url = rawUrl,
                    domain = domain,
                    snippet = recovered.take(220),
                    extractedText = recovered,
                    provider = PROVIDER_TAVILY,
                )
            }
        }
        fallbackCandidate
    }

    fun deduplicateSources(sources: List<WebSource>, maxResults: Int): List<WebSource> {
        val seenUrls = HashSet<String>()
        val domainCounts = HashMap<String, Int>()
        val out = mutableListOf<WebSource>()
        for (src in sources) {
            if (!isSafePublicHttpsUrl(src.url)) continue
            val canon = canonicalizeUrl(src.url)
            if (!seenUrls.add(canon)) continue
            val dom = src.domain.ifBlank { domainFromUrl(src.url) }
            val usedForDomain = domainCounts[dom] ?: 0
            if (usedForDomain >= 2) continue
            domainCounts[dom] = usedForDomain + 1
            out += src.copy(index = out.size + 1, domain = dom)
            if (out.size >= maxResults) break
        }
        return out
    }

    private fun unwrapDuckDuckGoHref(href: String): String {
        val norm = if (href.startsWith("//")) "https:$href" else href
        val uddgIdx = norm.indexOf("uddg=")
        if (uddgIdx >= 0) {
            val tail = norm.substring(uddgIdx + 5).substringBefore('&')
            return runCatching { URLDecoder.decode(tail, StandardCharsets.UTF_8.name()) }.getOrDefault(norm)
        }
        return norm
    }

    private fun canonicalizeUrl(url: String): String =
        url.trim().substringBefore('#').trimEnd('/').lowercase()

    /**
     * Resolves a redirect `Location` header against `currentUrl` and validates the target
     * against [isSafePublicHttpsUrl] BEFORE any wire request is sent (blocks pre-redirect SSRF
     * such as `302 Location: http://127.0.0.1:8080/...` or private LAN targets).
     */
    fun resolveSafeRedirectUrl(currentUrl: String, locationHeader: String?): String? {
        val loc = locationHeader?.trim().orEmpty()
        if (loc.isEmpty()) return null
        val resolved = runCatching { URI(currentUrl).resolve(loc).toString() }.getOrNull() ?: return null
        return if (isSafePublicHttpsUrl(resolved)) resolved else null
    }

    /**
     * Resolves a charset name safely (supporting `windows-1256`, `cp1256`, `iso-8859-6`,
     * `windows-1252`, `iso-8859-1`, `utf-8`, etc.).
     */
    internal fun resolveSafeCharset(rawName: String?): Charset? {
        val clean = rawName?.trim()?.trim('"', '\'')?.lowercase(Locale.ROOT).orEmpty()
        if (clean.isEmpty()) return null
        val mapped = when (clean) {
            "utf8", "utf-8" -> "UTF-8"
            "win-1256", "win1256", "cp1256", "windows-1256" -> "windows-1256"
            "iso-8859-6", "iso8859-6", "arabic", "asmo-708", "ecma-114" -> "ISO-8859-6"
            "win-1252", "win1252", "cp1252", "windows-1252" -> "windows-1252"
            "iso-8859-1", "iso8859-1", "latin1", "latin-1" -> "ISO-8859-1"
            else -> clean
        }
        return runCatching { Charset.forName(mapped) }.getOrNull()
    }

    /**
     * Detects response character encoding in strict priority order:
     * 1. HTTP `Content-Type` header `charset=...`
     * 2. UTF-8 / UTF-16 BOM
     * 3. HTML `<meta charset="...">` / `<meta http-equiv="Content-Type" content="...; charset=...">`
     *    or XML `<?xml ... encoding="..."?>` within the first `4,096` bytes
     * 4. Fallback to `UTF-8`
     */
    fun decodeResponseBytes(bytes: ByteArray, contentTypeHeader: String? = null): String {
        if (bytes.isEmpty()) return ""
        val headerCharset = contentTypeHeader?.let { ct ->
            ct.toMediaTypeOrNull()?.charset()
                ?: HEADER_CHARSET_RE.find(ct)?.groupValues?.getOrNull(1)?.let { resolveSafeCharset(it) }
        }
        if (headerCharset != null) {
            return String(bytes, headerCharset)
        }
        // BOM detection
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFE && b1 == 0xFF) return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
            if (b0 == 0xFF && b1 == 0xFE) return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        }
        // Sniff <meta charset> / <meta http-equiv="Content-Type"> / <?xml encoding> from ASCII head
        val headStr = String(bytes, 0, minOf(bytes.size, 4_096), StandardCharsets.ISO_8859_1)
        val metaName = META_CHARSET_RE.find(headStr)?.groupValues?.getOrNull(1)
            ?: XML_ENCODING_RE.find(headStr)?.groupValues?.getOrNull(1)
        val metaCharset = resolveSafeCharset(metaName)
        return String(bytes, metaCharset ?: StandardCharsets.UTF_8)
    }

    internal data class BoundedBytesResult(
        val bytes: ByteArray,
        val truncated: Boolean,
    )

    internal data class BoundedTextResult(
        val text: String,
        val truncated: Boolean,
    )

    /**
     * Strips 1..3 trailing bytes forming an incomplete multi-byte UTF-8 sequence when a raw byte
     * stream was truncated at an arbitrary byte limit (#347).
     */
    internal fun trimTrailingIncompleteUtf8(bytes: ByteArray): ByteArray {
        if (bytes.isEmpty()) return bytes
        var end = bytes.size
        var contCount = 0
        while (end > 0 && contCount < 3 && (bytes[end - 1].toInt() and 0xC0) == 0x80) {
            end--
            contCount++
        }
        if (end == 0) return bytes
        val lead = bytes[end - 1].toInt() and 0xFF
        val expectedLen = when {
            lead < 0x80 -> 1
            lead in 0xC2..0xDF -> 2
            lead in 0xE0..0xEF -> 3
            lead in 0xF0..0xF4 -> 4
            else -> 1
        }
        val actualLen = contCount + 1
        return if (actualLen < expectedLen) {
            bytes.copyOf(end - 1)
        } else {
            bytes
        }
    }

    /**
     * Reads up to [maxBytes] from [stream] and performs a `+1`-byte overflow probe so callers can
     * distinguish an exact-length response from a truncated response (#347).
     */
    internal fun readBoundedBytesWithStatus(stream: InputStream, maxBytes: Int): BoundedBytesResult {
        val safeMax = maxBytes.coerceAtLeast(0)
        val buf = ByteArray(8192)
        val out = ByteArrayOutputStream(minOf(safeMax, 16_384).coerceAtLeast(64))
        var total = 0
        while (total < safeMax) {
            val toRead = minOf(buf.size, safeMax - total)
            val n = stream.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        val truncated = if (total == safeMax) {
            runCatching { stream.read() != -1 }.getOrDefault(false)
        } else {
            false
        }
        return BoundedBytesResult(bytes = out.toByteArray(), truncated = truncated)
    }

    private fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray {
        val buf = ByteArray(8192)
        val out = ByteArrayOutputStream(minOf(maxBytes, 16_384))
        var total = 0
        while (total < maxBytes) {
            val toRead = minOf(buf.size, maxBytes - total)
            val n = stream.read(buf, 0, toRead)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    internal fun readBoundedTextFromBodyWithStatus(
        body: ResponseBody?,
        contentTypeHeader: String?,
        maxBytes: Int,
    ): BoundedTextResult {
        if (body == null) return BoundedTextResult(text = "", truncated = false)
        val ct = contentTypeHeader ?: body.contentType()?.toString()
        val res = readBoundedBytesWithStatus(body.byteStream(), maxBytes)
        val resolvedCharset = ct?.let { header ->
            header.toMediaTypeOrNull()?.charset()
                ?: HEADER_CHARSET_RE.find(header)?.groupValues?.getOrNull(1)?.let { resolveSafeCharset(it) }
        }
        val safeBytes = if (res.truncated && (resolvedCharset == null || resolvedCharset == StandardCharsets.UTF_8)) {
            trimTrailingIncompleteUtf8(res.bytes)
        } else {
            res.bytes
        }
        return BoundedTextResult(
            text = decodeResponseBytes(safeBytes, ct),
            truncated = res.truncated,
        )
    }

    private fun readBoundedTextFromBody(body: ResponseBody?, contentTypeHeader: String?, maxBytes: Int): String =
        readBoundedTextFromBodyWithStatus(body, contentTypeHeader, maxBytes).text

    /**
     * Streaming O(N) zero-backtracking HTML byte filter that skips heavy `<script>`, `<style>`,
     * `<svg>`, `<noscript>`, and `<!-- ... -->` blocks on-the-fly while reading up to
     * [maxWireScanBytes] (`6 MiB`) of decompressed wire bytes and retaining at most
     * [maxKeptBytes] (`256 KiB`) of filtered markup (preserving `<meta charset>`, `<title>`,
     * and late `<article>`/`<main>` sections on `5 MB` pages while keeping `293.8:1` gzip-bomb
     * heap & CPU strictly bounded!).
     */
    internal fun readBoundedHtmlFilteredBytes(
        stream: InputStream,
        maxKeptBytes: Int = MAX_PAGE_BYTES,
        maxWireScanBytes: Int = MAX_HTML_WIRE_SCAN_BYTES,
    ): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxKeptBytes, 32_768))
        val buf = ByteArray(8192)
        val tagBuf = ByteArray(16)
        var tagLen = 0

        // State machine constants
        val stNormal = 0
        val stTagOpen = 1
        val stSkipComment = 2
        val stSkipRaw = 3
        val stSkipSvgOpenTag = 4
        val stSkipSvgBody = 5

        var state = stNormal
        var dashCount = 0
        var rawCloseTarget = "" // e.g. "/script", "/style", "/noscript"
        var rawMatchIdx = -1 // -1 = waiting for '<', 0..len-1 = matching rawCloseTarget, len = waiting for '>'
        var svgDepth = 0
        var svgPrevByte = 0
        var svgSubTagLen = 0
        val svgSubBuf = ByteArray(10)

        fun toLowerAscii(b: Int): Int = if (b in 'A'.code..'Z'.code) b + 32 else b
        fun isTagDelim(b: Int): Boolean =
            b == ' '.code || b == '\t'.code || b == '\n'.code || b == '\r'.code || b == 0x0C || b == '>'.code || b == '/'.code
        fun isAsciiWs(b: Int): Boolean =
            b == ' '.code || b == '\t'.code || b == '\n'.code || b == '\r'.code || b == 0x0C

        fun writeOutByte(b: Int) {
            if (out.size() < maxKeptBytes) out.write(b)
        }

        fun flushTagBuf() {
            val avail = maxKeptBytes - out.size()
            if (avail > 0 && tagLen > 0) {
                out.write(tagBuf, 0, minOf(tagLen, avail))
            }
            tagLen = 0
        }

        fun matchesPrefix(target: String): Boolean {
            if (tagLen > target.length) return false
            for (i in 0 until tagLen) {
                if (toLowerAscii(tagBuf[i].toInt() and 0xFF) != target[i].code) return false
            }
            return true
        }

        fun matchesExact(target: String): Boolean = tagLen == target.length && matchesPrefix(target)

        fun couldStillMatchSkipTag(): Boolean =
            matchesPrefix("<!--") ||
                matchesPrefix("<script") ||
                matchesPrefix("<style") ||
                matchesPrefix("<noscript") ||
                matchesPrefix("<svg")

        var wireScanned = 0
        while (wireScanned < maxWireScanBytes && out.size() < maxKeptBytes) {
            val maxRead = minOf(buf.size, maxWireScanBytes - wireScanned)
            val n = stream.read(buf, 0, maxRead)
            if (n <= 0) break
            wireScanned += n

            var i = 0
            while (i < n && out.size() < maxKeptBytes) {
                val b = buf[i].toInt() and 0xFF
                when (state) {
                    stNormal -> {
                        if (b == '<'.code) {
                            tagBuf[0] = b.toByte()
                            tagLen = 1
                            state = stTagOpen
                        } else {
                            writeOutByte(b)
                        }
                    }
                    stTagOpen -> {
                        if (isTagDelim(b) && (matchesExact("<script") || matchesExact("<style") || matchesExact("<noscript"))) {
                            rawCloseTarget = when {
                                matchesExact("<script") -> "/script"
                                matchesExact("<style") -> "/style"
                                else -> "/noscript"
                            }
                            tagLen = 0
                            rawMatchIdx = -1
                            writeOutByte(' '.code)
                            state = stSkipRaw
                        } else if (isTagDelim(b) && matchesExact("<svg")) {
                            tagLen = 0
                            writeOutByte(' '.code)
                            if (b == '>'.code) {
                                svgDepth = 1
                                svgSubTagLen = 0
                                state = stSkipSvgBody
                            } else {
                                svgPrevByte = b
                                state = stSkipSvgOpenTag
                            }
                        } else if (b == '<'.code) {
                            flushTagBuf()
                            tagBuf[0] = b.toByte()
                            tagLen = 1
                        } else if (tagLen < tagBuf.size) {
                            tagBuf[tagLen++] = b.toByte()
                            if (matchesExact("<!--")) {
                                tagLen = 0
                                dashCount = 0
                                writeOutByte(' '.code)
                                state = stSkipComment
                            } else if (!couldStillMatchSkipTag()) {
                                flushTagBuf()
                                state = stNormal
                            }
                        } else {
                            flushTagBuf()
                            writeOutByte(b)
                            state = stNormal
                        }
                    }
                    stSkipComment -> {
                        if (b == '-'.code) {
                            dashCount++
                        } else if (b == '>'.code && dashCount >= 2) {
                            dashCount = 0
                            state = stNormal
                        } else {
                            dashCount = 0
                        }
                    }
                    stSkipRaw -> {
                        if (b == '<'.code) {
                            rawMatchIdx = 0
                        } else if (rawMatchIdx in 0 until rawCloseTarget.length) {
                            if (toLowerAscii(b) == rawCloseTarget[rawMatchIdx].code) {
                                rawMatchIdx++
                            } else {
                                rawMatchIdx = -1
                            }
                        } else if (rawMatchIdx == rawCloseTarget.length) {
                            if (b == '>'.code) {
                                rawMatchIdx = -1
                                state = stNormal
                            } else if (!isAsciiWs(b)) {
                                rawMatchIdx = -1
                            }
                        }
                    }
                    stSkipSvgOpenTag -> {
                        if (b == '>'.code) {
                            if (svgPrevByte == '/'.code) {
                                // Self-closing <svg ... />
                                if (svgDepth <= 0) {
                                    state = stNormal
                                } else {
                                    svgSubTagLen = 0
                                    state = stSkipSvgBody
                                }
                            } else {
                                svgDepth++
                                svgSubTagLen = 0
                                state = stSkipSvgBody
                            }
                        }
                        svgPrevByte = b
                    }
                    stSkipSvgBody -> {
                        if (b == '<'.code) {
                            svgSubBuf[0] = b.toByte()
                            svgSubTagLen = 1
                        } else if (svgSubTagLen > 0) {
                            val lc = toLowerAscii(b)
                            // Check for nested <svg or closing </svg
                            if (svgSubTagLen == 4 &&
                                toLowerAscii(svgSubBuf[1].toInt() and 0xFF) == 's'.code &&
                                toLowerAscii(svgSubBuf[2].toInt() and 0xFF) == 'v'.code &&
                                toLowerAscii(svgSubBuf[3].toInt() and 0xFF) == 'g'.code &&
                                isTagDelim(b)
                            ) {
                                svgSubTagLen = 0
                                if (b == '>'.code) {
                                    svgDepth++
                                } else {
                                    svgPrevByte = b
                                    state = stSkipSvgOpenTag
                                }
                            } else if (svgSubTagLen == 5 &&
                                (svgSubBuf[1].toInt() and 0xFF) == '/'.code &&
                                toLowerAscii(svgSubBuf[2].toInt() and 0xFF) == 's'.code &&
                                toLowerAscii(svgSubBuf[3].toInt() and 0xFF) == 'v'.code &&
                                toLowerAscii(svgSubBuf[4].toInt() and 0xFF) == 'g'.code
                            ) {
                                if (b == '>'.code) {
                                    svgSubTagLen = 0
                                    svgDepth--
                                    if (svgDepth <= 0) {
                                        svgDepth = 0
                                        state = stNormal
                                    }
                                } else if (!isAsciiWs(b)) {
                                    svgSubTagLen = 0
                                }
                            } else if (svgSubTagLen < 5) {
                                svgSubBuf[svgSubTagLen++] = lc.toByte()
                            } else {
                                svgSubTagLen = 0
                            }
                        }
                    }
                }
                i++
            }
        }
        if (state == stTagOpen) {
            flushTagBuf()
        }
        return out.toByteArray()
    }

    private suspend fun <T> executeCancellable(
        httpClient: OkHttpClient,
        request: Request,
        block: (okhttp3.Response) -> T,
    ): T {
        val call = httpClient.newCall(request)
        val handle = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        return try {
            call.execute().use(block)
        } finally {
            handle?.dispose()
        }
    }

    private suspend fun fetchBoundedText(url: String, bearerKey: String = ""): Pair<String, String>? {
        var currentUrl = url
        val initialHost = runCatching { URI(url).host?.lowercase() }.getOrNull()
        for (hop in 0..MAX_REDIRECT_HOPS) {
            if (!isSafePublicHttpsUrl(currentUrl)) return null
            val currentHost = runCatching { URI(currentUrl).host?.lowercase() }.getOrNull()
            val reqBuilder = Request.Builder()
                .url(currentUrl)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.5")
                .get()
            if (bearerKey.isNotBlank() && currentHost == initialHost) {
                reqBuilder.header("Authorization", "Bearer ${bearerKey.trim()}")
            }
            val stepResult = try {
                executeCancellable(client, reqBuilder.build()) { resp ->
                    val code = resp.code
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        val nextUrl = resolveSafeRedirectUrl(currentUrl, resp.header("Location"))
                        return@executeCancellable Pair<String?, Pair<String, String>?>(nextUrl, null)
                    }
                    if (!resp.isSuccessful) return@executeCancellable Pair<String?, Pair<String, String>?>(null, null)
                    val finalUrl = resp.request.url.toString()
                    if (!isSafePublicHttpsUrl(finalUrl)) return@executeCancellable Pair<String?, Pair<String, String>?>(null, null)
                    val body = resp.body ?: return@executeCancellable Pair<String?, Pair<String, String>?>(null, null)
                    val ctHeader = resp.header("Content-Type") ?: body.contentType()?.toString()
                    val ctLower = ctHeader.orEmpty().lowercase(Locale.ROOT)
                    val isHtmlLike = ctLower.isEmpty() || ctLower.contains("html") || ctLower.contains("xhtml")
                    val decoded = if (isHtmlLike) {
                        val rawBytes = readBoundedHtmlFilteredBytes(
                            stream = body.byteStream(),
                            maxKeptBytes = MAX_PAGE_BYTES,
                            maxWireScanBytes = MAX_HTML_WIRE_SCAN_BYTES,
                        )
                        decodeResponseBytes(rawBytes, ctHeader)
                    } else {
                        readBoundedTextFromBody(resp.body, resp.header("Content-Type"), MAX_PAGE_BYTES)
                    }
                    Pair<String?, Pair<String, String>?>(null, finalUrl to decoded)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            } ?: return null

            val (nextHop, payload) = stepResult
            if (payload != null) return payload
            if (nextHop == null || hop == MAX_REDIRECT_HOPS) return null
            currentUrl = nextHop
        }
        return null
    }
}
