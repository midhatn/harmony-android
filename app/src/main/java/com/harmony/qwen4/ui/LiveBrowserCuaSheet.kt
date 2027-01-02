// SPDX-License-Identifier: Apache-2.0
package com.harmony.qwen4.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Build
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayInputStream
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.harmony.qwen4.agent.LiveBrowserActionResult
import com.harmony.qwen4.agent.LiveBrowserCuaController
import com.harmony.qwen4.agent.LiveBrowserCuaMode
import com.harmony.qwen4.agent.LiveBrowserCuaPhase
import com.harmony.qwen4.agent.LiveBrowserCuaVoiceController
import com.harmony.qwen4.agent.LiveBrowserElementInfo
import com.harmony.qwen4.agent.LiveBrowserNarrationSpeaker
import com.harmony.qwen4.agent.LiveBrowserPageDriver
import com.harmony.qwen4.agent.LiveBrowserPageState
import com.harmony.qwen4.agent.LiveBrowserUrlPolicy
import com.harmony.qwen4.agent.LiveBrowserVoiceCaptureSink
import com.harmony.qwen4.agent.LiveBrowserVoicePhase
import com.harmony.qwen4.agent.Norm1000Box
import com.harmony.qwen4.agent.WebViewCuaSecurity
import com.harmony.qwen4.data.AndroidFullDuplexAudioDriver
import com.harmony.qwen4.data.AppLanguage
import com.harmony.qwen4.data.AsrHotwordPolicy
import com.harmony.qwen4.data.FullDuplexState
import com.harmony.qwen4.data.FullDuplexTurnCallbacks
import com.harmony.qwen4.data.FullDuplexVoiceSession
import com.harmony.qwen4.data.OfflineTtsController
import com.harmony.qwen4.data.WebResearchEngine
import com.harmony.qwen4.data.WebSearchProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Hardened single-use-token `@JavascriptInterface` bridge for async `PageController` Promises
 * returned from `assets/page_agent_controller.min.js`.
 *
 * Kept intact under R8 via explicit `-keepclassmembers` rule in `app/proguard-rules.pro`.
 */
class LiveBrowserCuaJsBridge {

    private val rng = SecureRandom()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val navigationAwareCallIds = ConcurrentHashMap.newKeySet<String>()

    fun registerCall(completeOnNavigation: Boolean = false): Pair<String, CompletableDeferred<JSONObject>> {
        val bytes = ByteArray(16)
        rng.nextBytes(bytes)
        val callId = bytes.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
        val deferred = CompletableDeferred<JSONObject>()
        pending[callId] = deferred
        if (completeOnNavigation) {
            navigationAwareCallIds.add(callId)
        }
        return callId to deferred
    }

    fun removeCall(callId: String) {
        pending.remove(callId)
        navigationAwareCallIds.remove(callId)
    }

    fun onMainFrameNavigationStarted(newUrl: String) {
        val ids = navigationAwareCallIds.toList()
        for (id in ids) {
            navigationAwareCallIds.remove(id)
            pending.remove(id)?.complete(
                JSONObject().apply {
                    put("ok", true)
                    put(
                        "data",
                        JSONObject().apply {
                            put("success", true)
                            put("message", "Page navigation started.")
                            put("navigatedUrl", newUrl)
                        },
                    )
                },
            )
        }
    }

    fun cancelAll(reason: String) {
        val all = pending.keys.toList()
        for (id in all) {
            navigationAwareCallIds.remove(id)
            pending.remove(id)?.complete(
                JSONObject().apply {
                    put("ok", false)
                    put("error", reason)
                },
            )
        }
    }

    @JavascriptInterface
    fun onResult(callId: String, json: String) {
        if (callId.isBlank()) return
        navigationAwareCallIds.remove(callId)
        val deferred = pending.remove(callId) ?: return
        val parsed = runCatching { JSONObject(json) }.getOrElse {
            JSONObject().apply {
                put("ok", false)
                put("error", "invalid_bridge_json")
            }
        }
        deferred.complete(parsed)
    }

    companion object {
        const val JS_INTERFACE_NAME: String = "HarmonyPageAgentNative"
        const val ASSET_PATH: String = "page_agent_controller.min.js"
    }
}

/**
 * Production Android visible `WebView` driver executing bundled `@page-agent/page-controller`
 * (`assets/page_agent_controller.min.js`, MIT) with full `SimulatorMask` animated cursor,
 * numbered interactive DOM overlays, strict public-HTTPS navigation enforcement, and full
 * ephemeral storage wipe on teardown.
 */
class AndroidVisibleWebViewDriver(
    private val context: Context,
    private val onProgressChanged: (Int) -> Unit,
    private val onLocationChanged: (url: String, title: String?) -> Unit,
    private val onBlockedUrl: (String) -> Unit,
    private val onRenderCrash: () -> Unit,
    allowedSearxngBaseUrl: String? = null,
) : LiveBrowserPageDriver {

    private val allowedSearxngBaseRef = AtomicReference<String?>(
        LiveBrowserUrlPolicy.normalizeSearxngBaseUrl(allowedSearxngBaseUrl),
    )

    fun updateAllowedSearxngBaseUrl(rawBaseUrl: String?) {
        val normalized = LiveBrowserUrlPolicy.normalizeSearxngBaseUrl(rawBaseUrl)
        val prev = allowedSearxngBaseRef.getAndSet(normalized)
        if (prev != normalized && !destroyed.get()) {
            runCatching {
                ServiceWorkerController.getInstance().setServiceWorkerClient(createServiceWorkerClient(normalized))
            }
        }
    }

    val jsBridge: LiveBrowserCuaJsBridge = LiveBrowserCuaJsBridge()
    private val destroyed = AtomicBoolean(false)
    private val pageFinishedWaiter = AtomicReference<CompletableDeferred<Pair<Boolean, String>>?>(null)
    private val navigationObserved = AtomicBoolean(false)
    private val mainFrameErrorObserved = AtomicBoolean(false)
    private val lastUrlRef = AtomicReference("")
    private val lastTitleRef = AtomicReference("")
    private val agentSlotName: String = run {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        "__hpa_" + bytes.joinToString("") { String.format("%02x", it.toInt() and 0xFF) }
    }

    private val pageAgentBundleJs: String by lazy {
        runCatching {
            context.assets.open(LiveBrowserCuaJsBridge.ASSET_PATH).bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }
        }.getOrDefault("")
    }

    val webView: WebView = createHardenedVisibleWebView()

    @SuppressLint("SetJavaScriptEnabled")
    private fun createHardenedVisibleWebView(): WebView {
        val wv = WebView(context)
        wv.settings.apply {
            javaScriptEnabled = true
            // Ephemeral DOM storage enabled for modern web apps; wiped completely in destroyWebViewAndWipeStorage().
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            setGeolocationEnabled(false)
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
        }
        runCatching {
            val cm = CookieManager.getInstance()
            // Ephemeral first-party cookies allow user sign-in handoff; third-party cookies stay off
            // and all cookies are wiped via WebViewCuaSecurity.clearProcessWebViewStorage() on exit.
            cm.setAcceptCookie(true)
            cm.setAcceptThirdPartyCookies(wv, false)
        }
        runCatching {
            val swc = ServiceWorkerController.getInstance()
            swc.serviceWorkerWebSettings.apply {
                allowFileAccess = false
                allowContentAccess = false
            }
            swc.setServiceWorkerClient(createServiceWorkerClient(allowedSearxngBaseRef.get()))
        }
        wv.addJavascriptInterface(jsBridge, LiveBrowserCuaJsBridge.JS_INTERFACE_NAME)
        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                onProgressChanged(newProgress.coerceIn(0, 100))
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val clean = title?.trim().orEmpty()
                if (clean.isNotEmpty()) {
                    lastTitleRef.set(clean)
                    onLocationChanged(lastUrlRef.get(), clean)
                }
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val targetUrl = request?.url?.toString()?.trim().orEmpty()
                if (targetUrl.isEmpty()) return true
                if (!LiveBrowserUrlPolicy.isAllowedMainFrameUrl(targetUrl, allowedSearxngBaseRef.get())) {
                    onBlockedUrl(targetUrl)
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse? {
                val reqUrl = request?.url?.toString()?.trim().orEmpty()
                if (reqUrl.isEmpty()) return super.shouldInterceptRequest(view, request)
                val currentAllowedSearxng = allowedSearxngBaseRef.get()
                val allowed = if (request?.isForMainFrame == true) {
                    LiveBrowserUrlPolicy.isAllowedMainFrameUrl(reqUrl, currentAllowedSearxng)
                } else {
                    LiveBrowserUrlPolicy.isAllowedSubresourceUrl(reqUrl, currentAllowedSearxng)
                }
                if (!allowed) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Blocked by Harmony WebView SSRF Policy",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0)),
                    )
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                val cleanUrl = url?.trim().orEmpty()
                if (LiveBrowserUrlPolicy.isAllowedMainFrameUrl(cleanUrl, allowedSearxngBaseRef.get())) {
                    mainFrameErrorObserved.set(false)
                    lastUrlRef.set(cleanUrl)
                    navigationObserved.set(true)
                    jsBridge.onMainFrameNavigationStarted(cleanUrl)
                    onLocationChanged(cleanUrl, lastTitleRef.get().ifBlank { null })
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (destroyed.get()) return
                val cleanUrl = url?.trim().orEmpty()
                val title = view?.title?.trim().orEmpty()
                val okPage = !mainFrameErrorObserved.get() &&
                    LiveBrowserUrlPolicy.isAllowedMainFrameUrl(cleanUrl, allowedSearxngBaseRef.get())
                if (okPage) {
                    lastUrlRef.set(cleanUrl)
                    if (title.isNotEmpty()) lastTitleRef.set(title)
                    onLocationChanged(cleanUrl, title.ifBlank { null })
                    injectBundleIfPresent(view)
                }
                pageFinishedWaiter.getAndSet(null)?.complete(okPage to if (okPage) cleanUrl else "")
            }

            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                // Fail-closed on any TLS/SSL error — never ignore certificate errors.
                mainFrameErrorObserved.set(true)
                pageFinishedWaiter.getAndSet(null)?.complete(false to "")
                handler?.cancel()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) {
                    mainFrameErrorObserved.set(true)
                    pageFinishedWaiter.getAndSet(null)?.complete(false to "")
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                mainFrameErrorObserved.set(true)
                jsBridge.cancelAll("webview_render_process_gone")
                pageFinishedWaiter.getAndSet(null)?.complete(false to "")
                onRenderCrash()
                return true
            }
        }
        return wv
    }

    private fun buildInjectBundleScript(): String {
        val quotedSlot = JSONObject.quote(agentSlotName)
        return "(function(){ try { if (typeof window[$quotedSlot] === 'undefined') {\n$pageAgentBundleJs\n if (typeof HarmonyPageAgent !== 'undefined' && typeof HarmonyPageAgent.invoke === 'function') { Object.defineProperty(window, $quotedSlot, { value: Object.freeze(HarmonyPageAgent), writable: false, configurable: false, enumerable: false }); } } return typeof window[$quotedSlot] !== 'undefined' && typeof window[$quotedSlot].invoke === 'function'; } catch (_) { return false; } })();"
    }

    private fun injectBundleIfPresent(view: WebView?) {
        if (destroyed.get() || view == null || pageAgentBundleJs.isBlank()) return
        runCatching { view.evaluateJavascript(buildInjectBundleScript(), null) }
    }

    private suspend fun ensureBundleInjectedOnMain(): Boolean = withContext(Dispatchers.Main) {
        if (destroyed.get() || pageAgentBundleJs.isBlank()) return@withContext false
        val ready = CompletableDeferred<Boolean>()
        val script = buildInjectBundleScript()
        runCatching {
            webView.evaluateJavascript(script) { raw ->
                ready.complete(raw?.trim() == "true")
            }
        }.onFailure {
            ready.complete(false)
        }
        withTimeoutOrNull(4_000L) { ready.await() } ?: false
    }

    private suspend fun invokeJsCommand(
        cmd: String,
        params: JSONObject = JSONObject(),
        timeoutMs: Long = 10_000L,
        completeOnNavigation: Boolean = false,
    ): JSONObject {
        if (destroyed.get()) {
            return JSONObject().put("ok", false).put("error", "driver_disposed")
        }
        val injected = ensureBundleInjectedOnMain()
        if (!injected) {
            return JSONObject().put("ok", false).put("error", "page_agent_bundle_unavailable")
        }
        val (callId, deferred) = jsBridge.registerCall(completeOnNavigation = completeOnNavigation)
        val quotedSlot = JSONObject.quote(agentSlotName)
        val jsCall = "(function(){ var a = window[$quotedSlot]; if (a && typeof a.invoke === 'function') { a.invoke(${JSONObject.quote(callId)}, ${JSONObject.quote(cmd)}, $params); } })();"
        withContext(Dispatchers.Main) {
            if (!destroyed.get()) {
                webView.evaluateJavascript(jsCall, null)
            } else {
                deferred.complete(JSONObject().put("ok", false).put("error", "driver_disposed"))
            }
        }
        val response = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (response == null) {
            jsBridge.removeCall(callId)
            return JSONObject().put("ok", false).put("error", "page_agent_timeout_$cmd")
        }
        return response
    }

    override suspend fun navigate(url: String): LiveBrowserActionResult {
        if (!LiveBrowserUrlPolicy.isAllowedMainFrameUrl(url, allowedSearxngBaseRef.get())) {
            onBlockedUrl(url)
            return LiveBrowserActionResult(success = false, message = "Blocked non-HTTPS or unsafe URL.")
        }
        if (destroyed.get()) {
            return LiveBrowserActionResult(success = false, message = "Browser closed.")
        }
        val waiter = CompletableDeferred<Pair<Boolean, String>>()
        pageFinishedWaiter.getAndSet(waiter)?.cancel()
        navigationObserved.set(false)
        mainFrameErrorObserved.set(false)
        withContext(Dispatchers.Main) {
            if (!destroyed.get()) {
                webView.loadUrl(url)
            } else {
                waiter.complete(false to "")
            }
        }
        val (loadedOk, finalUrl) = withTimeoutOrNull(16_000L) { waiter.await() }
            ?: run {
                val fallbackUrl = withContext(Dispatchers.Main) {
                    if (destroyed.get()) "" else webView.url.orEmpty()
                }
                val ok = !destroyed.get() && !mainFrameErrorObserved.get() &&
                    LiveBrowserUrlPolicy.isAllowedMainFrameUrl(fallbackUrl, allowedSearxngBaseRef.get())
                ok to if (ok) fallbackUrl else ""
            }
        if (!loadedOk || finalUrl.isBlank()) {
            return LiveBrowserActionResult(
                success = false,
                message = "Failed to load page.",
                navigatedUrl = "",
            )
        }
        // Brief DOM settle so dynamic content & layout rectangles stabilize before indexing.
        delay(350L)
        ensureBundleInjectedOnMain()
        return LiveBrowserActionResult(
            success = true,
            message = "Loaded $finalUrl",
            navigatedUrl = finalUrl,
        )
    }

    override suspend fun getBrowserState(enableMask: Boolean): LiveBrowserPageState {
        val resp = invokeJsCommand(
            cmd = "getBrowserState",
            params = JSONObject().put("enableMask", enableMask),
            timeoutMs = 12_000L,
        )
        // Always read the native-trusted WebView URL on Main so hostile page JS can never spoof
        // `data.url` to bypass `/login`, `/checkout`, or `/oauth/authorize` auto-handoff checks.
        val trustedUrl = withContext(Dispatchers.Main) {
            if (destroyed.get()) lastUrlRef.get() else webView.url.orEmpty().ifBlank { lastUrlRef.get() }
        }
        val trustedTitle = withContext(Dispatchers.Main) {
            if (destroyed.get()) lastTitleRef.get() else webView.title.orEmpty().ifBlank { lastTitleRef.get() }
        }
        val data = resp.optJSONObject("data")
        if (!resp.optBoolean("ok", false) || data == null) {
            return LiveBrowserPageState(
                url = trustedUrl,
                title = trustedTitle,
                excerpt = resp.optString("error", ""),
            )
        }
        return LiveBrowserPageState(
            url = trustedUrl,
            title = data.optString("title", "").ifBlank { trustedTitle },
            header = data.optString("header", ""),
            content = data.optString("content", ""),
            footer = data.optString("footer", ""),
            excerpt = data.optString("excerpt", ""),
            elementCount = data.optInt("elementCount", 0),
            hasCaptcha = data.optBoolean("hasCaptcha", false),
            hasVisiblePasswordInput = data.optBoolean("hasVisiblePasswordInput", false),
        )
    }

    override suspend fun inspectElement(index: Int): LiveBrowserElementInfo {
        val resp = invokeJsCommand(
            cmd = "inspectElement",
            params = JSONObject().put("index", index),
            timeoutMs = 5_000L,
        )
        val data = resp.optJSONObject("data")
        if (!resp.optBoolean("ok", false) || data == null || !data.optBoolean("found", false)) {
            return LiveBrowserElementInfo(
                found = false,
                index = index,
                reason = data?.optString("reason") ?: resp.optString("error", "element_not_found"),
            )
        }
        val boxObj = data.optJSONObject("normBox")
        val normBox = if (boxObj != null) {
            Norm1000Box(
                x0 = boxObj.optInt("x0", 0),
                y0 = boxObj.optInt("y0", 0),
                x1 = boxObj.optInt("x1", 0),
                y1 = boxObj.optInt("y1", 0),
            ).normalized
        } else {
            null
        }
        return LiveBrowserElementInfo(
            found = true,
            index = data.optInt("index", index),
            tag = data.optString("tag", ""),
            inputType = data.optString("inputType", ""),
            nameAttr = data.optString("nameAttr", ""),
            autocomplete = data.optString("autocomplete", ""),
            href = data.optString("href", ""),
            formAction = data.optString("formAction", ""),
            label = data.optString("label", ""),
            isSubmit = data.optBoolean("isSubmit", false),
            normBox = normBox,
        )
    }

    override suspend fun clickElement(index: Int): LiveBrowserActionResult {
        return runNavigationAwareDomAction(
            cmd = "clickElement",
            params = JSONObject().put("index", index),
        )
    }

    override suspend fun inputText(index: Int, text: String, pressEnter: Boolean): LiveBrowserActionResult {
        return runNavigationAwareDomAction(
            cmd = "inputText",
            params = JSONObject()
                .put("index", index)
                .put("text", text)
                .put("pressEnter", pressEnter),
        )
    }

    override suspend fun selectOption(index: Int, optionText: String): LiveBrowserActionResult {
        val resp = invokeJsCommand(
            cmd = "selectOption",
            params = JSONObject().put("index", index).put("optionText", optionText),
            timeoutMs = 10_000L,
        )
        val data = resp.optJSONObject("data")
        val ok = resp.optBoolean("ok", false) && (data?.optBoolean("success", false) == true)
        return LiveBrowserActionResult(
            success = ok,
            message = data?.optString("message").orEmpty().ifBlank { resp.optString("error", "") },
        )
    }

    override suspend fun scroll(down: Boolean, numPages: Double, enableMask: Boolean): LiveBrowserActionResult {
        val resp = invokeJsCommand(
            cmd = "scroll",
            params = JSONObject()
                .put("down", down)
                .put("numPages", numPages)
                .put("enableMask", enableMask),
            timeoutMs = 8_000L,
        )
        val data = resp.optJSONObject("data")
        val ok = resp.optBoolean("ok", false) && (data?.optBoolean("success", false) == true)
        delay(200L)
        return LiveBrowserActionResult(
            success = ok,
            message = data?.optString("message").orEmpty().ifBlank { resp.optString("error", "") },
        )
    }

    override suspend fun guidePointElement(index: Int): LiveBrowserActionResult {
        val resp = invokeJsCommand(
            cmd = "guidePointElement",
            params = JSONObject().put("index", index),
            timeoutMs = 6_000L,
        )
        val data = resp.optJSONObject("data")
        val ok = resp.optBoolean("ok", false) && (data?.optBoolean("success", false) == true)
        return LiveBrowserActionResult(
            success = ok,
            message = data?.optString("message").orEmpty().ifBlank { resp.optString("error", "") },
        )
    }

    override suspend fun showMask() {
        invokeJsCommand("showMask", timeoutMs = 4_000L)
    }

    override suspend fun hideMask() {
        invokeJsCommand("hideMask", timeoutMs = 4_000L)
    }

    override suspend fun dispose() {
        invokeJsCommand("dispose", timeoutMs = 2_000L)
    }

    fun goBackIfPossible() {
        if (!destroyed.get() && webView.canGoBack()) {
            webView.goBack()
        }
    }

    fun reloadCurrentPage() {
        if (!destroyed.get() && LiveBrowserUrlPolicy.isAllowedMainFrameUrl(lastUrlRef.get(), allowedSearxngBaseRef.get())) {
            webView.reload()
        }
    }

    fun destroyWebViewAndWipeStorage() {
        if (!destroyed.compareAndSet(false, true)) return
        jsBridge.cancelAll("webview_destroyed")
        pageFinishedWaiter.getAndSet(null)?.cancel()
        runCatching {
            webView.stopLoading()
            webView.removeJavascriptInterface(LiveBrowserCuaJsBridge.JS_INTERFACE_NAME)
            webView.loadUrl("about:blank")
            webView.clearHistory()
            webView.clearCache(true)
            webView.onPause()
            webView.removeAllViews()
            webView.destroy()
        }
        runCatching {
            // Reset process-wide ServiceWorkerClient to fail-closed public-HTTPS-only policy so
            // no per-session configuration is retained after teardown.
            ServiceWorkerController.getInstance().setServiceWorkerClient(createServiceWorkerClient(null))
        }
        WebViewCuaSecurity.clearProcessWebViewStorage()
    }

    private suspend fun runNavigationAwareDomAction(
        cmd: String,
        params: JSONObject,
    ): LiveBrowserActionResult {
        val preUrl = lastUrlRef.get()
        navigationObserved.set(false)
        mainFrameErrorObserved.set(false)
        val navWaiter = CompletableDeferred<Pair<Boolean, String>>()
        pageFinishedWaiter.getAndSet(navWaiter)?.cancel()

        val resp = invokeJsCommand(
            cmd = cmd,
            params = params,
            timeoutMs = 12_000L,
            completeOnNavigation = true,
        )
        val data = resp.optJSONObject("data")
        val ok = resp.optBoolean("ok", false) && (data?.optBoolean("success", false) == true)

        // Allow brief window to see whether clicking/submitting triggered a navigation.
        if (ok) {
            delay(350L)
            val currentUrl = withContext(Dispatchers.Main) {
                if (destroyed.get()) lastUrlRef.get() else webView.url.orEmpty()
            }
            if (navigationObserved.get() || (currentUrl.isNotBlank() && currentUrl != preUrl)) {
                withTimeoutOrNull(12_000L) { navWaiter.await() }
                delay(350L)
                ensureBundleInjectedOnMain()
            } else {
                pageFinishedWaiter.compareAndSet(navWaiter, null)
                navWaiter.cancel()
            }
        } else {
            pageFinishedWaiter.compareAndSet(navWaiter, null)
            navWaiter.cancel()
        }

        val postUrl = withContext(Dispatchers.Main) {
            if (destroyed.get()) lastUrlRef.get() else webView.url.orEmpty().ifBlank { lastUrlRef.get() }
        }
        return LiveBrowserActionResult(
            success = ok,
            message = data?.optString("message").orEmpty().ifBlank { resp.optString("error", "") },
            navigatedUrl = if (postUrl != preUrl) postUrl else "",
        )
    }

    companion object {
        /**
         * Static factory (never captures `this@AndroidVisibleWebViewDriver`, `WebView`, or Activity
         * `Context`) for the process-wide [ServiceWorkerController] singleton.
         */
        internal fun createServiceWorkerClient(allowedSearxngBaseUrl: String?): ServiceWorkerClient {
            val allowedBase = allowedSearxngBaseUrl
            return object : ServiceWorkerClient() {
                override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? {
                    val reqUrl = request?.url?.toString()?.trim().orEmpty()
                    if (reqUrl.isEmpty() || !LiveBrowserUrlPolicy.isAllowedSubresourceUrl(reqUrl, allowedBase)) {
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            403,
                            "Blocked by Harmony WebView SSRF Policy",
                            emptyMap(),
                            ByteArrayInputStream(ByteArray(0)),
                        )
                    }
                    return null
                }
            }
        }
    }
}

/**
 * Android native offline `TextToSpeech` narration speaker strictly routed through
 * [OfflineTtsController] so 100% Sacred Quran TTS bypass (`filterSacredQuranForSpeech`) and
 * offline-only voice selection are guaranteed on every spoken step and final summary.
 */
private class AndroidOfflineTtsNarrationSpeaker(
    context: Context,
    private val speechRateProvider: () -> Float,
) : LiveBrowserNarrationSpeaker {

    private val onFinishedRef = AtomicReference<(() -> Unit)?>(null)
    private val tts = OfflineTtsController(
        context = context.applicationContext,
        onStateChanged = { msgId ->
            if (msgId == null) {
                onFinishedRef.getAndSet(null)?.invoke()
            }
        },
        onAllSpoken = {
            onFinishedRef.getAndSet(null)?.invoke()
        },
    )

    override fun speak(utteranceKey: String, safeText: String, onFinished: () -> Unit) {
        val prepared = OfflineTtsController.prepareTextForSpeech(safeText)
        if (prepared.isBlank() || !OfflineTtsController.hasSpokenText(prepared)) {
            onFinished()
            return
        }
        onFinishedRef.set(null)
        tts.stop()
        onFinishedRef.set(onFinished)
        tts.setSpeechRate(speechRateProvider())
        tts.speak(utteranceKey, safeText)
    }

    override fun stop() {
        onFinishedRef.set(null)
        tts.stop()
    }

    fun shutdown() {
        onFinishedRef.set(null)
        tts.shutdown()
    }
}

/**
 * Android hands-free voice capture sink backed by Harmony's already-shipped on-device
 * `Cohere 2.0 Nano` (`OfflineAudioOrchestrator`), `Smart Turn v3.2` EOT, and hardware AEC
 * (`AndroidFullDuplexAudioDriver` + `FullDuplexVoiceSession`). Uses zero new permissions
 * (`RECORD_AUDIO` already in Play manifest) and releases `AudioRecord` + `.q4aud` handles cleanly
 * off the Main thread on `stopListening()` / `ON_STOP` / `onDispose`.
 */
private class AndroidLiveBrowserVoiceCaptureSink(
    private val context: Context,
    private val vm: HarmonyViewModel,
    private val mainScope: CoroutineScope,
    private val isArabicProvider: () -> Boolean,
) : LiveBrowserVoiceCaptureSink {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioDriver = AndroidFullDuplexAudioDriver(context.applicationContext)
    private val audioDriverMutex = Mutex()
    private val active = AtomicBoolean(false)
    private val activeNarrationEpoch = AtomicLong(0L)
    private val partialCbRef = AtomicReference<((String) -> Unit)?>(null)
    private val finalCbRef = AtomicReference<((String, String) -> Unit)?>(null)
    private val bargeInCbRef = AtomicReference<(() -> Unit)?>(null)

    private var startupJob: Job? = null
    private var vadCollectJob: Job? = null

    private val fdSession = FullDuplexVoiceSession(
        playbackSink = audioDriver,
        audioHandleLease = vm.offlineAudioOrchestrator,
        asrExecutor = { task ->
            ioScope.launch { task() }
        },
        callbacks = object : FullDuplexTurnCallbacks {
            override fun onBargeIn(newEpoch: Long, interruptedSnippet: String) {
                activeNarrationEpoch.set(0L)
                mainScope.launch(Dispatchers.Main.immediate) {
                    if (active.get()) {
                        bargeInCbRef.get()?.invoke()
                    }
                }
            }

            override fun onPartialUserTranscript(epoch: Long, partialText: String) {
                if (!active.get()) return
                mainScope.launch(Dispatchers.Main.immediate) {
                    if (active.get()) {
                        partialCbRef.get()?.invoke(partialText)
                    }
                }
            }

            override fun onUtteranceTranscribed(epoch: Long, transcript: String, language: String) {
                if (!active.get()) return
                val heardAr = language.equals("ar", ignoreCase = true) ||
                    OfflineTtsController.containsArabicScript(transcript)
                updateLangHint(heardAr)
                mainScope.launch(Dispatchers.Main.immediate) {
                    if (active.get()) {
                        finalCbRef.get()?.invoke(transcript, language)
                    }
                }
            }

            override fun onFallbackToSystemTts(epoch: Long, clauseText: String) {
                // CUA narration uses AndroidOfflineTtsNarrationSpeaker directly; unused here.
            }
        },
    )

    private fun updateLangHint(lastTurnWasArabic: Boolean) {
        val hint = vm.offlineAudioOrchestrator.buildConfiguredAsrLangHint(
            explicitLangHint = "auto",
            isArabicUi = vm.ui.value.appLanguage == AppLanguage.ARABIC || isArabicProvider(),
            lastTurnWasArabic = lastTurnWasArabic,
            verbatim = false,
            partialIntervalMs = AsrHotwordPolicy.DEFAULT_PARTIAL_INTERVAL_MS,
        )
        fdSession.setLanguageHint(hint)
    }

    override fun startListening(
        onPartial: (String) -> Unit,
        onFinal: (transcript: String, language: String) -> Unit,
        onVadLevel: (Float) -> Unit,
        onBargeIn: () -> Unit,
        onError: (String) -> Unit,
    ): Boolean {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        if (!active.compareAndSet(false, true)) return true
        vm.liveBrowserVoiceActive.set(true)

        partialCbRef.set(onPartial)
        finalCbRef.set(onFinal)
        bargeInCbRef.set(onBargeIn)
        updateLangHint(isArabicProvider())
        val mediaFriendly = vm.ui.value.mediaFriendlyMicMode
        fdSession.setMediaFriendlyMicMode(mediaFriendly)

        startupJob?.cancel()
        vadCollectJob?.cancel()
        startupJob = ioScope.launch {
            try {
                val startedOk = audioDriverMutex.withLock {
                    // Synchronously stop LiveVoice's AudioRecord without tearing down offlineAudioOrchestrator.
                    vm.fullDuplexSession.stop()
                    runCatching { vm.fullDuplexDriver.stopAndRelease() }
                    if (!active.get()) return@withLock false

                    val started = audioDriver.startForegroundCapture(
                        mediaFriendlyMode = mediaFriendly,
                        onCaptureError = { code ->
                            if (active.get()) {
                                mainScope.launch(Dispatchers.Main.immediate) {
                                    if (active.get()) {
                                        onError("Mic capture interrupted ($code)")
                                    }
                                }
                            }
                        },
                    ) { frame ->
                        if (active.get()) {
                            fdSession.processMicFrame(frame, FullDuplexVoiceSession.CAPTURE_SAMPLE_RATE)
                        }
                    }
                    if (!started || !active.get()) {
                        runCatching { audioDriver.stopAndRelease() }
                        if (active.compareAndSet(true, false)) {
                            vm.liveBrowserVoiceActive.set(false)
                            mainScope.launch(Dispatchers.Main.immediate) {
                                onError("Could not start microphone capture")
                            }
                        }
                        return@withLock false
                    }
                    true
                }
                if (!startedOk || !active.get()) return@launch

                fdSession.startFullDuplex(
                    aecActive = audioDriver.isAecEnabled,
                    noiseSuppressorActive = audioDriver.isNoiseSuppressorEnabled,
                    playbackSampleRateHz = audioDriver.activeSampleRateHz,
                    isHeadsetRoute = audioDriver.isHeadsetRoute,
                )

                // Warm Cohere 2.0 Nano ASR + Smart Turn v3.2 handles off-main so first utterance is crisp.
                runCatching { vm.offlineAudioOrchestrator.getOrOpenAsrOnlySessionHandle() }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val wasActive = active.compareAndSet(true, false)
                if (wasActive) {
                    vm.liveBrowserVoiceActive.set(false)
                }
                withContext(NonCancellable) {
                    audioDriverMutex.withLock {
                        if (!active.get()) {
                            runCatching { audioDriver.stopAndRelease() }
                        }
                    }
                }
                if (wasActive) {
                    val msg = t.message?.take(80) ?: "Voice startup error"
                    mainScope.launch(Dispatchers.Main.immediate) {
                        onError(msg)
                    }
                }
            }
        }

        vadCollectJob = ioScope.launch {
            try {
                fdSession.snapshot.collect { snap ->
                    if (active.get()) {
                        onVadLevel(snap.vadProbability)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            }
        }
        return true
    }

    override fun notifyNarrationSpeaking(speaking: Boolean) {
        if (!active.get()) return
        if (speaking) {
            // Raises VAD barge-in threshold to 0.72f + two-stage reversible barge-in so TTS output
            // does not loop back into ASR while genuine spoken "Stop"/"Pause" still barges in cleanly.
            activeNarrationEpoch.set(fdSession.beginAssistantTurn())
        } else {
            val snapState = fdSession.snapshot.value.state
            val prevEp = activeNarrationEpoch.getAndSet(0L)
            if (snapState == FullDuplexState.THINKING_AND_SPEAKING ||
                snapState == FullDuplexState.TENTATIVE_BARGE_IN
            ) {
                val ep = if (prevEp != 0L) prevEp else fdSession.currentEpoch
                fdSession.onAssistantStreamDone(ep)
            } else if (snapState == FullDuplexState.TRANSCRIBING) {
                val ep = fdSession.beginAssistantTurn()
                fdSession.onAssistantStreamDone(ep)
            }
        }
    }

    override fun stopListening() {
        active.set(false)
        vm.liveBrowserVoiceActive.set(false)
        activeNarrationEpoch.set(0L)
        partialCbRef.set(null)
        finalCbRef.set(null)
        bargeInCbRef.set(null)
        startupJob?.cancel()
        startupJob = null
        vadCollectJob?.cancel()
        vadCollectJob = null
        fdSession.stop()
        ioScope.launch {
            audioDriverMutex.withLock {
                if (active.get()) return@withLock
                runCatching { audioDriver.stopAndRelease() }
                if (!vm.ui.value.isLiveVoiceActive && !vm.liveBrowserVoiceActive.get()) {
                    runCatching { vm.offlineAudioOrchestrator.releaseNativeSession() }
                }
            }
        }
    }

    fun shutdownScope() {
        active.set(false)
        vm.liveBrowserVoiceActive.set(false)
        activeNarrationEpoch.set(0L)
        partialCbRef.set(null)
        finalCbRef.set(null)
        bargeInCbRef.set(null)
        startupJob?.cancel()
        startupJob = null
        vadCollectJob?.cancel()
        vadCollectJob = null
        fdSession.stop()
        ioScope.launch {
            try {
                audioDriverMutex.withLock {
                    runCatching { audioDriver.stopAndRelease() }
                    if (!vm.ui.value.isLiveVoiceActive && !vm.liveBrowserVoiceActive.get()) {
                        runCatching { vm.offlineAudioOrchestrator.releaseNativeSession() }
                    }
                }
            } finally {
                ioScope.cancel()
            }
        }
    }
}

/**
 * Full-screen visible In-App Browser CUA Dialog powered by Harmony's local `Qwen4-35B` engine
 * and bundled `@page-agent/page-controller` (`MIT`), with optional hands-free on-device voice
 * steering (`Cohere 2.0 Nano` + `Smart Turn v3.2`) and bilingual `OfflineTtsController` narration.
 *
 * Uses a full-screen [Dialog] (`usePlatformDefaultWidth = false`) rather than a swipe-dismissible
 * bottom sheet so vertical touch scrolling inside the live [WebView] never conflicts with sheet drag.
 */
@Composable
fun LiveBrowserCuaDialog(
    initialGoal: String,
    vm: HarmonyViewModel,
    onToast: (String) -> Unit,
    onDismiss: () -> Unit,
    autoStartVoice: Boolean = false,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val strings = LocalAppStrings.current
    val isArabic = strings.isArabic
    val scope = rememberCoroutineScope()
    val vmState by vm.ui.collectAsState()

    val searchProvider = vmState.webSearchProvider
    val searxngUrl = vmState.searxngUrl
    val usesOptionalSearxng = searchProvider == WebSearchProvider.SEARXNG || searchProvider == WebSearchProvider.AUTO
    val configuredSearxngBase = remember(usesOptionalSearxng, searxngUrl) {
        if (usesOptionalSearxng) LiveBrowserUrlPolicy.normalizeSearxngBaseUrl(searxngUrl) else null
    }

    var goalInput by remember { mutableStateOf(initialGoal.trim()) }
    var loadProgress by remember { mutableIntStateOf(0) }
    val controllerRef = remember { AtomicReference<LiveBrowserCuaController?>(null) }

    // Keep driver, controller, and voiceController keyed ONLY on stable configuredSearxngBase so
    // background local-SearXNG probing NEVER tears down the mounted AndroidView WebView or kills
    // Frame-1 autoStartVoice tasks!
    val driver = remember(context, configuredSearxngBase) {
        AndroidVisibleWebViewDriver(
            context = context,
            onProgressChanged = { loadProgress = it },
            onLocationChanged = { url, title ->
                controllerRef.get()?.updateBrowserLocation(url, title)
            },
            onBlockedUrl = { blocked ->
                onToast(
                    if (isArabic) {
                        "تم حظر رابط غير آمن: ${blocked.take(48)}"
                    } else {
                        "Blocked unsafe or non-HTTPS URL: ${blocked.take(48)}"
                    },
                )
            },
            onRenderCrash = {
                controllerRef.get()?.stop()
                onToast(
                    if (isArabic) {
                        "تم إعادة ضبط عارض الويب بأمان"
                    } else {
                        "WebView process reset safely"
                    },
                )
            },
            allowedSearxngBaseUrl = configuredSearxngBase,
        )
    }

    val controller = remember(driver, searchProvider, configuredSearxngBase, isArabic) {
        LiveBrowserCuaController(
            scope = scope,
            driver = driver,
            completeLlm = { messages -> vm.runLiveBrowserCuaCompletion(messages) },
            maxSteps = LiveBrowserCuaController.DEFAULT_MAX_STEPS,
            searchProvider = searchProvider,
            searxngUrl = configuredSearxngBase.orEmpty(),
            preferArabic = isArabic,
            localSearxngProbe = if (usesOptionalSearxng && configuredSearxngBase == null) {
                {
                    if (WebResearchEngine.probeLocalSearxngReachable()) {
                        WebResearchEngine.DEFAULT_LOCAL_SEARXNG_URL
                    } else {
                        null
                    }
                }
            } else {
                null
            },
            onDetectedLocalSearxng = { detected ->
                driver.updateAllowedSearxngBaseUrl(configuredSearxngBase ?: detected)
            },
        ).also { controllerRef.set(it) }
    }

    LaunchedEffect(usesOptionalSearxng, configuredSearxngBase, driver, controller) {
        if (usesOptionalSearxng && configuredSearxngBase == null) {
            val detected = if (WebResearchEngine.probeLocalSearxngReachable()) {
                WebResearchEngine.DEFAULT_LOCAL_SEARXNG_URL
            } else {
                null
            }
            controller.updateDetectedLocalSearxngUrl(detected)
        } else {
            driver.updateAllowedSearxngBaseUrl(configuredSearxngBase)
        }
    }

    val narrationSpeaker = remember(context) {
        AndroidOfflineTtsNarrationSpeaker(
            context = context,
            speechRateProvider = { vm.ui.value.ttsSpeechRate },
        )
    }

    val voiceCaptureSink = remember(context, vm, scope) {
        AndroidLiveBrowserVoiceCaptureSink(
            context = context,
            vm = vm,
            mainScope = scope,
            isArabicProvider = { isArabic },
        )
    }

    val voiceController = remember(controller, voiceCaptureSink, narrationSpeaker) {
        LiveBrowserCuaVoiceController(
            scope = scope,
            cuaController = controller,
            captureSink = voiceCaptureSink,
            narrationSpeaker = narrationSpeaker,
            isArabicProvider = { isArabic },
            onGoalSteered = { newGoal -> goalInput = newGoal },
        )
    }

    val uiState by controller.state.collectAsState()
    val voiceState by voiceController.voiceState.collectAsState()

    val hostActivity = remember(context) { context.findHostActivity() }
    val hasRecordAudioPermission: () -> Boolean = {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }
    val shouldShowRecordAudioRationale: () -> Boolean = {
        hostActivity?.let {
            ActivityCompat.shouldShowRequestPermissionRationale(it, Manifest.permission.RECORD_AUDIO)
        } ?: false
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        vm.markRecordAudioPermissionRequested()
        if (granted) {
            voiceController.enableHandsFreeVoice()
        } else {
            onToast(strings.liveBrowserVoiceMicNeededToast)
        }
    }

    val requestEnableHandsFreeVoice: () -> Unit = {
        when (
            RuntimePermissionPolicy.resolveAction(
                isGranted = hasRecordAudioPermission(),
                wasRequestedBefore = vm.ui.value.recordAudioPermissionRequested,
                shouldShowRationale = shouldShowRecordAudioRationale(),
            )
        ) {
            PermissionRequestAction.ALREADY_GRANTED -> {
                if (!voiceController.enableHandsFreeVoice()) {
                    onToast(strings.liveBrowserVoiceMicNeededToast)
                }
            }
            PermissionRequestAction.SHOW_PERMANENT_DENIAL_SETTINGS_DIALOG -> {
                onToast(strings.liveBrowserVoiceMicDeniedToast)
            }
            PermissionRequestAction.REQUEST_SYSTEM_PROMPT -> {
                vm.markRecordAudioPermissionRequested()
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    // Auto-start hands-free voice + browsing task when launched from Live Voice mode.
    LaunchedEffect(autoStartVoice, initialGoal) {
        if (autoStartVoice) {
            val cleanInitial = initialGoal.trim()
            if (cleanInitial.isNotEmpty() && controller.state.value.phase == LiveBrowserCuaPhase.IDLE) {
                goalInput = cleanInitial
                controller.startTask(cleanInitial, mode = controller.state.value.mode)
            }
            requestEnableHandsFreeVoice()
        }
    }

    // Strict Google Play foreground-only mic boundary: stop voice capture immediately on ON_STOP.
    DisposableEffect(lifecycleOwner, voiceController) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                voiceController.disableHandsFreeVoice()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(driver) {
        onDispose { driver.destroyWebViewAndWipeStorage() }
    }
    DisposableEffect(controller) {
        onDispose { controller.disposeSession() }
    }
    DisposableEffect(voiceController) {
        onDispose { voiceController.dispose() }
    }
    DisposableEffect(voiceCaptureSink) {
        onDispose { voiceCaptureSink.shutdownScope() }
    }
    DisposableEffect(narrationSpeaker) {
        onDispose { narrationSpeaker.shutdown() }
    }

    Dialog(
        onDismissRequest = {
            voiceController.disableHandsFreeVoice()
            controller.stop()
            onDismiss()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
        ),
    ) {
        // Capture FocusManager, SoftwareKeyboardController, and View STRICTLY INSIDE the Dialog's
        // own Window/ComposeView so clearFocus() & InputMethodManager hide the Dialog IME cleanly.
        val dialogFocusManager = LocalFocusManager.current
        val dialogKeyboardController = LocalSoftwareKeyboardController.current
        val dialogView = LocalView.current
        val dismissImeKeyboard: () -> Unit = {
            dialogFocusManager.clearFocus(force = true)
            dialogKeyboardController?.hide()
            runCatching {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(dialogView.windowToken, 0)
            }
        }

        // Auto-dismiss soft keyboard when browsing starts/plans/finishes, while NEVER interfering
        // with user keyboard entry during IDLE or USER_TAKEOVER (login/password/CAPTCHA handoff).
        LaunchedEffect(uiState.phase) {
            if (uiState.phase == LiveBrowserCuaPhase.LOADING_PAGE ||
                uiState.phase == LiveBrowserCuaPhase.THINKING ||
                uiState.phase == LiveBrowserCuaPhase.COMPLETED
            ) {
                dismissImeKeyboard()
            }
        }

        Surface(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 1. Top Browser Chrome (HTTPS Lock + URL + Back/Reload + Close)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(
                        onClick = { driver.goBackIfPossible() },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = if (isArabic) "رجوع" else "Back",
                        )
                    }

                    Surface(
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = "HTTPS",
                                modifier = Modifier.size(15.dp),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                                Text(
                                    text = uiState.currentUrl.ifBlank { strings.liveBrowserTitle },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = { driver.reloadCurrentPage() },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = if (isArabic) "تحديث" else "Reload",
                        )
                    }

                    // Header Hands-Free Voice Mic Pill (1-tap toggle, Cohere 2.0 Nano + Smart Turn v3.2)
                    Surface(
                        onClick = {
                            dismissImeKeyboard()
                            if (voiceState.handsFreeEnabled) {
                                voiceController.disableHandsFreeVoice()
                            } else {
                                requestEnableHandsFreeVoice()
                            }
                        },
                        shape = RoundedCornerShape(20.dp),
                        color = if (voiceState.handsFreeEnabled) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)
                        },
                        border = BorderStroke(
                            1.dp,
                            if (voiceState.handsFreeEnabled) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.outlineVariant
                            },
                        ),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = if (voiceState.handsFreeEnabled) {
                                    Icons.Default.GraphicEq
                                } else {
                                    Icons.Default.Mic
                                },
                                contentDescription = if (voiceState.handsFreeEnabled) {
                                    strings.liveBrowserVoicePillOn
                                } else {
                                    strings.liveBrowserVoicePillOff
                                },
                                modifier = Modifier.size(18.dp),
                                tint = if (voiceState.handsFreeEnabled) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }

                    if (voiceState.handsFreeEnabled) {
                        IconButton(
                            onClick = { voiceController.toggleNarrationMuted() },
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                imageVector = if (voiceState.narrationMuted) {
                                    Icons.AutoMirrored.Filled.VolumeOff
                                } else {
                                    Icons.AutoMirrored.Filled.VolumeUp
                                },
                                contentDescription = if (voiceState.narrationMuted) {
                                    strings.liveBrowserVoiceUnmuteDesc
                                } else {
                                    strings.liveBrowserVoiceMuteDesc
                                },
                                tint = if (voiceState.narrationMuted) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                            )
                        }
                    }

                    IconButton(
                        onClick = {
                            voiceController.disableHandsFreeVoice()
                            controller.stop()
                            onDismiss()
                        },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = if (isArabic) "إغلاق" else "Close",
                        )
                    }
                }

                // 2. Goal / URL Input Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        DynamicBidiInputScope(goalInput) { inputDir ->
                            OutlinedTextField(
                                value = goalInput,
                                onValueChange = { goalInput = it },
                                textStyle = dynamicInputTextStyle(inputDir),
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                placeholder = {
                                    Text(
                                        text = strings.liveBrowserInputPlaceholder,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                },
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(
                                    onGo = {
                                        val g = goalInput.trim()
                                        if (g.isNotEmpty()) {
                                            dismissImeKeyboard()
                                            controller.startTask(g, mode = uiState.mode)
                                        }
                                    },
                                ),
                                shape = RoundedCornerShape(14.dp),
                            )
                        }
                    }
                    Button(
                        onClick = {
                            val g = goalInput.trim()
                            if (g.isNotEmpty()) {
                                dismissImeKeyboard()
                                controller.startTask(g, mode = uiState.mode)
                            }
                        },
                        enabled = goalInput.isNotBlank(),
                        modifier = Modifier.height(52.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(text = strings.liveBrowserRunBtn, maxLines = 1)
                    }
                }

                // 3. Mode Toggle + Compact Physical-LTR Take Over / Resume / Stop Strip
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    FilterChip(
                        selected = uiState.mode == LiveBrowserCuaMode.AUTONOMOUS,
                        onClick = { controller.setMode(LiveBrowserCuaMode.AUTONOMOUS) },
                        label = { Text(strings.liveBrowserModeAuto, maxLines = 1) },
                        leadingIcon = if (uiState.mode == LiveBrowserCuaMode.AUTONOMOUS) {
                            { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(15.dp)) }
                        } else {
                            null
                        },
                    )
                    FilterChip(
                        selected = uiState.mode == LiveBrowserCuaMode.GUIDE_ONLY,
                        onClick = { controller.setMode(LiveBrowserCuaMode.GUIDE_ONLY) },
                        label = { Text(strings.liveBrowserModeGuide, maxLines = 1) },
                        leadingIcon = {
                            Icon(Icons.Default.TouchApp, contentDescription = null, modifier = Modifier.size(15.dp))
                        },
                    )

                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (uiState.isRunning && uiState.phase != LiveBrowserCuaPhase.USER_TAKEOVER) {
                                OutlinedButton(
                                    onClick = { controller.pauseForTakeOver() },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                ) {
                                    Icon(Icons.Default.PanTool, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(strings.liveBrowserTakeOverBtn, maxLines = 1)
                                }
                            }
                            if (uiState.phase == LiveBrowserCuaPhase.USER_TAKEOVER) {
                                Button(
                                    onClick = { controller.resumeFromTakeOver() },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(strings.liveBrowserResumeBtn, maxLines = 1)
                                }
                            }
                            if (uiState.isRunning) {
                                OutlinedButton(
                                    onClick = {
                                        voiceController.disableHandsFreeVoice()
                                        controller.stop()
                                    },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = MaterialTheme.colorScheme.error,
                                    ),
                                ) {
                                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Text(strings.liveBrowserStopBtn, maxLines = 1)
                                }
                            }
                        }
                    }
                }

                // Hands-Free Live Waveform & Listening Strip
                AnimatedVisibility(visible = voiceState.handsFreeEnabled) {
                    val voiceStatusLabel = when (voiceState.phase) {
                        LiveBrowserVoicePhase.SPEAKING_NARRATION -> strings.liveBrowserVoiceSpeaking
                        LiveBrowserVoicePhase.USER_SPEAKING -> {
                            val heard = voiceState.lastHeardText.take(48)
                            if (heard.isNotBlank()) "${strings.liveBrowserVoiceHeardPrefix}$heard" else strings.liveBrowserVoiceListening
                        }
                        else -> {
                            val fb = if (isArabic) voiceState.lastCommandFeedbackAr else voiceState.lastCommandFeedbackEn
                            fb.ifBlank { strings.liveBrowserVoiceHintBanner }
                        }
                    }
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 2.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // Compact 4-bar live VAD waveform indicator
                            val level = voiceState.vadLevel.coerceIn(0f, 1f)
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                val scales = listOf(0.55f, 1.0f, 0.8f, 0.45f)
                                scales.forEach { mult ->
                                    val barDp = (6f + (12f * level * mult)).coerceIn(5f, 18f).dp
                                    Box(
                                        modifier = Modifier
                                            .width(3.dp)
                                            .height(barDp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.primary),
                                    )
                                }
                            }
                            Text(
                                text = voiceStatusLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                // Live Step Status Pill
                val statusText = if (isArabic) uiState.statusAr else uiState.statusEn
                AnimatedVisibility(visible = statusText.isNotBlank()) {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 2.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (uiState.phase == LiveBrowserCuaPhase.LOADING_PAGE ||
                                uiState.phase == LiveBrowserCuaPhase.OBSERVING_DOM ||
                                uiState.phase == LiveBrowserCuaPhase.THINKING ||
                                uiState.phase == LiveBrowserCuaPhase.ACTING
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Default.OpenInBrowser,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                            }
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }

                // 4. Contextual Human Handoff / Inline Approval / Guide Step Banner
                AnimatedVisibility(visible = uiState.phase == LiveBrowserCuaPhase.USER_TAKEOVER) {
                    val reasonText = if (isArabic) {
                        uiState.handoffReasonAr.ifBlank { strings.liveBrowserHandoffDefault }
                    } else {
                        uiState.handoffReasonEn.ifBlank { strings.liveBrowserHandoffDefault }
                    }
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.PanTool,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            Text(
                                text = reasonText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                modifier = Modifier.weight(1f),
                            )
                            Button(
                                onClick = { controller.resumeFromTakeOver() },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text(strings.liveBrowserResumeBtn, maxLines = 1)
                            }
                        }
                    }
                }

                val approval = uiState.pendingApproval
                AnimatedVisibility(visible = uiState.phase == LiveBrowserCuaPhase.AWAITING_APPROVAL && approval != null) {
                    if (approval != null) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = if (isArabic) approval.summaryAr else approval.summaryEn,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                )
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Button(
                                        onClick = { controller.approvePendingAction() },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp),
                                    ) {
                                        Text(strings.liveBrowserApproveBtn)
                                    }
                                    OutlinedButton(
                                        onClick = { controller.denyPendingAction() },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp),
                                    ) {
                                        Text(strings.liveBrowserDenyBtn)
                                    }
                                }
                            }
                        }
                    }
                }

                val guideStep = uiState.pendingGuideStep
                AnimatedVisibility(visible = uiState.phase == LiveBrowserCuaPhase.GUIDE_STEP_READY && guideStep != null) {
                    if (guideStep != null) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.TouchApp,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = if (isArabic) guideStep.instructionAr else guideStep.instructionEn,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    onClick = { controller.advanceGuideStep() },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(strings.liveBrowserNextStepBtn, maxLines = 1)
                                }
                            }
                        }
                    }
                }

                // Thin page load progress indicator
                if (loadProgress in 1..99) {
                    LinearProgressIndicator(
                        progress = { loadProgress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp),
                    )
                } else {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }

                // 5. Real Visible WebView Viewport (live page + SimulatorMask animated cursor + numbered DOM overlays!)
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surface),
                ) {
                    AndroidView(
                        factory = { driver.webView },
                        modifier = Modifier.fillMaxSize(),
                    )

                    if (uiState.phase == LiveBrowserCuaPhase.IDLE && uiState.currentUrl.isBlank()) {
                        LiveBrowserIdleOverlay(
                            isArabic = isArabic,
                            strings = strings,
                            onSelectStarter = { starter ->
                                goalInput = starter
                                dismissImeKeyboard()
                                controller.startTask(starter, mode = uiState.mode)
                            },
                        )
                    }
                }

                // 6. Grounded Result / Error Footer with "Post to Chat"
                AnimatedVisibility(
                    visible = uiState.phase == LiveBrowserCuaPhase.COMPLETED || uiState.phase == LiveBrowserCuaPhase.ERROR,
                ) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        tonalElevation = 3.dp,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = if (uiState.phase == LiveBrowserCuaPhase.ERROR) {
                                    strings.liveBrowserErrorHeader
                                } else {
                                    strings.liveBrowserResultHeader
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.semantics { heading() },
                            )
                            val bodyText = if (uiState.phase == LiveBrowserCuaPhase.ERROR) {
                                uiState.errorMessage
                            } else {
                                uiState.finalAnswer
                            }
                            Text(
                                text = bodyText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 120.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                            if (uiState.phase == LiveBrowserCuaPhase.COMPLETED && uiState.finalAnswer.isNotBlank()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Button(
                                        onClick = {
                                            vm.postLiveBrowserCuaResultToChat(
                                                goal = uiState.goal,
                                                answer = uiState.finalAnswer,
                                                visitedUrls = uiState.visitedUrls,
                                            )
                                            onToast(strings.liveBrowserPostedToChatToast)
                                            onDismiss()
                                        },
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp),
                                    ) {
                                        Text(strings.liveBrowserPostToChatBtn)
                                    }
                                    OutlinedButton(
                                        onClick = { onDismiss() },
                                        modifier = Modifier.heightIn(min = 48.dp),
                                    ) {
                                        Text(if (isArabic) "إغلاق" else "Close")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveBrowserIdleOverlay(
    isArabic: Boolean,
    strings: AppStrings,
    onSelectStarter: (String) -> Unit,
) {
    val starters = remember(isArabic) {
        if (isArabic) {
            listOf(
                "ابحث في ويكيبيديا عن عدد سكان الرياض",
                "افتح en.wikipedia.org وابحث عن Riyadh",
                "ابحث عن مواصفات Snapdragon 8 Elite Gen 5",
            )
        } else {
            listOf(
                "Find the population of Riyadh on Wikipedia",
                "Open en.wikipedia.org and summarize Snapdragon",
                "Search latest Snapdragon 8 Elite Gen 5 specifications",
            )
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.96f))
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = Icons.Default.OpenInBrowser,
                contentDescription = null,
                modifier = Modifier.size(44.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
            Text(
                text = strings.liveBrowserTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = strings.liveBrowserEmptySubtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(4.dp))
            starters.forEach { sample ->
                OutlinedButton(
                    onClick = { onSelectStarter(sample) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = sample,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
