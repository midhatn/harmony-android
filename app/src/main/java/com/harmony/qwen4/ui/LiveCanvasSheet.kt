// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.view.ViewGroup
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
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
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
import java.io.ByteArrayInputStream

@Immutable
data class LiveCanvasBlock(
    val kind: Kind,
    val title: String,
    val source: String,
    val isRtl: Boolean = false,
    val fileName: String = "",
) {
    enum class Kind { HTML, SVG }
}

/**
 * Pure JVM-testable zero-network HTML/SVG canvas extractor, Arabic RTL document builder, and
 * strict WebView URL perimeter blocker guaranteeing 0 bytes can ever leave the device.
 */
object LiveCanvasSandboxPolicy {

    const val BASE_URL: String = ArtifactExtractor.HARMONY_BASE_URL
    const val STRICT_OFFLINE_CSP: String = ArtifactExtractor.STRICT_OFFLINE_CSP
    const val BLOCKED_HTTP_STATUS: Int = 403

    private val HTML_LANGS = setOf("html", "htm")
    private val SVG_LANGS = setOf("svg")
    private val META_REFRESH_RE = Regex(
        """<meta\b[^>]*http-equiv\s*=\s*["']?\s*refresh\b[^>]*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val BASE_TAG_RE = Regex(
        """<base\b[^>]*>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val HTML_DIR_ATTR_RE = Regex(
        """<html\b[^>]*\bdir\s*=\s*["']?\s*(rtl|ltr|auto)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val HTML_OPEN_TAG_RE = Regex("""<html\b([^>]*)>""", RegexOption.IGNORE_CASE)

    /** Detects Arabic script characters across standard, supplement, extended, and presentation blocks. */
    fun containsArabicScript(text: String): Boolean {
        for (ch in text) {
            val cp = ch.code
            if (cp in 0x0600..0x06FF ||
                cp in 0x0750..0x077F ||
                cp in 0x08A0..0x08FF ||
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
            val rtl = HTML_DIR_ATTR_RE.find(code)?.groupValues?.getOrNull(1)?.equals("rtl", ignoreCase = true)
                ?: containsArabicScript(code)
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

    fun fromWebArtifact(artifact: WebArtifact): LiveCanvasBlock? {
        val kind = when (artifact.kind) {
            WebArtifact.Kind.HTML -> LiveCanvasBlock.Kind.HTML
            WebArtifact.Kind.SVG -> LiveCanvasBlock.Kind.SVG
            else -> return null
        }
        val combined = if (artifact.kind == WebArtifact.Kind.HTML) {
            ArtifactExtractor.buildExportableHtml(artifact)
        } else {
            artifact.htmlBody
        }
        val explicitDir = HTML_DIR_ATTR_RE.find(combined)?.groupValues?.getOrNull(1)
        val isRtl = explicitDir?.equals("rtl", ignoreCase = true) ?: containsArabicScript(combined)
        return LiveCanvasBlock(
            kind = kind,
            title = artifact.title,
            source = combined,
            isRtl = isRtl,
            fileName = artifact.resolvedFileName,
        )
    }

    /**
     * Strips dangerous meta-refresh redirects and `<base href=...>` tags before wrapping in strict
     * offline CSP.
     */
    fun sanitizeHtmlMarkup(rawHtml: String): String {
        if (rawHtml.isEmpty()) return ""
        return BASE_TAG_RE.replace(META_REFRESH_RE.replace(rawHtml, ""), "")
    }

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
     * Builds a self-contained zero-network HTML5 document supporting Arabic RTL (`<html dir="rtl">`)
     * and dark/light Harmony theming cleanly.
     */
    fun buildSandboxedDocument(
        block: LiveCanvasBlock,
        isDarkTheme: Boolean = true,
        forceRtl: Boolean? = null,
    ): String {
        val sanitized = sanitizeHtmlMarkup(block.source.trim())
        val explicitDir = HTML_DIR_ATTR_RE.find(sanitized)?.groupValues?.getOrNull(1)?.lowercase()
        val useRtl = forceRtl ?: when (explicitDir) {
            "rtl" -> true
            "ltr" -> false
            else -> block.isRtl || containsArabicScript(sanitized)
        }
        val dirAttr = if (useRtl) "rtl" else "ltr"
        val langAttr = if (useRtl) "ar" else "en"
        val bg = if (isDarkTheme) "#0E1015" else "#FFFFFF"
        val fg = if (isDarkTheme) "#F1F5F9" else "#0F172A"
        val colorScheme = if (isDarkTheme) "dark" else "light"
        val securityHead = """
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=yes">
            <meta http-equiv="Content-Security-Policy" content="$STRICT_OFFLINE_CSP">
        """.trimIndent()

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

        val lower = sanitized.lowercase()
        val hasFullDoc = lower.contains("<html") || lower.contains("<!doctype")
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
                </head>
                <body>
                $sanitized
                </body>
                </html>
            """.trimIndent()
        }

        var doc = sanitized
        if (explicitDir == null && useRtl) {
            val match = HTML_OPEN_TAG_RE.find(doc)
            if (match != null) {
                doc = doc.replaceRange(match.range, "<html dir=\"rtl\"${match.groupValues[1]}>")
            }
        }
        val themeFallback = "\n<style>:root { color-scheme: $colorScheme; } :where(html, body) { color: $fg; }</style>"
        return ArtifactExtractor.injectSecurityHead(doc, "$securityHead$themeFallback")
    }

    /**
     * Applies every mandatory zero-exfiltration WebView setting & request blocker.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun configureWebView(
        webView: WebView,
        isDarkTheme: Boolean,
        onBlockedRequest: (String) -> Unit = {},
        onRenderProcessGoneCallback: () -> Unit = {},
    ) {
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
                onBlockedRequest(request?.url?.toString().orEmpty())
                return true
            }

            @Deprecated("Deprecated in Android API")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                onBlockedRequest(url.orEmpty())
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val url = request?.url?.toString().orEmpty()
                if (isAllowedUrl(url)) {
                    return super.shouldInterceptRequest(view, request)
                }
                onBlockedRequest(url)
                return blockedResponse()
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                onRenderProcessGoneCallback()
                return true
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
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

/**
 * Strictly offline sandboxed Compose ModalBottomSheet rendering HTML/SVG assistant artifacts with
 * zero network/file egress, Arabic RTL `<html dir="rtl">`, and dark/light theme support.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveCanvasSheet(
    block: LiveCanvasBlock,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit = {},
) {
    val isDark = LocalHarmonyDarkTheme.current
    val strings = LocalAppStrings.current
    val clipboard = LocalClipboard.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var showCode by remember(block) { mutableStateOf(false) }
    var renderGeneration by remember(block) { mutableIntStateOf(0) }
    var blockedCount by remember(block) { mutableIntStateOf(0) }
    var statusNotice by remember(block) { mutableStateOf("") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    val htmlDoc = remember(block, isDark) {
        LiveCanvasSandboxPolicy.buildSandboxedDocument(block = block, isDarkTheme = isDark)
    }

    DisposableEffect(block, renderGeneration) {
        onDispose {
            webViewRef?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.clearHistory()
                    wv.clearCache(true)
                    WebStorage.getInstance().deleteAllData()
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.destroy()
                }
            }
            webViewRef = null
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = block.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    val subtitle = buildString {
                        append(if (strings.isArabic) "معاينة محلية معزولة (0 شبكة)" else "Offline Sandboxed Canvas (0 network)")
                        if (block.isRtl) append(" · RTL")
                        if (blockedCount > 0) {
                            append(if (strings.isArabic) " · محجوب $blockedCount" else " · blocked $blockedCount")
                        }
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                IconButton(
                    onClick = {
                        clipboard.nativeClipboard.setPrimaryClip(ClipData.newPlainText("canvas_source", block.source))
                        onToast(if (strings.isArabic) "تم نسخ المصدر" else "Copied source")
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        Icons.Default.ContentCopy,
                        contentDescription = strings.copyLabel,
                    )
                }
                IconButton(
                    onClick = {
                        statusNotice = ""
                        renderGeneration++
                    },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = if (strings.isArabic) "إعادة التحميل" else "Reload",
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

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                                text = block.source,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                                color = codeFg,
                                softWrap = false,
                            )
                        }
                    }
                } else {
                    key(renderGeneration, isDark) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    LiveCanvasSandboxPolicy.configureWebView(
                                        webView = this,
                                        isDarkTheme = isDark,
                                        onBlockedRequest = { blockedCount++ },
                                        onRenderProcessGoneCallback = {
                                            statusNotice = if (strings.isArabic) {
                                                "أعاد النظام تشغيل العارض — اضغط إعادة التحميل"
                                            } else {
                                                "Renderer reclaimed by OS — tap Reload"
                                            }
                                            webViewRef = null
                                        },
                                    )
                                    webViewRef = this
                                    loadDataWithBaseURL(
                                        LiveCanvasSandboxPolicy.BASE_URL,
                                        htmlDoc,
                                        "text/html",
                                        "utf-8",
                                        null,
                                    )
                                }
                            },
                            update = { wv ->
                                if (wv.tag != htmlDoc.hashCode()) {
                                    wv.tag = htmlDoc.hashCode()
                                    wv.loadDataWithBaseURL(
                                        LiveCanvasSandboxPolicy.BASE_URL,
                                        htmlDoc,
                                        "text/html",
                                        "utf-8",
                                        null,
                                    )
                                }
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.width(1.dp))
        }
    }
}
