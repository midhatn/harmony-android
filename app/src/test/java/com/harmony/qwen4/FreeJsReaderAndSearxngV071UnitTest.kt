// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.TavilySearchResponse
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress

class FreeJsReaderAndSearxngV071UnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    private fun resolveRepoFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val parent = File("..", relativePath)
        if (parent.exists()) return parent
        throw AssertionError("Could not locate repo file $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun shouldFallbackToJsReaderDetectsEmptySpaShellsAndPreservesStaticArticles() {
        // 1. Direct fetch failure (null HTML) -> fallback
        assertTrue(WebResearchEngine.shouldFallbackToJsReader(null, ""))

        // 2. React / Next.js empty shell -> fallback
        val reactShell = """<!doctype html><html><body><div id="root"></div><script src="/bundle.js"></script></body></html>"""
        assertTrue(WebResearchEngine.shouldFallbackToJsReader(reactShell, ""))

        // 3. "Please enable JavaScript" interstitial -> fallback
        val jsWall = """<html><body><noscript>Please enable JavaScript to continue viewing this page.</noscript></body></html>"""
        assertTrue(WebResearchEngine.shouldFallbackToJsReader(jsWall, "Please enable JavaScript to continue viewing this page."))

        // 4. Heavy Next.js payload with __NEXT_DATA__ and tiny extracted text -> fallback
        val nextShell = """<html><body><div id="__next">Loading...</div><script id="__NEXT_DATA__">${"x".repeat(25_000)}</script></body></html>"""
        assertTrue(WebResearchEngine.shouldFallbackToJsReader(nextShell, "Loading... " + "menu ".repeat(80)))

        // 5. Normal static article with rich readable prose -> NO fallback needed
        val articleText = "Qualcomm Hexagon v81 delivers 8 MB of VTCM with dedicated HMX matrix tiles and HVX vector units. ".repeat(8)
        val staticHtml = "<!doctype html><html><head><title>Article</title></head><body><main><p>$articleText</p></main></body></html>"
        assertFalse(WebResearchEngine.shouldFallbackToJsReader(staticHtml, articleText))
    }

    @Test
    fun buildJinaReaderUrlEnforcesStrictPublicHttpsSsrfAndBlocksAllJinaSubdomains() {
        assertEquals(
            "https://r.jina.ai/https://developer.android.com/about/versions/16",
            WebResearchEngine.buildJinaReaderUrl("https://developer.android.com/about/versions/16"),
        )
        assertNull(WebResearchEngine.buildJinaReaderUrl("http://example.com/insecure"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("https://localhost/admin"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("https://127.0.0.1:8080/v1/health"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("https://printer.local/status"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("file:///etc/passwd"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("https://jina.ai/"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("https://jina.ai./"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("https://r.jina.ai/https://example.com"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("https://r.jina.ai./https://example.com"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("https://s.jina.ai/qwen4"))
        assertNull(WebResearchEngine.buildJinaReaderUrl("https://api.jina.ai/v1/embeddings"))
    }

    @Test
    fun cleanJinaMarkdownStripsPreambleMetadataAndDataUriImageBloat() {
        val raw = """
            Title: Android 16 Adaptive Guide
            URL Source: https://developer.android.com/guide
            Published Time: 2026-12-01
            Markdown Content:

            # Adaptive Layouts
            ![inline](data:image/png;base64,AAAAABBBBBCCCCCDDDDD)
            Use WindowSizeClass for phones, foldables, and tablets.
        """.trimIndent()
        val page = WebResearchEngine.cleanJinaMarkdown(raw, maxChars = 1000)
        assertEquals("Android 16 Adaptive Guide", page.title)
        assertTrue(page.cleanText.contains("# Adaptive Layouts"))
        assertTrue(page.cleanText.contains("Use WindowSizeClass"))
        assertFalse(page.cleanText.contains("URL Source:"))
        assertFalse(page.cleanText.contains("data:image/png"))
    }

    @Test
    fun searxngBaseUrlValidationAllowsSelfHostedLanTailscaleAndBlocksLoopbackAndLinkLocal() {
        // Allowed self-hosted LAN, Tailscale, and public HTTPS SearXNG base URLs
        assertTrue(WebResearchEngine.isValidSearxngBaseUrl("https://search.example.org"))
        assertTrue(WebResearchEngine.isValidSearxngBaseUrl("https://searx.homelab.ts.net/search"))
        assertTrue(WebResearchEngine.isValidSearxngBaseUrl("https://192.168.1.50:8888"))
        assertTrue(WebResearchEngine.isValidSearxngBaseUrl("https://10.0.0.25:8080"))
        assertTrue(WebResearchEngine.isValidSearxngBaseUrl("https://100.64.12.34:8888"))

        // Cleartext LAN HTTP rejected upfront with actionable Android TLS guidance (matches network_security_config.xml)
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://192.168.1.50:8888"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://10.0.0.25:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://100.64.12.34:8888"))
        assertTrue(
            WebResearchEngine.validateSearxngBaseUrlError("http://192.168.1.50:8888")
                .orEmpty()
                .contains("HTTPS", ignoreCase = true),
        )

        // Safe local on-device SearXNG loopback (non-engine port, e.g., 8888) allowed with zero root
        assertTrue(WebResearchEngine.isValidSearxngBaseUrl("http://127.0.0.1:8888"))
        assertTrue(WebResearchEngine.isValidSearxngBaseUrl("http://localhost:8888"))

        // Strictly BLOCKED: Harmony :engine port (8080), unspecified, link-local, obfuscated/IPv6 loopback
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://127.0.0.1:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://localhost:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://127.0.0.1:80"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("https://sub.localhost/search"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://0.0.0.0:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://[::1]:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://[::]:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://[::ffff:127.0.0.1]:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://169.254.169.254/latest/meta-data/"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://[fe80::1]:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://2130706433:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://0177.0.0.1:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("http://0x7f000001:8080"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl(""))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("ftp://search.example.org"))
        assertFalse(WebResearchEngine.isValidSearxngBaseUrl("https://user:pass@search.example.org"))

        assertEquals(
            "https://search.example.org/search?q=qwen4&format=json",
            WebResearchEngine.normalizeSearxngSearchUrl("https://search.example.org/", "qwen4"),
        )
        assertEquals(
            "https://search.example.org/search?q=qwen4&format=json",
            WebResearchEngine.normalizeSearxngSearchUrl("https://search.example.org/search", "qwen4"),
        )
        assertEquals(
            "https://192.168.1.50:8888/search?q=qwen4&format=json",
            WebResearchEngine.normalizeSearxngSearchUrl("https://192.168.1.50:8888", "qwen4"),
        )
        assertNull(WebResearchEngine.normalizeSearxngSearchUrl("http://192.168.1.50:8888", "qwen4"))
        assertNull(WebResearchEngine.normalizeSearxngSearchUrl("http://127.0.0.1:8080", "qwen4"))
        assertNull(WebResearchEngine.normalizeSearxngSearchUrl("javascript:alert(1)", "qwen4"))
    }

    @Test
    fun searxngNonLoopbackDnsGuardBlocksLoopbackAndLinkLocalWhileAllowingLanAndTailscale() {
        fun v4(a: Int, b: Int, c: Int, d: Int): InetAddress =
            InetAddress.getByAddress(byteArrayOf(a.toByte(), b.toByte(), c.toByte(), d.toByte()))

        val blocked = listOf(
            v4(127, 0, 0, 1),
            v4(0, 0, 0, 0),
            v4(169, 254, 169, 254),
            InetAddress.getByAddress(ByteArray(16).apply { this[15] = 1 }), // ::1
            InetAddress.getByAddress(ByteArray(16)), // ::
            InetAddress.getByAddress(ByteArray(16).apply { this[0] = 0xFE.toByte(); this[1] = 0x80.toByte(); this[15] = 1 }), // fe80::1
            InetAddress.getByAddress(
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1),
            ), // ::ffff:127.0.0.1
        )
        for (addr in blocked) {
            assertTrue("Expected SearXNG DNS guard to block: $addr", WebResearchEngine.isBlockedSearxngInetAddress(addr))
        }

        val allowed = listOf(
            v4(192, 168, 1, 50),
            v4(10, 0, 0, 25),
            v4(100, 64, 12, 34),
            v4(8, 8, 8, 8),
        )
        for (addr in allowed) {
            assertFalse("Expected SearXNG DNS guard to allow self-hosted/public IP: $addr", WebResearchEngine.isBlockedSearxngInetAddress(addr))
        }
    }

    @Test
    fun searxngClientBoundsResponseBodyAndUsesNonLoopbackDns() {
        val engineSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/WebResearchEngine.kt").readText()
        assertTrue(engineSrc.contains(".dns(nonLoopbackDns)"))
        assertTrue(
            engineSrc.contains("readBoundedTextFromBody(resp.body, resp.header(\"Content-Type\"), MAX_PAGE_BYTES)") &&
                engineSrc.contains("while (total < maxBytes)"),
        )
        assertTrue(engineSrc.contains("host == \"jina.ai\" || host.endsWith(\".jina.ai\")"))
    }

    @Test
    fun searxngJsonParserExtractsResultsAndFiltersUnsafeSsrfTargetUrls() {
        val payload = """
            {
              "query": "harmony npu",
              "results": [
                {
                  "title": "Harmony Android",
                  "url": "https://github.com/midhatn/harmony-android",
                  "content": "Private offline AI for Android."
                },
                {
                  "title": "Blocked Localhost",
                  "url": "https://localhost:8080/v1/health",
                  "content": "Should be filtered out."
                },
                {
                  "title": "Blocked Plain HTTP",
                  "url": "http://example.org/insecure",
                  "content": "Should be filtered out."
                }
              ]
            }
        """.trimIndent()
        val parsed = WebResearchEngine.parseSearxngJson(payload, maxResults = 5)
        assertEquals(1, parsed.size)
        assertEquals("Harmony Android", parsed[0].title)
        assertEquals("github.com", parsed[0].domain)
        assertEquals(WebResearchEngine.PROVIDER_SEARXNG, parsed[0].provider)
    }

    @Test
    fun hybridSearchAutoDefaultsTo100PercentFreeDuckDuckGoWithoutApiKeys(): Unit = runBlocking {
        WebResearchEngine.resetTavilyCooldown()
        val ddgSample = listOf(
            WebSource(1, "DDG Result", "https://example.org/free", "example.org", "Free snippet", "", WebResearchEngine.PROVIDER_DUCKDUCKGO),
        )
        var tavilyCalled = false
        var searxngCalledUrl = ""
        val outcome = WebResearchEngine.searchHybrid(
            query = "offline ai",
            provider = WebSearchProvider.AUTO,
            tavilyApiKey = "",
            customSearchEndpoint = "",
            searxngExecutor = { url, _, _ -> searxngCalledUrl = url; emptyList() },
            tavilyExecutor = { _, _, _, _, _ -> tavilyCalled = true; TavilySearchResponse(emptyList()) },
            ddgExecutor = { _, _, _ -> ddgSample },
        )
        assertFalse(tavilyCalled)
        assertEquals(WebResearchEngine.DEFAULT_LOCAL_SEARXNG_URL, searxngCalledUrl)
        assertEquals(WebResearchEngine.PROVIDER_DUCKDUCKGO, outcome.activeProvider)
        assertEquals(ddgSample, outcome.sources)
    }

    @Test
    fun hybridSearchAutoUsesConfiguredSearxngFirstWithSeamlessDuckDuckGoFallback(): Unit = runBlocking {
        val sxSample = listOf(
            WebSource(1, "SearXNG Hit", "https://example.org/sx", "example.org", "Aggregated hit", "", WebResearchEngine.PROVIDER_SEARXNG),
        )
        val ddgSample = listOf(
            WebSource(1, "DDG Fallback", "https://example.org/ddg", "example.org", "DDG hit", "", WebResearchEngine.PROVIDER_DUCKDUCKGO),
        )

        var ddgCalled = false
        val ok = WebResearchEngine.searchHybrid(
            query = "android 16",
            provider = WebSearchProvider.AUTO,
            customSearchEndpoint = "https://search.example.org",
            searxngExecutor = { _, _, _ -> sxSample },
            ddgExecutor = { _, _, _ -> ddgCalled = true; ddgSample },
        )
        assertFalse(ddgCalled)
        assertEquals(WebResearchEngine.PROVIDER_SEARXNG, ok.activeProvider)
        assertEquals(sxSample, ok.sources)

        // When SearXNG returns empty/unreachable -> seamless fallback to DuckDuckGo
        val fallback = WebResearchEngine.searchHybrid(
            query = "android 16",
            provider = WebSearchProvider.AUTO,
            customSearchEndpoint = "https://search.example.org",
            searxngExecutor = { _, _, _ -> emptyList() },
            ddgExecutor = { _, _, _ -> ddgSample },
        )
        assertEquals(WebResearchEngine.PROVIDER_DUCKDUCKGO, fallback.activeProvider)
        assertEquals(ddgSample, fallback.sources)
    }

    @Test
    fun hybridSearchSearxngFallsBackSeamlesslyToDuckDuckGoWhenUnconfiguredOrOffline(): Unit = runBlocking {
        val ddgSample = listOf(
            WebSource(1, "DDG Fallback", "https://example.org/ddg", "example.org", "DDG hit", "", WebResearchEngine.PROVIDER_DUCKDUCKGO),
        )
        val localSxSample = listOf(
            WebSource(1, "Local SearXNG", "https://example.org/local-sx", "example.org", "Local hit", "", WebResearchEngine.PROVIDER_SEARXNG),
        )

        // 1. Blank URL + live local SearXNG -> automatically uses http://127.0.0.1:8888 with zero config!
        val localUp = WebResearchEngine.searchHybrid(
            query = "hexagon",
            provider = WebSearchProvider.SEARXNG,
            customSearchEndpoint = "",
            searxngExecutor = { url, _, _ ->
                if (url == WebResearchEngine.DEFAULT_LOCAL_SEARXNG_URL) localSxSample else emptyList()
            },
            ddgExecutor = { _, _, _ -> ddgSample },
        )
        assertEquals(WebResearchEngine.PROVIDER_SEARXNG, localUp.activeProvider)
        assertEquals(localSxSample, localUp.sources)
        assertEquals("", localUp.errorMessage)

        // 2. Blank URL + offline local SearXNG -> seamlessly falls back to DuckDuckGo (NEVER dead-ends!)
        val missing = WebResearchEngine.searchHybrid(
            query = "hexagon",
            provider = WebSearchProvider.SEARXNG,
            customSearchEndpoint = "",
            searxngExecutor = { _, _, _ -> emptyList() },
            ddgExecutor = { _, _, _ -> ddgSample },
        )
        assertEquals(WebResearchEngine.PROVIDER_DUCKDUCKGO, missing.activeProvider)
        assertEquals(ddgSample, missing.sources)
        assertEquals("", missing.errorMessage)

        // 3. Valid custom HTTPS URL returning empty -> seamlessly falls back to DuckDuckGo!
        val emptyResp = WebResearchEngine.searchHybrid(
            query = "hexagon",
            provider = WebSearchProvider.SEARXNG,
            customSearchEndpoint = "https://search.example.org",
            searxngExecutor = { _, _, _ -> emptyList() },
            ddgExecutor = { _, _, _ -> ddgSample },
        )
        assertEquals(WebResearchEngine.PROVIDER_DUCKDUCKGO, emptyResp.activeProvider)
        assertEquals(ddgSample, emptyResp.sources)
        assertEquals("", emptyResp.errorMessage)
    }

    @Test
    fun defaultPreferencesRequireZeroKeysAndEnableSmartPageReader() {
        assertEquals(WebSearchProvider.AUTO, HarmonyPreferences.DEFAULT_WEB_SEARCH_PROVIDER)
        assertEquals(WebSearchProvider.SEARXNG, WebSearchProvider.fromName("searxng"))
        assertTrue(HarmonyPreferences.DEFAULT_JS_MARKDOWN_READER_ENABLED)
        assertFalse(HarmonyPreferences.DEFAULT_WEB_RESEARCH_CONSENT)
        assertEquals(3, WebResearchEngine.JINA_MAX_CALLS_PER_RUN)
        assertTrue(WebResearchEngine.JINA_MIN_INTERVAL_MS >= 3_200L)
        assertEquals(128 * 1024, WebResearchEngine.MAX_JINA_READER_BYTES)
    }

    @Test
    fun bilingualWebResearchAndSmartPageReaderStringsHaveZeroBlanksAndArabicScript() {
        assertTrue(EnglishStrings.webResearchToggleTitle.contains("Free"))
        assertTrue(EnglishStrings.smartPageReaderTitle.contains("Smart Page Reader"))
        assertTrue(EnglishStrings.smartPageReaderSubtitle.contains("Markdown"))
        assertTrue(EnglishStrings.advancedSearchProvidersTitle.contains("Advanced Search Providers"))
        assertNotNull(EnglishStrings.localizeSearchProvider(WebSearchProvider.SEARXNG))

        assertTrue(ArabicStrings.smartPageReaderTitle.contains("قارئ الصفحات الذكي"))
        assertTrue(ArabicStrings.webResearchToggleTitle.contains("مجاني"))
        assertTrue(ArabicStrings.advancedSearchProvidersTitle.contains("متقدم"))
        assertTrue(ArabicStrings.localizeSearchProvider(WebSearchProvider.SEARXNG).contains("SearXNG"))
    }

    @Test
    fun buildGradleBumpedToV071VersionCode8AndEngineVersionUnchanged() {
        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertTrue(Regex("versionCode\\s*=\\s*([8-9]|[1-9]\\d+)").containsMatchIn(gradle))
        assertTrue(Regex("versionName\\s*=\\s*\"(0\\.([7-9]|[1-9]\\d+)|[1-9]\\d*\\.\\d+)\\.\\d+\"").containsMatchIn(gradle))

        val eng = resolveRepoFile("ENGINE_VERSION.json").readText()
        assertTrue(eng.contains("\"engine_release_tag\""))
        assertTrue(Regex("v(?:1\\.[1-9]\\d*|[2-9]\\d*\\.\\d+)\\.\\d+").containsMatchIn(eng))
    }

    @Test
    fun playDocsAndSettingsUiDocumentJinaReaderSearxngAndCollapsedAdvancedExpander() {
        val settingsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        assertTrue(settingsSrc.contains("var showAdvancedSearchProviders by rememberSaveable { mutableStateOf(false) }"))
        assertTrue(settingsSrc.contains("strings.smartPageReaderTitle"))
        assertTrue(settingsSrc.contains("strings.advancedSearchProvidersTitle"))
        assertTrue(settingsSrc.contains("setJsMarkdownReaderEnabled"))
        assertTrue(settingsSrc.contains("setSearxngUrl"))

        val privacy = resolveRepoFile("play-store/PRIVACY_POLICY.md").readText()
        assertTrue(privacy.contains("r.jina.ai"))
        assertTrue(privacy.contains("SearXNG"))

        val dataSafety = resolveRepoFile("play-store/DATA_SAFETY_ANSWERS.md").readText()
        assertTrue(dataSafety.contains("r.jina.ai"))
        assertTrue(dataSafety.contains("SearXNG"))
    }
}
