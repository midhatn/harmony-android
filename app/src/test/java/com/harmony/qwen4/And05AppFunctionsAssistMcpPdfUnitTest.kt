// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.appfunctions.HarmonyAppFunctionId
import com.harmony.qwen4.appfunctions.HarmonyAppFunctionRequest
import com.harmony.qwen4.appfunctions.HarmonyAppFunctionResult
import com.harmony.qwen4.appfunctions.HarmonyAppFunctionsRegistry
import com.harmony.qwen4.appfunctions.HarmonyAppFunctionsService
import com.harmony.qwen4.data.IncomingIntentParser
import com.harmony.qwen4.data.ParsedIncomingEntry
import com.harmony.qwen4.mcp.HarmonyMcpToolHost
import com.harmony.qwen4.mcp.McpContentBlock
import com.harmony.qwen4.mcp.McpLocalServerHandler
import com.harmony.qwen4.mcp.McpToolCallResult
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier
import java.util.Base64

/**
 * Comprehensive verification for `#1720` (`AND-05` Part A — Play-Safe):
 * 1. Android 16/17 `AppFunctions` registry, JSON schema validation, consent gate, secret redaction & service bridge
 * 2. Play-safe `ROLE_ASSISTANT` (`ACTION_ASSIST`) intent handling with 0 extra manifest permissions
 * 3. `@me` `/mcp` 7 local phone-control tools with explicit confirmation + secret redaction + URL safety
 * 4. `waraqa#26` Searchable Arabic PDF JNI signature, graceful missing-symbol guard, session export & UI wiring
 */
class And05AppFunctionsAssistMcpPdfUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @After
    fun tearDown() {
        HarmonyAppFunctionsService.unregisterRuntimeHost()
    }

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun appFunctionsRegistryExposesAll5SchemasValidatesArgsAndEnforcesConsent(): Unit = runBlocking {
        val ids = HarmonyAppFunctionsRegistry.schemas.map { it.id.wireId }
        assertEquals(
            listOf("ask_harmony", "ocr_arabic_document", "generate_image", "summarize_note", "voice_brief"),
            ids,
        )

        // Exported metadata JSON is well-formed and complete
        val meta = JSONObject(HarmonyAppFunctionsRegistry.exportManifestMetadataJson())
        assertEquals(5, meta.getInt("function_count"))
        assertEquals(HarmonyAppFunctionsRegistry.NAMESPACE, meta.getString("namespace"))

        // Schema validation rejects missing required fields, unexpected params, enum mismatch, and int bounds
        assertFalse(HarmonyAppFunctionsRegistry.validateArguments("ask_harmony", "{}").valid)
        assertFalse(HarmonyAppFunctionsRegistry.validateArguments("ask_harmony", """{"prompt":"hi","evil":1}""").valid)
        assertFalse(HarmonyAppFunctionsRegistry.validateArguments("ask_harmony", """{"prompt":"hi","reasoning_effort":"ultra"}""").valid)
        assertFalse(HarmonyAppFunctionsRegistry.validateArguments("summarize_note", """{"text":"abc","bullet_count":99}""").valid)

        // Valid args pass with invisible BiDi/Cf characters stripped
        val valid = HarmonyAppFunctionsRegistry.validateArguments(
            "ask_harmony",
            """{"prompt":"Hello\u200B world","reasoning_effort":"HIGH","max_tokens":512}""",
        )
        assertTrue(valid.valid)
        assertEquals("Hello world", valid.sanitizedArgs.getString("prompt"))
        assertEquals("high", valid.sanitizedArgs.getString("reasoning_effort"))
        assertEquals(512, valid.sanitizedArgs.getInt("max_tokens"))

        // Service runtime dispatch enforces explicit consent for sensitive/side-effect AppFunctions
        HarmonyAppFunctionsService.registerRuntimeHost(enabledCheck = { true }) { fnId, args, _ ->
            HarmonyAppFunctionResult(
                ok = true,
                functionId = fnId.wireId,
                outputText = "ok:${fnId.wireId}:${args.optString("prompt", args.optString("topic"))} token=hrm_1234567890abcdef12345678",
            )
        }

        // Read-only ask_harmony succeeds and redacts secrets from output
        val askRes = HarmonyAppFunctionsService.execute(
            HarmonyAppFunctionRequest(
                functionId = "ask_harmony",
                argumentsJson = """{"prompt":"Explain Hexagon HVX"}""",
                callerPackage = "com.android.systemui",
                explicitUserConsentGranted = false,
            ),
        )
        assertTrue(askRes.ok)
        assertTrue(askRes.outputText.contains("[REDACTED_HARMONY_KEY]"))
        assertFalse(askRes.outputText.contains("hrm_1234567890abcdef12345678"))

        // Side-effect generate_image fails closed without explicit user consent
        val blockedImg = HarmonyAppFunctionsService.execute(
            HarmonyAppFunctionRequest(
                functionId = "generate_image",
                argumentsJson = """{"prompt":"Desert oasis at sunset","aspect_ratio":"16:9"}""",
                explicitUserConsentGranted = false,
            ),
        )
        assertFalse(blockedImg.ok)
        assertTrue(blockedImg.consentRequired)
        assertEquals("consent_required", blockedImg.errorCode)

        // With explicit user consent, generate_image executes cleanly
        val allowedImg = HarmonyAppFunctionsService.execute(
            HarmonyAppFunctionRequest(
                functionId = "generate_image",
                argumentsJson = """{"prompt":"Desert oasis at sunset","aspect_ratio":"16:9"}""",
                explicitUserConsentGranted = true,
            ),
        )
        assertTrue(allowedImg.ok)
        assertFalse(allowedImg.consentRequired)

        // API 36 compat helper
        assertTrue(HarmonyAppFunctionsService.isPlatformAppFunctionsAvailable(36))
        assertFalse(HarmonyAppFunctionsService.isPlatformAppFunctionsAvailable(35))
        assertEquals(HarmonyAppFunctionId.VOICE_BRIEF, HarmonyAppFunctionId.fromWireId("voice_brief"))
    }

    @Test
    fun assistIntentParserAndMainManifestSupportRoleAssistantWithZeroExtraPermissions() {
        val parsedQuery = IncomingIntentParser.parse(
            action = "android.intent.action.ASSIST",
            mimeType = null,
            extraText = "Summarize this screen\u202E",
            assistPackage = "com.example.browser",
        )
        assertTrue(parsedQuery is ParsedIncomingEntry.AssistEntry)
        val entry = parsedQuery as ParsedIncomingEntry.AssistEntry
        assertEquals("Summarize this screen", entry.queryText)
        assertEquals("com.example.browser", entry.assistPackage)
        assertFalse(entry.launchVoice)

        val parsedVoice = IncomingIntentParser.parse(
            action = "android.intent.action.ASSIST",
            mimeType = null,
            assistLaunchVoice = true,
        )
        assertTrue(parsedVoice is ParsedIncomingEntry.AssistEntry)
        assertTrue((parsedVoice as ParsedIncomingEntry.AssistEntry).launchVoice)

        // Manifest declares ACTION_ASSIST and HarmonyAppFunctionsService with ZERO extra <uses-permission>
        val mainManifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertTrue(mainManifest.contains("android.intent.action.ASSIST"))
        assertTrue(mainManifest.contains(".appfunctions.HarmonyAppFunctionsService"))
        assertTrue(mainManifest.contains("android.permission.BIND_APP_FUNCTION_SERVICE"))
        assertFalse(mainManifest.contains("FOREGROUND_SERVICE_MEDIA_PROJECTION"))
        assertFalse(mainManifest.contains("BIND_NOTIFICATION_LISTENER_SERVICE"))
        assertFalse(mainManifest.contains("AccessibilityService"))
    }

    @Test
    fun mcpLocalServerPhoneControlToolsEnforceConfirmationSecretRedactionAndSafeUrls(): Unit = runBlocking {
        val executed = mutableListOf<String>()
        val fakeHost = object : HarmonyMcpToolHost {
            override suspend fun harmonyChat(prompt: String, systemPrompt: String?, reasoningEffort: String?, maxTokens: Int?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyOcrArabic(imageBase64: String, autoOrient: Boolean) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyGenerateImage(prompt: String, aspectRatio: String?, qualityMode: String?) =
                McpToolCallResult(listOf(McpContentBlock.Text("ok")))
            override suspend fun harmonyStatus() =
                McpToolCallResult(listOf(McpContentBlock.Text("""{"running":true,"token":"hrm_abcdef1234567890abcdef12"}""")))
            override suspend fun phoneClipboardAction(action: String, text: String?): McpToolCallResult {
                executed += "clipboard:$action"
                return McpToolCallResult(listOf(McpContentBlock.Text("clip: Bearer eyJhbGciOiJIUzI1NiJ9.secretpayload")))
            }
            override suspend fun phoneSetTimerAlarm(kind: String, seconds: Int?, hour: Int?, minute: Int?, label: String?): McpToolCallResult {
                executed += "clock:$kind:$seconds:$hour:$minute"
                return McpToolCallResult(listOf(McpContentBlock.Text("timer set")))
            }
            override suspend fun phoneCreateNoteCalendar(kind: String, title: String, body: String?, startEpochMs: Long?, endEpochMs: Long?): McpToolCallResult {
                executed += "note_cal:$kind:$title"
                return McpToolCallResult(listOf(McpContentBlock.Text("created")))
            }
            override suspend fun phoneOpenAppOrUrl(url: String?, packageName: String?): McpToolCallResult {
                executed += "open:${url ?: packageName}"
                return McpToolCallResult(listOf(McpContentBlock.Text("opened")))
            }
            override suspend fun phoneShareContent(text: String, subject: String?, mimeType: String?): McpToolCallResult {
                executed += "share:$text"
                return McpToolCallResult(listOf(McpContentBlock.Text("shared")))
            }
            override suspend fun phoneOcrSearchablePdf(imageBase64: String, filename: String?): McpToolCallResult {
                executed += "ocr_pdf:$filename"
                return McpToolCallResult(listOf(McpContentBlock.Text("exported pdf")))
            }
        }

        // 0. When no localControlConfirmCallback is bound, mutating tools MUST fail closed even if caller sends confirmed=true!
        val noCallbackHandler = McpLocalServerHandler(host = fakeHost)
        val spoofedReq = """{"jsonrpc":"2.0","id":99,"method":"tools/call","params":{"name":"phone_clipboard_action","arguments":{"action":"read","confirmed":true}}}"""
        val spoofedResp = noCallbackHandler.handleHttpRequest("POST", "/mcp", mapOf("Host" to "127.0.0.1:8081"), spoofedReq)
        assertEquals(200, spoofedResp.statusCode)
        val spoofedResult = JSONObject(String(spoofedResp.bodyBytes, Charsets.UTF_8)).getJSONObject("result")
        assertTrue("Missing confirm callback MUST fail closed even with confirmed=true", spoofedResult.getBoolean("isError"))
        assertTrue(spoofedResult.toString().contains("confirmation_required"))
        assertTrue("Spoofed confirmed=true must never invoke host", executed.isEmpty())

        var userApproved = false
        val handler = McpLocalServerHandler(
            host = fakeHost,
            localControlConfirmCallback = { _, _ -> userApproved },
        )
        val advertised = handler.advertisedTools().map { it.name }
        assertTrue(advertised.containsAll(McpLocalServerHandler.PHONE_CONTROL_TOOL_NAMES))
        assertTrue(advertised.containsAll(McpLocalServerHandler.QURAN_TOOL_NAMES))
        assertEquals(McpLocalServerHandler.ALL_TOOL_NAMES.size, advertised.size)

        suspend fun callTool(name: String, argsJson: String): JSONObject {
            val req = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$argsJson}}"""
            val resp = handler.handleHttpRequest("POST", "/mcp", mapOf("Host" to "127.0.0.1:8081"), req)
            assertEquals(200, resp.statusCode)
            return JSONObject(String(resp.bodyBytes, Charsets.UTF_8)).getJSONObject("result")
        }

        // 1. Read-only phone_device_status works without confirmation and redacts secrets
        val statusRes = callTool("phone_device_status", "{}")
        assertFalse(statusRes.getBoolean("isError"))
        val statusText = statusRes.getJSONArray("content").getJSONObject(0).getString("text")
        assertTrue(statusText.contains("[REDACTED_HARMONY_KEY]"))
        assertFalse(statusText.contains("hrm_abcdef1234567890abcdef12"))

        // 2. Mutating tools FAIL CLOSED without explicit user approval via callback
        userApproved = false
        for ((tool, args) in listOf(
            "phone_clipboard_action" to """{"action":"read"}""",
            "phone_set_timer_alarm" to """{"kind":"timer","seconds":120,"label":"Tea"}""",
            "phone_create_note_calendar" to """{"kind":"note","title":"Meeting"}""",
            "phone_open_app_or_url" to """{"url":"https://example.org"}""",
            "phone_share_content" to """{"text":"Hello"}""",
            "phone_ocr_searchable_pdf" to """{"image_base64":"AAAA"}""",
        )) {
            val r = callTool(tool, args)
            assertTrue("Unconfirmed $tool MUST fail closed", r.getBoolean("isError"))
            assertTrue(r.optString("structuredContent", "").contains("confirmation_required") || r.toString().contains("confirmation_required"))
        }
        assertTrue("No unconfirmed tool may invoke host", executed.isEmpty())

        // 3. Unsafe URL schemes rejected even when callback approves
        userApproved = true
        val badFileUrl = callTool("phone_open_app_or_url", """{"url":"file:///etc/passwd","confirmed":true}""")
        assertTrue(badFileUrl.getBoolean("isError"))
        val badJsUrl = callTool("phone_open_app_or_url", """{"url":"javascript:alert(1)","confirmed":true}""")
        assertTrue(badJsUrl.getBoolean("isError"))

        // 4. Approved calls execute cleanly & redact secrets in both input (share) and output (clipboard)
        val clipOk = callTool("phone_clipboard_action", """{"action":"read","confirmed":true}""")
        assertFalse(clipOk.getBoolean("isError"))
        assertTrue(clipOk.toString().contains("Bearer [REDACTED]"))

        val timerOk = callTool("phone_set_timer_alarm", """{"kind":"timer","seconds":90,"label":"Brew","confirmed":true}""")
        assertFalse(timerOk.getBoolean("isError"))

        val noteOk = callTool("phone_create_note_calendar", """{"kind":"note","title":"Plan","body":"Ship v3","confirmed":true}""")
        assertFalse(noteOk.getBoolean("isError"))

        val urlOk = callTool("phone_open_app_or_url", """{"url":"https://example.org/docs","confirmed":true}""")
        assertFalse(urlOk.getBoolean("isError"))

        val shareOk = callTool("phone_share_content", """{"text":"Notes password=supersecret","confirmed":true}""")
        assertFalse(shareOk.getBoolean("isError"))
        assertTrue(executed.any { it.startsWith("share:") && it.contains("password=[REDACTED]") && !it.contains("supersecret") })

        val pdfB64 = Base64.getEncoder().encodeToString(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        val pdfOk = callTool("phone_ocr_searchable_pdf", """{"image_base64":"$pdfB64","filename":"doc.pdf","confirmed":true}""")
        assertFalse(pdfOk.getBoolean("isError"))
        assertEquals(6, executed.size)
    }

    @Test
    fun waraqa26SearchablePdfJniSignatureSessionExportAndUiWiringVerified() {
        // 1. Exact 9th JNI method signature matching src_ocr/harmony_ocr_jni.c
        val mExport = WaraqaNativeBridge::class.java.getDeclaredMethod(
            "nativeExportSearchablePdf",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            String::class.java,
        )
        assertTrue(Modifier.isStatic(mExport.modifiers) && Modifier.isNative(mExport.modifiers))
        assertEquals(Int::class.javaPrimitiveType, mExport.returnType)

        // Safe wrapper degrades cleanly on host JVM without .so
        assertEquals(
            WaraqaNativeBridge.RC_NOT_LOADED,
            WaraqaNativeBridge.safeExportSearchablePdf(1L, byteArrayOf(1, 2, 3), "/tmp/out.pdf"),
        )

        // 2. Session manager success path + missing-symbol graceful fallback + empty image guard
        val outDir = tempFolder.newFolder("waraqa_pdf_export")
        val okPdf = File(outDir, "searchable_ar.pdf")
        var simulateMissingSymbol = false

        val fakeBackend = object : WaraqaOcrBackend {
            override val isAvailable: Boolean = true
            override val unavailableReason: String = ""
            override fun init(q4ocrPath: String, numThreads: Int): Long = 55L
            override fun recognizePageRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int, autoOrient: Boolean): String = "{}"
            override fun recognizeLineRgba(handle: Long, rgbaBytes: ByteArray, width: Int, height: Int): String = "{}"
            override fun exportSearchablePdf(handle: Long, imageBytes: ByteArray, outputPdfPath: String): Int {
                if (simulateMissingSymbol) return WaraqaNativeBridge.RC_UNSUPPORTED_SYMBOL
                File(outputPdfPath).writeBytes("%PDF-1.4\n% waraqa#26\n%%EOF\n".toByteArray(Charsets.US_ASCII))
                return WaraqaNativeBridge.RC_OK
            }
            override fun destroy(handle: Long) {}
        }

        val mgr = WaraqaOcrSessionManager(backend = fakeBackend)
        val emptyRes = mgr.exportSearchablePdf("/tmp/waraqa.q4ocr", ByteArray(0), okPdf)
        assertFalse(emptyRes.ok)
        assertEquals(WaraqaNativeBridge.RC_INVALID_ARGS, emptyRes.rc)

        val okRes = mgr.exportSearchablePdf("/tmp/waraqa.q4ocr", byteArrayOf(0xFF.toByte(), 0xD8.toByte()), okPdf)
        assertTrue(okRes.ok)
        assertNotNull(okRes.pdfFile)
        assertTrue(okRes.byteSize > 10L)

        simulateMissingSymbol = true
        val pendingSoRes = mgr.exportSearchablePdf("/tmp/waraqa.q4ocr", byteArrayOf(0xFF.toByte(), 0xD8.toByte()), File(outDir, "pending.pdf"))
        assertFalse(pendingSoRes.ok)
        assertEquals(WaraqaNativeBridge.RC_UNSUPPORTED_SYMBOL, pendingSoRes.rc)
        assertTrue(pendingSoRes.error.contains("waraqa#26"))
        mgr.close()

        // 3. UI & R8 wiring verified
        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("exportWaraqaOcrPreviewToSearchablePdf"))
        assertTrue(chatSrc.contains("Export Searchable Arabic PDF"))
        assertTrue(chatSrc.contains("application/pdf"))

        val proguardSrc = resolveAppFile("proguard-rules.pro").readText()
        assertTrue(proguardSrc.contains("com.harmony.qwen4.ocr.WaraqaNativeBridge"))
    }
}
