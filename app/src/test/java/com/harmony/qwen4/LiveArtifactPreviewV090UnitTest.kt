// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4

import com.harmony.qwen4.ui.ArtifactExtractor
import com.harmony.qwen4.ui.WebArtifact
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LiveArtifactPreviewV090UnitTest {

    private fun resolveAppFile(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.exists()) return direct
        val fromRoot = File("app", relativePath)
        if (fromRoot.exists()) return fromRoot
        throw AssertionError("Could not locate $relativePath from cwd=${File(".").absolutePath}")
    }

    @Test
    fun extractsMultipleDistinctArtifactsAndFilenameHintsFromSingleReply() {
        val reply = """
            Here are your generated files:

            ```html:solar-calculator.html
            <!DOCTYPE html>
            <html><head><title>Solar Calculator</title></head><body><h1>Solar Calculator</h1></body></html>
            ```

            ```csv:quarterly-sales.csv
            Quarter,Revenue,Growth
            Q1,120000,12%
            Q2,145000,21%
            ```

            ```svg chart.svg
            <svg viewBox="0 0 80 80" xmlns="http://www.w3.org/2000/svg"><rect width="80" height="80" fill="#22c55e"/></svg>
            ```

            ```markdown:summary-report.md
            # Executive Summary
            - All targets exceeded.
            ```

            ```python:solver.py
            def solve(x):
                return x * 2
            ```
        """.trimIndent()

        val all = ArtifactExtractor.extractAllFromMarkdown(reply)
        assertEquals(5, all.size)

        assertEquals(WebArtifact.Kind.HTML, all[0].kind)
        assertEquals("Solar Calculator", all[0].title)
        assertEquals("solar-calculator.html", all[0].resolvedFileName)
        assertEquals("text/html", all[0].mimeType)

        assertEquals(WebArtifact.Kind.CSV, all[1].kind)
        assertEquals("quarterly-sales.csv", all[1].resolvedFileName)
        assertEquals("text/csv", all[1].mimeType)
        assertEquals("CSV Table", all[1].formatBadge)

        assertEquals(WebArtifact.Kind.SVG, all[2].kind)
        assertEquals("chart.svg", all[2].resolvedFileName)
        assertEquals("image/svg+xml", all[2].mimeType)

        assertEquals(WebArtifact.Kind.MARKDOWN, all[3].kind)
        assertEquals("Executive Summary", all[3].title)
        assertEquals("summary-report.md", all[3].resolvedFileName)
        assertEquals("text/markdown", all[3].mimeType)

        assertEquals(WebArtifact.Kind.CODE, all[4].kind)
        assertEquals("solver.py", all[4].resolvedFileName)
        assertEquals("text/plain", all[4].mimeType)

        // First-line HTML comment filename hint works cleanly
        val fromComment = ArtifactExtractor.fromSingleCodeBlock(
            "html",
            "<!-- invoice-2026.html -->\n<div>Invoice</div>",
        )
        assertNotNull(fromComment)
        assertEquals("invoice-2026.html", fromComment!!.resolvedFileName)
    }

    @Test
    fun buildExportableHtmlProducesCleanStandaloneFileWithoutInternalSandboxBridgeOrCspLeak() {
        val art = WebArtifact(
            kind = WebArtifact.Kind.HTML,
            title = "Solar Calculator",
            htmlBody = "<main><h1>Solar</h1><button id=\"go\">Calc</button></main>",
            stitchedCss = "main { color: #111; }",
            stitchedJs = "document.getElementById('go').onclick = () => {};",
        )
        val exportHtml = ArtifactExtractor.buildExportableHtml(art)
        assertTrue(exportHtml.contains("<!DOCTYPE html>"))
        assertTrue(exportHtml.contains("<title>Solar Calculator</title>"))
        assertTrue(exportHtml.contains("main { color: #111; }"))
        assertTrue(exportHtml.contains("document.getElementById('go')"))
        // Exported file MUST NOT leak Harmony's internal sandbox CSP or JS error bridge!
        assertFalse(exportHtml.contains(ArtifactExtractor.ERROR_CONSOLE_PREFIX))
        assertFalse(exportHtml.contains("Content-Security-Policy"))
        assertFalse(exportHtml.contains("window.onerror"))

        // Sandboxed preview STILL injects strict CSP + error bridge!
        val sandboxHtml = ArtifactExtractor.buildSandboxedHtml(art)
        assertTrue(sandboxHtml.contains(ArtifactExtractor.STRICT_OFFLINE_CSP))
        assertTrue(sandboxHtml.contains(ArtifactExtractor.ERROR_CONSOLE_PREFIX))
    }

    @Test
    fun rendersSortableOfflineCsvTableMarkdownReaderAndPrettyJsonInSandbox() {
        val csvArt = ArtifactExtractor.fromSingleCodeBlock(
            "csv:metrics.csv",
            "المدينة,الإيرادات\nالرياض,5000\nجدة,3500",
        )!!
        val csvHtml = ArtifactExtractor.buildSandboxedHtml(csvArt, isDarkTheme = true)
        assertTrue(csvHtml.contains(ArtifactExtractor.STRICT_OFFLINE_CSP))
        assertTrue(csvHtml.contains("dir=\"auto\""))
        assertTrue(csvHtml.contains("<th data-col=\"0\">المدينة</th>"))
        assertTrue(csvHtml.contains("<td>الرياض</td>"))
        assertTrue(csvHtml.contains("addEventListener('click'"))

        val mdArt = ArtifactExtractor.fromSingleCodeBlock("markdown:notes.md", "# Title\n\n- **Bold** item")!!
        val mdHtml = ArtifactExtractor.buildSandboxedHtml(mdArt, isDarkTheme = false)
        assertTrue(mdHtml.contains("<h1>Title</h1>"))
        assertTrue(mdHtml.contains("<strong>Bold</strong>"))
        assertTrue(mdHtml.contains("#FFFFFF"))

        val jsonArt = ArtifactExtractor.fromSingleCodeBlock("json", "{\"a\":1,\"b\":[2,3]}")!!
        assertEquals("application/json", jsonArt.mimeType)
        val jsonHtml = ArtifactExtractor.buildSandboxedHtml(jsonArt)
        assertTrue(jsonHtml.contains(ArtifactExtractor.STRICT_OFFLINE_CSP))
        assertTrue(jsonHtml.contains("&quot;a&quot;: 1"))
    }

    @Test
    fun strictSandboxUrlAllowlistPermitsOnlyBaseDataAndSameOriginBlobAndBlocksEverythingElse() {
        assertTrue(ArtifactExtractor.isAllowedSandboxRequestUrl(ArtifactExtractor.HARMONY_BASE_URL))
        assertTrue(ArtifactExtractor.isAllowedSandboxRequestUrl("data:image/png;base64,AAAA"))
        assertTrue(ArtifactExtractor.isAllowedSandboxRequestUrl("blob:https://harmony.local/1234-5678"))

        // Subpaths on harmony.local & ALL external/dangerous schemes MUST return 403!
        assertFalse(ArtifactExtractor.isAllowedSandboxRequestUrl("https://harmony.local/api/steal"))
        assertFalse(ArtifactExtractor.isAllowedSandboxRequestUrl("https://evil.example.com/beacon.gif"))
        assertFalse(ArtifactExtractor.isAllowedSandboxRequestUrl("http://example.com/script.js"))
        assertFalse(ArtifactExtractor.isAllowedSandboxRequestUrl("file:///etc/passwd"))
        assertFalse(ArtifactExtractor.isAllowedSandboxRequestUrl("content://com.harmony.qwen4.fileprovider/exports/x.html"))
        assertFalse(ArtifactExtractor.isAllowedSandboxRequestUrl("intent://scan/#Intent;end"))
        assertFalse(ArtifactExtractor.isAllowedSandboxRequestUrl("blob:https://evil.com/abc"))
        assertFalse(ArtifactExtractor.isAllowedSandboxRequestUrl("javascript:alert(1)"))
    }

    @Test
    fun whatsappAndGmailShareSpecUsesSanitizedFileNameExactMimeSubjectAndZeroExtraTextFallback() {
        val art = WebArtifact(
            kind = WebArtifact.Kind.HTML,
            title = "Solar Calculator (2026)!",
            htmlBody = "<h1>Solar</h1>",
        )
        val spec = ArtifactExtractor.buildShareSpec(art)
        assertEquals("solar-calculator-2026.html", spec.fileName)
        assertEquals("text/html", spec.mimeType)
        assertEquals("Solar Calculator (2026)!", spec.subject)
        assertFalse("Must NOT include EXTRA_TEXT fallback alongside EXTRA_STREAM", spec.includeInlineExtraText)
        assertFalse(spec.content.contains(ArtifactExtractor.ERROR_CONSOLE_PREFIX))

        // Path traversal sanitized cleanly
        assertEquals(
            "evil.html",
            ArtifactExtractor.sanitizeExportFileName("../../evil.html", "Title", WebArtifact.Kind.HTML),
        )

        // Verify FileProvider share wiring + zero inline EXTRA_TEXT fallback in LiveArtifactPreview.kt
        val previewSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveArtifactPreview.kt").readText()
        assertTrue(previewSrc.contains("MediaCache.writeNamedExportFile("))
        assertTrue(previewSrc.contains("FileProvider.getUriForFile("))
        assertTrue(previewSrc.contains("putExtra(Intent.EXTRA_STREAM, uri)"))
        assertTrue(previewSrc.contains("putExtra(Intent.EXTRA_SUBJECT, spec.subject)"))
        assertTrue(previewSrc.contains("ClipData.newRawUri(spec.fileName, uri)"))
        assertTrue(previewSrc.contains("addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)"))
        assertFalse(
            "Artifact share MUST NOT fall back to inline EXTRA_TEXT (breaks WhatsApp/Gmail attachment)",
            previewSrc.contains("Intent.EXTRA_TEXT"),
        )
    }

    @Test
    fun webViewHardeningCrashRecoveryCreateDocumentAndCollapsedInlineCardsAreWired() {
        val previewSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/LiveArtifactPreview.kt").readText()
        assertTrue(previewSrc.contains("ActivityResultContracts.CreateDocument(artifact.mimeType)"))
        assertTrue(previewSrc.contains("key(renderGeneration)"))
        assertTrue(previewSrc.contains("override fun onJsAlert("))
        assertTrue(previewSrc.contains("override fun onJsConfirm("))
        assertTrue(previewSrc.contains("override fun onJsPrompt("))
        assertTrue(previewSrc.contains("override fun onJsBeforeUnload("))
        assertTrue(previewSrc.contains("override fun onPermissionRequest("))
        assertTrue(previewSrc.contains("override fun onGeolocationPermissionsShowPrompt("))
        assertTrue(previewSrc.contains("setSupportMultipleWindows(false)"))
        assertTrue(previewSrc.contains("javaScriptCanOpenWindowsAutomatically = false"))
        assertTrue(previewSrc.contains("setGeolocationEnabled(false)"))
        assertTrue(previewSrc.contains("CookieManager.getInstance().setAcceptCookie(false)"))
        assertTrue(previewSrc.contains("WebStorage.getInstance().deleteAllData()"))
        assertTrue(previewSrc.contains("ArtifactExtractor.isAllowedSandboxRequestUrl(url)"))
        assertTrue(previewSrc.contains("403"))
        assertFalse(previewSrc.contains("addJavascriptInterface"))

        val mdSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/MarkdownMessage.kt").readText()
        assertTrue(mdSrc.contains("ArtifactExtractor.mapBlocksToArtifacts(blocks)"))
        assertTrue(mdSrc.contains("onShareArtifact(resolvedArtifact)"))
        assertTrue(mdSrc.contains("strings.artifactTapToPreview"))
        assertTrue(mdSrc.contains("strings.artifactBuildingPrefix"))

        val chatSrc = resolveAppFile("src/main/java/com/harmony/qwen4/ui/ChatScreen.kt").readText()
        assertTrue(chatSrc.contains("shareArtifactExternally("))
        assertFalse(
            "Duplicate bottom livePreviewCardSubtitle banner must be removed from ChatScreen.kt",
            chatSrc.contains("strings.livePreviewCardSubtitle"),
        )
    }
}
