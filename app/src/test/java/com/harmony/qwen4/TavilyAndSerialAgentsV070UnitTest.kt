// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.ChatHistoryStore
import com.harmony.qwen4.data.EndpointConfig
import com.harmony.qwen4.data.EndpointMode
import com.harmony.qwen4.data.HarmonyApiClient
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.HybridSearchOutcome
import com.harmony.qwen4.data.SecureKeyVault
import com.harmony.qwen4.data.SerialAgentRunner
import com.harmony.qwen4.data.TavilySearchResponse
import com.harmony.qwen4.data.TavilyStatusAction
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSearchProvider
import com.harmony.qwen4.data.WebSource
import com.harmony.qwen4.ui.ArabicStrings
import com.harmony.qwen4.ui.EnglishStrings
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.crypto.KeyGenerator

class TavilyAndSerialAgentsV070UnitTest {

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
    fun tavilySearchRequestUsesBearerAuthAndExact2026SchemaWithoutApiKeyOrMaxAge() {
        val json = WebResearchEngine.buildTavilySearchRequestJson(
            query = "Qualcomm SM8850 Hexagon v81",
            searchDepth = "basic",
            maxResults = 5,
            chunksPerSource = 2,
        )
        val obj = JSONObject(json)
        assertEquals("Qualcomm SM8850 Hexagon v81", obj.getString("query"))
        assertEquals("basic", obj.getString("search_depth"))
        assertEquals(2, obj.getInt("chunks_per_source"))
        assertEquals(5, obj.getInt("max_results"))
        assertEquals("general", obj.getString("topic"))
        assertFalse(obj.getBoolean("include_answer"))
        assertFalse(obj.getBoolean("include_raw_content"))
        assertFalse("JSON body must NOT contain api_key", obj.has("api_key"))
        assertFalse("JSON body must omit max_age_hours by default", obj.has("max_age_hours"))
        assertFalse("JSON body must omit auto_parameters by default", obj.has("auto_parameters"))

        val req = WebResearchEngine.buildTavilySearchHttpRequest(
            query = "test query",
            apiKey = "tvly-test-unit-key-9999",
        )
        assertEquals("POST", req.method)
        assertEquals(WebResearchEngine.TAVILY_SEARCH_URL, req.url.toString())
        assertEquals("Bearer tvly-test-unit-key-9999", req.header("Authorization"))
    }

    @Test
    fun tavilyExtractRequestUsesBearerAuthMarkdownFormatAndFiltersUnsafeUrls() {
        val json = WebResearchEngine.buildTavilyExtractRequestJson(
            urls = listOf(
                "https://docs.tavily.com/documentation/api-reference/endpoint/extract",
                "http://insecure.example.com/blocked",
                "https://localhost/admin",
            ),
            query = "extract schema",
            chunksPerSource = 3,
        )
        val obj = JSONObject(json)
        val urls = obj.getJSONArray("urls")
        assertEquals(1, urls.length())
        assertEquals("https://docs.tavily.com/documentation/api-reference/endpoint/extract", urls.getString(0))
        assertEquals("extract schema", obj.getString("query"))
        assertEquals(3, obj.getInt("chunks_per_source"))
        assertEquals("basic", obj.getString("extract_depth"))
        assertEquals("markdown", obj.getString("format"))
        assertFalse(obj.getBoolean("include_images"))
        assertFalse(obj.has("api_key"))

        val req = WebResearchEngine.buildTavilyExtractHttpRequest(
            urls = listOf("https://example.org/doc"),
            query = "doc",
            apiKey = "tvly-extract-key-1234",
        )
        assertEquals("POST", req.method)
        assertEquals(WebResearchEngine.TAVILY_EXTRACT_URL, req.url.toString())
        assertEquals("Bearer tvly-extract-key-1234", req.header("Authorization"))
    }

    @Test
    fun tavilySearchResponseParserHandlesFloatAndStringResponseTimeAndSsrfFiltering() {
        val floatPayload = """
            {
              "query": "Hexagon v81",
              "answer": null,
              "results": [
                {
                  "title": "Qualcomm Hexagon",
                  "url": "https://developer.qualcomm.com/hexagon",
                  "content": "Hexagon v81 features 8 MB VTCM [...] HMX matrix tiles.",
                  "score": 0.91
                },
                {
                  "title": "Unsafe Local SSRF",
                  "url": "https://127.0.0.1/internal",
                  "content": "Must be stripped",
                  "score": 0.99
                }
              ],
              "response_time": 1.67,
              "usage": { "credits": 1 }
            }
        """.trimIndent()
        val parsedFloat = WebResearchEngine.parseTavilySearchResponse(floatPayload, maxResults = 5)
        assertEquals(1, parsedFloat.sources.size)
        assertEquals("Qualcomm Hexagon", parsedFloat.sources[0].title)
        assertEquals(WebResearchEngine.PROVIDER_TAVILY, parsedFloat.sources[0].provider)
        assertTrue(parsedFloat.sources[0].extractedText.contains("8 MB VTCM"))
        assertEquals(1.67, parsedFloat.responseTimeSec ?: -1.0, 0.001)
        assertEquals(1, parsedFloat.creditsUsed)

        val stringTimePayload = """
            {
              "query": "Android 16",
              "results": [
                {
                  "title": "Android Developers",
                  "url": "https://developer.android.com/about/versions/16",
                  "content": "Adaptive layouts on API 36.",
                  "score": 0.85
                }
              ],
              "response_time": "2.34"
            }
        """.trimIndent()
        val parsedStr = WebResearchEngine.parseTavilySearchResponse(stringTimePayload, maxResults = 5)
        assertEquals(1, parsedStr.sources.size)
        assertEquals(2.34, parsedStr.responseTimeSec ?: -1.0, 0.001)
    }

    @Test
    fun tavilyExtractResponseParserHandlesSuccessFailedResultsAndUnsafeUrls() {
        val payload = """
            {
              "results": [
                {
                  "url": "https://example.org/article",
                  "raw_content": "# Heading\nClean markdown extracted content."
                },
                {
                  "url": "http://example.org/plain-http",
                  "raw_content": "Must be rejected"
                }
              ],
              "failed_results": [
                {
                  "url": "https://paywalled.example.org/item",
                  "error": "403 Forbidden"
                }
              ],
              "response_time": "1.24"
            }
        """.trimIndent()
        val parsed = WebResearchEngine.parseTavilyExtractResponse(payload)
        assertEquals(1, parsed.extracted.size)
        assertTrue(parsed.extracted.values.first().contains("Clean markdown extracted content."))
        assertEquals(1, parsed.failedUrls.size)
        assertEquals("403 Forbidden", parsed.failedUrls["https://paywalled.example.org/item"])
        assertEquals(1.24, parsed.responseTimeSec ?: -1.0, 0.001)
    }

    @Test
    fun classifyTavilyHttpStatusMapsAllOfficialCodesCleanly() {
        assertEquals(TavilyStatusAction.SUCCESS, WebResearchEngine.classifyTavilyHttpStatus(200).action)
        assertFalse(WebResearchEngine.classifyTavilyHttpStatus(200).shouldFallbackInAuto)

        val c401 = WebResearchEngine.classifyTavilyHttpStatus(401)
        assertEquals(TavilyStatusAction.INVALID_KEY, c401.action)
        assertTrue(c401.shouldFallbackInAuto)

        val c429 = WebResearchEngine.classifyTavilyHttpStatus(429)
        assertEquals(TavilyStatusAction.RATE_LIMITED, c429.action)
        assertTrue(c429.cooldownMs > 0L)

        for (quotaCode in listOf(432, 433)) {
            val c = WebResearchEngine.classifyTavilyHttpStatus(quotaCode)
            assertEquals(TavilyStatusAction.QUOTA_EXCEEDED, c.action)
            assertTrue(c.shouldFallbackInAuto)
            assertTrue(c.cooldownMs > 0L)
        }

        for (transientCode in listOf(434, 400, 422, 500, 503)) {
            val c = WebResearchEngine.classifyTavilyHttpStatus(transientCode)
            assertEquals(TavilyStatusAction.TRANSIENT_ERROR, c.action)
            assertTrue(c.shouldFallbackInAuto)
        }
    }

    @Test
    fun hybridSearchAutoFallsBackToDuckDuckGoWhileTavilyOnlySurfacesErrors(): Unit = runBlocking {
        WebResearchEngine.resetTavilyCooldown()
        val tavilySample = listOf(
            WebSource(1, "Tavily Result", "https://example.org/t1", "example.org", "Snippet", "Content", WebResearchEngine.PROVIDER_TAVILY),
        )
        val ddgSample = listOf(
            WebSource(1, "DDG Result", "https://example.org/d1", "example.org", "DDG Snippet", "", WebResearchEngine.PROVIDER_DUCKDUCKGO),
        )

        // 1. AUTO with key & 200 -> Tavily wins without calling DDG
        var ddgCalled = false
        val okAuto = WebResearchEngine.searchHybrid(
            query = "hexagon v81",
            provider = WebSearchProvider.AUTO,
            tavilyApiKey = "tvly-valid-key-1234",
            tavilyExecutor = { _, _, _, _, _ -> TavilySearchResponse(tavilySample, httpCode = 200) },
            ddgExecutor = { _, _, _ -> ddgCalled = true; ddgSample },
        )
        assertEquals(WebResearchEngine.PROVIDER_TAVILY, okAuto.activeProvider)
        assertEquals(1, okAuto.sources.size)
        assertFalse(ddgCalled)

        // 2. AUTO on 401 -> seamless fallback to DuckDuckGo + non-fatal notice
        val fallback401 = WebResearchEngine.searchHybrid(
            query = "hexagon v81",
            provider = WebSearchProvider.AUTO,
            tavilyApiKey = "tvly-bad-key-0000",
            tavilyExecutor = { _, _, _, _, _ -> TavilySearchResponse(emptyList(), httpCode = 401, errorNotice = "Invalid Tavily API key") },
            ddgExecutor = { _, _, _ -> ddgSample },
        )
        assertEquals(WebResearchEngine.PROVIDER_DUCKDUCKGO, fallback401.activeProvider)
        assertEquals(ddgSample, fallback401.sources)
        assertTrue(fallback401.notice.contains("Invalid", ignoreCase = true))

        // 3. AUTO on 432 quota limit -> seamless fallback to DuckDuckGo + cooldown
        val fallback432 = WebResearchEngine.searchHybrid(
            query = "hexagon v81",
            provider = WebSearchProvider.AUTO,
            tavilyApiKey = "tvly-quota-key-1111",
            nowMs = 1_000_000L,
            tavilyExecutor = { _, _, _, _, _ -> TavilySearchResponse(emptyList(), httpCode = 432) },
            ddgExecutor = { _, _, _ -> ddgSample },
        )
        assertEquals(WebResearchEngine.PROVIDER_DUCKDUCKGO, fallback432.activeProvider)
        assertEquals(ddgSample, fallback432.sources)
        assertTrue(fallback432.notice.contains("quota", ignoreCase = true))

        // 4. TAVILY-only on 432 -> surfaces exact error WITHOUT silently calling DDG
        WebResearchEngine.resetTavilyCooldown()
        var ddgCalledInTavilyOnly = false
        val strict432 = WebResearchEngine.searchHybrid(
            query = "hexagon v81",
            provider = WebSearchProvider.TAVILY,
            tavilyApiKey = "tvly-quota-key-1111",
            tavilyExecutor = { _, _, _, _, _ -> TavilySearchResponse(emptyList(), httpCode = 432) },
            ddgExecutor = { _, _, _ -> ddgCalledInTavilyOnly = true; ddgSample },
        )
        assertFalse(ddgCalledInTavilyOnly)
        assertTrue(strict432.sources.isEmpty())
        assertTrue(strict432.errorMessage.contains("quota", ignoreCase = true))

        // 5. DUCKDUCKGO-only never calls Tavily even when key is present
        var tavilyCalledInDdgOnly = false
        val ddgOnly = WebResearchEngine.searchHybrid(
            query = "hexagon v81",
            provider = WebSearchProvider.DUCKDUCKGO,
            tavilyApiKey = "tvly-valid-key-1234",
            tavilyExecutor = { _, _, _, _, _ -> tavilyCalledInDdgOnly = true; TavilySearchResponse(tavilySample, httpCode = 200) },
            ddgExecutor = { _, _, _ -> ddgSample },
        )
        assertFalse(tavilyCalledInDdgOnly)
        assertEquals(WebResearchEngine.PROVIDER_DUCKDUCKGO, ddgOnly.activeProvider)
    }

    @Test
    fun secureKeyVaultEncryptsDecryptsRecoversFromCorruptionAndMasksKeys() {
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        val secretKey = keyGen.generateKey()
        val raw = "tvly-dev-ExampleSecretKey9876"

        val enc1 = SecureKeyVault.encryptToBase64(secretKey, raw, SecureKeyVault.generateRandomIv())
        val enc2 = SecureKeyVault.encryptToBase64(secretKey, raw, SecureKeyVault.generateRandomIv())
        assertNotEquals("Randomized GCM IV must produce distinct ciphertexts", enc1, enc2)
        assertFalse(enc1.contains("ExampleSecretKey"))
        assertEquals(raw, SecureKeyVault.decryptFromBase64(secretKey, enc1))
        assertEquals(raw, SecureKeyVault.decryptFromBase64(secretKey, enc2))

        // Tampered or truncated ciphertext must recover cleanly as null (zero crash)
        assertNull(SecureKeyVault.decryptFromBase64(secretKey, "not-valid-base64!!!"))
        assertNull(SecureKeyVault.decryptFromBase64(secretKey, enc1.dropLast(4) + "AAAA"))

        // Safe masking
        assertEquals("tvly-••••9876", SecureKeyVault.maskApiKey(raw))
        assertEquals("tvly-••••9876", HarmonyPreferences.maskApiKey(raw))
        assertEquals("••••", SecureKeyVault.maskApiKey("short"))
        assertEquals("", SecureKeyVault.maskApiKey("   "))
    }

    @Test
    fun backupRulesExcludeHarmonySecretsAndNoEncryptedSharedPreferencesUsed() {
        val backupXml = resolveAppFile("src/main/res/xml/backup_rules.xml").readText()
        assertTrue(backupXml.contains("harmony_secrets.xml"))

        val extractXml = resolveAppFile("src/main/res/xml/data_extraction_rules.xml").readText()
        assertTrue(extractXml.contains("harmony_secrets.xml"))
        assertTrue(extractXml.contains("<cloud-backup>"))
        assertTrue(extractXml.contains("<device-transfer>"))

        val manifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:fullBackupContent=\"@xml/backup_rules\""))
        assertTrue(manifest.contains("android:dataExtractionRules=\"@xml/data_extraction_rules\""))

        val gradle = resolveAppFile("build.gradle.kts").readText()
        assertFalse("Do not add deprecated security-crypto dependency", gradle.contains("security-crypto"))

        val vaultSrc = resolveAppFile("src/main/java/com/harmony/qwen4/data/SecureKeyVault.kt").readText()
        assertTrue(vaultSrc.contains("AndroidKeyStore"))
        assertTrue(vaultSrc.contains("AES/GCM/NoPadding"))
        assertFalse(vaultSrc.contains("import androidx.security"))
    }

    @Test
    fun serialTeamKeepsByteIdenticalStickyL0SystemPrefixAndAnchorsWebEvidencePostL0() {
        val sources = listOf(
            WebSource(1, "Tavily Docs", "https://docs.tavily.com/search", "docs.tavily.com", "API reference", "Bearer auth required", WebResearchEngine.PROVIDER_TAVILY),
        )
        val team = SerialAgentRunner.buildSerialTeamPrompts(
            userPrompt = "Summarize Tavily auth rules",
            baseDirective = "Keep answers crisp.",
            groundingSources = sources,
        )
        val p = team.plannerMessages
        val b = team.builderMessages("- Check auth header\n- Check status codes")
        val c = team.criticMessages("- Check auth header\n- Check status codes", "Draft answer [1].")

        // Rule #1: System L0 prompt is BYTE-IDENTICAL across all 3 passes and NEVER contains dynamic [Web Evidence]
        assertEquals(p[0].content, b[0].content)
        assertEquals(b[0].content, c[0].content)
        assertTrue(p[0].content.startsWith(SerialAgentRunner.SHARED_AGENT_PREFIX))
        assertFalse(p[0].content.contains("[Web Evidence]"))

        // Post-L0 shared context prefix is identical at the start of all 3 user prompts
        assertTrue(p[1].content.startsWith(team.sharedContextPrefix))
        assertTrue(b[1].content.startsWith(team.sharedContextPrefix))
        assertTrue(c[1].content.startsWith(team.sharedContextPrefix))
        assertTrue(team.sharedContextPrefix.contains("[Web Evidence]"))
        assertTrue(team.sharedContextPrefix.contains("docs.tavily.com · Tavily"))

        // Tail verification evidence appends strictly AFTER Builder Draft (preserving L0+Evidence+Plan+Draft KV hit)
        val verifySrc = listOf(
            WebSource(2, "Status Codes", "https://docs.tavily.com/credits", "docs.tavily.com", "432 limit", "HTTP 432 plan limit", WebResearchEngine.PROVIDER_TAVILY),
        )
        val cVerify = team.criticMessagesWithVerification("- Plan", "Draft answer [1].", verifySrc)
        assertEquals(p[0].content, cVerify[0].content)
        val draftPos = cVerify[1].content.indexOf("Builder Draft:")
        val verifyPos = cVerify[1].content.indexOf("[Critic Verification Evidence]")
        assertTrue("Critic verification must be appended after Builder Draft", draftPos in 0 until verifyPos)
    }

    @Test
    fun prepareSerialTeamStaysStrictlyOfflineWhenWebSearchAllowedIsFalse(): Unit = runBlocking {
        val api = HarmonyApiClient()
        val demoEndpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = 1)
        var searchCalls = 0
        val prepared = SerialAgentRunner.prepareSerialTeam(
            userPrompt = "Explain binary search invariants",
            api = api,
            endpoint = demoEndpoint,
            model = "demo",
            baseDirective = "",
            webSearchAllowed = false,
            searchExecutor = { _, _, _ ->
                searchCalls++
                throw AssertionError("Offline Serial Team MUST NOT invoke web search!")
            },
            onStepsUpdate = { _, _ -> },
        )
        assertEquals(0, searchCalls)
        assertTrue(prepared.sources.isEmpty())
        assertTrue(prepared.summaryLabel.contains("Offline"))
        assertFalse(prepared.wireMessages[1].content.contains("[Web Evidence]"))
    }

    @Test
    fun prepareSerialTeamGroundsPlannerOnceAndPublishesCitationsWhenWebSearchAllowed(): Unit = runBlocking {
        val api = HarmonyApiClient()
        val demoEndpoint = EndpointConfig(mode = EndpointMode.LOCAL_NPU, localPort = 1)
        val mockSources = listOf(
            WebSource(1, "Hexagon Spec", "https://example.org/hex", "example.org", "8 MB VTCM", "Hexagon v81 has 8 MB VTCM.", WebResearchEngine.PROVIDER_TAVILY),
            WebSource(2, "Android 16", "https://developer.android.com/16", "developer.android.com", "API 36", "Adaptive multi-screen.", WebResearchEngine.PROVIDER_TAVILY),
        )
        var searchCalls = 0
        val prepared = SerialAgentRunner.prepareSerialTeam(
            userPrompt = "Compare Hexagon v81 and Android 16 adaptive APIs",
            api = api,
            endpoint = demoEndpoint,
            model = "demo",
            baseDirective = "",
            webSearchAllowed = true,
            searchExecutor = { _, _, _ ->
                searchCalls++
                HybridSearchOutcome(mockSources, activeProvider = WebResearchEngine.PROVIDER_TAVILY)
            },
            onStepsUpdate = { _, _ -> },
        )
        assertEquals("Planner pre-plan grounding must run exactly 1 search (Builder stays 100% offline)", 1, searchCalls)
        assertEquals(2, prepared.sources.size)
        assertEquals(WebResearchEngine.PROVIDER_TAVILY, prepared.activeProvider)
        assertTrue(prepared.summaryLabel.contains("Web-Grounded (Tavily)"))
        assertTrue(prepared.wireMessages[1].content.contains("[Web Evidence]"))
    }

    @Test
    fun webSearchProviderPrefsLocalizationSqliteProviderAndPlayDocsAreWired() {
        assertEquals(WebSearchProvider.AUTO, HarmonyPreferences.DEFAULT_WEB_SEARCH_PROVIDER)
        assertEquals(WebSearchProvider.TAVILY, WebSearchProvider.fromName("tavily"))
        assertEquals(WebSearchProvider.DUCKDUCKGO, WebSearchProvider.fromName("DUCKDUCKGO"))
        assertEquals(WebSearchProvider.AUTO, WebSearchProvider.fromName("unknown"))
        assertEquals("basic", HarmonyPreferences.clampTavilySearchDepth("ultra"))
        assertEquals("advanced", HarmonyPreferences.clampTavilySearchDepth("ADVANCED"))

        assertEquals("Auto (Recommended)", EnglishStrings.localizeSearchProvider(WebSearchProvider.AUTO))
        assertTrue(ArabicStrings.localizeSearchProvider(WebSearchProvider.AUTO).contains("تلقائي"))

        val sources = listOf(
            WebSource(1, "Tavily", "https://docs.tavily.com", "docs.tavily.com", "Docs", "Body", WebResearchEngine.PROVIDER_TAVILY),
        )
        val roundTripped = ChatHistoryStore.decodeSourcesJson(ChatHistoryStore.encodeSourcesJson(sources))
        assertEquals(WebResearchEngine.PROVIDER_TAVILY, roundTripped.first().provider)

        val privacy = resolveRepoFile("play-store/PRIVACY_POLICY.md").readText()
        assertTrue(privacy.contains("api.tavily.com"))
        assertTrue(privacy.contains("harmony_secrets.xml"))

        val dataSafety = resolveRepoFile("play-store/DATA_SAFETY_ANSWERS.md").readText()
        assertTrue(dataSafety.contains("api.tavily.com"))
        assertTrue(dataSafety.contains("AES-256-GCM"))
    }
}
