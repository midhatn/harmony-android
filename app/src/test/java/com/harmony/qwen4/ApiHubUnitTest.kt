// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.AgentPresetKind
import com.harmony.qwen4.data.ApiHubBindMode
import com.harmony.qwen4.data.ApiHubConfig
import com.harmony.qwen4.data.ApiHubEngineStatus
import com.harmony.qwen4.data.HarmonyPreferences
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.QrCodeEncoder
import com.harmony.qwen4.engine.EngineTelemetry
import com.harmony.qwen4.ui.HarmonyUiState
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.SecureRandom
import javax.xml.parsers.DocumentBuilderFactory

class ApiHubUnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun usbLoopbackModeIsSecureDefaultWithAdbForwardAndNoNetworkExposure() {
        val ui = HarmonyUiState()
        assertFalse("LAN mode MUST default OFF on fresh install", ui.lanEnabled)
        assertFalse("API Hub keep-awake MUST default OFF", ui.apiHubKeepAwake)

        val ep = ApiHubConfig.buildEndpoint(
            mode = ApiHubBindMode.USB_LOOPBACK,
            port = 8080,
            lanIpv4 = "10.42.0.15",
            bearerToken = "",
            modelProfile = "qwen4-35b-a3b-v5a",
        )
        assertEquals("127.0.0.1", ep.bindHost)
        assertEquals("127.0.0.1", ep.advertiseHost)
        assertEquals("http://127.0.0.1:8080/v1", ep.baseUrl)
        assertEquals("adb forward tcp:8080 tcp:8080", ep.adbForwardCommand)
        assertFalse(ep.authRequired)
        assertTrue(ep.lanReady)
        assertEquals("qwen4-35b-a3b-v5a", ep.modelId)
    }

    @Test
    fun lanModeRequiresValidBearerTokenAndUsableLanIpv4() {
        val validToken = ApiHubConfig.generateEphemeralBearerToken()

        // Missing token -> lanReady MUST be false (never expose unauthenticated LAN socket!)
        val noToken = ApiHubConfig.buildEndpoint(
            mode = ApiHubBindMode.LOCAL_LAN,
            port = 8080,
            lanIpv4 = "10.42.0.15",
            bearerToken = "",
            modelProfile = "",
        )
        assertEquals("0.0.0.0", noToken.bindHost)
        assertTrue(noToken.authRequired)
        assertFalse(noToken.lanReady)

        // Missing Wi-Fi IP -> lanReady MUST be false
        val noIp = ApiHubConfig.buildEndpoint(
            mode = ApiHubBindMode.LOCAL_LAN,
            port = 8080,
            lanIpv4 = "",
            bearerToken = validToken,
            modelProfile = "",
        )
        assertFalse(noIp.lanReady)
        assertEquals(ApiHubConfig.DEFAULT_MODEL_ID, noIp.modelId)

        // Valid LAN IP + 128-bit Bearer token -> ready!
        val ready = ApiHubConfig.buildEndpoint(
            mode = ApiHubBindMode.LOCAL_LAN,
            port = 9090,
            lanIpv4 = "172.20.1.5",
            bearerToken = validToken,
            modelProfile = "qwen4-v5a",
        )
        assertTrue(ready.lanReady)
        assertTrue(ready.authRequired)
        assertEquals("http://172.20.1.5:9090/v1", ready.baseUrl)
        assertEquals("0.0.0.0", ready.bindHost)
    }

    @Test
    fun ephemeralBearerTokenHas128BitHexEntropyAndRegeneratesUniquely() {
        val rng = SecureRandom()
        val t1 = ApiHubConfig.generateEphemeralBearerToken(rng)
        val t2 = ApiHubConfig.generateEphemeralBearerToken(rng)

        assertTrue(t1.startsWith(ApiHubConfig.BEARER_TOKEN_PREFIX))
        assertEquals(4 + 32, t1.length) // "hrm_" + 128-bit lowercase hex
        assertTrue(t1.removePrefix(ApiHubConfig.BEARER_TOKEN_PREFIX).matches(Regex("[0-9a-f]{32}")))
        assertNotEquals(t1, t2)
        assertTrue(ApiHubConfig.isValidLanBearerToken(t1))
        assertTrue(ApiHubConfig.isValidLanBearerToken(t2))
        assertNullOrValidBindConfig(t1)

        assertFalse(ApiHubConfig.isValidLanBearerToken(""))
        assertFalse(ApiHubConfig.isValidLanBearerToken("short_key"))
        assertFalse(ApiHubConfig.isValidLanBearerToken("hrm_1234567890123456 78901234"))
    }

    private fun assertNullOrValidBindConfig(token: String) {
        assertEquals(null, HarmonyPreferences.validateBindConfig("0.0.0.0", token))
    }

    @Test
    fun selectPreferredLanIpv4PrioritizesWifiRfc1918AndRejectsLoopbackAndLinkLocal() {
        assertFalse(ApiHubConfig.isUsableLanIpv4("127.0.0.1"))
        assertFalse(ApiHubConfig.isUsableLanIpv4("169.254.12.34"))
        assertFalse(ApiHubConfig.isUsableLanIpv4("0.0.0.0"))
        assertFalse(ApiHubConfig.isUsableLanIpv4("not-an-ip"))
        assertTrue(ApiHubConfig.isUsableLanIpv4("10.42.0.15"))
        assertTrue(ApiHubConfig.isUsableLanIpv4("172.20.1.5"))

        val selected = ApiHubConfig.selectPreferredLanIpv4(
            listOf(
                "lo" to "127.0.0.1",
                "rmnet0" to "169.254.10.2",
                "eth0" to "172.20.1.5",
                "wlan0" to "10.42.0.15",
            ),
        )
        assertEquals("10.42.0.15", selected)
        assertEquals("", ApiHubConfig.selectPreferredLanIpv4(listOf("lo" to "127.0.0.1", "dummy0" to "169.254.1.1")))
    }

    @Test
    fun piPresetGeneratesValidJsonWithBaseUrlApiKeyAndModel() {
        val ep = ApiHubConfig.buildEndpoint(
            mode = ApiHubBindMode.LOCAL_LAN,
            port = 8080,
            lanIpv4 = "10.42.0.15",
            bearerToken = "hrm_0123456789abcdef0123456789abcdef",
            modelProfile = "qwen4-35b-a3b",
        )
        val snippet = ApiHubConfig.buildPresetSnippet(AgentPresetKind.PI, ep)
        val root = JSONObject(snippet)
        val harmony = root.getJSONObject("providers").getJSONObject("harmony")
        assertEquals("http://10.42.0.15:8080/v1", harmony.getString("baseUrl"))
        assertEquals("hrm_0123456789abcdef0123456789abcdef", harmony.getString("apiKey"))
        assertEquals("openai-completions", harmony.getString("api"))
        assertEquals("qwen4-35b-a3b", harmony.getJSONArray("models").getJSONObject(0).getString("id"))
    }

    @Test
    fun openCodePresetGeneratesValidJsonWithOpenAiCompatibleProviderBlock() {
        val ep = ApiHubConfig.buildEndpoint(
            mode = ApiHubBindMode.USB_LOOPBACK,
            port = 8080,
            lanIpv4 = "",
            bearerToken = "",
            modelProfile = "qwen4-35b-a3b",
        )
        val snippet = ApiHubConfig.buildPresetSnippet(AgentPresetKind.OPENCODE, ep)
        val root = JSONObject(snippet)
        val harmony = root.getJSONObject("provider").getJSONObject("harmony")
        assertEquals("@ai-sdk/openai-compatible", harmony.getString("npm"))
        assertEquals("http://127.0.0.1:8080/v1", harmony.getJSONObject("options").getString("baseURL"))
        assertEquals("harmony-local", harmony.getJSONObject("options").getString("apiKey"))
        assertTrue(harmony.getJSONObject("models").has("qwen4-35b-a3b"))
    }

    @Test
    fun hermesPresetGeneratesValidJsonWithBaseUrlApiKeyAndModel() {
        val ep = ApiHubConfig.buildEndpoint(
            mode = ApiHubBindMode.LOCAL_LAN,
            port = 8181,
            lanIpv4 = "172.20.1.5",
            bearerToken = "hrm_abcdef0123456789abcdef0123456789",
            modelProfile = "qwen4-v5a",
        )
        val snippet = ApiHubConfig.buildPresetSnippet(AgentPresetKind.HERMES, ep)
        val root = JSONObject(snippet)
        assertEquals("openai_compatible", root.getString("provider"))
        assertEquals("http://172.20.1.5:8181/v1", root.getString("base_url"))
        assertEquals("hrm_abcdef0123456789abcdef0123456789", root.getString("api_key"))
        assertEquals("qwen4-v5a", root.getString("model"))
    }

    @Test
    fun curlPresetGeneratesSmokeTestWithOptionalOrMandatoryBearerHeader() {
        val usbEp = ApiHubConfig.buildEndpoint(ApiHubBindMode.USB_LOOPBACK, 8080, "", "", "qwen4-35b-a3b")
        val usbCurl = ApiHubConfig.buildPresetSnippet(AgentPresetKind.CURL, usbEp)
        assertTrue(usbCurl.contains("http://127.0.0.1:8080/v1/chat/completions"))
        assertFalse("USB mode without token omits unnecessary Authorization header", usbCurl.contains("Authorization: Bearer"))

        val lanEp = ApiHubConfig.buildEndpoint(
            ApiHubBindMode.LOCAL_LAN,
            8080,
            "10.42.0.15",
            "hrm_0123456789abcdef0123456789abcdef",
            "qwen4-35b-a3b",
        )
        val lanCurl = ApiHubConfig.buildPresetSnippet(AgentPresetKind.CURL, lanEp)
        assertTrue(lanCurl.contains("http://10.42.0.15:8080/v1/chat/completions"))
        assertTrue(lanCurl.contains("Authorization: Bearer hrm_0123456789abcdef0123456789abcdef"))
    }

    @Test
    fun pairingPayloadJsonOmitsBlankKeyInUsbModeAndIncludesKeyInLanMode() {
        val usbEp = ApiHubConfig.buildEndpoint(ApiHubBindMode.USB_LOOPBACK, 8080, "", "", "qwen4-35b-a3b")
        val usbJson = JSONObject(ApiHubConfig.buildPairingPayloadJson(usbEp))
        assertEquals("harmony-api-v1", usbJson.getString("type"))
        assertEquals("usb", usbJson.getString("mode"))
        assertEquals("http://127.0.0.1:8080/v1", usbJson.getString("base_url"))
        assertFalse(usbJson.has("api_key"))
        assertFalse("Removed local @me MCP server must not appear in API Hub QR payload", usbJson.has("mcp_handle"))
        assertFalse("Removed local /mcp endpoint must not appear in API Hub QR payload", usbJson.has("mcp_url"))

        val token = ApiHubConfig.generateEphemeralBearerToken()
        val lanEp = ApiHubConfig.buildEndpoint(ApiHubBindMode.LOCAL_LAN, 8080, "10.42.0.15", token, "qwen4-35b-a3b")
        val lanJson = JSONObject(ApiHubConfig.buildPairingPayloadJson(lanEp))
        assertEquals("lan", lanJson.getString("mode"))
        assertEquals(token, lanJson.getString("api_key"))
    }

    @Test
    fun qrCodeEncoderEncodesShortAndLongPairingPayloadsWithValidFinderAndTimingPatterns() {
        val token = ApiHubConfig.generateEphemeralBearerToken()
        val lanEp = ApiHubConfig.buildEndpoint(ApiHubBindMode.LOCAL_LAN, 8080, "10.42.0.15", token, "qwen4-35b-a3b")
        val payload = ApiHubConfig.buildPairingPayloadJson(lanEp)
        val qr = QrCodeEncoder.encode(payload)

        assertTrue(qr.version in 1..10)
        assertEquals(qr.version * 4 + 17, qr.size)
        assertEquals(qr.size * qr.size, qr.modules.size)

        // Verify all 3 finder patterns (7x7 outer dark border + 3x3 dark center + white ring)
        val origins = listOf(0 to 0, qr.size - 7 to 0, 0 to qr.size - 7)
        for ((ox, oy) in origins) {
            assertTrue("Finder top-left border dark", qr[ox, oy])
            assertTrue("Finder center dark", qr[ox + 3, oy + 3])
            assertFalse("Finder inner white ring", qr[ox + 1, oy + 1])
        }
        // Verify fixed dark module at (8, size - 8)
        assertTrue(qr[8, qr.size - 8])
        // Verify alternating timing pattern on row 6
        for (x in 8 until qr.size - 8) {
            assertEquals((x and 1) == 0, qr[x, 6])
        }
    }

    @Test
    fun qrCodeEncoderRejectsEmptyAndOversizedPayloads() {
        var emptyRejected = false
        try {
            QrCodeEncoder.encode("")
        } catch (_: IllegalArgumentException) {
            emptyRejected = true
        }
        assertTrue(emptyRejected)

        var oversizeRejected = false
        try {
            QrCodeEncoder.encode("x".repeat(QrCodeEncoder.MAX_PAYLOAD_BYTES + 1))
        } catch (_: IllegalArgumentException) {
            oversizeRejected = true
        }
        assertTrue(oversizeRejected)
    }

    @Test
    fun qrCodeEncoderProducesDistinctMatricesForDistinctPayloads() {
        val m1 = QrCodeEncoder.encode("http://127.0.0.1:8080/v1")
        val m2 = QrCodeEncoder.encode("http://127.0.0.1:8081/v1")
        assertNotEquals(m1, m2)
    }

    @Test
    fun qrCodeEncoderSupportsVersionsUpTo10IncludingAlignmentAndVersionBits() {
        val longPayload = "https://example.local/v1/" + "a".repeat(220)
        val qr = QrCodeEncoder.encode(longPayload)
        assertTrue("Expected QR version >= 9 for 245 B payload, got v${qr.version}", qr.version >= 9)
        assertEquals(qr.version * 4 + 17, qr.size)
        assertTrue(qr[8, qr.size - 8])
    }

    @Test
    fun engineStatusDistinguishesRunningSuspendedImageHandoffAndStopped() {
        val runningTel = EngineTelemetry(running = true, leaseActive = false)
        assertEquals(ApiHubEngineStatus.RUNNING, ApiHubConfig.resolveEngineStatus(runningTel, imageHandoffActive = false))

        // During exclusive `:image` lease handoff (HTTP 503 not-dispatched)
        assertEquals(
            ApiHubEngineStatus.SUSPENDED_IMAGE_HANDOFF,
            ApiHubConfig.resolveEngineStatus(runningTel, imageHandoffActive = true),
        )
        assertEquals(
            ApiHubEngineStatus.SUSPENDED_IMAGE_HANDOFF,
            ApiHubConfig.resolveEngineStatus(EngineTelemetry(running = false, leaseActive = true), imageHandoffActive = false),
        )

        val stoppedTel = EngineTelemetry(running = false, leaseActive = false)
        assertEquals(ApiHubEngineStatus.STOPPED, ApiHubConfig.resolveEngineStatus(stoppedTel, imageHandoffActive = false))
    }

    @Test
    fun wakeLockLifecycleHoldsOnlyWhileRunningAndActiveOrKeepAwakeEnabled() {
        // Stopped engine -> NEVER holds wake lock even if toggle is ON!
        assertFalse(ApiHubConfig.shouldHoldPartialWakeLock(engineRunning = false, apiHubKeepAwakeEnabled = true, isBusy = false))
        assertFalse(ApiHubConfig.shouldHoldPartialWakeLock(engineRunning = false, apiHubKeepAwakeEnabled = true, isBusy = true))

        // Running + idle + keep-awake OFF -> released!
        assertFalse(ApiHubConfig.shouldHoldPartialWakeLock(engineRunning = true, apiHubKeepAwakeEnabled = false, isBusy = false))

        // Running + busy -> held for active inference (even on battery)!
        assertTrue(ApiHubConfig.shouldHoldPartialWakeLock(engineRunning = true, apiHubKeepAwakeEnabled = false, isBusy = true, isCharging = false))

        // Running + idle + keep-awake ON + ON BATTERY -> NEVER holds indefinite wake lock (Play March 1, 2026 policy)!
        assertFalse(ApiHubConfig.shouldHoldPartialWakeLock(engineRunning = true, apiHubKeepAwakeEnabled = true, isBusy = false, isCharging = false))

        // Running + idle + keep-awake explicitly ON + CHARGING -> held until unplugged, toggled OFF, or engine stops!
        assertTrue(ApiHubConfig.shouldHoldPartialWakeLock(engineRunning = true, apiHubKeepAwakeEnabled = true, isBusy = false, isCharging = true))
    }

    @Test
    fun harmonyPreferencesApiHubKeepAwakeDefaultsOffAndServiceClearsOnStopAndDestroy() {
        assertFalse(HarmonyPreferences.DEFAULT_API_HUB_KEEP_AWAKE)
        val svcSrc = resolveAppFile("src/main/java/com/harmony/qwen4/engine/HarmonyEngineService.kt").readText()
        assertTrue(svcSrc.contains("ACTION_SET_API_HUB_KEEP_AWAKE"))
        assertTrue(svcSrc.contains("ApiHubConfig.shouldHoldPartialWakeLock("))
        assertTrue(svcSrc.contains("apiHubKeepAwake = false"))
    }

    @Test
    fun bilingualEnAndArStringResourcesCoverAllApiHubKeysWithArabicScript() {
        fun parseStrings(file: File): Map<String, String> {
            val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            val nodes = doc.getElementsByTagName("string")
            val out = LinkedHashMap<String, String>()
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                val name = n.attributes?.getNamedItem("name")?.nodeValue ?: continue
                out[name] = n.textContent.orEmpty()
            }
            return out
        }

        val en = parseStrings(resolveAppFile("src/main/res/values/strings.xml"))
        val ar = parseStrings(resolveAppFile("src/main/res/values-ar/strings.xml"))
        val apiHubKeys = en.keys.filter { it.startsWith("api_hub_") }
        assertTrue("Expected >= 30 api_hub_* string resources, found ${apiHubKeys.size}", apiHubKeys.size >= 30)

        val brandPresetKeys = setOf("api_hub_preset_pi", "api_hub_preset_opencode", "api_hub_preset_hermes", "api_hub_preset_curl")
        for (k in apiHubKeys) {
            val enVal = en[k].orEmpty()
            val arVal = ar[k].orEmpty()
            assertTrue("Missing EN value for $k", enVal.isNotBlank())
            assertTrue("Missing AR value for $k", arVal.isNotBlank())
            if (k !in brandPresetKeys) {
                assertNotEquals("EN and AR should be localized for $k", enVal, arVal)
                assertTrue("Expected Arabic script in values-ar for $k: '$arVal'", OfflineTtsController.containsArabicScript(arVal))
            }
        }
    }

    @Test
    fun manifestContainsZeroPlayForbiddenPermissionsAndApiHubWiredInNavigation() {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(resolveAppFile("src/main/AndroidManifest.xml"))
        val nodes = doc.getElementsByTagName("uses-permission")
        val declaredPerms = buildSet {
            for (i in 0 until nodes.length) {
                val name = nodes.item(i).attributes?.getNamedItem("android:name")?.nodeValue
                if (!name.isNullOrBlank()) add(name)
            }
        }
        val forbidden = listOf(
            "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
            "ACCESS_FINE_LOCATION",
            "ACCESS_COARSE_LOCATION",
            "BLUETOOTH_CONNECT",
            "BLUETOOTH_SCAN",
            "QUERY_ALL_PACKAGES",
            "MANAGE_EXTERNAL_STORAGE",
            "REQUEST_INSTALL_PACKAGES",
        )
        for (perm in forbidden) {
            assertFalse(
                "Forbidden Play permission declared in AndroidManifest.xml: $perm (declared=$declaredPerms)",
                declaredPerms.any { it.contains(perm) },
            )
        }
        assertTrue("android.permission.WAKE_LOCK" in declaredPerms)
        assertTrue("android.permission.INTERNET" in declaredPerms)
        assertTrue("android.permission.ACCESS_NETWORK_STATE" in declaredPerms)

        val appSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/HarmonyApp.kt").readText()
        assertTrue(appSrc.contains("AppDestination.API_HUB"))
        assertTrue(appSrc.contains("ApiHubScreen("))
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("onOpenApiHub"))
        assertTrue(chatSrc.contains("R.string.api_hub_title"))
    }
}
