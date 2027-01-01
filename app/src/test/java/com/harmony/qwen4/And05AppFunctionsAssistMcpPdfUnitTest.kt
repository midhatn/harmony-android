// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.data.IncomingIntentParser
import com.harmony.qwen4.data.ParsedIncomingEntry
import com.harmony.qwen4.ocr.WaraqaNativeBridge
import com.harmony.qwen4.ocr.WaraqaOcrBackend
import com.harmony.qwen4.ocr.WaraqaOcrSessionManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Modifier

/**
 * Verification for Play-safe `ROLE_ASSISTANT` (`ACTION_ASSIST`) intent handling and
 * `waraqa#26` Searchable Arabic PDF JNI signature, graceful missing-symbol guard, session export & UI wiring.
 * (Alpha `AppFunctions` and in-app `@me` `McpLocalServer` were removed in Harmony v5.0 Phase 0.)
 */
class And05AppFunctionsAssistMcpPdfUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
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

        // Manifest declares ACTION_ASSIST with ZERO extra <uses-permission> and NO alpha AppFunctions service
        val mainManifest = resolveAppFile("src/main/AndroidManifest.xml").readText()
        assertTrue(mainManifest.contains("android.intent.action.ASSIST"))
        assertFalse(mainManifest.contains(".appfunctions.HarmonyAppFunctionsService"))
        assertFalse(mainManifest.contains("FOREGROUND_SERVICE_MEDIA_PROJECTION"))
        assertFalse(mainManifest.contains("BIND_NOTIFICATION_LISTENER_SERVICE"))
        assertFalse(mainManifest.contains("AccessibilityService"))
    }

    @Test
    fun waraqa26SearchablePdfJniSignatureSessionExportAndUiWiringVerified() {
        val mExport = WaraqaNativeBridge::class.java.getDeclaredMethod(
            "nativeExportSearchablePdf",
            Long::class.javaPrimitiveType,
            ByteArray::class.java,
            String::class.java,
        )
        assertTrue(Modifier.isStatic(mExport.modifiers) && Modifier.isNative(mExport.modifiers))
        assertEquals(Int::class.javaPrimitiveType, mExport.returnType)

        assertEquals(
            WaraqaNativeBridge.RC_NOT_LOADED,
            WaraqaNativeBridge.safeExportSearchablePdf(1L, byteArrayOf(1, 2, 3), "/tmp/out.pdf"),
        )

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

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("exportWaraqaOcrPreviewToSearchablePdf"))
        assertTrue(chatSrc.contains("Export Searchable Arabic PDF"))
        assertTrue(chatSrc.contains("application/pdf"))

        val proguardSrc = resolveAppFile("proguard-rules.pro").readText()
        assertTrue(proguardSrc.contains("com.harmony.qwen4.ocr.WaraqaNativeBridge"))
    }
}
