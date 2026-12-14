// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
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
)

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
 * Strictly opt-in zero-key open web research engine backed by existing OkHttp (zero new
 * Gradle dependencies, zero new Android manifest permissions, strict SSRF URL guard).
 */
object WebResearchEngine {

    private const val MAX_PAGE_BYTES = 256 * 1024 // 256 KiB hard cap per fetched page
    private const val MAX_REDIRECT_HOPS = 4
    private const val CONNECT_TIMEOUT_SEC = 6L
    private const val READ_TIMEOUT_SEC = 10L
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 16; Mobile) Harmony/0.7"
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    const val TAVILY_SEARCH_URL = "https://api.tavily.com/search"
    const val TAVILY_EXTRACT_URL = "https://api.tavily.com/extract"
    const val PROVIDER_TAVILY = "Tavily"
    const val PROVIDER_DUCKDUCKGO = "DuckDuckGo"
    const val PROVIDER_SEARXNG = "SearXNG"

    @Volatile
    private var tavilyCooldownUntilMs: Long = 0L

    fun resetTavilyCooldown() {
        tavilyCooldownUntilMs = 0L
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
            .callTimeout(10L, TimeUnit.SECONDS)
            // Disable automatic redirects so every hop passes pre-flight SSRF validation
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    private val URL_IN_TEXT_RE = Regex("https://[^\\s<>\"'\\)\\]]+")
    private val IPV4_RE = Regex("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$")
    private val STRIP_BLOCKS_RE = Regex(
        "(?is)<!--[\\s\\S]*?-->|<script[^>]*>[\\s\\S]*?</script>|<style[^>]*>[\\s\\S]*?</style>|" +
            "<noscript[^>]*>[\\s\\S]*?</noscript>|<svg[^>]*>[\\s\\S]*?</svg>|" +
            "<nav[^>]*>[\\s\\S]*?</nav>|<header[^>]*>[\\s\\S]*?</header>|" +
            "<footer[^>]*>[\\s\\S]*?</footer>|<aside[^>]*>[\\s\\S]*?</aside>",
    )
    private val TITLE_TAG_RE = Regex("(?is)<title[^>]*>([\\s\\S]*?)</title>")
    private val HTML_TAG_RE = Regex("(?s)<[^>]+>")
    private val NUMERIC_HEX_ENTITY_RE = Regex("&#x([0-9a-fA-F]{1,6});")
    private val NUMERIC_DEC_ENTITY_RE = Regex("&#(\\d{1,7});")
    private val DDG_LINK_RE = Regex(
        "(?is)<a[^>]*class=\"[^\"]*result__a[^\"]*\"[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>",
    )
    private val DDG_SNIPPET_RE = Regex(
        "(?is)<(?:a|div)[^>]*class=\"[^\"]*result__snippet[^\"]*\"[^>]*>([\\s\\S]*?)</(?:a|div)>",
    )

    /**
     * Pure DNS-rebinding SSRF guard rejecting loopback, unspecified (`0.0.0.0`, `::`),
     * RFC-1918 private, link-local (`169.254.0.0/16`, `fe80::/10`), CGNAT (`100.64.0.0/10`),
     * ULA IPv6 (`fc00::/7`), IPv4-mapped private IPv6 (`::ffff:...`), and multicast/reserved IPs.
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
            hostNoBrackets.endsWith(".localhost") ||
            hostNoBrackets.endsWith(".local") ||
            hostNoBrackets.endsWith(".internal") ||
            hostNoBrackets.endsWith(".lan") ||
            hostNoBrackets.endsWith(".home.arpa") ||
            !hostNoBrackets.contains('.')
        ) {
            return false
        }

        // Reject private/reserved IPv4 literals
        val ipv4 = IPV4_RE.matchEntire(hostNoBrackets)
        if (ipv4 != null) {
            val a = ipv4.groupValues[1].toIntOrNull() ?: return false
            val b = ipv4.groupValues[2].toIntOrNull() ?: return false
            val c = ipv4.groupValues[3].toIntOrNull() ?: return false
            val d = ipv4.groupValues[4].toIntOrNull() ?: return false
            if (isPrivateOrReservedIpv4(a, b, c, d)) return false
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

    fun decodeHtmlEntities(raw: String): String {
        if (raw.isEmpty() || !raw.contains('&')) return raw
        var out = raw
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&hellip;", "…")
        out = NUMERIC_HEX_ENTITY_RE.replace(out) { m ->
            val cp = m.groupValues[1].toIntOrNull(16)
            if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else " "
        }
        out = NUMERIC_DEC_ENTITY_RE.replace(out) { m ->
            val cp = m.groupValues[1].toIntOrNull()
            if (cp != null && cp in 32..0x10FFFF) String(Character.toChars(cp)) else " "
        }
        return out
    }

    /**
     * Strips scripts, styles, nav/header/footer/aside boilerplate, comments, and HTML tags,
     * decoding common HTML entities into clean readable prose bounded to `maxChars`.
     */
    fun extractReadableText(html: String, maxChars: Int = 2200): ExtractedPage {
        if (html.isBlank()) return ExtractedPage("", "", "")
        val title = TITLE_TAG_RE.find(html)?.groupValues?.get(1)
            ?.let { decodeHtmlEntities(HTML_TAG_RE.replace(it, " ")) }
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            .orEmpty()

        val stripped = STRIP_BLOCKS_RE.replace(html, " ")
        val plain = decodeHtmlEntities(HTML_TAG_RE.replace(stripped, " "))
            .replace(Regex("\\s+"), " ")
            .trim()
        val bounded = if (plain.length <= maxChars) plain else plain.take(maxChars).trimEnd() + "…"
        val excerpt = if (bounded.length <= 220) bounded else bounded.take(217).trimEnd() + "…"
        return ExtractedPage(title = title, excerpt = excerpt, cleanText = bounded)
    }

    /**
     * Parses DuckDuckGo HTML Lite search results, unwrapping `uddg=` redirect targets and
     * enforcing [isSafePublicHttpsUrl] on every extracted link.
     */
    fun parseDuckDuckGoHtml(html: String, maxResults: Int = 5): List<WebSource> {
        if (html.isBlank()) return emptyList()
        val links = DDG_LINK_RE.findAll(html).toList()
        val snippets = DDG_SNIPPET_RE.findAll(html).map {
            decodeHtmlEntities(HTML_TAG_RE.replace(it.groupValues[1], " "))
                .replace(Regex("\\s+"), " ")
                .trim()
        }.toList()

        val out = mutableListOf<WebSource>()
        val seenUrls = HashSet<String>()
        for ((idx, m) in links.withIndex()) {
            val rawHref = decodeHtmlEntities(m.groupValues[1]).trim()
            val resolvedUrl = unwrapDuckDuckGoHref(rawHref)
            if (!isSafePublicHttpsUrl(resolvedUrl)) continue
            val canon = canonicalizeUrl(resolvedUrl)
            if (!seenUrls.add(canon)) continue
            val title = decodeHtmlEntities(HTML_TAG_RE.replace(m.groupValues[2], " "))
                .replace(Regex("\\s+"), " ")
                .trim()
            if (title.isEmpty()) continue
            val snippet = snippets.getOrNull(idx).orEmpty()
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
                    provider = PROVIDER_DUCKDUCKGO,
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
    ): String {
        val depth = HarmonyPreferences.clampTavilySearchDepth(searchDepth)
        val safeTopic = when (topic.trim().lowercase()) {
            "news", "finance" -> topic.trim().lowercase()
            else -> "general"
        }
        return JSONObject().apply {
            put("query", query.trim().take(400))
            put("search_depth", depth)
            put("chunks_per_source", chunksPerSource.coerceIn(1, 3))
            put("max_results", maxResults.coerceIn(1, 10))
            put("topic", safeTopic)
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
    ): Request {
        val payload = buildTavilySearchRequestJson(
            query = query,
            searchDepth = searchDepth,
            maxResults = maxResults,
            chunksPerSource = chunksPerSource,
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
        val req = buildTavilySearchHttpRequest(
            query = cleanQuery,
            apiKey = cleanKey,
            searchDepth = searchDepth,
            maxResults = maxResults,
            chunksPerSource = chunksPerSource,
        )
        runCatching {
            client.newCall(req).execute().use { resp ->
                val code = resp.code
                val cls = classifyTavilyHttpStatus(code)
                if (cls.action != TavilyStatusAction.SUCCESS) {
                    return@use TavilySearchResponse(
                        sources = emptyList(),
                        httpCode = code,
                        errorNotice = cls.userNotice,
                    )
                }
                val body = resp.body?.string().orEmpty()
                parseTavilySearchResponse(body, maxResults = maxResults)
            }
        }.getOrElse {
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
        runCatching {
            client.newCall(req).execute().use { resp ->
                val code = resp.code
                val cls = classifyTavilyHttpStatus(code)
                if (cls.action != TavilyStatusAction.SUCCESS) {
                    return@use TavilyExtractResponse(
                        extracted = emptyMap(),
                        failedUrls = emptyMap(),
                        httpCode = code,
                        errorNotice = cls.userNotice,
                    )
                }
                val body = resp.body?.string().orEmpty()
                parseTavilyExtractResponse(body, maxCharsPerUrl = maxCharsPerUrl)
            }
        }.getOrElse {
            TavilyExtractResponse(
                extracted = emptyMap(),
                failedUrls = emptyMap(),
                httpCode = 503,
                errorNotice = "Tavily extract failed",
            )
        }
    }

    /**
     * Dual-engine hybrid search router:
     * - [WebSearchProvider.AUTO]: Tavily primary when BYOK key is saved & not cooling down, with
     *   automatic seamless fallback to DuckDuckGo + Wikipedia on `401`/`429`/`432`/`433`/`434`/`5xx`.
     * - [WebSearchProvider.DUCKDUCKGO]: strictly zero-key DuckDuckGo + Wikipedia (zero Tavily traffic).
     * - [WebSearchProvider.TAVILY]: strictly Tavily (surfaces exact `401`/`432`/`433` error without silent switch).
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

        if (provider == WebSearchProvider.DUCKDUCKGO) {
            val ddg = ddgExecutor(cleanQuery, maxResults, customSearchEndpoint)
            return HybridSearchOutcome(sources = ddg, activeProvider = PROVIDER_DUCKDUCKGO)
        }

        if (provider == WebSearchProvider.TAVILY) {
            if (cleanKey.isEmpty()) {
                return HybridSearchOutcome(
                    sources = emptyList(),
                    activeProvider = PROVIDER_TAVILY,
                    errorMessage = "Tavily API key not set. Add a key in Settings → Web Research or switch to Auto.",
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

        // AUTO: Tavily when key saved & not cooling down -> seamless DuckDuckGo fallback on error/quota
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
            val ddg = ddgExecutor(cleanQuery, maxResults, customSearchEndpoint)
            return HybridSearchOutcome(
                sources = ddg,
                activeProvider = PROVIDER_DUCKDUCKGO,
                notice = notice,
            )
        }

        val ddg = ddgExecutor(cleanQuery, maxResults, customSearchEndpoint)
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

        val combined = coroutineScope {
            val jobs = mutableListOf(
                async {
                    val url = "https://html.duckduckgo.com/html/?q=$encoded"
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
                    val url = "$customTrim${sep}q=$encoded&format=json"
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
     * `256 KiB` byte caps and post-redirect SSRF validation. When Tavily is active, preserves
     * high-signal Tavily semantic chunks and falls back to `POST /extract` for JS-heavy SPAs
     * where direct HTML scraping returns sparse content.
     */
    suspend fun fetchPagesParallel(
        sources: List<WebSource>,
        maxPages: Int = 5,
        maxCharsPerPage: Int = 2200,
        tavilyApiKey: String = "",
        query: String = "",
        allowTavilyExtractFallback: Boolean = false,
    ): List<WebSource> = withContext(Dispatchers.IO) {
        val targets = sources.take(maxPages.coerceIn(1, 8))
        val initial = coroutineScope {
            targets.mapIndexed { idx, src ->
                async {
                    // Tavily already returns clean query-ranked semantic chunks; avoid redundant HTML scrape
                    if (src.provider == PROVIDER_TAVILY && src.extractedText.length >= 260) {
                        src.copy(index = idx + 1)
                    } else {
                        val fetched = fetchBoundedText(src.url)
                        if (fetched == null) {
                            src.copy(index = idx + 1)
                        } else {
                            val (finalUrl, html) = fetched
                            val page = extractReadableText(html, maxChars = maxCharsPerPage)
                            src.copy(
                                index = idx + 1,
                                url = finalUrl,
                                domain = domainFromUrl(finalUrl).ifBlank { src.domain },
                                title = src.title.ifBlank { page.title.ifBlank { src.domain } },
                                snippet = src.snippet.ifBlank { page.excerpt },
                                extractedText = page.cleanText.ifBlank { src.extractedText.ifBlank { src.snippet } },
                            )
                        }
                    }
                }
            }.awaitAll()
        }

        if (allowTavilyExtractFallback && tavilyApiKey.isNotBlank()) {
            val sparseUrls = initial.filter { it.extractedText.length < 180 }.map { it.url }.take(3)
            if (sparseUrls.isNotEmpty()) {
                val ext = extractTavilyUrls(
                    urls = sparseUrls,
                    query = query,
                    apiKey = tavilyApiKey,
                    chunksPerSource = 3,
                    maxCharsPerUrl = maxCharsPerPage,
                )
                if (ext.extracted.isNotEmpty()) {
                    return@withContext initial.map { src ->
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
        initial
    }

    /**
     * Fetches a single user-pasted safe `https://` URL and builds a grounded [WebSource],
     * falling back to `POST /extract` when Tavily is enabled and direct HTML fetch fails or
     * yields an empty JS-SPA shell.
     */
    suspend fun fetchSingleUrlSource(
        rawUrl: String,
        maxChars: Int = 3600,
        tavilyApiKey: String = "",
        query: String = "",
        allowTavilyExtractFallback: Boolean = false,
    ): WebSource? = withContext(Dispatchers.IO) {
        if (!isSafePublicHttpsUrl(rawUrl)) return@withContext null
        val fetched = fetchBoundedText(rawUrl)
        if (fetched != null) {
            val (finalUrl, html) = fetched
            val page = extractReadableText(html, maxChars = maxChars)
            val domain = domainFromUrl(finalUrl)
            if (page.cleanText.length >= 120 || !allowTavilyExtractFallback || tavilyApiKey.isBlank()) {
                return@withContext WebSource(
                    index = 1,
                    title = page.title.ifBlank { domain },
                    url = finalUrl,
                    domain = domain,
                    snippet = page.excerpt.ifBlank { "Web page from $domain" },
                    extractedText = page.cleanText,
                    provider = PROVIDER_DUCKDUCKGO,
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
                    title = domain,
                    url = rawUrl,
                    domain = domain,
                    snippet = recovered.take(220),
                    extractedText = recovered,
                    provider = PROVIDER_TAVILY,
                )
            }
        }
        null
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

    private fun fetchBoundedText(url: String, bearerKey: String = ""): Pair<String, String>? {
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
            val stepResult = runCatching {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    val code = resp.code
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        val nextUrl = resolveSafeRedirectUrl(currentUrl, resp.header("Location"))
                        return@use Pair<String?, Pair<String, String>?>(nextUrl, null)
                    }
                    if (!resp.isSuccessful) return@use Pair<String?, Pair<String, String>?>(null, null)
                    val finalUrl = resp.request.url.toString()
                    if (!isSafePublicHttpsUrl(finalUrl)) return@use Pair<String?, Pair<String, String>?>(null, null)
                    val body = resp.body ?: return@use Pair<String?, Pair<String, String>?>(null, null)
                    val stream = body.byteStream()
                    val buf = ByteArray(8192)
                    val out = ByteArrayOutputStream()
                    var total = 0
                    while (total < MAX_PAGE_BYTES) {
                        val toRead = minOf(buf.size, MAX_PAGE_BYTES - total)
                        val n = stream.read(buf, 0, toRead)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        total += n
                    }
                    Pair<String?, Pair<String, String>?>(null, finalUrl to out.toString(StandardCharsets.UTF_8.name()))
                }
            }.getOrNull() ?: return null

            val (nextHop, payload) = stepResult
            if (payload != null) return payload
            if (nextHop == null || hop == MAX_REDIRECT_HOPS) return null
            currentUrl = nextHop
        }
        return null
    }
}
