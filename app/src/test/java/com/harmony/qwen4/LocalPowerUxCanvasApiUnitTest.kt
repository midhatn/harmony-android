// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import android.os.PowerManager
import com.harmony.qwen4.data.BearerTokenFormat
import com.harmony.qwen4.data.DiagnosticsReportBuilder
import com.harmony.qwen4.data.DiagnosticsSnapshot
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.LaunchableAppEntry
import com.harmony.qwen4.data.LocalApiServerConfig
import com.harmony.qwen4.data.LocalApiSnippetBuilder
import com.harmony.qwen4.data.SafeAndroidIntents
import com.harmony.qwen4.data.SafeIntentSpec
import com.harmony.qwen4.engine.DeviceRamTier
import com.harmony.qwen4.engine.SanityFailure
import com.harmony.qwen4.engine.SiliconSanityCheck
import com.harmony.qwen4.engine.SiliconSanityResult
import com.harmony.qwen4.ui.HarmonyUiState
import com.harmony.qwen4.ui.LiveCanvasBlock
import com.harmony.qwen4.ui.LiveCanvasSandboxPolicy
import com.harmony.qwen4.ui.formatBearerTokenBitLengthLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.SecureRandom
import java.util.Calendar

class LocalPowerUxCanvasApiUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.isFile) return fromRoot
        error("Could not locate $relativePath from ${File(".").absolutePath}")
    }

    // -------------------------------------------------------------------------
    // 1. SiliconSanityCheck (KAT 17 * 23 = 391, failure detection & keying)
    // -------------------------------------------------------------------------

    @Test
    fun siliconSanityCheckDetectsPassNanRepeatedGarbageEmptyAndWrongAnswer() {
        assertEquals(SanityFailure.NONE, SiliconSanityCheck.evaluate("391"))
        assertEquals(SanityFailure.NONE, SiliconSanityCheck.evaluate("391!!!"))
        assertEquals(SanityFailure.NONE, SiliconSanityCheck.evaluate("17 * 23 = 391."))
        assertEquals(SanityFailure.NONE, SiliconSanityCheck.evaluate("<think>17 * 23 = 391</think>\n391"))

        // Exact failure classifications
        assertEquals(SanityFailure.NON_FINITE, SiliconSanityCheck.evaluate("NaN"))
        assertEquals(SanityFailure.NON_FINITE, SiliconSanityCheck.evaluate("391 NaN"))
        assertEquals(SanityFailure.NON_FINITE, SiliconSanityCheck.evaluate("-Infinity"))
        assertEquals(SanityFailure.NON_FINITE, SiliconSanityCheck.evaluate("<think>NaN</think>391"))
        assertEquals(SanityFailure.NON_FINITE, SiliconSanityCheck.evaluate("<think>NaN"))

        assertEquals(SanityFailure.REPEATED_GARBAGE, SiliconSanityCheck.evaluate("!!!!!!!!"))
        assertEquals(SanityFailure.REPEATED_GARBAGE, SiliconSanityCheck.evaluate("391 !!!!!!!!"))
        assertEquals(SanityFailure.REPEATED_GARBAGE, SiliconSanityCheck.evaluate("????????"))
        assertEquals(SanityFailure.REPEATED_GARBAGE, SiliconSanityCheck.evaluate("\uFFFD\uFFFD\uFFFD"))
        assertEquals(SanityFailure.REPEATED_GARBAGE, SiliconSanityCheck.evaluate("<think>!!!!!!!!"))

        assertEquals(SanityFailure.WRONG_ANSWER, SiliconSanityCheck.evaluate("390"))
        assertEquals(SanityFailure.WRONG_ANSWER, SiliconSanityCheck.evaluate("3910"))
        assertEquals(SanityFailure.WRONG_ANSWER, SiliconSanityCheck.evaluate("42"))

        assertEquals(SanityFailure.EMPTY_OUTPUT, SiliconSanityCheck.evaluate(""))
        assertEquals(SanityFailure.EMPTY_OUTPUT, SiliconSanityCheck.evaluate("   \n\t  "))
        assertEquals(SanityFailure.EMPTY_OUTPUT, SiliconSanityCheck.evaluate("<think>reasoning only</think>"))
        assertEquals(
            "Unclosed <think> containing 391 must NOT falsely pass as final answer",
            SanityFailure.EMPTY_OUTPUT,
            SiliconSanityCheck.evaluate("<think>17 * 23 = 391..."),
        )
    }

    @Test
    fun siliconSanityKeyChangesOnFingerprintSocVersionOrEngineBuildAndBannersOnlyOnFailure() = runBlocking {
        val kBase = SiliconSanityCheck.buildFingerprintKey("fp/1", "SM8850", 17L, "v3.0.1@9c089387e99f")
        val kOta = SiliconSanityCheck.buildFingerprintKey("fp/2", "SM8850", 17L, "v3.0.1@9c089387e99f")
        val kSoc = SiliconSanityCheck.buildFingerprintKey("fp/1", "SM8750", 17L, "v3.0.1@9c089387e99f")
        val kVer = SiliconSanityCheck.buildFingerprintKey("fp/1", "SM8850", 18L, "v3.0.1@9c089387e99f")
        val kEng = SiliconSanityCheck.buildFingerprintKey("fp/1", "SM8850", 17L, "v3.0.2@abcdef123456")

        assertEquals(64, kBase.length)
        assertNotEquals(kBase, kOta)
        assertNotEquals(kBase, kSoc)
        assertNotEquals(kBase, kVer)
        assertNotEquals(kBase, kEng)
        assertTrue(SiliconSanityCheck.shouldAutoRun(null, kBase))
        assertFalse(SiliconSanityCheck.shouldAutoRun(kBase, kBase))
        assertTrue(SiliconSanityCheck.shouldAutoRun(kBase, kOta))

        assertEquals(
            "v3.0.1@9c089387e99f",
            SiliconSanityCheck.parseEngineBuildId("""{"engine_release_tag":"v3.0.1","engine_commit":"9c089387e99fbd8ea0574a2df28e8833a0784012"}"""),
        )

        var now = 1000L
        val passRes = SiliconSanityCheck.run(
            fingerprintKey = kBase,
            generate = {
                now += 145L
                "391"
            },
            monotonicMs = { now },
        )
        assertTrue(passRes.passed)
        assertEquals(145L, passRes.latencyMs)
        assertNull(SiliconSanityCheck.failureBanner(passRes, isArabic = false))
        assertNull(SiliconSanityCheck.failureBanner(passRes, isArabic = true))

        val failRes = SiliconSanityCheck.run(
            fingerprintKey = kBase,
            generate = { "!!!!!!!!" },
            monotonicMs = { now },
        )
        assertFalse(failRes.passed)
        assertEquals(SanityFailure.REPEATED_GARBAGE, failRes.failure)
        assertTrue(failRes.failure.isConclusive)
        assertNotNull(SiliconSanityCheck.failureBanner(failRes, isArabic = false))
        assertNotNull(SiliconSanityCheck.failureBanner(failRes, isArabic = true))

        val timeoutRes = SiliconSanityCheck.run(
            fingerprintKey = kBase,
            generate = {
                delay(500L)
                "391"
            },
            timeoutMs = 25L,
        )
        assertEquals(SanityFailure.TIMEOUT, timeoutRes.failure)
        assertFalse(timeoutRes.failure.isConclusive)
        assertFalse(
            "Transient timeout must NOT latch session auto-run guard",
            SiliconSanityCheck.shouldLatchSessionAutoRun(timeoutRes),
        )
        assertTrue(SiliconSanityCheck.shouldLatchSessionAutoRun(passRes))
        assertTrue(SiliconSanityCheck.shouldLatchSessionAutoRun(failRes))
        assertNull("Transient timeout must not raise a permanent silicon failure banner", SiliconSanityCheck.failureBanner(timeoutRes, isArabic = false))

        // Auto-KAT deferral when user chat turn is active or engine is busy/unloaded
        assertTrue(SiliconSanityCheck.shouldDeferAutoRun(engineRunning = true, modelLoaded = true, engineBusy = false, userGenerating = true, sanityRunning = false))
        assertTrue(SiliconSanityCheck.shouldDeferAutoRun(engineRunning = true, modelLoaded = true, engineBusy = true, userGenerating = false, sanityRunning = false))
        assertTrue(SiliconSanityCheck.shouldDeferAutoRun(engineRunning = true, modelLoaded = true, engineBusy = false, userGenerating = false, sanityRunning = true))
        assertFalse(SiliconSanityCheck.shouldDeferAutoRun(engineRunning = true, modelLoaded = true, engineBusy = false, userGenerating = false, sanityRunning = false))
    }

    // -------------------------------------------------------------------------
    // 2. DiagnosticsReportBuilder (RAM tier, Thermal, Sanity, ZERO PII)
    // -------------------------------------------------------------------------

    @Test
    fun diagnosticsReportIncludesRequiredHardwareFieldsAndScrubsAllPii() {
        val fakeToken = "hrm_" + "deadbeef".repeat(8)
        val fakeIp = listOf("203", "0", "113", "42").joinToString(".")
        val fakeMac = listOf("AA", "BB", "CC", "DD", "EE", "FF").joinToString(":")
        val fakeSsid = "OfficeWifi_Private5G"
        val fakeSerial = "SN9988776655"
        val fakeEmail = "tester" + "@example.org"

        val report = DiagnosticsReportBuilder.buildMarkdownReport(
            DiagnosticsSnapshot(
                appVersionName = "3.0.1",
                appVersionCode = 17L,
                flavorLabel = "play",
                androidApi = 36,
                androidRelease = "16",
                buildId = "BP2A.250605.031",
                socModel = "SM8850",
                hardware = "qcom",
                supportedAbis = listOf("arm64-v8a"),
                socTierLabel = "VERIFIED_SM8850 (v81)",
                totalRamMb = 15_620L,
                availRamMb = 9_120L,
                ramTier = DeviceRamTier.TIER_16GB_PLUS,
                thermalStatusCode = PowerManager.THERMAL_STATUS_LIGHT,
                engineBuildId = "v3.0.1@9c089387e99f",
                engineRunning = true,
                engineBackend = "hexagon-v81",
                siliconSanity = SiliconSanityResult(
                    failure = SanityFailure.NONE,
                    latencyMs = 318L,
                    checkedAtEpochMs = 1_700_000_000_000L,
                    fingerprintKey = "a".repeat(64),
                ),
                extraNotes = listOf(
                    "wifi_ssid=$fakeSsid",
                    "peer=$fakeIp",
                    "mac=$fakeMac",
                    "ro.serialno=$fakeSerial",
                    "Authorization: Bearer $fakeToken",
                    "contact=$fakeEmail",
                    "path=/data/user/0/com.harmony.qwen4/files/chat.db",
                    "uri=content://com.harmony.qwen4.fileprovider/exports/secret.html",
                ),
            ),
        )

        // Required technical diagnostics fields present
        assertTrue(report.contains("v3.0.1"))
        assertTrue(report.contains("code 17"))
        assertTrue(report.contains("API 36"))
        assertTrue(report.contains("BP2A.250605.031"))
        assertTrue(report.contains("SM8850 / qcom"))
        assertTrue(report.contains("arm64-v8a"))
        assertTrue(report.contains("15620 MiB total"))
        assertTrue(report.contains("Harmony Tier: 16GB+"))
        assertTrue(report.contains("LIGHT (1)"))
        assertTrue(report.contains("PASS · 318 ms"))
        assertTrue("Engine build tag@commit must NOT be redacted as an email", report.contains("v3.0.1@9c089387e99f"))

        // RAM tier label formatting covers 8GB / 12GB / 16GB+
        assertEquals("<8GB", DiagnosticsReportBuilder.formatRamTierLabel(DeviceRamTier.SUB_8GB))
        assertEquals("8GB", DiagnosticsReportBuilder.formatRamTierLabel(DeviceRamTier.TIER_8GB))
        assertEquals("12GB", DiagnosticsReportBuilder.formatRamTierLabel(DeviceRamTier.TIER_12GB))
        assertEquals("16GB+", DiagnosticsReportBuilder.formatRamTierLabel(DeviceRamTier.TIER_16GB_PLUS))

        // STRICT ZERO PII verification
        assertFalse(report.contains(fakeSsid))
        assertFalse(report.contains(fakeIp))
        assertFalse(report.contains(fakeMac))
        assertFalse(report.contains(fakeSerial))
        assertFalse(report.contains(fakeToken))
        assertFalse(report.contains(fakeEmail))
        assertFalse(report.contains("/data/user/0/"))
        assertFalse(report.contains("content://"))
        assertTrue(report.contains("[REDACTED_SSID]"))
        assertTrue(report.contains("[REDACTED_IP]"))
        assertTrue(report.contains("[REDACTED_MAC]"))
        assertTrue(report.contains("[REDACTED_SERIAL]"))
        assertTrue(report.contains("[REDACTED_TOKEN]"))
        assertTrue(report.contains("[REDACTED_EMAIL]"))
    }

    // -------------------------------------------------------------------------
    // 3. LocalApiServerConfig (OFF default, 256-bit SecureRandom, constant-time auth)
    // -------------------------------------------------------------------------

    @Test
    fun localApiServerDefaultsOffAndLoopbackOnly() {
        assertFalse(LocalApiServerConfig.DEFAULT_ENABLED)
        assertFalse(LocalApiServerConfig.DEFAULT_LAN_ACCESS)
        assertFalse(HarmonyPreferences.DEFAULT_LOCAL_API_SERVER_ENABLED)
        val ui = HarmonyUiState()
        assertFalse(ui.localApiServerEnabled)
        assertFalse(ui.lanEnabled)

        val defaultCfg = LocalApiServerConfig()
        assertFalse(defaultCfg.enabled)
        assertFalse(defaultCfg.lanAccessEnabled)
        assertEquals("127.0.0.1", defaultCfg.effectiveBindHost)
        assertEquals("127.0.0.1", defaultCfg.advertiseHost)
        assertEquals("http://127.0.0.1:8080/v1", defaultCfg.baseUrl)
        assertEquals("", defaultCfg.effectiveServiceApiKey)
        assertNull(defaultCfg.persistentNotificationWarning)
        assertFalse("Disabled server must reject requests", LocalApiServerConfig.authorizeRequest(null, defaultCfg))

        val disabledWithStoredKey = LocalApiServerConfig(
            enabled = false,
            lanAccessEnabled = true,
            bearerToken = LocalApiServerConfig.generateBearerToken256(),
        )
        assertEquals("127.0.0.1", disabledWithStoredKey.effectiveBindHost)
        assertEquals("", disabledWithStoredKey.effectiveServiceApiKey)
    }

    @Test
    fun bearerTokenGenerationProvides256BitEntropyAndUniqueness() {
        val rng = SecureRandom()
        val hexTokens = (1..32).map { LocalApiServerConfig.generateBearerToken256(BearerTokenFormat.HEX, rng) }
        assertEquals(32, hexTokens.toSet().size)
        for (tok in hexTokens) {
            assertTrue(tok.startsWith(LocalApiServerConfig.TOKEN_PREFIX))
            assertEquals(LocalApiServerConfig.HEX_TOKEN_LENGTH, tok.length) // "hrm_" + 64 hex = 68 chars
            assertTrue(LocalApiServerConfig.isStrong256BitToken(tok))
            assertTrue(LocalApiServerConfig.isValidBearerToken(tok))
        }
        assertEquals("Bearer Token (256-bit)", formatBearerTokenBitLengthLabel("Bearer Token (128-bit)", hexTokens.first()))

        val b64Tokens = (1..16).map { LocalApiServerConfig.generateBearerToken256(BearerTokenFormat.BASE64_URL, rng) }
        assertEquals(16, b64Tokens.toSet().size)
        for (tok in b64Tokens) {
            assertEquals(LocalApiServerConfig.BASE64URL_TOKEN_LENGTH, tok.length) // "hrm_" + 43 base64url = 47 chars
            assertTrue(LocalApiServerConfig.isStrong256BitToken(tok))
            assertTrue(LocalApiServerConfig.isValidBearerToken(tok))
        }
        assertEquals("Bearer Token (256-bit)", formatBearerTokenBitLengthLabel("Bearer Token (128-bit)", b64Tokens.first()))

        // HarmonyPreferences.generateApiKey() now yields 256-bit tokens
        val prefKey = HarmonyPreferences.generateApiKey()
        assertTrue(LocalApiServerConfig.isStrong256BitToken(prefKey))
    }

    @Test
    fun constantTimeAuthEnforcesExactMatchAndLanUrlCurlAndWarningFormatCleanly() {
        val token = LocalApiServerConfig.generateBearerToken256()
        val flippedLast = token.dropLast(1) + if (token.last() == 'a') 'b' else 'a'

        assertTrue(LocalApiServerConfig.constantTimeEquals(token, token))
        assertFalse(LocalApiServerConfig.constantTimeEquals(token, flippedLast))
        assertFalse(LocalApiServerConfig.constantTimeEquals(token, token.dropLast(1)))
        assertFalse(LocalApiServerConfig.constantTimeEquals("", ""))

        assertTrue(LocalApiServerConfig.verifyBearerHeader("Bearer $token", token))
        assertTrue(LocalApiServerConfig.verifyBearerHeader("bearer $token", token))
        assertFalse(LocalApiServerConfig.verifyBearerHeader("Bearer $flippedLast", token))
        assertFalse(LocalApiServerConfig.verifyBearerHeader("Basic $token", token))
        assertFalse(LocalApiServerConfig.verifyBearerHeader("Bearer $token extra", token))
        assertFalse(LocalApiServerConfig.verifyBearerHeader(null, token))
        assertFalse(LocalApiServerConfig.verifyBearerHeader("Bearer ", token))

        val testLanIp = listOf("203", "0", "113", "25").joinToString(".")
        val lanCfg = LocalApiServerConfig(
            enabled = true,
            lanAccessEnabled = true,
            port = 8443,
            bearerToken = token,
            lanIpv4 = testLanIp,
            modelId = "qwen4-35b-a3b",
        )
        assertEquals("0.0.0.0", lanCfg.effectiveBindHost)
        assertEquals(testLanIp, lanCfg.advertiseHost)
        assertEquals("http://$testLanIp:8443/v1", lanCfg.baseUrl)
        assertEquals("http://$testLanIp:8443/v1/chat/completions", lanCfg.chatCompletionsUrl)
        assertTrue(lanCfg.isLanReady)
        assertTrue(LocalApiServerConfig.authorizeRequest("Bearer $token", lanCfg))
        assertFalse(LocalApiServerConfig.authorizeRequest("Bearer $flippedLast", lanCfg))
        assertFalse(LocalApiServerConfig.authorizeRequest(null, lanCfg))

        // Persistent LAN notification warning
        val warn = lanCfg.persistentNotificationWarning
        assertNotNull(warn)
        assertTrue(warn!!.contains("http://$testLanIp:8443/v1"))
        assertTrue(warn.contains("Bearer auth active"))
        assertNull(LocalApiServerConfig.formatLanNotificationWarning("127.0.0.1", testLanIp, 8443))

        // Safe placeholder curl by default, opt-in live key when requested
        val safeCurl = LocalApiServerConfig.buildCurlExample(lanCfg, includeLiveToken = false)
        assertTrue(safeCurl.contains("http://$testLanIp:8443/v1/chat/completions"))
        assertTrue(safeCurl.contains(LocalApiSnippetBuilder.SAFE_API_KEY_PLACEHOLDER))
        assertFalse(safeCurl.contains(token))

        val liveCurl = LocalApiServerConfig.buildCurlExample(lanCfg, includeLiveToken = true)
        assertTrue(liveCurl.contains("Authorization: Bearer $token"))

        // q4-npu --serve CLI args wiring
        val args = LocalApiServerConfig.buildServeArgs(lanCfg, "model.q4rm", "tok.q4t")
        assertTrue(args.contains("--serve"))
        assertEquals("0.0.0.0", args[args.indexOf("--host") + 1])
        assertEquals("8443", args[args.indexOf("--port") + 1])
        assertEquals(token, args[args.indexOf("--api-key") + 1])

        // LAN without key MUST fail closed
        val badLan = lanCfg.copy(bearerToken = "")
        assertFalse(badLan.isLanReady)
        assertNotNull(LocalApiServerConfig.validateForStart(badLan))
        assertFalse(LocalApiServerConfig.authorizeRequest("Bearer anything", badLan))
    }

    // -------------------------------------------------------------------------
    // 4. LiveCanvasSheet & LiveCanvasSandboxPolicy (HTML/SVG, RTL, 403 blocker)
    // -------------------------------------------------------------------------

    @Test
    fun liveCanvasDetectsHtmlSvgSupportsArabicRtlThemeAndHardBlocksExternalUrls() {
        val md = """
            إليك بطاقة تفاعلية:

            ```html
            <h1>مرحباً بالعالم</h1>
            <meta http-equiv="refresh" content="0;url=https://evil.example/steal">
            <base href="https://evil.example/">
            <p>معاينة محلية بالكامل</p>
            ```

            ```svg
            <svg viewBox="0 0 100 100"><text x="10" y="50">العربية</text></svg>
            ```

            ```kotlin
            fun ignored() = 42
            ```
        """.trimIndent()

        val blocks = LiveCanvasSandboxPolicy.detectCanvasBlocks(md)
        assertEquals(2, blocks.size)
        assertEquals(LiveCanvasBlock.Kind.HTML, blocks[0].kind)
        assertTrue(blocks[0].isRtl)
        assertEquals(LiveCanvasBlock.Kind.SVG, blocks[1].kind)
        assertTrue(blocks[1].isRtl)

        val darkHtmlDoc = LiveCanvasSandboxPolicy.buildSandboxedDocument(blocks[0], isDarkTheme = true)
        assertTrue(darkHtmlDoc.contains("dir=\"rtl\""))
        assertTrue(darkHtmlDoc.contains("lang=\"ar\""))
        assertTrue(darkHtmlDoc.contains("color-scheme: dark"))
        assertTrue(darkHtmlDoc.contains(LiveCanvasSandboxPolicy.STRICT_OFFLINE_CSP))
        assertFalse("Meta refresh redirect must be stripped", darkHtmlDoc.contains("http-equiv=\"refresh\""))
        assertFalse("External <base> hijack must be stripped", darkHtmlDoc.contains("<base "))

        val lightSvgDoc = LiveCanvasSandboxPolicy.buildSandboxedDocument(blocks[1], isDarkTheme = false)
        assertTrue(lightSvgDoc.contains("dir=\"rtl\""))
        assertTrue(lightSvgDoc.contains("#FFFFFF"))
        assertTrue(lightSvgDoc.contains(LiveCanvasSandboxPolicy.STRICT_OFFLINE_CSP))

        // Unicode 14.0 Arabic Extended-B detection
        assertTrue(LiveCanvasSandboxPolicy.containsArabicScript("\u0870"))

        // fromWebArtifact preserves Arabic fragments unwrapped -> <html lang="ar" dir="rtl"> + stitched CSS/JS
        val arArt = com.harmony.qwen4.ui.WebArtifact(
            kind = com.harmony.qwen4.ui.WebArtifact.Kind.HTML,
            title = "بطاقة عربية",
            htmlBody = "<h1>مرحباً</h1>",
            stitchedCss = "h1 { color: teal; }",
            stitchedJs = "console.log('ok');",
        )
        val arCanvas = LiveCanvasSandboxPolicy.fromWebArtifact(arArt)
        assertNotNull(arCanvas)
        val arDoc = LiveCanvasSandboxPolicy.buildSandboxedDocument(arCanvas!!, isDarkTheme = true)
        assertTrue(arDoc.contains("""<html lang="ar" dir="rtl">"""))
        assertFalse("Arabic fragment must NOT retain boilerplate lang=\"en\"", arDoc.contains("""lang="en""""))
        assertTrue(arDoc.contains("h1 { color: teal; }"))
        assertTrue(arDoc.contains("console.log('ok');"))

        // Comment-guarded full document: ignores <!-- <html> --> and updates real <html lang="en"> -> lang="ar" dir="rtl"
        val commentedFull = LiveCanvasBlock(
            kind = LiveCanvasBlock.Kind.HTML,
            title = "Commented",
            source = """<!-- <html lang="fr"> --><!DOCTYPE html><html lang="en"><body><p>السلام عليكم</p></body></html>""",
            isRtl = true,
        )
        val commentedDoc = LiveCanvasSandboxPolicy.buildSandboxedDocument(commentedFull, isDarkTheme = true)
        assertTrue(commentedDoc.contains("""<!-- <html lang="fr"> -->"""))
        assertTrue(commentedDoc.contains("""<html dir="rtl" lang="ar">"""))
        assertTrue(commentedDoc.contains(LiveCanvasSandboxPolicy.ERROR_CONSOLE_PREFIX))

        // Hard URL blocker rules (0 bytes egress)
        assertTrue(LiveCanvasSandboxPolicy.isAllowedUrl(LiveCanvasSandboxPolicy.BASE_URL))
        assertTrue(LiveCanvasSandboxPolicy.isAllowedUrl("data:image/svg+xml;base64,PHN2Zz4="))
        assertTrue(LiveCanvasSandboxPolicy.isAllowedUrl("blob:https://harmony.local/canvas-1"))

        val blockedUrls = listOf(
            "http://example.com/pixel.gif",
            "https://example.com/api",
            "https://harmony.local/exfil?q=1",
            "file:///etc/hosts",
            "content://com.harmony.qwen4.fileprovider/exports/x.html",
            "intent://evil/#Intent;end",
            "ws://example.com/socket",
            "wss://example.com/socket",
            "ftp://example.com/file",
            "javascript:alert(1)",
            "",
        )
        for (u in blockedUrls) {
            assertFalse("URL MUST be hard-blocked: '$u'", LiveCanvasSandboxPolicy.isAllowedUrl(u))
        }

        // Static security & lifecycle lock verification on LiveCanvasSheet.kt
        val sheetSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveCanvasSheet.kt").readText()
        val requiredLocks = listOf(
            "javaScriptEnabled = true",
            "allowFileAccess = false",
            "allowContentAccess = false",
            "allowFileAccessFromFileURLs = false",
            "allowUniversalAccessFromFileURLs = false",
            "domStorageEnabled = false",
            "databaseEnabled = false",
            "blockNetworkLoads = true",
            "override fun shouldOverrideUrlLoading(",
            "override fun shouldInterceptRequest(",
            "BLOCKED_HTTP_STATUS: Int = 403",
            "ByteArrayInputStream(ByteArray(0))",
            "Handler(Looper.getMainLooper())",
            "onRelease = {",
            "DisposableEffect(block, renderGeneration, showCode, isDark)",
            "CookieManager.getInstance().removeAllCookies(null)",
            "WebStorage.getInstance().deleteAllData()",
            "shareArtifactExternally(",
            "ActivityResultContracts.CreateDocument(",
            "onAskQwenToFix(",
        )
        for (lock in requiredLocks) {
            assertTrue("LiveCanvasSheet.kt must enforce '$lock'", sheetSrc.contains(lock))
        }
        assertFalse(sheetSrc.contains("addJavascriptInterface"))
    }

    // -------------------------------------------------------------------------
    // 5. SafeAndroidIntents (All 5 tools + ACTION_SENDTO & zero-a11y safety)
    // -------------------------------------------------------------------------

    @Test
    fun safeAndroidIntentsCoversAllFiveToolsWithUserConfirmationAndZeroSilentActions() {
        val installed = listOf(
            LaunchableAppEntry("com.google.android.deskclock", "Clock"),
            LaunchableAppEntry("com.google.android.calculator", "Calculator"),
            LaunchableAppEntry("com.google.android.calendar", "Calendar"),
        )
        val executedSpecs = mutableListOf<SafeIntentSpec>()
        val exec: (SafeIntentSpec) -> Boolean = { spec ->
            executedSpecs += spec
            true
        }

        // 1. open_app by label & by package + rejection of shell injection
        val openByLabel = SafeAndroidIntents.dispatchToolCall(
            "open_app",
            """{"app_name":"Calculator"}""",
            installedApps = installed,
            executor = exec,
        )
        assertTrue(openByLabel.ok)
        val openLabelSpec = requireNotNull(openByLabel.spec)
        assertEquals("com.google.android.calculator", openLabelSpec.targetPackage)
        assertEquals(SafeAndroidIntents.ACTION_LAUNCH_PACKAGE_SAFE, openLabelSpec.action)

        val openByPkg = SafeAndroidIntents.buildOpenAppSpec(
            packageName = "com.google.android.deskclock",
            installedApps = installed,
        )
        assertTrue(openByPkg.ok)
        assertEquals("com.google.android.deskclock", requireNotNull(openByPkg.spec).targetPackage)

        val openInjected = SafeAndroidIntents.buildOpenAppSpec(
            packageName = "com.evil; rm -rf /",
            installedApps = installed,
        )
        assertFalse(openInjected.ok)

        // 2. set_timer (EXTRA_SKIP_UI = false)
        val timer = SafeAndroidIntents.dispatchToolCall(
            "set_timer",
            """{"seconds":300,"label":"Steep tea"}""",
            executor = exec,
        )
        assertTrue(timer.ok)
        val timerSpec = requireNotNull(timer.spec)
        assertEquals(SafeAndroidIntents.ACTION_SET_TIMER_SAFE, timerSpec.action)
        assertEquals(300, timerSpec.extras[SafeAndroidIntents.EXTRA_LENGTH_SAFE])
        assertEquals(false, timerSpec.extras[SafeAndroidIntents.EXTRA_SKIP_UI_SAFE])
        assertEquals("Steep tea", timerSpec.extras[SafeAndroidIntents.EXTRA_MESSAGE_SAFE])
        assertFalse(SafeAndroidIntents.buildSetTimerSpec(0).ok)

        // 3. set_alarm (EXTRA_SKIP_UI = false)
        val alarm = SafeAndroidIntents.dispatchToolCall(
            "set_alarm",
            """{"hour":6,"minute":30,"label":"Fajr","days":[${Calendar.MONDAY},${Calendar.WEDNESDAY}]}""",
            executor = exec,
        )
        assertTrue(alarm.ok)
        val alarmSpec = requireNotNull(alarm.spec)
        assertEquals(SafeAndroidIntents.ACTION_SET_ALARM_SAFE, alarmSpec.action)
        assertEquals(6, alarmSpec.extras[SafeAndroidIntents.EXTRA_HOUR_SAFE])
        assertEquals(30, alarmSpec.extras[SafeAndroidIntents.EXTRA_MINUTES_SAFE])
        assertEquals(false, alarmSpec.extras[SafeAndroidIntents.EXTRA_SKIP_UI_SAFE])
        assertEquals("Fajr", alarmSpec.extras[SafeAndroidIntents.EXTRA_MESSAGE_SAFE])
        assertFalse(SafeAndroidIntents.buildSetAlarmSpec(25, 0).ok)
        assertFalse(SafeAndroidIntents.buildSetAlarmSpec(8, 60).ok)

        // 4. add_calendar_event (ACTION_INSERT + CalendarContract.Events.CONTENT_URI)
        val cal = SafeAndroidIntents.dispatchToolCall(
            "add_calendar_event",
            """{"title":"Design Review","description":"NPU status","location":"Room 2","begin_time_ms":1760000000000,"end_time_ms":1760003600000}""",
            executor = exec,
        )
        assertTrue(cal.ok)
        val calSpec = requireNotNull(cal.spec)
        assertEquals(SafeAndroidIntents.ACTION_INSERT_SAFE, calSpec.action)
        assertEquals(SafeAndroidIntents.CALENDAR_EVENTS_URI_SAFE, calSpec.dataUri)
        assertEquals("Design Review", calSpec.extras[SafeAndroidIntents.EXTRA_CALENDAR_TITLE_SAFE])
        assertEquals("Room 2", calSpec.extras[SafeAndroidIntents.EXTRA_CALENDAR_LOCATION_SAFE])
        assertFalse(SafeAndroidIntents.buildAddCalendarEventSpec(title = "   ").ok)
        assertFalse(SafeAndroidIntents.buildAddCalendarEventSpec(title = "Bad", beginTimeMs = 200L, endTimeMs = 100L).ok)

        // 5. draft_sms (STRICT ACTION_SENDTO smsto: — NEVER silent send! Rejects mid-+ and # fragment injection!)
        val sms = SafeAndroidIntents.dispatchToolCall(
            "draft_sms",
            """{"recipient":"+1 (555) 010-0199","body":"Running 5 minutes late"}""",
            executor = exec,
        )
        assertTrue(sms.ok)
        val smsSpec = requireNotNull(sms.spec)
        assertEquals(SafeAndroidIntents.ACTION_SENDTO_SAFE, smsSpec.action)
        assertEquals("smsto:+15550100199", smsSpec.dataUri)
        assertEquals("Running 5 minutes late", smsSpec.extras[SafeAndroidIntents.EXTRA_SMS_BODY])
        assertTrue(smsSpec.requiresUserConfirmation)
        assertFalse(SafeAndroidIntents.buildDraftSmsSpec("javascript:alert(1)", "hi").ok)
        assertFalse(SafeAndroidIntents.buildDraftSmsSpec("12+34+56", "hi").ok)
        assertFalse(SafeAndroidIntents.buildDraftSmsSpec("+1555#123", "hi").ok)
        assertFalse(SafeAndroidIntents.buildDraftSmsSpec("*99#", "hi").ok)
        assertFalse(SafeAndroidIntents.buildDraftSmsSpec("", "hi").ok)

        assertEquals(5, executedSpecs.size)
        assertEquals(5, SafeAndroidIntents.toolSchemas().length())

        // Static source audit: ZERO Accessibility, ZERO SmsManager, ZERO shell execution
        val src = resolveAppFile("src/main/java/com/harmony/qwen4/data/SafeAndroidIntents.kt").readText()
        assertTrue(src.contains("getLaunchIntentForPackage("))
        assertTrue(src.contains("Intent.ACTION_SENDTO"))
        assertTrue(src.contains("Uri.encode("))
        assertTrue(src.contains("AlarmClock.EXTRA_SKIP_UI, false"))
        assertFalse(src.contains("SmsManager"))
        assertFalse(src.contains("Runtime.getRuntime"))
        assertFalse(src.contains("ProcessBuilder"))
        assertFalse(src.contains("AccessibilityService"))
    }

    // -------------------------------------------------------------------------
    // 6. Developer Options Isolation & Android 16 Emulator Catch Regressions
    // -------------------------------------------------------------------------

    @Test
    fun developerOptionsWiringKeepsFiveItemSettingsCleanAndEmulatorCatchesFixed() {
        val screenSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ApiIntegrationsScreen.kt").readText()
        val normalStart = screenSrc.indexOf("fun ApiIntegrationsScreen(")
        val devStart = screenSrc.indexOf("fun DeveloperOptionsScreen(")
        val normalBody = screenSrc.substring(normalStart, devStart)
        val devBody = screenSrc.substring(devStart)

        for (devToken in listOf(
            "setLocalApiServerEnabled(",
            "strings.devDiagnosticsRunSiliconBtn",
            "runSiliconSanityCheck(",
            "LocalApiServerConfig.buildCurlExample(",
            "strings.devCopyCurlBtn",
        )) {
            assertFalse("Normal 5-item Settings must NOT contain '$devToken'", normalBody.contains(devToken))
            assertTrue("DeveloperOptionsScreen must contain '$devToken'", devBody.contains(devToken))
        }

        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("if (!(isInsufficientRam && !isDownloading))"))

        val liveTestSrc = resolveAppFile("src/androidTest/java/com/harmony/qwen4/LiveEngineInstrumentedTest.kt").readText()
        assertTrue(liveTestSrc.contains("Assume.assumeTrue("))
        assertTrue(liveTestSrc.contains("DspSkelExtractor.SupportTier.UNSUPPORTED"))

        val uiTestSrc = resolveAppFile("src/androidTest/java/com/harmony/qwen4/HarmonyUiInstrumentedTest.kt").readText()
        assertTrue(uiTestSrc.contains("""${'$'}{EnglishStrings.previewTag}, ${'$'}{EnglishStrings.answerStyleTitle}"""))
        assertTrue(uiTestSrc.contains("""assertEquals("4.3 GB", expectedSizeGb)"""))
        assertTrue(uiTestSrc.contains("""isolateLtr("+${'$'}expectedSizeGb")"""))
        assertFalse(uiTestSrc.contains("+16.1 GB"))

        // Live wiring verification for Local API reconfigure, buildStartConfig, and ViewModel cleanup
        val repoSrc = resolveAppFile("src/main/java/com/harmony/qwen4/models/ModelRepository.kt").readText()
        assertTrue(repoSrc.contains("localApiCfg.effectiveBindHost"))
        assertTrue(repoSrc.contains("localApiCfg.effectiveServiceApiKey"))
        assertTrue(repoSrc.contains("localApiServerEnabled = localApiCfg.enabled"))

        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(svcSrc.contains("ACTION_RECONFIGURE_LOCAL_API"))
        assertTrue(svcSrc.contains("handleReconfigureLocalApi("))
        assertTrue(svcSrc.contains("buildReconfigureLocalApiIntent("))
        assertTrue(svcSrc.contains("private suspend fun runEngineStartup("))
        val reconfigStart = svcSrc.indexOf("private fun handleReconfigureLocalApi(")
        val reconfigEnd = svcSrc.indexOf("private fun runIsolatedFastRpcProbe(")
        assertTrue(reconfigStart >= 0 && reconfigEnd > reconfigStart)
        val reconfigBody = svcSrc.substring(reconfigStart, reconfigEnd)
        assertTrue("Reconfigure must invoke runEngineStartup directly to avoid self-cancelling startJob", reconfigBody.contains("runEngineStartup(updatedStart)"))
        assertTrue("Reconfigure must cancelAndJoin prior startJob before rebinding", reconfigBody.contains("prevStartJob?.cancelAndJoin()"))
        assertFalse("Reconfigure MUST NOT call launchEngine() from inside startJob", reconfigBody.contains("launchEngine("))

        val vmSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyViewModel.kt").readText()
        assertTrue(vmSrc.contains("reconfigureRunningEngineLocalApi()"))
        assertTrue(vmSrc.contains("private fun effectiveLocalServiceApiKey("))
        assertTrue(vmSrc.contains("private fun effectiveLocalBindHost("))
        assertTrue(vmSrc.contains("siliconSanityJob?.cancel()"))
        assertTrue(vmSrc.contains("SiliconSanityCheck.shouldDeferAutoRun("))
        assertTrue(vmSrc.contains("SiliconSanityCheck.shouldLatchSessionAutoRun("))
    }
}
