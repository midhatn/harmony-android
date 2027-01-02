// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.harmony.qwen4.arabic.AutoTashkeelMode
import com.harmony.qwen4.arabic.LocalTashkeelRenderState
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.data.MediaCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class WebArtifact(
    val kind: Kind,
    val title: String,
    val htmlBody: String,
    val stitchedCss: String = "",
    val stitchedJs: String = "",
    val displaySource: String = htmlBody,
    val fileName: String = "",
    val languageHint: String = "",
) {
    enum class Kind { HTML, SVG, CSV, MARKDOWN, JSON, CODE }

    val resolvedFileName: String
        get() = ArtifactExtractor.sanitizeExportFileName(fileName, title, kind, languageHint)

    val mimeType: String
        get() = ArtifactExtractor.mimeTypeFor(kind, resolvedFileName)

    val formatBadge: String
        get() = when (kind) {
            Kind.HTML -> "HTML"
            Kind.SVG -> "SVG"
            Kind.CSV -> "CSV Table"
            Kind.MARKDOWN -> "Markdown"
            Kind.JSON -> "JSON"
            Kind.CODE -> languageHint.uppercase().ifBlank { "CODE" }
        }

    val supportsRichPreview: Boolean
        get() = kind != Kind.CODE
}

/**
 * Pure descriptor for WhatsApp / Gmail `FileProvider` document sharing (JVM unit-testable).
 */
data class ArtifactShareSpec(
    val fileName: String,
    val mimeType: String,
    val subject: String,
    val content: String,
    val includeInlineExtraText: Boolean = false,
)

/**
 * Pure-Kotlin, zero-CSP-change binder that embeds locally generated PNG illustrations into
 * standalone HTML5 artifacts (`<img data-harmony-slot="slot_1" ...>`) as base64 `data:image/png;base64,...`
 * URIs (strictly `<= 450 KiB` per slot so WhatsApp/Gmail `FileProvider` shares remain compact and
 * 100% compatible with [ArtifactExtractor.STRICT_OFFLINE_CSP] `img-src data: blob:;`).
 */
object HtmlArtifactImageBinder {
    const val MAX_INLINE_BYTES_PER_SLOT: Int = 450 * 1024

    private val IMG_SLOT_TAG_RE = Regex(
        """<img\b([^>]*?)\bdata-harmony-slot\s*=\s*["']([A-Za-z0-9_-]{1,32})["']([^>]*?)/?>""",
        RegexOption.IGNORE_CASE,
    )
    private val ALT_ATTR_RE = Regex("""\balt\s*=\s*["']([^"']{0,160})["']""", RegexOption.IGNORE_CASE)

    data class InlineBindResult(
        val html: String,
        val inlinedCount: Int,
        val fallbackCount: Int,
        val totalInlinedBytes: Int,
    )

    fun inlineSlots(
        html: String,
        slotPngBytes: Map<String, ByteArray>,
    ): InlineBindResult {
        if (html.isBlank()) return InlineBindResult("", 0, 0, 0)
        var inlined = 0
        var fallbacks = 0
        var totalBytes = 0

        val replaced = IMG_SLOT_TAG_RE.replace(html) { match ->
            val beforeAttrs = match.groupValues[1]
            val slotId = match.groupValues[2]
            val afterAttrs = match.groupValues[3]
            val combinedAttrs = "$beforeAttrs $afterAttrs"
            val altRaw = ALT_ATTR_RE.find(combinedAttrs)?.groupValues?.getOrNull(1)
                ?.ifBlank { "Local illustration" } ?: "Local illustration"
            val safeAlt = altRaw
                .replace("&", "&amp;")
                .replace("\"", "&quot;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")

            val rawBytes = slotPngBytes[slotId]
            if (rawBytes != null && rawBytes.isNotEmpty() && rawBytes.size <= MAX_INLINE_BYTES_PER_SLOT) {
                val b64 = java.util.Base64.getEncoder().encodeToString(rawBytes)
                inlined++
                totalBytes += rawBytes.size
                """<img src="data:image/png;base64,$b64" alt="$safeAlt" data-harmony-slot="$slotId" style="max-width:100%;height:auto;border-radius:12px;" />"""
            } else {
                fallbacks++
                """<div data-harmony-slot="$slotId" style="padding:14px;border-radius:12px;border:1px dashed #64748b;color:#64748b;text-align:center;font-size:13px;">$safeAlt</div>"""
            }
        }

        return InlineBindResult(
            html = replaced,
            inlinedCount = inlined,
            fallbackCount = fallbacks,
            totalInlinedBytes = totalBytes,
        )
    }
}

/**
 * Pure, unit-testable multi-format Artifact extractor, offline sandboxed HTML5 shell builder,
 * clean standalone exporter, and strict URL perimeter validator for Claude Artifacts / Gemini
 * Canvas parity inside Harmony Android.
 */
object ArtifactExtractor {

    const val HARMONY_BASE_URL = "https://harmony.local/"
    const val ERROR_CONSOLE_PREFIX = "[HARMONY_PREVIEW_ERR] "
    const val STRICT_OFFLINE_CSP =
        "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; font-src 'self' data:; connect-src 'none'; form-action 'none'; frame-src 'none'; object-src 'none'; base-uri 'none';"

    private val HTML_LANGS = setOf("html", "htm")
    private val SVG_LANGS = setOf("svg")
    private val CSS_LANGS = setOf("css")
    private val JS_LANGS = setOf("js", "javascript")
    private val CSV_LANGS = setOf("csv", "tsv")
    private val MD_LANGS = setOf("markdown", "md")
    private val JSON_LANGS = setOf("json")
    private val TITLE_RE = Regex("<title>([^<]{1,80})</title>", RegexOption.IGNORE_CASE)
    private val H1_RE = Regex("<h1\\b[^>]*>([^<]{1,80})</h1>", RegexOption.IGNORE_CASE)
    private val MD_H1_RE = Regex("^#\\s+(.{1,80})$", RegexOption.MULTILINE)
    private val FILENAME_TOKEN_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,60}\\.[A-Za-z0-9]{1,8}$")
    private val HTML_COMMENT_FILE_RE = Regex("^<!--\\s*([A-Za-z0-9][A-Za-z0-9._-]{0,60}\\.[A-Za-z0-9]{1,8})\\s*-->")
    private val CODE_COMMENT_FILE_RE = Regex("^(?://|#)\\s*(?:file:\\s*)?([A-Za-z0-9][A-Za-z0-9._-]{0,60}\\.[A-Za-z0-9]{1,8})\\s*$")

    private val LANG_TO_EXT = mapOf(
        "python" to "py",
        "py" to "py",
        "kotlin" to "kt",
        "kt" to "kt",
        "java" to "java",
        "javascript" to "js",
        "js" to "js",
        "typescript" to "ts",
        "ts" to "ts",
        "css" to "css",
        "c" to "c",
        "cpp" to "cpp",
        "rust" to "rs",
        "go" to "go",
        "sql" to "sql",
        "yaml" to "yaml",
        "yml" to "yml",
        "xml" to "xml",
        "bash" to "sh",
        "sh" to "sh",
    )

    /**
     * Parses fenced header strings like `"html:index.html"`, `"html index.html"`,
     * `"python:calculator.py"`, or `"svg"` into `(normalizedLang, optionalFileName)`.
     */
    fun parseFenceHeader(rawLang: String): Pair<String, String> {
        val trimmed = rawLang.trim()
        if (trimmed.isEmpty()) return "" to ""
        // Handle `lang:filename.ext`
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx > 0 && colonIdx < trimmed.lastIndex) {
            val langPart = trimmed.substring(0, colonIdx).trim().lowercase()
            val filePart = trimmed.substring(colonIdx + 1).trim().substringBefore(' ').substringAfterLast('/')
            if (FILENAME_TOKEN_RE.matches(filePart)) {
                return langPart to filePart
            }
        }
        // Handle `lang filename.ext` or `lang title="filename.ext"`
        val tokens = trimmed.split(Regex("\\s+"))
        val langPart = tokens[0].lowercase().substringBefore('{')
        for (i in 1 until tokens.size) {
            val cleaned = tokens[i]
                .removePrefix("title=")
                .removePrefix("file=")
                .removePrefix("filename=")
                .trim('"', '\'', '{', '}')
                .substringAfterLast('/')
            if (FILENAME_TOKEN_RE.matches(cleaned)) {
                return langPart to cleaned
            }
        }
        return langPart to ""
    }

    /**
     * Extracts an optional first-line filename comment (e.g. `<!-- solar-calculator.html -->`).
     */
    fun extractCommentFileNameHint(code: String): String {
        val firstLine = code.lineSequence().firstOrNull()?.trim().orEmpty()
        HTML_COMMENT_FILE_RE.find(firstLine)?.let { return it.groupValues[1] }
        CODE_COMMENT_FILE_RE.find(firstLine)?.let { return it.groupValues[1] }
        return ""
    }

    /**
     * Returns `true` for previewable artifact languages (`html`, `htm`, `svg`, `csv`, `tsv`,
     * `markdown`, `md`, `json`) AND any fenced block that carries an explicit filename hint
     * (`html:index.html`, `python:app.py`). Unnamed plain code blocks (`kotlin`, `css`, `javascript`,
     * `python`) intentionally remain `false` so short code snippets stay inline.
     */
    fun isPreviewableLanguage(lang: String): Boolean {
        val (norm, fileHint) = parseFenceHeader(lang)
        if (fileHint.isNotEmpty()) return true
        return norm in HTML_LANGS ||
            norm in SVG_LANGS ||
            norm in CSV_LANGS ||
            norm in MD_LANGS ||
            norm in JSON_LANGS
    }

    fun fromSingleCodeBlock(lang: String, code: String): WebArtifact? {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return null
        val (norm, headerFile) = parseFenceHeader(lang)
        val fileHint = headerFile.ifEmpty { extractCommentFileNameHint(trimmed) }
        val ext = fileHint.substringAfterLast('.', "").lowercase()

        val resolvedKind: WebArtifact.Kind = when {
            norm in HTML_LANGS || ext == "html" || ext == "htm" -> WebArtifact.Kind.HTML
            norm in SVG_LANGS || ext == "svg" -> WebArtifact.Kind.SVG
            norm in CSV_LANGS || ext == "csv" || ext == "tsv" -> WebArtifact.Kind.CSV
            norm in MD_LANGS || ext == "md" || ext == "markdown" -> WebArtifact.Kind.MARKDOWN
            norm in JSON_LANGS || ext == "json" -> WebArtifact.Kind.JSON
            headerFile.isNotEmpty() -> WebArtifact.Kind.CODE
            else -> return null
        }

        val title = when (resolvedKind) {
            WebArtifact.Kind.HTML -> extractTitle(trimmed)
                ?: extractH1(trimmed)
                ?: fileHint.takeIf { it.isNotEmpty() }
                ?: "Interactive HTML Preview"
            WebArtifact.Kind.SVG -> fileHint.takeIf { it.isNotEmpty() } ?: "SVG Vector Preview"
            WebArtifact.Kind.CSV -> fileHint.takeIf { it.isNotEmpty() } ?: "CSV Data Table"
            WebArtifact.Kind.MARKDOWN -> extractMarkdownHeading(trimmed)
                ?: fileHint.takeIf { it.isNotEmpty() }
                ?: "Markdown Document"
            WebArtifact.Kind.JSON -> fileHint.takeIf { it.isNotEmpty() } ?: "JSON Data"
            WebArtifact.Kind.CODE -> fileHint.ifEmpty { "Code Snippet" }
        }

        return WebArtifact(
            kind = resolvedKind,
            title = title,
            htmlBody = trimmed,
            displaySource = trimmed,
            fileName = fileHint,
            languageHint = norm,
        )
    }

    fun extractFromMarkdown(markdown: String): WebArtifact? {
        if (markdown.isBlank()) return null
        return extractFromBlocks(MarkdownParser.parseCached(markdown))
    }

    fun extractAllFromMarkdown(markdown: String): List<WebArtifact> {
        if (markdown.isBlank()) return emptyList()
        return extractAllFromBlocks(MarkdownParser.parseCached(markdown))
    }

    /**
     * Maps `MdBlock` indices in `blocks` to their resolved [WebArtifact]s.
     * Supports multiple distinct artifacts in one reply AND auto-stitches companion unnamed
     * `css` + `js`/`javascript` blocks into the HTML artifact when present.
     */
    fun mapBlocksToArtifacts(blocks: List<MdBlock>): Map<Int, WebArtifact> {
        val indexedCode = blocks.mapIndexedNotNull { idx, b ->
            val cb = b as? MdBlock.CodeBlock ?: return@mapIndexedNotNull null
            if (cb.code.isBlank()) return@mapIndexedNotNull null
            idx to cb
        }
        if (indexedCode.isEmpty()) return emptyMap()

        val htmlIndices = indexedCode.filter { (_, cb) ->
            val (norm, f) = parseFenceHeader(cb.lang)
            norm in HTML_LANGS || f.lowercase().endsWith(".html") || f.lowercase().endsWith(".htm")
        }
        val unnamedCss = indexedCode.filter { (_, cb) ->
            val (norm, f) = parseFenceHeader(cb.lang)
            norm in CSS_LANGS && f.isEmpty()
        }
        val unnamedJs = indexedCode.filter { (_, cb) ->
            val (norm, f) = parseFenceHeader(cb.lang)
            norm in JS_LANGS && f.isEmpty()
        }

        val result = LinkedHashMap<Int, WebArtifact>()
        val stitchTargetIdx = if (htmlIndices.size == 1 && (unnamedCss.isNotEmpty() || unnamedJs.isNotEmpty())) {
            htmlIndices[0].first
        } else {
            -1
        }

        for ((idx, cb) in indexedCode) {
            if (idx == stitchTargetIdx) {
                val primaryHtml = cb.code.trim()
                val (_, headerFile) = parseFenceHeader(cb.lang)
                val fileHint = headerFile.ifEmpty { extractCommentFileNameHint(primaryHtml) }
                val stitchedCss = unnamedCss.joinToString("\n\n") { it.second.code.trim() }
                val stitchedJs = unnamedJs.joinToString("\n\n") { it.second.code.trim() }
                val display = buildString {
                    append(primaryHtml)
                    if (stitchedCss.isNotBlank()) {
                        append("\n\n/* --- Stitched CSS --- */\n")
                        append(stitchedCss)
                    }
                    if (stitchedJs.isNotBlank()) {
                        append("\n\n// --- Stitched JS ---\n")
                        append(stitchedJs)
                    }
                }
                val title = extractTitle(primaryHtml)
                    ?: extractH1(primaryHtml)
                    ?: fileHint.takeIf { it.isNotEmpty() }
                    ?: "Interactive Web App"
                result[idx] = WebArtifact(
                    kind = WebArtifact.Kind.HTML,
                    title = title,
                    htmlBody = primaryHtml,
                    stitchedCss = stitchedCss,
                    stitchedJs = stitchedJs,
                    displaySource = display,
                    fileName = fileHint,
                    languageHint = "html",
                )
            } else {
                fromSingleCodeBlock(cb.lang, cb.code)?.let { art ->
                    result[idx] = art
                }
            }
        }
        return result
    }

    fun extractAllFromBlocks(blocks: List<MdBlock>): List<WebArtifact> =
        mapBlocksToArtifacts(blocks).values.toList()

    /**
     * Returns the primary artifact in `blocks` (preferring HTML > SVG > first other artifact)
     * while preserving exact backward compatibility with single-artifact callers.
     */
    fun extractFromBlocks(blocks: List<MdBlock>): WebArtifact? {
        val all = extractAllFromBlocks(blocks)
        if (all.isEmpty()) return null
        return all.lastOrNull { it.kind == WebArtifact.Kind.HTML }
            ?: all.lastOrNull { it.kind == WebArtifact.Kind.SVG }
            ?: all.first()
    }

    /**
     * Produces a human-readable sanitized export filename with exact extension (e.g.,
     * `solar-calculator.html`, `sales-report.csv`, `notes.md`, `chart.svg`, `app.py`).
     */
    fun sanitizeExportFileName(
        explicitFileName: String,
        title: String,
        kind: WebArtifact.Kind,
        languageHint: String = "",
    ): String {
        val defaultExt = when (kind) {
            WebArtifact.Kind.HTML -> "html"
            WebArtifact.Kind.SVG -> "svg"
            WebArtifact.Kind.CSV -> "csv"
            WebArtifact.Kind.MARKDOWN -> "md"
            WebArtifact.Kind.JSON -> "json"
            WebArtifact.Kind.CODE -> LANG_TO_EXT[languageHint.lowercase()] ?: "txt"
        }
        val cleanedExplicit = explicitFileName
            .replace('\\', '/')
            .substringAfterLast('/')
            .replace("..", "")
            .replace(Regex("[^A-Za-z0-9._-]"), "-")
            .trim('-', '.')
        if (cleanedExplicit.isNotEmpty() && cleanedExplicit.contains('.')) {
            return cleanedExplicit.lowercase()
        }

        val slug = title
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(48)
            .ifBlank {
                when (kind) {
                    WebArtifact.Kind.HTML -> "index"
                    WebArtifact.Kind.SVG -> "graphic"
                    WebArtifact.Kind.CSV -> "table"
                    WebArtifact.Kind.MARKDOWN -> "document"
                    WebArtifact.Kind.JSON -> "data"
                    WebArtifact.Kind.CODE -> "snippet"
                }
            }
        return "$slug.$defaultExt"
    }

    fun mimeTypeFor(kind: WebArtifact.Kind, fileName: String = ""): String = when (kind) {
        WebArtifact.Kind.HTML -> "text/html"
        WebArtifact.Kind.SVG -> "image/svg+xml"
        WebArtifact.Kind.CSV -> "text/csv"
        WebArtifact.Kind.MARKDOWN -> "text/markdown"
        WebArtifact.Kind.JSON -> "application/json"
        WebArtifact.Kind.CODE -> when (fileName.substringAfterLast('.', "").lowercase()) {
            "html", "htm" -> "text/html"
            "svg" -> "image/svg+xml"
            "csv" -> "text/csv"
            "md" -> "text/markdown"
            "json" -> "application/json"
            "xml" -> "application/xml"
            else -> "text/plain"
        }
    }

    /**
     * Builds a **clean standalone** HTML file for Save (`CreateDocument`) & WhatsApp/Gmail Share
     * with **ZERO** injected `[HARMONY_PREVIEW_ERR]` console script or Harmony internal CSP.
     */
    fun buildExportableHtml(artifact: WebArtifact): String {
        val raw = artifact.htmlBody.trim()
        val cssTag = if (artifact.stitchedCss.isNotBlank()) {
            "\n<style>\n${artifact.stitchedCss}\n</style>\n"
        } else {
            ""
        }
        val jsTag = if (artifact.stitchedJs.isNotBlank()) {
            "\n<script>\n${artifact.stitchedJs}\n</script>\n"
        } else {
            ""
        }
        val isArabicHtml = LiveCanvasSandboxPolicy.containsArabicScript(raw)
        val htmlTagRange = LiveCanvasSandboxPolicy.findHtmlOpeningTagOutsideComments(raw)
        val lower = raw.lowercase()
        val hasFullDoc = htmlTagRange != null || lower.contains("<!doctype")
        if (!hasFullDoc) {
            val langAttr = if (isArabicHtml) """lang="ar" dir="rtl"""" else """lang="en""""
            return """
                <!DOCTYPE html>
                <html $langAttr>
                <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>${escapeHtml(artifact.title)}</title>
                $cssTag
                </head>
                <body>
                $raw
                $jsTag
                </body>
                </html>
            """.trimIndent()
        }
        var doc = if (isArabicHtml) {
            LiveCanvasSandboxPolicy.applyArabicRtlToHtmlRootTag(raw, htmlTagRange = htmlTagRange, hasArabic = true)
        } else {
            raw
        }
        if (cssTag.isNotBlank()) {
            val closeHeadIdx = doc.lowercase().indexOf("</head>")
            doc = if (closeHeadIdx >= 0) {
                doc.substring(0, closeHeadIdx) + cssTag + doc.substring(closeHeadIdx)
            } else {
                val htmlMatch = Regex("<html[^>]*>", RegexOption.IGNORE_CASE).find(doc)
                if (htmlMatch != null) {
                    val idx = htmlMatch.range.last + 1
                    doc.substring(0, idx) + "\n<head>$cssTag</head>\n" + doc.substring(idx)
                } else {
                    "$cssTag\n$doc"
                }
            }
        }
        if (jsTag.isNotBlank()) {
            val closeBodyIdx = doc.lowercase().lastIndexOf("</body>")
            doc = if (closeBodyIdx >= 0) {
                doc.substring(0, closeBodyIdx) + jsTag + doc.substring(closeBodyIdx)
            } else {
                doc + jsTag
            }
        }
        return doc
    }

    /**
     * Clean standalone export content for ANY artifact kind (never leaks Harmony's internal bridge!).
     */
    fun buildExportableContent(artifact: WebArtifact): String = when (artifact.kind) {
        WebArtifact.Kind.HTML -> buildExportableHtml(artifact)
        else -> artifact.displaySource
    }

    /**
     * Pure WhatsApp / Gmail document-share descriptor: always attaches as a real file with
     * clean filename, exact MIME type, subject, and **zero** `EXTRA_TEXT` fallback.
     */
    fun buildShareSpec(artifact: WebArtifact): ArtifactShareSpec = ArtifactShareSpec(
        fileName = artifact.resolvedFileName,
        mimeType = artifact.mimeType,
        subject = artifact.title,
        content = buildExportableContent(artifact),
        includeInlineExtraText = false,
    )

    /**
     * Strict WebView `shouldInterceptRequest` allowlist: allows ONLY exact `HARMONY_BASE_URL`,
     * `data:` URIs, and same-origin `blob:https://harmony.local/` URIs (blocks external HTTPS/HTTP,
     * `file://`, `content://`, `intent://`, `ws://`, `javascript:`, and `harmony.local` subpaths!).
     */
    fun isAllowedSandboxRequestUrl(url: String): Boolean {
        if (url.isEmpty()) return false
        return url == HARMONY_BASE_URL ||
            url.startsWith("data:") ||
            url.startsWith("blob:$HARMONY_BASE_URL")
    }

    /**
     * Wraps `artifact` into a strict zero-network HTML5 document with mandatory CSP and a
     * `window.onerror` / `unhandledrejection` console bridge (zero `@JavascriptInterface`).
     * Supports interactive HTML, responsive SVG, offline sortable CSV tables, formatted Markdown
     * reader, and pretty-printed JSON viewer.
     */
    fun buildSandboxedHtml(
        artifact: WebArtifact,
        desktopViewport: Boolean = false,
        isDarkTheme: Boolean = true,
        tashkeelStyleBlock: String = "",
        isArabicUi: Boolean = false,
    ): String {
        val viewportContent = if (desktopViewport) {
            "width=1024, initial-scale=0.38, user-scalable=yes"
        } else {
            "width=device-width, initial-scale=1.0, user-scalable=yes"
        }
        val safeTashkeelStyle = if (
            tashkeelStyleBlock.isNotBlank() &&
            !TashkeelKitabEngine.isSacredQuranOrTajweedText(artifact.htmlBody)
        ) {
            "\n$tashkeelStyleBlock"
        } else {
            ""
        }
        val securityHead = """
            <meta charset="utf-8">
            <meta name="viewport" content="$viewportContent">
            <meta http-equiv="Content-Security-Policy" content="$STRICT_OFFLINE_CSP">
            <script>
            (function(){
              window.onerror = function(msg, src, line, col) {
                console.error("$ERROR_CONSOLE_PREFIX" + msg + (line ? " (line " + line + ")" : ""));
                return false;
              };
              window.addEventListener("unhandledrejection", function(e) {
                var r = e && e.reason ? (e.reason.message || String(e.reason)) : "Unhandled Promise rejection";
                console.error("$ERROR_CONSOLE_PREFIX" + r);
              });
            })();
            </script>$safeTashkeelStyle
        """.trimIndent()

        val bg = if (isDarkTheme) "#0E1015" else "#FFFFFF"
        val fg = if (isDarkTheme) "#F1F5F9" else "#0F172A"
        val sub = if (isDarkTheme) "#94A3B8" else "#475569"
        val card = if (isDarkTheme) "#171A22" else "#F8FAFC"
        val border = if (isDarkTheme) "#242834" else "#E2E8F0"

        return when (artifact.kind) {
            WebArtifact.Kind.SVG -> {
                val svgRtl = LiveCanvasSandboxPolicy.containsArabicScript(artifact.htmlBody)
                val svgLang = if (svgRtl) "ar" else "en"
                val svgDir = if (svgRtl) "rtl" else "ltr"
                """
                <!DOCTYPE html>
                <html lang="$svgLang" dir="$svgDir">
                <head>
                $securityHead
                <style>
                  html, body { margin: 0; padding: 16px; min-height: 100vh; box-sizing: border-box; display: flex; align-items: center; justify-content: center; background: $bg; color: $fg; font-family: system-ui, -apple-system, sans-serif; }
                  svg { max-width: 100%; height: auto; }
                </style>
                </head>
                <body>
                ${LiveCanvasSandboxPolicy.sanitizeHtmlMarkup(artifact.htmlBody)}
                </body>
                </html>
                """.trimIndent()
            }

            WebArtifact.Kind.CSV -> buildSortableCsvTableHtml(artifact, securityHead, bg, fg, sub, card, border, isArabicUi = isArabicUi)

            WebArtifact.Kind.MARKDOWN -> buildMarkdownReaderHtml(artifact, securityHead, bg, fg, sub, card, border)

            WebArtifact.Kind.JSON -> buildJsonViewerHtml(artifact, securityHead, bg, fg, sub, card, border)

            WebArtifact.Kind.CODE -> """
                <!DOCTYPE html>
                <html lang="en">
                <head>
                $securityHead
                <style>
                  html, body { margin: 0; padding: 14px; background: $bg; color: $fg; font-family: ui-monospace, monospace; font-size: 13px; line-height: 1.5; }
                  pre { margin: 0; white-space: pre; overflow-x: auto; }
                </style>
                </head>
                <body><pre>${escapeHtml(artifact.displaySource)}</pre></body>
                </html>
            """.trimIndent()

            WebArtifact.Kind.HTML -> buildSandboxedHtmlDocument(artifact, securityHead, isDarkTheme)
        }
    }

    /**
     * Injects a strict zero-network Content-Security-Policy `<meta>` tag into arbitrary HTML
     * (reused by Creative Studio's sandboxed WebView preview) using comment-aware tag scanning so
     * HTML comments like `<!-- <head> -->` can NEVER trap the CSP directive inside a comment.
     */
    fun injectStrictOfflineCsp(rawHtml: String): String {
        val cspMeta = """<meta http-equiv="Content-Security-Policy" content="$STRICT_OFFLINE_CSP">"""
        return injectSecurityHead(rawHtml, cspMeta)
    }

    /**
     * Safely injects [headSnippet] into an HTML document while skipping all HTML comments
     * (`<!-- ... -->`) and ensuring injection occurs BEFORE any `<script>` or active content tag
     * so `<!-- <head> -->` / `<!-- <html> -->` tricks cannot neutralize CSP or security shims.
     */
    fun injectSecurityHead(rawHtml: String, headSnippet: String): String {
        val doc = rawHtml
        if (doc.isBlank()) {
            return "<!DOCTYPE html><html lang=\"en\"><head>\n$headSnippet\n</head><body></body></html>"
        }
        val scan = scanHtmlInsertionPointsOutsideComments(doc)
        val scriptPos = scan.firstActiveTagStart
        if (scan.headTagEnd != null && (scriptPos == null || scan.headTagEnd <= scriptPos)) {
            val idx = scan.headTagEnd
            return doc.substring(0, idx) + "\n$headSnippet\n" + doc.substring(idx)
        }
        if (scan.htmlTagEnd != null && (scriptPos == null || scan.htmlTagEnd <= scriptPos)) {
            val idx = scan.htmlTagEnd
            return doc.substring(0, idx) + "\n<head>\n$headSnippet\n</head>\n" + doc.substring(idx)
        }
        if (scan.doctypeEnd != null && (scriptPos == null || scan.doctypeEnd <= scriptPos)) {
            val idx = scan.doctypeEnd
            return doc.substring(0, idx) + "\n<head>\n$headSnippet\n</head>\n" + doc.substring(idx)
        }
        return "<head>\n$headSnippet\n</head>\n$doc"
    }

    private val HTML5_RAW_OR_RCDATA_ELEMENTS = setOf(
        "script",
        "style",
        "title",
        "textarea",
        "xmp",
        "noembed",
        "noframes",
        "noscript",
        "iframe",
    )

    private data class HtmlScanPoints(
        val hasFullDoc: Boolean,
        val doctypeEnd: Int?,
        val htmlTagEnd: Int?,
        val headTagEnd: Int?,
        val firstActiveTagStart: Int?,
    )

    private fun scanHtmlInsertionPointsOutsideComments(doc: String): HtmlScanPoints {
        val len = doc.length
        var i = 0
        var doctypeEnd: Int? = null
        var htmlTagEnd: Int? = null
        var headTagEnd: Int? = null
        var firstActiveTagStart: Int? = null

        while (i < len) {
            val ch = doc[i]
            if (ch != '<') {
                // Non-whitespace text outside <head> implicitly opens <body> in HTML5!
                if (!ch.isWhitespace() && headTagEnd == null && firstActiveTagStart == null) {
                    firstActiveTagStart = i
                }
                i++
                continue
            }
            // Skip HTML5 comments including abrupt-closing (<!-->, <!--->) and bang-closing (--!>) per WHATWG §13.2.5.42–48
            if (i + 3 < len && doc[i + 1] == '!' && doc[i + 2] == '-' && doc[i + 3] == '-') {
                i = LiveCanvasSandboxPolicy.findHtmlCommentEnd(doc, i)
                continue
            }
            // Match <!DOCTYPE ...> outside comments
            if (doctypeEnd == null && doc.regionMatches(i, "<!doctype", 0, 9, ignoreCase = true)) {
                val endGt = doc.indexOf('>', i + 9)
                if (endGt >= 0) {
                    doctypeEnd = endGt + 1
                    i = endGt + 1
                    continue
                }
            }
            // Parse opening tag name (ASCII letters)
            if (i + 1 < len && doc[i + 1].isLetter()) {
                var nameEnd = i + 1
                while (nameEnd < len && (doc[nameEnd].isLetterOrDigit() || doc[nameEnd] == '-')) {
                    nameEnd++
                }
                val tagName = doc.substring(i + 1, nameEnd).lowercase()
                val tagClose = findHtmlTagClose(doc, nameEnd)
                if (tagClose >= 0) {
                    when (tagName) {
                        "html" -> if (htmlTagEnd == null) htmlTagEnd = tagClose + 1
                        "head" -> if (headTagEnd == null && firstActiveTagStart == null) headTagEnd = tagClose + 1
                        else -> {
                            // ANY non-<html>/non-<head> element (including <div>, <p>, <body>, <video>,
                            // <audio>, <details>, <math>, <template>, <title>, <script>, etc.) either
                            // opens an implicit <head> or implicit <body> in HTML5; record it so CSP
                            // injection ALWAYS happens strictly BEFORE it (#199 P1-4).
                            if (firstActiveTagStart == null) firstActiveTagStart = i
                        }
                    }
                    // <plaintext> consumes the remainder of the document per WHATWG HTML5 §13.2.5.7
                    if (tagName == "plaintext") {
                        break
                    }
                    // Skip ALL HTML5 RCDATA/RAWTEXT elements so fake "<head>" inside <title>,
                    // <textarea>, <xmp>, <noembed>, <noframes>, <noscript>, <iframe>, <script>,
                    // or <style> can NEVER hijack CSP injection!
                    if (tagName in HTML5_RAW_OR_RCDATA_ELEMENTS) {
                        val rawEnd = LiveCanvasSandboxPolicy.findHtmlRawTextEnd(doc, tagClose + 1, tagName)
                        i = rawEnd
                        continue
                    }
                    i = tagClose + 1
                    continue
                }
            }
            i++
        }

        val hasFullDoc = doctypeEnd != null || htmlTagEnd != null
        return HtmlScanPoints(
            hasFullDoc = hasFullDoc,
            doctypeEnd = doctypeEnd,
            htmlTagEnd = htmlTagEnd,
            headTagEnd = headTagEnd,
            firstActiveTagStart = firstActiveTagStart,
        )
    }

    internal fun findHtmlTagClose(doc: String, startIdx: Int): Int =
        LiveCanvasSandboxPolicy.findHtmlTagCloseStrict(doc, startIdx)

    private fun buildSandboxedHtmlDocument(
        artifact: WebArtifact,
        securityHead: String,
        isDarkTheme: Boolean = false,
    ): String {
        val raw = LiveCanvasSandboxPolicy.sanitizeHtmlMarkup(artifact.htmlBody)
        val cssTag = if (artifact.stitchedCss.isNotBlank()) {
            "\n<style>\n${artifact.stitchedCss}\n</style>\n"
        } else {
            ""
        }
        val jsTag = if (artifact.stitchedJs.isNotBlank()) {
            "\n<script>\n${artifact.stitchedJs}\n</script>\n"
        } else {
            ""
        }
        val bg = if (isDarkTheme) "#0E1015" else "#FFFFFF"
        val fg = if (isDarkTheme) "#F1F5F9" else "#0F172A"
        val colorScheme = if (isDarkTheme) "dark" else "light"
        val isArabicHtml = LiveCanvasSandboxPolicy.containsArabicScript(raw)
        val fragLang = if (isArabicHtml) "ar" else "en"
        val fragDir = if (isArabicHtml) "rtl" else "ltr"

        val scan = scanHtmlInsertionPointsOutsideComments(raw)
        if (!scan.hasFullDoc) {
            return """
                <!DOCTYPE html>
                <html lang="$fragLang" dir="$fragDir">
                <head>
                $securityHead
                <style>
                  :root { color-scheme: $colorScheme; }
                  html, body { margin: 0; padding: 16px; background: $bg; color: $fg; font-family: system-ui, -apple-system, Roboto, sans-serif; line-height: 1.5; }
                </style>
                $cssTag
                </head>
                <body>
                $raw
                $jsTag
                </body>
                </html>
            """.trimIndent()
        }

        val normalizedRaw = if (isArabicHtml) {
            LiveCanvasSandboxPolicy.applyArabicRtlToHtmlRootTag(raw, hasArabic = true)
        } else {
            raw
        }
        // Zero-specificity dark-mode readability fallback so full HTML documents without explicit
        // body colors remain readable on Harmony's dark WebView canvas while author CSS overrides freely.
        val darkFallbackStyle = if (isDarkTheme) {
            "\n<style>:root { color-scheme: dark; } :where(html, body) { color: $fg; }</style>"
        } else {
            ""
        }
        var doc = injectSecurityHead(normalizedRaw, "$securityHead$darkFallbackStyle$cssTag")

        if (jsTag.isNotBlank()) {
            val closeBodyIdx = doc.lowercase().lastIndexOf("</body>")
            doc = if (closeBodyIdx >= 0) {
                doc.substring(0, closeBodyIdx) + jsTag + doc.substring(closeBodyIdx)
            } else {
                doc + jsTag
            }
        }
        return doc
    }

    private fun buildSortableCsvTableHtml(
        artifact: WebArtifact,
        securityHead: String,
        bg: String,
        fg: String,
        sub: String,
        card: String,
        border: String,
        isArabicUi: Boolean = false,
    ): String {
        val delim = if (artifact.languageHint == "tsv" || artifact.fileName.endsWith(".tsv", true)) '\t' else ','
        val rows = parseCsvRows(artifact.htmlBody, delim)
        val headers = rows.firstOrNull().orEmpty()
        val dataRows = if (rows.size > 1) rows.drop(1) else emptyList()
        val headHtml = headers.mapIndexed { idx, h ->
            "<th data-col=\"$idx\">${escapeHtml(h)}</th>"
        }.joinToString("")
        val bodyHtml = dataRows.joinToString("\n") { r ->
            val cells = (0 until maxOf(headers.size, r.size)).joinToString("") { i ->
                "<td>${escapeHtml(r.getOrElse(i) { "" })}</td>"
            }
            "<tr>$cells</tr>"
        }
        val metaSummary = if (isArabicUi) {
            "${escapeHtml(artifact.title)} · \u2066${dataRows.size}\u2069 صف · اضغط على أي عنوان عمود للفرز"
        } else {
            "${escapeHtml(artifact.title)} · ${dataRows.size} rows · Tap any column header to sort"
        }
        return """
            <!DOCTYPE html>
            <html dir="auto">
            <head>
            $securityHead
            <style>
              body { margin: 0; padding: 14px; background: $bg; color: $fg; font-family: system-ui, -apple-system, sans-serif; }
              .meta { font-size: 12px; color: $sub; margin-bottom: 10px; }
              .wrap { overflow-x: auto; border: 1px solid $border; border-radius: 10px; }
              table { width: 100%; border-collapse: collapse; font-size: 13px; }
              th { background: $card; text-align: start; padding: 9px 12px; border-bottom: 1px solid $border; cursor: pointer; position: sticky; top: 0; user-select: none; }
              th:hover { opacity: 0.85; }
              td { padding: 8px 12px; border-bottom: 1px solid $border; }
              tr:nth-child(even) td { background: ${if (bg == "#0E1015") "#13161E" else "#F8FAFC"}; }
            </style>
            </head>
            <body>
            <div class="meta">$metaSummary</div>
            <div class="wrap"><table id="t"><thead><tr>$headHtml</tr></thead><tbody>$bodyHtml</tbody></table></div>
            <script>
              (function(){
                var t = document.getElementById('t'), dir = {};
                t.querySelectorAll('th').forEach(function(th){
                  th.addEventListener('click', function(){
                    var c = parseInt(th.getAttribute('data-col'), 10);
                    dir[c] = !dir[c];
                    var tb = t.tBodies[0], rs = Array.prototype.slice.call(tb.rows);
                    rs.sort(function(a, b){
                      var av = (a.cells[c] ? a.cells[c].textContent : '').trim();
                      var bv = (b.cells[c] ? b.cells[c].textContent : '').trim();
                      var an = parseFloat(av.replace(/,/g,'')), bn = parseFloat(bv.replace(/,/g,''));
                      var cmp = (!isNaN(an) && !isNaN(bn)) ? (an - bn) : av.localeCompare(bv);
                      return dir[c] ? cmp : -cmp;
                    });
                    rs.forEach(function(r){ tb.appendChild(r); });
                  });
                });
              })();
            </script>
            </body>
            </html>
        """.trimIndent()
    }

    private fun buildMarkdownReaderHtml(
        artifact: WebArtifact,
        securityHead: String,
        bg: String,
        fg: String,
        sub: String,
        card: String,
        border: String,
    ): String {
        val blocks = MarkdownParser.parse(artifact.htmlBody)
        val bodyHtml = buildString {
            for (b in blocks) {
                when (b) {
                    is MdBlock.Heading -> appendLine("<h${b.level.coerceIn(1, 4)}>${renderInlineHtml(b.text)}</h${b.level.coerceIn(1, 4)}>")
                    is MdBlock.Paragraph -> appendLine("<p>${renderInlineHtml(b.text)}</p>")
                    is MdBlock.Quote -> appendLine("<blockquote>${renderInlineHtml(b.text)}</blockquote>")
                    is MdBlock.CodeBlock -> appendLine("<pre><code>${escapeHtml(b.code)}</code></pre>")
                    is MdBlock.BulletList -> {
                        appendLine("<ul>")
                        b.items.forEach { appendLine("<li>${renderInlineHtml(it)}</li>") }
                        appendLine("</ul>")
                    }
                    is MdBlock.NumberedList -> {
                        appendLine("<ol>")
                        b.items.forEach { appendLine("<li>${renderInlineHtml(it.second)}</li>") }
                        appendLine("</ol>")
                    }
                    is MdBlock.Table -> {
                        appendLine("<div class=\"wrap\"><table><thead><tr>")
                        b.headers.forEach { append("<th>${renderInlineHtml(it)}</th>") }
                        appendLine("</tr></thead><tbody>")
                        b.rows.forEach { r ->
                            append("<tr>")
                            r.forEach { append("<td>${renderInlineHtml(it)}</td>") }
                            appendLine("</tr>")
                        }
                        appendLine("</tbody></table></div>")
                    }
                    is MdBlock.PoetryBlock -> {
                        appendLine("<div class=\"poetry\" dir=\"rtl\">")
                        b.couplets.forEach { c ->
                            append("<div class=\"bayt\"><span>${escapeHtml(c.sadr)}</span>")
                            if (c.ajuz.isNotBlank()) {
                                append("<span>${escapeHtml(c.ajuz)}</span>")
                            }
                            appendLine("</div>")
                        }
                        appendLine("</div>")
                    }
                }
            }
        }
        return """
            <!DOCTYPE html>
            <html dir="auto">
            <head>
            $securityHead
            <style>
              body { margin: 0 auto; max-width: 760px; padding: 18px; background: $bg; color: $fg; font-family: system-ui, -apple-system, sans-serif; line-height: 1.65; }
              h1, h2, h3 { margin-top: 1.2em; margin-bottom: 0.4em; }
              pre { background: $card; border: 1px solid $border; border-radius: 10px; padding: 12px; overflow-x: auto; direction: ltr; text-align: left; }
              code { font-family: ui-monospace, monospace; font-size: 0.9em; }
              blockquote { border-inline-start: 3px solid #38BDF8; margin: 12px 0; padding: 4px 12px; color: $sub; }
              .wrap { overflow-x: auto; margin: 12px 0; }
              table { width: 100%; border-collapse: collapse; font-size: 13px; }
              th, td { border: 1px solid $border; padding: 7px 10px; text-align: start; }
              th { background: $card; }
              .poetry { background: $card; border: 1px solid $border; border-radius: 12px; padding: 14px 16px; margin: 12px 0; line-height: 1.85; }
              .bayt { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 6px 20px; text-align: center; margin: 6px 0; }
            </style>
            </head>
            <body>
            $bodyHtml
            </body>
            </html>
        """.trimIndent()
    }

    private fun buildJsonViewerHtml(
        artifact: WebArtifact,
        securityHead: String,
        bg: String,
        fg: String,
        sub: String,
        card: String,
        border: String,
    ): String {
        val raw = artifact.htmlBody.trim()
        val pretty = runCatching {
            when {
                raw.startsWith("{") -> JSONObject(raw).toString(2)
                raw.startsWith("[") -> JSONArray(raw).toString(2)
                else -> raw
            }
        }.getOrDefault(raw)
        return """
            <!DOCTYPE html>
            <html lang="en">
            <head>
            $securityHead
            <style>
              body { margin: 0; padding: 14px; background: $bg; color: $fg; font-family: ui-monospace, monospace; font-size: 12.5px; line-height: 1.5; }
              .meta { font-family: system-ui, sans-serif; font-size: 12px; color: $sub; margin-bottom: 10px; }
              pre { margin: 0; background: $card; border: 1px solid $border; border-radius: 10px; padding: 12px; overflow-x: auto; }
            </style>
            </head>
            <body>
            <div class="meta">${escapeHtml(artifact.title)} · JSON</div>
            <pre>${escapeHtml(pretty)}</pre>
            </body>
            </html>
        """.trimIndent()
    }

    private fun parseCsvRows(raw: String, delim: Char): List<List<String>> {
        val out = ArrayList<List<String>>()
        val row = ArrayList<String>()
        val cell = StringBuilder()
        var inQ = false
        var i = 0
        while (i < raw.length && out.size < 500) {
            val ch = raw[i]
            if (inQ) {
                if (ch == '"') {
                    if (i + 1 < raw.length && raw[i + 1] == '"') {
                        cell.append('"')
                        i += 2
                        continue
                    } else {
                        inQ = false
                    }
                } else {
                    cell.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQ = true
                    delim -> {
                        row += cell.toString().trim()
                        cell.setLength(0)
                    }
                    '\n', '\r' -> {
                        if (ch == '\r' && i + 1 < raw.length && raw[i + 1] == '\n') i++
                        row += cell.toString().trim()
                        cell.setLength(0)
                        if (row.any { it.isNotEmpty() }) out += row.toList()
                        row.clear()
                    }
                    else -> cell.append(ch)
                }
            }
            i++
        }
        if (out.size < 500 && (cell.isNotEmpty() || row.isNotEmpty())) {
            row += cell.toString().trim()
            if (row.any { it.isNotEmpty() }) out += row.toList()
        }
        return out
    }

    private fun renderInlineHtml(text: String): String {
        var s = escapeHtml(text)
        s = Regex("`([^`]+)`").replace(s, "<code>$1</code>")
        s = Regex("\\*\\*([^*]+)\\*\\*").replace(s, "<strong>$1</strong>")
        s = Regex("\\*([^*]+)\\*").replace(s, "<em>$1</em>")
        return s
    }

    private fun escapeHtml(raw: String): String = raw
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    private fun extractTitle(html: String): String? {
        val m = TITLE_RE.find(html) ?: return null
        return m.groupValues[1].trim().takeIf { it.isNotBlank() }
    }

    private fun extractH1(html: String): String? {
        val m = H1_RE.find(html) ?: return null
        return m.groupValues[1].trim().takeIf { it.isNotBlank() }
    }

    private fun extractMarkdownHeading(md: String): String? {
        val m = MD_H1_RE.find(md) ?: return null
        return m.groupValues[1].trim().takeIf { it.isNotBlank() }
    }
}

/**
 * Shares any [WebArtifact] directly as a real file attachment via `FileProvider` so WhatsApp,
 * Gmail, Outlook, and Android 12–16 Share Sheet attach `solar-calculator.html` / `table.csv` /
 * `report.md` cleanly as a document (NEVER raw inline `EXTRA_TEXT`!).
 */
fun shareArtifactExternally(
    context: Context,
    artifact: WebArtifact,
    isIncognito: Boolean = false,
    isArabic: Boolean = false,
    onToast: (String) -> Unit = {},
) {
    runCatching {
        val spec = ArtifactExtractor.buildShareSpec(artifact)
        val outFile = MediaCache.writeNamedExportFile(
            context = context,
            fileName = spec.fileName,
            content = spec.content,
        )
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = spec.mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, spec.subject)
            clipData = ClipData.newRawUri(spec.fileName, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooserTitle = if (isArabic) "مشاركة \u2066${spec.fileName}\u2069" else "Share ${spec.fileName}"
        context.startActivity(Intent.createChooser(shareIntent, chooserTitle))
        if (isIncognito) {
            onToast(
                if (isArabic) {
                    "تمت مشاركة \u2066${spec.fileName}\u2069 (يُمسح الملف المؤقت عند إغلاق المحادثة المؤقتة)"
                } else {
                    "Shared ${spec.fileName} (temp file cleared on Temporary Chat exit)"
                },
            )
        }
    }.onFailure {
        onToast(
            if (isArabic) {
                "تعذّرت مشاركة \u2066${artifact.resolvedFileName}\u2069"
            } else {
                "Unable to share ${artifact.resolvedFileName}"
            },
        )
    }
}

/**
 * Google Play-hardened offline full-screen live Web/HTML/SVG/CSV/Markdown Artifact Previewer.
 *
 * Security guarantees:
 * - Zero `@JavascriptInterface`
 * - `blockNetworkLoads = true`, `allowFileAccess = false`, `allowContentAccess = false`,
 *   `domStorageEnabled = false`, `databaseEnabled = false`, `MIXED_CONTENT_NEVER_ALLOW`,
 *   `setSupportMultipleWindows(false)`, `javaScriptCanOpenWindowsAutomatically = false`,
 *   `setGeolocationEnabled(false)`, `CookieManager.setAcceptCookie(false)`
 * - `shouldOverrideUrlLoading` blocks ALL navigation; `shouldInterceptRequest` enforces exact
 *   `ArtifactExtractor.isAllowedSandboxRequestUrl` and returns HTTP `403` for everything else
 * - `WebChromeClient` cancels JS alert/confirm/prompt/beforeunload loops & denies permissions
 * - `onRenderProcessGone` recovers cleanly via `key(renderGeneration)` recreation on Reload
 * - Mandatory strict offline CSP injected into every rendered document
 */
@Composable
fun LiveArtifactDialog(
    artifact: WebArtifact,
    onDismiss: () -> Unit,
    onAskQwenToFix: (WebArtifact, String) -> Unit,
    isIncognito: Boolean = false,
    onToast: (String) -> Unit = {},
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        LiveArtifactPaneContent(
            artifact = artifact,
            onDismiss = onDismiss,
            onAskQwenToFix = onAskQwenToFix,
            isIncognito = isIncognito,
            onToast = onToast,
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
        )
    }
}

private fun destroyWebViewSafely(view: WebView?, isIncognito: Boolean = false) {
    if (view == null) return
    runCatching {
        view.stopLoading()
        view.loadUrl("about:blank")
        view.clearHistory()
        if (isIncognito) {
            view.clearCache(true)
            runCatching { CookieManager.getInstance().removeAllCookies(null) }
            runCatching { WebStorage.getInstance().deleteAllData() }
        }
        (view.parent as? ViewGroup)?.removeView(view)
        view.removeAllViews()
        view.destroy()
    }
}

/**
 * Reusable hardened offline HTML/SVG/CSV/Markdown/JSON sandbox pane used both full-screen in
 * [LiveArtifactDialog] (phones) and side-by-side 50/50 split-pane alongside Chat on tablets.
 */
@OptIn(ExperimentalLayoutApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun LiveArtifactPaneContent(
    artifact: WebArtifact,
    onDismiss: () -> Unit,
    onAskQwenToFix: (WebArtifact, String) -> Unit,
    modifier: Modifier = Modifier,
    isIncognito: Boolean = false,
    onToast: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val isDark = LocalHarmonyDarkTheme.current
    val isArabicUi = LocalLayoutDirection.current == LayoutDirection.Rtl
    val strings = LocalAppStrings.current
    val previewOptionsDesc = if (isArabicUi) "خيارات المعاينة" else "Preview options"
    val mobileViewportLabel = if (isArabicUi) "عرض الهاتف" else "Mobile viewport"
    val desktopViewportLabel = if (isArabicUi) "عرض سطح المكتب" else "Desktop viewport"
    val reloadPreviewLabel = if (isArabicUi) "إعادة تحميل المعاينة" else "Reload preview"
    val switchToMobileDesc = if (isArabicUi) "التبديل إلى عرض الهاتف" else "Switch to mobile viewport"
    val switchToDesktopDesc = if (isArabicUi) "التبديل إلى عرض سطح المكتب 1024px" else "Switch to desktop 1024px viewport"
    var lastAlertToastAtMs by remember(artifact) { mutableStateOf(0L) }
    val shellBg = if (isDark) Color(0xFF0A0C10) else Color(0xFFF8FAFC)
    val barBg = if (isDark) Color(0xFF0E1015) else Color(0xFFFFFFFF)
    val pillBg = if (isDark) Color(0xFF171A22) else Color(0xFFF1F5F9)
    val pillBorder = if (isDark) Color(0xFF242834) else Color(0xFFE2E8F0)
    val titleFg = if (isDark) Color(0xFFF1F5F9) else Color(0xFF0F172A)
    val subFg = if (isDark) Color(0xFF94A3B8) else Color(0xFF475569)
    val iconFg = if (isDark) Color(0xFFCBD5E1) else Color(0xFF334155)
    val codeBg = if (isDark) Color(0xFF06080C) else Color(0xFFF1F5F9)
    val codeFg = if (isDark) Color(0xFFE2E8F0) else Color(0xFF0F172A)

    val artifactKey = remember(artifact) { "${artifact.resolvedFileName}:${artifact.displaySource.hashCode()}" }
    val tashkeelState = LocalTashkeelRenderState.current
    val tashkeelStateRef = remember { AtomicReference(tashkeelState) }
    tashkeelStateRef.set(tashkeelState)
    val hasEligibleArabic = remember(artifact) {
        artifact.supportsRichPreview &&
            TashkeelKitabEngine.containsArabicScript(artifact.htmlBody) &&
            !TashkeelKitabEngine.isSacredQuranOrTajweedText(artifact.htmlBody)
    }
    var canvasTashkeelMode by remember(artifactKey, tashkeelState.mode) { mutableStateOf(tashkeelState.mode) }
    var showCode by rememberSaveable(artifactKey) { mutableStateOf(!artifact.supportsRichPreview) }
    var desktopMode by rememberSaveable(artifactKey) { mutableStateOf(false) }
    var reloadNonce by remember(artifactKey) { mutableIntStateOf(0) }
    var renderGeneration by remember(artifactKey) { mutableIntStateOf(0) }
    var rendererCrashed by remember(artifactKey) { mutableStateOf(false) }
    var runtimeError by remember(artifactKey) { mutableStateOf<String?>(null) }
    var showOverflowMenu by remember { mutableStateOf(false) }

    val tashkeelStyleBlock = remember(artifact, isDark, tashkeelState, canvasTashkeelMode) {
        TashkeelKitabEngine.buildWebViewStyleBlockForState(
            state = tashkeelState,
            htmlContent = artifact.htmlBody,
            isDarkTheme = isDark,
            modeOverride = canvasTashkeelMode,
        )
    }
    val sandboxedHtml = remember(artifact, desktopMode, isDark, tashkeelStyleBlock, strings.isArabic) {
        ArtifactExtractor.buildSandboxedHtml(
            artifact = artifact,
            desktopViewport = desktopMode,
            isDarkTheme = isDark,
            tashkeelStyleBlock = tashkeelStyleBlock,
            isArabicUi = strings.isArabic,
        )
    }
    val exportableContent = remember(artifact) {
        ArtifactExtractor.buildExportableContent(artifact)
    }

    // Zero-storage-permission SAF CreateDocument saver (works identically in Normal & Incognito!)
    val saveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(artifact.mimeType),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        context.contentResolver.openOutputStream(uri)?.use { out ->
                            out.write(exportableContent.toByteArray(Charsets.UTF_8))
                            out.flush()
                        } != null
                    }.getOrDefault(false)
                }
                if (ok) {
                    onToast("${strings.artifactSavedPrefix} ${artifact.resolvedFileName}")
                } else {
                    onToast(
                        if (strings.isArabic) {
                            "تعذّر حفظ \u2066${artifact.resolvedFileName}\u2069"
                        } else {
                            "Could not save ${artifact.resolvedFileName}"
                        },
                    )
                }
            }
        }
    }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val reloadPreview: () -> Unit = {
        runtimeError = null
        if (rendererCrashed || webViewRef == null) {
            rendererCrashed = false
            renderGeneration++
        }
        reloadNonce++
    }

    val copyArtifact: () -> Unit = {
        clipboard.nativeClipboard.setPrimaryClip(
            createSensitiveClipData("artifact", exportableContent, sensitive = isIncognito),
        )
        onToast(strings.artifactCopiedToast)
    }

    val saveArtifact: () -> Unit = {
        runCatching { saveDocumentLauncher.launch(artifact.resolvedFileName) }
            .onFailure { onToast(strings.fileSaverUnavailableToast) }
    }

    val shareArtifact: () -> Unit = {
        shareArtifactExternally(
            context = context,
            artifact = artifact,
            isIncognito = isIncognito,
            isArabic = strings.isArabic,
            onToast = onToast,
        )
    }

    Surface(
        color = shellBg,
        modifier = Modifier.fillMaxSize(),
    ) {
        Column(modifier = modifier.fillMaxSize()) {
            // Top control bar (collapses secondary actions into overflow menu on narrow/200% font screens)
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(barBg),
            ) {
                val compactBar = maxWidth < 460.dp || density.fontScale > 1.3f

                @Composable
                fun PreviewCodeSegmentedControl(modifier: Modifier = Modifier) {
                    Surface(
                        color = pillBg,
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, pillBorder),
                        modifier = modifier,
                    ) {
                        Row(modifier = Modifier.padding(2.dp)) {
                            Surface(
                                color = if (!showCode) MaterialTheme.colorScheme.primary else Color.Transparent,
                                shape = RoundedCornerShape(16.dp),
                                onClick = { showCode = false },
                                modifier = Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .semantics {
                                        role = Role.Tab
                                        selected = !showCode
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Default.PlayArrow,
                                        contentDescription = null,
                                        tint = if (!showCode) MaterialTheme.colorScheme.onPrimary else subFg,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        strings.previewTabLabel,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (!showCode) MaterialTheme.colorScheme.onPrimary else subFg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            Surface(
                                color = if (showCode) MaterialTheme.colorScheme.primary else Color.Transparent,
                                shape = RoundedCornerShape(16.dp),
                                onClick = { showCode = true },
                                modifier = Modifier
                                    .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                    .semantics {
                                        role = Role.Tab
                                        selected = showCode
                                    },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Code,
                                        contentDescription = null,
                                        tint = if (showCode) MaterialTheme.colorScheme.onPrimary else subFg,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        strings.codeTabLabel,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = if (showCode) MaterialTheme.colorScheme.onPrimary else subFg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = strings.closeLabel,
                                tint = titleFg,
                            )
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = strings.localizedArtifactTitle(artifact.title, artifact.kind),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = titleFg,
                                maxLines = if (compactBar) 2 else 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.semantics { heading() },
                            )
                            Text(
                                text = "${artifact.resolvedFileName} · ${if (desktopMode) strings.sandboxDesktopLabel else strings.sandboxMobileLabel}",
                                style = MaterialTheme.typography.labelSmall,
                                color = subFg,
                                maxLines = if (compactBar) 2 else 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (!compactBar) {
                            PreviewCodeSegmentedControl()
                        }

                        if (compactBar) {
                            IconButton(
                                onClick = shareArtifact,
                                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                            ) {
                                Icon(
                                    Icons.Default.Share,
                                    contentDescription = strings.artifactShareLabel,
                                    tint = iconFg,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Box {
                                IconButton(
                                    onClick = { showOverflowMenu = true },
                                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                ) {
                                    Icon(
                                        Icons.Default.MoreVert,
                                        contentDescription = previewOptionsDesc,
                                        tint = iconFg,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                                DropdownMenu(
                                    expanded = showOverflowMenu,
                                    onDismissRequest = { showOverflowMenu = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("${strings.artifactSaveLabel} ${artifact.resolvedFileName}") },
                                        leadingIcon = { Icon(Icons.Default.Download, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            saveArtifact()
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(strings.copyLabel) },
                                        leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            copyArtifact()
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (desktopMode) mobileViewportLabel else desktopViewportLabel) },
                                        leadingIcon = {
                                            Icon(
                                                if (desktopMode) Icons.Default.Smartphone else Icons.Default.DesktopWindows,
                                                contentDescription = null,
                                            )
                                        },
                                        onClick = {
                                            showOverflowMenu = false
                                            desktopMode = !desktopMode
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(reloadPreviewLabel) },
                                        leadingIcon = { Icon(Icons.Default.Refresh, contentDescription = null) },
                                        onClick = {
                                            showOverflowMenu = false
                                            reloadPreview()
                                        },
                                    )
                                    if (hasEligibleArabic && tashkeelState.hasWebViewFont) {
                                        DropdownMenuItem(
                                            text = { Text(strings.autoTashkeelModeShortLabel(canvasTashkeelMode)) },
                                            onClick = {
                                                showOverflowMenu = false
                                                val next = canvasTashkeelMode.nextMode()
                                                canvasTashkeelMode = next
                                                onToast(strings.autoTashkeelModeLabel(next))
                                            },
                                        )
                                    }
                                }
                            }
                        } else {
                            if (hasEligibleArabic && tashkeelState.hasWebViewFont) {
                                Surface(
                                    color = if (canvasTashkeelMode.isEnabled) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        pillBg
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(1.dp, pillBorder),
                                    onClick = {
                                        val next = canvasTashkeelMode.nextMode()
                                        canvasTashkeelMode = next
                                        onToast(strings.autoTashkeelModeLabel(next))
                                    },
                                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    ) {
                                        Text(
                                            text = strings.autoTashkeelModeShortLabel(canvasTashkeelMode),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = if (canvasTashkeelMode.isEnabled) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                subFg
                                            },
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                            IconButton(onClick = saveArtifact) {
                                Icon(
                                    Icons.Default.Download,
                                    contentDescription = strings.artifactSaveLabel,
                                    tint = iconFg,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            IconButton(onClick = shareArtifact) {
                                Icon(
                                    Icons.Default.Share,
                                    contentDescription = strings.artifactShareLabel,
                                    tint = iconFg,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            IconButton(onClick = copyArtifact) {
                                Icon(
                                    Icons.Default.ContentCopy,
                                    contentDescription = strings.copyLabel,
                                    tint = iconFg,
                                    modifier = Modifier.size(19.dp),
                                )
                            }
                            IconButton(onClick = { desktopMode = !desktopMode }) {
                                Icon(
                                    imageVector = if (desktopMode) Icons.Default.DesktopWindows else Icons.Default.Smartphone,
                                    contentDescription = if (desktopMode) switchToMobileDesc else switchToDesktopDesc,
                                    tint = iconFg,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            IconButton(onClick = reloadPreview) {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = reloadPreviewLabel,
                                    tint = iconFg,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }

                    if (compactBar) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.Start,
                        ) {
                            PreviewCodeSegmentedControl()
                        }
                    }
                }
            }

            // Body: Hardened Offline WebView or LTR Code Inspector
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (showCode) {
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(codeBg)
                                .verticalScroll(rememberScrollState())
                                .horizontalScroll(rememberScrollState())
                                .padding(14.dp),
                        ) {
                            Text(
                                text = artifact.displaySource,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = codeFg,
                                softWrap = false,
                            )
                        }
                    }
                } else {
                    val webBgColor = if (isDark) {
                        android.graphics.Color.parseColor("#0E1015")
                    } else {
                        android.graphics.Color.WHITE
                    }
                    // key(renderGeneration) guarantees clean WebView recreation after onRenderProcessGone!
                    key(renderGeneration) {
                        val previewWebViewDesc = strings.liveCanvasWebViewDesc
                        val latestHtmlRef = remember { java.util.concurrent.atomic.AtomicReference(sandboxedHtml) }
                        latestHtmlRef.set(sandboxedHtml)
                        AndroidView(
                            modifier = Modifier
                                .fillMaxSize()
                                .semantics { contentDescription = previewWebViewDesc },
                            factory = { ctx ->
                                runCatching { CookieManager.getInstance().setAcceptCookie(false) }
                                WebView(ctx).apply {
                                    setBackgroundColor(webBgColor)
                                    settings.apply {
                                        javaScriptEnabled = true
                                        domStorageEnabled = false
                                        @Suppress("DEPRECATION")
                                        databaseEnabled = false
                                        allowFileAccess = false
                                        allowContentAccess = false
                                        @Suppress("DEPRECATION")
                                        allowFileAccessFromFileURLs = false
                                        @Suppress("DEPRECATION")
                                        allowUniversalAccessFromFileURLs = false
                                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                        blockNetworkLoads = true
                                        cacheMode = WebSettings.LOAD_NO_CACHE
                                        setSupportMultipleWindows(false)
                                        javaScriptCanOpenWindowsAutomatically = false
                                        @Suppress("DEPRECATION")
                                        setGeolocationEnabled(false)
                                        safeBrowsingEnabled = true
                                        useWideViewPort = true
                                        loadWithOverviewMode = true
                                        builtInZoomControls = true
                                        displayZoomControls = false
                                    }
                                    webViewClient = object : WebViewClient() {
                                        override fun shouldOverrideUrlLoading(
                                            view: WebView?,
                                            request: WebResourceRequest?,
                                        ): Boolean = true

                                        @Deprecated("Deprecated in Android API")
                                        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true

                                        override fun shouldInterceptRequest(
                                            view: WebView?,
                                            request: WebResourceRequest?,
                                        ): WebResourceResponse? {
                                            val url = request?.url?.toString().orEmpty()
                                            TashkeelKitabEngine.interceptSandboxedFontRequest(
                                                url = url,
                                                state = tashkeelStateRef.get(),
                                            )?.let { return it }
                                            // Serve the main document on synthetic https://harmony.local/
                                            // with a real HTTP Content-Security-Policy response header (#199 P1-4)
                                            // so no HTML5 parser differential can ever weaken CSP!
                                            if (url == ArtifactExtractor.HARMONY_BASE_URL) {
                                                return LiveCanvasSandboxPolicy.buildCspDocumentResponse(
                                                    latestHtmlRef.get().orEmpty(),
                                                )
                                            }
                                            if (ArtifactExtractor.isAllowedSandboxRequestUrl(url)) {
                                                return super.shouldInterceptRequest(view, request)
                                            }
                                            return WebResourceResponse(
                                                "text/plain",
                                                "UTF-8",
                                                403,
                                                "Forbidden",
                                                emptyMap(),
                                                ByteArrayInputStream(ByteArray(0)),
                                            )
                                        }

                                        override fun onRenderProcessGone(
                                            view: WebView?,
                                            detail: RenderProcessGoneDetail?,
                                        ): Boolean {
                                            destroyWebViewSafely(view, isIncognito = isIncognito)
                                            if (webViewRef === view) {
                                                webViewRef = null
                                            }
                                            rendererCrashed = true
                                            runtimeError = if (strings.isArabic) {
                                                "أعاد النظام تشغيل العارض — اضغط إعادة التحميل"
                                            } else {
                                                "Preview renderer reclaimed by OS — tap Reload"
                                            }
                                            return true
                                        }
                                    }
                                    webChromeClient = object : WebChromeClient() {
                                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                                            val msg = consoleMessage?.message().orEmpty()
                                            if (msg.startsWith(ArtifactExtractor.ERROR_CONSOLE_PREFIX)) {
                                                runtimeError = msg.removePrefix(ArtifactExtractor.ERROR_CONSOLE_PREFIX).trim()
                                            }
                                            return true
                                        }

                                        override fun onJsAlert(
                                            view: WebView?,
                                            url: String?,
                                            message: String?,
                                            result: JsResult?,
                                        ): Boolean {
                                            val clean = message?.trim().orEmpty().take(180)
                                            val now = System.currentTimeMillis()
                                            if (clean.isNotEmpty() && now - lastAlertToastAtMs >= 1_500L) {
                                                lastAlertToastAtMs = now
                                                onToast(clean)
                                            }
                                            result?.cancel()
                                            return true
                                        }

                                        override fun onJsConfirm(
                                            view: WebView?,
                                            url: String?,
                                            message: String?,
                                            result: JsResult?,
                                        ): Boolean {
                                            result?.cancel()
                                            return true
                                        }

                                        override fun onJsPrompt(
                                            view: WebView?,
                                            url: String?,
                                            message: String?,
                                            defaultValue: String?,
                                            result: JsPromptResult?,
                                        ): Boolean {
                                            result?.cancel()
                                            return true
                                        }

                                        override fun onJsBeforeUnload(
                                            view: WebView?,
                                            url: String?,
                                            message: String?,
                                            result: JsResult?,
                                        ): Boolean {
                                            result?.confirm()
                                            return true
                                        }

                                        override fun onPermissionRequest(request: PermissionRequest?) {
                                            request?.deny()
                                        }

                                        override fun onGeolocationPermissionsShowPrompt(
                                            origin: String?,
                                            callback: GeolocationPermissions.Callback?,
                                        ) {
                                            callback?.invoke(origin, false, false)
                                        }
                                    }
                                    webViewRef = this
                                    tag = ""
                                }
                            },
                            update = { view ->
                                view.setBackgroundColor(webBgColor)
                                val fontStamp = tashkeelState.webViewFontFile?.lastModified() ?: 0L
                                val loadSig = "${sandboxedHtml.hashCode()}:$desktopMode:$isDark:$reloadNonce:$renderGeneration:$fontStamp"
                                if (view.tag != loadSig) {
                                    view.tag = loadSig
                                    runtimeError = null
                                    latestHtmlRef.set(sandboxedHtml)
                                    view.loadUrl(ArtifactExtractor.HARMONY_BASE_URL)
                                }
                            },
                            onRelease = { view ->
                                destroyWebViewSafely(view, isIncognito = isIncognito)
                                if (webViewRef === view) {
                                    webViewRef = null
                                }
                            },
                        )
                    }
                }
            }

            // Bottom JS runtime error bar with 1-tap "Ask Qwen4 to fix"
            val errText = runtimeError
            if (errText != null) {
                Surface(
                    color = Color(0xFF2B1216),
                    border = BorderStroke(1.dp, Color(0xFF7F1D1D)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(10.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    shape = RoundedCornerShape(16.dp),
                ) {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "${strings.jsErrorPrefix} $errText",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFCA5A5),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        FilledTonalButton(
                            onClick = {
                                onDismiss()
                                onAskQwenToFix(artifact, errText)
                            },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = Color(0xFF7F1D1D),
                                contentColor = Color.White,
                            ),
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Icon(
                                Icons.Outlined.AutoFixHigh,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(strings.askQwenToFixLabel, fontSize = 11.5.sp)
                        }
                    }
                }
            }
        }
    }
}
