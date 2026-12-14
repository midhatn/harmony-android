// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.data

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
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
    private const val READ_TIMEOUT_SEC = 6L
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 16; Mobile) Harmony/0.6"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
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
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
            val privateOrReserved = a == 0 ||
                a == 10 ||
                a == 127 ||
                (a == 169 && b == 254) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 100 && b in 64..127) ||
                a >= 224
            if (privateOrReserved) return false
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
                )
                if (out.size >= maxResults) break
            }
            out
        }.getOrDefault(emptyList())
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
     * `256 KiB` byte caps and post-redirect SSRF validation.
     */
    suspend fun fetchPagesParallel(
        sources: List<WebSource>,
        maxPages: Int = 5,
        maxCharsPerPage: Int = 2200,
    ): List<WebSource> = withContext(Dispatchers.IO) {
        val targets = sources.take(maxPages.coerceIn(1, 8))
        coroutineScope {
            targets.mapIndexed { idx, src ->
                async {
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
                            extractedText = page.cleanText.ifBlank { src.snippet },
                        )
                    }
                }
            }.awaitAll()
        }
    }

    /**
     * Fetches a single user-pasted safe `https://` URL and builds a grounded [WebSource].
     */
    suspend fun fetchSingleUrlSource(rawUrl: String, maxChars: Int = 3600): WebSource? =
        withContext(Dispatchers.IO) {
            if (!isSafePublicHttpsUrl(rawUrl)) return@withContext null
            val fetched = fetchBoundedText(rawUrl) ?: return@withContext null
            val (finalUrl, html) = fetched
            val page = extractReadableText(html, maxChars = maxChars)
            val domain = domainFromUrl(finalUrl)
            WebSource(
                index = 1,
                title = page.title.ifBlank { domain },
                url = finalUrl,
                domain = domain,
                snippet = page.excerpt.ifBlank { "Web page from $domain" },
                extractedText = page.cleanText,
            )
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
