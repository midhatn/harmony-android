// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.AgentMode
import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.SlashCommand
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class AgenticResearchAndSerialTeamUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    // ---- 1. Strict SSRF URL Guard & URL Extraction ----

    @Test
    fun ssrfGuardAllowsPublicHttpsAndBlocksPrivateLocalAndNonHttpsUrls() {
        val allowed = listOf(
            "https://en.wikipedia.org/wiki/Qualcomm_Hexagon",
            "https://huggingface.co/MidhatN/Qwen4-35B-A3B-HexagonV81",
            "https://docs.python.org/3/library/sqlite3.html",
            "https://news.ycombinator.com/item?id=12345",
        )
        for (url in allowed) {
            assertTrue("Expected safe public HTTPS URL: $url", WebResearchEngine.isSafePublicHttpsUrl(url))
        }

        val blocked = listOf(
            "",
            "http://example.com/insecure",
            "file:///etc/passwd",
            "content://com.android.contacts/data",
            "javascript:alert(1)",
            "https://localhost/admin",
            "https://sub.localhost/api",
            "https://0.0.0.0:8080/v1",
            "https://127.0.0.1/health",
            "https://10.0.0.1/router",
            "https://192.168.1.1/status",
            "https://172.16.0.1/internal",
            "https://172.31.255.254/internal",
            "https://169.254.169.254/latest/meta-data/",
            "https://100.64.0.1/cgnat",
            "https://[::1]/loopback",
            "https://[fe80::1]/linklocal",
            "https://printer.local/config",
            "https://service.internal/metrics",
            "https://intranet/dashboard",
            "https://user:pass@example.com/secret",
        )
        for (url in blocked) {
            assertFalse("SSRF guard MUST block URL: $url", WebResearchEngine.isSafePublicHttpsUrl(url))
        }
    }

    @Test
    fun extractUrlsFromTextFindsPublicHttpsAndIgnoresPrivateOrHttpLinks() {
        val input = "Compare https://en.wikipedia.org/wiki/Vulkan, http://insecure.example.com and https://192.168.1.1/admin plus (https://developer.android.com/guide)."
        val urls = WebResearchEngine.extractUrlsFromText(input)
        assertEquals(
            listOf(
                "https://en.wikipedia.org/wiki/Vulkan",
                "https://developer.android.com/guide",
            ),
            urls,
        )
    }

    // ---- 2. HTML Readability Extractor ----

    @Test
    fun extractReadableTextStripsBoilerplateDecodesEntitiesAndRespectsMaxChars() {
        val html = """
            <!doctype html>
            <html>
              <head>
                <title>Hexagon v81 &amp; HVX Overview</title>
                <style>.nav { display: none; }</style>
                <script>alert("xss");</script>
              </head>
              <body>
                <header>Site Header Navigation</header>
                <nav><a href="/">Home</a></nav>
                <!-- hidden html comment -->
                <main>
                  <h1>Architecture</h1>
                  <p>Qualcomm&apos;s Hexagon v81 offers &quot;8 MB VTCM&quot; &amp; &lt;fast&gt; HMX&nbsp;tiles.</p>
                </main>
                <aside>Sidebar promo</aside>
                <footer>Copyright footer</footer>
              </body>
            </html>
        """.trimIndent()

        val page = WebResearchEngine.extractReadableText(html, maxChars = 160)
        assertEquals("Hexagon v81 & HVX Overview", page.title)
        assertTrue(page.cleanText.contains("Qualcomm's Hexagon v81 offers \"8 MB VTCM\" & <fast> HMX tiles."))
        assertFalse(page.cleanText.contains("alert"))
        assertFalse(page.cleanText.contains("display: none"))
        assertFalse(page.cleanText.contains("Site Header Navigation"))
        assertFalse(page.cleanText.contains("Sidebar promo"))
        assertFalse(page.cleanText.contains("Copyright footer"))
        assertFalse(page.cleanText.contains("hidden html comment"))
        assertTrue(page.cleanText.length <= 161)
    }

    // ---- 3. Search Result Parsers (DuckDuckGo HTML Lite, Wikipedia OpenSearch, SearXNG) ----

    @Test
    fun parseDuckDuckGoHtmlUnwrapsRedirectsFiltersUnsafeUrlsAndExtractsSnippets() {
        val fixture = """
            <div class="result">
              <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fen.wikipedia.org%2Fwiki%2FRedMagic&amp;rut=abc">RedMagic &amp; Snapdragon</a>
              <a class="result__snippet">Flagship gaming phone with active cooling.</a>
            </div>
            <div class="result">
              <a class="result__a" href="//duckduckgo.com/l/?uddg=http%3A%2F%2F127.0.0.1%2Fsecret">Blocked Local</a>
              <a class="result__snippet">Must be dropped by SSRF guard.</a>
            </div>
            <div class="result">
              <a class="result__a" href="https://developer.android.com/ndk">Android NDK Guide</a>
              <div class="result__snippet">Native C/C++ toolkit for ARM64.</div>
            </div>
        """.trimIndent()

        val results = WebResearchEngine.parseDuckDuckGoHtml(fixture, maxResults = 5)
        assertEquals(2, results.size)
        assertEquals("https://en.wikipedia.org/wiki/RedMagic", results[0].url)
        assertEquals("en.wikipedia.org", results[0].domain)
        assertEquals("RedMagic & Snapdragon", results[0].title)
        assertEquals("Flagship gaming phone with active cooling.", results[0].snippet)
        assertEquals("https://developer.android.com/ndk", results[1].url)
        assertEquals(1, results[0].index)
        assertEquals(2, results[1].index)
    }

    @Test
    fun parseWikipediaOpenSearchAndSearxngJsonParseCleanlyAndEnforceHttps() {
        val wikiJson = """
            ["Hexagon",["Qualcomm Hexagon","Unsafe Local"],["DSP architecture","Bad"],["https://en.wikipedia.org/wiki/Qualcomm_Hexagon","http://localhost/bad"]]
        """.trimIndent()
        val wiki = WebResearchEngine.parseWikipediaOpenSearch(wikiJson, maxResults = 3)
        assertEquals(1, wiki.size)
        assertEquals("Qualcomm Hexagon", wiki[0].title)
        assertEquals("en.wikipedia.org", wiki[0].domain)
        assertEquals("DSP architecture", wiki[0].snippet)

        val searxJson = """
            {"results":[
              {"title":"Kotlin Coroutines","url":"https://kotlinlang.org/docs/coroutines-overview.html","content":"Structured concurrency."},
              {"title":"Private IP","url":"https://10.0.0.5/internal","content":"Blocked"}
            ]}
        """.trimIndent()
        val searx = WebResearchEngine.parseSearxngJson(searxJson, maxResults = 5)
        assertEquals(1, searx.size)
        assertEquals("kotlinlang.org", searx[0].domain)
    }

    @Test
    fun deduplicateSourcesCapsPerDomainAndRenumbersIndices() {
        val raw = listOf(
            WebSource(1, "A1", "https://example.org/a", "example.org", "s1"),
            WebSource(2, "A1 dup", "https://example.org/a#frag", "example.org", "s1"),
            WebSource(3, "A2", "https://example.org/b", "example.org", "s2"),
            WebSource(4, "A3 capped", "https://example.org/c", "example.org", "s3"),
            WebSource(5, "B1", "https://wikipedia.org/wiki/Test", "wikipedia.org", "s4"),
        )
        val dedup = WebResearchEngine.deduplicateSources(raw, maxResults = 6)
        assertEquals(3, dedup.size)
        assertEquals(listOf(1, 2, 3), dedup.map { it.index })
        assertEquals(listOf("A1", "A2", "B1"), dedup.map { it.title })
    }

    // ---- 4. SerialAgentRunner Pure Helpers & Shared L0 Prefix Stability ----

    @Test
    fun parseSubQueriesFromPlanCleansBulletsNumberingAndFallsBackDeterministically() {
        val plan = """
            1. "Qualcomm SM8850 Hexagon v81 specs"
            - Android 16 16KB page alignment NDK
            Query 3: SQLite WAL FTS5 performance
            - Android 16 16KB page alignment NDK
        """.trimIndent()
        val queries = SerialAgentRunner.parseSubQueriesFromPlan(plan, fallbackPrompt = "fallback", maxQueries = 3)
        assertEquals(
            listOf(
                "Qualcomm SM8850 Hexagon v81 specs",
                "Android 16 16KB page alignment NDK",
                "SQLite WAL FTS5 performance",
            ),
            queries,
        )

        val fallback = SerialAgentRunner.parseSubQueriesFromPlan("", fallbackPrompt = "What is new in Android 16?", maxQueries = 3)
        assertEquals(listOf("What is new in Android 16?"), fallback)
    }

    @Test
    fun buildGroundedResearchMessagesIncludesDateSharedPrefixAndNumberedCitations() {
        val sources = listOf(
            WebSource(1, "Hexagon DSP", "https://example.org/dsp", "example.org", "Short", "Detailed VTCM info"),
            WebSource(2, "Android 16", "https://developer.android.com/16", "developer.android.com", "16KB pages", ""),
        )
        val msgs = SerialAgentRunner.buildGroundedResearchMessages(
            userPrompt = "Explain VTCM and 16KB pages",
            sources = sources,
            dateIso = "2026-12-14",
            baseDirective = "Keep concise.",
            isDeepResearch = true,
        )
        assertEquals(2, msgs.size)
        assertEquals("system", msgs[0].role)
        assertTrue(msgs[0].content.startsWith(SerialAgentRunner.SHARED_AGENT_PREFIX))
        assertTrue(msgs[0].content.contains("2026-12-14"))
        assertTrue(msgs[0].content.contains("executive research brief"))
        assertTrue(msgs[0].content.contains("Keep concise."))
        assertEquals("user", msgs[1].role)
        assertTrue(msgs[1].content.contains("[1] Hexagon DSP (example.org)"))
        assertTrue(msgs[1].content.contains("Detailed VTCM info"))
        assertTrue(msgs[1].content.contains("[2] Android 16 (developer.android.com)"))
    }

    @Test
    fun buildSerialTeamPromptsSharesExactImmutableL0PrefixAcrossAllThreeSpecialists() {
        val team = SerialAgentRunner.buildSerialTeamPrompts("Design an LRU cache in Kotlin")
        val pMsgs = team.plannerMessages
        val bMsgs = team.builderMessages("- Use LinkedHashMap")
        val cMsgs = team.criticMessages("- Use LinkedHashMap", "class LruCache...")

        // Shared L0 prefix across Planner, Builder, Critic guarantees Q4PC prefix-cache hit (+0 B RAM)
        assertTrue(pMsgs[0].content.startsWith(SerialAgentRunner.SHARED_AGENT_PREFIX))
        assertTrue(bMsgs[0].content.startsWith(SerialAgentRunner.SHARED_AGENT_PREFIX))
        assertTrue(cMsgs[0].content.startsWith(SerialAgentRunner.SHARED_AGENT_PREFIX))
        assertTrue(pMsgs[0].content.contains("Planner"))
        assertTrue(bMsgs[0].content.contains("Builder"))
        assertTrue(cMsgs[0].content.contains("Independent Critic"))
        assertTrue(cMsgs[1].content.contains("class LruCache"))
    }

    @Test
    fun formatDateIsoUsesUtcYyyyMmDdFormat() {
        assertEquals("2026-12-14", SerialAgentRunner.formatDateIso(1_797_206_400_000L))
    }

    // ---- 5. Slash Commands & AgentMode ----

    @Test
    fun slashCommandsIncludeSearchResearchAndTeam() {
        assertEquals(listOf(SlashCommand.SEARCH), SlashCommand.matching("/sea"))
        assertEquals(listOf(SlashCommand.RESEARCH), SlashCommand.matching("/res"))
        assertEquals(listOf(SlashCommand.TEAM), SlashCommand.matching("/te"))
        assertEquals(4, AgentMode.entries.size)
    }

    // ---- 6. SQLite v3 sources_json Round-Trip ----

    @Test
    fun sqliteVersionIsThreeAndSourcesJsonRoundTripsCleanly() {
        assertTrue(ChatHistoryStore.DB_VERSION >= 3)
        val sources = listOf(
            WebSource(1, "Kotlin Docs", "https://kotlinlang.org", "kotlinlang.org", "Official docs", "Full extracted text"),
            WebSource(2, "Android Dev", "https://developer.android.com", "developer.android.com", "Android guide", ""),
        )
        val encoded = ChatHistoryStore.encodeSourcesJson(sources)
        val decoded = ChatHistoryStore.decodeSourcesJson(encoded)
        assertEquals(sources, decoded)
        assertEquals(emptyList<WebSource>(), ChatHistoryStore.decodeSourcesJson("not-json"))
    }

    // ---- 7. Audio Ducking & Zero New Permissions Gate ----

    @Test
    fun offlineTtsUsesPoliteAudioDuckingAndManifestHasZeroNewPermissions() {
        val ttsSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/OfflineTtsController.kt").readText()
        assertTrue(ttsSrc.contains("AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK"))
        assertTrue(ttsSrc.contains("abandonAudioFocusRequest"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("SelectionContainer"))
        assertTrue(chatSrc.contains("forkConversationFrom"))

        val manifestFile = resolveAppFile("src/main/AndroidManifest.xml")
        val dbf = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = dbf.newDocumentBuilder().parse(manifestFile)
        val androidNs = "http://schemas.android.com/apk/res/android"
        val forbidden = setOf(
            "android.permission.CAMERA",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.REQUEST_INSTALL_PACKAGES",
        )
        val perms = doc.getElementsByTagName("uses-permission")
        for (i in 0 until perms.length) {
            val name = (perms.item(i) as Element).getAttributeNS(androidNs, "name")
            assertFalse("Forbidden permission declared: $name", name in forbidden)
        }
    }

    @Test
    fun buildGroundedResearchMessagesHandlesEmptySourcesTransparentlyWhenOffline() {
        val msgs = SerialAgentRunner.buildGroundedResearchMessages(
            userPrompt = "Latest Snapdragon news",
            sources = emptyList(),
            dateIso = "2026-12-14",
        )
        assertEquals(2, msgs.size)
        assertTrue(msgs[1].content.contains("No external web pages could be fetched"))
    }

    @Test
    fun decodeHtmlEntitiesHandlesNamedDecimalAndHexEntities() {
        assertEquals(
            "A & B \"quoted\" 'single' <tag> — ok",
            WebResearchEngine.decodeHtmlEntities("A &amp; B &quot;quoted&quot; &#39;single&#x27; &lt;tag&gt; &mdash; ok"),
        )
    }

    @Test
    fun domainFromUrlStripsWwwPrefixAndHandlesMalformedUrls() {
        assertEquals("example.org", WebResearchEngine.domainFromUrl("https://www.example.org/docs"))
        assertEquals("en.wikipedia.org", WebResearchEngine.domainFromUrl("https://en.wikipedia.org/wiki/AI"))
        assertEquals("", WebResearchEngine.domainFromUrl("not a url"))
    }

    @Test
    fun resolveSafeRedirectUrlBlocksPreRedirectSsrfAndAllowsPublicHttps() {
        val origin = "https://example.org/articles/start"
        // Safe relative & absolute public HTTPS redirects allowed
        assertEquals("https://example.org/articles/next", WebResearchEngine.resolveSafeRedirectUrl(origin, "/articles/next"))
        assertEquals("https://developer.android.com/guide", WebResearchEngine.resolveSafeRedirectUrl(origin, "https://developer.android.com/guide"))
        // Pre-redirect SSRF targets & HTTP downgrades blocked BEFORE any hop
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, "http://127.0.0.1:8080/v1/models"))
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, "https://127.0.0.1:8080/v1/models"))
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, "http://localhost:8080/health"))
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, "https://192.168.1.1/admin"))
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, "https://10.0.0.5/internal"))
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, "https://169.254.169.254/latest/meta-data/"))
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, "http://example.org/downgrade"))
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, "file:///etc/passwd"))
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, null))
        assertNull(WebResearchEngine.resolveSafeRedirectUrl(origin, ""))
        // Verify OkHttp disables automatic redirects & SSL redirects in source
        val engineSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/WebResearchEngine.kt").readText()
        assertTrue(engineSrc.contains(".followRedirects(false)"))
        assertTrue(engineSrc.contains(".followSslRedirects(false)"))
    }
}
