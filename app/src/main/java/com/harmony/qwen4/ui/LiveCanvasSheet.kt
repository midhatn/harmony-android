// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.os.Handler
import android.os.Looper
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.harmony.qwen4.arabic.LocalTashkeelRenderState
import com.harmony.qwen4.arabic.TashkeelKitabEngine
import com.harmony.qwen4.arabic.TashkeelRenderState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@Immutable
data class LiveCanvasBlock(
    val kind: Kind,
    val title: String,
    val source: String,
    val isRtl: Boolean = false,
    val fileName: String = "",
    val stitchedCss: String = "",
    val stitchedJs: String = "",
) {
    enum class Kind { HTML, SVG }

    val displaySource: String
        get() = buildString {
            append(source)
            if (stitchedCss.isNotBlank()) {
                append("\n\n/* --- Stitched CSS --- */\n")
                append(stitchedCss)
            }
            if (stitchedJs.isNotBlank()) {
                append("\n\n// --- Stitched JS ---\n")
                append(stitchedJs)
            }
        }
}

/**
 * Pure JVM-testable zero-network HTML/SVG canvas extractor, comment-safe Arabic RTL document
 * builder, and strict WebView URL perimeter blocker guaranteeing 0 bytes can ever leave the device.
 */
object LiveCanvasSandboxPolicy {

    const val BASE_URL: String = ArtifactExtractor.HARMONY_BASE_URL
    const val STRICT_OFFLINE_CSP: String = ArtifactExtractor.STRICT_OFFLINE_CSP
    const val ERROR_CONSOLE_PREFIX: String = ArtifactExtractor.ERROR_CONSOLE_PREFIX
    const val BLOCKED_HTTP_STATUS: Int = 403

    private val HTML_LANGS = setOf("html", "htm")
    private val SVG_LANGS = setOf("svg")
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
    private val HTML_ENTITY_RE = Regex("&(?:#x([0-9a-fA-F]{1,6})|#(\\d{1,7})|([a-zA-Z]{2,12}));?")
    private val DIR_ATTR_RE = Regex("""\bdir\s*=\s*["']?\s*(rtl|ltr|auto)\b""", RegexOption.IGNORE_CASE)
    private val LANG_ATTR_RE = Regex("""\blang\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)

    /**
     * Detects Arabic script characters across standard Arabic, Supplement, Extended-A/B
     * (Unicode 14.0 `0x0870..0x08FF`), and Presentation Forms A/B blocks.
     */
    fun containsArabicScript(text: String): Boolean {
        for (ch in text) {
            val cp = ch.code
            if (cp in 0x0600..0x06FF ||
                cp in 0x0750..0x077F ||
                cp in 0x0870..0x08FF ||
                cp in 0xFB50..0xFDFF ||
                cp in 0xFE70..0xFEFF
            ) {
                return true
            }
        }
        return false
    }

    /** Detects all fenced `html` / `htm` / `svg` blocks in an assistant Markdown message. */
    fun detectCanvasBlocks(markdown: String): List<LiveCanvasBlock> {
        if (markdown.isBlank()) return emptyList()
        val blocks = MarkdownParser.parseCached(markdown)
        val out = mutableListOf<LiveCanvasBlock>()
        for (b in blocks) {
            val cb = b as? MdBlock.CodeBlock ?: continue
            val code = cb.code.trim()
            if (code.isEmpty()) continue
            val (normLang, fileHint) = ArtifactExtractor.parseFenceHeader(cb.lang)
            val ext = fileHint.substringAfterLast('.', "").lowercase()
            val kind = when {
                normLang in HTML_LANGS || ext == "html" || ext == "htm" -> LiveCanvasBlock.Kind.HTML
                normLang in SVG_LANGS || ext == "svg" -> LiveCanvasBlock.Kind.SVG
                else -> continue
            }
            val title = ArtifactExtractor.fromSingleCodeBlock(cb.lang, code)?.title
                ?: if (kind == LiveCanvasBlock.Kind.SVG) "SVG Preview" else "HTML Preview"
            val explicitDir = findHtmlOpeningTagOutsideComments(code)
                ?.let { range -> DIR_ATTR_RE.find(code.substring(range))?.groupValues?.getOrNull(1) }
            val rtl = explicitDir?.equals("rtl", ignoreCase = true) ?: containsArabicScript(code)
            out += LiveCanvasBlock(
                kind = kind,
                title = title,
                source = code,
                isRtl = rtl,
                fileName = fileHint,
            )
        }
        return out
    }

    /**
     * Converts a [WebArtifact] to a [LiveCanvasBlock] WITHOUT pre-wrapping HTML fragments in
     * `<html lang="en">`, preserving accurate Arabic `lang="ar" dir="rtl"` detection and companion
     * stitched CSS/JS.
     */
    fun fromWebArtifact(artifact: WebArtifact): LiveCanvasBlock? {
        val kind = when (artifact.kind) {
            WebArtifact.Kind.HTML -> LiveCanvasBlock.Kind.HTML
            WebArtifact.Kind.SVG -> LiveCanvasBlock.Kind.SVG
            else -> return null
        }
        val rawBody = artifact.htmlBody.trim()
        val explicitDir = findHtmlOpeningTagOutsideComments(rawBody)
            ?.let { range -> DIR_ATTR_RE.find(rawBody.substring(range))?.groupValues?.getOrNull(1) }
        val isRtl = explicitDir?.equals("rtl", ignoreCase = true) ?: containsArabicScript(rawBody)
        return LiveCanvasBlock(
            kind = kind,
            title = artifact.title,
            source = rawBody,
            isRtl = isRtl,
            fileName = artifact.resolvedFileName,
            stitchedCss = artifact.stitchedCss,
            stitchedJs = artifact.stitchedJs,
        )
    }

    /**
     * Quote-aware, HTML5-comment/RCDATA-aware, entity-decoding sanitizer that strips `<base ...>`
     * and `<meta http-equiv="refresh" ...>` tags even when attributes contain quoted `>` characters
     * or HTML character references like `&#x72;efresh` (#199 P1-4).
     */
    fun sanitizeHtmlMarkup(rawHtml: String): String {
        if (rawHtml.isEmpty()) return ""
        val len = rawHtml.length
        val out = StringBuilder(len)
        var i = 0
        while (i < len) {
            val lt = rawHtml.indexOf('<', i)
            if (lt < 0) {
                out.append(rawHtml, i, len)
                break
            }
            if (lt > i) out.append(rawHtml, i, lt)
            if (lt + 3 < len && rawHtml[lt + 1] == '!' && rawHtml[lt + 2] == '-' && rawHtml[lt + 3] == '-') {
                val end = findHtmlCommentEnd(rawHtml, lt)
                out.append(rawHtml, lt, end)
                i = end
                continue
            }
            if (lt + 1 < len && rawHtml[lt + 1].isLetter()) {
                var nameEnd = lt + 1
                while (nameEnd < len && (rawHtml[nameEnd].isLetterOrDigit() || rawHtml[nameEnd] == '-')) {
                    nameEnd++
                }
                val tagName = rawHtml.substring(lt + 1, nameEnd).lowercase()
                val tagClose = findHtmlTagCloseStrict(rawHtml, nameEnd)
                if (tagClose >= 0) {
                    if (tagName == "base") {
                        i = tagClose + 1
                        continue
                    }
                    if (tagName == "meta") {
                        val attrsRaw = rawHtml.substring(nameEnd, tagClose)
                        if (isMetaRefreshAttributes(attrsRaw)) {
                            i = tagClose + 1
                            continue
                        }
                    }
                    if (tagName == "plaintext") {
                        out.append(rawHtml, lt, len)
                        break
                    }
                    if (tagName in HTML5_RAW_OR_RCDATA_ELEMENTS) {
                        val rawEnd = findHtmlRawTextEnd(rawHtml, tagClose + 1, tagName)
                        out.append(rawHtml, lt, rawEnd)
                        i = rawEnd
                        continue
                    }
                    out.append(rawHtml, lt, tagClose + 1)
                    i = tagClose + 1
                    continue
                }
            }
            out.append('<')
            i = lt + 1
        }
        return out.toString()
    }

    private fun decodeHtmlAttributeEntities(raw: String): String {
        if (!raw.contains('&')) return raw
        return HTML_ENTITY_RE.replace(raw) { m ->
            val hex = m.groupValues[1]
            val dec = m.groupValues[2]
            val named = m.groupValues[3]
            when {
                hex.isNotEmpty() -> hex.toIntOrNull(16)?.takeIf { it in 0..0x10FFFF }?.let { String(Character.toChars(it)) } ?: m.value
                dec.isNotEmpty() -> dec.toIntOrNull()?.takeIf { it in 0..0x10FFFF }?.let { String(Character.toChars(it)) } ?: m.value
                named.equals("amp", ignoreCase = true) -> "&"
                named.equals("quot", ignoreCase = true) -> "\""
                named.equals("apos", ignoreCase = true) -> "'"
                named.equals("lt", ignoreCase = true) -> "<"
                named.equals("gt", ignoreCase = true) -> ">"
                named.equals("tab", ignoreCase = true) -> "\t"
                named.equals("newline", ignoreCase = true) -> "\n"
                else -> m.value
            }
        }
    }

    private fun isMetaRefreshAttributes(attrsRaw: String): Boolean {
        val len = attrsRaw.length
        var i = 0
        while (i < len) {
            while (i < len && (attrsRaw[i].isWhitespace() || attrsRaw[i] == '/')) i++
            if (i >= len) break
            val nameStart = i
            while (i < len && !attrsRaw[i].isWhitespace() && attrsRaw[i] != '=' && attrsRaw[i] != '/' && attrsRaw[i] != '>') i++
            val attrName = attrsRaw.substring(nameStart, i).lowercase()
            while (i < len && attrsRaw[i].isWhitespace()) i++
            var attrVal = ""
            if (i < len && attrsRaw[i] == '=') {
                i++
                while (i < len && attrsRaw[i].isWhitespace()) i++
                if (i < len && (attrsRaw[i] == '"' || attrsRaw[i] == '\'')) {
                    val q = attrsRaw[i++]
                    val valStart = i
                    while (i < len && attrsRaw[i] != q) i++
                    attrVal = attrsRaw.substring(valStart, i)
                    if (i < len && attrsRaw[i] == q) i++
                } else {
                    val valStart = i
                    while (i < len && !attrsRaw[i].isWhitespace() && attrsRaw[i] != '>') i++
                    attrVal = attrsRaw.substring(valStart, i)
                }
            }
            if (attrName == "http-equiv") {
                val decoded = decodeHtmlAttributeEntities(attrVal).trim().lowercase()
                if (decoded == "refresh") return true
            }
        }
        return false
    }

    fun buildCspResponseHeaders(): Map<String, String> = mapOf(
        "Content-Security-Policy" to STRICT_OFFLINE_CSP,
        "X-Content-Type-Options" to "nosniff",
        "Referrer-Policy" to "no-referrer",
        "Cache-Control" to "no-store",
    )

    /**
     * Builds an HTTP 200 `text/html` [WebResourceResponse] delivering `Content-Security-Policy`
     * as a real HTTP response header on synthetic `https://harmony.local/` (#199 P1-4).
     */
    fun buildCspDocumentResponse(html: String): WebResourceResponse = WebResourceResponse(
        "text/html",
        "UTF-8",
        200,
        "OK",
        buildCspResponseHeaders(),
        ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)),
    )

    /**
     * Strict WebView URL allowlist used by `shouldInterceptRequest`:
     * allows ONLY the exact sandbox base URL (`https://harmony.local/`), inline `data:` URIs,
     * and same-origin `blob:https://harmony.local/` URIs.
     *
     * HARD-BLOCKS every external `http://`, `https://`, `file://`, `content://`, `intent://`,
     * `ws://`, `wss://`, `ftp://`, `javascript:`, and `https://harmony.local/...` subpath!
     */
    fun isAllowedUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        return ArtifactExtractor.isAllowedSandboxRequestUrl(raw)
    }

    /** Empty HTTP 403 response returned by `shouldInterceptRequest` for every blocked request. */
    fun blockedResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        BLOCKED_HTTP_STATUS,
        "Forbidden",
        emptyMap(),
        ByteArrayInputStream(ByteArray(0)),
    )

    /**
     * HTML5-compliant comment end scanner (WHATWG §13.2.5.42–48): given [commentStart] pointing at
     * `"<!--"`, returns the exclusive end index after abrupt-closing (`<!-->`, `<!--->`) or
     * standard/bang-closing (`-->`, `--!>`) terminators, or `doc.length` when unclosed.
     */
    internal fun findHtmlCommentEnd(doc: String, commentStart: Int): Int {
        val len = doc.length
        val bodyStart = commentStart + 4
        if (bodyStart >= len) return len
        if (doc[bodyStart] == '>') return bodyStart + 1
        if (doc[bodyStart] == '-' && bodyStart + 1 < len && doc[bodyStart + 1] == '>') {
            return bodyStart + 2
        }
        var j = bodyStart
        while (j + 2 < len) {
            if (doc[j] == '-' && doc[j + 1] == '-') {
                if (doc[j + 2] == '>') return j + 3
                if (doc[j + 2] == '!' && j + 3 < len && doc[j + 3] == '>') return j + 4
            }
            j++
        }
        return len
    }

    /**
     * Comment-aware & RCDATA/RAWTEXT-aware scanner locating the first real `<html ...>` opening
     * tag strictly outside HTML comments (`<!-- ... -->`, `<!-->`, `<!--->`, `--!>`) and HTML5
     * raw/RCDATA elements (`<script>`, `<style>`, `<title>`, `<textarea>`, `<xmp>`, `<noembed>`,
     * `<noframes>`, `<noscript>`, `<iframe>`, `<plaintext>`).
     */
    internal fun findHtmlOpeningTagOutsideComments(doc: String): IntRange? {
        val len = doc.length
        var i = 0
        while (i < len) {
            if (doc[i] != '<') {
                i++
                continue
            }
            if (i + 3 < len && doc[i + 1] == '!' && doc[i + 2] == '-' && doc[i + 3] == '-') {
                i = findHtmlCommentEnd(doc, i)
                continue
            }
            if (i + 1 < len && doc[i + 1].isLetter()) {
                var nameEnd = i + 1
                while (nameEnd < len && (doc[nameEnd].isLetterOrDigit() || doc[nameEnd] == '-')) {
                    nameEnd++
                }
                val tagName = doc.substring(i + 1, nameEnd).lowercase()
                val tagClose = findHtmlTagCloseStrict(doc, nameEnd)
                if (tagClose >= 0) {
                    if (tagName == "html") return i..tagClose
                    if (tagName == "plaintext") return null
                    if (tagName in HTML5_RAW_OR_RCDATA_ELEMENTS) {
                        i = findHtmlRawTextEnd(doc, tagClose + 1, tagName)
                        continue
                    }
                    i = tagClose + 1
                    continue
                }
            }
            i++
        }
        return null
    }

    /**
     * Finds the exclusive end index of an HTML5 RCDATA/RAWTEXT element (`</tagName ...>` where
     * `</tagName` is immediately followed by ASCII whitespace, `/`, or `>`). Returns `doc.length`
     * when unclosed.
     */
    internal fun findHtmlRawTextEnd(doc: String, contentStart: Int, tagName: String): Int {
        val len = doc.length
        val closePrefix = "</$tagName"
        var searchPos = contentStart
        while (searchPos < len) {
            val pos = doc.indexOf(closePrefix, searchPos, ignoreCase = true)
            if (pos < 0) return len
            val afterName = pos + closePrefix.length
            if (afterName < len) {
                val boundary = doc[afterName]
                if (boundary == '>' || boundary == '/' || boundary.isWhitespace()) {
                    val endGt = doc.indexOf('>', afterName)
                    return if (endGt >= 0) endGt + 1 else len
                }
            }
            searchPos = afterName
        }
        return len
    }

    private fun hasDoctypeOutsideComments(doc: String): Boolean {
        val len = doc.length
        var i = 0
        while (i < len) {
            if (doc[i] != '<') {
                i++
                continue
            }
            if (i + 3 < len && doc[i + 1] == '!' && doc[i + 2] == '-' && doc[i + 3] == '-') {
                i = findHtmlCommentEnd(doc, i)
                continue
            }
            if (doc.regionMatches(i, "<!doctype", 0, 9, ignoreCase = true)) {
                return true
            }
            i++
        }
        return false
    }

    /**
     * HTML5 attribute-state-aware tag-close scanner (#199 P1-4): quotes (`"`/`'`) ONLY enter
     * quoted-attribute mode immediately after `=` (plus optional whitespace), NEVER inside an
     * unquoted attribute value such as `<div a=x" >`, eliminating unquoted-quote desync!
     */
    internal fun findHtmlTagCloseStrict(doc: String, startIdx: Int): Int {
        val len = doc.length
        var i = startIdx
        // States: 0 = before/between attrs, 1 = attr name, 2 = after attr name, 3 = before attr value (after '='), 4 = unquoted attr value
        var state = 0
        var quote = '\u0000'
        while (i < len) {
            val c = doc[i]
            if (quote != '\u0000') {
                if (c == quote) {
                    quote = '\u0000'
                    state = 0
                }
                i++
                continue
            }
            when (state) {
                0 -> when {
                    c == '>' -> return i
                    c.isWhitespace() || c == '/' -> Unit
                    else -> state = 1
                }
                1 -> when {
                    c == '>' -> return i
                    c == '=' -> state = 3
                    c.isWhitespace() -> state = 2
                    c == '/' -> state = 0
                }
                2 -> when {
                    c == '>' -> return i
                    c == '=' -> state = 3
                    c.isWhitespace() -> Unit
                    c == '/' -> state = 0
                    else -> state = 1
                }
                3 -> when {
                    c == '>' -> return i
                    c.isWhitespace() -> Unit
                    c == '"' || c == '\'' -> quote = c
                    else -> state = 4
                }
                4 -> when {
                    c == '>' -> return i
                    c.isWhitespace() -> state = 0
                }
            }
            i++
        }
        return -1
    }

    private fun findTagClose(doc: String, startIdx: Int): Int = findHtmlTagCloseStrict(doc, startIdx)

    /**
     * Builds a self-contained zero-network HTML5 document supporting comment-safe Arabic RTL
     * (`<html lang="ar" dir="rtl">`), dark/light Harmony theming, and inline JS error bridging
     * (zero `@JavascriptInterface`).
     */
    fun buildSandboxedDocument(
        block: LiveCanvasBlock,
        isDarkTheme: Boolean = true,
        forceRtl: Boolean? = null,
        tashkeelStyleBlock: String = "",
    ): String {
        val sanitized = sanitizeHtmlMarkup(block.source.trim())
        val htmlTagRange = findHtmlOpeningTagOutsideComments(sanitized)
        val explicitDir = htmlTagRange?.let { range ->
            DIR_ATTR_RE.find(sanitized.substring(range))?.groupValues?.getOrNull(1)?.lowercase()
        }
        val hasArabic = containsArabicScript(sanitized)
        val useRtl = forceRtl ?: when (explicitDir) {
            "rtl" -> true
            "ltr" -> false
            else -> block.isRtl || hasArabic
        }
        val dirAttr = if (useRtl) "rtl" else "ltr"
        val langAttr = if (useRtl) "ar" else "en"
        val bg = if (isDarkTheme) "#0E1015" else "#FFFFFF"
        val fg = if (isDarkTheme) "#F1F5F9" else "#0F172A"
        val colorScheme = if (isDarkTheme) "dark" else "light"
        val safeTashkeelStyle = if (
            tashkeelStyleBlock.isNotBlank() &&
            !TashkeelKitabEngine.isSacredQuranOrTajweedText(sanitized)
        ) {
            "\n$tashkeelStyleBlock"
        } else {
            ""
        }
        val securityHead = """
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=yes">
            <meta http-equiv="Content-Security-Policy" content="$STRICT_OFFLINE_CSP">
            <script>
            (function(){
              window.onerror = function(msg, src, line) {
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
        val cssTag = if (block.stitchedCss.isNotBlank()) "\n<style>\n${block.stitchedCss}\n</style>\n" else ""
        val jsTag = if (block.stitchedJs.isNotBlank()) "\n<script>\n${block.stitchedJs}\n</script>\n" else ""

        if (block.kind == LiveCanvasBlock.Kind.SVG) {
            return """
                <!DOCTYPE html>
                <html lang="$langAttr" dir="$dirAttr">
                <head>
                $securityHead
                <style>
                  :root { color-scheme: $colorScheme; }
                  html, body { margin: 0; padding: 16px; min-height: 100vh; box-sizing: border-box; display: flex; align-items: center; justify-content: center; background: $bg; color: $fg; font-family: system-ui, -apple-system, sans-serif; }
                  svg { max-width: 100%; height: auto; }
                </style>
                </head>
                <body>
                $sanitized
                </body>
                </html>
            """.trimIndent()
        }

        val hasFullDoc = htmlTagRange != null || hasDoctypeOutsideComments(sanitized)
        if (!hasFullDoc) {
            return """
                <!DOCTYPE html>
                <html lang="$langAttr" dir="$dirAttr">
                <head>
                $securityHead
                <style>
                  :root { color-scheme: $colorScheme; }
                  html, body { margin: 0; padding: 16px; background: $bg; color: $fg; font-family: system-ui, -apple-system, Roboto, sans-serif; line-height: 1.55; }
                </style>
                $cssTag
                </head>
                <body>
                $sanitized
                $jsTag
                </body>
                </html>
            """.trimIndent()
        }

        var doc = sanitized
        if (htmlTagRange != null && useRtl) {
            doc = applyArabicRtlToHtmlRootTag(doc, htmlTagRange = htmlTagRange, explicitDir = explicitDir, hasArabic = hasArabic)
        }
        val themeFallback = "\n<style>:root { color-scheme: $colorScheme; } :where(html, body) { color: $fg; }</style>"
        var finalDoc = ArtifactExtractor.injectSecurityHead(doc, "$securityHead$themeFallback$cssTag")
        if (jsTag.isNotBlank()) {
            val closeBodyIdx = finalDoc.lowercase().lastIndexOf("</body>")
            finalDoc = if (closeBodyIdx >= 0) {
                finalDoc.substring(0, closeBodyIdx) + jsTag + finalDoc.substring(closeBodyIdx)
            } else {
                finalDoc + jsTag
            }
        }
        return finalDoc
    }

    /**
     * Injects `dir="rtl"` and `lang="ar"` onto the real `<html ...>` opening tag (strictly outside
     * HTML comments / RCDATA) when an HTML document contains Arabic script and does not explicitly
     * specify `dir="ltr"`. Shared by [LiveCanvasSandboxPolicy] and [ArtifactExtractor].
     */
    internal fun applyArabicRtlToHtmlRootTag(
        doc: String,
        htmlTagRange: IntRange? = findHtmlOpeningTagOutsideComments(doc),
        explicitDir: String? = htmlTagRange?.let { range ->
            DIR_ATTR_RE.find(doc.substring(range))?.groupValues?.getOrNull(1)?.lowercase()
        },
        hasArabic: Boolean = containsArabicScript(doc),
    ): String {
        if (htmlTagRange == null) return doc
        if (!hasArabic && explicitDir != "rtl") return doc
        if (explicitDir == "ltr") return doc
        var openTag = doc.substring(htmlTagRange)
        if (explicitDir == null) {
            openTag = openTag.replaceFirst(Regex("""^<html\b""", RegexOption.IGNORE_CASE), """<html dir="rtl"""")
        }
        val langMatch = LANG_ATTR_RE.find(openTag)
        openTag = when {
            langMatch == null -> openTag.replaceFirst(
                Regex("""^<html\b""", RegexOption.IGNORE_CASE),
                """<html lang="ar"""",
            )
            langMatch.groupValues[1].equals("en", ignoreCase = true) && hasArabic ->
                openTag.replaceRange(langMatch.range, """lang="ar"""")
            else -> openTag
        }
        return doc.replaceRange(htmlTagRange, openTag)
    }

    /**
     * Applies every mandatory zero-exfiltration WebView setting & request blocker.
     * All UI callbacks are marshalled onto the Android Main [Looper] so IO-thread
     * `shouldInterceptRequest` calls NEVER mutate Compose state off-thread.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun configureWebView(
        webView: WebView,
        isDarkTheme: Boolean,
        onBlockedRequest: (String) -> Unit = {},
        onRuntimeError: (String) -> Unit = {},
        onRenderProcessGoneCallback: () -> Unit = {},
        tashkeelStateProvider: (() -> TashkeelRenderState)? = null,
        htmlDocumentProvider: (() -> String)? = null,
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        runCatching { CookieManager.getInstance().setAcceptCookie(false) }
        val webBg = if (isDarkTheme) android.graphics.Color.parseColor("#0E1015") else android.graphics.Color.WHITE
        webView.setBackgroundColor(webBg)
        webView.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            domStorageEnabled = false
            @Suppress("DEPRECATION")
            databaseEnabled = false
            blockNetworkLoads = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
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
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val blocked = request?.url?.toString().orEmpty()
                mainHandler.post { onBlockedRequest(blocked) }
                return true
            }

            @Deprecated("Deprecated in Android API")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                val blocked = url.orEmpty()
                mainHandler.post { onBlockedRequest(blocked) }
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val url = request?.url?.toString().orEmpty()
                tashkeelStateProvider?.invoke()?.let { st ->
                    TashkeelKitabEngine.interceptSandboxedFontRequest(url, st)?.let { return it }
                }
                if (url == BASE_URL && htmlDocumentProvider != null) {
                    return buildCspDocumentResponse(htmlDocumentProvider.invoke())
                }
                if (isAllowedUrl(url)) {
                    return super.shouldInterceptRequest(view, request)
                }
                mainHandler.post { onBlockedRequest(url) }
                return blockedResponse()
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                mainHandler.post { onRenderProcessGoneCallback() }
                return true
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                val msg = consoleMessage?.message().orEmpty()
                if (msg.startsWith(ERROR_CONSOLE_PREFIX)) {
                    val clean = msg.removePrefix(ERROR_CONSOLE_PREFIX).trim()
                    if (clean.isNotEmpty()) {
                        mainHandler.post { onRuntimeError(clean) }
                    }
                }
                return true
            }

            override fun onJsAlert(v: WebView?, u: String?, m: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsConfirm(v: WebView?, u: String?, m: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsPrompt(v: WebView?, u: String?, m: String?, d: String?, result: JsPromptResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsBeforeUnload(v: WebView?, u: String?, m: String?, result: JsResult?): Boolean {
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
    }
}

private fun destroyCanvasWebView(view: WebView?, isIncognito: Boolean = false) {
    if (view == null) return
    runCatching {
        view.stopLoading()
        view.loadUrl("about:blank")
        view.clearHistory()
        view.clearCache(true)
        runCatching { CookieManager.getInstance().removeAllCookies(null) }
        runCatching { WebStorage.getInstance().deleteAllData() }
        if (isIncognito) {
            view.clearFormData()
        }
        (view.parent as? ViewGroup)?.removeView(view)
        view.removeAllViews()
        view.destroy()
    }
}

/**
 * Strictly offline sandboxed Compose ModalBottomSheet rendering HTML/SVG assistant artifacts with
 * zero network/file egress, Arabic RTL `<html lang="ar" dir="rtl">`, dark/light theme support,
 * zero-leak WebView `onRelease` lifecycle teardown, Share/Save export, and 1-tap JS Fix handoff.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LiveCanvasSheet(
    block: LiveCanvasBlock,
    onDismiss: () -> Unit,
    sourceArtifact: WebArtifact? = null,
    onAskQwenToFix: ((WebArtifact, String) -> Unit)? = null,
    isIncognito: Boolean = false,
    onToast: (String) -> Unit = {},
) {
    val isDark = LocalHarmonyDarkTheme.current
    val strings = LocalAppStrings.current
    val tashkeelState = LocalTashkeelRenderState.current
    val tashkeelStateRef = remember { AtomicReference(tashkeelState) }
    tashkeelStateRef.set(tashkeelState)
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val hasEligibleArabic = remember(block) {
        TashkeelKitabEngine.containsArabicScript(block.source) &&
            !TashkeelKitabEngine.isSacredQuranOrTajweedText(block.source)
    }
    var canvasTashkeelMode by remember(block, tashkeelState.mode) { mutableStateOf(tashkeelState.mode) }
    var showCode by remember(block) { mutableStateOf(false) }
    var renderGeneration by remember(block) { mutableIntStateOf(0) }
    var blockedCount by remember(block) { mutableIntStateOf(0) }
    var statusNotice by remember(block) { mutableStateOf("") }
    var runtimeError by remember(block) { mutableStateOf<String?>(null) }

    val tashkeelStyleBlock = remember(block, isDark, tashkeelState, canvasTashkeelMode) {
        TashkeelKitabEngine.buildWebViewStyleBlockForState(
            state = tashkeelState,
            htmlContent = block.source,
            isDarkTheme = isDark,
            modeOverride = canvasTashkeelMode,
        )
    }
    val htmlDoc = remember(block, isDark, tashkeelStyleBlock) {
        LiveCanvasSandboxPolicy.buildSandboxedDocument(
            block = block,
            isDarkTheme = isDark,
            tashkeelStyleBlock = tashkeelStyleBlock,
        )
    }
    val saveMimeType = sourceArtifact?.mimeType ?: if (block.kind == LiveCanvasBlock.Kind.SVG) "image/svg+xml" else "text/html"
    val saveDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(saveMimeType),
    ) { uri ->
        if (uri != null && sourceArtifact != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val content = ArtifactExtractor.buildExportableContent(sourceArtifact)
                        context.contentResolver.openOutputStream(uri)?.use { os ->
                            os.write(content.toByteArray(Charsets.UTF_8))
                            os.flush()
                        }
                        true
                    }.getOrDefault(false)
                }
                onToast(
                    if (ok) {
                        if (strings.isArabic) "تم حفظ ${sourceArtifact.resolvedFileName}" else "Saved ${sourceArtifact.resolvedFileName}"
                    } else {
                        if (strings.isArabic) "تعذّر حفظ الملف" else "Unable to save file"
                    },
                )
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f),
        ) {
            // Top header keeps ONLY title/subtitle + Close so compact 360dp phones & Arabic RTL subtitles never crush.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = strings.localizedCanvasTitle(block.title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    val subtitle = buildString {
                        append(
                            if (strings.isArabic) {
                                "معاينة محلية معزولة (\u20660\u2069 شبكة)"
                            } else {
                                "Offline Sandboxed Canvas (0 network)"
                            },
                        )
                        if (block.isRtl) append(if (strings.isArabic) " · \u2066RTL\u2069" else " · RTL")
                        if (blockedCount > 0) {
                            append(if (strings.isArabic) " · محجوب \u2066$blockedCount\u2069" else " · blocked $blockedCount")
                        }
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = strings.closeLabel,
                    )
                }
            }

            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FilterChip(
                    selected = !showCode,
                    onClick = { showCode = false },
                    leadingIcon = { Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(strings.previewPillLabel) },
                )
                FilterChip(
                    selected = showCode,
                    onClick = { showCode = true },
                    leadingIcon = { Icon(Icons.Default.Code, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(if (strings.isArabic) "المصدر" else "Source") },
                )
                if (hasEligibleArabic && tashkeelState.hasWebViewFont) {
                    FilterChip(
                        selected = canvasTashkeelMode.isEnabled,
                        onClick = {
                            val next = canvasTashkeelMode.nextMode()
                            canvasTashkeelMode = next
                            onToast(strings.autoTashkeelModeLabel(next))
                        },
                        label = { Text(strings.autoTashkeelModeShortLabel(canvasTashkeelMode)) },
                    )
                }
                IconButton(
                    onClick = {
                        clipboard.nativeClipboard.setPrimaryClip(
                            createSensitiveClipData("canvas_source", block.displaySource, sensitive = isIncognito),
                        )
                        onToast(if (strings.isArabic) "تم نسخ المصدر" else "Copied source")
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = strings.copyLabel,
                    )
                }
                if (sourceArtifact != null) {
                    IconButton(
                        onClick = {
                            shareArtifactExternally(
                                context = context,
                                artifact = sourceArtifact,
                                isIncognito = isIncognito,
                                isArabic = strings.isArabic,
                                onToast = onToast,
                            )
                        },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            Icons.Default.Share,
                            contentDescription = strings.artifactShareLabel,
                        )
                    }
                    IconButton(
                        onClick = {
                            runCatching { saveDocumentLauncher.launch(sourceArtifact.resolvedFileName) }
                                .onFailure { onToast(if (strings.isArabic) "تعذّر فتح نافذة الحفظ" else "Unable to open Save dialog") }
                        },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            Icons.Default.Download,
                            contentDescription = if (strings.isArabic) "حفظ الملف" else "Save file",
                        )
                    }
                }
                IconButton(
                    onClick = {
                        statusNotice = ""
                        runtimeError = null
                        renderGeneration++
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = if (strings.isArabic) "إعادة التحميل" else "Reload",
                    )
                }
            }

            if (statusNotice.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = statusNotice,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (showCode) {
                    val codeBg = if (isDark) Color(0xFF060608) else Color(0xFFF1F5F9)
                    val codeFg = if (isDark) Color(0xFFE2E8F0) else Color(0xFF0F172A)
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
                                text = block.displaySource,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = codeFg,
                                softWrap = false,
                            )
                        }
                    }
                } else {
                    key(block, renderGeneration, isDark) {
                        val localWebViewRef = remember { AtomicReference<WebView?>(null) }
                        val localDisposed = remember { AtomicBoolean(false) }
                        val latestHtmlRef = remember { AtomicReference(htmlDoc) }
                        latestHtmlRef.set(htmlDoc)
                        DisposableEffect(block, renderGeneration, showCode, isDark) {
                            onDispose {
                                localDisposed.set(true)
                                destroyCanvasWebView(localWebViewRef.getAndSet(null), isIncognito = isIncognito)
                            }
                        }
                        val canvasWebViewDesc = strings.liveCanvasWebViewDesc
                        AndroidView(
                            modifier = Modifier
                                .fillMaxSize()
                                .semantics { contentDescription = canvasWebViewDesc },
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    LiveCanvasSandboxPolicy.configureWebView(
                                        webView = this,
                                        isDarkTheme = isDark,
                                        onBlockedRequest = {
                                            if (!localDisposed.get()) {
                                                blockedCount++
                                            }
                                        },
                                        onRuntimeError = { err ->
                                            if (!localDisposed.get()) {
                                                runtimeError = err
                                            }
                                        },
                                        onRenderProcessGoneCallback = {
                                            val toDestroy = if (localWebViewRef.compareAndSet(this, null)) this else null
                                            destroyCanvasWebView(toDestroy, isIncognito = isIncognito)
                                            if (!localDisposed.get()) {
                                                statusNotice = if (strings.isArabic) {
                                                    "أعاد النظام تشغيل العارض — اضغط إعادة التحميل"
                                                } else {
                                                    "Renderer reclaimed by OS — tap Reload"
                                                }
                                            }
                                        },
                                        tashkeelStateProvider = { tashkeelStateRef.get() },
                                        htmlDocumentProvider = { latestHtmlRef.get().orEmpty() },
                                    )
                                    localWebViewRef.set(this)
                                    val fontStamp = tashkeelState.webViewFontFile?.lastModified() ?: 0L
                                    tag = "${htmlDoc.hashCode()}:$fontStamp"
                                    latestHtmlRef.set(htmlDoc)
                                    loadUrl(LiveCanvasSandboxPolicy.BASE_URL)
                                }
                            },
                            update = { wv ->
                                val fontStamp = tashkeelState.webViewFontFile?.lastModified() ?: 0L
                                val sig = "${htmlDoc.hashCode()}:$fontStamp"
                                if (wv.tag != sig) {
                                    wv.tag = sig
                                    runtimeError = null
                                    latestHtmlRef.set(htmlDoc)
                                    wv.loadUrl(LiveCanvasSandboxPolicy.BASE_URL)
                                }
                            },
                            onRelease = { wv ->
                                localDisposed.set(true)
                                val toDestroy = if (localWebViewRef.compareAndSet(wv, null)) wv else null
                                destroyCanvasWebView(toDestroy, isIncognito = isIncognito)
                            },
                        )
                    }
                }
            }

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
                        if (sourceArtifact != null && onAskQwenToFix != null) {
                            FilledTonalButton(
                                onClick = {
                                    onDismiss()
                                    onAskQwenToFix(sourceArtifact, errText)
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
                                Text(strings.askQwenToFixLabel)
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.width(1.dp))
        }
    }
}
